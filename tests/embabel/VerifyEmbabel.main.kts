#!/usr/bin/env kotlin
/*
 * Checks the embabel plugin. Run from the repository root with JDK 25:
 * kotlin tests/embabel/VerifyEmbabel.main.kts
 *
 * It reads the Embabel, Spring AI and Spring Boot POMs for the version tables and the dates, and the Embabel JARs and
 * their configuration metadata for the classes, methods, properties, annotation defaults and the model catalog that the
 * skills name, and the Embabel guide for what the skills say about it. It builds Kotlin projects with Maven and runs them
 * on Embabel 1.5.6 and Spring Boot 4.1.1: a probe for each pitfall, with planning tests that mock the model, against a
 * local server that answers like the OpenAI API through the openai-custom and the OpenAI starters, and again on Spring
 * Boot 4.2.1 with Kotlin 2.4.21 and the Spring AI 2.1.1 BOM; the examples of patterns.md with their tests and an MCP
 * client over HTTP, and the same with the defaults that the pitfalls name. It checks every link, and the GitHub numbers
 * of the comparison when the GitHub API answers. It needs no Docker and no API key. Everything is cached in
 * $TMPDIR/verify-embabel, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.Locale
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val plugin: Path = Path.of("plugins/embabel")
val code: Path = plugin.resolve("skills/embabel-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val compareFile: Path = plugin.resolve("skills/embabel-or-spring-ai/SKILL.md")
val springAiPitfalls: Path = Path.of("plugins/spring-ai/skills/spring-ai-code/references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-embabel")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val embabel = "1.5.6"
val embabelPrevious = "1.5.5"
val embabelFirst = "1.0.0"
val boot = "4.1.1"
val boot42 = "4.2.1"
val springAi21 = "2.1.1"
val kotlin24 = "2.4.21"
val mavenVersion = "3.9.16"
val guide = "https://docs.embabel.com/embabel-agent/guide/$embabel/"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- POMs, JARs, metadata and the guide

fun embabelFile(artifact: String, version: String, type: String) = download("com/embabel/agent/$artifact/$version/$artifact-$version.$type")

fun entry(jar: Path, name: String): String? =
    ZipFile(jar.toFile()).use { zip -> zip.getEntry(name)?.let { String(zip.getInputStream(it).readAllBytes()) } }

fun javap(classpath: List<Path>, vararg arguments: String): String =
    exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", classpath.joinToString(java.io.File.pathSeparator)) + arguments).output

/** The version of a dependency in a POM. */
fun dependencyVersion(pom: String, artifact: String): String? =
    Regex("<artifactId>${Regex.escape(artifact)}</artifactId>\\s*<version>([^<]+)</version>").find(pom)?.groupValues?.get(1)

fun bootKotlin(bootVersion: String): String {
    val dependencies = read(download("org/springframework/boot/spring-boot-dependencies/$bootVersion/spring-boot-dependencies-$bootVersion.pom"))
    return Regex("<kotlin.version>([^<]+)<").find(dependencies)!!.groupValues[1]
}

/** The day Maven Central got the file, as the skills write dates. */
fun published(path: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
    val date = ZonedDateTime.parse(response.headers().firstValue("last-modified").orElseThrow(), DateTimeFormatter.RFC_1123_DATE_TIME)
    return date.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH))
}

fun versions() {
    val skill = read(codeFile)
    val compare = flat(read(compareFile))
    val patterns = read(patternsFile)
    for (version in listOf(embabel, embabelFirst)) {
        val pom = read(embabelFile("embabel-agent-api", version, "pom"))
        val bootVersion = dependencyVersion(pom, "spring-boot-starter")!!
        val ai = dependencyVersion(pom, "spring-ai-client-chat")!!
        val kotlin = dependencyVersion(pom, "kotlin-stdlib")!!
        val row = "| $version | ${bootVersion.substringBeforeLast('.')} | $ai | $kotlin | ${bootKotlin(bootVersion)} |"
        check(row in skill, "embabel-code: the versions table should have $row")
        if (version == embabel) {
            check(bootVersion == boot, "Embabel $embabel is built on Spring Boot $bootVersion, the builds use $boot")
            check("depends on Spring AI $ai" in compare && "$ai for Embabel $embabel" in flat(patterns) && "on Spring AI $ai," in compare, "The skills should say that Embabel $embabel uses Spring AI $ai")
            check("${bootKotlin(boot)} for Spring Boot 4.1" in flat(patterns), "patterns.md should name Kotlin ${bootKotlin(boot)} of Spring Boot 4.1")
            check("tools.jackson.module" in pom, "Embabel $embabel should use Jackson 3")
        } else {
            check("com.fasterxml.jackson.module" in pom && ai.startsWith("1.") && bootVersion.startsWith("3."), "Embabel $version should be on Spring Boot 3, Spring AI 1 and Jackson 2")
        }
    }
    check("Embabel 1.5 is Embabel 1.0 moved to Spring Boot 4, Spring AI 2 and Jackson 3" in flat(skill), "embabel-code should say what 1.5 changed")
    // the BOM manages no Spring artifacts, and not openai-custom
    val bom = read(embabelFile("embabel-agent-dependencies", embabel, "pom"))
    val managed = Regex("<groupId>([^<]+)</groupId>\\s*<artifactId>([^<]+)</artifactId>").findAll(bom.substringAfter("<dependencyManagement>")).map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toSet()
    check(managed.any { it.startsWith("com.embabel.") } && managed.none { it.startsWith("org.springframework") } && "<scope>import</scope>" !in bom && "not those of Spring AI or Spring Boot" in flat(patterns), "The BOM should manage no Spring artifacts: ${managed.filter { it.startsWith("org.springframework") }}")
    check("com.embabel.agent:embabel-agent-starter-openai" in managed && "com.embabel.agent:embabel-agent-starter-openai-custom" !in managed, "The BOM should manage the OpenAI starter but not openai-custom")
    embabelFile("embabel-agent-starter-openai-custom", embabel, "pom")
    check("<organization>\\s*<name>Embabel Pty Ltd</name>".toRegex().containsMatchIn(bom) && "<name>Rod Johnson</name>" in bom, "The BOM should name Embabel Pty Ltd and Rod Johnson")
    // Spring AI 2.1 needs Spring Boot 4.2, and Broadcom owns it
    val ai21 = read(download("org/springframework/ai/spring-ai-model/$springAi21/spring-ai-model-$springAi21.pom"))
    val ai21Boot = Regex("<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot[a-z-]*</artifactId>\\s*<version>([^<]+)<").find(read(download("org/springframework/ai/spring-ai-autoconfigure-model-chat-client/$springAi21/spring-ai-autoconfigure-model-chat-client-$springAi21.pom")))?.groupValues?.get(1)
    check(ai21Boot?.startsWith("4.2.") == true && "Spring AI 2.1 needs Spring Boot 4.2" in compare, "Spring AI $springAi21 should be on Spring Boot 4.2: $ai21Boot")
    check("<name>Broadcom Inc.</name>" in ai21 && "Broadcom, the Spring team" in compare, "Spring AI should belong to Broadcom")
    // the Kotlin template pins 2.1.10
    val template = fetch("https://raw.githubusercontent.com/embabel/kotlin-agent-template/main/pom.xml").body()
    check("<kotlin.version>2.1.10</kotlin.version>" in template && "Kotlin template of Embabel pins 2.1.10" in flat(patterns), "The Kotlin template should pin Kotlin 2.1.10")
    // dates of the comparison
    val dates = mapOf(
        "org/springframework/ai/spring-ai-model/1.0.0/spring-ai-model-1.0.0.pom" to "1.0.0 on %s",
        "org/springframework/ai/spring-ai-model/1.1.0/spring-ai-model-1.1.0.pom" to "1.1.0 on %s",
        "org/springframework/ai/spring-ai-model/2.0.0/spring-ai-model-2.0.0.pom" to "2.0.0 on %s",
        "org/springframework/ai/spring-ai-model/2.1.0/spring-ai-model-2.1.0.pom" to "2.1.0 on %s",
        "org/springframework/ai/spring-ai-model/2.1.1/spring-ai-model-2.1.1.pom" to "2.1.1 and 2.0.4 on %s",
        "org/springframework/ai/spring-ai-model/2.0.4/spring-ai-model-2.0.4.pom" to "2.1.1 and 2.0.4 on %s",
        "com/embabel/agent/embabel-agent-api/1.0.0/embabel-agent-api-1.0.0.pom" to "1.0.0 on %s",
        "com/embabel/agent/embabel-agent-api/1.5.0/embabel-agent-api-1.5.0.pom" to "1.5.0 on %s",
        "com/embabel/agent/embabel-agent-api/$embabel/embabel-agent-api-$embabel.pom" to "$embabel on %s",
    )
    for ((path, text) in dates) {
        val expected = text.format(published(path))
        check(expected in compare, "embabel-or-spring-ai should say $expected")
    }
    check("1.5.1" in read(download("com/embabel/agent/embabel-agent-api/maven-metadata.xml")) && "six patch releases of 1.5 in four months" in compare, "The comparison should count the patch releases of 1.5")
    val first = published("com/embabel/agent/embabel-agent-api/1.5.1/embabel-agent-api-1.5.1.pom")
    check(first.endsWith("August 2026"), "Embabel 1.5.1 should be from August 2026: $first")
}

