#!/usr/bin/env kotlin
/*
 * Checks the approval-testing plugin. Run from the repository root with JDK 25:
 * kotlin tests/approval-testing/VerifyApprovalTesting.main.kts
 *
 * It compares the versions in the skills with Maven Central and reads the reporters of ApprovalTests from its sources and
 * the mode of Selfie from its classes. It builds the examples of patterns.md in Java and Kotlin with Maven, approves them
 * as the skill says and runs them again, then switches Selfie between its modes. It runs a probe for each pitfall, the
 * golden master of golden-master.md with PIT, the endpoint on Spring Boot 3.5 and 4.2, and a Gradle build with another
 * default locale. It checks every link. The tests never open a diff tool: each run sets APPROVAL_TESTS_USE_REPORTER, or an
 * AI agent variable for the probe of that reporter. Everything is cached in $TMPDIR/verify-approval-testing, with its own
 * local Maven repository and Gradle home, so ~/.m2 and ~/.gradle stay as they are.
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
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/approval-testing/skills/approval-testing-code")
val legacy: Path = Path.of("plugins/approval-testing/skills/approval-testing-legacy")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val legacyFile: Path = legacy.resolve("SKILL.md")
val goldenFile: Path = legacy.resolve("references/golden-master.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-approval-testing")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val approvals = "32.2.0"
val selfie = "3.1.2"
val gson = "2.15.0"
val junit = "6.1.3"
val kotlinVersion = "2.4.21"
val pit = "1.31.1"
val junitPlugin = "1.2.3"
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val gradleVersion = "9.9.4"
val mavenVersion = "3.9.16"

val quiet = "org.approvaltests.reporters.QuietReporter"
val agentVariables = listOf("AI_AGENT", "APPROVAL_TESTS_AGENT", "CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT", "CODEX_SANDBOX", "CURSOR_AGENT", "CURSOR_TRACE_ID", "GEMINI_CLI", "OPENCODE")
val german = "-Duser.language=de -Duser.country=DE"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

/** The lines of a received or approved file, without the spaces that combination approvals leave at the end. */
fun trimmed(text: String): List<String> = javaLines(text).map { it.trimEnd() }

// ---------------------------------------------------------------- versions and sources

fun classVersion(jar: Path, entry: String): Int = ZipFile(jar.toFile()).use { zip ->
    zip.getInputStream(zip.getEntry(entry)).use { val b = it.readNBytes(8); ((b[6].toInt() and 0xff) shl 8) or (b[7].toInt() and 0xff) }
}

fun jar(group: String, artifact: String, version: String): Path = download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")

