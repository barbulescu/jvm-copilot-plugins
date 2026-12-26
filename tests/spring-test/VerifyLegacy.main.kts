#!/usr/bin/env kotlin
/*
 * Checks the spring-test-legacy skill. Run from the repository root with JDK 21 and Docker (or Podman with DOCKER_HOST
 * set): kotlin tests/spring-test/VerifyLegacy.main.kts
 *
 * It reads the Spring Boot JARs from Maven Central: the version in which each fix of the skill came and the configuration
 * properties of each version. Then it builds a legacy application whose context does not start in a test - Postgres with
 * Flyway, a remote call in @PostConstruct, a Kafka and a JMS listener on hosts that do not resolve, a scheduled job, a
 * startup runner and configuration on the main class - and runs each step of steps.md on it, on Spring Boot 3.5 and 4.2,
 * and the steps for 2.7 on 2.7, comparing the root cause or the log with what the skill says. It runs a probe for each
 * pitfall and the final tests in Java and Kotlin, and checks every link. Everything is cached in $TMPDIR/verify-legacy,
 * with its own local Maven repository, so ~/.m2 stays as it is.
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

val skill: Path = Path.of("plugins/spring-test/skills/spring-test-legacy")
val skillFile: Path = skill.resolve("SKILL.md")
val stepsFile: Path = skill.resolve("references/steps.md")
val pitfallsFile: Path = skill.resolve("references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-legacy")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skill names. For a new version, change them here and in the skill.
val boot27 = "2.7.18"
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val testcontainers1 = "1.21.4"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun bootJar(artifact: String, version: String): Path = download("org/springframework/boot/$artifact/$version/$artifact-$version.jar")

fun properties(vararg jars: Path): Set<String> = jars.flatMap { jar ->
    ZipFile(jar.toFile()).use { zip ->
        val entry = zip.getEntry("META-INF/spring-configuration-metadata.json") ?: return@use emptyList()
        Regex("\"name\"\\s*:\\s*\"([a-z0-9.-]+)\"").findAll(zip.getInputStream(entry).readAllBytes().decodeToString()).map { it.groupValues[1] }.toList()
    }
}.toSet()

fun hasClass(jar: Path, name: String): Boolean = ZipFile(jar.toFile()).use { it.getEntry(name.replace('.', '/') + ".class") != null }

fun versions() {
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies")
    for (line in listOf(boot27, boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skill names $line"
    }
    val text = flat(read(skillFile))
    fun row(fix: String, since: String) = check("| $fix | $since |" in text, "SKILL.md should say that $fix came in Spring Boot $since")

    // spring.kafka.listener.auto-startup came in 3.1, spring.jms.listener.auto-startup is in 2.7
    val kafka = "spring.kafka.listener.auto-startup"
    check(kafka !in properties(bootJar("spring-boot-autoconfigure", "3.0.13")) && kafka in properties(bootJar("spring-boot-autoconfigure", "3.1.0")), "$kafka should come in Spring Boot 3.1")
    check(kafka !in properties(bootJar("spring-boot-autoconfigure", boot27)), "$kafka should not exist in Spring Boot $boot27")
    check(kafka in properties(bootJar("spring-boot-kafka", boot42)), "$kafka should exist in Spring Boot $boot42")
    row("`$kafka`", "3.1")
    val jms = "spring.jms.listener.auto-startup"
    check(jms in properties(bootJar("spring-boot-autoconfigure", boot27)) && jms in properties(bootJar("spring-boot-jms", boot42)), "$jms should exist in Spring Boot 2.7 and 4.2")
    row("`$jms`", "2.7")
    check("spring.main.lazy-initialization" in properties(bootJar("spring-boot", boot27)), "spring.main.lazy-initialization should exist in Spring Boot 2.7")
    val rabbit = "spring.rabbitmq.listener.simple.auto-startup"
    check(rabbit in properties(bootJar("spring-boot-autoconfigure", boot27)) && rabbit in properties(bootJar("spring-boot-rabbitmq", boot42)), "$rabbit should exist in Spring Boot 2.7 and 4.2")
    check("`$rabbit=false` switches the listeners off, from Spring Boot 2.7" in text, "SKILL.md should name $rabbit")

    // @ServiceConnection came in 3.1, @MockitoBean in Spring Framework 6.2 (Boot 3.4), MockMvcTester in 6.2
    check(hasClass(bootJar("spring-boot-testcontainers", "3.1.0"), "org.springframework.boot.testcontainers.service.connection.ServiceConnection"), "@ServiceConnection should exist in Spring Boot 3.1")
    check(!onCentral("org/springframework/boot/spring-boot-testcontainers/3.0.13/spring-boot-testcontainers-3.0.13.pom"), "spring-boot-testcontainers should not exist in Spring Boot 3.0")
    row("`@ServiceConnection` on a container `@Bean`", "3.1")
    val test62 = download("org/springframework/spring-test/6.2.0/spring-test-6.2.0.jar")
    val test61 = download("org/springframework/spring-test/6.1.21/spring-test-6.1.21.jar")
    check(hasClass(test62, "org.springframework.test.context.bean.override.mockito.MockitoBean") && !hasClass(test61, "org.springframework.test.context.bean.override.mockito.MockitoBean"), "@MockitoBean should come in Spring Framework 6.2")
    check(hasClass(test62, "org.springframework.test.web.servlet.assertj.MockMvcTester") && !hasClass(test61, "org.springframework.test.web.servlet.assertj.MockMvcTester"), "MockMvcTester should come in Spring Framework 6.2")
    check(framework("3.4.0").startsWith("6.2.") && framework("3.3.13").startsWith("6.1."), "Spring Boot 3.4 should bring Spring Framework 6.2")
    row("`@MockitoBean`, also on the class with `types`", "3.4")
    row("`MockMvcTester`", "3.4")
    check(!hasClass(bootJar("spring-boot-test", boot42), "org.springframework.boot.test.mock.mockito.MockBean"), "@MockBean should be removed in Spring Boot 4")
    row("Test slices in their own modules, such as `spring-boot-webmvc-test`", "4.0")
    // Spring Framework 7.0.0 (Spring Boot 4.0.0) pauses cached test contexts; the property to stop it came in 7.0.3 (Boot 4.0.2)
    val pause = "spring.test.context.cache.pause"
    fun springTest(version: String) = download("org/springframework/spring-test/$version/spring-test-$version.jar")
    fun hasText(jar: Path, entry: String, value: String) = ZipFile(jar.toFile()).use { zip -> zip.getEntry(entry)?.let { String(zip.getInputStream(it).readAllBytes(), Charsets.ISO_8859_1).contains(value) } ?: false }
    val defaultCache = "org/springframework/test/context/cache/DefaultContextCache.class"
    val cacheClass = "org/springframework/test/context/cache/ContextCache.class"
    check(hasText(springTest("7.0.0"), defaultCache, "restartContextIfNecessary") && !hasText(springTest(framework(boot35)), defaultCache, "restartContextIfNecessary") && framework("4.0.0").startsWith("7.0."), "Spring Framework 7.0 should restart paused test contexts, 6.2 not")
    check(hasText(springTest("7.0.3"), cacheClass, pause) && !hasText(springTest("7.0.2"), cacheClass, pause) && framework("4.0.2") == "7.0.3" && framework("4.0.1") == "7.0.2", "$pause should come in Spring Framework 7.0.3, with Spring Boot 4.0.2")
    row("`$pause=never` in `spring.properties`", "4.0.2")
    check(hasClass(bootJar("spring-boot-webmvc-test", boot42), "org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest"), "WebMvcTest should be in spring-boot-webmvc-test")
}

fun framework(boot: String): String =
    Regex("<spring-framework\\.version>([^<]+)</spring-framework\\.version>").find(read(download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")))!!.groupValues[1]

// ---------------------------------------------------------------- the legacy application

val legacyApplication = """
package com.acme.legacy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableJpaRepositories
public class LegacyApplication {
    public static void main(String[] args) {
        SpringApplication.run(LegacyApplication.class, args);
    }
}
""".trimStart()

val scanningApplication = """
package com.acme.legacy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

@SpringBootApplication
@ComponentScan("com.acme.legacy")
public class LegacyApplication {
    public static void main(String[] args) {
        SpringApplication.run(LegacyApplication.class, args);
    }
}
""".trimStart()

val purchaseOrder = """
package com.acme.legacy;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;

@Entity
@Table(name = "purchase_order")
public class PurchaseOrder {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String customer;
    private BigDecimal amount;
    private String currency;

    protected PurchaseOrder() {
    }

    public PurchaseOrder(String customer, BigDecimal amount, String currency) {
        this.customer = customer;
        this.amount = amount;
        this.currency = currency;
    }

    public Long getId() {
        return id;
    }

    public String getCustomer() {
        return customer;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }
}
""".trimStart()

val repositoryInterface = """
package com.acme.legacy;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PurchaseOrderRepository extends JpaRepository<PurchaseOrder, Long> {
}
""".trimStart()

val ratesClient = $$"""
package com.acme.legacy;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

@Component
public class RatesClient {
    private final RestTemplate restTemplate = new RestTemplate();
    private final String url;
    private final Map<String, BigDecimal> rates = new HashMap<>();

    public RatesClient(@Value("${rates.url}") String url) {
        this.url = url;
    }

    @PostConstruct
    public void refresh() {
        Map<?, ?> loaded = restTemplate.getForObject(url + "/rates", Map.class);
        loaded.forEach((currency, rate) -> rates.put((String) currency, new BigDecimal(rate.toString())));
    }

    public BigDecimal toEuro(BigDecimal amount, String currency) {
        return amount.multiply(rates.getOrDefault(currency, BigDecimal.ONE));
    }
}
""".trimStart()

val readyEventClient = ratesClient.replace("import jakarta.annotation.PostConstruct;", "import org.springframework.boot.context.event.ApplicationReadyEvent;\nimport org.springframework.context.event.EventListener;")
    .replace("@PostConstruct", "@EventListener(ApplicationReadyEvent.class)")

val orderService = """
package com.acme.legacy;

import java.math.BigDecimal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {
    private final PurchaseOrderRepository repository;
    private final RatesClient rates;

    public OrderService(PurchaseOrderRepository repository, RatesClient rates) {
        this.repository = repository;
        this.rates = rates;
    }

    @Transactional
    public long place(String customer, BigDecimal amount, String currency) {
        return repository.save(new PurchaseOrder(customer, amount, currency)).getId();
    }

    @Transactional(readOnly = true)
    public BigDecimal totalInEuro(long id) {
        PurchaseOrder order = repository.findById(id).orElseThrow();
        return rates.toEuro(order.getAmount(), order.getCurrency());
    }
}
""".trimStart()

val orderController = """
package com.acme.legacy;

import java.math.BigDecimal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {
    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/orders/{id}/total")
    public BigDecimal total(@PathVariable("id") long id) {
        return orders.totalInEuro(id);
    }
}
""".trimStart()

val orderEvents = """
package com.acme.legacy;

import java.math.BigDecimal;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class OrderEvents {
    private final OrderService orders;

    public OrderEvents(OrderService orders) {
        this.orders = orders;
    }

    @KafkaListener(topics = "orders")
    public void onOrder(String customer) {
        orders.place(customer, BigDecimal.TEN, "EUR");
    }
}
""".trimStart()

val paymentEvents = """
package com.acme.legacy;

import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

@Component
public class PaymentEvents {
    @JmsListener(destination = "payments")
    public void onPayment(String payment) {
        System.out.println("payment " + payment);
    }
}
""".trimStart()

val cleanupJob = """
package com.acme.legacy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class CleanupJob {
    private final PurchaseOrderRepository repository;

    public CleanupJob(PurchaseOrderRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelay = 200)
    public void cleanup() {
        System.out.println("cleanup job ran, orders: " + repository.count());
    }
}
""".trimStart()

val referenceDataLoader = """
package com.acme.legacy;

import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

@Component
public class ReferenceDataLoader implements CommandLineRunner {
    @Override
    public void run(String... args) {
        System.out.println("reference data loader ran");
    }
}
""".trimStart()

val applicationProperties = """
spring.datasource.url=jdbc:postgresql://db.invalid:5432/shop
spring.datasource.username=shop
spring.datasource.password=secret
spring.jpa.open-in-view=false
spring.kafka.bootstrap-servers=kafka.invalid:9092
spring.kafka.consumer.group-id=legacy
spring.artemis.broker-url=tcp://mq.invalid:61616
rates.url=http://rates.invalid:8080
logging.level.org.springframework.test.context.cache=debug
""".trimStart()

val migration = """
create table purchase_order (
    id bigserial primary key,
    customer text not null,
    amount numeric(12, 2) not null,
    currency char(3) not null,
    details jsonb
);
""".trimStart()

val main = "src/main/java/com/acme/legacy/"
val test = "src/test/java/com/acme/legacy/"

/** The legacy application, before any change. */
fun legacy(): Map<String, String> = mapOf(
    main + "LegacyApplication.java" to legacyApplication,
    main + "PurchaseOrder.java" to purchaseOrder,
    main + "PurchaseOrderRepository.java" to repositoryInterface,
    main + "RatesClient.java" to ratesClient,
    main + "OrderService.java" to orderService,
    main + "OrderController.java" to orderController,
    main + "OrderEvents.java" to orderEvents,
    main + "PaymentEvents.java" to paymentEvents,
    main + "CleanupJob.java" to cleanupJob,
    main + "ReferenceDataLoader.java" to referenceDataLoader,
    "src/main/resources/application.properties" to applicationProperties,
    "src/main/resources/db/migration/V1__purchase_order.sql" to migration,
)

