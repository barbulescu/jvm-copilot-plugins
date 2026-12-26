#!/usr/bin/env kotlin
/*
 * Checks the coverage plugin. Run from the repository root with JDK 25:
 * kotlin tests/coverage/VerifyCoverage.main.kts
 *
 * It compares the versions in the skills with Maven Central, the Gradle Plugin Portal and the change history of JaCoCo,
 * and reads the change log of Lombok. It builds sample projects with each block of patterns.md - JaCoCo in Maven with one
 * and with several modules, JaCoCo and Kover in Gradle, Kover in Maven - and runs a probe for each pitfall, comparing the
 * messages and the numbers of the reports with the pages. It runs the commands of the legacy steps on a git repository
 * with a known history. For the Lombok probe it needs JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. It checks every link.
 * It needs no Docker. Everything is cached in $TMPDIR/verify-coverage, with its own local Maven repository and Gradle home,
 * so ~/.m2 and ~/.gradle stay as they are.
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

val measure: Path = Path.of("plugins/coverage/skills/coverage-measure")
val legacySkill: Path = Path.of("plugins/coverage/skills/coverage-legacy")
val measureFile: Path = measure.resolve("SKILL.md")
val patternsFile: Path = measure.resolve("references/patterns.md")
val pitfallsFile: Path = measure.resolve("references/pitfalls.md")
val stepsFile: Path = legacySkill.resolve("references/steps.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-coverage")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val jacoco = "0.8.16"
val kover = "0.9.11"
val kotlinVersion = "2.5.0"
val junit = "6.1.3"
val surefire = "3.7.0"
val lombok = "1.18.48"
val gradleVersion = "9.9.4"
val gradleJacoco = "0.8.15"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- sample code

val shipping = """
package com.acme.shop;

public class Shipping {
    public static int cost(int grams) {
        if (grams <= 500) {
            return 5;
        }
        if (grams < 1000) {
            return 7;
        }
        return 12;
    }

    @Generated
    public String generated() {
        return "generated";
    }

    @interface Generated {
    }
}
""".trimStart()

val untested = "package com.acme.shop;\n\npublic class Untested {\n    public int twice(int x) {\n        return x * 2;\n    }\n}\n"

val shippingTest = """
package com.acme.shop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ShippingTest {
    @Test
    void light() {
        assertEquals(5, Shipping.cost(100));
    }
}
""".trimStart()

val javaSample = mapOf(
    "src/main/java/com/acme/shop/Shipping.java" to shipping,
    "src/main/java/com/acme/shop/Untested.java" to untested,
    "src/test/java/com/acme/shop/ShippingTest.java" to shippingTest,
)

fun pom(artifact: String, properties: String, plugins: String, dependencies: String = "", extra: String = "") = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>$artifact</artifactId>
  <version>1.0</version>
  $extra
  <properties>
    <maven.compiler.release>25</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    $properties
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency><groupId>org.junit</groupId><artifactId>junit-bom</artifactId><version>$junit</version><type>pom</type><scope>import</scope></dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
    $dependencies
  </dependencies>
  <build>
    <plugins>
$plugins
    </plugins>
  </build>
</project>
""".trimStart()

fun surefirePlugin(configuration: String = "") =
    "<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>$surefire</version>$configuration</plugin>"

val failsafePlugin = "<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-failsafe-plugin</artifactId><version>$surefire</version>" +
    "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>"

/** One CSV line per class of a JaCoCo report: class to the columns. */
fun csv(file: Path): Map<String, List<String>> =
    if (!file.exists()) emptyMap() else javaLines(read(file)).drop(1).associate { line -> line.split(',').let { it[2] to it } }

fun lines(file: Path, name: String): String = csv(file)[name]?.let { "${it[7]} missed, ${it[8]} covered" } ?: "absent"

// ---------------------------------------------------------------- versions

