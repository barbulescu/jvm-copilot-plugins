#!/usr/bin/env kotlin
/*
 * Checks the spring-test plugin. Run from the repository root with JDK 21 or newer:
 * kotlin tests/spring-test/VerifySpringTest.main.kts
 *
 * It reads the Spring Boot BOMs from Maven Central and compares them with the skills. It reads the Spring Framework and
 * Spring Boot test JARs: the version in which each feature came, the packages of the test slices in Spring Boot 3.5, 4.0 and
 * 4.2, the test starters, the annotation attributes and the deprecations. Then it builds Maven projects: the examples in
 * patterns.md in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall and each change in behavior on Spring
 * Boot 3.5 and 4.2, and the compile errors of to-4.0.md. It also checks every link. Everything is cached in
 * $TMPDIR/verify-spring-test, with its own local Maven repository, so ~/.m2 stays as it is.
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

val code: Path = Path.of("plugins/spring-test/skills/spring-test-code")
val upgrade: Path = Path.of("plugins/spring-test/skills/spring-test-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val mockitoBeanFile: Path = upgrade.resolve("references/mockito-bean.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-test")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot40 = "4.0.6"
val boot41 = "4.1.4"
val boot42 = "4.2.1"
val framework35 = "6.2.19"
val framework42 = "7.1.1"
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

    check(framework(boot35) == framework35, "Spring Boot $boot35 should manage Spring Framework $framework35, manages ${framework(boot35)}")
    check(framework(boot42) == framework42, "Spring Boot $boot42 should manage Spring Framework $framework42, manages ${framework(boot42)}")
    val pitfalls = flat(read(pitfallsFile))
    check(
        "Boot 3.5 is Spring Boot $boot35 with Spring Framework $framework35, Boot 4.2 is Spring Boot $boot42 with Spring Framework $framework42." in pitfalls,
        "pitfalls.md should name the tested versions",
    )
    val toFour = flat(read(toFourFile))
    val minor = { v: String -> v.substringBeforeLast('.') }
    check(
        "Spring Boot 4.0 brings Spring Framework ${minor(framework("4.0.0"))}, 4.1 brings ${minor(framework("4.1.0"))}, and 4.2 brings ${minor(framework("4.2.0"))}." in toFour,
        "to-4.0.md should name the Spring Framework of Spring Boot 4.0, 4.1 and 4.2",
    )

    // The features table: the Spring Boot version brings the Spring Framework version, and the class comes with it.
    val features = listOf(
        Triple("`@MockitoBean`, `@MockitoSpyBean`, `@TestBean`", "org.springframework.test.context.bean.override.mockito.MockitoBean", "6.1.21"),
        Triple("`MockMvcTester` with AssertJ", "org.springframework.test.web.servlet.assertj.MockMvcTester", "6.1.21"),
        Triple("`DynamicPropertyRegistrar` beans", "org.springframework.test.context.DynamicPropertyRegistrar", "6.1.21"),
        Triple("`RestTestClient`", "org.springframework.test.web.servlet.client.RestTestClient", "6.2.19"),
    )
    for ((text, name, before) in features) {
        val (boot, spring) = featureRow(text)
        check(framework("$boot.0").startsWith("$spring."), "Spring Boot $boot.0 should bring Spring Framework $spring, brings ${framework("$boot.0")}")
        check(!hasClass(springTest(before), name), "$name should not exist in Spring Framework $before")
        check(hasClass(springTest("$spring.0"), name), "$name should exist in Spring Framework $spring.0")
    }
    for (name in listOf("org.springframework.test.context.bean.override.mockito.MockitoSpyBean", "org.springframework.test.context.bean.override.convention.TestBean")) {
        check(!hasClass(springTest("6.1.21"), name) && hasClass(springTest("6.2.0"), name), "$name should come with Spring Framework 6.2")
    }
    val (typesBoot, typesSpring) = featureRow("`@MockitoBean(types = ...)` on the class")
    check(framework(typesBoot) == typesSpring, "Spring Boot $typesBoot should bring Spring Framework $typesSpring, brings ${framework(typesBoot)}")
    val mockitoBean = "org.springframework.test.context.bean.override.mockito.MockitoBean"
    check("types()" !in javap(listOf(springTest("6.2.1")), mockitoBean), "@MockitoBean should have no types attribute in Spring Framework 6.2.1")
    check("types()" in javap(listOf(springTest(typesSpring)), mockitoBean), "@MockitoBean should have a types attribute in Spring Framework $typesSpring")
    check("types()" !in javap(listOf(springTest("6.2.0")), mockitoBean), "@MockitoBean should have no types attribute in Spring Framework 6.2.0")
    testedOn(mockitoBeanFile, "`@MockBean(Foo.class)` on the class", "6.2.0", "6.2.2")
    val (pauseBoot, pauseSpring) = featureRow("Unused contexts pause")
    check(framework("$pauseBoot.0").startsWith("$pauseSpring."), "Spring Boot $pauseBoot.0 should bring Spring Framework $pauseSpring")
    check(featureRow("`RestTestClient`") == ("4.0" to "7.0"), "RestTestClient should come with Spring Boot 4.0")

    // The properties that the skills name.
    val cacheText = entriesText(springTest(framework42), "org/springframework/test/context/cache/") + entriesText(springTest(framework42), "org/springframework/test/context/CacheAware")
    check("spring.test.context.cache.maxSize" in cacheText, "spring.test.context.cache.maxSize should exist in Spring Framework $framework42")
    check("spring.test.context.failure.threshold" in cacheText, "spring.test.context.failure.threshold should exist in Spring Framework $framework42")
    check("(`spring.test.context.cache.maxSize`)" in read(skillFile) && "`spring.test.context.failure.threshold`" in read(pitfallsFile), "The skills should name the cache properties")
}

/** The Spring Boot and Spring Framework versions of a row of the features table. */
fun featureRow(text: String): Pair<String, String> {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") } ?: return "missing" to "missing".also { check(false, "SKILL.md has no feature row $text") }
    val cells = row.split("|").map { it.trim() }
    return cells[2] to cells[3]
}

