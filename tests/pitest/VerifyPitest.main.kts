#!/usr/bin/env kotlin
/*
 * Checks the pitest plugin. Run from the repository root with JDK 25:
 * kotlin tests/pitest/VerifyPitest.main.kts
 *
 * It reads from Maven Central and the Gradle Plugin Portal the newest releases of PIT, its JUnit plugin and the Gradle
 * plugin, the Java version that each PIT line needs and the parameters of the Maven plugin. Then it builds sample
 * projects in Java and Kotlin, for Maven and for Gradle, with the setup blocks and commands of pitest-run, runs PIT on
 * them with a probe for each pitfall, and runs PIT on each example of pitest-improve-tests to compare the mutants with
 * what the page says. With JDK 11 and JDK 8 found in JAVA_HOME_11_X64 and JAVA_HOME_8_X64, or in ~/.sdkman, it also
 * runs the older PIT lines. It checks every link. Maven and Gradle are cached in $TMPDIR/verify-pitest, with their own
 * local Maven repository and Gradle home. It needs no Docker.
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
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val run: Path = Path.of("plugins/pitest/skills/pitest-run")
val improve: Path = Path.of("plugins/pitest/skills/pitest-improve-tests")
val runFile: Path = run.resolve("SKILL.md")
val setupFile: Path = run.resolve("references/setup.md")
val pitfallsFile: Path = run.resolve("references/pitfalls.md")
val improveFile: Path = improve.resolve("SKILL.md")
val examplesFile: Path = improve.resolve("references/examples.md")
val central = "https://repo1.maven.org/maven2/"
val portal = "https://plugins.gradle.org/m2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-pitest")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val pit = "1.31.1"
val pitJava11 = "1.30.2"
val pitJava8 = "1.17.4"
val junitPlugin = "1.2.3"
val gradlePlugin = "1.19.0"
val junit = "6.1.3"
val junit5 = "5.13.4"
val kotlinVersion = "2.5.0"
val lombok = "1.18.48"
val gradleVersion = "9.9.4"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

/** The class file version of a class in a jar from Maven Central. */
fun classVersion(path: String, entry: String): Int = ZipFile(download(path).toFile()).use { zip ->
    val bytes = zip.getInputStream(zip.getEntry(entry)).readAllBytes()
    ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
}

fun pitClass(version: String): Int = classVersion("org/pitest/pitest-maven/$version/pitest-maven-$version.jar", "org/pitest/maven/PitMojo.class")

