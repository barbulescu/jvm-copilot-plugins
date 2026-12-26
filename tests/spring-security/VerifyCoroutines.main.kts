#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the spring-security plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-security/VerifyCoroutines.main.kts
 *
 * It builds a Kotlin Spring MVC application with suspend handlers, HTTP Basic and @EnableMethodSecurity with Maven, on
 * Spring Boot 3.5 and 4.2, and calls it over HTTP with Tomcat: without context propagation, with it, and on 4.2 also
 * without spring-boot-reactor. The block that starts with "// coroutines: security element" is built as it is. Each row
 * of the table must have been probed, and its last cell must list where. The Kotlin 1.9 of Spring Boot 3.5 does not run
 * on JDK 25: that build needs JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. It needs no Docker. Everything is cached in
 * $TMPDIR/verify-spring-security, with its own local Maven repository.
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

val page: Path = Path.of("plugins/spring-security/skills/spring-security-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-security")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the page names. For a new version, change them here and in the page.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe application

val application = $$"""
package com.acme.shop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import org.springframework.security.access.prepost.PostAuthorize
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.userdetails.User
import org.springframework.security.core.userdetails.UserDetails
import org.springframework.security.provisioning.InMemoryUserDetailsManager
import org.springframework.security.web.SecurityFilterChain
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@SpringBootApplication
@EnableMethodSecurity
class ShopApplication {
    @Bean
    fun users() = InMemoryUserDetailsManager(
        User.withUsername("alice").password("{noop}secret").roles("USER").build(),
        User.withUsername("bob").password("{noop}secret").roles("USER").build(),
        User.withUsername("admin").password("{noop}secret").roles("ADMIN").build(),
    )

    @Bean
    fun security(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests { it.anyRequest().authenticated() }
        .httpBasic {}
        .csrf { it.disable() }
        .build()
}

data class Order(val id: Long, val owner: String)

@Service
class OrderService {
    @PreAuthorize("hasRole('ADMIN')")
    suspend fun cancel(id: Long): String {
        delay(1)
        return "cancelled $id"
    }

    @PostAuthorize("returnObject.owner == authentication.name")
    suspend fun find(id: Long): Order {
        delay(1)
        return Order(id, "bob")
    }
}

@RestController
class ProbeController(private val orders: OrderService) {
    @GetMapping("/context")
    suspend fun context(): String {
        val before = user()
        delay(10)
        return "$before|${user()}|${Thread.currentThread().name.substringBefore(" @coroutine")}"
    }

    @GetMapping("/context-io")
    suspend fun contextIo(): String = withContext(Dispatchers.IO) { user() }

    @GetMapping("/principal")
    suspend fun principal(@AuthenticationPrincipal user: UserDetails): String {
        delay(10)
        return user.username
    }

    @GetMapping("/element")
    suspend fun element(): String = withContext(SecurityContextElement()) {
        delay(10)
        user()
    }

    @GetMapping("/cancel-before")
    suspend fun cancelBefore(): String = orders.cancel(1)

    @GetMapping("/cancel-after")
    suspend fun cancelAfter(): String {
        delay(10)
        return orders.cancel(1)
    }

    @GetMapping("/cancel-element")
    suspend fun cancelElement(): String = withContext(SecurityContextElement()) {
        delay(10)
        orders.cancel(1)
    }

    @GetMapping("/owner")
    suspend fun owner(): String = orders.find(1).owner
}

private fun user(): String = SecurityContextHolder.getContext().authentication?.name ?: "none"
"""

/** Calls the running application and prints PROBE name: status body. */
val probeTest = """
package com.acme.shop;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProbeTest {
    @Value("${'$'}{local.server.port}")
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    void probe(String name, String user, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":secret").getBytes())).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("PROBE " + name + ": " + response.statusCode() + " " + (response.statusCode() == 200 ? response.body() : "-"));
    }

    @Test
    void probes() throws Exception {
        probe("context", "alice", "/context");
        probe("context-io", "alice", "/context-io");
        probe("principal", "alice", "/principal");
        probe("element", "alice", "/element");
        probe("cancel-before-alice", "alice", "/cancel-before");
        probe("cancel-before-admin", "admin", "/cancel-before");
        probe("cancel-after-admin", "admin", "/cancel-after");
        probe("cancel-element-admin", "admin", "/cancel-element");
        probe("owner-alice", "alice", "/owner");
        probe("owner-bob", "bob", "/owner");
    }
}
""".trimStart()

fun dependency(group: String, artifact: String) = "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId></dependency>"

val reactor = dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")
val contextPropagation = dependency("io.micrometer", "context-propagation")
val bootReactor = dependency("org.springframework.boot", "spring-boot-reactor")

