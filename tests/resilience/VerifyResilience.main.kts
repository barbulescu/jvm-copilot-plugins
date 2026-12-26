#!/usr/bin/env kotlin
/*
 * Checks the resilience plugin. Run from the repository root with JDK 25:
 * kotlin tests/resilience/VerifyResilience.main.kts
 *
 * It compares the versions in the skills with Maven Central and the Spring Boot BOMs, and reads with javap the release of
 * Spring Framework in which each resilience feature came and the attributes of the annotations that resilience-upgrade
 * maps. It builds Spring Boot projects with Maven: the examples of patterns.md in Java and Kotlin on Spring Boot 4.2,
 * Resilience4j on 3.5 and 4.2, Spring Retry on 3.5, and a probe for each pitfall that counts the calls. It reads the README
 * of Spring Retry and checks every link. It needs no Docker. Everything is cached in $TMPDIR/verify-resilience, with its own
 * local Maven repository, so ~/.m2 stays as it is.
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
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/resilience/skills/resilience-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = Path.of("plugins/resilience/skills/resilience-upgrade/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-resilience")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val resilience4j = "2.4.0"
val springRetry = "2.0.13"
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val framework42 = "7.1.1"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun bootPom(version: String) = read(download("org/springframework/boot/spring-boot-dependencies/$version/spring-boot-dependencies-$version.pom"))

fun managed(boot: String, name: String): String = Regex("<$name\\.version>([^<]+)</$name\\.version>").find(bootPom(boot))?.groupValues?.get(1) ?: "none"

/** The members of a class in a JAR, as javap prints them. */
fun javap(jar: Path, type: String): String {
    val result = exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", jar.toString(), type))
    return result.output
}

fun springJar(module: String, version: String) = download("org/springframework/$module/$version/$module-$version.jar")

fun versions() {
    val newest = newest(versionsOf("io/github/resilience4j/resilience4j-spring-boot4"))
    if (compare(newest, resilience4j) > 0) notes += "Maven Central has Resilience4j $newest, the skills name $resilience4j"
    check(versionsOf("io/github/resilience4j/resilience4j-spring-boot3").contains(resilience4j), "resilience4j-spring-boot3 $resilience4j should exist")
    check(managed(boots.getValue("3.5"), "spring-retry") == springRetry && managed(boots.getValue("4.2"), "spring-retry") == "none", "Spring Boot 3.5 should manage Spring Retry $springRetry and 4.2 none")
    check(managed(boots.getValue("4.2"), "spring-framework") == framework42, "Spring Boot 4.2 should have Spring Framework $framework42")

    // The release of each feature, and the Spring Boot that first has it
    fun has(module: String, version: String, type: String, member: String) = Regex("\\b$member\\(").containsMatchIn(javap(springJar(module, version), type))
    val retryable = "org.springframework.resilience.annotation.Retryable"
    val limit = "org.springframework.resilience.annotation.ConcurrencyLimit"
    val template = "org.springframework.core.retry.RetryTemplate"
    check(has("spring-context", "7.0.1", retryable, "maxRetries") && has("spring-context", "7.0.1", limit, "limit") && has("spring-core", "7.0.1", template, "execute"), "Spring Framework 7.0.1 should have @Retryable, @ConcurrencyLimit and RetryTemplate.execute")
    check(!has("spring-context", "7.0.1", retryable, "timeout") && has("spring-context", "7.0.2", retryable, "timeout"), "@Retryable(timeout) should come in 7.0.2")
    check(!has("spring-context", "7.0.2", limit, "policy") && has("spring-context", "7.0.3", limit, "policy"), "@ConcurrencyLimit(policy) should come in 7.0.3")
    check(!has("spring-core", "7.0.2", template, "invoke") && has("spring-core", "7.0.3", template, "invoke"), "RetryTemplate.invoke should come in 7.0.3")
    check(!has("spring-context", "7.1.0", limit, "accessTimeout") && has("spring-context", "7.1.1", limit, "accessTimeout"), "@ConcurrencyLimit(accessTimeout) should come in 7.1.1")
    for ((boot, version) in listOf("4.0.0" to "7.0.1", "4.0.1" to "7.0.2", "4.0.2" to "7.0.3", "4.2.0" to "7.1.0", "4.2.1" to "7.1.1")) {
        check(managed(boot, "spring-framework") == version, "Spring Boot $boot should have Spring Framework $version")
    }
    val table = read(codeFile)
    for (row in listOf(
        "| `@Retryable`, `@ConcurrencyLimit`, `@EnableResilientMethods`, `RetryTemplate.execute` | 7.0 (Spring Boot 4.0) |",
        "| `RetryTemplate.invoke` | 7.0.3 (Spring Boot 4.0.2) |",
        "| `@Retryable(timeout = ...)` | 7.0.2 (Spring Boot 4.0.1) |",
        "| `@ConcurrencyLimit(policy = REJECT)` | 7.0.3 (Spring Boot 4.0.2) |",
        "| `@ConcurrencyLimit(accessTimeout = ...)` | 7.1.1 (Spring Boot 4.2.1) |",
    )) check(row in table, "resilience-code should have the row $row")

    // The attributes that resilience-upgrade maps
    val retryJar = download("org/springframework/retry/spring-retry/$springRetry/spring-retry-$springRetry.jar")
    val old = javap(retryJar, "org.springframework.retry.annotation.Retryable")
    val backoff = javap(retryJar, "org.springframework.retry.annotation.Backoff")
    val new = javap(springJar("spring-context", framework42), retryable)
    check(listOf("retryFor", "noRetryFor", "maxAttempts", "backoff").all { Regex("\\b$it\\(").containsMatchIn(old) }, "Spring Retry's @Retryable should have retryFor, noRetryFor, maxAttempts and backoff")
    check(listOf("delay", "multiplier", "maxDelay").all { Regex("\\b$it\\(").containsMatchIn(backoff) }, "Spring Retry's @Backoff should have delay, multiplier and maxDelay")
    check(listOf("includes", "excludes", "maxRetries", "delay", "multiplier", "maxDelay").all { Regex("\\b$it\\(").containsMatchIn(new) }, "Spring Framework's @Retryable should have includes, excludes, maxRetries, delay, multiplier and maxDelay")
    check("superseded by **Spring Framework 7** and is now archived" in get("https://raw.githubusercontent.com/spring-projects/spring-retry/main/README.md"), "The README of Spring Retry should say that Spring Framework 7 superseded it")
}

