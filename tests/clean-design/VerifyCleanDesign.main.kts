#!/usr/bin/env kotlin
/*
 * Checks the clean-design plugin. Run from the repository root with JDK 21:
 * kotlin tests/clean-design/VerifyCleanDesign.main.kts
 *
 * It reads the newest ArchUnit, Spring Modulith and Spring Boot releases from Maven Central and the Spring Boot version
 * that each Spring Modulith line builds on. It runs the hotspot command and the command for files that change together of
 * clean-design-assess on git repositories with a known history, jdeps and the metrics test in Java and Kotlin on a sample
 * shop with two package cycles, and compares the output with measure.md. It builds the shop before the moves of
 * clean-design-refactor, after the first move and after all moves, with the same characterization test on each, and checks
 * that the NCCD limit fails when it is too low. It builds the sample of knowledge.md before and after its moves with its
 * characterization test, the metrics test, the guard rule and the search for status numbers. It runs the PMD commands of
 * clean-design-assess with the PMD distribution on a generated module, at each limit of GodClass and on the sample of
 * knowledge.md, and the Maven and Gradle setups of clean-design-refactor with the known findings, a new god class and a
 * new copy. On Spring Boot 3.5 and 4.2 it runs the Spring Modulith test
 * before and after the moves, and starts contexts with bean cycles for each Spring trap. It checks every link. Everything
 * is cached in $TMPDIR/verify-clean-design, with its own local Maven repository, so ~/.m2 stays as it is; PMD and Gradle
 * in $TMPDIR/verify-clean-design-tools.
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
val knowledgeFile: Path = refactor.resolve("references/knowledge.md")
val pmdFile: Path = assess.resolve("references/pmd.md")
val guardFile: Path = refactor.resolve("references/pmd-guard.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-clean-design")
val repository: Path = cache.resolve("repository")
// PMD, and Gradle with its home, about 0.5 GB, in a folder that CI does not cache: the repository's 10 GB of caches are full
val tools: Path = cache.resolveSibling("verify-clean-design-tools")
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
val pmdVersion = "7.30.0"
// The GitHub release of PMD publishes signatures but no checksums: this is the SHA-256 that GitHub shows for the asset
val pmdSha256 = "14fbf34dbcb51e895e27c33898cd6d7e9d028b1cc22ae23a5e8b100f7538446e"
val pmdPluginVersion = "3.28.0"
val cpdPluginVersion = "4.0"
val gradleVersion = "9.9.4"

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

    val newestPmd = newest(versionsOf("net/sourceforge/pmd/pmd-java"), "")
    if (compare(newestPmd, pmdVersion) > 0) notes += "PMD $newestPmd is out; the skills name $pmdVersion"
    val newestPmdPlugin = newest(versionsOf("org/apache/maven/plugins/maven-pmd-plugin"), "")
    if (compare(newestPmdPlugin, pmdPluginVersion) > 0) notes += "maven-pmd-plugin $newestPmdPlugin is out; the skills name $pmdPluginVersion"
    val currentGradle = Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(send("https://services.gradle.org/versions/current").body())?.groupValues?.get(1)
    if (currentGradle != gradleVersion) notes += "Gradle $currentGradle is out; the check uses $gradleVersion"
    val cpdMetadata = send("https://plugins.gradle.org/m2/de/aaschmid/cpd/de.aaschmid.cpd.gradle.plugin/maven-metadata.xml").body()
    val newestCpd = Regex("<release>([^<]+)</release>").find(cpdMetadata)?.groupValues?.get(1)
    if (newestCpd != cpdPluginVersion) notes += "de.aaschmid.cpd $newestCpd is out; the skills name $cpdPluginVersion"
    val pmdText = read(pmdFile)
    check("pmd-dist-$pmdVersion-bin.zip" in pmdText && "pmd_releases%2F$pmdVersion" in pmdText && "pmd-bin-$pmdVersion/bin/pmd" in pmdText, "pmd.md should name PMD $pmdVersion")
    val guard = read(guardFile)
    check(guard.split("<version>$pmdVersion</version>").size == 3 && guard.split("toolVersion = \"$pmdVersion\"").size == 3, "pmd-guard.md should name PMD $pmdVersion in Maven and twice in Gradle")
    check("<version>$pmdPluginVersion</version>" in guard && "id(\"de.aaschmid.cpd\") version \"$cpdPluginVersion\"" in guard, "pmd-guard.md should name maven-pmd-plugin $pmdPluginVersion and de.aaschmid.cpd $cpdPluginVersion")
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

fun cochange() {
    val command = block(read(assessFile), "git log --since=1.year --format=@%h", "bash")
    val dir = work.resolve("cochange")
    Files.createDirectories(dir)
    git(dir, "init", "-q")
    fun commit(message: String, vararg files: String) {
        for (file in files) {
            val path = dir.resolve(file)
            Files.createDirectories(path.parent)
            Files.writeString(path, "// $message\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
        }
        git(dir, "add", "-A")
        git(dir, "-c", "user.name=check", "-c", "user.email=check@example.invalid", "commit", "-q", "-m", message)
    }
    val orderDir = "src/main/java/com/acme/order/"
    repeat(4) { commit("gold $it", orderDir + "OrderService.java", "src/main/java/com/acme/billing/Refunds.java", "src/test/java/com/acme/order/OrderServiceTest.java") }
    repeat(3) { commit("status $it", orderDir + "Order.java", "src/main/kotlin/com/acme/billing/Invoice.kt") }
    repeat(2) { commit("rare $it", orderDir + "Order.java", "src/main/java/com/acme/customer/Customer.java") }
    repeat(3) { commit("same package $it", orderDir + "Order.java", orderDir + "OrderService.java") }
    repeat(3) { commit("gone $it", orderDir + "Old.java", "src/main/java/com/acme/billing/Refunds.java") }
    Files.delete(dir.resolve(orderDir + "Old.java"))
    git(dir, "add", "-A")
    git(dir, "-c", "user.name=check", "-c", "user.email=check@example.invalid", "commit", "-q", "-m", "remove")
    val reformat = (1..21).map { "src/main/java/com/acme/p$it/F.java" } + (orderDir + "Order.java")
    repeat(3) { commit("reformat $it", *reformat.toTypedArray()) }
    val lines = javaLines(exec(dir, listOf("sh", "-c", command)).output)
    check(
        lines == listOf("4 src/main/java/com/acme/billing/Refunds.java src/main/java/com/acme/order/OrderService.java", "3 src/main/java/com/acme/order/Order.java src/main/kotlin/com/acme/billing/Invoice.kt"),
        "The command for files that change together should list the pairs in different packages, without tests, rare pairs, deleted files and large commits: $lines",
    )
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
    check(Regex("Tests run: 5, Failures: 1, Errors: 0, Skipped: 0.*DesignMetricsTest").containsMatchIn(result.output), "Only the cycle rule should fail before the moves: ${result.tail()}")
    check(Regex("Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*ShopTest").containsMatchIn(result.output), "ShopTest should pass before the moves: ${result.tail()}")
    check("`Cycle detected: Slice billing -> Slice order -> Slice billing`" in flat(measure), "measure.md should name the billing cycle")

    // The Kotlin metrics test prints the same
    val kotlinDir = project("before-kotlin", before(md) + mapOf("src/test/kotlin/com/acme/shop/DesignMetricsTest.kt" to code(measure, "// measure: kotlin", "kotlin"), "pom.xml" to shopPom(true)))
    val kotlinRun = exec(kotlinDir, mvn("test"))
    for (row in expected) check(row in kotlinRun.output, "The Kotlin metrics test should print: $row ${if (row == expected.first()) kotlinRun.tail() else ""}")
    check(cycles(kotlinRun.output).size == 2, "The Kotlin cycle rule should report both cycles")

    // After move 1: only the billing cycle, and the NCCD limit fails when it is set below the value
    check("MAX_NCCD = 1.63;" in metricsJava, "The metrics test should set MAX_NCCD to the value of the sample")
    val one = project("move-1", afterMoveOne(md) + mapOf(test + "DesignMetricsTest.java" to metricsJava.replace("MAX_NCCD = 1.63;", "MAX_NCCD = 0.88;"), test + "ShopTest.java" to characterization, "pom.xml" to shopPom(false)))
    val oneRun = exec(one, mvn("test"))
    check(cycles(oneRun.output) == setOf("Slice billing -> Slice order -> Slice billing"), "After move 1, only the billing cycle: ${cycles(oneRun.output)}")
    check(Regex("Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*ShopTest").containsMatchIn(oneRun.output), "ShopTest should pass after move 1: ${oneRun.tail()}")
    check(Regex("NCCD \\d\\.\\d\\d is above 0\\.88: a new dependency between packages").containsMatchIn(oneRun.output), "The NCCD limit should fail above its value: ${oneRun.tail()}")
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

val storeBefore = """
package com.acme.store;

import com.acme.store.billing.Refunds;
import com.acme.store.order.Order;
import com.acme.store.order.OrderService;
import java.math.BigDecimal;

public final class Store {
    private final OrderService orders = new OrderService();
    private final Refunds refunds = new Refunds();

    public BigDecimal price(int previousOrders, BigDecimal amount) {
        return orders.price(new Order(0, previousOrders, amount, 1));
    }

    public String cancel(long id, int previousOrders, BigDecimal paid, boolean shipped) {
        return refunds.refund(orders.cancel(new Order(id, previousOrders, paid, shipped ? 2 : 1)));
    }
}
""".trimStart()

val storeAfter = storeBefore
    .replace("import com.acme.store.order.OrderService;\n", "import com.acme.store.order.OrderService;\nimport com.acme.store.order.OrderStatus;\n")
    .replace("orders.price(new Order(0, previousOrders, amount, 1))", "new Order(0, previousOrders, amount, OrderStatus.PLACED).price()")
    .replace("shipped ? 2 : 1", "shipped ? OrderStatus.SHIPPED : OrderStatus.PLACED")

fun knowledge() {
    val md = read(knowledgeFile)
    val store = "src/main/java/com/acme/store/"
    val storeTest = "src/test/java/com/acme/store/"
    val metrics = code(read(measureFile), "// measure: java").replace("package com.acme.shop;", "package com.acme.store;").replace("BASE = \"com.acme.shop\"", "BASE = \"com.acme.store\"")
    val tests = mapOf(
        storeTest + "StoreTest.java" to code(md, "// knowledge: characterization test"),
        storeTest + "DesignMetricsTest.java" to metrics,
        storeTest + "FeaturesTest.java" to code(md, "// knowledge: guard"),
        "pom.xml" to shopPom(false),
    )
    fun parts(output: String) = javaLines(output).filter { Regex("^(class|package) \\S+: \\d+ parts: ").containsMatchIn(it) }

    // Before: the characterization test passes, the guard fails with each leak, the metrics test prints the parts
    val before = project("knowledge-before", tests + mapOf(
        store + "order/Order.java" to code(md, "// knowledge: before order"),
        store + "order/OrderService.java" to code(md, "// knowledge: before order service"),
        store + "billing/Refunds.java" to code(md, "// knowledge: before refunds"),
        store + "util/StoreUtils.java" to code(md, "// knowledge: before store utils"),
        store + "Store.java" to storeBefore,
    ))
    val beforeRun = exec(before, mvn("test"))
    check(Regex("Tests run: 3, Failures: 0, Errors: 0, Skipped: 0.*StoreTest").containsMatchIn(beforeRun.output), "StoreTest should pass before the moves: ${beforeRun.tail()}")
    check(Regex("Tests run: 1, Failures: 1, Errors: 0, Skipped: 0.*FeaturesTest").containsMatchIn(beforeRun.output) && "was violated (6 times)" in beforeRun.output, "The guard should fail 6 times before the moves: ${beforeRun.tail()}")
    for (line in javaLines(block(md, "Method <com.acme.store.billing.Refunds", "text"))) check(line in beforeRun.output, "The guard should report: $line")
    val partsBefore = javaLines(block(md, "class com.acme.store.order.OrderService", "text"))
    check(parts(beforeRun.output) == partsBefore, "Before the moves, the parts of knowledge.md: ${parts(beforeRun.output)}")
    val nccdBefore = Regex("NCCD ([\\d.]+)").find(beforeRun.output)?.groupValues?.get(1)
    val grep = Regex("`(grep -rnE 'status[^`]+ src/main)`").find(read(assessFile))?.groupValues?.get(1)
    check(grep != null, "clean-design-assess should have the search for status numbers")
    if (grep != null) {
        val found = javaLines(exec(before, listOf("sh", "-c", grep)).output).map { it.substringBefore(':') }
        check(found.sorted() == listOf("src/main/java/com/acme/store/billing/Refunds.java", "src/main/java/com/acme/store/order/OrderService.java"), "The search for status numbers should find Refunds and OrderService: $found")
    }

    // After: all tests pass, only the facade has parts, NCCD goes down
    val after = project("knowledge-after", tests + mapOf(
        store + "order/OrderStatus.java" to code(md, "// knowledge: order status"),
        store + "order/Order.java" to code(md, "// knowledge: order"),
        store + "order/api/CancelledOrder.java" to code(md, "// knowledge: cancelled order"),
        store + "order/OrderService.java" to code(md, "// knowledge: order service"),
        store + "billing/Refunds.java" to code(md, "// knowledge: refunds"),
        store + "Store.java" to storeAfter,
    ))
    val afterRun = exec(after, mvn("test"))
    check(afterRun.exit == 0 && Regex("Tests run: 9, Failures: 0, Errors: 0, Skipped: 0\\s*$", RegexOption.MULTILINE).containsMatchIn(afterRun.output), "After the moves, StoreTest, the metrics test and the guard should pass: ${afterRun.tail()}")
    check(parts(afterRun.output) == listOf("class com.acme.store.Store: 2 parts: [cancel] [price]") && "prints only `class com.acme.store.Store: 2 parts: [cancel] [price]`" in flat(md), "After the moves, only the facade has parts: ${parts(afterRun.output)}")
    val nccdAfter = Regex("NCCD ([\\d.]+)").find(afterRun.output)?.groupValues?.get(1)
    check("`NCCD` falls from $nccdBefore to $nccdAfter" in flat(md), "knowledge.md should say that NCCD falls from $nccdBefore to $nccdAfter")
}

// ---------------------------------------------------------------- PMD

val legacy = "src/main/java/com/acme/legacy/"

val legacyCustomer = """
package com.acme.legacy;

public class Customer {
    private String email;
    private int orders;
    private boolean blocked;

    public String getEmail() {
        return email;
    }

    public int getOrders() {
        return orders;
    }

    public boolean isBlocked() {
        return blocked;
    }
}
""".trimStart()

fun legacyClass(name: String, methods: List<String>): String = "package com.acme.legacy;\n\npublic class $name {\n" + methods.joinToString("\n") + "}\n"

/** 16 methods that each read the getters of Customer in an if and a ? : */
val orderManager = legacyClass("OrderManager", (1..16).map { i ->
    """
    |    public String step$i(Customer customer, int limit) {
    |        if (customer.isBlocked() || customer.getOrders() > limit + $i) {
    |            return customer.getEmail();
    |        }
    |        return customer.getOrders() > $i ? "gold" : "plain";
    |    }
    |""".trimMargin()
})