fun pom(line: String, dependencies: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>${if (line == "4.2") 25 else 21}</java.version></properties>
  <dependencies>
    ${dependency("org.springframework.boot", if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web")}
    ${dependency("org.jetbrains.kotlin", "kotlin-reflect")}
    ${dependency("org.jetbrains.kotlin", "kotlin-stdlib")}
    ${dependency("org.springframework.boot", "spring-boot-starter-security")}
$dependencies
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build><plugins>
    <plugin>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-maven-plugin</artifactId>
      <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
      <executions><execution><id>compile</id><phase>compile</phase><goals><goal>compile</goal></goals><configuration><sourceDirs><sourceDir>src/main/kotlin</sourceDir></sourceDirs></configuration></execution></executions>
      <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
    </plugin>
  </plugins></build>
</project>
""".trimStart()

data class Run(val probes: Map<String, String>, val output: String) {
    operator fun get(name: String): String = probes[name] ?: "missing"

    /** The user before and after the first suspension, and the thread after it. */
    fun context(): List<String> = get("context").substringAfter("200 ", "").split("|")

    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun run(line: String, name: String, dependencies: String, properties: String = ""): Run {
    val dir = project(
        "$name-$line",
        mapOf(
            "pom.xml" to pom(line, dependencies),
            "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
            "src/main/kotlin/com/acme/shop/SecurityContextElement.kt" to "package com.acme.shop\n\n" + code(read(page), "// coroutines: security element", "kotlin"),
            "src/main/resources/application.properties" to properties,
            "src/test/java/com/acme/shop/ProbeTest.java" to probeTest,
        ),
    )
    val result = exec(dir, mvn("test"), if (line == "4.2") System.getProperty("java.home") else jdk21!!)
    val probes = Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }
    check(probes.isNotEmpty(), "Boot $line, $name: the probe did not run:\n${result.output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n")}")
    return Run(probes, result.output)
}

// ---------------------------------------------------------------- the rows

fun probe(line: String) {
    val boot = "Boot $line"
    val property = "spring.reactor.context-propagation=auto"
    val plain = run(line, "plain", reactor)
    check(plain.context() == listOf("alice", "none", "kotlinx.coroutines.DefaultExecutor"), "$boot: the user should be there before delay and gone after it: ${plain["context"]} ${plain.tail()}")
    check(plain["context-io"] == "200 none", "$boot: there should be no user in withContext(Dispatchers.IO): ${plain["context-io"]}")
    check(plain["principal"] == "200 alice", "$boot: @AuthenticationPrincipal should work after delay: ${plain["principal"]}")
    check(plain["element"] == "200 alice", "$boot: SecurityContextElement should keep the user after delay: ${plain["element"]}")
    testedOn("| `SecurityContextHolder` in a `suspend` handler after the first suspension", boot)

    check(plain["cancel-before-alice"] == "403 -" && plain["cancel-before-admin"].startsWith("200 "), "$boot: @PreAuthorize before the first suspension should answer 403 and 200: ${plain["cancel-before-alice"]}, ${plain["cancel-before-admin"]}")
    check(plain["cancel-after-admin"] == "401 -", "$boot: @PreAuthorize after delay should answer 401 for an admin: ${plain["cancel-after-admin"]}")
    check(plain["cancel-element-admin"].startsWith("200 "), "$boot: @PreAuthorize with SecurityContextElement should answer 200 for an admin: ${plain["cancel-element-admin"]}")
    testedOn("| A `@PreAuthorize` method called after the first suspension |", boot)

    val mono = "Property or field 'owner' cannot be found on object of type 'reactor.core.publisher.MonoOnErrorResume'"
    check(plain["owner-alice"] == "500 -" && plain["owner-bob"] == "500 -" && mono in plain.output, "$boot: @PostAuthorize with returnObject on a suspend function should answer 500 with the Mono: ${plain["owner-alice"]}, ${plain["owner-bob"]}")

    val propagated = run(line, "propagation", if (line == "4.2") "$reactor\n$bootReactor\n$contextPropagation" else "$reactor\n$contextPropagation", property)
    check(propagated["owner-bob"] == "500 -", "$boot: @PostAuthorize should answer 500 also with context propagation: ${propagated["owner-bob"]}")
    testedOn("| `@PostAuthorize` with `returnObject` on a `suspend` function |", boot)
    if (line == "4.2") {
        check(propagated.context() == listOf("alice", "alice", "kotlinx.coroutines.DefaultExecutor"), "$boot: with context propagation the user should be there after delay: ${propagated["context"]} ${propagated.tail()}")
        check(propagated["context-io"] == "200 alice" && propagated["cancel-after-admin"].startsWith("200 "), "$boot: with context propagation the user should be there in Dispatchers.IO and for @PreAuthorize: ${propagated["context-io"]}, ${propagated["cancel-after-admin"]}")
        val withoutModule = run(line, "propagation-without-module", "$reactor\n$contextPropagation", property)
        check(withoutModule.context().getOrNull(1) == "none" && withoutModule["cancel-after-admin"] == "401 -", "$boot: without spring-boot-reactor the property should have no effect: ${withoutModule["context"]}, ${withoutModule["cancel-after-admin"]}")
    } else {
        check(propagated.context().getOrNull(1) == "none" && propagated["cancel-after-admin"] == "401 -", "$boot: the property should have no effect: ${propagated["context"]} ${propagated.tail()}")
    }
    testedOn("| `spring.reactor.context-propagation=auto` to keep the user |", boot)
}

// ---------------------------------------------------------------- helpers

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(page).substringAfter("## Traps").lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 4, "The table should have 4 rows, not ${rows.size}")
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
work = Files.createTempDirectory("verify-spring-security")
for (line in boots.keys) probe(line)
compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
