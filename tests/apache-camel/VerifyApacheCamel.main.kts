#!/usr/bin/env kotlin
/*
 * Checks the apache-camel plugin. Run from the repository root with JDK 21:
 * kotlin tests/apache-camel/VerifyApacheCamel.main.kts
 *
 * Camel 4.18 supports Java 17 and 21, and the Artemis broker of Spring Boot 3.5 does not start on Java 25, so the
 * projects run on JDK 21. The check reads the Camel releases from Maven Central and the Camel release notes, and compares
 * them with the version table. Then it builds Maven projects for Camel 4.18 on Spring Boot 3.5 and Camel 4.24 on Spring
 * Boot 4.2: the routes of examples.md with a probe for each pitfall, the replacements of examples.md without Camel with a
 * probe for each difference, and an application without a web server, run with and without Camel's run controller and
 * with and without virtual threads. It runs the search of camel-to-spring-boot on samples and checks every link. Everything
 * is cached in $TMPDIR/verify-apache-camel, with its own local Maven repository, so ~/.m2 stays as it is. It needs no
 * Docker: the brokers are the embedded Artemis of Spring Boot and the embedded Kafka of spring-kafka-test.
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
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/apache-camel/skills/camel-code")
val migrate: Path = Path.of("plugins/apache-camel/skills/camel-to-spring-boot")
val codeFile: Path = code.resolve("SKILL.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val migrateFile: Path = migrate.resolve("SKILL.md")
val mappingFile: Path = migrate.resolve("references/mapping.md")
val examplesFile: Path = migrate.resolve("references/examples.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-apache-camel")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val camel418 = "4.18.6"
val camel424 = "4.24.0"
val mavenVersion = "3.9.16"
val pairs = listOf(boot35 to camel418, boot42 to camel424)

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun camelSpringBoot(camel: String): String {
    val parent = property(read(download("org/apache/camel/camel-parent/$camel/camel-parent-$camel.pom")), "spring-boot-version")
    if (parent != "missing") return parent
    return property(read(download("org/apache/camel/springboot/spring-boot/$camel/spring-boot-$camel.pom")), "spring-boot-version")
}

fun versions() {
    val skill = read(codeFile)
    val releases = versionsOf("org/apache/camel/springboot/camel-spring-boot-bom").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    val rows = Regex("(?m)^\\| (4\\.\\d+) \\| (\\d\\.\\d) \\| ([\\d, ]+) \\| (yes|no) \\|$").findAll(skill).toList()
    check(rows.map { it.groupValues[1] } == listOf("4.14", "4.18", "4.22", "4.24"), "camel-code should list Camel 4.14, 4.18, 4.22 and 4.24: ${rows.map { it.groupValues[1] }}")
    for (row in rows) {
        val (line, boot, java, lts) = row.destructured
        val newest = newest(releases, "$line.")
        val springBoot = camelSpringBoot(newest)
        check(springBoot.startsWith("$boot."), "Camel $newest is built on Spring Boot $springBoot, camel-code says $boot")
        val notesPage = fetch("https://camel.apache.org/releases/release-$line.0/").replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ")
        val supported = Regex("This version supports Java ([\\d, and]+)\\.").find(notesPage)?.groupValues?.get(1)?.split(Regex(",\\s*|\\s+and\\s+"))?.map { it.trim() }
        check(supported == java.split(", "), "The release notes of Camel $line.0 name Java $supported, camel-code says $java")
        val isLts = "is the new Camel $line.0 LTS release" in notesPage
        check(isLts == (lts == "yes"), "The release notes of Camel $line.0 say LTS $isLts, camel-code says $lts")
    }
    for ((boot, camel) in pairs) check(camelSpringBoot(camel).substringBeforeLast('.') == boot.substringBeforeLast('.'), "Camel $camel should be built on Spring Boot ${boot.substringBeforeLast('.')}")
    val header = "Tested on Camel $camel418 with Spring Boot $boot35 and Camel $camel424 with Spring Boot $boot42, on Java 21"
    check(header in flat(read(pitfallsFile)), "pitfalls.md should name the tested versions: $header")
    val mappingHeader = "Tested on Spring Boot $boot35 and $boot42 against Camel $camel418 and $camel424, on Java 21"
    check(mappingHeader in flat(read(mappingFile)), "mapping.md should name the tested versions: $mappingHeader")
    if (newest(releases, "4.18.") != camel418) notes += "Camel ${newest(releases, "4.18.")} is out, the skills name $camel418"
    val newestLine = releases.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestLine, camel424) > 0) notes += "Camel $newestLine is out, the skills name $camel424"
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    if (newest(boots, "3.5.") != boot35) notes += "Spring Boot ${newest(boots, "3.5.")} is out, the skills name $boot35"
    if (newest(boots, "4.2.") != boot42) notes += "Spring Boot ${newest(boots, "4.2.")} is out, the skills name $boot42"
    // The persistent repositories that pitfalls.md names
    val sql = entries(download("org/apache/camel/camel-sql/$camel424/camel-sql-$camel424.jar"))
    for (type in listOf("org/apache/camel/processor/aggregate/jdbc/JdbcAggregationRepository.class", "org/apache/camel/processor/idempotent/jdbc/JdbcMessageIdRepository.class")) {
        check(type in sql, "camel-sql $camel424 should have $type")
    }
    check("`JdbcAggregationRepository` from `camel-sql`" in read(pitfallsFile) && "`JdbcMessageIdRepository` from `camel-sql`" in read(pitfallsFile), "pitfalls.md should name the repositories of camel-sql")
}

fun property(pom: String, name: String): String = Regex("<${Regex.escape(name)}>([^<]+)</").find(pom)?.groupValues?.get(1) ?: "missing"

// ---------------------------------------------------------------- Maven projects

fun pom(name: String, boot: String, camel: String?, dependencies: String, packaging: Boolean = false): String {
    val bom = if (camel == null) "" else """
        <dependencyManagement><dependencies>
          <dependency><groupId>org.apache.camel.springboot</groupId><artifactId>camel-spring-boot-bom</artifactId><version>$camel</version><type>pom</type><scope>import</scope></dependency>
        </dependencies></dependencyManagement>
    """
    val build = if (packaging) "<build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>" else ""
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
          <groupId>demo</groupId><artifactId>$name</artifactId><version>1.0</version>
          <properties><java.version>21</java.version></properties>
          $bom
          <dependencies>
            $dependencies
          </dependencies>
          $build
        </project>
    """.trimIndent() + "\n"
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun camelStarter(name: String) = dependency("org.apache.camel.springboot", "camel-$name-starter")

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

fun brokerAndDatabase() = boot("spring-boot-starter-jdbc") + dependency("com.h2database", "h2", "runtime") + boot("spring-boot-starter-artemis") +
    dependency("org.apache.activemq", "artemis-jakarta-server") + boot("spring-boot-starter-test", "test")

fun kafka(boot: String) = if (boot.startsWith("3.")) {
    dependency("org.springframework.kafka", "spring-kafka") + dependency("org.springframework.kafka", "spring-kafka-test", "test")
} else {
    boot("spring-boot-starter-kafka") + boot("spring-boot-starter-kafka-test", "test")
}

fun project(name: String, pom: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom)
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- examples

data class Example(val source: String, val marker: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
    val type: String = Regex("(?m)^(?:final )?class (\\w+)").find(source)?.groupValues?.get(1) ?: "missing"
}

fun examples(): List<Example> =
    Regex("```java\\n// apache-camel: ([^\\n]+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(examplesFile))
        .mapIndexed { index, match -> Example(match.groupValues[2], match.groupValues[1].trim(), index + 1) }
        .toList()

/** The text of examples.md says how to write the Spring Boot 4 retries for Spring Boot 3.5. */
fun toSpringRetry(source: String): String {
    val converted = source.replace("org.springframework.resilience.annotation", "org.springframework.retry.annotation")
        .replace("EnableResilientMethods", "EnableRetry")
        .replace("@Retryable(maxRetries = 2, delay = 100)", "@Retryable(maxAttempts = 3, backoff = @Backoff(delay = 100))")
    return if ("@Backoff" in converted) converted.replace("import org.springframework.retry.annotation.Retryable;", "import org.springframework.retry.annotation.Backoff;\nimport org.springframework.retry.annotation.Retryable;") else converted
}

