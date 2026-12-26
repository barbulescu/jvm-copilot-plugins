#!/usr/bin/env kotlin
/*
 * Checks coroutines.md of the kotlin plugin at runtime. Run from the repository root with JDK 17 or newer:
 * kotlin tests/kotlin/VerifyCoroutines.main.kts
 *
 * It compiles a probe for each row with Kotlin 2.5, once against kotlinx.coroutines 1.8.1 (the version of Spring Boot 3.5)
 * and once against 1.11.0 (Spring Boot 4.2), runs it, and compares what happens, and the fix of the row, with the table.
 * The MDC probes run with kotlinx-coroutines-slf4j and Logback. The compilers and libraries come from Maven Central with
 * their SHA-256 and are kept in $TMPDIR/verify-kotlin-features, shared with VerifyFeatures and VerifyRunCatching.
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

val table: Path = Path.of("plugins/kotlin/skills/kotlin-code/references/coroutines.md")
val central = "https://repo1.maven.org/maven2/"
val problems = mutableListOf<String>()
var checks = 0

data class Jar(val path: String, val sha256: String)

fun kotlinJar(artifact: String, version: String, sha256: String) = Jar("org/jetbrains/kotlin/kotlin-$artifact/$version/kotlin-$artifact-$version.jar", sha256)

fun kotlinx(artifact: String, version: String, sha256: String) = Jar("org/jetbrains/kotlinx/$artifact/$version/$artifact-$version.jar", sha256)

// The compiler of VerifyRunCatching, and the libraries the probes run with.
val compiler = listOf(
    kotlinJar("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
    kotlinJar("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
    kotlinJar("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
    kotlinJar("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203"),
    kotlinx("kotlinx-coroutines-core-jvm", "1.8.0", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"),
    Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
)
val logging = listOf(
    Jar("org/slf4j/slf4j-api/2.0.18/slf4j-api-2.0.18.jar", "44508fd1576500688c790b190acdd16fec4f8c79a3e0b900afd70503cf055f55"),
    Jar("ch/qos/logback/logback-classic/1.5.34/logback-classic-1.5.34.jar", "b65e05076a5c1aadb659b4fe4bc5fee31cb26cd70390292eb03e4a7a24cff10f"),
    Jar("ch/qos/logback/logback-core/1.5.34/logback-core-1.5.34.jar", "42eda264c0c650c2bec59e66151a88b708a8663dc1b49d788202d53e78b8caae"),
)

/** The token in the last column of the table to the coroutine jars of that version. */
val versions = mapOf(
    "Coroutines 1.8" to listOf(
        kotlinx("kotlinx-coroutines-core-jvm", "1.8.1", "f3d4f5de1c391bbcc20f3b3435ccbac013521e76b6902d7d59635ec15c1f797e"),
        kotlinx("kotlinx-coroutines-slf4j", "1.8.1", "72e10bc13dbb324a56c74476c48ceee07b076db598f926017be76392b9e7fb3a"),
    ),
    "Coroutines 1.11" to listOf(
        kotlinx("kotlinx-coroutines-core-jvm", "1.11.0", "d1d75aa01dffbb4d1c520e67e4c4e7f5f6174718e7cb4632412503f2f0e604fa"),
        kotlinx("kotlinx-coroutines-slf4j", "1.11.0", "1043471e7d5f99680df3a056cf766276e0fe339e48030dea503fc1c94c33743e"),
    ),
)

