#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the spring-jdbc plugin. Run from the repository root with JDK 25 and a Docker environment (Docker,
 * or Podman with DOCKER_HOST set): kotlin tests/spring-jdbc/VerifyCoroutines.main.kts
 *
 * It builds a Kotlin application with Maven on Spring Boot 3.5 and 4.2 and tests it against PostgreSQL in a container:
 * @Transactional on suspend functions, statements on other threads inside a transaction, calls to other services inside
 * and outside a transaction with a pool of 2 connections, and a second DataSource with and without defaultCandidate. The
 * code blocks that start with "// coroutines: outside" and "// coroutines: second datasource" are built as they are. It
 * reads Bean.class of the last Spring Framework 6.1 and of 6.2.0 for defaultCandidate. Each row of the table must have
 * been probed, and its last cell must list where. The Kotlin 1.9 of Spring Boot 3.5 does not run on JDK 25: that build
 * needs JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. Everything is cached in $TMPDIR/verify-spring-jdbc, with its own
 * local Maven repository.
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

val page: Path = Path.of("plugins/spring-jdbc/skills/spring-jdbc-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-jdbc")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the page names. For a new version, change them here and in the page.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val testcontainers = "2.0.5"
val postgres = "postgres:17-alpine"
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe

val schema = """
create table if not exists item (id serial primary key, name text not null);
create table if not exists stock (id int primary key, qty int not null);
insert into stock (id, qty) values (1, 100) on conflict do nothing;
"""

fun application(outside: String, second: String) = $$"""
package probe

import com.zaxxer.hikari.HikariDataSource
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.jdbc.DataSourceBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootApplication
class ProbeApp

object States {
    val map = ConcurrentHashMap<String, String>()
}

@Service
class Items(private val jdbc: JdbcClient, private val tx: TransactionTemplate) {
    fun insert(name: String) = jdbc.sql("insert into item (name) values (?)").param(name).update()

    fun count(prefix: String) = jdbc.sql("select count(*) from item where name like ?").param("$prefix%").query(Long::class.java).single()

    private fun active() = TransactionSynchronizationManager.isActualTransactionActive()

    @Transactional
    suspend fun suspendFails(): String {
        val before = active()
        insert("suspend-1")
        delay(10)
        insert("suspend-2")
        States.map["suspend-active"] = "$before ${active()}"
        error("fail")
    }

    @Transactional
    fun blockingFails() {
        insert("blocking-1")
        insert("blocking-2")
        error("fail")
    }

    suspend fun templateFails() {
        withContext(Dispatchers.IO) {
            tx.execute {
                insert("template-1")
                insert("template-2")
                check(false) { "fail" }
            }
        }
    }

    @Transactional
    fun ioFails() {
        insert("io-1")
        runBlocking { withContext(Dispatchers.IO) { insert("io-2") } }
        error("fail")
    }

    @Transactional
    fun lockWait() {
        jdbc.sql("update stock set qty = qty - 1 where id = 1").update()
        runBlocking { withContext(Dispatchers.IO) { jdbc.sql("update stock set qty = qty - 1 where id = 1").update() } }
    }

    @Transactional
    fun callsInside(): String = runBlocking {
        insert("inside")
        coroutineScope {
            val price = async(Dispatchers.IO) { Remote.call() }
            val stock = async(Dispatchers.IO) { Remote.call() }
            price.await() + stock.await()
        }
        "ok"
    }
}

object Remote {
    fun call(): Int {
        Thread.sleep(1000)
        return 1
    }
}

data class Order(val sku: String)

@Component
class Pricing {
    fun price(sku: String) = Remote.call()
}

@Component
class Warehouse {
    fun reserve(sku: String) = Remote.call()
}

@Component
class OrderRows(private val items: Items) {
    fun insert(order: Order, price: Int, stock: Int): Long = items.insert("outside-${order.sku}-$price-$stock").toLong()
}

@Service
class Checkout(private val pricing: Pricing, private val warehouse: Warehouse, private val transactions: TransactionTemplate, private val orders: OrderRows) {
$$outside
}

$$second

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("probe.second", havingValue = "plain")
class PlainSecond {
    @Bean
    @ConfigurationProperties("app.datasource")
    fun secondDataSource(): HikariDataSource = DataSourceBuilder.create().type(HikariDataSource::class.java).build()
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("probe.second", havingValue = "docs")
class DocsSecond {
    @Qualifier("second")
    @Bean(defaultCandidate = false)
    @ConfigurationProperties("app.datasource")
    fun secondDataSource(): HikariDataSource = DataSourceBuilder.create().type(HikariDataSource::class.java).build()
}
"""