fun framework(boot: String): String =
    Regex("<spring-framework.version>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun bootPom(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

// ---------------------------------------------------------------- JARs

fun jars() {
    // The new packages: the old class in Spring Boot 3.5, the new one in the module of the row in 4.0 and 4.2.
    val rows = packageRows()
    check(rows.size == 13, "to-4.0.md should have 13 rows of new packages, has ${rows.size}")
    val old = listOf(bootJar("spring-boot-test", boot35), bootJar("spring-boot-test-autoconfigure", boot35))
    for ((before, after, module) in rows) {
        check(old.any { hasClass(it, before) }, "$before should exist in Spring Boot $boot35")
        for (boot in listOf(boot40, boot42)) check(hasClass(bootJar(module, boot), after), "$after should exist in $module $boot")
        check(listOf(boot40, boot42).none { boot -> testModules(boot).any { hasClass(bootJar(it, boot), before) } }, "$before should be gone in Spring Boot 4")
    }

    // Every slice of Spring Boot 4.2 follows the pattern.
    val toFour = flat(read(toFourFile))
    check(
        "The slices of each technology are in `org.springframework.boot.<technology>.test.autoconfigure`, in the module `spring-boot-<technology>-test`." in toFour,
        "to-4.0.md should explain the pattern of the new packages",
    )
    var slices = 0
    for (module in sliceModules(boot42)) {
        val technology = module.removePrefix("spring-boot-").removeSuffix("-test").replace('-', '.')
        for (entry in entries(bootJar(module, boot42)).filter { Regex(".*/[A-Z]\\w*Test\\.class").matches(it) }) {
            slices++
            check(entry.startsWith("org/springframework/boot/" + technology.replace('.', '/') + "/test/autoconfigure/"), "$entry in $module should follow the pattern")
        }
    }
    check(slices >= 15, "Spring Boot $boot42 should have at least 15 slices, has $slices")

    // The classes that keep their packages, and the observability annotations.
    for (name in listOf(
        "org.springframework.boot.test.context.SpringBootTest", "org.springframework.boot.test.context.TestConfiguration",
        "org.springframework.boot.test.autoconfigure.json.JsonTest", "org.springframework.boot.test.web.server.LocalServerPort",
        "org.springframework.boot.test.system.OutputCaptureExtension", "org.springframework.boot.test.context.runner.ApplicationContextRunner",
    )) {
        val simple = "`@" + name.substringAfterLast('.') + "`"
        val plain = "`" + name.substringAfterLast('.') + "`"
        check(simple in toFour || plain in toFour, "to-4.0.md should name ${name.substringAfterLast('.')}")
        check(old.any { hasClass(it, name) } && listOf("spring-boot-test", "spring-boot-test-autoconfigure").any { hasClass(bootJar(it, boot42), name) }, "$name should keep its package")
    }
    check(hasClass(bootJar("spring-boot-test-autoconfigure", boot35), "org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability"), "@AutoConfigureObservability should exist in Spring Boot $boot35")
    check(testModules(boot42).none { entries(bootJar(it, boot42)).any { e -> e.endsWith("/AutoConfigureObservability.class") } }, "@AutoConfigureObservability should be gone in Spring Boot $boot42")
    check(hasClass(bootJar("spring-boot-micrometer-metrics-test", boot42), "org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics"), "@AutoConfigureMetrics should be in spring-boot-micrometer-metrics-test")
    check(hasClass(bootJar("spring-boot-micrometer-tracing-test", boot42), "org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing"), "@AutoConfigureTracing should be in spring-boot-micrometer-tracing-test")

    // The test starters: each exists, brings the main starter and the module of its slices.
    val starters = mapOf(
        "spring-boot-starter-webmvc-test" to listOf("spring-boot-starter-webmvc", "spring-boot-webmvc-test", "spring-boot-resttestclient"),
        "spring-boot-starter-webflux-test" to listOf("spring-boot-starter-webflux", "spring-boot-webflux-test", "spring-boot-webtestclient"),
        "spring-boot-starter-data-jdbc-test" to listOf("spring-boot-starter-data-jdbc", "spring-boot-data-jdbc-test"),
        "spring-boot-starter-jdbc-test" to listOf("spring-boot-starter-jdbc", "spring-boot-jdbc-test"),
        "spring-boot-starter-data-jpa-test" to listOf("spring-boot-starter-data-jpa", "spring-boot-data-jpa-test"),
        "spring-boot-starter-restclient-test" to listOf("spring-boot-starter-restclient", "spring-boot-restclient-test"),
        "spring-boot-starter-security-test" to listOf("spring-boot-starter-security", "spring-boot-security-test"),
    )
    val starterRows = toFourFile.readLines().filter { it.startsWith("| ") && it.trimEnd().endsWith("-test` |") && "spring-boot-starter-" in it }
    check(starterRows.size == starters.size, "to-4.0.md should have ${starters.size} test starters, has ${starterRows.size}")
    for ((starter, needs) in starters) {
        check(starterRows.any { it.trimEnd().endsWith("| `$starter` |") }, "to-4.0.md should name $starter")
        val pom = read(download("org/springframework/boot/$starter/$boot42/$starter-$boot42.pom"))
        for (artifact in needs) check("<artifactId>$artifact</artifactId>" in pom, "$starter $boot42 should bring $artifact")
    }
    val webmvcTest = read(download("org/springframework/boot/spring-boot-starter-webmvc-test/$boot42/spring-boot-starter-webmvc-test-$boot42.pom"))
    check("restclient</artifactId>" !in webmvcTest, "spring-boot-starter-webmvc-test $boot42 should not bring spring-boot-restclient")
    check(
        "org/springframework/boot/restclient/RestTemplateBuilder" in javap(listOf(bootJar("spring-boot-resttestclient", boot42)), "-v", "org.springframework.boot.resttestclient.TestRestTemplate"),
        "TestRestTemplate $boot42 should use the RestTemplateBuilder of spring-boot-restclient",
    )
    val testStarter = read(download("org/springframework/boot/spring-boot-starter-test/$boot42/spring-boot-starter-test-$boot42.pom"))
    for (artifact in listOf("junit-jupiter", "mockito-core", "assertj-core", "spring-boot-test", "awaitility")) check("<artifactId>$artifact</artifactId>" in testStarter, "spring-boot-starter-test should bring $artifact")
    check("-webmvc-test" !in testStarter && "-data-jdbc-test" !in testStarter, "spring-boot-starter-test $boot42 should bring no slice of a technology")

    // Deprecations.
    val testRestTemplate = javap(listOf(bootJar("spring-boot-resttestclient", boot42)), "-v", "org.springframework.boot.resttestclient.TestRestTemplate")
    check(Regex("Deprecated\\(\\s*since=\"4\\.2\\.0\"\\s*forRemoval=true").containsMatchIn(testRestTemplate), "TestRestTemplate should be deprecated for removal since 4.2.0")
    check("Deprecated: true" !in javap(listOf(bootJar("spring-boot-resttestclient", boot41)), "-v", "org.springframework.boot.resttestclient.TestRestTemplate"), "TestRestTemplate should not be deprecated in Spring Boot $boot41")
    check("Deprecated: true" in javap(listOf(bootJar("spring-boot-resttestclient", boot42)), "-v", "org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate"), "@AutoConfigureTestRestTemplate should be deprecated in Spring Boot $boot42")
    for (runner in listOf("org.springframework.test.context.junit4.SpringRunner", "org.springframework.test.context.junit4.SpringJUnit4ClassRunner")) {
        check("Deprecated: true" !in javap(listOf(springTest(framework35)), "-v", runner), "$runner should not be deprecated in Spring Framework $framework35")
        check("Deprecated: true" in javap(listOf(springTest("7.0.0")), "-v", runner), "$runner should be deprecated in Spring Framework 7.0.0")
    }
    testedOn(toFourFile, "`SpringRunner` and `SpringJUnit4ClassRunner`", "6.2", "7.0")
    val extensionConfig = "org.springframework.test.context.junit.jupiter.SpringExtensionConfig"
    check(!hasClass(springTest(framework35), extensionConfig), "@SpringExtensionConfig should not exist in Spring Framework $framework35")
    check("boolean useTestClassScopedExtensionContext()" in javap(listOf(springTest("7.0.0")), extensionConfig), "@SpringExtensionConfig should have useTestClassScopedExtensionContext in Spring Framework 7.0.0")
    check("`@SpringExtensionConfig(useTestClassScopedExtensionContext = true)`" in read(toFourFile), "to-4.0.md should name @SpringExtensionConfig")

    // Annotation attributes.
    val mockBean = javap(listOf(bootJar("spring-boot-test", boot35)), "org.springframework.boot.test.mock.mockito.MockBean")
    val mockitoBean = javap(listOf(springTest(framework35)), "org.springframework.test.context.bean.override.mockito.MockitoBean")
    for (attribute in listOf("name", "extraInterfaces", "serializable", "reset")) {
        check("$attribute()" in mockBean && "$attribute()" in mockitoBean, "@MockBean and @MockitoBean should both have $attribute")
    }
    check("answer()" in mockBean && "answers()" in mockitoBean && "answer()" !in mockitoBean, "@MockBean should have answer and @MockitoBean answers")
    check("classes()" in mockBean && "types()" in mockitoBean, "@MockBean should have classes and @MockitoBean types")
    check("Class<?>[] value()" in mockBean && "String value()" in mockitoBean, "value should be the classes in @MockBean and the name in @MockitoBean")
    check("org.springframework.boot.test.mock.mockito.MockReset reset()" in mockBean && "org.springframework.test.context.bean.override.mockito.MockReset reset()" in mockitoBean, "MockReset should have moved")
    val mockitoRows = mockitoBeanFile.readLines().filter { it.startsWith("| `org.springframework") }
    check(mockitoRows.size == 3, "mockito-bean.md should have 3 rows of classes, has ${mockitoRows.size}")
    for (row in mockitoRows) {
        val (before, after) = spans(row)
        check(hasClass(bootJar("spring-boot-test", boot35), before), "$before should exist in Spring Boot $boot35")
        check(hasClass(springTest(framework35), after) && hasClass(springTest(framework42), after), "$after should exist in Spring Framework $framework35 and $framework42")
        check(!hasClass(bootJar("spring-boot-test", boot42), before), "$before should be gone in Spring Boot $boot42")
    }
    val mockMvc35 = javap(listOf(bootJar("spring-boot-test-autoconfigure", boot35)), "org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc")
    val mockMvc42 = javap(listOf(bootJar("spring-boot-webmvc-test", boot42)), "org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc")
    val htmlUnit = javap(listOf(bootJar("spring-boot-webmvc-test", boot42)), "org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc\$HtmlUnit")
    check("webClientEnabled()" in mockMvc35 && "webDriverEnabled()" in mockMvc35, "@AutoConfigureMockMvc $boot35 should have webClientEnabled and webDriverEnabled")
    check("webClientEnabled()" !in mockMvc42 && "AutoConfigureMockMvc\$HtmlUnit htmlUnit()" in mockMvc42, "@AutoConfigureMockMvc $boot42 should have htmlUnit only")
    check("boolean webClient()" in htmlUnit && "boolean webDriver()" in htmlUnit, "@AutoConfigureMockMvc.HtmlUnit should have webClient and webDriver")
    check("addFilters()" in mockMvc35 && "addFilters()" in mockMvc42, "@AutoConfigureMockMvc should have addFilters")
}

/** The rows of the new packages table: Spring Boot 3.5 class, Spring Boot 4 class, module. */
fun packageRows(): List<Triple<String, String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") }.map { row ->
        val (before, after, module) = spans(row)
        Triple(before, after, module)
    }