fun apis() {
    val api = embabelFile("embabel-agent-api", embabel, "jar")
    // createObject takes a Class, and the reified extension is in com.embabel.agent.api.common
    val operations = javap(listOf(api), "com.embabel.agent.api.common.PromptRunnerOperations", "com.embabel.agent.api.common.PromptRunner")
    check(" createObject(java.lang.String, java.lang.Class<T>)" in operations && Regex("createObject\\([^)]*KClass").find(operations) == null, "PromptRunner should take a Class and no KClass")
    check(" createObject(com.embabel.agent.api.common.PromptRunner, java.lang.String)" in javap(listOf(api), "com.embabel.agent.api.common.PromptRunnerKt"), "PromptRunnerKt should have the reified createObject")
    // the classes of the tests
    check(entry(api, "com/embabel/agent/test/unit/FakeOperationContext.class") != null, "FakeOperationContext should be in embabel-agent-api")
    check(entry(embabelFile("embabel-agent-test", embabel, "jar"), "com/embabel/agent/test/integration/EmbabelMockitoIntegrationTest.class") != null, "EmbabelMockitoIntegrationTest should be in embabel-agent-test")
    // @LlmTool.Param(required) is true by default, and Export has startingInputTypes
    check(Regex("boolean required\\(\\);[\\s\\S]*?AnnotationDefault:\\s*default_value: Z#\\d+\\s*true").containsMatchIn(javap(listOf(api), "-v", "com.embabel.agent.api.annotation.LlmTool\$Param")), "LlmTool.Param.required should default to true")
    check("java.lang.Class<?>[] startingInputTypes()" in javap(listOf(api), "com.embabel.agent.api.annotation.Export"), "Export should have startingInputTypes")
    // the retry
    val metadata = entry(api, "META-INF/spring-configuration-metadata.json")!!
    for ((name, value) in listOf("max-attempts" to "10", "fixed-backoff-millis" to "30")) {
        check(Regex("\"name\": ?\"embabel.agent.platform.llm-operations.data-binding.$name\"[^}]*\"defaultValue\": ?$value").containsMatchIn(metadata), "data-binding.$name should default to $value")
    }
    // the catalog: gpt-5 in 1.5.5, not in 1.5.6, and its constant deprecated
    val catalog = { version: String -> entry(embabelFile("embabel-agent-openai", version, "jar"), "models/openai-models.yml")!! }
    check("model_id: \"gpt-5\"" in catalog(embabelPrevious) && "model_id: \"gpt-5\"" !in catalog(embabel) && "model_id: \"gpt-5.4-mini\"" in catalog(embabel), "gpt-5 should be in the catalog of $embabelPrevious and not of $embabel")
    val gpt5 = javap(listOf(api), "-v", "com.embabel.agent.api.models.OpenAiModels").substringAfter("String GPT_5;", "").substringBefore("  public ")
    check("Deprecated: true" in gpt5, "OpenAiModels.GPT_5 should be deprecated in $embabel")
}

fun guideText() {
    val page = fetch(guide).body()
    val text = page.replace(Regex("<[^>]+>"), "").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#8217;", "'")
    check(Regex("base-url: https://api\\.groq\\.com/openai\\s*\\n").containsMatchIn(text), "The guide should have the Groq example without /v1")
    check(Regex("createObject\\([^()]*::class\\)").containsMatchIn(text), "The guide should have Kotlin examples with createObject(..., X::class)")
    check("Streamable HTTP transport by default" in flat(text), "The guide should say that Streamable HTTP is the default")
    check("@ApiStatus.Experimental" in text, "The guide should name @ApiStatus.Experimental")
    // the status of the modules, the last cell of each row of the module tables
    val modules = page.substringAfter("id=\"module-directory\"").substringBefore("id=\"experimental-apis\"")
    val rows = modules.split("<tr").map { row -> Regex("<td[^>]*>(.*?)</td>", RegexOption.DOT_MATCHES_ALL).findAll(row).map { it.groupValues[1].replace(Regex("<[^>]+>"), "").trim() }.toList() }.filter { it.size >= 2 }
    fun status(module: String): String? = rows.firstOrNull { it[0] == module }?.last()
    for ((module, expected) in listOf("embabel-agent-api" to "Stable", "embabel-agent-starter-openai" to "Stable", "embabel-agent-a2a" to "Incubating", "embabel-agent-starter-byok" to "Incubating")) {
        check(status(module) == expected, "The guide should mark $module $expected: ${status(module)}")
    }
    for (anchor in listOf("reference.planners__utility", "reference.planners__supervisor", "reference.cost-tracking", "reference.tools__tool-groups", "reference.integrations__a2a")) {
        check(Regex("id=\"?${Regex.escape(anchor)}[\"\\s>]").containsMatchIn(page), "The guide should have the section $anchor")
    }
}