// ---------------------------------------------------------------- projects

val application = "package com.acme.shop;\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ShopApplication {\n}\n"
val stockApi = "package com.acme.shop;\n\npublic interface StockApi {\n    int stock(String sku);\n}\n"
val unavailable = "package com.acme.shop;\n\npublic class StockUnavailableException extends RuntimeException {\n    public StockUnavailableException() {\n        super(\"inventory unavailable\");\n    }\n}\n"
val shop = mapOf(
    "src/main/java/com/acme/shop/ShopApplication.java" to application,
    "src/main/java/com/acme/shop/StockApi.java" to stockApi,
    "src/main/java/com/acme/shop/StockUnavailableException.java" to unavailable,
    // A client for the contexts without a mock
    "src/test/java/com/acme/shop/FakeStockApi.java" to "package com.acme.shop;\n\nimport org.springframework.stereotype.Component;\n\n@Component\nclass FakeStockApi implements StockApi {\n    public int stock(String sku) {\n        return 0;\n    }\n}\n",
)

/** Counts the calls of a Stock whose client always fails. */
val countTest = """
package com.acme.shop;

import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class CountTest {
    @MockitoBean
    StockApi api;

    @Autowired
    Stock stock;

    @Test
    void count() {
        when(api.stock("A1")).thenThrow(new StockUnavailableException());
        String result;
        try {
            result = "returned " + stock.available("A1");
        } catch (Exception e) {
            result = e.getClass().getSimpleName();
        }
        System.out.println("PROBE calls=" + mockingDetails(api).getInvocations().size() + " " + result);
    }
}
""".trimStart()

fun bootPomFor(line: String, dependencies: String, plugins: String = "") = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>25</java.version></properties>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter</artifactId></dependency>
    $dependencies
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build><plugins>$plugins</plugins></build>
</project>
""".trimStart()

fun probes(result: Result): Map<String, String> =
    Regex("^PROBE ([^ ]+) (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2] }

fun calls(result: Result): String = Regex("^PROBE calls=(\\d+)", RegexOption.MULTILINE).find(result.output)?.groupValues?.get(1) ?: "none"

// ---------------------------------------------------------------- Spring Framework 7

val inventory = """
package com.acme.shop;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.resilience.annotation.ConcurrencyLimit;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Service;

@Service
public class Inventory {
    final AtomicInteger calls = new AtomicInteger();

