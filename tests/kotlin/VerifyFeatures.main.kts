#!/usr/bin/env kotlin
/*
 * Checks the kotlin plugin against the compiler. Run from the repository root with JDK 17 to 24:
 * kotlin tests/kotlin/VerifyFeatures.main.kts
 *
 * No single compiler supports all language versions, so this downloads three from Maven Central (about 200 MB, kept in
 * the temp directory) and checks their SHA-256. Kotlin 1.9 does not run on JDK 25.
 *
 * - Every probe compiles with exactly the language versions it claims, from 1.4 to 2.5.
 * - Every row in features.md has a probe, and its "since" version matches.
 * - Every experimental feature fails without its flag and compiles with it.
 * - Every Kotlin block in the skills that starts with "// kotlin: N" compiles from that version on.
 */

import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/kotlin/skills")
val central = "https://repo1.maven.org/maven2/"
val versions = listOf("1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "2.0", "2.1", "2.2", "2.3", "2.4", "2.5")
val forever = Int.MAX_VALUE

data class Jar(val path: String, val sha256: String)

/** [jars] starts with the compiler and the standard library. */
data class Compiler(val languageVersions: List<String>, val jars: List<Jar>)

fun kotlinJar(artifact: String, version: String, sha256: String): Jar {
    val name = "kotlin-$artifact"
    return Jar("org/jetbrains/kotlin/$name/$version/$name-$version.jar", sha256)
}

val reflect = kotlinJar("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203")
val coroutines = Jar(
    "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar",
    "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5",
)
val trove = Jar("org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar", "c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d")
val annotations = Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478")

val compilers = listOf(
    Compiler(
        listOf("1.4", "1.5", "1.6", "1.7", "1.8", "1.9"),
        listOf(
            kotlinJar("compiler-embeddable", "1.9.25", "e39ee0b62f0ad79fd45e84334f34aaee99c7291f591ddf68e2cdcdd09b73a472"),
            kotlinJar("stdlib", "1.9.25", "f9cdcdbff1f5de85380ae526977e683726c2aa42db1ed6e6e50ae89e496e95fd"),
            kotlinJar("script-runtime", "1.9.25", "9933edd6677b6aac46d1b5effda1adee9063fbb04c746e78b403398158abaf47"),
            reflect, coroutines, annotations, trove,
        ),
    ),
    Compiler(
        listOf("2.0", "2.1", "2.2"),
        listOf(
            kotlinJar("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
            kotlinJar("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
            kotlinJar("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
            reflect, coroutines, annotations,
        ),
    ),
    Compiler(
        listOf("2.3", "2.4", "2.5"),
        listOf(
            kotlinJar("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
            kotlinJar("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
            kotlinJar("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
            reflect, coroutines, annotations,
        ),
    ),
)

/**
 * Compiles from version index [since] up to, not including, [until]. [row] is text from the features.md row, or null.
 * [flag] is set for experimental features.
 */
data class Probe(val row: String?, val since: Int, val until: Int, val flag: String?, val source: String)

fun index(version: String): Int {
    val index = versions.indexOf(version)
    require(index >= 0) { "Unknown Kotlin version $version" }
    return index
}

fun since(version: String, row: String?, source: String) = Probe(row, index(version), forever, null, source)

fun experimental(row: String, flag: String, source: String) = Probe(row, forever, forever, flag, source)

/** Used in the upgrade guides: compiles from [first] and is an error from [errorSince]. */
fun removed(first: String, errorSince: String, source: String) = Probe(null, index(first), index(errorSince), null, source)

val declaredProbes = listOf(
    // Language
    since("1.4", "Trailing commas", "fun f(a: Int,) = listOf(1, 2,)\nfun interface A { fun a(): Int }\nval x = A { 1 }"),
    since("1.5", "Sealed interfaces", "sealed interface S\nclass A : S"),
    since("1.5", "value class`", "@JvmInline value class V(val s: String)"),
    since("1.5", "`@JvmRecord`", "@JvmRecord data class R(val a: Int)"),
    since("1.6", "annotation instances", "annotation class An(val a: Int)\nval x = An(1)"),
    since("1.7", "`T & Any`", "fun <T> f(t: T & Any): T & Any = t"),
    since("1.7", "inferred type arguments", "inline fun <reified K, T> f(t: T): K? = null\nval x = f<String, _>(1)"),
    since("1.8", "Generic value classes", "@JvmInline value class V<T>(val s: T)"),
    since("1.9", "`..<`", "val x = 1..<3"),
    since("1.9", "`data object`", "data object D"),
    since("1.9", "`entries` on enums", "enum class E { A }\nval x = E.entries"),
    since("2.0", "Smart casts", "interface S { fun s() }\ninterface A : S\ninterface B : S\nfun f(a: Any) { if (a is A || a is B) a.s() }"),
    since("2.0", "through a local `val`", "fun f(a: Any) { val b = a is String\n if (b) println(a.length) }"),
    since("2.2", "Guards in `when`", "fun f(a: Any) = when (a) { is String if a.isEmpty() -> 1 else -> 2 }"),
    since("2.2", "`break` and `continue`", "fun f() { for (i in 1..3) { i.let { if (it == 2) break } } }"),
    since("2.2", "`\$\$\"...\"`", "val x = \$\$\"a \$b \$\${1 + 1}\""),
    since("2.3", "Type aliases inside", "class C { typealias A = String }"),
    since("2.3", "`return` in an expression body", "fun f(a: String?): Int = a?.length ?: return 0"),
    since("2.3", "earlier checks", "enum class E { A, B }\nfun f(e: E): Int { if (e == E.A) return 1\n return when (e) { E.B -> 2 } }"),
    since("2.4", "Context parameters", "class C\ncontext(c: C) fun f() {}"),
    since("2.4", "`@all:`", "annotation class An\nclass C(@all:An val a: Int)"),
    since("2.4", "Explicit backing fields", "class C { val a: List<Int>\n field = mutableListOf<Int>() }"),
    since("2.4", "Reified type in `catch`", "inline fun <reified E : Throwable> f() { try {} catch (e: E) {} }"),
    since("2.5", "Destructuring by name", "data class U(val id: Int, val name: String)\nfun f(user: U) { (val id, val name) = user }"),
    since("2.5", "`@IntroducedAt`", "fun f(a: Int, @IntroducedAt(\"2\") b: Int = 1) = a"),

    // Standard library
    since(
        "1.4", "`sumOf`",
        "val l = listOf(1)\nval a = l.sumOf { it }\nval b = l.maxOrNull()\nval c = l.maxOf { it }\nval d = l.maxByOrNull { it }\n" +
            "val e = l.randomOrNull()\nval f = l.runningFold(0) { a, b -> a + b }\nval g = ArrayDeque<Int>()",
    ),
    since("1.5", "`firstNotNullOf`", "val x = listOf(1).firstNotNullOf { it }\nval y = listOf(1).firstNotNullOfOrNull { it }"),
    since("1.5", "`lowercase`", "val x = \"a\".uppercase().lowercase().replaceFirstChar { it.uppercase() }"),
    since("1.5", "`Char.code`", "val x = '1'.digitToInt() + '1'.code"),
    since("1.5", "`toBooleanStrict`", "val x = \"true\".toBooleanStrict()"),
    since("1.5", "`mod`", "val x = (-1).mod(3) + (-1).floorDiv(3)"),
    since("1.5", "`kotlin.io.path`", "import kotlin.io.path.*\nval x = (Path(\"a\") / \"b\").readText()"),
    since("1.6", "`buildList`", "val x = buildList { add(1) }\nval y = buildSet { add(1) }\nval z = buildMap { put(1, 2) }"),
    since("1.6", "`5.seconds`", "import kotlin.time.Duration\nimport kotlin.time.Duration.Companion.seconds\nval x: Duration = 5.seconds"),
    since("1.6", "`readln`", "val x = readln()\nval y = readlnOrNull()"),
    since("1.6", "`typeOf<T>()`", "import kotlin.reflect.typeOf\nval x = typeOf<Int>()\nval y = Regex(\"a\").splitToSequence(\"a\")"),
    since("1.7", "`max()`, `min()`", "val x: Int = listOf(1).max() + listOf(1).min()"),
    since("1.7", "`Regex.matchAt`", "val x = Regex(\"a\").matchAt(\"a\", 0)\nval y = DeepRecursiveFunction<Int, Int> { it }"),
    since(
        "1.8", "`Optional.getOrNull()`",
        "import kotlin.jvm.optionals.*\nval x = java.util.Optional.of(1).getOrNull()\nval y = java.util.Optional.of(1).getOrElse { 2 }",
    ),
    since("1.9", "`measureTime`", "import kotlin.time.*\nval x = measureTime {}\nval y = TimeSource.Monotonic.markNow()"),
    since("1.9", "`Path.createParentDirectories`", "import kotlin.io.path.*\nval x = Path(\"a\").createParentDirectories()"),
    since("2.0", "`enumEntries<T>()`", "import kotlin.enums.enumEntries\nenum class E { A }\nval x = enumEntries<E>()"),
    since("2.1", "`Path.walk`", "import kotlin.io.path.*\nval x = Path(\"a\").walk()"),
    since("2.2", "`Base64`", "import kotlin.io.encoding.Base64\nval x = Base64.encode(byteArrayOf())\nval y = byteArrayOf().toHexString().hexToByteArray()"),
    since("2.3", "`kotlin.time.Clock`", "import kotlin.time.*\nval x: Instant = Clock.System.now()"),
    since("2.4", "`kotlin.uuid.Uuid`", "import kotlin.uuid.Uuid\nval x = Uuid.random()\nval y = Uuid.parse(\"\")"),
    since("2.4", "`isSorted`", "val x = listOf(1).isSorted()"),
    since("2.5", "`Uuid.generateV4`", "import kotlin.uuid.Uuid\nval x = Uuid.generateV4()\nval y = Uuid.generateV7()"),

    // Experimental
    experimental("Collection literals", "-Xcollection-literals", "val x: List<Int> = [1, 2]"),
    experimental("without their prefix", "-Xcontext-sensitive-resolution", "enum class E { A, B }\nfun f(e: E) = when (e) { A -> 1\n B -> 2 }"),
    experimental("Companion blocks", "-Xcompanion-blocks-and-extensions", "class C { companion { val a = 1 } }\ncompanion fun C.b() = 1"),
    experimental("more than one property", "-Xfull-value-classes", "value class C(val a: Int, val b: Int)"),
    experimental(
        "Explicit context arguments", "-Xexplicit-context-arguments",
        "interface Log\ncontext(log: Log) fun save() {}\nfun f(audit: Log) = save(log = audit)",
    ),
    experimental(
        "Own contracts", "kotlin.contracts.ExperimentalContracts",
        "import kotlin.contracts.*\nfun f(a: Any?) { contract { returns() implies (a != null) }\n requireNotNull(a) }",
    ),
    experimental("`kotlin.concurrent.atomics`", "kotlin.concurrent.atomics.ExperimentalAtomicApi", "import kotlin.concurrent.atomics.AtomicInt\nval x = AtomicInt(1)"),
    experimental("`allDistinct`", "kotlin.ExperimentalStdlibApi", "val x = listOf(1).allDistinct()\nval y = listOf(1).allEqual()"),
    experimental(
        "`getOrElseIfMissing`", "kotlin.ExperimentalStdlibApi",
        "val x = mapOf(1 to 2).getOrElseIfMissing(1) { 3 }\nval y = mutableMapOf(1 to 2).getOrPutIfMissing(1) { 3 }",
    ),
    experimental(
        "`Path.copyToRecursively`", "kotlin.io.path.ExperimentalPathApi",
        "import kotlin.io.path.*\nfun f() { Path(\"a\").copyToRecursively(Path(\"b\"), followLinks = false, overwrite = false)\n Path(\"a\").deleteRecursively() }",
    ),

    // Used in features.md and the upgrade guides
    removed("1.4", "1.5", "val x = 1.0.toByte()"),
    Probe("Missing `when` branch", index("1.4"), index("1.7"), null, "sealed class S { object A : S()\n object B : S() }\nfun f(s: S) { when (s) { S.A -> {} } }"),
    removed("1.4", "1.7", "fun f(s: String) { val x: Int = s?.length }"),
    removed("1.4", "1.8", "class C { @Synchronized suspend fun f() {} }"),
    removed("1.4", "1.8", "fun f(a: Int?) { a ?: if (true) println() }"),
    removed("1.4", "1.9", "enum class E { A }\nval x = E.A.declaringClass"),
    removed("1.4", "2.0", "open class C { open val a: Int\n init { a = 1 } }"),
    removed("1.4", "2.1", "val x = \"A\".toLowerCase()"),
    removed("1.4", "2.1", "val x = StringBuilder().appendln(\"a\")"),
    removed("1.4", "2.3", "val x = createTempFile()"),
    removed("1.4", "2.3", "val x = (97 as Number).toChar()"),
    removed("1.4", "2.3", "val x = \"abc\".subSequence(start = 0, end = 1)"),
    removed("2.0", "2.4", "fun f(a: String) = a is Int"),
    removed("1.4", "2.5", "val x = StringBuilder().append(obj = \"a\")"),
)

fun download(jar: Jar, cache: Path): Path {
    val file = cache.resolve(jar.path.substringAfterLast('/'))
    if (!Files.exists(file)) {
        val part = Files.createTempFile(cache, "download", ".part")
        URI.create(central + jar.path).toURL().openStream().use { Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING) }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
    }
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    if (digest != jar.sha256) throw IOException("Wrong SHA-256 for $file: $digest")
    return file
}

val compilerError = Regex("""P(\d+)\.kt:\d+:\d+: error: (.*)""")

/** Returns the first error of each probe that does not compile. */
fun compile(jars: List<Path>, version: String, flags: List<String>, sources: Map<Int, Path>, out: Path): Map<Int, String> {
    val errors = TreeMap<Int, String>()
    // One broken file can hide errors in others, so repeat with the remaining files until nothing fails.
    while (true) {
        val command = mutableListOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", jars.joinToString(File.pathSeparator),
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-cp", jars[1].toString(),
            "-language-version", version, "-api-version", version, "-jvm-target", "17", "-d", out.toString(),
        )
        command += flags
        sources.forEach { (id, file) -> if (id !in errors) command += file.toString() }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = String(process.inputStream.readAllBytes())
        if (process.waitFor() == 0) return errors
        val before = errors.size
        compilerError.findAll(output).forEach { errors.putIfAbsent(it.groupValues[1].toInt(), it.groupValues[2]) }
        check(errors.size != before) { "Compiler failed for $version:\n" + output.take(2000) }
    }
}

fun write(dir: Path, id: Int, source: String): Path = dir.resolve("P$id.kt").also { it.writeText("package p$id\n$source\n") }

val jdk = Runtime.version().feature()
if (jdk < 17 || jdk > 24) {
    System.err.println("Run this with JDK 17 to 24, not $jdk. Kotlin 2.5 needs 17 or newer, Kotlin 1.9 fails on 25.")
    exitProcess(2)
}
val probes = declaredProbes.toMutableList()
val names = HashMap<Int, String>()
val block = Regex("```kotlin\\n(// kotlin: (\\S+)\\n.*?)```", RegexOption.DOT_MATCHES_ALL)
var blocks = 0
Files.walk(skills).use { files ->
    for (file in files.filter { it.toString().endsWith(".md") }.sorted().toList()) {
        for (match in block.findAll(file.readText())) {
            names[probes.size] = "${skills.relativize(file)}, block ${++blocks}"
            probes += since(match.groupValues[2], null, match.groupValues[1])
        }
    }
}

val cache: Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"))
val work: Path = Files.createTempDirectory("kotlin-probes")
val sources = TreeMap<Int, Path>()
for (id in probes.indices) sources[id] = write(work, id, probes[id].source)

val problems = mutableListOf<String>()
val pool = Executors.newFixedThreadPool(maxOf(1, minOf(4, Runtime.getRuntime().availableProcessors() / 2)))
try {
    val tasks = mutableListOf<Callable<Map<Int, String>>>()
    var newest = listOf<Path>()
    for (compiler in compilers) {
        val jars = compiler.jars.map { download(it, cache) }
        for (version in compiler.languageVersions) {
            tasks += Callable { compile(jars, version, listOf(), sources, work.resolve("out-$version")) }
        }
        newest = jars
    }
    val flags = probes.mapNotNull { it.flag }.distinct().map { if (it.startsWith("-X")) it else "-opt-in=$it" }
    val experimentalSources = TreeMap(sources).apply { keys.removeIf { probes[it].flag == null } }
    val jars = newest
    tasks += Callable { compile(jars, versions.last(), flags, experimentalSources, work.resolve("out-experimental")) }

    val results = pool.invokeAll(tasks).map { it.get() }
    for (id in probes.indices) {
        val probe = probes[id]
        val name = names.getOrDefault(id, probe.source.replace('\n', ' '))
        for (v in versions.indices) {
            val error = results[v][id]
            val expected = v >= probe.since && v < probe.until
            if (expected && error != null) problems += "Kotlin ${versions[v]} should compile: $name\n    $error"
            // A block may compile with older versions too; its marker is only a promise for newer ones.
            if (!expected && error == null && id !in names) problems += "Kotlin ${versions[v]} should not compile: $name"
        }
        val error = results[versions.size][id]
        if (error != null) problems += "Should compile with its flag: $name\n    $error"
    }
} finally {
    pool.shutdownNow()
}

val rows = skills.resolve("kotlin-code/references/features.md").readLines().filter { it.startsWith("| ") && "|---" !in it }
val covered = mutableListOf<String>()
for (probe in declaredProbes) {
    if (probe.row == null) continue
    val found = rows.filter { probe.row in it.split(" | ")[0] }
    // The probe for "missing branch is an error" compiles until that version, all others from it.
    val version = if (probe.until == forever) probe.since else probe.until
    val cell = if (probe.flag == null) versions[version] else "`${probe.flag}`"
    if (found.size != 1) {
        problems += "${found.size} rows in features.md contain: ${probe.row}"
    } else if (found[0].split(" | ")[1].replace(" |", "") != cell) {
        problems += "features.md should say $cell: ${found[0]}"
    }
    covered += found
}
rows.filter { it !in covered && !it.matches(Regex("""\| (Feature|API) \|.*""")) }.forEach { problems += "No probe for this row: $it" }

problems.forEach(::println)
println("${probes.size} probes ($blocks from the skills), ${versions.size} language versions, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
