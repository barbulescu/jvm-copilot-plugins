#!/usr/bin/env kotlin
/*
 * Checks the flyway plugin. Run from the repository root with JDK 25 and Docker, or Podman:
 * kotlin tests/flyway/VerifyFlyway.main.kts
 *
 * It compares the versions in the skills with Maven Central and the Spring Boot BOMs, and reads the Flyway property and
 * starter of Spring Boot. It starts one PostgreSQL 17 container with the docker or podman command, and runs against it a
 * probe for each pitfall with the Java API of Flyway 8 to 13, the examples of patterns.md on Spring Boot 3.5 and 4.2 and
 * with the Maven and Gradle plugins, and the baseline of baseline.md with pg_dump in the container. It reads the release
 * notes of PostgreSQL for \restrict and checks every link. Everything is cached in $TMPDIR/verify-flyway, with its own
 * local Maven repository and Gradle home, so ~/.m2 and ~/.gradle stay as they are. The container is stopped at the end.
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

val code: Path = Path.of("plugins/flyway/skills/flyway-code")
val legacy: Path = Path.of("plugins/flyway/skills/flyway-legacy")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val legacyFile: Path = legacy.resolve("SKILL.md")
val baselineFile: Path = legacy.resolve("references/baseline.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-flyway")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val flyway = "13.15.0"
val flywayBoot42 = "12.11.0"
val flywayBoot35 = "11.7.2"
val flyway9 = "9.22.3"
val flyway8 = "8.5.13"
val flyway10 = "10.0.0"
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val postgresDriver = "42.7.15"
val junit = "6.1.3"
val image = "docker.io/library/postgres:17-alpine"
val gradleVersion = "9.9.4"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- the database

lateinit var engine: String
/** Empty until the container runs: Kotlin 2.5 scripts fail on ::container.isInitialized of a top-level lateinit var. */
var container = ""
var port = 0

fun startDatabase() {
    engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
        ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
    val run = exec(work, listOf(engine, "run", "--rm", "-d", "-e", "POSTGRES_USER=shop", "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop", "-p", "127.0.0.1::5432", image))
    container = javaLines(run.output).last().trim()
    check(run.exit == 0, "The container should start: ${run.tail()}")
    port = javaLines(exec(work, listOf(engine, "port", container, "5432")).output).first { ':' in it }.substringAfterLast(':').trim().toInt()
    repeat(60) {
        if (psql("shop", "select 1").exit == 0) return
        Thread.sleep(1000)
    }
    throw IllegalStateException("PostgreSQL did not start")
}

fun stopDatabase() {
    if (container.isNotEmpty()) exec(work, listOf(engine, "stop", container))
}

fun psql(db: String, sql: String): Result = exec(work, listOf(engine, "exec", container, "psql", "-h", "127.0.0.1", "-U", "shop", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql))

fun inContainer(script: String): Result = exec(work, listOf(engine, "exec", container, "sh", "-c", script))

var databases = 0

/** A new empty database, and its JDBC URL. */
fun database(prefix: String): Pair<String, String> {
    val name = "${prefix.replace(Regex("\\W"), "_")}_${++databases}"
    check(psql("shop", "create database $name").exit == 0, "The database $name should be created")
    return name to "jdbc:postgresql://127.0.0.1:$port/$name"
}

fun history(db: String): List<String> = javaLines(psql(db, "select coalesce(version, '') || ' ' || description || ' ' || type from flyway_schema_history order by installed_rank").output)

// ---------------------------------------------------------------- versions

fun classVersion(jar: Path, entry: String): Int = ZipFile(jar.toFile()).use { zip ->
    zip.getInputStream(zip.getEntry(entry)).use { val b = it.readNBytes(8); ((b[6].toInt() and 0xff) shl 8) or (b[7].toInt() and 0xff) }
}

fun bootPom(version: String) = read(download("org/springframework/boot/spring-boot-dependencies/$version/spring-boot-dependencies-$version.pom"))

fun managed(boot: String, name: String): String = Regex("<$name\\.version>([^<]+)</$name\\.version>").find(bootPom(boot))?.groupValues?.get(1) ?: "none"