    @Retryable(delay = 10)
    public int stock(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    public int stockViaSelf(String sku) {
        return stock(sku);
    }

    public int calls() {
        return calls.get();
    }

    public void reset() {
        calls.set(0);
    }

    @ConcurrencyLimit(1)
    public String waits() throws InterruptedException {
        Thread.sleep(300);
        return "ok";
    }

    @ConcurrencyLimit(limit = 1, policy = ConcurrencyLimit.ThrottlePolicy.REJECT)
    public String rejects() throws InterruptedException {
        Thread.sleep(300);
        return "ok";
    }
}
""".trimStart()

val inventoryTest = """
package com.acme.shop;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;

@SpringBootTest
class InventoryTest {
    @Autowired
    Inventory inventory;

    @BeforeEach
    void reset() {
        inventory.reset();
    }

    static String attempt(Callable<Object> call) {
        try {
            return "returned " + call.call();
        } catch (Exception e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    @Test
    void direct() {
        String result = attempt(() -> inventory.stock("a"));
        System.out.println("PROBE direct calls=" + inventory.calls() + " " + result);
    }

    @Test
    void self() {
        attempt(() -> inventory.stockViaSelf("a"));
        System.out.println("PROBE self calls=" + inventory.calls());
    }

    @Test
    void field() {
        System.out.println("PROBE field " + attempt(() -> inventory.calls.get()));
    }

    @Test
    void template() {
        AtomicInteger calls = new AtomicInteger();
        var template = new RetryTemplate(RetryPolicy.builder().maxRetries(3).delay(Duration.ofMillis(10)).build());
        String result = attempt(() -> template.execute(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("inventory down");
        }));
        System.out.println("PROBE execute calls=" + calls.get() + " " + result);
        calls.set(0);
        result = attempt(() -> template.invoke(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("inventory down");
        }));
        System.out.println("PROBE invoke calls=" + calls.get() + " " + result);
    }

    String parallel(Callable<String> call) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            long start = System.nanoTime();
            List<Future<String>> futures = pool.invokeAll(List.of(call, call));
            StringBuilder result = new StringBuilder();
            for (Future<String> f : futures) {
                try {
                    result.append(f.get()).append(' ');
                } catch (Exception e) {
                    result.append(e.getCause().getClass().getSimpleName()).append(' ');
                }
            }
            return result + "ms=" + (System.nanoTime() - start) / 1_000_000;
        }
    }

    @Test
    void limits() throws Exception {
        System.out.println("PROBE waits " + parallel(inventory::waits));
        System.out.println("PROBE rejects " + parallel(inventory::rejects));
    }
}
""".trimStart()

fun spring7() {
    val md = read(patternsFile)
    val config = code(md, "// resilience: config", "java")
    val retry = code(md, "// resilience: retry", "java")
    val test = code(md, "// resilience: retry test", "java")
    val template = code(md, "// resilience: retry template", "java")
    val templateTest = """
package com.acme.shop;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;

