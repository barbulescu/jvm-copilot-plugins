#!/usr/bin/env kotlin
/*
 * Checks the gradle plugin. Run from the repository root with JDK 21 to 24, which runs both Gradle 8.14 and 9:
 * JAVA_HOME=<JDK 21 to 24> kotlin tests/gradle/VerifyGradle.main.kts
 *
 * It compares the skills with the Gradle versions, the compatibility matrix, the upgrade guides and the release notes.
 * Then it runs real builds with Gradle 8.14 and 9.9: the complete build in practices.md, each pitfall, the changes of the
 * step to Gradle 9 and the wrapper. Everything is cached in $TMPDIR/verify-gradle, with its own Gradle user home, so
 * ~/.gradle stays as it is. The daemons it starts are stopped at the end.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val build: Path = Path.of("plugins/gradle/skills/gradle-build")
val upgrade: Path = Path.of("plugins/gradle/skills/gradle-upgrade")
val practicesFile: Path = build.resolve("references/practices.md")
val pitfallsFile: Path = build.resolve("references/pitfalls.md")
val wrapperFile: Path = build.resolve("references/wrapper.md")
val docs = "https://docs.gradle.org/current/userguide/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-gradle")
val home: Path = cache.resolve("home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
val pages = LinkedHashMap<String, String>()
var checks = 0
lateinit var work: Path

/** The Gradle versions that the skills name. */
val g6 = "6.9.4"
val g7 = "7.6.6"
val g8 = "8.14.9"
val g9 = "9.9.4"
val springPlugin = "1.1.7"

/** Unix permissions; Kotlin has no octal literals. */
val mode755 = "755".toInt(8)
val mode644 = "644".toInt(8)
val mode777 = "777".toInt(8)

// ---------------------------------------------------------------- versions

/** The table of Gradle versions in gradle-build, the Java each one runs on, and the Kotlin that compiles build scripts. */
fun versions() {
    val stable = mutableListOf<String>()
    for (match in Regex("\\{[^{}]*}").findAll(get("https://services.gradle.org/versions/all"))) {
        val obj = match.value
        val version = field(obj, "version")
        if (version.matches(Regex("\\d+\\.\\d+(\\.\\d+)?")) && !obj.matches(Regex("(?s).*\"(snapshot|nightly|releaseNightly|broken)\"\\s*:\\s*true.*"))) {
            stable += version
        }
    }
    val skill = flat(read(build.resolve("SKILL.md")))
    for (gradle in listOf(g6, g7, g8, g9)) {
        check(gradle in stable, "Gradle $gradle is not a release")
        val line = gradle.substring(0, gradle.indexOf('.') + 1)
        val newest = stable.filter { it.startsWith(line) }.maxWithOrNull { a, b -> compare(a, b) }!!
        if (newest != gradle) notes += "Gradle $newest is out, the skills name $gradle"
        val java = "| $gradle | ${minJava(gradle)} to ${maxJava(gradle)} |"
        check(java in skill, "gradle-build should have the row $java")
    }
    val current = field(get("https://services.gradle.org/versions/current"), "version")
    if (current != g9) notes += "The current Gradle is $current, the skills name $g9"

    check("Gradle 9 needs Java ${minJava("9.0.0")} to run" in skill, "gradle-build should say that Gradle 9 needs Java ${minJava("9.0.0")}")
    val upgradeSkill = flat(read(upgrade.resolve("SKILL.md")))
    check("Gradle 9 needs **Java ${minJava("9.0.0")} to run**" in upgradeSkill, "gradle-upgrade should say that Gradle 9 needs Java ${minJava("9.0.0")}")
    check(
        "Gradle 8.14 runs on Java ${minJava(g8)} to ${maxJava(g8)}" in upgradeSkill,
        "gradle-upgrade should say that Gradle 8.14 runs on Java ${minJava(g8)} to ${maxJava(g8)}",
    )
    check("6.9.4 → 7.6.6 → 8.14.9 → 9.9.4" in upgradeSkill, "gradle-upgrade should name the steps with the newest versions")

    check(
        "Build scripts are compiled with Kotlin ${kotlinLanguage("8.0")}" in flat(read(upgrade.resolve("references/to-8.md"))),
        "to-8.md should name Kotlin ${kotlinLanguage("8.0")} for build scripts",
    )
    check(
        "Kotlin DSL are compiled with Kotlin ${kotlinLanguage("9.0.0")}" in flat(read(upgrade.resolve("references/to-9.md"))),
        "to-9.md should name Kotlin ${kotlinLanguage("9.0.0")} for build scripts",
    )
}

/** The rows of the table "Java version, Support for toolchains, Support for running Gradle". */
fun table(header: String): List<List<String>> {
    val html = page(docs + "compatibility.html")
    for (table in Regex("(?s)<table.*?</table>").findAll(html)) {
        val rows = Regex("(?s)<tr>(.*?)</tr>").findAll(table.value)
            .map { row -> Regex("(?s)<t[dh][^>]*>(.*?)</t[dh]>").findAll(row.groupValues[1]).map { text(it.groupValues[1]).trim() }.toList() }
            .toList()
        if (rows.isNotEmpty() && rows[0].isNotEmpty() && rows[0][0] == header) return rows.subList(1, rows.size)
    }
    throw IllegalStateException("No table $header")
}

fun runs(row: List<String>, gradle: String): Boolean {
    val running = row[2]
    val from = running.split(" ")[0]
    if (compare(gradle, from) < 0) return false
    val to = Regex("to (\\d+\\.\\d+)").find(running)
    return to == null || compare(gradle, to.groupValues[1] + ".999") <= 0
}

fun minJava(gradle: String): Int = table("Java version").filter { runs(it, gradle) }.minOf { it[0].toInt() }

fun maxJava(gradle: String): Int = table("Java version").filter { runs(it, gradle) }.maxOf { it[0].toInt() }

/** The Kotlin language version of the build scripts of a Gradle version. */
fun kotlinLanguage(gradle: String): String =
    table("Embedded Kotlin version").filter { compare(it[1], gradle) <= 0 }.maxWithOrNull { a, b -> compare(a[1], b[1]) }!![2]

// ---------------------------------------------------------------- guides

