#!/usr/bin/env kotlin
/*
 * Checks the maven plugin. Run from the repository root with JDK 21 or newer: kotlin tests/maven/VerifyMaven.main.kts
 *
 * It reads Maven and its plugins from Maven Central and compares them with the skills: the Java each Maven needs, the
 * plugin versions Maven uses when the POM names none, the Maven version each plugin needs. Then it runs real builds with
 * Maven 3.8, 3.9, 3.10 and 4.0, for the complete POM in pom.md, for each pitfall and for the wrapper. Everything is cached
 * in $TMPDIR/verify-maven, with its own local repository, so ~/.m2 stays as it is.
 */

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val build: Path = Path.of("plugins/maven/skills/maven-build")
val upgrade: Path = Path.of("plugins/maven/skills/maven-upgrade")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-maven")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

/** The Maven versions that the skills name. */
val m36 = "3.6.3"
val m38 = "3.8.9"
val m39 = "3.9.16"
val m310First = "3.10.0"
val m310 = "3.10.3"
val m4 = "4.0.0-rc-7"

// ---------------------------------------------------------------- versions

/** The table of Maven versions in maven-build, and the Java each one needs. */
fun versions() {
    val skill = read(build.resolve("SKILL.md"))
    val all = versionsOf("org/apache/maven/apache-maven")
    val stable = all.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    val newest39 = newest(stable, "3.9.")
    val newest310 = newest(stable, "3.10.")
    val newest38 = newest(stable, "3.8.")
    val newest4 = all.last { it.startsWith("4.") }
    check(newest38 == m38, "The newest 3.8 is $newest38, the test uses $m38")
    check("| 3.9.x | 8 | Supported, newest $m39 |" in skill, "maven-build should name 3.9 with Java 8 and $m39")
    check("| 3.10.x | 8 | Supported, newest $m310 |" in skill, "maven-build should name 3.10 with Java 8 and $m310")
    check("| 4.0.0 | 17 | Release candidate, newest $m4 |" in skill, "maven-build should name 4.0.0 with Java 17 and $m4")
    check("| 3.6.3, 3.8.x | 7 |" in skill, "maven-build should name 3.6.3 and 3.8 with Java 7")
    if (newest39 != m39) notes += "Maven $newest39 is out; update the skills and the test"
    if (newest310 != m310) notes += "Maven $newest310 is out; update the skills and the test"
    if (newest4 != m4) notes += "Maven $newest4 is out; update the skills and the test"
    if (stable.any { it.startsWith("4.") }) notes += "Maven 4 is released; the skills still call it a release candidate"

    val java = mapOf(m36 to 7, m38 to 7, m39 to 8, m310 to 8, m4 to 17)
    for ((maven, expected) in java) {
        val major = classMajor(mavenJar("maven-core", maven), "org/apache/maven/DefaultMaven.class")
        check(major - 44 == expected, "Maven $maven needs Java ${major - 44}, the skill says $expected")
    }
    val history = text(get("https://maven.apache.org/docs/history.html"))
    val supported = Regex("These are currently ([\\d.]+) and ([\\d.]+)").find(history)
    if (supported != null && !(supported.groupValues[1] == m310 && supported.groupValues[2] == m39)) {
        notes += "The Maven team now supports ${supported.groupValues[1]} and ${supported.groupValues[2]}"
    }
    check("4.0.0-rc-7 Java 17" in history, "The release history should list 4.0.0-rc-7 with Java 17")
    check("The newest is $m4, from 2026-09-24" in read(upgrade.resolve("references/to-4.md")), "to-4.md should name $m4 and its date")
}

// ---------------------------------------------------------------- default plugin versions

fun defaultPlugins(maven: String): Map<String, String> {
    val versions = TreeMap<String, String>()
    ZipFile(mavenJar("maven-core", maven).toFile()).use { zip ->
        val bindings = zip.getEntry("META-INF/plexus/default-bindings.xml")
        if (bindings != null) {
            Regex("org\\.apache\\.maven\\.plugins:(maven-[a-z-]+-plugin):([^:<\\s]+):")
                .findAll(String(zip.getInputStream(bindings).readAllBytes(), Charsets.UTF_8))
                .forEach { versions.putIfAbsent(it.groupValues[1], it.groupValues[2]) }
        } else {
            Regex("(?m)^lifecycle\\.(maven-[a-z-]+-plugin)=(\\S+)")
                .findAll(String(zip.getInputStream(zip.getEntry("org/apache/maven/lifecycle/plugin-versions.properties")).readAllBytes(), Charsets.UTF_8))
                .forEach { versions[it.groupValues[1]] = it.groupValues[2] }
        }
    }
    return versions
}

fun defaults() {
    val d38 = defaultPlugins(m38)
    val d39 = defaultPlugins(m39)
    val d36 = defaultPlugins(m36)
    check(d36["maven-surefire-plugin"] == "2.12.4" && d38["maven-surefire-plugin"] == "2.12.4", "3.6.3 and 3.8.8 should use surefire 2.12.4")
    check(d36["maven-compiler-plugin"] == "3.1" && d38["maven-compiler-plugin"] == "3.1", "3.6.3 and 3.8.8 should use compiler 3.1")
    val line = "compiler ${d38["maven-compiler-plugin"]} → ${d39["maven-compiler-plugin"]}, surefire " +
        "${d38["maven-surefire-plugin"]} → ${d39["maven-surefire-plugin"]}, jar ${d38["maven-jar-plugin"]}" +
        " → ${d39["maven-jar-plugin"]} ($m38 → $m39)"
    check(line in read(upgrade.resolve("references/to-3.9.md")), "to-3.9.md should say: $line")
    check("maven-surefire-plugin" in defaultPlugins(m4), "Maven 4 should define a default surefire version")

    // The super POM sets the timestamp from 3.10.0 on.
    check("outputTimestamp" !in superPom(m39), "The super POM of $m39 should not set project.build.outputTimestamp")
    check(
        "<project.build.outputTimestamp>1980-02-01T00:00:00Z</project.build.outputTimestamp>" in superPom(m310First),
        "The super POM of 3.10.0 should set project.build.outputTimestamp to 1980-02-01",
    )
}

