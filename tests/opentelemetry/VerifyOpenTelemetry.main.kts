#!/usr/bin/env kotlin
/*
 * Checks the opentelemetry plugin. Run from the repository root with JDK 25:
 * kotlin tests/opentelemetry/VerifyOpenTelemetry.main.kts
 *
 * It needs the docker or the podman command, and JDK 21 for the old agent, in JAVA_HOME_21_X64 or SDKMAN. It runs the
 * OpenTelemetry Collector in a container with the configuration of patterns.md and the debug exporter, and reads what
 * arrives from its log. It builds Spring Boot 3.5 and 4.2 applications with Maven, runs them with the Java agent, with
 * the OpenTelemetry Spring Boot starter and with Spring Boot's own tracing, runs jobs with the SDK, and compares what
 * arrives with the skills. It runs the old agent on Java 21 and 25 for the upgrade, and older Collectors for their
 * defaults. It checks the documentation and every link. The Collector images it builds keep their verify-otel tags for
 * the next run. Maven, the agents and the jars are cached in $TMPDIR/verify-opentelemetry, with its own local Maven
 * repository, so ~/.m2 stays as it is.
 */

import java.io.IOException
import java.net.ServerSocket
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

val codeSkill: Path = Path.of("plugins/opentelemetry/skills/opentelemetry-code/SKILL.md")
val patterns: Path = Path.of("plugins/opentelemetry/skills/opentelemetry-code/references/patterns.md")
val pitfalls: Path = Path.of("plugins/opentelemetry/skills/opentelemetry-code/references/pitfalls.md")
val upgrade: Path = Path.of("plugins/opentelemetry/skills/opentelemetry-upgrade/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-opentelemetry")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val agentVersion = "2.34.0"
val oldAgentVersion = "1.33.6"
val sdkVersion = "1.69.1"
val collectorVersion = "0.167.0"
val mavenVersion = "3.9.16"
val collectorBase = "docker.io/otel/opentelemetry-collector"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- the Collector

lateinit var engine: String

fun engine(vararg arguments: String): Result = exec(work, listOf(engine) + arguments)

fun image(tag: String, dockerfile: String, files: Map<String, String>): Result {
    val dir = work.resolve("image-${tag.replace(':', '-')}")
    Files.createDirectories(dir)
    dir.resolve("Dockerfile").writeText(dockerfile)
    for ((name, text) in files) dir.resolve(name).writeText(text)
    return engine("build", "-t", tag, "-f", dir.resolve("Dockerfile").toString(), dir.toString())
}

fun collectorImage(tag: String, config: String, version: String = collectorVersion) {
    val built = image(tag, "FROM $collectorBase:$version\nCOPY config.yaml /etc/otelcol/config.yaml\n", mapOf("config.yaml" to config))
    check(built.exit == 0, "The Collector image $tag should build: ${built.tail()}")
}

/** The configuration of patterns.md with the debug exporter in place of the backend. */
fun debugConfig(config: String): String =
    config.replace("exporters:\n  otlp_http/backend:", "exporters:\n  debug:\n    verbosity: detailed\n  otlp_http/backend:").replace("exporters: [otlp_http/backend]", "exporters: [debug]")

/** A Collector container with its OTLP ports on local ports. */
class Collector(val name: String, image: String, options: List<String> = emptyList()) {
    val grpc: Int
    val httpPort: Int
    val ready: Boolean

    init {
        engine(*(listOf("run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::4317", "-p", "127.0.0.1::4318", "-e", "BACKEND_ENDPOINT=http://localhost:14318") + options + image).toTypedArray())
        var ok = false
        for (attempt in 1..60) {
            if ("Everything is ready" in logs()) {
                ok = true
                break
            }
            Thread.sleep(500)
        }
        ready = ok
        grpc = port(4317)
        httpPort = port(4318)
    }

    fun port(port: Int): Int = javaLines(engine("port", name, "$port").output).firstOrNull { ':' in it }?.substringAfterLast(':')?.trim()?.toIntOrNull() ?: -1

    fun logs(): String = engine("logs", name).output

    fun stop() {
        engine("stop", "-t", "2", name)
    }
}

/** One span, log record or metric from the output of the debug exporter. */
data class Item(val kind: String, val resource: Map<String, String>, val scope: String, val fields: Map<String, String>, val attributes: Map<String, String>) {
    val name: String get() = if (kind == "Metric") value("Name") ?: "" else fields["Name"] ?: ""
    fun value(key: String): String? = attributes[key]?.replace(Regex("^(Str|Int|Bool|Double)\\((.*)\\)$"), "$2")
    fun service(): String? = resource["service.name"]?.removeSurrounding("Str(", ")")
}

fun telemetry(log: String): List<Item> {
    val items = mutableListOf<Item>()
    var resource = mutableMapOf<String, String>()
    var inResource = false
    var scope = ""
    var kind: String? = null
    var fields = mutableMapOf<String, String>()
    var attributes = mutableMapOf<String, String>()
    fun flush() {
        kind?.let { items += Item(it, resource.toMap(), scope, fields.toMap(), attributes.toMap()) }
        kind = null
        fields = mutableMapOf()
        attributes = mutableMapOf()
    }
    for (line in log.lines()) {
        val header = Regex("^(Span|LogRecord|Metric) #\\d+").find(line)
        when {
            header != null -> {
                flush()
                kind = header.groupValues[1]
            }
            line.startsWith("Resource") && " #" in line -> {
                flush()
                resource = mutableMapOf()
                inResource = false
            }
            line == "Resource attributes:" -> inResource = true
            line.startsWith("Scope") -> {
                flush()
                inResource = false
            }
            line.startsWith("InstrumentationScope ") -> scope = line.removePrefix("InstrumentationScope ").trim()
            Regex("^\\d{4}-\\d\\d-\\d\\dT").containsMatchIn(line) -> {
                flush()
                inResource = false
            }
            else -> {
                val attribute = Regex("^\\s*-> ([^:]+): (.*)$").find(line)
                if (attribute != null) {
                    if (kind != null) attributes[attribute.groupValues[1].trim()] = attribute.groupValues[2].trim()
                    else if (inResource) resource[attribute.groupValues[1].trim()] = attribute.groupValues[2].trim()
                } else if (kind != null) {
                    Regex("^\\s*([A-Z][A-Za-z ]*?)\\s*: ?(.*)$").find(line)?.let { fields[it.groupValues[1]] = it.groupValues[2].trim() }
                }
            }
        }
    }
    flush()
    return items
}