/** The modules with the test slices of the technologies: spring-boot-<technology>-test. */
fun sliceModules(boot: String): List<String> =
    Regex("<artifactId>(spring-boot-[a-z0-9-]+-test)</artifactId>").findAll(read(download(bootPom(boot)))).map { it.groupValues[1] }
        .filter { !it.startsWith("spring-boot-starter") }.toSortedSet().toList()

fun testModules(boot: String): List<String> =
    sliceModules(boot) + listOf("spring-boot-test", "spring-boot-test-autoconfigure", "spring-boot-resttestclient", "spring-boot-webtestclient")

fun springTest(version: String): Path = download("org/springframework/spring-test/$version/spring-test-$version.jar")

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
        .replace("BOOT", boot).replace("NAME", name)
        .replace("PROPERTIES", if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "test") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "test") = dependency("org.springframework.boot", artifact, scope)

/** A web application with Spring Security and its tests, as the skills recommend for each version. */
fun webDependencies(boot: String): String =
    if (boot.startsWith("4.")) {
        boot("spring-boot-starter-webmvc", "compile") + boot("spring-boot-starter-security", "compile") +
            boot("spring-boot-starter-webmvc-test") + boot("spring-boot-starter-security-test")
    } else {
        boot("spring-boot-starter-web", "compile") + boot("spring-boot-starter-security", "compile") +
            boot("spring-boot-starter-test") + dependency("org.springframework.security", "spring-security-test")
    }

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