fun superPom(maven: String): String = ZipFile(mavenJar("maven-model-builder", maven).toFile()).use { zip ->
    String(zip.getInputStream(zip.getEntry("org/apache/maven/model/pom-4.0.0.xml")).readAllBytes(), Charsets.UTF_8)
}

// ---------------------------------------------------------------- plugins

fun releases(artifact: String) = versionsOf(artifact).filter { it.matches(Regex("[\\d.]+")) }

fun plugins() {
    val pom = read(build.resolve("references/pom.md"))
    val pinned = Regex("<artifactId>(maven-[a-z-]+-plugin)</artifactId><version>([^<]+)</version>").findAll(pom)
        .associate { it.groupValues[1] to it.groupValues[2] }
    check(pinned.size == 10, "pom.md should pin 10 plugins, it pins ${pinned.keys}")
    for ((plugin, version) in pinned) {
        val path = "org/apache/maven/plugins/$plugin"
        if (version !in versionsOf(path)) {
            check(false, "$plugin $version does not exist")
            continue
        }
        val newest = newest(releases(path), "")
        if (newest != version) notes += "$plugin $newest is out, pom.md pins $version"
        val required = requiredMaven(path, version)
        check(compare(required, "3.9.0") <= 0, "$plugin $version needs Maven $required, the POM allows 3.9.0")
    }
    // Surefire and failsafe: 3.7.0 needs 3.9.0, 3.6.1 is the last for 3.6.3.
    for (plugin in listOf("maven-surefire-plugin", "maven-failsafe-plugin")) {
        val path = "org/apache/maven/plugins/$plugin"
        check(requiredMaven(path, "3.7.0") == "3.9.0", "$plugin 3.7.0 should need Maven 3.9.0")
        var last: String? = null
        for (v in versionsOf(path).filter { it.matches(Regex("3\\.[\\d.]+")) }) {
            if (compare(requiredMaven(path, v), "3.6.3") <= 0 && (last == null || compare(v, last) > 0)) last = v
        }
        check(last == "3.6.1", "The last $plugin for Maven 3.6.3 is $last, pom.md says 3.6.1")
    }
    check("The last versions for Maven 3.6.3\n  are surefire and failsafe 3.6.1" in pom, "pom.md should name surefire 3.6.1 for Maven 3.6.3")

    // Enforcer rules.
    val enforcer = pinned.getValue("maven-enforcer-plugin")
    val rules = entries(jar("org/apache/maven/enforcer/enforcer-rules", enforcer))
    for (rule in Regex("`((?:require|ban)[A-Za-z]+)`").findAll(pom + read(build.resolve("references/pitfalls.md"))).map { it.groupValues[1] }.distinct()) {
        val name = rule.replaceFirstChar { it.uppercaseChar() }
        check(rules.any { it.endsWith("/$name.class") }, "enforcer-rules $enforcer has no rule $rule")
    }
    // check-buildplan, the wrapper plugin, the flatten plugin.
    val artifact = "org/apache/maven/plugins/maven-artifact-plugin"
    check("<goal>check-buildplan</goal>" in pluginXml(artifact, newest(releases(artifact), "")), "maven-artifact-plugin has no goal check-buildplan")
    val wrapper = "org/apache/maven/plugins/maven-wrapper-plugin"
    val wrapperNewest = newest(releases(wrapper), "")
    if (wrapperNewest != "3.3.4") notes += "maven-wrapper-plugin $wrapperNewest is out; wrapper.md uses 3.3.4"
    val wrapperXml = pluginXml(wrapper, "3.3.4")
    for (property in listOf("\${maven}", "\${type}", "\${distributionSha256Sum}")) {
        check(">$property<" in wrapperXml, "maven-wrapper-plugin 3.3.4 has no user property $property")
    }
    val flatten = "org/codehaus/mojo/flatten-maven-plugin"
    val flattenNewest = newest(releases(flatten), "")
    if (flattenNewest != "1.10.1") notes += "flatten-maven-plugin $flattenNewest is out; pitfalls.md uses 1.10.1"
    check(requiredMaven(flatten, "1.10.1") == "3.9.0", "flatten-maven-plugin 1.10.1 should need Maven 3.9.0")
    check(
        Regex("<outputDirectory [^>]*default-value=\"\\\$\\{project.build.directory}\"").containsMatchIn(pluginXml(flatten, "1.10.1")),
        "flatten-maven-plugin 1.10.1 should write to the build directory",
    )
}

// ---------------------------------------------------------------- the complete POM