fun versions() {
    val all = versionsOf("org/flywaydb/flyway-core")
    val newest = newest(all, "")
    if (compare(newest, flyway) > 0) notes += "Maven Central has Flyway $newest, the skills name $flyway"
    check(newest(all, "9.") == flyway9 && newest(all, "8.") == flyway8, "The last Flyway 9 and 8 should be $flyway9 and $flyway8")
    val table = read(codeFile)
    for ((version, java, boot) in listOf(Triple(flyway, 17, "Newest"), Triple(flywayBoot42, 17, "4.2"), Triple(flywayBoot35, 17, "3.5"), Triple(flyway9, 8, "The last for Java 8 and 11"), Triple(flyway8, 8, "2.7"))) {
        check(classVersion(download("org/flywaydb/flyway-core/$version/flyway-core-$version.jar"), "org/flywaydb/core/Flyway.class") == 44 + java, "Flyway $version should need Java $java")
        check("| $version | $java | $boot" in table, "The version table should have Flyway $version, Java $java, $boot")
    }
    check(classVersion(download("org/flywaydb/flyway-core/$flyway10/flyway-core-$flyway10.jar"), "org/flywaydb/core/Flyway.class") == 61, "Flyway 10 should need Java 17")
    check(managed(boots.getValue("4.2"), "flyway") == flywayBoot42 && managed(boots.getValue("3.5"), "flyway") == flywayBoot35 && managed("2.7.18", "flyway") == flyway8, "Spring Boot 4.2, 3.5 and 2.7 should manage Flyway $flywayBoot42, $flywayBoot35 and $flyway8")
    check(managed("3.0.0", "flyway").startsWith("9.") && managed("3.2.12", "flyway") == flyway9 && managed("3.3.0", "flyway").startsWith("10."), "Flyway 9 should come with Spring Boot 3.0 and Flyway 10 with 3.3")
    val upgrade = read(legacyFile)
    check("| Flyway 8 → 9 (Spring Boot 2.7 → 3.0) |" in upgrade && "| Flyway 9 → 10 (Spring Boot 3.2 → 3.3) |" in upgrade, "The upgrade table should name the Spring Boot versions of each Flyway step")
    check(managed(boots.getValue("4.2"), "postgresql") == postgresDriver, "Spring Boot 4.2 should manage the PostgreSQL driver $postgresDriver")
    for (module in listOf("flyway-database-postgresql", "flyway-mysql", "flyway-sqlserver")) {
        check(module in table && versionsOf("org/flywaydb/$module").contains(flyway), "The module $module should exist for Flyway $flyway")
    }

    // The review table follows the PostgreSQL documentation
    val alter = flat(get("https://www.postgresql.org/docs/current/sql-altertable.html").replace(Regex("<[^>]*>"), ""))
    check("if a valid CHECK constraint exists (and is not dropped in the same command) which proves no NULL can exist, then the table scan is skipped" in alter, "The PostgreSQL documentation should say that a valid CHECK constraint skips the scan of SET NOT NULL")
    check("locks out writes (but not reads) on the table until it's done" in flat(get("https://www.postgresql.org/docs/current/sql-createindex.html").replace(Regex("<[^>]*>"), "")), "The PostgreSQL documentation should say that CREATE INDEX locks out writes")
    check("first add `check (... is not null) not valid`, then `validate constraint`, then `set not null`, which skips the scan" in table && "Blocks writes, not reads, until it is built" in table, "The review table should follow the PostgreSQL documentation")

    val property = "\"spring.flyway.postgresql.transactional-lock\""
    fun metadata(artifact: String, boot: String) = entryText(download("org/springframework/boot/$artifact/$boot/$artifact-$boot.jar"), "META-INF/spring-configuration-metadata.json")
    check(property in metadata("spring-boot-autoconfigure", boots.getValue("3.5")) && property in metadata("spring-boot-flyway", boots.getValue("4.2")), "Spring Boot 3.5 and 4.2 should have $property")
    val starter = read(download("org/springframework/boot/spring-boot-starter-flyway/${boots.getValue("4.2")}/spring-boot-starter-flyway-${boots.getValue("4.2")}.pom"))
    val module = read(download("org/springframework/boot/spring-boot-flyway/${boots.getValue("4.2")}/spring-boot-flyway-${boots.getValue("4.2")}.pom"))
    check("<artifactId>spring-boot-flyway</artifactId>" in starter && "<artifactId>flyway-core</artifactId>" in module && "flyway-database-postgresql" !in starter + module, "The Flyway starter of Spring Boot 4.2 should bring flyway-core but not the PostgreSQL module")

    // pg_dump writes \restrict from 17.6, 16.10, 15.14, 14.19 and 13.22
    for (release in listOf("17.6", "16.10", "15.14", "14.19", "13.22")) check("\\restrict</code>" in get("https://www.postgresql.org/docs/release/$release/"), "The release notes of PostgreSQL $release should name \\restrict")
    check("\\restrict</code>" !in get("https://www.postgresql.org/docs/release/17.5/"), "PostgreSQL 17.5 should not have \\restrict yet")
    check("pg_dump 17.6, 16.10, 15.14, 14.19 and 13.22 and newer" in flat(upgrade), "flyway-legacy should name the pg_dump versions with \\restrict")
}