/** The application after the changes of step 5. */
fun changed(md: String): Map<String, String> = legacy() + mapOf(
    main + "LegacyApplication.java" to code(md, "// legacy: application"),
    main + "JpaConfig.java" to code(md, "// legacy: jpa config"),
    main + "SchedulingConfig.java" to code(md, "// legacy: scheduling"),
    main + "ReferenceDataLoader.java" to code(md, "// legacy: startup task"),
)

fun code(md: String, marker: String, language: String = "java"): String = block(md, marker, language).removePrefix("$marker\n")

// ---------------------------------------------------------------- builds

/** The test slices that moved in Spring Boot 4, from the table of spring-test-upgrade. */
val moved = mapOf(
    "org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest" to "org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest",
    "org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc" to "org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc",
    "org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest" to "org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest",
)

/** Spring Boot 4 code for Spring Boot 3.5: the moved test slices and the container class of Testcontainers 1. */
fun toBoot3(source: String): String = moved.entries.fold(source) { text, (four, three) -> text.replace(four, three) }
    .replace("org.testcontainers.postgresql.PostgreSQLContainer", "org.testcontainers.containers.PostgreSQLContainer")
    .replace("PostgreSQLContainer postgres()", "PostgreSQLContainer<?> postgres()")
    .replace("new PostgreSQLContainer(", "new PostgreSQLContainer<>(")