fun versions() {
    val newestJacoco = newest(versionsOf("org/jacoco/jacoco-maven-plugin"))
    if (compare(newestJacoco, jacoco) > 0) notes += "Maven Central has JaCoCo $newestJacoco, the skills name $jacoco"
    for (artifact in listOf("kover-gradle-plugin", "kover-maven-plugin")) {
        val newestKover = newest(versionsOf("org/jetbrains/kotlinx/$artifact"))
        if (compare(newestKover, kover) > 0) notes += "Maven Central has $artifact $newestKover, the skills name $kover"
    }
    val portal = read(downloadFrom("https://plugins.gradle.org/m2/", "org/jetbrains/kotlinx/kover/org.jetbrains.kotlinx.kover.gradle.plugin/maven-metadata.xml"))
    check("<version>$kover</version>" in portal, "The Gradle Plugin Portal should have Kover $kover")

    // The first release of JaCoCo that supports each Java version officially
    val changes = get("https://www.jacoco.org/jacoco/trunk/doc/changes.html").replace(Regex("<[^>]*>"), "")
    val official = mutableMapOf<Int, String>()
    var release = ""
    for (line in changes.lines().map { it.trim() }) {
        Regex("^Release (\\d+\\.\\d+\\.\\d+)").find(line)?.let { release = it.groupValues[1] }
        val supports = Regex("officially supports (Java .*)").find(line) ?: continue
        Regex("\\d+").findAll(supports.groupValues[1]).map { it.value.toInt() }.forEach { official.merge(it, release) { a, b -> if (compare(a, b) < 0) a else b } }
    }
    val table = read(measureFile)
    for ((java, version) in listOf(27 to "0.8.16", 26 to "0.8.15", 25 to "0.8.14", 21 to "0.8.11", 17 to "0.8.8", 11 to "0.8.3")) {
        check(official[java] == version, "JaCoCo should support Java $java officially since $version, the change history says ${official[java]}")
        check(Regex("\\| $java \\| ${Regex.escape(version)}[ ;]").containsMatchIn(table), "The version table should have Java $java with JaCoCo $version")
    }
    val flatChanges = flat(changes)
    check(Regex("Release 0\\.8\\.13 .{0,200}Experimental support for Java 25 class files").containsMatchIn(flatChanges), "JaCoCo 0.8.13 should read Java 25 as experimental support")
    check("whose simple name contains \"Generated\"" in flatChanges, "The change history should say that the simple name contains Generated")
    val lombokLog = flat(get("https://projectlombok.org/changelog").replace(Regex("<[^>]*>"), ""))
    val entry = lombokLog.indexOf("Lombok now adds @lombok.Generated by default")
    val header = Regex("v(1\\.18\\.\\d+) \\(").findAll(lombokLog.substring(0, maxOf(entry, 0))).lastOrNull()?.groupValues?.get(1)
    check(entry > 0 && header == "1.18.34", "Lombok 1.18.34 should add @lombok.Generated by default, the change log says $header")
}

// ---------------------------------------------------------------- JaCoCo in Maven

