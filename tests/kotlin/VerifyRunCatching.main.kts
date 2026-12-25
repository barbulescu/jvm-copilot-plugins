#!/usr/bin/env kotlin
/*
 * Checks run-catching.md of the kotlin plugin at runtime. Run from the repository root with JDK 17 or newer:
 * kotlin tests/kotlin/VerifyRunCatching.main.kts
 *
 * It compiles a probe for each row with Kotlin 2.5 and runs it with kotlinx.coroutines: a cancelled coroutine, a task
 * stopped with shutdownNow, OutOfMemoryError and StackOverflowError, map and getOrNull, each with the fix of the table where
 * it has one. It compiles an unused runCatching with Kotlin 2.2 and 2.5 for the warning. The compilers and libraries come
 * from Maven Central with their SHA-256 and are kept in $TMPDIR/verify-kotlin-features, shared with VerifyFeatures.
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

val table: Path = Path.of("plugins/kotlin/skills/kotlin-code/references/run-catching.md")
val central = "https://repo1.maven.org/maven2/"
val problems = mutableListOf<String>()
var checks = 0

data class Jar(val path: String, val sha256: String)

fun kotlinJar(artifact: String, version: String, sha256: String) = Jar("org/jetbrains/kotlin/kotlin-$artifact/$version/kotlin-$artifact-$version.jar", sha256)

// The same jars as VerifyFeatures, plus the coroutines the probes run with.
val reflect = kotlinJar("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203")
val compilerCoroutines = Jar("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5")
val annotations = Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478")
val coroutines = Jar("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.11.0/kotlinx-coroutines-core-jvm-1.11.0.jar", "d1d75aa01dffbb4d1c520e67e4c4e7f5f6174718e7cb4632412503f2f0e604fa")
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

val probes = """
package probe

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*

fun cancelled(mode: String): String = runBlocking {
    val steps = AtomicInteger()
    val job = launch(Dispatchers.Default) {
        repeat(5) {
            when (mode) {
                "plain" -> delay(200)
                "runCatching" -> runCatching { delay(200) }.getOrNull()
                else -> runCatching { delay(200) }.onFailure { if (it is CancellationException) throw it }
            }
            steps.incrementAndGet()
        }
    }
    delay(300)
    job.cancelAndJoin()
    "steps=" + steps.get()
}

fun interrupted(mode: String): String {
    val pool = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
    pool.submit {
        while (!Thread.currentThread().isInterrupted) {
            if (mode == "runCatching") {
                runCatching { Thread.sleep(50) }.getOrNull()
            } else {
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }
    Thread.sleep(200)
    pool.shutdownNow()
    return "stopped=" + pool.awaitTermination(1, TimeUnit.SECONDS)
}

fun deep(n: Int): Int = deep(n + 1) + 1

fun main() {
    for (mode in listOf("plain", "runCatching", "rethrow")) println("PROBE cancel-" + mode + " " + cancelled(mode))
    for (mode in listOf("runCatching", "restore")) println("PROBE interrupt-" + mode + " " + interrupted(mode))
    println("PROBE oom " + runCatching { ByteArray(Int.MAX_VALUE) }.exceptionOrNull())
    println("PROBE stack " + runCatching { deep(0) }.exceptionOrNull())
    println("PROBE map " + runCatching { runCatching { "7" }.map { it.toInt() / 0 } }.exceptionOrNull())
    println("PROBE map-catching " + runCatching { "7" }.mapCatching { it.toInt() / 0 })
    println("PROBE get-or-null " + runCatching<String> { throw IOException("disk full") }.getOrNull())
}
""".trimStart()

val unused = "package unused\n\nfun f() {\n    runCatching { error(\"x\") }\n}\n"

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

/** Compiles [source] with the Kotlin [version] and the [classpath]. */
fun compile(version: String, source: Path, out: Path, classpath: List<Path>): Result {
    val jars = compilers.getValue(version).map { download(it, cache) } + listOf(reflect, compilerCoroutines, annotations).map { download(it, cache) }
    return run(listOf(
        java(), "-cp", jars.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-cp", (listOf(jars[1]) + classpath).joinToString(File.pathSeparator), "-jvm-target", "17", "-d", out.toString(), source.toString(),
    ))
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
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "run-catching.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

if (Runtime.version().feature() < 17) {
    System.err.println("Run this with JDK 17 or newer.")
    exitProcess(2)
}
val cache: Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"))
val work: Path = Files.createTempDirectory("kotlin-run-catching")
val text = table.readText().replace(Regex("\\s+"), " ")
val runtime = listOf(download(compilers.getValue("2.5")[1], cache), download(coroutines, cache))

val source = work.resolve("Probes.kt").also { it.writeText(probes) }
val compiled = compile("2.5", source, work.resolve("out"), runtime)
check(compiled.exit == 0, "The probes should compile with Kotlin 2.5: ${compiled.output.takeLast(2000)}")
val output = run(listOf(java(), "-cp", (listOf(work.resolve("out")) + runtime).joinToString(File.pathSeparator), "probe.ProbesKt")).output
val seen = Regex("^PROBE (\\S+) (.*)$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

check(seen["cancel-plain"] == "steps=1" && seen["cancel-runCatching"] == "steps=5" && seen["cancel-rethrow"] == "steps=1", "A cancelled coroutine should run on with runCatching only: $seen")
check("5 of 5 steps instead of 1" in text && "`.onFailure { if (it is CancellationException) throw it }`" in text, "run-catching.md should give the steps and the rethrow")
testedOn("| `runCatching` around a suspend call", "Kotlin 2.5")
check(seen["interrupt-runCatching"] == "stopped=false" && seen["interrupt-restore"] == "stopped=true", "shutdownNow should stop the task only when the interrupt is kept: $seen")
check("`catch (e: InterruptedException) { Thread.currentThread().interrupt() }`" in text, "run-catching.md should show how to keep the interrupt")
testedOn("| `runCatching` around `Thread.sleep`", "Kotlin 2.5")
check(seen["oom"] == "java.lang.OutOfMemoryError: Requested array size exceeds VM limit" && seen["stack"] == "java.lang.StackOverflowError", "runCatching should return errors as failures: ${seen["oom"]}, ${seen["stack"]}")
testedOn("| `runCatching` around code that can run out of memory or stack", "Kotlin 2.5")
check(seen["map"] == "java.lang.ArithmeticException: / by zero" && seen["map-catching"] == "Failure(java.lang.ArithmeticException: / by zero)" && "`ArithmeticException: / by zero`" in text, "map should let the exception out, mapCatching not: ${seen["map"]}, ${seen["map-catching"]}")
testedOn("| `runCatching { ... }.map { ... }`", "Kotlin 2.5")
check(seen["get-or-null"] == "null" && "disk full" !in output, "getOrNull should return null and leave no trace: ${seen["get-or-null"]}")
testedOn("| `runCatching { ... }.getOrNull()`", "Kotlin 2.5")

val unusedSource = work.resolve("Unused.kt").also { it.writeText(unused) }
val warning = "warning: unused return value of 'runCatching'."
val newer = compile("2.5", unusedSource, work.resolve("unused-2.5"), emptyList())
val older = compile("2.2", unusedSource, work.resolve("unused-2.2"), emptyList())
check(newer.exit == 0 && warning in newer.output && older.exit == 0 && "warning: unused" !in older.output, "Kotlin 2.5 should warn about an unused runCatching and 2.2 not: ${newer.output.takeLast(500)} / ${older.output.takeLast(500)}")
check("`${warning.removePrefix("warning: ")}`" in text, "run-catching.md should quote the warning")
testedOn("| A `runCatching` whose result is not used", "Kotlin 2.2", "Kotlin 2.5")

compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
