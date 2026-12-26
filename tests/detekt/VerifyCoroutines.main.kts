#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the detekt plugin against detekt itself. Run from the repository root with JDK 21 or newer:
 * kotlin tests/detekt/VerifyCoroutines.main.kts
 *
 * It downloads detekt 2 and the libraries the code needs from Maven Central (kept in the temp directory, shared with
 * VerifyConfig) and checks the SHA-256.
 *
 * - The table of rules is complete: the same rules as the coroutines rule set of detekt, each with its default and whether
 *   it needs types.
 * - With each rule on, each one reports the line of code that breaks it, in full mode; in light mode only the rules that
 *   need no types report. Code that follows the rules gets no finding.
 * - With the default configuration, the rules that are on report in full mode, and none in light mode.
 * - The YAML block that starts with "# detekt: coroutines" reports what it switches on, and the two forbidden calls.
 */

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val page: Path = Path.of("plugins/detekt/skills/detekt-code/references/coroutines.md")
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-detekt")
val central = "https://repo1.maven.org/maven2/"
val java = System.getProperty("java.home") + "/bin/java"
val detekt2 = "dev/detekt/detekt-cli/2.0.0-alpha.8/detekt-cli-2.0.0-alpha.8-all"
val problems = mutableListOf<String>()
var checks = 0

/** File name without .jar to the SHA-256. */
val sha256: Map<String, String> = """
    ccd64e300167dea08270c51b67d5aee0cf1d5f89b1be9f03da8a9dfd4f7dcc4c detekt-cli-2.0.0-alpha.8-all
    6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7 kotlin-stdlib-2.5.0
    ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a kotlinx-coroutines-core-jvm-1.9.0
    68b87fa90db3dab1e794ff6078364087c07f87e5e4a4d0c8d3272a222ee8fe7e kotlinx-coroutines-test-jvm-1.9.0
""".trimIndent().lines().associate { it.split(" ").let { parts -> parts[1] to parts[0] } }

val testAnnotation = "package org.junit.jupiter.api\n\nannotation class Test\n"

/** Breaks each rule once; the comment at the end of a line names the rule that must report it. */
val broken = mapOf(
    "src/main/kotlin/com/acme/shop/Orders.kt" to $$"""
        package com.acme.shop

        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.GlobalScope
        import kotlinx.coroutines.delay
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.flowOf
        import kotlinx.coroutines.launch
        import kotlinx.coroutines.runBlocking
        import kotlinx.coroutines.withContext
        import kotlinx.coroutines.withTimeout

        class OrderFailed(val orderId: Long) : RuntimeException("Order $orderId failed") // MissingStackTraceRecoverable

        class Orders {
            fun fireAndForget() = GlobalScope.launch { delay(10) } // GlobalCoroutineUsage
            suspend fun load(): String = withContext(Dispatchers.IO) { "order" } // InjectDispatcher
            suspend fun direct(): String = withContext(Dispatchers.Unconfined) { load() } // InjectDispatcher
            suspend fun total(): Int = 42 // RedundantSuspendModifier
            suspend fun pause() {
                delay(10)
                Thread.sleep(10) // SleepInsteadOfDelay
            }
            fun prices(): Flow<Int> = flowOf(42)
            suspend fun pricesLater(): Flow<Int> { // SuspendFunWithFlowReturnType
                delay(10)
                return prices()
            }
            suspend fun CoroutineScope.refresh() { // SuspendFunWithCoroutineScopeReceiver
                launch { delay(10) }
            }
            suspend fun retry(): String = try {
                delay(10)
                "ok"
            } catch (e: Exception) { // SuspendFunSwallowedCancellation
                "failed"
            }
            suspend fun retryQuietly(): Unit? = runCatching { delay(10) }.getOrNull() // SuspendFunSwallowedCancellation
            suspend fun close() {
                try {
                    delay(10)
                } finally {
                    delay(10) // SuspendFunInFinallySection
                }
            }
            suspend fun fail(orderId: Long): Nothing {
                delay(1)
                throw OrderFailed(orderId)
            }
            fun blocking(): String = runBlocking { load() } // ForbiddenMethodCall/coroutines
            suspend fun timed(): String = withTimeout(100) { load() } // ForbiddenMethodCall/coroutines
        }
    """.trimIndent() + "\n",
    "src/test/kotlin/com/acme/shop/OrdersTest.kt" to """
        package com.acme.shop

        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.Job
        import kotlinx.coroutines.delay
        import kotlinx.coroutines.launch
        import org.junit.jupiter.api.Test

        class OrdersTest {
            private val scope = CoroutineScope(Job())

            @Test // CoroutineLaunchedInTestWithoutRunTest
            fun loads() {
                scope.launch { delay(1) }
            }
        }
    """.trimIndent() + "\n",
    "src/test/kotlin/org/junit/jupiter/api/Test.kt" to testAnnotation,
)

