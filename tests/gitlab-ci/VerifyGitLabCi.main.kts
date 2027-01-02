#!/usr/bin/env kotlin
/*
 * Checks the gitlab-ci plugin. Run from the repository root with JDK 25:
 * kotlin tests/gitlab-ci/VerifyGitLabCi.main.kts
 *
 * It needs the docker or the podman command with a rootful engine, because k3s runs in a privileged container. With a
 * Podman machine run it as: CONTAINER_CONNECTION=podman-machine-default-root kotlin tests/gitlab-ci/VerifyGitLabCi.main.kts
 *
 * For GitLab CE 17.11 and 18.11 it starts GitLab, k3s and a GitLab Runner of the same version with a shell and a
 * Kubernetes executor on one network. It pushes each pitfall of pitfalls.md and executors.md as a pipeline and reads the
 * pipelines, jobs and logs through the API, lints every pipeline block of the skills with a dry run, and runs every glab
 * command of gitlab-ci-test against the instance. It reads the version history of the GitLab docs and checks every link.
 * GitLab 17.11 has no arm64 image, and under QEMU on an arm64 Podman machine it crashes at the start: there, run only
 * 18.11 with VERIFY_GITLAB_LINES=18.11, which skips the comparison with the Tested on cells. glab is cached in
 * $TMPDIR/verify-gitlab-ci. The containers are started with --rm and stopped at the end; the images stay.
 */

@file:DependsOn("com.fasterxml.jackson.core:jackson-databind:2.23.1")
@file:DependsOn("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.23.1")

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/gitlab-ci/skills/gitlab-ci-code")
val codeSkill: Path = code.resolve("SKILL.md")
val patterns: Path = code.resolve("references/patterns.md")
val pitfalls: Path = code.resolve("references/pitfalls.md")
val executors: Path = code.resolve("references/executors.md")
val testSkill: Path = Path.of("plugins/gitlab-ci/skills/gitlab-ci-test/SKILL.md")
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build()
val json = ObjectMapper()
val yaml = ObjectMapper(YAMLFactory())
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-gitlab-ci")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
class Line(val name: String, val gitlab: String, val runner: String)

val lines = listOf(Line("17.11", "17.11.7-ce.0", "v17.11.4"), Line("18.11", "18.11.15-ce.0", "v18.11.4"))
val k3s = "docker.io/rancher/k3s:v1.37.4-k3s1"
val glabVersion = "1.141.0"
val glabSha256 = mapOf(
    "linux_amd64" to "0147da1669cc0833533cc31d444294a9cac14577637eb181a327383c7a063893",
    "linux_arm64" to "0ecd71faac5a744fbf0abd35224d2bda3a008f6211effd7190020c1f461d0e5e",
    "darwin_amd64" to "d8b08fddac6a0e5b64af8a850fdc48bf02c770eb5ab2a1bbaea35e4b55735fb4",
    "darwin_arm64" to "e2329708f9879a893ade8c74f77c5ad016f3699d8a10832d6d2cfe368c276a01",
)
val network = "verify-gitlab-ci"
val token = "glpat-verify-gitlab-ci-0001"
val docsRef = "18-11-stable-ee"

/** YAML with § for $, so that the pipelines below need no Kotlin escapes. */
fun y(text: String): String = text.trimIndent().replace('§', '$') + "\n"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- containers

lateinit var engine: String

fun engine(vararg arguments: String): Result = exec(work, listOf(engine) + arguments)

fun running(name: String): Boolean = engine("container", "inspect", name).exit == 0

fun stop(name: String) {
    if (running(name)) engine("stop", "-t", "10", name)
}

fun ip(name: String): String =
    engine("inspect", "-f", "{{(index .NetworkSettings.Networks \"$network\").IPAddress}}", name).output.trim().lines().last()

fun startK3s(): String {
    stop("$network-k3s")
    val started = engine("run", "-d", "--rm", "--name", "$network-k3s", "--network", network, "--network-alias", "k3s", "--hostname", "k3s", "--privileged",
        k3s, "server", "--disable=traefik,metrics-server,local-storage", "--tls-san=k3s")
    if (started.exit != 0) throw IllegalStateException("k3s does not start: ${started.tail()}")
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
    while (System.nanoTime() < deadline) {
        if (!running("$network-k3s")) throw IllegalStateException("k3s stopped; it needs a rootful engine: ${engine("logs", "--tail", "5", "$network-k3s").tail()}")
        if (Regex("\\sReady\\s").containsMatchIn(engine("exec", "$network-k3s", "kubectl", "get", "nodes").output)) break
        Thread.sleep(3000)
    }
    val architecture = engine("exec", "$network-k3s", "kubectl", "get", "nodes", "-o", "jsonpath={.items[0].status.nodeInfo.architecture}").output.trim()
    return architecture.lines().last()
}

/** Starts GitLab, waits until it answers, and creates the root token. Returns the base URL on the host. */
fun startGitLab(line: Line): String {
    val name = "$network-gitlab"
    stop(name)
    val omnibus = "external_url 'http://gitlab'; gitlab_rails['initial_root_password']='qZ7#vT2pLw9xKm4R'; prometheus_monitoring['enable']=false; " +
        "puma['worker_processes']=0; sidekiq['concurrency']=5; gitlab_kas['enable']=false; registry['enable']=false; gitlab_rails['usage_ping_enabled']=false"
    val started = engine("run", "-d", "--rm", "--name", name, "--network", network, "--network-alias", "gitlab", "--hostname", "gitlab",
        "-p", "127.0.0.1::80", "--shm-size", "256m", "-e", "GITLAB_OMNIBUS_CONFIG=$omnibus", "docker.io/gitlab/gitlab-ce:${line.gitlab}")
    if (started.exit != 0) throw IllegalStateException("GitLab ${line.name} does not start: ${started.tail()}")
    val port = javaLines(engine("port", name, "80").output).firstOrNull { ':' in it }?.substringAfterLast(':')?.trim()
        ?: throw IllegalStateException("GitLab ${line.name} has no port")
    val base = "http://127.0.0.1:$port"
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(25)
    while (status("$base/users/sign_in") != 200) {
        if (!running(name)) throw IllegalStateException("GitLab ${line.name} stopped")
        if (System.nanoTime() > deadline) throw IllegalStateException("GitLab ${line.name} does not answer after 25 minutes")
        Thread.sleep(5000)
    }
    val script = "t = User.find_by_username('root').personal_access_tokens.create!(scopes: ['api', 'read_repository', 'write_repository', 'sudo'], " +
        "name: 'verify', expires_at: 30.days.from_now); t.set_token('$token'); t.save!; puts 'token-created'"
    for (attempt in 1..5) {
        val created = engine("exec", name, "gitlab-rails", "runner", script)
        if ("token-created" in created.output) break
        if (attempt == 5) throw IllegalStateException("No token in GitLab ${line.name}: ${created.tail()}")
        Thread.sleep(10_000)
    }
    return base
}