fun versions() {
    val skill = flat(read(runFile))
    val newestPit = newest(versionsOf("org/pitest/pitest-maven"), "")
    if (newestPit != pit) notes += "Maven Central has pitest-maven $newestPit, the skills name $pit"
    val newestJunit = newest(versionsOf("org/pitest/pitest-junit5-plugin"), "")
    if (newestJunit != junitPlugin) notes += "Maven Central has pitest-junit5-plugin $newestJunit, the skills name $junitPlugin"
    val newestGradle = newest(versionsOf("info/solidsoft/pitest/info.solidsoft.pitest.gradle.plugin", portal), "")
    if (newestGradle != gradlePlugin) notes += "The Gradle Plugin Portal has info.solidsoft.pitest $newestGradle, the skills name $gradlePlugin"
    check("| `org.pitest:pitest-maven` | $pit |" in skill, "pitest-run should name pitest-maven $pit")
    check("| `info.solidsoft.pitest` Gradle plugin | $gradlePlugin |" in skill, "pitest-run should name the Gradle plugin $gradlePlugin")
    check("| `org.pitest:pitest-junit5-plugin` | $junitPlugin |" in skill, "pitest-run should name pitest-junit5-plugin $junitPlugin")

    // The Java that each PIT line needs: 1.31.0 moved to Java 16, 1.18.0 to Java 11
    val all = versionsOf("org/pitest/pitest-maven")
    check(pitClass(pit) == 60 && pitClass("1.31.0") == 60, "PIT $pit and 1.31.0 should be compiled for Java 16: ${pitClass(pit)}")
    check(newest(all.filter { compare(it, "1.31.0") < 0 }, "") == pitJava11 && pitClass(pitJava11) == 55, "PIT $pitJava11 should be the last for Java 11: ${pitClass(pitJava11)}")
    check(newest(all.filter { compare(it, "1.18.0") < 0 }, "") == pitJava8 && pitClass(pitJava8) == 52 && pitClass("1.18.0") == 55, "PIT $pitJava8 should be the last for Java 8")
    check("Needs Java 16 or newer to run the build, since 1.31.0; $pitJava11 is the last for Java 11 and $pitJava8 the last for Java 8" in skill, "pitest-run should name the Java that each PIT line needs")

    // The Maven plugin: its goals and parameters
    val descriptor = ZipFile(download("org/pitest/pitest-maven/$pit/pitest-maven-$pit.jar").toFile()).use { zip ->
        zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes().decodeToString()
    }
    val goals = Regex("<goal>(\\w+)</goal>").findAll(descriptor).map { it.groupValues[1] }.toSet()
    check(goals == setOf("help", "mutationCoverage", "report"), "pitest-maven $pit should have no scm goal: $goals")
    check("the SCM goal was removed in 1.18.0" in skill && "`withHistory` needs a history plugin since 1.23.0" in skill, "pitest-run should say that there is no free incremental run")
    check(Regex("<skipFailingTests implementation=\"boolean\" default-value=\"false\"/>").containsMatchIn(descriptor), "skipFailingTests should have no property")
    check("<skip implementation=\"boolean\" default-value=\"false\">\${skipPitest}</skip>" in descriptor, "skip should read skipPitest")
    check("<timestampedReports implementation=\"boolean\" default-value=\"false\">" in descriptor, "timestampedReports should be false by default")
}

// ---------------------------------------------------------------- samples

val discount = $$"""
package com.acme.pricing;

public class Discount {
    public long priceAfter(long price, int percent) {
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be between 0 and 100");
        }
        return price - price * percent / 100;
    }

    public boolean isFree(long price) {
        return price == 0;
    }
}
""".trimStart()

val money = """
package com.acme.pricing;

public record Money(long cents, String currency) {
    public Money {
        if (cents < 0) {
            throw new IllegalArgumentException("negative");
        }
    }
}
""".trimStart()

val discountTest = """
package com.acme.pricing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DiscountTest {
    private final Discount discount = new Discount();

    @Test
    void appliesPercent() {
        assertEquals(900, discount.priceAfter(1000, 10));
    }

    @Test
    void rejectsNegativePercent() {
        assertThrows(IllegalArgumentException.class, () -> discount.priceAfter(1000, -1));
    }

    @Test
    void coversWithoutAsserting() {
        discount.isFree(0);
    }
}
""".trimStart()

val moneyTest = """
package com.acme.pricing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MoneyTest {
    @Test
    void keepsCents() {
        assertEquals(5, new Money(5, "EUR").cents());
    }
}
""".trimStart()

val databaseTest = """
package com.acme.pricing;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class DatabaseTest {
    @Test
    void needsTheDatabase() {
        fail("no database");
    }
}
""".trimStart()

val brokenTest = """
package com.acme.pricing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class BrokenTest {
    @Test
    void fails() {
        assertEquals(1, 2);
    }
}
""".trimStart()

val customer = """
package com.acme.pricing;

import lombok.Data;

@Data
public class Customer {
    private String name;
    private String email;
}
""".trimStart()

val customerTest = """
package com.acme.pricing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CustomerTest {
    @Test
    void keepsName() {
        Customer customer = new Customer();
        customer.setName("Ada");
        assertEquals("Ada", customer.getName());
    }
}
""".trimStart()

val price = $$"""
package com.acme.pricing

data class Price(val cents: Long, val currency: String) {
    fun isFree(): Boolean = cents == 0L

    fun label(prefix: String?): String = (prefix ?: "") + cents + " " + currency
}
""".trimStart()