/** A new god class, with other names, so that CPD does not take it for a copy of OrderManager. */
val stockManager = legacyClass("StockManager", (1..16).map { i ->
    """
    |    public int check$i(Customer item, int max) {
    |        if (item.isBlocked() && item.getOrders() < max - $i) {
    |            return item.getEmail().length();
    |        }
    |        return item.getOrders() < $i ? 1 : 2;
    |    }
    |""".trimMargin()
})

val checkout = """
package com.acme.legacy;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class Checkout {
    public BigDecimal total(BigDecimal amount, int previousOrders, boolean express) {
        BigDecimal total = amount;
        if (previousOrders >= 3) {
            total = total.multiply(new BigDecimal("0.90"));
        }
        if (express) {
            total = total.add(new BigDecimal("9.90"));
        }
        if (total.compareTo(new BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("Total above 1000: " + total);
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }
}
""".trimStart()

val kotlinCheckout = """
package com.acme.kt

import java.math.BigDecimal
import java.math.RoundingMode

class Checkout {
    fun total(amount: BigDecimal, previousOrders: Int, express: Boolean): BigDecimal {
        var total = amount
        if (previousOrders >= 3) {
            total = total.multiply(BigDecimal("0.90"))
        }
        if (express) {
            total = total.add(BigDecimal("9.90"))
        }
        require(total <= BigDecimal("1000")) { "Total above 1000: ${'$'}total" }
        return total.setScale(2, RoundingMode.HALF_UP)
    }
}
""".trimStart()