fun exampleFiles(chosen: List<Example>, helpers: List<Example>, convert: (String) -> String): Map<String, String> = chosen.flatMap { example ->
    val header = "package ${example.packageName};\n\n"
    val files = mutableListOf("src/test/java/${example.packageName}/${example.tests.first()}.java" to header + convert(example.source))
    files += "src/main/java/${example.packageName}/ExampleApplication.java" to application(example.packageName)
    for (helper in helpers) {
        if (Regex("\\b${helper.type}\\b").containsMatchIn(example.source)) files += "src/test/java/${example.packageName}/${helper.type}.java" to header + helper.source
    }
    files
}.toMap()

fun checkExamplesRan(dir: Path, chosen: List<Example>, label: String, result: Result) {
    for (example in chosen) for (test in example.tests) {
        check(passed(report(dir, test, example.packageName)), "$test should pass on $label:\n${failure(dir, test, example.packageName, result)}")
    }
}

// ---------------------------------------------------------------- Camel probes

val camelApp = """
    package probe;

    import java.io.IOException;
    import java.util.List;
    import java.util.Map;
    import java.util.concurrent.ConcurrentHashMap;
    import java.util.concurrent.CopyOnWriteArrayList;
    import java.util.concurrent.atomic.AtomicInteger;
    import org.apache.camel.builder.RouteBuilder;
    import org.apache.camel.support.processor.idempotent.MemoryIdempotentRepository;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.jms.annotation.JmsListener;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    public class ProbeApp {
        public static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
        public static final List<String> SEEN = new CopyOnWriteArrayList<>();

        public static int count(String key) {
            return COUNTS.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        }

        public static int get(String key) {
            return COUNTS.computeIfAbsent(key, k -> new AtomicInteger()).get();
        }
    }

    @Component
    class Routes extends RouteBuilder {
        @Override
        public void configure() {
            from("direct:fail").routeId("fail")
                .process(e -> { ProbeApp.count("fail"); throw new IllegalStateException("boom"); });

            from("direct:redeliver").routeId("redeliver")
                .onException(IOException.class).maximumRedeliveries(2).redeliveryDelay(0).end()
                .process(e -> ProbeApp.count("before"))
                .process(e -> { int n = ProbeApp.count("flaky"); if (n < 3) throw new IOException("flaky " + n); });

            from("direct:aggregate").routeId("aggregate")
                .aggregate(constant(true), (old, next) -> {
                    if (old == null) return next;
                    old.getIn().setBody(old.getIn().getBody(String.class) + "+" + next.getIn().getBody(String.class));
                    return old;
                }).id("agg").completionSize(3)
                .process(e -> ProbeApp.SEEN.add("aggregated:" + e.getIn().getBody(String.class)));

            from("direct:aggregateForce").routeId("aggregateForce")
                .aggregate(constant(true), (old, next) -> {
                    if (old == null) return next;
                    old.getIn().setBody(old.getIn().getBody(String.class) + "+" + next.getIn().getBody(String.class));
                    return old;
                }).completionSize(3).forceCompletionOnStop()
                .process(e -> ProbeApp.SEEN.add("forced:" + e.getIn().getBody(String.class)));

            from("direct:idempotent").routeId("idempotent")
                .idempotentConsumer(header("id"), MemoryIdempotentRepository.memoryIdempotentRepository())
                .process(e -> ProbeApp.count("idem:" + e.getIn().getHeader("id")));

            from("direct:split").routeId("split")
                .split(body().tokenize(","))
                .process(e -> {
                    String part = e.getIn().getBody(String.class);
                    if (part.equals("bad")) throw new IllegalStateException("bad part");
                    ProbeApp.SEEN.add("split:" + part);
                });

            from("file:target/inbox?delay=200&initialDelay=0").routeId("file")
                .process(e -> {
                    String name = e.getIn().getHeader("CamelFileName", String.class);
                    if (name.startsWith("bad")) { ProbeApp.count("file:bad"); throw new IllegalStateException("bad file"); }
                    ProbeApp.SEEN.add("file:" + name);
                });

            from("direct:http").routeId("http").to("http://localhost:{{probe.port}}/base");
            from("direct:missing").routeId("missing").to("http://localhost:{{probe.port}}/missing");

            from("jms:queue:camel.in").routeId("jms")
                .process(e -> { ProbeApp.count("jms"); throw new IllegalStateException("jms boom"); });

            from("jms:queue:camel.tx?transacted=true").routeId("jmsTx")
                .process(e -> { ProbeApp.count("jmsTx"); throw new IllegalStateException("jms boom"); });
        }
    }

    @Component
    class SpringListener {
        @JmsListener(destination = "spring.in")
        void receive(String body) {
            ProbeApp.count("spring");
            throw new IllegalStateException("spring boom");
        }
    }
""".trimIndent() + "\n"