val priceTest = """
package com.acme.pricing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PriceTest {
    @Test
    fun free() {
        assertTrue(Price(0, "EUR").isFree())
        assertFalse(Price(5, "EUR").isFree())
    }

    @Test
    fun label() {
        assertEquals("5 EUR", Price(5, "EUR").label(null))
    }
}
""".trimStart()

val java = mapOf(
    "src/main/java/com/acme/pricing/Discount.java" to discount,
    "src/main/java/com/acme/pricing/Money.java" to money,
    "src/test/java/com/acme/pricing/DiscountTest.java" to discountTest,
    "src/test/java/com/acme/pricing/MoneyTest.java" to moneyTest,
)

val withoutRecords = mapOf(
    "src/main/java/com/acme/pricing/Discount.java" to discount,
    "src/test/java/com/acme/pricing/DiscountTest.java" to discountTest,
)

fun pitPlugin(configuration: String = "", version: String = pit, junitPluginToo: Boolean = true) = """
    <plugin>
      <groupId>org.pitest</groupId>
      <artifactId>pitest-maven</artifactId>
      <version>$version</version>
      ${if (junitPluginToo) "<dependencies><dependency><groupId>org.pitest</groupId><artifactId>pitest-junit5-plugin</artifactId><version>$junitPlugin</version></dependency></dependencies>" else ""}
      <configuration><outputFormats><format>XML</format></outputFormats>$configuration</configuration>
    </plugin>"""

data class Pom(
    val plugins: String,
    val junitVersion: String = junit,
    val group: String = "com.acme",
    val release: String = "<maven.compiler.release>21</maven.compiler.release>",
    val dependencies: String = "",
    val surefire: String = "",
    val compiler: String = "",
    val profiles: String = "",
)

fun pom(p: Pom) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>${p.group}</groupId>
  <artifactId>pricing</artifactId>
  <version>1.0</version>
  <properties>
    ${p.release}
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency><groupId>org.junit</groupId><artifactId>junit-bom</artifactId><version>${p.junitVersion}</version><type>pom</type><scope>import</scope></dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    ${p.dependencies}
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.14.1</version>${p.compiler}</plugin>
      <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version>${p.surefire}</plugin>
      ${p.plugins}
    </plugins>
  </build>
  <profiles>${p.profiles}</profiles>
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

fun mavenProject(name: String, p: Pom, files: Map<String, String> = java) = project(name, files + ("pom.xml" to pom(p)))

val pitGoal = arrayOf("test-compile", "org.pitest:pitest-maven:$pit:mutationCoverage")

// ---------------------------------------------------------------- mutants

data class Mutant(val status: String, val type: String, val method: String, val line: Int, val mutator: String)

fun mutants(dir: Path, report: String = "target/pit-reports/mutations.xml"): List<Mutant> {
    val file = dir.resolve(report)
    if (!Files.exists(file)) return emptyList()
    return Regex("<mutation [^>]*status='(\\w+)'[^>]*>(.*?)</mutation>", RegexOption.DOT_MATCHES_ALL).findAll(read(file)).map { match ->
        val body = match.groupValues[2]
        fun tag(name: String) = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(body)!!.groupValues[1]
        Mutant(match.groupValues[1], tag("mutatedClass").substringAfterLast('.'), tag("mutatedMethod").replace("&lt;", "<").replace("&gt;", ">"), tag("lineNumber").toInt(), tag("mutator").substringAfterLast('.'))
    }.toList()
}

fun score(result: Result): String = Regex(">> Generated (\\d+) mutations Killed (\\d+) \\((\\d+)%\\)").find(result.output)?.value ?: "no score: ${result.tail()}"

fun lineCoverage(result: Result): String = Regex(">> Line Coverage \\(for mutated classes only\\): (\\S+ \\(\\d+%\\))").find(result.output)?.groupValues?.get(1) ?: "none"

// ---------------------------------------------------------------- pitest-run on Maven