/** The GitHub numbers of the comparison, which only grow. */
fun github() {
    val compare = flat(read(compareFile))
    check("GitHub on 26 December 2026 |" in compare, "The comparison should date its GitHub numbers")
    for (repo in listOf("spring-projects/spring-ai", "embabel/embabel-agent")) {
        val response = http.send(HttpRequest.newBuilder(URI.create("https://api.github.com/repos/$repo")).header("Accept", "application/vnd.github+json").build(), HttpResponse.BodyHandlers.ofString())
        val contributors = http.send(HttpRequest.newBuilder(URI.create("https://api.github.com/repos/$repo/contributors?per_page=1")).build(), HttpResponse.BodyHandlers.discarding())
        if (response.statusCode() != 200 || contributors.statusCode() != 200) {
            notes += "GitHub answered ${response.statusCode()} for $repo: the stars and contributors were not checked"
            continue
        }
        val stars = Regex("\"stargazers_count\":\\s*(\\d+)").find(response.body())!!.groupValues[1].toInt()
        val created = Regex("\"created_at\":\\s*\"(\\d{4}-\\d{2})").find(response.body())!!.groupValues[1]
        val count = Regex("page=(\\d+)>; rel=\"last\"").find(contributors.headers().firstValue("link").orElse(""))?.groupValues?.get(1)?.toInt() ?: 0
        val row = Regex("(\\d+),(\\d{3}) stars, (\\d+) contributors, since (\\w+) (\\d{4})").findAll(compare).map { it.groupValues }.toList()
        val (statedStars, statedContributors, month) = if (repo.startsWith("spring")) row[0].let { Triple("${it[1]}${it[2]}".toInt(), it[3].toInt(), "${it[4]} ${it[5]}") } else row[1].let { Triple("${it[1]}${it[2]}".toInt(), it[3].toInt(), "${it[4]} ${it[5]}") }
        check(stars >= statedStars && count >= statedContributors, "$repo has $stars stars and $count contributors, the comparison says $statedStars and $statedContributors")
        val since = java.time.YearMonth.parse(created).format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH))
        check(since == month, "$repo was created in $since, the comparison says $month")
    }
}

// ---------------------------------------------------------------- shared Kotlin code

val probesKt = """
package com.acme.shop

fun probe(name: String, value: Any?) = println("PROBE ${'$'}name: ${'$'}{value.toString().replace('\n', '|')}")

fun failure(e: Throwable): String =
    "${'$'}{e.javaClass.simpleName}: ${'$'}{e.message?.lines()?.first()}" + (e.cause?.let { " <- ${'$'}{it.javaClass.simpleName}: ${'$'}{it.message?.lines()?.first()}" } ?: "")

inline fun attempt(name: String, block: () -> Any?) {
    try {
        probe(name, block())
    } catch (e: Throwable) {
        probe(name, failure(e))
    }
}
""".trimStart()

val application = """
package com.acme.shop

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ShopApplication

fun main(args: Array<String>) {
    runApplication<ShopApplication>(*args)
}
""".trimStart()

val scriptedOpenAiKt = $$"""
package com.acme.shop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.json.BasicJsonParser

/** Answers like the OpenAI Chat Completions API at /v1/chat/completions with scripted replies, 404 elsewhere, and keeps each request. */
object ScriptedOpenAi {
    sealed interface Reply
    data class Text(val content: String) : Reply
    data class ToolCall(val name: String, val arguments: String) : Reply

    val script = ConcurrentLinkedDeque<Reply>()
    val requests = CopyOnWriteArrayList<Map<String, Any?>>()
    val paths = CopyOnWriteArrayList<String>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
        createContext("/") { exchange ->
            val body = String(exchange.requestBody.readAllBytes())
            paths.add("${exchange.requestMethod} ${exchange.requestURI.path}")
            if (exchange.requestURI.path != "/v1/chat/completions") {
                val error = '''{"error":{"message":"Unknown path","type":"invalid_request_error"}}'''.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(404, error.size.toLong())
                exchange.responseBody.use { it.write(error) }
                return@createContext
            }
            val request = BasicJsonParser().parseMap(body)
            requests.add(request)
            val stream = request["stream"].toString() == "true"
            val reply = script.pollFirst() ?: Text("no more replies")
            val bytes = (if (stream) sse(reply) else completion(reply)).toByteArray()
            exchange.responseHeaders.add("Content-Type", if (stream) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val baseUrl: String get() = "http://localhost:${server.address.port}"

    fun reset(vararg replies: Reply) {
        script.clear(); requests.clear(); paths.clear()
        script.addAll(replies)
    }

    @Suppress("UNCHECKED_CAST")
    fun messages(request: Map<String, Any?>): List<Map<String, Any?>> = request["messages"] as List<Map<String, Any?>>

    fun text(message: Map<String, Any?>): String = when (val content = message["content"]) {
        is String -> content
        is List<*> -> content.joinToString(" ") { (it as? Map<*, *>)?.get("text")?.toString().orEmpty() }
        else -> ""
    }

    @Suppress("UNCHECKED_CAST")
    fun tools(request: Map<String, Any?>): List<Map<String, Any?>> =
        (request["tools"] as List<Map<String, Any?>>?).orEmpty().map { it["function"] as Map<String, Any?> }

    private fun quote(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun toolCalls(call: ToolCall, index: Boolean) =
        '''[{${if (index) "\"index\":0," else ""}"id":"call_${System.nanoTime()}","type":"function","function":{"name":"${call.name}","arguments":${quote(call.arguments)}}}]'''

    private fun completion(reply: Reply): String {
        val message = when (reply) {
            is ToolCall -> '''{"role":"assistant","content":null,"tool_calls":${toolCalls(reply, false)}}'''
            is Text -> '''{"role":"assistant","content":${quote(reply.content)}}'''
        }
        val finish = if (reply is ToolCall) "tool_calls" else "stop"
        return '''{"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"message":$message,"finish_reason":"$finish"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}'''
    }

    private fun chunk(delta: String, finish: String?) =
        '''data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]}''' + "\n\n"

    private fun sse(reply: Reply): String = buildString {
        when (reply) {
            is ToolCall -> {
                append(chunk('''{"role":"assistant","tool_calls":${toolCalls(reply, true)}}''', null))
                append(chunk("{}", "tool_calls"))
            }
            is Text -> {
                append(chunk('''{"role":"assistant","content":${quote(reply.content)}}''', null))
                append(chunk("{}", "stop"))
            }
        }
        append("data: [DONE]\n\n")
    }
}
""".trimStart().replace("'''", "\"\"\"")

fun kotlinPlugin() = $$"""
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
  <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency></dependencies>
</plugin>"""

fun dependency(group: String, artifact: String, scope: String? = null, version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (version != null) "<version>$version</version>" else ""}${if (scope != null) "<scope>$scope</scope>" else ""}</dependency>"

val starter = dependency("com.embabel.agent", "embabel-agent-starter")
val embabelTest = dependency("com.embabel.agent", "embabel-agent-test", "test")
val bootTest = dependency("org.springframework.boot", "spring-boot-starter-test", "test")
val openAiCustom = dependency("com.embabel.agent", "embabel-agent-starter-openai-custom", version = embabel)

fun bom(group: String, artifact: String, version: String) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version><type>pom</type><scope>import</scope></dependency>"

fun pom(dependencies: List<String>, parent: String = boot, boms: List<String> = emptyList()) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$parent</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>21</java.version></properties>
  <dependencyManagement><dependencies>
    ${(boms + bom("com.embabel.agent", "embabel-agent-dependencies", embabel)).joinToString("\n    ")}
  </dependencies></dependencyManagement>
  <dependencies>
    ${dependencies.joinToString("\n    ")}
  </dependencies>
  <build>
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <testSourceDirectory>src/test/kotlin</testSourceDirectory>
    <plugins>${kotlinPlugin()}</plugins>
  </build>
</project>
""".trimStart()

fun probeResults(result: Result): Map<String, String> =
    Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

fun build(name: String, files: Map<String, String>): Pair<Result, Map<String, String>> {
    val result = exec(project(name, files), mvn("test"))
    return result to probeResults(result)
}

/** The patterns.md block that starts with the marker, without the marker line. */
fun pattern(name: String, language: String = "kotlin"): String {
    val marker = when (language) {
        "xml" -> "<!-- embabel: $name -->"
        "yaml", "properties" -> "# embabel: $name"
        else -> "// embabel: $name"
    }
    return code(read(patternsFile), marker, language)
}

fun required(schema: String?): List<String>? =
    Regex("required=\\[([^\\]]*)]").find(schema ?: "")?.groupValues?.get(1)?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.sorted()

// ---------------------------------------------------------------- planning

val agentsKt = """
package com.acme.shop

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.State
import com.embabel.agent.api.common.OperationContext
import com.embabel.common.ai.model.LlmOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

