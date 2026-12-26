#!/usr/bin/env kotlin
/*
 * Checks the containers plugin. Run from the repository root with JDK 25:
 * kotlin tests/containers/VerifyContainers.main.kts
 *
 * It needs the docker or the podman command. It runs eclipse-temurin:25-jre with memory and CPU limits and reads the heap
 * and GC that the JVM chooses, fills the heap past the limit, and stops containers with each ENTRYPOINT form. It builds
 * Spring Boot 3.5 and 4.2 jars with Maven and images from the Dockerfile of patterns.md, and checks the user, the heap,
 * the AOT cache, graceful shutdown and the health probes over HTTP. It builds Jib images with and without the
 * configuration of patterns.md. It reads the configuration metadata of Spring Boot and checks every link and anchor. The
 * images it builds keep their verify-containers tags for the next run. Maven and the jars are cached in
 * $TMPDIR/verify-containers, with its own local Maven repository, so ~/.m2 stays as it is.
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
import java.time.Duration
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val build: Path = Path.of("plugins/containers/skills/containers-build")
val buildSkill: Path = build.resolve("SKILL.md")
val buildPatterns: Path = build.resolve("references/patterns.md")
val buildPitfalls: Path = build.resolve("references/pitfalls.md")
val run: Path = Path.of("plugins/containers/skills/containers-run")
val runSkill: Path = run.resolve("SKILL.md")
val runPatterns: Path = run.resolve("references/patterns.md")
val runPitfalls: Path = run.resolve("references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-containers")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val jibVersion = "3.5.4"
val mavenVersion = "3.9.16"
val temurin = "docker.io/library/eclipse-temurin:25-jre"
val hostArch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "amd64"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- the container engine

lateinit var engine: String

fun engine(vararg arguments: String): Result = exec(work, listOf(engine) + arguments)

/** Builds [dockerfile] with [files] next to it as [tag]. Docker Hub images get their full name for Podman. */
fun image(tag: String, dockerfile: String, files: Map<String, Path> = emptyMap()): Result {
    val dir = work.resolve("image-${tag.substringAfterLast('/').replace(':', '-')}")
    Files.createDirectories(dir)
    dir.resolve("Dockerfile").writeText(dockerfile.replace("FROM eclipse-temurin:", "FROM docker.io/library/eclipse-temurin:"))
    for ((name, file) in files) {
        Files.createDirectories(dir.resolve(name).parent)
        Files.copy(file, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING)
    }
    return engine("build", "-t", tag, "-f", dir.resolve("Dockerfile").toString(), dir.toString())
}

/** The heap in MiB and the GC that the JVM chooses with [limits]. */
fun ergonomics(vararg limits: String): Pair<Long, String> {
    val result = engine("run", "--rm", *limits, temurin, "java", "-XX:+PrintFlagsFinal", "-version")
    fun flag(name: String) = Regex("\\s$name\\s+=\\s+(\\S+)").find(result.output)?.groupValues?.get(1)
    val gc = listOf("UseSerialGC" to "Serial", "UseG1GC" to "G1", "UseParallelGC" to "Parallel", "UseZGC" to "Z").firstOrNull { flag(it.first) == "true" }?.second ?: "?"
    return (flag("MaxHeapSize")?.toLong() ?: -1) / (1024 * 1024) to gc
}

data class Stopped(val exit: Int, val seconds: Long, val output: String)

/** Runs [image] attached, waits for [ready] in its output, stops it with a timeout of 5 s, and returns its exit code. */
fun stopped(name: String, image: String, ready: String): Stopped {
    val log = Files.createTempFile(work, "container", ".txt")
    val process = ProcessBuilder(engine, "run", "--rm", "--name", name, image).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
    while (ready !in read(log) && System.nanoTime() < deadline) Thread.sleep(200)
    val start = System.nanoTime()
    engine("stop", "-t", "5", name)
    val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
    if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly()
    return Stopped(process.exitValue(), seconds, read(log))
}

/** A Spring Boot container that answers on a local port. */
class Server(val name: String, image: String, options: List<String> = emptyList(), arguments: List<String> = emptyList()) {
    val port: Int
    val startLog: String