fun toBoot2(source: String): String = source.replace("jakarta.persistence.", "javax.persistence.").replace("jakarta.annotation.PostConstruct", "javax.annotation.PostConstruct")

fun dependency(group: String, artifact: String, scope: String = "") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (scope.isEmpty()) "" else "<scope>$scope</scope>"}</dependency>"

fun boot(artifact: String, scope: String = "") = dependency("org.springframework.boot", artifact, scope)

fun dependencies(line: String, h2: Boolean, kotlin: Boolean): String {
    val common = when (line) {
        "4.2" -> listOf(
            boot("spring-boot-starter-webmvc"), boot("spring-boot-starter-data-jpa"), boot("spring-boot-starter-artemis"), boot("spring-boot-starter-kafka"),
            boot("spring-boot-starter-flyway"), dependency("org.flywaydb", "flyway-database-postgresql"), dependency("org.postgresql", "postgresql", "runtime"),
            boot("spring-boot-starter-webmvc-test", "test"), boot("spring-boot-starter-data-jpa-test", "test"), boot("spring-boot-testcontainers", "test"),
            dependency("org.testcontainers", "testcontainers-postgresql", "test"),
        )
        "3.5" -> listOf(
            boot("spring-boot-starter-web"), boot("spring-boot-starter-data-jpa"), boot("spring-boot-starter-artemis"), dependency("org.springframework.kafka", "spring-kafka"),
            dependency("org.flywaydb", "flyway-core"), dependency("org.flywaydb", "flyway-database-postgresql"), dependency("org.postgresql", "postgresql", "runtime"),
            boot("spring-boot-starter-test", "test"), boot("spring-boot-testcontainers", "test"), dependency("org.testcontainers", "postgresql", "test"),
        )
        else -> listOf(
            boot("spring-boot-starter-web"), boot("spring-boot-starter-data-jpa"), boot("spring-boot-starter-artemis"), dependency("org.springframework.kafka", "spring-kafka"),
            dependency("org.flywaydb", "flyway-core"), dependency("org.postgresql", "postgresql", "runtime"),
            boot("spring-boot-starter-test", "test"), dependency("org.testcontainers", "postgresql", "test"),
        )
    }
    val extra = (if (h2) listOf(dependency("com.h2database", "h2", "test")) else emptyList()) +
        (if (kotlin) listOf(dependency("org.jetbrains.kotlin", "kotlin-stdlib"), dependency("org.jetbrains.kotlin", "kotlin-reflect")) else emptyList())
    return (common + extra).joinToString("\n    ")
}