val probes = $$"""
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package probe

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.slf4j.MDC

fun probe(name: String, value: Any?) = println("PROBE $name $value")

suspend fun awaitInTry(supervised: Boolean): String {
    var caught = "no"
    val sibling = AtomicBoolean(false)
    val block: suspend CoroutineScope.() -> String = {
        val failing = async { delay(50); throw IOException("down") }
        launch { delay(300); sibling.set(true) }
        try {
            failing.await()
        } catch (e: IOException) {
            caught = "yes"
        }
        "returned"
    }
    val outcome = try {
        if (supervised) supervisorScope(block) else coroutineScope(block)
    } catch (e: IOException) {
        "threw"
    }
    return "caught=$caught outcome=$outcome sibling=${sibling.get()}"
}

suspend fun tryAroundLaunch(): String {
    var caught = "no"
    val outcome = try {
        coroutineScope {
            try {
                launch { delay(10); throw IOException("down") }
            } catch (e: IOException) {
                caught = "yes"
            }
            "returned"
        }
    } catch (e: IOException) {
        "threw"
    }
    return "caught=$caught outcome=$outcome"
}

suspend fun handler(where: String): String {
    val handled = AtomicBoolean(false)
    val handler = CoroutineExceptionHandler { _, _ -> handled.set(true) }
    val outcome = try {
        when (where) {
            "child" -> coroutineScope { launch(handler) { throw IOException("down") } }
            "withContext" -> supervisorScope { withContext(handler) { launch { throw IOException("down") } } }
            "supervisor" -> supervisorScope { launch(handler) { throw IOException("down") } }
            else -> CoroutineScope(SupervisorJob() + handler).launch { throw IOException("down") }.join()
        }
        "returned"
    } catch (e: IOException) {
        "threw"
    }
    return "handled=${handled.get()} outcome=$outcome"
}

suspend fun detached(mode: String): String {
    val finished = AtomicBoolean(false)
    fun CoroutineScope.start() = when (mode) {
        "launch" -> launch { delay(300); finished.set(true) }
        "GlobalScope" -> GlobalScope.launch { delay(300); finished.set(true) }
        "Job" -> launch(Job()) { delay(300); finished.set(true) }
        else -> launch(SupervisorJob()) { delay(300); finished.set(true) }
    }
    val waited = measureTimeMillis { coroutineScope { start() } }
    finished.set(false)
    val caller = CoroutineScope(Dispatchers.Default).launch { coroutineScope { start() } }
    delay(100)
    caller.cancelAndJoin()
    delay(400)
    return "waited=${waited >= 250} runsAfterCancel=${finished.get()}"
}

suspend fun timeoutBlocking(mode: String): String {
    var outcome = ""
    val ms = measureTimeMillis {
        outcome = try {
            withTimeout(100) {
                when (mode) {
                    "sleep" -> Thread.sleep(1000)
                    "io" -> withContext(Dispatchers.IO) { Thread.sleep(1000) }
                    else -> runInterruptible(Dispatchers.IO) { Thread.sleep(1000) }
                }
                "done"
            }
        } catch (e: TimeoutCancellationException) {
            "timeout"
        }
    }
    return "outcome=$outcome slow=${ms >= 900}"
}

suspend fun timeoutInLaunch(mode: String): String {
    val handled = AtomicBoolean(false)
    var after = "no"
    val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> handled.set(true) })
    val job = scope.launch {
        when (mode) {
            "withTimeout" -> withTimeout(50) { delay(500) }
            "withTimeoutOrNull" -> withTimeoutOrNull(50) { delay(500) } ?: throw IOException("timed out")
            else -> throw IOException("down")
        }
        after = "yes"
    }
    job.join()
    return "handled=${handled.get()} cancelled=${job.isCancelled} after=$after"
}

fun catchAll(mode: String): String = runBlocking {
    val steps = AtomicInteger()
    val job = launch(Dispatchers.Default) {
        repeat(5) {
            try {
                delay(200)
            } catch (e: Exception) {
                if (mode == "rethrow" && e is CancellationException) throw e
                if (mode == "ensureActive") ensureActive()
            }
            steps.incrementAndGet()
        }
    }
    delay(300)
    job.cancelAndJoin()
    "steps=" + steps.get()
}

fun cpuLoop(mode: String): String = runBlocking {
    val steps = AtomicInteger()
    val job = launch(Dispatchers.Default) {
        repeat(10) {
            val end = System.nanoTime() + 50_000_000
            while (System.nanoTime() < end) Thread.onSpinWait()
            when (mode) {
                "delay0" -> delay(0)
                "yield" -> yield()
                "ensureActive" -> ensureActive()
            }
            steps.incrementAndGet()
        }
    }
    delay(120)
    job.cancelAndJoin()
    "steps=" + steps.get()
}

fun cleanup(mode: String): String = runBlocking {
    val cleaned = AtomicBoolean(false)
    val job = launch(Dispatchers.Default) {
        try {
            delay(1000)
        } finally {
            if (mode == "plain") {
                delay(10)
                cleaned.set(true)
            } else {
                withContext(NonCancellable) {
                    delay(10)
                    cleaned.set(true)
                }
            }
        }
    }
    delay(50)
    job.cancelAndJoin()
    "cleaned=" + cleaned.get()
}

fun runBlockingParallel(mode: String): String {
    val ms = measureTimeMillis {
        runBlocking {
            (1..3).map { if (mode == "io") async(Dispatchers.IO) { Thread.sleep(300) } else async { Thread.sleep(300) } }.awaitAll()
        }
    }
    return "sequential=${ms >= 850}"
}

fun nestedRunBlocking(mode: String): String {
    val finished = AtomicInteger()
    val count = if (mode == "single") 1 else Runtime.getRuntime().availableProcessors() * 2
    val dispatcher = if (mode == "single") Dispatchers.Default.limitedParallelism(1) else Dispatchers.Default
    repeat(count) {
        GlobalScope.launch(dispatcher) {
            runBlocking { withContext(dispatcher) { delay(1) } }
            finished.incrementAndGet()
        }
    }
    Thread.sleep(2000)
    return "finished=${finished.get() == count}"
}

fun ioThreads(mode: String): String {
    val dispatcher = if (mode == "io") Dispatchers.IO else Dispatchers.IO.limitedParallelism(100)
    val ms = measureTimeMillis { runBlocking { (1..100).map { async(dispatcher) { Thread.sleep(300) } }.awaitAll() } }
    return "rounds=" + (if (ms >= 550) 2 else 1)
}

fun limited(mode: String): String = runBlocking {
    val dispatcher = Dispatchers.IO.limitedParallelism(2)
    val semaphore = Semaphore(2)
    val current = AtomicInteger()
    val max = AtomicInteger()
    suspend fun work() {
        max.accumulateAndGet(current.incrementAndGet(), ::maxOf)
        if (mode == "blocking") Thread.sleep(100) else delay(100)
        current.decrementAndGet()
    }
    (1..10).map { launch(dispatcher) { if (mode == "semaphore") semaphore.withPermit { work() } else work() } }.joinAll()
    "max=" + max.get()
}

fun lock(mode: String): String = runBlocking {
    val dispatcher = Dispatchers.Default.limitedParallelism(1)
    val mutex = Mutex()
    var x = 0
    suspend fun increment() {
        val value = x
        // Without the mutex, long enough that all 100 read before the first writes, also on a busy CI runner: with 1 ms, the
        // first wrote before the last read there, and x was 2. With the mutex, they run one after another.
        delay(if (mode == "mutex") 1L else 100L)
        x = value + 1
    }
    (1..100).map { launch(dispatcher) { if (mode == "mutex") mutex.withLock { increment() } else increment() } }.joinAll()
    "x=$x"
}

fun mdc(mode: String): String = runBlocking {
    MDC.clear()
    when (mode) {
        "plain" -> {
            MDC.put("orderId", "42")
            withContext(Dispatchers.IO) { MDC.get("orderId") }
        }
        "MDCContext" -> {
            MDC.put("orderId", "42")
            withContext(Dispatchers.IO + MDCContext()) { MDC.get("orderId") }
        }
        "putInside" -> withContext(Dispatchers.Default + MDCContext()) {
            MDC.put("orderId", "42")
            withContext(Dispatchers.IO) { MDC.get("orderId") }
        }
        else -> withContext(Dispatchers.Default + MDCContext()) {
            MDC.put("orderId", "42")
            withContext(MDCContext()) { withContext(Dispatchers.IO) { MDC.get("orderId") } }
        }
    }.also { MDC.clear() }.let { "orderId=$it" }
}

fun unconfined(mode: String): String = runBlocking {
    val thread = withContext(Dispatchers.Unconfined) { delay(10); Thread.currentThread().name.substringBefore(" @").replace(Regex("-\\d+$"), "") }
    val blocker = launch(Dispatchers.Unconfined) {
        delay(10)
        if (mode == "blocking") Thread.sleep(500) else withContext(Dispatchers.IO) { Thread.sleep(500) }
    }
    val ms = measureTimeMillis { withContext(Dispatchers.Default) { delay(50) } }
    blocker.join()
    "thread=$thread othersDelayed=${ms >= 400}"
}

fun flowInvariant(mode: String): String = runBlocking {
    try {
        val flow = when (mode) {
            "launch" -> flow { coroutineScope { launch { emit(1) } } }
            "withContext" -> flow { withContext(Dispatchers.IO) { emit(1) } }
            "channelFlow" -> channelFlow { launch { send(1) } }
            else -> flow { emit(1) }.flowOn(Dispatchers.IO)
        }
        "items=" + flow.toList()
    } catch (e: IllegalStateException) {
        "error=" + e.message?.lineSequence()?.first()
    }
}

fun coldTwice(mode: String): String = runBlocking {
    val calls = AtomicInteger()
    val prices = flow { calls.incrementAndGet(); emit(42) }
    val scope = CoroutineScope(Dispatchers.Default)
    val shared = when (mode) {
        "cold" -> prices
        "stateIn" -> prices.stateIn(scope)
        else -> prices.shareIn(scope, SharingStarted.Lazily, replay = 1)
    }
    shared.first()
    shared.first()
    scope.cancel()
    "calls=" + calls.get()
}

fun catchDownstream(mode: String): String = runBlocking {
    try {
        if (mode == "collect") {
            flowOf(1).catch { emit(-1) }.collect { throw IOException("in collect") }
        } else {
            flowOf(1).onEach { throw IOException("in onEach") }.catch { }.collect()
        }
        "caught"
    } catch (e: IOException) {
        "escaped"
    }
}

fun stateFlow(mode: String): String = runBlocking {
    val seen = mutableListOf<Int>()
    if (mode == "mutable") {
        val items = mutableListOf<String>()
        val state = MutableStateFlow(items)
        val job = launch(Dispatchers.Default) { state.collect { synchronized(seen) { seen += it.size } } }
        delay(100)
        items += "a"
        state.value = items
        delay(100)
        job.cancelAndJoin()
    } else {
        val state = MutableStateFlow(listOf<String>())
        val job = launch(Dispatchers.Default) { state.collect { synchronized(seen) { seen += it.size } } }
        delay(100)
        state.update { it + "a" }
        delay(100)
        job.cancelAndJoin()
    }
    "sizes=" + synchronized(seen) { seen.toList() }
}

class Counter {
    val state: StateFlow<Int>
        field = MutableStateFlow(0)
}

class OldCounter {
    private val _state = MutableStateFlow(0)
    val state: StateFlow<Int> = _state.asStateFlow()
}

@Suppress("UNCHECKED_CAST")
fun backingField(mode: String): String {
    val state = if (mode == "field") Counter().state else OldCounter().state
    return try {
        (state as MutableStateFlow<Int>).value = 42
        "value=" + state.value
    } catch (e: ClassCastException) {
        "ClassCastException"
    }
}

fun main() {
    runBlocking {
        probe("await-coroutineScope", awaitInTry(false))
        probe("await-supervisorScope", awaitInTry(true))
        probe("try-launch", tryAroundLaunch())
        for (where in listOf("child", "withContext", "supervisor", "root")) probe("handler-$where", handler(where))
        for (mode in listOf("launch", "GlobalScope", "Job", "SupervisorJob")) probe("detached-$mode", detached(mode))
        for (mode in listOf("sleep", "io", "runInterruptible")) probe("timeout-blocking-$mode", timeoutBlocking(mode))
        for (mode in listOf("withTimeout", "withTimeoutOrNull", "exception")) probe("timeout-launch-$mode", timeoutInLaunch(mode))
    }
    for (mode in listOf("catch", "rethrow", "ensureActive")) probe("catch-$mode", catchAll(mode))
    for (mode in listOf("none", "delay0", "yield", "ensureActive")) probe("cpu-$mode", cpuLoop(mode))
    for (mode in listOf("plain", "NonCancellable")) probe("finally-$mode", cleanup(mode))
    for (mode in listOf("plain", "io")) probe("runBlocking-$mode", runBlockingParallel(mode))
    for (mode in listOf("io", "limited")) probe("io-$mode", ioThreads(mode))
    for (mode in listOf("suspending", "blocking", "semaphore")) probe("limited-$mode", limited(mode))
    for (mode in listOf("plain", "mutex")) probe("lock-$mode", lock(mode))
    for (mode in listOf("plain", "MDCContext", "putInside", "putThenContext")) probe("mdc-$mode", mdc(mode))
    for (mode in listOf("blocking", "io")) probe("unconfined-$mode", unconfined(mode))
    for (mode in listOf("launch", "withContext", "channelFlow", "flowOn")) probe("flow-$mode", flowInvariant(mode))
    for (mode in listOf("cold", "stateIn", "shareIn")) probe("cold-$mode", coldTwice(mode))
    for (mode in listOf("collect", "onEach")) probe("catch-flow-$mode", catchDownstream(mode))
    for (mode in listOf("mutable", "immutable")) probe("stateflow-$mode", stateFlow(mode))
    for (mode in listOf("field", "asStateFlow")) probe("backing-$mode", backingField(mode))
    GlobalScope.launch { throw IOException("lost in GlobalScope") }
    Thread.sleep(200)
    for (mode in listOf("single", "default")) probe("nested-runBlocking-$mode", nestedRunBlocking(mode))
    System.out.flush()
    Runtime.getRuntime().halt(0)
}
""".trimStart()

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
    val log = Files.createTempFile(work, "log", ".txt")
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(5, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 5 minutes: $command")
    }
    return Result(process.exitValue(), log.readText())
}

fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

val tested = mutableMapOf<String, MutableSet<String>>()

/** Marks the row that starts with [row] as tested on [version] if each expected value was seen. */
fun row(version: String, seen: Map<String, String>, row: String, vararg expected: Pair<String, (String) -> Boolean>) {
    val wrong = expected.filter { (probe, ok) -> seen[probe]?.let(ok) != true }.map { (probe, _) -> "$probe=${seen[probe]}" }
    check(wrong.isEmpty(), "$version, $row: $wrong")
    if (wrong.isEmpty()) tested.getOrPut(row) { mutableSetOf() } += version
}

fun eq(value: String): (String) -> Boolean = { it == value }

/** Each row of the table must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = table.readText().lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 20, "coroutines.md should have 20 rows, not ${rows.size}")
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe that passed, or more than one, for the row: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "coroutines.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

/** A table cell, a sentence of the rules or an example must be in coroutines.md as written. */
fun says(vararg texts: String) {
    for (text in texts) check(text in flat, "coroutines.md should say: $text")
}

if (Runtime.version().feature() < 17) {
    System.err.println("Run this with JDK 17 or newer.")
    exitProcess(2)
}
val cache: Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"))
val work: Path = Files.createTempDirectory("kotlin-coroutines")
val flat = table.readText().replace(Regex("\\s+"), " ")
val compilerPath = compiler.map { download(it, cache) }
val jobWarning = "Passing a Job to coroutine builders breaks structured concurrency"