fun completePom() {
    val pom = block(read(build.resolve("references/pom.md")), "<!-- maven: 3.9.0 -->")
    for (maven in listOf(m39, m310, m4)) {
        val dir = project(
            "complete-$maven",
            mapOf(
                "pom.xml" to pom,
                ".mvn/.keep" to "",
                "src/main/java/com/example/Orders.java" to "package com.example; public class Orders { public int count() { return 1; } }",
                "src/test/java/com/example/OrdersTest.java" to test("OrdersTest", "new Orders().count() == 1"),
                "src/test/java/com/example/OrdersIT.java" to test("OrdersIT", "new Orders().count() == 1"),
            ),
        )
        val result = mvn(maven, dir, "verify")
        check(result.ok, "The complete POM should build with Maven $maven:\n${result.tail()}")
        check(
            "Tests run: 1, Failures: 0" in result.output && count(result.output, "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0\n") >= 2,
            "The complete POM should run the unit test and the integration test with Maven $maven",
        )
    }
}

fun test(name: String, condition: String): String =
    "package com.example;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertTrue;\n" +
        "class $name { @Test void check() { assertTrue($condition); } }\n"

// ---------------------------------------------------------------- pitfalls

val junit = "<dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>" +
    "<version>5.13.4</version><scope>test</scope></dependency></dependencies>"
val failing = "package demo;\nimport org.junit.jupiter.api.Test;\nclass NAME { @Test void fails() { org.junit.jupiter.api.Assertions.fail(\"fails\"); } }\n"

fun pom(artifact: String, inner: String): String =
    "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n<modelVersion>4.0.0</modelVersion>\n<groupId>demo</groupId><artifactId>" +
        artifact + "</artifactId><version>1.0</version>\n" + inner + "\n</project>\n"

val encoding = "<project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>"

val dependencyTree = "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree"

