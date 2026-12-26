#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the opentelemetry plugin. Run from the repository root with JDK 25:
 * kotlin tests/opentelemetry/VerifyCoroutines.main.kts
 *
 * It builds a Kotlin Spring MVC application with suspend handlers with Maven on Spring Boot 3.5 and 4.2, and runs its test
 * with the Java agent, with and without otel.instrumentation.logback-mdc.add-baggage, and with the Spring Boot starter.
 * Spans go to the log with the logging-otlp exporter, so it needs no Collector and no Docker. It compares the parents of
 * the spans and the trace IDs of the log lines with the table, builds the block that starts with "// coroutines: span" as
 * it is, and builds the starter on Spring Boot 3.5 with its Kotlin 1.9. Each row of the table must have been probed, and
 * its last cell must list where. The Kotlin 1.9 of Spring Boot 3.5 does not run on JDK 25: those builds need JDK 21 in
 * JAVA_HOME_21_X64 or in ~/.sdkman. Maven and the agent are cached in $TMPDIR/verify-opentelemetry, with its own local
 * Maven repository.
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

val page: Path = Path.of("plugins/opentelemetry/skills/opentelemetry-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-opentelemetry")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the page names. For a new version, change them here and in the page.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val agentVersion = "2.34.0"
val kotlin2 = "2.4.21"
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe

fun application(spanBlock: String) = $$"""
package probe

import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@SpringBootApplication
class ProbeApp

data class Price(val amount: Int)

class Pricing(private val tracer: Tracer) {
    suspend fun lookup(sku: String): Price = withContext(Dispatchers.IO) {
        tracer.spanBuilder("lookup").startSpan().end()
        Price(42)
    }
}

class Prices(private val tracer: Tracer, private val pricing: Pricing) {
$$spanBlock
}

@RestController
class ProbeController(openTelemetry: ObjectProvider<OpenTelemetry>) {
    private val log = LoggerFactory.getLogger(ProbeController::class.java)
    private val tracer = openTelemetry.getIfAvailable { GlobalOpenTelemetry.get() }.getTracer("probe")

    private fun span(name: String) = tracer.spanBuilder(name).startSpan().end()

    @GetMapping("/io")
    suspend fun io(): String {
        log.info("PROBELOG handler")
        withContext(Dispatchers.IO) {
            span("io work")
            log.info("PROBELOG io")
        }
        coroutineScope { async(Dispatchers.Default) { span("async work") }.await() }
        delay(10)
        span("after delay")
        log.info("PROBELOG after-delay")
        return "trace=" + (MDC.get("trace_id") ?: "null")
    }

    @GetMapping("/current")
    suspend fun current(): String {
        val outer = tracer.spanBuilder("outer").startSpan()
        outer.makeCurrent().use {
            span("inner before delay")
            delay(10)
            span("inner after delay")
        }
        outer.end()
        return "ok"
    }

    @GetMapping("/baggage")
    suspend fun baggage(): String {
        withContext(Baggage.builder().put("tenant", "t1").build().asContextElement()) {
            withContext(Dispatchers.IO) { log.info("PROBELOG baggage") }
        }
        return "ok"
    }

    @GetMapping("/context")
    suspend fun context(): String = withContext(Context.current().asContextElement()) {
        delay(10)
        withContext(Dispatchers.IO) {
            span("context io")
            log.info("PROBELOG context-io")
        }
        "ok"
    }

    @GetMapping("/span")
    suspend fun span(): String = Prices(tracer, Pricing(tracer)).price("A1").toString()
}
"""

val properties = "spring.application.name=shop\nlogging.pattern.console=%m [%X{trace_id:-none} %X{span_id:-none} %X{baggage.tenant:-none}]%n\n"

val exporter = "otel.traces.exporter=logging-otlp\notel.metrics.exporter=none\notel.logs.exporter=none\notel.bsp.schedule.delay=100\n"

val probeTest = """
package probe;

import java.net.URI;
import java.net.URLConnection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProbeTest {
    @Value("${'$'}{local.server.port}")
    int port;

    @Test
    void probes() throws Exception {
        for (String path : new String[] {"/io", "/current", "/baggage", "/context", "/span"}) {
            URLConnection connection = URI.create("http://localhost:" + port + path).toURL().openConnection();
            try (var in = connection.getInputStream()) {
                System.out.println("PROBE " + path + ": " + new String(in.readAllBytes()));
            }
            Thread.sleep(300);
        }
        Thread.sleep(2000);
    }
}
""".trimStart()