fun pom(line: String, h2: Boolean = false, kotlin: Boolean = false): String {
    val version = mapOf("2.7" to boot27, "3.5" to boot35, "4.2" to boot42).getValue(line)
    val testcontainersBom = if (line == "2.7") "<dependencyManagement><dependencies><dependency><groupId>org.testcontainers</groupId><artifactId>testcontainers-bom</artifactId><version>$testcontainers1</version><type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>" else ""
    // Kotlin 1.9 of Spring Boot 3.5 does not find src/test/kotlin by itself; it reads the Java tests to see their classes
    val kotlinPlugin = if (kotlin) {
        "<plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><extensions>true</extensions>" +
            "<executions><execution><id>test-compile</id><goals><goal>test-compile</goal></goals><configuration><sourceDirs>" +
            "<sourceDir>src/test/kotlin</sourceDir><sourceDir>src/test/java</sourceDir></sourceDirs></configuration></execution></executions></plugin>"
    } else {
        ""
    }
    return """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>$version</version>
    <relativePath/>
  </parent>
  <groupId>com.acme</groupId>
  <artifactId>legacy</artifactId>
  <version>1.0</version>
  <properties>
    <java.version>21</java.version>
  </properties>
  $testcontainersBom
  <dependencies>
    ${dependencies(line, h2, kotlin)}
  </dependencies>
  <build>
    <plugins>
      $kotlinPlugin
    </plugins>
  </build>
</project>
""".trimStart()
}

fun project(name: String, line: String, files: Map<String, String>, h2: Boolean = false, kotlin: Boolean = false): Path {
    val dir = work.resolve("$name-$line")
    val convert: (String) -> String = when (line) {
        "2.7" -> ::toBoot2
        "3.5" -> ::toBoot3
        else -> { text -> text }
    }
    for ((path, text) in files + ("pom.xml" to pom(line, h2, kotlin))) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(if (path.endsWith(".java") || path.endsWith(".kt")) convert(text) else text)
    }
    return dir
}