// ---------------------------------------------------------------- the Java API

fun probePom(version: String, module: Boolean) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>probe</artifactId>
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
    <dependency><groupId>org.flywaydb</groupId><artifactId>flyway-core</artifactId><version>$version</version><scope>test</scope></dependency>
    ${if (module) "<dependency><groupId>org.flywaydb</groupId><artifactId>flyway-database-postgresql</artifactId><version>$version</version><scope>test</scope></dependency>" else ""}
    <dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId><version>$postgresDriver</version><scope>test</scope></dependency>
  </dependencies>
  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version>
    <configuration><forkedProcessTimeoutInSeconds>300</forkedProcessTimeoutInSeconds></configuration></plugin></plugins></build>
</project>
""".trimStart()

/** The probes: each prints PROBE name: result. Every connection sets a lock timeout, so that nothing waits forever. */
fun probeTest(url: String) = $$"""
package com.acme.probe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FlywayProbesTest {
    static final String URL = "$$url";
    Path dir;

    @BeforeEach
    void reset() throws Exception {
        try (Connection c = connection()) {
            c.createStatement().execute("drop schema public cascade; create schema public");
        }
        dir = Files.createTempDirectory("migrations");
    }

    Connection connection() throws Exception {
        return DriverManager.getConnection(URL, "shop", "secret");
    }

    void write(String name, String sql) throws Exception {
        Files.writeString(dir.resolve(name), sql);
    }

    FluentConfiguration config() {
        return Flyway.configure().dataSource(URL, "shop", "secret").locations("filesystem:" + dir).initSql("set lock_timeout = '5s'");
    }

    FluentConfiguration sessionLock() {
        FluentConfiguration configuration = config();
        configuration.getPluginRegister().getPlugin(org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        return configuration;
    }

    static void probe(String name, Object result) {
        System.out.println("PROBE " + name + ": " + String.valueOf(result).replace('\n', ' '));
    }

    static String attempt(Runnable action) {
        try {
            action.run();
            return "OK";
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    List<String> history() throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection c = connection(); ResultSet r = c.createStatement().executeQuery("select coalesce(version, ''), description, type from flyway_schema_history order by installed_rank")) {
            while (r.next()) rows.add(r.getString(1) + " " + r.getString(2) + " " + r.getString(3));
        }
        return rows;
    }

    boolean table(String name) throws Exception {
        try (Connection c = connection(); ResultSet r = c.getMetaData().getTables(null, "public", name, null)) {
            return r.next();
        }
    }

    @Test
    void checksum() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        config().load().migrate();
        write("V1__create_orders.sql", "create table orders (id bigint primary key, total numeric);");
        probe("checksum validate", attempt(() -> config().load().validate()));
        probe("checksum migrate", attempt(() -> config().load().migrate()));
        config().load().repair();
        probe("checksum after repair", attempt(() -> config().load().validate()));
    }

    @Test
    void clean() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        config().load().migrate();
        probe("clean default", attempt(() -> config().load().clean()));
        probe("clean enabled", attempt(() -> config().cleanDisabled(false).load().clean()));
    }

    @Test
    void outOfOrder() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        write("V3__create_lines.sql", "create table lines (id bigint primary key);");
        config().load().migrate();
        write("V2__create_customers.sql", "create table customers (id bigint primary key);");
        probe("out of order migrate", attempt(() -> config().load().migrate()));
        probe("out of order with outOfOrder", attempt(() -> config().outOfOrder(true).load().migrate()));
        probe("out of order table", table("customers"));
    }

    @Test
    void duplicate() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        write("V1__create_customers.sql", "create table customers (id bigint primary key);");
        probe("duplicate", attempt(() -> config().load().migrate()));
    }

    @Test
    void nonEmpty() throws Exception {
        try (Connection c = connection()) {
            c.createStatement().execute("create table legacy (id bigint primary key)");
        }
        write("V1__add_orders.sql", "create table orders (id bigint primary key);");
        probe("non-empty", attempt(() -> config().load().migrate()));
        probe("baseline on migrate", attempt(() -> config().baselineOnMigrate(true).load().migrate()));
        probe("baseline history", history());
        probe("baseline V1 table", table("orders"));
    }

    @Test
    void concurrently() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key, customer bigint);");
        write("V2__index.sql", "create index concurrently orders_customer on orders (customer);");
        probe("concurrently default", attempt(() -> config().load().migrate()));
        reset();
        write("V1__create_orders.sql", "create table orders (id bigint primary key, customer bigint);");
        write("V2__index.sql", "create index concurrently orders_customer on orders (customer);");
        probe("concurrently session lock", attempt(() -> sessionLock().load().migrate()));
        reset();
        write("V1__create_orders.sql", "create table orders (id bigint primary key, customer bigint);\ncreate index concurrently orders_customer on orders (customer);");
        probe("concurrently mixed", attempt(() -> sessionLock().load().migrate()));
        reset();
        write("V1__create_orders.sql", "create table orders (id bigint primary key, customer bigint);");
        write("V2__index.sql", "create index concurrently orders_customer on orders (customer);");
        probe("concurrently map", attempt(() -> config().configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load().migrate()));
    }

    @Test
    void failed() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        write("V2__broken.sql", "create table customers (id bigint primary key);\ncreate table broken (id bigint primary key, oops);");
        probe("failed migrate", attempt(() -> config().load().migrate()));
        probe("failed history", history());
        probe("failed customers table", table("customers"));
    }

    @Test
    void undo() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key);");
        config().load().migrate();
        probe("undo", attempt(() -> config().load().undo()));
    }

    @Test
    void repeatable() throws Exception {
        write("V1__create_orders.sql", "create table orders (id bigint primary key, total numeric);");
        write("V1_1__create_lines.sql", "create table lines (id bigint primary key);");
        write("V2__create_customers.sql", "create table customers (id bigint primary key);");
        write("R__totals.sql", "create or replace view totals as select count(*) as orders from orders;");
        config().load().migrate();
        write("R__totals.sql", "create or replace view totals as select count(*) as orders, sum(total) as total from orders;");
        config().load().migrate();
        probe("repeatable history", history());
    }
}
"""

fun probes(version: String): Map<String, String> {
    val (_, url) = database("api_$version")
    val dir = project("api-$version", mapOf("pom.xml" to probePom(version, true), "src/test/java/com/acme/probe/FlywayProbesTest.java" to probeTest(url)))
    val result = exec(dir, mvn("test"))
    check(result.exit == 0, "Flyway $version: the probes should run: ${result.tail()}")
    return Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2] }
}

fun api() {
    val tokens = mapOf(flywayBoot35 to "Flyway 11", flywayBoot42 to "Flyway 12", flyway to "Flyway 13")
    for ((version, token) in tokens) {
        val p = probes(version)
        fun expect(name: String, text: String, row: String) {
            check(text in (p[name] ?: "missing"), "Flyway $version, $name: expected $text, got ${p[name]}")
            testedOn(row, token)
        }
        expect("checksum validate", "Migration checksum mismatch for migration version 1", "| A migration changed after it ran |")
        expect("checksum migrate", "Migration checksum mismatch for migration version 1", "| A migration changed after it ran |")
        expect("checksum after repair", "OK", "| A migration changed after it ran |")
        expect("clean default", "Unable to execute clean as it has been disabled with the 'flyway.cleanDisabled' property.", "| `clean` |")
        expect("clean enabled", "OK", "| `clean` |")
        expect("out of order migrate", "Detected resolved migration not applied to database: 2", "| A new migration with a version below the newest applied one |")
        expect("out of order table", "true", "| A new migration with a version below the newest applied one |")
        expect("duplicate", "Found more than one migration with version 1", "| Two migrations with the same version |")
        expect("non-empty", "Found non-empty schema(s) \"public\" but no schema history table.", "| An existing schema without `flyway_schema_history` |")
        expect("baseline history", "[1 << Flyway Baseline >> BASELINE]", "| `baselineOnMigrate` with a first migration `V1` |")
        expect("baseline V1 table", "false", "| `baselineOnMigrate` with a first migration `V1` |")
        expect("concurrently default", "canceling statement due to lock timeout", "| `create index concurrently` with the default settings |")
        expect("concurrently session lock", "OK", "| `create index concurrently` with the default settings |")
        expect("concurrently mixed", "Detected both transactional and non-transactional statements within the same migration (even though mixed is false).", "| `create index concurrently` with other statements in one file |")
        expect("failed history", "[1 create orders SQL]", "| A failing statement in a migration on PostgreSQL |")
        expect("failed customers table", "false", "| A failing statement in a migration on PostgreSQL |")
        expect("undo", "Flyway Redgate Edition Required: undo is not supported by OSS Edition", "| `undo` |")
        if (version == flyway) {
            expect("concurrently map", "Configuring 'transactional' via this API requires 'jackson-databind' on the classpath.", "| `postgresql.transactional.lock` through `configuration(Map)` of the Java API |")
            check(p["repeatable history"] == "[1 create orders SQL, 1.1 create lines SQL, 2 create customers SQL,  totals SQL,  totals SQL]", "Flyway $version: V1_1 should run between V1 and V2, and R__ after them, again after a change: ${p["repeatable history"]}")
            testedOn("| A repeatable migration that changes |", token)
            testedOn("| Versions with an underscore |", token)
        }
    }

    // Without the database module, and the old default of clean
    val small = """