/** The module of pmd.md: a god class, a copy, and a copy with renamed variables. */
val legacySample = mapOf(
    legacy + "Customer.java" to legacyCustomer,
    legacy + "OrderManager.java" to orderManager,
    legacy + "Checkout.java" to checkout,
    legacy + "Invoicing.java" to checkout.replace("class Checkout", "class Invoicing").replace("public BigDecimal total(", "public BigDecimal invoiceTotal("),
    legacy + "Quote.java" to checkout.replace("class Checkout", "class Quote").replace("total", "sum").replace("amount", "price"),
)

val pricing = legacy + "Pricing.java" to checkout.replace("class Checkout", "class Pricing")

/** Classes at each limit of GodClass: one value just inside or outside, the other two well over. */
fun bounds(): Map<String, String> {
    fun type(name: String, body: String) = "src/main/java/com/acme/bounds/$name.java" to "package com.acme.bounds;\n\npublic class $name {\n$body}\n"
    fun reads(i: Int) = "    public int m$i(Customer c) {\n        return c.getOrders() + $i;\n    }\n"
    fun plain(i: Int) = "    public int m$i(int x) {\n        return x + $i;\n    }\n"
    val branches = (1..11).joinToString("") { k -> "        if (x == $k) {\n            return $k;\n        }\n" }
    fun shared(fields: List<String>) = "    private int a;\n    private int b;\n    private int c;\n    private int d;\n\n" +
        fields.withIndex().joinToString("\n") { (i, field) ->
            "    public int m${i + 1}(Customer customer, int x) {\n        $field = customer.getOrders() + customer.getEmail().length();\n$branches        return x;\n    }\n"
        }
    return mapOf(
        "src/main/java/com/acme/bounds/Customer.java" to legacyCustomer.replace("package com.acme.legacy;", "package com.acme.bounds;"),
        type("Wmc47", (1..47).joinToString("") { reads(it) }),
        type("Wmc46", (1..46).joinToString("") { reads(it) }),
        type("Atfd6", (1..47).joinToString("") { if (it <= 6) reads(it) else plain(it) }),
        type("Atfd5", (1..47).joinToString("") { if (it <= 5) reads(it) else plain(it) }),
        type("Tcc1of6", shared(listOf("a", "a", "b", "c"))),
        type("Tcc2of6", shared(listOf("a", "a", "b", "b"))),
    )
}