/** Spring Boot 3.5 names, from the table of to-4.0.md. */
fun toBoot3(source: String): String = packageRows().fold(source) { text, (before, after, _) -> text.replace(after, before) }

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean, val since: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> {
    val markdown = read(patternsFile)
    return Regex("```(java|kotlin)\\n// spring-test: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown)
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()
}

fun exampleApplication(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

fun exampleFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> {
    val properties = block(read(patternsFile), "logging.level", "properties")
    return examples.flatMap { example ->
        val folder = if (example.kotlin) "kotlin" else "java"
        val extension = if (example.kotlin) "kt" else "java"
        val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
        listOf(
            "src/test/$folder/${example.packageName}/${example.tests.first()}.$extension" to header + convert(example.source),
            "src/main/java/${example.packageName}/ExampleApplication.java" to exampleApplication(example.packageName),
        )
    }.toMap() + mapOf("src/test/resources/application.properties" to properties)
}

fun exampleDependencies(boot: String): String =
    if (boot.startsWith("4.")) boot("spring-boot-starter-webmvc", "compile") + boot("spring-boot-starter-webmvc-test")
    else boot("spring-boot-starter-web", "compile") + boot("spring-boot-starter-test")

fun checkExamples() {
    val all = examples()
    check(all.count { !it.kotlin && it.since == "3.4" } == 2 && all.count { it.kotlin } == 1 && all.count { it.since == "4.0" } == 1, "patterns.md should have 2 Java and 1 Kotlin examples for 3.4 and 1 for 4.0, has ${all.map { it.since }}")
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.4") }
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, exampleDependencies(boot), kotlin, exampleFiles(chosen, convert))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
        // One context for each example: the composed annotation shares one for its two classes.
        val misses = Regex("missCount = (\\d+)").findAll(result.output).lastOrNull()?.groupValues?.get(1)
        check(misses == chosen.size.toString(), "$name should start ${chosen.size} contexts, one for each example, starts $misses")
        check("Spring test ApplicationContext cache statistics" in result.output && "maxSize = 32" in result.output, "$name should log the cache statistics with maxSize = 32")
    }
}

// ---------------------------------------------------------------- pitfalls

val probeApp = """
    package probe;

    import org.springframework.boot.SpringApplication;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.context.SmartLifecycle;
    import org.springframework.context.annotation.Bean;
    import org.springframework.http.HttpStatus;
    import org.springframework.security.config.Customizer;
    import org.springframework.security.config.annotation.web.builders.HttpSecurity;
    import org.springframework.security.web.SecurityFilterChain;
    import org.springframework.stereotype.Component;
    import org.springframework.stereotype.Service;
    import org.springframework.web.bind.annotation.GetMapping;
    import org.springframework.web.bind.annotation.PathVariable;
    import org.springframework.web.bind.annotation.RestController;
    import org.springframework.web.server.ResponseStatusException;

    @SpringBootApplication
    public class ProbeApp {
        public static void main(String[] args) {
            SpringApplication.run(ProbeApp.class, args);
        }

        @Bean
        SecurityFilterChain security(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(requests -> requests.requestMatchers("/admin/**").authenticated().anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .csrf(csrf -> csrf.disable());
            return http.build();
        }
    }

    @Service
    class GreetingService {
        String greet(String name) {
            return "Hello " + name;
        }
    }

    @RestController
    class GreetingController {
        private final GreetingService service;

        GreetingController(GreetingService service) {
            this.service = service;
        }

        @GetMapping("/greetings/{name}")
        String greet(@PathVariable String name) {
            return service.greet(name);
        }

        @GetMapping("/missing")
        String missing() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such greeting");
        }

        @GetMapping("/admin/stats")
        String stats() {
            return "secret";
        }
    }

    @Component
    class Ticker implements SmartLifecycle {
        static volatile Ticker last;
        private volatile boolean running;

        Ticker() {
            last = this;
        }

        @Override public void start() { running = true; }
        @Override public void stop() { running = false; }
        @Override public boolean isRunning() { return running; }
    }

    class Formatter {
        String format(String text) {
            return "[" + text + "]";
        }
    }
""".trimIndent() + "\n"

val imports = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.ApplicationContext;
    import org.springframework.test.context.bean.override.mockito.MockitoBean;
""".trimIndent()

fun contextTest(name: String, mock: Boolean) = """
    $imports

    @SpringBootTest
    class $name {
        @Autowired ApplicationContext context;
        ${if (mock) "@MockitoBean GreetingService service;" else ""}

        @Test
        void context() {
            System.out.println("OBSERVE $name context=" + System.identityHashCode(context));
        }
    }