package com.acme.probe;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class SmallTest {
    @Test
    void probe() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("migrations");
        java.nio.file.Files.writeString(dir.resolve("V1__create_orders.sql"), "create table orders (id bigint primary key);");
        var flyway = Flyway.configure().dataSource(System.getProperty("db.url"), "shop", "secret").locations("filesystem:" + dir).load();
        System.out.println("PROBE migrate: " + attempt(flyway::migrate));
        System.out.println("PROBE clean: " + attempt(flyway::clean));
    }

    static String attempt(Runnable action) {
        try {
            action.run();
            return "OK";
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage().replace('\n', ' ');
        }
    }
}
"""
    fun smallRun(version: String, module: Boolean): String {
        val (_, url) = database("small_$version")
        val dir = project("small-$version-$module", mapOf("pom.xml" to probePom(version, module), "src/test/java/com/acme/probe/SmallTest.java" to small))
        return exec(dir, mvn("test", "-Ddb.url=$url", "-DargLine=-Ddb.url=$url")).output
    }
    for ((version, token) in listOf(flyway10 to "Flyway 10", flywayBoot35 to "Flyway 11", flywayBoot42 to "Flyway 12", flyway to "Flyway 13")) {
        val message = if (version == flyway10) "No database found to handle jdbc:postgresql:" else "No Flyway database plugin found to handle jdbc:postgresql:"
        check(message in smallRun(version, false), "Flyway $version without the PostgreSQL module should fail with: $message")
        testedOn("| Flyway 10 or newer without the database module, with a URL as in the Maven and Gradle plugins |", token)
    }
    val old8 = smallRun(flyway8, false)
    check("PROBE migrate: OK" in old8 && "PROBE clean: OK" in old8, "Flyway 8 should migrate and clean with the core alone")
    testedOn("| `clean` |", "Flyway 8")
    val old9 = smallRun(flyway9, false)
    check("PROBE migrate: OK" in old9 && Regex("PROBE clean: \\w+: Unable to execute clean as it has been disabled").containsMatchIn(old9), "Flyway 9 should migrate with the core alone and refuse clean")
    testedOn("| `clean` |", "Flyway 9")
}

// ---------------------------------------------------------------- Spring Boot

fun bootProject(name: String, line: String, dependencies: String, properties: String, migrations: Map<String, String>, javaMigration: String?): Path {
    val boot = boots.getValue(line)
    val (db, url) = database("boot_$name")
    val pom = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>21</java.version></properties>
  <dependencies>
    $dependencies
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId>
    <configuration><forkedProcessTimeoutInSeconds>300</forkedProcessTimeoutInSeconds></configuration></plugin></plugins></build>
</project>
""".trimStart()
    val application = "package com.acme.shop;\n\nimport org.springframework.boot.SpringApplication;\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ShopApplication {\n    public static void main(String[] args) {\n        SpringApplication.run(ShopApplication.class, args);\n    }\n}\n"
    val test = "package com.acme.shop;\n\nimport org.junit.jupiter.api.Test;\nimport org.springframework.beans.factory.annotation.Autowired;\nimport org.springframework.boot.test.context.SpringBootTest;\nimport org.springframework.jdbc.core.JdbcTemplate;\n\n@SpringBootTest\nclass MigrationTest {\n    @Autowired\n    JdbcTemplate jdbc;\n\n    @Test\n    void migrated() {\n        Integer tables = jdbc.queryForObject(\"select count(*) from information_schema.tables where table_name = 'flyway_schema_history'\", Integer.class);\n        System.out.println(\"PROBE history table: \" + tables);\n    }\n}\n"
    val files = mutableMapOf(
        "pom.xml" to pom,
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/test/java/com/acme/shop/MigrationTest.java" to test,
        "src/main/resources/application.properties" to "spring.datasource.url=$url\nspring.datasource.username=shop\nspring.datasource.password=secret\nspring.flyway.init-sqls=set lock_timeout = '5s'\n$properties",
    )
    for ((file, sql) in migrations) files["src/main/resources/db/migration/$file"] = sql
    if (javaMigration != null) files["src/main/java/com/acme/shop/migration/V3__Seed_orders.java"] = javaMigration
    val dir = project("boot-$name-$line", files)
    dir.resolve("database.txt").writeText(db)
    return dir
}