data class Copy(val lines: Int, val tokens: Int, val files: List<String>)

/** The copies CPD prints, each with the names of its files. */
fun copies(output: String): List<Copy> =
    output.split("Found a ").drop(1).mapNotNull { part ->
        val head = Regex("^(\\d+) line \\((\\d+) tokens\\) duplication").find(part) ?: return@mapNotNull null
        Copy(head.groupValues[1].toInt(), head.groupValues[2].toInt(), Regex("Starting at line \\d+ of \\S+/(\\w+\\.\\w+)").findAll(part).map { it.groupValues[1] }.toList())
    }

fun pmdCli() {
    val md = read(pmdFile)
    val text = flat(md)
    val skill = flat(read(assessFile))
    val commands = javaLines(block(read(assessFile), "pmd check", "bash")).map { it.split(" ") }
    if (commands.size != 3 || commands.any { it[0] != "pmd" }) {
        check(false, "Step 6 should have three pmd commands: $commands")
        return
    }
    val dir = project("pmd-sample", legacySample + mapOf("src/main/kotlin/com/acme/kt/Checkout.kt" to kotlinCheckout, "src/main/kotlin/com/acme/kt/Invoicing.kt" to kotlinCheckout.replace("class Checkout", "class Invoicing").replace("fun total(", "fun invoiceTotal(")))
    fun run(command: List<String>, where: Path = dir) = exec(where, pmd(command.drop(1)))
    val (godClasses, copied, renamed) = commands.map { run(it) }

    // GodClass finds OrderManager only
    val expected = javaLines(block(md, "src/main/java/com/acme/legacy/OrderManager.java", "text")).single()
    check(godClasses.exit == 4 && javaLines(godClasses.output).filter { "\tGodClass:\t" in it } == listOf(expected), "GodClass should report only `$expected` and exit with 4: ${godClasses.tail()}")

    // CPD finds Checkout and Invoicing, and Quote with --ignore-identifiers
    val copy = copies(copied.output)
    check(copied.exit == 4 && copy.map { it.files.sorted() } == listOf(listOf("Checkout.java", "Invoicing.java")), "CPD should find the copy in Checkout and Invoicing and exit with 4: ${copied.tail()}")
    copy.firstOrNull()?.let { check("CPD with 50 tokens prints `Found a ${it.lines} line (${it.tokens} tokens) duplication in the following files:`, then `Starting at line 7 of`" in text && "Starting at line 7 of" in copied.output, "pmd.md should quote CPD: ${copied.tail()}") }
    val rename = copies(renamed.output)
    check(renamed.exit == 4 && rename.map { it.files.sorted() } == listOf(listOf("Checkout.java", "Invoicing.java", "Quote.java")), "CPD --ignore-identifiers should also find Quote: ${renamed.tail()}")
    rename.firstOrNull()?.let { check("With `--ignore-identifiers` it prints `Found a ${it.lines} line (${it.tokens} tokens) duplication` and lists `Quote` as well" in text, "pmd.md should quote CPD with --ignore-identifiers: ${it.lines} lines, ${it.tokens} tokens") }
    val hundred = run(commands[1].map { if (it == "50") "100" else it })
    check(hundred.exit == 0 && copies(hundred.output).isEmpty() && "With 100 tokens, the default of maven-pmd-plugin, it finds nothing" in text, "CPD with 100 tokens should find nothing and exit with 0: ${hundred.tail()}")
    check("Both commands exit with 4 when they find something and with 0 when not" in text, "pmd.md should name the exit codes")

    // Kotlin
    val kotlinCommand = Regex("`(pmd cpd [^`]*--language kotlin[^`]*)`").find(md)?.groupValues?.get(1)?.split(" ")
    if (kotlinCommand == null) {
        check(false, "pmd.md should have the CPD command for Kotlin")
    } else {
        val kotlin = run(kotlinCommand)
        val found = copies(kotlin.output)
        check(kotlin.exit == 4 && found.map { it.files.sorted() } == listOf(listOf("Checkout.kt", "Invoicing.kt")), "CPD should find the Kotlin copy: ${kotlin.tail()}")
        found.firstOrNull()?.let { check("prints `Found a ${it.lines} line (${it.tokens} tokens) duplication`" in text, "pmd.md should quote CPD on Kotlin: ${it.lines} lines, ${it.tokens} tokens") }
        val noLanguage = run(kotlinCommand.joinToString(" ").replace(" --language kotlin", "").split(" "))
        check(noLanguage.exit == 0 && "No files to analyze" in noLanguage.output, "CPD without --language kotlin should find no files: ${noLanguage.tail()}")
        check("`--language kotlin -d src/main/kotlin`" in skill, "Step 6 should name the CPD options for Kotlin")
    }

    // Each limit of GodClass
    val limits = run(commands[0], project("pmd-bounds", bounds()))
    val flagged = Regex("(\\w+)\\.java:\\d+:\\tGodClass:\\tPossible God Class \\(([^)]*)\\)").findAll(limits.output).associate { it.groupValues[1] to it.groupValues[2] }
    check(flagged == mapOf("Atfd6" to "WMC=47, ATFD=6, TCC=0.000%", "Tcc1of6" to "WMC=48, ATFD=8, TCC=16.667%", "Wmc47" to "WMC=47, ATFD=47, TCC=0.000%"), "GodClass should report the classes over each limit only: $flagged")
    for (phrase in listOf("(WMC) of 47 or more", "more than 5 times (ATFD)", "(TCC below one third)")) check(phrase in skill, "Step 6 should say $phrase")
    check("A class with `WMC=48, ATFD=8` whose 4 methods share fields in 2 of their 6 pairs, a TCC of one third, is no god class; with 1 pair (`TCC=16.667%`) it is." in text, "pmd.md should name the TCC limit")

    // The rule of knowledge.md, decided in two features, is no copy
    val knowledge = work.resolve("knowledge-before")
    val decided = listOf("order/OrderService.java", "billing/Refunds.java").all { "order.previousOrders() >= 3" in read(knowledge.resolve("src/main/java/com/acme/store/$it")) }
    val plain = run(commands[1], knowledge)
    val ignored = run(commands[2], knowledge)
    check(decided && plain.exit == 0 && ignored.exit == 0 && copies(plain.output + ignored.output).isEmpty(), "CPD should find nothing in the sample of knowledge.md: ${plain.tail()}\n${ignored.tail()}")
}