    init {
        engine(*(listOf("run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::8080") + options + image + arguments).toTypedArray())
        var logs = ""
        for (attempt in 1..120) {
            logs = engine("logs", name).output
            if ("Started ShopApplication" in logs || "APPLICATION FAILED TO START" in logs) break
            Thread.sleep(500)
        }
        startLog = logs
        port = javaLines(engine("port", name, "8080").output).firstOrNull { ':' in it }?.substringAfterLast(':')?.trim()?.toIntOrNull() ?: -1
    }

    fun get(path: String): Pair<Int, String> = try {
        val response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())
        response.statusCode() to response.body()
    } catch (e: IOException) {
        -1 to e.toString()
    }

    fun stop() {
        engine("stop", "-t", "10", name)
    }
}

// ---------------------------------------------------------------- documentation

fun bootArtifact(name: String, boot: String, type: String) = download("org/springframework/boot/$name/$boot/$name-$boot.$type")

fun metadata(name: String, boot: String): String =
    ZipFile(bootArtifact(name, boot, "jar").toFile()).use { zip -> String(zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).readAllBytes()) }

fun property(metadata: String, name: String): String? =
    Regex("\\{[^{}]*\"name\": ?\"${Regex.escape(name)}\"[^{}]*(\\{[^{}]*\\}[^{}]*)?\\}").find(metadata)?.value?.let(::flat)

fun sources() {
    val old = metadata("spring-boot-actuator-autoconfigure", boots.getValue("3.5"))
    val new = metadata("spring-boot-health", boots.getValue("4.2"))
    check(property(old, "management.endpoint.health.probes.enabled")?.contains("\"defaultValue\": false") == true, "Spring Boot 3.5 should switch the probes off by default")
    check(property(new, "management.endpoint.health.probes.enabled")?.contains("\"defaultValue\": true") == true, "Spring Boot 4.2 should switch the probes on by default")
    for (line in boots.keys) {
        val lifecycle = property(metadata("spring-boot-autoconfigure", boots.getValue(line)), "spring.lifecycle.timeout-per-shutdown-phase") ?: ""
        check("\"defaultValue\": \"30s\"" in lifecycle, "Spring Boot $line: the shutdown phase should default to 30 s: $lifecycle")
    }
    check("`spring.lifecycle.timeout-per-shutdown-phase`, 30 s by default" in flat(read(runSkill)), "containers-run should name the default shutdown phase")
    val dockerfiles = get("https://docs.spring.io/spring-boot/reference/packaging/container-images/dockerfiles.html").replace(Regex("<[^>]*>"), "")
    for (command in listOf("RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted", "RUN java -XX:AOTCacheOutput=app.aot -Dspring.context.exit=onRefresh -jar application.jar")) {
        check(command in dockerfiles, "The Spring Boot Dockerfile documentation should show: $command")
    }
    check("preStop" in get("https://docs.spring.io/spring-boot/how-to/deployment/cloud.html"), "The Spring Boot Kubernetes documentation should describe a preStop hook")
    val jib = Regex("<release>([^<]+)<").find(get("${central}com/google/cloud/tools/jib-maven-plugin/maven-metadata.xml"))?.groupValues?.get(1)
    if (jib != null && jib != jibVersion) notes += "Jib $jib is out, the skills name $jibVersion"
}

// ---------------------------------------------------------------- the JVM in a container

