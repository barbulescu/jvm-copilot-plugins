#!/usr/bin/env kotlin
/*
 * Checks the spring-boot plugin against the published Spring artifacts. Run from the repository root with JDK 21 or newer:
 * kotlin tests/spring-boot/VerifyVersions.main.kts
 *
 * It downloads POMs and JARs from Maven Central and keeps them in the temp directory. It only reads them and never runs
 * their code.
 *
 * - The version table in the upgrade skill matches the dependency management of each Spring Boot version.
 * - Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 * - Classes and starters that the upgrade guides call removed or new really are.
 * - Every Java block in the skills that starts with "// boot: N" compiles with that version and the newest one.
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/spring-boot/skills")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newHttpClient()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-boot")
val locks = ConcurrentHashMap<String, Any>()
val checks = AtomicInteger()

/** Spring Boot line, such as 3.5, to its last patch. Read from the version table in the upgrade skill. */
val lines = LinkedHashMap<String, String>()

/**
 * [what] is a class name, `class#member`, or `property:name`. [artifacts] are tried in order, and one that does not exist in
 * a version counts as "not there".
 */
class Probe(val row: String, val what: String, vararg val artifacts: String)

val boot = "org.springframework.boot:spring-boot"
val auto = "org.springframework.boot:spring-boot-autoconfigure"
val fw = "org.springframework:spring-"
val sec = "org.springframework.security:spring-security-"

/** A third part is a fixed version. The others use the version that Spring Boot manages. */
val exampleClasspath = listOf(
    fw + "core", fw + "beans", fw + "context", fw + "tx", fw + "web",
    sec + "core", sec + "config", sec + "web", sec + "crypto", "jakarta.servlet:jakarta.servlet-api:6.0.0",
    "jakarta.validation:jakarta.validation-api:3.0.2",
)

val featureProbes = listOf(
    Probe("Immutable configuration properties", "org.springframework.boot.context.properties.ConstructorBinding", boot),
    Probe("`@ConfigurationPropertiesScan`", "org.springframework.boot.context.properties.ConfigurationPropertiesScan", boot),
    Probe("`spring.config.import`", "org.springframework.boot.context.config.ConfigDataLocation", boot),
    Probe("SSL bundles", "org.springframework.boot.ssl.SslBundle", boot),
    Probe("Graceful shutdown", "org.springframework.boot.web.server.Shutdown", boot),
    Probe("Virtual threads", "property:spring.threads.virtual.enabled", auto),
    Probe("`ProblemDetail`", "org.springframework.http.ProblemDetail", fw + "web"),
    Probe("`RestClient`", "org.springframework.web.client.RestClient", fw + "web"),
    Probe("`@HttpExchange` interfaces", "org.springframework.web.service.annotation.HttpExchange", fw + "web"),
    Probe("`@ImportHttpServices`", "org.springframework.web.service.registry.ImportHttpServices", fw + "web"),
    Probe("Constraints on controller parameters", "org.springframework.web.method.annotation.HandlerMethodValidationException", fw + "web"),
    Probe("API versioning", "org.springframework.web.accept.ApiVersionStrategy", fw + "web"),
    Probe("Block requests to internal addresses", "org.springframework.boot.http.client.InetAddressFilter", "org.springframework.boot:spring-boot-http-client"),
    Probe("`JdbcClient`", "org.springframework.jdbc.core.simple.JdbcClient", fw + "jdbc"),
    Probe("`JmsClient`", "org.springframework.jms.core.JmsClient", fw + "jms"),
    Probe("`@Retryable`, `@ConcurrencyLimit`", "org.springframework.resilience.annotation.Retryable", fw + "context"),
    Probe("`@Fallback` beans", "org.springframework.context.annotation.Fallback", fw + "context"),
    Probe("`BeanRegistrar`", "org.springframework.beans.factory.BeanRegistrar", fw + "beans"),
    Probe("gRPC", "starter", "org.springframework.boot:spring-boot-starter-grpc-server"),
    Probe("`SecurityFilterChain` bean", "org.springframework.security.config.annotation.web.configuration.HttpSecurityConfiguration", sec + "config"),
    Probe("`authorizeHttpRequests`", "org.springframework.security.config.annotation.web.builders.HttpSecurity#authorizeHttpRequests", sec + "config"),
    Probe("`csrf.spa()`", "org.springframework.security.config.annotation.web.configurers.CsrfConfigurer#spa", sec + "config"),
    Probe("`@DynamicPropertySource`", "org.springframework.test.context.DynamicPropertySource", fw + "test"),
    Probe("`@ServiceConnection`", "org.springframework.boot.testcontainers.service.connection.ServiceConnection", "org.springframework.boot:spring-boot-testcontainers"),
    Probe("`@MockitoBean`", "org.springframework.test.context.bean.override.mockito.MockitoBean", fw + "test"),
    Probe("`MockMvcTester`", "org.springframework.test.web.servlet.assertj.MockMvcTester", fw + "test"),
    Probe("`RestTestClient`", "org.springframework.test.web.servlet.client.RestTestClient", fw + "test"),
    Probe("Liveness and readiness", "org.springframework.boot.availability.ApplicationAvailability", boot),
    Probe("Docker Compose at development time", "starter", "org.springframework.boot:spring-boot-docker-compose"),
    Probe("`Observation` API", "org.springframework.web.filter.ServerHttpObservationFilter", fw + "web"),
    Probe("Structured logging", "org.springframework.boot.logging.structured.StructuredLogFormatter", boot),
)