"""

fun resetTest(name: String, setup: String) = """
    $imports
    import org.springframework.context.annotation.Import;

    import static org.mockito.ArgumentMatchers.anyString;
    import static org.mockito.Mockito.times;
    import static org.mockito.Mockito.verify;

    @SpringBootTest
    $setup
    class $name {
        @Autowired GreetingController controller;
        ${if ("Import" in setup) "@Autowired GreetingService service;" else "@MockitoBean GreetingService service;"}

        @Test
        void first() {
            controller.greet("Ada");
            verify(service, times(1)).greet(anyString());
        }

        @Test
        void second() {
            controller.greet("Bob");
            verify(service, times(1)).greet(anyString());
        }
    }
"""

fun configMock(name: String, annotation: String, annotationImport: String) = """
    import org.springframework.boot.test.context.TestConfiguration;
    import $annotationImport;

    @TestConfiguration(proxyBeanMethods = false)
    class $name {
        @$annotation
        GreetingService service;
    }
"""

fun configMockTest(name: String, config: String) = """
    $imports
    import org.springframework.context.annotation.Import;
    import org.mockito.Mockito;

    @SpringBootTest
    @Import($config.class)
    class $name {
        @Autowired GreetingService service;

        @Test
        void isItAMock() {
            System.out.println("OBSERVE $name mock=" + Mockito.mockingDetails(service).isMock());
        }
    }
"""

fun spyTest(name: String, annotation: String, annotationImport: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.test.context.SpringBootTest;
    import $annotationImport;

    @SpringBootTest
    class $name {
        @$annotation Formatter formatter;

        @Test
        void spies() {
            System.out.println("OBSERVE $name formatter=" + formatter.format("x"));
        }
    }
"""

fun mockFieldTest(name: String, extension: Boolean) = """
    import org.junit.jupiter.api.Test;
    import org.junit.jupiter.api.extension.ExtendWith;
    import org.mockito.Mock;
    import org.mockito.junit.jupiter.MockitoExtension;
    import org.springframework.boot.test.context.SpringBootTest;

    import java.time.Clock;

    @SpringBootTest
    ${if (extension) "@ExtendWith(MockitoExtension.class)" else ""}
    class $name {
        @Mock Clock clock;

        @Test
        void initialized() {
            System.out.println("OBSERVE $name initialized=" + (clock != null));
        }
    }
"""