/** The entries that the test does not build come from the upgrade guides and release notes. */
fun guides() {
    val entries = listOf(
        // file, text in the skill, page, text on the page
        listOf("to-7.md", "The configurations `compile`, `runtime`, `testCompile` and `testRuntime` are removed", "upgrading_version_6", "Removal of compile and runtime configurations"),
        listOf("to-7.md", "The `maven` plugin and the `uploadArchives` task are removed", "upgrading_version_6", "Removal of the legacy maven plugin"),
        listOf("to-7.md", "The `maven` plugin and the `uploadArchives` task are removed", "upgrading_version_6", "Removal of the uploadArchives task"),
        listOf("to-7.md", "A build without a settings file is an error", "upgrading_version_6", "Executing a Gradle build without a settings file is now an error"),
        listOf("to-7.md", "`afterEvaluate` after the project was evaluated is an error", "upgrading_version_6", "Calling Project.afterEvaluate() after project evaluation is now an error"),
        listOf("to-7.md", "meets the same file twice fails unless a duplicates strategy is set", "upgrading_version_6", "Gradle 7 now fails when a copy operation"),
        listOf("to-7.md", "Task validation problems are errors", "upgrading_version_6", "Task validation problems are now errors"),
        listOf("to-7.md", "`jcenter()` is deprecated", "upgrading_version_6", "The jcenter() convenience method is now deprecated"),
        listOf("to-7.md", "Dependency locking writes one file per project", "upgrading_version_6", "Dependency locking now defaults to a single file per project"),
        listOf("to-7.md", "Module path inference is on by default", "upgrading_version_6", "modularity.inferModulePath defaults to 'true'"),
        listOf("to-8.md", "Downloading a toolchain without a repository is an error", "upgrading_version_7", "Using automatic toolchain downloading without having a repository configured"),
        listOf("to-8.md", "Validation warnings of tasks and transforms from 7.x are errors", "upgrading_version_7", "Task and transform validation warnings introduced in Gradle 7.x are now errors"),
        listOf("to-8.md", "A configuration used directly as a dependency fails", "upgrading_version_7", "Configurations no longer allowed as Dependencies"),
        listOf("to-8.md", "Changing the test framework after setting its options fails", "upgrading_version_7", "Changing test framework after setting test framework options is now an error"),
        listOf("to-8.md", "`buildSrc` no longer runs its own `build` task", "upgrading_version_7", "Gradle no longer runs the build task for buildSrc builds"),
        listOf("to-8.md", "`./gradlew buildSrc:build`", "upgrading_version_7", "gradle buildSrc:build"),
        listOf("to-8.md", "Gradle uses another compression library", "upgrading_version_7", "Reproducible archives can change compared to past versions"),
        listOf("../SKILL.md", "1.6.10 for Gradle 8", "upgrading_version_7", "Gradle 8.x supports Kotlin Gradle Plugin 1.6.10 and above"),
        listOf("../SKILL.md", "The Kotlin plugin needs 2.0.0 for Gradle 9", "upgrading_major_version_9", "the minimum supported Kotlin Gradle Plugin version is 2.0.0"),
        listOf("to-9.md", "Groovy 4", "upgrading_major_version_9", "Upgrade to Groovy 4"),
        listOf(
            "to-9.md", "**permissions 0644 for files and 0755 for directories**", "upgrading_major_version_9",
            "All directories have fixed permissions set to 0755. All files have fixed permissions set to 0644",
        ),
        listOf("to-9.md", "Test suites use JUnit Jupiter 5.12.2", "upgrading_major_version_9", "The default version of JUnit Jupiter is 5.12.2"),
        listOf("to-9.md", "Stale outputs outside the build directory are no longer deleted", "upgrading_major_version_9", "Stale outputs outside the build directory are no longer deleted"),
        listOf("to-9.md", "`Project.exec` and `Project.javaexec` are removed", "upgrading_major_version_9", "Removal of Project#exec, Project#javaexec"),
        listOf("to-9.md", "The Kotlin DSL syntax `\"name\"()` for tasks is removed", "upgrading_major_version_9", "Removal of \"name\"() task reference syntax in Kotlin DSL"),
        listOf("to-9.md", "Project directories must exist and be writable", "upgrading_major_version_9", "Project directories must exist and be writeable"),
        listOf("to-10.md", "Gradle 9 still finds it; Groovy 4 and Gradle 10 do not", "upgrading_major_version_9", "prefixed Boolean properties no longer recognized by Groovy"),
        listOf("to-10.md", "Gradle 9 still finds it; Groovy 4 and Gradle 10 do not", "upgrading_major_version_9", "this behavior will change in Gradle 10"),
        listOf("to-10.md", "turns the configuration cache on by default", "upgrading_version_9", "the Configuration Cache will be enabled by default in Gradle 10"),
    )
    for (entry in entries) {
        val file = if (entry[0].startsWith("..")) upgrade.resolve("SKILL.md") else upgrade.resolve("references").resolve(entry[0])
        check(entry[1] in flat(read(file)), "${file.fileName} should say: ${entry[1]}")
        check(entry[3] in guide(entry[2]), "${entry[2]} should say: ${entry[3]}")
    }

    // buildDir is deprecated since 8.3: the entry is under "Upgrading from 8.2 and earlier".
    check(since(guide("upgrading_version_8"), "Deprecated Project.buildDir is to be replaced") == "8.3", "upgrading_version_8 should deprecate buildDir in 8.3")
    check("`buildDir` is deprecated since 8.3" in flat(read(upgrade.resolve("references/to-8.md"))), "to-8.md should say that buildDir is deprecated since 8.3")

    // The "Deprecated since" column of to-10.md.
    val to10 = upgrade.resolve("references/to-10.md")
    val deprecations = linkedMapOf(
        "Kotlin DSL delegates" to "Deprecation of Kotlin DSL delegated properties",
        "only in a parent project" to "Deprecation of implicit lookup of properties and methods in parent projects",
        "`getProperties()`" to "Deprecation of getProperties()",
        "A `Project` object as a dependency" to "Deprecation of using Project objects as dependency notation",
        "Starting a process at configuration time" to "Deprecation of starting external processes at configuration time",
        "Turning on the build cache from build logic" to "Deprecation of enabling the Build Cache from build logic",
        "The Ant integration" to "Deprecation of the Ant integration",
    )
    for ((key, heading) in deprecations) {
        val expected = since(guide("upgrading_version_9"), heading)
        val row = to10.readLines().firstOrNull { it.startsWith("| ") && key in it } ?: ""
        check(row.startsWith("| $expected |"), "to-10.md: $key is deprecated since $expected")
    }
    val delegates = flat(guide("upgrading_version_9"))
    for (delegate in listOf("registering", "creating", "existing", "getting", "project", "extra")) {
        check("by $delegate" in delegates, "upgrading_version_9 should deprecate the delegate by $delegate")
        check("by $delegate`" in read(to10) || "by tasks.$delegate`" in read(to10), "to-10.md should name the delegate by $delegate")
    }

    // Release notes.
    val practices = flat(read(practicesFile))
    val releaseNotes = listOf(
        listOf("7.4", "Version catalogs is promoted to a stable feature", "Stable since Gradle 7.4"),
        listOf("8.1", "the configuration cache is now stable", "Stable since 8.1"),
        listOf("8.2", "Simple property assignment in Kotlin DSL enabled by default", "Works by default since Gradle 8.2"),
    )
    for (note in releaseNotes) {
        check(note[1] in text(page("https://docs.gradle.org/${note[0]}/release-notes.html")), "The release notes of ${note[0]} should say: ${note[1]}")
        check(note[2] in practices, "practices.md should say: ${note[2]}")
    }
}