fun pom(group: String, artifact: String, version: String): String = read(download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom"))

fun entryText(jar: Path, entry: String): String = ZipFile(jar.toFile()).use { zip -> zip.getEntry(entry)?.let { String(zip.getInputStream(it).readAllBytes(), Charsets.ISO_8859_1) } ?: "" }

fun versions() {
    for ((artifact, version) in listOf("com/approvaltests/approvaltests" to approvals, "com/diffplug/selfie/selfie-runner-junit5" to selfie, "com/google/code/gson/gson" to gson)) {
        val newest = newest(versionsOf(artifact), "")
        if (compare(newest, version) > 0) notes += "Maven Central has $artifact $newest, the skills name $version"
    }
    val text = flat(read(codeFile))
    check("`com.approvaltests:approvaltests` $approvals" in text && "`com.diffplug.selfie:selfie-runner-junit5` $selfie" in text, "The SKILL.md table should name ApprovalTests $approvals and Selfie $selfie")
    val approvalJar = jar("com.approvaltests", "approvaltests", approvals)
    check(classVersion(approvalJar, "org/approvaltests/Approvals.class") == 52, "ApprovalTests $approvals should have Java 8 class files")
    val selfieJar = jar("com.diffplug.selfie", "selfie-runner-junit5", selfie)
    check(classVersion(selfieJar, "com/diffplug/selfie/junit5/SelfieExtension.class") == 55, "Selfie $selfie should have Java 11 class files")
    val selfiePom = pom("com.diffplug.selfie", "selfie-runner-junit5", selfie)
    val stdlib = Regex("<artifactId>kotlin-stdlib</artifactId>\\s*<version>([^<]+)</version>").find(selfiePom)?.groupValues?.get(1)
    check(stdlib != null && "brings `kotlin-stdlib` $stdlib" in text, "SKILL.md should say which kotlin-stdlib Selfie brings: $stdlib")
    val approvalPom = pom("com.approvaltests", "approvaltests", approvals)
    for (artifact in listOf("gson", "jackson-databind")) {
        val optional = Regex("<artifactId>$artifact</artifactId>.*?</dependency>", RegexOption.DOT_MATCHES_ALL).findAll(approvalPom).all { "<optional>true</optional>" in it.value }
        check(optional, "ApprovalTests should declare $artifact as optional")
    }
    for ((line, boot) in boots) {
        val managed = Regex("<gson.version>([^<]+)</gson.version>").find(pom("org.springframework.boot", "spring-boot-dependencies", boot))?.groupValues?.get(1)
        check(managed != null, "Spring Boot $line should manage Gson")
    }
}

fun sources() {
    val approvalJar = jar("com.approvaltests", "approvaltests", approvals)
    fun source(name: String) = entryText(approvalJar, "org/approvaltests/reporters/$name.java").replace(Regex("\\s+"), " ")
    check("PitReporter.INSTANCE, EnvironmentVariableReporter.INSTANCE, AiCodingAgentReporter.INSTANCE" in source("DefaultFrontLoadedReporter"), "The front-loaded reporters should be PIT, the variable and the AI agent")
    check("super(IntelliJReporter.INSTANCE, ReportWithDiffToolOnWindows.INSTANCE, ReportWithDiffToolOnMac.INSTANCE, ReportWithDiffToolOnLinux.INSTANCE, JunitReporter.INSTANCE, QuietReporter.INSTANCE)" in source("DiffReporter"), "DiffReporter should try IntelliJ, the diff tools, JUnit, then nothing")
    check("\"APPROVAL_TESTS_USE_REPORTER\"" in source("EnvironmentVariableReporter"), "The variable should be APPROVAL_TESTS_USE_REPORTER")
    val agent = source("AiCodingAgentReporter")
    check(listOf("CLAUDECODE", "CURSOR_AGENT", "GEMINI_CLI").all { "\"$it\"" in agent }, "The AI agent reporter should know CLAUDECODE, CURSOR_AGENT and GEMINI_CLI")
    val mac = source("macosx/ReportWithDiffToolOnMac")
    check("ReportWithFileMergeMac" in mac && "ReportWithBeyondCompareMac" in mac, "On macOS, ApprovalTests should try FileMerge and Beyond Compare")
    testedOn("| No reporter set, on a developer machine |", "Source")
    testedOn("| Received files in git |", "Rule")

    val selfieJar = jar("com.diffplug.selfie", "selfie-runner-junit5", selfie)
    val mode = entryText(selfieJar, "com/diffplug/selfie/junit5/SelfieSettingsAPIKt.class")
    check(listOf("selfie", "SELFIE", "ci", "CI", "true", "lowercaseFromEnvOrSys").all { it in mode }, "Selfie should read selfie, SELFIE, ci and CI from the environment or system properties")
    val folders = entryText(selfieJar, "com/diffplug/selfie/junit5/SelfieSettingsAPI.class")
    check(listOf("src/test/java", "src/test/kotlin", "src/test/groovy", "src/test/scala", "src/test/resources").all { it in folders }, "Selfie should know the test folders of the page")
}

// ---------------------------------------------------------------- Maven projects

fun mavenPom(dependencies: String, plugins: String = "", kotlin: Boolean = false) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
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
    ${if (kotlin) "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinVersion</version><scope>test</scope></dependency>" else ""}
    $dependencies
  </dependencies>
  <build>
    <pluginManagement><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version></plugin></plugins></pluginManagement>
    <plugins>
      ${if (kotlin) "<plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinVersion</version><extensions>true</extensions><configuration><jvmTarget>21</jvmTarget></configuration></plugin>" else ""}
      $plugins
    </plugins>
  </build>
</project>
""".trimStart()

val approvalDependency = "<dependency><groupId>com.approvaltests</groupId><artifactId>approvaltests</artifactId><version>$approvals</version><scope>test</scope></dependency>"

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

val javaTests = "src/test/java/com/acme/shop/"
val kotlinTests = "src/test/kotlin/com/acme/shop/"
val javaMain = "src/main/java/com/acme/shop/"

/** Turns each received file into the approved one, as the skill says. */
fun approve(dir: Path) {
    Files.walk(dir.resolve("src")).use { walk -> walk.filter { ".received." in it.fileName.toString() }.toList() }.forEach { received ->
        val name = received.fileName.toString()
        val target = if (name.endsWith(".received.txt") && name.count { it == '.' } == 2) {
            val source = received.resolveSibling(name.removeSuffix(".received.txt") + ".java")
            if (source.exists()) source else received.resolveSibling(name.replace(".received.", ".approved."))
        } else {
            received.resolveSibling(name.replace(".received.", ".approved."))
        }
        Files.move(received, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

fun received(dir: Path): List<String> = Files.walk(dir.resolve("src")).use { walk -> walk.filter { ".received." in it.fileName.toString() }.map { dir.relativize(it).toString() }.sorted().toList() }

/** Total tests and failures plus errors of the last summary of Surefire. */
fun summary(result: Result): Pair<Int, Int> = Regex("Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: \\d+\\s*$", RegexOption.MULTILINE).findAll(result.output).lastOrNull()
    ?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() + it.groupValues[3].toInt() } ?: (0 to -1)

fun patterns() {
    val md = read(patternsFile)
    val dependencies = code(md, "<!-- approval: maven -->", "xml").lines().filter { !it.trimStart().startsWith("<!--") }.joinToString("\n")
    val files = mapOf(
        "pom.xml" to mavenPom(dependencies, code(md, "<!-- approval: maven locale -->", "xml"), kotlin = true),
        javaMain + "ReceiptPrinter.java" to code(md, "// approval: receipt printer", "java"),
        javaTests + "ReceiptPrinterTest.java" to code(md, "// approval: receipt test", "java"),
        javaTests + "CustomerLabelTest.java" to code(md, "// approval: parameterized", "java"),
        javaTests + "CustomerJsonTest.java" to code(md, "// approval: json", "java"),
        javaTests + "InlineLabelTest.java" to code(md, "// approval: inline", "java"),
        kotlinTests + "ReceiptKotlinTest.kt" to code(md, "// approval: kotlin", "kotlin"),
        javaTests + "LabelSelfieTest.java" to code(md, "// selfie: java", "java"),
        kotlinTests + "LabelKotlinSelfieTest.kt" to code(md, "// selfie: kotlin", "kotlin"),
    )
    val dir = project("patterns", files)

    // First run: the approval tests fail and write received files, Selfie writes its values
    val first = exec(dir, mvn("test"))
    check(summary(first) == (9 to 6), "The first run should run 9 tests, the 6 approval tests failing: ${summary(first)} ${first.tail()}")
    val expected = listOf(
        "$javaTests" + "CustomerJsonTest.customer.received.json",
        "$javaTests" + "CustomerLabelTest.label.Ada.received.txt",
        "$javaTests" + "CustomerLabelTest.label.Grace.received.txt",
        "$javaTests" + "InlineLabelTest.received.txt",
        "$javaTests" + "ReceiptPrinterTest.printsTheItems.received.txt",
        "$kotlinTests" + "ReceiptKotlinTest.prints the items.received.txt",
    )
    check(received(dir) == expected, "The first run should write the received files of the page: ${received(dir)}")
    val receipt = trimmed(block(md, "Receipt guid_1", "text"))
    check(trimmed(readOr(dir.resolve(javaTests + "ReceiptPrinterTest.printsTheItems.received.txt"))) == receipt, "The scrubbed receipt should be the one of the page")
    check(trimmed(readOr(dir.resolve(kotlinTests + "ReceiptKotlinTest.prints the items.received.txt"))) == receipt, "The Kotlin test should write the same receipt")
    check(trimmed(readOr(dir.resolve(javaTests + "CustomerJsonTest.customer.received.json"))) == trimmed(block(md, "{\n  \"name\"", "json")), "verifyJson should pretty-print as on the page")
    check(readOr(dir.resolve(javaTests + "CustomerLabelTest.label.Ada.received.txt")).trim() == "Customer: Ada", "The parameterized file should hold its own value")
    check(block(md, "        var expected = \"\"\"\n            Customer", "java") in readOr(dir.resolve(javaTests + "InlineLabelTest.received.txt")), "The inline received file should be the test class with the text block of the page")
    check("toBe(\"Customer: Ada\")" in readOr(dir.resolve(javaTests + "LabelSelfieTest.java")) && "toMatchDisk()" in readOr(dir.resolve(javaTests + "LabelSelfieTest.java")), "Selfie should rewrite toBe_TODO and toMatchDisk_TODO")
    check(trimmed(readOr(dir.resolve(javaTests + "LabelSelfieTest.ss"))) == trimmed(block(md, "╔═ disk ═╗", "text")), "LabelSelfieTest.ss should be the one of the page")
    check(dir.resolve(javaTests + "LabelKotlinSelfieTest.ss").exists() && !dir.resolve(kotlinTests + "LabelKotlinSelfieTest.ss").exists(), "In a project with Java and Kotlin tests, Selfie should write the Kotlin snapshot to src/test/java")
    testedOn("| Selfie in a project with Java and Kotlin tests |", "Maven")
    testedOn("| A Kotlin test name in backticks |", "Maven")

    // Approve as the skill says, then the tests pass twice
    approve(dir)
    val second = exec(dir, mvn("test"))
    val third = exec(dir, mvn("test"))
    check(summary(second) == (9 to 0) && summary(third) == (9 to 0), "After approving, all 9 tests should pass twice: ${second.tail()}")
    testedOn("| Output with the current time or a new id |", "Maven")

    // Selfie's modes
    val mode = javaTests + "ModeSelfieTest.java"
    val modeTest = "package com.acme.shop;\n\nimport static com.diffplug.selfie.Selfie.expectSelfie;\n\nimport org.junit.jupiter.api.Test;\n\nclass ModeSelfieTest {\n    @Test\n    void mode() {\n        expectSelfie(\"Customer: Linus\").toBe_TODO();\n    }\n}\n"
    dir.resolve(mode).writeText(modeTest)
    val ci = exec(dir, mvn("test", "-Dtest=ModeSelfieTest"), mapOf("CI" to "true"))
    check(ci.exit != 0 && "Can't call `toBe_TODO` in readonly mode!" in ci.output && read(dir.resolve(mode)) == modeTest, "With CI=true, toBe_TODO should fail and change nothing")
    testedOn("| Selfie with `CI=true` |", "Maven")
    val readonly = exec(dir, mvn("test", "-Dtest=ModeSelfieTest"), mapOf("SELFIE" to "readonly"))
    check(readonly.exit != 0 && "readonly mode" in readonly.output, "With SELFIE=readonly, toBe_TODO should fail")
    val jenkins = exec(dir, mvn("test", "-Dtest=ModeSelfieTest"))
    check(jenkins.exit == 0 && "toBe(\"Customer: Linus\")" in read(dir.resolve(mode)), "Without CI and SELFIE, toBe_TODO should pass and rewrite the test")
    testedOn("| Selfie on a CI server without `CI=true`, such as Jenkins |", "Maven")
    check("`Can't call toBe_TODO in readonly mode!`" in read(pitfallsFile), "pitfalls.md should quote the read-only message")

    val missing = javaTests + "MissingSelfieTest.java"
    val missingTest = "package com.acme.shop;\n\nimport static com.diffplug.selfie.Selfie.expectSelfie;\n\nimport org.junit.jupiter.api.Test;\n\nclass MissingSelfieTest {\n    @Test\n    void missing() {\n        expectSelfie(\"Customer: Ken\").toMatchDisk();\n    }\n}\n"
    dir.resolve(missing).writeText(missingTest)
    val notFound = exec(dir, mvn("test", "-Dtest=MissingSelfieTest"))
    check(notFound.exit != 0 && "Snapshot not found" in notFound.output, "A missing snapshot should fail with Snapshot not found, also locally")
    dir.resolve(missing).writeText("// selfieonce\n$missingTest")
    val once = exec(dir, mvn("test", "-Dtest=MissingSelfieTest"))
    check(once.exit == 0 && "Customer: Ken" in readOr(dir.resolve(javaTests + "MissingSelfieTest.ss")) && "selfieonce" !in read(dir.resolve(missing)), "// selfieonce should write the snapshot and go away")
    testedOn("| Selfie, `toMatchDisk()` without a snapshot |", "Maven")
}

// ---------------------------------------------------------------- pitfalls

val format = "package com.acme.shop;\n\nimport org.approvaltests.Approvals;\nimport org.junit.jupiter.api.Test;\n\nclass LocaleTest {\n    @Test\n    void price() {\n        Approvals.verify(String.format(\"%.2f\", 7.0));\n    }\n}\n"

fun pitfalls() {
    val md = read(patternsFile)
    val files = mapOf(
        javaMain + "ReceiptPrinter.java" to code(md, "// approval: receipt printer", "java"),
        javaTests + "RawReceiptTest.java" to "package com.acme.shop;\n\nimport java.util.Map;\nimport org.approvaltests.Approvals;\nimport org.junit.jupiter.api.Test;\n\nclass RawReceiptTest {\n    @Test\n    void raw() {\n        Approvals.verify(new ReceiptPrinter().print(\"Ada\", Map.of(\"Coffee\", 450)));\n    }\n}\n",
        javaTests + "DuplicateTest.java" to "package com.acme.shop;\n\nimport org.approvaltests.Approvals;\nimport org.junit.jupiter.params.ParameterizedTest;\nimport org.junit.jupiter.params.provider.ValueSource;\n\nclass DuplicateTest {\n    @ParameterizedTest\n    @ValueSource(strings = {\"Ada\", \"Grace\"})\n    void label(String customer) {\n        Approvals.verify(\"Customer: \" + customer);\n    }\n}\n",
        javaTests + "GsonTest.java" to "package com.acme.shop;\n\nimport org.approvaltests.JsonApprovals;\nimport org.junit.jupiter.api.Test;\n\nclass GsonTest {\n    @Test\n    void json() {\n        JsonApprovals.verifyJson(\"{}\");\n    }\n}\n",
        javaTests + "Jackson3Test.java" to "package com.acme.shop;\n\nimport java.util.Map;\nimport org.approvaltests.JsonJackson3Approvals;\nimport org.junit.jupiter.api.Test;\n\nclass Jackson3Test {\n    @Test\n    void json() {\n        JsonJackson3Approvals.verifyAsJson(Map.of(\"a\", 1));\n    }\n}\n",
        javaTests + "LocaleTest.java" to format,
        javaTests + "CrlfTest.java" to "package com.acme.shop;\n\nimport org.approvaltests.Approvals;\nimport org.junit.jupiter.api.Test;\n\nclass CrlfTest {\n    @Test\n    void lines() {\n        Approvals.verify(\"a\\nb\\n\");\n    }\n}\n",
        javaTests + "CrlfTest.lines.approved.txt" to "a\r\nb\r\n",
        "pom.xml" to mavenPom("$approvalDependency\n    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter-params</artifactId><scope>test</scope></dependency>"),
    )
    val dir = project("pitfalls", files)
    exec(dir, mvn("test", "-Dtest=RawReceiptTest,LocaleTest"))
    approve(dir)
    val raw = exec(dir, mvn("test", "-Dtest=RawReceiptTest"))
    check(raw.exit != 0 && received(dir).any { "RawReceiptTest.raw.received.txt" in it }, "Without scrubbers, the receipt should differ on the second run")

    val duplicate = exec(dir, mvn("test", "-Dtest=DuplicateTest"))
    check("ApprovalsDuplicateVerifyException" in duplicate.output && "By default, ApprovalTests only allows one verify() call per test." in duplicate.output, "Two verify calls for one file should fail with ApprovalsDuplicateVerifyException")
    testedOn("| Two `verify` calls for the same file, such as a parameterized test |", "Maven")
    check("`By default, ApprovalTests only allows one verify() call per test.`" in read(pitfallsFile), "pitfalls.md should quote the duplicate message")

    val json = exec(dir, mvn("test", "-Dtest=GsonTest"))
    check("NoClassDefFoundError" in json.output && "com/google/gson/" in json.output, "JsonApprovals without Gson should fail with NoClassDefFoundError")
    testedOn("| `JsonApprovals` without Gson |", "Maven")
    val jackson = exec(dir, mvn("test", "-Dtest=Jackson3Test"))
    check("NoClassDefFoundError" in jackson.output && "tools/jackson/core/JacksonException" in jackson.output, "JsonJackson3Approvals without Jackson 3 should fail with NoClassDefFoundError")
    testedOn("| `JsonJackson3Approvals` without Jackson 3 |", "Maven")

    val crlf = exec(dir, mvn("test", "-Dtest=CrlfTest"))
    check(crlf.exit == 0, "An approved file with CRLF should match output with LF: ${crlf.tail()}")
    testedOn("| Line endings |", "Maven")

    val junitReporter = exec(dir, mvn("test", "-Dtest=RawReceiptTest"), mapOf("APPROVAL_TESTS_USE_REPORTER" to "org.approvaltests.reporters.JunitReporter"))
    check("AssertionFailedError" in junitReporter.output && "To approve run : mv -f" in junitReporter.output, "The JUnit reporter should fail with both texts and log the mv command")
    testedOn("| `APPROVAL_TESTS_USE_REPORTER=org.approvaltests.reporters.JunitReporter` |", "Maven")
    val agent = exec(dir, mvn("test", "-Dtest=RawReceiptTest"), mapOf("APPROVAL_TESTS_USE_REPORTER" to null, "CLAUDECODE" to "1"))
    check("APPROVAL TEST FAILED" in agent.output && "approve_with: mv -f" in agent.output, "With CLAUDECODE set, ApprovalTests should print the paths and the mv command")
    testedOn("| Tests run by an AI coding agent |", "Maven")

    // The locale: a machine with a German default locale, without and with the setting of the page
    val germanRun = exec(dir, mvn("test", "-Dtest=LocaleTest"), mapOf("JAVA_TOOL_OPTIONS" to german))
    check(germanRun.exit != 0 && "7,00" in readOr(dir.resolve(javaTests + "LocaleTest.price.received.txt")), "With a German locale, the price should print 7,00")
    dir.resolve("pom.xml").writeText(read(dir.resolve("pom.xml")).replace("<plugins>\n", "<plugins>\n" + code(md, "<!-- approval: maven locale -->", "xml")))
    val fixed = exec(dir, mvn("test", "-Dtest=LocaleTest"), mapOf("JAVA_TOOL_OPTIONS" to german))
    check(fixed.exit == 0, "With the argLine of the page, the German machine should print 7.00: ${fixed.tail()}")
}

// ---------------------------------------------------------------- golden master

fun pitPlugin(target: String, test: String) = """
<plugin><groupId>org.pitest</groupId><artifactId>pitest-maven</artifactId><version>$pit</version>
  <dependencies><dependency><groupId>org.pitest</groupId><artifactId>pitest-junit5-plugin</artifactId><version>$junitPlugin</version></dependency></dependencies>
  <configuration><targetClasses><param>$target</param></targetClasses><targetTests><param>$test</param></targetTests><outputFormats><param>XML</param></outputFormats><timestampedReports>false</timestampedReports></configuration>
</plugin>
""".trimIndent()

data class Mutant(val status: String, val line: Int, val mutator: String)

fun mutants(dir: Path): List<Mutant> {
    val file = dir.resolve("target/pit-reports/mutations.xml")
    if (!file.exists()) return emptyList()
    return Regex("<mutation [^>]*status='([A-Z_]+)'.*?<lineNumber>(\\d+)</lineNumber>.*?<mutator>[^<]*\\.([A-Za-z]+)</mutator>", RegexOption.DOT_MATCHES_ALL)
        .findAll(read(file)).map { Mutant(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3]) }.toList()
}

fun score(result: Result): String = Regex("Generated \\d+ mutations Killed \\d+ \\(\\d+%\\)").find(result.output)?.value ?: "no score"

fun golden() {
    val md = read(goldenFile)
    val shipping = code(md, "// golden: shipping cost", "java")
    val first = code(md, "// golden: first test", "java")
    val legacyTests = "src/test/java/com/acme/legacy/"
    val pitGoal = listOf("test-compile", "org.pitest:pitest-maven:$pit:mutationCoverage")
    val dir = project("golden", mapOf(
        "src/main/java/com/acme/legacy/ShippingCost.java" to shipping,
        legacyTests + "ShippingCostTest.java" to first,
        "pom.xml" to mavenPom(approvalDependency, pitPlugin("com.acme.legacy.ShippingCost", "com.acme.legacy.ShippingCostTest")),
    ))
    val approvedFile = dir.resolve(legacyTests + "ShippingCostTest.prices.approved.txt")
    exec(dir, mvn("test"))
    val firstLines = trimmed(readOr(dir.resolve(legacyTests + "ShippingCostTest.prices.received.txt")))
    check(firstLines.size == 12 && firstLines.take(4) == trimmed(block(md, "[CH, 100, false]", "text")), "The first golden master should have 12 lines starting as on the page: $firstLines")
    approve(dir)

    // PIT with and without the setting
    val weak = exec(dir, mvn(*pitGoal.toTypedArray()))
    check(score(weak) == "Generated 19 mutations Killed 15 (79%)" && "`${score(weak)}`" in read(goldenFile), "The first golden master should kill 15 of 19 mutants: ${score(weak)}")
    val lines = javaLines(shipping)
    fun lineOf(text: String) = lines.indexOfFirst { text in it } + 1
    val boundaries = listOf(lineOf("grams <= 500"), lineOf("grams <= 500"), lineOf("grams < 1000"), lineOf("grams > 30000")).sorted()
    val survivors = mutants(dir).filter { it.status == "SURVIVED" }
    check(survivors.map { it.line }.sorted() == boundaries && survivors.all { it.mutator == "ConditionalsBoundaryMutator" }, "The survivors should be the boundary mutants of the page: $survivors")
    dir.resolve(legacyTests + "ShippingCostTest.java").writeText(first.replace("        Approvals.settings().allowMultipleVerifyCallsForThisClass();\n", ""))
    val fake = exec(dir, mvn(*pitGoal.toTypedArray()))
    check(score(fake) == "Generated 19 mutations Killed 19 (100%)", "Without the setting, PIT should report every mutant killed: ${score(fake)}")
    check("`Generated 19 mutations Killed 19 (100%)`: PIT runs the" in flat(read(goldenFile)), "golden-master.md should show the score without the setting")
    check("allowMultipleVerifyCallsForThisClass();" in read(legacyFile), "The legacy skill should show the setting")

    // The boundaries
    val boundaryLine = code(md, "// golden: boundaries", "java").trimEnd()
    dir.resolve(legacyTests + "ShippingCostTest.java").writeText(first.replace(Regex("            new Integer\\[] \\{[^}]*},"), Regex.escapeReplacement(boundaryLine)))
    Files.delete(approvedFile)
    exec(dir, mvn("test"))
    val all = trimmed(readOr(dir.resolve(legacyTests + "ShippingCostTest.prices.received.txt")))
    check(all.size == 60 && all.containsAll(trimmed(block(md, "[CH, 500, false]", "text"))), "With the boundaries, the golden master should have 60 lines with those of the page: ${all.size}")
    approve(dir)
    val strong = exec(dir, mvn(*pitGoal.toTypedArray()))
    check(score(strong) == "Generated 19 mutations Killed 19 (100%)" && mutants(dir).all { it.status == "KILLED" }, "With the boundaries, PIT should kill all 19 mutants: ${score(strong)}")
}

// ---------------------------------------------------------------- Spring Boot

val application = """
package com.acme.legacy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class LegacyApplication {
    public static void main(String[] args) {
        SpringApplication.run(LegacyApplication.class, args);
    }
}
""".trimStart()

fun endpoint(line: String) {
    val md = read(goldenFile)
    val boot = boots.getValue(line)
    val web = if (line == "3.5") "spring-boot-starter-web" else "spring-boot-starter-webmvc"
    val webTest = if (line == "3.5") "spring-boot-starter-test" else "spring-boot-starter-webmvc-test"
    val testCode = code(md, "// golden: endpoint", "java").let {
        if (line == "3.5") it.replace("org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest", "org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest") else it
    }
    val pomText = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>legacy</artifactId>
  <version>1.0</version>
  <properties><java.version>21</java.version></properties>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>$web</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>$webTest</artifactId><scope>test</scope></dependency>
    $approvalDependency
    <dependency><groupId>com.google.code.gson</groupId><artifactId>gson</artifactId><scope>test</scope></dependency>
  </dependencies>
</project>
""".trimStart()
    val dir = project("endpoint-$line", mapOf(
        "pom.xml" to pomText,
        "src/main/java/com/acme/legacy/LegacyApplication.java" to application,
        "src/main/java/com/acme/legacy/OrderController.java" to code(md, "// golden: controller", "java"),
        "src/test/java/com/acme/legacy/OrderControllerApprovalTest.java" to testCode,
    ))
    exec(dir, mvn("test"))
    val json = trimmed(readOr(dir.resolve("src/test/java/com/acme/legacy/OrderControllerApprovalTest.order.received.json")))
    check(json == trimmed(block(md, "{\n  \"id\": 42", "json")), "Spring Boot $line: the endpoint should give the JSON of the page: $json")
    approve(dir)
    val again = exec(dir, mvn("test"))
    check(summary(again) == (1 to 0), "Spring Boot $line: the endpoint test should pass after approving: ${again.tail()}")
}