class Probe(val statuses: List<Int>, val output: String, val collectorLog: String, val ready: Boolean) {
    val items = telemetry(collectorLog)
    val spans = items.filter { it.kind == "Span" }
    val logs = items.filter { it.kind == "LogRecord" }
    val metrics = items.filter { it.kind == "Metric" }
    fun named(name: String) = spans.filter { it.name == name }
    fun server() = spans.filter { it.fields["Kind"] == "Server" }
    fun summary() = "statuses ${statuses.distinct()}, ${spans.size} spans ${spans.map { it.name }.distinct()}, ${logs.size} logs, ${metrics.size} metrics, collector ready $ready, output: ${javaLines(output).filter { it.isNotBlank() }.takeLast(8).joinToString(" | ").take(1500)}"
}

fun resolve(text: String, collector: Collector) = text.replace("GRPC_PORT", "${collector.grpc}").replace("HTTP_PORT", "${collector.httpPort}")

fun javaCommand(javaHome: String) = Path.of(javaHome, "bin", "java").toString()

/** Runs [command] with [env] next to a Collector, sends [requests] requests if it is a server, and stops it with SIGTERM. */
fun probe(name: String, command: (Collector) -> List<String>, env: Map<String, String> = emptyMap(), image: String = "verify-otel-collector", requests: Int = 1, serverPort: Int? = null, settle: Long = 1000): Probe {
    val collector = Collector("verify-otel-$name", image)
    try {
        val log = Files.createTempFile(work, name, ".txt")
        val builder = ProcessBuilder(command(collector)).directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment().keys.removeIf { it.startsWith("OTEL_") || it.startsWith("MANAGEMENT_") || it in setOf("JAVA_TOOL_OPTIONS", "JAVA_OPTS", "JDK_JAVA_OPTIONS") }
        for ((key, value) in env) builder.environment()[key] = resolve(value, collector)
        val process = builder.start()
        val statuses = mutableListOf<Int>()
        if (serverPort != null) {
            for (attempt in 1..240) {
                val text = read(log)
                if ("Started ShopApplication" in text || "APPLICATION FAILED TO START" in text || !process.isAlive) break
                Thread.sleep(500)
            }
            repeat(requests) {
                statuses += try {
                    http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$serverPort/orders/7")).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString()).statusCode()
                } catch (e: IOException) {
                    -1
                }
            }
            Thread.sleep(settle)
            process.destroy()
        }
        if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        Thread.sleep(2000)
        return Probe(statuses, read(log), collector.logs(), collector.ready)
    } finally {
        collector.stop()
    }
}

fun freePort(): Int = ServerSocket(0).use { it.localPort }

/** Runs the Spring Boot [jar] with [agent] on [javaHome]. */
fun boot(name: String, jar: Path, agent: Path?, env: Map<String, String> = emptyMap(), javaHome: String = System.getProperty("java.home"), image: String = "verify-otel-collector", requests: Int = 1, properties: String? = null, settle: Long = 1000): Probe {
    val port = freePort()
    val extra = work.resolve("$name.properties")
    return probe(name, { collector ->
        val options = mutableListOf(javaCommand(javaHome))
        if (agent != null) options += "-javaagent:$agent"
        if (properties != null) {
            extra.writeText(resolve(properties, collector))
            options += "-Dspring.config.additional-location=file:$extra"
        }
        options + listOf("-Dserver.port=$port", "-jar", jar.toString())
    }, env, image, requests, port, settle)
}

// ---------------------------------------------------------------- applications

val shopApplication = """
package com.acme.shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }
}
""".trimStart()

val orderController = """
package com.acme.shop;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {
    private static final Logger log = LoggerFactory.getLogger(OrderController.class);
    private final ExecutorService pricingExecutor;
    private final Pricing pricing;

    OrderController(ExecutorService pricingExecutor, Pricing pricing) {
        this.pricingExecutor = pricingExecutor;
        this.pricing = pricing;
    }

    @GetMapping("/orders/{id}")
    String order(@PathVariable long id) throws Exception {
        log.info("looking up order {}", id);
        Span global = GlobalOpenTelemetry.getTracer("shop").spanBuilder("global span").startSpan();
        log.info("global span recording {}", global.isRecording());
        global.end();
        return pricingExecutor.submit(() -> pricing.price(id)).get();
    }
}
""".trimStart()

fun wrappedExecutor(): String = code(read(patterns), "// otel: executor", "java")

fun plainExecutor(): String {
    val wrapped = wrappedExecutor()
    val plain = wrapped.replace("import io.opentelemetry.context.Context;\n", "").replace("Context.taskWrapping(Executors.newFixedThreadPool(4))", "Executors.newFixedThreadPool(4)")
    check(plain != wrapped && "Context" !in plain, "The executor of patterns.md should wrap Executors.newFixedThreadPool(4) with Context.taskWrapping")
    return plain
}

fun applicationProperties(): String = "spring.application.name=shop-app\n" + code(read(patterns), "# otel: log correlation", "properties")

fun web(line: String) = if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web"