/** The Gradle version that made a change: the section "Upgrading from 9.5.0 and earlier" belongs to 9.6. */
fun since(guide: String, heading: String): String {
    val at = guide.indexOf(heading)
    if (at < 0) return "missing"
    val last = Regex("Upgrading from (\\d+)\\.(\\d+)(\\.\\d+)? and earlier").findAll(guide.substring(0, at)).lastOrNull() ?: return "missing"
    return last.groupValues[1] + "." + (last.groupValues[2].toInt() + 1)
}

fun guide(name: String): String = text(page("$docs$name.html"))

/** Every link in the plugin answers. */
fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/gradle")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) check(status(url) == 200, "The link does not answer: $url")
}

// ---------------------------------------------------------------- the complete build

val orders = "package com.example.core; public class Orders { public String name() { return org.apache.commons.lang3.StringUtils.capitalize(\"orders\"); } }"
val ordersTest = "package com.example.core;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n" +
    "class OrdersTest { @Test void name() { assertEquals(\"EXPECTED\", new Orders().name()); } }\n"

/** The files of practices.md, built twice with Gradle 8.14 and 9, without warnings. */
fun completeBuild() {
    val files = LinkedHashMap<String, String>()
    Regex("(?s)```\\w*\\n((?://|#) file: (\\S+)\\n.*?)```").findAll(read(practicesFile)).forEach { files[it.groupValues[2]] = it.groupValues[1] }
    check(files.size == 8, "practices.md should have 8 files, has ${files.keys}")
    files["orders-core/src/main/java/com/example/core/Orders.java"] = orders
    files["orders-core/src/test/java/com/example/core/OrdersTest.java"] = ordersTest.replace("EXPECTED", "Orders")
    files["orders-api/src/main/java/com/example/api/Api.java"] = "package com.example.api; public class Api { String name() { return new com.example.core.Orders().name(); } }"
    for (gradle in listOf(g8, g9)) {
        val dir = project("complete-$gradle", files)
        val first = runGradle(gradle, dir, "build", "--warning-mode=fail")
        check(first.exit == 0, "The complete build should pass without warnings on Gradle $gradle:\n${first.tail()}")
        check(tests(dir.resolve("orders-core"), "test") == 1, "The complete build should run 1 test on Gradle $gradle")
        val second = runGradle(gradle, dir, "build", "--warning-mode=fail")
        check("Reusing configuration cache." in second.output, "The second complete build should reuse the configuration cache on Gradle $gradle")
    }
    val failing = LinkedHashMap(files)
    failing["orders-core/src/test/java/com/example/core/OrdersTest.java"] = ordersTest.replace("EXPECTED", "Other")
    check(runGradle(g9, project("complete-failing", failing), "build").exit != 0, "The complete build should fail with a failing test")

    val jvmargs = Regex("org\\.gradle\\.jvmargs=([^\\n`]+)").find(files.getValue("gradle.properties"))
    check(
        jvmargs != null && "`org.gradle.jvmargs=${jvmargs.groupValues[1].trim()}`" in read(pitfallsFile),
        "pitfalls.md should recommend the JVM arguments of practices.md",
    )
}

// ---------------------------------------------------------------- pitfalls

val junit = """
    dependencies {
        testImplementation(platform("org.junit:junit-bom:6.1.3"))
        testImplementation("org.junit.jupiter:junit-jupiter")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    }
""".trimIndent() + "\n"
val testSource = "package demo;\nimport org.junit.jupiter.api.Test;\nclass AppTest { @Test void works() { BODY } }\n"

fun javaProject(name: String, build: String, testBody: String): Path = project(
    name,
    mapOf(
        "settings.gradle.kts" to "rootProject.name = \"demo\"\n",
        "build.gradle.kts" to "plugins { java }\nrepositories { mavenCentral() }\n$build",
        "src/test/java/demo/AppTest.java" to testSource.replace("BODY", testBody),
    ),
)

val settings = "settings.gradle.kts" to "rootProject.name = \"demo\"\n"