val probeTest = $$"""
package probe

import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.postgresql.PostgreSQLContainer

object Database {
    val postgres = PostgreSQLContainer("POSTGRES").apply { start() }

    fun register(registry: DynamicPropertyRegistry, secondUrl: String = "jdbc-url") {
        registry.add("spring.datasource.url") { postgres.jdbcUrl }
        registry.add("spring.datasource.username") { postgres.username }
        registry.add("spring.datasource.password") { postgres.password }
        registry.add("app.datasource.$secondUrl") { postgres.jdbcUrl + "&ApplicationName=second" }
        registry.add("app.datasource.username") { postgres.username }
        registry.add("app.datasource.password") { postgres.password }
        registry.add("app.reporting.datasource.jdbc-url") { postgres.jdbcUrl + "&ApplicationName=reporting" }
        registry.add("app.reporting.datasource.username") { postgres.username }
        registry.add("app.reporting.datasource.password") { postgres.password }
    }
}

fun observe(name: String, action: () -> Any?) {
    val start = System.nanoTime()
    val value = try {
        action().toString()
    } catch (e: Throwable) {
        var root: Throwable = e
        while (root.cause != null && root.cause !== root) root = root.cause!!
        "${e.javaClass.simpleName}/${root.javaClass.simpleName}: ${root.message}"
    }
    println("PROBE $name: ${value.replace('\n', ' ')} (${(System.nanoTime() - start) / 1_000_000} ms)")
}

fun parallel(action: suspend () -> String): List<String> = runBlocking {
    (1..4).map { async(Dispatchers.IO) { runCatching { action() }.getOrElse { e -> e.javaClass.simpleName + ": " + e.message } } }.awaitAll().sorted()
}

fun application(jdbc: JdbcClient): String = jdbc.sql("select current_setting('application_name')").query(String::class.java).single()

/** The DataSources, the database of JdbcClient, and the bean that the transaction manager uses. */
fun dataSources(name: String, context: ApplicationContext) {
    val beans = context.getBeansOfType(DataSource::class.java)
    observe("$name-datasources") { beans.keys.sorted() }
    observe("$name-jdbcclient") { application(context.getBean(JdbcClient::class.java)) }
    observe("$name-transactions") { beans.entries.first { it.value === (context.getBean(PlatformTransactionManager::class.java) as DataSourceTransactionManager).dataSource }.key }
}

@SpringBootTest(properties = ["spring.sql.init.mode=always", "spring.datasource.hikari.maximum-pool-size=2", "spring.datasource.hikari.connection-timeout=500", "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '2s'"])
class DefaultProbeTest {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) = Database.register(registry)
    }

    @Autowired
    lateinit var items: Items

    @Autowired
    lateinit var checkout: Checkout

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    @Qualifier("reporting")
    lateinit var reporting: DataSource

    @Test
    fun probes() {
        observe("suspend") { runBlocking { items.suspendFails() } }
        observe("suspend-rows") { items.count("suspend-") }
        observe("suspend-active") { States.map["suspend-active"] }
        observe("blocking") { runBlocking { withContext(Dispatchers.IO) { items.blockingFails() } } }
        observe("blocking-rows") { items.count("blocking-") }
        observe("template") { runBlocking { items.templateFails() } }
        observe("template-rows") { items.count("template-") }
        observe("io") { items.ioFails() }
        observe("io-rows") { items.count("io-") }
        observe("lock") { items.lockWait() }
        observe("inside") { parallel { items.callsInside() } }
        observe("outside") { parallel { checkout.placeOrder(Order("A1")).toString() } }
        dataSources("default", context)
        observe("default-reporting") { application(JdbcClient.create(reporting)) }
    }
}

@SpringBootTest(properties = ["probe.second=plain"])
class PlainProbeTest {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) = Database.register(registry)
    }

    @Autowired
    lateinit var context: ApplicationContext

    @Test
    fun probes() = dataSources("plain", context)
}

@SpringBootTest(properties = ["probe.second=docs"])
class DocsProbeTest {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) = Database.register(registry, "url")
    }

    @Autowired
    @Qualifier("second")
    lateinit var second: DataSource

    @Test
    fun probes() = observe("docs-second") { application(JdbcClient.create(second)) }
}
""".replace("POSTGRES", postgres)