fun jvm() {
    val md = read(runPatterns)
    val pitfalls = read(runPitfalls)
    val plain = ergonomics("--memory=512m")
    val flags = code(md, "# containers: flags", "dockerfile").substringAfter("JAVA_TOOL_OPTIONS=\"").substringBefore('"')
    val tuned = ergonomics("--memory=512m", "-e", "JAVA_TOOL_OPTIONS=$flags")
    val oneCpu = ergonomics("--memory=4g", "--cpus=1")
    val small = ergonomics("--memory=1g", "--cpus=2")
    val below = ergonomics("--memory=1791m", "--cpus=2")
    val server = ergonomics("--memory=1792m", "--cpus=2")
    check(plain == 128L to "Serial" && tuned == 384L to "Serial" && oneCpu == 1024L to "Serial" && server == 448L to "G1", "The heap and GC should match the table of patterns.md: $plain, $tuned, $oneCpu, $server")
    for (row in listOf("| `--memory=512m`, no flags | 128 MB | Serial |", "| `--memory=512m` with the flags above | 384 MB | Serial |", "| `--memory=4g --cpus=1` | 1 GB | Serial |", "| `--memory=1792m --cpus=2` | 448 MB | G1 |")) {
        check(row in md, "patterns.md should have the row $row")
    }
    check("The heap is a quarter of the limit: 128 MB of 512 MB" in pitfalls && "384 MB of 512 MB" in pitfalls, "pitfalls.md should give the heap with and without the flag")
    testedOn(runPitfalls, "| No heap flag |", "Temurin 25")
    check(small.second == "Serial" && below.second == "Serial" && server.second == "G1", "Below 1792 MB or 2 CPUs the JVM should choose Serial GC: $small, $below, $server")
    testedOn(runPitfalls, "| Fewer than 2 CPUs or less than 1792 MB |", "Temurin 25")

    val hog = """
public class Hog {
    public static void main(String[] args) {
        java.util.List<byte[]> kept = new java.util.ArrayList<>();
        for (int i = 1; i <= 2000; i++) {
            byte[] block = new byte[1024 * 1024];
            for (int j = 0; j < block.length; j += 4096) {
                block[j] = 1;
            }
            kept.add(block);
            if (i % 100 == 0) {
                System.out.println("held " + i + " MB");
            }
        }
    }
}
"""
    val classes = compile("Hog", hog)
    check(image("verify-containers-hog", "FROM eclipse-temurin:25-jre\nCOPY Hog.class /app/\n", mapOf("Hog.class" to classes.resolve("Hog.class"))).exit == 0, "The memory image should build")
    fun fill(vararg javaFlags: String) = engine("run", "--rm", "--memory=512m", "--memory-swap=512m", "verify-containers-hog", "java", *javaFlags, "-cp", "/app", "Hog")
    val killed = fill("-Xmx1g")
    val held = Regex("held (\\d+) MB").findAll(killed.output).lastOrNull()?.groupValues?.get(1)?.toInt() ?: -1
    check(killed.exit == 137 && "OutOfMemoryError" !in killed.output && held in 300..500, "-Xmx1g in 512 MB should be killed with 137 after about 400 MB: ${killed.exit}, $held MB")
    val thrown = fill("-XX:MaxRAMPercentage=75")
    check(thrown.exit == 1 && "java.lang.OutOfMemoryError: Java heap space" in thrown.output, "MaxRAMPercentage should end in an OutOfMemoryError: ${thrown.exit} ${thrown.tail()}")
    testedOn(runPitfalls, "| `-Xmx` above the memory limit |", "Temurin 25")
    val exited = fill(*flags.split(' ').toTypedArray())
    val terminating = "Terminating due to java.lang.OutOfMemoryError: Java heap space"
    check(exited.exit == 3 && terminating in exited.output && "exit code 3 and `$terminating`" in flat(md), "ExitOnOutOfMemoryError should exit with 3: ${exited.exit} ${exited.tail()}")
}

fun signals() {
    val main = """
public class Main {
    public static void main(String[] args) throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("shutdown hook ran")));
        System.out.println("started as pid " + ProcessHandle.current().pid());
        Thread.sleep(600_000);
    }
}
"""
    val classes = compile("Main", main)
    val withExec = classes.resolve("run-exec.sh")
    val script = code(read(runPatterns), "# containers: entrypoint", "sh")
    withExec.writeText(script)
    val withoutExec = classes.resolve("run.sh")
    withoutExec.writeText(script.replace("exec java", "java"))
    val files = mapOf("Main.class" to classes.resolve("Main.class"), "run.sh" to withoutExec, "run-exec.sh" to withExec)
    val pitfalls = read(runPitfalls)
    val shell = "ENTRYPOINT java -cp /app Main"
    val exec = "ENTRYPOINT [\"java\", \"-cp\", \"/app\", \"Main\"]"
    check("`$shell`" in pitfalls && "`$exec`" in pitfalls, "pitfalls.md should show both forms as probed")
    check("The shell is PID 1 and Java, a child of it, never gets SIGTERM" in pitfalls, "pitfalls.md should say that the shell, not Java, is PID 1 in the shell form")
    val forms = mapOf("shell" to shell, "script" to "ENTRYPOINT [\"/app/run.sh\"]", "exec-script" to "ENTRYPOINT [\"/app/run-exec.sh\"]", "exec" to exec)
    val results = forms.mapValues { (form, entrypoint) ->
        check(image("verify-containers-signals-$form", "FROM eclipse-temurin:25-jre\nCOPY Main.class run.sh run-exec.sh /app/\nRUN chmod +x /app/run.sh /app/run-exec.sh\n$entrypoint\n", files).exit == 0, "The $form image should build")
        stopped("verify-containers-signals-$form", "verify-containers-signals-$form", "started as pid")
    }
    for (form in listOf("shell", "script")) {
        val r = results.getValue(form)
        // Java's PID under the shell differs by engine: 2 on Podman, 7 on the Docker 29 of the ubuntu runner.
        val pid = Regex("started as pid (\\d+)").find(r.output)?.groupValues?.get(1)?.toInt()
        check(r.exit == 137 && r.seconds >= 4 && pid != null && pid != 1 && "shutdown hook ran" !in r.output, "The $form form should be killed after the timeout without the hook: $r")
    }
    for (form in listOf("exec-script", "exec")) {
        val r = results.getValue(form)
        check(r.exit == 143 && r.seconds <= 3 && "started as pid 1" in r.output && "shutdown hook ran" in r.output, "The $form form should stop at once with the hook: $r")
    }
    testedOn(runPitfalls, "| A shell-form `ENTRYPOINT`, such as `ENTRYPOINT java -cp /app Main` |", "Temurin 25")
    testedOn(runPitfalls, "| An entrypoint script that calls `java` without `exec` |", "Temurin 25")
}

