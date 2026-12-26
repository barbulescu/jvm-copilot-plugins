#!/usr/bin/env kotlin
/*
 * Checks the spring-http-clients plugin. Run from the repository root with JDK 21 or newer:
 * kotlin tests/spring-http-clients/VerifySpringHttpClients.main.kts
 *
 * It reads the Spring Boot BOMs from Maven Central and compares them with the skills. It reads the Spring Framework and
 * Spring Boot JARs and their configuration metadata: the version in which each feature came, the properties and the
 * packages of Spring Boot 3.5, 4.0 and 4.2. Then it builds Maven projects: the examples in patterns.md and
 * to-rest-client.md in Java and Kotlin on Spring Boot 4.2 and 3.5, against MockRestServiceServer and WireMock, a probe
 * for each pitfall on Spring Boot 3.5 and 4.2 against a JDK HttpServer, and a probe for each change of the upgrade. It
 * also checks every link. Everything is cached in $TMPDIR/verify-spring-http-clients, with its own local Maven
 * repository, so ~/.m2 stays as it is.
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

val code: Path = Path.of("plugins/spring-http-clients/skills/spring-http-clients-code")
val upgrade: Path = Path.of("plugins/spring-http-clients/skills/spring-http-clients-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val clientFile: Path = upgrade.resolve("references/to-rest-client.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-http-clients")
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
val wiremock = "3.13.3"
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
    val wiremocks = versionsOf("org/wiremock/wiremock-standalone").filter { Regex("3\\.\\d+\\.\\d+").matches(it) }
    val newestWireMock = newest(wiremocks, "3.")
    if (compare(newestWireMock, wiremock) > 0) notes += "WireMock $newestWireMock is out; the check uses $wiremock"

    check(framework(boot35) == framework35, "Spring Boot $boot35 should manage Spring Framework $framework35, manages ${framework(boot35)}")
    check(framework(boot42) == framework42, "Spring Boot $boot42 should manage Spring Framework $framework42, manages ${framework(boot42)}")
    check(
        "Boot 3.5 is Spring Boot $boot35 with Spring Framework $framework35, Boot 4.2 is Spring Boot $boot42 with Spring Framework $framework42." in flat(read(pitfallsFile)),
        "pitfalls.md should name the tested versions",
    )

    // The features table: the Spring Boot version brings the Spring Framework version that has the feature, and the one before does not.
    val restClient = "org.springframework.web.client.RestClient"
    feature("`RestClient`, and a `RestClient.Builder` bean", "3.2", "6.1") {
        !hasClass(springWeb("6.0.23"), restClient) && hasClass(springWeb("6.1.0"), restClient) &&
            !hasClass(bootJar("spring-boot-autoconfigure", "3.1.12"), "org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration") &&
            hasClass(bootJar("spring-boot-autoconfigure", "3.2.0"), "org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration")
    }
    feature("HTTP interfaces on `RestClient`: `RestClientAdapter`", "3.2", "6.1") {
        val adapter = "org.springframework.web.client.support.RestClientAdapter"
        !hasClass(springWeb("6.0.23"), adapter) && hasClass(springWeb("6.1.0"), adapter)
    }
    feature("`spring.http.client.connect-timeout`, `read-timeout`, `redirects`, `factory`", "3.4", "6.2") {
        val before = metadata(bootJar("spring-boot-autoconfigure", "3.3.13"))
        val after = metadata(bootJar("spring-boot-autoconfigure", "3.4.0"))
        listOf("connect-timeout", "read-timeout", "redirects", "factory").all { !hasProperty(before, "spring.http.client.$it") && hasProperty(after, "spring.http.client.$it") }
    }
    feature("`spring.http.clients.connect-timeout`, `read-timeout`, `redirects`, `imperative.factory`", "4.0", "7.0") {
        val before = metadata(bootJar("spring-boot-autoconfigure", boot35))
        val after = metadata(bootJar("spring-boot-http-client", "4.0.0"))
        listOf("connect-timeout", "read-timeout", "redirects", "imperative.factory").all { !hasProperty(before, "spring.http.clients.$it") && hasProperty(after, "spring.http.clients.$it") }
    }
    feature("`@ImportHttpServices`, and `spring.http.serviceclient.<group>.*`", "4.0", "7.0") {
        val annotation = "org.springframework.web.service.registry.ImportHttpServices"
        !hasClass(springWeb(framework35), annotation) && hasClass(springWeb("7.0.0"), annotation) &&
            hasProperty(metadata(bootJar("spring-boot-http-client", "4.0.0")), "spring.http.serviceclient")
    }
    feature("`@Retryable` and `@EnableResilientMethods` in Spring Framework", "4.0", "7.0") {
        val classes = listOf("org.springframework.resilience.annotation.Retryable", "org.springframework.resilience.annotation.EnableResilientMethods")
        classes.all { name -> listOf("spring-context", "spring-core").none { hasClass(springJar(it, framework35), name) } && listOf("spring-context", "spring-core").any { hasClass(springJar(it, "7.0.0"), name) } }
    }
    feature("`RestTemplate` deprecated for removal", "4.2", "7.1") {
        val template = "org.springframework.web.client.RestTemplate"
        "forRemoval=true" !in javap(listOf(springWeb(framework(boot40))), "-v", template) && "forRemoval=true" in javap(listOf(springWeb("7.1.0")), "-v", template)
    }

    val client = flat(read(clientFile))
    check("`RestClient` comes with Spring Framework 6.1, in Spring Boot 3.2. `RestTemplate` is deprecated for removal from Spring Framework 7.1, in Spring Boot 4.2, and so is the `RestTemplateBuilder` of Spring Boot." in client, "to-rest-client.md should name the versions of RestClient and of the deprecation")
    val builder = "org.springframework.boot.restclient.RestTemplateBuilder"
    check(
        "forRemoval=true" !in javap(listOf(bootJar("spring-boot-restclient", boot40)), "-v", builder) && "forRemoval=true" in javap(listOf(bootJar("spring-boot-restclient", "4.2.0")), "-v", builder),
        "RestTemplateBuilder should be deprecated for removal from Spring Boot 4.2",
    )
    val minor = { v: String -> v.substringBeforeLast('.') }
    check(minor(framework("4.0.0")) == "7.0" && minor(framework("4.2.0")) == "7.1", "Spring Boot 4.0 should bring Spring Framework 7.0 and 4.2 Spring Framework 7.1")
    check(jackson("4.0.0").startsWith("3.") && jackson(boot35).startsWith("2."), "Spring Boot 4.0 should bring Jackson 3 and 3.5 Jackson 2")
    check(
        "Spring Boot 4.0 brings Spring Framework 7.0 and Jackson 3, and moves the HTTP clients to their own modules. Spring Boot 4.2 brings Spring Framework 7.1, which deprecates `RestTemplate` for removal." in flat(read(toFourFile)),
        "to-4.0.md should name the versions that Spring Boot 4.0 and 4.2 bring",
    )
}

/** A row of the features table: its Spring Boot and Spring Framework versions, the Spring Boot version manages that Spring Framework, and [has] holds. */
fun feature(text: String, boot: String, spring: String, has: () -> Boolean) {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") }
    if (row == null) {
        check(false, "SKILL.md has no feature row $text")
        return
    }
    val cells = row.split("|").map { it.trim() }
    check(cells[2] == boot && cells[3] == spring, "SKILL.md, $text: should be Spring Boot $boot and Spring Framework $spring, is ${cells[2]} and ${cells[3]}")
    check(framework("$boot.0").startsWith("$spring."), "Spring Boot $boot.0 should bring Spring Framework $spring, brings ${framework("$boot.0")}")
    check(has(), "$text should come with Spring Framework $spring and Spring Boot $boot")
}