fun pitfalls() {
    val pitfalls = flat(read(pitfallsFile))

    // JUnit 5 without useJUnitPlatform(): Gradle 8 passes without running the failing test, Gradle 9 fails.
    val noPlatform = javaProject("no-platform", junit, "org.junit.jupiter.api.Assertions.fail(\"fails\");")
    val noPlatform8 = runGradle(g8, noPlatform, "test")
    check(noPlatform8.exit == 0 && tests(noPlatform, "test") == 0, "Gradle 8.14 should pass and run no test without useJUnitPlatform():\n${noPlatform8.tail()}")
    val noPlatform9 = runGradle(g9, noPlatform, "test")
    check(noPlatform9.exit != 0 && quote(pitfalls, "Gradle 9 fails: ") in noPlatform9.output, "Gradle 9 should fail without useJUnitPlatform():\n${noPlatform9.tail()}")
    testedOn(pitfallsFile, "without `useJUnitPlatform()`", g8, g9)

    // No launcher.
    val noLauncher = javaProject(
        "no-launcher",
        junit.replace("    testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n", "") + "tasks.test { useJUnitPlatform() }\n",
        "",
    )
    val noLauncher8 = runGradle(g8, noLauncher, "test")
    check(
        noLauncher8.exit != 0 && quote(pitfalls, "which does not fit JUnit 5.13 or 6: ") in results(noLauncher, "test"),
        "Gradle 8.14 should fail without the launcher, with JUnit 6:\n${noLauncher8.tail()}",
    )
    val noLauncher9 = runGradle(g9, noLauncher, "test")
    check(noLauncher9.exit != 0 && quote(pitfalls, "Gradle 9 fails with ") in noLauncher9.output, "Gradle 9 should fail without the launcher:\n${noLauncher9.tail()}")
    testedOn(pitfallsFile, "No `junit-platform-launcher`", g8, g9)

    // A custom Test task.
    val custom = javaProject("custom-test", junit + "tasks.withType<Test>().configureEach { useJUnitPlatform() }\ntasks.register<Test>(\"otherTest\")\n", "")
    val custom8 = runGradle(g8, custom, "otherTest", "--warning-mode=all")
    check(
        custom8.exit == 0 && tests(custom, "otherTest") == 1 && "Relying on the convention for Test.classpath" in custom8.output,
        "Gradle 8.14 should run the tests of a custom Test task, with a deprecation warning:\n${custom8.tail()}",
    )
    deleteTree(custom.resolve("build"))
    val custom9 = runGradle(g9, custom, "otherTest")
    check(
        custom9.exit == 0 && ":otherTest NO-SOURCE" in custom9.output && tests(custom, "otherTest") == 0,
        "Gradle 9 should run no tests in a custom Test task and pass:\n${custom9.tail()}",
    )
    val fixed = javaProject(
        "custom-test-fixed",
        junit + """
            tasks.withType<Test>().configureEach { useJUnitPlatform() }
            tasks.register<Test>("otherTest") {
                testClassesDirs = sourceSets.test.get().output.classesDirs
                classpath = sourceSets.test.get().runtimeClasspath
            }
        """.trimIndent() + "\n",
        "",
    )
    val fixed9 = runGradle(g9, fixed, "otherTest", "--warning-mode=fail")
    check(fixed9.exit == 0 && tests(fixed, "otherTest") == 1, "Gradle 9 should run the tests of a custom Test task with testClassesDirs and classpath:\n${fixed9.tail()}")
    testedOn(pitfallsFile, "A custom `Test` task", g8, g9)

    // The highest version wins.
    val repo = work.resolve("repo")
    module(repo, "x", "1.0", "")
    module(repo, "x", "2.0", "")
    module(repo, "a", "1.0", "x:1.0")
    module(repo, "c", "1.0", "x:2.0")
    module(repo, "b", "1.0", "c:1.0")
    val highest = project(
        "highest",
        mapOf(
            settings,
            "build.gradle.kts" to "plugins { java }\nrepositories { maven { url = uri(\"${repo.toUri()}\") } }\n" +
                "dependencies {\n    implementation(\"demo:a:1.0\")\n    implementation(\"demo:b:1.0\")\n}\n",
        ),
    )
    val highest9 = runGradle(g9, highest, "dependencies", "--configuration", "runtimeClasspath")
    check("demo:x:1.0 -> 2.0" in highest9.output, "Gradle should resolve x 1.0 to 2.0:\n${highest9.tail()}")
    check("App → b → c → x 2.0 and App → a → x 1.0 gives x 2.0" in pitfalls, "pitfalls.md should describe the graph that the test builds")
    testedOn(pitfallsFile, "Two paths to the same dependency", g9)

    // Platforms.
    val spring = newest(versionsOf("https://plugins.gradle.org/m2/io/spring/gradle/dependency-management-plugin/maven-metadata.xml"))
    if (spring != springPlugin) notes += "io.spring.dependency-management $spring is out, the test uses $springPlugin"
    val platform = jackson("platform", "plugins { java }\n", "implementation(platform(\"com.fasterxml.jackson:jackson-bom:2.17.0\"))")
    check(platform == "2.19.0 2.19.0", "platform() should give module and databind 2.19.0, gives $platform")
    val enforced = jackson("enforced", "plugins { java }\n", "implementation(enforcedPlatform(\"com.fasterxml.jackson:jackson-bom:2.17.0\"))")
    check(enforced == "2.17.0 2.17.0", "enforcedPlatform() should give module and databind 2.17.0, gives $enforced")
    val managed = jackson(
        "spring-plugin",
        "plugins {\n    java\n    id(\"io.spring.dependency-management\") version \"$springPlugin\"\n}\n" +
            "dependencyManagement { imports { mavenBom(\"com.fasterxml.jackson:jackson-bom:2.17.0\") } }\n",
        "",
    )
    check(managed == "2.19.0 2.17.0", "The Spring plugin should give module 2.19.0 and databind 2.17.0, gives $managed")
    check(
        "Tested on 9.9.4 with `jackson-bom` 2.17.0 and `jackson-module-parameter-names` 2.19.0" in flat(read(practicesFile)),
        "practices.md should name the versions of the platform test",
    )
    testedOn(pitfallsFile, "`enforcedPlatform()`", g9)
    testedOn(pitfallsFile, "`io.spring.dependency-management` with a BOM", g9)

    // api() needs java-library.
    val api = runGradle(g9, javaProject("api", "dependencies { api(\"org.apache.commons:commons-lang3:3.22.0\") }\n", ""), "help")
    check(api.exit != 0 && quote(pitfalls, "| `api(...)` with the `java` plugin | ") in api.output, "api() should not exist with the java plugin:\n${api.tail()}")
    testedOn(pitfallsFile, "`api(...)` with the `java` plugin", g9)

    // tasks.create configures the task in every build.
    for (gradle in listOf(g8, g9)) {
        // A new script each time: the Kotlin DSL only warns when it compiles the script, and it caches the result.
        val unique = "// ${System.nanoTime()}\n"
        val create = runGradle(gradle, javaProject("create-$gradle", unique + "tasks.create(\"hello\") { println(\"configured hello\") }\n", ""), "help")
        check("configured hello" in create.output, "tasks.create should configure the task for help on $gradle")
        val register = runGradle(gradle, javaProject("register-$gradle", "tasks.register(\"hello\") { println(\"configured hello\") }\n", ""), "help")
        check(register.exit == 0 && "configured hello" !in register.output, "tasks.register should not configure the task for help on $gradle")
        check(
            Regex("(?s).*w: [^\\n]*build\\.gradle\\.kts[^\\n]*create\\([^\\n]*is deprecated.*").matches(create.output),
            "The Kotlin DSL of $gradle should mark tasks.create as deprecated:\n${create.tail()}",
        )
    }
    testedOn(pitfallsFile, "| `tasks.create` |", g8, g9)

    // org.gradle.jvmargs replaces the defaults.
    val defaults = listOf("-XX:MaxMetaspaceSize=384m", "-XX:+HeapDumpOnOutOfMemoryError")
    for (gradle in listOf(g8, g9)) {
        val none = jvmArgs(gradle, "none", null)
        for (flag in defaults) check(flag in none, "The daemon of $gradle should have $flag by default: $none")
        val small = jvmArgs(gradle, "small", "-Xmx1g")
        check("-Xmx1g" in small && defaults.none { it in small }, "org.gradle.jvmargs=-Xmx1g should drop the defaults on $gradle: $small")
        val recommended = lastSpan(pitfalls, "org.gradle.jvmargs=")
        val fixedArgs = jvmArgs(gradle, "recommended", recommended)
        check(
            "-XX:MaxMetaspaceSize=512m" in fixedArgs && "-XX:+HeapDumpOnOutOfMemoryError" in fixedArgs,
            "The recommended JVM arguments should keep the limits on $gradle: $fixedArgs",
        )
    }
    for (flag in defaults) check("`$flag`" in pitfalls, "pitfalls.md should name the default $flag")
    testedOn(pitfallsFile, "| `org.gradle.jvmargs=-Xmx1g` |", g8, g9)

    // gradle.properties in the Gradle user home wins over the project, -P wins over both.
    val homeProperties = home.resolve("gradle.properties")
    val original = if (Files.exists(homeProperties)) read(homeProperties) else null
    try {
        homeProperties.writeText((if (original == null) "" else original + "\n") + "verifyPrecedence=home\n")
        val precedence = project(
            "precedence",
            mapOf(
                settings,
                "gradle.properties" to "verifyPrecedence=project\n",
                "build.gradle.kts" to "val value = providers.gradleProperty(\"verifyPrecedence\")\ntasks.register(\"show\") { doLast { println(\"value \" + value.get()) } }\n",
            ),
        )
        check("value home" in runGradle(g9, precedence, "show").output, "gradle.properties in the Gradle user home should win")
        check("value cli" in runGradle(g9, precedence, "show", "-PverifyPrecedence=cli").output, "-P should win over gradle.properties")
    } finally {
        if (original == null) Files.delete(homeProperties) else homeProperties.writeText(original)
    }
    testedOn(pitfallsFile, "`~/.gradle/gradle.properties`", g9)

    // project at execution time with the configuration cache.
    for (gradle in listOf(g8, g9)) {
        val dir = project("task-project-$gradle", mapOf(settings, "build.gradle.kts" to "tasks.register(\"printVersion\") { doLast { println(project.version) } }\n"))
        val result = runGradle(gradle, dir, "printVersion", "--configuration-cache")
        check(
            result.exit != 0 && quote(pitfalls, "With the configuration cache, the build fails: ") in result.output,
            "project in a task action should fail with the configuration cache on $gradle:\n${result.tail()}",
        )
    }
    testedOn(pitfallsFile, "`project` in a task action", g8, g9)

    // Properties of a parent project, and the Kotlin DSL delegates.
    val parent = project(
        "parent-lookup",
        mapOf(
            "settings.gradle.kts" to "rootProject.name = \"demo\"\ninclude(\"child\")\n",
            "build.gradle.kts" to "extra[\"shared\"] = \"from-root\"\nval hello by tasks.registering { doLast { println(\"hello\") } }\n",
            "child/build.gradle.kts" to "val shared: String by project\nprintln(\"child sees \" + shared)\n",
        ),
    )
    val lookup = runGradle(g9, parent, "help", "--warning-mode=all")
    check(lookup.exit == 0 && "child sees from-root" in lookup.output, "The child should still see the property of the root project on 9:\n${lookup.tail()}")
    check(
        "Implicit lookup of properties in parent projects has been deprecated. This will fail with an error in Gradle 10." in lookup.output,
        "Gradle 9 should deprecate the lookup in parent projects:\n${lookup.tail()}",
    )
    check(
        "The 'val name by registering { }' property delegate syntax has been deprecated. This is scheduled to be removed in Gradle 10." in lookup.output,
        "Gradle 9 should deprecate by registering",
    )
    check(
        "The 'val name: Type by project' property delegate syntax has been deprecated. This is scheduled to be removed in Gradle 10." in lookup.output,
        "Gradle 9 should deprecate by project",
    )
    testedOn(pitfallsFile, "`val x: String by project`", g9)
    check(
        "Tested on 9.9.4: the warnings for `by tasks.registering`, `by project` and a property found in the parent project." in flat(read(upgrade.resolve("references/to-10.md"))),
        "to-10.md should say what the test checks",
    )
}