/** Starts one runner process with a shell runner (tag shell) and a Kubernetes runner (tag kubernetes). */
fun startRunner(line: Line, gl: GitLab, architecture: String) {
    val name = "$network-runner"
    stop(name)
    fun register(tag: String) = gl.post("/user/runners", mapOf("runner_type" to "instance_type", "tag_list" to tag, "run_untagged" to false, "description" to tag))
        .second.path("token").asText()
    val shellToken = register("shell")
    val kubernetesToken = register("kubernetes")
    val kubeconfig = engine("exec", "$network-k3s", "cat", "/etc/rancher/k3s/k3s.yaml").output.replace("https://127.0.0.1:6443", "https://k3s:6443")
    val config = """
        concurrent = 6
        check_interval = 3
        [[runners]]
          name = "shell"
          url = "http://gitlab"
          token = "$shellToken"
          executor = "shell"
        [[runners]]
          name = "kubernetes"
          url = "http://gitlab"
          token = "$kubernetesToken"
          executor = "kubernetes"
          [runners.kubernetes]
            namespace = "default"
            image = "docker.io/library/alpine:3.21"
            memory_limit = "1Gi"
            poll_timeout = 900
            [runners.kubernetes.node_selector]
              "kubernetes.io/arch" = "$architecture"
              "kubernetes.io/os" = "linux"
            [[runners.kubernetes.host_aliases]]
              ip = "${ip("$network-gitlab")}"
              hostnames = ["gitlab"]
    """.trimIndent()
    val configFile = work.resolve("config.toml").also { it.writeText(config + "\n") }
    val kubeFile = work.resolve("kubeconfig").also { it.writeText(kubeconfig) }
    val started = engine("run", "-d", "--rm", "--name", name, "--network", network, "docker.io/gitlab/gitlab-runner:${line.runner}")
    if (started.exit != 0) throw IllegalStateException("The runner ${line.runner} does not start: ${started.tail()}")
    engine("exec", name, "mkdir", "-p", "/root/.kube", "/etc/gitlab-runner")
    engine("cp", kubeFile.toString(), "$name:/root/.kube/config")
    engine("cp", configFile.toString(), "$name:/etc/gitlab-runner/config.toml")
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
    while (System.nanoTime() < deadline) {
        val online = gl.get("/runners/all?per_page=100").second.count { it.path("online").asBoolean() }
        if (online >= 2) return
        Thread.sleep(3000)
    }
    throw IllegalStateException("The runners of ${line.runner} are not online: ${engine("logs", "--tail", "20", name).tail()}")
}

// ---------------------------------------------------------------- the GitLab API

class GitLab(val base: String, val line: String) {
    var userToken = token

    fun call(method: String, path: String, body: Any? = null): Pair<Int, JsonNode> {
        val builder = HttpRequest.newBuilder(URI.create("$base/api/v4$path")).header("PRIVATE-TOKEN", userToken).timeout(Duration.ofMinutes(2))
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))
        if (body != null) builder.header("Content-Type", "application/json")
        val response = http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        val node = try {
            if (response.body().isBlank()) NullNode.instance else json.readTree(response.body())
        } catch (e: Exception) {
            json.nodeFactory.textNode(response.body())
        }
        return response.statusCode() to node
    }

    fun get(path: String) = call("GET", path)
    fun post(path: String, body: Any) = call("POST", path, body)
    fun put(path: String, body: Any) = call("PUT", path, body)

    fun text(path: String): String {
        val request = HttpRequest.newBuilder(URI.create("$base/api/v4$path")).header("PRIVATE-TOKEN", token).timeout(Duration.ofMinutes(2)).build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body()
    }

    /** A new, empty project with a README on main. */
    fun project(name: String, namespace: Long? = null): Long {
        val body = mutableMapOf<String, Any>("name" to name, "path" to name, "initialize_with_readme" to true, "default_branch" to "main")
        if (namespace != null) body["namespace_id"] = namespace
        val (status, project) = post("/projects", body)
        if (status != 201) throw IllegalStateException("No project $name: $project")
        return project.path("id").asLong()
    }

    /** Commits [files] (null deletes) to [branch], which starts from [start] when it is new. Returns the commit. */
    fun commit(project: Long, branch: String, files: Map<String, String?>, start: String? = null): String {
        val actions = files.map { (path, content) ->
            val exists = get("/projects/$project/repository/files/${encode(path)}?ref=${encode(start ?: branch)}").first == 200
            when {
                content == null -> mapOf("action" to "delete", "file_path" to path)
                exists -> mapOf("action" to "update", "file_path" to path, "content" to content)
                else -> mapOf("action" to "create", "file_path" to path, "content" to content)
            }
        }
        val body = mutableMapOf<String, Any>("branch" to branch, "commit_message" to "probe", "actions" to actions)
        if (start != null) body["start_branch"] = start
        val (status, commit) = post("/projects/$project/repository/commits", body)
        if (status != 201) throw IllegalStateException("No commit on $branch: $commit")
        return commit.path("id").asText()
    }

    fun pipelines(project: Long): List<JsonNode> = get("/projects/$project/pipelines?per_page=100").second.toList()

    /** The pipelines of [sha], once [count] exist or after a minute and a half. */
    fun pipelinesOf(project: Long, sha: String, count: Int = 1): List<JsonNode> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
        while (System.nanoTime() < deadline) {
            if (pipelines(project).count { it.path("sha").asText() == sha } >= count) break
            Thread.sleep(1000)
        }
        Thread.sleep(3000)
        return pipelines(project).filter { it.path("sha").asText() == sha }
    }

    fun pipeline(project: Long, id: Long): JsonNode = get("/projects/$project/pipelines/$id").second

    /** Waits until the pipeline has finished, for up to 15 minutes: the Kubernetes runner pulls images. */
    fun finish(project: Long, id: Long): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(15)
        var pipeline = pipeline(project, id)
        while (pipeline.path("status").asText() in setOf("created", "pending", "running", "preparing", "waiting_for_resource") && System.nanoTime() < deadline) {
            Thread.sleep(2000)
            pipeline = pipeline(project, id)
        }
        return pipeline
    }

    fun jobs(project: Long, pipeline: Long): List<JsonNode> = get("/projects/$project/pipelines/$pipeline/jobs?per_page=100").second.toList()

    fun job(project: Long, pipeline: Long, name: String): JsonNode? = jobs(project, pipeline).firstOrNull { it.path("name").asText() == name }

    fun log(project: Long, job: JsonNode?): String = if (job == null) "" else text("/projects/$project/jobs/${job.path("id").asLong()}/trace").replace(Regex("\u001B\\[[0-9;]*[A-Za-z]"), "")

    /** Commits [config], waits for the one pipeline of the commit to finish, and returns it with the logs of its jobs. */
    fun run(project: Long, config: String, branch: String = "main", start: String? = null, files: Map<String, String?> = emptyMap()): Run {
        val sha = commit(project, branch, files + (".gitlab-ci.yml" to config), start)
        val pipeline = pipelinesOf(project, sha).firstOrNull() ?: return Run(NullNode.instance, emptyMap(), emptyMap())
        val finished = finish(project, pipeline.path("id").asLong())
        val jobs = jobs(project, pipeline.path("id").asLong())
        return Run(finished, jobs.associateBy { it.path("name").asText() }, jobs.associate { it.path("name").asText() to log(project, it) })
    }

    fun lint(project: Long, content: String, dryRun: Boolean = false): JsonNode =
        post("/projects/$project/ci/lint", mapOf("content" to content, "dry_run" to dryRun, "ref" to "main", "include_jobs" to true)).second
}

class Run(val pipeline: JsonNode, val jobs: Map<String, JsonNode>, val logs: Map<String, String>) {
    val status: String get() = pipeline.path("status").asText()
    fun status(job: String): String = jobs[job]?.path("status")?.asText() ?: "missing"
    fun log(job: String): String = logs[job].orEmpty()
    /** The output lines of a job, without the timestamps and stream prefixes of the raw log. */
    fun output(job: String): List<String> = log(job).lines().map { it.replace(Regex("^\\S+Z \\S+ ?"), "") }
}

fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

fun errors(lint: JsonNode): String = lint.path("errors").joinToString(" | ") { it.asText() }

// ---------------------------------------------------------------- the blocks of the skills