fun dependency(group: String, artifact: String, version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${version?.let { "<version>$it</version>" } ?: ""}</dependency>"

fun bootPom(line: String, dependencies: String, java: Int = 25) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>$java</java.version></properties>
$dependencies
  <build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>
</project>
""".trimStart()

/** Builds a Spring Boot application with the controller, Pricing of patterns.md and an executor, and returns its jar. */
fun shop(name: String, pom: String, executor: String): Path? {
    val dir = project(name, mapOf(
        "pom.xml" to pom,
        "src/main/java/com/acme/shop/ShopApplication.java" to shopApplication,
        "src/main/java/com/acme/shop/OrderController.java" to orderController,
        "src/main/java/com/acme/shop/Pricing.java" to code(read(patterns), "// otel: with span", "java"),
        "src/main/java/com/acme/shop/ExecutorConfiguration.java" to executor,
        "src/main/resources/application.properties" to applicationProperties(),
    ))
    val built = exec(dir, mvn("package", "-DskipTests"))
    val jar = dir.resolve("target/shop-1.0.jar")
    check(built.exit == 0 && jar.exists(), "$name should build: ${built.tail()}")
    return jar.takeIf { it.exists() }
}

fun agentShop(line: String, java: Int = 25): Path? = shop("agent-$line-java$java", bootPom(line, "  <dependencies>${dependency("org.springframework.boot", web(line))}${dependency("io.opentelemetry.instrumentation", "opentelemetry-instrumentation-annotations", agentVersion)}</dependencies>", java), plainExecutor())

fun agent(version: String): Path {
    val path = "io/opentelemetry/javaagent/opentelemetry-javaagent/$version/opentelemetry-javaagent-$version.jar"
    val jar = download(path)
    val expected = read(download("$path.sha1")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-1", jar).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-1 for $jar")
    return jar
}

// ---------------------------------------------------------------- the agent

val traceIdPattern = Regex("\\[([0-9a-f]{32}) ([0-9a-f]{16})\\] ")

fun failedToExport(output: String) = Regex("Failed to export \\d+ (spans|logs|metrics)\\. The request could not be executed\\.").containsMatchIn(output)

/** The server span and the span of Pricing from the executor thread, in the same trace. */
fun checkChild(probe: Probe, what: String) {
    val servers = probe.server().filter { it.name == "GET /orders/{id}" }
    check(servers.isNotEmpty() && probe.statuses.all { it == 200 }, "$what: the server span should arrive: ${probe.summary()}")
    for (server in servers) {
        val child = probe.named("price lookup").firstOrNull { it.fields["Trace ID"] == server.fields["Trace ID"] }
        check(child != null && child.fields["Parent ID"] == server.fields["ID"] && child.value("order.id") == "7", "$what: the span of Pricing should be a child of the server span, with order.id: $child")
    }
}

/** With the agent, GlobalOpenTelemetry is the agent's: its span records and arrives below the server span. */
fun checkGlobal(probe: Probe, what: String) {
    val global = probe.named("global span")
    val servers = probe.server().map { it.fields["ID"] }
    check(global.isNotEmpty() && global.all { it.fields["Parent ID"] in servers } && "global span recording true" in probe.output, "$what: the span of GlobalOpenTelemetry should arrive below the server span: ${probe.summary()}")
}

fun agentPattern(jar: Path) {
    val md = read(patterns)
    val script = code(md, "# otel: agent", "sh")
    check("java -javaagent:/opt/otel/opentelemetry-javaagent.jar -jar shop.jar" in script, "The agent pattern should start the jar with -javaagent")
    val env = javaLines(script).filter { it.startsWith("export ") }.associate { it.removePrefix("export ").substringBefore('=') to it.substringAfter('=') }
    check(env["OTEL_EXPORTER_OTLP_ENDPOINT"] == "http://otel-collector:4318", "The agent pattern should send to port 4318: $env")
    val resolved = env.mapValues { (_, value) -> value.replace("http://otel-collector:4318", "http://localhost:HTTP_PORT") }
    // a short run exports the JVM gauges only with a short interval
    val probe = boot("agent-pattern", jar, agent(agentVersion), resolved + ("OTEL_METRIC_EXPORT_INTERVAL" to "1000"), requests = 40, settle = 3000)
    checkGlobal(probe, "Spring Boot 4.2 with the agent")
    val servers = probe.server()
    check(servers.size in 2..22, "About one request in four should be sampled with parentbased_traceidratio 0.25: ${servers.size} of 40")
    check("About one request in four has spans with the sampler above." in md, "patterns.md should say what the sampler keeps")
    checkChild(probe, "The agent pattern")
    val server = servers.firstOrNull()
    val expected = mapOf("http.request.method" to "GET", "http.route" to "/orders/{id}", "url.path" to "/orders/7", "http.response.status_code" to "200")
    for ((key, value) in expected) {
        check(server?.value(key) == value, "The server span should have $key=$value: ${server?.attributes}")
    }
    check("| Spans | `GET /orders/{id}`, kind `Server`, with `http.request.method`, `http.route`, `url.path`, `http.response.status_code`;" in md, "patterns.md should list the attributes of the server span")
    val resource = server?.resource ?: emptyMap()
    check(server?.service() == "shop" && resource["service.version"] == "Str(1.0)" && resource["deployment.environment.name"] == "Str(production)", "The resource should have the service name, the version of the jar and the environment: $resource")
    val lookup = probe.logs.firstOrNull { it.fields["Body"] == "Str(looking up order 7)" && servers.any { s -> s.fields["Trace ID"] == it.fields["Trace ID"] } }
    check(lookup != null && lookup.fields["Span ID"]?.length == 16, "The log line of a sampled request should arrive with its trace ID and span ID")
    check(probe.logs.any { it.fields["Body"]?.contains("Started ShopApplication") == true }, "The log lines of the start should arrive")
    val metrics = probe.metrics.map { it.name }.toSet()
    for (metric in listOf("http.server.request.duration", "jvm.memory.used", "jvm.gc.duration", "jvm.thread.count")) {
        check(metric in metrics && "`$metric`" in md, "The metric $metric should arrive and be named in patterns.md: $metrics")
    }
    val correlated = javaLines(probe.output).filter { "looking up order 7" in it }
    val sampledLine = correlated.mapNotNull { traceIdPattern.find(it) }.firstOrNull { match -> servers.any { it.fields["Trace ID"] == match.groupValues[1] } }
    check(correlated.size == 40 && sampledLine != null, "The log lines should carry the trace ID and span ID: ${correlated.take(2)}")
    check(correlated.all { Regex("\\[[0-9a-f]{32} [0-9a-f]{16}\\] \\S*OrderController").containsMatchIn(it) || "[ ] " in it }, "The correlation pattern should end with a space before the logger: ${correlated.take(2)}")
}

fun agentPitfalls(jar: Path) {
    val agentJar = agent(agentVersion)
    // defaults: the service name of Spring Boot, every trace, logs of the start
    val defaults = boot("agent-defaults", jar, agentJar, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT"), requests = 5)
    check(defaults.server().size == 5, "The agent should keep every trace by default: ${defaults.summary()}")
    check("the default keeps every trace" in read(codeSkill), "opentelemetry-code should say that every trace is kept by default")
    check(defaults.spans.isNotEmpty() && defaults.spans.all { it.service() == "shop-app" }, "The agent should take spring.application.name as service name: ${defaults.spans.map { it.service() }.distinct()}")
    testedOn(pitfalls, "| No `OTEL_SERVICE_NAME` |", "Agent")
    check(defaults.logs.any { it.fields["Body"]?.contains("Started ShopApplication") == true }, "The agent should export the log lines of the start")
    check(defaults.named("OrderController.order").isEmpty(), "Agent $agentVersion should not create controller spans")
    val quiet = boot("agent-no-logs", jar, agentJar, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT", "OTEL_LOGS_EXPORTER" to "none", "OTEL_INSTRUMENTATION_COMMON_EXPERIMENTAL_CONTROLLER_TELEMETRY_ENABLED" to "true"))
    check(quiet.logs.isEmpty() && quiet.spans.isNotEmpty(), "OTEL_LOGS_EXPORTER=none should stop the logs: ${quiet.summary()}")
    testedOn(pitfalls, "| The agent and log shipping from files |", "Agent")
    val controller = quiet.named("OrderController.order").firstOrNull()
    val server = quiet.server().firstOrNull()
    check(controller != null && controller.fields["Parent ID"] == server?.fields?.get("ID"), "The controller flag should bring back the controller span below the server span: ${quiet.summary()}")
    check("`OTEL_INSTRUMENTATION_COMMON_EXPERIMENTAL_CONTROLLER_TELEMETRY_ENABLED=true`" in read(upgrade), "opentelemetry-upgrade should name the controller flag")

    // port 4317 without the protocol
    val grpcPort = boot("agent-grpc-port", jar, agentJar, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT"))
    check(grpcPort.items.isEmpty() && grpcPort.statuses == listOf(200) && failedToExport(grpcPort.output), "The agent should send nothing to port 4317 and log the failure: ${grpcPort.summary()}")
    check("`The request could not be executed.`" in read(pitfalls), "pitfalls.md should quote the failure")
    val grpc = boot("agent-grpc", jar, agentJar, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT", "OTEL_EXPORTER_OTLP_PROTOCOL" to "grpc"))
    check(grpc.server().size == 1, "The agent should send to port 4317 with OTEL_EXPORTER_OTLP_PROTOCOL=grpc: ${grpc.summary()}")
    testedOn(pitfalls, "| The agent sends to port 4317 |", "Agent")

    // a Collector that listens on localhost
    val local = boot("agent-local-collector", jar, agentJar, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT"), image = "verify-otel-collector-default")
    check(local.items.isEmpty() && failedToExport(local.output), "Nothing should reach a Collector without endpoint: ${local.summary()}")
    check("\"endpoint\": \"127.0.0.1:4317\"" in local.collectorLog && "\"endpoint\": \"127.0.0.1:4318\"" in local.collectorLog, "Collector $collectorVersion should listen on 127.0.0.1 without endpoint")
    check("It listens on `127.0.0.1:4317` inside the container" in read(pitfalls), "pitfalls.md should name the address")
    testedOn(pitfalls, "| A Collector receiver without `endpoint` |", "Collector")
}

// ---------------------------------------------------------------- the Spring Boot starter

fun starter(line: String) {
    val md = read(patterns)
    val block = code(md, "<!-- otel: starter -->", "xml")
    check("<version>$agentVersion</version>" in block, "The starter pattern should use the BOM $agentVersion")
    check("On Spring Boot 3.5 the AspectJ starter is `spring-boot-starter-aop`." in md, "patterns.md should name the AspectJ starter of Spring Boot 3.5")
    val adapted = if (line == "3.5") block.replace("spring-boot-starter-aspectj", "spring-boot-starter-aop") else block
    val withoutAspectj = adapted.replace(Regex("\\s*<dependency>\\s*<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot-starter-(aspectj|aop)</artifactId>\\s*</dependency>"), "")
    check(withoutAspectj != adapted, "The starter pattern should add the AspectJ starter")
    fun pom(dependencies: String): String {
        val extra = dependency("org.springframework.boot", web(line)) + dependency("io.opentelemetry.instrumentation", "opentelemetry-instrumentation-annotations")
        val end = dependencies.lastIndexOf("</dependencies>")
        return bootPom(line, dependencies.substring(0, end) + extra + dependencies.substring(end))
    }
    val properties = code(md, "# otel: starter properties", "properties")
    check("otel.exporter.otlp.endpoint=http://otel-collector:4318" in properties, "The starter properties should send to port 4318")
    val resolved = properties.replace("http://otel-collector:4318", "http://localhost:HTTP_PORT")
    val token = "Boot $line"

    val plain = shop("starter-$line-plain", pom(withoutAspectj), wrappedExecutor())
    if (plain != null) {
        val probe = boot("starter-$line-plain", plain, null, properties = resolved)
        check(probe.server().size == 1 && probe.named("price lookup").isEmpty(), "Spring Boot $line: without AspectJ the starter should create no span for @WithSpan: ${probe.summary()}")
        testedOn(pitfalls, "| `@WithSpan` with the starter but without AspectJ |", token)
        val server = probe.server().firstOrNull()
        check(server?.service() == "shop-app" && server?.resource?.get("deployment.environment.name") == "Str(production)", "Spring Boot $line: the starter should take spring.application.name and the attributes of the properties: ${server?.resource}")
        testedOn(pitfalls, "| No `OTEL_SERVICE_NAME` |", "Starter")
        check(probe.logs.any { it.fields["Body"] == "Str(looking up order 7)" && it.fields["Trace ID"] == server?.fields?.get("Trace ID") }, "Spring Boot $line: the starter should export the log lines with the trace ID")
    }
    val raw = shop("starter-$line-raw", pom(adapted), plainExecutor())
    if (raw != null) {
        val probe = boot("starter-$line-raw", raw, null, properties = resolved)
        val server = probe.server().firstOrNull()
        val lookup = probe.named("price lookup").firstOrNull()
        check(server != null && lookup != null && lookup.fields["Trace ID"] != server.fields["Trace ID"] && lookup.fields["Parent ID"].isNullOrEmpty(), "Spring Boot $line: with a plain executor the span of Pricing should start a new trace: ${probe.summary()}")
        testedOn(pitfalls, "| An executor from `Executors.newFixedThreadPool` with the starter |", token)
    }
    val wrapped = shop("starter-$line-wrapped", pom(adapted), wrappedExecutor())
    if (wrapped != null) {
        val probe = boot("starter-$line-wrapped", wrapped, null, properties = resolved)
        checkChild(probe, "Spring Boot $line, the starter with Context.taskWrapping")
        check(probe.named("global span").isEmpty() && "global span recording false" in probe.output && "global span recording true" !in probe.output, "Spring Boot $line: with the starter, the tracer of GlobalOpenTelemetry should be a no-op: ${probe.summary()}")
        testedOn(pitfalls, "| `GlobalOpenTelemetry.getTracer(...)` with the starter |", token)
        val server = probe.server().firstOrNull()
        val logLine = javaLines(probe.output).firstOrNull { "looking up order 7" in it }
        check(server != null && logLine != null && traceIdPattern.find(logLine)?.groupValues?.get(1) == server.fields["Trace ID"], "Spring Boot $line: the starter should put the trace ID in the log line: $logLine")
    }
}

// ---------------------------------------------------------------- the agent with Spring Boot's tracing

fun mixed() {
    val jar = shop("mixed-4.2", bootPom("4.2", "  <dependencies>${dependency("org.springframework.boot", "spring-boot-starter-webmvc")}${dependency("org.springframework.boot", "spring-boot-starter-opentelemetry")}${dependency("io.opentelemetry.instrumentation", "opentelemetry-instrumentation-annotations", agentVersion)}</dependencies>"), plainExecutor()) ?: return
    val env = mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT", "MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT/v1/traces")
    val both = boot("mixed", jar, agent(agentVersion), env)
    val names = both.server().map { it.name }.sorted()
    check(names == listOf("GET /orders/{id}", "http get /orders/{id}") && both.server().map { it.fields["Trace ID"] }.distinct().size == 1, "The agent and Spring Boot's tracing should both create a server span in one trace: ${both.summary()}")
    check(both.named("http get /orders/{id}").firstOrNull()?.scope?.startsWith("org.springframework.boot") == true, "The second server span should come from Spring Boot")
    val off = boot("mixed-off", jar, agent(agentVersion), env + ("MANAGEMENT_TRACING_EXPORT_ENABLED" to "false"))
    check(off.server().map { it.name } == listOf("GET /orders/{id}"), "management.tracing.export.enabled=false should leave the span of the agent: ${off.summary()}")
    checkChild(off, "The agent with Spring Boot's tracing switched off")
    check("`management.tracing.export.enabled=false`" in read(pitfalls), "pitfalls.md should name the property")
    testedOn(pitfalls, "| The agent together with `spring-boot-starter-opentelemetry` |", "Boot 4.2")
}

// ---------------------------------------------------------------- the SDK

val manualJob = """
package com.acme.batch;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;

public class ManualJob {
    public static void main(String[] args) {
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder().setEndpoint(args[0]).build()).build())
                .build();
        Span span = provider.get("com.acme.batch").spanBuilder("import orders").startSpan();
        span.end();
        if (args[1].equals("close")) {
            provider.close();
        }
    }
}
""".trimStart()

fun sdk() {
    val md = read(patterns)
    val pom = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>batch</artifactId>
  <version>1.0</version>
  <properties><maven.compiler.release>25</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
  <dependencyManagement><dependencies><dependency><groupId>io.opentelemetry</groupId><artifactId>opentelemetry-bom</artifactId><version>$sdkVersion</version><type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>
  <dependencies>
    ${dependency("io.opentelemetry", "opentelemetry-sdk-extension-autoconfigure")}
    ${dependency("io.opentelemetry", "opentelemetry-exporter-otlp")}
  </dependencies>
  <build><plugins>
    <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-dependency-plugin</artifactId><version>3.9.0</version><executions><execution><phase>package</phase><goals><goal>copy-dependencies</goal></goals></execution></executions></plugin>
  </plugins></build>
</project>
""".trimStart()
    check("`opentelemetry-sdk-extension-autoconfigure` and `opentelemetry-exporter-otlp` from the `opentelemetry-bom`" in flat(md), "patterns.md should name the SDK artifacts")
    val dir = project("sdk", mapOf("pom.xml" to pom, "src/main/java/com/acme/batch/OrderImport.java" to code(md, "// otel: sdk job", "java"), "src/main/java/com/acme/batch/ManualJob.java" to manualJob))
    val built = exec(dir, mvn("package"))
    check(built.exit == 0, "The SDK job should build: ${built.tail()}")
    if (built.exit != 0) return
    val classpath = "${dir.resolve("target/classes")}:${dir.resolve("target/dependency")}/*"
    fun job(name: String, env: Map<String, String>, main: String = "com.acme.batch.OrderImport", vararg arguments: String, image: String = "verify-otel-collector") =
        probe(name, { collector -> listOf(javaCommand(System.getProperty("java.home")), "-cp", classpath, main) + arguments.map { resolve(it, collector) } }, env, image)

    val script = code(md, "# otel: sdk environment", "sh")
    val env = javaLines(script).filter { it.startsWith("export ") }.associate { it.removePrefix("export ").substringBefore('=') to it.substringAfter('=').replace("http://otel-collector:4318", "http://localhost:HTTP_PORT") }
    check(env["OTEL_EXPORTER_OTLP_PROTOCOL"] == "http/protobuf", "The SDK environment should set the protocol: $env")
    val pattern = job("sdk-pattern", env)
    val span = pattern.named("import orders").firstOrNull()
    check(span != null && span.service() == "order-import" && span.value("orders.count") == "42" && pattern.output.isBlank(), "The SDK job should send its span with the service name: ${pattern.summary()}")
    check("The autoconfigured SDK registers a shutdown hook that flushes the span when the job ends." in md, "patterns.md should say that the shutdown hook flushes")

    val withoutProtocol = job("sdk-http-port", env - "OTEL_EXPORTER_OTLP_PROTOCOL")
    check(withoutProtocol.items.isEmpty() && withoutProtocol.output.isBlank(), "The SDK should send nothing to port 4318 without the protocol, and log nothing: ${withoutProtocol.summary()}")
    testedOn(pitfalls, "| The SDK sends to port 4318 |", "SDK")
    val grpcDefault = job("sdk-grpc", mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT", "OTEL_METRICS_EXPORTER" to "none", "OTEL_LOGS_EXPORTER" to "none"))
    val unnamed = grpcDefault.named("import orders").firstOrNull()
    check(unnamed?.service() == "unknown_service:java", "The SDK should send to port 4317 by default, as unknown_service:java without a name: ${grpcDefault.summary()}")
    testedOn(pitfalls, "| No `OTEL_SERVICE_NAME` |", "SDK")
    check("`unknown_service:java`" in read(pitfalls), "pitfalls.md should name unknown_service:java")

    val unclosed = job("sdk-unclosed", emptyMap(), "com.acme.batch.ManualJob", "http://localhost:HTTP_PORT/v1/traces", "open")
    val closed = job("sdk-closed", emptyMap(), "com.acme.batch.ManualJob", "http://localhost:HTTP_PORT/v1/traces", "close")
    check(unclosed.spans.isEmpty() && closed.named("import orders").size == 1, "A hand-built SDK should lose its span without close(): ${unclosed.summary()} / ${closed.summary()}")
    testedOn(pitfalls, "| An SDK built by hand without `close()` |", "SDK")
}