/** Follows each rule, and has the same functions. */
val clean = mapOf(
    "src/main/kotlin/com/acme/shop/Orders.kt" to $$"""
        package com.acme.shop

        import java.io.IOException
        import kotlinx.coroutines.CoroutineDispatcher
        import kotlinx.coroutines.NonCancellable
        import kotlinx.coroutines.coroutineScope
        import kotlinx.coroutines.delay
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.flowOf
        import kotlinx.coroutines.launch
        import kotlinx.coroutines.withContext
        import kotlinx.coroutines.withTimeoutOrNull

        class OrderFailed(message: String) : RuntimeException(message)

        class Orders(private val io: CoroutineDispatcher) {
            suspend fun load(): String = withContext(io) { "order" }
            fun total(): Int = 42
            suspend fun pause() {
                delay(10)
            }
            fun prices(): Flow<Int> = flowOf(42)
            suspend fun refresh() = coroutineScope {
                launch { delay(10) }
            }
            suspend fun retry(): String = try {
                delay(10)
                "ok"
            } catch (e: IOException) {
                "failed"
            }
            suspend fun close() {
                try {
                    delay(10)
                } finally {
                    withContext(NonCancellable) { delay(10) }
                }
            }
            suspend fun fail(orderId: Long): Nothing {
                delay(1)
                throw OrderFailed("Order $orderId failed")
            }
            suspend fun timed(): String? = withTimeoutOrNull(100) { load() }
        }
    """.trimIndent() + "\n",
    "src/test/kotlin/com/acme/shop/OrdersTest.kt" to """
        package com.acme.shop

        import kotlinx.coroutines.delay
        import kotlinx.coroutines.launch
        import kotlinx.coroutines.test.runTest
        import org.junit.jupiter.api.Test

        class OrdersTest {
            @Test
            fun loads() = runTest {
                launch { delay(1) }
            }
        }
    """.trimIndent() + "\n",
    "src/test/kotlin/org/junit/jupiter/api/Test.kt" to testAnnotation,
)

// detekt

data class Rule(val active: Boolean, val needsTypes: Boolean)

/** The coroutines rule set of the default configuration. A rule needs types if its class has the marker in its constant pool. */
fun coroutineRules(): Map<String, Rule> {
    val rules = LinkedHashMap<String, Rule>()
    ZipFile(download(detekt2).toFile()).use { zip ->
        val config = String(zip.getInputStream(zip.getEntry("default-detekt-config.yml")).readAllBytes())
        val section = config.substringAfter("\ncoroutines:\n").substringBefore("\n\n")
        for (match in Regex("^  (\\w+):\\R    active: (\\w+)", RegexOption.MULTILINE).findAll(section)) {
            val name = match.groupValues[1]
            val entry = zip.getEntry("dev/detekt/rules/coroutines/$name.class") ?: throw IllegalStateException("No class for $name")
            val types = String(zip.getInputStream(entry).readAllBytes(), Charsets.ISO_8859_1).contains("dev/detekt/api/RequiresAnalysisApi")
            rules[name] = Rule(match.groupValues[2] == "true", types)
        }
    }
    if (rules.size < 5) throw IllegalStateException("No coroutines rule set found")
    return rules
}