/** The YAML blocks of the skill whose first line is `# gitlab-ci: NAME`. */
fun blocks(): Map<String, String> {
    val all = mutableMapOf<String, String>()
    for (file in listOf(patterns, executors, codeSkill)) {
        Regex("```yaml\\n(# gitlab-ci: ([a-z-]+)\\n.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(file)).forEach { all[it.groupValues[2]] = it.groupValues[1] }
    }
    return all
}

val block: Map<String, String> by lazy { blocks() }

fun block(name: String): String = block[name] ?: throw IllegalStateException("No block # gitlab-ci: $name")

/** Every block must lint with a dry run on main; the shared template must be in a project first, see [templates]. */
fun lintBlocks(gl: GitLab) {
    val project = gl.project("blocks")
    // A workflow alone has no job, and the changes block creates none on main: each gets a job that always runs.
    val always = "always:\n  script: echo always\n"
    for ((name, text) in block) {
        val lint = gl.lint(project, if (name in setOf("workflow", "changes")) text + always else text, dryRun = true)
        check(lint.path("valid").asBoolean(), "GitLab ${gl.line}: the block $name should pass a dry run: ${errors(lint)}")
    }
    check(block.keys.containsAll(listOf("workflow", "maven", "gradle", "postgres", "deploy", "changes", "template", "include-project", "pipeline-inputs", "tags")),
        "The skills should have all pipeline blocks: ${block.keys}")
}

// ---------------------------------------------------------------- pipeline creation

fun pipelineCreation(gl: GitLab) {
    val line = "GitLab ${gl.line}"

    // Two pipelines for one push, and the workflow that leaves one.
    val dup = gl.project("dup")
    val rules = y("""
        build:
          script: echo build
          rules:
            - if: §CI_PIPELINE_SOURCE == "merge_request_event"
            - if: §CI_COMMIT_BRANCH
    """)
    gl.commit(dup, "main", mapOf(".gitlab-ci.yml" to rules))
    val first = gl.pipelinesOf(dup, gl.commit(dup, "feature", mapOf("a.txt" to "1"), start = "main"))
    gl.post("/projects/$dup/merge_requests", mapOf("source_branch" to "feature", "target_branch" to "main", "title" to "probe"))
    Thread.sleep(5000)
    val twice = gl.pipelinesOf(dup, gl.commit(dup, "feature", mapOf("a.txt" to "2")), 2).map { it.path("source").asText() }.sorted()
    val once = gl.pipelinesOf(dup, gl.commit(dup, "feature", mapOf("a.txt" to "3", ".gitlab-ci.yml" to block("workflow") + rules))).map { it.path("source").asText() }
    check(first.size == 1 && twice == listOf("merge_request_event", "push") && once == listOf("merge_request_event"),
        "$line: rules for both kinds should give two pipelines, the workflow one: ${first.size}, $twice, $once")
    testedOn(pitfalls, "| `rules` with `if: \$CI_PIPELINE_SOURCE == \"merge_request_event\"`", line)

    // changes without compare_to
    val changes = gl.project("changes")
    val config = y("""
        docs:
          script: echo docs
          rules:
            - changes: [docs/**/*]
    """) + block("changes")
    gl.commit(changes, "main", mapOf(".gitlab-ci.yml" to config))
    fun names(sha: String) = gl.pipelinesOf(changes, sha).firstOrNull()?.let { p -> gl.jobs(changes, p.path("id").asLong()).map { it.path("name").asText() }.sorted() }
    val newBranch = names(gl.commit(changes, "feature", mapOf("frontend/a.txt" to "1"), start = "main"))
    val secondPush = names(gl.commit(changes, "feature", mapOf("frontend/a.txt" to "2")))
    val backend = names(gl.commit(changes, "feature", mapOf("backend/a.txt" to "1")))
    check(newBranch == listOf("docs") && secondPush == null && backend == listOf("backend"),
        "$line: changes should be true on a new branch only without compare_to: $newBranch, $secondPush, $backend")
    testedOn(pitfalls, "| `rules: - changes:` without `compare_to`", line)

    // manual in rules
    val manual = gl.project("manual")
    val later = "after:\n  stage: deploy\n  script: echo after\n"
    fun manualRun(config: String): Pair<String, Map<String, String>> {
        val pipeline = gl.pipelinesOf(manual, gl.commit(manual, "main", mapOf(".gitlab-ci.yml" to config))).first()
        Thread.sleep(5000)
        val id = pipeline.path("id").asLong()
        return gl.pipeline(manual, id).path("status").asText() to gl.jobs(manual, id).associate { it.path("name").asText() to it.path("status").asText() }
    }
    val inRules = manualRun("deploy:\n  script: echo deploy\n  rules:\n    - when: manual\n$later")
    val plain = manualRun("deploy:\n  script: echo deploy\n  when: manual\n$later")
    val pattern = manualRun(block("deploy").replace("stage: deploy", "stage: test") + later)
    check(inRules == ("manual" to mapOf("deploy" to "manual", "after" to "created")), "$line: a manual job in rules should block: $inRules")
    check(plain.second["after"] == "pending" && pattern.second["after"] == "pending" && pattern.second["deploy"] == "manual",
        "$line: a manual job outside rules, or with allow_failure, should let later stages run: $plain, $pattern")
    testedOn(pitfalls, "| `rules: - when: manual` without `allow_failure`", line)

    // needs on a job that rules leave out
    val needs = gl.project("needs")
    val missing = y("""
        a:
          script: echo a
          rules:
            - if: §CI_COMMIT_BRANCH == "nope"
        b:
          needs: [a]
          script: echo b
    """)
    val message = "'b' job needs 'a' job, but 'a' does not exist in the pipeline"
    val static = gl.lint(needs, missing)
    val dry = gl.lint(needs, missing, dryRun = true)
    val failed = gl.pipelinesOf(needs, gl.commit(needs, "main", mapOf(".gitlab-ci.yml" to missing)))
    val optional = gl.lint(needs, missing.replace("needs: [a]", "needs: [{job: a, optional: true}]"), dryRun = true)
    check(static.path("valid").asBoolean() && !dry.path("valid").asBoolean() && message in errors(dry) && optional.path("valid").asBoolean(),
        "$line: needs on a missing job should pass the lint and fail the dry run: ${errors(static)} / ${errors(dry)} / ${errors(optional)}")
    check(failed.size == 1 && failed[0].path("status").asText() == "failed" && gl.jobs(needs, failed[0].path("id").asLong()).isEmpty(),
        "$line: the push should give a failed pipeline without jobs: $failed")
    check("`$message`" in read(pitfalls), "pitfalls.md should quote: $message")
    testedOn(pitfalls, "| `needs:` on a job that `rules` leave out", line)

    // A dry run is a push pipeline: a job for merge requests only is not in it.
    val sources = gl.lint(needs, y("""
        branch:
          script: echo branch
        merge-request:
          script: echo mr
          rules:
            - if: §CI_PIPELINE_SOURCE == "merge_request_event"
    """), dryRun = true).path("jobs").map { it.path("name").asText() }
    check(sources == listOf("branch"), "$line: a dry run should simulate a push pipeline: $sources")
    check("**A dry run simulates a push pipeline on one ref:** branch rules are evaluated, merge request rules are not." in flat(read(testSkill)), "gitlab-ci-test should say what a dry run simulates")

    // only with rules, anchors from another file, extends
    val reuse = gl.project("reuse")
    gl.commit(reuse, "main", mapOf("ci/base.yml" to y("""
        .java:
          image: eclipse-temurin:25-jdk
          variables:
            A: base
          script:
            - ./mvnw verify
          rules:
            - if: §CI_COMMIT_BRANCH
        .anchor: &anchor
          script: [echo anchored]
    """)))
    val only = errors(gl.lint(reuse, "x:\n  script: echo\n  only: [main]\n  rules:\n    - when: always\n"))
    check("config key may not be used with `rules`: only" in only, "$line: only with rules should be invalid: $only")
    testedOn(pitfalls, "| `only` or `except` with `rules`", line)
    val anchor = errors(gl.lint(reuse, "include: ci/base.yml\nx:\n  <<: *anchor\n"))
    check("An alias referenced an unknown anchor" in anchor, "$line: an anchor of another file should be unknown: $anchor")
    testedOn(pitfalls, "| A YAML anchor `*name` defined in an included file", line)
    val extended = gl.lint(reuse, y("""
        include: ci/base.yml
        test:
          extends: .java
          variables:
            B: job
          script:
            - ./mvnw test
          rules:
            - if: §CI_PIPELINE_SOURCE == "push"
    """))
    val test = yaml.readTree(extended.path("merged_yaml").asText()).path("test")
    check(test.path("script").map { it.asText() } == listOf("./mvnw test") && test.path("rules").size() == 1 &&
        test.path("rules")[0].path("if").asText().contains("push") && test.path("variables").path("A").asText() == "base" && test.path("variables").path("B").asText() == "job",
        "$line: extends should replace lists and merge variables: $test")
    testedOn(pitfalls, "| `extends` and a job that sets `script` or `rules`", line)
}

// ---------------------------------------------------------------- templates, components and inputs

fun templates(gl: GitLab) {
    val line = "GitLab ${gl.line}"
    val (_, group) = gl.post("/groups", mapOf("name" to "platform", "path" to "platform"))
    val templates = gl.project("ci-templates", group.path("id").asLong())
    gl.commit(templates, "main", mapOf("templates/maven.yml" to block("template")))
    gl.post("/projects/$templates/repository/tags", mapOf("tag_name" to "1.4.0", "ref" to "main"))
    val consumer = gl.project("consumer")
    val included = gl.lint(consumer, block("include-project"), dryRun = true)
    check(included.path("valid").asBoolean() && "eclipse-temurin:21-jdk" in included.path("merged_yaml").asText(),
        "$line: the project include with inputs should give Java 21: ${errors(included)}")
    val component = gl.lint(consumer, "include:\n  - component: \$CI_SERVER_FQDN/platform/ci-templates/maven@1.4.0\n    inputs:\n      java: \"17\"\n", dryRun = true)
    check(component.path("valid").asBoolean() && "eclipse-temurin:17-jdk" in component.path("merged_yaml").asText(), "$line: the component at the tag should resolve: ${errors(component)}")
    check("`component: \$CI_SERVER_FQDN/platform/ci-templates/maven@1.4.0`" in read(patterns), "patterns.md should name the component as probed")
    val unknown = errors(gl.lint(consumer, block("include-project").replace("java:", "jdk:"), dryRun = true))
    check("unknown input arguments: jdk" in unknown, "$line: an unknown input should stop the pipeline: $unknown")
    testedOn(pitfalls, "| An input name that the included file does not declare", line)
    val outside = errors(gl.lint(consumer, block("include-project").replace("\"21\"", "\"11\""), dryRun = true))
    check("not in the list of allowed options" in outside, "$line: a value outside options should stop the pipeline: $outside")
    val latest = errors(gl.lint(consumer, "include:\n  - component: \$CI_SERVER_FQDN/platform/ci-templates/maven@~latest\n", dryRun = true))
    check("The ~latest version reference is not supported for non-catalog resources" in latest, "$line: ~latest should need the catalog: $latest")
    testedOn(pitfalls, "| `component: ...@~latest`", line)

    // include project without ref: the default branch at each run
    val noRef = "include:\n  - project: platform/ci-templates\n    file: templates/maven.yml\n"
    val before = gl.lint(consumer, noRef, dryRun = true).path("merged_yaml").asText()
    gl.commit(templates, "main", mapOf("templates/maven.yml" to block("template").replace("./mvnw --batch-mode verify", "./mvnw --batch-mode install")))
    val after = gl.lint(consumer, noRef, dryRun = true).path("merged_yaml").asText()
    val pinned = gl.lint(consumer, block("include-project"), dryRun = true).path("merged_yaml").asText()
    check("verify" in before && "install" in after && "verify" in pinned && "install" !in pinned, "$line: an include without ref should follow the default branch, one with a tag should not")
    testedOn(pitfalls, "| `include: project` without `ref`", line)

    // pipeline inputs, started by hand
    val inputs = gl.project("inputs")
    val config = block("pipeline-inputs").replace("---\n", "---\ndefault:\n  tags: [shell]\n")
    gl.commit(inputs, "main", mapOf(".gitlab-ci.yml" to config))
    Thread.sleep(3000)
    gl.pipelines(inputs).forEach { gl.finish(inputs, it.path("id").asLong()) }
    val (created, pipeline) = gl.post("/projects/$inputs/pipeline", mapOf("ref" to "main", "inputs" to mapOf("environment" to "production", "skip-tests" to true)))
    val log = if (created == 201) gl.finish(inputs, pipeline.path("id").asLong()).let { gl.log(inputs, gl.job(inputs, pipeline.path("id").asLong(), "deploy")) } else ""
    check("$ ./deploy.sh production true" in log, "$line: the inputs should reach the script: $created ${log.takeLast(300)}")
    val (refused, error) = gl.post("/projects/$inputs/pipeline", mapOf("ref" to "main", "inputs" to mapOf("environment" to "prod")))
    val text = "cannot be used because it is not in the list of allowed options"
    check(refused == 400 && text in error.toString() && "`$text`" in read(patterns), "$line: a value outside options should be refused: $refused $error")
}

// ---------------------------------------------------------------- shell executor

fun shell(gl: GitLab) {
    val line = "Shell ${gl.line}"
    val tags = "default:\n  tags: [shell]\n"
    val project = gl.project("shell")

    val variables = gl.run(project, tags + y("""
        variables:
          VERSION: 1.10
          FLAG: yes
          QUOTED: "1.10"
        show:
          script:
            - echo "VERSION=[§VERSION] FLAG=[§FLAG] QUOTED=[§QUOTED]"
    """))
    check("VERSION=[1.1] FLAG=[true] QUOTED=[1.10]" in variables.output("show"), "$line: unquoted values should change: ${variables.log("show").takeLast(400)}")
    testedOn(pitfalls, "| Unquoted `variables`", line)

    val basics = gl.run(project, tags + y("""
        pipe:
          script:
            - false | tee out.txt
            - echo after-pipe
        after:
          script:
            - export SECRET=1
          after_script:
            - echo "after_script sees SECRET=[§SECRET]"
            - exit 3
        ignored:
          image: alpine:3.21
          services:
            - postgres:17
          script:
            - id -un
            - grep PRETTY_NAME /etc/os-release
            - echo state > ~/verify-state
    """))
    check(basics.status("pipe") == "failed" && "after-pipe" !in basics.output("pipe"), "$line: a failing pipe should fail the job")
    check(basics.status("after") == "success" && "after_script sees SECRET=[]" in basics.output("after") &&
        "WARNING: after_script failed, but job will continue unaffected" in basics.log("after"), "$line: after_script should not see exports nor fail the job: ${basics.log("after").takeLast(500)}")
    check("`WARNING: after_script failed, but job will continue unaffected`" in read(pitfalls), "pitfalls.md should quote the after_script warning")
    testedOn(pitfalls, "| `after_script` that uses an exported variable or fails", line)
    val ignored = basics.log("ignored")
    check(basics.status("ignored") == "success" && "gitlab-runner" in basics.output("ignored") && "alpine" !in ignored.substringAfter("\$ id -un") && "postgres" !in ignored.substringBefore("\$ id -un"),
        "$line: image and services should be ignored without a line: ${ignored.take(1500)}")
    testedOn(pitfalls, "| `image:` and `services:` for a shell runner", line)
    val state = gl.run(project, tags + "read:\n  script:\n    - cat ~/verify-state\n")
    check(state.status("read") == "success" && "state" in state.output("read"), "$line: files outside the build directory should stay for the next job")

    // cache and artifacts outside the project
    val outside = gl.run(project, tags + y("""
        m2:
          cache:
            key: deps
            paths: [§HOME/.m2/repository]
          script:
            - mkdir -p §HOME/.m2/repository && date > §HOME/.m2/repository/x
    """))
    val warning = "processPath: artifact path is not a subpath of project directory"
    check(outside.status("m2") == "success" && warning in outside.log("m2"), "$line: a cache path outside the project should warn only: ${outside.log("m2").takeLast(600)}")
    testedOn(pitfalls, "| A cache or artifact path outside the project", line)

    // artifacts of a failed job, and the report globs of the maven block
    val artifacts = block("maven").substringAfter("  artifacts:\n").let { "  artifacts:\n$it" }
    val failing = gl.run(project, tags + y("""
        paths:
          script:
            - mkdir -p build && echo x > build/log.txt && exit 1
          artifacts:
            paths: [build/]
        reports:
          script:
            - mkdir -p module-a/target/surefire-reports module-b/target/failsafe-reports
            - echo '<testsuite name="a" tests="1"><testcase name="t"/></testsuite>' > module-a/target/surefire-reports/TEST-a.xml
            - echo '<testsuite name="b" tests="1" failures="1"><testcase name="t"><failure message="boom"/></testcase></testsuite>' > module-b/target/failsafe-reports/TEST-b.xml
            - exit 1
    """) + artifacts)
    val pathsArtifacts = failing.jobs["paths"]?.path("artifacts")?.map { it.path("file_type").asText() }.orEmpty()
    val reportArtifacts = failing.jobs["reports"]?.path("artifacts")?.map { it.path("file_type").asText() }.orEmpty()
    val summary = gl.get("/projects/$project/pipelines/${failing.pipeline.path("id").asLong()}/test_report_summary").second.path("total")
    check("archive" !in pathsArtifacts && "junit" in reportArtifacts && summary.path("count").asInt() == 2 && summary.path("failed").asInt() == 1,
        "$line: paths should not upload on failure, the reports of the maven block should: $pathsArtifacts $reportArtifacts $summary")
    testedOn(pitfalls, "| `artifacts:paths` of a job that fails", line)

    // variables: protected, raw, and CI_COMMIT_BRANCH in merge request pipelines
    val vars = gl.project("vars")
    gl.post("/projects/$vars/variables", mapOf("key" to "DEPLOY_TOKEN", "value" to "s3cr3t-value-123", "protected" to true, "masked" to true))
    gl.post("/projects/$vars/variables", mapOf("key" to "PLAIN", "value" to "plain\$HOME"))
    gl.post("/projects/$vars/variables", mapOf("key" to "RAW", "value" to "raw\$HOME", "raw" to true))
    val show = block("workflow") + tags + y("""
        show:
          script:
            - echo "token=[§{DEPLOY_TOKEN:+set}] plain=[§PLAIN] raw=[§RAW] branch=[§CI_COMMIT_BRANCH] ref=[§CI_COMMIT_REF_NAME]"
    """)
    fun shown(sha: String): String = gl.pipelinesOf(vars, sha).firstOrNull()?.let { p ->
        gl.finish(vars, p.path("id").asLong())
        "${p.path("source").asText()} " + gl.log(vars, gl.job(vars, p.path("id").asLong(), "show")).lines().lastOrNull { "token=[" in it && "echo" !in it }?.substringAfter("token=").orEmpty()
    }.orEmpty()
    val main = shown(gl.commit(vars, "main", mapOf(".gitlab-ci.yml" to show)))
    val feature = shown(gl.commit(vars, "feature", mapOf("a" to "1"), start = "main"))
    gl.post("/projects/$vars/merge_requests", mapOf("source_branch" to "feature", "target_branch" to "main", "title" to "probe"))
    Thread.sleep(5000)
    val request = shown(gl.commit(vars, "feature", mapOf("a" to "2")))
    check(main == "push [set] plain=[plain] raw=[raw\$HOME] branch=[main] ref=[main]", "$line: main should see the token: $main")
    check(feature == "push [] plain=[plain] raw=[raw\$HOME] branch=[feature] ref=[feature]", "$line: a feature branch should not see the token: $feature")
    check(request == "merge_request_event [] plain=[plain] raw=[raw\$HOME] branch=[] ref=[feature]", "$line: a merge request pipeline should have no branch: $request")
    testedOn(pitfalls, "| A protected variable used on every branch", line)
    testedOn(pitfalls, "| `if: \$CI_COMMIT_BRANCH` in a merge request pipeline", line)
    testedOn(pitfalls, "| A `$` in the value of a variable", line)

    // separate caches for a developer
    val dev = gl.project("devcache")
    val users = gl.get("/users?username=dev").second
    val user = if (users.size() > 0) users[0].path("id").asLong() else
        gl.post("/users", mapOf("username" to "dev", "name" to "Dev", "email" to "dev@example.com", "password" to "pX8#kQ2mZr7vLw4T", "skip_confirmation" to true)).second.path("id").asLong()
    gl.post("/projects/$dev/members", mapOf("user_id" to user, "access_level" to 30))
    val devToken = gl.post("/users/$user/impersonation_tokens", mapOf("name" to "dev", "scopes" to listOf("api"), "expires_at" to java.time.LocalDate.now().plusDays(20).toString())).second.path("token").asText()
    val cached = tags + y("""
        build:
          cache:
            key:
              files: [pom.xml]
            paths: [.m2/repository]
          script:
            - mkdir -p .m2/repository && date > .m2/repository/x
    """)
    val root = gl.run(dev, cached, files = mapOf("pom.xml" to "<project/>"))
    gl.userToken = devToken
    val developer = try {
        gl.commit(dev, "feature", mapOf("a.txt" to "1"), start = "main")
    } finally {
        gl.userToken = token
    }
    val developerLog = gl.pipelinesOf(dev, developer).firstOrNull()?.let { p -> gl.finish(dev, p.path("id").asLong()); gl.log(dev, gl.job(dev, p.path("id").asLong(), "build")) }.orEmpty()
    check(Regex("Creating cache 0_pom-[0-9a-f]+-protected").containsMatchIn(root.log("build")) && Regex("Checking cache for 0_pom-[0-9a-f]+-non_protected").containsMatchIn(developerLog) &&
        "Successfully extracted cache" !in developerLog, "$line: a developer's branch should not read the cache of main: ${developerLog.takeLast(800)}")
    testedOn(pitfalls, "| A developer's pipeline on an unprotected branch", line)
}

// ---------------------------------------------------------------- Kubernetes executor

fun kubernetes(gl: GitLab) {
    val line = "Kubernetes ${gl.line}"
    val tags = "default:\n  tags: [kubernetes]\n"
    val project = gl.project("kubernetes")

    val services = gl.run(project, tags + y("""
        alias:
          services:
            - name: docker.io/library/nginx:1.29-alpine
              alias: web
          script:
            - set -o | grep -E 'errexit|pipefail'
            - for h in web localhost nginx library-nginx; do wget -q -T 3 -O /dev/null http://§h/ && echo "host §h ok" || echo "host §h fails"; done
        two-ports:
          services:
            - name: docker.io/library/nginx:1.29-alpine
              alias: web
            - name: docker.io/library/httpd:2.4-alpine
              alias: other
          script:
            - sleep 5
            - echo "web=§(wget -q -T 3 -O - http://web/ | head -c 200 | grep -o -E 'nginx|It works' | head -1)"
            - echo "other=§(wget -q -T 3 -O - http://other/ | head -c 200 | grep -o -E 'nginx|It works' | head -1)"
        slow:
          services:
            - name: docker.io/library/nginx:1.29-alpine
              alias: web
              entrypoint: ["sh", "-c", "sleep 20; exec nginx -g 'daemon off;'"]
          script:
            - wget -q -T 2 -O /dev/null http://web/ && echo "slow ready" || echo "slow not-ready"
        slow-healthcheck:
          services:
            - name: docker.io/library/nginx:1.29-alpine
              alias: web
              entrypoint: ["sh", "-c", "sleep 20; exec nginx -g 'daemon off;'"]
              variables:
                HEALTHCHECK_TCP_PORT: "80"
          script:
            - wget -q -T 2 -O /dev/null http://web/ && echo "slow ready" || echo "slow not-ready"
    """))
    val alias = services.output("alias")
    check(listOf("host web ok", "host localhost ok", "host nginx fails", "host library-nginx fails").all { it in alias } && alias.any { Regex("errexit\\s+on").matches(it.trim()) } && alias.any { Regex("pipefail\\s+on").matches(it.trim()) },
        "$line: only the alias and localhost should reach a service: $alias")
    check("bad address 'nginx'" in services.log("alias") && "`bad address 'nginx'`" in read(pitfalls), "$line: the image name should not resolve")
    testedOn(pitfalls, "| A service without `alias` on Kubernetes", line)
    val ports = services.output("two-ports")
    check(services.status("two-ports") == "success" && ports.any { it == "web=It works" } && ports.any { it == "other=It works" }, "$line: both aliases should reach the service that took the port: $ports")
    testedOn(pitfalls, "| Two services on one port on Kubernetes", line)
    check("slow not-ready" in services.output("slow") && "Connection refused" in services.log("slow") && "slow ready" in services.output("slow-healthcheck") &&
        "waiting for TCP connection to localhost on [80]" in services.log("slow-healthcheck"), "$line: only HEALTHCHECK_TCP_PORT should make the runner wait")
    testedOn(pitfalls, "| A service that starts slowly on Kubernetes", line)

    // the postgres block, with psql instead of Maven
    val postgres = block("postgres").replace("image: eclipse-temurin:25-jdk", "image: postgres:17")
        .replace("- ./mvnw --batch-mode verify", "- psql \"postgresql://app:app@postgres:5432/app\" -tAc 'select 40 + 2'")
    val database = gl.run(project, tags + postgres)
    check(database.status("integration-test") == "success" && "42" in database.output("integration-test"), "$line: the postgres block should connect at once: ${database.log("integration-test").takeLast(800)}")

    // cache between jobs, memory and the JVM
    val jvm = block("maven").substringAfter("JAVA_TOOL_OPTIONS: \"").substringBefore('"')
    val resources = gl.run(project, tags + y("""
        cache-write:
          stage: build
          cache:
            key: deps
            paths: [.m2/repository]
          script:
            - mkdir -p .m2/repository && date > .m2/repository/marker
        cache-read:
          stage: test
          cache:
            key: deps
            paths: [.m2/repository]
          script:
            - test -f .m2/repository/marker && echo "cache hit" || echo "cache miss"
        memory:
          image: docker.io/library/eclipse-temurin:25-jre
          variables:
            KUBERNETES_MEMORY_LIMIT: 3Gi
          script:
            - echo "memory.max=§(cat /sys/fs/cgroup/memory.max)"
            - java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E ' MaxHeapSize | UseSerialGC '
        tuned:
          image: docker.io/library/eclipse-temurin:25-jre
          variables:
            JAVA_TOOL_OPTIONS: "$jvm"
          script:
            - java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E ' MaxHeapSize '
    """))
    check("Cache will be stored only locally" in resources.log("cache-write") && "Cache file does not exist" in resources.log("cache-read") && "cache miss" in resources.output("cache-read"),
        "$line: the cache should not reach the next job: ${resources.log("cache-read").takeLast(600)}")
    testedOn(pitfalls, "| A cache on Kubernetes without a distributed cache", line)
    fun flag(job: String, name: String) = Regex("\\s$name\\s+=\\s+(\\S+)").find(resources.log(job))?.groupValues?.get(1)
    val heap = flag("memory", "MaxHeapSize")?.toLong() ?: -1
    val tuned = flag("tuned", "MaxHeapSize")?.toLong() ?: -1
    check("memory.max=1073741824" in resources.output("memory") && heap == 256L * 1024 * 1024 && flag("memory", "UseSerialGC") == "true",
        "$line: KUBERNETES_MEMORY_LIMIT should be ignored and the heap a quarter: ${resources.output("memory")}")
    check(tuned in (0.70 * 1024 * 1024 * 1024).toLong()..(0.76 * 1024 * 1024 * 1024).toLong(), "$line: the JAVA_TOOL_OPTIONS of the maven block should give 75 %: $tuned")
    testedOn(pitfalls, "| `KUBERNETES_MEMORY_LIMIT` in a job", line)
}

// ---------------------------------------------------------------- glab

fun glab(): Path {
    val os = if (System.getProperty("os.name").startsWith("Mac")) "darwin" else "linux"
    val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "amd64"
    val home = cache.resolve("glab-$glabVersion-${os}_$arch")
    val binary = home.resolve("bin/glab")
    if (binary.exists()) return binary
    val name = "glab_${glabVersion}_${os}_$arch.tar.gz"
    val url = "https://gitlab.com/api/v4/projects/gitlab-org%2Fcli/packages/generic/glab/${glabVersion.replace(".", "%2E")}/${name.replace(".", "%2E")}"
    Files.createDirectories(cache)
    val archive = cache.resolve(name)
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(archive))
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)))
    if (sha != glabSha256["${os}_$arch"]) throw IOException("Wrong SHA-256 for $name: $sha")
    Files.createDirectories(home)
    val unpacked = exec(home, listOf("tar", "xzf", archive.toString()))
    if (unpacked.exit != 0 || !binary.exists()) throw IOException("Cannot unpack $name: ${unpacked.tail()}")
    return binary
}