fun jvmArgs(gradle: String, name: String, jvmargs: String?): String {
    val files = linkedMapOf(
        "settings.gradle.kts" to "rootProject.name = \"demo\"\n",
        "build.gradle.kts" to "import java.lang.management.ManagementFactory\n" +
            "tasks.register(\"jvmArgs\") { doLast { println(\"JVM \" + ManagementFactory.getRuntimeMXBean().inputArguments.joinToString(\" \")) } }\n",
    )
    if (jvmargs != null) files["gradle.properties"] = "org.gradle.jvmargs=$jvmargs\n"
    val result = runGradle(gradle, project("jvmargs-$name-$gradle", files), "jvmArgs")
    return Regex("JVM (.*)").find(result.output)?.groupValues?.get(1) ?: result.tail()
}

/** The versions of jackson-module-parameter-names and jackson-databind. */
fun jackson(name: String, plugins: String, bom: String): String {
    val dir = project(
        "jackson-$name",
        mapOf(
            settings,
            "build.gradle.kts" to plugins + "repositories { mavenCentral() }\n" +
                "dependencies {\n    $bom\n    implementation(\"com.fasterxml.jackson.module:jackson-module-parameter-names:2.19.0\")\n}\n" +
                "tasks.register(\"versions\") {\n" +
                "    val ids = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts.map { all -> all.map { it.id.componentIdentifier.displayName } }\n" +
                "    doLast { ids.get().forEach { println(\"resolved \" + it) } }\n" +
                "}\n",
        ),
    )
    val output = runGradle(g9, dir, "versions").output
    return version(output, "jackson-module-parameter-names") + " " + version(output, "jackson-databind")
}

fun version(output: String, artifact: String): String = Regex("resolved [\\w.]+:$artifact:(\\S+)").find(output)?.groupValues?.get(1) ?: "none"

/** A module in a Maven repository: a POM and an empty JAR. */
fun module(repo: Path, artifact: String, version: String, dependency: String) {
    val dir = repo.resolve("demo/$artifact/$version")
    Files.createDirectories(dir)
    val parts = dependency.split(":")
    val dependencies = if (dependency.isEmpty()) "" else
        "<dependencies><dependency><groupId>demo</groupId><artifactId>${parts[0]}</artifactId><version>${parts[1]}</version></dependency></dependencies>"
    dir.resolve("$artifact-$version.pom").writeText(
        "<project><modelVersion>4.0.0</modelVersion><groupId>demo</groupId><artifactId>$artifact</artifactId><version>$version</version>$dependencies</project>",
    )
    JarOutputStream(Files.newOutputStream(dir.resolve("$artifact-$version.jar")), Manifest()).use { it.flush() }
}

