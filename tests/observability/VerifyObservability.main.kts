#!/usr/bin/env kotlin
/*
 * Checks the observability plugin. Run from the repository root with JDK 21 or newer:
 * kotlin tests/observability/VerifyObservability.main.kts
 *
 * It reads the Spring Boot BOMs from Maven Central and compares them with the skills. It reads the Spring Boot JARs and
 * POMs: the version in which each feature came, the classes, the starters and the properties of Spring Boot 3.5 and
 * 4.2. Then it builds Maven projects: the examples in patterns.md in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe
 * for each pitfall on Spring Boot 3.5 and 4.2, and a probe for each change of the upgrade. It also checks every link.
 * Everything is cached in $TMPDIR/verify-observability, with its own local Maven repository, so ~/.m2 stays as it is.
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

val code: Path = Path.of("plugins/observability/skills/observability-code")
val upgrade: Path = Path.of("plugins/observability/skills/observability-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-observability")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot40 = "4.0.6"
val boot42 = "4.2.1"
val micrometer35 = "1.15.12"
val micrometer42 = "1.18.1"
val tracing35 = "1.5.12"
val tracing42 = "1.8.1"
val otel35 = "1.49.0"
val otel42 = "1.68.0"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

val minor = { v: String -> v.split(".").take(2).joinToString(".") }

// ---------------------------------------------------------------- versions

fun versions() {
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }
    for (line in listOf(boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skills name $line"
    }
    val newestBoot = boots.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestBoot.substringBeforeLast('.'), boot42.substringBeforeLast('.')) > 0) notes += "Spring Boot $newestBoot is out; the skills go up to $boot42"

    for ((boot, expected) in listOf(boot35 to listOf(micrometer35, tracing35, otel35), boot42 to listOf(micrometer42, tracing42, otel42))) {
        check(listOf(micrometer(boot), tracing(boot), otel(boot)) == expected, "Spring Boot $boot should manage Micrometer, Micrometer Tracing and OpenTelemetry $expected")
    }
    check(
        "Boot 3.5 is Spring Boot $boot35 with Micrometer $micrometer35, Micrometer Tracing $tracing35 and OpenTelemetry $otel35, Boot 4.2 is Spring Boot $boot42 with Micrometer $micrometer42, Micrometer Tracing $tracing42 and OpenTelemetry $otel42." in flat(read(pitfallsFile)),
        "pitfalls.md should name the tested versions",
    )

    // The table of versions in SKILL.md.
    val rows = skillFile.readLines().filter { Regex("\\| \\d\\.\\d \\| \\d\\.\\d+ \\| \\d\\.\\d+ \\| \\d\\.\\d+ \\|").matches(it) }
    check(rows.size == 4, "SKILL.md should have 4 rows of versions, has ${rows.size}")
    for (row in rows) {
        val (boot, micrometer, tracing, otel) = row.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        val actual = listOf(minor(micrometer("$boot.0")), minor(tracing("$boot.0")), minor(otel("$boot.0")))
        check(actual == listOf(micrometer, tracing, otel), "Spring Boot $boot should bring Micrometer, Micrometer Tracing and OpenTelemetry ${listOf(micrometer, tracing, otel)}, brings $actual")
    }
    val brings = { boot: String -> "Micrometer ${minor(micrometer(boot))}, Micrometer Tracing ${minor(tracing(boot))} and OpenTelemetry ${minor(otel(boot))}" }
    check(
        "Spring Boot 4.0 brings ${brings("4.0.0")}, 4.1 brings ${brings("4.1.0")}, and 4.2 brings ${brings("4.2.0")}. Spring Boot 3.5 has ${brings(boot35)}." in flat(read(toFourFile)),
        "to-4.0.md should name the versions that Spring Boot 4.0, 4.1 and 4.2 bring",
    )

    // The features table: the Spring Boot version brings the Micrometer version, it has the feature, and the version before does not.
    feature("The Observation API and Micrometer Tracing", "3.0", "1.10") {
        !available("io/micrometer/micrometer-observation/1.9.17/micrometer-observation-1.9.17.pom") &&
            available("io/micrometer/micrometer-observation/1.10.0/micrometer-observation-1.10.0.pom") &&
            tracing("2.7.18") == "none" && tracing("3.0.0") != "none"
    }
    val annotations = "management.observations.annotations.enabled"
    feature("`@Observed`, `@Timed`, `@Counted` with `$annotations`", "3.2.3", "1.12") {
        !hasProperty(metadata(bootJar("spring-boot-actuator-autoconfigure", "3.2.2")), annotations) &&
            hasProperty(metadata(bootJar("spring-boot-actuator-autoconfigure", "3.2.3")), annotations)
    }
    feature("`spring-boot-starter-opentelemetry`", "4.0", "1.16") {
        !available(bootPath("spring-boot-starter-opentelemetry", boot35, "pom")) && available(bootPath("spring-boot-starter-opentelemetry", "4.0.0", "pom"))
    }
    feature("`@AutoConfigureTracing`, `@AutoConfigureMetrics`", "4.0", "1.16") {
        hasClass(bootJar("spring-boot-micrometer-tracing-test", "4.0.0"), "org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing") &&
            hasClass(bootJar("spring-boot-micrometer-metrics-test", "4.0.0"), "org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics") &&
            hasClass(bootJar("spring-boot-test-autoconfigure", boot35), observability) &&
            !hasClass(bootJar("spring-boot-test-autoconfigure", "4.0.0"), observability)
    }
}

val observability = "org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability"

/** A row of the features table: its Spring Boot and Micrometer versions, the Spring Boot version manages that version, and [has] holds. */
fun feature(text: String, boot: String, micrometer: String, has: () -> Boolean) {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") }
    if (row == null) {
        check(false, "SKILL.md has no feature row $text")
        return
    }
    val cells = row.split("|").map { it.trim() }
    check(cells[2] == boot && cells[3] == micrometer, "SKILL.md, $text: should be Spring Boot $boot and Micrometer $micrometer, is ${cells[2]} and ${cells[3]}")
    // A row names a minor version, or the patch version that brought the feature.
    val version = if (boot.count { it == '.' } == 1) "$boot.0" else boot
    check(micrometer(version).startsWith("$micrometer."), "Spring Boot $version should bring Micrometer $micrometer, brings ${micrometer(version)}")
    check(has(), "$text should come with Spring Boot $boot")
}