class TemplateTest {
    @Test
    void template() {
        AtomicInteger calls = new AtomicInteger();
        StockApi api = s -> {
            if (calls.incrementAndGet() < 3) {
                throw new StockUnavailableException();
            }
            return 7;
        };
        String sku = "A1";
${template.prependIndent("        ")}
        System.out.println("PROBE template available=" + available + " calls=" + calls.get());
    }
}
"""
    val files = shop + mapOf(
        "pom.xml" to bootPomFor("4.2", ""),
        "src/main/java/com/acme/shop/ResilienceConfiguration.java" to config,
        "src/main/java/com/acme/shop/Stock.java" to retry,
        "src/test/java/com/acme/shop/StockTest.java" to test,
        "src/test/java/com/acme/shop/TemplateTest.java" to templateTest,
        "src/main/java/com/acme/shop/Inventory.java" to inventory,
        "src/test/java/com/acme/shop/InventoryTest.java" to inventoryTest,
    )
    val dir = project("spring7", files)
    val run = exec(dir, mvn("test"))
    val p = probes(run)
    check(run.exit == 0 && "Tests run: 2, Failures: 0, Errors: 0" in run.output, "Spring Boot 4.2: the retry example and its test should pass: ${run.tail()}")
    check(p["template"] == "available=7 calls=3", "The RetryTemplate example should answer after 3 calls: ${p["template"]}")
    check(p["direct"] == "calls=4 java.lang.IllegalStateException: inventory down", "@Retryable with the defaults should make 4 calls and throw the exception as it is: ${p["direct"]}")
    testedOn("| `maxRetries` and `maxAttempts` |", "Boot 4.2")
    check(p["self"] == "calls=1", "A call from the same class should not be retried: ${p["self"]}")
    testedOn("| A call from a method of the same class |", "Boot 4.2")
    check(p["field"]?.startsWith("java.lang.NullPointerException") == true, "The field of the proxy should be null: ${p["field"]}")
    testedOn("| A field of a bean with `@Retryable`, read from another class |", "Boot 4.2")
    check(p["execute"]?.matches(Regex("calls=4 org\\.springframework\\.core\\.retry\\.RetryException: Retry policy for operation '.*' exhausted; aborting execution")) == true, "execute should wrap the last exception: ${p["execute"]}")
    check(p["invoke"] == "calls=4 java.lang.IllegalStateException: inventory down", "invoke should throw the last exception as it is: ${p["invoke"]}")
    testedOn("| `RetryTemplate.execute` |", "Boot 4.2")
    val waits = Regex("ok ok ms=(\\d+)").find(p["waits"] ?: "")?.groupValues?.get(1)?.toInt() ?: 0
    val rejects = Regex("ms=(\\d+)").find(p["rejects"] ?: "")?.groupValues?.get(1)?.toInt() ?: Int.MAX_VALUE
    check(waits >= 600 && (p["rejects"]?.startsWith("InvocationRejectedException ok ") == true || p["rejects"]?.startsWith("ok InvocationRejectedException ") == true), "@ConcurrencyLimit should wait, and reject with REJECT: ${p["waits"]}, ${p["rejects"]}")
    check(rejects < 600, "REJECT should not wait: ${p["rejects"]}")
    testedOn("| `@ConcurrencyLimit` |", "Boot 4.2")

    // Without @EnableResilientMethods
    val off = project("spring7-off", files - "src/main/java/com/acme/shop/ResilienceConfiguration.java" + ("src/test/java/com/acme/shop/CountTest.java" to countTest))
    val offRun = exec(off, mvn("test", "-Dtest=CountTest,InventoryTest#direct"))
    check(calls(offRun) == "1" && probes(offRun)["direct"] == "calls=1 java.lang.IllegalStateException: inventory down", "Without @EnableResilientMethods the method should run once: ${calls(offRun)}")
    testedOn("| Spring Framework's `@Retryable` without `@EnableResilientMethods` |", "Boot 4.2")
}

/** A Spring Boot 4.2 project whose main code is Kotlin, with or without the kotlin-spring plugin. */
fun kotlinPom(spring: Boolean, dependencies: String = "") = bootPomFor("4.2", "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId></dependency>$dependencies",
        """
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <configuration>
    ${if (spring) "<compilerPlugins><plugin>spring</plugin></compilerPlugins>" else ""}
  </configuration>
  <executions><execution><id>compile</id><phase>compile</phase><goals><goal>compile</goal></goals>
    <configuration><sourceDirs><sourceDir>src/main/kotlin</sourceDir></sourceDirs></configuration></execution></executions>
  <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
</plugin>""")

val kotlinApplication = "package com.acme.shop\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication\nimport org.springframework.context.annotation.Configuration\nimport org.springframework.resilience.annotation.EnableResilientMethods\n\n@SpringBootApplication\nopen class ShopApplication\n\n@Configuration\n@EnableResilientMethods\nopen class ResilienceConfiguration\n"

fun kotlin() {
    val md = read(patternsFile)
    val stock = code(md, "// resilience: kotlin retry", "kotlin")
    val test = code(md, "// resilience: retry test", "java")
    val files = mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to "package com.acme.shop\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication\nimport org.springframework.context.annotation.Configuration\nimport org.springframework.resilience.annotation.EnableResilientMethods\n\n@SpringBootApplication\nopen class ShopApplication\n\n@Configuration\n@EnableResilientMethods\nopen class ResilienceConfiguration\n",
        "src/main/kotlin/com/acme/shop/StockApi.kt" to "package com.acme.shop\n\ninterface StockApi {\n    fun stock(sku: String): Int\n}\n\nclass StockUnavailableException : RuntimeException(\"inventory unavailable\")\n",
        "src/main/kotlin/com/acme/shop/Stock.kt" to stock,
        "src/test/java/com/acme/shop/StockTest.java" to test,
    )
    val ok = exec(project("kotlin", files + ("pom.xml" to kotlinPom(true))), mvn("test"))
    check(ok.exit == 0 && "Tests run: 2, Failures: 0, Errors: 0" in ok.output, "The Kotlin example should pass the same test: ${ok.tail()}")
    val final = exec(project("kotlin-final", files + ("pom.xml" to kotlinPom(false))), mvn("test"))
    check(final.exit != 0 && "final class" in final.output, "Without kotlin-spring the context should not start because the class is final: ${final.tail()}")
    testedOn("| A Kotlin class without the `kotlin-spring` plugin |", "Boot 4.2")
}

val prices = """
package com.acme.shop

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import java.util.concurrent.atomic.AtomicInteger
import org.springframework.resilience.annotation.Retryable
import org.springframework.stereotype.Service