fun mavenSingle() {
    val md = read(patternsFile)
    val block = code(md, "<!-- coverage: jacoco maven -->", "xml")
    val argLineBlock = code(md, "<!-- coverage: surefire argLine -->", "xml")
    val argLineProperty = Regex("<properties>\\s*(.*?)\\s*</properties>", RegexOption.DOT_MATCHES_ALL).find(argLineBlock)!!.groupValues[1]
    val argLineConfiguration = Regex("<configuration>.*?</configuration>", RegexOption.DOT_MATCHES_ALL).find(argLineBlock)!!.value
    val ruleMessage = "Rule violated for bundle shop: lines covered ratio is 0.25, but expected minimum is 0.80"

    // The block as it is
    val plain = project("single", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + block)))
    val run = exec(plain, mvn("verify"))
    check(run.exit != 0 && ruleMessage in run.output, "The JaCoCo block should fail with: $ruleMessage: ${run.tail()}")
    check(ruleMessage in flat(md), "patterns.md should quote: $ruleMessage")
    val report = plain.resolve("target/site/jacoco")
    check(listOf("index.html", "jacoco.xml", "jacoco.csv").all { report.resolve(it).exists() }, "Maven should write HTML, XML and CSV")
    check(lines(report.resolve("jacoco.csv"), "Shipping") == "4 missed, 2 covered", "The method with @Generated should be left out: ${lines(report.resolve("jacoco.csv"), "Shipping")}")
    testedOn("| An annotation named `Generated` |", "Maven")

    // An argLine of its own
    val own = project("own-argline", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin("<configuration><argLine>-Xmx512m</argLine></configuration>") + "\n" + block)))
    val ownRun = exec(own, mvn("verify"))
    check(ownRun.exit == 0 && "Skipping JaCoCo execution due to missing execution data file" in ownRun.output, "An argLine of its own should drop the agent and pass the check")
    testedOn("| An `argLine` of its own in surefire |", "Maven")

    // The fix of the page, with and without JaCoCo
    val fixed = project("late-argline", javaSample + ("pom.xml" to pom("shop", argLineProperty, surefirePlugin(argLineConfiguration) + "\n" + block)))
    val fixedRun = exec(fixed, mvn("verify"))
    check(fixedRun.exit != 0 && ruleMessage in fixedRun.output, "With @{argLine}, JaCoCo should measure: ${fixedRun.tail()}")
    val withoutJacoco = project("late-argline-without-jacoco", javaSample + ("pom.xml" to pom("shop", argLineProperty, surefirePlugin(argLineConfiguration))))
    check(exec(withoutJacoco, mvn("verify")).exit == 0, "With the empty property, @{argLine} should work without JaCoCo")
    val noProperty = project("late-argline-no-property", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin(argLineConfiguration))))
    val noPropertyRun = exec(noProperty, mvn("verify"))
    check(noPropertyRun.exit != 0 && "The forked VM terminated without properly saying goodbye" in noPropertyRun.output && "'@{argLine}'" in noPropertyRun.output, "@{argLine} without JaCoCo and without the property should break the fork")
    testedOn("| `@{argLine}` in a build without JaCoCo, such as a profile that is off |", "Maven")

    // No tests
    val noTests = project("no-tests", javaSample.filterKeys { "src/test" !in it } + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + block)))
    val noTestsRun = exec(noTests, mvn("verify"))
    check(noTestsRun.exit == 0 && "Skipping JaCoCo execution due to missing execution data file" in noTestsRun.output, "A module without tests should pass the rule")
    testedOn("| A module without tests |", "Maven")

    // An old JaCoCo
    for ((version, works) in listOf("0.8.12" to false, "0.8.13" to true)) {
        val old = project("jacoco-$version", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + block.replace("<version>$jacoco</version>", "<version>$version</version>"))))
        val oldRun = exec(old, mvn("verify"))
        if (works) {
            check(ruleMessage in oldRun.output, "JaCoCo $version should measure Java 25 classes: ${oldRun.tail()}")
        } else {
            check(oldRun.exit != 0 && "Unsupported class file major version 69" in oldRun.output && "Tests run: 1, Failures: 0, Errors: 0" in oldRun.output, "JaCoCo $version should fail on Java 25 classes after the tests pass")
        }
    }
    testedOn("| A JaCoCo older than the Java version of the classes |", "Maven")

    // Excludes and includes
    val reportExecution = Regex("<execution>\\s*<id>report</id>.*?</execution>", RegexOption.DOT_MATCHES_ALL).find(block)!!.value
    for ((exclude, kept) in listOf("com.acme.shop.Shipping*" to true, "com/acme/shop/Shipping*" to false)) {
        val excluded = block.replace(reportExecution, reportExecution.replace("</goals>", "</goals>\n      <configuration><excludes><exclude>$exclude</exclude></excludes></configuration>"))
        val dir = project("exclude-${if (kept) "dots" else "slashes"}", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + excluded)))
        exec(dir, mvn("verify", "-Djacoco.haltOnFailure=false"))
        check(("Shipping" in csv(dir.resolve("target/site/jacoco/jacoco.csv"))) == kept, "The exclude $exclude should ${if (kept) "keep" else "remove"} Shipping")
    }
    testedOn("| Report `excludes` with dots |", "Maven")
    for ((include, fails) in listOf("com.acme.shop" to true, "com/acme/shop" to false)) {
        val included = block.replace("<element>BUNDLE</element>", "<element>PACKAGE</element>\n            <includes><include>$include</include></includes>")
        val dir = project("include-${if (fails) "dots" else "slashes"}", javaSample + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + included)))
        val result = exec(dir, mvn("verify"))
        if (fails) {
            check(result.exit != 0 && "Rule violated for package com.acme.shop: lines covered ratio is 0.25" in result.output, "The include $include should check the package")
        } else {
            check(result.exit == 0 && "All coverage checks have been met." in result.output, "The include $include should match nothing and pass")
        }
    }
    testedOn("| Rule `includes` with slashes |", "Maven")
}

