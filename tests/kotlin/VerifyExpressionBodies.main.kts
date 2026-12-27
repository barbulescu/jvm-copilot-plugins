#!/usr/bin/env kotlin
/*
 * Checks expression-bodies.md of the kotlin plugin. Run from the repository root with JDK 17 or newer:
 * kotlin tests/kotlin/VerifyExpressionBodies.main.kts
 *
 * It compiles a probe for each trap with Kotlin 2.2 and 2.5 and runs it: a lambda returned instead of called, a mutable
 * list and a platform type that leak through an inferred return type, and a side effect whose result becomes the return
 * type. It compiles the fix of each row, the callers that the fix stops, and the inferred types with -Xexplicit-api=strict.
 * The examples of the page are compiled by VerifyFeatures, from their "// kotlin:" line on. The compilers come from Maven
 * Central with their SHA-256 and are kept in $TMPDIR/verify-kotlin-features, shared with VerifyFeatures.
 */

import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val table: Path = Path.of("plugins/kotlin/skills/kotlin-code/references/expression-bodies.md")
val skillFile: Path = Path.of("plugins/kotlin/skills/kotlin-code/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val problems = mutableListOf<String>()
var checks = 0

data class Jar(val path: String, val sha256: String)

fun kotlinJar(artifact: String, version: String, sha256: String) = Jar("org/jetbrains/kotlin/kotlin-$artifact/$version/kotlin-$artifact-$version.jar", sha256)

// The same jars as VerifyRunCatching.
val reflect = kotlinJar("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203")
val compilerCoroutines = Jar("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5")
val annotations = Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478")
val compilers = mapOf(
    "2.2" to listOf(
        kotlinJar("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
        kotlinJar("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
        kotlinJar("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
    ),
    "2.5" to listOf(
        kotlinJar("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
        kotlinJar("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
        kotlinJar("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
    ),
)
val versions = compilers.keys.toList()

/** Each trap as the page writes it, and the fix of its row next to it. */
val probes = """
package probe

var calls = 0

fun process() {
    calls++
}

fun handler() = { process() }

fun handlerFixed() {
    process()
}

fun ids() = mutableListOf(1L)

fun home() = System.getenv("VERIFY_EXPRESSION_BODIES_UNSET")

val orders = mutableListOf<String>()

fun save(order: String) = orders.add(order)

fun saveFixed(order: String) {
    orders.add(order)
}

fun returnType(name: String) = Class.forName("probe.ProbesKt").getMethod(name, String::class.java).returnType.name

fun main() {
    handler()
    println("PROBE lambda-called " + calls)
    handler()()
    println("PROBE lambda-invoked " + calls)
    handlerFixed()
    println("PROBE fixed-called " + calls)
    ids().add(2L)
    println("PROBE ids " + ids().size)
    println("PROBE platform " + try { home().length.toString() } catch (e: NullPointerException) { "NullPointerException" })
    println("PROBE save " + returnType("save"))
    println("PROBE save-fixed " + returnType("saveFixed"))
}
""".trimStart()

/** Callers that the fix of a row stops, each in its own file. */
val stopped = mapOf(
    "ids" to "package fixed\n\nfun ids(): List<Long> = listOf(1L)\n\nfun use() = ids().add(2L)\n",
    "home" to "package fixed\n\nfun home(): String? = System.getenv(\"VERIFY_EXPRESSION_BODIES_UNSET\")\n\nfun use() = home().length\n",
)

/** Public functions with an inferred and with a declared return type, for -Xexplicit-api=strict. */
val explicitInferred = "package api\n\npublic fun ids() = mutableListOf(1L)\n\npublic fun home() = System.getenv(\"VERIFY_EXPRESSION_BODIES_UNSET\")\n"
val explicitDeclared = "package api\n\npublic fun ids(): List<Long> = listOf(1L)\n\npublic fun home(): String? = System.getenv(\"VERIFY_EXPRESSION_BODIES_UNSET\")\n"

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

data class Result(val exit: Int, val output: String)

fun run(command: List<String>): Result {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = String(process.inputStream.readAllBytes())
    if (!process.waitFor(5, TimeUnit.MINUTES)) process.destroyForcibly()
    return Result(process.exitValue(), output)
}

fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

/** Compiles [source] with the Kotlin [version] and the [extra] arguments. */
fun compile(version: String, source: Path, out: Path, vararg extra: String): Result {
    val jars = compilers.getValue(version).map { download(it, cache) } + listOf(reflect, compilerCoroutines, annotations).map { download(it, cache) }
    return run(listOf(
        java(), "-cp", jars.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-cp", jars[1].toString(), "-jvm-target", "17", "-d", out.toString(),
    ) + extra + source.toString())
}

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = table.readText().lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the row: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "expression-bodies.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

if (Runtime.version().feature() < 17) {
    System.err.println("Run this with JDK 17 or newer.")
    exitProcess(2)
}
val cache: Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"))
val work: Path = Files.createTempDirectory("kotlin-expression-bodies")
val text = table.readText().replace(Regex("\\s+"), " ")

val explicitMessage = "return type must be specified in explicit API mode."
for (version in versions) {
    val where = "Kotlin $version"
    val dir = Files.createDirectories(work.resolve(version))
    val source = dir.resolve("Probes.kt").also { it.writeText(probes) }
    val compiled = compile(version, source, dir.resolve("out"))
    check(compiled.exit == 0, "$where should compile the traps: ${compiled.output.takeLast(2000)}")
    val warnings = compiled.output.lines().filter { "Probes.kt:" in it && "warning:" in it }
    check(warnings.isEmpty(), "$where should not warn about the traps: $warnings")
    val runtime = download(compilers.getValue(version)[1], cache)
    val output = run(listOf(java(), "-cp", listOf(dir.resolve("out"), runtime).joinToString(File.pathSeparator), "probe.ProbesKt")).output
    val seen = Regex("^PROBE (\\S+) (.*)$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

    check(seen["lambda-called"] == "0" && seen["lambda-invoked"] == "1" && seen["fixed-called"] == "2", "$where: handler() should return the lambda without calling it, the block body call it: $seen")
    testedOn("| `fun handler() = { process() }`", where)

    val ids = compile(version, dir.resolve("Ids.kt").also { it.writeText(stopped.getValue("ids")) }, dir.resolve("ids"))
    check(seen["ids"] == "1" && ids.exit != 0 && "error: unresolved reference 'add'" in ids.output, "$where: ids().add should compile with the inferred type and not with List<Long>: ${ids.output.takeLast(500)}")
    testedOn("| `fun ids() = mutableListOf(1L)`", where)

    val home = compile(version, dir.resolve("Home.kt").also { it.writeText(stopped.getValue("home")) }, dir.resolve("home"))
    check(seen["platform"] == "NullPointerException" && home.exit != 0 && "String?" in home.output, "$where: home().length should throw with the platform type and not compile with String?: ${seen["platform"]} ${home.output.takeLast(500)}")
    testedOn("| `fun home() = System.getenv(\"HOME\")`", where)

    check(seen["save"] == "boolean" && seen["save-fixed"] == "void", "$where: save should return boolean with =, void with a block: $seen")
    testedOn("| `fun save(order: Order) = orders.add(order)`", where)

    val inferred = compile(version, dir.resolve("Inferred.kt").also { it.writeText(explicitInferred) }, dir.resolve("inferred"), "-Xexplicit-api=strict")
    val declared = compile(version, dir.resolve("Declared.kt").also { it.writeText(explicitDeclared) }, dir.resolve("declared"), "-Xexplicit-api=strict")
    check(inferred.exit != 0 && inferred.output.split(explicitMessage).size == 3 && declared.exit == 0, "$where: explicit API mode should stop both inferred types and accept the declared ones: ${inferred.output.takeLast(800)} ${declared.output.takeLast(300)}")
}

check("`unresolved reference 'add'`" in text && "Callers then need `?.` or `!!`" in text && "It returns `Boolean`" in text, "expression-bodies.md should name what the fixes stop and what save returns")
check("`$explicitMessage`" in text && "`-Xexplicit-api=strict`" in text, "expression-bodies.md should quote the explicit API error")
check(Regex("```kotlin\n// kotlin: 1\\.4\n").containsMatchIn(table.readText()), "The example should start with // kotlin: 1.4, so that VerifyFeatures compiles it")
check("references/expression-bodies.md" in skillFile.readText(), "SKILL.md should name expression-bodies.md")

compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