fun managed(boot: String, property: String): String =
    Regex("<$property>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun micrometer(boot: String): String = managed(boot, "micrometer.version")

fun tracing(boot: String): String = managed(boot, "micrometer-tracing.version")

fun otel(boot: String): String = managed(boot, "opentelemetry.version")

fun bootPom(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

fun bootPath(artifact: String, version: String, extension: String) = "org/springframework/boot/$artifact/$version/$artifact-$version.$extension"

fun available(path: String): Boolean =
    http.send(HttpRequest.newBuilder(URI.create(central + path)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200

// ---------------------------------------------------------------- JARs, POMs and metadata

// Where the classes of Spring Boot 3.5 are, and the modules of Spring Boot 4 that took them over.
val oldModules = listOf("spring-boot-actuator-autoconfigure", "spring-boot-actuator", "spring-boot-test-autoconfigure")

fun jars() {
    val rows = packageRows()
    check(rows.size == 9, "to-4.0.md should have 9 rows of new packages, has ${rows.size}")
    for ((before, after, modules) in rows) {
        check(after.size == modules.size, "to-4.0.md, $before: one module for each class")
        check(oldModules.any { hasClass(bootJar(it, boot35), before) }, "$before should exist in Spring Boot $boot35")
        for ((name, module) in after.zip(modules)) {
            for (boot in listOf(boot40, boot42)) check(hasClass(bootJar(module, boot), name), "$name should exist in $module $boot")
        }
        check((oldModules + modules).none { hasClass(bootJar(it, boot42), before) }, "$before should be gone in Spring Boot $boot42")
    }

    // The starters and what they bring.
    val brings = { artifact: String, module: String -> "<artifactId>$module</artifactId>" in read(download(bootPath(artifact, boot42, "pom"))) }
    for (module in listOf("micrometer-tracing-bridge-otel", "opentelemetry-exporter-otlp", "micrometer-registry-otlp")) {
        check(brings("spring-boot-starter-opentelemetry", module), "spring-boot-starter-opentelemetry should bring $module")
    }
    check(brings("spring-boot-starter-zipkin", "micrometer-tracing-bridge-brave") && brings("spring-boot-starter-zipkin", "spring-boot-zipkin") && brings("spring-boot-zipkin", "zipkin-reporter-brave"), "spring-boot-starter-zipkin should bring micrometer-tracing-bridge-brave and zipkin-reporter-brave")
    for (test in listOf("spring-boot-starter-opentelemetry-test", "spring-boot-starter-zipkin-test")) {
        check(brings(test, "spring-boot-micrometer-tracing-test") && brings(test, "spring-boot-starter-test"), "$test should bring spring-boot-micrometer-tracing-test and spring-boot-starter-test")
    }
    val bom42 = read(download(bootPom(boot42)))
    val bom35 = read(download(bootPom(boot35)))
    check("<artifactId>spring-boot-starter-aspectj</artifactId>" in bom42 && "<artifactId>spring-boot-starter-aop</artifactId>" !in bom42 && "<artifactId>spring-boot-starter-aop</artifactId>" in bom35, "Spring Boot 4.2 should have spring-boot-starter-aspectj and no spring-boot-starter-aop")
    val dependencyRows = toFourFile.readLines().filter { it.startsWith("| `") }.map { spans(it) }.filter { row -> row.isNotEmpty() && row.all { span -> Regex("[a-z0-9-]+").matches(span) || span.startsWith("@") } }
    check(
        dependencyRows == listOf(
            listOf("micrometer-tracing-bridge-otel", "opentelemetry-exporter-otlp", "spring-boot-starter-opentelemetry"),
            listOf("micrometer-tracing-bridge-brave", "zipkin-reporter-brave", "spring-boot-starter-zipkin"),
            listOf("spring-boot-starter-aop", "spring-boot-starter-aspectj"),
            listOf("spring-boot-starter-test", "@AutoConfigureObservability", "spring-boot-starter-opentelemetry-test", "spring-boot-starter-zipkin-test"),
        ),
        "to-4.0.md should list the starters, lists $dependencyRows",
    )
    // On Spring Boot 3.5 the tracing configuration is in spring-boot-actuator-autoconfigure, so it needs the actuator.
    check(hasClass(bootJar("spring-boot-actuator-autoconfigure", boot35), "org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration"), "Spring Boot $boot35 should configure tracing in spring-boot-actuator-autoconfigure")
    check("On Spring Boot 3.5 each of them also needs `spring-boot-starter-actuator`." in flat(read(skillFile)), "SKILL.md should say that Spring Boot 3.5 needs the actuator")

    // Properties: the old name exists in 3.5, and the metadata of 4.2 names the new one as its replacement.
    val properties = propertyRows()
    check(properties.size == 13, "to-4.0.md should have 13 rows of properties, has ${properties.size}")
    val old = properties(metadata(bootJar("spring-boot-actuator-autoconfigure", boot35)))
    val new = newModules.map { properties(metadata(bootJar(it, boot42))) }.fold(mapOf<String, String>()) { all, more -> all + more }
    for ((before, after) in properties) {
        check(old[before]?.let { "\"deprecation\"" !in it } == true, "$before should exist in Spring Boot $boot35")
        check(new[after]?.let { "\"deprecation\"" !in it } == true, "$after should exist in Spring Boot $boot42")
        check(new[before]?.let { field(it, "replacement") } == after, "Spring Boot $boot42 should name $after as the replacement of $before")
    }
    for (name in listOf("management.otlp.metrics.export.url")) {
        check(old[name] != null && new[name]?.let { "\"deprecation\"" !in it } == true, "$name should keep its name in Spring Boot $boot42")
    }
    check("The OTLP metrics keep their names: `management.otlp.metrics.export.url`" in flat(read(toFourFile)), "to-4.0.md should say that the OTLP metrics keep their names")

    // The default sampling.
    val sampling = listOf(boot35 to properties(metadata(bootJar("spring-boot-actuator-autoconfigure", boot35))), boot42 to properties(metadata(bootJar("spring-boot-micrometer-tracing", boot42))))
    for ((boot, metadata) in sampling) {
        val default = metadata["management.tracing.sampling.probability"]?.let { Regex("\"defaultValue\"\\s*:\\s*([0-9.]+)").find(it)?.groupValues?.get(1) }
        check(default == "0.1", "Spring Boot $boot should sample 0.1 by default, samples $default")
    }
}

val newModules = listOf(
    "spring-boot-micrometer-metrics", "spring-boot-micrometer-observation", "spring-boot-micrometer-tracing", "spring-boot-micrometer-tracing-opentelemetry",
    "spring-boot-micrometer-tracing-brave", "spring-boot-opentelemetry", "spring-boot-zipkin",
)

/** The rows of the new packages table: the Spring Boot 3.5 class, the Spring Boot 4 classes, their modules. */
fun packageRows(): List<Triple<String, List<String>, List<String>>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") }.map { row ->
        val cells = row.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        Triple(spans(cells[0]).single(), spans(cells[1]), spans(cells[2]))
    }.filter { it.third.isNotEmpty() }

/** The rows of the properties table: Spring Boot 3.5 name, Spring Boot 4 name. */
fun propertyRows(): List<Pair<String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `management.") }.map { spans(it) }.filter { it.size == 2 }.map { it[0] to it[1] }

fun metadata(jar: Path): String = ZipFile(jar.toFile()).use { zip ->
    zip.getEntry("META-INF/spring-configuration-metadata.json")?.let { entry -> zip.getInputStream(entry).use { String(it.readAllBytes()) } } ?: ""
}

fun hasProperty(metadata: String, name: String): Boolean = Regex("\"name\":\\s*\"${Regex.escape(name)}\"").containsMatchIn(metadata)

/** The objects of the array "properties" of the metadata, by name; the braces are counted outside strings. */
fun properties(metadata: String): Map<String, String> {
    val start = Regex("\"properties\"\\s*:\\s*\\[").find(metadata) ?: return emptyMap()
    val result = mutableMapOf<String, String>()
    var depth = 0
    var inString = false
    var escaped = false
    var begin = -1
    for (i in start.range.last + 1 until metadata.length) {
        val c = metadata[i]
        if (inString) {
            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            continue
        }
        when (c) {
            '"' -> inString = true
            '{' -> {
                if (depth == 0) begin = i
                depth++
            }
            '}' -> {
                depth--
                if (depth == 0) {
                    val item = metadata.substring(begin, i + 1)
                    field(item, "name")?.let { result[it] = item }
                }
            }
            ']' -> if (depth == 0) return result
        }
    }
    return result
}

fun field(item: String, name: String): String? = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(item)?.groupValues?.get(1)

fun bootJar(artifact: String, version: String): Path = download(bootPath(artifact, version, "jar"))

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
        .replace("BOOT", boot).replace("NAME", name).replace("PROPERTIES", if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

/** Tracing over OTLP, the annotations and the tests: the dependencies that patterns.md names. */
fun observabilityDependencies(boot: String): String =
    (if (boot.startsWith("4.")) {
        boot("spring-boot-starter-opentelemetry") + boot("spring-boot-starter-aspectj") + boot("spring-boot-starter-opentelemetry-test", "test")
    } else {
        boot("spring-boot-starter-actuator") + dependency("io.micrometer", "micrometer-tracing-bridge-otel") + dependency("io.opentelemetry", "opentelemetry-exporter-otlp") +
            boot("spring-boot-starter-aop") + boot("spring-boot-starter-test", "test")
    }) + dependency("io.micrometer", "micrometer-observation-test", "test") + dependency("io.opentelemetry", "opentelemetry-sdk-testing", "test")

fun webDependencies(boot: String): String =
    if (boot.startsWith("4.")) boot("spring-boot-starter-webmvc") + boot("spring-boot-starter-restclient") else boot("spring-boot-starter-web")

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

/** Spring Boot 3.5 names: the tables of to-4.0.md, backwards, the longest names first. */
fun toBoot3(source: String): String {
    val pairs = packageRows().flatMap { (before, after, _) -> after.map { it to before } } + propertyRows().map { (before, after) -> after to before }
    val simple = packageRows().flatMap { (before, after, _) -> after.map { it.substringAfterLast('.') to before.substringAfterLast('.') } }.filter { it.first != it.second }
    val qualified = pairs.sortedByDescending { it.first.length }.fold(source) { text, (new, old) -> text.replace(new, old) }
    return simple.fold(qualified) { text, (new, old) -> text.replace(Regex("\\b$new\\b"), old) }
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

fun examples(): List<Example> =
    Regex("```(java|kotlin)\\n// observability: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(patternsFile))
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()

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
        all.count { !it.kotlin && it.since == "3.5" } == 3 && all.count { it.kotlin && it.since == "3.5" } == 1 && all.size == 4,
        "patterns.md should have 3 Java examples and 1 Kotlin example for 3.5, has ${all.map { it.since }}",
    )
    check(
        "They need `spring-boot-starter-opentelemetry` and `spring-boot-starter-aspectj` on Spring Boot 4, `spring-boot-starter-actuator`, `micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp` and `spring-boot-starter-aop` on Spring Boot 3, and for the tests `spring-boot-starter-opentelemetry-test` on Spring Boot 4, `spring-boot-starter-test` on Spring Boot 3, and `micrometer-observation-test` and `opentelemetry-sdk-testing` on both." in flat(read(patternsFile)),
        "patterns.md should name the dependencies of the examples",
    )
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.5") }
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, observabilityDependencies(boot), kotlin, exampleFiles(chosen, convert))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
    }
}