val camelProbe = """
    package probe;

    import com.sun.net.httpserver.HttpServer;
    import java.net.InetSocketAddress;
    import java.nio.file.Files;
    import java.nio.file.Path;
    import java.util.HashMap;
    import java.util.List;
    import java.util.Map;
    import java.util.concurrent.Callable;
    import java.util.concurrent.CopyOnWriteArrayList;
    import org.apache.camel.CamelContext;
    import org.apache.camel.ProducerTemplate;
    import org.apache.camel.component.file.FileEndpoint;
    import org.apache.camel.component.http.HttpEndpoint;
    import org.apache.camel.component.seda.SedaEndpoint;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.jms.core.JmsTemplate;
    import org.springframework.test.context.DynamicPropertyRegistry;
    import org.springframework.test.context.DynamicPropertySource;

    @SpringBootTest
    class CamelProbeTest {
        static final HttpServer SERVER;
        static final List<String> REQUESTS = new CopyOnWriteArrayList<>();

        static {
            try {
                SERVER = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            SERVER.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                REQUESTS.add(path + " X-Internal=" + exchange.getRequestHeaders().getFirst("X-Internal"));
                byte[] body = ("not here: " + path).getBytes();
                exchange.sendResponseHeaders(path.endsWith("missing") ? 404 : 200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            SERVER.start();
        }

        @DynamicPropertySource
        static void port(DynamicPropertyRegistry registry) {
            registry.add("probe.port", () -> SERVER.getAddress().getPort());
        }

        @Autowired CamelContext context;
        @Autowired ProducerTemplate producer;
        @Autowired JmsTemplate jms;

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                return e.getClass().getSimpleName() + " / " + c.getClass().getName() + ": " + String.valueOf(c.getMessage()).replace('\n', ' ');
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        @Test
        void probes() throws Exception {
            observe("default-error", t(() -> producer.requestBody("direct:fail", "x")) + " attempts=" + ProbeApp.get("fail"));
            observe("redeliver", t(() -> producer.requestBody("direct:redeliver", "x")) + " before=" + ProbeApp.get("before") + " flaky=" + ProbeApp.get("flaky"));

            producer.sendBodyAndHeader("direct:idempotent", "x", "id", "k0");
            for (int i = 1; i <= 1000; i++) producer.sendBodyAndHeader("direct:idempotent", "x", "id", "k" + i);
            producer.sendBodyAndHeader("direct:idempotent", "x", "id", "k0");
            producer.sendBodyAndHeader("direct:idempotent", "x", "id", "k1000");
            observe("idempotent", "k0=" + ProbeApp.get("idem:k0") + " k1000=" + ProbeApp.get("idem:k1000"));

            observe("split", t(() -> producer.requestBody("direct:split", "a,bad,c")) + " seen=" + ProbeApp.SEEN.stream().filter(s -> s.startsWith("split:")).toList());

            observe("seda-default-size", context.getEndpoint("seda:defaults", SedaEndpoint.class).getSize());
            observe("seda-full", t(() -> { for (int i = 0; i < 3; i++) producer.sendBody("seda:nobody?size=2", "m" + i); return "sent"; }));

            observe("file-readlock", context.getEndpoint("file:target/other", FileEndpoint.class).getReadLock());
            Path inbox = Path.of("target/inbox");
            Files.createDirectories(inbox);
            Files.writeString(inbox.resolve("good.txt"), "g");
            Files.writeString(inbox.resolve("bad.txt"), "b");
            Thread.sleep(2500);
            observe("file-good", Files.exists(inbox.resolve(".camel/good.txt")) + " left=" + Files.exists(inbox.resolve("good.txt")));
            observe("file-bad", "left=" + Files.exists(inbox.resolve("bad.txt")) + " attempts>2=" + (ProbeApp.get("file:bad") > 2));

            observe("http-ok-range", context.getEndpoint("http://localhost:1/x", HttpEndpoint.class).getOkStatusCodeRange());
            Map<String, Object> headers = new HashMap<>();
            headers.put("X-Internal", "secret");
            producer.requestBodyAndHeaders("direct:http", "x", headers);
            headers.put("CamelHttpPath", "/admin");
            producer.requestBodyAndHeaders("direct:http", "x", headers);
            headers.remove("CamelHttpPath");
            headers.put("CamelHttpUri", "http://localhost:" + SERVER.getAddress().getPort() + "/other");
            producer.requestBodyAndHeaders("direct:http", "x", headers);
            observe("http-404", t(() -> {
                try {
                    return producer.requestBody("direct:missing", "x");
                } catch (org.apache.camel.CamelExecutionException e) {
                    var failed = (org.apache.camel.http.base.HttpOperationFailedException) e.getCause();
                    throw new IllegalStateException(failed.getClass().getSimpleName() + " status=" + failed.getStatusCode() + " body=" + failed.getResponseBody());
                }
            }));
            observe("http-requests", REQUESTS);

            jms.convertAndSend("camel.in", "a");
            jms.convertAndSend("camel.tx", "b");
            jms.convertAndSend("spring.in", "c");
            Thread.sleep(5000);
            jms.setReceiveTimeout(500);
            int dlq = 0;
            while (jms.receive("DLQ") != null) dlq++;
            observe("jms", "camel=" + ProbeApp.get("jms") + " camelTransacted=" + ProbeApp.get("jmsTx") + " spring=" + ProbeApp.get("spring") + " dlq=" + dlq
                + " camelLeft=" + (jms.receive("camel.in") != null));
        }
    }
""".trimIndent() + "\n"