// ---------------------------------------------------------------- several modules and Lombok

fun mavenMulti(javaHome: String, release: Int, lombokVersion: String, lombokConfig: String?): Path {
    val md = read(patternsFile)
    val block = code(md, "<!-- coverage: jacoco maven -->", "xml")
    val aggregate = code(md, "<!-- coverage: jacoco aggregate -->", "xml")
    val lombokDependency = "<dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombokVersion</version><scope>provided</scope></dependency>"
    val compiler = "<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.15.0</version>" +
        "<configuration><annotationProcessorPaths><path><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombokVersion</version></path></annotationProcessorPaths></configuration></plugin>"
    val parent = pom("shop", "", listOf(compiler, surefirePlugin(), failsafePlugin, block).joinToString("\n"), lombokDependency, "<packaging>pom</packaging>\n  <modules><module>core</module><module>app</module><module>report</module></modules>")
        .replace("<maven.compiler.release>25</maven.compiler.release>", "<maven.compiler.release>$release</maven.compiler.release>")
    val parentRef = "<parent><groupId>com.acme</groupId><artifactId>shop</artifactId><version>1.0</version></parent>"
    fun module(body: String) = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n  <modelVersion>4.0.0</modelVersion>\n  $parentRef\n$body\n</project>\n"
    val files = mutableMapOf(
        "pom.xml" to parent,
        "core/pom.xml" to module("<artifactId>core</artifactId>"),
        "app/pom.xml" to module("<artifactId>app</artifactId>\n<dependencies><dependency><groupId>com.acme</groupId><artifactId>core</artifactId><version>\${project.version}</version></dependency></dependencies>"),
        "report/pom.xml" to module(aggregate),
        "core/src/main/java/com/acme/core/Shipping.java" to shipping.replace("package com.acme.shop;", "package com.acme.core;").replace(Regex("\\n    @Generated.*?\\n    }\\n\\n    @interface Generated \\{\\n    }\\n", RegexOption.DOT_MATCHES_ALL), "\n"),
        "core/src/main/java/com/acme/core/Parcel.java" to "package com.acme.core;\n\nimport lombok.Data;\n\n@Data\npublic class Parcel {\n    private final String id;\n    private final int grams;\n}\n",
        "core/src/test/java/com/acme/core/ShippingTest.java" to "package com.acme.core;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass ShippingTest {\n    @Test\n    void light() {\n        assertEquals(5, Shipping.cost(100));\n        assertEquals(500, new Parcel(\"p1\", 500).getGrams());\n    }\n}\n",
        "app/src/main/java/com/acme/app/Checkout.java" to "package com.acme.app;\n\nimport com.acme.core.Shipping;\n\npublic class Checkout {\n    public int total(int price, int grams) {\n        return price + Shipping.cost(grams);\n    }\n}\n",
        "app/src/test/java/com/acme/app/CheckoutTest.java" to "package com.acme.app;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass CheckoutTest {\n    @Test\n    void medium() {\n        assertEquals(17, new Checkout().total(10, 800));\n    }\n}\n",
        "app/src/test/java/com/acme/app/CheckoutIT.java" to "package com.acme.app;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass CheckoutIT {\n    @Test\n    void heavy() {\n        assertEquals(22, new Checkout().total(10, 2000));\n    }\n}\n",
    )
    if (lombokConfig != null) files["lombok.config"] = lombokConfig
    return project("multi-$release-$lombokVersion-${lombokConfig != null}", files).also { dir ->
        val result = exec(dir, mvn("verify", "-Djacoco.haltOnFailure=false"), javaHome)
        check(result.exit == 0, "The modules with Lombok $lombokVersion on Java $release should build: ${result.tail()}")
    }
}