fun framework(boot: String): String =
    Regex("<spring-framework.version>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun jackson(boot: String): String =
    Regex("<jackson-bom.version>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun bootPom(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

// ---------------------------------------------------------------- JARs and metadata

val boot35Jars = listOf("spring-boot", "spring-boot-autoconfigure", "spring-boot-test", "spring-boot-test-autoconfigure")
val boot4Modules = listOf("spring-boot-http-client", "spring-boot-restclient", "spring-boot-webclient", "spring-boot-http-converter", "spring-boot-http-codec")

fun jars() {
    val rows = packageRows()
    check(rows.size == 9, "to-4.0.md should have 9 rows of new packages, has ${rows.size}")
    for ((before, after, module) in rows) {
        check(boot35Jars.any { hasClass(bootJar(it, boot35), before) }, "$before should exist in Spring Boot $boot35")
        for (boot in listOf(boot40, boot42)) check(hasClass(bootJar(module, boot), after), "$after should exist in $module $boot")
        check(!hasClass(bootJar(module, boot42), before), "$before should be gone in $module $boot42")
    }
    val toFour = flat(read(toFourFile))
    check("`ClientHttpRequestFactoryBuilder`, `HttpRedirects` and `HttpClientSettings` keep their package, `org.springframework.boot.http.client`." in toFour, "to-4.0.md should name the classes that keep their package")
    for (name in listOf("ClientHttpRequestFactoryBuilder", "HttpRedirects", "HttpClientSettings")) {
        val full = "org.springframework.boot.http.client.$name"
        check(hasClass(bootJar("spring-boot", boot35), full) && hasClass(bootJar("spring-boot-http-client", boot42), full), "$full should exist in Spring Boot $boot35 and $boot42")
    }

    // Does not compile.
    val settings = "org.springframework.boot.http.client.ClientHttpRequestFactorySettings"
    check(hasClass(bootJar("spring-boot", boot35), settings) && boot4Modules.none { hasClass(bootJar(it, boot42), settings) }, "ClientHttpRequestFactorySettings should exist in $boot35 and be gone in $boot42")
    val oldConverters = "org.springframework.boot.autoconfigure.http.HttpMessageConverters"
    val newConverters = "org.springframework.boot.http.converter.autoconfigure.HttpMessageConverters"
    check(hasClass(bootJar("spring-boot-autoconfigure", boot35), oldConverters), "$oldConverters should exist in $boot35")
    check(hasClass(bootJar("spring-boot-http-converter", boot40), newConverters) && "java.lang.Deprecated" in javap(listOf(bootJar("spring-boot-http-converter", boot40)), "-v", newConverters), "$newConverters should be deprecated in $boot40")
    check(!hasClass(bootJar("spring-boot-http-converter", boot42), newConverters), "$newConverters should be gone in $boot42")
    for (customizer in listOf("ClientHttpMessageConvertersCustomizer", "ServerHttpMessageConvertersCustomizer")) {
        check(hasClass(bootJar("spring-boot-http-converter", boot42), "org.springframework.boot.http.converter.autoconfigure.$customizer"), "$customizer should exist in $boot42")
    }

    // Dependencies: what each starter brings.
    val brings = { starter: String, module: String, boot: String -> "<artifactId>$module</artifactId>" in read(download("org/springframework/boot/$starter/$boot/$starter-$boot.pom")) }
    check(brings("spring-boot-starter-restclient", "spring-boot-restclient", boot42) && !brings("spring-boot-starter-web", "spring-boot-restclient", boot42), "spring-boot-starter-restclient and not spring-boot-starter-web should bring spring-boot-restclient")
    check(brings("spring-boot-starter-webclient", "spring-boot-webclient", boot42) && !brings("spring-boot-starter-webflux", "spring-boot-webclient", boot42), "spring-boot-starter-webclient and not spring-boot-starter-webflux should bring spring-boot-webclient")
    check(brings("spring-boot-starter-restclient-test", "spring-boot-restclient-test", boot42), "spring-boot-starter-restclient-test should bring spring-boot-restclient-test")
    val dependencyRows = toFourFile.readLines().filter { it.startsWith("| ") && it.trimEnd().endsWith("` |") && spans(it).lastOrNull()?.startsWith("spring-boot-starter-") == true && spans(it).size >= 2 }
    check(dependencyRows.map { spans(it).takeLast(2) } == listOf(
        listOf("spring-boot-starter-web", "spring-boot-starter-restclient"),
        listOf("spring-boot-starter-webflux", "spring-boot-starter-webclient"),
        listOf("spring-boot-starter-test", "spring-boot-starter-restclient-test"),
    ), "to-4.0.md should list the starters of Spring Boot 3.5 and 4, lists ${dependencyRows.map { spans(it).takeLast(2) }}")

    // Properties: the old name exists in 3.5, and the metadata of 4.2 names the new one as its replacement.
    val rowsOfProperties = propertyRows()
    check(rowsOfProperties.size == 8, "to-4.0.md should have 8 rows of properties, has ${rowsOfProperties.size}")
    val old = metadata(bootJar("spring-boot-autoconfigure", boot35))
    val new = boot4Modules.joinToString("\n") { metadata(bootJar(it, boot42)) }
    for ((before, after) in rowsOfProperties) {
        check(hasProperty(old, before), "$before should exist in Spring Boot $boot35")
        check(hasProperty(new, after), "$after should exist in Spring Boot $boot42")
        check(Regex("\\{[^{}]*\"name\":\\s*\"${Regex.escape(before)}\"[^{}]*\"deprecation\":\\s*\\{[^}]*\"replacement\":\\s*\"${Regex.escape(after)}\"").containsMatchIn(new), "Spring Boot $boot42 should name $after as the replacement of $before")
    }
}

/** The rows of the new packages table: Spring Boot 3.5 class, Spring Boot 4 class, module. */
fun packageRows(): List<Triple<String, String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") && spans(it).size == 3 }.map { row ->
        val (before, after, module) = spans(row)
        Triple(before, after, module)
    }

/** The rows of the properties table: Spring Boot 3.5 name, Spring Boot 4 name. */
fun propertyRows(): List<Pair<String, String>> =
    toFourFile.readLines().map { spans(it) }.filter { it.size == 2 && it.all { span -> span.startsWith("spring.http.") } }.map { it[0] to it[1] }

fun metadata(jar: Path): String = ZipFile(jar.toFile()).use { zip ->
    zip.getEntry("META-INF/spring-configuration-metadata.json")?.let { entry -> zip.getInputStream(entry).use { String(it.readAllBytes()) } } ?: ""
}

fun hasProperty(metadata: String, name: String): Boolean = Regex("\"name\":\\s*\"${Regex.escape(name)}\"").containsMatchIn(metadata)

fun springWeb(version: String): Path = springJar("spring-web", version)

fun springJar(artifact: String, version: String): Path = download("org/springframework/$artifact/$version/$artifact-$version.jar")

fun bootJar(artifact: String, version: String): Path = download("org/springframework/boot/$artifact/$version/$artifact-$version.jar")

fun hasClass(jar: Path, name: String): Boolean = name.replace('.', '/') + ".class" in entries(jar)

// ---------------------------------------------------------------- Maven projects

fun pom(name: String, boot: String, dependencies: String, kotlin: Boolean, properties: String = ""): String {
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
    val jacksonKotlin = if (boot.startsWith("4.")) "tools.jackson.module" else "com.fasterxml.jackson.module"
    val kotlinDependencies = """
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId></dependency>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-reflect</artifactId></dependency>
        <dependency><groupId>$jacksonKotlin</groupId><artifactId>jackson-module-kotlin</artifactId></dependency>
    """.trimIndent()
    val allProperties = properties + if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else ""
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
        .replace("BOOT", boot).replace("NAME", name).replace("PROPERTIES", allProperties)
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "compile", version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>" + (version?.let { "<version>$it</version>" } ?: "") + "<scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

/** RestClient and its tests: the starters that patterns.md names, and WireMock. */
fun clientDependencies(boot: String): String =
    (if (boot.startsWith("4.")) boot("spring-boot-starter-restclient") + boot("spring-boot-starter-restclient-test", "test") else boot("spring-boot-starter-web")) +
        boot("spring-boot-starter-test", "test") + dependency("org.wiremock", "wiremock-standalone", "test", wiremock)

fun project(name: String, boot: String, dependencies: String, kotlin: Boolean, files: Map<String, String>, properties: String = ""): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom(name, boot, dependencies, kotlin, properties))
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

/** Spring Boot 3.5 names: the packages and the properties of to-4.0.md, backwards. */
fun toBoot3(source: String): String {
    val packages = packageRows().map { (before, after, _) -> after to before }
    val properties = propertyRows().filter { (before, _) -> before.startsWith("spring.http.client.") }.map { (before, after) -> after to before }
    return (packages + properties).fold(source) { text, (after, before) -> text.replace(after, before) }
}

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
    return Regex("```(java|kotlin)\\n// spring-http-clients: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown)
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()
}

fun exampleFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> =
    examples.flatMap { example ->
        val folder = if (example.kotlin) "kotlin" else "java"
        val extension = if (example.kotlin) "kt" else "java"
        val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
        listOf(
            "src/test/$folder/${example.packageName}/${example.tests.first()}.$extension" to header + convert(example.source),
            "src/main/java/${example.packageName}/ExampleApplication.java" to application(example.packageName),
        )
    }.toMap()

fun checkExamples() {
    val all = examples()
    check(
        all.count { !it.kotlin && it.since == "3.5" } == 3 && all.count { it.kotlin && it.since == "3.5" } == 1 && all.count { it.since == "4.0" } == 2,
        "patterns.md and to-rest-client.md should have 3 Java and 1 Kotlin examples for 3.5 and 2 for 4.0, have ${all.map { it.since }}",
    )
    val patterns = flat(read(patternsFile))
    check(
        "They need `spring-boot-starter-restclient` and `spring-boot-starter-restclient-test` on Spring Boot 4, `spring-boot-starter-web` on Spring Boot 3, and `org.wiremock:wiremock-standalone` for the tests with WireMock." in patterns,
        "patterns.md should name the dependencies of the examples",
    )
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.5") }
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, clientDependencies(boot), kotlin, exampleFiles(chosen, convert))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
    }
}