/** [version] is the first Spring Boot line without it ([gone]) or with it. */
data class Change(val gone: Boolean, val version: String, val what: String, val artifact: String)

fun gone(version: String, what: String, artifact: String) = Change(true, version, what, artifact)

fun added(version: String, what: String, artifact: String) = Change(false, version, what, artifact)

val changes = listOf(
    gone("3.0", "org.springframework.security.config.annotation.web.configuration.WebSecurityConfigurerAdapter", sec + "config"),
    gone("3.0", "org.springframework.security.config.annotation.web.AbstractRequestMatcherRegistry#antMatchers", sec + "config"),
    gone("4.0", "org.springframework.boot.test.mock.mockito.MockBean", "org.springframework.boot:spring-boot-test"),
    gone("4.0", "org.springframework.util.concurrent.ListenableFuture", fw + "core"),
    gone("4.0", "org.springframework.boot.autoconfigure.domain.EntityScan", auto),
    gone("4.0", "org.springframework.security.web.util.matcher.AntPathRequestMatcher", sec + "web"),
    gone("4.0", "starter", "org.springframework.boot:spring-boot-starter-aop"),
    gone("4.0", "starter", "org.springframework.boot:spring-boot-starter-undertow"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-aspectj"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-webmvc"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-flyway"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-liquibase"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-batch-jdbc"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-tomcat-runtime"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-classic"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-test-classic"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-security-test"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-starter-webmvc-test"),
    added("4.0", "starter", "org.springframework.boot:spring-boot-jackson2"),
    added("4.0", "org.springframework.boot.persistence.autoconfigure.EntityScan", "org.springframework.boot:spring-boot-persistence"),
    added("4.0", "org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc", "org.springframework.boot:spring-boot-webmvc-test"),
    added("4.2", "starter", "org.springframework.boot:spring-boot-starter-rabbitmq"),
    added("4.2", "starter", "org.springframework.boot:spring-boot-starter-amqp-rabbitmq"),
)

/** Columns: Spring Boot, Last patch, Java, Framework, Security, Hibernate, ... */
fun versionTable(): List<Callable<String>> {
    val tasks = mutableListOf<Callable<String>>()
    for (row in rows(skills.resolve("spring-boot-upgrade/SKILL.md"))) {
        if (row.size < 6 || !row[0].matches(Regex("\\d\\.\\d"))) continue
        lines[row[0]] = row[1]
        tasks += Callable {
            val pom = bom(row[1])
            val errors = StringBuilder()
            for ((table, name) in listOf(row[3] to "spring-framework", row[4] to "spring-security", row[5] to "hibernate")) {
                checks.incrementAndGet()
                val managed = property(pom, name)
                if (!managed.startsWith("$table.")) errors.append("Spring Boot ${row[1]}: the table says $name $table, but it manages $managed\n")
            }
            errors.toString().trim()
        }
    }
    if (lines.size < 17) throw IllegalStateException("Version table not found or incomplete: $lines")
    return tasks
}

fun features(): List<Callable<String>> {
    val since = LinkedHashMap<String, String>()
    for (row in rows(skills.resolve("spring-boot-code/references/features.md"))) {
        if (row.size == 3 && row[1] in lines) since[row[0]] = row[1]
    }
    val tasks = mutableListOf<Callable<String>>()
    for (probe in featureProbes) {
        val version = since.remove(probe.row)
        tasks += Callable {
            if (version == null) "features.md has no row for the probe ${probe.row}" else check(probe.row, version, true, probe.what, *probe.artifacts)
        }
    }
    since.keys.forEach { row -> tasks += Callable { "No probe for the row in features.md: $row" } }
    return tasks
}

/** Compares the version with the line before it: there and not before, or before and no longer there. */
fun check(name: String, version: String, added: Boolean, what: String, vararg artifacts: String): String {
    checks.incrementAndGet()
    val keys = lines.keys.toList()
    val before = keys[keys.indexOf(version) - 1]
    val now = exists(what, version, *artifacts)
    val earlier = exists(what, before, *artifacts)
    if (now == added && earlier != added) return ""
    return "$name: expected ${if (added) "new" else "gone"} in $version, but $before: $earlier, $version: $now"
}