fun modules() {
    val dir = mavenMulti(System.getProperty("java.home"), 25, lombok, null)
    val core = dir.resolve("core/target/site/jacoco/jacoco.csv")
    val all = dir.resolve("report/target/site/jacoco-aggregate/jacoco.csv")
    check(lines(core, "Shipping") == "4 missed, 2 covered" && lines(all, "Shipping") == "1 missed, 5 covered", "Shipping should have 2 of 6 lines in core and 5 in the aggregate: ${lines(core, "Shipping")}, ${lines(all, "Shipping")}")
    testedOn("| Tests in one module that run code in another |", "Maven")
    check(csv(all)["Shipping"]?.let { it[5] == "0" && it[6] == "4" } == true, "The integration test should cover the last branch: ${csv(all)["Shipping"]}")
    val skipped = exec(dir, mvn("clean", "verify", "-Djacoco.haltOnFailure=false", "-DskipITs"))
    check(skipped.exit == 0 && csv(all)["Shipping"]?.let { it[5] == "1" && it[6] == "3" } == true, "Without the integration test, one branch should be missed: ${csv(all)["Shipping"]}")
    testedOn("| Integration tests with failsafe |", "Maven")

    // Lombok
    check(lines(core, "Parcel") == "absent", "Lombok $lombok should leave Parcel out of the report")
    val counted = mavenMulti(System.getProperty("java.home"), 25, lombok, "config.stopBubbling = true\nlombok.addLombokGeneratedAnnotation = false\n")
    check(lines(counted.resolve("core/target/site/jacoco/jacoco.csv"), "Parcel") != "absent", "With addLombokGeneratedAnnotation = false, Parcel should be counted")
    val jdk21 = jdk(21)
    if (jdk21 == null) {
        notes += "No JDK 21 in JAVA_HOME_21_X64 or ~/.sdkman: Lombok 1.18.32 and 1.18.34 not compared"
    } else {
        for ((version, present) in listOf("1.18.32" to true, "1.18.34" to false)) {
            val old = mavenMulti(jdk21, 21, version, null)
            check((lines(old.resolve("core/target/site/jacoco/jacoco.csv"), "Parcel") != "absent") == present, "Lombok $version should ${if (present) "count" else "leave out"} its code")
        }
        testedOn("| An upgrade to Lombok 1.18.34 or newer |", "Lombok")
    }
}

// ---------------------------------------------------------------- Gradle

val gradleJava = """

repositories { mavenCentral() }

dependencies {
    testImplementation(platform("org.junit:junit-bom:$junit"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

tasks.test { useJUnitPlatform() }
"""

val kotlinSample = mapOf(
    "src/main/kotlin/com/acme/shop/Shipping.kt" to "package com.acme.shop\n\ndata class Parcel(val id: String, val grams: Int)\n\nobject Shipping {\n    fun cost(parcel: Parcel): Int = when {\n        parcel.grams <= 500 -> 5\n        parcel.grams < 1000 -> 7\n        else -> 12\n    }\n}\n\nclass Untested {\n    fun twice(x: Int) = x * 2\n}\n",
    "src/test/kotlin/com/acme/shop/ShippingTest.kt" to "package com.acme.shop\n\nimport kotlin.test.Test\nimport kotlin.test.assertEquals\n\nclass ShippingTest {\n    @Test\n    fun light() {\n        assertEquals(5, Shipping.cost(Parcel(\"p1\", 100)))\n    }\n}\n",
)