fun migrations(md: String): Map<String, String> = listOf("V1__create_orders.sql", "V2__index_orders_customer.sql", "R__order_totals.sql").associateWith { code(md, "-- flyway: $it", "sql") }

fun spring(line: String) {
    val md = read(patternsFile)
    val token = "Boot $line"
    val dependencies = code(md, if (line == "4.2") "<!-- flyway: boot 4 -->" else "<!-- flyway: boot 3 -->", "xml")
    val properties = code(md, "# flyway: properties", "properties").replace("spring.jpa.hibernate.ddl-auto=validate\n", "")
    val javaMigration = code(md, "// flyway: java migration", "java")

    // The example: all migrations, with the session lock
    val full = bootProject("full", line, dependencies, properties, migrations(md), javaMigration)
    val run = exec(full, mvn("test"))
    val db = read(full.resolve("database.txt"))
    check(run.exit == 0 && "Schema history table" in run.output, "Spring Boot $line: the example should start, and Flyway should log: ${run.tail()}")
    check(history(db) == listOf("1 create orders SQL", "2 index orders customer SQL", "3 Seed orders JDBC", " order totals SQL"), "Spring Boot $line: the history should be the one of the page: ${history(db)}")
    check(psql(db, "select count(*) from orders").output.trim() == "1", "Spring Boot $line: the Java migration should insert its row")
    testedOn("| `create index concurrently` with the default settings |", token)

    // Without the session lock, the index waits; the lock timeout ends it
    val waits = bootProject("default-lock", line, dependencies, "", migrations(md), null)
    val waited = exec(waits, mvn("test"))
    check(waited.exit != 0 && "canceling statement due to lock timeout" in waited.output, "Spring Boot $line: without transactional-lock=false, the index should wait for the lock: ${waited.tail()}")

    run {
        val withoutModule = dependencies.replace(Regex("<dependency>\\s*<groupId>org.flywaydb</groupId>\\s*<artifactId>flyway-database-postgresql</artifactId>\\s*</dependency>"), "")
        check(withoutModule != dependencies && "flyway" in withoutModule, "The Spring Boot $line block should have Flyway and the PostgreSQL module")
        val noModule = bootProject("no-module", line, withoutModule, properties, migrations(md), null)
        val failed = exec(noModule, mvn("test"))
        check(failed.exit != 0 && "Unsupported Database: PostgreSQL 17." in failed.output, "Spring Boot $line without the PostgreSQL module should fail to start: ${failed.tail()}")
        testedOn("| Spring Boot with `flyway-core` or `spring-boot-starter-flyway` but without the database module |", token)
    }
    if (line == "4.2") {
        val withoutStarter = "<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-jdbc</artifactId></dependency>\n<dependency><groupId>org.flywaydb</groupId><artifactId>flyway-core</artifactId></dependency>\n" +
            "<dependency><groupId>org.flywaydb</groupId><artifactId>flyway-database-postgresql</artifactId></dependency>\n<dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId><scope>runtime</scope></dependency>"
        val noStarter = bootProject("no-starter", line, withoutStarter, properties, migrations(md), null)
        val started = exec(noStarter, mvn("test"))
        check(started.exit == 0 && "PROBE history table: 0" in started.output && "Schema history table" !in started.output, "Spring Boot 4.2 without the Flyway starter should start without migrating and without a Flyway log line: ${started.tail()}")
        testedOn("| Spring Boot 4 with `flyway-core` but without `spring-boot-starter-flyway` |", token)
    }
}