fun pmdMaven() {
    val md = read(guardFile)
    val text = flat(md)
    val plugin = code(md, "<!-- pmd-guard: maven -->", "xml")
    fun pom(plugin: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>legacy</artifactId>
  <version>1.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <build>
    <plugins>
$plugin    </plugins>
  </build>
</project>
""".trimStart()
    val files = legacySample + mapOf(
        "pom.xml" to pom(plugin),
        "pmd-ruleset.xml" to block(md, "<!-- pmd-ruleset.xml -->", "xml"),
        "pmd-known.properties" to block(md, "# pmd-known.properties", "properties"),
        "cpd-known.properties" to block(md, "# cpd-known.properties", "properties"),
    )

    // The known findings pass, on the PMD of the dependencies
    val known = exec(project("pmd-maven", files), mvn("verify"))
    check(known.exit == 0 && "PMD version: $pmdVersion" in known.output, "Maven should pass with the known findings, on PMD $pmdVersion: ${known.tail()}")

    // A new god class fails
    val god = exec(project("pmd-maven-god-class", files + (legacy + "StockManager.java" to stockManager)), mvn("verify"))
    val failures = Regex("PMD Failure: [^\\n]*").findAll(god.output).map { it.value.trim() }.toList()
    check(god.exit != 0 && failures.size == 1 && "StockManager" in failures[0], "Maven should fail on the new god class only: ${god.tail()}")
    failures.firstOrNull()?.let { check("A new god class fails with `$it`" in text, "pmd-guard.md should quote: $it") }

    // A third copy of a known one fails
    val third = exec(project("pmd-maven-copy", files + pricing), mvn("verify"))
    val found = Regex("CPD [\\d.]+ has found \\d+ duplications?").find(third.output)?.value
    check(third.exit != 0 && found != null && "A third copy of `Checkout` fails with `$found`" in text, "Maven should fail on a third copy, as pmd-guard.md says: ${third.tail()}")

    // A category as the ruleset runs all its rules
    val category = exec(project("pmd-maven-category", files + ("pom.xml" to pom(plugin.replace("<ruleset>\${project.basedir}/pmd-ruleset.xml</ruleset>", "<ruleset>category/java/design.xml/GodClass</ruleset>")))), mvn("verify"))
    val ruleset = Files.list(work.resolve("pmd-maven-category/target/pmd/rulesets")).use { it.toList() }.singleOrNull()
    val rules = ruleset?.let { Regex("<rule ").findAll(read(it)).count() }
    check(category.exit != 0 && "Rule:TooManyMethods" in category.output && "then runs all $rules rules of the design category, such as `TooManyMethods`" in text, "The design category should run $rules rules, as pmd-guard.md says: ${category.tail()}")

    // The defaults of maven-pmd-plugin
    val pluginDir = repository.resolve("org/apache/maven/plugins/maven-pmd-plugin/$pmdPluginVersion")
    val defaultPmd = Regex("<pmdVersion>([^<]+)</pmdVersion>").find(read(pluginDir.resolve("maven-pmd-plugin-$pmdPluginVersion.pom")))?.groupValues?.get(1)
    check("maven-pmd-plugin $pmdPluginVersion comes with PMD $defaultPmd" in text, "pmd-guard.md should say that maven-pmd-plugin $pmdPluginVersion comes with PMD $defaultPmd")
    val descriptor = ZipFile(pluginDir.resolve("maven-pmd-plugin-$pmdPluginVersion.jar").toFile()).use { zip -> zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes().decodeToString() }
    val defaultTokens = Regex("<minimumTokens implementation=\"int\" default-value=\"(\\d+)\"").find(descriptor)?.groupValues?.get(1)
    check("`minimumTokens` is $defaultTokens by default" in text, "pmd-guard.md should say that minimumTokens is $defaultTokens by default")
}

fun pmdGradle() {
    val md = read(guardFile)
    val text = flat(md)
    val build = code(md, "// pmd-guard: gradle", "kotlin") + "\nrepositories {\n    mavenCentral()\n}\n\ntasks.withType<JavaCompile> {\n    options.release = 21\n}\n"
    val files = legacySample + mapOf("settings.gradle.kts" to "rootProject.name = \"legacy\"\n", "build.gradle.kts" to build)
    val godClass = "OrderManager.java:3:\tGodClass:\tPossible God Class (WMC=64, ATFD=64, TCC=0.000%)"

    // The known findings pass, and only GodClass runs
    val known = exec(project("pmd-gradle", files), gradle("check"))
    check(known.exit == 0 && godClass in known.output && "TooManyMethods" !in known.output, "Gradle should pass with the known findings: ${known.tail()}")

    // A new god class and a third copy of a known one both fail
    val both = exec(project("pmd-gradle-new", files + (legacy + "StockManager.java" to stockManager) + pricing), gradle("--continue", "check"))
    val violations = Regex("\\d+ PMD rule violations were found").find(both.output)?.value
    check(both.exit != 0 && violations == "2 PMD rule violations were found" && "CPD found duplicate code" in both.output, "Gradle should fail on a new god class and on a new copy: ${both.tail()}")
    check("A new god class fails with `$violations`, a new copy with `CPD found duplicate code`" in text, "pmd-guard.md should quote the Gradle failures: $violations")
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

fun pmd(arguments: List<String>): List<String> = listOf("sh", pmdHome().resolve("bin/pmd").toString()) + arguments

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleHome().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["GRADLE_USER_HOME"] = tools.resolve("gradle-home").toString()
    // A script run by kotlin exports KOTLIN_RUNNER, which changes the Kotlin tools of the children
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS", "GIT_DIR", "GIT_WORK_TREE", "KOTLIN_RUNNER")) builder.environment().remove(name)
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

/** Downloads [url] to [target] once. */
fun fetch(url: String, target: Path): Path {
    if (Files.exists(target)) return target
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(part)
    }
}

/** Downloads and unpacks the PMD distribution, after checking its SHA-256. */
fun pmdHome(): Path {
    val home = tools.resolve("pmd-bin-$pmdVersion")
    if (Files.exists(home.resolve("bin/pmd"))) return home
    val file = fetch("https://github.com/pmd/pmd/releases/download/pmd_releases%2F$pmdVersion/pmd-dist-$pmdVersion-bin.zip", tools.resolve("pmd-dist-$pmdVersion-bin.zip"))
    if (!sha("SHA-256", file).equals(pmdSha256, ignoreCase = true)) {
        Files.delete(file)
        throw IOException("Wrong SHA-256 for $file")
    }
    unzip(file, tools, "pmd-bin-$pmdVersion")
    Files.delete(file)
    return home
}

/** Downloads and unpacks Gradle, after checking its SHA-256. */
fun gradleHome(): Path {
    val home = tools.resolve("gradle-$gradleVersion")
    if (Files.exists(home.resolve("bin/gradle"))) return home
    val url = "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip"
    val file = fetch(url, tools.resolve("gradle-$gradleVersion-bin.zip"))
    if (!sha("SHA-256", file).equals(send("$url.sha256").body().trim(), ignoreCase = true)) {
        Files.delete(file)
        throw IOException("Wrong SHA-256 for $file")
    }
    unzip(file, tools, "gradle-$gradleVersion")
    Files.delete(file)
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

if (Runtime.version().feature() != 21) {
    System.err.println("Run this with JDK 21.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-clean-design")
versions()
hotspots()
cochange()
shop()
knowledge()
pmdCli()
pmdMaven()
pmdGradle()
for (line in boots.keys) springBoot(line)
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