fun pitfalls() {
    val pitfalls = build.resolve("references/pitfalls.md")

    // Surefire 2.12.4 does not run JUnit 5 tests.
    val noVersions = project(
        "no-versions",
        mapOf(
            "pom.xml" to pom("noversions", "<properties><maven.compiler.source>17</maven.compiler.source><maven.compiler.target>17</maven.compiler.target>$encoding</properties>$junit"),
            "src/test/java/demo/FailingTest.java" to failing.replace("NAME", "FailingTest"),
        ),
    )
    for (maven in listOf(m36, m38)) {
        val result = mvn(maven, noVersions, "clean", "test")
        check(result.ok && "Tests run: 0, Failures: 0" in result.output, "Maven $maven should run no JUnit 5 test and pass:\n${result.tail()}")
    }
    check(!mvn(m310, noVersions, "clean", "test").ok, "Maven $m310 should run the failing test and fail")
    testedOn(pitfalls, "No plugin versions, on Maven 3.8 or older", m36, m38)

    // Failsafe without verify.
    val failsafe = "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-failsafe-plugin</artifactId><version>3.7.0</version>" +
        "<executions><execution><goals><goal>integration-test</goal>GOALS</goals></execution></executions></plugin></plugins></build>"
    val properties = "<properties><maven.compiler.release>17</maven.compiler.release>$encoding</properties>"
    for (goals in listOf("", "<goal>verify</goal>")) {
        val dir = project(
            "failsafe-${goals.length}",
            mapOf(
                "pom.xml" to pom("failsafe", properties + junit + failsafe.replace("GOALS", goals)),
                "src/test/java/demo/FailingIT.java" to failing.replace("NAME", "FailingIT"),
            ),
        )
        val result = mvn(m39, dir, "verify")
        check(
            result.ok == goals.isEmpty(),
            "Failsafe with goals integration-test" + (if (goals.isEmpty()) "" else " and verify") + " should " +
                (if (goals.isEmpty()) "pass" else "fail") + " with a failing IT:\n" + result.tail(),
        )
    }
    testedOn(pitfalls, "Failsafe with only the `integration-test` goal", m39)

    // A plugin only in pluginManagement.
    val enforcer = "<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-enforcer-plugin</artifactId><version>3.7.0</version>" +
        "<executions><execution><id>never</id><goals><goal>enforce</goal></goals><configuration><rules><requireMavenVersion><version>[99,)</version>" +
        "</requireMavenVersion></rules></configuration></execution></executions></plugin>"
    val managed = project("managed", mapOf("pom.xml" to pom("managed", "<packaging>pom</packaging><build><pluginManagement><plugins>$enforcer</plugins></pluginManagement></build>")))
    check(mvn(m39, managed, "validate").ok, "A plugin only in pluginManagement should not run")
    val used = project(
        "used",
        mapOf(
            "pom.xml" to pom(
                "used",
                "<packaging>pom</packaging><build><pluginManagement><plugins>$enforcer" +
                    "</plugins></pluginManagement><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-enforcer-plugin</artifactId></plugin></plugins></build>",
            ),
        ),
    )
    check(!mvn(m39, used, "validate").ok, "The plugin should run when it is also in <plugins>")
    testedOn(pitfalls, "A plugin only in `pluginManagement`", m39)

    // activeByDefault.
    val profiles = project(
        "profiles",
        mapOf(
            "pom.xml" to pom(
                "profiles",
                "<packaging>pom</packaging><profiles><profile><id>local</id><activation>" +
                    "<activeByDefault>true</activeByDefault></activation></profile><profile><id>ci</id></profile></profiles>",
            ),
        ),
    )
    val help = "org.apache.maven.plugins:maven-help-plugin:3.5.1:active-profiles"
    check(" - local (" in mvn(m39, profiles, help).output, "Without -P, the profile local should be active")
    val withCi = mvn(m39, profiles, help, "-Pci").output
    check(" - ci (" in withCi && " - local (" !in withCi, "-Pci should turn the profile local off")
    testedOn(pitfalls, "A profile with `activeByDefault`", m39)

    // maven.test.skip and a test JAR.
    val testJar = project(
        "test-jar",
        mapOf(
            "pom.xml" to pom("p", "<packaging>pom</packaging><modules><module>a</module><module>b</module></modules>$properties"),
            "a/pom.xml" to child(
                "a",
                "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-jar-plugin</artifactId>" +
                    "<version>3.5.1</version><executions><execution><goals><goal>test-jar</goal></goals></execution></executions></plugin></plugins></build>",
            ),
            "b/pom.xml" to child(
                "b",
                "<dependencies><dependency><groupId>demo</groupId><artifactId>a</artifactId><version>1.0</version><type>test-jar</type>" +
                    "<scope>test</scope></dependency></dependencies>",
            ),
            "a/src/test/java/demo/Fixtures.java" to "package demo; public class Fixtures { public static String name() { return \"x\"; } }",
            "b/src/test/java/demo/UsesFixtures.java" to "package demo; class UsesFixtures { String n = Fixtures.name(); }",
        ),
    )
    check(mvn(m39, testJar, "clean", "package", "-DskipTests").ok, "-DskipTests should build the test JAR")
    val skipped = mvn(m39, testJar, "clean", "package", "-Dmaven.test.skip=true")
    check(!skipped.ok && "Could not resolve dependencies" in skipped.output, "-Dmaven.test.skip=true should break the module that uses the test JAR")
    testedOn(pitfalls, "`-Dmaven.test.skip=true` with a test JAR", m39)

    // Nearest wins.
    val graph = Files.createDirectories(work.resolve("graph-repo"))
    val repo = listOf("-Dmaven.repo.local=$graph", "-Dmaven.repo.local.tail=$repository")
    installPom(graph, "x", "1.0", "")
    installPom(graph, "x", "2.0", "")
    installPom(graph, "a", "1.0", dep("x", "1.0"))
    installPom(graph, "c", "1.0", dep("x", "2.0"))
    installPom(graph, "b", "1.0", dep("c", "1.0"))
    val app = project("app", mapOf("pom.xml" to graphPom("app", dep("b", "1.0") + dep("a", "1.0"), "")))
    val tree = mvn(m39, app, *(repo + dependencyTree).toTypedArray())
    check("demo.graph:x:pom:1.0:compile" in tree.output && "demo.graph:x:pom:2.0" !in tree.output, "Maven should pick x 1.0, the nearest:\n${tree.tail()}")
    val upper = project(
        "app-upper",
        mapOf(
            "pom.xml" to graphPom(
                "app", dep("b", "1.0") + dep("a", "1.0"),
                "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>" +
                    "<artifactId>maven-enforcer-plugin</artifactId><version>3.7.0</version><executions><execution><goals><goal>enforce</goal></goals><configuration><rules>" +
                    "<requireUpperBoundDeps/></rules></configuration></execution></executions></plugin></plugins></build>",
            ),
        ),
    )
    check(!mvn(m39, upper, *(repo + "validate").toTypedArray()).ok, "requireUpperBoundDeps should fail for x 1.0 and 2.0")
    testedOn(pitfalls, "Two paths to the same dependency", m39)

    // BOMs.
    val databind = "<dependencies><dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId></dependency></dependencies>"
    val parentDir = project(
        "bom-parent",
        mapOf(
            "pom.xml" to pom(
                "bomparent",
                "<packaging>pom</packaging><modules><module>child</module></modules><dependencyManagement><dependencies>" +
                    "<dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId><version>2.19.0</version></dependency>" +
                    "</dependencies></dependencyManagement>",
            ),
            "child/pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo</groupId>" +
                "<artifactId>bomparent</artifactId><version>1.0</version></parent><artifactId>child</artifactId><dependencyManagement><dependencies>" +
                bom("2.17.0") + "</dependencies></dependencyManagement>" + databind + "</project>",
            ".mvn/.keep" to "",
        ),
    )
    for (maven in listOf(m39, m4)) {
        check(resolved(mvn(maven, parentDir.resolve("child"), dependencyTree)) == "2.19.0", "With Maven $maven, the parent's direct entry should win over the child's BOM")
    }
    val twoBoms = project("two-boms", mapOf("pom.xml" to pom("twoboms", "<dependencyManagement><dependencies>" + bom("2.17.0") + bom("2.18.0") + "</dependencies></dependencyManagement>" + databind)))
    check(resolved(mvn(m39, twoBoms, dependencyTree)) == "2.17.0", "The first imported BOM should win")
    testedOn(pitfalls, "A BOM imported after another BOM", m39, m4)
    val boot = "<parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>3.5.16</version><relativePath/></parent>"
    val bootImport = project(
        "boot-import",
        mapOf(
            "pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot +
                "<groupId>demo</groupId><artifactId>bootimport</artifactId><version>1.0</version><dependencyManagement><dependencies>" + bom("2.17.0") +
                "</dependencies></dependencyManagement>" + databind + "</project>",
        ),
    )
    check(resolved(mvn(m39, bootImport, dependencyTree)) == "2.17.0", "A BOM imported under the Spring Boot parent should win over the parent's BOM")
    val bootProperty = project(
        "boot-property",
        mapOf(
            "pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot +
                "<groupId>demo</groupId><artifactId>bootproperty</artifactId><version>1.0</version><properties><jackson-bom.version>2.17.0</jackson-bom.version></properties>" +
                databind + "</project>",
        ),
    )
    check(resolved(mvn(m39, bootProperty, dependencyTree)) == "2.17.0", "The property jackson-bom.version should change the version")
    check("Tested on Maven 3.9.16 and 4.0.0-rc-7:" in read(build.resolve("references/pom.md")), "pom.md should name the versions the BOM rules were tested on")

    // Duplicates.
    val dup = project("duplicate", mapOf("pom.xml" to pom("duplicate", "<dependencies>" + lang3("3.17.0") + lang3("3.18.0") + "</dependencies>"), ".mvn/.keep" to ""))
    val dup39 = mvn(m39, dup, dependencyTree)
    check(dup39.ok && "must be unique" in dup39.output && "commons-lang3:jar:3.18.0" in dup39.output, "Maven 3.9 should warn and use the last declaration")
    for (maven in listOf(m310First, m310, m4)) check(!mvn(maven, dup, "validate").ok, "Maven $maven should fail for a duplicate dependency")
    testedOn(pitfalls, "The same dependency declared twice", m39, m310First, m310, m4)

    // No Java version.
    val noJava = project("no-java", mapOf("pom.xml" to pom("nojava", "<properties>$encoding</properties>"), "src/main/java/demo/App.java" to "package demo; public class App {}"))
    check("Source option 5 is no longer supported" in mvn(m38, noJava, "clean", "compile").output, "Maven $m38 should compile for Java 5 and fail")
    val compiled = mvn(m39, noJava, "clean", "compile")
    check(compiled.ok && classMajor(noJava.resolve("target/classes/demo/App.class")) == 52, "Maven 3.9.16 should compile for Java 8")
    testedOn(pitfalls, "No Java version set", m38, m39)

    // source and target compared with release: the method descriptor that Java 8 does not have.
    val flip = "package demo; public class App { public static void main(String[] a) { java.nio.ByteBuffer.allocate(4).flip(); } }"
    for (setting in listOf("<maven.compiler.source>8</maven.compiler.source><maven.compiler.target>8</maven.compiler.target>", "<maven.compiler.release>8</maven.compiler.release>")) {
        val dir = project("flip-${setting.length}", mapOf("pom.xml" to pom("flip", "<properties>$setting$encoding</properties>"), "src/main/java/demo/App.java" to flip))
        check(mvn(m39, dir, "clean", "compile").ok, "The flip example should compile with $setting")
        val bytes = String(Files.readAllBytes(dir.resolve("target/classes/demo/App.class")), Charsets.ISO_8859_1)
        val release = "release" in setting
        check(
            ("()Ljava/nio/Buffer;" in bytes) == release,
            (if (release) "release 8" else "source and target 8") + " should " + (if (release) "" else "not ") + "call Buffer.flip(), the method that Java 8 has",
        )
    }

    // ${revision} without flatten, and with the snippet from pitfalls.md.
    for (maven in listOf(m39, m310, m4)) {
        val installed = revision(maven, "")
        check(("\${revision}" in installed) == (maven != m4), "Maven $maven should " + (if (maven == m4) "not " else "") + "install \${revision}")
    }
    val snippet = block(read(pitfalls), "<artifactId>flatten-maven-plugin</artifactId>")
    check("\${revision}" !in revision(m310, snippet), "The flatten snippet should install the real version")
    testedOn(pitfalls, "`\${revision}` in the version, without the flatten plugin", m39, m310, m4)

    // HTTP repositories.
    val httpRepo = project(
        "http",
        mapOf(
            "pom.xml" to pom(
                "http",
                "<repositories><repository><id>old</id><url>http://repo.example.com/maven2</url></repository></repositories>" +
                    "<dependencies><dependency><groupId>demo.missing</groupId><artifactId>nothing</artifactId><version>1.0</version></dependency></dependencies>",
            ),
            ".mvn/.keep" to "",
        ),
    )
    for (maven in listOf(m38, m39, m310, m4)) {
        check("Blocked mirror for repositories" in mvn(maven, httpRepo, "-U", "dependency:resolve").output, "Maven $maven should block HTTP repositories")
    }
    check("maven-default-http-blocker" !in settings("3.6.3") && "maven-default-http-blocker" in settings("3.8.1"), "The HTTP blocker should come with 3.8.1")
    testedOn(pitfalls, "A repository with an `http://` URL", m38, m39, m310, m4)

    // Reproducible JARs.
    val jar = project(
        "jar",
        mapOf(
            "pom.xml" to pom("jar", "<properties><maven.compiler.release>17</maven.compiler.release>$encoding</properties>"),
            "src/main/java/demo/App.java" to "package demo; public class App {}",
        ),
    )
    check(!jarTwice(m39, jar), "Maven 3.9 should build different JARs without project.build.outputTimestamp")
    check(jarTwice(m310, jar), "Maven 3.10 should build identical JARs")
    testedOn(pitfalls, "No `project.build.outputTimestamp` on Maven 3.9", m39, m310)

    // Spring Boot build-info.
    val buildInfo = "<build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId><executions><execution>" +
        "<goals><goal>build-info</goal></goals>CONFIG</execution></executions></plugin></plugins></build>"
    for (config in listOf("", "<configuration><time>\${maven.build.timestamp}</time></configuration>")) {
        val dir = project(
            "build-info-${config.length}",
            mapOf(
                "pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot +
                    "<groupId>demo</groupId><artifactId>buildinfo</artifactId><version>1.0</version>" + buildInfo.replace("CONFIG", config) + "</project>",
            ),
        )
        check(mvn(m310, dir, "generate-resources").ok, "build-info should run")
        val time = read(dir.resolve("target/classes/META-INF/build-info.properties"))
        check(("build.time=1980-02-01T00\\:00\\:00Z" in time) == config.isEmpty(), "build-info " + (if (config.isEmpty()) "should" else "should not") + " write 1980 with Maven 3.10")
    }
    testedOn(pitfalls, "Maven 3.10 and Spring Boot `build-info`", m310)

    // relativePath.
    val outer = project(
        "relative",
        mapOf(
            "pom.xml" to pom("outer", "<packaging>pom</packaging>"),
            "child/pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot.replace("<relativePath/>", "") +
                "<groupId>demo</groupId><artifactId>child</artifactId><version>1.0</version></project>",
        ),
    )
    check("'parent.relativePath' of POM demo:child:1.0" in mvn(m310, outer.resolve("child"), "validate").output, "Without relativePath, Maven should warn")

    // A version range resolves to the newest version.
    val range = project("range", mapOf("pom.xml" to pom("range", "<dependencies>" + lang3("[3.0,)") + "</dependencies>")))
    val newestLang = newest(releases("org/apache/commons/commons-lang3"), "")
    check("commons-lang3:jar:$newestLang" in mvn(m310, range, dependencyTree).output, "The range [3.0,) should resolve to commons-lang3 $newestLang")
}