// ---------------------------------------------------------------- upgrades

fun upgrades() {
    val to9 = flat(read(upgrade.resolve("references/to-9.md")))

    // JavaExec.main, in the Groovy DSL.
    val javaExec = project(
        "java-exec",
        mapOf(
            "settings.gradle" to "rootProject.name = 'demo'\n",
            "build.gradle" to "plugins { id 'java' }\ntasks.register('runApp', JavaExec) {\n    main = 'demo.App'\n    classpath = sourceSets.main.runtimeClasspath\n}\n",
            "src/main/java/demo/App.java" to "package demo; public class App { public static void main(String[] a) { System.out.println(\"ran App\"); } }",
        ),
    )
    val javaExec8 = runGradle(g8, javaExec, "runApp", "--warning-mode=all")
    check(
        javaExec8.exit == 0 && "ran App" in javaExec8.output && Regex("(?s).*main property has been deprecated.*").matches(javaExec8.output),
        "Gradle 8.14 should run JavaExec.main with a deprecation warning:\n${javaExec8.tail()}",
    )
    val javaExec9 = runGradle(g9, javaExec, "runApp")
    check(
        javaExec9.exit != 0 && "Could not set unknown property 'main'" in javaExec9.output && "`Could not set unknown property 'main'`" in to9,
        "Gradle 9 should fail on JavaExec.main:\n${javaExec9.tail()}",
    )

    // jcenter().
    val jcenter = project("jcenter", mapOf(settings, "build.gradle.kts" to "plugins { java }\nrepositories { jcenter() }\n"))
    val jcenter8 = runGradle(g8, jcenter, "help", "--warning-mode=all")
    check(jcenter8.exit == 0 && Regex("(?s).*jcenter.*deprecated.*").matches(jcenter8.output), "Gradle 8.14 should deprecate jcenter():\n${jcenter8.tail()}")
    val jcenter9 = runGradle(g9, jcenter, "help")
    check(
        jcenter9.exit != 0 && "Unresolved reference 'jcenter'" in jcenter9.output && "`Unresolved reference 'jcenter'`" in to9,
        "Gradle 9 should not know jcenter():\n${jcenter9.tail()}",
    )

    // archivesBaseName, in the Groovy DSL.
    val base = project("archives-base-name", mapOf("settings.gradle" to "rootProject.name = 'demo'\n", "build.gradle" to "plugins { id 'base' }\narchivesBaseName = 'other'\n"))
    val base8 = runGradle(g8, base, "help", "--warning-mode=all")
    check(base8.exit == 0 && Regex("(?s).*BasePluginConvention.*deprecated.*").matches(base8.output), "Gradle 8.14 should deprecate archivesBaseName:\n${base8.tail()}")
    val base9 = runGradle(g9, base, "help")
    check(
        base9.exit != 0 && "Could not set unknown property 'archivesBaseName'" in base9.output && "`Could not set unknown property`" in to9,
        "Gradle 9 should fail on archivesBaseName:\n${base9.tail()}",
    )

    // Archives: dates and permissions, and the fix from to-9.md.
    val fix = Regex("Fix with `([^`]+)`").find(to9)?.groupValues?.get(1) ?: "missing"
    for (gradle in listOf(g8, g9)) {
        val plain = distribution(gradle, "plain", "")
        val expected = if (gradle == g8) mode755 else mode644
        check(
            plain.mode("app/extra.sh") == expected,
            "On $gradle, a script in the distribution should have ${expected.toString(8)}, has ${plain.mode("app/extra.sh").toString(8)}",
        )
        check(plain.mode("app/bin/app") == mode755, "On $gradle, the start script should stay executable")
        if (gradle == g9) check(plain.date == "1980-02-01", "Gradle 9 should date archive entries 1980-02-01, not ${plain.date}")
        val fixed = distribution(gradle, "fixed", "distributions { main { contents { $fix } } }\n")
        check(fixed.mode("app/extra.sh") == mode755, "On $gradle, the fix in to-9.md should make the script executable")
    }
    check("dates of 1980-02-01" in to9, "to-9.md should name the date of archive entries")
}

data class Archive(val modes: Map<String, Int>, val date: String) {
    fun mode(entry: String): Int = modes[entry] ?: -1
}

fun distribution(gradle: String, name: String, extra: String): Archive {
    val dir = project(
        "dist-$name-$gradle",
        mapOf(
            "settings.gradle.kts" to "rootProject.name = \"app\"\n",
            "build.gradle.kts" to "plugins { application }\napplication { mainClass = \"demo.App\" }\n$extra",
            "src/main/java/demo/App.java" to "package demo; public class App { public static void main(String[] a) {} }",
            "src/dist/extra.sh" to "#!/bin/sh\necho extra\n",
        ),
    )
    Files.setPosixFilePermissions(dir.resolve("src/dist/extra.sh"), PosixFilePermissions.fromString("rwxr-xr-x"))
    val result = runGradle(gradle, dir, "distZip", "--warning-mode=fail")
    check(result.exit == 0, "distZip should pass on $gradle:\n${result.tail()}")
    val zip = dir.resolve("build/distributions/app.zip")
    if (!Files.exists(zip)) return Archive(mapOf(), "none")
    val date = ZipFile(zip.toFile()).use { it.getEntry("app/extra.sh").timeLocal.toLocalDate().toString() }
    return Archive(unixModes(zip), date)
}

/** The Unix permissions of each entry, from the central directory of a ZIP file. */
fun unixModes(zip: Path): Map<String, Int> {
    val bytes = Files.readAllBytes(zip)
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var end = bytes.size - 22
    while (end >= 0 && buffer.getInt(end) != 0x06054b50) end--
    val entries = buffer.getShort(end + 10).toInt() and 0xffff
    var at = buffer.getInt(end + 16)
    val modes = LinkedHashMap<String, Int>()
    repeat(entries) {
        val name = buffer.getShort(at + 28).toInt() and 0xffff
        val extra = buffer.getShort(at + 30).toInt() and 0xffff
        val comment = buffer.getShort(at + 32).toInt() and 0xffff
        modes[String(bytes, at + 46, name, Charsets.UTF_8)] = (buffer.getInt(at + 38) ushr 16) and mode777
        at += 46 + name + extra + comment
    }
    return modes
}

// ---------------------------------------------------------------- wrapper