val gradleKotlin = "\n\nrepositories { mavenCentral() }\n\ndependencies {\n    testImplementation(kotlin(\"test\"))\n}\n\nkotlin { jvmToolchain(25) }\n\ntasks.test { useJUnitPlatform() }\n"

fun gradleProject(name: String, build: String, sources: Map<String, String>): Path =
    project(name, sources + mapOf("settings.gradle.kts" to "rootProject.name = \"shop\"\n", "build.gradle.kts" to build))

fun gradleJacoco() {
    val md = read(patternsFile)
    val ruleMessage = "Rule violated for bundle shop: lines covered ratio is 0.25, but expected minimum is 0.80"

    // The plugin alone, with a rule
    val alone = "plugins {\n    java\n    jacoco\n}\n$gradleJava\ntasks.jacocoTestCoverageVerification {\n    violationRules { rule { limit { counter = \"LINE\"; minimum = \"0.80\".toBigDecimal() } } }\n}\n\n" +
        "tasks.register(\"printJacoco\") { doLast { println(\"JACOCO \" + jacoco.toolVersion) } }\n"
    val plain = gradleProject("gradle-alone", alone, javaSample)
    val run = exec(plain, gradle("printJacoco", "build"))
    check(run.exit == 0 && !plain.resolve("build/reports/jacoco").exists(), "The jacoco plugin alone should pass the build without a report: ${run.tail()}")
    testedOn("| The Gradle `jacoco` plugin alone |", "Gradle")
    check("JACOCO $gradleJacoco" in run.output, "Gradle $gradleVersion should use JaCoCo $gradleJacoco")
    check("Gradle 9.9 uses JaCoCo $gradleJacoco" in flat(read(measureFile)), "coverage-measure should name the JaCoCo version of Gradle")
    testedOn("| The JaCoCo version of Gradle |", "Gradle")
    check(exec(plain, gradle("jacocoTestReport")).exit == 0 && plain.resolve("build/reports/jacoco/test/html/index.html").exists() && !plain.resolve("build/reports/jacoco/test/jacocoTestReport.xml").exists(), "Gradle should write only HTML by default")
    testedOn("| The report formats of Gradle |", "Gradle")

    // The block of the page
    val block = code(md, "// coverage: gradle jacoco", "kotlin")
    val wired = gradleProject("gradle-jacoco", block + gradleJava, javaSample)
    val wiredRun = exec(wired, gradle("build"))
    check(wiredRun.exit != 0 && ruleMessage in wiredRun.output && wired.resolve("build/reports/jacoco/test/jacocoTestReport.xml").exists(), "The Gradle block should write XML and fail with: $ruleMessage: ${wiredRun.tail()}")
    check("`./gradlew build` then writes `build/reports/jacoco/test/` and fails with `$ruleMessage`" in flat(md), "patterns.md should quote the Gradle message")

    // Kotlin with JaCoCo
    val kotlinJacoco = "plugins {\n    kotlin(\"jvm\") version \"$kotlinVersion\"\n    jacoco\n}\n\njacoco {\n    toolVersion = \"$jacoco\"\n}\n$gradleKotlin\ntasks.test { finalizedBy(tasks.jacocoTestReport) }\ntasks.jacocoTestReport { reports { csv.required = true } }\n"
    val kj = gradleProject("kotlin-jacoco", kotlinJacoco, kotlinSample)
    check(exec(kj, gradle("test")).exit == 0, "The Kotlin sample should build with JaCoCo")
    val rows = csv(kj.resolve("build/reports/jacoco/test/jacocoTestReport.csv")).values
    val missed = rows.sumOf { it[7].toInt() }
    val covered = rows.sumOf { it[8].toInt() }
    check(missed == 4 && covered == 4, "JaCoCo should find 4 of 8 Kotlin lines: $covered of ${missed + covered}")
}