val aggregateProbe = """
    package probe;

    import org.apache.camel.CamelContext;
    import org.apache.camel.ProducerTemplate;
    import org.apache.camel.processor.aggregate.AggregateProcessor;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.test.annotation.DirtiesContext;

    @SpringBootTest
    @DirtiesContext
    class AggregateStopTest {
        @Autowired CamelContext context;
        @Autowired ProducerTemplate producer;

        @Test
        void stop() {
            ProbeApp.SEEN.removeIf(s -> s.startsWith("aggregated") || s.startsWith("forced"));
            producer.sendBody("direct:aggregate", "a");
            producer.sendBody("direct:aggregate", "b");
            producer.sendBody("direct:aggregateForce", "a");
            producer.sendBody("direct:aggregateForce", "b");
            CamelProbeTest.observe("aggregate-repository", context.getProcessor("agg", AggregateProcessor.class).getAggregationRepository().getClass().getSimpleName());
            context.stop();
            CamelProbeTest.observe("aggregate-stop", ProbeApp.SEEN.stream().filter(s -> s.startsWith("aggregated") || s.startsWith("forced")).toList());
        }
    }
""".trimIndent() + "\n"

val kafkaApp = """
    package kafkaprobe;

    import java.util.List;
    import java.util.Map;
    import java.util.concurrent.ConcurrentHashMap;
    import java.util.concurrent.CopyOnWriteArrayList;
    import java.util.concurrent.atomic.AtomicInteger;
    import org.apache.camel.builder.RouteBuilder;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.kafka.annotation.KafkaListener;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    public class KafkaApp {
        public static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
        public static final List<String> SEEN = new CopyOnWriteArrayList<>();

        static int count(String key) {
            return COUNTS.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        }

        static int get(String key) {
            return COUNTS.computeIfAbsent(key, k -> new AtomicInteger()).get();
        }
    }

    @Component
    class KafkaRoutes extends RouteBuilder {
        @Override
        public void configure() {
            from("kafka:camel-in?groupId=camel&autoOffsetReset=earliest").routeId("kafka")
                .process(e -> {
                    String body = e.getIn().getBody(String.class);
                    if (body.equals("bad")) { KafkaApp.count("camel:bad"); throw new IllegalStateException("bad"); }
                    KafkaApp.SEEN.add("camel:" + body);
                });
            from("kafka:camel-break?groupId=break&autoOffsetReset=earliest&breakOnFirstError=true").routeId("kafkaBreak")
                .process(e -> {
                    String body = e.getIn().getBody(String.class);
                    if (body.equals("bad")) { KafkaApp.count("break:bad"); throw new IllegalStateException("bad"); }
                    KafkaApp.SEEN.add("break:" + body);
                });
        }
    }

    @Component
    class SpringKafka {
        @KafkaListener(topics = "spring-in", groupId = "spring")
        void receive(String body) {
            if (body.equals("bad")) { KafkaApp.count("spring:bad"); throw new IllegalStateException("bad"); }
            KafkaApp.SEEN.add("spring:" + body);
        }
    }
""".trimIndent() + "\n"

