#!/usr/bin/env kotlin
/*
 * Checks the spring-jdbc plugin. Run from the repository root with JDK 21 or newer and a Docker environment (Docker, or
 * Podman with DOCKER_HOST set): kotlin tests/spring-jdbc/VerifySpringJdbc.main.kts
 *
 * It reads the Spring Boot and Spring Data BOMs from Maven Central and compares them with the skills. It reads the Spring
 * JDBC, Spring Data JDBC and Spring Boot JARs: the version in which each feature came and the packages of Spring Boot 3.5,
 * 4.0 and 4.2. Then it builds Maven projects against PostgreSQL in a container: the examples in patterns.md and
 * to-jdbc-client.md in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall on Spring Boot 3.5 and 4.2, and
 * Flyway and Liquibase with and without their starters. It also checks every link. Everything is cached in
 * $TMPDIR/verify-spring-jdbc, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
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
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/spring-jdbc/skills/spring-jdbc-code")
val upgrade: Path = Path.of("plugins/spring-jdbc/skills/spring-jdbc-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val clientFile: Path = upgrade.resolve("references/to-jdbc-client.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-jdbc")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot40 = "4.0.6"
val boot42 = "4.2.1"
val framework35 = "6.2.19"
val framework42 = "7.1.1"
val data35 = "3.5.13"
val data42 = "4.2.1"
val testcontainers = "2.0.5"
val postgres = "postgres:17-alpine"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }
    for (line in listOf(boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skills name $line"
    }
    val newestBoot = boots.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestBoot.substringBeforeLast('.'), boot42.substringBeforeLast('.')) > 0) notes += "Spring Boot $newestBoot is out; the skills go up to $boot42"

    check(framework(boot35) == framework35 && dataJdbc(boot35) == data35, "Spring Boot $boot35 should manage Spring Framework $framework35 and Spring Data JDBC $data35")
    check(framework(boot42) == framework42 && dataJdbc(boot42) == data42, "Spring Boot $boot42 should manage Spring Framework $framework42 and Spring Data JDBC $data42")
    check(
        "Boot 3.5 is Spring Boot $boot35 with Spring Framework $framework35 and Spring Data JDBC $data35, Boot 4.2 is Spring Boot $boot42 with Spring Framework $framework42 and Spring Data JDBC $data42." in flat(read(pitfallsFile)),
        "pitfalls.md should name the tested versions",
    )

    // The table of versions in SKILL.md.
    val minor = { v: String -> v.substringBeforeLast('.') }
    val rows = skillFile.readLines().filter { Regex("\\| \\d\\.\\d \\| \\d\\.\\d \\| \\d\\.\\d \\|").matches(it) }
    check(rows.size == 4, "SKILL.md should have 4 rows of versions, has ${rows.size}")
    for (row in rows) {
        val (boot, spring, data) = row.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        check(minor(framework("$boot.0")) == spring, "Spring Boot $boot should bring Spring Framework $spring, brings ${framework("$boot.0")}")
        check(minor(dataJdbc("$boot.0")) == data, "Spring Boot $boot should bring Spring Data JDBC $data, brings ${dataJdbc("$boot.0")}")
    }
    val toFour = flat(read(toFourFile))
    check(
        "Spring Boot 4.0 brings Spring Framework ${minor(framework("4.0.0"))} and Spring Data JDBC ${minor(dataJdbc("4.0.0"))}, 4.1 brings Spring Data JDBC ${minor(dataJdbc("4.1.0"))}, and 4.2 brings Spring Framework ${minor(framework("4.2.0"))} and Spring Data JDBC ${minor(dataJdbc("4.2.0"))}." in toFour,
        "to-4.0.md should name the versions that Spring Boot 4.0, 4.1 and 4.2 bring",
    )

    // The features table: the Spring Boot version brings the version that has the feature, and the one before does not.
    val jdbcClient = "org.springframework.jdbc.core.simple.JdbcClient"
    feature("`JdbcClient`", "3.2", "Spring Framework 6.1") { hasClass(springJdbc("6.0.23"), jdbcClient).not() && hasClass(springJdbc("6.1.0"), jdbcClient) }
    feature("`withFetchSize`, `withMaxRows`, `withQueryTimeout` on `JdbcClient`", "4.0", "Spring Framework 7.0") {
        val spec = "$jdbcClient\$StatementSpec"
        listOf("withFetchSize", "withMaxRows", "withQueryTimeout").all { it !in javap(listOf(springJdbc(framework35)), spec) && it in javap(listOf(springJdbc("7.0.0")), spec) }
    }
    feature("`JdbcClient.sql(...).batch()`", "4.2", "Spring Framework 7.1") {
        val spec = "$jdbcClient\$StatementSpec"
        "batch()" !in javap(listOf(springJdbc(framework(boot40))), spec) && "batch()" in javap(listOf(springJdbc("7.1.0")), spec)
    }
    feature("`@Sequence` on an id", "3.5", "Spring Data JDBC 3.5") {
        val sequence = "org.springframework.data.relational.core.mapping.Sequence"
        !hasClass(dataJar("spring-data-relational", dataJdbc("3.4.0")), sequence) && hasClass(dataJar("spring-data-relational", "3.5.0"), sequence)
    }
    feature("`Stream` results of `JdbcAggregateTemplate`", "3.5", "Spring Data JDBC 3.5") {
        val operations = "org.springframework.data.jdbc.core.JdbcAggregateOperations"
        "java.util.stream.Stream" !in javap(listOf(dataJar("spring-data-jdbc", dataJdbc("3.4.0"))), operations) && "java.util.stream.Stream" in javap(listOf(dataJar("spring-data-jdbc", "3.5.0")), operations)
    }
    feature("Composite ids: `@Id` on a record of the columns", "4.0", "Spring Data JDBC 4.0") { true }
    feature("`JdbcAggregateTemplate.upsert`", "4.1", "Spring Data JDBC 4.1") {
        val operations = "org.springframework.data.jdbc.core.JdbcAggregateOperations"
        " upsert(" !in javap(listOf(dataJar("spring-data-jdbc", dataJdbc(boot40))), operations) && " upsert(" in javap(listOf(dataJar("spring-data-jdbc", "4.1.0")), operations)
    }

    // JdbcClient is auto-configured from Spring Boot 3.2.
    val autoConfiguration = "org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration"
    check(!hasClass(bootJar("spring-boot-autoconfigure", "3.1.12"), autoConfiguration) && hasClass(bootJar("spring-boot-autoconfigure", "3.2.0"), autoConfiguration), "JdbcClient should be auto-configured from Spring Boot 3.2")
    check("`JdbcClient` comes with Spring Framework 6.1, in Spring Boot 3.2, which auto-configures one bean." in flat(read(clientFile)), "to-jdbc-client.md should name the versions of JdbcClient")
}

/** A row of the features table: its Spring Boot and library versions, the Spring Boot version manages that library, and [has] holds. */
fun feature(text: String, boot: String, library: String, has: () -> Boolean) {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") }
    if (row == null) {
        check(false, "SKILL.md has no feature row $text")
        return
    }
    val cells = row.split("|").map { it.trim() }
    check(cells[2] == boot && cells[3] == library, "SKILL.md, $text: should be Spring Boot $boot and $library, is ${cells[2]} and ${cells[3]}")
    val version = library.substringAfterLast(' ')
    val managed = if (library.startsWith("Spring Framework")) framework("$boot.0") else dataJdbc("$boot.0")
    check(managed.startsWith("$version."), "Spring Boot $boot.0 should bring $library, brings $managed")
    check(has(), "$text should come with $library")
}