for ((version, jars) in versions) {
    val runtime = listOf(compilerPath[1]) + jars.map { download(it, cache) } + logging.map { download(it, cache) }
    val out = work.resolve(version.replace(' ', '-'))
    val source = Files.createDirectories(out).resolve("Probes.kt").also { it.writeText(probes) }
    val compiled = run(listOf(
        java(), "-cp", compilerPath.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-cp", runtime.joinToString(File.pathSeparator), "-jvm-target", "17", "-d", out.resolve("classes").toString(), source.toString(),
    ))
    check(compiled.exit == 0, "$version: the probes should compile: ${compiled.output.takeLast(2000)}")
    if (compiled.exit != 0) continue
    val output = run(listOf(java(), "-cp", (listOf(out.resolve("classes")) + runtime).joinToString(File.pathSeparator), "probe.ProbesKt")).output
    val printed = Regex("^PROBE (\\S+) (.*)$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2] }
    val uncaught = Regex("Exception in thread \"DefaultDispatcher-worker-\\d+\" java.io.IOException: lost in GlobalScope").containsMatchIn(output)
    val seen = printed + mapOf("uncaught" to "$uncaught", "warning" to "${jobWarning in compiled.output}")
    check(printed.size >= 50, "$version: the probes should all print: ${output.takeLast(3000)}")

    row(version, seen, "| `try` around `await()` inside `coroutineScope`",
        "await-coroutineScope" to eq("caught=yes outcome=threw sibling=false"), "await-supervisorScope" to eq("caught=yes outcome=returned sibling=true"))
    row(version, seen, "| `try` around `launch`", "try-launch" to eq("caught=no outcome=threw"))
    row(version, seen, "| `CoroutineExceptionHandler` on a `launch`",
        "handler-child" to eq("handled=false outcome=threw"), "handler-withContext" to eq("handled=false outcome=threw"),
        "handler-supervisor" to eq("handled=true outcome=returned"), "handler-root" to eq("handled=true outcome=returned"))
    row(version, seen, "| `GlobalScope.launch`, `launch(Job())`",
        "detached-launch" to eq("waited=true runsAfterCancel=false"), "detached-GlobalScope" to eq("waited=false runsAfterCancel=true"),
        "detached-Job" to eq("waited=false runsAfterCancel=true"), "detached-SupervisorJob" to eq("waited=false runsAfterCancel=true"),
        "uncaught" to eq("true"), "warning" to eq("${version == "Coroutines 1.11"}"))
    row(version, seen, "| `withTimeout` around a blocking call",
        "timeout-blocking-sleep" to eq("outcome=done slow=true"), "timeout-blocking-io" to eq("outcome=timeout slow=true"),
        "timeout-blocking-runInterruptible" to eq("outcome=timeout slow=false"))
    row(version, seen, "| `withTimeout` in a coroutine that does not catch it",
        "timeout-launch-withTimeout" to eq("handled=false cancelled=true after=no"), "timeout-launch-exception" to eq("handled=true cancelled=true after=no"),
        "timeout-launch-withTimeoutOrNull" to eq("handled=true cancelled=true after=no"))
    row(version, seen, "| `catch (e: Exception)` around a suspend call",
        "catch-catch" to eq("steps=5"), "catch-rethrow" to eq("steps=1"), "catch-ensureActive" to eq("steps=1"))
    val stopped: (String) -> Boolean = { it.removePrefix("steps=").toIntOrNull() in 1..3 }
    row(version, seen, "| A loop that computes without suspending",
        "cpu-none" to eq("steps=10"), "cpu-delay0" to eq("steps=10"), "cpu-yield" to stopped, "cpu-ensureActive" to stopped)
    row(version, seen, "| A suspend call in the `finally` block", "finally-plain" to eq("cleaned=false"), "finally-NonCancellable" to eq("cleaned=true"))
    row(version, seen, "| `runBlocking` with `async` around blocking calls", "runBlocking-plain" to eq("sequential=true"), "runBlocking-io" to eq("sequential=false"))
    row(version, seen, "| `runBlocking` inside a coroutine", "nested-runBlocking-single" to eq("finished=false"), "nested-runBlocking-default" to eq("finished=false"))
    row(version, seen, "| More than 64 blocking calls", "io-io" to eq("rounds=2"), "io-limited" to eq("rounds=1"))
    row(version, seen, "| `limitedParallelism(n)` to limit calls",
        "limited-suspending" to eq("max=10"), "limited-blocking" to eq("max=2"), "limited-semaphore" to eq("max=2"),
        "lock-plain" to eq("x=1"), "lock-mutex" to eq("x=100"))
    row(version, seen, "| `MDC.put` before `withContext`",
        "mdc-plain" to eq("orderId=null"), "mdc-MDCContext" to eq("orderId=42"), "mdc-putInside" to eq("orderId=null"), "mdc-putThenContext" to eq("orderId=42"))
    row(version, seen, "| `Dispatchers.Unconfined`",
        "unconfined-blocking" to eq("thread=kotlinx.coroutines.DefaultExecutor othersDelayed=true"), "unconfined-io" to eq("thread=kotlinx.coroutines.DefaultExecutor othersDelayed=false"))
    row(version, seen, "| `emit` inside `launch` or `withContext`",
        "flow-launch" to eq("error=Flow invariant is violated:"), "flow-withContext" to eq("error=Flow invariant is violated:"),
        "flow-channelFlow" to eq("items=[1]"), "flow-flowOn" to eq("items=[1]"))
    row(version, seen, "| A cold `flow { }` collected twice",
        "cold-cold" to eq("calls=2"), "cold-stateIn" to eq("calls=1"), "cold-shareIn" to eq("calls=1"))
    row(version, seen, "| `catch { }` meant for errors of `collect { }`", "catch-flow-collect" to eq("escaped"), "catch-flow-onEach" to eq("caught"))
    row(version, seen, "| A mutable value in a `MutableStateFlow`", "stateflow-mutable" to eq("sizes=[0]"), "stateflow-immutable" to eq("sizes=[0, 1]"))
    row(version, seen, "| An explicit backing field, `field = MutableStateFlow(0)`", "backing-field" to eq("value=42"), "backing-asStateFlow" to eq("ClassCastException"))
}

says(
    "`withTimeout(100) { Thread.sleep(1000); \"done\" }` returns `\"done\"` after one second",
    "`Exception in thread \"DefaultDispatcher-worker-1\"` on `System.err`", "`$jobWarning`",
    "`runInterruptible(Dispatchers.IO) { ... }`", "`withTimeoutOrNull`, and handle `null`", "5 of 5 steps instead of 1",
    "10 of 10 rounds", "`withContext(NonCancellable) { ... }`", "3 calls of 300 ms take 900 ms", "`async(Dispatchers.IO)`",
    "one coroutine on `limitedParallelism(1)`, or twice as many coroutines as cores on `Dispatchers.Default`",
    "100 calls of 300 ms take two rounds", "`Dispatchers.IO.limitedParallelism(100)`", "counts 1 instead of 100",
    "`Semaphore(n).withPermit { }`", "`Mutex().withLock { }`", "`withContext(MDCContext())` after `MDC.put`",
    "the thread `kotlinx.coroutines.DefaultExecutor`", "a `delay(50)` elsewhere takes 500 ms", "`Flow invariant is violated`",
    "`channelFlow { launch { send(item) } }`", "`flowOn(Dispatchers.IO)`",
    "`stateIn(scope)` or `shareIn(scope, SharingStarted.Lazily, replay = 1)`",
    "`onEach { }` before `catch { }`, then `collect()`", "`update { it + item }`",
    "`(counter.state as MutableStateFlow<Int>).value = 42`", "`val state: StateFlow<Int>` and `field = MutableStateFlow(0)`",
)

compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