// ---------------------------------------------------------------- probes

/** A JDK HttpServer for the probes: it counts requests and keeps the last query and body. */
val probeServer = """
    package probe;

    import com.sun.net.httpserver.HttpExchange;
    import com.sun.net.httpserver.HttpServer;

    import java.io.IOException;
    import java.net.InetSocketAddress;
    import java.nio.charset.StandardCharsets;
    import java.util.concurrent.Executors;
    import java.util.concurrent.atomic.AtomicInteger;

    final class Server {
        static final AtomicInteger hits = new AtomicInteger();
        static volatile String lastBody;
        private static HttpServer server;

        static synchronized String start() throws IOException {
            if (server == null) {
                server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                server.setExecutor(Executors.newCachedThreadPool());
                server.createContext("/hit", e -> { hits.incrementAndGet(); e.getRequestBody().readAllBytes(); send(e, 200, "ok", "text/plain"); });
                server.createContext("/second", e -> { sleep(1000); send(e, 200, "second", "text/plain"); });
                server.createContext("/slow", e -> { sleep(2000); send(e, 200, "slow", "text/plain"); });
                server.createContext("/search", e -> send(e, 200, e.getRequestURI().getRawQuery(), "text/plain"));
                server.createContext("/missing", e -> send(e, 404, "{\"error\":\"none\"}", "application/json"));
                server.createContext("/old", e -> { e.getResponseHeaders().add("Location", "/new"); send(e, 302, "", "text/plain"); });
                server.createContext("/new", e -> send(e, 200, "new", "text/plain"));
                server.createContext("/json", e -> { lastBody = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8); send(e, 200, "{\"first_name\":\"Ada\",\"firstName\":\"Ada2\"}", "application/json"); });
                server.start();
            }
            return "http://localhost:" + server.getAddress().getPort();
        }

        static void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        static void send(HttpExchange exchange, int status, String body, String type) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", type);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }
""".trimIndent() + "\n"