fun glabCommands(gl: GitLab) {
    val line = "GitLab ${gl.line}"
    val binary = glab().toString()
    val host = gl.base.removePrefix("http://")
    val config = Files.createDirectories(work.resolve("glab-${gl.line}"))
    val environment = mapOf("GLAB_CONFIG_DIR" to config.toString(), "NO_COLOR" to "1", "GITLAB_TOKEN" to token, "GITLAB_HOST" to host, "GLAB_CHECK_UPDATE" to "false")
    val skill = flat(read(testSkill))
    fun glab(dir: Path, vararg arguments: String): Result = exec(dir, listOf(binary) + arguments, environment = environment)
    fun git(dir: Path, vararg arguments: String): Result = exec(dir, listOf("git") + arguments, environment = mapOf("GIT_TERMINAL_PROMPT" to "0"))
    fun named(command: String) = check(command in skill, "gitlab-ci-test should name: $command")

    glab(config, "config", "set", "--host", host, "api_protocol", "http")
    glab(config, "config", "set", "--host", host, "token", token)
    val version = glab(config, "api", "version")
    check(gl.line in version.output, "$line: glab api version should answer: ${version.tail()}")
    named("glab api version")
    val login = glab(config, "auth", "login", "--help").output
    check("--hostname" in login, "glab auth login should have --hostname")
    named("glab auth login --hostname gitlab.example.com")
    named("glab config set --host gitlab.example.com api_protocol http")

    val project = gl.project("scratch")
    gl.commit(project, "main", mapOf(
        "ci/base.yml" to ".java:\n  image: eclipse-temurin:25-jdk\n  script: [echo base]\n",
        ".gitlab-ci.yml" to "include: ci/base.yml\nverify:\n  extends: .java\n  tags: [shell]\n",
    ))
    val clone = work.resolve("clone-${gl.line}")
    check(git(work, "clone", "-q", "http://root:$token@$host/root/scratch.git", clone.toString()).exit == 0, "$line: the clone should work")
    git(clone, "config", "user.email", "probe@example.com")
    git(clone, "config", "user.name", "probe")

    // lint, dry run and the jobs
    clone.resolve(".gitlab-ci.yml").writeText(y("""
        include: ci/base.yml
        a:
          script: echo a
          rules:
            - if: §CI_COMMIT_BRANCH == "nope"
        verify:
          extends: .java
          tags: [shell]
          needs: [a]
    """))
    val plain = glab(clone, "ci", "lint")
    val dry = glab(clone, "ci", "lint", "--dry-run", "--ref", "main")
    check(plain.exit == 0 && "CI/CD YAML is valid" in plain.output && dry.exit == 1 && "does not exist in the pipeline" in dry.output,
        "$line: glab ci lint should pass and the dry run fail with 1: ${plain.tail()} / ${dry.tail()}")
    named("glab ci lint --dry-run --ref \"\$(git branch --show-current)\"")
    clone.resolve(".gitlab-ci.yml").writeText("include: ci/base.yml\nverify:\n  extends: .java\n  tags: [shell]\n")
    clone.resolve("ci/base.yml").writeText(".java:\n  image: eclipse-temurin:21-jdk\n  script: [echo local-change]\n")
    val compiled = glab(clone, "ci", "config", "compile")
    check("eclipse-temurin:25-jdk" in compiled.output && "local-change" !in compiled.output, "$line: compile should read the include from the server: ${compiled.tail()}")
    git(clone, "checkout", "ci/base.yml")
    named("glab ci config compile")
    val script = glab(clone, "ci", "config", "compile", "--job", "verify")
    check("echo base" in script.output, "$line: compile --job should print the script: ${script.tail()}")
    named("glab ci config compile --job verify")
    val includeJobs = glab(clone, "ci", "lint", "--include-jobs")
    val apiJobs = glab(clone, "api", "-X", "POST", "projects/:id/ci/lint", "-F", "content=@.gitlab-ci.yml", "-F", "dry_run=true", "-F", "ref=main", "-F", "include_jobs=true", "--jq", ".jobs[] | .name + \" \" + .stage")
    check("verify" !in includeJobs.output.substringAfter("Validating") && apiJobs.output.trim().lines().contains("verify test"),
        "$line: only the API call should list the jobs: ${includeJobs.tail()} / ${apiJobs.tail()}")
    named("glab api -X POST \"projects/:id/ci/lint\" -F \"content=@.gitlab-ci.yml\" -F dry_run=true -F ref=main -F include_jobs=true --jq '.jobs[] | .name + \" \" + .stage'")

    // the scratch branch with a draft merge request
    git(clone, "switch", "-q", "-c", "ci/try-cache")
    clone.resolve(".gitlab-ci.yml").writeText(block("workflow") + "include: ci/base.yml\nverify:\n  extends: .java\n  tags: [shell]\n  script: [echo verify-log, exit 3]\n")
    git(clone, "commit", "-qam", "Try the Maven cache")
    // A push with -o merge_request.create sometimes starts the branch pipeline before the merge request exists, and
    // then runs two: push the branch without a pipeline, and open the merge request, which starts one.
    val pushed = git(clone, "push", "-o", "ci.skip", "origin", "ci/try-cache")
    named("git push -o ci.skip origin ci/try-cache")
    val opened = glab(clone, "mr", "create", "--draft", "--fill", "--push=false", "--target-branch", "main", "--yes")
    named("glab mr create --draft --fill --push=false --target-branch main --yes")
    val requests = gl.get("/projects/$project/merge_requests?state=opened").second
    check(pushed.exit == 0 && opened.exit == 0 && requests.size() == 1 && requests[0].path("draft").asBoolean(),
        "$line: the push and glab mr create should open a draft merge request: ${pushed.tail()} / ${opened.tail()}")
    Thread.sleep(5000)
    val waited = glab(clone, "ci", "status", "--wait", "--compact")
    check(waited.exit == 1 && "failed" in waited.output, "$line: glab ci status --wait should exit with 1 on a failed pipeline: ${waited.exit} ${waited.tail()}")
    named("glab ci status --wait --compact")
    val listed = glab(clone, "ci", "list", "--source", "merge_request_event")
    check("ci/try-cache" in listed.output || "refs/merge-requests" in listed.output, "$line: glab ci list --source should show the merge request pipeline: ${listed.tail()}")
    named("glab ci list --source merge_request_event")
    fun scratchPipelines() = gl.pipelines(project).filter { it.path("ref").asText().let { ref -> ref == "ci/try-cache" || ref.startsWith("refs/merge-requests/") } }
    val pipelines = scratchPipelines()
    check(pipelines.filter { it.path("status").asText() != "skipped" }.map { it.path("source").asText() } == listOf("merge_request_event"),
        "$line: one merge request pipeline for the new branch: ${pipelines.map { it.path("source").asText() + " " + it.path("status").asText() }}")
    val traced = glab(clone, "ci", "trace", "verify", "-b", "ci/try-cache")
    val tracedDefault = if ("verify-log" in traced.output) traced else glab(clone, "ci", "trace", "verify")
    check("verify-log" in tracedDefault.output, "$line: glab ci trace should print the log of the job: ${tracedDefault.tail()}")
    named("glab ci trace verify")

    clone.resolve(".gitlab-ci.yml").writeText(block("workflow") + y("""
        deploy:
          tags: [shell]
          script: echo deploy
          rules:
            - when: manual
        after:
          stage: deploy
          tags: [shell]
          script: echo after
    """))
    git(clone, "commit", "-qam", "manual")
    val before = scratchPipelines().map { it.path("id").asLong() }.toSet()
    git(clone, "push", "-q", "origin", "ci/try-cache")
    Thread.sleep(5000)
    val added = scratchPipelines().filter { it.path("id").asLong() !in before }.map { it.path("source").asText() }
    check(added == listOf("merge_request_event"), "$line: one pipeline for a push to a branch with a merge request: $added")
    val manual = glab(clone, "ci", "status", "--wait", "--fail-on-manual", "blocking")
    check(manual.exit == 1, "$line: --fail-on-manual blocking should exit with 1: ${manual.exit} ${manual.tail()}")
    named("glab ci status --wait --fail-on-manual blocking")

    clone.resolve(".gitlab-ci.yml").writeText(block("pipeline-inputs").replace("---\n", "---\ndefault:\n  tags: [shell]\n").replace("./deploy.sh", "echo"))
    git(clone, "commit", "-qam", "inputs")
    git(clone, "push", "-q", "-o", "ci.skip", "origin", "ci/try-cache")
    Thread.sleep(5000)
    val skipped = gl.pipelines(project).firstOrNull()
    check(skipped?.path("status")?.asText() == "skipped", "$line: ci.skip should record a skipped pipeline: ${skipped?.path("status")}")
    named("git push -o ci.skip")
    val run = glab(clone, "ci", "run", "-b", "ci/try-cache", "--input", "environment:staging")
    check(run.exit == 0 && "Created pipeline" in run.output, "$line: glab ci run with an input should start a pipeline: ${run.tail()}")
    named("glab ci run -b ci/try-cache --input environment:staging")
    val typed = glab(clone, "ci", "run", "-b", "ci/try-cache", "--input", "environment:production", "--input", "skip-tests:bool(true)")
    val typedLog = Regex("pipelines/(\\d+)").find(typed.output)?.groupValues?.get(1)?.toLong()?.let { id -> gl.finish(project, id); gl.log(project, gl.job(project, id, "deploy")) }.orEmpty()
    check("$ echo production true" in typedLog, "$line: the typed inputs of patterns.md should reach the job: ${typed.tail()} ${typedLog.takeLast(300)}")
    check("`glab ci run -b main --input environment:production --input 'skip-tests:bool(true)'`" in read(patterns), "patterns.md should name the probed glab ci run")

    // component project testing itself
    val components = gl.project("components")
    val componentSha = gl.commit(components, "main", mapOf(
        "templates/hello.yml" to "spec:\n  inputs:\n    who:\n      default: world\n---\nhello:\n  tags: [shell]\n  script: echo hello \$[[ inputs.who ]]\n",
        ".gitlab-ci.yml" to "include:\n  - component: \$CI_SERVER_FQDN/\$CI_PROJECT_PATH/hello@\$CI_COMMIT_SHA\n    inputs:\n      who: tests\n",
    ))
    val self = gl.pipelinesOf(components, componentSha).firstOrNull()?.let { gl.finish(components, it.path("id").asLong()) }
    val selfLog = self?.let { gl.log(components, gl.job(components, it.path("id").asLong(), "hello")) }.orEmpty()
    check("hello tests" in selfLog, "$line: a component project should test itself at its commit: ${self?.path("status")}")
    named("component: \$CI_SERVER_FQDN/\$CI_PROJECT_PATH/<name>@\$CI_COMMIT_SHA")

    // clean up
    val closed = glab(clone, "mr", "close", "ci/try-cache")
    check(closed.exit == 0 && gl.get("/projects/$project/merge_requests?state=opened").second.size() == 0, "$line: glab mr close should close the merge request: ${closed.tail()}")
    named("glab mr close ci/try-cache")
    val deleted = git(clone, "push", "origin", "--delete", "ci/try-cache")
    check(deleted.exit == 0, "$line: the scratch branch should be deleted: ${deleted.tail()}")
    named("git push origin --delete ci/try-cache")
    val id = gl.pipelines(project).first().path("id").asLong()
    val removed = glab(clone, "ci", "delete", id.toString())
    check(removed.exit == 0 && gl.get("/projects/$project/pipelines/$id").first == 404, "$line: glab ci delete should delete the pipeline: ${removed.tail()}")
    named("glab ci delete <pipeline-id>")
}

