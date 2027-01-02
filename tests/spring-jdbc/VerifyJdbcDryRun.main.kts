#!/usr/bin/env kotlin
/*
 * Checks the spring-jdbc-dry-run skill. Run from the repository root with JDK 21 or newer and docker or podman:
 * kotlin tests/spring-jdbc/VerifyJdbcDryRun.main.kts
 *
 * It starts PostgreSQL 19 and 15 in containers, with users that lack a privilege, a read-only user, a user with its
 * privileges through a group role, and databases whose schema differs from the application. It probes the traps of the
 * skill with plain JDBC on both versions: has_table_privilege with two privileges, getTablePrivileges and group roles,
 * a describe without the privilege, EXPLAIN on a read-only user, the sequence and the deferred foreign key of a rolled
 * back insert, and a lock without lock_timeout. Then it builds the startup check of startup-check.md in Kotlin and Java,
 * on Spring Boot 4.2 and 3.5, and runs the application once for each row of the table in SKILL.md, compares the log with
 * the skill, and checks that the checks wrote nothing. It also checks every link. Downloads are cached in
 * $TMPDIR/verify-jdbc-dry-run, with its own local Maven repository, so ~/.m2 stays as it is.
 */
@file:DependsOn("org.postgresql:postgresql:42.7.15")

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skill: Path = Path.of("plugins/spring-jdbc/skills/spring-jdbc-dry-run")
val skillFile: Path = skill.resolve("SKILL.md")
val referenceFile: Path = skill.resolve("references/startup-check.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-jdbc-dry-run")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skill names. For a new version, change them here and in the skill.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val postgresNew = "19"
val postgresOld = "15"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val boots = Regex("<version>([^<]+)</version>").findAll(read(download(central, "org/springframework/boot/spring-boot-dependencies/maven-metadata.xml")))
        .map { it.groupValues[1] }.filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }.toList()
    for (line in listOf(boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skill names $line"
    }
    val next = "${postgresNew.toInt() + 1}-alpine"
    val tag = runCatching { send("https://hub.docker.com/v2/repositories/library/postgres/tags/$next").statusCode() }.getOrDefault(-1)
    if (tag == 200) notes += "PostgreSQL ${postgresNew.toInt() + 1} is out; the skill is tested up to $postgresNew"

    check("Tested with Spring Boot $boot42 and $boot35, against PostgreSQL $postgresNew and $postgresOld." in flat(read(referenceFile)), "startup-check.md should name the tested versions")
    check("on PostgreSQL $postgresNew and $postgresOld" in flat(read(skillFile)), "SKILL.md should name the tested PostgreSQL versions")
    // spring.data.jdbc.dialect exists in both Spring Boot versions.
    for ((boot, jar) in mapOf(
        boot35 to download(central, "org/springframework/boot/spring-boot-autoconfigure/$boot35/spring-boot-autoconfigure-$boot35.jar"),
        boot42 to download(central, "org/springframework/boot/spring-boot-data-jdbc/$boot42/spring-boot-data-jdbc-$boot42.jar"),
    )) {
        val metadata = ZipFile(jar.toFile()).use { zip -> zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).use { String(it.readAllBytes()) } }
        check(Regex("\"name\":\\s*\"spring.data.jdbc.dialect\"").containsMatchIn(metadata), "spring.data.jdbc.dialect should exist in Spring Boot $boot")
    }
    // The starters that startup-check.md names exist in both Spring Boot versions.
    for (boot in listOf(boot35, boot42)) {
        for (starter in listOf("spring-boot-starter-data-jdbc", "spring-boot-starter-jdbc")) {
            check("`$starter`" in read(referenceFile), "startup-check.md should name $starter")
            val status = http.send(HttpRequest.newBuilder(URI.create("${central}org/springframework/boot/$starter/$boot/$starter-$boot.pom")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            check(status == 200, "$starter $boot should exist on Maven Central ($status)")
        }
    }
}

// ---------------------------------------------------------------- PostgreSQL

lateinit var engine: String
val containers = mutableListOf<String>()
val ports = mutableMapOf<String, Int>()

fun freePort(): Int = ServerSocket(0).use { it.localPort }

fun startServers() {
    engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
        ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
    for (version in listOf(postgresNew, postgresOld)) {
        val port = freePort()
        val result = exec(work, listOf(
            engine, "run", "--rm", "-d", "--name", "verify-jdbc-dry-run-$version-${ProcessHandle.current().pid()}",
            "-p", "127.0.0.1:$port:5432", "-e", "POSTGRES_PASSWORD=admin", "docker.io/library/postgres:$version-alpine",
        ))
        javaLines(result.output).lastOrNull()?.trim()?.takeIf { result.exit == 0 }?.let { containers += it }
        if (result.exit != 0) throw IllegalStateException("PostgreSQL $version should start: ${result.tail()}")
        ports[version] = port
    }
    for (version in ports.keys) {
        var ready = false
        for (attempt in 1..60) {
            // The image starts the server once without TCP to initialize it, so wait until a query works over TCP.
            ready = runCatching { admin(version, "postgres").use { it.createStatement().execute("select 1") } }.isSuccess
            if (ready) break
            Thread.sleep(1000)
        }
        if (!ready) throw IllegalStateException("PostgreSQL $version did not start")
    }
}

fun stopServers() {
    for (container in containers) exec(work, listOf(engine, "stop", container))
}

fun connect(version: String, database: String, user: String, password: String): Connection =
    DriverManager.getConnection("jdbc:postgresql://localhost:${ports.getValue(version)}/$database", user, password)

fun admin(version: String, database: String) = connect(version, database, "postgres", "admin")

fun Connection.run(vararg statements: String) = createStatement().use { statement -> statements.forEach { statement.execute(it) } }

/** The schema of the application, with the grants of each user. [orders] is the table of orders. */
fun schema(orders: String) = arrayOf(
    "create table orders ($orders)",
    "create table audit_log (id bigint generated always as identity primary key, message text not null)",
    "create table products (id bigserial primary key, name text not null)",
    "create table lines (id bigserial primary key, order_id bigint references orders deferrable initially deferred)",
    "grant select, insert, update, delete on orders to app, noseq, app_role, readonly",
    "grant usage on sequence orders_id_seq to app, app_role, readonly",
    "grant insert on audit_log to app, noseq, app_role, readonly",
    "grant select on products to app, noseq, app_role, readonly, reader",
    "grant select on orders to reader",
)

fun setUp() {
    for (version in ports.keys) {
        admin(version, "postgres").use { admin ->
            admin.run(
                "create role app login password 'app-secret'",
                "create role reader login password 'reader-secret'",
                "create role noseq login password 'noseq-secret'",
                "create role app_role nologin",
                "create role member login password 'member-secret' in role app_role",
                "create role readonly login password 'readonly-secret'",
                "alter role readonly set default_transaction_read_only = on",
                "create database shop", "create database shop_renamed", "create database shop_required", "create database probes",
            )
        }
        val orders = "id bigserial primary key, customer text not null, quantity int not null"
        for ((database, table) in mapOf(
            "shop" to orders,
            "probes" to orders,
            "shop_renamed" to orders.replace("quantity", "qty"),
            "shop_required" to "$orders, channel text not null",
        )) {
            admin(version, database).use { it.run(*schema(table)) }
        }
    }
}

// ---------------------------------------------------------------- the traps, with plain JDBC

fun Connection.single(sql: String): String? = createStatement().use { s -> s.executeQuery(sql).use { if (it.next()) it.getString(1) else null } }

fun failure(action: () -> Unit): String? = try {
    action()
    null
} catch (e: Exception) {
    e.message?.lineSequence()?.first()
}

fun traps() {
    for (version in ports.keys) {
        val v = "PostgreSQL $version"
        fun user(name: String) = connect(version, "probes", name, "$name-secret")
        val insert = "insert into orders (customer, quantity) values ('probe', 1)"
        admin(version, "probes").use { admin ->
            // Two privileges in one call: true when either one is held.
            check(admin.single("select has_table_privilege('reader', 'orders', 'SELECT,INSERT')") == "t", "$v: has_table_privilege(reader, orders, 'SELECT,INSERT') should be true")
            check(admin.single("select has_table_privilege('reader', 'orders', 'INSERT')") == "f", "$v: has_table_privilege(reader, orders, 'INSERT') should be false")
            check(admin.single("select has_table_privilege('member', 'orders', 'INSERT')") == "t", "$v: member should have INSERT on orders through app_role")
        }
        user("member").use { member ->
            val grantees = member.metaData.getTablePrivileges(null, "public", "orders").use { rows -> buildSet { while (rows.next()) add(rows.getString("GRANTEE")) } }
            check("app_role" in grantees && "member" !in grantees, "$v: getTablePrivileges should list app_role and not member, lists $grantees")
            val schema = member.createStatement().use { statement ->
                statement.executeQuery("select distinct grantee from information_schema.table_privileges where table_name = 'orders'").use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
            }
            check("app_role" in schema && "member" !in schema, "$v: information_schema.table_privileges should list app_role and not member, lists $schema")
        }
        user("reader").use { reader ->
            // A describe checks names and types, not privileges; EXPLAIN checks privileges.
            check(failure { reader.prepareStatement("insert into orders (customer, quantity) values (?, ?)").use { it.parameterMetaData.parameterCount } } == null, "$v: reader should describe an insert into orders without INSERT")
            check(failure { reader.prepareStatement("insert into orders (customer, qty) values (?, ?)").use { it.parameterMetaData.parameterCount } }?.contains("column \"qty\" of relation \"orders\" does not exist") == true, "$v: a describe should find a wrong column")
            check(failure { reader.single("explain $insert") } == "ERROR: permission denied for table orders", "$v: EXPLAIN of an insert should fail without INSERT")
            // information_schema shows only the columns the user has a privilege on.
            check(reader.single("select count(*) from information_schema.columns where table_name = 'audit_log'") == "0", "$v: information_schema.columns should hide audit_log from reader")
            check(reader.single("select count(*) from pg_attribute where attrelid = 'audit_log'::regclass and attnum > 0") == "2", "$v: pg_attribute should show the columns of audit_log to reader")
        }
        user("noseq").use { noseq ->
            noseq.autoCommit = false
            check(failure { noseq.single("explain $insert") } == null, "$v: EXPLAIN of an insert should pass without USAGE on the sequence")
            check(failure { noseq.run(insert) } == "ERROR: permission denied for sequence orders_id_seq", "$v: the insert should fail without USAGE on the sequence")
            noseq.rollback()
            check(failure { noseq.run("insert into audit_log (message) values ('probe')") } == null, "$v: an insert with an identity column should need no sequence privilege")
            noseq.rollback()
        }
        user("readonly").use { readonly ->
            check(readonly.single("show transaction_read_only") == "on", "$v: readonly should have transaction_read_only on")
            check(failure { readonly.single("explain $insert") } == null, "$v: EXPLAIN of an insert should pass in a read-only transaction")
            check(failure { readonly.run(insert) } == "ERROR: cannot execute INSERT in a read-only transaction", "$v: the insert should fail in a read-only transaction")
        }
        admin(version, "probes").use { admin ->
            // A rolled-back insert uses up the value of the sequence, and a deferred foreign key is checked at commit only.
            admin.autoCommit = false
            val before = admin.single("select nextval('orders_id_seq')")!!.toLong()
            admin.commit()
            admin.run(insert)
            admin.rollback()
            val after = admin.single("select nextval('orders_id_seq')")!!.toLong()
            admin.commit()
            check(after == before + 2, "$v: a rolled-back insert should use up a value of the sequence: $before, then $after")
            check(admin.single("select count(*) from orders") == "0", "$v: the rolled-back insert should leave no row")
            check(failure { admin.run("insert into lines (order_id) values (999)") } == null, "$v: an insert with a deferred foreign key should pass before the commit")
            admin.rollback()
            admin.run("insert into lines (order_id) values (999)")
            check(failure { admin.commit() }?.contains("violates foreign key constraint \"lines_order_id_fkey\"") == true, "$v: the commit should check the deferred foreign key")
            admin.rollback()
            admin.autoCommit = true
        }
        // A lock: EXPLAIN waits until it is released, unless lock_timeout is set.
        admin(version, "probes").use { holder ->
            holder.autoCommit = false
            holder.run("lock table orders in access exclusive mode")
            val release = Thread { Thread.sleep(4000); holder.rollback() }.apply { start() }
            user("app").use { app ->
                app.autoCommit = false
                var start = System.nanoTime()
                check(failure { app.run("set local lock_timeout = '1s'", "explain select id from orders") } == "ERROR: canceling statement due to lock timeout", "$v: lock_timeout should stop EXPLAIN")
                val bounded = (System.nanoTime() - start) / 1_000_000
                check(bounded in 900..2500, "$v: with lock_timeout 1s, EXPLAIN should wait about 1 s, waited $bounded ms")
                app.rollback()
                start = System.nanoTime()
                check(failure { app.run("explain select id from orders") } == null, "$v: without lock_timeout, EXPLAIN should wait for the lock")
                val waited = (System.nanoTime() - start) / 1_000_000
                check(waited >= 2500, "$v: without lock_timeout, EXPLAIN should wait until the lock is released, waited $waited ms")
                app.rollback()
            }
            release.join()
        }
    }
}

/** The checks wrote nothing: no row, and no value taken from a sequence. */
fun nothingWritten() {
    for (version in ports.keys) {
        for (database in listOf("shop", "shop_renamed", "shop_required")) {
            admin(version, database).use { admin ->
                for (table in listOf("orders", "audit_log", "products")) {
                    check(admin.single("select count(*) from $table") == "0", "PostgreSQL $version, $database: $table should have no rows")
                }
                for (sequence in listOf("orders_id_seq", "audit_log_id_seq", "products_id_seq")) {
                    check(admin.single("select is_called from $sequence") == "f", "PostgreSQL $version, $database: $sequence should be untouched")
                }
            }
        }
    }
}

// ---------------------------------------------------------------- the projects

data class Variant(val name: String, val boot: String, val kotlin: Boolean)

val variants = listOf(
    Variant("kotlin42", boot42, true),
    Variant("java42", boot42, false),
    Variant("kotlin35", boot35, true),
    Variant("java35", boot35, false),
).filter { variant -> System.getenv("VERIFY_VARIANTS")?.split(',')?.contains(variant.name) ?: true }

fun pom(variant: Variant): String {
    val dependencies = dependency("org.springframework.boot", "spring-boot-starter-data-jdbc") +
        dependency("org.postgresql", "postgresql", "runtime") +
        dependency("org.springframework.boot", "spring-boot-starter-test", "test") +
        dependency("org.jetbrains.kotlin", "kotlin-stdlib") + dependency("org.jetbrains.kotlin", "kotlin-reflect")
    return $$"""
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>@BOOT@</version><relativePath/></parent>
          <groupId>probe</groupId><artifactId>@NAME@</artifactId><version>1.0</version>
          <properties><java.version>21</java.version><kotlin.version>@KOTLIN@</kotlin.version></properties>
          <dependencies>
            @DEPENDENCIES@
          </dependencies>
          <build>
            <sourceDirectory>src/main/@LANGUAGE@</sourceDirectory>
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
        </project>
    """.trimIndent().plus("\n")
        .replace("@BOOT@", variant.boot).replace("@NAME@", variant.name).replace("@KOTLIN@", kotlinVersion)
        .replace("@DEPENDENCIES@", dependencies).replace("@LANGUAGE@", if (variant.kotlin) "kotlin" else "java")
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

/** The check of startup-check.md, in the package probe. */
fun startupCheck(variant: Variant): Pair<String, String> {
    val language = if (variant.kotlin) "kotlin" else "java"
    val source = block(read(referenceFile), if (variant.kotlin) "import org.slf4j" else "import java.sql", language)
    val file = "src/main/$language/probe/DatabaseStartupCheck.${if (variant.kotlin) "kt" else "java"}"
    return file to (if (variant.kotlin) "package probe\n\n" else "package probe;\n\n") + source
}

/** Runs the application once for each scenario, and writes what the log says to target/observations.txt. */
val harness = $$"""
    package probe

    import org.junit.jupiter.api.Test
    import org.junit.jupiter.api.extension.ExtendWith
    import org.springframework.boot.WebApplicationType
    import org.springframework.boot.autoconfigure.SpringBootApplication
    import org.springframework.boot.builder.SpringApplicationBuilder
    import org.springframework.boot.test.system.CapturedOutput
    import org.springframework.boot.test.system.OutputCaptureExtension
    import org.springframework.data.annotation.Id
    import org.springframework.data.relational.core.mapping.Table
    import org.springframework.data.repository.CrudRepository
    import org.springframework.data.repository.Repository
    import java.io.File
    import java.net.ServerSocket
    import java.sql.DriverManager

    @SpringBootApplication
    class ProbeApp

    @Table("orders")
    data class Order(@Id val id: Long?, val customer: String, val quantity: Int)

    interface OrderRepository : CrudRepository<Order, Long>

    /** A repository that only reads. */
    @Table("products")
    data class Product(@Id val id: Long?, val name: String)

    interface ProductRepository : Repository<Product, Long> {
        fun findAll(): List<Product>
    }

    @ExtendWith(OutputCaptureExtension::class)
    class ProbeTest {
        val server = "jdbc:postgresql://localhost:@PORT@"
        val old = "jdbc:postgresql://localhost:@PORT_OLD@"
        val base = listOf(
            "spring.datasource.url=$server/shop",
            "spring.datasource.username=app",
            "spring.datasource.password=app-secret",
            "logging.pattern.console=%-5level %logger{0} %msg | %ex{short}%n",
        )
        val observations = mutableListOf<String>()
        lateinit var output: CapturedOutput

        fun observe(name: String, value: Any?) {
            observations += "$name=$value"
        }

        fun user(name: String) = arrayOf("spring.datasource.username=$name", "spring.datasource.password=$name-secret")

        /** One argument for each property: a scenario replaces a property of base. */
        fun arguments(properties: Array<out String>): List<String> =
            (base + properties).associate { it.substringBefore('=') to it.substringAfter('=') }.map { (key, value) -> "--$key=$value" }

        /** Starts the application with these properties as arguments, which win over application.yaml. */
        fun run(name: String, vararg properties: String) {
            val before = output.all.length
            val start = System.nanoTime()
            try {
                SpringApplicationBuilder(ProbeApp::class.java).web(WebApplicationType.NONE).run(*arguments(properties).toTypedArray()).close()
            } catch (e: Exception) {
                observe("$name-startup", generateSequence<Throwable>(e) { it.cause }.last().message?.lineSequence()?.first())
            }
            observe("$name-ms", (System.nanoTime() - start) / 1_000_000)
            output.all.substring(before).lines().filter { "DatabaseStartupCheck " in it }.forEach { observe(name, it.take(400)) }
        }

        /** Runs a scenario that may never end, and notes whether it still waits after 20 seconds. */
        fun hangs(name: String, vararg properties: String) {
            val thread = Thread { run(name, *properties) }.apply { isDaemon = true }
            thread.start()
            thread.join(20_000)
            observe("$name-waiting", thread.isAlive)
        }

        @Test
        fun scenarios(output: CapturedOutput) {
            this.output = output
            try {
                all()
            } finally {
                File("target/observations.txt").writeText(observations.joinToString("\n", postfix = "\n"))
            }
        }

        fun all() {
            run("good")
            run("member", *user("member"))
            run("reader", *user("reader"))
            run("noseq", *user("noseq"))
            run("readonly", *user("readonly"))
            run("renamed", "spring.datasource.url=$server/shop_renamed")
            run("required", "spring.datasource.url=$server/shop_required")
            DriverManager.getConnection("$server/shop", "postgres", "admin").use { admin ->
                admin.autoCommit = false
                admin.createStatement().use { it.execute("lock table orders in access exclusive mode") }
                run("locked")
                admin.rollback()
            }
            run("password", "spring.datasource.password=wrong")
            run("down", "spring.datasource.url=jdbc:postgresql://localhost:1/shop")
            // Without spring.data.jdbc.dialect, Spring Data JDBC asks the database for its dialect while the context starts.
            run("down-nodialect", "spring.datasource.url=jdbc:postgresql://localhost:1/shop", "spring.config.location=optional:classpath:/none.yaml")
            ServerSocket(0).use { hole ->
                Thread { runCatching { while (true) hole.accept() } }.apply { isDaemon = true }.start()
                val silent = "spring.datasource.url=jdbc:postgresql://localhost:${hole.localPort}/shop"
                run("silent", silent)
                // Without loginTimeout, the driver waits for ever, whatever the connection timeout of the pool.
                if (@SLOW@) hangs("silent-nologin", silent, "spring.datasource.hikari.data-source-properties.loginTimeout=0")
            }
            run("old", "spring.datasource.url=$old/shop")
            run("old-required", "spring.datasource.url=$old/shop_required", *user("noseq"))
        }
    }
""".trimIndent() + "\n"

fun project(variant: Variant): Path {
    val dir = work.resolve(variant.name)
    val files = mapOf(
        startupCheck(variant),
        "pom.xml" to pom(variant),
        "src/main/resources/application.yaml" to block(read(referenceFile), "spring:", "yaml"),
        "src/test/kotlin/probe/ProbeTest.kt" to harness.replace("@PORT@", "${ports.getValue(postgresNew)}").replace("@PORT_OLD@", "${ports.getValue(postgresOld)}")
            .replace("@SLOW@", "${variant == variants.first()}"),
    )
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun probes() {
    for (variant in variants) {
        val dir = project(variant)
        val result = exec(dir, mvn("test"))
        val file = dir.resolve("target/observations.txt")
        if (!passed(report(dir, "ProbeTest", "probe")) || !file.exists()) {
            check(false, "The probe ${variant.name} should run:\n${report(dir, "ProbeTest", "probe").ifEmpty { result.tail() }.take(3000)}")
            continue
        }
        val observed = javaLines(read(file)).map { it.substringBefore('=') to it.substringAfter('=') }.groupBy({ it.first }, { it.second })
        expectations(variant, observed)
    }
}

fun expectations(variant: Variant, observed: Map<String, List<String>>) {
    val v = variant.name
    fun lines(scenario: String) = observed[scenario].orEmpty()
    fun has(scenario: String, vararg parts: String) =
        check(lines(scenario).any { line -> parts.all { it in line } }, "$v, $scenario: the log should have a line with ${parts.toList()}, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun hasNot(scenario: String, part: String) =
        check(lines(scenario).none { part in it }, "$v, $scenario: the log should have no $part, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun ms(scenario: String) = observed["$scenario-ms"]?.firstOrNull()?.toLong() ?: -1

    val failedStartups = observed.filterKeys { it.endsWith("-startup") }
    check(failedStartups.keys == setOf("down-nodialect-startup"), "$v: the application should start in every scenario with application.yaml: $failedStartups")
    // Without spring.data.jdbc.dialect, a database that does not answer stops the startup of Spring Data JDBC.
    check(observed["down-nodialect-startup"]?.firstOrNull()?.startsWith("Connection refused") == true, "$v: without the dialect, the startup should fail on the connection: ${observed["down-nodialect-startup"]}")
    hasNot("down-nodialect", "Startup check")

    val all = listOf("writable", "insert audit entry", "count orders of a customer", "select Order", "insert Order", "update Order", "delete Order",
        "select Product", "sequences of orders", "required columns of orders", "sequences of audit_log", "required columns of audit_log")
    for (scenario in listOf("good", "member", "old")) {
        has(scenario, "Startup check OK: connection as ${if (scenario == "member") "member" else "app"} on shop")
        for (ok in all) has(scenario, "Startup check OK: $ok")
        hasNot(scenario, "FAILED")
        // A repository that only reads gets no insert, update or delete.
        hasNot(scenario, "insert Product")
        hasNot(scenario, "delete Product")
    }

    has("reader", "FAILED: insert audit entry: ERROR: permission denied for table audit_log")
    for (write in listOf("insert", "update", "delete")) has("reader", "FAILED: $write Order: ERROR: permission denied for table orders")
    has("reader", "OK: select Order")
    has("reader", "OK: count orders of a customer")
    has("reader", "FAILED: sequences of orders: no USAGE on [public.orders_id_seq]")

    // EXPLAIN passes without USAGE on the sequence; an identity column needs none.
    has("noseq", "OK: insert Order")
    has("noseq", "FAILED: sequences of orders: no USAGE on [public.orders_id_seq]")
    has("noseq", "OK: sequences of audit_log")
    has("noseq", "OK: insert audit entry")

    // EXPLAIN passes for a read-only user; only transaction_read_only shows it.
    has("readonly", "FAILED: writable: transaction_read_only is on")
    has("readonly", "OK: insert Order")

    has("renamed", "FAILED: select Order: ERROR: column \"quantity\" does not exist")
    has("renamed", "FAILED: insert Order: ERROR: column \"quantity\" of relation \"orders\" does not exist")
    has("renamed", "OK: count orders of a customer")

    has("required", "FAILED: required columns of orders: the insert leaves out [channel], which have no default")
    has("required", "OK: insert Order")
    has("old-required", "FAILED: required columns of orders: the insert leaves out [channel], which have no default")
    has("old-required", "FAILED: sequences of orders: no USAGE on [public.orders_id_seq]")

    has("locked", "FAILED: select Order: ERROR: canceling statement due to lock timeout")
    has("locked", "FAILED: count orders of a customer: ERROR: canceling statement due to lock timeout")
    has("locked", "OK: insert audit entry")
    check(ms("locked") in 9_000..16_000, "$v: 5 statements on a locked table should wait about 2 s each, took ${ms("locked")} ms")

    has("password", "FAILED: connection", "password authentication failed for user \"app\"")
    hasNot("password", "writable")
    has("down", "FAILED: connection", "Connection to localhost:1 refused")
    check(ms("down") < 5_000, "$v: a closed port should fail at once, took ${ms("down")} ms")
    has("silent", "FAILED: connection: Connection attempt timed out.")
    check(ms("silent") in 5_000..9_000, "$v: with loginTimeout 5, a server that does not answer should hold the startup about 5 s, took ${ms("silent")} ms")
    if (variant == variants.first()) {
        check(observed["silent-nologin-waiting"]?.firstOrNull() == "true", "$v: without loginTimeout, the startup should still wait after 20 s: ${observed["silent-nologin-waiting"]}")
    }
}

// ---------------------------------------------------------------- the texts of the skill

fun texts() {
    val text = flat(read(skillFile))
    for (part in listOf(
        "**A rolled-back insert is no dry run:** it uses up a value of the sequence, and a deferred foreign key is checked only at the commit",
        "**And `has_table_privilege(user, 'orders', 'SELECT,INSERT')` is true when the user has either one.**",
        "`EXPLAIN` without `ANALYZE` plans an `insert`, `update` or `delete` without running it, even in a read-only transaction.",
        "Without `lock_timeout`, `EXPLAIN` waits as long as a migration holds a lock on the table.",
        "`password authentication failed for user \"app\"`", "`permission denied for table orders`", "`column \"quantity\" does not exist`",
        "`canceling statement due to lock timeout`", "`no USAGE on [public.orders_id_seq]`", "`transaction_read_only is on`",
        "`the insert leaves out [channel], which have no default`", "An identity column needs no grant",
        "`getTablePrivileges` of JDBC, and `information_schema.table_privileges`, list the role that has the grant, not its members.",
        "Without `loginTimeout`, a server that accepts the connection and does not answer holds the startup for ever: Hikari's `connection-timeout` does not bound the first connection.",
        "so a database that does not answer stops the startup with `Connection refused`, before any check.",
        "`Connection attempt timed out.` after `loginTimeout`", "Hikari's `connection-timeout` is in milliseconds: `5s` does not bind, and the application does not start.",
    )) {
        check(part in text, "SKILL.md should say $part")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(skill).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val status = try {
            send(url.substringBefore('#')).statusCode()
        } catch (e: IOException) {
            -1
        }
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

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

fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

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

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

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

fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(central, path)
    val expected = read(download(central, "$path.sha512")).trim().split(Regex("\\s+"))[0]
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
    if (Files.exists(home)) home.toFile().deleteRecursively()
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(repositoryUrl: String, path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(repositoryUrl + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}


if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-jdbc-dry-run")
if (System.getenv("VERIFY_SKIP_VERSIONS") == null) versions()
texts()
try {
    startServers()
    setUp()
    traps()
    probes()
    nothingWritten()
} finally {
    stopServers()
}
if (System.getenv("VERIFY_SKIP_VERSIONS") == null) links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