fun dependency(group: String, artifact: String) = "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId></dependency>"

val instrumentationBom = "<dependencyManagement><dependencies><dependency><groupId>io.opentelemetry.instrumentation</groupId><artifactId>opentelemetry-instrumentation-bom</artifactId><version>$agentVersion</version><type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>"

fun pom(line: String, starter: Boolean, argLine: String, kotlin: String?) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>demo</groupId>
  <artifactId>probe</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version>${kotlin?.let { "<kotlin.version>$it</kotlin.version>" } ?: ""}</properties>
  ${if (starter) instrumentationBom else ""}
  <dependencies>
    ${dependency("org.springframework.boot", if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web")}
    ${dependency("org.jetbrains.kotlin", "kotlin-reflect")}
    ${dependency("org.jetbrains.kotlin", "kotlin-stdlib")}
    ${dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")}
    ${dependency("io.opentelemetry", "opentelemetry-api")}
    ${dependency("io.opentelemetry", "opentelemetry-extension-kotlin")}
    ${if (starter) dependency("io.opentelemetry.instrumentation", "opentelemetry-spring-boot-starter") + dependency("io.opentelemetry", "opentelemetry-exporter-logging-otlp") else ""}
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
    <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><configuration><argLine>$argLine</argLine></configuration></plugin>
  </plugins></build>
</project>
""".trimStart()

data class Span(val trace: String, val id: String, val parent: String?)

data class Log(val trace: String, val baggage: String)

class Run(val output: String) {
    val spans: Map<String, Span> = Regex("\"traceId\":\"(\\w+)\",\"spanId\":\"(\\w+)\",(?:\"parentSpanId\":\"(\\w*)\",)?(?:\"flags\":\\d+,)?\"name\":\"([^\"]+)\"").findAll(output)
        .associate { it.groupValues[4] to Span(it.groupValues[1], it.groupValues[2], it.groupValues[3].ifEmpty { null }) }
    val logs: Map<String, Log> = Regex("^PROBELOG (\\S+) \\[(\\S+) \\S+ (\\S+)]$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to Log(it.groupValues[2], it.groupValues[3]) }
    val probes: Map<String, String> = Regex("^PROBE (\\S+): (.*)$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

    fun span(name: String): Span = spans[name] ?: Span("missing", "missing", "missing")

    /** Whether [child] has [parent] as its parent span. */
    fun childOf(child: String, parent: String): Boolean = span(child).parent == span(parent).id && span(child).trace == span(parent).trace

    /** Whether [name] started a trace of its own. */
    fun root(name: String, request: String): Boolean = spans[name] != null && span(name).parent == null && span(name).trace != span(request).trace

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun build(name: String, line: String, starter: Boolean, argLine: String = "", kotlin: String? = null): Run {
    val dir = project(
        "$name-$line",
        mapOf(
            "pom.xml" to pom(line, starter, argLine, kotlin),
            "src/main/kotlin/probe/ProbeApp.kt" to application(code(read(page), "// coroutines: span", "kotlin").prependIndent("    ")),
            "src/main/resources/application.properties" to properties + if (starter) exporter else "",
            "src/test/java/probe/ProbeTest.java" to probeTest,
        ),
    )
    val javaHome = if (line == "4.2") System.getProperty("java.home") else jdk21!!
    return Run(exec(dir, mvn("test"), javaHome).output)
}

fun agentArgs(baggage: Boolean): String =
    "-javaagent:${agent()} " + exporter.lines().filter { it.isNotBlank() }.joinToString(" ") { "-D$it" } + if (baggage) " -Dotel.instrumentation.logback-mdc.add-baggage=true" else ""

// ---------------------------------------------------------------- the rows

fun probe(line: String) {
    val boot = "Boot $line"
    val agent = build("agent", line, false, agentArgs(true))
    check(agent.probes.size == 5 && agent.spans.size >= 10, "$boot with the agent: the probe did not run: ${agent.tail()}")
    val starter = build("starter", line, true, kotlin = if (line == "3.5") kotlin2 else null)
    check(starter.probes.size == 5 && starter.spans.size >= 8, "$boot with the starter: the probe did not run: ${starter.tail()}")

    val request = "GET /io"
    val agentRequestTrace = agent.span(request).trace
    check(listOf("io work", "async work", "after delay").all { agent.childOf(it, request) }, "$boot with the agent: spans after withContext, async and delay should have the server span as parent: ${agent.spans}")
    check(listOf("handler", "io", "after-delay").all { agent.logs[it]?.trace == agentRequestTrace }, "$boot with the agent: the log lines should carry the trace ID: ${agent.logs}")
    check(listOf("io work", "async work", "after delay").all { starter.root(it, request) }, "$boot with the starter: spans after withContext, async and delay should start new traces: ${starter.spans}")
    check(starter.logs["handler"]?.trace == starter.span(request).trace && listOf("io", "after-delay").all { starter.logs[it]?.trace == "none" }, "$boot with the starter: log lines after the thread switch should have no trace ID: ${starter.logs}")
    check(starter.childOf("context io", "GET /context") && starter.logs["context-io"]?.trace == starter.span("GET /context").trace, "$boot with the starter: Context.current().asContextElement() should keep the parent and the trace ID: ${starter.span("context io")}, ${starter.logs["context-io"]}")
    testedOn("| Spans and log lines after `withContext`, `async` or a suspension, with the starter |", "Starter", "Agent")

    for ((name, run) in listOf("agent" to agent, "starter" to starter)) {
        check(run.childOf("inner before delay", "outer"), "$boot with the $name: before the suspension the span of makeCurrent should be the parent: ${run.span("inner before delay")}")
        check(run.childOf("price lookup", "GET /span") && run.childOf("lookup", "price lookup"), "$boot with the $name: the span block should make price lookup the parent of lookup: ${run.span("price lookup")}, ${run.span("lookup")}")
        check(run.probes["/io"] == "trace=null", "$boot with the $name: MDC.get(\"trace_id\") should be null: ${run.probes["/io"]}")
    }
    check(agent.childOf("inner after delay", "GET /current"), "$boot with the agent: after the suspension the server span should be the parent: ${agent.span("inner after delay")}")
    check(starter.root("inner after delay", "GET /current"), "$boot with the starter: after the suspension the span should start a new trace: ${starter.span("inner after delay")}")
    testedOn("| `span.makeCurrent()` around a suspension |", "Starter", "Agent")
    testedOn("| `MDC.get(\"trace_id\")` in code |", "Starter", "Agent")

    val plain = build("agent-without-baggage", line, false, agentArgs(false))
    check(agent.logs["baggage"]?.baggage == "t1" && plain.logs["baggage"]?.baggage == "none", "$boot with the agent: baggage should be in the log only with add-baggage: ${agent.logs["baggage"]}, ${plain.logs["baggage"]}")
    testedOn("| Baggage in log lines with the agent |", "Agent")

    if (line == "3.5") {
        val old = build("starter-kotlin19", line, true)
        check("The binary version of its metadata is 2.4.0, expected version is 1.9.0" in old.output && old.probes.isEmpty(), "Boot 3.5: the starter's opentelemetry-extension-kotlin should not compile with Kotlin 1.9: ${old.tail()}")
        check(Regex("opentelemetry-extension-kotlin/1\\.68\\.0/").containsMatchIn(old.output), "Boot 3.5: the instrumentation BOM should bring opentelemetry-extension-kotlin 1.68.0")
        val bom = read(download("org/springframework/boot/spring-boot-dependencies/${boots.getValue(line)}/spring-boot-dependencies-${boots.getValue(line)}.pom"))
        check("<opentelemetry.version>1.49.0</opentelemetry.version>" in bom && agent.childOf("lookup", "price lookup"), "Boot 3.5: with the agent, the opentelemetry-extension-kotlin 1.49.0 of Spring Boot should compile and work")
        testedOn("| `opentelemetry-extension-kotlin` with the `opentelemetry-instrumentation-bom` 2.34.0 on Spring Boot 3.5 |", "Boot 3.5")
    }
}

/** The agent from Maven Central, checked against its SHA-1. */
fun agent(): Path {
    val path = "io/opentelemetry/javaagent/opentelemetry-javaagent/$agentVersion/opentelemetry-javaagent-$agentVersion.jar"
    val jar = download(path)
    val expected = read(download("$path.sha1")).trim().take(40)
    if (!sha("SHA-1", jar).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-1 for $jar")
    return jar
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
work = Files.createTempDirectory("verify-opentelemetry")
for (line in boots.keys) probe(line)
compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