// ---------------------------------------------------------------- probes

val probeObserve = """
    package probe;

    import java.util.concurrent.Callable;

    final class Observe {
        static void observe(String key, Callable<Object> action) {
            String value;
            try {
                value = String.valueOf(action.call());
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                value = "EXCEPTION " + e.getClass().getName() + " :: " + e.getMessage() + " :: ROOT " + root.getClass().getName() + " " + root.getMessage();
            }
            System.out.println("OBSERVE " + key + "=" + value.replace('\n', ' '));
        }
    }
""".trimIndent() + "\n"

val probeSpans = """
    package probe;

    import io.opentelemetry.api.trace.SpanKind;
    import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
    import io.opentelemetry.sdk.trace.SdkTracerProvider;
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.context.annotation.Bean;

    import java.util.concurrent.TimeUnit;

    @TestConfiguration(proxyBeanMethods = false)
    class Spans {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }

        static long servers(SdkTracerProvider provider, InMemorySpanExporter exporter) {
            provider.forceFlush().join(10, TimeUnit.SECONDS);
            return exporter.getFinishedSpanItems().stream().filter(s -> s.getKind() == SpanKind.SERVER).count();
        }
    }
""".trimIndent() + "\n"

val plainApp = "package probe;\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ProbeApp {\n}\n"