val kafkaProbe = """
    package kafkaprobe;

    import java.util.Map;
    import org.apache.kafka.clients.admin.AdminClient;
    import org.apache.kafka.clients.admin.AdminClientConfig;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.kafka.core.KafkaTemplate;
    import org.springframework.kafka.test.EmbeddedKafkaBroker;
    import org.springframework.kafka.test.context.EmbeddedKafka;

    @SpringBootTest(properties = {
        "camel.component.kafka.brokers=${'$'}{spring.embedded.kafka.brokers}",
        "spring.kafka.bootstrap-servers=${'$'}{spring.embedded.kafka.brokers}",
        "spring.kafka.consumer.auto-offset-reset=earliest"
    })
    @EmbeddedKafka(partitions = 1, topics = {"camel-in", "camel-break", "spring-in"})
    class KafkaProbeTest {
        @Autowired KafkaTemplate<String, String> kafka;
        @Autowired EmbeddedKafkaBroker broker;

        @Test
        void probes() throws Exception {
            for (String topic : new String[] {"camel-in", "camel-break", "spring-in"}) {
                kafka.send(topic, "bad").get();
                kafka.send(topic, "good").get();
            }
            Thread.sleep(15000);
            try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
                for (String group : new String[] {"camel", "break", "spring"}) {
                    System.out.println("OBSERVE offsets-" + group + "=" + admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get().values().stream().map(o -> o.offset()).toList());
                }
            }
            System.out.println("OBSERVE kafka-camel=" + KafkaApp.get("camel:bad"));
            System.out.println("OBSERVE kafka-break=" + KafkaApp.get("break:bad"));
            System.out.println("OBSERVE kafka-spring=" + KafkaApp.get("spring:bad"));
            System.out.println("OBSERVE kafka-seen=" + KafkaApp.SEEN);
        }
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- Spring Boot probes, without Camel

val springApp = """
    package springprobe;

    import java.util.concurrent.atomic.AtomicInteger;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.resilience.annotation.EnableResilientMethods;
    import org.springframework.resilience.annotation.Retryable;
    import org.springframework.scheduling.annotation.EnableScheduling;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    @EnableScheduling
    @EnableResilientMethods
    public class SpringProbeApp {
    }

    @Component
    class Flaky {
        private final AtomicInteger calls = new AtomicInteger();

        public int calls() {
            return calls.get();
        }

        public void reset() {
            calls.set(0);
        }

        public String outer() {
            return inner();
        }

        @Retryable(maxRetries = 2, delay = 100)
        public String inner() {
            calls.incrementAndGet();
            throw new IllegalStateException("down");
        }
    }