fun compile(name: String, source: String): Path {
    val dir = work.resolve("classes-$name")
    Files.createDirectories(dir)
    dir.resolve("$name.java").writeText(source.trimStart())
    val javac = exec(dir, listOf(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d", ".", "$name.java"))
    check(javac.exit == 0, "$name.java should compile: ${javac.tail()}")
    return dir
}

// ---------------------------------------------------------------- Spring Boot images

val application = """
package com.acme.shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class ShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }

    @GetMapping("/slow")
    String slow() throws InterruptedException {
        Thread.sleep(3000);
        return "done";
    }

    @GetMapping("/whoami")
    String whoami() {
        return System.getProperty("user.name") + " " + Runtime.getRuntime().maxMemory();
    }
}
""".trimStart()

fun bootPom(line: String, plugins: String = "") = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>25</java.version></properties>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>${if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web"}</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId></dependency>
  </dependencies>
  <build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin>$plugins</plugins></build>
</project>
""".trimStart()

fun startSeconds(log: String): Double = Regex("Started ShopApplication in ([0-9.]+) seconds").find(log)?.groupValues?.get(1)?.toDouble() ?: -1.0

fun bootImage(line: String) {
    val token = "Boot $line"
    val dir = project("app-$line", mapOf("pom.xml" to bootPom(line), "src/main/java/com/acme/shop/ShopApplication.java" to application))
    val packaged = exec(dir, mvn("package"))
    val jar = dir.resolve("target/shop-1.0.jar")
    check(packaged.exit == 0 && jar.exists(), "Spring Boot $line: the jar should build: ${packaged.tail()}")
    if (!jar.exists()) return

    val layertools = exec(dir, listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Djarmode=layertools", "-jar", jar.toString(), "extract", "--destination", work.resolve("layertools-$line").toString()))
    val traps = read(buildPitfalls)
    if (line == "3.5") {
        val warning = "This command is deprecated. Use '-Djarmode=tools extract --layers --launcher' instead."
        check(warning in layertools.output && "`$warning`" in traps, "Spring Boot 3.5: layertools should warn: ${layertools.tail()}")
    } else {
        val error = "Unsupported jarmode 'layertools'"
        check(layertools.exit != 0 && error in layertools.output && "`$error`" in traps, "Spring Boot 4.2: layertools should fail: ${layertools.tail()}")
    }
    testedOn(buildPitfalls, "| `-Djarmode=layertools` |", token)

    val tag = "verify-containers-shop:$line"
    val built = image(tag, code(read(buildPatterns), "# containers: layered", "dockerfile"), mapOf("target/shop-1.0.jar" to jar))
    check(built.exit == 0, "Spring Boot $line: the layered image should build: ${built.tail()}")
    check(javaLines(engine("run", "--rm", "--entrypoint", "id", tag, "-u").output).lastOrNull()?.trim() == "1001", "Spring Boot $line: the layered image should run as 1001")

    val cached = Server("verify-containers-cached-$line", tag, listOf("--memory=512m"))
    val (_, whoami) = cached.get("/whoami")
    val heap = whoami.substringAfter(' ').toLongOrNull() ?: -1
    check(whoami.startsWith("app ") && heap in (0.65 * 512 * 1024 * 1024).toLong()..(0.76 * 512 * 1024 * 1024).toLong(), "Spring Boot $line: the application should run as app with 75 % of 512 MB: $whoami")
    val (liveness, _) = cached.get("/actuator/health/liveness")
    cached.stop()
    val plain = Server("verify-containers-plain-$line", tag, listOf("--memory=512m", "--entrypoint", "java"), listOf("-jar", "application.jar"))
    plain.stop()
    val with = startSeconds(cached.startLog)
    val without = startSeconds(plain.startLog)
    check(with > 0 && without > 0 && with < 0.8 * without, "Spring Boot $line: the AOT cache should shorten the start: $with s with, $without s without")

    fun java(vararg arguments: String) = engine("run", "--rm", "--memory=512m", "--entrypoint", "java", tag, "-XX:AOTCache=application.aot", *arguments, "-Dspring.context.exit=onRefresh", "-jar", "application.jar")
    check("Opened AOT cache application.aot." in java("-Xlog:aot").output, "Spring Boot $line: the JVM should open the AOT cache")
    val zgc = java("-XX:+UseZGC")
    val big = java("-Xmx40g")
    val strict = java("-XX:+UseZGC", "-XX:AOTMode=on")
    check(zgc.exit == 0 && "Unable to use AOT cache." in zgc.output && big.exit == 0 && "Unable to use AOT cache." in big.output && strict.exit != 0, "Spring Boot $line: ZGC and -Xmx40g should drop the cache, and AOTMode=on should fail: ${zgc.exit} ${big.exit} ${strict.exit}")
    testedOn(buildPitfalls, "| Runtime flags that change compressed pointers, such as `-XX:+UseZGC` or `-Xmx40g`, with an AOT cache trained without them |", "Temurin 25")

    // health probes
    val kubernetes = Server("verify-containers-k8s-$line", tag, listOf("-e", "KUBERNETES_SERVICE_HOST=10.0.0.1", "-e", "KUBERNETES_SERVICE_PORT=443"))
    val (onKubernetes, _) = kubernetes.get("/actuator/health/liveness")
    kubernetes.stop()
    val properties = code(read(runPatterns), "# containers: spring boot", "properties").lines().filter { '=' in it }
    val environment = properties.flatMap { listOf("-e", it.substringBefore('=').uppercase().replace('.', '_').replace("-", "") + "=" + it.substringAfter('=')) }
    val configured = Server("verify-containers-probes-$line", tag, environment)
    val (explicit, explicitBody) = configured.get("/actuator/health/liveness")
    configured.stop()
    check(onKubernetes == 200 && explicit == 200 && explicitBody == "{\"status\":\"UP\"}", "Spring Boot $line: the probes should answer on Kubernetes and with the property: $onKubernetes, $explicit $explicitBody")
    check(liveness == if (line == "3.5") 404 else 200, "Spring Boot $line: the liveness probe should answer ${if (line == "3.5") 404 else 200} by default: $liveness")
    testedOn(runPitfalls, "| Liveness and readiness probes without configuration |", token)

    // graceful shutdown
    for (shutdown in listOf("graceful", "immediate")) {
        val server = Server("verify-containers-$shutdown-$line", tag, listOf("-e", "SERVER_SHUTDOWN=$shutdown"))
        val slow = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port}/slow")).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())
        Thread.sleep(1000)
        server.stop()
        val answer = try {
            slow.get(30, TimeUnit.SECONDS).let { "${it.statusCode()} ${it.body()}" }
        } catch (e: Exception) {
            "failed"
        }
        check(answer == if (shutdown == "graceful") "200 done" else "failed", "Spring Boot $line, $shutdown shutdown: the request in flight should ${if (shutdown == "graceful") "complete" else "fail"}: $answer")
    }
    testedOn(runPitfalls, "| `server.shutdown=immediate` |", token)
}

// ---------------------------------------------------------------- Jib

fun jib() {
    val md = read(buildPatterns)
    val plugin = code(md, "<!-- containers: jib -->", "xml")
    val sourceFiles = mapOf("src/main/java/com/acme/shop/ShopApplication.java" to application)
    val plain = project("jib-default", sourceFiles + ("pom.xml" to bootPom("4.2")))
    val tar = plain.resolve("target/jib-image.tar")
    val default = exec(plain, mvn("package", "-DskipTests", "com.google.cloud.tools:jib-maven-plugin:$jibVersion:buildTar", "-Djib.to.image=verify-containers-jib:default"))
    check(default.exit == 0 && tar.exists(), "Jib should build with its defaults: ${default.tail()}")
    if (tar.exists()) engine("load", "-i", tar.toString())
    val defaultArch = engine("image", "inspect", "verify-containers-jib:default", "--format", "{{.Architecture}} [{{.Config.User}}]").output.trim()
    check(javaLines(defaultArch).last() == "amd64 []", "Jib should build linux/amd64 without a user by default: $defaultArch")
    val root = engine("run", "--rm", "--entrypoint", "id", "verify-containers-jib:default", "-u")
    check(javaLines(root.output).last().trim() == "0", "The default Jib image should run as root: ${root.tail()}")
    if (hostArch == "arm64" && engine == "podman") {
        check("image platform (linux/amd64) does not match the expected platform" in root.output, "Podman on ARM should warn about the platform")
    }
    testedOn(buildPitfalls, "| Jib without `<platforms>` |", "Jib $jibVersion")
    val temurinRoot = engine("run", "--rm", "--entrypoint", "id", temurin, "-u")
    check(javaLines(temurinRoot.output).last().trim() == "0", "eclipse-temurin:25-jre should run as root")
    testedOn(buildPitfalls, "| An image without `USER` |", "Temurin 25", "Jib $jibVersion")

    val configured = project("jib-configured", sourceFiles + ("pom.xml" to bootPom("4.2", plugin)))
    val two = exec(configured, mvn("package", "-DskipTests", "jib:buildTar", "-Djib.to.image=verify-containers-jib:configured"))
    val message = "multi-platform image building not supported when building a local tar image"
    check(two.exit != 0 && message in two.output && "`$message`" in read(buildPitfalls) && "`$message`" in md, "Jib should refuse two platforms for a tar: ${two.tail()}")
    testedOn(buildPitfalls, "| Two platforms with `jib:buildTar` |", "Jib $jibVersion")
    val one = exec(configured, mvn("package", "-DskipTests", "jib:buildTar", "-Djib.from.platforms=linux/$hostArch", "-Djib.to.image=verify-containers-jib:configured"))
    check(one.exit == 0, "Jib should build one platform: ${one.tail()}")
    engine("load", "-i", configured.resolve("target/jib-image.tar").toString())
    val inspected = javaLines(engine("image", "inspect", "verify-containers-jib:configured", "--format", "{{.Architecture}} {{.Config.User}} {{.Config.Entrypoint}}").output).last()
    val entrypoint = "java -XX:MaxRAMPercentage=75 -cp @/app/jib-classpath-file com.acme.shop.ShopApplication"
    check(inspected == "$hostArch 1001 [$entrypoint]" && "`$entrypoint`" in flat(md), "The configured Jib image should have the platform, the user and the flags: $inspected")
    val server = Server("verify-containers-jib", "verify-containers-jib:configured", listOf("--memory=512m"))
    val (status, whoami) = server.get("/whoami")
    server.stop()
    val heap = whoami.substringAfter(' ').toLongOrNull() ?: -1
    check(status == 200 && heap in (0.65 * 512 * 1024 * 1024).toLong()..(0.76 * 512 * 1024 * 1024).toLong(), "The Jib image should start with 75 % of 512 MB: $status $whoami")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/containers")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "example.com" in it }?.let { urls += it } }
    for (url in urls) {
        val response = send(url.substringBefore('#'))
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

val tested = mutableMapOf<Pair<Path, String>, MutableSet<String>>()

fun testedOn(file: Path, text: String, vararg where: String) {
    tested.getOrPut(file to text) { mutableSetOf() } += where
}

/** Each row of a pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn(file: Path) {
    val rows = read(file).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { it.first == file && row.startsWith(it.second) }
        check(keys.size == 1, "$file: no probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "$file, ${keys[0].second}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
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
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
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

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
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

/** Downloads a file of Maven Central once. */
fun download(path: String): Path {
    val target = cache.resolve(path.substringAfterLast('/'))
    if (Files.exists(target)) return target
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
engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
    ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-containers")
sources()
jvm()
signals()
for (line in boots.keys) bootImage(line)
jib()
links()
compareTestedOn(buildPitfalls)
compareTestedOn(runPitfalls)
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