val probeApp = """
    package probe;

    import io.micrometer.observation.annotation.Observed;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.stereotype.Service;
    import org.springframework.web.bind.annotation.GetMapping;
    import org.springframework.web.bind.annotation.PathVariable;
    import org.springframework.web.bind.annotation.RestController;

    @SpringBootApplication
    public class ProbeApp {
    }

    @RestController
    class HelloController {
        @GetMapping("/hello")
        String hello() {
            return "hello";
        }

        @GetMapping("/items/{id}")
        String item(@PathVariable String id) {
            return id;
        }
    }

    @Service
    class Greeter {
        @Observed(name = "greeting")
        String greet() {
            return "hi";
        }
    }
""".trimIndent() + "\n"

fun probeFiles(tests: Map<String, String>): Map<String, String> =
    mapOf(
        "src/main/java/probe/ProbeApp.java" to probeApp,
        "src/test/java/probe/Observe.java" to probeObserve,
        "src/test/java/probe/Spans.java" to probeSpans,
    ) + tests.mapKeys { (name, _) -> "src/test/java/probe/$name.java" }

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE ([\\w-]+)=(.*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

/** Runs the probe tests and returns the output and what they observed; each test class must pass. */
fun probe(name: String, boot: String, dependencies: String, tests: Map<String, String>, vararg options: String): Pair<String, Map<String, String>> {
    val dir = project(name, boot, dependencies, false, probeFiles(tests))
    val result = exec(dir, mvn(*options, "test"))
    for (test in tests.keys) check(passed(report(dir, test, "probe")), "The probe $test should run on Spring Boot $boot:\n${failure(dir, test, "probe", result)}")
    return result.output to observations(result.output)
}

val probeImports = """
    package probe;

    import com.sun.net.httpserver.HttpServer;
    import io.micrometer.core.instrument.MeterRegistry;
    import io.micrometer.observation.Observation;
    import io.micrometer.observation.ObservationRegistry;
    import io.micrometer.tracing.Tracer;
    import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
    import io.opentelemetry.sdk.trace.SdkTracerProvider;
    import org.junit.jupiter.api.Test;
    import org.slf4j.Logger;
    import org.slf4j.LoggerFactory;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.boot.test.web.server.LocalServerPort;
    import org.springframework.context.ApplicationContext;
    import org.springframework.context.annotation.Bean;
    import org.springframework.context.annotation.Import;
    import org.springframework.core.task.AsyncTaskExecutor;
    import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
    import org.springframework.test.context.DynamicPropertyRegistry;
    import org.springframework.test.context.DynamicPropertySource;
    import org.springframework.web.client.RestClient;
    import org.springframework.web.client.RestTemplate;

    import java.net.InetSocketAddress;
    import java.util.TreeSet;
    import java.util.concurrent.TimeUnit;
    import java.util.concurrent.atomic.AtomicInteger;
    import java.util.concurrent.atomic.AtomicReference;
    import java.util.function.Consumer;

    import static probe.Observe.observe;

""".trimIndent() + "\n"

/** The annotation that turns the export of spans on in a test. */
fun tracingAnnotation(boot: String) =
    if (boot.startsWith("4.")) "@org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing" else "@$observability"

/** No OTLP export: the tests that collect spans in memory send nothing to localhost:4318. */
fun noOtlp(boot: String) = if (boot.startsWith("4.")) "\"management.tracing.export.otlp.enabled=false\"" else "\"management.otlp.tracing.export.enabled=false\""

fun observabilityProbes(boot: String): Map<String, String> {
    val tracing = tracingAnnotation(boot)
    val noOtlp = noOtlp(boot)
    val metricsAnnotation = if (boot.startsWith("4.")) "@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics" else "@$observability"
    val noOtlpMetrics = if (boot.startsWith("4.")) ", \"management.otlp.metrics.export.enabled=false\"" else ""

    fun observed(name: String, key: String, extra: String) = probeImports + """
        @SpringBootTest(properties = {$noOtlp$extra})
        class $name {
            @Autowired Greeter greeter;
            @Autowired MeterRegistry meters;

            @Test
            void observed() {
                greeter.greet();
                observe("$key", () -> meters.find("greeting").timer() == null ? "none" : meters.find("greeting").timer().count());
            }
        }
    """.trimIndent() + "\n"

    fun sampling(name: String, key: String, extra: String) = probeImports + """
        @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {$noOtlp$extra})
        $tracing
        @Import(Spans.class)
        class $name {
            @Autowired RestClient.Builder builder;
            @Autowired SdkTracerProvider provider;
            @Autowired InMemorySpanExporter exporter;
            @LocalServerPort int port;

            @Test
            void requests() {
                RestClient client = builder.baseUrl("http://localhost:" + port).build();
                for (int i = 0; i < 200; i++) client.get().uri("/hello").retrieve().body(String.class);
                observe("$key", () -> Spans.servers(provider, exporter));
            }
        }
    """.trimIndent() + "\n"

    fun uri(name: String, key: String, body: String) = probeImports + """
        @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {$noOtlp, "spring.application.name=$key"})
        class $name {
            @Autowired RestClient.Builder builder;
            @Autowired MeterRegistry registry;
            @LocalServerPort int port;

            @Test
            void uris() {
                RestClient client = builder.baseUrl("http://localhost:" + port).build();
                $body
                observe("$key", () -> registry.find("http.client.requests").timers().stream().map(t -> t.getId().getTag("uri") + "=" + t.count()).sorted().toList());
            }
        }
    """.trimIndent() + "\n"

    fun headers(name: String, key: String, extra: String) = probeImports + """
        @SpringBootTest(properties = {$noOtlp, "management.tracing.sampling.probability=1.0"$extra})
        $tracing
        class $name {
            @Autowired RestClient.Builder builder;
            @Autowired ObservationRegistry observations;

            String call(Consumer<String> client) throws Exception {
                AtomicReference<TreeSet<String>> seen = new AtomicReference<>();
                HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                server.createContext("/", e -> {
                    TreeSet<String> names = new TreeSet<>();
                    e.getRequestHeaders().keySet().forEach(k -> names.add(k.toLowerCase()));
                    seen.set(names);
                    e.sendResponseHeaders(200, -1);
                    e.close();
                });
                server.start();
                try {
                    String url = "http://localhost:" + server.getAddress().getPort() + "/";
                    Observation.createNotStarted("call", observations).observe(() -> client.accept(url));
                } finally {
                    server.stop(0);
                }
                return seen.get().stream().filter(h -> h.startsWith("x-b3") || h.equals("traceparent") || h.equals("b3")).toList().toString();
            }

            @Test
            void headers() {
                observe("$key", () -> call(url -> builder.build().get().uri(url).retrieve().toBodilessEntity()));
                observe("$key-created", () -> call(url -> RestClient.create().get().uri(url).retrieve().toBodilessEntity()));
                observe("$key-template", () -> call(url -> new RestTemplate().getForEntity(url, String.class)));
            }
        }
    """.trimIndent() + "\n"

    fun async(name: String, key: String, fix: Boolean) = probeImports + """
        @SpringBootTest(properties = {$noOtlp, "management.tracing.sampling.probability=1.0"})
        $tracing
        ${if (fix) "@Import($name.Decorator.class)" else ""}
        class $name {
            ${if (fix) "@TestConfiguration(proxyBeanMethods = false) static class Decorator { @Bean ContextPropagatingTaskDecorator contextPropagatingTaskDecorator() { return new ContextPropagatingTaskDecorator(); } }" else ""}

            @Autowired Tracer tracer;
            @Autowired ObservationRegistry observations;
            @Autowired AsyncTaskExecutor applicationTaskExecutor;

            @Test
            void async() throws Exception {
                Observation.createNotStarted("work", observations).observeChecked(() -> {
                    String outside = tracer.currentSpan().context().traceId();
                    String inside = applicationTaskExecutor.submit(() -> tracer.currentSpan() == null ? "none" : tracer.currentSpan().context().traceId()).get();
                    observe("$key", () -> inside.equals(outside) ? "same" : inside);
                    return null;
                });
            }
        }
    """.trimIndent() + "\n"

    fun otlp(name: String, key: String, property: String, export: Boolean) = probeImports + """
        @SpringBootTest(properties = "management.tracing.sampling.probability=1.0")
        ${if (export) tracing else ""}
        class $name {
            static final AtomicInteger posts = new AtomicInteger();
            static final HttpServer server;

            static {
                try {
                    server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                server.createContext("/", e -> {
                    e.getRequestBody().readAllBytes();
                    posts.incrementAndGet();
                    e.sendResponseHeaders(200, -1);
                    e.close();
                });
                server.start();
            }

            @DynamicPropertySource
            static void endpoint(DynamicPropertyRegistry registry) {
                registry.add("$property", () -> "http://localhost:" + server.getAddress().getPort() + "/v1/traces");
            }

            @Autowired ObservationRegistry observations;
            @Autowired SdkTracerProvider provider;

            @Test
            void export() {
                for (int i = 0; i < 3; i++) Observation.createNotStarted("work", observations).observe(() -> { });
                provider.forceFlush().join(10, TimeUnit.SECONDS);
                observe("$key", posts::get);
            }
        }
    """.trimIndent() + "\n"

    fun metrics(name: String, key: String, annotation: String) = probeImports + """
        @SpringBootTest(properties = {$noOtlp$noOtlpMetrics})
        $annotation
        class $name {
            @Autowired ApplicationContext context;

            @Test
            void registries() {
                observe("$key", () -> context.getBeanNamesForType(io.micrometer.prometheusmetrics.PrometheusMeterRegistry.class).length);
            }
        }
    """.trimIndent() + "\n"

    val oldEndpoint = "management.otlp.tracing.endpoint"
    val newEndpoint = "management.opentelemetry.tracing.export.otlp.endpoint"
    return mapOf(
        "ObservedProbeTest" to observed("ObservedProbeTest", "observed-off", ""),
        "ObservedOnProbeTest" to observed("ObservedOnProbeTest", "observed-on", ", \"management.observations.annotations.enabled=true\""),
        "SamplingProbeTest" to sampling("SamplingProbeTest", "sampling-default", ""),
        "SamplingAllProbeTest" to sampling("SamplingAllProbeTest", "sampling-all", ", \"management.tracing.sampling.probability=1.0\""),
        "UriConcatProbeTest" to uri("UriConcatProbeTest", "uri-concat", "for (int i = 0; i < 150; i++) client.get().uri(\"/items/\" + i).retrieve().body(String.class);\n                for (int i = 0; i < 10; i++) client.get().uri(\"/items/{id}\", i).retrieve().body(String.class);"),
        "UriTemplateProbeTest" to uri("UriTemplateProbeTest", "uri-template", "for (int i = 0; i < 150; i++) client.get().uri(\"/items/{id}\", i).retrieve().body(String.class);"),
        "UriCreatedProbeTest" to uri(
            "UriCreatedProbeTest", "uri-created",
            "for (int i = 0; i < 5; i++) RestClient.create().get().uri(\"http://localhost:\" + port + \"/hello\").retrieve().body(String.class);\n" +
                "                for (int i = 0; i < 5; i++) new RestTemplate().getForObject(\"http://localhost:\" + port + \"/hello\", String.class);\n" +
                "                for (int i = 0; i < 5; i++) client.get().uri(\"/hello\").retrieve().body(String.class);",
        ),
        "HeadersProbeTest" to headers("HeadersProbeTest", "headers-default", ""),
        "HeadersB3ProbeTest" to headers("HeadersB3ProbeTest", "headers-b3", ", \"management.tracing.propagation.produce=w3c,b3\""),
        "HeadersB3MultiProbeTest" to headers("HeadersB3MultiProbeTest", "headers-b3-multi", ", \"management.tracing.propagation.produce=w3c,b3_multi\""),
        "AsyncProbeTest" to async("AsyncProbeTest", "async", false),
        "AsyncFixProbeTest" to async("AsyncFixProbeTest", "async-fix", true),
        "CardinalityProbeTest" to probeImports + """
            @SpringBootTest(properties = {$noOtlp, "spring.application.name=cardinality"})
            class CardinalityProbeTest {
                @Autowired ObservationRegistry observations;
                @Autowired MeterRegistry meters;

                @Test
                void tags() {
                    for (int i = 0; i < 50; i++) Observation.createNotStarted("checkout.low", observations).lowCardinalityKeyValue("user.id", "u-" + i).observe(() -> { });
                    for (int i = 0; i < 50; i++) Observation.createNotStarted("checkout.high", observations).highCardinalityKeyValue("user.id", "u-" + i).observe(() -> { });
                    observe("cardinality-low", () -> meters.find("checkout.low").timers().size());
                    observe("cardinality-high", () -> meters.find("checkout.high").timers().size() + " " + meters.find("checkout.high").timers().iterator().next().getId().getTags());
                }
            }
        """.trimIndent() + "\n",
        "OtlpOldProbeTest" to otlp("OtlpOldProbeTest", "otlp-old", oldEndpoint, true),
        "OtlpNewProbeTest" to otlp("OtlpNewProbeTest", "otlp-new", newEndpoint, true),
        "OtlpInTestProbeTest" to otlp("OtlpInTestProbeTest", "otlp-in-test", if (boot.startsWith("4.")) newEndpoint else oldEndpoint, false),
        "MetricsInTestProbeTest" to metrics("MetricsInTestProbeTest", "metrics-in-test", ""),
        "MetricsExportProbeTest" to metrics("MetricsExportProbeTest", "metrics-export", metricsAnnotation),
    )
}

/** Logback is set up once in a JVM, so each of these runs in its own JVM. */
fun logProbes(boot: String): Map<String, String> {
    fun log(name: String, key: String, pattern: String?) = probeImports + """
        @SpringBootTest(properties = {${noOtlp(boot)}, "management.tracing.sampling.probability=1.0"${if (pattern != null) ", \"logging.pattern.console=$pattern\"" else ""}})
        ${tracingAnnotation(boot)}
        class $name {
            static final Logger log = LoggerFactory.getLogger($name.class);

            @Autowired Tracer tracer;
            @Autowired ObservationRegistry observations;

            @Test
            void log() {
                Observation.createNotStarted("work", observations).observe(() -> {
                    observe("$key", () -> tracer.currentSpan().context().traceId());
                    log.info("LOGGED-$key");
                });
            }
        }
    """.trimIndent() + "\n"
    return mapOf(
        "LogDefaultProbeTest" to log("LogDefaultProbeTest", "log-default", null),
        "LogPlainProbeTest" to log("LogPlainProbeTest", "log-plain", "%-5level %logger{20} - %msg%n"),
        "LogCorrelationProbeTest" to log("LogCorrelationProbeTest", "log-correlation", "%-5level %correlationId%logger{20} - %msg%n"),
    )
}

fun probeDependencies(boot: String) =
    observabilityDependencies(boot) + webDependencies(boot) + dependency("io.micrometer", "micrometer-registry-prometheus")

// ---------------------------------------------------------------- pitfalls

fun pitfalls() {
    val markdown = flat(read(pitfallsFile))
    for (boot in listOf(boot35, boot42)) {
        val (output, seen) = probe("pitfalls-$boot", boot, probeDependencies(boot), observabilityProbes(boot))
        val value = { key: String -> seen[key] ?: "not observed" }

        check(value("observed-off") == "none" && value("observed-on") == "1", "On Spring Boot $boot, @Observed should record nothing without the property and a timer with it, gives ${value("observed-off")} and ${value("observed-on")}")
        testedOn(pitfallsFile, "`@Observed` without", "3.5", "4.2")

        // 1 in 10 of 200 requests: 20 on average; 2 to 50 leaves room for chance.
        val sampled = value("sampling-default").toIntOrNull() ?: -1
        check(sampled in 2..50, "On Spring Boot $boot, about 20 of 200 requests should have a span, $sampled have")
        check((value("sampling-all").toIntOrNull() ?: -1) >= 200, "On Spring Boot $boot, each of 200 requests should have a span with probability 1.0, ${value("sampling-all")} have")
        check("`management.tracing.sampling.probability` is `0.1`: about 1 request in 10 has a trace" in markdown, "pitfalls.md should name the default sampling")
        testedOn(pitfallsFile, "The default sampling", "3.5", "4.2")

        val uris = value("uri-concat").removeSurrounding("[", "]").split(", ")
        check(uris.count { Regex("/items/\\d+=1").matches(it) } == 100 && uris.none { it.startsWith("/items/{id}") }, "On Spring Boot $boot, 100 concatenated URIs and no template should be recorded, are ${value("uri-concat").take(300)}")
        val warning = quote(markdown, "After 100 values Spring Boot logs ")
        check(warning in output, "On Spring Boot $boot, the log should say $warning")
        check(value("uri-template") == "[/items/{id}=150]", "On Spring Boot $boot, a template should give one value, gives ${value("uri-template")}")
        testedOn(pitfallsFile, "A URI built by concatenation", "3.5", "4.2")

        check(value("uri-created") == "[/hello=5]", "On Spring Boot $boot, only the client of the builder should record requests, records ${value("uri-created")}")
        check(value("headers-default") == "[traceparent]" && value("headers-default-created") == "[]" && value("headers-default-template") == "[]", "On Spring Boot $boot, only the client of the builder should send traceparent, sends ${value("headers-default")}, ${value("headers-default-created")} and ${value("headers-default-template")}")
        testedOn(pitfallsFile, "`RestClient.create()` or `new RestTemplate()`", "3.5", "4.2")

        check(value("async") == "none" && value("async-fix") == "same", "On Spring Boot $boot, the executor should lose the trace and keep it with the decorator, gives ${value("async")} and ${value("async-fix")}")
        testedOn(pitfallsFile, "Work on another thread", "3.5", "4.2")

        check(value("headers-b3") == "[b3, traceparent]" && value("headers-b3-multi") == "[traceparent, x-b3-sampled, x-b3-spanid, x-b3-traceid]", "On Spring Boot $boot, w3c,b3 and w3c,b3_multi should send the B3 headers, send ${value("headers-b3")} and ${value("headers-b3-multi")}")
        check("`management.tracing.propagation.produce=w3c,b3_multi` sends `traceparent` and the `X-B3-*` headers, `w3c,b3` sends `traceparent` and the single `b3` header" in markdown, "pitfalls.md should name the B3 settings")
        testedOn(pitfallsFile, "reads only B3 headers", "3.5", "4.2")

        check(value("cardinality-low") == "50" && value("cardinality-high").startsWith("1 ") && "user.id" !in value("cardinality-high"), "On Spring Boot $boot, 50 IDs should give 50 timers as low and 1 as high cardinality, give ${value("cardinality-low")} and ${value("cardinality-high")}")
        testedOn(pitfallsFile, "An ID as a low cardinality key value", "3.5", "4.2")

        // Export in tests: off without the annotation, on with it.
        val exported = if (boot.startsWith("4.")) value("otlp-new") else value("otlp-old")
        check(value("otlp-in-test") == "0" && (exported.toIntOrNull() ?: 0) >= 1, "On Spring Boot $boot, spans should reach the collector only with the annotation, gives ${value("otlp-in-test")} and $exported")
        check(value("metrics-in-test") == "0" && value("metrics-export") == "1", "On Spring Boot $boot, the Prometheus registry should exist only with the annotation, gives ${value("metrics-in-test")} and ${value("metrics-export")}")
        testedOn(pitfallsFile, "A `@SpringBootTest` that should export", "3.5", "4.2")

        // The old name of the OTLP endpoint: Spring Boot 4 ignores it.
        val old = value("otlp-old").toIntOrNull() ?: -1
        check(if (boot.startsWith("4.")) old == 0 else old >= 1, "On Spring Boot $boot, management.otlp.tracing.endpoint should ${if (boot.startsWith("4.")) "be ignored" else "work"}, ${value("otlp-old")} requests")

        // Logs: the trace ID in the line of the default pattern and of %correlationId, not in a custom pattern without it.
        val (logOutput, logSeen) = probe("logs-$boot", boot, probeDependencies(boot), logProbes(boot), "-DreuseForks=false")
        val line = { key: String -> logOutput.lines().firstOrNull { it.endsWith("LOGGED-$key") } ?: "no line" }
        val id = { key: String -> logSeen[key] ?: "not observed" }
        check(id("log-default") in line("log-default") && "[${id("log-correlation")}-" in line("log-correlation") && id("log-plain") !in line("log-plain") && line("log-plain") != "no line",
            "On Spring Boot $boot, the trace ID should be in the default and the %correlationId lines only: ${line("log-default")} / ${line("log-correlation")} / ${line("log-plain")}")
        check("Add `%correlationId` to the pattern: it writes `[<trace ID>-<span ID>] `" in markdown, "pitfalls.md should name %correlationId")
        testedOn(pitfallsFile, "A custom `logging.pattern.console`", "3.5", "4.2")
    }
    testedOn(toFourFile, "An old property name", "3.5", "4.2")
}

// ---------------------------------------------------------------- upgrades

fun upgrades() {
    // The search of the upgrade skill finds the files to change and leaves the others.
    val grep = block(read(upgradeFile), "grep ", "bash").trim()
    val samples = work.resolve("grep-samples")
    for ((file, content) in mapOf(
        "pom.xml" to "<dependency><groupId>io.micrometer</groupId><artifactId>micrometer-tracing-bridge-otel</artifactId></dependency>",
        "gradle/libs.versions.toml" to "aop = { module = \"org.springframework.boot:spring-boot-starter-aop\" }",
        "build.gradle.kts" to "implementation(\"org.springframework.boot:spring-boot-starter-opentelemetry\")",
        "src/main/resources/application.properties" to "management.otlp.tracing.endpoint=http://collector:4318/v1/traces",
        "src/main/resources/application.yml" to "management.zipkin.tracing.endpoint: http://zipkin:9411/api/v2/spans",
        "src/main/resources/tracing.properties" to "management.tracing.enabled=false",
        "src/main/java/a/DiskHealth.java" to "import org.springframework.boot.actuate.health.AbstractHealthIndicator;",
        "src/main/java/a/Tags.java" to "import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;",
        "src/test/java/a/TracingTest.java" to "@AutoConfigureObservability class TracingTest { }",
        "src/main/resources/new.properties" to "management.opentelemetry.tracing.export.otlp.endpoint=http://collector:4318/v1/traces\nmanagement.tracing.sampling.probability=1.0\nmanagement.otlp.metrics.export.url=http://collector:4318/v1/metrics",
        "src/main/java/a/NewHealth.java" to "import org.springframework.boot.health.contributor.AbstractHealthIndicator;",
        "src/test/java/a/NewTracingTest.java" to "@AutoConfigureTracing class NewTracingTest { }",
    )) {
        val target = samples.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(content + "\n")
    }
    val found = exec(samples, listOf("sh", "-c", grep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(
        found == setOf("pom.xml", "libs.versions.toml", "application.properties", "application.yml", "tracing.properties", "DiskHealth.java", "Tags.java", "TracingTest.java"),
        "The search of observability-upgrade should find the files to change, finds $found",
    )

    // The tracing dependencies of 3.5 on both versions: a tracer and traceparent on 3.5, none on 4.2.
    val oldDependencies = { boot: String -> probeImports + """
        @SpringBootTest(properties = "management.tracing.sampling.probability=1.0")
        ${if (boot.startsWith("3.")) "@$observability" else ""}
        class OldDependenciesProbeTest {
            @Autowired ApplicationContext context;
            @Autowired RestClient.Builder builder;

            @Test
            void tracing() throws Exception {
                observe("old-tracers", () -> context.getBeanNamesForType(Tracer.class).length);
                AtomicReference<TreeSet<String>> seen = new AtomicReference<>();
                HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
                server.createContext("/", e -> {
                    TreeSet<String> names = new TreeSet<>();
                    e.getRequestHeaders().keySet().forEach(k -> names.add(k.toLowerCase()));
                    seen.set(names);
                    e.sendResponseHeaders(200, -1);
                    e.close();
                });
                server.start();
                try {
                    builder.build().get().uri("http://localhost:" + server.getAddress().getPort() + "/").retrieve().toBodilessEntity();
                } finally {
                    server.stop(0);
                }
                observe("old-headers", () -> seen.get().stream().filter(h -> h.equals("traceparent")).toList());
            }
        }
    """.trimIndent() + "\n" }
    for (boot in listOf(boot35, boot42)) {
        val dependencies = webDependencies(boot) + boot("spring-boot-starter-actuator") + dependency("io.micrometer", "micrometer-tracing-bridge-otel") +
            dependency("io.opentelemetry", "opentelemetry-exporter-otlp") + boot("spring-boot-starter-test", "test") + dependency("io.opentelemetry", "opentelemetry-sdk-testing", "test")
        val (_, seen) = probe("old-dependencies-$boot", boot, dependencies, mapOf("OldDependenciesProbeTest" to oldDependencies(boot)))
        val expected = if (boot.startsWith("4.")) "0" to "[]" else "1" to "[traceparent]"
        check(seen["old-tracers"] == expected.first && seen["old-headers"] == expected.second, "On Spring Boot $boot with the tracing dependencies of 3.5, there should be ${expected.first} Tracer and the headers ${expected.second}, gives ${seen["old-tracers"]} and ${seen["old-headers"]}")
    }
    testedOn(toFourFile, "The tracing dependencies of Spring Boot 3.5 on Spring Boot 4", "3.5", "4.2")

    // The property migrator names the old property.
    val migrator = """
        package probe;

        import org.junit.jupiter.api.Test;
        import org.springframework.boot.test.context.SpringBootTest;

        @SpringBootTest
        class MigratorProbeTest {
            @Test
            void starts() {
            }
        }
    """.trimIndent() + "\n"
    val migratorDir = project(
        "migrator-$boot42", boot42, observabilityDependencies(boot42) + boot("spring-boot-properties-migrator", "runtime"),
        false,
        mapOf(
            "src/main/java/probe/ProbeApp.java" to plainApp,
            "src/test/java/probe/MigratorProbeTest.java" to migrator,
            "src/main/resources/application.properties" to "management.otlp.tracing.endpoint=http://localhost:4318/v1/traces\n",
        ),
    )
    val migrated = mvnTest(migratorDir)
    val renamed = quote(flat(read(toFourFile)), "`spring-boot-properties-migrator` logs ")
    check(passed(report(migratorDir, "MigratorProbeTest", "probe")), "The migrator probe should run on Spring Boot $boot42:\n${migrated.tail()}")
    check(renamed in migrated.output && "management.otlp.tracing.endpoint" in migrated.output.substringAfter(renamed), "On Spring Boot $boot42, the migrator should log $renamed with management.otlp.tracing.endpoint:\n${migrated.tail()}")

    // The classes of the new packages: the same code compiles on 4.2, and with the old packages on 3.5.
    val monitoring = """
        package probe;

        import io.micrometer.core.instrument.MeterRegistry;
        import io.micrometer.observation.ObservationRegistry;
        import org.springframework.boot.health.contributor.AbstractHealthIndicator;
        import org.springframework.boot.health.contributor.Health;
        import org.springframework.boot.health.contributor.HealthIndicator;
        import org.springframework.boot.health.contributor.Status;
        import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
        import org.springframework.boot.micrometer.observation.autoconfigure.ObservationRegistryCustomizer;
        import org.springframework.context.annotation.Bean;
        import org.springframework.context.annotation.Configuration;

        @Configuration(proxyBeanMethods = false)
        class Monitoring {
            @Bean
            MeterRegistryCustomizer<MeterRegistry> commonTags() {
                return registry -> registry.config().commonTags("application", "shop");
            }

            @Bean
            ObservationRegistryCustomizer<ObservationRegistry> noSecurity() {
                return registry -> registry.observationConfig().observationPredicate((name, context) -> !name.startsWith("spring.security"));
            }

            @Bean
            HealthIndicator disk() {
                return new AbstractHealthIndicator() {
                    @Override
                    protected void doHealthCheck(Health.Builder builder) {
                        builder.status(Status.UP).withDetail("free", 42);
                    }
                };
            }
        }
    """.trimIndent() + "\n"
    for (boot in listOf(boot35, boot42)) {
        val source = if (boot.startsWith("3.")) toBoot3(monitoring) else monitoring
        val dir = project("packages-$boot", boot, observabilityDependencies(boot) + (if (boot.startsWith("4.")) boot("spring-boot-starter-actuator") else ""), false, mapOf("src/main/java/probe/Monitoring.java" to source, "src/main/java/probe/ProbeApp.java" to plainApp))
        val result = exec(dir, mvn("compile"))
        check(result.exit == 0, "On Spring Boot $boot, the classes of the new packages table should compile:\n${result.tail()}")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/observability")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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
work = Files.createTempDirectory("verify-observability")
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
