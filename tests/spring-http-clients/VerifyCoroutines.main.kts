#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the spring-http-clients plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-http-clients/VerifyCoroutines.main.kts
 *
 * It builds a Kotlin test with Maven on Spring Boot 3.5 and 4.2 that calls a JDK HttpServer, which answers after 2 seconds,
 * from coroutines with a timeout of 300 ms: RestClient with the request factory of Spring Boot (Reactor Netty, and Apache
 * HttpClient 5 when it is on the class path), the JDK client and SimpleClientHttpRequestFactory, WebClient, and HTTP
 * interfaces with suspend methods. Each row of the table must have been probed, and its last cell must list where. The
 * Kotlin 1.9 of Spring Boot 3.5 does not run on JDK 25: that build needs JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. It
 * needs no Docker. Everything is cached in $TMPDIR/verify-spring-http-clients, with its own local Maven repository.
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

val page: Path = Path.of("plugins/spring-http-clients/skills/spring-http-clients-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-http-clients")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the page names. For a new version, change them here and in the page.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe

val application = "package probe\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication\n\n@SpringBootApplication\nclass ProbeApp\n"

/** Prints PROBE name: value (milliseconds); for an exception its class, the class of its root cause and the message. */
val probeTest = $$"""
package probe

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import org.springframework.web.client.support.RestClientAdapter
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import org.springframework.web.reactive.function.client.support.WebClientAdapter
import org.springframework.web.service.annotation.GetExchange
import org.springframework.web.service.invoker.HttpServiceProxyFactory

interface Slow {
    @GetExchange("/slow")
    suspend fun slow(): String
}

@SpringBootTest
class CancelProbeTest {
    companion object {
        lateinit var server: HttpServer
        lateinit var base: String

        @JvmStatic
        @BeforeAll
        fun start() {
            server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
            server.executor = Executors.newCachedThreadPool()
            server.createContext("/slow") { exchange ->
                Thread.sleep(2000)
                val bytes = "slow".toByteArray()
                try {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                } catch (e: java.io.IOException) {
                    // The client has gone.
                }
                exchange.close()
            }
            server.start()
            base = "http://localhost:${server.address.port}"
        }

        @JvmStatic
        @AfterAll
        fun stop() = server.stop(0)
    }

    @Autowired
    lateinit var builder: RestClient.Builder

    @Autowired
    lateinit var webClientBuilder: WebClient.Builder

    fun observe(name: String, action: suspend () -> Any?) = runBlocking {
        val start = System.nanoTime()
        val value = try {
            action().toString()
        } catch (e: Throwable) {
            var root: Throwable = e
            while (root.cause != null && root.cause !== root) root = root.cause!!
            "${e.javaClass.simpleName}/${root.javaClass.simpleName}: ${root.message}"
        }
        println("PROBE $name: $value (${(System.nanoTime() - start) / 1_000_000} ms)")
    }

    @Test
    fun probes() {
        val default = builder.baseUrl(base).build()
        val jdk = RestClient.builder().baseUrl(base).requestFactory(JdkClientHttpRequestFactory()).build()
        val simple = RestClient.builder().baseUrl(base).requestFactory(SimpleClientHttpRequestFactory()).build()
        val web = webClientBuilder.baseUrl(base).build()
        observe("factory") { default.javaClass.getDeclaredField("clientRequestFactory").apply { isAccessible = true }.get(default).javaClass.simpleName }
        observe("timeout") { withTimeout(300) { default.get().uri("/slow").retrieve().body<String>() } }
        observe("timeout-io") { withTimeout(300) { withContext(Dispatchers.IO) { default.get().uri("/slow").retrieve().body<String>() } } }
        observe("interruptible-default") { withTimeout(300) { runInterruptible(Dispatchers.IO) { default.get().uri("/slow").retrieve().body<String>() } } }
        observe("interruptible-jdk") { withTimeout(300) { runInterruptible(Dispatchers.IO) { jdk.get().uri("/slow").retrieve().body<String>() } } }
        observe("interruptible-simple") { withTimeout(300) { runInterruptible(Dispatchers.IO) { simple.get().uri("/slow").retrieve().body<String>() } } }
        observe("null-interruptible") { withTimeoutOrNull(300) { runInterruptible(Dispatchers.IO) { jdk.get().uri("/slow").retrieve().body<String>() } } }
        observe("null-webclient") { withTimeoutOrNull(300) { web.get().uri("/slow").retrieve().awaitBody<String>() } }
        observe("webclient") { withTimeout(300) { web.get().uri("/slow").retrieve().awaitBody<String>() } }
        observe("sibling-io") {
            coroutineScope {
                listOf(
                    async(Dispatchers.IO) { jdk.get().uri("/slow").retrieve().body<String>() },
                    async { delay(100); error("other call failed") },
                ).awaitAll()
            }
        }
        observe("sibling-interruptible") {
            coroutineScope {
                listOf(
                    async { runInterruptible(Dispatchers.IO) { jdk.get().uri("/slow").retrieve().body<String>() } },
                    async { delay(100); error("other call failed") },
                ).awaitAll()
            }
        }
        observe("interface-restclient") { HttpServiceProxyFactory.builderFor(RestClientAdapter.create(default)).build().createClient(Slow::class.java); "created" }
        observe("interface-webclient") { withTimeout(300) { HttpServiceProxyFactory.builderFor(WebClientAdapter.create(web)).build().createClient(Slow::class.java).slow() } }
    }
}
"""