fun wrapper() {
    val doc = read(wrapperFile)
    val flatDoc = flat(doc)
    val sha8 = get("https://services.gradle.org/distributions/gradle-$g8-bin.zip.sha256").trim()
    val sha9 = get("https://services.gradle.org/distributions/gradle-$g9-bin.zip.sha256").trim()
    check("distributionSha256Sum=$sha9" in doc, "wrapper.md should show the SHA-256 of Gradle $g9: $sha9")
    check("curl -sL https://services.gradle.org/distributions/gradle-$g9-bin.zip.sha256" in doc, "wrapper.md should fetch the checksum of $g9")

    // The properties that 9.9 writes.
    val generated = project("wrapper-9", mapOf(settings))
    check(
        "./gradlew wrapper --gradle-version $g9 --distribution-type bin --gradle-distribution-sha256-sum <sha-256>\n./gradlew wrapper\n" in doc,
        "wrapper.md should show the two wrapper commands for $g9",
    )
    val result = runGradle(g9, generated, "wrapper", "--gradle-version", g9, "--distribution-type", "bin", "--gradle-distribution-sha256-sum", sha9)
    check(result.exit == 0, "The wrapper task should pass:\n${result.tail()}")
    val generatedProperties = wrapperProperties(generated)
    check(
        generatedProperties == block(doc, "distributionBase=").trim().lines().sorted().joinToString("\n"),
        "The generated properties should match wrapper.md:\n$generatedProperties",
    )

    // The keys that 8.14 writes.
    val old = project("wrapper-8", mapOf(settings))
    runGradle(g8, old, "wrapper", "--gradle-version", g8)
    val oldProperties = wrapperProperties(old)
    check(
        "retries=" !in oldProperties && "retryBackOffMs=" !in oldProperties && "validateDistributionUrl=true" in oldProperties,
        "Gradle 8.14 should write validateDistributionUrl but not retries and retryBackOffMs:\n$oldProperties",
    )
    check("8.14.9 has neither `retries` nor `retryBackOffMs`" in flatDoc, "wrapper.md should name the keys that 8.14.9 lacks")

    // From an 8.14 wrapper to 9.9: the first run changes only the properties, the second the JAR and the scripts.
    val url8 = gradleZip(g8).toUri().toString()
    val url9 = gradleZip(g9).toUri().toString()
    val upgraded = project("wrapper-upgrade", mapOf(settings))
    runGradle(g8, upgraded, "wrapper", "--gradle-distribution-url", url8, "--gradle-distribution-sha256-sum", sha8)
    val files8 = wrapperFiles(upgraded)
    val step1 = exec(upgraded, mapOf(), "sh", "gradlew", "--console=plain", "wrapper", "--gradle-distribution-url", url9, "--gradle-distribution-sha256-sum", sha9)
    check(step1.exit == 0 && "gradle-$g9-bin.zip" in wrapperProperties(upgraded), "The first wrapper run should change the URL:\n${step1.tail()}")
    check(wrapperFiles(upgraded) == files8, "The first wrapper run should keep the JAR and the scripts of $g8")
    val step2 = exec(upgraded, mapOf(), "sh", "gradlew", "--console=plain", "wrapper")
    check(step2.exit == 0 && wrapperFiles(upgraded) == wrapperFiles(generated), "The second wrapper run should write the JAR and the scripts of $g9:\n${step2.tail()}")
    if (files8 == wrapperFiles(generated)) notes += "The wrapper files of $g8 and $g9 are the same; the two-step check proves nothing"
    check(
        "distributionSha256Sum=$sha9" in wrapperProperties(upgraded) &&
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-$g9-bin.zip" in wrapperProperties(upgraded),
        "Gradle 9.9 should keep the checksum and write the URL on services.gradle.org:\n${wrapperProperties(upgraded)}",
    )
    check("Tested from 7.6.6 and 8.14.9 to 9.9.4" in flatDoc, "wrapper.md should name the versions of the two-step test")

    // 9.9 does not change the version without a new checksum.
    val drop = runGradle(g9, upgraded, "wrapper", "--gradle-version", "9.9.3")
    check(
        drop.exit != 0 && "contains distributionSha256Sum property, but the wrapper configuration does not have one" in drop.output,
        "Gradle 9.9 should not change the version without a checksum:\n${drop.tail()}",
    )
    check("`--gradle-version` without `--gradle-distribution-sha256-sum` fails" in flatDoc, "wrapper.md should say that a new version needs a new checksum")

    // A mirror URL is lost; 9.9 keeps networkTimeout and the distribution type, 8.14 does not.
    for (gradle in listOf(g8, g9)) {
        val keep = project("wrapper-keep-$gradle", mapOf(settings))
        runGradle(gradle, keep, "wrapper", "--gradle-version", gradle, "--distribution-type", "all")
        val file = keep.resolve("gradle/wrapper/gradle-wrapper.properties")
        file.writeText(read(file).replace("networkTimeout=10000", "networkTimeout=20000"))
        runGradle(gradle, keep, "wrapper")
        val kept = "networkTimeout=20000" in wrapperProperties(keep) && "gradle-$gradle-all.zip" in wrapperProperties(keep)
        check(
            kept == (gradle == g9),
            "Gradle $gradle should " + (if (gradle == g9) "keep" else "reset") + " networkTimeout and the distribution type:\n" + wrapperProperties(keep),
        )
        val mirror = "https://downloads.gradle.org/distributions/gradle-$gradle-bin.zip"
        runGradle(gradle, keep, "wrapper", "--gradle-distribution-url", mirror)
        check("downloads.gradle.org" in wrapperProperties(keep), "The wrapper task should write the mirror URL on $gradle")
        runGradle(gradle, keep, "wrapper")
        check("distributionUrl=https\\://services.gradle.org/" in wrapperProperties(keep), "Gradle $gradle should write the URL on services.gradle.org again:\n${wrapperProperties(keep)}")
    }
    check(
        "Gradle 9.9 keeps `networkTimeout` and the distribution type of the existing file. 8.14.9 resets them to the defaults." in flatDoc,
        "wrapper.md should say what 9.9 keeps",
    )

    // A wrong checksum stops the wrapper.
    val wrongHome = cache.resolve("wrong-checksum-home")
    deleteTree(wrongHome)
    val file = upgraded.resolve("gradle/wrapper/gradle-wrapper.properties")
    file.writeText(read(file).replace(sha9, "0".repeat(64)).replace(Regex("distributionUrl=.*")) { "distributionUrl=" + url9.replace(":", "\\:") })
    val wrong = exec(upgraded, mapOf("GRADLE_USER_HOME" to wrongHome.toString()), "sh", "gradlew", "--console=plain", "help")
    check(
        wrong.exit != 0 && "Verification of Gradle distribution failed!" in wrong.output && "`Verification of Gradle distribution failed!`" in doc,
        "A wrong checksum should stop the wrapper:\n${wrong.tail()}",
    )
    deleteTree(wrongHome)

    // GitHub Actions.
    val setup = get("https://raw.githubusercontent.com/gradle/actions/v6/setup-gradle/action.yml")
    check("When 'true' (the default) the action will automatically validate all wrapper jars" in setup, "setup-gradle should validate the wrapper by default")
    check(status("https://raw.githubusercontent.com/gradle/actions/v6/wrapper-validation/action.yml") == 200, "gradle/actions/wrapper-validation@v6 should exist")
    check("`gradle/actions/wrapper-validation@v6`" in doc && "`gradle/actions/setup-gradle@v6`" in doc, "wrapper.md should name the actions with v6")
    val latest = http.send(HttpRequest.newBuilder(URI.create("https://github.com/gradle/actions/releases/latest")).build(), HttpResponse.BodyHandlers.discarding()).uri().toString()
    if ("/tag/v6." !in latest) notes += "The newest gradle/actions release is $latest"
}