// a nullable parameter
data class Order(val id: String)
data class Checked(val id: String)
data class Shipped(val id: String, val note: String)
data class Note(val text: String)

@Agent(description = "Ships an order")
class ShippingAgent {
    @Action
    fun check(order: Order): Checked = Checked(order.id)

    @AchievesGoal(description = "The order is shipped")
    @Action
    fun ship(checked: Checked, note: Note?): Shipped = Shipped(checked.id, note?.text ?: "no note")
}

// suspend
data class SOrder(val id: String)
data class SChecked(val id: String)
data class SShipped(val id: String)

@Agent(description = "Ships an order with a suspend action")
class SuspendAgent {
    @Action
    suspend fun check(order: SOrder): SChecked {
        delay(1)
        return SChecked(order.id)
    }

    @AchievesGoal(description = "The order is shipped")
    @Action
    fun ship(checked: SChecked): SShipped = SShipped(checked.id)
}

// runBlocking inside a plain action
data class BOrder(val id: String)
data class BShipped(val id: String)

@Agent(description = "Ships an order with runBlocking inside")
class BridgeAgent {
    @AchievesGoal(description = "The order is shipped")
    @Action
    fun ship(order: BOrder): BShipped = runBlocking {
        delay(1)
        BShipped(order.id)
    }
}

// internal
data class IOrder(val id: String)
data class IShipped(val id: String)

@Agent(description = "Ships an order with an internal action")
class InternalAgent {
    @AchievesGoal(description = "The order is shipped")
    @Action
    internal fun ship(order: IOrder): IShipped = IShipped(order.id)
}

// a default value on an action parameter
data class DOrder(val id: String)
data class DShipped(val id: String, val priority: Int)

@Agent(description = "Ships an order with a priority")
class DefaultAgent {
    @AchievesGoal(description = "The order is shipped")
    @Action
    fun ship(order: DOrder, priority: Int = 3): DShipped = DShipped(order.id, priority)
}

// a null return
data class NOrder(val id: String)
data class NChecked(val id: String)
data class NShipped(val id: String)

@Agent(description = "Ships an order that fails its check")
class NullAgent {
    @Action
    fun check(order: NOrder): NChecked? = null

    @AchievesGoal(description = "The order is shipped")
    @Action
    fun ship(checked: NChecked): NShipped = NShipped(checked.id)
}

// a nested state
data class Ticket(val text: String)
data class Resolved(val text: String)

@Agent(description = "Resolves a ticket through a state")
class StateAgent {
    @Action
    fun start(ticket: Ticket): Open = Open(ticket.text)

    @State
    data class Open(val text: String) {
        @AchievesGoal(description = "The ticket is resolved")
        @Action
        fun resolve(): Resolved = Resolved(text)
    }
}

// a model call
data class Question(val text: String)
data class Answer(val text: String, val confident: Boolean = false)

@Agent(description = "Answers a question")
class AnswerAgent {
    @AchievesGoal(description = "The question is answered")
    @Action
    fun answer(question: Question, context: OperationContext): Answer =
        context.ai().withDefaultLlm().createObject("Answer briefly: ${'$'}{question.text}", Answer::class.java)
}

/** Compiles the model choices of SKILL.md. */
fun choices(context: OperationContext) = listOf(
    context.ai().withLlm(LlmOptions.withModel("gpt-5.4-mini")),
    context.ai().withLlm(LlmOptions.withAutoLlm().withTemperature(0.2)),
)
""".trimStart()

val planningTestKt = """
package com.acme.shop

import com.embabel.agent.api.invocation.AgentInvocation
import com.embabel.agent.test.integration.EmbabelMockitoIntegrationTest
import org.junit.jupiter.api.Test

class PlanningTest : EmbabelMockitoIntegrationTest() {
    @Test
    fun probes() {
        val agents = agentPlatform.agents().filter { it.name.endsWith("Agent") }
        probe("actions", agents.associate { it.name to it.actions.map { a -> a.name.substringAfterLast('.') }.sorted() })
        probe("conditions", agents.associate { it.name to it.actions.map { a -> "${'$'}{a.name.substringAfterLast('.')}:${'$'}{a.preconditions.keys.sorted()}" }.sorted() })
        attempt("plain") { AgentInvocation.create<Shipped>(agentPlatform).invoke(Order("A-1")) }
        attempt("plainWithNote") { AgentInvocation.create<Shipped>(agentPlatform).invoke(mapOf("order" to Order("A-1"), "note" to Note("fragile"))) }
        attempt("suspend") { AgentInvocation.create<SShipped>(agentPlatform).invoke(SOrder("A-2")) }
        attempt("bridge") { AgentInvocation.create<BShipped>(agentPlatform).invoke(BOrder("A-7")) }
        attempt("internal") { AgentInvocation.create<IShipped>(agentPlatform).invoke(IOrder("A-3")) }
        attempt("default") { AgentInvocation.create<DShipped>(agentPlatform).invoke(DOrder("A-5")) }
        attempt("null") { AgentInvocation.create<NShipped>(agentPlatform).invoke(NOrder("A-6")) }
        attempt("null.run") { AgentInvocation.create<NShipped>(agentPlatform).run(NOrder("A-6")).status }
        attempt("null.result") { AgentInvocation.create<NShipped>(agentPlatform).run(NOrder("A-6")).resultOfType(NShipped::class.java) }
        attempt("state") { AgentInvocation.create<Resolved>(agentPlatform).invoke(Ticket("printer")) }
        whenCreateObject({ it.contains("Answer briefly") }, Answer::class.java).thenReturn(Answer("42", true))
        attempt("mocked") { AgentInvocation.create<Answer>(agentPlatform).invoke(Question("meaning of life")) }
    }
}
""".trimStart()

val innerStateKt = """
package com.acme.shop

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.State

data class Ticket(val text: String)
data class Resolved(val text: String)

@Agent(description = "Resolves a ticket through an inner state")
class InnerStateAgent {
    @Action
    fun start(ticket: Ticket): Open = Open(ticket.text)

    @State
    inner class Open(val text: String) {
        @AchievesGoal(description = "The ticket is resolved")
        @Action
        fun resolve(): Resolved = Resolved(text)
    }
}
""".trimStart()

val startTestKt = """
package com.acme.shop

import com.embabel.agent.test.integration.EmbabelMockitoIntegrationTest
import org.junit.jupiter.api.Test

class StartTest : EmbabelMockitoIntegrationTest() {
    @Test
    fun starts() {
        probe("started", agentPlatform.agents().size)
    }
}
""".trimStart()

val kClassKt = """
package com.acme.shop

import com.embabel.agent.api.common.OperationContext

data class Film(val title: String)