fun mavenProbes() {
    val pitfalls = read(pitfallsFile)
    val setupMd = read(setupFile)

    // The setup block: the integration test is excluded by the tag, the line coverage hides the survivors
    val setup = mavenProject("setup", Pom(block(setupMd, "<!-- pitest: maven -->", "xml")), java + ("src/test/java/com/acme/pricing/DatabaseTest.java" to databaseTest))
    val setupRun = exec(setup, mvn(*arguments(quoteCommand(setupMd, "Run it after the tests compile:"))))
    check(setupRun.exit == 0 && score(setupRun) == ">> Generated 12 mutations Killed 7 (58%)", "The Maven setup block should run PIT and kill 7 of 12 mutants: ${score(setupRun)}")
    check(lineCoverage(setupRun) == "9/10 (90%)", "The sample should have 90% line coverage: ${lineCoverage(setupRun)}")
    check(Files.exists(setup.resolve("target/pit-reports/index.html")), "The Maven report should be target/pit-reports/index.html")
    testedOn(pitfallsFile, "| Integration tests in the run |", "Maven")
    val records = mutants(setup).filter { it.type == "Money" }
    check(records.isNotEmpty() && records.all { it.method == "<init>" }, "Only the compact constructor of the record should be mutated: $records")
    testedOn(pitfallsFile, "| Records | The compact constructor is mutated", "Maven")

    // The command of the skill, with targetClasses and threads from the command line
    val command = arguments(block(read(runFile), "./mvnw -B test-compile org.pitest:pitest-maven:mutationCoverage", "bash"))
    val commandRun = exec(mavenProject("command", Pom(pitPlugin())), mvn(*command))
    check(commandRun.exit == 0 && score(commandRun) == ">> Generated 12 mutations Killed 7 (58%)", "The Maven command of pitest-run should run PIT: ${score(commandRun)}")

    // JUnit 5 without the JUnit plugin fails; JUnit 5 and 6 with it run
    val noPlugin = exec(mavenProject("no-junit-plugin", Pom(pitPlugin(junitPluginToo = false))), mvn(*pitGoal))
    check(noPlugin.exit != 0 && "Please check you have correctly installed the pitest plugin for your project's test library" in noPlugin.output, "PIT without pitest-junit5-plugin should fail: ${noPlugin.tail()}")
    testedOn(pitfallsFile, "| JUnit 5 without `pitest-junit5-plugin` |", "Maven")
    val five = exec(mavenProject("junit5", Pom(pitPlugin(), junitVersion = junit5)), mvn(*pitGoal))
    check(five.exit == 0 && score(five) == ">> Generated 12 mutations Killed 7 (58%)", "PIT should run JUnit $junit5: ${score(five)}")
    check(commandRun.exit == 0, "PIT should run JUnit $junit")
    testedOn(pitfallsFile, "| JUnit 6 |", "Maven", "Gradle")

    // A failing test stops PIT; -DskipFailingTests does nothing, the configuration does
    val failingFiles = java + ("src/test/java/com/acme/pricing/BrokenTest.java" to brokenTest)
    val failing = mavenProject("failing", Pom(pitPlugin()), failingFiles)
    val failed = exec(failing, mvn(*pitGoal))
    check(failed.exit != 0 && "tests did not pass without mutation when calculating line coverage. Mutation testing requires a green suite." in failed.output, "A failing test should stop PIT: ${failed.tail()}")
    testedOn(pitfallsFile, "| A failing test | PIT stops with", "Maven")
    val flag = exec(failing, mvn(*pitGoal, "-DskipFailingTests=true"))
    check(flag.exit != 0 && "did not pass without mutation" in flag.output, "-DskipFailingTests should be ignored: ${flag.tail()}")
    val configured = exec(mavenProject("skip-failing", Pom(pitPlugin("<skipFailingTests>true</skipFailingTests>")), failingFiles), mvn(*pitGoal))
    check(configured.exit == 0 && score(configured) == ">> Generated 12 mutations Killed 7 (58%)", "<skipFailingTests> should let PIT run: ${score(configured)}")
    testedOn(pitfallsFile, "| `-DskipFailingTests` on the command line |", "Maven")
    check("`<skipFailingTests>true</skipFailingTests>`" in read(runFile), "pitest-run should name the configuration for failing tests")

    // -DskipTests skips PIT too
    val plain = mavenProject("plain", Pom(pitPlugin()))
    val skipped = exec(plain, mvn(*pitGoal, "-DskipTests"))
    check(skipped.exit == 0 && "Test execution should be skipped (-DskipTests)." in skipped.output && !Files.exists(plain.resolve("target/pit-reports")), "-DskipTests should skip PIT: ${skipped.tail()}")
    testedOn(pitfallsFile, "| `-DskipTests` |", "Maven")

    // -DwithHistory needs a history plugin
    val history = exec(plain, mvn(*pitGoal, "-DwithHistory"))
    check(history.exit != 0 && "History has been enabled but no history plugin has been installed/activated." in history.output, "-DwithHistory should fail without a history plugin: ${history.tail()}")
    testedOn(pitfallsFile, "| `-DwithHistory` for incremental runs |", "Maven")

    // Without targetClasses, PIT takes the packages of the compiled classes, whatever the groupId
    val other = exec(mavenProject("other-group", Pom(pitPlugin(), group = "com.acme.shop")), mvn(*pitGoal))
    check(other.exit == 0 && score(other) == ">> Generated 12 mutations Killed 7 (58%)" && "Defaulting target classes to match packages in build directory" in other.output, "PIT should mutate the packages of the compiled classes: ${score(other)}")
    testedOn(pitfallsFile, "| No `targetClasses` |", "Maven")

    // The threshold
    val threshold = exec(mavenProject("threshold", Pom(pitPlugin("<mutationThreshold>80</mutationThreshold>"))), mvn(*pitGoal))
    check(threshold.exit != 0 && "Mutation score of 58 is below threshold of 80" in threshold.output, "The threshold should fail the build: ${threshold.tail()}")
    testedOn(pitfallsFile, "| `mutationThreshold` |", "Maven")

    // excludedGroups of Surefire
    val surefire = mavenProject("surefire-groups", Pom(pitPlugin(), surefire = "<configuration><excludedGroups>integration</excludedGroups></configuration>"), java + ("src/test/java/com/acme/pricing/DatabaseTest.java" to databaseTest))
    val surefireRun = exec(surefire, mvn(*pitGoal))
    check(surefireRun.exit == 0 && score(surefireRun) == ">> Generated 12 mutations Killed 7 (58%)", "PIT should take excludedGroups from Surefire: ${surefireRun.tail()}")

    // The CI profile
    val ci = mavenProject("ci", Pom("", profiles = block(setupMd, "<!-- pitest: maven ci -->", "xml")))
    val ciRun = exec(ci, mvn(*arguments(block(setupMd, "./mvnw -B verify -Pmutation", "bash"))))
    check(ciRun.exit == 0 && score(ciRun) == ">> Generated 12 mutations Killed 7 (58%)", "The CI profile should run PIT in verify: ${ciRun.tail()}")

    // Lombok, with and without its @Generated marker
    val lombokFiles = java + mapOf("src/main/java/com/acme/pricing/Customer.java" to customer, "src/test/java/com/acme/pricing/CustomerTest.java" to customerTest)
    val lombokDependency = "<dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombok</version><scope>provided</scope></dependency>"
    val processor = "<configuration><annotationProcessorPaths><path><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombok</version></path></annotationProcessorPaths></configuration>"
    for ((name, extra) in listOf("lombok" to emptyMap(), "lombok-marked" to mapOf("lombok.config" to "lombok.addLombokGeneratedAnnotation = true\n"))) {
        val dir = mavenProject(name, Pom(pitPlugin(), dependencies = lombokDependency, compiler = processor), lombokFiles + extra)
        val result = exec(dir, mvn(*pitGoal))
        check(result.exit == 0 && mutants(dir).none { it.type == "Customer" }, "$name: PIT should leave the Lombok class alone: ${mutants(dir).filter { it.type == "Customer" }} ${result.tail()}")
    }
    testedOn(pitfallsFile, "| Lombok `@Data` |", "Maven")

    // A Kotlin data class
    val kotlinPlugin = "<plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinVersion</version><extensions>true</extensions><configuration><jvmTarget>21</jvmTarget></configuration></plugin>"
    val kotlinDependency = "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinVersion</version></dependency>"
    val kotlin = mavenProject("kotlin", Pom(kotlinPlugin + pitPlugin(), release = "", dependencies = kotlinDependency), mapOf("src/main/kotlin/com/acme/pricing/Price.kt" to price, "src/test/kotlin/com/acme/pricing/PriceTest.kt" to priceTest))
    val kotlinRun = exec(kotlin, mvn(*pitGoal))
    val methods = mutants(kotlin).map { it.method }.toSet()
    check(kotlinRun.exit == 0 && methods == setOf("getCents", "getCurrency", "isFree", "label"), "PIT should mutate the getters of a data class and nothing else it generates: $methods ${kotlinRun.tail()}")
    check(mutants(kotlin).filter { it.method.startsWith("get") }.all { it.status == "NO_COVERAGE" }, "The getters that the tests do not call should have no coverage")
    testedOn(pitfallsFile, "| Kotlin data classes |", "Maven")
    check("put `kotlin-maven-plugin` before `pitest-maven`" in flat(setupMd), "setup.md should say where kotlin-maven-plugin goes")
}