data class Finding(val file: String, val line: Int, val rule: String)

data class Result(val exitCode: Int, val output: String, val findings: Set<Finding>)

fun detekt(project: Path, config: String, mode: String): Result {
    val file = Files.createTempFile(cache, "coroutines", ".yml").also { it.writeText(config) }
    val classpath = listOf("org/jetbrains/kotlin/kotlin-stdlib/2.5.0/kotlin-stdlib-2.5.0", "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0", "org/jetbrains/kotlinx/kotlinx-coroutines-test-jvm/1.9.0/kotlinx-coroutines-test-jvm-1.9.0")
    val command = listOf(
        java, "-Xmx1g", "-jar", download(detekt2).toString(), "--input", project.toString(), "--config", file.toString(),
        "--build-upon-default-config", "--analysis-mode", mode, "--jvm-target", "17",
        "--classpath", classpath.joinToString(File.pathSeparator) { download(it).toString() },
    )
    val log = Files.createTempFile(cache, "log", ".txt")
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(5, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 5 minutes: $command", setOf())
    }
    val output = log.readText()
    val findings = Regex("^[ew]: \\S*/src/(\\S+):(\\d+):\\d+ .* \\[([\\w/]+)]\$", RegexOption.MULTILINE).findAll(output)
        .mapTo(TreeSet(compareBy<Finding>({ it.file }, { it.line }, { it.rule }))) { Finding("src/" + it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3]) }
    return Result(process.exitValue(), output, findings)
}

/** The lines of [code] that name a rule in a comment, for the [rules] given. */
fun expected(code: Map<String, String>, rules: Set<String>): Set<Finding> {
    val result = TreeSet(compareBy<Finding>({ it.file }, { it.line }, { it.rule }))
    for ((file, text) in code) {
        text.lines().forEachIndexed { index, line ->
            val rule = Regex("// ([\\w/]+)\$").find(line)?.groupValues?.get(1)
            if (rule != null && rule in rules) result += Finding(file, index + 1, rule)
        }
    }
    return result
}

/** Runs detekt and compares the findings of the coroutine rules and of the forbidden calls with what is expected. */
fun expect(name: String, project: Path, code: Map<String, String>, config: String, mode: String, rules: Set<String>, watched: Set<String>): Callable<String> = Callable {
    val result = detekt(project, config, mode)
    val seen = result.findings.filter { it.rule in watched }.toSet()
    val wanted = expected(code, rules)
    if (result.exitCode !in setOf(0, 2) || "compiler errors found" in result.output) {
        "$name: detekt did not run cleanly, exit code ${result.exitCode}:\n${result.output.takeLast(3000)}"
    } else if (seen != wanted) {
        "$name: expected ${wanted.sortedBy { it.line }}, but got ${seen.sortedBy { it.line }}"
    } else {
        ""
    }
}

fun project(name: String, code: Map<String, String>): Path {
    val project = Files.createTempDirectory(cache, name)
    for ((path, text) in code) Files.createDirectories(project.resolve(path).parent).resolve(project.resolve(path).fileName).writeText(text)
    return project
}

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

val downloadLock = Any()

fun download(path: String): Path = synchronized(downloadLock) {
    val name = path.substringAfterLast('/')
    val target = cache.resolve("$name.jar")
    if (!Files.exists(target)) {
        val part = Files.createTempFile(cache, "download", ".part")
        URI.create("$central$path.jar").toURL().openStream().use { Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING) }
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(part)))
        if (digest != sha256[name]) throw IllegalStateException("Wrong SHA-256 for $name: $digest")
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
    }
    target
}

Files.createDirectories(cache)
val text = page.readText()
val flat = text.replace(Regex("\\s+"), " ")
val rules = coroutineRules()