@Service
class Prices {
    private val counter = AtomicInteger()

    fun calls(): Int = counter.get()

    fun reset() = counter.set(0)

    @Retryable(delay = 10)
    fun swallowed(sku: String): Int? = runCatching { remote(sku) }.getOrNull()

    @Retryable(delay = 10)
    fun price(sku: String): Int = remote(sku)

    @Retry(name = "prices")
    fun retriedSwallowed(sku: String): Int? = runCatching { remote(sku) }.getOrNull()

    @CircuitBreaker(name = "prices")
    fun guardedSwallowed(sku: String): Int? = runCatching { remote(sku) }.getOrNull()

    @CircuitBreaker(name = "prices")
    fun guarded(sku: String): Int = remote(sku)

    private fun remote(sku: String): Int {
        counter.incrementAndGet()
        throw IllegalStateException("prices down")
    }
}

@Service
class Quotes(private val prices: Prices) {
    fun quote(sku: String): Int? = runCatching { prices.price(sku) }.getOrNull()
}
""".trimStart()

val swallowTest = """
package com.acme.shop;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"resilience4j.circuitbreaker.instances.prices.minimum-number-of-calls=5", "resilience4j.circuitbreaker.instances.prices.sliding-window-size=5"})
class SwallowTest {
    @Autowired
    Prices prices;

    @Autowired
    Quotes quotes;

    @Autowired
    CircuitBreakerRegistry breakers;

    @BeforeEach
    void reset() {
        prices.reset();
        breakers.circuitBreaker("prices").reset();
    }

    String breaker() {
        var breaker = breakers.circuitBreaker("prices");
        return breaker.getState() + " failed=" + breaker.getMetrics().getNumberOfFailedCalls();
    }

    @Test
    void retryable() {
        Integer result = prices.swallowed("a");
        System.out.println("PROBE swallowed calls=" + prices.calls() + " returned " + result);
    }

    @Test
    void caller() {
        Integer result = quotes.quote("a");
        System.out.println("PROBE caller calls=" + prices.calls() + " returned " + result);
    }

    @Test
    void retry() {
        Integer result = prices.retriedSwallowed("a");
        System.out.println("PROBE retry calls=" + prices.calls() + " returned " + result);
    }

    @Test
    void breakerSwallowed() {
        for (int i = 0; i < 10; i++) {
            prices.guardedSwallowed("a");
        }
        System.out.println("PROBE breaker-swallowed calls=" + prices.calls() + " breaker=" + breaker());
    }

    @Test
    void breakerThrown() {
        for (int i = 0; i < 10; i++) {
            try {
                prices.guarded("a");
            } catch (RuntimeException e) {
                // counted by the breaker
            }
        }
        System.out.println("PROBE breaker-thrown calls=" + prices.calls() + " breaker=" + breaker());
    }
}
""".trimStart()

/** runCatching in Kotlin inside the method that a retry or a breaker guards, and in the caller. */
fun kotlinRunCatching() {
    val md = read(patternsFile)
    val files = mapOf(
        "pom.xml" to kotlinPom(true, code(md, "<!-- resilience: resilience4j boot 4 -->", "xml")),
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to kotlinApplication,
        "src/main/kotlin/com/acme/shop/Prices.kt" to prices,
        "src/test/java/com/acme/shop/SwallowTest.java" to swallowTest,
    )
    val run = exec(project("kotlin-run-catching", files), mvn("test"))
    val p = probes(run)
    check(run.exit == 0, "The runCatching probes should run: ${run.tail()}")
    check(p["swallowed"] == "calls=1 returned null" && p["retry"] == "calls=1 returned null", "runCatching inside @Retryable and @Retry should leave one call: ${p["swallowed"]}, ${p["retry"]}")
    check(p["caller"] == "calls=4 returned null", "runCatching in the caller should come after all 4 calls: ${p["caller"]}")
    check(p["breaker-swallowed"] == "calls=10 breaker=CLOSED failed=0" && p["breaker-thrown"] == "calls=5 breaker=OPEN failed=5", "The breaker should count swallowed failures as successes: ${p["breaker-swallowed"]}, ${p["breaker-thrown"]}")
    val text = flat(read(pitfallsFile))
    check("`CLOSED` with 0 failed calls after 10 failures" in text && "makes all 4 calls first" in text, "pitfalls.md should give the breaker state and the calls")
    testedOn("| `runCatching`, or `try` and `catch`, inside a method with `@Retryable`, `@Retry` or `@CircuitBreaker` |", "Boot 4.2")
}

// ---------------------------------------------------------------- Resilience4j

val r4jInventory = """
package com.acme.shop;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