/** The command of a bash block right after [before]. */
fun quoteCommand(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("```bash\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(markdown, at)!!.groupValues[1]
}

fun arguments(command: String): Array<String> =
    command.replace("\\\n", " ").trim().split(Regex("\\s+")).drop(1).filter { it != "-B" }.map { it.replace("'", "") }.toTypedArray()

// ---------------------------------------------------------------- older Java

fun jdk(feature: Int): Path? {
    System.getenv("JAVA_HOME_${feature}_X64")?.let { return Path.of(it) }
    val sdkman = Path.of(System.getProperty("user.home"), ".sdkman/candidates/java")
    if (!Files.isDirectory(sdkman)) return null
    return Files.list(sdkman).use { list -> list.filter { it.fileName.toString().startsWith("$feature.") }.sorted().toList().lastOrNull() }
}

fun olderJava() {
    val jdk11 = jdk(11)
    val jdk8 = jdk(8)
    if (jdk11 == null || jdk8 == null) {
        notes += "No JDK 11 or JDK 8 found: the row about Java 11 was not run"
        return
    }
    val release11 = "<maven.compiler.source>11</maven.compiler.source><maven.compiler.target>11</maven.compiler.target>"
    val release8 = "<maven.compiler.source>8</maven.compiler.source><maven.compiler.target>8</maven.compiler.target>"
    val newOnOld = exec(mavenProject("pit-on-11", Pom(pitPlugin(), junitVersion = junit5, release = release11), withoutRecords), mvn(*pitGoal), jdk11)
    check(newOnOld.exit != 0 && "UnsupportedClassVersionError" in newOnOld.output && "class file version 60.0" in newOnOld.output, "PIT $pit should not run on Java 11: ${newOnOld.tail()}")
    val on11 = exec(mavenProject("pit-11", Pom(pitPlugin(version = pitJava11), junitVersion = junit5, release = release11), withoutRecords), mvn("test-compile", "org.pitest:pitest-maven:$pitJava11:mutationCoverage"), jdk11)
    check(on11.exit == 0 && score(on11) == ">> Generated 10 mutations Killed 6 (60%)", "PIT $pitJava11 should run on Java 11: ${score(on11)}")
    val on8 = exec(mavenProject("pit-8", Pom(pitPlugin(version = pitJava8), junitVersion = junit5, release = release8), withoutRecords), mvn("test-compile", "org.pitest:pitest-maven:$pitJava8:mutationCoverage"), jdk8)
    check(on8.exit == 0 && score(on8) == ">> Generated 10 mutations Killed 6 (60%)", "PIT $pitJava8 should run on Java 8: ${score(on8)}")
    testedOn(pitfallsFile, "| PIT 1.31 on a build that runs on Java 11 |", "Maven")
}

// ---------------------------------------------------------------- pitest-run on Gradle

fun gradleProbes() {
    val build = block(read(setupFile), "// pitest: gradle", "kotlin")
    check("id(\"info.solidsoft.pitest\") version \"$gradlePlugin\"" in build && "junit-bom:$junit" in build, "The Gradle block should apply the plugin $gradlePlugin with JUnit $junit")
    val dir = project("gradle", java + mapOf("settings.gradle.kts" to "rootProject.name = \"pricing\"\n", "build.gradle.kts" to build, "src/test/java/com/acme/pricing/DatabaseTest.java" to databaseTest))
    val result = exec(dir, gradle("pitest", "--warning-mode", "all"))
    check(result.exit == 0 && score(result) == ">> Generated 12 mutations Killed 7 (58%)" && lineCoverage(result) == "9/10 (90%)", "The Gradle block should run PIT: ${score(result)} ${result.tail()}")
    check(Files.exists(dir.resolve("build/reports/pitest/index.html")), "The Gradle report should be build/reports/pitest/index.html")
    check("Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11." in result.output, "The Gradle plugin should cause the setVisible deprecation")
    testedOn(pitfallsFile, "| The Gradle plugin on Gradle 9.9 |", "Gradle")
    testedOn(pitfallsFile, "| Line coverage as the goal |", "Maven", "Gradle")
    testedOn(pitfallsFile, "| The report path |", "Maven", "Gradle")
    check("```bash\n./gradlew pitest\n```" in read(runFile), "pitest-run should run ./gradlew pitest")
}

// ---------------------------------------------------------------- pitest-improve-tests

fun examples() {
    val md = read(examplesFile)
    val skill = read(improveFile)
    val pitShop = pitPlugin("<targetClasses><param>com.acme.shop.*</param></targetClasses>")
    val basket = code(md, "// pitest: class", "java")
    val weak = code(md, "// pitest: weak test", "java")
    val strong = code(md, "// pitest: strong test", "java")

    val before = mavenProject("weak", Pom(pitShop), mapOf("src/main/java/com/acme/shop/Basket.java" to basket, "src/test/java/com/acme/shop/BasketTest.java" to weak))
    val weakRun = exec(before, mvn(*pitGoal))
    check(weakRun.exit == 0 && score(weakRun) == ">> Generated 16 mutations Killed 2 (13%)", "The weak test should kill 2 of 16 mutants: ${score(weakRun)}")
    check("PIT generates 16 mutants and kills 2." in flat(md), "examples.md should say that the weak test kills 2 of 16")
    check("whose weak test kills 2 of 16 mutants" in flat(skill), "pitest-improve-tests should say that the weak test kills 2 of 16")
    val survivors = mutants(before).filter { it.status == "SURVIVED" }.map { "${it.method} ${it.mutator}" }.sorted()
    val table = Regex("^\\| `(\\w+)` \\| `(\\w+Mutator)` \\|", RegexOption.MULTILINE).findAll(md).map { "${it.groupValues[1]} ${it.groupValues[2]}" }.sorted().toList()
    check(survivors == table, "The table of survivors should match PIT:\n  PIT:   $survivors\n  table: $table")
    val noCoverage = mutants(before).filter { it.status == "NO_COVERAGE" }
    check(noCoverage.isEmpty(), "The weak test should cover every mutant: $noCoverage")
    val mutators = Regex("^\\| `(\\w+Mutator)` \\|", RegexOption.MULTILINE).findAll(skill).map { it.groupValues[1] }.toSet()
    check(mutators.isNotEmpty() && mutators == survivors.map { it.substringAfter(' ') }.toSet(), "The mutator table of pitest-improve-tests should name the mutators of the example: $mutators")

    val after = mavenProject("strong", Pom(pitShop), mapOf("src/main/java/com/acme/shop/Basket.java" to basket, "src/test/java/com/acme/shop/BasketTest.java" to strong))
    val strongRun = exec(after, mvn(*pitGoal))
    check(strongRun.exit == 0 && score(strongRun) == ">> Generated 16 mutations Killed 16 (100%)", "The strong test should kill all 16 mutants: ${score(strongRun)}")
    check("PIT kills all 16 mutants." in md, "examples.md should say that the strong test kills all 16")
    check(mutants(after).none { it.mutator == "IncrementsMutator" }, "PIT should not mutate the loop counter")

    val percent = code(md, "// pitest: equivalent", "java")
    val percentTest = code(md, "// pitest: equivalent test", "java")
    val equivalent = mavenProject("equivalent", Pom(pitShop), mapOf("src/main/java/com/acme/shop/Percent.java" to percent, "src/test/java/com/acme/shop/PercentTest.java" to percentTest))
    val equivalentRun = exec(equivalent, mvn(*pitGoal))
    val left = mutants(equivalent).filter { it.status != "KILLED" }
    check(equivalentRun.exit == 0 && left.size == 1 && left[0].method == "clamp" && left[0].mutator == "ConditionalsBoundaryMutator" && left[0].status == "SURVIVED", "Only the boundary mutant of clamp should survive: $left")

    val shipping = code(md, "// pitest: kotlin", "kotlin")
    val shippingTest = code(md, "// pitest: kotlin test", "kotlin")
    val kotlinPlugin = "<plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinVersion</version><extensions>true</extensions><configuration><jvmTarget>21</jvmTarget></configuration></plugin>"
    val kotlinDependency = "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinVersion</version></dependency>"
    val kotlin = mavenProject("kotlin-example", Pom(kotlinPlugin + pitShop, release = "", dependencies = kotlinDependency), mapOf("src/main/kotlin/com/acme/shop/Shipping.kt" to shipping, "src/test/kotlin/com/acme/shop/ShippingTest.kt" to shippingTest))
    val kotlinRun = exec(kotlin, mvn(*pitGoal))
    check(kotlinRun.exit == 0 && score(kotlinRun) == ">> Generated 8 mutations Killed 8 (100%)", "The Kotlin example should have 8 mutants, all killed: ${score(kotlinRun)}")
    val notifyLine = javaLines(shipping).indexOfFirst { "notify(\"" in it } + 1
    check(notifyLine > 0 && mutants(kotlin).none { it.line == notifyLine }, "PIT should not mutate the call to the callback on line $notifyLine: ${mutants(kotlin).filter { it.line == notifyLine }}")
    check("PIT generates 8 mutants and the tests kill all of them." in flat(md), "examples.md should say that the Kotlin tests kill all 8 mutants")
    testedOn(pitfallsFile, "| Kotlin calls to a `(T) -> Unit` function |", "Maven")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/pitest")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

fun exec(dir: Path, command: List<String>, javaHome: Path = Path.of(System.getProperty("java.home"))): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = javaHome.toString()
    builder.environment()["GRADLE_USER_HOME"] = gradleHome.toString()
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The row of a table that contains [text] must list each build tool in its last cell. */
fun testedOn(file: Path, text: String, vararg tools: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val last = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }.last().trim()
    check(last.split(Regex(",\\s*")).toSet() == tools.toSet(), "${file.fileName}, $text: the last cell should be ${tools.joinToString(", ")}, not $last")
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String = block(md, "$marker\n", language).removePrefix("$marker\n")

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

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

fun versionsOf(artifact: String, repo: String = central): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml", repo))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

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
fun download(path: String, repo: String = central): Path {
    val name = path.substringAfterLast('/')
    val prefix = if (repo == portal) "portal_" else ""
    val target = cache.resolve(prefix + if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(repo + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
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
work = Files.createTempDirectory("verify-pitest")
versions()
mavenProbes()
olderJava()
gradleProbes()
examples()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