fun dependency(group: String, artifact: String) = "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId></dependency>"

fun pom(line: String, dependencies: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>demo</groupId>
  <artifactId>probe</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version></properties>
  <dependencies>
    ${if (line == "4.2") dependency("org.springframework.boot", "spring-boot-starter-restclient") + dependency("org.springframework.boot", "spring-boot-starter-webclient") else dependency("org.springframework.boot", "spring-boot-starter-web") + dependency("org.springframework.boot", "spring-boot-starter-webflux")}
    ${dependency("org.jetbrains.kotlin", "kotlin-reflect")}
    ${dependency("org.jetbrains.kotlin", "kotlin-stdlib")}
    ${dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")}
$dependencies
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build>
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <testSourceDirectory>src/test/kotlin</testSourceDirectory>
    <plugins>
      <plugin>
        <groupId>org.jetbrains.kotlin</groupId>
        <artifactId>kotlin-maven-plugin</artifactId>
        <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
        <executions>
          <execution><id>compile</id><goals><goal>compile</goal></goals></execution>
          <execution><id>test-compile</id><goals><goal>test-compile</goal></goals></execution>
        </executions>
        <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
      </plugin>
    </plugins>
  </build>
</project>
""".trimStart()

data class Run(val probes: Map<String, String>, val output: String) {
    /** The value without the time. */
    operator fun get(name: String): String = probes[name]?.substringBeforeLast(" (") ?: "missing"

    fun millis(name: String): Long = probes[name]?.let { Regex("\\((\\d+) ms\\)$").find(it)?.groupValues?.get(1)?.toLong() } ?: -1

    fun fast(name: String): Boolean = millis(name) in 250..900

    fun slow(name: String): Boolean = millis(name) in 1900..4000

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun run(line: String, name: String, dependencies: String): Run {
    val dir = project(
        "$name-$line",
        mapOf(
            "pom.xml" to pom(line, dependencies),
            "src/main/kotlin/probe/ProbeApp.kt" to application,
            "src/test/kotlin/probe/CancelProbeTest.kt" to probeTest,
        ),
    )
    val result = exec(dir, mvn("test"), if (line == "4.2") System.getProperty("java.home") else jdk21!!)
    val probes = Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }
    check(probes.isNotEmpty(), "Boot $line, $name: the probe did not run:\n${result.output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n")}")
    return Run(probes, result.output)
}

// ---------------------------------------------------------------- the rows

val timedOut = "TimeoutCancellationException/TimeoutCancellationException: Timed out waiting for 300 ms"
val interrupted = "ResourceAccessException/InterruptedException: null"

fun probe(line: String) {
    val boot = "Boot $line"
    val reactor = run(line, "reactor-netty", "")
    val apache = run(line, "apache", dependency("org.apache.httpcomponents.client5", "httpclient5"))
    val r = reactor
    check(r["factory"] == "ReactorClientHttpRequestFactory" && apache["factory"] == "HttpComponentsClientHttpRequestFactory", "$boot: Spring Boot should use Reactor Netty with WebClient, Apache HttpClient 5 when it is there: ${r["factory"]}, ${apache["factory"]} ${r.tail()}")

    check(r["timeout"] == "slow" && r.slow("timeout"), "$boot: withTimeout should return the body of a blocking call after 2 seconds: ${r.probes["timeout"]}")
    check(r["timeout-io"] == timedOut && r.slow("timeout-io"), "$boot: withTimeout and Dispatchers.IO should time out after 2 seconds: ${r.probes["timeout-io"]}")
    check(r["interruptible-jdk"] == interrupted && r.fast("interruptible-jdk") && r["interruptible-default"] == interrupted && r.fast("interruptible-default"), "$boot: runInterruptible should stop the JDK client and Reactor Netty after 300 ms: ${r.probes["interruptible-jdk"]}, ${r.probes["interruptible-default"]}")
    check(r["webclient"] == timedOut && r.fast("webclient"), "$boot: WebClient should be cancelled after 300 ms: ${r.probes["webclient"]}")
    testedOn("| `withTimeout` around a `RestClient` call |", boot)

    check(r["interruptible-simple"] == timedOut && r.slow("interruptible-simple"), "$boot: runInterruptible should not stop SimpleClientHttpRequestFactory: ${r.probes["interruptible-simple"]}")
    check(apache["interruptible-default"] == timedOut && apache.slow("interruptible-default"), "$boot: runInterruptible should not stop Apache HttpClient 5: ${apache.probes["interruptible-default"]}")
    testedOn("| `runInterruptible` with Apache HttpClient 5 or `SimpleClientHttpRequestFactory` |", boot)

    check(r["null-interruptible"] == interrupted && r.fast("null-interruptible"), "$boot: withTimeoutOrNull around runInterruptible should throw ResourceAccessException: ${r.probes["null-interruptible"]}")
    check(r["null-webclient"] == "null" && r.fast("null-webclient"), "$boot: withTimeoutOrNull around WebClient should give null: ${r.probes["null-webclient"]}")
    testedOn("| `withTimeoutOrNull` around `runInterruptible` |", boot)

    val failed = "IllegalStateException/IllegalStateException: other call failed"
    check(r["sibling-io"] == failed && r.slow("sibling-io"), "$boot: a failed sibling should come after the blocking call, 2 seconds: ${r.probes["sibling-io"]}")
    check(r["sibling-interruptible"] == failed && r.millis("sibling-interruptible") in 80..600, "$boot: with runInterruptible a failed sibling should come after about 100 ms: ${r.probes["sibling-interruptible"]}")
    testedOn("| A blocking call in `async(Dispatchers.IO)` next to a call that fails |", boot)

    check(r["interface-restclient"] == "IllegalStateException/IllegalStateException: Kotlin Coroutines are only supported with reactive implementations", "$boot: a suspend method on RestClientAdapter should fail when the client is created: ${r.probes["interface-restclient"]}")
    check(r["interface-webclient"] == timedOut && r.fast("interface-webclient"), "$boot: a suspend method on WebClientAdapter should be cancelled after 300 ms: ${r.probes["interface-webclient"]}")
    testedOn("| A `suspend` method in an HTTP interface on `RestClientAdapter` |", boot)
}

// ---------------------------------------------------------------- helpers

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(page).substringAfter("## Traps").lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 5, "The table should have 5 rows, not ${rows.size}")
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
work = Files.createTempDirectory("verify-spring-http-clients")
for (line in boots.keys) probe(line)
compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