fun revision(maven: String, plugins: String): String {
    val repo = Files.createTempDirectory(work, "revision-repo")
    val dir = project(
        "revision-$maven${plugins.length}",
        mapOf(
            "pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><groupId>demo.rev</groupId><artifactId>root</artifactId>" +
                "<version>\${revision}</version><packaging>pom</packaging><properties><revision>1.2.3</revision></properties><modules><module>lib</module></modules>" +
                (if (plugins.isEmpty()) "" else "<build><plugins>$plugins</plugins></build>") + "</project>",
            "lib/pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo.rev</groupId>" +
                "<artifactId>root</artifactId><version>\${revision}</version></parent><artifactId>lib</artifactId><packaging>pom</packaging></project>",
            ".mvn/.keep" to "",
        ),
    )
    val result = mvn(maven, dir, "install", "-Dmaven.repo.local=$repo", "-Dmaven.repo.local.tail=$repository")
    check(result.ok, "install with \${revision} should work on Maven $maven:\n${result.tail()}")
    val consumer = project(
        "revision-user-$maven${plugins.length}",
        mapOf(
            "pom.xml" to pom(
                "user",
                "<packaging>pom</packaging><dependencies><dependency><groupId>demo.rev</groupId>" +
                    "<artifactId>lib</artifactId><version>1.2.3</version><type>pom</type></dependency></dependencies>",
            ),
        ),
    )
    val installed = read(repo.resolve("demo/rev/lib/1.2.3/lib-1.2.3.pom"))
    val usedBy = mvn(m39, consumer, "dependency:resolve", "-Dmaven.repo.local=$repo", "-Dmaven.repo.local.tail=$repository")
    check(usedBy.ok == ("\${revision}" !in installed), "A consumer should resolve the installed POM exactly when it has the real version")
    if (maven == m4) check(Files.exists(repo.resolve("demo/rev/lib/1.2.3/lib-1.2.3-build.pom")), "Maven 4 should also install the -build.pom")
    return installed
}