@Service
public class Inventory {
    private final AtomicInteger calls = new AtomicInteger();

    public int calls() {
        return calls.get();
    }

    public void reset() {
        calls.set(0);
    }

    @Retry(name = "inventory")
    public int retried(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    @CircuitBreaker(name = "inventory")
    public int guarded(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    @Retry(name = "inventory")
    @CircuitBreaker(name = "inventory")
    public int both(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    @CircuitBreaker(name = "inventory", fallbackMethod = "noStock")
    public int withoutThrowable(String sku) {
        throw new IllegalStateException("inventory down");
    }

    public int noStock(String sku) {
        return 0;
    }

    @Retry(name = "inventory")
    @CircuitBreaker(name = "inventory", fallbackMethod = "unknown")
    public int fallbackOnBreaker(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    @Retry(name = "inventory", fallbackMethod = "unknown")
    @CircuitBreaker(name = "inventory")
    public int fallbackOnRetry(String sku) {
        calls.incrementAndGet();
        throw new IllegalStateException("inventory down");
    }

    private int unknown(String sku, Throwable cause) {
        return -1;
    }

    @TimeLimiter(name = "inventory")
    public int limited(String sku) {
        return 1;
    }
}
""".trimStart()

fun r4jTest(name: String, properties: String) = """
package com.acme.shop;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {$properties})
class $name {
    @Autowired
    Inventory inventory;

    @Autowired
    CircuitBreakerRegistry breakers;

    @BeforeEach
    void reset() {
        inventory.reset();
        breakers.circuitBreaker("inventory").reset();
    }

    static String attempt(Supplier<Object> call) {
        try {
            return "returned " + call.get();
        } catch (Exception e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    String breaker() {
        var breaker = breakers.circuitBreaker("inventory");
        return breaker.getState() + " failed=" + breaker.getMetrics().getNumberOfFailedCalls();
    }

    @Test
    void retried() {
        String result = attempt(() -> inventory.retried("a"));
        System.out.println("PROBE $name.retried calls=" + inventory.calls() + " " + result);
    }

    @Test
    void guarded() {
        for (int i = 0; i < 10; i++) {
            attempt(() -> inventory.guarded("a"));
        }
        System.out.println("PROBE $name.guarded calls=" + inventory.calls() + " breaker=" + breaker());
    }

    @Test
    void both() {
        attempt(() -> inventory.both("a"));
        System.out.println("PROBE $name.both calls=" + inventory.calls() + " breaker=" + breaker());
    }

    @Test
    void withoutThrowable() {
        System.out.println("PROBE $name.withoutThrowable " + attempt(() -> inventory.withoutThrowable("a")));
    }

    @Test
    void fallbackOnBreaker() {
        String result = attempt(() -> inventory.fallbackOnBreaker("a"));
        System.out.println("PROBE $name.fallbackOnBreaker calls=" + inventory.calls() + " " + result);
    }

    @Test
    void fallbackOnRetry() {
        String result = attempt(() -> inventory.fallbackOnRetry("a"));
        System.out.println("PROBE $name.fallbackOnRetry calls=" + inventory.calls() + " " + result);
    }

    @Test
    void limited() {
        System.out.println("PROBE $name.limited " + attempt(() -> inventory.limited("a")));
    }
}
""".trimStart()

fun resilience4j(line: String) {
    val md = read(patternsFile)
    val token = "Boot $line"
    val dependencies = code(md, if (line == "4.2") "<!-- resilience: resilience4j boot 4 -->" else "<!-- resilience: resilience4j boot 3 -->", "xml")
    val files = shop + mapOf(
        "src/main/resources/application.properties" to code(md, "# resilience: resilience4j properties", "properties"),
        "src/main/java/com/acme/shop/Stock.java" to code(md, "// resilience: resilience4j service", "java"),
        "src/test/java/com/acme/shop/StockTest.java" to code(md, "// resilience: resilience4j test", "java"),
        "src/main/java/com/acme/shop/Inventory.java" to r4jInventory,
        // Without the properties of the example, so that the probes get the defaults and a short wait
        "src/test/java/com/acme/shop/DefaultsTest.java" to r4jTest("DefaultsTest", "\"spring.config.location=optional:classpath:none.properties\", \"resilience4j.retry.instances.inventory.wait-duration=10ms\""),
        "src/test/java/com/acme/shop/TypoTest.java" to r4jTest("TypoTest", "\"spring.config.location=optional:classpath:none.properties\", \"resilience4j.circuitbreaker.instances.inventry.minimum-number-of-calls=2\""),
        "src/test/java/com/acme/shop/NameTest.java" to r4jTest("NameTest", "\"spring.config.location=optional:classpath:none.properties\", \"resilience4j.circuitbreaker.instances.inventory.minimum-number-of-calls=2\""),
    )
    val dir = project("r4j-$line", files + ("pom.xml" to bootPomFor(line, dependencies)))
    val run = exec(dir, mvn("test"))
    val p = probes(run)
    check(Regex("Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: [0-9.]+ s -- in com.acme.shop.StockTest").containsMatchIn(run.output), "Spring Boot $line: the Resilience4j example should open the breaker after 5 calls: ${run.tail()}")
    check(p["DefaultsTest.retried"] == "calls=3 java.lang.IllegalStateException: inventory down", "Spring Boot $line: @Retry should make 3 calls: ${p["DefaultsTest.retried"]}")
    testedOn("| `maxRetries` and `maxAttempts` |", token)
    check(p["DefaultsTest.guarded"] == "calls=10 breaker=CLOSED failed=10", "Spring Boot $line: the breaker should stay closed after 10 failures: ${p["DefaultsTest.guarded"]}")
    testedOn("| A circuit breaker with the defaults |", token)
    check(p["DefaultsTest.both"] == "calls=3 breaker=CLOSED failed=3", "Spring Boot $line: each attempt should count in the breaker: ${p["DefaultsTest.both"]}")
    testedOn("| `@Retry` and `@CircuitBreaker` on the same method |", token)
    check(p["DefaultsTest.withoutThrowable"] == "java.lang.IllegalStateException: inventory down", "Spring Boot $line: a fallback without Throwable should not be used: ${p["DefaultsTest.withoutThrowable"]}")
    testedOn("| A fallback without the `Throwable` parameter |", token)
    check(p["DefaultsTest.fallbackOnBreaker"] == "calls=1 returned -1" && p["DefaultsTest.fallbackOnRetry"] == "calls=3 returned -1", "Spring Boot $line: the fallback on the breaker should stop the retry: ${p["DefaultsTest.fallbackOnBreaker"]}, ${p["DefaultsTest.fallbackOnRetry"]}")
    testedOn("| `fallbackMethod` on `@CircuitBreaker` with `@Retry` on the same method |", token)
    if (line == "4.2") {
        check(p["DefaultsTest.limited"] == "io.github.resilience4j.spring6.timelimiter.configure.IllegalReturnTypeException: int com.acme.shop.Inventory#limited has unsupported by @TimeLimiter return type. CompletionStage expected.", "@TimeLimiter on an int should fail at the call: ${p["DefaultsTest.limited"]}")
        testedOn("| `@TimeLimiter` on a method that returns a value |", token)
        check(p["TypoTest.guarded"] == "calls=10 breaker=CLOSED failed=10" && p["NameTest.guarded"]?.startsWith("calls=2 breaker=OPEN") == true, "A typo in the instance name should leave the defaults: ${p["TypoTest.guarded"]}, ${p["NameTest.guarded"]}")
        testedOn("| An instance name in the properties with a typo |", token)
    }

    // Without the AOP starter
    val withoutAop = dependencies.replace(Regex("<dependency>\\s*<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot-starter-aspectj?</artifactId>\\s*</dependency>|<dependency>\\s*<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot-starter-aop</artifactId>\\s*</dependency>"), "")
    check(withoutAop != dependencies, "The Resilience4j block for Spring Boot $line should have the AOP starter")
    val bare = project("r4j-$line-no-aop", files + ("pom.xml" to bootPomFor(line, withoutAop)))
    val bareRun = exec(bare, mvn("test", "-Dtest=DefaultsTest"))
    val q = probes(bareRun)
    check(q["DefaultsTest.retried"] == "calls=1 java.lang.IllegalStateException: inventory down" && q["DefaultsTest.both"] == "calls=1 breaker=CLOSED failed=0", "Spring Boot $line without AOP: Resilience4j should do nothing: ${q["DefaultsTest.retried"]}, ${q["DefaultsTest.both"]}")
    testedOn("| Resilience4j without the AOP starter |", token)
}

// ---------------------------------------------------------------- Spring Retry and Spring Boot 4

fun springRetry() {
    val md = read(patternsFile)
    val dependencies = code(md, "<!-- resilience: spring retry boot 3 -->", "xml")
    val stock = code(md, "// resilience: spring retry", "java")
    val test = code(md, "// resilience: retry test", "java")
    val files = shop + mapOf("src/main/java/com/acme/shop/Stock.java" to stock, "src/test/java/com/acme/shop/StockTest.java" to test, "src/test/java/com/acme/shop/CountTest.java" to countTest)
    val run = exec(project("spring-retry", files + ("pom.xml" to bootPomFor("3.5", dependencies))), mvn("test"))
    check(run.exit == 0 && "Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed" in run.output && calls(run) == "3", "Spring Retry on Spring Boot 3.5 should pass the test of the Spring Framework example: ${run.tail()}")
    testedOn("| `maxRetries` and `maxAttempts` |", "Boot 3.5")
    check("`maxAttempts = 3` makes 3 calls, as `maxRetries = 2` does in Spring Framework 7; the test of the Spring Framework example passes unchanged." in flat(md), "patterns.md should say that the test passes unchanged")
    val off = files + ("src/main/java/com/acme/shop/Stock.java" to stock.replace("@EnableRetry\n", ""))
    val offRun = exec(project("spring-retry-off", off + ("pom.xml" to bootPomFor("3.5", dependencies))), mvn("test", "-Dtest=CountTest"))
    check(calls(offRun) == "1", "Spring Retry without @EnableRetry should call once: ${calls(offRun)} ${offRun.tail()}")
    testedOn("| Spring Retry's `@Retryable` without `@EnableRetry` |", "Boot 3.5")
}

fun boot4() {
    val md = read(patternsFile)
    val upgrade = flat(read(upgradeFile))
    for (artifact in listOf("org.springframework.boot:spring-boot-starter-aop", "org.springframework.retry:spring-retry")) {
        val (group, name) = artifact.split(':')
        val dir = project("boot4-$name", mapOf("pom.xml" to bootPomFor("4.2", "<dependency><groupId>$group</groupId><artifactId>$name</artifactId></dependency>")))
        val message = "'dependencies.dependency.version' for $artifact:jar is missing."
        check(message in exec(dir, mvn("validate")).output && message in upgrade, "Spring Boot 4.2 should have no version for $artifact: $message")
    }
    testedOn("| `spring-boot-starter-aop` or `spring-retry` on Spring Boot 4 |", "Boot 4.2")
    val dependencies = code(md, "<!-- resilience: resilience4j boot 4 -->", "xml").replace("resilience4j-spring-boot4", "resilience4j-spring-boot3")
    val files = shop + mapOf("src/main/java/com/acme/shop/Stock.java" to code(md, "// resilience: resilience4j service", "java"), "src/test/java/com/acme/shop/CountTest.java" to countTest)
    val run = exec(project("boot4-r4j-boot3", files + ("pom.xml" to bootPomFor("4.2", dependencies))), mvn("test"))
    val message = "Module 'io.github.resilience4j:resilience4j-spring-boot3' is only compatible with Spring Boot 3.x"
    check(run.exit != 0 && message in run.output && message in upgrade, "resilience4j-spring-boot3 should refuse Spring Boot 4.2: ${run.tail()}")
    testedOn("| `resilience4j-spring-boot3` on Spring Boot 4 |", "Boot 4.2")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/resilience")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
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

fun exec(dir: Path, command: List<String>): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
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

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

fun newest(versions: List<String>): String = versions.maxWithOrNull { a, b -> compare(a, b) }!!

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
    val metadata = name == "maven-metadata.xml"
    val target = cache.resolve(if (metadata) path.replace('/', '_') else name)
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

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-resilience")
versions()
spring7()
kotlin()
kotlinRunCatching()
for (line in boots.keys) resilience4j(line)
springRetry()
boot4()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