fun framework(boot: String): String =
    Regex("<spring-framework.version>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun dataJdbc(boot: String): String {
    val train = Regex("<spring-data-bom.version>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: return "none"
    val bom = read(download("org/springframework/data/spring-data-bom/$train/spring-data-bom-$train.pom"))
    return Regex("<artifactId>spring-data-jdbc</artifactId>\\s*<version>([^<]+)<").find(bom)?.groupValues?.get(1) ?: "none"
}

fun bootPom(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

// ---------------------------------------------------------------- JARs

fun jars() {
    val rows = packageRows()
    check(rows.size == 11, "to-4.0.md should have 11 rows of new packages, has ${rows.size}")
    for ((before, after, module) in rows) {
        check(hasClass(bootJar("spring-boot-autoconfigure", boot35), before), "$before should exist in Spring Boot $boot35")
        for (boot in listOf(boot40, boot42)) check(hasClass(bootJar(module, boot), after), "$after should exist in $module $boot")
        check(!hasClass(bootJar("spring-boot-autoconfigure", boot42), before) && !hasClass(bootJar(module, boot42), before), "$before should be gone in Spring Boot $boot42")
    }
    for (name in listOf("org.springframework.boot.jdbc.DataSourceBuilder", "org.springframework.boot.jdbc.DatabaseDriver")) {
        check(hasClass(bootJar("spring-boot", boot35), name) && hasClass(bootJar("spring-boot-jdbc", boot42), name), "$name should keep its package, in spring-boot-jdbc")
    }
    for ((starter, module, library) in listOf(
        Triple("spring-boot-starter-flyway", "spring-boot-flyway", "flyway-core"),
        Triple("spring-boot-starter-liquibase", "spring-boot-liquibase", "liquibase-core"),
    )) {
        check("<artifactId>$module</artifactId>" in read(download("org/springframework/boot/$starter/$boot42/$starter-$boot42.pom")), "$starter should bring $module")
        check("<artifactId>$library</artifactId>" in read(download("org/springframework/boot/$module/$boot42/$module-$boot42.pom")), "$module should bring $library")
    }
    val wrapper = "org.springframework.data.relational.core.conversion.DbActionExecutionException"
    for (version in listOf(data35, data42)) check(hasClass(dataJar("spring-data-relational", version), wrapper), "DbActionExecutionException should exist in Spring Data Relational $version")
    check("Deprecated" !in javap(listOf(dataJar("spring-data-relational", data42)), "-v", wrapper), "DbActionExecutionException should not be deprecated in $data42")
}

/** The rows of the new packages table: Spring Boot 3.5 class, Spring Boot 4 class, module. */
fun packageRows(): List<Triple<String, String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") }.map { row ->
        val (before, after, module) = spans(row)
        Triple(before, after, module)
    }

fun springJdbc(version: String): Path = download("org/springframework/spring-jdbc/$version/spring-jdbc-$version.jar")

fun dataJar(artifact: String, version: String): Path = download("org/springframework/data/$artifact/$version/$artifact-$version.jar")

fun bootJar(artifact: String, version: String): Path = download("org/springframework/boot/$artifact/$version/$artifact-$version.jar")

fun hasClass(jar: Path, name: String): Boolean = name.replace('.', '/') + ".class" in entries(jar)

// ---------------------------------------------------------------- Maven projects

fun pom(name: String, boot: String, dependencies: String, kotlin: Boolean): String {
    val kotlinBuild = $$"""
        <build>
          <testSourceDirectory>src/test/kotlin</testSourceDirectory>
          <plugins>
            <plugin>
              <groupId>org.jetbrains.kotlin</groupId>
              <artifactId>kotlin-maven-plugin</artifactId>
              <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
              <dependencies>
                <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency>
              </dependencies>
            </plugin>
          </plugins>
        </build>
    """.trimIndent()
    val kotlinDependencies = """
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId></dependency>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-reflect</artifactId></dependency>
    """.trimIndent()
    val properties = (if (boot.startsWith("3.")) "<testcontainers.version>$testcontainers</testcontainers.version>" else "") +
        (if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>BOOT</version><relativePath/></parent>
          <groupId>demo</groupId><artifactId>NAME</artifactId><version>1.0</version>
          <properties><java.version>21</java.version>PROPERTIES</properties>
          <dependencies>
            DEPENDENCIES
          </dependencies>
          BUILD
        </project>
    """.trimIndent().plus("\n")
        .replace("BOOT", boot).replace("NAME", name).replace("PROPERTIES", properties)
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

/** Spring Data JDBC on PostgreSQL, tested with Testcontainers. */
fun jdbcDependencies(boot: String, starter: String = "spring-boot-starter-data-jdbc"): String =
    boot(starter) + dependency("org.postgresql", "postgresql", "runtime") +
        boot(if (boot.startsWith("4.")) "$starter-test" else "spring-boot-starter-test", "test") +
        boot("spring-boot-testcontainers", "test") + dependency("org.testcontainers", "testcontainers-postgresql", "test")

fun project(name: String, boot: String, dependencies: String, kotlin: Boolean, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom(name, boot, dependencies, kotlin))
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

/** Spring Boot 3.5 names: the test slices, as the spring-test-upgrade skill lists them, and the table of to-4.0.md. */
fun toBoot3(source: String): String = (packageRows().map { (before, after, _) -> after to before } + listOf(
    "org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest" to "org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest",
    "org.springframework.boot.jdbc.test.autoconfigure.JdbcTest" to "org.springframework.boot.test.autoconfigure.jdbc.JdbcTest",
)).fold(source) { text, (after, before) -> text.replace(after, before) }

fun javaContainers(packageName: String) = """
    package $packageName;

    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
    import org.springframework.context.annotation.Bean;
    import org.testcontainers.postgresql.PostgreSQLContainer;

    @TestConfiguration(proxyBeanMethods = false)
    class TestcontainersConfiguration {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("$postgres");
        }
    }
""".trimIndent() + "\n"

fun kotlinContainers(packageName: String) = """
    package $packageName

    import org.springframework.boot.test.context.TestConfiguration
    import org.springframework.boot.testcontainers.service.connection.ServiceConnection
    import org.springframework.context.annotation.Bean
    import org.testcontainers.postgresql.PostgreSQLContainer

    @TestConfiguration(proxyBeanMethods = false)
    class TestcontainersConfiguration {
        @Bean
        @ServiceConnection
        fun postgres() = PostgreSQLContainer("$postgres")
    }
""".trimIndent() + "\n"

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean, val since: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> {
    val markdown = read(patternsFile) + "\n" + read(clientFile)
    return Regex("```(java|kotlin)\\n// spring-jdbc: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown)
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()
}

fun exampleFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> {
    val schema = block(read(patternsFile), "create table", "sql")
    return examples.flatMap { example ->
        val folder = if (example.kotlin) "kotlin" else "java"
        val extension = if (example.kotlin) "kt" else "java"
        val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
        val containers = if (example.kotlin) kotlinContainers(example.packageName) else javaContainers(example.packageName)
        listOf(
            "src/test/$folder/${example.packageName}/${example.tests.first()}.$extension" to header + convert(example.source),
            "src/test/$folder/${example.packageName}/TestcontainersConfiguration.$extension" to containers,
            "src/main/java/${example.packageName}/ExampleApplication.java" to application(example.packageName),
        )
    }.toMap() + mapOf(
        "src/test/resources/schema.sql" to schema,
        "src/test/resources/application.properties" to "spring.sql.init.mode=always\nspring.datasource.hikari.connection-timeout=3000\n",
    )
}

fun checkExamples() {
    val all = examples()
    check(all.count { !it.kotlin && it.since == "3.5" } == 4 && all.count { it.kotlin } == 1 && all.count { it.since == "4.0" } == 1 && all.count { it.since == "4.2" } == 1, "patterns.md and to-jdbc-client.md should have 4 Java and 1 Kotlin examples for 3.5, 1 for 4.0 and 1 for 4.2, have ${all.map { it.since }}")
    check("in `src/test/resources/schema.sql` with `spring.sql.init.mode=always`" in flat(read(patternsFile)), "patterns.md should say how the schema is created")
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.5") }
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, jdbcDependencies(boot), kotlin, exampleFiles(chosen, convert))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
    }
}

// ---------------------------------------------------------------- pitfalls

val probeSchema = """
    create table if not exists customer (id bigserial primary key, name varchar(100) not null, version bigint);
    create table if not exists purchase_order (id bigserial primary key, customer_id bigint, status varchar(20));
    create table if not exists order_line (id bigserial primary key, purchase_order bigint not null references purchase_order (id), product varchar(100), quantity int);
    create table if not exists contact (id bigserial primary key, name varchar(100), purchase_order bigint);
    create table if not exists product (code varchar(20) primary key, name varchar(100));
    create table if not exists invoice (id bigserial primary key, total int);
    create table if not exists payment (id bigserial primary key, amount int);
    create table if not exists shipment (region varchar(10), number bigint, status varchar(20), primary key (region, number));
""".trimIndent() + "\n"

val probeApp = """
    package probe;

    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.data.annotation.Id;
    import org.springframework.data.annotation.Transient;
    import org.springframework.data.annotation.Version;
    import org.springframework.data.domain.Persistable;
    import org.springframework.data.jdbc.core.mapping.AggregateReference;
    import org.springframework.data.jdbc.repository.query.Modifying;
    import org.springframework.data.jdbc.repository.query.Query;
    import org.springframework.data.relational.core.mapping.MappedCollection;
    import org.springframework.data.relational.core.mapping.Table;
    import org.springframework.data.repository.ListCrudRepository;

    import java.util.Set;

    @SpringBootApplication
    public class ProbeApp {
    }

    record Customer(@Id Long id, String name, @Version Long version) {
    }

    interface CustomerRepository extends ListCrudRepository<Customer, Long> {
        @Query("update customer set name = :name where id = :id")
        int renameWithoutModifying(Long id, String name);

        @Modifying
        @Query("update customer set name = :name where id = :id")
        int rename(Long id, String name);
    }

    record Product(@Id String code, String name) {
    }

    interface ProductRepository extends ListCrudRepository<Product, String> {
    }

    @Table("product")
    class NewProduct implements Persistable<String> {
        @Id String code;
        String name;
        @Transient boolean isNew = true;

        NewProduct(String code, String name) {
            this.code = code;
            this.name = name;
        }

        @Override public String getId() { return code; }
        @Override public boolean isNew() { return isNew; }
    }

    interface NewProductRepository extends ListCrudRepository<NewProduct, String> {
    }

    record OrderLine(String product, int quantity) {
    }

    @Table("purchase_order")
    record PurchaseOrder(@Id Long id, String status, AggregateReference<Customer, Long> customerId,
                         @MappedCollection(idColumn = "purchase_order") Set<OrderLine> lines) {
        PurchaseOrder withStatus(String status) {
            return new PurchaseOrder(id, status, customerId, lines);
        }
    }

    interface PurchaseOrderRepository extends ListCrudRepository<PurchaseOrder, Long> {
    }

    @Table("purchase_order")
    record OrderWithCustomer(@Id Long id, String status, Customer customer) {
    }

    interface OrderWithCustomerRepository extends ListCrudRepository<OrderWithCustomer, Long> {
    }

    record Contact(@Id Long id, String name) {
    }

    @Table("purchase_order")
    record OrderWithContact(@Id Long id, String status, Contact contact) {
    }

    interface OrderWithContactRepository extends ListCrudRepository<OrderWithContact, Long> {
    }

    @Table("INVOICE")
    record Invoice(@Id Long id, int total) {
    }

    interface InvoiceRepository extends ListCrudRepository<Invoice, Long> {
    }
""".trimIndent() + "\n"

val compositeApp = """
    package probe;

    import org.springframework.data.annotation.Id;
    import org.springframework.data.relational.core.mapping.Table;
    import org.springframework.data.repository.ListCrudRepository;

    record ShipmentKey(String region, Long number) {
    }

    @Table("shipment")
    record Shipment(@Id ShipmentKey id, String status) {
    }

    interface ShipmentRepository extends ListCrudRepository<Shipment, ShipmentKey> {
    }
""".trimIndent() + "\n"

val compositeTest = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.data.jdbc.core.JdbcAggregateTemplate;

    @SpringBootTest
    @Import(TestcontainersConfiguration.class)
    class CompositeProbeTest {
        @Autowired JdbcAggregateTemplate aggregates;
        @Autowired ShipmentRepository shipments;

        @Test
        void compositeId() {
            aggregates.insert(new Shipment(new ShipmentKey("EU", 1L), "NEW"));
            System.out.println("OBSERVE composite-status=" + shipments.findById(new ShipmentKey("EU", 1L)).orElseThrow().status());
        }
    }
""".trimIndent() + "\n"

val probeTest = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.dao.DuplicateKeyException;
    import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
    import org.springframework.data.jdbc.core.mapping.AggregateReference;
    import org.springframework.data.relational.core.conversion.DbActionExecutionException;
    import org.springframework.jdbc.core.JdbcTemplate;
    import org.springframework.jdbc.core.simple.JdbcClient;
    import org.springframework.jdbc.datasource.DriverManagerDataSource;

    import java.util.Arrays;
    import java.util.List;
    import java.util.Set;
    import java.util.function.Supplier;
    import java.util.stream.LongStream;

    @SpringBootTest
    @Import(TestcontainersConfiguration.class)
    class JdbcProbeTest {
        @Autowired CustomerRepository customers;
        @Autowired ProductRepository products;
        @Autowired NewProductRepository newProducts;
        @Autowired PurchaseOrderRepository orders;
        @Autowired OrderWithCustomerRepository ordersWithCustomer;
        @Autowired OrderWithContactRepository ordersWithContact;
        @Autowired InvoiceRepository invoices;
        @Autowired JdbcAggregateTemplate aggregates;
        @Autowired JdbcTemplate jdbcTemplate;
        @Autowired JdbcClient jdbc;
        @Autowired JdbcConnectionDetails details;

        static void observe(String key, Supplier<Object> action) {
            String value;
            try {
                value = String.valueOf(action.get());
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null && root.getCause() != root) {
                    root = root.getCause();
                }
                value = "EXCEPTION " + e.getClass().getName() + " :: " + e.getMessage() + " :: ROOT " + root.getMessage();
            }
            System.out.println("OBSERVE " + key + "=" + value.replace('\n', ' '));
        }

        long count(String sql) {
            return jdbc.sql(sql).query(Long.class).single();
        }

        @Test
        void assignedId() {
            observe("assigned-save", () -> products.save(new Product("P1", "Pen")));
            observe("assigned-save-count", () -> count("select count(*) from product where code = 'P1'"));
            observe("assigned-insert", () -> aggregates.insert(new Product("P2", "Pencil")));
            observe("assigned-persistable", () -> newProducts.save(new NewProduct("P3", "Paper")).code);
            observe("assigned-upsert", () -> aggregates.upsert(new Product("P4", "Ink")));
            observe("assigned-upsert-again", () -> aggregates.upsert(new Product("P4", "Blue ink")));
            observe("assigned-count", () -> count("select count(*) from product where code in ('P2', 'P3', 'P4')"));
        }

        @Test
        void duplicateKey() {
            aggregates.insert(new Product("DUP", "First"));
            observe("duplicate", () -> {
                try {
                    aggregates.insert(new Product("DUP", "Second"));
                    return "none";
                } catch (DbActionExecutionException e) {
                    return "wrapped:" + e.getCause().getClass().getSimpleName() + ":" + e.getMessage().startsWith("Failed to execute InsertRoot");
                } catch (DuplicateKeyException e) {
                    return "direct";
                }
            });
        }

        @Test
        void immutable() {
            Customer ada = new Customer(null, "Ada", null);
            Customer saved = customers.save(ada);
            observe("immutable-original-id", ada::id);
            observe("immutable-saved-id", () -> saved.id() != null);
            customers.save(ada);
            observe("immutable-rows", () -> count("select count(*) from customer where name = 'Ada'"));
        }

        @Test
        void optimisticLocking() {
            Customer saved = customers.save(new Customer(null, "Bob", null));
            Customer first = customers.findById(saved.id()).orElseThrow();
            Customer second = customers.findById(saved.id()).orElseThrow();
            customers.save(new Customer(first.id(), "Bob 1", first.version()));
            observe("locking-stale", () -> customers.save(new Customer(second.id(), "Bob 2", second.version())));
        }

        @Test
        void children() {
            Customer customer = customers.save(new Customer(null, "Cy", null));
            PurchaseOrder order = orders.save(new PurchaseOrder(null, "NEW", AggregateReference.to(customer.id()),
                Set.of(new OrderLine("pen", 1), new OrderLine("ink", 2))));
            Long before = jdbc.sql("select min(id) from order_line where purchase_order = ?").param(order.id()).query(Long.class).single();
            orders.save(order.withStatus("PAID"));
            Long after = jdbc.sql("select min(id) from order_line where purchase_order = ?").param(order.id()).query(Long.class).single();
            observe("children-rewritten", () -> !before.equals(after));
            observe("children-count", () -> jdbc.sql("select count(*) from order_line where purchase_order = ?").param(order.id()).query(Long.class).single());
        }

        @Test
        void entityOfOtherAggregate() {
            observe("other-aggregate", () -> ordersWithCustomer.save(new OrderWithCustomer(null, "NEW", new Customer(null, "Dee", null))));
            OrderWithContact order = ordersWithContact.save(new OrderWithContact(null, "NEW", new Contact(null, "Gil")));
            observe("other-aggregate-inserted", () -> count("select count(*) from contact where name = 'Gil'"));
            ordersWithContact.deleteById(order.id());
            observe("other-aggregate-deleted", () -> count("select count(*) from contact where name = 'Gil'"));
        }

        @Test
        void upperCaseTable() {
            observe("upper-case", () -> invoices.save(new Invoice(null, 10)));
        }

        @Test
        void singleResults() {
            observe("single-template-empty", () -> jdbcTemplate.queryForObject("select name from customer where id = -1", String.class));
            observe("single-client-empty", () -> jdbc.sql("select name from customer where id = -1").query(String.class).single());
            observe("single-client-optional", () -> jdbc.sql("select name from customer where id = -1").query(String.class).optional());
            observe("single-client-null", () -> jdbc.sql("select max(amount) from payment").query(Integer.class).single());
            observe("single-template-null", () -> jdbcTemplate.queryForObject("select max(amount) from payment", Integer.class));
            observe("single-client-null-optional", () -> jdbc.sql("select max(amount) from payment").query(Integer.class).optional());
        }

        @Test
        void inClause() {
            List<Long> ids = List.of(1L, 2L, 3L);
            observe("in-template-positional", () -> jdbcTemplate.queryForList("select id from customer where id in (?)", Long.class, ids));
            observe("in-client-named", () -> jdbc.sql("select id from customer where id in (:ids)").param("ids", ids).query(Long.class).list().size() >= 0);
            observe("in-client-positional", () -> jdbc.sql("select id from customer where id in (?)").param(ids).query(Long.class).list());
            List<Long> many = LongStream.range(0, 70_000).boxed().toList();
            observe("in-many", () -> jdbc.sql("select count(*) from customer where id in (:ids)").param("ids", many).query(Long.class).single());
            observe("in-any-array", () -> jdbc.sql("select count(*) from customer where id = any(:ids)").param("ids", many.toArray(Long[]::new)).query(Long.class).single() >= 0);
        }

        @Test
        void batchCounts() {
            List<Object[]> rows = List.of(new Object[] {1}, new Object[] {2}, new Object[] {3});
            observe("batch-default", () -> Arrays.toString(jdbcTemplate.batchUpdate("insert into payment (amount) values (?)", rows)));
            String url = details.getJdbcUrl() + (details.getJdbcUrl().contains("?") ? "&" : "?") + "reWriteBatchedInserts=true";
            DriverManagerDataSource rewrite = new DriverManagerDataSource(url, details.getUsername(), details.getPassword());
            observe("batch-rewrite", () -> Arrays.toString(new JdbcTemplate(rewrite).batchUpdate("insert into payment (amount) values (?)", rows)));
            jdbcTemplate.update("delete from payment");
        }

        record CustomerRow(Long id, String name) {
        }

        static class CustomerBean {
            Long id;
            String name;
            public void setId(Long id) { this.id = id; }
            public void setName(String name) { this.name = name; }
        }

        record CustomerAlias(Long id, String customerName) {
        }

        @Test
        void rowMapping() {
            customers.save(new Customer(null, "Eve", null));
            observe("mapping-record-missing", () -> jdbc.sql("select id from customer where name = 'Eve'").query(CustomerRow.class).single());
            observe("mapping-bean-missing", () -> jdbc.sql("select id from customer where name = 'Eve'").query(CustomerBean.class).single().name);
            observe("mapping-alias", () -> jdbc.sql("select id, name as customer_name from customer where name = 'Eve'").query(CustomerAlias.class).single().customerName());
        }

        @Test
        void modifying() {
            Customer saved = customers.save(new Customer(null, "Fay", null));
            observe("modifying-missing", () -> customers.renameWithoutModifying(saved.id(), "Fay 2"));
            observe("modifying-present", () -> customers.rename(saved.id(), "Fay 3"));
        }
    }
""".trimIndent() + "\n"

fun pitfalls() {
    val pitfalls = flat(read(pitfallsFile))
    val observed = mutableMapOf<String, Map<String, String>>()
    for (boot in listOf(boot35, boot42)) {
        val four = boot.startsWith("4.")
        val test = if (four) probeTest else toBoot3(probeTest).lines().filter { "upsert" !in it }.joinToString("\n")
        val files = mutableMapOf(
            "src/main/java/probe/ProbeApp.java" to probeApp,
            "src/test/java/probe/JdbcProbeTest.java" to test,
            "src/test/java/probe/TestcontainersConfiguration.java" to javaContainers("probe"),
            "src/test/resources/schema.sql" to probeSchema,
            "src/test/resources/application.properties" to "spring.sql.init.mode=always\n",
        )
        if (four) {
            files["src/main/java/probe/Composite.java"] = compositeApp
            files["src/test/java/probe/CompositeProbeTest.java"] = compositeTest
        }
        val dir = project("pitfalls-$boot", boot, jdbcDependencies(boot), false, files)
        val result = mvnTest(dir)
        check(passed(report(dir, "JdbcProbeTest", "probe")), "The probes should run on Spring Boot $boot:\n${failure(dir, "JdbcProbeTest", "probe", result)}")
        val seen = observations(result.output)
        observed[boot] = seen
        val on = "on Spring Boot $boot"

        check(seen["assigned-save"] == "Product[code=P1, name=Pen]" && seen["assigned-save-count"] == "0", "save() with an assigned id should write nothing without an error $on: ${seen["assigned-save"]}, ${seen["assigned-save-count"]}")
        check(seen["assigned-insert"] == "Product[code=P2, name=Pencil]" && seen["assigned-persistable"] == "P3", "insert and Persistable should insert $on")
        check(seen["assigned-count"] == if (four) "3" else "2", "The inserts should write their rows $on, count ${seen["assigned-count"]}")
        check(seen["immutable-original-id"] == "null" && seen["immutable-saved-id"] == "true" && seen["immutable-rows"] == "2", "The original of an immutable entity should keep a null id and insert again $on")
        check(seen["children-rewritten"] == "true" && seen["children-count"] == "2", "Saving the root should rewrite the children $on")
        check(quote(pitfalls, "it inserts it with a back reference, ") in (seen["other-aggregate"] ?: ""), "An entity of another aggregate should need a back reference $on: ${seen["other-aggregate"]}")
        check(seen["other-aggregate-inserted"] == "1" && seen["other-aggregate-deleted"] == "0", "An entity of another aggregate should be deleted with the root $on")
        check(quote(pitfalls, "PostgreSQL stores unquoted names in lower case: ") in (seen["upper-case"] ?: ""), "An upper-case table name should fail $on: ${seen["upper-case"]}")
        check(quote(pitfalls, "without `@Modifying` | ") in (seen["modifying-missing"] ?: "") && seen["modifying-present"] == "1", "@Query without @Modifying should fail $on: ${seen["modifying-missing"]}")
        check(quote(pitfalls, "`JdbcClient` fails with ") in (seen["single-client-null"] ?: "") && seen["single-template-null"] == "null", "single() on NULL should fail and queryForObject return null $on")
        check(seen["single-client-optional"] == "Optional.empty" && seen["single-client-null-optional"] == "Optional.empty", "optional() should be empty for no row and for NULL $on")
        val empty = quote(pitfalls, "`queryForObject` with no row | ")
        check(empty in (seen["single-template-empty"] ?: "") && empty in (seen["single-client-empty"] ?: ""), "single() and queryForObject without a row should fail with '$empty' $on")
        check(quote(pitfalls, "`JdbcTemplate`: ") in (seen["in-template-positional"] ?: "") && quote(pitfalls, "`JdbcClient`: ") in (seen["in-client-positional"] ?: ""), "A list on a positional parameter should fail $on")
        check(seen["in-client-named"] == "true", "A named list parameter should expand $on")
        check(quote(pitfalls, "one parameter per value: ") in (seen["in-many"] ?: "") && seen["in-any-array"] == "true", "70,000 values should fail with in and work with any $on: ${seen["in-many"]?.takeLast(300)}")
        check(seen["batch-default"] == "[1, 1, 1]" && seen["batch-rewrite"] == "[-2, -2, 1]" && "such as `[-2, -2, 1]`" in pitfalls, "reWriteBatchedInserts should give [-2, -2, 1] $on: ${seen["batch-rewrite"]}")
        check(quote(pitfalls, "`query(Record.class)` fails with ") in (seen["mapping-record-missing"] ?: "") && seen["mapping-bean-missing"] == "null", "A missing column should fail for a record and give null for a bean $on")
        check(seen["mapping-alias"] == "Eve" && "(`customer_name` maps to `customerName`)" in pitfalls, "customer_name should map to customerName $on")
        check((seen["locking-stale"] ?: "").startsWith("EXCEPTION org.springframework.dao.OptimisticLockingFailureException"), "A stale save should fail with OptimisticLockingFailureException $on")
        if (four) {
            check(seen["assigned-upsert"] == "Product[code=P4, name=Ink]" && seen["assigned-upsert-again"] == "Product[code=P4, name=Blue ink]", "upsert should insert and update $on")
            check(seen["composite-status"] == "NEW", "A composite id should work $on")
        }
    }
    for (text in listOf(
        "`save()` of an entity whose id the application sets", "Records or Kotlin data classes, and the value of `save()`", "A collection of children in an aggregate",
        "An entity of another aggregate as a field", "Upper-case names in `@Table`", "`@Query` that changes rows", "`single()` on a SQL `NULL`",
        "`single()` or `queryForObject` with no row", "A list for a positional `?`", "more than 65,535 values", "`reWriteBatchedInserts=true`",
        "Rows mapped into a record",
    )) testedOn(pitfallsFile, text, "3.5", "4.2")
    testedOn(pitfallsFile, "`fetchSize` outside a transaction", "PostgreSQL", "JDBC", "documentation")
    check("The Connection must not be in autocommit mode." in fetch("https://jdbc.postgresql.org/documentation/query/").replace(Regex("<[^>]+>"), "").replace(Regex("\\s+"), " "), "The PostgreSQL driver should still need a transaction for a fetch size")

    // The changes of the upgrade guides.
    val toFour = flat(read(toFourFile))
    check(observed[boot35]!!["duplicate"] == "wrapped:DuplicateKeyException:true", "Spring Data JDBC $data35 should wrap a DuplicateKeyException: ${observed[boot35]!!["duplicate"]}")
    check(observed[boot42]!!["duplicate"] == "direct", "Spring Data JDBC $data42 should throw a DuplicateKeyException directly: ${observed[boot42]!!["duplicate"]}")
    check("`DbActionExecutionException` with `Failed to execute InsertRoot`" in toFour, "to-4.0.md should quote the wrapper")
    testedOn(toFourFile, "Exceptions from Spring Data JDBC", "3.5", "4.2")
    val client = flat(read(clientFile))
    check(quote(client, "`single()` fails with ") in (observed[boot42]!!["single-client-null"] ?: ""), "to-jdbc-client.md should quote the single() error")
    check(quote(client, "Fails at once: ") in (observed[boot42]!!["in-client-positional"] ?: ""), "to-jdbc-client.md should quote the positional list error")
    testedOn(clientFile, "`queryForObject` returned `null`", "3.5", "4.2")
    testedOn(clientFile, "A list for a positional `?`", "3.5", "4.2")
}

/** Each OBSERVE line: the key, and the rest of the line as the value. */
fun observations(output: String): Map<String, String> =
    Regex("OBSERVE ([\\w-]+)=(.*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2].trim() }

// ---------------------------------------------------------------- runCatching and transactions

val runCatchingSchema = """
    create table if not exists purchase (id bigserial primary key, name varchar(100) not null unique);
    create table if not exists audit (id bigserial primary key, text varchar(100) not null);
""".trimIndent() + "\n"

val runCatchingProbe = $$"""
    package probe

    import org.junit.jupiter.api.BeforeEach
    import org.junit.jupiter.api.Test
    import org.springframework.beans.factory.annotation.Autowired
    import org.springframework.boot.test.context.SpringBootTest
    import org.springframework.context.annotation.Import
    import org.springframework.jdbc.core.simple.JdbcClient
    import org.springframework.stereotype.Service
    import org.springframework.transaction.annotation.Propagation
    import org.springframework.transaction.annotation.Transactional

    @Service
    class AuditLog(private val jdbc: JdbcClient) {
        @Transactional
        fun record(text: String) = insert(text)

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        fun recordAlone(text: String) = insert(text)

        @Transactional(propagation = Propagation.NESTED)
        fun recordNested(text: String) = insert(text)

        private fun insert(text: String) {
            jdbc.sql("insert into audit (text) values (:text)").param("text", text).update()
            require(text != "bad") { "bad audit entry" }
        }
    }

    @Service
    class Purchases(private val jdbc: JdbcClient) {
        @Transactional(propagation = Propagation.NESTED)
        fun insertNested(name: String) = insert(name)

        fun insert(name: String) {
            jdbc.sql("insert into purchase (name) values (:name)").param("name", name).update()
        }
    }

    @Service
    class Orders(private val purchases: Purchases, private val audit: AuditLog) {
        @Transactional
        fun place(name: String, audited: String) {
            purchases.insert(name)
            when (audited) {
                "joined" -> runCatching { audit.record("bad") }.getOrNull()
                "alone" -> runCatching { audit.recordAlone("bad") }.getOrNull()
                "nested" -> runCatching { audit.recordNested("bad") }.getOrNull()
            }
        }

        @Transactional
        fun placeTwice(name: String, next: String?, nested: Boolean) {
            purchases.insert(name)
            if (nested) runCatching { purchases.insertNested(name) }.getOrNull() else runCatching { purchases.insert(name) }.getOrNull()
            if (next != null) purchases.insert(next)
        }
    }

    @SpringBootTest
    @Import(TestcontainersConfiguration::class)
    class RunCatchingProbeTest {
        @Autowired lateinit var orders: Orders
        @Autowired lateinit var jdbc: JdbcClient

        @BeforeEach
        fun clean() {
            jdbc.sql("delete from purchase").update()
            jdbc.sql("delete from audit").update()
        }

        fun observe(key: String, action: () -> Any?) {
            val value = try {
                action().toString()
            } catch (e: Exception) {
                "EXCEPTION ${e.javaClass.name} :: ${e.message}"
            }
            println("OBSERVE $key=${value.replace('\n', ' ')}")
            val purchases = jdbc.sql("select count(*) from purchase").query(Long::class.java).single()
            val audits = jdbc.sql("select count(*) from audit").query(Long::class.java).single()
            println("OBSERVE $key-rows=purchase $purchases audit $audits")
        }

        @Test fun joined() = observe("joined") { orders.place("A", "joined") }
        @Test fun alone() = observe("alone") { orders.place("B", "alone") }
        @Test fun nested() = observe("nested") { orders.place("C", "nested") }
        @Test fun abortedNext() = observe("aborted-next") { orders.placeTwice("D", "E", false) }
        @Test fun abortedCommit() = observe("aborted-commit") { orders.placeTwice("F", null, false) }
        @Test fun savepoint() = observe("savepoint") { orders.placeTwice("G", "H", true) }
    }
""".trimIndent() + "\n"

/** runCatching in Kotlin around a failed @Transactional call and around a failed statement, on PostgreSQL. */
fun runCatchingTransactions() {
    val pitfalls = flat(read(pitfallsFile))
    for (boot in listOf(boot35, boot42)) {
        val files = mapOf(
            "src/main/java/probe/ExampleApplication.java" to application("probe"),
            "src/test/kotlin/probe/TestcontainersConfiguration.kt" to kotlinContainers("probe"),
            "src/test/kotlin/probe/RunCatchingProbeTest.kt" to runCatchingProbe,
            "src/test/resources/schema.sql" to runCatchingSchema,
            "src/test/resources/application.properties" to "spring.sql.init.mode=always\n",
        )
        val dir = project("run-catching-$boot", boot, jdbcDependencies(boot, "spring-boot-starter-jdbc"), true, files)
        val result = mvnTest(dir)
        check(passed(report(dir, "RunCatchingProbeTest", "probe")), "The runCatching probes should run on Spring Boot $boot:\n${failure(dir, "RunCatchingProbeTest", "probe", result)}")
        val seen = observations(result.output)
        val on = "on Spring Boot $boot"
        val rollbackOnly = quote(pitfalls, "its commit fails with `UnexpectedRollbackException`: ")
        check(seen["joined"] == "EXCEPTION org.springframework.transaction.UnexpectedRollbackException :: $rollbackOnly" && seen["joined-rows"] == "purchase 0 audit 0", "runCatching around a failed inner @Transactional call should fail the commit and lose all rows $on: ${seen["joined"]}, ${seen["joined-rows"]}")
        check(seen["alone"] == "kotlin.Unit" && seen["alone-rows"] == "purchase 1 audit 0" && seen["nested"] == "kotlin.Unit" && seen["nested-rows"] == "purchase 1 audit 0", "REQUIRES_NEW and NESTED should keep the outer row $on: ${seen["alone-rows"]}, ${seen["nested-rows"]}")
        val aborted = quote(pitfalls, "The next statement fails with ")
        check(seen["aborted-next"]?.contains(aborted) == true && seen["aborted-next-rows"] == "purchase 0 audit 0", "The statement after a caught failure should fail $on: ${seen["aborted-next"]}")
        check(seen["aborted-commit"] == "kotlin.Unit" && seen["aborted-commit-rows"] == "purchase 0 audit 0", "The commit after a caught failure should roll back without an error $on: ${seen["aborted-commit"]}, ${seen["aborted-commit-rows"]}")
        check(seen["savepoint"] == "kotlin.Unit" && seen["savepoint-rows"] == "purchase 2 audit 0", "A NESTED method should let the transaction go on $on: ${seen["savepoint"]}, ${seen["savepoint-rows"]}")
    }
    testedOn(pitfallsFile, "around a call to another bean's `@Transactional` method that fails", "3.5", "4.2")
    testedOn(pitfallsFile, "around a failed statement in a transaction on PostgreSQL", "3.5", "4.2")
}

// ---------------------------------------------------------------- migrations

val flywayMigration = "create table greeting (id bigserial primary key, text varchar(100));\n"

val liquibaseChangeLog = """
    databaseChangeLog:
      - changeSet:
          id: 1
          author: verify
          changes:
            - sql:
                sql: create table greeting (id bigserial primary key, text varchar(100))
""".trimIndent() + "\n"

val migrationProbe = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.jdbc.core.simple.JdbcClient;

    @SpringBootTest
    @Import(TestcontainersConfiguration.class)
    class MigrationProbeTest {
        @Autowired JdbcClient jdbc;

        @Test
        void migrated() {
            System.out.println("OBSERVE greeting=" + jdbc.sql("select count(*) from information_schema.tables where table_name = 'greeting'").query(Long.class).single());
        }
    }
""".trimIndent() + "\n"

fun migrations() {
    val app = "package probe;\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ProbeApp {\n}\n"
    val tools = listOf(
        Triple("flyway", dependency("org.flywaydb", "flyway-core") + dependency("org.flywaydb", "flyway-database-postgresql"), "src/main/resources/db/migration/V1__greeting.sql" to flywayMigration),
        Triple("liquibase", dependency("org.liquibase", "liquibase-core"), "src/main/resources/db/changelog/db.changelog-master.yaml" to liquibaseChangeLog),
    )
    for ((tool, library, migration) in tools) {
        for ((boot, starter) in listOf(boot35 to false, boot42 to false, boot42 to true)) {
            val dependencies = jdbcDependencies(boot, "spring-boot-starter-jdbc") + library + (if (starter) boot("spring-boot-starter-$tool") else "")
            val files = mapOf(
                "src/main/java/probe/ProbeApp.java" to app,
                migration,
                "src/test/java/probe/MigrationProbeTest.java" to migrationProbe,
                "src/test/java/probe/TestcontainersConfiguration.java" to javaContainers("probe"),
            )
            val name = "$tool-$boot" + if (starter) "-starter" else ""
            val result = mvnTest(project(name, boot, dependencies, false, files))
            val expected = if (boot.startsWith("3.") || starter) "1" else "0"
            check(observations(result.output)["greeting"] == expected, "$name: the migration should ${if (expected == "1") "" else "not "}run, greeting=${observations(result.output)["greeting"]}\n${result.tail()}")
        }
    }
    testedOn(toFourFile, "Flyway with `flyway-core` and without `spring-boot-starter-flyway`", "3.5", "4.2")
    testedOn(toFourFile, "Liquibase with `liquibase-core` and without `spring-boot-starter-liquibase`", "3.5", "4.2")
}

// ---------------------------------------------------------------- upgrade

fun upgrades() {
    val grep = block(read(upgradeFile), "grep -rlE", "bash").trim()
    val samples = work.resolve("grep-samples")
    val files = mapOf(
        "src/main/java/a/TemplateDao.java" to "class TemplateDao {\n    private final JdbcTemplate jdbcTemplate;\n}\n",
        "src/main/java/a/NamedDao.java" to "class NamedDao {\n    private final NamedParameterJdbcTemplate named;\n}\n",
        "src/main/java/a/Catcher.java" to "class Catcher {\n    void run() {\n        try { } catch (DbActionExecutionException e) { }\n    }\n}\n",
        "src/main/java/a/Pool.java" to "import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;\n",
        "src/main/java/a/Migrations.java" to "import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;\n",
        "src/main/java/a/ClientDao.java" to "class ClientDao {\n    private final JdbcClient jdbc;\n}\n",
        "src/main/java/a/Builder.java" to "import org.springframework.boot.jdbc.DataSourceBuilder;\n",
    )
    for ((file, text) in files) {
        Files.createDirectories(samples.resolve(file).parent)
        samples.resolve(file).writeText(text)
    }
    val found = exec(samples, listOf("sh", "-c", grep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(found == setOf("TemplateDao.java", "NamedDao.java", "Catcher.java", "Pool.java", "Migrations.java"), "The search of spring-jdbc-upgrade should find the files to change, finds $found")

    // Kotlin sees the rows of JdbcClient.list() as nullable from Spring Framework 7.
    val toFour = flat(read(toFourFile))
    val nullable = quote(toFour, "`query(Author::class.java).list().map { it.name }` fails with ")
    val names = """
        package demo

        import org.springframework.jdbc.core.simple.JdbcClient

        data class Author(val id: Long?, val name: String)

        fun names(jdbc: JdbcClient): List<String> = jdbc.sql("select id, name from author").query(Author::class.java).list().map { it.name }

        fun safeNames(jdbc: JdbcClient): List<String> = jdbc.sql("select id, name from author").query(Author::class.java).list().filterNotNull().map { it.name }

        fun one(jdbc: JdbcClient): String = jdbc.sql("select id, name from author").query(Author::class.java).single().name
    """.trimIndent() + "\n"
    for (boot in listOf(boot35, boot42)) {
        val dir = project("kotlin-nullness-$boot", boot, boot("spring-boot-starter-jdbc"), true, mapOf("src/test/kotlin/demo/Names.kt" to names))
        val result = exec(dir, mvn("test-compile"))
        if (boot.startsWith("4.")) {
            val errors = result.output.lines().filter { "ERROR" in it && "Names.kt:" in it }.map { it.substringAfter("Names.kt:").substringBefore(':') }.toSet()
            check(nullable in result.output && errors == setOf("7"), "On Spring Boot $boot, only list().map { it.name } on line 7 should fail with: $nullable, fails on lines $errors\n${result.tail()}")
        } else {
            check(result.exit == 0, "On Spring Boot $boot, the Kotlin code should compile:\n${result.tail()}")
        }
    }
    val safe = names.lines().filter { "fun names(" !in it }.joinToString("\n")
    val safeDir = project("kotlin-nullness-safe-$boot42", boot42, boot("spring-boot-starter-jdbc"), true, mapOf("src/test/kotlin/demo/Names.kt" to safe))
    check(exec(safeDir, mvn("test-compile")).exit == 0, "On Spring Boot $boot42, filterNotNull() and single() should compile")
    testedOn(toFourFile, "`JdbcClient` in Kotlin", "3.5", "4.2")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-jdbc")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

fun javap(jars: List<Path>, vararg args: String): String {
    val out = StringWriter()
    val writer = PrintWriter(out)
    ToolProvider.findFirst("javap").orElseThrow().run(writer, writer, "-cp", jars.joinToString(File.pathSeparator), *args)
    writer.flush()
    return out.toString()
}

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

fun entriesText(jar: Path, prefix: String): String = ZipFile(jar.toFile()).use { zip ->
    zip.entries().asSequence().filter { it.name.startsWith(prefix) && it.name.endsWith(".class") }
        .joinToString("\n") { entry -> zip.getInputStream(entry).use { String(it.readAllBytes(), Charsets.ISO_8859_1) } }
}

fun spans(cell: String): List<String> = Regex("`([^`]+)`").findAll(cell).map { it.groupValues[1] }.toList()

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

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-jdbc")
versions()
jars()
checkExamples()
pitfalls()
runCatchingTransactions()
migrations()
upgrades()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