fun jarTwice(maven: String, dir: Path): Boolean {
    check(mvn(maven, dir, "clean", "package").ok, "The JAR should build with $maven")
    val first = sha256(dir.resolve("target/jar-1.0.jar"))
    Thread.sleep(2100)
    check(mvn(maven, dir, "clean", "package").ok, "The JAR should build again with $maven")
    return first == sha256(dir.resolve("target/jar-1.0.jar"))
}

fun bom(version: String) =
    "<dependency><groupId>com.fasterxml.jackson</groupId><artifactId>jackson-bom</artifactId><version>$version</version><type>pom</type><scope>import</scope></dependency>"

fun lang3(version: String) = "<dependency><groupId>org.apache.commons</groupId><artifactId>commons-lang3</artifactId><version>$version</version></dependency>"

fun resolved(result: Result): String = Regex("jackson-databind:jar:([\\d.]+)").find(result.output)?.groupValues?.get(1) ?: "nothing: ${result.tail()}"

fun child(artifact: String, inner: String) =
    "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo</groupId><artifactId>p</artifactId>" +
        "<version>1.0</version></parent><artifactId>$artifact</artifactId>$inner</project>"

fun dep(artifact: String, version: String) =
    "<dependency><groupId>demo.graph</groupId><artifactId>$artifact</artifactId><version>$version</version><type>pom</type></dependency>"

fun graphPom(artifact: String, dependencies: String, build: String) =
    "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><groupId>demo.graph</groupId><artifactId>$artifact" +
        "</artifactId><version>1.0</version><packaging>pom</packaging><dependencies>$dependencies</dependencies>$build</project>"

/** Writes a POM-only artifact straight into a local repository. */
fun installPom(repo: Path, artifact: String, version: String, dependencies: String) {
    val dir = Files.createDirectories(repo.resolve("demo/graph/$artifact/$version"))
    dir.resolve("$artifact-$version.pom").writeText(
        "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" +
            "<groupId>demo.graph</groupId><artifactId>$artifact</artifactId><version>$version</version><packaging>pom</packaging><dependencies>" +
            dependencies + "</dependencies></project>",
    )
}

