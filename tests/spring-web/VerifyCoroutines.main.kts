#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the spring-web plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-web/VerifyCoroutines.main.kts
 *
 * It builds a Kotlin Spring MVC application with suspend handlers with Maven, on Spring Boot 3.5 and 4.2, and calls it over
 * HTTP with Tomcat: with kotlinx-coroutines-reactor, without it, and with context propagation as coroutines.md describes
 * it, with and without spring-boot-reactor. Each row of the table must have been probed, and its last cell must list
 * where. The code blocks that start with "<!-- coroutines: boot 4.2 -->" and "// coroutines: mdc accessor" are built as
 * they are. The Kotlin 1.9 of Spring Boot 3.5 does not run on JDK 25: that build needs JDK 21 in JAVA_HOME_21_X64 or in
 * ~/.sdkman. It needs no Docker. Everything is cached in $TMPDIR/verify-spring-web, with its own local Maven repository.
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
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val page: Path = Path.of("plugins/spring-web/skills/spring-web-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-web")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the page names. For a new version, change them here and in the page.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe application

val application = $$"""
package com.acme.shop

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import org.slf4j.MDC
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import org.springframework.web.util.UriComponentsBuilder

@SpringBootApplication
class ShopApplication

@Component
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        MDC.put("requestId", request.getHeader("X-Request-Id") ?: "none")
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove("requestId")
        }
    }
}

object States {
    val map = ConcurrentHashMap<String, String>()
}

@RestController
class ProbeController {
    @GetMapping("/context")
    suspend fun context(): String {
        val before = describe()
        delay(10)
        return "$before|${describe()}"
    }

    @GetMapping("/context-mdc")
    suspend fun contextMdc(): String = withContext(MDCContext()) {
        delay(10)
        describe()
    }

    @GetMapping("/current")
    suspend fun current(): String {
        delay(10)
        return ServletUriComponentsBuilder.fromCurrentRequest().build().toUriString()
    }

    @GetMapping("/builder")
    suspend fun builder(uri: UriComponentsBuilder): String {
        delay(10)
        return uri.path("/orders/{id}").buildAndExpand(1).toUriString()
    }

    @GetMapping("/blocking")
    suspend fun blocking(): String {
        delay(1)
        Thread.sleep(1000)
        return "slept"
    }

    @GetMapping("/blocking-io")
    suspend fun blockingIo(): String {
        delay(1)
        withContext(Dispatchers.IO) { Thread.sleep(1000) }
        return "slept"
    }

    @GetMapping("/delay")
    suspend fun delayed(): String {
        val start = System.nanoTime()
        delay(50)
        return "${(System.nanoTime() - start) / 1_000_000}"
    }

    @GetMapping("/slow")
    suspend fun slow(@RequestParam name: String, @RequestParam ms: Long): String {
        States.map[name] = "started"
        try {
            delay(ms)
            States.map[name] = "finished"
        } catch (e: CancellationException) {
            States.map[name] = "cancelled"
            throw e
        }
        return "slow"
    }

    @GetMapping("/state")
    fun state(@RequestParam name: String) = States.map[name] ?: "unknown"
}

private fun describe(): String = listOf(
    Thread.currentThread().name.substringBefore(" @coroutine"),
    MDC.get("requestId") ?: "none",
    if (RequestContextHolder.getRequestAttributes() == null) "no-request" else "request",
).joinToString(",")
"""

/** Calls the running application and prints PROBE name: status body (milliseconds). */
val probeTest = """
package com.acme.shop;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"spring.mvc.async.request-timeout=1500ms"})
class ProbeTest {
    @Value("${'$'}{local.server.port}")
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    HttpRequest.Builder at(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Request-Id", "r-42");
    }

    void probe(String name, String path) throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> response = http.send(at(path).build(), HttpResponse.BodyHandlers.ofString());
        String body = response.statusCode() == 200 ? response.body().replace('\n', ' ') : "-";
        System.out.println("PROBE " + name + ": " + response.statusCode() + " " + body + " (" + (System.nanoTime() - start) / 1_000_000 + " ms)");
    }

    @Test
    void probes() throws Exception {
        probe("context", "/context");
        probe("context-mdc", "/context-mdc");
        probe("current", "/current");
        probe("builder", "/builder");
        for (String path : new String[] {"/blocking", "/blocking-io"}) {
            CompletableFuture<HttpResponse<String>> blocking = http.sendAsync(at(path).build(), HttpResponse.BodyHandlers.ofString());
            Thread.sleep(200);
            probe("delay-during" + path.replace('/', '-'), "/delay");
            blocking.join();
        }
        probe("timeout", "/slow?name=timeout&ms=3000");
        try {
            http.send(at("/slow?name=disconnect&ms=1000").timeout(Duration.ofMillis(300)).build(), HttpResponse.BodyHandlers.ofString());
            System.out.println("PROBE disconnect: answered");
        } catch (java.net.http.HttpTimeoutException e) {
            System.out.println("PROBE disconnect: gave up");
        }
        Thread.sleep(2500);
        probe("state-timeout", "/state?name=timeout");
        probe("state-disconnect", "/state?name=disconnect");
    }
}
""".trimStart()