// ---------------------------------------------------------------- test classes of the probes

fun testClass(name: String, annotations: String, imports: String, body: String = "    @Test\n    void contextLoads() {\n    }\n") = """
package com.acme.legacy;

import org.junit.jupiter.api.Test;
$imports

$annotations
class $name {
$body}
""".trimStart()

val bootTest = "import org.springframework.boot.test.context.SpringBootTest;"
val importConfig = "import org.springframework.context.annotation.Import;"
val mockitoBean = "import org.springframework.test.context.bean.override.mockito.MockitoBean;"
val activeProfiles = "import org.springframework.test.context.ActiveProfiles;"
val sleep = "    @Test\n    void takesASecond() throws Exception {\n        Thread.sleep(1000);\n    }\n"

fun stepTest(step: Int, name: String = "LegacyApplicationTests", body: String = "    @Test\n    void contextLoads() {\n    }\n"): String {
    val annotations = listOf("@SpringBootTest", "@Import(TestcontainersConfiguration.class)", "@MockitoBean(types = RatesClient.class)", "@ActiveProfiles(\"test\")").take(step).joinToString("\n")
    val imports = listOf(bootTest, importConfig, mockitoBean, activeProfiles).take(step).joinToString("\n")
    return testClass(name, annotations, imports, body)
}

// ---------------------------------------------------------------- probes

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(25).joinToString("\n").take(4000)
}

/** The last "Caused by:" of a test class's report, or of the output. */
fun rootCause(dir: Path, testClass: String, result: Result): String {
    val report = report(dir, testClass).ifEmpty { result.output }
    return Regex("Caused by: ([^\\n]+)").findAll(report).lastOrNull()?.groupValues?.get(1)?.trim() ?: "none"
}

fun causes(dir: Path, testClass: String, result: Result): String = report(dir, testClass).ifEmpty { result.output }

fun report(dir: Path, test: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-com.acme.legacy.$test.xml")
    if (!Files.exists(file)) return ""
    return read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
}

fun testsPassed(result: Result, count: Int): Boolean =
    result.exit == 0 && Regex("Tests run: $count, Failures: 0, Errors: 0, Skipped: 0\\s*\$", RegexOption.MULTILINE).containsMatchIn(result.output)