// ---------------------------------------------------------------- upgrade guides

fun upgrades() {
    val to4 = read(upgrade.resolve("references/to-4.md"))
    // Maven 4 warns about plugins without versions and about a missing .mvn directory.
    val plain = project(
        "maven4-plain",
        mapOf(
            "pom.xml" to pom("plain", "<properties><maven.compiler.release>17</maven.compiler.release>$encoding</properties>"),
            "src/main/java/demo/App.java" to "package demo; public class App {}",
        ),
    )
    val output = mvn(m4, plain, "compile").output
    check("Version not locked for default bindings plugins" in output, "Maven 4 should warn about plugins without versions")
    check("Unable to find the root directory" in output, "Maven 4 should warn without a .mvn directory")
    check("`Version not locked for default bindings plugins`" in to4 && "`Unable to find the\n  root directory`" in to4, "to-4.md should quote both warnings")

    // Model 4.1.0.
    val model = project(
        "model-410",
        mapOf(
            "pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.1.0\" root=\"true\"><modelVersion>4.1.0</modelVersion><groupId>demo</groupId>" +
                "<artifactId>model</artifactId><version>1.0</version><packaging>pom</packaging><subprojects><subproject>core</subproject></subprojects></project>",
            "core/pom.xml" to "<project xmlns=\"http://maven.apache.org/POM/4.1.0\"><modelVersion>4.1.0</modelVersion><parent/><artifactId>core</artifactId><packaging>pom</packaging></project>",
        ),
    )
    val repo = Files.createTempDirectory(work, "model-repo")
    check(mvn(m4, model, "install", "-Dmaven.repo.local=$repo", "-Dmaven.repo.local.tail=$repository").ok, "Maven 4 should build a 4.1.0 POM with subprojects")
    check("<modelVersion>4.0.0</modelVersion>" in read(repo.resolve("demo/core/1.0/core-1.0.pom")), "Maven 4 should install a consumer POM in model 4.0.0")
    check("Unknown attribute 'root'" in mvn(m39, model, "validate").output, "Maven 3.9 should not read a 4.1.0 POM")

    // mvnup exists.
    check(Files.exists(dist(m4).resolve("bin/mvnup")), "Maven 4 should bring mvnup")
    // Plugin validation values.
    ZipFile(dist(m39).resolve("lib/maven-core-$m39.jar").toFile()).use { zip ->
        val bytes = String(zip.getInputStream(zip.getEntry("org/apache/maven/plugin/internal/DefaultPluginValidationManager.class")).readAllBytes(), Charsets.ISO_8859_1)
        check("VERBOSE" in bytes, "maven.plugin.validation should accept VERBOSE")
    }
}

// ---------------------------------------------------------------- wrapper

fun wrapper() {
    val doc = read(build.resolve("references/wrapper.md"))
    val zip = "org/apache/maven/apache-maven/$m39/apache-maven-$m39-bin.zip"
    val sha = sha256(download(zip))
    check("distributionSha256Sum=$sha" in doc, "wrapper.md should show the SHA-256 of Maven $m39: $sha")
    check(
        status("$central$zip.sha512") == 200 && status("$central$zip.sha1") == 200 && status("$central$zip.sha256") == 404,
        "Maven Central should publish SHA-512 and SHA-1 files for the ZIP, but no SHA-256 file",
    )

    val home = Files.createDirectories(work.resolve("wrapper-home"))
    val env = mapOf("MAVEN_USER_HOME" to home.toString())
    val dir = project("wrapper", mapOf("pom.xml" to pom("wrapper", "<packaging>pom</packaging>")))
    val goal = "org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper"
    check(mvn(m39, dir, goal, "-Dmaven=$m39", "-DdistributionSha256Sum=$sha").ok, "The wrapper goal should run")
    val properties = read(dir.resolve(".mvn/wrapper/maven-wrapper.properties"))
    val expected = block(doc, "wrapperVersion=3.3.4").trim()
    check(
        properties.trim().endsWith(expected.substring(expected.indexOf("wrapperVersion"))) || expected in properties,
        "The generated properties should match wrapper.md:\n$properties",
    )
    check(!Files.exists(dir.resolve(".mvn/wrapper/maven-wrapper.jar")), "Plugin 3.3.4 should not create a JAR")
    val version = exec(dir, env, "sh", "mvnw", "-v")
    check("Apache Maven $m39" in version.output, "mvnw should run Maven $m39:\n${version.tail()}")
    dir.resolve(".mvn/wrapper/maven-wrapper.properties").writeText(properties.replace(sha, "0".repeat(64)))
    deleteTree(home)
    check("Failed to validate Maven distribution SHA-256" in exec(dir, env, "sh", "mvnw", "-v").output, "mvnw should refuse a wrong checksum")
    val mvnw = read(dir.resolve("mvnw"))
    for (variable in listOf("MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD")) check(variable in mvnw, "mvnw should read $variable")

    // Old wrappers have a JAR; 3.3.0 no longer creates one; 3.3.4 removes it.
    val old = project("wrapper-old", mapOf("pom.xml" to pom("old", "<packaging>pom</packaging>")))
    check(mvn(m39, old, "org.apache.maven.plugins:maven-wrapper-plugin:3.2.0:wrapper", "-Dmaven=$m38").ok, "Plugin 3.2.0 should run")
    check(Files.exists(old.resolve(".mvn/wrapper/maven-wrapper.jar")), "Plugin 3.2.0 should create a JAR")
    check(mvn(m39, old, goal, "-Dmaven=$m39").ok, "Plugin 3.3.4 should replace the old wrapper")
    check(
        !Files.exists(old.resolve(".mvn/wrapper/maven-wrapper.jar")) && "distributionType=only-script" in read(old.resolve(".mvn/wrapper/maven-wrapper.properties")),
        "Plugin 3.3.4 should remove the JAR and write only-script",
    )
    val fresh = project("wrapper-330", mapOf("pom.xml" to pom("fresh", "<packaging>pom</packaging>")))
    check(
        mvn(m39, fresh, "org.apache.maven.plugins:maven-wrapper-plugin:3.3.0:wrapper", "-Dmaven=$m39").ok && !Files.exists(fresh.resolve(".mvn/wrapper/maven-wrapper.jar")),
        "Plugin 3.3.0 should already create only-script",
    )
    check("Plugin 3.3.0 and newer create the type `only-script`" in doc, "wrapper.md should say that 3.3.0 creates only-script")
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
    val ok: Boolean get() = exit == 0

    fun tail(): String = output.lines().filter { "ERROR" in it || "BUILD" in it || "WARN" in it }.takeLast(12).joinToString("\n")
}