// The table of rules.
val table = text.substringAfter("## The rules").substringBefore("\n## ").lines().filter { it.startsWith("| `") }
    .associate { row -> row.split("|").map { it.trim() }.let { Regex("`(\\w+)`").find(it[1])!!.groupValues[1] to Rule(it[3] == "On", it[4] == "Yes") } }
check(table.keys == rules.keys, "The table should list the rules ${rules.keys.sorted()}, not ${table.keys.sorted()}")
for ((name, rule) in rules) check(table[name] == null || table[name] == rule, "$name should be ${if (rule.active) "On" else "Off"} and need types ${if (rule.needsTypes) "Yes" else "No"} in the table")
val light = rules.filterValues { !it.needsTypes }.keys
val onByDefault = rules.filterValues { it.active }.keys
check(light == setOf("GlobalCoroutineUsage") && "only `GlobalCoroutineUsage` works without types, and it is off by default" in flat && "GlobalCoroutineUsage" !in onByDefault, "Only GlobalCoroutineUsage should work without types: $light")
check(onByDefault.none { it in light } && "**The coroutine rules that are on by default all need types: `./gradlew check` runs none of them.**" in text, "The rules that are on by default should all need types: $onByDefault")
check("ten rules" in flat == (rules.size == 10), "The page should give the number of rules: ${rules.size}")
for (message in listOf("Dispatcher IO is used without dependency injection.")) check(message in flat, "The page should quote the finding: $message")

// The YAML block.
val yaml = Regex("```yaml\\R(# detekt: coroutines\\R.*?)```", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1) ?: throw IllegalStateException("No YAML block that starts with # detekt: coroutines")
val switchedOn = Regex("^  (\\w+):\\R    active: true", RegexOption.MULTILINE).findAll(yaml.substringBefore("\nstyle:")).mapTo(TreeSet()) { it.groupValues[1] }
check("MissingStackTraceRecoverable" !in switchedOn && "`MissingStackTraceRecoverable` is left out" in flat, "MissingStackTraceRecoverable should be left out of the YAML block")
check("dispatcherNames" in text && "`['Unconfined']`" in flat, "The page should show dispatcherNames")

val forbidden = "ForbiddenMethodCall/coroutines"
val watched = rules.keys + forbidden
val allOn = "coroutines:\n" + rules.keys.joinToString("") { "  $it:\n    active: true\n" }
val onlyUnconfined = "coroutines:\n  InjectDispatcher:\n    dispatcherNames: ['Unconfined']\n"
val brokenProject = project("coroutines-broken", broken)
val cleanProject = project("coroutines-clean", clean)
val tasks = listOf(
    expect("Each rule on, full mode, broken code", brokenProject, broken, allOn, "full", rules.keys, watched),
    expect("Each rule on, light mode, broken code", brokenProject, broken, allOn, "light", light, watched),
    expect("Each rule on, full mode, clean code", cleanProject, clean, allOn, "full", setOf(), watched),
    expect("Default configuration, full mode, broken code", brokenProject, broken, "", "full", onByDefault, watched),
    expect("Default configuration, light mode, broken code", brokenProject, broken, "", "light", setOf(), watched),
    expect("The YAML block, full mode, broken code", brokenProject, broken, yaml, "full", onByDefault + switchedOn + forbidden, watched),
    expect("The YAML block, full mode, clean code", cleanProject, clean, yaml, "full", setOf(), watched),
    Callable {
        val result = detekt(brokenProject, onlyUnconfined, "full")
        val lines = result.findings.filter { it.rule == "InjectDispatcher" }.map { it.line }
        val unconfined = broken.getValue("src/main/kotlin/com/acme/shop/Orders.kt").lines().indexOfFirst { "Dispatchers.Unconfined" in it } + 1
        if (lines == listOf(unconfined)) "" else "dispatcherNames ['Unconfined'] should report only Dispatchers.Unconfined, line $unconfined: $lines"
    },
)
Executors.newFixedThreadPool(2).use { pool ->
    for (result in pool.invokeAll(tasks)) check(result.get().isEmpty(), result.get())
}
problems.forEach(System.err::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