/** Prints OBSERVE key=value [slow|fast]: the value, or the exception and its root cause, and whether it took 1.5 s or more. */
val probeObserve = """
    package probe;

    import java.util.concurrent.Callable;

    final class Observe {
        static void observe(String key, Callable<Object> action) {
            long start = System.nanoTime();
            String value;
            try {
                value = String.valueOf(action.call());
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                value = "EXCEPTION " + e.getClass().getName() + " :: " + e.getMessage() + " :: ROOT " + root.getClass().getName() + " " + root.getMessage();
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            System.out.println("OBSERVE " + key + "=" + value.replace('\n', ' ') + " [" + (millis >= 1500 ? "slow" : "fast") + "]");
        }
    }
""".trimIndent() + "\n"

val probeApp = """
    package probe;

    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.web.bind.annotation.GetMapping;
    import org.springframework.web.bind.annotation.RequestParam;
    import org.springframework.web.bind.annotation.RestController;

    @SpringBootApplication
    public class ProbeApp {
    }

    @RestController
    class EchoController {
        @GetMapping("/echo")
        String echo(@RequestParam String q) {
            return "[" + q + "]";
        }
    }
""".trimIndent() + "\n"

data class Observation(val value: String, val slow: Boolean)

fun observations(output: String): Map<String, Observation> =
    Regex("OBSERVE ([\\w-]+)=(.*) \\[(slow|fast)]").findAll(output).associate { it.groupValues[1] to Observation(it.groupValues[2], it.groupValues[3] == "slow") }

fun probeFiles(tests: Map<String, String>): Map<String, String> =
    mapOf(
        "src/main/java/probe/ProbeApp.java" to probeApp,
        "src/test/java/probe/Server.java" to probeServer,
        "src/test/java/probe/Observe.java" to probeObserve,
    ) + tests.mapKeys { (name, _) -> "src/test/java/probe/$name.java" }

/** Runs the probe tests and returns what they observed; each test class must pass. */
fun probe(name: String, boot: String, dependencies: String, tests: Map<String, String>): Map<String, Observation> {
    val dir = project(name, boot, dependencies, false, probeFiles(tests))
    val result = mvnTest(dir)
    for (test in tests.keys) check(passed(report(dir, test, "probe")), "The probe $test should run on Spring Boot $boot:\n${failure(dir, test, "probe", result)}")
    return observations(result.output)
}

fun timeoutProperty(boot: String) = if (boot.startsWith("4.")) "spring.http.clients.read-timeout" else "spring.http.client.read-timeout"

fun clientProbe(boot: String) = """
    package probe;

    import org.junit.jupiter.api.BeforeAll;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.web.server.LocalServerPort;
    import org.springframework.web.client.RestClient;
    import org.springframework.web.client.RestTemplate;
    import org.springframework.web.client.support.RestClientAdapter;
    import org.springframework.web.reactive.function.client.WebClient;
    import org.springframework.web.service.annotation.GetExchange;
    import org.springframework.web.service.invoker.HttpServiceProxyFactory;

    import static probe.Observe.observe;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "${timeoutProperty(boot)}=500ms")
    class ClientProbeTest {
        static String base;

        @Autowired
        RestClient.Builder builder;

        @Autowired
        WebClient.Builder webClientBuilder;

        @LocalServerPort
        int port;

        interface Missing {
            @GetExchange("/missing")
            String missing();
        }

        @BeforeAll
        static void start() throws Exception {
            base = Server.start();
        }

        @Test
        void timeouts() {
            observe("timeout-builder", () -> builder.build().get().uri(base + "/slow").retrieve().body(String.class));
            observe("timeout-create", () -> RestClient.create().get().uri(base + "/slow").retrieve().body(String.class));
            observe("timeout-builder-new", () -> RestClient.builder().build().get().uri(base + "/slow").retrieve().body(String.class));
            observe("timeout-resttemplate", () -> new RestTemplate().getForObject(base + "/slow", String.class));
        }

        @Test
        void redirects() {
            observe("redirect-builder", () -> builder.build().get().uri(base + "/old").retrieve().toEntity(String.class).getStatusCode().value());
            observe("redirect-create", () -> {
                var entity = RestClient.create().get().uri(base + "/old").retrieve().toEntity(String.class);
                return entity.getStatusCode().value() + " " + entity.getBody();
            });
        }

        @Test
        void lazy() {
            RestClient client = builder.baseUrl(base).build();
            int before = Server.hits.get();
            client.post().uri("/hit").body("x").retrieve();
            observe("lazy-retrieve-only", () -> Server.hits.get() - before);
            client.post().uri("/hit").body("x").retrieve().toBodilessEntity();
            observe("lazy-with-terminal", () -> Server.hits.get() - before);
        }

        @Test
        void uris() {
            RestClient client = builder.build();
            observe("uri-concat", () -> client.get().uri(base + "/search?q=" + "a&b").retrieve().body(String.class));
            observe("uri-template", () -> client.get().uri(base + "/search?q={q}", "a&b").retrieve().body(String.class));
            observe("uri-plus-queryparam", () -> client.get().uri(base + "/search", b -> b.queryParam("q", "1+1").build()).retrieve().body(String.class));
            observe("uri-plus-template", () -> client.get().uri(base + "/search?q={q}", "1+1").retrieve().body(String.class));
        }

        @Test
        void plus() {
            String echo = "http://localhost:" + port;
            RestClient client = builder.baseUrl(echo).build();
            observe("mvc-plus-queryparam", () -> client.get().uri(b -> b.path("/echo").queryParam("q", "1+1").build()).retrieve().body(String.class));
            observe("mvc-plus-queryparam-template", () -> client.get().uri(b -> b.path("/echo").queryParam("q", "{q}").build("1+1")).retrieve().body(String.class));
            observe("mvc-plus-template", () -> client.get().uri("/echo?q={q}", "1+1").retrieve().body(String.class));
            observe("mvc-plus-resttemplate", () -> new RestTemplate().getForObject(echo + "/echo?q={q}", String.class, "1+1"));
            observe("mvc-plus-from-resttemplate", () -> RestClient.create(new RestTemplate()).get().uri(echo + "/echo?q={q}", "1+1").retrieve().body(String.class));
        }

        @Test
        void errors() {
            observe("error-restclient", () -> builder.build().get().uri(base + "/missing").retrieve().body(String.class));
            observe("error-resttemplate", () -> new RestTemplate().getForObject(base + "/missing", String.class));
            observe("error-interface", () -> HttpServiceProxyFactory.builderFor(RestClientAdapter.create(builder.baseUrl(base).build())).build().createClient(Missing.class).missing());
        }

        @Test
        void blocking() {
            WebClient web = webClientBuilder.baseUrl(base).build();
            observe("webclient-block-inside", () -> web.get().uri("/search?q=a").retrieve().bodyToMono(String.class)
                    .map(first -> web.get().uri("/search?q=b").retrieve().bodyToMono(String.class).block()).block());
            observe("webclient-flatmap", () -> web.get().uri("/search?q=a").retrieve().bodyToMono(String.class)
                    .flatMap(first -> web.get().uri("/search?q=b").retrieve().bodyToMono(String.class)).block());
        }
    }
""".trimIndent() + "\n"