fun dependency(group: String, artifact: String) = "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId></dependency>"

val reactor = dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")
val contextPropagation = dependency("io.micrometer", "context-propagation")

fun pom(line: String, dependencies: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version></properties>
  <dependencies>
    ${dependency("org.springframework.boot", if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web")}
    ${dependency("org.jetbrains.kotlin", "kotlin-reflect")}
    ${dependency("org.jetbrains.kotlin", "kotlin-stdlib")}
    ${dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-slf4j")}
$dependencies
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build><plugins>
    <plugin>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-maven-plugin</artifactId>
      <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
      <executions><execution><id>compile</id><phase>compile</phase><goals><goal>compile</goal></goals><configuration><sourceDirs><sourceDir>src/main/kotlin</sourceDir></sourceDirs></configuration></execution></executions>
      <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
    </plugin>
  </plugins></build>
</project>
""".trimStart()

data class Run(val probes: Map<String, String>, val output: String) {
    operator fun get(name: String): String = probes[name] ?: "missing"

    /** What the handler saw before and after the first suspension: thread, MDC, request. */
    fun context(index: Int): List<String> = get("context").substringAfter("200 ", "").substringBefore(" (").split("|").getOrElse(index) { "" }.split(",")

    fun millis(name: String): Long = Regex("\\((\\d+) ms\\)").find(get(name))?.groupValues?.get(1)?.toLong() ?: -1

    fun body(name: String): String = get(name).substringAfter(" ").substringBeforeLast(" (")

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun run(line: String, name: String, dependencies: String, properties: String = "", files: Map<String, String> = mapOf()): Run {
    val dir = project(
        "$name-$line",
        files + mapOf(
            "pom.xml" to pom(line, dependencies),
            "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
            "src/main/resources/application.properties" to properties,
            "src/test/java/com/acme/shop/ProbeTest.java" to probeTest,
        ),
    )
    val result = exec(dir, mvn("test"), if (line == "4.2") System.getProperty("java.home") else jdk21!!)
    val probes = Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }
    check(probes.isNotEmpty(), "Boot $line, $name: the probe did not run:\n${result.output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n")}")
    return Run(probes, result.output)
}

// ---------------------------------------------------------------- the rows

fun probe(line: String) {
    val boot = "Boot $line"
    val md = read(page)
    val blockDependencies = code(md, "<!-- coroutines: boot 4.2 -->", "xml")
    val accessor = "src/main/kotlin/com/acme/shop/MdcPropagation.kt" to "package com.acme.shop\n\n" + code(md, "// coroutines: mdc accessor", "kotlin")
    val propagationProperty = "spring.reactor.context-propagation=auto"
    check("`$propagationProperty`" in md, "The page should name $propagationProperty")

    val plain = run(line, "plain", reactor)
    val before = plain.context(0)
    val after = plain.context(1)
    check(before.getOrNull(0)?.startsWith("http-nio-") == true && before.drop(1) == listOf("r-42", "request"), "$boot: before the suspension the handler should run on the request thread with the MDC and the request: $before ${plain.tail()}")
    check(after == listOf("kotlinx.coroutines.DefaultExecutor", "none", "no-request"), "$boot: after delay the handler should run on DefaultExecutor without MDC and request: $after")
    check(plain.body("context-mdc").split(",").take(2) == listOf("kotlinx.coroutines.DefaultExecutor", "r-42"), "$boot: MDCContext() should keep the MDC after delay: ${plain["context-mdc"]}")
    testedOn("| The MDC of a filter after the first suspension |", boot)

    check(plain["current"].startsWith("500 ") && "IllegalStateException: No current ServletRequestAttributes" in plain.output, "$boot: fromCurrentRequest after delay should answer 500 with No current ServletRequestAttributes: ${plain["current"]}")
    check(plain["builder"].startsWith("200 http://localhost:") && plain.body("builder").endsWith("/orders/1"), "$boot: a UriComponentsBuilder parameter should work after delay: ${plain["builder"]}")

    val blocked = plain.body("delay-during-blocking").toLongOrNull() ?: -1
    val unblocked = plain.body("delay-during-blocking-io").toLongOrNull() ?: -1
    check(blocked > 500, "$boot: a delay(50) during a blocking call on DefaultExecutor should take more than 500 ms: $blocked")
    check(unblocked in 50..300, "$boot: a delay(50) during a blocking call on Dispatchers.IO should take about 50 ms: $unblocked")
    testedOn("| A blocking call after the first suspension:", boot)

    check(plain["timeout"].startsWith("503 ") && plain.millis("timeout") in 1400..2900 && plain.body("state-timeout") == "cancelled", "$boot: a handler longer than the async timeout should answer 503 and be cancelled: ${plain["timeout"]}, ${plain["state-timeout"]}")
    check(plain["disconnect"] == "gave up" && plain.body("state-disconnect") == "finished", "$boot: a coroutine should run to its end when the client gives up: ${plain["disconnect"]}, ${plain["state-disconnect"]}")
    testedOn("| A client that gives up |", boot)

    val missing = run(line, "no-reactor", "")
    check(missing["context"].startsWith("500 ") && "NoClassDefFoundError: org/reactivestreams/Publisher" in missing.output, "$boot: without kotlinx-coroutines-reactor a suspend handler should answer 500 with NoClassDefFoundError: ${missing["context"]}")
    testedOn("| A `suspend` handler without `kotlinx-coroutines-reactor` |", boot)

    if (line == "4.2") {
        check(listOf("kotlinx-coroutines-reactor", "spring-boot-reactor", "context-propagation").all { "<artifactId>$it</artifactId>" in blockDependencies }, "The dependencies for Boot 4.2 should be complete: $blockDependencies")
        val propagated = run(line, "propagation", blockDependencies, propagationProperty, mapOf(accessor))
        check(propagated.context(1) == listOf("kotlinx.coroutines.DefaultExecutor", "r-42", "no-request"), "$boot: with context propagation and the accessor the MDC should survive the suspension, the request not: ${propagated.context(1)} ${propagated.tail()}")
        check(propagated["current"].startsWith("500 "), "$boot: fromCurrentRequest should fail after delay also with context propagation: ${propagated["current"]}")
        val withoutModule = run(line, "propagation-without-module", "$reactor\n$contextPropagation", propagationProperty, mapOf(accessor))
        check(withoutModule.context(1).getOrNull(1) == "none", "$boot: without spring-boot-reactor the property should have no effect: ${withoutModule.context(1)}")
    } else {
        val propagated = run(line, "propagation", "$reactor\n$contextPropagation", propagationProperty, mapOf(accessor))
        check(propagated.context(1).getOrNull(1) == "none", "$boot: context propagation should not carry the MDC into a suspend handler: ${propagated.context(1)} ${propagated.tail()}")
        check(propagated["current"].startsWith("500 "), "$boot: fromCurrentRequest should fail after delay also with the property: ${propagated["current"]}")
    }
    testedOn("| `ServletUriComponentsBuilder.fromCurrentRequest()` or `RequestContextHolder` after the first suspension |", boot)
    testedOn("| `spring.reactor.context-propagation=auto` to keep the MDC |", boot)
}

// ---------------------------------------------------------------- helpers

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(page).substringAfter("## Traps").lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 6, "The table should have 6 rows, not ${rows.size}")
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the row: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

fun jdk(feature: Int): String? {
    System.getenv("JAVA_HOME_${feature}_X64")?.let { if (Path.of(it, "bin/java").exists()) return it }
    val sdkman = Path.of(System.getProperty("user.home"), ".sdkman/candidates/java")
    if (!Files.isDirectory(sdkman)) return null
    return Files.list(sdkman).use { list -> list.filter { it.fileName.toString().startsWith("$feature.") && it.resolve("bin/java").exists() }.findFirst().orElse(null)?.toString() }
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

data class Result(val exit: Int, val output: String)

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>, javaHome: String): Result {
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
fun code(md: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(md).map { it.groupValues[1] }.firstOrNull { it.startsWith("$marker\n") }?.removePrefix("$marker\n")
        ?: throw IllegalStateException("No $language block that starts with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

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
    System.err.println("Run this with JDK 25, the version Spring Boot 4.2 was tested on.")
    exitProcess(2)
}
val jdk21 = jdk(21)
if (jdk21 == null) {
    System.err.println("No JDK 21 in JAVA_HOME_21_X64 or ~/.sdkman: Kotlin on Spring Boot 3.5 needs it.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-web")
for (line in boots.keys) probe(line)
compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