fun gradleKover() {
    val md = read(patternsFile)
    val block = code(md, "// coverage: gradle kover", "kotlin")
    val message = "Rule violated: lines covered percentage is 42.857100, but expected minimum is 80"
    val generated = "src/main/kotlin/com/acme/shop/generated/Mapper.kt" to "package com.acme.shop.generated\n\nclass Mapper {\n    fun map(x: Int) = x + 1\n}\n"
    val dir = gradleProject("kover", block + gradleKotlin, kotlinSample + generated)
    val run = exec(dir, gradle("build", "--warning-mode", "all"))
    check(run.exit != 0 && message in run.output, "Kover should fail the build with: $message, the generated package left out: ${run.tail()}")
    check(message in flat(md), "patterns.md should quote: $message")
    testedOn("| The same Kotlin code with JaCoCo and with Kover |", "Gradle", "Kover Gradle")
    val warning = "The Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11."
    check(warning in run.output, "Kover should warn: $warning")
    testedOn("| The Kover Gradle plugin 0.9.11 on Gradle 9.9 |", "Kover Gradle")
    check(exec(dir, gradle("koverXmlReport")).exit == 0 && dir.resolve("build/reports/kover/report.xml").exists(), "koverXmlReport should write build/reports/kover/report.xml")
}

fun koverMaven() {
    val md = read(patternsFile)
    val block = code(md, "<!-- coverage: kover maven -->", "xml")
    val files = mapOf(
        "src/main/java/com/acme/core/Shipping.java" to shipping.replace("package com.acme.shop;", "package com.acme.core;").replace(Regex("\\n    @Generated.*?\\n    }\\n\\n    @interface Generated \\{\\n    }\\n", RegexOption.DOT_MATCHES_ALL), "\n"),
        "src/main/java/com/acme/app/Checkout.java" to "package com.acme.app;\n\nimport com.acme.core.Shipping;\n\npublic class Checkout {\n    public int total(int price, int grams) {\n        return price + Shipping.cost(grams);\n    }\n}\n",
        "src/test/java/com/acme/app/CheckoutTest.java" to "package com.acme.app;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass CheckoutTest {\n    @Test\n    void medium() {\n        assertEquals(17, new Checkout().total(10, 800));\n    }\n}\n",
        "src/test/java/com/acme/app/CheckoutIT.java" to "package com.acme.app;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass CheckoutIT {\n    @Test\n    void heavy() {\n        assertEquals(22, new Checkout().total(10, 2000));\n    }\n}\n",
    )
    val dir = project("kover-maven", files + ("pom.xml" to pom("app", "", listOf(surefirePlugin(), failsafePlugin, block).joinToString("\n"))))
    val run = exec(dir, mvn("verify"))
    check(run.exit != 0 && "Rule violated: lines covered percentage is 75.000000, but expected minimum is 80" in run.output && "Tests run: 1, Failures: 0" in run.output, "Kover in Maven should run both tests and fail its rule: ${run.tail()}")
    val report = dir.resolve("target/site/kover/report.xml")
    check(report.exists() && Regex("<counter type=\"BRANCH\" missed=\"1\" covered=\"3\"/>\\s*<counter type=\"LINE\"[^>]*/>\\s*<counter type=\"METHOD\"[^>]*/>\\s*<counter type=\"CLASS\"[^>]*/>\\s*</report>").containsMatchIn(read(report)), "Kover in Maven should miss the branch that only the integration test runs")
    testedOn("| Kover's Maven plugin with failsafe |", "Kover Maven")
}

// ---------------------------------------------------------------- the legacy steps