// ---------------------------------------------------------------- sources

fun sources() {
    fun doc(path: String) = get("https://gitlab.com/gitlab-org/gitlab/-/raw/$docsRef/doc/$path")
    val components = doc("ci/components/_index.md")
    check(Regex("\\[Made generally available\\]\\([^)]*\\) in GitLab 17\\.0").containsMatchIn(components), "The docs should say that components are generally available in 17.0")
    val inputs = doc("ci/inputs/_index.md")
    check(Regex("### For a pipeline\\s+\\{\\{< history >\\}\\}\\s+- \\[Introduced\\]\\([^)]*\\) in GitLab 17\\.11").containsMatchIn(inputs), "The docs should say that pipeline inputs came in 17.11")
    val skill = read(codeSkill)
    check("| Parts shared by projects | `include: project` with `ref:` a tag and `spec:inputs` | CI/CD components and the catalog when many teams need versions and docs | 17.0 |" in skill, "gitlab-ci-code should date components 17.0")
    check("| Pipeline variables only on GitLab before 17.11 | 17.11 |" in skill, "gitlab-ci-code should date pipeline inputs 17.11")
    val kubernetes = get("https://gitlab.com/gitlab-org/gitlab-runner/-/raw/v18.11.4/docs/executors/kubernetes/_index.md")
    check("If the service environment includes `HEALTHCHECK_TCP_PORT`, GitLab Runner waits until the service" in kubernetes, "The runner docs should describe HEALTHCHECK_TCP_PORT")
    check("When the cache is used with the Kubernetes executor, a volume called `/cache` is mounted on the pod" in flat(kubernetes), "The runner docs should describe /cache")
    check("You cannot use several services that use the same port" in kubernetes, "The runner docs should forbid two services on one port")
    for ((name, value) in mapOf("cache:key:files" to "A maximum of two files can be specified")) {
        check(value in flat(doc("ci/yaml/_index.md")), "The YAML reference should say for $name: $value")
    }
    val latest = Regex("\"tag_name\":\"v([0-9.]+)\"").find(get("https://gitlab.com/api/v4/projects/gitlab-org%2Fcli/releases?per_page=1"))?.groupValues?.get(1)
    if (latest != null && latest != glabVersion) notes += "glab $latest is out, the check uses $glabVersion"
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/gitlab-ci")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "example.com" in it }?.let { urls += it } }
    for (url in urls) {
        val response = send(url.substringBefore('#'))
        check(response.statusCode() == 200, "The link does not answer (${response.statusCode()}): $url")
        val anchor = url.substringAfter('#', "")
        if (anchor.isNotEmpty() && response.statusCode() == 200) check(Regex("id=\"?${Regex.escape(anchor)}[\"\\s>]").containsMatchIn(response.body()), "The anchor is missing: $url")
    }
}