// ---------------------------------------------------------------- Gradle

fun gradleProbe() {
    val md = read(patternsFile)
    val gradleBlock = code(md, "// approval: gradle", "kotlin")
    val build = "plugins {\n    java\n}\n\nrepositories {\n    mavenCentral()\n}\n\njava.toolchain.languageVersion = JavaLanguageVersion.of(25)\n\n$gradleBlock"
    val dir = project("gradle", mapOf(
        "settings.gradle.kts" to "rootProject.name = \"shop\"\n",
        "build.gradle.kts" to build,
        javaTests + "LocaleTest.java" to format,
    ))
    val first = exec(dir, gradle("test"))
    check(first.exit != 0 && readOr(dir.resolve(javaTests + "LocaleTest.price.received.txt")).trim() == "7.00", "Gradle: the first run should write the received file: ${first.tail()}")
    approve(dir)
    val fixed = exec(dir, gradle("cleanTest", "test"), mapOf("JAVA_TOOL_OPTIONS" to german))
    check(fixed.exit == 0, "Gradle: with the systemProperty lines of the page, a German machine should print 7.00: ${fixed.tail()}")
    dir.resolve("build.gradle.kts").writeText(build.replace(Regex("    systemProperty\\(.*\\n"), ""))
    val broken = exec(dir, gradle("cleanTest", "test"), mapOf("JAVA_TOOL_OPTIONS" to german))
    check(broken.exit != 0 && "7,00" in readOr(dir.resolve(javaTests + "LocaleTest.price.received.txt")), "Gradle: without them, a German machine should print 7,00")
    testedOn("| Numbers or dates formatted with the default locale |", "Maven", "Gradle")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/approval-testing")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

fun testedOn(text: String, vararg tools: String) {
    tested.getOrPut(text) { mutableSetOf() } += tools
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

/** Runs [command] with the quiet reporter and no CI, agent or Selfie variables; [environment] adds or, with null, removes variables. */
fun exec(dir: Path, command: List<String>, environment: Map<String, String?> = emptyMap()): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    val env = builder.environment()
    env["JAVA_HOME"] = System.getProperty("java.home")
    env["GRADLE_USER_HOME"] = gradleHome.toString()
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS", "CI", "SELFIE", "selfie") + agentVariables) env.remove(name)
    env["APPROVAL_TESTS_USE_REPORTER"] = quiet
    for ((name, value) in environment) if (value == null) env.remove(name) else env[name] = value
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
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

fun readOr(file: Path): String = if (file.exists()) file.readText() else ""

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
                if (target.parent.fileName.toString() == "bin") target.toFile().setExecutable(true)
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
work = Files.createTempDirectory("verify-approval-testing")
versions()
sources()
patterns()
pitfalls()
golden()
for (line in boots.keys) endpoint(line)
gradleProbe()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