// ---------------------------------------------------------------- the Collector configuration

fun collectors(config: String) {
    // the pattern in front of a backend Collector, in one network namespace
    // the backend gives up its own metrics port 8888, which the front needs in the same namespace
    val backend = debugConfig(config).replace("0.0.0.0:4317", "0.0.0.0:14317").replace("0.0.0.0:4318", "0.0.0.0:14318")
        .replace("\nservice:\n", "\nservice:\n  telemetry:\n    metrics:\n      level: none\n")
    collectorImage("verify-otel-collector-backend", backend)
    collectorImage("verify-otel-collector-pattern", config)
    val back = Collector("verify-otel-backend", "verify-otel-collector-backend")
    try {
        val frontPort = back.port(4318)
        engine("run", "--rm", "-d", "--name", "verify-otel-front", "--network", "container:verify-otel-backend", "-e", "BACKEND_ENDPOINT=http://localhost:14318", "verify-otel-collector-pattern")
        try {
            var frontLog = ""
            for (attempt in 1..60) {
                frontLog = engine("logs", "verify-otel-front").output
                if ("Everything is ready" in frontLog) break
                Thread.sleep(500)
            }
            val dir = work.resolve("sdk")
            val classpath = "${dir.resolve("target/classes")}:${dir.resolve("target/dependency")}/*"
            val job = ProcessBuilder(javaCommand(System.getProperty("java.home")), "-cp", classpath, "com.acme.batch.ManualJob", "http://localhost:$frontPort/v1/traces", "close").redirectErrorStream(true).start()
            job.waitFor(60, TimeUnit.SECONDS)
            Thread.sleep(3000)
            frontLog = engine("logs", "verify-otel-front").output
            val arrived = telemetry(back.logs()).filter { it.name == "import orders" }
            check("Everything is ready" in frontLog && arrived.size == 1, "The Collector of patterns.md should batch and forward the span: ${arrived.size} spans, ${javaLines(frontLog).takeLast(5)}")
            check("deprecated" !in frontLog.lowercase(), "The Collector of patterns.md should log no deprecation: ${javaLines(frontLog).filter { "deprecated" in it.lowercase() }.take(2)}")
        } finally {
            engine("stop", "-t", "2", "verify-otel-front")
        }
    } finally {
        back.stop()
    }

    // the deprecated batch processor and exporter name
    val old = config.replace("otlp_http/backend", "otlphttp/backend").replace("processors:\n  memory_limiter:", "processors:\n  batch:\n  memory_limiter:").replace("processors: [memory_limiter]", "processors: [memory_limiter, batch]")
    collectorImage("verify-otel-collector-old", old)
    val deprecated = Collector("verify-otel-old", "verify-otel-collector-old")
    val log = deprecated.logs()
    deprecated.stop()
    val text = read(upgrade)
    for (message in listOf("The batch processor is deprecated. Use exporter-level batching or the queue_batch processor.", "\"otlphttp\" alias is deprecated; use \"otlp_http\" instead")) {
        check(message in log && "`$message`" in text, "The Collector should log, and opentelemetry-upgrade quote: $message")
    }

    // the default endpoint of older Collectors
    val minimal = "receivers:\n  otlp:\n    protocols:\n      grpc:\n      http:\nexporters:\n  debug:\nservice:\n  pipelines:\n    traces:\n      receivers: [otlp]\n      exporters: [debug]\n"
    for ((version, address) in listOf("0.103.0" to "0.0.0.0", "0.104.0" to "localhost")) {
        collectorImage("verify-otel-collector-$version", minimal, version)
        val collector = Collector("verify-otel-$version", "verify-otel-collector-$version")
        val logs = collector.logs()
        collector.stop()
        check("\"endpoint\": \"$address:4317\"" in logs, "Collector $version should listen on $address without endpoint")
    }
    check("| Receiver without `endpoint` | `0.0.0.0` up to 0.103.0 | `localhost` from 0.104.0, `127.0.0.1` in $collectorVersion |" in text, "opentelemetry-upgrade should give the default endpoint of each version")
}