fun steps(line: String) {
    val md = read(stepsFile)
    val skillText = flat(read(skillFile))
    val container = code(md, "// legacy: testcontainers")
    val kafkaOnly = "spring.kafka.listener.auto-startup=false\n"

    // Step 0: the generated test fails on the database
    val p0 = project("step0", line, legacy() + (test + "LegacyApplicationTests.java" to code(md, "// legacy: context test")))
    val r0 = exec(p0, mvn("test"))
    val c0 = causes(p0, "LegacyApplicationTests", r0)
    check(rootCause(p0, "LegacyApplicationTests", r0) == "java.net.UnknownHostException: db.invalid" && "Unable to obtain connection from database" in c0, "Boot $line, step 0: the root cause should be the database: ${rootCause(p0, "LegacyApplicationTests", r0)}")
    check("| `java.net.UnknownHostException: db.invalid` after `Unable to obtain connection from database` |" in skillText, "SKILL.md should name the root cause of the database")

    // Step 1: with the container, the remote call in @PostConstruct
    val p1 = project("step1", line, legacy() + mapOf(test + "TestcontainersConfiguration.java" to container, test + "LegacyApplicationTests.java" to stepTest(2)))
    val r1 = exec(p1, mvn("test"))
    val c1 = causes(p1, "LegacyApplicationTests", r1)
    check(rootCause(p1, "LegacyApplicationTests", r1) == "java.net.UnknownHostException: rates.invalid" && "Invocation of init method failed" in c1 && "'ratesClient'" in c1, "Boot $line, step 1: the root cause should be the rates client: ${rootCause(p1, "LegacyApplicationTests", r1)}")

    // Step 2: with the mock, Kafka
    val p2 = project("step2", line, legacy() + mapOf(test + "TestcontainersConfiguration.java" to container, test + "LegacyApplicationTests.java" to stepTest(3)))
    val r2 = exec(p2, mvn("test"))
    check("No resolvable bootstrap urls given in bootstrap.servers" in rootCause(p2, "LegacyApplicationTests", r2), "Boot $line, step 2: the root cause should be Kafka: ${rootCause(p2, "LegacyApplicationTests", r2)}")
    testedOn("| A Kafka host that does not resolve |", line)

    // Step 3: with Kafka off, the context starts; JMS logs, the runner and the job run
    val p3 = project("step3", line, legacy() + mapOf(
        test + "TestcontainersConfiguration.java" to container,
        test + "LegacyApplicationTests.java" to stepTest(4, body = sleep),
        "src/test/resources/application-test.properties" to kafkaOnly,
    ))
    val r3 = exec(p3, mvn("test"))
    check(testsPassed(r3, 1), "Boot $line, step 3: the context should start with Kafka off: ${rootCause(p3, "LegacyApplicationTests", r3)}")
    check("AMQ219007: Cannot connect to server(s)" in r3.output && "JMSException" in r3.output, "Boot $line, step 3: the JMS listener should log AMQ219007")
    testedOn("| An Artemis broker that does not resolve |", line)
    check("reference data loader ran" in r3.output, "Boot $line, step 3: the runner should run in the test")
    testedOn("| `CommandLineRunner` |", line)
    check("cleanup job ran" in r3.output, "Boot $line, step 3: the scheduled job should run during the test")
    testedOn("| `@Scheduled` jobs |", line)
    testedOn("| `@MockitoBean` or `@MockBean` of a client that calls out in `@PostConstruct` |", line)

    // Step 4 and 5: the production changes, the composed annotation, the tests and the slices
    val testProperties = block(md, "# legacy: test properties", "properties").removePrefix("# legacy: test properties\n")
    val finalTests = mapOf(
        test + "TestcontainersConfiguration.java" to container,
        test + "LegacyApplicationTest.java" to code(md, "// legacy: annotation"),
        test + "OrderFlowTest.java" to code(md, "// legacy: test"),
        test + "OrderControllerTest.java" to code(md, "// legacy: web slice"),
        test + "PurchaseOrderRepositoryTest.java" to code(md, "// legacy: jpa slice"),
        test + "LegacyApplicationTests.java" to testClass("LegacyApplicationTests", "@LegacyApplicationTest", "", sleep),
        "src/test/resources/application-test.properties" to testProperties,
    )
    // In alphabetical order the web slice runs between the two full tests, on macOS and Linux alike
    val springProperties = if (line == "4.2") mapOf("src/test/resources/spring.properties" to block(md, "# legacy: spring properties", "properties").removePrefix("# legacy: spring properties\n")) else emptyMap()
    val p4 = project("final", line, changed(md) + finalTests + springProperties)
    val r4 = exec(p4, mvn("test", "-Dsurefire.runOrder=alphabetical"))
    check(testsPassed(r4, 4), "Boot $line: the final tests should pass: ${r4.tail()}")
    val left = listOf("cleanup job ran", "reference data loader ran", "AMQ219007").filter { it in r4.output }
    check(left.isEmpty(), "Boot $line: the test properties should switch off the job, the runner and JMS, but the log has: $left")
    if (line == "4.2") {
        val paused = project("final-paused", line, changed(md) + finalTests)
        val r5 = exec(paused, mvn("test", "-Dsurefire.runOrder=alphabetical"))
        check(testsPassed(r5, 4) && "AMQ219007" in r5.output && "restartContextIfNecessary" in r5.output, "Boot 4.2: without spring.properties, the context that starts again should start the JMS listener: ${r5.tail()}")
        testedOn("| A test slice between two full tests on Spring Boot 4 |", line)
    }
    val misses = Regex("missCount = (\\d+)").findAll(r4.output).map { it.groupValues[1].toInt() }.maxOrNull()
    check(misses == 3, "Boot $line: the final tests should start 3 contexts, one for @LegacyApplicationTest and one for each slice: $misses")

    // CI without Docker: the switch leaves the container out
    val r5 = exec(p4, mvn("test", "-Dtest=LegacyApplicationTests", "-Dtest.database.container=false"))
    check(rootCause(p4, "LegacyApplicationTests", r5) == "java.net.UnknownHostException: db.invalid", "Boot $line: -Dtest.database.container=false should leave the container out: ${rootCause(p4, "LegacyApplicationTests", r5)}")
    testedOn("| `test.database.container=false` without a database URL |", line)
    check("./mvnw -B test -Dtest.database.container=false -Dspring.datasource.url=jdbc:postgresql://postgres:5432/shop" in read(skillFile), "SKILL.md should show the command for CI without Docker")

    // The lazy client: the context starts without a mock
    val lazy = project("lazy-client", line, changed(md) + (main + "RatesClient.java" to code(md, "// legacy: lazy client")) + mapOf(
        test + "TestcontainersConfiguration.java" to container,
        test + "LegacyApplicationTests.java" to testClass("LegacyApplicationTests", "@SpringBootTest\n@Import(TestcontainersConfiguration.class)\n@ActiveProfiles(\"test\")", listOf(bootTest, importConfig, activeProfiles).joinToString("\n")),
        "src/test/resources/application-test.properties" to testProperties,
    ))
    check(testsPassed(exec(lazy, mvn("test")), 1), "Boot $line: with the lazy client, the context should start without a mock")

    // Kotlin
    val kotlinTests = mapOf(
        test + "TestcontainersConfiguration.java" to container,
        "src/test/kotlin/com/acme/legacy/LegacyApplicationTest.kt" to code(md, "// legacy: kotlin annotation", "kotlin"),
        "src/test/kotlin/com/acme/legacy/OrderFlowTest.kt" to code(md, "// legacy: kotlin test", "kotlin"),
        "src/test/resources/application-test.properties" to testProperties,
    )
    val kotlin = project("kotlin", line, changed(md) + kotlinTests, kotlin = true)
    val rk = exec(kotlin, mvn("test"))
    check(testsPassed(rk, 1), "Boot $line: the Kotlin test should pass: ${rk.tail()}")
}