// ---------------------------------------------------------------- the plugins

val pluginMigrations = listOf("V1__create_orders.sql", "V2__index_orders_customer.sql")

fun commandArguments(command: String, url: String): List<String> =
    command.replace("\\\n", " ").trim().split(Regex("\\s+")).drop(1).map { it.replace("jdbc:postgresql://localhost:5432/shop", url) }

fun mavenPlugin() {
    val md = read(patternsFile)
    val plugin = code(md, "<!-- flyway: maven plugin -->", "xml")
    val lock = code(md, "<!-- flyway: maven lock -->", "xml")
    val command = block(md, "./mvnw flyway:migrate", "bash")
    fun project(name: String, withLock: Boolean): Path {
        val pom = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n  <modelVersion>4.0.0</modelVersion>\n  <groupId>com.acme</groupId>\n  <artifactId>shop</artifactId>\n  <version>1.0</version>\n" +
            (if (withLock) "  <properties>\n$lock  </properties>\n" else "") + "  <build>\n    <plugins>\n$plugin    </plugins>\n  </build>\n</project>\n"
        return project(name, mapOf("pom.xml" to pom) + pluginMigrations.associate { "src/main/resources/db/migration/$it" to code(md, "-- flyway: $it", "sql") })
    }
    val (db, url) = database("maven")
    val ok = exec(project("maven-plugin", true), mvn(*commandArguments(command, url).toTypedArray(), "-Dflyway.initSql=set lock_timeout = '5s'"))
    check(ok.exit == 0 && history(db) == listOf("1 create orders SQL", "2 index orders customer SQL"), "The Maven plugin of the page should apply both migrations: ${ok.tail()}")
    val (_, url2) = database("maven_default")
    val waits = exec(project("maven-plugin-default", false), mvn(*commandArguments(command, url2).toTypedArray(), "-Dflyway.initSql=set lock_timeout = '5s'"))
    check(waits.exit != 0 && "canceling statement due to lock timeout" in waits.output, "The Maven plugin without the lock property should wait for the lock")
    testedOn("| `create index concurrently` with the default settings |", "Maven")
}

