#!/usr/bin/env kotlin
/*
 * Checks the junit plugin against JUnit itself. Run from the repository root with JDK 21 or newer:
 * kotlin tests/junit/VerifyFeatures.main.kts
 *
 * It downloads the JUnit console launcher of each minor version and a Kotlin compiler from Maven Central (about 100 MB,
 * kept in the temp directory) and checks their SHA-256.
 *
 * - Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 * - Every Java or Kotlin block in the skills that starts with "// junit: N" compiles with that version and with the newest
 *   one, and all its tests pass.
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/junit/skills")
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-junit")
val central = "https://repo1.maven.org/maven2/"
val checks = AtomicInteger()

data class Jar(val group: String, val artifact: String, val version: String, val sha256: String) {
    val file: Path get() = cache.resolve("$artifact-$version.jar")
    val uri: URI get() = URI.create("$central${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")
}

/** The oldest Kotlin version that JUnit 6 supports. */
fun kotlinJar(artifact: String, sha256: String) = Jar("org.jetbrains.kotlin", "kotlin-$artifact", "2.2.21", sha256)

/** On the class path of Kotlin examples. JUnit needs kotlin-reflect and the coroutines for suspend tests. */
val kotlinLibraries = listOf(
    kotlinJar("stdlib", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
    kotlinJar("reflect", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"),
    Jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"),
)

val kotlinCompiler = listOf(
    kotlinJar("compiler-embeddable", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
    kotlinJar("script-runtime", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
    Jar("org.jetbrains", "annotations", "13.0", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
)

fun launcher(version: String, sha256: String) = Jar("org.junit.platform", "junit-platform-console-standalone", version, sha256)

/** JUnit minor version to the console launcher of its last patch. JUnit 5.x has launcher 1.x. */
val versions = linkedMapOf(
    "5.3" to launcher("1.3.2", "edcbe7e8b5a9efe50f2951500089a043602790dad53e062fe5eac51421453dbd"),
    "5.4" to launcher("1.4.2", "90a940df4dc5d03891aca4446a9fc9cedced9ceeb599929f9fcfed7ab3d7d6e3"),
    "5.5" to launcher("1.5.2", "423e2516cbf393c0c78300769601f6c64d374a7bfb41e55d3655e538deb5d075"),
    "5.6" to launcher("1.6.3", "0352edb6cb0b9471105b1be823f56dacac5a15df2f259d456fd90e8dba2c5170"),
    "5.7" to launcher("1.7.2", "ae2ac6ced57d230a294d951b00f8ba375b4297db3de4eb54702a326c0ee10b7c"),
    "5.8" to launcher("1.8.2", "dc498f234228f81c818becfb6b7f71f73df2b0e995f93f25c05fced0c77e6356"),
    "5.9" to launcher("1.9.3", "45e90d893561d813a64559554647eea5e74acaa9c8cb1fed1340d192f34689e2"),
    "5.10" to launcher("1.10.5", "defd77f4a1cc960c05ec8eb3edce7094bf043b496819a808e882935d889c085b"),
    "5.11" to launcher("1.11.4", "b016ef6b1c3454d6d7c2c88ce081dabf289699686af6622d6e4e2e1b54b4a2fc"),
    "5.12" to launcher("1.12.2", "329bd10288875a74d04c9ca6b7c9889c265ddf87b21a9ea42a7f7392f391472a"),
    "5.13" to launcher("1.13.4", "3fdfc37e29744a9a67dd5365e81467e26fbde0b7aa204e6f8bbe79eeaa7ae892"),
    "5.14" to launcher("1.14.5", "beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb"),
    "6.0" to launcher("6.0.3", "3ba0d6150af79214a1411f9ea2fbef864eef68b68c89a17f672c0b89bff9d3a2"),
    "6.1" to launcher("6.1.3", "e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec"),
)

val api = "org.junit.jupiter.api."
val params = "org.junit.jupiter.params."

/** Row in features.md to a class, or `class#member`. */
val declaredProbes = mapOf(
    "`@TempDir`" to api + "io.TempDir",
    "`@TestMethodOrder`" to api + "TestMethodOrder",
    "`@DisplayNameGeneration`" to api + "DisplayNameGeneration",
    "`@Timeout`" to api + "Timeout",
    "`@EnabledForJreRange`" to api + "condition.EnabledForJreRange",
    "`@EnabledIf` with a method" to api + "condition.EnabledIf",
    "`@Isolated`" to api + "parallel.Isolated",
    "`assertInstanceOf`, `assertThrowsExactly`" to api + "Assertions#assertInstanceOf",
    "`@TestClassOrder`" to api + "TestClassOrder",
    "`@TempDir(cleanup = ...)`" to api + "io.TempDir#cleanup",
    "`@RepeatedTest(failureThreshold = ...)`" to api + "RepeatedTest#failureThreshold",
    "`TempDirFactory`" to api + "io.TempDirFactory",
    "`@AutoClose`" to api + "AutoClose",
    "`@DefaultLocale`, `@DefaultTimeZone`" to api + "util.DefaultLocale",
    "`@SetSystemProperty`" to api + "util.SetSystemProperty",
    "`assertDoesNotThrow { ... }`, returns the result" to api + "AssertionsKt#assertDoesNotThrow",
    "`assertInstanceOf<T>(value)`, with smart cast" to api + "AssertionsKt#assertInstanceOf",
    "`assertNotNull(value)`, with smart cast" to api + "AssertionsKt#assertNotNull",
    "`Sequence` in `@MethodSource` and `@TestFactory`" to "org.junit.platform.commons.util.CollectionUtils#findIteratorMethod",
    "`assertThrowsExactly<T> { ... }`" to api + "AssertionsKt#assertThrowsExactly",
    "`suspend` test methods" to "org.junit.platform.commons.util.KotlinSuspendingFunctionUtils",
    "`TempDirDeletionStrategy`" to api + "io.TempDirDeletionStrategy",
    "`@NullSource`, `@EmptySource`, `@NullAndEmptySource`" to params + "provider.NullAndEmptySource",
    "`@CsvSource(textBlock = ...)`" to params + "provider.CsvSource#textBlock",
    "`@CsvSource(useHeadersInDisplayName = true)`" to params + "provider.CsvSource#useHeadersInDisplayName",
    "`Named.of(name, value)`" to api + "Named",
    "`MATCH_NONE` in `@EnumSource`" to params + "provider.EnumSource\$Mode#MATCH_NONE",
    "`@FieldSource`" to params + "provider.FieldSource",
    "`Arguments.argumentSet(name, ...)`" to params + "provider.Arguments#argumentSet",
    "Several sources of the same type on one test" to params + "provider.CsvSources",
    "`allowZeroInvocations`" to params + "ParameterizedTest#allowZeroInvocations",
    "`argumentCountValidation`" to params + "ParameterizedTest#argumentCountValidation",
    "`@ParameterizedClass`" to params + "ParameterizedClass",
    "`@ClassTemplate`" to api + "ClassTemplate",
    "`Arguments.argumentsFrom(list)`" to params + "provider.Arguments#argumentsFrom",
    "`dynamicTest(configuration -> ...)`" to api + "DynamicTest\$Configuration",
    "`TestWatcher`" to api + "extension.TestWatcher",
    "`InvocationInterceptor`" to api + "extension.InvocationInterceptor",
    "`TypeBasedParameterResolver`" to api + "extension.support.TypeBasedParameterResolver",
    "`@ExtendWith` on fields and parameters" to api + "extension.ExtendWith#FIELD",
    "`AssertionFailureBuilder`" to api + "AssertionFailureBuilder",
    "`Store.computeIfAbsent`" to api + "extension.ExtensionContext\$Store#computeIfAbsent",
)

fun features(): List<Callable<String>> {
    val probes = declaredProbes.toMutableMap()
    val tasks = mutableListOf<Callable<String>>()
    for (line in skills.resolve("junit-code/references/features.md").readLines()) {
        // Like Java's String.split, which drops trailing empty cells.
        val cells = line.split("|").dropLastWhile { it.isEmpty() }
        if (cells.size != 4 || cells[2].trim() !in versions) continue
        val row = cells[1].trim()
        val since = cells[2].trim()
        val probe = probes.remove(row)
        tasks += Callable { if (probe == null) "No probe for the row in features.md: $row" else check(row, since, probe) }
    }
    probes.keys.forEach { row -> tasks += Callable { "features.md has no row for the probe $row" } }
    return tasks
}

fun check(row: String, since: String, probe: String): String {
    checks.incrementAndGet()
    val minors = versions.keys.toList()
    val before = minors[minors.indexOf(since) - 1]
    val now = contains(jar(since), probe)
    val earlier = contains(jar(before), probe)
    return if (now && !earlier) "" else "$row: expected new in $since, but $before: $earlier, $since: $now"
}

fun contains(jar: Path, probe: String): Boolean {
    val member = probe.split("#")
    ZipFile(jar.toFile()).use { zip ->
        val entry = zip.getEntry(member[0].replace('.', '/') + ".class")
        if (entry == null || member.size == 1) return entry != null
        // The name as it is stored in the constant pool of a class file.
        val name = member[1]
        val constant = "\u0001" + (name.length shr 8).toChar() + (name.length and 0xff).toChar() + name
        return String(zip.getInputStream(entry).readAllBytes(), Charsets.ISO_8859_1).contains(constant)
    }
}

fun examples(): List<Callable<String>> {
    val block = Regex("```(java|kotlin)\\R(// junit: (\\d\\.\\d+)\\R.*?)```", RegexOption.DOT_MATCHES_ALL)
    val newest = versions.keys.last()
    val tasks = mutableListOf<Callable<String>>()
    Files.walk(skills).use { files ->
        for (file in files.filter { it.toString().endsWith(".md") }.toList()) {
            for (match in block.findAll(file.readText())) {
                val kotlin = match.groupValues[1] == "kotlin"
                val code = match.groupValues[2]
                for (version in listOf(match.groupValues[3], newest)) tasks += Callable { run(file, code, kotlin, version) }
            }
        }
    }
    check(tasks.isNotEmpty()) { "No examples found" }
    return tasks
}

fun run(file: Path, code: String, kotlin: Boolean, version: String): String {
    checks.incrementAndGet()
    val work = Files.createTempDirectory(cache, "example")
    val source = work.resolve(if (kotlin) "Example.kt" else "Example.java").also { it.writeText(code) }
    val classes = Files.createDirectory(work.resolve("classes"))
    val libraries = if (kotlin) classPath(listOf(versions.getValue(version)), kotlinLibraries) else jar(version).toString()
    val problems = if (kotlin) compileKotlin(source, libraries, classes) else compileJava(source, libraries, classes)
    if (problems.isNotEmpty()) return "$file does not compile with JUnit $version:\n$problems"

    val command = mutableListOf(
        System.getProperty("java.home") + "/bin/java", "-cp", libraries + File.pathSeparator + classes,
        "org.junit.platform.console.ConsoleLauncher",
    )
    if (version.startsWith("6") || version.length > 3) command += "execute" // Since 5.10
    command += listOf("--scan-class-path", classes.toString(), "--details", "tree", "--disable-ansi-colors")
    val result = execute(command, work.resolve("log.txt"))
    val found = Regex("""\[ +[1-9]\d* tests successful""").containsMatchIn(result.output)
    if (result.exitCode != 0 || !found || "[WARNING]" in result.output) return "$file fails with JUnit $version:\n${result.output}"
    return ""
}

/** Returns the errors, or an empty string. */
fun compileJava(source: Path, classPath: String, classes: Path): String {
    val output = ByteArrayOutputStream()
    val exitCode = ToolProvider.getSystemJavaCompiler().run(
        null, output, output, "--release", "17", "-parameters", "-proc:none", "-cp", classPath, "-d", classes.toString(), source.toString(),
    )
    return if (exitCode == 0) "" else output.toString()
}

/** Returns the errors, or an empty string. */
fun compileKotlin(source: Path, classPath: String, classes: Path): String {
    val result = execute(
        listOf(
            System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp", classPath(kotlinCompiler, kotlinLibraries),
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-java-parameters", "-jvm-target", "17",
            "-cp", classPath, "-d", classes.toString(), source.toString(),
        ),
        source.resolveSibling("compiler.txt"),
    )
    return if (result.exitCode == 0) "" else result.output
}

data class Result(val exitCode: Int, val output: String)

fun execute(command: List<String>, log: Path): Result {
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(2, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 2 minutes: $command")
    }
    return Result(process.exitValue(), log.readText())
}

fun classPath(vararg jars: List<Jar>): String = jars.flatMap { it }.joinToString(File.pathSeparator) { it.file.toString() }

fun jar(minor: String): Path = versions.getValue(minor).file

fun download(jar: Jar): String {
    val target = jar.file
    if (!Files.exists(target)) {
        val part = Files.createTempFile(cache, "download", ".part")
        jar.uri.toURL().openStream().use { Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING) }
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target))
    if (HexFormat.of().formatHex(digest) != jar.sha256) {
        Files.delete(target)
        throw IllegalStateException("Wrong SHA-256 for $target")
    }
    return ""
}

Files.createDirectories(cache)
val errors = mutableListOf<String>()
Executors.newFixedThreadPool(4).use { pool ->
    val downloads = (versions.values + kotlinLibraries + kotlinCompiler).map { Callable { download(it) } }
    pool.invokeAll(downloads).forEach { it.get() }
    val tasks = features() + examples()
    for (result in pool.invokeAll(tasks)) if (result.get().isNotEmpty()) errors += result.get()
}
errors.forEach(System.err::println)
println("${versions.size} JUnit versions, ${checks.get()} checks, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