fun legacy() {
    val md = read(stepsFile)
    val patterns = read(patternsFile)
    val block = code(patterns, "<!-- coverage: jacoco maven -->", "xml")
    val smoke = "package com.acme.shop;\n\nimport org.junit.jupiter.api.Test;\n\nclass SmokeTest {\n    @Test\n    void starts() {\n    }\n}\n"
    val dir = project("legacy", javaSample + ("src/test/java/com/acme/shop/SmokeTest.java" to smoke) + ("pom.xml" to pom("shop", "", surefirePlugin() + "\n" + block)))
    val git = listOf("git", "-c", "user.name=check", "-c", "user.email=check@example.com")
    exec(dir, listOf("git", "init", "-q"))
    exec(dir, git + listOf("add", "."))
    exec(dir, git + listOf("commit", "-q", "-m", "Start"))
    val shippingFile = dir.resolve("src/main/java/com/acme/shop/Shipping.java")
    for (change in 1..2) {
        shippingFile.writeText(read(shippingFile).replace("public class Shipping {", "// change $change\npublic class Shipping {"))
        exec(dir, git + listOf("commit", "-q", "-am", "Change $change"))
    }
    check(exec(dir, mvn("verify", "-Djacoco.haltOnFailure=false")).exit == 0, "The legacy sample should build")
    val hotspots = exec(dir, listOf("bash", "-c", code(md, "# legacy: hotspots", "bash")))
    check(hotspots.exit == 0 && hotspots.output == block(md, "12 com.acme.shop.Shipping", "text"), "The hotspot command should print the page's lines: ${hotspots.output}")
    val current = exec(dir, listOf("bash", "-c", code(md, "# legacy: current", "bash")))
    check(current.output.trim() == "0.25" && "On the sample it prints `0.25`." in flat(md), "The current coverage should be 0.25: ${current.output}")

    val rules = code(md, "<!-- legacy: rules -->", "xml")
    val ruled = block.replace(Regex("<rules>.*</rules>", RegexOption.DOT_MATCHES_ALL), rules.trim())
    dir.resolve("pom.xml").writeText(pom("shop", "", surefirePlugin() + "\n" + ruled))
    val passes = exec(dir, mvn("clean", "verify"))
    check(passes.exit == 0 && "All coverage checks have been met." in passes.output, "The rules should pass at today's coverage: ${passes.tail()}")
    Files.delete(dir.resolve("src/test/java/com/acme/shop/ShippingTest.java"))
    val bundle = "Rule violated for bundle shop: lines covered ratio is 0.00, but expected minimum is 0.25"
    val fallen = exec(dir, mvn("clean", "verify"))
    check(fallen.exit != 0 && bundle in fallen.output && bundle in flat(md), "Without ShippingTest the bundle rule should fail with: $bundle")
    dir.resolve("src/test/java/com/acme/shop/ShippingTest.java").writeText(shippingTest)
    project("legacy", mapOf(
        "src/main/java/com/acme/shop/billing/Invoice.java" to "package com.acme.shop.billing;\n\npublic class Invoice {\n    public int net(int gross) {\n        return gross * 100 / 119;\n    }\n\n    public int vat(int gross) {\n        return gross - net(gross);\n    }\n}\n",
        "src/test/java/com/acme/shop/billing/InvoiceTest.java" to "package com.acme.shop.billing;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\nclass InvoiceTest {\n    @Test\n    void net() {\n        assertEquals(100, new Invoice().net(119));\n    }\n}\n",
    ))
    val packageMessage = Regex("Rule violated for package com.acme.shop.billing: lines covered ratio is [0-9.]+, but expected minimum is 0.80").find(exec(dir, mvn("clean", "verify")).output)?.value
    check(packageMessage != null && packageMessage in flat(md), "A new package below its minimum should fail with the page's message: $packageMessage")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/coverage")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

fun exec(dir: Path, command: List<String>, javaHome: String = System.getProperty("java.home")): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = javaHome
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

fun newest(versions: List<String>): String = versions.maxWithOrNull { a, b -> compare(a, b) }!!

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

fun download(path: String): Path = downloadFrom(central, path)

/** Metadata is loaded again once a day. */
fun downloadFrom(base: String, path: String): Path {
    val name = path.substringAfterLast('/')
    val metadata = name == "maven-metadata.xml"
    val target = cache.resolve(if (metadata) (base.substringAfter("//").substringBefore('/') + "_" + path).replace('/', '_') else name)
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $base$path")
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
work = Files.createTempDirectory("verify-coverage")
versions()
mavenSingle()
modules()
gradleJacoco()
gradleKover()
koverMaven()
legacy()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