/** Twenty calls in parallel to an endpoint that answers after one second: how many seconds they take. */
fun poolProbe(name: String, annotations: String, extra: String) = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.context.annotation.Bean;
    import org.springframework.context.annotation.Import;
    import org.springframework.web.client.RestClient;

    import java.util.ArrayList;
    import java.util.List;
    import java.util.concurrent.Callable;
    import java.util.concurrent.Executors;

    import static probe.Observe.observe;

    $annotations
    class $name {
        $extra

        @Autowired
        RestClient.Builder builder;

        @Test
        void parallel() throws Exception {
            RestClient client = builder.baseUrl(Server.start()).build();
            try (var executor = Executors.newFixedThreadPool(20)) {
                List<Callable<String>> calls = new ArrayList<>();
                for (int i = 0; i < 20; i++) calls.add(() -> client.get().uri("/second").retrieve().body(String.class));
                long start = System.nanoTime();
                for (var call : executor.invokeAll(calls)) call.get();
                long seconds = Math.round((System.nanoTime() - start) / 1_000_000 / 1000.0);
                observe("$name", () -> seconds);
            }
        }
    }
""".trimIndent() + "\n"

/** A POST of Person("Ada") to /json with the JSON settings of [annotations] and [extra]: the body sent, and the answer read. */
fun jsonProbe(name: String, annotations: String, extra: String, imports: String = "") = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.context.annotation.Bean;
    import org.springframework.context.annotation.Import;
    import org.springframework.http.MediaType;
    import org.springframework.web.client.RestClient;
    $imports

    import static probe.Observe.observe;

    $annotations
    class $name {
        $extra

        record Person(String firstName) {
        }

        @Autowired
        RestClient.Builder builder;

        @Test
        void json() throws Exception {
            String base = Server.start();
            observe("$name-response", () -> builder.build().post().uri(base + "/json").contentType(MediaType.APPLICATION_JSON).body(new Person("Ada")).retrieve().body(Person.class));
            observe("$name-request", () -> Server.lastBody);
        }
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- pitfalls

fun pitfalls() {
    val markdown = flat(read(pitfallsFile))
    val client = flat(read(clientFile))
    for (boot in listOf(boot35, boot42)) {
        val web = if (boot.startsWith("4.")) boot("spring-boot-starter-webmvc") + boot("spring-boot-starter-restclient") + boot("spring-boot-starter-webclient")
        else boot("spring-boot-starter-web") + boot("spring-boot-starter-webflux")
        val tests = mutableMapOf("ClientProbeTest" to clientProbe(boot))
        if (boot.startsWith("3.")) {
            tests["OwnMapperProbeTest"] = jsonProbe(
                "OwnMapperProbeTest", "@SpringBootTest\n@Import(OwnMapperProbeTest.Mapper.class)",
                "@TestConfiguration(proxyBeanMethods = false)\n    static class Mapper {\n        @Bean\n        ObjectMapper objectMapper() {\n            return new ObjectMapper();\n        }\n    }",
                "import com.fasterxml.jackson.databind.ObjectMapper;",
            )
            tests["BootMapperProbeTest"] = jsonProbe("BootMapperProbeTest", "@SpringBootTest", "")
        }
        val seen = probe("pitfalls-$boot", boot, web + boot("spring-boot-starter-test", "test"), tests)
        val value = { key: String -> seen[key]?.value ?: "not observed" }
        val slow = { key: String -> seen[key]?.slow == true }

        // Timeouts: only the builder of Spring Boot has the read timeout.
        check(value("timeout-builder").startsWith("EXCEPTION org.springframework.web.client.ResourceAccessException") && !slow("timeout-builder"), "On Spring Boot $boot, the builder of Spring Boot should time out, gives ${value("timeout-builder")}")
        for (key in listOf("timeout-create", "timeout-builder-new", "timeout-resttemplate")) {
            check(value(key) == "slow" && slow(key), "On Spring Boot $boot, $key should wait for the slow answer, gives ${value(key)}")
        }
        testedOn(pitfallsFile, "A client from `RestClient.create()`", "3.5", "4.2")

        // Redirects.
        check(value("redirect-builder") == "200", "On Spring Boot $boot, the builder of Spring Boot should follow the redirect, gives ${value("redirect-builder")}")
        check(value("redirect-create") == "302 null", "On Spring Boot $boot, RestClient.create() should return the 302 without a body, gives ${value("redirect-create")}")
        check("the call returns the `302` without an error, and `body()` is empty" in markdown, "pitfalls.md should say that the 302 is returned")
        testedOn(pitfallsFile, "Redirects with `RestClient.create()`", "3.5", "4.2")

        // retrieve() alone sends nothing.
        check(value("lazy-retrieve-only") == "0" && value("lazy-with-terminal") == "1", "On Spring Boot $boot, retrieve() alone should send nothing, sends ${value("lazy-retrieve-only")}, and then ${value("lazy-with-terminal")}")
        testedOn(pitfallsFile, "`retrieve()` without", "3.5", "4.2")

        // Values in the URI.
        check(value("uri-concat") == quote(markdown, "+ \"a&b\")` sends "), "On Spring Boot $boot, the concatenated URI should send ${quote(markdown, "+ \"a&b\")` sends ")}, sends ${value("uri-concat")}")
        check(value("uri-template") == quote(markdown, "A template sends "), "On Spring Boot $boot, the template should send ${quote(markdown, "A template sends ")}, sends ${value("uri-template")}")
        testedOn(pitfallsFile, "Values concatenated into the URI", "3.5", "4.2")

        // The plus sign.
        check(value("uri-plus-queryparam") == quote(markdown, "build())` sends "), "On Spring Boot $boot, queryParam should send ${quote(markdown, "build())` sends ")}, sends ${value("uri-plus-queryparam")}")
        check(value("uri-plus-template") == "q=1%2B1", "On Spring Boot $boot, a template should send q=1%2B1, sends ${value("uri-plus-template")}")
        check(value("mvc-plus-queryparam") == "[" + quote(markdown, "and Spring MVC reads ") + "]", "On Spring Boot $boot, Spring MVC should read ${quote(markdown, "and Spring MVC reads ")}, reads ${value("mvc-plus-queryparam")}")
        check(value("mvc-plus-queryparam-template") == "[1+1]" && value("mvc-plus-template") == "[1+1]", "On Spring Boot $boot, the fixes should send 1+1, send ${value("mvc-plus-queryparam-template")} and ${value("mvc-plus-template")}")
        testedOn(pitfallsFile, "A plus sign in `queryParam`", "3.5", "4.2")
        check(value("mvc-plus-resttemplate") == "[" + quote(markdown, "and the server reads ") + "]", "On Spring Boot $boot, RestTemplate should send a space, sends ${value("mvc-plus-resttemplate")}")
        testedOn(pitfallsFile, "A plus sign in a `RestTemplate` URI variable", "3.5", "4.2")
        check(value("mvc-plus-from-resttemplate") == "[" + quote(client, "`RestClient.create(restTemplate)`, and Spring MVC reads ") + "]", "On Spring Boot $boot, RestClient.create(restTemplate) should send 1+1, sends ${value("mvc-plus-from-resttemplate")}")
        check("and Spring MVC reads `1 1`. `RestClient` sends `q=1%2B1`" in client, "to-rest-client.md should compare the encoding")
        testedOn(clientFile, "A plus sign in a URI variable", "3.5", "4.2")

        // Errors: the body in the message, and the same exceptions for RestTemplate and HTTP interfaces.
        val notFound = "EXCEPTION org.springframework.web.client.HttpClientErrorException\$NotFound"
        check(value("error-restclient").startsWith(notFound) && quote(markdown, "contains the response body: ") in value("error-restclient"), "On Spring Boot $boot, the message should contain ${quote(markdown, "contains the response body: ")}, is ${value("error-restclient")}")
        testedOn(pitfallsFile, "Exception messages in the logs", "3.5", "4.2")
        check(value("error-resttemplate").startsWith(notFound) && value("error-interface").startsWith(notFound), "On Spring Boot $boot, RestTemplate and HTTP interfaces should throw HttpClientErrorException.NotFound, give ${value("error-resttemplate")} and ${value("error-interface")}")
        testedOn(clientFile, "| Errors |", "3.5", "4.2")

        // block() inside WebClient.
        check(value("webclient-block-inside").startsWith("EXCEPTION java.lang.IllegalStateException") && quote(markdown, "block())` fails with ") in value("webclient-block-inside"), "On Spring Boot $boot, block() inside should fail with ${quote(markdown, "block())` fails with ")}, gives ${value("webclient-block-inside")}")
        check(value("webclient-flatmap") == "q=b", "On Spring Boot $boot, flatMap should work, gives ${value("webclient-flatmap")}")
        testedOn(pitfallsFile, "`block()` inside a `WebClient` operator", "3.5", "4.2")

        // An ObjectMapper of your own on Spring Boot 3.5.
        if (boot.startsWith("3.")) {
            val exception = quote(markdown, "an unknown field in a response fails with ")
            check(exception in value("OwnMapperProbeTest-response"), "On Spring Boot $boot, new ObjectMapper() should fail with $exception, gives ${value("OwnMapperProbeTest-response")}")
            check(value("BootMapperProbeTest-response") == "Person[firstName=Ada2]", "On Spring Boot $boot, the mapper of Spring Boot should ignore the unknown field, gives ${value("BootMapperProbeTest-response")}")
            testedOn(pitfallsFile, "An `ObjectMapper` bean built with `new ObjectMapper()`", "3.5")
        }

        // The pool of Apache HttpClient, and its two fixes.
        val fix = quote(markdown, "A `ClientHttpRequestFactoryBuilder` bean: ")
        val factory = if (boot.startsWith("4.")) quote(markdown, "setMaxConnTotal(200))`. Or ") else quote(markdown, "`spring.http.clients.imperative.factory=jdk` (") + "=jdk"
        val pool = probe(
            "pool-$boot", boot,
            (if (boot.startsWith("4.")) boot("spring-boot-starter-restclient") else boot("spring-boot-starter-web")) +
                dependency("org.apache.httpcomponents.client5", "httpclient5") + boot("spring-boot-starter-test", "test"),
            mapOf(
                "PoolProbeTest" to poolProbe("PoolProbeTest", "@SpringBootTest", ""),
                "PoolFixProbeTest" to poolProbe(
                    "PoolFixProbeTest", "@SpringBootTest\n@Import(PoolFixProbeTest.Pool.class)",
                    "@TestConfiguration(proxyBeanMethods = false)\n    static class Pool {\n        @Bean\n        ClientHttpRequestFactoryBuilder<?> clientHttpRequestFactoryBuilder() {\n            return $fix;\n        }\n    }",
                ),
                "PoolFactoryProbeTest" to poolProbe("PoolFactoryProbeTest", "@SpringBootTest(properties = \"$factory\")", ""),
            ),
        )
        val seconds = { key: String -> pool[key]?.value?.toIntOrNull() ?: -1 }
        check(seconds("PoolProbeTest") == 4, "On Spring Boot $boot with Apache HttpClient, 20 calls should take 4 seconds, take ${seconds("PoolProbeTest")}")
        check("20 calls in parallel to one host take 4 times as long as one call" in markdown, "pitfalls.md should say how long the calls take")
        check(seconds("PoolFixProbeTest") == 1, "On Spring Boot $boot, the larger pool should take 1 second, takes ${seconds("PoolFixProbeTest")}")
        check(seconds("PoolFactoryProbeTest") == 1, "On Spring Boot $boot, $factory should take 1 second, takes ${seconds("PoolFactoryProbeTest")}")
        testedOn(pitfallsFile, "Apache HttpClient 5 on the class path", "3.5", "4.2")
    }
}

// ---------------------------------------------------------------- upgrades

fun upgrades() {
    val toFour = flat(read(toFourFile))

    // The search of the upgrade skill finds the files to change and leaves the others.
    val grep = block(read(upgradeFile), "grep ", "bash").trim()
    val samples = work.resolve("grep-samples")
    for ((file, content) in mapOf(
        "src/main/java/a/TemplateClient.java" to "class TemplateClient { RestTemplate template; }",
        "src/main/java/a/StockClient.java" to "@FeignClient(name = \"stock\") interface StockClient { }",
        "src/main/resources/application.properties" to "spring.http.client.read-timeout=2s",
        "src/main/java/a/Customizers.java" to "import org.springframework.boot.web.client.RestClientCustomizer;",
        "src/main/java/a/Settings.java" to "class Settings { Object s = ClientHttpRequestFactorySettings.defaults(); }",
        "src/main/java/a/Converters.java" to "import org.springframework.boot.autoconfigure.http.HttpMessageConverters;",
        "src/main/java/a/Modern.java" to "class Modern { RestClient client; }",
        "src/main/resources/application-new.properties" to "spring.http.clients.read-timeout=2s",
    )) {
        val target = samples.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(content + "\n")
    }
    val found = exec(samples, listOf("sh", "-c", grep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(found == setOf("TemplateClient.java", "StockClient.java", "application.properties", "Customizers.java", "Settings.java", "Converters.java"), "The search of spring-http-clients-upgrade should find the files to change, finds $found")

    // The old timeout property: used by 3.5, ignored by 4.2, and mapped by the properties migrator.
    val oldTimeout = jsonlessTimeoutProbe("spring.http.client.read-timeout")
    val migrator = quote(toFour, "maps the old names at startup and logs ")
    for ((name, boot, extra) in listOf(
        Triple("old-property-$boot35", boot35, ""),
        Triple("old-property-$boot42", boot42, ""),
        Triple("old-property-migrator-$boot42", boot42, boot("spring-boot-properties-migrator", "runtime")),
    )) {
        val dependencies = (if (boot.startsWith("4.")) boot("spring-boot-starter-restclient") else boot("spring-boot-starter-web")) + extra + boot("spring-boot-starter-test", "test")
        val dir = project(name, boot, dependencies, false, probeFiles(mapOf("OldPropertyProbeTest" to oldTimeout)))
        val result = mvnTest(dir)
        check(passed(report(dir, "OldPropertyProbeTest", "probe")), "The probe OldPropertyProbeTest should run in $name:\n${failure(dir, "OldPropertyProbeTest", "probe", result)}")
        val seen = observations(result.output)["old-property"]
        val timedOut = seen?.value?.startsWith("EXCEPTION org.springframework.web.client.ResourceAccessException") == true && !seen.slow
        if (name.startsWith("old-property-4")) {
            check(seen?.value == "slow" && seen.slow, "In $name, spring.http.client.read-timeout should be ignored, gives ${seen?.value}")
        } else {
            check(timedOut, "In $name, spring.http.client.read-timeout should time out, gives ${seen?.value}")
        }
        if ("migrator" in name) check(migrator in result.output, "In $name, the migrator should log: $migrator")
    }
    testedOn(toFourFile, "`spring.http.client.read-timeout` on Spring Boot 4", "3.5", "4.2")

    // The starters that bring the builders.
    for ((starter, type, row) in listOf(
        Triple("spring-boot-starter-web", "org.springframework.web.client.RestClient", "`spring-boot-starter-web` without `spring-boot-starter-restclient`"),
        Triple("spring-boot-starter-webflux", "org.springframework.web.reactive.function.client.WebClient", "`spring-boot-starter-webflux` without `spring-boot-starter-webclient`"),
    )) {
        val message = quote(toFour, "$row | The context does not start: ")
        val test = """
            package probe;

            import org.junit.jupiter.api.Test;
            import org.springframework.beans.factory.annotation.Autowired;
            import org.springframework.boot.test.context.SpringBootTest;

            @SpringBootTest
            class BuilderProbeTest {
                @Autowired
                $type.Builder builder;

                @Test
                void builder() {
                }
            }
        """.trimIndent() + "\n"
        for (boot in listOf(boot35, boot42)) {
            val dir = project("${starter.removePrefix("spring-boot-starter-")}-only-$boot", boot, boot(starter) + boot("spring-boot-starter-test", "test"), false, mapOf("src/main/java/probe/ProbeApp.java" to application("probe").replace("ExampleApplication", "ProbeApp"), "src/test/java/probe/BuilderProbeTest.java" to test))
            val result = mvnTest(dir)
            val report = report(dir, "BuilderProbeTest", "probe")
            if (boot.startsWith("4.")) {
                check(message in report, "On Spring Boot $boot with $starter alone, the context should fail with: $message\n${failure(dir, "BuilderProbeTest", "probe", result)}")
            } else {
                check(passed(report), "On Spring Boot $boot, $starter should bring the builder:\n${failure(dir, "BuilderProbeTest", "probe", result)}")
            }
        }
        testedOn(toFourFile, row, "3.5", "4.2")
    }

    // Jackson: an ObjectMapper bean, the property, and the customizer of Jackson 3.
    val snake = "@TestConfiguration(proxyBeanMethods = false)\n    static class Mapper {\n        @Bean\n        ObjectMapper objectMapper() {\n            return new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);\n        }\n    }"
    val snakeImports = "import com.fasterxml.jackson.databind.ObjectMapper;\nimport com.fasterxml.jackson.databind.PropertyNamingStrategies;"
    val property = quote(toFour, "with a `SNAKE_CASE` naming strategy in the bean, the client sends ") to quote(toFour, "`{\"firstName\":\"Ada\"}` instead of ")
    val fixProperty = quote(toFour, "and there is no error | ")
    for (boot in listOf(boot35, boot42)) {
        val tests = mutableMapOf(
            "OwnObjectMapperProbeTest" to jsonProbe("OwnObjectMapperProbeTest", "@SpringBootTest\n@Import(OwnObjectMapperProbeTest.Mapper.class)", snake, snakeImports),
            "NamingPropertyProbeTest" to jsonProbe("NamingPropertyProbeTest", "@SpringBootTest(properties = \"$fixProperty\")", ""),
        )
        if (boot.startsWith("4.")) {
            tests["NamingCustomizerProbeTest"] = jsonProbe(
                "NamingCustomizerProbeTest", "@SpringBootTest\n@Import(NamingCustomizerProbeTest.Naming.class)",
                "@TestConfiguration(proxyBeanMethods = false)\n    static class Naming {\n        @Bean\n        JsonMapperBuilderCustomizer snakeCase() {\n            return builder -> builder.propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);\n        }\n    }",
                "import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;\nimport tools.jackson.databind.PropertyNamingStrategies;",
            )
        }
        val dependencies = (if (boot.startsWith("4.")) boot("spring-boot-starter-restclient") + dependency("com.fasterxml.jackson.core", "jackson-databind") else boot("spring-boot-starter-web")) + boot("spring-boot-starter-test", "test")
        val seen = probe("jackson-$boot", boot, dependencies, tests)
        val value = { key: String -> seen[key]?.value ?: "not observed" }
        val expected = if (boot.startsWith("4.")) property.first else property.second
        check(value("OwnObjectMapperProbeTest-request") == expected, "On Spring Boot $boot, the client with a SNAKE_CASE ObjectMapper bean should send $expected, sends ${value("OwnObjectMapperProbeTest-request")}")
        check(value("NamingPropertyProbeTest-request") == property.second, "On Spring Boot $boot, $fixProperty should send ${property.second}, sends ${value("NamingPropertyProbeTest-request")}")
        if (boot.startsWith("4.")) check(value("NamingCustomizerProbeTest-request") == property.second, "On Spring Boot $boot, the JsonMapperBuilderCustomizer should send ${property.second}, sends ${value("NamingCustomizerProbeTest-request")}")
    }
    testedOn(toFourFile, "A Jackson 2 `ObjectMapper` bean", "3.5", "4.2")

    // RestTemplate and RestTemplateBuilder: a build that fails on warnings fails on Spring Boot 4.2 only.
    for (boot in listOf(boot35, boot42)) {
        val builderClass = if (boot.startsWith("4.")) "org.springframework.boot.restclient.RestTemplateBuilder" else "org.springframework.boot.web.client.RestTemplateBuilder"
        val legacy = """
            package probe;

            import $builderClass;
            import org.springframework.stereotype.Component;
            import org.springframework.web.client.RestTemplate;

            @Component
            class Legacy {
                private final RestTemplate template;

                Legacy(RestTemplateBuilder builder) {
                    this.template = builder.build();
                }

                String get(String url) {
                    return template.getForObject(url, String.class);
                }
            }
        """.trimIndent() + "\n"
        val dependencies = if (boot.startsWith("4.")) boot("spring-boot-starter-restclient") else boot("spring-boot-starter-web")
        val dir = project("deprecation-$boot", boot, dependencies, false, mapOf("src/main/java/probe/Legacy.java" to legacy, "src/main/java/probe/ProbeApp.java" to application("probe").replace("ExampleApplication", "ProbeApp")))
        val result = exec(dir, mvn("-Dmaven.compiler.failOnWarning=true", "compile"))
        if (boot.startsWith("4.")) {
            check(result.exit != 0 && "marked for removal" in result.output, "On Spring Boot $boot, RestTemplate should fail a build with -Werror:\n${result.tail()}")
        } else {
            check(result.exit == 0, "On Spring Boot $boot, RestTemplate should compile without warnings:\n${result.tail()}")
        }
    }
    testedOn(toFourFile, "`RestTemplate` and `RestTemplateBuilder` on Spring Boot 4.2", "4.2")
}

/** A call to an endpoint that answers after two seconds, with [property] at 500 ms. */
fun jsonlessTimeoutProbe(property: String) = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.web.client.RestClient;

    import static probe.Observe.observe;

    @SpringBootTest(properties = "$property=500ms")
    class OldPropertyProbeTest {
        @Autowired
        RestClient.Builder builder;

        @Test
        void timeout() throws Exception {
            String base = Server.start();
            observe("old-property", () -> builder.build().get().uri(base + "/slow").retrieve().body(String.class));
        }
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-http-clients")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    // The examples call hosts of the reserved .example domain, which do not exist.
    for (url in urls.filterNot { it.removePrefix("https://").substringBefore('/').endsWith(".example") }) {
        val status = try {
            send(url.substringBefore('#')).statusCode()
        } catch (e: IOException) {
            -1
        }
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
work = Files.createTempDirectory("verify-spring-http-clients")
versions()
jars()
checkExamples()
pitfalls()
upgrades()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