fun dependency(group: String, artifact: String, scope: String = "compile") = "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>"

fun pom(line: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>demo</groupId>
  <artifactId>probe</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version>${if (line == "3.5") "<testcontainers.version>$testcontainers</testcontainers.version>" else ""}</properties>
  <dependencies>
    ${dependency("org.springframework.boot", "spring-boot-starter-jdbc")}
    ${dependency("org.postgresql", "postgresql", "runtime")}
    ${dependency("org.jetbrains.kotlin", "kotlin-reflect")}
    ${dependency("org.jetbrains.kotlin", "kotlin-stdlib")}
    ${dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")}
    ${dependency("org.springframework.boot", "spring-boot-starter-test", "test")}
    ${dependency("org.testcontainers", "testcontainers-postgresql", "test")}
  </dependencies>
  <build>
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <testSourceDirectory>src/test/kotlin</testSourceDirectory>
    <plugins>
      <plugin>
        <groupId>org.jetbrains.kotlin</groupId>
        <artifactId>kotlin-maven-plugin</artifactId>
        <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
        <executions>
          <execution><id>compile</id><goals><goal>compile</goal></goals></execution>
          <execution><id>test-compile</id><goals><goal>test-compile</goal></goals></execution>
        </executions>
        <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
      </plugin>
    </plugins>
  </build>
</project>
""".trimStart()

data class Run(val probes: Map<String, String>, val output: String) {
    /** The value without the time. */
    operator fun get(name: String): String = probes[name]?.substringBeforeLast(" (") ?: "missing"

    fun millis(name: String): Long = probes[name]?.let { Regex("\\((\\d+) ms\\)$").find(it)?.groupValues?.get(1)?.toLong() } ?: -1

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun run(line: String): Run {
    val md = read(page)
    val outside = code(md, "// coroutines: outside", "kotlin").prependIndent("    ")
    val second = code(md, "// coroutines: second datasource", "kotlin")
    val dir = project(
        "jdbc-$line",
        mapOf(
            "pom.xml" to pom(line),
            "src/main/kotlin/probe/ProbeApp.kt" to application(outside, second),
            "src/main/resources/schema.sql" to schema,
            "src/test/kotlin/probe/ProbeTest.kt" to probeTest,
        ),
    )
    val result = exec(dir, mvn("test"), if (line == "4.2") System.getProperty("java.home") else jdk21!!)
    val probes = Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }
    check(probes.size >= 20, "Boot $line: the probe did not run:\n${result.output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n")}")
    return Run(probes, result.output)
}

// ---------------------------------------------------------------- the rows

fun probe(line: String) {
    val boot = "Boot $line"
    val r = run(line)
    val failed = "IllegalStateException/IllegalStateException: fail"
    check(r["suspend"] == failed && r["suspend-rows"] == "2" && r["suspend-active"] == "false false", "$boot: @Transactional on a suspend function should run without a transaction and keep both rows: ${r["suspend"]}, ${r["suspend-rows"]}, ${r["suspend-active"]} ${r.tail()}")
    check(r["blocking"] == failed && r["blocking-rows"] == "0", "$boot: a @Transactional function without suspend in withContext(Dispatchers.IO) should roll back: ${r["blocking-rows"]}")
    check(r["template"] == failed && r["template-rows"] == "0", "$boot: TransactionTemplate in withContext(Dispatchers.IO) should roll back: ${r["template-rows"]}")
    testedOn("| `@Transactional` on a `suspend` function, with JDBC |", boot)

    check(r["io"] == failed && r["io-rows"] == "1", "$boot: the statement in withContext(Dispatchers.IO) should stay after the rollback: ${r["io-rows"]}")
    testedOn("| A statement in `withContext(Dispatchers.IO)` or `async` inside a `@Transactional` function |", boot)

    check(r["lock"].endsWith("canceling statement due to lock timeout   Where: while updating tuple (0,1) in relation \"stock\"") && r.millis("lock") in 1900..5000, "$boot: the statement should wait for the lock of its own transaction until lock_timeout: ${r.probes["lock"]}")
    testedOn("| Such a statement on a row that the transaction has changed |", boot)

    val refused = "CannotCreateTransactionException: Could not open JDBC Connection for transaction"
    check(r["inside"] == "[$refused, $refused, ok, ok]", "$boot: 2 of 4 requests with calls inside the transaction should get no connection: ${r["inside"]}")
    check(Regex("\\[\\d+, \\d+, \\d+, \\d+]").matches(r["outside"]) && r.millis("outside") in 900..1900, "$boot: with the calls before the transaction all 4 requests should pass in about one second: ${r.probes["outside"]}")
    testedOn("| Calls to other services inside a transaction, also in parallel |", boot)

    check(r["default-datasources"] == "[dataSource, reportingDataSource]" && r["default-jdbcclient"] == "PostgreSQL JDBC Driver" && r["default-transactions"] == "dataSource" && r["default-reporting"] == "reporting", "$boot: with defaultCandidate = false Spring Boot's DataSource should stay for JdbcClient and the transactions: ${r["default-datasources"]}, ${r["default-jdbcclient"]}, ${r["default-transactions"]}, ${r["default-reporting"]}")
    check(r["plain-datasources"] == "[reportingDataSource, secondDataSource]" && r["plain-jdbcclient"] == "second" && r["plain-transactions"] == "secondDataSource", "$boot: a second DataSource bean should replace Spring Boot's: ${r["plain-datasources"]}, ${r["plain-jdbcclient"]}, ${r["plain-transactions"]}")
    testedOn("| A second `DataSource` bean |", boot)

    check(r["docs-second"] == "IllegalArgumentException/IllegalArgumentException: dataSource or dataSourceClassName or jdbcUrl is required.", "$boot: app.datasource.url should fail at the first connection: ${r["docs-second"]}")
    testedOn("| `app.datasource.url` for a second `HikariDataSource`, as in the Spring Boot how-to |", boot)
}

/** defaultCandidate came with Spring Framework 6.2, which Spring Boot 3.4 brings. */
fun since() {
    val metadata = String(Files.readAllBytes(download("org/springframework/spring-context/maven-metadata.xml")))
    val last61 = Regex("<version>(6\\.1\\.\\d+)</version>").findAll(metadata).map { it.groupValues[1] }.maxBy { it.substringAfterLast('.').toInt() }
    fun has(version: String) = ZipFile(download("org/springframework/spring-context/$version/spring-context-$version.jar").toFile()).use { zip ->
        String(zip.getInputStream(zip.getEntry("org/springframework/context/annotation/Bean.class")).readAllBytes(), Charsets.ISO_8859_1).contains("defaultCandidate")
    }
    check(!has(last61) && has("6.2.0"), "defaultCandidate should be new in Spring Framework 6.2.0, not in $last61")
    val boot34 = String(Files.readAllBytes(download("org/springframework/boot/spring-boot-dependencies/3.4.0/spring-boot-dependencies-3.4.0.pom")))
    check("<spring-framework.version>6.2.0</spring-framework.version>" in boot34, "Spring Boot 3.4.0 should bring Spring Framework 6.2.0")
    check("(Spring Framework 6.2, Spring Boot 3.4 and later)" in read(page).replace(Regex("\\s+"), " "), "The page should name Spring Framework 6.2 and Spring Boot 3.4")
}

// ---------------------------------------------------------------- helpers

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(page).substringAfter("## Traps").lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 6, "The table should have 6 rows, not ${rows.size}")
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
work = Files.createTempDirectory("verify-spring-jdbc")
since()
for (line in boots.keys) probe(line)
compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