fun wrapperProperties(dir: Path): String =
    read(dir.resolve("gradle/wrapper/gradle-wrapper.properties")).trim().lines().filter { !it.startsWith("#") }.sorted().joinToString("\n")

fun wrapperFiles(dir: Path): List<String> = listOf("gradle/wrapper/gradle-wrapper.jar", "gradlew", "gradlew.bat").map { sha256(dir.resolve(it)) }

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
    fun tail(): String = output.lines().takeLast(15).joinToString("\n")
}

fun runGradle(gradle: String, dir: Path, vararg args: String): Result =
    exec(dir, mapOf(), "sh", dist(gradle).resolve("bin/gradle").toString(), "--console=plain", *args)

fun exec(dir: Path, env: Map<String, String>, vararg command: String): Result {
    val builder = ProcessBuilder(*command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["GRADLE_USER_HOME"] = home.toString()
    builder.environment().remove("GRADLE_OPTS")
    builder.environment().remove("JAVA_OPTS")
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

fun xmlResults(dir: Path, task: String): List<Path> {
    val results = dir.resolve("build/test-results/$task")
    if (!Files.isDirectory(results)) return listOf()
    return Files.list(results).use { files -> files.filter { it.toString().endsWith(".xml") }.toList() }
}

/** The XML results of a test task. */
fun results(dir: Path, task: String): String = xmlResults(dir, task).joinToString("") { read(it) }

/** The number of tests in the XML results of a test task. */
fun tests(dir: Path, task: String): Int =
    xmlResults(dir, task).sumOf { Regex("<testsuite [^>]*tests=\"(\\d+)\"").find(read(it))?.groupValues?.get(1)?.toInt() ?: 0 }

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last, "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before], for example the error message that a skill quotes. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

/** The value of the last code span in pitfalls.md that starts with [start], without [start]. */
fun lastSpan(markdown: String, start: String): String =
    Regex("`" + Regex.escape(start) + "([^`]+)`").findAll(markdown).lastOrNull()?.groupValues?.get(1) ?: "missing"

fun block(markdown: String, marker: String): String =
    Regex("```\\w*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { marker in it }
        ?: throw IllegalStateException("No block with $marker")

fun field(json: String, name: String): String = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: ""

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

/** Markdown with each run of white space as one space, so that sentences can be found across line breaks. */
fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun text(html: String): String {
    val stripped = html.replace(Regex("(?s)<script.*?</script>|<style.*?</style>"), "").replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
    val decoded = Regex("&#(\\d+);").replace(stripped) { m ->
        when (m.groupValues[1]) {
            "8216", "8217", "39" -> "'"
            "8220", "8221" -> "\""
            else -> m.groupValues[1].toInt().toChar().toString()
        }
    }
    return decoded.replace(Regex("\\s+"), " ").replace(" .", ".").replace(" ,", ",").replace("( ", "(").replace(" )", ")")
}

fun versionsOf(metadata: String): List<String> = Regex("<version>([^<]+)</version>").findAll(get(metadata)).map { it.groupValues[1] }.toList()

fun newest(versions: List<String>): String = versions.filter { it.matches(Regex("[\\d.]+")) }.maxWithOrNull { a, b -> compare(a, b) }!!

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

/** The distribution, downloaded once and checked against its published SHA-256. */
fun gradleZip(gradle: String): Path {
    val file = cache.resolve("gradle-$gradle-bin.zip")
    if (Files.exists(file)) return file
    val url = "https://services.gradle.org/distributions/gradle-$gradle-bin.zip"
    Files.createDirectories(cache)
    val part = Files.createTempFile(cache, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
        if (sha256(part) != get("$url.sha256").trim()) throw IOException("Wrong SHA-256 for $url")
        return Files.move(part, file, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(part)
    }
}

/** The unpacked distribution. */
fun dist(gradle: String): Path {
    val gradleHome = cache.resolve("gradle-$gradle")
    if (Files.exists(gradleHome.resolve("bin/gradle"))) return gradleHome
    val part = Files.createTempDirectory(cache, "unpack")
    ZipFile(gradleZip(gradle).toFile()).use { zip ->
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
    Files.move(part.resolve("gradle-$gradle"), gradleHome, StandardCopyOption.ATOMIC_MOVE)
    deleteTree(part)
    return gradleHome
}

fun deleteTree(dir: Path) {
    if (!Files.exists(dir)) return
    Files.walk(dir).use { paths -> paths.toList().sortedByDescending { it.nameCount }.forEach { Files.delete(it) } }
}

fun sha256(file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

fun status(url: String): Int = send(url).statusCode()

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

fun page(url: String): String = pages.getOrPut(url) { get(url) }

val feature = Runtime.version().feature()
if (feature < 21 || feature > 24) {
    System.err.println("Run this with JDK 21 to 24: Gradle 8.14 runs on Java 24 at most, and the example builds for Java 21.")
    exitProcess(2)
}
Files.createDirectories(home)
work = Files.createTempDirectory("verify-gradle")
try {
    versions()
    guides()
    links()
    completeBuild()
    pitfalls()
    upgrades()
    wrapper()
} finally {
    for (gradle in listOf(g8, g9)) {
        if (Files.exists(cache.resolve("gradle-$gradle"))) runGradle(gradle, work, "--stop")
    }
}
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