""".trimIndent() + "\n"

val springProbe = """
    package springprobe;

    import com.sun.net.httpserver.HttpServer;
    import java.net.InetSocketAddress;
    import java.util.List;
    import java.util.concurrent.Callable;
    import java.util.concurrent.CopyOnWriteArrayList;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
    import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
    import org.springframework.web.client.HttpStatusCodeException;
    import org.springframework.web.client.RestClient;

    @SpringBootTest
    class SpringProbeTest {
        @Autowired ThreadPoolTaskScheduler taskScheduler;
        @Autowired ThreadPoolTaskExecutor applicationTaskExecutor;
        @Autowired Flaky flaky;
        @Autowired RestClient.Builder builder;

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                return e.getClass().getName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        @Test
        void probes() throws Exception {
            observe("scheduler-threads", taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize());
            observe("executor", "core=" + applicationTaskExecutor.getCorePoolSize() + " queue=" + applicationTaskExecutor.getQueueCapacity());
            observe("retry-same-bean", t(flaky::outer) + " calls=" + flaky.calls());
            flaky.reset();
            observe("retry-proxy", t(flaky::inner) + " calls=" + flaky.calls());

            List<String> headers = new CopyOnWriteArrayList<>();
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                exchange.getRequestHeaders().keySet().stream().filter(h -> h.startsWith("X-") || h.startsWith("Camel")).forEach(headers::add);
                byte[] body = "no such rate".getBytes();
                exchange.sendResponseHeaders(404, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            observe("restclient-404", t(() -> {
                try {
                    return builder.build().get().uri("http://localhost:" + server.getAddress().getPort() + "/rates").retrieve().body(String.class);
                } catch (HttpStatusCodeException e) {
                    throw new IllegalStateException(e.getClass().getName() + " status=" + e.getStatusCode().value() + " body=" + e.getResponseBodyAsString());
                }
            }));
            observe("restclient-headers", headers);
            server.stop(0);
        }
    }
""".trimIndent() + "\n"

val tick = """
    package run;

    import org.apache.camel.builder.RouteBuilder;
    import org.springframework.boot.SpringApplication;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    public class RunApp {
        public static void main(String[] args) {
            SpringApplication.run(RunApp.class, args);
        }
    }

    @Component
    class Tick extends RouteBuilder {
        @Override
        public void configure() {
            from("timer:tick?period=500").log("TICK");
        }
    }
""".trimIndent() + "\n"

val scheduledTick = """
    package run;

    import org.springframework.boot.SpringApplication;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.scheduling.annotation.EnableScheduling;
    import org.springframework.scheduling.annotation.Scheduled;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    @EnableScheduling
    public class RunApp {
        public static void main(String[] args) {
            SpringApplication.run(RunApp.class, args);
        }
    }

    @Component
    class Tick {
        @Scheduled(fixedRate = 500)
        void tick() {
            System.out.println("TICK");
        }
    }
""".trimIndent() + "\n"

/** Runs the jar for 9 seconds: true when it still runs. */
fun stillRunning(dir: Path, vararg arguments: String): Boolean {
    val jar = dir.resolve("target/${dir.fileName}-1.0.jar")
    val command = listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", jar.toString()) + arguments
    val process = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(Files.createTempFile(work, "run", ".txt").toFile()).start()
    val exited = process.waitFor(9, TimeUnit.SECONDS)
    if (!exited) {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
    }
    return !exited
}

fun probes(all: List<Example>, helpers: List<Example>) {
    val pitfalls = flat(read(pitfallsFile))
    val mapping = flat(read(mappingFile))
    val examplesText = flat(read(examplesFile))
    val schema = block(read(examplesFile), "create table", "sql")
    check("these tables in `src/test/resources/schema.sql`:" in examplesText, "examples.md should say where the tables are")
    check(
        "For Spring Boot 3.5, use Spring Retry: replace `org.springframework.resilience.annotation` with `org.springframework.retry.annotation`, `@EnableResilientMethods` with `@EnableRetry`, and `@Retryable(maxRetries = 2, delay = 100)` with `@Retryable(maxAttempts = 3, backoff = @Backoff(delay = 100))`." in examplesText,
        "examples.md should say how to write the retries for Spring Boot 3.5, as toSpringRetry does",
    )
    val before = all.filter { it.marker == "before" }
    val after = all.filter { it.marker == "after" || it.marker == "after 4" }
    check(before.size == 3 && after.size == 3 && after.count { it.marker == "after 4" } == 1, "examples.md should have three routes and three replacements: ${all.map { it.marker }}")

    for ((boot, camel) in pairs) {
        val three = boot.startsWith("3.")
        val label = "Camel $camel on Spring Boot $boot"

        // The routes, with the probes of the pitfalls
        val camelDependencies = listOf("spring-boot", "timer", "direct", "bean", "http", "jms", "file", "seda", "kafka").joinToString("") { camelStarter(it) }
        val beforeDir = project("before-$camel", pom("before-$camel", boot, camel, camelDependencies + brokerAndDatabase() + kafka(boot)),
            exampleFiles(before, helpers) { it } + mapOf(
                "src/test/resources/schema.sql" to schema,
                "src/main/resources/application.properties" to "spring.artemis.embedded.queues=camel.in,camel.tx,spring.in\nprobe.port=1\n",
                "src/main/java/probe/ProbeApp.java" to camelApp,
                "src/test/java/probe/CamelProbeTest.java" to camelProbe,
                "src/test/java/probe/AggregateStopTest.java" to aggregateProbe,
                "src/main/java/kafkaprobe/KafkaApp.java" to kafkaApp,
                "src/test/java/kafkaprobe/KafkaProbeTest.java" to kafkaProbe,
            ))
        val result = mvnTest(beforeDir)
        checkExamplesRan(beforeDir, before, label, result)
        for ((test, packageName) in listOf("CamelProbeTest" to "probe", "AggregateStopTest" to "probe", "KafkaProbeTest" to "kafkaprobe")) {
            check(passed(report(beforeDir, test, packageName)), "$test should run on $label:\n${failure(beforeDir, test, packageName, result)}")
        }
        val seen = observations(result.output)
        check(seen["default-error"] == "CamelExecutionException / java.lang.IllegalStateException: boom attempts=1", "On $label, the default error handler should not redeliver: $seen")
        check(seen["redeliver"] == "x before=1 flaky=3" && "the step before ran once and the failing step three times" in pitfalls, "On $label, redelivery should repeat only the failing step: $seen")
        check(seen["aggregate-repository"] == "MemoryAggregationRepository" && seen["aggregate-stop"] == "[forced:a+b]", "On $label, a group should be dropped on stop unless forced: $seen")
        check(seen["idempotent"] == "k0=2 k1000=1" && "Remembers the last 1000 keys" in pitfalls, "On $label, the memory repository should forget after 1000 keys: $seen")
        check(seen["split"]?.contains("IllegalStateException: bad part") == true && seen["split"]?.endsWith("seen=[split:a, split:c]") == true, "On $label, the split should go on after a part fails: $seen")
        check(seen["seda-default-size"] == "1000" && "Holds 1000 messages in memory" in pitfalls, "On $label, a seda queue should hold 1000 messages: $seen")
        check(seen["seda-full"]?.contains(quote(pitfalls, "the sender gets ")) == true, "On $label, a full seda queue should throw ${quote(pitfalls, "the sender gets ")}: $seen")
        check(seen["file-readlock"] == quote(pitfalls, "(`readLock` is "), "On $label, the read lock should be ${quote(pitfalls, "(`readLock` is ")}: $seen")
        check(seen["file-good"] == "true left=false" && seen["file-bad"] == "left=true attempts>2=true" && "moves the file to `.camel`" in pitfalls, "On $label, files should move to .camel and a failing file should stay: $seen")
        val requests = "[/base X-Internal=secret, /${quote(pitfalls, "is appended to the endpoint path (").trim('/')} X-Internal=secret, /other X-Internal=secret, /missing X-Internal=null]"
        check(seen["http-requests"] == requests, "On $label, the HTTP calls should be $requests: $seen")
        check(seen["http-ok-range"] == quote(pitfalls, "Each status outside "), "On $label, the OK range should be ${quote(pitfalls, "Each status outside ")}: $seen")
        check(seen["http-404"]?.endsWith("HttpOperationFailedException status=404 body=not here: /missing") == true, "On $label, a 404 should throw with its status and body: $seen")
        check(seen["jms"] == "camel=1 camelTransacted=10 spring=10 dlq=2 camelLeft=false", "On $label, Camel JMS should lose the message, transacted Camel and Spring should redeliver it 10 times: $seen")
        check("Artemis delivered it 10 times, then moved it to `DLQ`" in pitfalls && "a message that fails is delivered again, 10 times on Artemis, then moved to `DLQ`" in mapping, "pitfalls.md and mapping.md should name the 10 deliveries and DLQ")
        check(seen["offsets-camel"] == "[2]" && seen["kafka-camel"] == "1" && seen["kafka-seen"]?.contains("camel:good") == true, "On $label, Camel Kafka should skip the record that failed: $seen")
        val breaks = seen["kafka-break"]?.toIntOrNull() ?: 0
        check(seen["offsets-break"] == "[]" && breaks in 15..45 && seen["kafka-seen"]?.contains("break:good") == false, "On $label, breakOnFirstError should retry about twice a second and hold the records behind: $seen")
        check(seen["offsets-spring"] == "[2]" && seen["kafka-spring"] == "10" && "Spring Kafka tries a record that fails 10 times" in mapping, "On $label, Spring Kafka should try 10 times, then go on: $seen")

        // The replacements, without Camel, with the probes of the differences
        val clients = if (three) dependency("org.springframework", "spring-web") + dependency("org.springframework.retry", "spring-retry") + boot("spring-boot-starter-aop") else boot("spring-boot-starter-restclient")
        val convert: (String) -> String = { if (three) toSpringRetry(it) else it }
        val afterDir = project("after-$boot", pom("after-$boot", boot, null, clients + brokerAndDatabase()),
            exampleFiles(after, helpers, convert) + mapOf(
                "src/test/resources/schema.sql" to schema,
                "src/main/java/springprobe/SpringProbeApp.java" to convert(springApp),
                "src/test/java/springprobe/SpringProbeTest.java" to springProbe,
            ))
        val afterResult = mvnTest(afterDir)
        checkExamplesRan(afterDir, after, "Spring Boot $boot", afterResult)
        check(passed(report(afterDir, "SpringProbeTest", "springprobe")), "SpringProbeTest should run on Spring Boot $boot:\n${failure(afterDir, "SpringProbeTest", "springprobe", afterResult)}")
        val spring = observations(afterResult.output)
        check(spring["scheduler-threads"] == "1" && "(`spring.task.scheduling.pool.size` is 1)" in mapping, "On Spring Boot $boot, @Scheduled methods should share one thread: $spring")
        check(spring["executor"] == "core=8 queue=${Int.MAX_VALUE}" && "has 8 threads and a queue without a limit" in mapping, "On Spring Boot $boot, the executor should have 8 threads and no limit: $spring")
        check(spring["retry-same-bean"] == "java.lang.IllegalStateException: down calls=1" && spring["retry-proxy"] == "java.lang.IllegalStateException: down calls=3", "On Spring Boot $boot, @Retryable should retry through the proxy only: $spring")
        val clientError = "org.springframework.web.client.HttpClientErrorException\$NotFound status=404 body=no such rate"
        check(spring["restclient-404"]?.endsWith(clientError) == true && spring["restclient-headers"] == "[]", "On Spring Boot $boot, RestClient should throw for a 404 and send no headers of its own: $spring")
        check("`HttpClientErrorException` or `HttpServerErrorException`, with `getStatusCode()` and `getResponseBodyAsString()`" in mapping, "mapping.md should name the exceptions of RestClient")

        // An application without a web server
        val camelRun = project("run-$camel", pom("run-$camel", boot, camel, camelStarter("spring-boot") + camelStarter("timer"), packaging = true), mapOf("src/main/java/run/RunApp.java" to tick))
        val camelBuild = exec(camelRun, mvn("package", "-DskipTests"))
        check(camelBuild.exit == 0, "The Camel application should build on $label:\n${camelBuild.tail()}")
        if (camelBuild.exit == 0) {
            check(!stillRunning(camelRun), "On $label, an application without a web server should exit after the start")
            check(stillRunning(camelRun, "--camel.main.run-controller=true"), "On $label, camel.main.run-controller=true should keep the application running")
        }
        val plainRun = project("run-$boot", pom("run-$boot", boot, null, boot("spring-boot-starter"), packaging = true), mapOf("src/main/java/run/RunApp.java" to scheduledTick))
        val plainBuild = exec(plainRun, mvn("package", "-DskipTests"))
        check(plainBuild.exit == 0, "The scheduled application should build on Spring Boot $boot:\n${plainBuild.tail()}")
        if (plainBuild.exit == 0) {
            check(stillRunning(plainRun), "On Spring Boot $boot, a @Scheduled method on platform threads should keep the application running")
            check(!stillRunning(plainRun, "--spring.threads.virtual.enabled=true"), "On Spring Boot $boot, the application should exit on virtual threads")
            check(stillRunning(plainRun, "--spring.threads.virtual.enabled=true", "--spring.main.keep-alive=true"), "On Spring Boot $boot, spring.main.keep-alive=true should keep it running")
        }
    }
    check("`camel.main.run-controller=true`" in pitfalls && "`spring.main.keep-alive=true`" in flat(read(migrateFile)) && "`spring.main.keep-alive=true`" in mapping, "The skills should name camel.main.run-controller and spring.main.keep-alive")

    for (row in listOf(
        "The default error handler", "| Redelivery |", "| An aggregator |", "`MemoryIdempotentRepository.memoryIdempotentRepository()` |", "A `seda:` queue", "A `file:` consumer",
        "| `.to(\"http:...\")` |", "An HTTP error response", "`from(\"jms:queue:...\")`", "`from(\"kafka:...\")`", "| A split |", "An application without a web server",
    )) testedOn(pitfallsFile, row, "4.18", "4.24")
    for (row in listOf(
        "`from(\"timer:x?period=N\")`", "`from(\"seda:x\")`", "| `.to(\"http:...\")` |", "`onException(...).maximumRedeliveries(n)`", "`from(\"jms:queue:x\")`", "`from(\"kafka:t\")`",
        "`from(\"file:in?move=done&moveFailed=error\")`", "`.idempotentConsumer(header(\"id\")", "`camel.main.run-controller=true` in an application",
    )) testedOn(mappingFile, row, "3.5", "4.2")
    testedOn(mappingFile, "`.split(body())`", "4.18", "4.24")
}

// ---------------------------------------------------------------- the search of camel-to-spring-boot

fun search() {
    val command = block(read(migrateFile), "grep -rnE", "bash").trim()
    val dir = Files.createDirectories(work.resolve("search"))
    val found = mapOf(
        "src/Timer.java" to "class Timer extends RouteBuilder {\n    public void configure() {\n        from(\"timer:x\").to(\"direct:y\");\n    }\n}\n",
        "src/Calls.java" to "class Calls {\n    void a() {\n        route.to(\"http://x\");\n    }\n}\n",
        "src/Dynamic.java" to "class Dynamic {\n    void a() {\n        route.toD(\"http://\${header.host}\");\n    }\n}\n",
        "src/Enrich.java" to "class Enrich {\n    void a() {\n        route.enrich(\"direct:a\");\n    }\n}\n",
        "src/Sender.kt" to "class Sender(private val producer: ProducerTemplate)\n",
        "src/routes.xml" to "<routes>\n  <route id=\"a\">\n    <from uri=\"timer:a\"/>\n  </route>\n</routes>\n",
        "src/routes.yaml" to "- route:\n    from:\n      uri: timer:a\n",
    )
    val clean = mapOf(
        "src/Service.java" to "class Service {\n    List<String> names() {\n        return List.of(\"a\");\n    }\n}\n",
        "src/application.yaml" to "spring:\n  application:\n    name: demo\n",
    )
    for ((file, text) in found + clean) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(text)
    }
    val result = exec(dir, listOf("sh", "-c", command))
    val hits = javaLines(result.output).map { it.substringBefore(':') }.toSet()
    for (file in found.keys) check(file in hits, "The search of camel-to-spring-boot should find $file:\n${result.output}")
    for (file in clean.keys) check(file !in hits, "The search of camel-to-spring-boot should not find $file:\n${result.output}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/apache-camel")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun mvnTest(dir: Path): Result = exec(dir, mvn("test"))

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().remove("JAVA_OPTS")
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun observations(output: String): Map<String, String> =
    Regex("(?m)^OBSERVE ([\\w.-]+)=(.*)$").findAll(output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun failure(dir: Path, test: String, packageName: String, result: Result): String = report(dir, test, packageName).ifEmpty { result.tail() }.take(3000)

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*skipped=\"0\"[^>]*>.*").matches(report)

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before]. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.toList()

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file))).equals(expected, ignoreCase = true)) {
        throw IOException("Wrong SHA-512 for $file")
    }
    val part = Files.createTempDirectory(cache, "unpack")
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
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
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

fun fetch(url: String): String = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body()

if (Runtime.version().feature() != 21) {
    System.err.println("Run this with JDK 21: Camel 4.18 supports Java 17 and 21, and the Artemis of Spring Boot 3.5 does not start on Java 25.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-apache-camel")
val allExamples = examples()
val helperExamples = allExamples.filter { it.marker == "helper" }
versions()
probes(allExamples.filter { it.marker != "helper" }, helperExamples)
search()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