// ---------------------------------------------------------------- helpers

fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

fun status(url: String): Int = try {
    http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
} catch (e: IOException) {
    -1
}

fun get(url: String): String {
    val response = send(url)
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

val tested = mutableMapOf<Pair<Path, String>, MutableSet<String>>()

fun testedOn(file: Path, text: String, vararg where: String) {
    tested.getOrPut(file to text) { mutableSetOf() } += where
}

/** Each row of a pitfalls.md must have been probed, and its last cell must list where; with [partial], at least where it ran. */
fun compareTestedOn(file: Path, partial: Boolean) {
    val rows = read(file).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { it.first == file && row.startsWith(it.second) }
        check(keys.size == 1, "$file: no probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        val cell = last.split(Regex(",\\s*")).toSet()
        val probed = tested.getValue(keys[0])
        check(if (partial) cell.containsAll(probed) else cell == probed, "$file, ${keys[0].second}: the last cell should be ${probed.sorted().joinToString(", ")}, not $last")
    }
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun exec(dir: Path, command: List<String>, environment: Map<String, String> = emptyMap(), minutes: Long = 15): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment().putAll(environment)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(minutes, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after $minutes minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

/** Runs [probe] and records an exception as a problem, so that one broken probe does not hide the others. */
fun probe(name: String, probe: () -> Unit) {
    try {
        probe()
    } catch (e: Exception) {
        problems += "$name: ${e::class.simpleName}: ${e.message?.take(1500)}"
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25.")
    exitProcess(2)
}
engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
    ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
work = Files.createTempDirectory("verify-gitlab-ci")
val selected = System.getenv("VERIFY_GITLAB_LINES")?.split(',')?.map(String::trim)?.toSet()
try {
    if (engine("network", "inspect", network).exit != 0) engine("network", "create", network)
    probe("sources", ::sources)
    probe("links", ::links)
    val architecture = startK3s()
    for (line in lines.filter { selected == null || it.name in selected }) {
        val started = System.nanoTime()
        val gl = try {
            GitLab(startGitLab(line), line.name).also { startRunner(line, it, architecture) }
        } catch (e: Exception) {
            problems += "GitLab ${line.name} does not start: ${e.message?.take(1500)}"
            stop("$network-runner")
            stop("$network-gitlab")
            continue
        }
        println("GitLab ${line.name} ready after ${TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)} s")
        probe("GitLab ${line.name} templates") { templates(gl) }
        probe("GitLab ${line.name} blocks") { lintBlocks(gl) }
        probe("GitLab ${line.name} pipeline creation") { pipelineCreation(gl) }
        probe("GitLab ${line.name} shell") { shell(gl) }
        probe("GitLab ${line.name} kubernetes") { kubernetes(gl) }
        probe("GitLab ${line.name} glab") { glabCommands(gl) }
        stop("$network-runner")
        stop("$network-gitlab")
    }
} finally {
    for (name in listOf("runner", "gitlab", "k3s")) stop("$network-$name")
}
compareTestedOn(pitfalls, partial = selected != null)
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
