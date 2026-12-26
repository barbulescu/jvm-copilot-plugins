#!/usr/bin/env kotlin
/*
 * Checks context-parameters.md of the kotlin plugin. Run from the repository root with JDK 17 or newer:
 * kotlin tests/kotlin/VerifyContextParameters.main.kts
 *
 * It compiles a probe for each trap with Kotlin 2.4.21 and 2.5.0 and runs it: which value of the same type wins, a member
 * that does not declare the context parameter, a coroutine scope, and the JVM signature. It compiles the rules that end in
 * a compiler error with both, and context receivers and context parameters with 2.2.21, 2.3.21, 2.4.21 and 2.5.0 for the
 * table of the migration. The compilers come from Maven Central with their SHA-256 and are kept in
 * $TMPDIR/verify-kotlin-features, shared with VerifyFeatures.
 */

import java.io.File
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
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val table: Path = Path.of("plugins/kotlin/skills/kotlin-code/references/context-parameters.md")
val upgrade: Path = Path.of("plugins/kotlin/skills/kotlin-upgrade/references/to-2.5.md")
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

/** Each Kotlin version to the compiler, the standard library and the script runtime of its last release. */
val compilers = mapOf(
    "2.2" to listOf(
        kotlinJar("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
        kotlinJar("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
        kotlinJar("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
    ),
    "2.3" to listOf(
        kotlinJar("compiler-embeddable", "2.3.21", "d3e70fb011675e77ef00f1a68918d3cd91eed26058977d1e3ea2a37a293233af"),
        kotlinJar("stdlib", "2.3.21", "6f64eac736db9434dd6925b4a518b9d1d17177652320c37916cf9ba3ce7d7d7a"),
        kotlinJar("script-runtime", "2.3.21", "ec61bf1229c837fa9f4255f34ca69816138b73158e7ae9b8d964cf92ca6dfd2e"),
    ),
    "2.4" to listOf(
        kotlinJar("compiler-embeddable", "2.4.21", "ef19419c765e7ac8404465fa026ca8fc4dbb8a822de0fc79aa53c8dce29f1d02"),
        kotlinJar("stdlib", "2.4.21", "bd8250210584cb659847dce9cda660f8e9906e5def7fbebcea93dc6dcb6a88a3"),
        kotlinJar("script-runtime", "2.4.21", "a658cf5902a1525a06c264a5e42b437e97a6679ddeef8ca641246f270cf6a013"),
    ),
    "2.5" to listOf(
        kotlinJar("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
        kotlinJar("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
        kotlinJar("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
    ),
)

val probes = """
package probe

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

interface Log {
    fun log(message: String): String
}

class Named(private val name: String) : Log {
    override fun log(message: String) = name
}

context(log: Log)
fun save(item: String): String = log.log(item)

class Audit : Log {
    override fun log(message: String) = "this"

    fun record(item: String) = save(item)

    context(log: Log)
    fun recordFor(item: String) = save(item)
}

context(scope: CoroutineScope)
fun scopeName(): String = scope.coroutineContext[CoroutineName]?.name ?: "none"

fun probe(name: String, value: Any?) = println("PROBE " + name + " " + value)

fun main() {
    probe("nested", context(Named("outer")) { context(Named("inner")) { save("x") } })
    probe("with", context(Named("context")) { with(Named("with")) { save("x") } })
    runBlocking {
        val appScope = CoroutineScope(CoroutineName("appScope"))
        context(appScope) {
            probe("scope-direct", scopeName())
            appScope.launch(CoroutineName("launch")) { probe("scope-launch", scopeName()) }.join()
        }
        appScope.cancel()
    }
    probe("member-plain", context(Named("caller")) { Audit().record("x") })
    probe("member-context", context(Named("caller")) { Audit().recordFor("x") })
    probe("jvm", Class.forName("probe.ProbesKt").declaredMethods.single { it.name == "save" }.parameterTypes.joinToString { it.simpleName })
    probe("jvm-member", Audit::class.java.declaredMethods.single { it.name == "recordFor" }.parameterTypes.joinToString { it.simpleName })
}
""".trimStart()

val users = "interface Users {\n    fun log(message: String)\n}\n"

/** Sources that must not compile with 2.4 and 2.5, each with a part of the error. */
val errors = mapOf(
    "Two" to (users + "context(users: Users)\nfun out(m: String) = users.log(m)\nfun f(a: Users, b: Users) = context(a, b) { out(\"x\") }\n" to "multiple potential context arguments"),
    "Missing" to (users + "context(users: Users)\nfun out(m: String) = users.log(m)\nfun f() = out(\"x\")\n" to "no context argument for 'users: Users' found"),
    "Members" to (users + "context(users: Users)\nfun out(m: String) = log(m)\n" to "unresolved reference 'log'"),
    "Primary" to (users + "class C context(users: Users) constructor()\n" to "error:"),
    "Secondary" to (users + "class C {\n    context(users: Users)\n    constructor()\n}\n" to "error:"),
    "Initializer" to (users + "context(users: Users)\nval p: Int = 1\n" to "error:"),
    "Delegate" to (users + "context(users: Users)\nval p: Int by lazy { 1 }\n" to "error:"),
    "Explicit" to (users + "context(users: Users)\nfun out(m: String) = users.log(m)\nfun f(a: Users) = out(\"x\", users = a)\n" to "error:"),
)

val anonymous = users + "context(_: Users)\nfun out(m: String) = contextOf<Users>().log(m)\n"

val receivers = users + "context(Users)\nfun out(m: String) = log(m)\nfun f(u: Users) = with(u) { out(\"x\") }\n"

val parameters = users + "context(users: Users)\nfun out(m: String) = users.log(m)\nfun f(u: Users) = context(u) { out(\"x\") }\n"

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

var sources = 0

/** Compiles [source] with the Kotlin [version], the [flags] and the [classpath]. */
fun compile(version: String, source: String, flags: List<String> = emptyList(), classpath: List<Path> = emptyList(), name: String = "S${++sources}"): Result {
    val dir = Files.createDirectories(work.resolve("$version-$name"))
    val file = dir.resolve("$name.kt").also { it.writeText(source) }
    val jars = compilers.getValue(version).map { download(it, cache) } + listOf(reflect, compilerCoroutines, annotations).map { download(it, cache) }
    return run(listOf(
        java(), "-cp", jars.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-cp", (listOf(jars[1]) + classpath).joinToString(File.pathSeparator), "-jvm-target", "17", "-d", dir.resolve("classes").toString(),
    ) + flags + file.toString())
}

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of the traps must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val traps = table.readText().substringAfter("## Traps").substringBefore("\n## ")
    val rows = traps.lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    check(rows.size == 3, "context-parameters.md should have 3 traps, not ${rows.size}")
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the row: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "context-parameters.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

/** Text that must be in [file] as written. */
fun says(file: Path, vararg texts: String) {
    val flat = file.readText().replace(Regex("\\s+"), " ")
    for (text in texts) check(text in flat, "$file should say: $text")
}

if (Runtime.version().feature() < 17) {
    System.err.println("Run this with JDK 17 or newer.")
    exitProcess(2)
}
val cache: Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"))
val work: Path = Files.createTempDirectory("kotlin-context-parameters")
val runtime = download(coroutines, cache)

// The traps and the rules, with each version that has stable context parameters.
for (version in listOf("2.4", "2.5")) {
    val label = "Kotlin $version"
    val compiled = compile(version, probes, classpath = listOf(runtime), name = "Probes")
    check(compiled.exit == 0, "$label: the probes should compile: ${compiled.output.takeLast(2000)}")
    if (compiled.exit != 0) continue
    val classes = work.resolve("$version-Probes/classes")
    val stdlib = download(compilers.getValue(version)[1], cache)
    val output = run(listOf(java(), "-cp", listOf(classes, stdlib, runtime).joinToString(File.pathSeparator), "probe.ProbesKt")).output
    val seen = Regex("^PROBE (\\S+) (.*)$", RegexOption.MULTILINE).findAll(output).associate { it.groupValues[1] to it.groupValues[2] }
    check(seen.size == 8, "$label: the probes should all print: ${output.takeLast(2000)}")

    val closer = seen["nested"] == "inner" && seen["with"] == "with" && seen["scope-direct"] == "appScope" && seen["scope-launch"] == "launch"
    check(closer, "$label: the closer value should win: $seen")
    if (closer) testedOn("| A value of the same type in a closer scope", label)
    val between = seen["member-plain"] == "this" && seen["member-context"] == "caller"
    check(between, "$label: a member without the context parameter should take this, one with it the caller's value: $seen")
    if (between) testedOn("| A function between the caller and the use", label)
    val jvm = seen["jvm"] == "Log, String" && seen["jvm-member"] == "Log, String"
    check(jvm, "$label: the context parameter should be the first JVM parameter: ${seen["jvm"]}, ${seen["jvm-member"]}")
    if (jvm) testedOn("| A function with context parameters, called from Java", label)

    for ((name, case) in errors) {
        val (source, error) = case
        val result = compile(version, source, name = name)
        check(result.exit != 0 && error in result.output, "$label, $name: should not compile with \"$error\": ${result.output.take(500)}")
    }
    val anon = compile(version, anonymous, name = "Anonymous")
    check(anon.exit == 0, "$label: _ and contextOf should compile: ${anon.output.take(500)}")
}
val explicit = compile("2.5", errors.getValue("Explicit").first, listOf("-Xexplicit-context-arguments"), name = "ExplicitWithFlag")
check(explicit.exit == 0, "Kotlin 2.5: a named context argument should compile with -Xexplicit-context-arguments: ${explicit.output.take(500)}")
says(
    table, "`multiple potential context arguments`", "`reserve(work = other)`, still needs `-Xexplicit-context-arguments` in 2.5",
    "`save(Log, String)`", "`contextOf<UnitOfWork>()`",
)

// The migration from context receivers.
val superseded = "experimental context receivers are superseded by context parameters"
val r22 = compile("2.2", receivers, listOf("-Xcontext-receivers"))
check(r22.exit == 0 && "warning: $superseded" in r22.output, "Kotlin 2.2: context receivers should compile with a warning: ${r22.output.take(500)}")
for (version in listOf("2.3", "2.4")) {
    val result = compile(version, receivers, listOf("-Xcontext-receivers"))
    check(result.exit != 0 && "error: $superseded" in result.output, "Kotlin $version: -Xcontext-receivers should be an error: ${result.output.take(500)}")
}
val r25 = compile("2.5", receivers, listOf("-Xcontext-receivers"))
check(
    r25.exit != 0 && "the argument '-Xcontext-receivers' was removed in Kotlin 2.5.0. It has no effect." in r25.output && "context parameters must be named" in r25.output,
    "Kotlin 2.5: -Xcontext-receivers should be ignored and context(Users) an error: ${r25.output.take(500)}",
)
for (version in listOf("2.2", "2.3")) {
    val without = compile(version, parameters)
    val with = compile(version, parameters, listOf("-Xcontext-parameters"))
    check(without.exit != 0 && "-Xcontext-parameters" in without.output && with.exit == 0, "Kotlin $version: context parameters should need -Xcontext-parameters: ${without.output.take(300)} / ${with.output.take(300)}")
}
val p24 = compile("2.4", parameters, listOf("-Xcontext-parameters"))
val p24strict = compile("2.4", parameters, listOf("-Xcontext-parameters", "-Werror"))
check(
    p24.exit == 0 && "the argument '-Xcontext-parameters' is redundant" in p24.output && p24strict.exit != 0,
    "Kotlin 2.4: -Xcontext-parameters should warn and fail with -Werror: ${p24.output.take(300)} / ${p24strict.output.take(300)}",
)
says(
    table,
    "| 2.2 | Compile, with a warning that they are superseded | Need `-Xcontext-parameters` |",
    "| 2.3 | The flag is an error | Need `-Xcontext-parameters` |",
    "| 2.4 | The flag is an error | Stable. `-Xcontext-parameters` gives a warning that it is redundant, which stops a build with `allWarningsAsErrors` |",
    "| 2.5 | The flag is ignored with a warning, and `context(Log)` is an error: `context parameters must be named` | Stable |",
    "is an error: `unresolved reference`",
)
says(upgrade, "| Context receivers, `context(Log)` with `-Xcontext-receivers` | 2.3 |", "`-Xcontext-parameters` (2.4, remove it)")

val link = "https://kotlinlang.org/docs/context-parameters.html"
val status = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
    .send(HttpRequest.newBuilder(URI.create(link)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()
check("($link)" in table.readText() && status == 200, "The link to the Kotlin documentation should work: $status")

compareTestedOn()
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