fun examples(): List<Callable<String>> {
    val block = Regex("```java\\R(// boot: (\\d\\.\\d)\\R.*?)```", RegexOption.DOT_MATCHES_ALL)
    val tasks = mutableListOf<Callable<String>>()
    Files.walk(skills).use { files ->
        for (file in files.filter { it.toString().endsWith(".md") }.toList()) {
            for (match in block.findAll(file.readText())) {
                val code = match.groupValues[1]
                for (line in listOf(match.groupValues[2], lines.keys.last())) tasks += Callable { compile(file, code, line) }
            }
        }
    }
    if (tasks.isEmpty()) throw IllegalStateException("No examples found")
    return tasks
}

fun compile(file: Path, code: String, line: String): String {
    checks.incrementAndGet()
    val classpath = mutableListOf<String>()
    for (artifact in exampleClasspath) {
        val parts = artifact.split(":")
        val version = if (parts.size == 3) parts[2] else version(parts[0], lines.getValue(line))
        val name = "${parts[1]}-$version.jar"
        val jar = download(parts[0].replace('.', '/') + "/" + parts[1] + "/" + version + "/" + name) ?: return "Not on Maven Central: $name"
        classpath += jar.toString()
    }
    val work = Files.createTempDirectory(cache, "example")
    val source = work.resolve("Example.java").also { it.writeText(code) }
    val output = ByteArrayOutputStream()
    val result = ToolProvider.getSystemJavaCompiler().run(
        null, output, output, "--release", "17", "-proc:none", "-cp", classpath.joinToString(File.pathSeparator), "-d", work.toString(), source.toString(),
    )
    return if (result == 0) "" else "$file does not compile with Spring Boot $line:\n$output"
}

fun exists(what: String, line: String, vararg artifacts: String): Boolean {
    for (artifact in artifacts) {
        val parts = artifact.split(":")
        val version = version(parts[0], lines.getValue(line))
        val base = parts[0].replace('.', '/') + "/" + parts[1] + "/" + version + "/" + parts[1] + "-" + version
        if (what == "starter") return download("$base.pom") != null
        val jar = download("$base.jar")
        if (jar != null && contains(jar, what)) return true
    }
    return false
}

fun contains(jar: Path, what: String): Boolean = ZipFile(jar.toFile()).use { zip ->
    if (what.startsWith("property:")) {
        val metadata = read(zip, "META-INF/spring-configuration-metadata.json")
        return metadata.contains("\"" + what.removePrefix("property:") + "\"")
    }
    val member = what.split("#")
    val entry = member[0].replace('.', '/') + ".class"
    if (member.size == 1) zip.getEntry(entry) != null else read(zip, entry).contains(constant(member[1]))
}

/** The name as it is stored in the constant pool of a class file, so that it does not match a part of a message. */
fun constant(name: String): String = "\u0001" + (name.length shr 8).toChar() + (name.length and 0xff).toChar() + name

fun read(zip: ZipFile, name: String): String = zip.getEntry(name)?.let { String(zip.getInputStream(it).readAllBytes(), Charsets.ISO_8859_1) } ?: ""

fun version(group: String, boot: String): String = when (group) {
    "org.springframework" -> property(bom(boot), "spring-framework")
    "org.springframework.security" -> property(bom(boot), "spring-security")
    else -> boot
}

fun bom(boot: String): String {
    val pom = download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")
        ?: throw IllegalStateException("Spring Boot $boot is not on Maven Central")
    return pom.readText()
}

/** Spring Boot 2.0 names the version of the framework spring.version. */
fun property(pom: String, name: String): String {
    for (candidate in listOf(name, if (name == "spring-framework") "spring" else name)) {
        Regex("<$candidate\\.version>([^<\$]+)<").find(pom)?.let { return it.groupValues[1] }
    }
    throw IllegalStateException("No version for $name")
}

/** Returns null when Maven Central does not have the file. */
fun download(path: String): Path? {
    val target = cache.resolve(path.substringAfterLast('/'))
    synchronized(locks.computeIfAbsent(path) { Any() }) {
        if (Files.exists(target)) return target
        val part = Files.createTempFile(cache, "download", ".part")
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
            if (response.statusCode() == 404) return null
            if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
            return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(part)
        }
    }
}

/** Table rows as cells, like Java's String.split, which drops trailing empty cells. */
fun rows(file: Path): List<List<String>> = file.readLines().map { it.trim() }
    .filter { it.startsWith("|") && !it.startsWith("|---") }
    .map { line -> line.substring(1, line.length - 1).split("|").dropLastWhile { it.isEmpty() }.map { it.trim() } }

Files.createDirectories(cache)
val tasks = versionTable() + features() +
    changes.map { change -> Callable { check("${change.what} in ${change.artifact}", change.version, !change.gone, change.what, change.artifact) } } +
    examples()
val errors = mutableListOf<String>()
Executors.newFixedThreadPool(8).use { pool ->
    for (result in pool.invokeAll(tasks)) {
        val error = result.get()
        if (error.isNotEmpty()) errors += error
    }
}
errors.forEach(System.err::println)
println("${lines.size} Spring Boot versions, ${checks.get()} checks, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