fun film(context: OperationContext): Film = context.ai().withDefaultLlm().createObject("A film", Film::class)
""".trimStart()

fun planning() {
    val pitfalls = read(pitfallsFile)
    val (result, p) = build("planning", mapOf(
        "pom.xml" to pom(listOf(starter, embabelTest, bootTest)),
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/main/kotlin/com/acme/shop/Agents.kt" to agentsKt,
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
        "src/test/kotlin/com/acme/shop/PlanningTest.kt" to planningTestKt,
    ))
    check(p.isNotEmpty(), "planning: no probe results: ${result.tail()}")
    val stuck = "NullPointerException: get(...) must not be null"
    // suspend
    check(p["actions"]?.contains("SuspendAgent=[check, check, ship]") == true && "DUPLICATE_ACTION_NAME: Agent 'SuspendAgent'" in result.output, "A suspend action should be registered twice and logged: ${p["actions"]}")
    check(p["conditions"]?.contains("it:kotlin.coroutines.Continuation") == true && p["suspend"] == stuck && "`$stuck`" in pitfalls, "A suspend action should need a Continuation and leave the plan stuck: ${p["suspend"]}")
    check(p["bridge"] == "BShipped(id=A-7)", "runBlocking inside an action should work: ${p["bridge"]}")
    testedOn("| A `suspend` action", "Agent")
    // a default value
    check(p["conditions"]?.contains("it:int") == true && p["default"] == "ClassNotFoundException: int", "A default value on an action parameter should need an int and fail: ${p["default"]}")
    testedOn("| A default value on an action parameter", "Agent")
    // null
    check(p["null"] == stuck && p["null.run"] == "STUCK" && p["null.result"] == "IllegalArgumentException: Cannot get result of process that is not completed: Status=STUCK", "A null return should leave the plan stuck: ${p["null"]} ${p["null.run"]} ${p["null.result"]}")
    testedOn("| An action that returns `null`", "Agent")
    // a nested state
    check(p["state"] == "Resolved(text=printer)", "A nested @State class should work: ${p["state"]}")
    // what works
    check(p["plain"] == "Shipped(id=A-1, note=no note)" && p["plainWithNote"] == "Shipped(id=A-1, note=fragile)", "A nullable parameter should be optional: ${p["plain"]} ${p["plainWithNote"]}")
    check(p["internal"] == "IShipped(id=A-3)" && p["actions"]?.contains("InternalAgent=[ship]") == true, "An internal action should work: ${p["internal"]}")
    check(p["mocked"] == "Answer(text=42, confident=true)", "whenCreateObject should answer the model call: ${p["mocked"]}")

    // an inner state class does not start
    val inner = exec(project("inner-state", mapOf(
        "pom.xml" to pom(listOf(starter, embabelTest, bootTest)),
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/main/kotlin/com/acme/shop/Agents.kt" to innerStateKt,
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
        "src/test/kotlin/com/acme/shop/StartTest.kt" to startTestKt,
    )), mvn("test"))
    val message = "@State class 'Open' is a non-static inner class"
    check(inner.exit != 0 && message in inner.output && "`$message`" in pitfalls, "An inner @State class should stop the start: ${inner.tail()}")
    testedOn("| An `inner class` with `@State`", "Startup", "Agent")

    // createObject with a KClass does not compile
    val kClass = exec(project("kclass", mapOf(
        "pom.xml" to pom(listOf(starter)),
        "src/main/kotlin/com/acme/shop/Film.kt" to kClassKt,
    )), mvn("compile"))
    check(kClass.exit != 0 && Regex("Film.kt:\\d+:\\d+ None of the following candidates is applicable").containsMatchIn(kClass.output), "createObject(prompt, Film::class) should not compile: ${kClass.tail()}")
    testedOn("| `createObject(prompt, Film::class)`", "Compile")
}

// ---------------------------------------------------------------- model calls and tools

val toolsKt = """
package com.acme.shop

import com.embabel.agent.api.annotation.LlmTool
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

@JvmInline
value class OrderId(val value: String)

class KotlinTools {
    @LlmTool(description = "Forecast")
    fun forecast(city: String, days: Int = 3): String = "${'$'}days days in ${'$'}city"

    @LlmTool(description = "Weather")
    fun weather(city: String, unit: String?): String = "sunny in ${'$'}city in ${'$'}{unit ?: "C"}"

    @LlmTool(description = "Optional unit")
    fun optionalUnit(city: String, unit: String? = null): String = "sunny in ${'$'}city in ${'$'}{unit ?: "C"}"

    @LlmTool(description = "Described")
    fun described(@LlmTool.Param(description = "Unit") unit: String = "C"): String = "unit ${'$'}unit"

    @LlmTool(description = "Described optional")
    fun describedOptional(@LlmTool.Param(description = "Unit", required = false) unit: String = "C"): String = "unit ${'$'}unit"

    @LlmTool(description = "Slow")
    suspend fun slow(city: String): String {
        delay(1)
        return "slow ${'$'}city"
    }

    @LlmTool(description = "Bridge")
    fun bridge(city: String): String = runBlocking {
        delay(1)
        "bridged ${'$'}city"
    }

    @LlmTool(description = "Lookup")
    internal fun lookup(id: String): String = "found ${'$'}id"

    @LlmTool(description = "Order")
    fun order(id: OrderId): String = "order ${'$'}{id.value}"
}

class SpringAiTools {
    @org.springframework.ai.tool.annotation.Tool(description = "Spring AI tool")
    fun springTool(city: String): String = "spring ${'$'}city"
}

data class Film(val title: String, val year: Int, val rating: Double? = null, val tags: List<String> = emptyList(), val director: String?)

data class ParamPerson(@jakarta.validation.constraints.NotBlank val name: String)

data class FieldPerson(@field:jakarta.validation.constraints.NotBlank val name: String)
""".trimStart()

fun customTest(name: String, properties: List<String>, baseUrlSuffix: String, body: String, imports: String = "") = $$"""
package com.acme.shop

import com.acme.shop.ScriptedOpenAi.Text
import com.acme.shop.ScriptedOpenAi.ToolCall
import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.createObject
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
$$imports

@SpringBootTest(properties = [
    "embabel.agent.platform.models.openai.custom.api-key=test-key",
    "embabel.agent.platform.models.openai.custom.models=test-model",
    "embabel.models.default-llm=test-model",
    $${properties.joinToString(",\n    ") { "\"$it\"" }}
])
class $$name {
    @Autowired
    lateinit var ai: Ai

    @Autowired
    lateinit var context: ApplicationContext

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("embabel.agent.platform.models.openai.custom.base-url") { ScriptedOpenAi.baseUrl + "$$baseUrlSuffix" }
        }
    }

$$body
}
""".trimStart()

val llmBody = $$"""
    fun toolCall(name: String, tool: String, arguments: String, tools: Any = KotlinTools()) {
        ScriptedOpenAi.reset(ToolCall(tool, arguments), Text("done"))
        attempt("$name.call") { ai.withDefaultLlm().withToolObject(tools).generateText("go") }
        val first = ScriptedOpenAi.requests.firstOrNull()
        probe("$name.tools", first?.let { r -> ScriptedOpenAi.tools(r).associate { it["name"] to (it["parameters"] as Map<*, *>?)?.get("required") } })
        probe("$name.result", ScriptedOpenAi.requests.getOrNull(1)?.let { r -> ScriptedOpenAi.messages(r).filter { it["role"] == "tool" }.map { ScriptedOpenAi.text(it) } })
        probe("$name.requests", ScriptedOpenAi.requests.size)
    }

    @Test
    fun probes() {
        probe("stack", "${KotlinVersion.CURRENT} ${org.springframework.ai.chat.client.ChatClient::class.java.protectionDomain.codeSource.location.path.substringAfterLast('/')}")
        toolCall("forecast", "forecast", '''{"city":"Paris"}''')
        toolCall("weather", "weather", '''{"city":"Paris"}''')
        toolCall("optionalUnit", "optionalUnit", '''{"city":"Paris"}''')
        toolCall("described", "described", "{}")
        toolCall("describedOptional", "describedOptional", "{}")
        toolCall("slow", "slow", '''{"city":"Paris"}''')
        toolCall("bridge", "bridge", '''{"city":"Paris"}''')
        toolCall("lookup", "lookup", '''{"id":"7"}''')
        toolCall("order", "order", '''{"id":"A-1"}''')
        toolCall("spring", "springTool", '''{"city":"Paris"}''', SpringAiTools())
        ScriptedOpenAi.reset(Text('''{"title":"Alien","year":1979}'''))
        attempt("film") { ai.withDefaultLlm().createObject<Film>("Give me a film") }
        probe("film.prompt", ScriptedOpenAi.requests.firstOrNull()?.let { r -> ScriptedOpenAi.messages(r).joinToString(" || ") { ScriptedOpenAi.text(it) } }?.replace(Regex("\\s+"), ""))
        for ((name, type) in listOf("param" to ParamPerson::class.java, "field" to FieldPerson::class.java)) {
            ScriptedOpenAi.reset(Text('''{"name":""}'''), Text('''{"name":"Ann"}'''))
            attempt("validation.$name") { ai.withDefaultLlm().createObject("Who?", type) }
            probe("validation.$name.requests", ScriptedOpenAi.requests.size)
        }
        probe("chatModels", context.getBeanNamesForType(org.springframework.ai.chat.model.ChatModel::class.java).toList())
        ScriptedOpenAi.reset(Text("plain spring ai"))
        attempt("chatClient") { context.getBean(org.springframework.ai.chat.client.ChatClient.Builder::class.java).build().prompt("hi").call().content() }
        probe("chatClient.requests", ScriptedOpenAi.requests.size)
    }