// ---------------------------------------------------------------- the upgrade from agent 1.x

fun upgradeAgent(jar25: Path?) {
    val text = read(upgrade)
    val old = agent(oldAgentVersion)
    if (jar25 != null) {
        val java25 = boot("old-agent-java25", jar25, old, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT"))
        check(java25.statuses == listOf(200) && "java.lang.reflect.InaccessibleObjectException" in java25.output && java25.spans.isEmpty(), "Agent $oldAgentVersion on Java 25 should fail with InaccessibleObjectException and send no spans: ${java25.summary()}")
        check("| Java 25 | Starts the application, but the agent fails with `InaccessibleObjectException` and sends no spans | Works |" in text, "opentelemetry-upgrade should describe the old agent on Java 25")
    }
    val jdk21 = jdk(21)
    if (jdk21 == null) {
        notes += "No JDK 21 found: the comparison of the agents on Java 21 was not run"
        return
    }
    val jar = agentShop("3.5", 21) ?: return
    val interval = "OTEL_METRIC_EXPORT_INTERVAL" to "1000"
    val before = boot("old-agent", jar, old, mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT", interval), javaHome = jdk21, settle = 3000)
    val after = boot("new-agent", jar, agent(agentVersion), mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT", interval), javaHome = jdk21, settle = 3000)
    val grpcPort = boot("new-agent-grpc-port", jar, agent(agentVersion), mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:GRPC_PORT"), javaHome = jdk21)
    check(before.server().size == 1 && after.server().size == 1 && grpcPort.items.isEmpty(), "Agent $oldAgentVersion should send to 4317 and agent $agentVersion to 4318 by default: ${before.summary()} / ${after.summary()} / ${grpcPort.summary()}")
    check("| Default protocol | `grpc` on 4317 | `http/protobuf` on 4318 |" in text, "opentelemetry-upgrade should give the default protocols")
    val oldServer = before.server().firstOrNull()
    val newServer = after.server().firstOrNull()
    check(before.named("OrderController.order").firstOrNull()?.fields?.get("Parent ID") == oldServer?.fields?.get("ID") && after.named("OrderController.order").isEmpty(), "Agent $oldAgentVersion should create controller spans, $agentVersion not")
    check("| Controller spans | `OrderController.order` below the server span | None |" in text, "opentelemetry-upgrade should describe the controller spans")
    for ((label, oldName, newName) in listOf(Triple("HTTP method", "http.method", "http.request.method"), Triple("Status code", "http.status_code", "http.response.status_code"), Triple("Path", "http.target", "url.path"))) {
        check(oldServer?.attributes?.containsKey(oldName) == true && newServer?.attributes?.containsKey(newName) == true && newServer?.attributes?.containsKey(oldName) == false, "$label: $oldName should become $newName: ${oldServer?.attributes?.keys} / ${newServer?.attributes?.keys}")
        check("| $label | `$oldName` | `$newName` | Change queries |" in text, "opentelemetry-upgrade should have the row for $label")
    }
    check(oldServer?.attributes?.containsKey("net.sock.peer.addr") == true && newServer?.attributes?.keys?.containsAll(listOf("network.peer.address", "client.address")) == true, "net.sock.peer.addr should become network.peer.address and client.address")
    check("| Client address | `net.sock.peer.addr` | `network.peer.address`, `client.address` |" in text, "opentelemetry-upgrade should have the row for the client address")
    fun metric(probe: Probe, name: String) = probe.metrics.firstOrNull { it.name == name }
    val oldDuration = metric(before, "http.server.duration")
    val newDuration = metric(after, "http.server.request.duration")
    check(oldDuration?.value("Unit") == "ms" && newDuration?.value("Unit") == "s" && metric(after, "http.server.duration") == null, "http.server.duration in ms should become http.server.request.duration in s: ${oldDuration?.attributes} / ${newDuration?.attributes}")
    check("| HTTP metric | `http.server.duration` in milliseconds | `http.server.request.duration` in seconds |" in text, "opentelemetry-upgrade should have the row for the HTTP metric")
    val oldMemory = before.metrics.filter { it.name == "process.runtime.jvm.memory.usage" }.flatMap { it.attributes.keys }.toSet()
    val newMemory = after.metrics.filter { it.name == "jvm.memory.used" }.flatMap { it.attributes.keys }.toSet()
    check(oldMemory.containsAll(listOf("pool", "type")) && newMemory.containsAll(listOf("jvm.memory.pool.name", "jvm.memory.type")) && after.metrics.none { it.name.startsWith("process.runtime.jvm") }, "The JVM memory metric should be renamed with its attributes: $oldMemory / $newMemory")
    check("| JVM metrics | `process.runtime.jvm.memory.usage` with `pool` and `type` | `jvm.memory.used` with `jvm.memory.pool.name` and `jvm.memory.type` |" in text, "opentelemetry-upgrade should have the row for the JVM metrics")
    check(before.logs.isEmpty() && after.logs.isNotEmpty(), "Agent $oldAgentVersion should export no logs, $agentVersion should: ${before.logs.size} / ${after.logs.size}")
    check("| Logs | Not exported | Every log line over OTLP |" in text, "opentelemetry-upgrade should have the row for the logs")
    check(oldServer?.resource?.containsKey("service.version") == false && newServer?.resource?.get("service.version") == "Str(1.0)", "Agent $agentVersion should add service.version: ${oldServer?.resource?.keys} / ${newServer?.resource?.keys}")
    check(newServer != null && newServer.resource["process.runtime.version"]?.startsWith("Str(21.") == true, "The comparison should run on Java 21")
    checkChild(after, "Agent $agentVersion on Java 21")
}

fun jdk(feature: Int): String? {
    System.getenv("JAVA_HOME_${feature}_X64")?.let { if (Path.of(it, "bin/java").exists()) return it }
    val sdkman = Path.of(System.getProperty("user.home"), ".sdkman/candidates/java")
    if (!Files.isDirectory(sdkman)) return null
    return Files.list(sdkman).use { list -> list.filter { it.fileName.toString().startsWith("$feature.") && it.resolve("bin/java").exists() }.findFirst().orElse(null)?.toString() }
}

// ---------------------------------------------------------------- documentation

fun text(url: String): String = flat(get(url).replace(Regex("<[^>]*>"), " "))

fun sources() {
    val configuration = text("https://opentelemetry.io/docs/languages/java/configuration/")
    check(Regex("otel\\.exporter\\.otlp\\.protocol The transport protocol .{0,120}grpc and http/protobuf \\. grpc").containsMatchIn(configuration), "The SDK documentation should give grpc as the default protocol")
    check(Regex("otel\\.metric\\.export\\.interval .{0,100}60000").containsMatchIn(configuration), "The SDK documentation should give 60000 ms as the metric interval")
    check(Regex("otel\\.traces\\.sampler .{0,250}parentbased_always_on").containsMatchIn(configuration), "The SDK documentation should give parentbased_always_on as the default sampler")
    check("`OTEL_METRIC_EXPORT_INTERVAL=1000`, 60 s by default" in read(codeSkill), "opentelemetry-code should give the default metric interval")
    check("Native image applications for which the OpenTelemetry Java agent does not work" in text("https://opentelemetry.io/docs/zero-code/java/spring-boot-starter/"), "The starter documentation should name native images")
    check("sending_queue" in get("https://opentelemetry.io/blog/2026/collector-batching-migration/"), "The batching migration should use sending_queue")
    val migration = text("https://opentelemetry.io/docs/specs/semconv/non-normative/http-migration/")
    check("http.request.method" in migration && "http.server.request.duration" in migration, "The HTTP migration should name the new attribute and metric")
    for ((path, version) in listOf("io/opentelemetry/javaagent/opentelemetry-javaagent" to agentVersion, "io/opentelemetry/opentelemetry-bom" to sdkVersion)) {
        val latest = Regex("<release>([^<]+)<").find(get("$central$path/maven-metadata.xml"))?.groupValues?.get(1)
        if (latest != null && latest != version) notes += "${path.substringAfterLast('/')} $latest is out, the skills name $version"
    }
    val md = read(patterns)
    check("Each example ran on Java 25 against Collector $collectorVersion, with agent and starter $agentVersion and SDK $sdkVersion, the Spring Boot ones with ${boots.getValue("3.5")} and ${boots.getValue("4.2")}." in flat(md), "patterns.md should name the versions")
    check("$oldAgentVersion" in read(upgrade) && "$agentVersion" in read(upgrade), "opentelemetry-upgrade should name both agents")
}

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/opentelemetry")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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
work = Files.createTempDirectory("verify-opentelemetry")
sources()
val collectorConfig = code(read(patterns), "# otel: collector", "yaml")
collectorImage("verify-otel-collector", debugConfig(collectorConfig))
collectorImage("verify-otel-collector-default", debugConfig(collectorConfig).replace(Regex("\\n\\s*endpoint: 0\\.0\\.0\\.0:431[78]"), ""))
val agent42 = agentShop("4.2")
val agent35 = agentShop("3.5")
if (agent42 != null) {
    agentPattern(agent42)
    agentPitfalls(agent42)
}
if (agent35 != null) {
    val probe = boot("agent-3.5", agent35, agent(agentVersion), mapOf("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://localhost:HTTP_PORT"))
    checkChild(probe, "Spring Boot 3.5 with the agent")
    checkGlobal(probe, "Spring Boot 3.5 with the agent")
}
for (line in boots.keys) starter(line)
mixed()
sdk()
collectors(collectorConfig)
upgradeAgent(agent42)
links()
compareTestedOn(pitfalls)
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