fun gradlePlugin() {
    val md = read(patternsFile)
    val build = code(md, "// flyway: gradle plugin", "kotlin")
    val lock = code(md, "# flyway: gradle lock", "properties")
    val command = block(md, "./gradlew flywayMigrate", "bash")
    fun project(name: String, withLock: Boolean): Path = project(name, mapOf("settings.gradle.kts" to "rootProject.name = \"shop\"\n", "build.gradle.kts" to build) +
        (if (withLock) mapOf("gradle.properties" to lock) else emptyMap()) + pluginMigrations.associate { "src/main/resources/db/migration/$it" to code(md, "-- flyway: $it", "sql") })
    val (db, url) = database("gradle")
    val ok = exec(project("gradle-plugin", true), gradle(*commandArguments(command, url).toTypedArray(), "-Pflyway.initSql=set lock_timeout = '5s'", "--warning-mode", "all"))
    check(ok.exit == 0 && history(db) == listOf("1 create orders SQL", "2 index orders customer SQL"), "The Gradle plugin of the page should apply both migrations: ${ok.tail()}")
    val warning = "The Project.getProperties method has been deprecated. This will fail with an error in Gradle 10."
    check(warning in ok.output, "The Gradle plugin should warn about Project.getProperties")
    testedOn("| The Flyway Gradle plugin 13.15 on Gradle 9.9 |", "Gradle")
    check(warning in flat(md), "patterns.md should quote the Gradle warning")
    val (_, url2) = database("gradle_default")
    val waits = exec(project("gradle-plugin-default", false), gradle(*commandArguments(command, url2).toTypedArray(), "-Pflyway.initSql=set lock_timeout = '5s'"))
    check(waits.exit != 0 && "55P03" in waits.output, "The Gradle plugin without gradle.properties should wait for the lock")
    testedOn("| `create index concurrently` with the default settings |", "Gradle")
}

// ---------------------------------------------------------------- the baseline