fun pitfalls(line: String) {
    val md = read(stepsFile)
    val container = code(md, "// legacy: testcontainers")
    val kafkaOff = "spring.kafka.listener.auto-startup=false\n"
    val webSlice = code(md, "// legacy: web slice")

    // @EnableJpaRepositories on the main class breaks @WebMvcTest; the JpaConfig class does not
    val jpa = project("enable-jpa", line, legacy() + (test + "OrderControllerTest.java" to webSlice))
    val rj = exec(jpa, mvn("test"))
    check("No bean named 'entityManagerFactory' available" in rootCause(jpa, "OrderControllerTest", rj), "Boot $line: @EnableJpaRepositories on the main class should break @WebMvcTest: ${rootCause(jpa, "OrderControllerTest", rj)}")
    val fixed = project("jpa-config", line, legacy() + mapOf(main + "LegacyApplication.java" to code(md, "// legacy: application"), main + "JpaConfig.java" to code(md, "// legacy: jpa config"), test + "OrderControllerTest.java" to webSlice))
    check(testsPassed(exec(fixed, mvn("test")), 1), "Boot $line: @WebMvcTest should pass with JpaConfig")
    testedOn("| `@EnableJpaRepositories` on the main class |", line)

    // @ComponentScan on the main class loads every component in @WebMvcTest
    val scan = project("component-scan", line, legacy() + mapOf(main + "LegacyApplication.java" to scanningApplication, test + "OrderControllerTest.java" to webSlice))
    val rs = exec(scan, mvn("test"))
    check("No qualifying bean of type 'com.acme.legacy.PurchaseOrderRepository'" in rootCause(scan, "OrderControllerTest", rs), "Boot $line: @ComponentScan should load the job in @WebMvcTest: ${rootCause(scan, "OrderControllerTest", rs)}")
    testedOn("| `@ComponentScan` on the main class |", line)

    // ApplicationReadyEvent runs in tests too
    val ready = project("ready-event", line, legacy() + mapOf(
        main + "RatesClient.java" to readyEventClient,
        test + "TestcontainersConfiguration.java" to container,
        test + "LegacyApplicationTests.java" to testClass("LegacyApplicationTests", "@SpringBootTest\n@Import(TestcontainersConfiguration.class)\n@ActiveProfiles(\"test\")", listOf(bootTest, importConfig, activeProfiles).joinToString("\n")),
        "src/test/resources/application-test.properties" to kafkaOff,
    ))
    val rr = exec(ready, mvn("test"))
    check(rr.exit != 0 && rootCause(ready, "LegacyApplicationTests", rr) == "java.net.UnknownHostException: rates.invalid", "Boot $line: the call in ApplicationReadyEvent should still fail the test: ${rootCause(ready, "LegacyApplicationTests", rr)}")
    testedOn("| A remote call moved to `ApplicationReadyEvent` |", line)

    // H2 rejects the Postgres migration
    val jpaSlice = code(md, "// legacy: jpa slice")
    val h2 = project("h2", line, changed(md) + (test + "PurchaseOrderRepositoryTest.java" to jpaSlice.replace("@Import(TestcontainersConfiguration.class)\n", "").replace("import org.springframework.context.annotation.Import;\n", "")), h2 = true)
    val rh = exec(h2, mvn("test"))
    check("Unknown data type: \"JSONB\"" in rootCause(h2, "PurchaseOrderRepositoryTest", rh), "Boot $line: H2 should reject the jsonb migration: ${rootCause(h2, "PurchaseOrderRepositoryTest", rh)}")
    testedOn("| H2 in place of Postgres |", line)

    // @DataJpaTest uses the container without @AutoConfigureTestDatabase
    val slice = project("jpa-slice", line, changed(md) + mapOf(test + "TestcontainersConfiguration.java" to container, test + "PurchaseOrderRepositoryTest.java" to jpaSlice))
    check(testsPassed(exec(slice, mvn("test")), 1), "Boot $line: @DataJpaTest should use the container")
    testedOn("| `@DataJpaTest` with a `@ServiceConnection` container |", line)

    // Lazy initialization starts the context and fails on the first request
    val lazyBody = """
    @Autowired
    MockMvcTester mvc;

    @Test
    void contextLoads() {
    }

    @Test
    void firstRequestFails() {
        assertThat(mvc.get().uri("/orders/1/total")).hasFailed();
    }
"""
    val lazy = project("lazy-init", line, legacy() + mapOf(
        test + "TestcontainersConfiguration.java" to container,
        test + "LegacyApplicationTests.java" to testClass(
            "LegacyApplicationTests",
            "@SpringBootTest(properties = \"spring.main.lazy-initialization=true\")\n@AutoConfigureMockMvc\n@Import(TestcontainersConfiguration.class)\n@ActiveProfiles(\"test\")",
            listOf("import static org.assertj.core.api.Assertions.assertThat;", "import org.springframework.beans.factory.annotation.Autowired;", "import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;", "import org.springframework.test.web.servlet.assertj.MockMvcTester;", bootTest, importConfig, activeProfiles).joinToString("\n"),
            lazyBody,
        ),
        "src/test/resources/application-test.properties" to kafkaOff,
    ))
    check(testsPassed(exec(lazy, mvn("test")), 2), "Boot $line: lazy initialization should start the context and fail on the first request")
    testedOn("| `spring.main.lazy-initialization=true` |", line)
}