""".replace("'''", "\"\"\"")

fun retryBody(prefix: String) = $$"""
    @Test
    fun probes() {
        ScriptedOpenAi.reset(Text("hello"))
        attempt("$$prefix.call") { ai.withDefaultLlm().generateText("hi") }
        probe("$$prefix.paths", ScriptedOpenAi.paths)
    }
"""

fun customFiles(): Map<String, String> = mapOf(
    "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
    "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
    "src/test/kotlin/com/acme/shop/ScriptedOpenAi.kt" to scriptedOpenAiKt,
    "src/test/kotlin/com/acme/shop/Tools.kt" to toolsKt,
    "src/test/kotlin/com/acme/shop/LlmTest.kt" to customTest("LlmTest", emptyList(), "/v1", llmBody),
    "src/test/kotlin/com/acme/shop/NoV1Test.kt" to customTest("NoV1Test", listOf("embabel.agent.platform.models.openai.custom.max-attempts=2"), "", retryBody("noV1")),
    "src/test/kotlin/com/acme/shop/LimitedTest.kt" to customTest("LimitedTest", listOf("embabel.agent.platform.llm-operations.data-binding.max-attempts=2"), "", retryBody("limited")),
)

fun models() {
    val pitfalls = read(pitfallsFile)
    val (result, p) = build("custom", customFiles() + ("pom.xml" to pom(listOf(starter, openAiCustom, embabelTest, bootTest))))
    check(p.isNotEmpty(), "custom: no probe results: ${result.tail()}")
    check(p["stack"]?.startsWith("${bootKotlin(boot)} spring-ai-client-chat-2.0.3.jar") == true, "The custom probe should run on Kotlin ${bootKotlin(boot)} and Spring AI 2.0.3: ${p["stack"]}")
    val tools = p["forecast.tools"].orEmpty()
    fun requiredOf(tool: String): List<String>? {
        val match = Regex("\\b$tool=(null|\\[([^\\]]*)])").find(tools) ?: return null
        return match.groupValues[2].split(",").map { it.trim() }.filter { it.isNotEmpty() }.sorted()
    }
    // defaults are applied, internal keeps its name
    check(requiredOf("forecast") == listOf("city") && p["forecast.result"] == "[3 days in Paris]", "A default value on an @LlmTool parameter should be optional and applied: $tools ${p["forecast.result"]}")
    check(requiredOf("lookup") == listOf("id") && p["lookup.result"] == "[found 7]", "An internal @LlmTool function should keep its name: ${p["lookup.result"]}")
    check(p["spring.result"] == "[\"spring Paris\"]", "withToolObject should take Spring AI @Tool objects: ${p["spring.result"]}")
    // nullable without a default
    check(requiredOf("weather") == listOf("city", "unit") && requiredOf("optionalUnit") == listOf("city") && p["optionalUnit.result"] == "[sunny in Paris in C]", "A nullable @LlmTool parameter should be required without = null: $tools")
    testedOn("| A nullable `@LlmTool` parameter without a default value", "Custom")
    // @LlmTool.Param
    check(requiredOf("described") == listOf("unit") && p["described.result"] == "[unit C]" && requiredOf("describedOptional") == emptyList<String>(), "@LlmTool.Param(description) should make a defaulted parameter required, required = false optional: $tools ${p["described.result"]}")
    testedOn("| `@LlmTool.Param(description = ...)` on a parameter with a default value", "Custom")
    // suspend and value classes
    check(requiredOf("slow") == listOf("city") && p["slow.result"] == "[Tool invocation failed]" && p["bridge.result"] == "[bridged Paris]", "A suspend tool should fail, runBlocking inside should work: ${p["slow.result"]} ${p["bridge.result"]}")
    testedOn("| A `suspend` function with `@LlmTool`", "Custom")
    val valueFailure = "object of type java.lang.String is not an instance of com.acme.shop.OrderId"
    check(p["order.result"] == "[$valueFailure]" && "`$valueFailure`" in pitfalls, "A value class tool parameter should fail: ${p["order.result"]}")
    testedOn("| A value class parameter on an `@LlmTool` function", "Custom")
    // structured output
    check(p["film"] == "Film(title=Alien, year=1979, rating=null, tags=[], director=null)", "createObject<Film>() should apply the defaults: ${p["film"]}")
    val schema = p["film.prompt"].orEmpty()
    check("JSONSchema" in schema && "\"required\":[\"director\",\"tags\",\"title\",\"year\"]" in schema, "The schema should be in the prompt, without the nullable property with a default: $schema")
    // validation without @field:
    check(p["validation.param"] == "ParamPerson(name=)" && p["validation.param.requests"] == "1" && p["validation.field"] == "FieldPerson(name=Ann)" && p["validation.field.requests"] == "2", "Kotlin 2.3: @NotBlank without @field: should be ignored, with @field: ask again: ${p["validation.param"]} ${p["validation.field"]}")
    // Spring AI beans
    val noChatModel = "No qualifying bean of type 'org.springframework.ai.chat.model.ChatModel'"
    check(p["chatModels"] == "[]" && p["chatClient"]?.contains(noChatModel) == true && p["chatClient.requests"] == "0" && "`$noChatModel`" in pitfalls, "ChatClient.Builder should fail without a ChatModel bean: ${p["chatClient"]}")
    // base-url without /v1, and the retry
    val noV1 = p["noV1.paths"].orEmpty()
    check(p["noV1.call"]?.startsWith("NotFoundException: 404") == true && noV1 == List(10) { "POST /chat/completions" }.toString(), "A base-url without /v1 should get 404 ten times: ${p["noV1.call"]} $noV1")
    testedOn("| `base-url` of an OpenAI-compatible server without `/v1`", "Custom")
    check("maxAttempts=10, fixedBackoffMillis=30ms" in result.output && p["limited.paths"] == List(2) { "POST /chat/completions" }.toString(), "The retry should be 10 by default and limited by data-binding.max-attempts: ${p["limited.paths"]}")
    check("10 attempts, 30 ms apart" in pitfalls, "pitfalls.md should name the retry defaults")
    testedOn("| A failing model call with the default retry", "Custom")

    // Spring Boot 4.2, Kotlin 2.4 and the Spring AI 2.1 BOM
    val (newer, q) = build("custom-boot-4.2", customFiles() + ("pom.xml" to pom(listOf(starter, openAiCustom, embabelTest, bootTest), boot42, listOf(bom("org.springframework.ai", "spring-ai-bom", springAi21)))))
    check(q["stack"] == "$kotlin24 spring-ai-client-chat-$springAi21.jar", "The Boot 4.2 probe should run on Kotlin $kotlin24 and Spring AI $springAi21: ${q["stack"]} ${newer.tail()}")
    check(bootKotlin(boot42) == kotlin24, "Spring Boot $boot42 should have Kotlin $kotlin24")
    for (key in listOf("forecast.result", "weather.tools", "described.result", "slow.result", "bridge.result", "lookup.result", "order.result", "spring.result", "film", "validation.field")) {
        check(q[key] == p[key], "Boot 4.2: $key should be ${p[key]}, not ${q[key]}")
    }
    check(q["validation.param"] == "ParamPerson(name=Ann)" && q["validation.param.requests"] == "2", "Kotlin 2.4 should put @NotBlank on the field too: ${q["validation.param"]}")
    testedOn("| A Bean Validation annotation without `@field:`", "Custom", "Kotlin 2.4")
    check("parent, Kotlin 2.4.21 and the Spring AI 2.1.1 BOM passed the same tool and structured output probes" in flat(read(codeFile)) && "passed the tool and structured output probes of embabel-code on Spring Boot 4.2.1 with Spring AI 2.1.1" in flat(read(compareFile)), "The skills should say what ran on Spring Boot 4.2")
}

val openAiTestKt = $$"""
package com.acme.shop