fun adminTest(name: String, annotation: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
    import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.test.context.bean.override.mockito.MockitoBean;
    import org.springframework.test.web.servlet.MockMvc;

    import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

    @WebMvcTest(GreetingController.class)
    @Import(ProbeApp.class)
    $annotation
    class $name {
        @Autowired MockMvc mvc;
        @MockitoBean GreetingService service;

        @Test
        void stats() throws Exception {
            System.out.println("OBSERVE $name status=" + mvc.perform(get("/admin/stats")).andReturn().getResponse().getStatus());
        }
    }
"""

val broken = """
    package other;

    import org.springframework.context.annotation.Bean;
    import org.springframework.context.annotation.Configuration;

    @Configuration(proxyBeanMethods = false)
    public class Broken {
        @Bean
        public String failing() {
            throw new IllegalStateException("broken on purpose");
        }
    }
""".trimIndent() + "\n"

fun brokenTest(name: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.test.context.SpringBootTest;
    import other.Broken;

    @SpringBootTest(classes = Broken.class)
    class $name {
        @Test
        void loads() {
        }
    }
"""

fun pauseTest(name: String, context: String, observe: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.test.context.SpringBootTest;

    @SpringBootTest(properties = "context=$context")
    class $name {
        static Ticker ticker;

        @Test
        void running() {
            ${if (name == "PauseATest") "ticker = Ticker.last;" else ""}
            System.out.println("OBSERVE pause $observe=" + PauseATest.ticker.isRunning());
        }
    }
"""

fun injectionTest(name: String, type: String, annotation: String, use: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    ${annotation.substringBefore('|').let { if (it.isEmpty()) "" else "import $it;" }}
    import $type;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    ${annotation.substringAfter('|')}
    class $name {
        @Autowired ${type.substringAfterLast('.')} client;

        @Test
        void injected() {
            System.out.println("OBSERVE $name result=" + $use);
        }
    }
"""

val errorMockMvcTest = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
    import org.springframework.test.web.servlet.MockMvc;
    import org.springframework.test.web.servlet.MvcResult;

    import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

    @SpringBootTest
    @AutoConfigureMockMvc
    class ErrorMockMvcTest {
        @Autowired MockMvc mvc;

        @Test
        void missing() throws Exception {
            MvcResult result = mvc.perform(get("/missing")).andReturn();
            System.out.println("OBSERVE error-mockmvc status=" + result.getResponse().getStatus());
            System.out.println("OBSERVE error-mockmvc body=[" + result.getResponse().getContentAsString() + "]");
        }
    }
"""

val errorServerTest = """
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.web.server.LocalServerPort;

    import java.net.URI;
    import java.net.http.HttpClient;
    import java.net.http.HttpRequest;
    import java.net.http.HttpResponse;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class ErrorServerTest {
        @LocalServerPort int port;

        @Test
        void missing() throws Exception {
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/missing")).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
            System.out.println("OBSERVE error-server status=" + response.statusCode());
            System.out.println("OBSERVE error-server body=[" + response.body().replace(' ', '_') + "]");
        }
    }
"""

val noAutoMockMvcTest = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.test.web.servlet.MockMvc;

    @SpringBootTest
    class NoAutoMockMvcTest {
        @Autowired MockMvc mvc;

        @Test
        void injected() {
            System.out.println("OBSERVE NoAutoMockMvcTest injected=" + (mvc != null));
        }
    }
"""

val htmlUnitTest = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
    import org.springframework.test.web.servlet.MockMvc;

    @SpringBootTest
    HTMLUNIT
    class HtmlUnitTest {
        @Autowired MockMvc mvc;

        @Test
        void injected() {
            System.out.println("OBSERVE HtmlUnitTest injected=" + (mvc != null));
        }
    }
"""

val testRestTemplate = "org.springframework.boot.resttestclient.TestRestTemplate"
val restTestClient = "org.springframework.test.web.servlet.client.RestTestClient"
val restTemplateUse = "client.getForEntity(\"/greetings/Ada\", String.class).getStatusCode().value()"
val restTestClientUse = "client.get().uri(\"/greetings/Ada\").exchange().expectBody(String.class).returnResult().getResponseBody()"

fun commonProbes(): Map<String, String> = mapOf(
    "PlainOneTest" to contextTest("PlainOneTest", false),
    "PlainTwoTest" to contextTest("PlainTwoTest", false),
    "MockedOneTest" to contextTest("MockedOneTest", true),
    "MockedTwoTest" to contextTest("MockedTwoTest", true),
    "MockConfig" to """
        import org.mockito.Mockito;
        import org.springframework.boot.test.context.TestConfiguration;
        import org.springframework.context.annotation.Bean;
        import org.springframework.context.annotation.Primary;

        @TestConfiguration(proxyBeanMethods = false)
        class MockConfig {
            @Bean
            @Primary
            GreetingService mockGreetingService() {
                return Mockito.mock(GreetingService.class);
            }
        }
    """,
    "BeanMockTest" to resetTest("BeanMockTest", "@Import(MockConfig.class)"),
    "MockitoBeanResetTest" to resetTest("MockitoBeanResetTest", ""),
    "FieldMockitoBeanConfig" to configMock("FieldMockitoBeanConfig", "MockitoBean", "org.springframework.test.context.bean.override.mockito.MockitoBean"),
    "ConfigMockitoBeanTest" to configMockTest("ConfigMockitoBeanTest", "FieldMockitoBeanConfig"),
    "SpyMockitoTest" to spyTest("SpyMockitoTest", "MockitoSpyBean", "org.springframework.test.context.bean.override.mockito.MockitoSpyBean"),
    "MockFieldTest" to mockFieldTest("MockFieldTest", false),
    "ErrorMockMvcTest" to errorMockMvcTest,
    "ErrorServerTest" to errorServerTest,
    "AdminFiltersTest" to adminTest("AdminFiltersTest", "@AutoConfigureMockMvc"),
    "AdminNoFiltersTest" to adminTest("AdminNoFiltersTest", "@AutoConfigureMockMvc(addFilters = false)"),
    "BrokenFirstTest" to brokenTest("BrokenFirstTest"),
    "BrokenSecondTest" to brokenTest("BrokenSecondTest"),
    "NoAutoMockMvcTest" to noAutoMockMvcTest,
    "PauseATest" to pauseTest("PauseATest", "a", "a-running"),
    "PauseBTest" to pauseTest("PauseBTest", "b", "a-running-during-b"),
    "PauseCTest" to pauseTest("PauseCTest", "a", "a-running-again"),
    "NoAutoRestTemplateTest" to injectionTest("NoAutoRestTemplateTest", testRestTemplate, "|", restTemplateUse),
)

fun probes35(): Map<String, String> = commonProbes() + mapOf(
    "FieldMockBeanConfig" to configMock("FieldMockBeanConfig", "MockBean", "org.springframework.boot.test.mock.mockito.MockBean"),
    "ConfigMockBeanTest" to configMockTest("ConfigMockBeanTest", "FieldMockBeanConfig"),
    "SpyBeanTest" to spyTest("SpyBeanTest", "SpyBean", "org.springframework.boot.test.mock.mockito.SpyBean"),
)

fun probes42(): Map<String, String> = commonProbes() + mapOf(
    "MockExtensionTest" to mockFieldTest("MockExtensionTest", true),
    "AnnotatedRestTemplateTest" to injectionTest(
        "AnnotatedRestTemplateTest", testRestTemplate,
        "org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate|@AutoConfigureTestRestTemplate", restTemplateUse,
    ),
    "NoAutoRestTestClientTest" to injectionTest("NoAutoRestTestClientTest", restTestClient, "|", restTestClientUse),
    "AnnotatedRestTestClientTest" to injectionTest(
        "AnnotatedRestTestClientTest", restTestClient,
        "org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient|@AutoConfigureRestTestClient", restTestClientUse,
    ),
    "HtmlUnitTest" to htmlUnitTest.replace("HTMLUNIT", spans(toFourFile.readLines().first { it.startsWith("| `@AutoConfigureMockMvc(webClientEnabled") }.split("|")[3]).first()),
)

fun probeFiles(sources: Map<String, String>, convert: (String) -> String): Map<String, String> =
    sources.entries.associate { (name, source) -> "src/test/java/probe/$name.java" to "package probe;\n\n" + convert(source.trimIndent() + "\n") } +
        mapOf(
            "src/main/java/probe/ProbeApp.java" to probeApp,
            "src/test/java/other/Broken.java" to broken,
            "src/test/resources/junit-platform.properties" to "junit.jupiter.testclass.order.default=org.junit.jupiter.api.ClassOrderer\$ClassName\n",
        )

fun pitfalls() {
    val observed = mutableMapOf<String, Map<String, String>>()
    val reports = mutableMapOf<String, (String) -> String>()
    for (boot in listOf(boot35, boot42)) {
        val sources = if (boot.startsWith("3.")) probes35() else probes42()
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val dir = project("pitfalls-$boot", boot, webDependencies(boot), false, probeFiles(sources, convert))
        val result = mvnTest(dir)
        val seen = observations(result.output)
        observed[boot] = seen
        reports[boot] = { test -> report(dir, test, "probe") }
        val on = "on Spring Boot $boot"

        // Contexts: the same mocks share one, different mocks start another.
        check(seen["PlainOneTest context"] != null && seen["PlainOneTest context"] == seen["PlainTwoTest context"], "Classes without mocks should share a context $on")
        check(seen["MockedOneTest context"] != null && seen["MockedOneTest context"] == seen["MockedTwoTest context"], "Classes with the same mocks should share a context $on")
        check(seen["PlainOneTest context"] != seen["MockedOneTest context"], "Classes with other mocks should get another context $on")

        val beanMock = report(dir, "BeanMockTest", "probe")
        val pitfalls = flat(read(pitfallsFile))
        for (part in listOf(quote(pitfalls, "The second test fails with "), quote(pitfalls, "The second test fails with `Wanted 1 time:` and "))) {
            check(part in beanMock, "A Mockito.mock @Bean should keep its calls $on: $part\n${beanMock.take(1500)}")
        }
        check(passed(report(dir, "MockitoBeanResetTest", "probe")), "@MockitoBean should reset the mock after each test $on")
        check(seen["ConfigMockitoBeanTest mock"] == "false", "@MockitoBean in a @TestConfiguration should be ignored $on, mock=${seen["ConfigMockitoBeanTest mock"]}")
        check(result.output.lines().filter { " WARN " in it }.none { "MockitoBean" in it }, "@MockitoBean in a @TestConfiguration should be ignored without a warning $on")

        val spy = report(dir, "SpyMockitoTest", "probe")
        check(quote(pitfalls, "The context does not start: ") in spy, "@MockitoSpyBean without a bean should fail $on:\n${spy.take(1500)}")

        check(seen["error-mockmvc status"] == "404" && seen["error-mockmvc body"] == "[]", "MockMvc should see an empty error body $on")
        val serverBody = seen["error-server body"] ?: ""
        check(seen["error-server status"] == "404" && listOf("\"status\":404", "\"error\":", "\"path\":\"/missing\"").all { it in serverBody }, "The server should send a JSON error $on: $serverBody")
        check(seen["AdminFiltersTest status"] == "401" && seen["AdminNoFiltersTest status"] == "200", "addFilters = false should skip security $on")

        check("broken on purpose" in report(dir, "BrokenFirstTest", "probe"), "The first class should show the cause $on")
        val threshold = quote(pitfalls, "The other classes fail with ")
        check(threshold in report(dir, "BrokenSecondTest", "probe") && "broken on purpose" !in report(dir, "BrokenSecondTest", "probe"), "The second class should fail with '$threshold' $on")

        val noMockMvc = report(dir, "NoAutoMockMvcTest", "probe")
        check(quote(pitfalls, "`@AutoConfigureMockMvc` | ") in noMockMvc, "MockMvc without @AutoConfigureMockMvc should fail $on:\n${noMockMvc.take(1000)}")

        check(seen["pause a-running"] == "true" && seen["pause a-running-again"] == "true", "The first context should run when its tests run $on")
    }
    val (b35, b42) = observed[boot35]!! to observed[boot42]!!
    check(b35["pause a-running-during-b"] == "true", "On Spring Boot $boot35, a cached context should keep running")
    check(b42["pause a-running-during-b"] == "false", "On Spring Boot $boot42, an unused context should pause")
    for (text in listOf(
        "Test classes with different `@MockitoBean` fields", "A `@Bean` method that returns `Mockito.mock(...)`", "`@MockitoBean` on a field of a `@TestConfiguration`",
        "`@MockitoSpyBean` for a type that has no bean", "Error responses tested with MockMvc", "`@AutoConfigureMockMvc(addFilters = false)`",
        "A context that does not start", "`@Autowired MockMvc` in a `@SpringBootTest`", "Message listeners and schedulers",
    )) testedOn(pitfallsFile, text, "3.5", "4.2")

    // The changes of mockito-bean.md and to-4.0.md.
    check(b35["ConfigMockBeanTest mock"] == "true", "On Spring Boot $boot35, @MockBean in a @TestConfiguration should replace the bean")
    check(b35["SpyBeanTest formatter"] == "[x]", "On Spring Boot $boot35, @SpyBean should create a missing bean")
    val mockitoBean = flat(read(mockitoBeanFile))
    check(quote(mockitoBean, "The context does not start: ") in reports[boot42]!!("SpyMockitoTest"), "mockito-bean.md should quote the @MockitoSpyBean error")
    testedOn(mockitoBeanFile, "`@MockBean` on a field of a `@TestConfiguration`", "3.5", "4.2")
    testedOn(mockitoBeanFile, "`@SpyBean` of a type without a bean", "3.5", "4.2")

    check(b35["MockFieldTest initialized"] == "true" && b42["MockFieldTest initialized"] == "false", "@Mock fields should be set on $boot35 and null on $boot42")
    check(b42["MockExtensionTest initialized"] == "true", "MockitoExtension should set @Mock fields on $boot42")
    testedOn(toFourFile, "`@Mock` and `@Captor` fields", "3.5", "4.2")

    val toFour = flat(read(toFourFile))
    check(b35["NoAutoRestTemplateTest result"] == "200", "On Spring Boot $boot35, TestRestTemplate should need no annotation")
    check(quote(toFour, "No bean without an annotation: ") in reports[boot42]!!("NoAutoRestTemplateTest"), "On Spring Boot $boot42, TestRestTemplate should need an annotation")
    val noRestClient = quote(toFour, "without `spring-boot-starter-restclient` | The context does not start: ")
    check(noRestClient in reports[boot42]!!("AnnotatedRestTemplateTest"), "On Spring Boot $boot42, @AutoConfigureTestRestTemplate without spring-boot-restclient should fail with: $noRestClient")
    testedOn(toFourFile, "`TestRestTemplate` in a `@SpringBootTest`", "3.5", "4.2")
    testedOn(toFourFile, "`@AutoConfigureTestRestTemplate` without `spring-boot-starter-restclient`", "4.2")

    // TestRestTemplate with spring-boot-starter-restclient.
    val restTemplateSources = mapOf("AnnotatedRestTemplateTest" to probes42().getValue("AnnotatedRestTemplateTest"))
    val restTemplateDir = project("resttemplate-$boot42", boot42, webDependencies(boot42) + boot("spring-boot-starter-restclient"), false, probeFiles(restTemplateSources) { it })
    val restTemplate = observations(mvnTest(restTemplateDir).output)
    check(restTemplate["AnnotatedRestTemplateTest result"] == "200", "On Spring Boot $boot42, @AutoConfigureTestRestTemplate with spring-boot-starter-restclient should give a TestRestTemplate")
    check("TestRestTemplate` also needs `spring-boot-starter-restclient`" in toFour, "to-4.0.md should say that TestRestTemplate needs spring-boot-starter-restclient")
    check(quote(toFour, "No bean without `@AutoConfigureRestTestClient`: ") in reports[boot42]!!("NoAutoRestTestClientTest"), "On Spring Boot $boot42, RestTestClient should need an annotation")
    check(b42["AnnotatedRestTestClientTest result"] == "Hello", "On Spring Boot $boot42, @AutoConfigureRestTestClient should give a RestTestClient, got ${b42["AnnotatedRestTestClientTest result"]}")
    testedOn(toFourFile, "`RestTestClient` in a `@SpringBootTest`", "4.2")
    check(b42["HtmlUnitTest injected"] == "true", "On Spring Boot $boot42, the htmlUnit attribute of to-4.0.md should compile and run")
    testedOn(toFourFile, "`@AutoConfigureMockMvc(webClientEnabled = false, webDriverEnabled = false)`", "4.2")
    testedOn(toFourFile, "Contexts in the cache", "3.5", "4.2")

    // Spring Security in a slice without the security test starter.
    val securitySources = mapOf("AdminFiltersTest" to adminTest("AdminFiltersTest", "@AutoConfigureMockMvc"))
    val securityDependencies = boot("spring-boot-starter-webmvc", "compile") + boot("spring-boot-starter-security", "compile") +
        boot("spring-boot-starter-webmvc-test") + dependency("org.springframework.security", "spring-security-test")
    val securityDir = project("security-$boot42", boot42, securityDependencies, false, probeFiles(securitySources) { it })
    mvnTest(securityDir)
    val security = report(securityDir, "AdminFiltersTest", "probe")
    check(quote(toFour, "without `spring-boot-starter-security-test` | The context does not start: ") in security,"On Spring Boot $boot42, @WebMvcTest without spring-boot-starter-security-test should fail:\n${security.take(1500)}")
    testedOn(toFourFile, "A `@WebMvcTest` that imports a `SecurityFilterChain`", "4.2")
}

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE (\\S+ \\S+?)=(\\S*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

// ---------------------------------------------------------------- upgrade

fun upgrades() {
    // Compile errors on Spring Boot 4.2 with spring-boot-starter-test only.
    val sources = mapOf(
        "src/test/java/demo/OldMock.java" to "package demo;\n\nimport org.springframework.boot.test.mock.mockito.MockBean;\n\nclass OldMock {\n    @MockBean Runnable task;\n}\n",
        "src/test/java/demo/OldSlice.java" to "package demo;\n\nimport org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;\n\n@WebMvcTest\nclass OldSlice {\n}\n",
        "src/test/java/demo/OldRest.java" to "package demo;\n\nimport org.springframework.boot.test.web.client.TestRestTemplate;\n\nclass OldRest {\n    TestRestTemplate rest;\n}\n",
        "src/test/java/demo/NewSlice.java" to "package demo;\n\nimport org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;\n\n@WebMvcTest\nclass NewSlice {\n}\n",
    )
    val dir = project("compile-$boot42", boot42, boot("spring-boot-starter-webmvc", "compile") + boot("spring-boot-starter-test"), false, sources)
    val result = exec(dir, mvn("test-compile"))
    val section = read(toFourFile).substringAfter("## Does not compile").substringBefore("\n## ")
    val errors = section.lines().filter { it.startsWith("| `") }.map { spans(it.split("|")[1]).first() }
    check(errors.size == 4, "to-4.0.md should list 4 compile errors, lists ${errors.size}")
    for (error in errors) check(error in result.output, "On Spring Boot $boot42, javac should report: $error\n${result.tail()}")

    // The search commands find what they should.
    val upgradeGrep = block(read(upgradeFile), "grep -rlE", "bash").trim()
    val configGrep = block(read(mockitoBeanFile), "grep -rlE", "bash").trim()
    val samples = work.resolve("grep-samples")
    val files = mapOf(
        "src/test/java/a/MockTest.java" to "@SpringBootTest\nclass MockTest {\n    @MockBean Runnable task;\n}\n",
        "src/test/java/a/SliceTest.java" to "import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;\n",
        "src/test/java/a/RunnerTest.java" to "@RunWith(SpringRunner.class)\nclass RunnerTest {\n}\n",
        "src/test/java/a/FieldTest.java" to "class FieldTest {\n    @Mock Clock clock;\n}\n",
        "src/test/java/a/CleanTest.java" to "@SpringBootTest\nclass CleanTest {\n    @MockitoBean Runnable task;\n    @MockitoSpyBean Runnable spy;\n}\n",
        "src/test/java/a/MockConfig.java" to "@TestConfiguration\nclass MockConfig {\n    @MockBean Runnable task;\n}\n",
        "src/test/java/a/ContextTest.java" to "@ContextConfiguration\nclass ContextTest {\n    @MockBean Runnable task;\n}\n",
    )
    for ((file, text) in files) {
        Files.createDirectories(samples.resolve(file).parent)
        samples.resolve(file).writeText(text)
    }
    val found = exec(samples, listOf("sh", "-c", upgradeGrep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(found == setOf("MockTest.java", "SliceTest.java", "RunnerTest.java", "FieldTest.java", "MockConfig.java", "ContextTest.java"), "The search of spring-test-upgrade should find the files to change, finds $found")
    val configs = exec(samples, listOf("sh", "-c", configGrep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(configs == setOf("MockConfig.java"), "The search of mockito-bean.md should find @MockBean in configuration classes only, finds $configs")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-test")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-test")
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