fun boot2() {
    val md = read(stepsFile)
    val base = code(md, "// legacy: boot 2 base")
    val flow = code(md, "// legacy: boot 2 test")
    val testProperties = block(md, "# legacy: test properties", "properties").removePrefix("# legacy: test properties\n")

    // The generated test fails on the database
    val p0 = project("step0", "2.7", legacy() + (test + "LegacyApplicationTests.java" to code(md, "// legacy: context test")))
    val r0 = exec(p0, mvn("test"))
    check(rootCause(p0, "LegacyApplicationTests", r0) == "java.net.UnknownHostException: db.invalid", "Boot 2.7: the root cause should be the database: ${rootCause(p0, "LegacyApplicationTests", r0)}")

    // With the base class: the rates client is mocked; spring.kafka.listener.auto-startup is ignored
    val p1 = project("base", "2.7", changed(md) + mapOf(test + "LegacyApplicationTestBase.java" to base, test + "OrderFlowTest.java" to flow, "src/test/resources/application-test.properties" to testProperties))
    val r1 = exec(p1, mvn("test"))
    val c1 = causes(p1, "OrderFlowTest", r1)
    check("No resolvable bootstrap urls given in bootstrap.servers" in rootCause(p1, "OrderFlowTest", r1) && "rates.invalid" !in c1, "Boot 2.7: spring.kafka.listener.auto-startup should be ignored, and the rates client mocked: ${rootCause(p1, "OrderFlowTest", r1)}")
    testedOn("| `spring.kafka.listener.auto-startup` before Spring Boot 3.1 |", "2.7")
    if ("rates.invalid" !in c1) testedOn("| `@MockitoBean` or `@MockBean` of a client that calls out in `@PostConstruct` |", "2.7")

    // With autoStartup from a property
    val p2 = project("kafka-attribute", "2.7", changed(md) + mapOf(
        main + "OrderEvents.java" to code(md, "// legacy: boot 2 kafka listener"),
        test + "LegacyApplicationTestBase.java" to base,
        test + "OrderFlowTest.java" to flow,
        "src/test/resources/application-test.properties" to testProperties + "app.kafka.auto-startup=false\n",
    ))
    val r2 = exec(p2, mvn("test"))
    check(testsPassed(r2, 1), "Boot 2.7: the test should pass with autoStartup from a property: ${r2.tail()}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(skill).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        val code = send(url.substringBefore('#')).statusCode()
        check(code == 200, "The link does not answer ($code): $url")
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

/** Records that a pitfall was observed on a Spring Boot line; the rows are compared at the end. */
fun testedOn(text: String, vararg lines: String) {
    tested.getOrPut(text) { mutableSetOf() }.addAll(lines.map { "Boot $it" })
}

fun compareTestedOn() {
    for ((text, lines) in tested) {
        val rows = pitfallsFile.readLines().filter { it.startsWith("|") && text in it }
        check(rows.size == 1, "${rows.size} rows of pitfalls.md contain $text")
        if (rows.size != 1) continue
        val last = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == lines, "pitfalls.md, $text: the last cell should be ${lines.sorted().joinToString(", ")}, not $last")
    }
    val rows = pitfallsFile.readLines().filter { it.startsWith("| ") && !it.startsWith("| Trap") }
    check(rows.size == tested.size, "pitfalls.md has ${rows.size} rows, the check probes ${tested.size}")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["TESTCONTAINERS_REUSE_ENABLE"] = "false"
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker + "\n") }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun status(url: String): Int = http.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

fun onCentral(path: String): Boolean = status(central + path) == 200

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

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

if (Runtime.version().feature() != 21) {
    System.err.println("Run this with JDK 21: Artemis of Spring Boot 3.5 fails on JDK 25.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-legacy")
versions()
for (line in listOf("3.5", "4.2")) {
    steps(line)
    pitfalls(line)
}
boot2()
compareTestedOn()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