fun baseline() {
    val md = read(baselineFile)
    val patterns = read(patternsFile)
    val plugin = code(patterns, "<!-- flyway: maven plugin -->", "xml")
    check(psql("shop", code(md, "-- legacy: schema", "sql")).exit == 0, "The legacy schema should be created in shop")
    val dump = code(md, "# legacy: dump", "bash").replace("\\\n", " ")
    val raw = inContainer(dump.substringBefore("|").trim())
    check(javaLines(raw.output).count { it.startsWith("\\restrict ") || it.startsWith("\\unrestrict ") } == 2, "pg_dump 17 should write \\restrict and \\unrestrict")
    val filtered = inContainer(dump.substringBefore(" > ").trim())
    check(filtered.exit == 0 && "\\restrict" !in filtered.output && "CREATE TABLE public.orders" in filtered.output, "The dump command of the page should remove the two lines")
    val v2 = code(md, "-- legacy: V2__add_customer_email.sql", "sql")
    val pom = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n  <modelVersion>4.0.0</modelVersion>\n  <groupId>com.acme</groupId>\n  <artifactId>shop</artifactId>\n  <version>1.0</version>\n  <build>\n    <plugins>\n$plugin    </plugins>\n  </build>\n</project>\n"

    // The raw dump fails in Flyway
    val (rawDb, rawUrl) = database("raw")
    val rawProject = project("baseline-raw", mapOf("pom.xml" to pom, "src/main/resources/db/migration/V1__baseline.sql" to raw.output))
    val rawRun = exec(rawProject, mvn("flyway:migrate", "-Dflyway.url=$rawUrl", "-Dflyway.user=shop", "-Dflyway.password=secret"))
    check(rawRun.exit != 0 && "syntax error at or near \"\\\"" in rawRun.output, "Flyway should fail on \\restrict with a syntax error: ${rawRun.tail()}")
    check(psql(rawDb, "select count(*) from information_schema.tables where table_schema = 'public' and table_name = 'customers'").output.trim() == "0", "The raw dump should create nothing")

    // The filtered dump as V1, the change as V2
    val dir = project("baseline", mapOf("pom.xml" to pom, "src/main/resources/db/migration/V1__baseline.sql" to filtered.output, "src/main/resources/db/migration/V2__add_customer_email.sql" to v2))
    val migrate = block(md, "# legacy: migrate existing", "bash").lines().drop(1).joinToString("\n")
    fun run(db: String) = exec(dir, mvn(*commandArguments(migrate, "jdbc:postgresql://127.0.0.1:$port/$db").toTypedArray()))
    val existing = run("shop")
    check(existing.exit == 0 && history("shop") == listOf("1 << Flyway Baseline >> BASELINE", "2 add customer email SQL"), "The existing database should get the baseline row and V2: ${history("shop")} ${existing.tail()}")
    run("shop")
    check(history("shop").size == 2, "Running the command again should add nothing")
    check(psql("shop", "create database fresh").exit == 0, "The database fresh should be created")
    val fresh = run("fresh")
    check(fresh.exit == 0 && history("fresh") == listOf("1 baseline SQL", "2 add customer email SQL"), "The empty database should run both migrations: ${history("fresh")}")
    val compare = inContainer("cd /tmp && " + code(md, "# legacy: compare", "bash"))
    check(compare.exit == 0 && compare.output.isBlank(), "diff should print nothing: ${compare.output.take(2000)}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/flyway")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "pitfalls.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).joinToString(", ")}, not $last")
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

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

fun exec(dir: Path, command: List<String>): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["GRADLE_USER_HOME"] = gradleHome.toString()
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun entryText(jar: Path, entry: String): String = ZipFile(jar.toFile()).use { zip -> zip.getEntry(entry)?.let { String(zip.getInputStream(it).readAllBytes(), Charsets.ISO_8859_1) } ?: "" }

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

/** Downloads and unpacks Gradle, after checking its SHA-256. */
fun gradleDistribution(): Path {
    val home = cache.resolve("gradle-$gradleVersion")
    if (Files.exists(home.resolve("bin/gradle"))) return home
    val url = "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip"
    val file = cache.resolve("gradle-$gradleVersion-bin.zip")
    if (!Files.exists(file)) {
        val part = Files.createTempFile(cache, "download", ".part")
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part))
            if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
            if (sha("SHA-256", part) != get("$url.sha256").trim()) throw IOException("Wrong SHA-256 for $url")
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(part)
        }
    }
    return unzip(file, cache, "gradle-$gradleVersion")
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

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-flyway")
try {
    versions()
    startDatabase()
    api()
    for (line in boots.keys) spring(line)
    mavenPlugin()
    gradlePlugin()
    baseline()
} finally {
    stopDatabase()
}
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