import com.acme.shop.ScriptedOpenAi.Text
import com.embabel.agent.api.common.Ai
import com.embabel.common.ai.model.LlmOptions
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(properties = [
    "embabel.agent.platform.models.openai.api-key=test-key",
    "embabel.models.default-llm=gpt-5.4-mini",
    "embabel.agent.platform.llm-operations.data-binding.max-attempts=1",
    "spring.ai.openai.api-key=test-key",
])
class OpenAiTest {
    @Autowired
    lateinit var ai: Ai

    @Autowired
    lateinit var context: ApplicationContext

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("embabel.agent.platform.models.openai.base-url") { ScriptedOpenAi.baseUrl + "/v1" }
            registry.add("spring.ai.openai.base-url") { ScriptedOpenAi.baseUrl + "/v1" }
        }
    }

    @Test
    fun probes() {
        ScriptedOpenAi.reset(Text("default"))
        attempt("default") { ai.withDefaultLlm().generateText("hi") }
        probe("default.paths", ScriptedOpenAi.paths)
        ScriptedOpenAi.reset(Text("retired"))
        attempt("retired") { ai.withLlm(LlmOptions.withModel("gpt-5")).generateText("hi") }
        probe("retired.paths", ScriptedOpenAi.paths)
        probe("chatModels", context.getBeanNamesForType(ChatModel::class.java).toList())
        ScriptedOpenAi.reset(Text("plain spring ai"))
        attempt("chatClient") { context.getBean(ChatClient.Builder::class.java).build().prompt("hi").call().content() }
    }
}
"""

fun openAi() {
    val api = read(embabelFile("embabel-agent-api", embabel, "pom"))
    val ai = dependencyVersion(api, "spring-ai-client-chat")!!
    val (result, p) = build("openai", mapOf(
        "pom.xml" to pom(listOf(starter, dependency("com.embabel.agent", "embabel-agent-starter-openai"), dependency("org.springframework.ai", "spring-ai-starter-model-openai"), embabelTest, bootTest), boms = listOf(bom("org.springframework.ai", "spring-ai-bom", ai))),
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
        "src/test/kotlin/com/acme/shop/ScriptedOpenAi.kt" to scriptedOpenAiKt,
        "src/test/kotlin/com/acme/shop/OpenAiTest.kt" to openAiTestKt,
    ))
    check(p.isNotEmpty(), "openai: no probe results: ${result.tail()}")
    check(p["default.paths"] == "[POST /v1/responses]", "The OpenAI starter should send gpt-5.4-mini to the Responses API: ${p["default.paths"]}")
    check("`<base-url>/responses`" in read(patternsFile), "patterns.md should name the Responses API path")
    check(p["retired"]?.startsWith("NoSuitableModelException: No suitable model found for ByNameModelSelectionCriteria(name=gpt-5)") == true && p["retired.paths"] == "[]", "A removed model should fail without a request: ${p["retired"]} ${p["retired.paths"]}")
    testedOn("| A model that a patch release removed from the catalog", "OpenAI")
    check(p["chatModels"] == "[openAiChatModel]" && p["chatClient"] == "plain spring ai", "A Spring AI starter next to Embabel should give a working ChatClient: ${p["chatModels"]} ${p["chatClient"]}")
    testedOn("| Spring AI's `ChatClient.Builder` in an Embabel application", "Custom", "OpenAI")
}

// ---------------------------------------------------------------- the examples

val testOrdersKt = """
package com.acme.shop.support

import org.springframework.stereotype.Component

@Component
class TestOrders : OrderService {
    override fun status(customerId: String, orderId: String) = "shipped"
    override fun last(customerId: String, limit: Int) = listOf("A-1")
}
""".trimStart()

val mcpTestKt = $$"""
package com.acme.shop.support

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["embabel.agent.platform.models.openai.api-key=test-key"])
class McpTest {
    @LocalServerPort
    var port = 0