/** Every link in the plugin answers. */
fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/maven")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val code = send(url).statusCode()
        check(code == 200, "The link does not answer ($code): $url")
    }
}

fun mvn(maven: String, dir: Path, vararg args: String): Result {
    val command = mutableListOf("sh", dist(maven).resolve("bin/mvn").toString(), "-B", "-ntp")
    if (args.none { it.startsWith("-Dmaven.repo.local=") }) command += "-Dmaven.repo.local=$repository"
    command += args
    return exec(dir, mapOf(), *command.toTypedArray())
}

fun exec(dir: Path, env: Map<String, String>, vararg command: String): Result {
    val builder = ProcessBuilder(*command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().putAll(env)
    val process = builder.start()
    val output = String(process.inputStream.readAllBytes(), Charsets.UTF_8)
    return Result(process.waitFor(), output)
}

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((file, content) in files) {
        val path = dir.resolve(file)
        Files.createDirectories(path.parent)
        path.writeText(content)
    }
    return dir
}

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last, "${file.fileName}, $text: the last cell should name $version")
}

fun block(markdown: String, marker: String): String =
    Regex("```\\w*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { marker in it }
        ?: throw IllegalStateException("No block with $marker")

fun count(text: String, part: String): Int = text.split(part).size - 1

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun text(html: String): String = html.replace(Regex("(?s)<script.*?</script>|<style.*?</style>"), "").replace(Regex("<[^>]+>"), " ")
    .replace("&nbsp;", " ").replace("&#8217;", "'").replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.toList()

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun jar(artifact: String, version: String): Path {
    val name = artifact.substringAfterLast('/')
    return download("$artifact/$version/$name-$version.jar")
}

fun mavenJar(module: String, maven: String): Path = jar("org/apache/maven/$module", maven)

fun pluginXml(artifact: String, version: String): String = ZipFile(jar(artifact, version).toFile()).use { zip ->
    String(zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes(), Charsets.UTF_8)
}

fun requiredMaven(artifact: String, version: String): String =
    Regex("<requiredMavenVersion>([^<]+)</requiredMavenVersion>").find(pluginXml(artifact, version))?.groupValues?.get(1)?.replace(Regex("[\\[(,)\\]]"), "") ?: "0"

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

fun classMajor(jar: Path, entry: String): Int = ZipFile(jar.toFile()).use { zip -> major(zip.getInputStream(zip.getEntry(entry))) }

fun classMajor(file: Path): Int = Files.newInputStream(file).use { major(it) }

fun major(input: InputStream): Int {
    val bytes = input.readNBytes(8)
    return ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
}

fun settings(maven: String): String {
    val file = download("org/apache/maven/apache-maven/$maven/apache-maven-$maven-bin.zip")
    return ZipFile(file.toFile()).use { zip -> String(zip.getInputStream(zip.getEntry("apache-maven-$maven/conf/settings.xml")).readAllBytes(), Charsets.UTF_8) }
}

/** Downloads and unpacks a Maven distribution, after checking its checksum. */
fun dist(maven: String): Path {
    val home = cache.resolve("apache-maven-$maven")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$maven/apache-maven-$maven-bin.zip"
    val file = download(path)
    // Old releases only have a SHA-1 file.
    val algorithm = if (status("$central$path.sha512") == 200) "SHA-512" else "SHA-1"
    val expected = read(download(path + if (algorithm == "SHA-512") ".sha512" else ".sha1")).trim().split(Regex("\\s+"))[0]
    val actual = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))
    if (!actual.equals(expected, ignoreCase = true)) throw IOException("Wrong $algorithm for $file")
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
    Files.move(part.resolve("apache-maven-$maven"), home, StandardCopyOption.ATOMIC_MOVE)
    deleteTree(part)
    return home
}

fun deleteTree(dir: Path) {
    if (!Files.exists(dir)) return
    Files.walk(dir).use { paths -> paths.toList().sortedByDescending { it.nameCount }.forEach { Files.delete(it) } }
}

fun sha256(file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

fun status(url: String): Int =
    http.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

/** Metadata is loaded again once a day; everything else is kept. */
fun download(path: String): Path {
    val target = cache.resolve("files").resolve(path.replace('/', '_'))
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
work = Files.createTempDirectory("verify-maven")
versions()
defaults()
plugins()
completePom()
pitfalls()
upgrades()
wrapper()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
