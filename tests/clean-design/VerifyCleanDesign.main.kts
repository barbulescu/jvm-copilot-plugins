#!/usr/bin/env kotlin
/*
 * Checks the clean-design plugin. Run from the repository root with JDK 21:
 * kotlin tests/clean-design/VerifyCleanDesign.main.kts
 *
 * It reads the newest ArchUnit, Spring Modulith and Spring Boot releases from Maven Central and the Spring Boot version
 * that each Spring Modulith line builds on. It runs the hotspot command of clean-design-assess on a git repository with a
 * known history, jdeps and the metrics test in Java and Kotlin on a sample shop with two package cycles, and compares the
 * output with measure.md. It builds the shop before the moves of clean-design-refactor, after the first move and after
 * all moves, with the same characterization test on each. On Spring Boot 3.5 and 4.2 it runs the Spring Modulith test
 * before and after the moves, and starts contexts with bean cycles for each Spring trap. It checks every link. Everything
 * is cached in $TMPDIR/verify-clean-design, with its own local Maven repository, so ~/.m2 stays as it is.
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
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val assess: Path = Path.of("plugins/clean-design/skills/clean-design-assess")
val refactor: Path = Path.of("plugins/clean-design/skills/clean-design-refactor")
val assessFile: Path = assess.resolve("SKILL.md")
val measureFile: Path = assess.resolve("references/measure.md")
val refactorFile: Path = refactor.resolve("SKILL.md")
val movesFile: Path = refactor.resolve("references/moves.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-clean-design")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val archunit = "1.5.1"
val junit = "6.1.3"
val kotlinVersion = "2.5.0"
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val moduliths = mapOf("3.5" to "1.4.14", "4.2" to "2.2.0")
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val newestArchunit = newest(versionsOf("com/tngtech/archunit/archunit"), "")
    if (newestArchunit != archunit) notes += "Maven Central has ArchUnit $newestArchunit, the skills name $archunit"
    check("`com.tngtech.archunit:archunit` $archunit" in flat(read(measureFile)), "measure.md should name ArchUnit $archunit")
    val bootVersions = versionsOf("org/springframework/boot/spring-boot-dependencies")
    val modulithVersions = versionsOf("org/springframework/modulith/spring-modulith-core")
    val refactorText = flat(read(refactorFile))
    for ((line, boot) in boots) {
        val newestBoot = newest(bootVersions, "$line.")
        if (compare(newestBoot, boot) > 0) notes += "Spring Boot $newestBoot is out; the check uses $boot"
        val modulith = moduliths.getValue(line)
        val newestModulith = newest(modulithVersions, modulith.substringBeforeLast('.') + ".")
        if (compare(newestModulith, modulith) > 0) notes += "Spring Modulith $newestModulith is out; the check uses $modulith"
        val pom = read(download("org/springframework/modulith/spring-modulith-core/$modulith/spring-modulith-core-$modulith.pom"))
        val built = Regex("<artifactId>spring-boot-autoconfigure</artifactId>\\s*<version>([^<]+)</version>").find(pom)?.groupValues?.get(1) ?: "none"
        check(built.startsWith("$line."), "Spring Modulith $modulith should build on Spring Boot $line: $built")
        check("| $line | ${modulith.substringBeforeLast('.')} |" in refactorText, "clean-design-refactor should pair Spring Boot $line with Spring Modulith ${modulith.substringBeforeLast('.')}")
    }
    val newestLine = modulithVersions.maxWithOrNull { a, b -> compare(a, b) }!!.substringBeforeLast('.')
    if (compare(newestLine, "2.2") > 0) notes += "Spring Modulith $newestLine is out"
}

// ---------------------------------------------------------------- hotspots

fun git(dir: Path, vararg arguments: String): Result = exec(dir, listOf("git") + arguments)

fun hotspots() {
    val command = block(read(assessFile), "git log --since=1.year", "bash")
    val dir = work.resolve("history")
    Files.createDirectories(dir.resolve("src"))
    git(dir, "init", "-q")
    fun commit(file: String, lines: Int, message: String) {
        val path = dir.resolve(file)
        Files.createDirectories(path.parent)
        path.writeText((1..lines).joinToString("\n") { "// $message $it" } + "\n")
        git(dir, "add", "-A")
        git(dir, "-c", "user.name=check", "-c", "user.email=check@example.invalid", "commit", "-q", "-m", message)
    }
    repeat(5) { commit("src/Order.java", 30 + it, "order $it") }
    repeat(3) { commit("src/Customer.kt", 10, "customer $it") }
    commit("src/Invoice.java", 7, "invoice")
    repeat(4) { commit("src/Gone.java", 5, "gone $it") }
    Files.delete(dir.resolve("src/Gone.java"))
    git(dir, "add", "-A")
    git(dir, "-c", "user.name=check", "-c", "user.email=check@example.invalid", "commit", "-q", "-m", "remove")
    repeat(6) { commit("README.md", 3, "readme $it") }
    val result = exec(dir, listOf("sh", "-c", command))
    val lines = javaLines(result.output).map { it.trim().replace(Regex("\\s+"), " ") }
    check(lines == listOf("5 34 src/Order.java", "3 10 src/Customer.kt", "1 7 src/Invoice.java"), "The hotspot command should list changes, lines and path, without deleted files and Markdown: $lines")
}

// ---------------------------------------------------------------- the shop

val order = """
package com.acme.shop.order;

import java.math.BigDecimal;

public record Order(long id, long customerId, BigDecimal amount) {
}
""".trimStart()

val orderRepositoryBefore = """
package com.acme.shop.order;

import java.util.ArrayList;
import java.util.List;

public class OrderRepository {
    private final List<Order> orders = new ArrayList<>();

    public Order save(Order order) {
        orders.add(order);
        return order;
    }

    public List<Order> findByCustomer(long customerId) {
        return orders.stream().filter(order -> order.customerId() == customerId).toList();
    }
}
""".trimStart()

val customer = """
package com.acme.shop.customer;

public record Customer(long id, String email, boolean loyal) {
}
""".trimStart()

val invoiceServiceBefore = """
package com.acme.shop.billing;

import com.acme.shop.order.Order;
import java.util.ArrayList;
import java.util.List;

public class InvoiceService {
    private final List<String> invoices = new ArrayList<>();

    public void invoice(Order order) {
        invoices.add("Invoice for order " + order.id() + ": " + order.amount());
    }

    public List<String> invoices() {
        return List.copyOf(invoices);
    }
}
""".trimStart()

val mailer = """
package com.acme.shop.util;

import java.util.ArrayList;
import java.util.List;

public final class Mailer {
    public static final List<String> SENT = new ArrayList<>();

    private Mailer() {
    }

    public static void send(String to, String text) {
        SENT.add(to + ": " + text);
    }
}
""".trimStart()

val shopBefore = """
package com.acme.shop;

import com.acme.shop.billing.InvoiceService;
import com.acme.shop.customer.CustomerService;
import com.acme.shop.order.Order;
import com.acme.shop.order.OrderRepository;
import com.acme.shop.order.OrderService;
import com.acme.shop.util.Mailer;
import java.math.BigDecimal;
import java.util.List;

public final class Shop {
    private final CustomerService customers;
    private final OrderService orders;
    private final InvoiceService invoices;

    private Shop(CustomerService customers, OrderService orders, InvoiceService invoices) {
        this.customers = customers;
        this.orders = orders;
        this.invoices = invoices;
    }

    public static Shop create() {
        OrderRepository repository = new OrderRepository();
        CustomerService customers = new CustomerService();
        InvoiceService invoices = new InvoiceService();
        OrderService orders = new OrderService(repository, customers, invoices);
        customers.setOrders(orders);
        return new Shop(customers, orders, invoices);
    }

    public void register(long id, String email) {
        customers.register(id, email);
    }

    public Order place(long id, long customerId, BigDecimal amount) {
        return orders.place(id, customerId, amount);
    }

    public List<String> invoices() {
        return invoices.invoices();
    }
}
""".trimStart()

val shopAfterMoveOne = shopBefore.replace("new CustomerService();", "new CustomerService(repository);").replace("        customers.setOrders(orders);\n", "")

fun shopAfter(md: String): String {
    val wiring = code(md, "// moves: wiring").prependIndent("    ")
    return shopBefore.replace(Regex("    public static Shop create\\(\\) \\{.*?\\n    }\\n", RegexOption.DOT_MATCHES_ALL), Regex.escapeReplacement(wiring))
}

val main = "src/main/java/com/acme/shop/"
val test = "src/test/java/com/acme/shop/"

fun before(md: String): Map<String, String> = mapOf(
    main + "order/Order.java" to order,
    main + "order/OrderRepository.java" to orderRepositoryBefore,
    main + "order/OrderService.java" to code(md, "// moves: before order service"),
    main + "customer/Customer.java" to customer,
    main + "customer/CustomerService.java" to code(md, "// moves: before customer service"),
    main + "billing/InvoiceService.java" to invoiceServiceBefore,
    main + "util/Mailer.java" to mailer,
    main + "Shop.java" to shopBefore,
)

fun afterMoveOne(md: String): Map<String, String> = before(md) + mapOf(
    main + "customer/OrderHistory.java" to code(md, "// moves: order history"),
    main + "customer/CustomerService.java" to code(md, "// moves: customer service"),
    main + "order/OrderRepository.java" to code(md, "// moves: order repository"),
    main + "Shop.java" to shopAfterMoveOne,
)

fun after(md: String): Map<String, String> = afterMoveOne(md) + mapOf(
    main + "order/OrderListener.java" to code(md, "// moves: order listener"),
    main + "billing/InvoiceService.java" to code(md, "// moves: invoice service"),
    main + "order/Notifier.java" to code(md, "// moves: notifier"),
    main + "order/Pricing.java" to code(md, "// moves: pricing"),
    main + "order/OrderService.java" to code(md, "// moves: order service"),
    main + "Shop.java" to shopAfter(md),
)

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String = "java"): String = block(md, "$marker\n", language).removePrefix("$marker\n")

fun shopPom(kotlin: Boolean) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency><groupId>org.junit</groupId><artifactId>junit-bom</artifactId><version>$junit</version><type>pom</type><scope>import</scope></dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
    <dependency><groupId>com.tngtech.archunit</groupId><artifactId>archunit</artifactId><version>$archunit</version><scope>test</scope></dependency>
    ${if (kotlin) "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinVersion</version><scope>test</scope></dependency>" else ""}
  </dependencies>
  <build>
    <plugins>
      ${if (kotlin) "<plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinVersion</version><extensions>true</extensions><configuration><jvmTarget>21</jvmTarget></configuration></plugin>" else ""}
      <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version>
        <configuration><argLine>-Duser.language=en -Duser.country=US</argLine></configuration></plugin>
    </plugins>
  </build>
</project>
""".trimStart()

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

fun cycles(output: String): Set<String> =
    Regex("Cycle detected: (Slice \\w+) ->\\s+(Slice \\w+) ->\\s+(Slice \\w+)").findAll(output).map { "${it.groupValues[1]} -> ${it.groupValues[2]} -> ${it.groupValues[3]}" }.toSet()

fun shop() {
    val md = read(movesFile)
    val measure = read(measureFile)
    val metricsJava = code(measure, "// measure: java")
    val expected = javaLines(block(measure, "com.acme.shop.billing | ", "text"))
    val characterization = code(md, "// moves: characterization test")

    // jdeps on the classes before the moves
    val beforeDir = project("before", before(md) + mapOf(test + "DesignMetricsTest.java" to metricsJava, test + "ShopTest.java" to characterization, "pom.xml" to shopPom(false)))
    val result = exec(beforeDir, mvn("test"))
    val jdepsCommand = block(read(assessFile), "jdeps -verbose:package", "bash").trim()
    val jdeps = Path.of(System.getProperty("java.home"), "bin", "jdeps").toString()
    val graph = exec(beforeDir, listOf(jdeps) + jdepsCommand.split(" ").drop(1).map { it.replace("'", "") })
    val edges = javaLines(graph.output).filter { "->" in it && "classes ->" !in it }.map { it.trim().replace(Regex("\\s+"), " ") }
    val documented = javaLines(block(measure, "   com.acme.shop ", "text")).map { it.trim().replace(Regex("\\s+"), " ") }
    check(edges.isNotEmpty() && edges == documented, "jdeps should print the package graph of measure.md:\n  jdeps: $edges\n  page:  $documented")

    // The metrics test before: the values of the page, both cycles, and the characterization test passes
    for (row in expected) check(row in result.output, "The metrics test should print: $row")
    check(cycles(result.output) == setOf("Slice billing -> Slice order -> Slice billing", "Slice customer -> Slice order -> Slice customer"), "Before the moves, both cycles: ${cycles(result.output)}")
    check(Regex("Tests run: 3, Failures: 1, Errors: 0, Skipped: 0.*DesignMetricsTest").containsMatchIn(result.output), "Only the cycle rule should fail before the moves")
    check(Regex("Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*ShopTest").containsMatchIn(result.output), "ShopTest should pass before the moves: ${result.tail()}")
    check("`Cycle detected: Slice billing -> Slice order -> Slice billing`" in flat(measure), "measure.md should name the billing cycle")

    // The Kotlin metrics test prints the same
    val kotlinDir = project("before-kotlin", before(md) + mapOf("src/test/kotlin/com/acme/shop/DesignMetricsTest.kt" to code(measure, "// measure: kotlin", "kotlin"), "pom.xml" to shopPom(true)))
    val kotlinRun = exec(kotlinDir, mvn("test"))
    for (row in expected) check(row in kotlinRun.output, "The Kotlin metrics test should print: $row ${if (row == expected.first()) kotlinRun.tail() else ""}")
    check(cycles(kotlinRun.output).size == 2, "The Kotlin cycle rule should report both cycles")

    // After move 1: only the billing cycle
    val one = project("move-1", afterMoveOne(md) + mapOf(test + "DesignMetricsTest.java" to metricsJava, test + "ShopTest.java" to characterization, "pom.xml" to shopPom(false)))
    val oneRun = exec(one, mvn("test"))
    check(cycles(oneRun.output) == setOf("Slice billing -> Slice order -> Slice billing"), "After move 1, only the billing cycle: ${cycles(oneRun.output)}")
    check(Regex("Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*ShopTest").containsMatchIn(oneRun.output), "ShopTest should pass after move 1: ${oneRun.tail()}")
    check("The cycle rule\nnow reports only `Slice billing -> Slice order -> Slice billing`.".replace("\n", " ") in flat(md), "moves.md should say which cycle remains after move 1")

    // After all moves: no cycle, the metrics of the page, the characterization test passes
    val done = project("after", after(md) + mapOf(test + "DesignMetricsTest.java" to metricsJava, test + "ShopTest.java" to characterization, "pom.xml" to shopPom(false)))
    val doneRun = exec(done, mvn("test"))
    check(doneRun.exit == 0 && cycles(doneRun.output).isEmpty(), "After the moves, no cycle and all tests pass: ${doneRun.tail()}")
    val lakos = Regex("CCD \\d+, ACD [\\d.]+, RACD [\\d.]+, NCCD [\\d.]+").find(doneRun.output)?.value ?: "none"
    check(lakos == "CCD 7, ACD 1.75, RACD 0.44, NCCD 0.88", "After the moves, the Lakos metrics should be the ones of the pages: $lakos")
    check("`$lakos`" in measure && "`$lakos`" in md, "measure.md and moves.md should name $lakos")
    check("from 1.63 to 0.88" in read(refactorFile), "clean-design-refactor should name the NCCD before and after")
}

// ---------------------------------------------------------------- Spring Boot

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

fun orderService(customerParameter: String, orderType: String) = """
package com.acme.shop.order;

import com.acme.shop.customer.CustomerService;
${if (orderType == "OrderRecord") "import com.acme.shop.order.internal.OrderRecord;" else ""}
import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final CustomerService customers;

    OrderService($customerParameter) {
        this.customers = customers;
    }

    public $orderType place(long customerId) {
        customers.find(customerId);
        return new $orderType(customerId);
    }

    public int countOrdersOf(long customerId) {
        return 0;
    }
}
""".trimStart()

val orderRecord = """
package com.acme.shop.order.internal;

public record OrderRecord(long customerId) {
}
""".trimStart()

val exposedOrder = """
package com.acme.shop.order;

public record OrderRecord(long customerId) {
}
""".trimStart()

fun customerService(injection: String) = """
package com.acme.shop.customer;

import com.acme.shop.order.OrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

@Service
public class CustomerService {
${when (injection) {
    "field" -> "    @Autowired\n    private OrderService orders;\n"
    "lazy" -> "    private final OrderService orders;\n\n    CustomerService(@Lazy OrderService orders) {\n        this.orders = orders;\n    }\n"
    else -> "    private final OrderService orders;\n\n    CustomerService(OrderService orders) {\n        this.orders = orders;\n    }\n"
}}
    public boolean find(long id) {
        return orders.countOrdersOf(id) >= 3;
    }
}
""".trimStart()

val orderHistory = """
package com.acme.shop.customer;

public interface OrderHistory {
    int countOrdersOf(long customerId);
}
""".trimStart()

val customerServiceAfter = """
package com.acme.shop.customer;

import org.springframework.stereotype.Service;

@Service
public class CustomerService {
    private final OrderHistory history;

    CustomerService(OrderHistory history) {
        this.history = history;
    }

    public boolean find(long id) {
        return history.countOrdersOf(id) >= 3;
    }
}
""".trimStart()

val orderRepository = """
package com.acme.shop.order;

import com.acme.shop.customer.OrderHistory;
import org.springframework.stereotype.Repository;

@Repository
class OrderRepository implements OrderHistory {
    @Override
    public int countOrdersOf(long customerId) {
        return 0;
    }
}
""".trimStart()

val orderServiceAfter = """
package com.acme.shop.order;

import com.acme.shop.customer.CustomerService;
import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final CustomerService customers;

    OrderService(CustomerService customers) {
        this.customers = customers;
    }

    public OrderRecord place(long customerId) {
        customers.find(customerId);
        return new OrderRecord(customerId);
    }
}
""".trimStart()

fun invoiceService(orderImport: String) = """
package com.acme.shop.billing;

import $orderImport;
import org.springframework.stereotype.Service;

@Service
public class InvoiceService {
    public String invoice(OrderRecord order) {
        return "Invoice for " + order.customerId();
    }
}
""".trimStart()

val contextTest = """
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class ContextTest {
    @Test
    void contextLoads() {
    }
}
""".trimStart()

fun bootPom(line: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>${boots.getValue(line)}</version>
    <relativePath/>
  </parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties>
    <java.version>21</java.version>
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency><groupId>org.springframework.modulith</groupId><artifactId>spring-modulith-bom</artifactId><version>${moduliths.getValue(line)}</version><type>pom</type><scope>import</scope></dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.springframework.modulith</groupId><artifactId>spring-modulith-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
</project>
""".trimStart()

fun springBoot(line: String) {
    val md = read(movesFile)
    val modulesTest = code(md, "// moves: modules test")
    val modulithBefore = mapOf(
        main + "ShopApplication.java" to shopApplication,
        main + "order/OrderService.java" to orderService("CustomerService customers", "OrderRecord"),
        main + "order/internal/OrderRecord.java" to orderRecord,
        main + "customer/CustomerService.java" to customerService("lazy"),
        main + "billing/InvoiceService.java" to invoiceService("com.acme.shop.order.internal.OrderRecord"),
        test + "ModulesTest.java" to modulesTest,
        test + "ContextTest.java" to contextTest,
        "pom.xml" to bootPom(line),
    )

    // Spring Modulith before: the cycle and the internal type; the context starts thanks to @Lazy
    val before = project("modulith-before-$line", modulithBefore)
    val beforeRun = exec(before, mvn("test"))
    check(cycles(beforeRun.output) == setOf("Slice customer -> Slice order -> Slice customer"), "Boot $line: Spring Modulith should report the cycle: ${cycles(beforeRun.output)} ${beforeRun.tail()}")
    check("Module 'billing' depends on non-exposed type com.acme.shop.order.internal.OrderRecord within module 'order'!" in beforeRun.output, "Boot $line: Spring Modulith should report the internal type")
    check(Regex("Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.*ContextTest").containsMatchIn(beforeRun.output), "Boot $line: @Lazy on a constructor parameter should let the context start")
    check("- Module 'billing' depends on non-exposed type com.acme.shop.order.internal.OrderRecord within module 'order'!" in read(movesFile), "moves.md should show the message of the internal type")

    // Spring Modulith after the moves
    val after = project("modulith-after-$line", modulithBefore - (main + "order/internal/OrderRecord.java") + mapOf(
        main + "order/OrderService.java" to orderServiceAfter,
        main + "order/OrderRecord.java" to exposedOrder,
        main + "order/OrderRepository.java" to orderRepository,
        main + "customer/OrderHistory.java" to orderHistory,
        main + "customer/CustomerService.java" to customerServiceAfter,
        main + "billing/InvoiceService.java" to invoiceService("com.acme.shop.order.OrderRecord"),
    ))
    val afterRun = exec(after, mvn("test"))
    check(afterRun.exit == 0 && Regex("Tests run: 2, Failures: 0, Errors: 0, Skipped: 0\\s*$", RegexOption.MULTILINE).containsMatchIn(afterRun.output), "Boot $line: Spring Modulith should pass after the moves: ${afterRun.tail()}")

    // Bean cycles
    fun cycleProject(name: String, injection: String, allow: Boolean): Result {
        val files = mapOf(
            main + "ShopApplication.java" to shopApplication,
            main + "order/OrderService.java" to orderService("CustomerService customers", "OrderRecord"),
            main + "order/internal/OrderRecord.java" to orderRecord,
            main + "customer/CustomerService.java" to customerService(injection),
            test + "ContextTest.java" to contextTest,
            "src/main/resources/application.properties" to if (allow) "spring.main.allow-circular-references=true\n" else "",
            "pom.xml" to bootPom(line),
        )
        return exec(project("$name-$line", files), mvn("test"))
    }
    val constructor = cycleProject("constructor-cycle", "constructor", false)
    check(constructor.exit != 0 && "The dependencies of some of the beans in the application context form a cycle" in constructor.output, "Boot $line: a constructor cycle should fail the startup: ${constructor.tail()}")
    val allowed = cycleProject("constructor-cycle-allowed", "constructor", true)
    check(allowed.exit != 0 && "currently in creation" in allowed.output, "Boot $line: allow-circular-references should not help constructor injection: ${allowed.tail()}")
    val field = cycleProject("field-cycle-allowed", "field", true)
    check(field.exit == 0, "Boot $line: allow-circular-references should let field injection through: ${field.tail()}")
    val fieldDefault = cycleProject("field-cycle", "field", false)
    check(fieldDefault.exit != 0 && "The dependencies of some of the beans in the application context form a cycle" in fieldDefault.output, "Boot $line: a field cycle should fail without the property")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/clean-design")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(25).joinToString("\n").take(4000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "GIT_DIR", "GIT_WORK_TREE")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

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
    System.err.println("Run this with JDK 21.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-clean-design")
versions()
hotspots()
shop()
for (line in boots.keys) springBoot(line)
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