    fun post(body: String, session: String?): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
        session?.let { request.header("Mcp-Session-Id", it) }
        return HttpClient.newHttpClient().send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun probes() {
        val sse = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:$port/sse")).header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream())
        println("PROBE mcp.sse: ${sse.statusCode()}")
        sse.body().close()
        val init = post('''{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"probe","version":"1"}}}''', null)
        val session = init.headers().firstValue("Mcp-Session-Id").orElse(null)
        println("PROBE mcp.init: ${init.statusCode()}")
        post('''{"jsonrpc":"2.0","method":"notifications/initialized"}''', session)
        val tools = post('''{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}''', session)
        println("PROBE mcp.tools: ${Regex("\"name\":\"([^\"]+)\",\"description\"").findAll(tools.body()).map { it.groupValues[1] }.toList()}")
        println("PROBE mcp.input: ${Regex("\\{\"name\":\"answerSupportRequest\".*?\"required\":\\[[^\\]]*]").find(tools.body())?.value}")
    }
}
""".trimStart().replace("'''", "\"\"\"")

fun examplePom(): String {
    val dependencies = pattern("dependencies", "xml")
    val parent = Regex("<artifactId>spring-boot-starter-parent</artifactId>\\s*<version>([^<]+)<").find(dependencies)!!.groupValues[1]
    val bomVersion = Regex("<artifactId>embabel-agent-dependencies</artifactId>\\s*<version>([^<]+)<").find(dependencies)!!.groupValues[1]
    check(parent == boot && bomVersion == embabel, "patterns.md should name Spring Boot $boot and Embabel $embabel: $parent $bomVersion")
    val list = Regex("<dependency>.*?</dependency>", RegexOption.DOT_MATCHES_ALL).findAll(dependencies.substringAfter("</dependencyManagement>")).map { it.value.replace(Regex("\\s+"), "") }.toList()
    return pom(list, parent)
}

fun exampleFiles(): Map<String, String> = mapOf(
    "pom.xml" to examplePom(),
    "src/main/resources/application.yml" to pattern("configuration", "yaml"),
    "src/test/resources/application.properties" to pattern("test properties", "properties"),
    "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
    "src/main/kotlin/com/acme/shop/support/SupportAgent.kt" to pattern("agent"),
    "src/main/kotlin/com/acme/shop/support/SupportService.kt" to pattern("service"),
    "src/test/kotlin/com/acme/shop/support/SupportAgentTest.kt" to pattern("unit test"),
    "src/test/kotlin/com/acme/shop/support/SupportAgentIntegrationTest.kt" to pattern("integration test"),
    "src/test/kotlin/com/acme/shop/support/TestOrders.kt" to testOrdersKt,
    "src/test/kotlin/com/acme/shop/support/McpTest.kt" to mcpTestKt,
)

fun examples() {
    val pitfalls = read(pitfallsFile)
    // the Gradle block names the same artifacts as the Maven block
    val maven = Regex("<groupId>([^<]+)</groupId>\\s*<artifactId>([^<]+)</artifactId>").findAll(pattern("dependencies", "xml").substringAfter("</dependencyManagement>")).map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toSet()
    val gradle = Regex("\"([\\w.-]+:[\\w.-]+)(:[\\w.-]+)?\"").findAll(pattern("gradle")).map { it.groupValues[1] }.toSet() - "com.embabel.agent:embabel-agent-dependencies"
    check(maven == gradle && "embabel-agent-dependencies:$embabel" in pattern("gradle"), "The Gradle block should name the artifacts of the Maven block: $maven vs $gradle")
    // the openai-custom block uses the properties of the custom probe
    val custom = pattern("openai-custom", "yaml")
    check("custom:\n            base-url: https://api.groq.com/openai/v1" in custom && "api-key:" in custom && "models:" in custom && "default-llm:" in custom, "The openai-custom block should set base-url with /v1, api-key, models and default-llm")

    val (result, p) = build("examples", exampleFiles())
    check(result.exit == 0 && Regex("Tests run: 5, Failures: 0, Errors: 0, Skipped: 0").containsMatchIn(result.output), "The examples and their 5 tests should pass: ${result.tail()}")
    check(p["mcp.sse"] == "404" && p["mcp.init"] == "200", "With protocol STREAMABLE, MCP should be at /mcp only: ${p["mcp.sse"]} ${p["mcp.init"]}")
    val exported = p["mcp.tools"].orEmpty()
    check("answerSupportRequest" in exported && "_confirm" in exported && "submitFormAndResumeProcess" in exported, "The MCP server should publish the goal and the form tools: $exported")
    check(p["mcp.input"]?.contains("\"customerId\"") == true && p["mcp.input"]?.contains("\"required\":[\"customerId\",\"text\"]") == true, "The goal should take a SupportRequest: ${p["mcp.input"]}")

    // the defaults: no startingInputTypes, no protocol, no test key
    val defaults = exampleFiles().toMutableMap()
    defaults["src/main/kotlin/com/acme/shop/support/SupportAgent.kt"] = pattern("agent").replace(", startingInputTypes = [SupportRequest::class]", "")
    defaults["src/main/resources/application.yml"] = pattern("configuration", "yaml").substringBefore("spring:")
    defaults.remove("src/test/resources/application.properties")
    check(defaults.getValue("src/main/kotlin/com/acme/shop/support/SupportAgent.kt") != pattern("agent") && "protocol" !in defaults.getValue("src/main/resources/application.yml"), "The defaults project should drop startingInputTypes and the protocol")
    val dir = project("examples-defaults", defaults)
    val first = exec(dir, mvn("test", "-Dtest=McpTest,SupportAgentIntegrationTest", "-Dsurefire.failIfNoSpecifiedTests=false"))
    val q = probeResults(first)
    check(q["mcp.sse"] == "200" && q["mcp.init"] == "404", "Without protocol, MCP should be SSE at /sse and /mcp 404: ${q["mcp.sse"]} ${q["mcp.init"]} ${first.tail()}")
    testedOn("| No `spring.ai.mcp.server.protocol`", "MCP")
    check(first.exit != 0 && "OpenAI API key required" in first.output && "`OpenAI API key required`" in pitfalls, "EmbabelMockitoIntegrationTest without a key should fail: ${first.tail()}")
    testedOn("| `EmbabelMockitoIntegrationTest` with a model starter and no API key", "Examples")
    val second = probeResults(exec(dir, mvn("test", "-Dtest=McpTest", "-Dspring.ai.mcp.server.protocol=STREAMABLE")))
    check(second["mcp.init"] == "200" && "_confirm" in second["mcp.tools"].orEmpty() && "answerSupportRequest" !in second["mcp.tools"].orEmpty(), "Without startingInputTypes the goal should not be published: ${second["mcp.tools"]}")
    testedOn("| `@Export(remote = true)` without `startingInputTypes`", "MCP")
}

// ---------------------------------------------------------------- the comparison

fun comparison() {
    val compare = flat(read(compareFile))
    val springAi = read(springAiPitfalls)
    check("`lookup\$shop`" in springAi && "Renamed to `lookup\$shop`" in compare, "The comparison should take the internal tool name from spring-ai")
    check("| A Kotlin default value on a tool parameter" in springAi && "| A `suspend` tool function" in springAi && "| A value class parameter" in springAi, "The pitfalls of spring-ai should have the rows that the comparison names")
    check("_confirm" in compare && "submitFormAndResumeProcess" in compare, "The comparison should name the form tools")
}

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(plugin).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "localhost" in it || "api.groq.com" in it }?.let { urls += it } }
        Regex("\\]\\((\\.\\.?/[^)]+)\\)").findAll(read(file)).forEach { link ->
            check(file.parent.resolve(link.groupValues[1]).normalize().exists(), "${file}: the relative link does not resolve: ${link.groupValues[1]}")
        }
    }
    val pages = mutableMapOf<String, HttpResponse<String>>()
    for (url in urls) {
        val response = pages.getOrPut(url.substringBefore('#')) { fetch(url.substringBefore('#')) }
        check(response.statusCode() == 200, "The link does not answer (${response.statusCode()}): $url")
        val anchor = url.substringAfter('#', "")
        if (anchor.isNotEmpty() && response.statusCode() == 200) check(Regex("id=\"?${Regex.escape(anchor)}[\"\\s>]").containsMatchIn(response.body()), "The anchor is missing: $url")
    }
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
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

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(pitfallsFile).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "pitfalls.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>, javaHome: String = System.getProperty("java.home")): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = javaHome
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "OPENAI_API_KEY", "OPENAI_CUSTOM_API_KEY", "OPENAI_BASE_URL", "EMBABEL_MODELS_DEFAULT_LLM")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String = block(md, "$marker\n", language).removePrefix("$marker\n")

/** The first block in [language] that starts with [start]. */
fun block(markdown: String, start: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(start) }
        ?: throw IllegalStateException("No $language block that starts with $start")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

/** Follows redirects, also those to http://, over https. */
fun fetch(url: String): HttpResponse<String> {
    var target = url
    repeat(5) {
        val response = send(target)
        val location = response.headers().firstValue("location").orElse(null)
        if (response.statusCode() !in 300..399 || location == null) return response
        target = URI.create(target).resolve(location).toString().replaceFirst(Regex("^http://"), "https://")
    }
    throw IOException("Too many redirects: $url")
}

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Downloads a file of Maven Central once; maven-metadata.xml every time. */
fun download(path: String): Path {
    val target = cache.resolve(path.substringAfterLast('/').let { if (it == "maven-metadata.xml") path.replace('/', '_') else it })
    if (Files.exists(target) && !path.endsWith("maven-metadata.xml")) return target
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-embabel")
versions()
apis()
guideText()
github()
planning()
models()
openAi()
examples()
comparison()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
