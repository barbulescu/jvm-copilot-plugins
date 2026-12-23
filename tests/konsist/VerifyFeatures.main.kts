#!/usr/bin/env kotlin
/*
 * Checks the konsist plugin against Konsist itself. Run from the repository root with JDK 21 or newer:
 * kotlin tests/konsist/VerifyFeatures.main.kts
 *
 * It downloads the last patch of each Konsist minor version and two Kotlin compilers from Maven Central (about 160 MB, kept in
 * the temp directory) and checks the SHA-256.
 *
 * - Every feature in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 * - Every Konsist version in the Java table is compiled for that Java version.
 * - Every Kotlin block in the skills that starts with "// konsist: N" compiles with each Konsist version from N on.
 *   All its tests pass for the clean example code, and ALL OF THEM FAIL for the broken example code.
 */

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
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/konsist/skills")
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-konsist")
val central = "https://repo1.maven.org/maven2/"
val java = System.getProperty("java.home") + "/bin/java"
val checks = AtomicInteger()

/** Minor version to its last patch. */
val versions: Map<String, String> = listOf("0.15.1", "0.16.1", "0.17.3", "0.18.1", "1.0.0-beta.1")
    .associateBy { it.split(".").let { parts -> parts[0] + "." + parts[1] } }

/** File name without .jar to the SHA-256. */
val sha256: Map<String, String> = """
    ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478 annotations-13.0
    beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb junit-platform-console-standalone-1.14.5
    14fe23bf92f4ed2f736e253bbbc61c3615234196f2e8e2968ada430b6e85d239 konsist-0.15.1
    ba08aa18481fd11df9c85c5512fa1746b9e10526146e398339d41f61fea7c7ad konsist-0.16.1
    ba7a5b08838c36d6b04395869680fb40110c1821aae3898d2932644eb372d744 konsist-0.17.3
    9d2d0d3ca6871089794e0e98c102ac5fd1c0d5335b85fa94ab37cf5812cab2a5 konsist-0.18.1
    0e06981bd390891ca4d3d8ff7610087865ff381d81d4566507d04702f13b62b0 konsist-1.0.0-beta.1
    9fa8cdd1de0dccffe154c997d423ec6b5f53cd6d9177e3a77a9b0de03fb1bc81 kotlin-compiler-embeddable-2.0.21
    ef19419c765e7ac8404465fa026ca8fc4dbb8a822de0fc79aa53c8dce29f1d02 kotlin-compiler-embeddable-2.4.21
    3ad2fcad0c09ddc0922debab4444d612144b7b465b75a8bb7587e20ddfafd799 kotlin-reflect-2.0.21
    7c9e8bda3cafa85b65692065acd22578b2843292b4e4baa8361bdc9175746e88 kotlin-reflect-2.4.21
    9c111f8d08ade455566272d561921adc2b2cb6b7a4ccee38d9829c5e3a1ca6a3 kotlin-script-runtime-2.0.21
    a658cf5902a1525a06c264a5e42b437e97a6679ddeef8ca641246f270cf6a013 kotlin-script-runtime-2.4.21
    f31cc53f105a7e48c093683bbd5437561d1233920513774b470805641bedbc09 kotlin-stdlib-2.0.21
    bd8250210584cb659847dce9cda660f8e9906e5def7fbebcea93dc6dcb6a88a3 kotlin-stdlib-2.4.21
    ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a kotlinx-coroutines-core-jvm-1.9.0
    c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d trove4j-1.0.20200330
""".trimIndent().lines().associate { it.split(" ").let { parts -> parts[1] to parts[0] } }

/** Compiles the examples. Konsist 0.17 cannot read files with it, see [kotlinClassPath]. */
val newestKotlin = "2.4.21"

val junit = "org/junit/platform/junit-platform-console-standalone/1.14.5/junit-platform-console-standalone-1.14.5"

/** Row in features.md to `class#member`, relative to com.lemonappdev.konsist.api. */
val declaredProbes = mapOf(
    "`layer.doesNotDependOn(other)`" to "architecture.DependencyRules#doesNotDependOn",
    "`layer.include()`" to "architecture.LayerDependencies#include",
    "`dependsOn(other, strict = true)`: the dependency must exist" to "architecture.LayerDependencies#strict",
    "`isVal`, `isVar`, `withVal()`, `withVar()`" to "provider.KoIsVarProvider",
    "`sourceDeclaration`, from a type or a parent to its declaration" to "provider.KoSourceDeclarationProvider",
    "`typeArguments`" to "provider.KoTypeArgumentProvider",
    "`isExtension`" to "provider.KoIsExtensionProvider",
    "`companionObjects()`, `hasCompanionObject()`" to "provider.KoCompanionObjectProvider",
    "`withName(\"order\", ignoreCase = true)` and the other name functions" to "provider.KoNameProvider#ignoreCase",
    "`KoRule`, a reason and a fix in the failure message" to "verify.KoRule",
    "`addFailureReason(\"...\")` for each declaration" to "verify.KoAssertScope#addFailureReason",
    "`allowFilesOutsideLayers = true`" to "architecture.KoArchitectureCreator#allowFilesOutsideLayers",
    "`Layer(..., optional = true)`" to "architecture.Layer#optional",
    "`residesInPackage(...)`" to "provider.KoResideInPackageProvider#residesInPackage",
    "`hasContextParameter { }`" to "provider.KoContextParametersProvider#hasContextParameter",
    "`hasExplicitBackingField`" to "provider.KoExplicitBackingFieldProvider",
    "`isImmutableType`" to "provider.KoIsMutableTypeProvider#isImmutableType",
    "`KoJUnitExtension`, `KoKotestExtension`: the right test name" to "verify.KoJUnitExtension",
)

/** Follows all rules in the examples. */
val clean = """
    package com.acme.shop
    import com.acme.shop.application.PlaceOrder
    import com.acme.shop.infrastructure.InMemoryOrders
    import com.acme.shop.web.OrderController
    fun main() = OrderController(PlaceOrder(InMemoryOrders())).post(1)
    ---
    package com.acme.shop.web
    import com.acme.shop.application.PlaceOrder
    class OrderController(private val placeOrder: PlaceOrder) { fun post(id: Int) = placeOrder(id) }
    ---
    package com.acme.shop.application
    import com.acme.shop.domain.Order
    import com.acme.shop.domain.Orders
    class PlaceOrder(private val orders: Orders) {
        operator fun invoke(id: Int) = orders.save(create(id))
        private fun create(id: Int) = Order(id)
    }
    ---
    package com.acme.shop.domain
    import java.time.Instant
    data class Order(val id: Int, val created: Instant = Instant.EPOCH)
    interface Orders { fun save(order: Order) }
    ---
    package com.acme.shop.infrastructure
    import com.acme.shop.domain.Order
    import com.acme.shop.domain.Orders
    internal class InMemoryOrders : Orders {
        private val saved = mutableListOf<Order>()
        override fun save(order: Order) { saved += order }
    }
""".trimIndent() + "\n"

/** Breaks every rule in the examples. Between the layers, only web to infrastructure is wrong. */
val broken = """
    package com.acme.shop
    fun main() = Unit
    ---
    package com.acme.shop.web
    import com.acme.shop.infrastructure.InMemoryOrders
    class OrderController(private val orders: InMemoryOrders)
    ---
    package com.acme.shop.application
    class PlaceOrder {
        operator fun invoke(id: Int) = id
        fun cancel(id: Int) = id
    }
    ---
    package com.acme.shop.domain
    import org.springframework.data.annotation.Id
    data class Order(@Id var id: Int)
    ---
    package com.acme.shop.infrastructure
    class InMemoryOrders
""".trimIndent() + "\n"

/** Splits on "---" lines like Java's String.split, which drops trailing empty parts. */
fun units(code: String): List<String> = code.split(Regex("---\\R")).dropLastWhile { it.isEmpty() }

// Tables

fun tables(): List<Callable<String>> {
    val probes = declaredProbes.toMutableMap()
    val withJava = LinkedHashSet<String>()
    val tasks = mutableListOf<Callable<String>>()
    for (line in skills.resolve("konsist-code/references/features.md").readLines()) {
        val cells = line.split("|").dropLastWhile { it.isEmpty() }
        if (cells.size == 4 && cells[2].trim() in versions) {
            val row = cells[1].trim()
            val since = cells[2].trim()
            val probe = probes.remove(row)
            tasks += Callable { if (probe == null) "No probe for the row in features.md: $row" else feature(row, since, probe) }
        } else if (cells.size == 3 && cells[1].trim() in versions.values) {
            withJava += cells[1].trim()
            tasks += Callable { javaVersion(cells[1].trim(), cells[2].trim().toInt()) }
        }
    }
    probes.keys.forEach { row -> tasks += Callable { "features.md has no row for the probe $row" } }
    if (withJava.isEmpty()) throw IllegalStateException("No table with Java versions found")
    return tasks
}

fun feature(row: String, since: String, probe: String): String {
    checks.incrementAndGet()
    val minors = versions.keys.toList()
    val before = minors[minors.indexOf(since) - 1]
    val now = contains(since, probe)
    val earlier = contains(before, probe)
    return if (now && !earlier) "" else "$row: expected new in $since, but $before: $earlier, $since: $now"
}

fun contains(minor: String, probe: String): Boolean {
    val parts = probe.split("#")
    val classFile = classFile(versions.getValue(minor), parts[0])
    if (classFile == null || parts.size == 1) return classFile != null
    // The name as it is stored in the constant pool of a class file. Names of parameters are there for Kotlin metadata.
    val name = parts[1]
    val constant = "\u0001" + (name.length shr 8).toChar() + (name.length and 0xff).toChar() + name
    return String(classFile, Charsets.ISO_8859_1).contains(constant)
}

fun javaVersion(version: String, expected: Int): String {
    checks.incrementAndGet()
    val actual = classFile(version, "Konsist")!![7] - 44
    return if (actual == expected) "" else "Konsist $version is compiled for Java $actual, not $expected"
}

fun classFile(version: String, name: String): ByteArray? = ZipFile(konsist(version).toFile()).use { zip ->
    zip.getEntry("com/lemonappdev/konsist/api/" + name.replace('.', '/') + ".class")?.let { zip.getInputStream(it).readAllBytes() }
}

// Examples

fun examples(clean: Path, broken: Path): List<Callable<String>> {
    val block = Regex("```kotlin\\R(// konsist: (\\d\\.\\d+)\\R.*?)```", RegexOption.DOT_MATCHES_ALL)
    val minors = versions.keys.toList()
    val sources = LinkedHashMap<String, StringBuilder>()
    Files.walk(skills).use { files ->
        for (file in files.filter { it.toString().endsWith(".md") }.sorted().toList()) {
            for (match in block.findAll(file.readText())) {
                for (minor in minors.subList(minors.indexOf(match.groupValues[2]), minors.size)) {
                    sources.getOrPut(minor) { StringBuilder() }.append(match.groupValues[1]).append("---\n")
                }
            }
        }
    }
    if (sources.isEmpty()) throw IllegalStateException("No examples found")
    return sources.map { (minor, code) -> Callable { run(code.toString(), minor, clean, broken) } }
}

/** One compiler run for all examples of a version, because the start of the compiler takes most of the time. */
fun run(code: String, minor: String, clean: Path, broken: Path): String {
    val work = Files.createTempDirectory(cache, "examples")
    val classes = work.resolve("classes")
    val arguments = mutableListOf(
        java, "-cp", kotlinClassPath(newestKotlin), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-language-version", "2.1", "-api-version", "2.0", "-jvm-target", "17",
        "-Xskip-metadata-version-check", "-d", classes.toString(), "-cp",
        classPath(kotlinClassPath(newestKotlin), konsist(versions.getValue(minor)), download(junit)),
    )
    for (example in units(code)) {
        checks.incrementAndGet()
        arguments += work.resolve("Example${arguments.size}.kt").also { it.writeText(example) }.toString()
    }
    val compiled = execute(arguments, work)
    if (compiled.exitCode != 0) return "An example does not compile with Konsist $minor:\n${compiled.output}"
    // Konsist 0.17 works only with a Kotlin compiler from its own time.
    val libraries = classPath(kotlinClassPath(if (minor == "0.17") "2.0.21" else newestKotlin), konsist(versions.getValue(minor)), download(junit))
    val passed = tests(libraries, classes, clean)
    if (!passed.matches(Regex("(?s).*\\[ +[1-9]\\d* tests successful.*")) || !passed.matches(Regex("(?s).*\\[ +0 tests failed.*"))) {
        return "A test fails for clean code with Konsist $minor:\n$passed"
    }
    val failed = tests(libraries, classes, broken)
    if (!failed.matches(Regex("(?s).*\\[ +0 tests successful.*")) || !failed.matches(Regex("(?s).*\\[ +[1-9]\\d* tests failed.*"))) {
        return "A test passes for broken code with Konsist $minor:\n$failed"
    }
    return ""
}

fun tests(libraries: String, classes: Path, project: Path): String = execute(
    listOf(
        java, "-cp", classPath(libraries, classes), "org.junit.platform.console.ConsoleLauncher", "execute",
        "--scan-class-path", classes.toString(), "--details", "tree", "--disable-ansi-colors",
    ),
    project,
).output

/** A project with one file for each unit. Konsist finds its root because of gradlew, and from 1.0 also needs the settings file. */
fun fixture(name: String, code: String): Path {
    val project = Files.createTempDirectory(cache, name)
    Files.createFile(project.resolve("gradlew"))
    Files.createFile(project.resolve("settings.gradle.kts"))
    for (unit in units(code)) {
        val directory = project.resolve("src/main/kotlin").resolve(unit.lines().first().substring(8).replace('.', '/'))
        Files.createDirectories(directory).resolve("Code.kt").writeText(unit)
    }
    return project
}

data class Result(val exitCode: Int, val output: String)

fun execute(command: List<String>, directory: Path): Result {
    val log = Files.createTempFile(cache, "log", ".txt")
    val process = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(3, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 3 minutes: $command")
    }
    return Result(process.exitValue(), log.readText())
}

// Artifacts

fun classPath(vararg entries: Any): String = entries.joinToString(File.pathSeparator)

fun konsist(version: String): Path = download("com/lemonappdev/konsist/$version/konsist-$version")

fun kotlinClassPath(version: String): String {
    val jars = mutableListOf<Any>()
    for (artifact in listOf("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-script-runtime", "kotlin-reflect")) {
        jars.add(download("org/jetbrains/kotlin/$artifact/$version/$artifact-$version"))
    }
    jars.add(download("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0"))
    jars.add(download("org/jetbrains/annotations/13.0/annotations-13.0"))
    jars.add(download("org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330"))
    return classPath(*jars.toTypedArray())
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
val cleanProject = fixture("clean", clean)
val brokenProject = fixture("broken", broken)
val tasks = tables() + examples(cleanProject, brokenProject)
val errors = mutableListOf<String>()
Executors.newFixedThreadPool(4).use { pool ->
    for (result in pool.invokeAll(tasks)) if (result.get().isNotEmpty()) errors += result.get()
}
errors.forEach(System.err::println)
println("${versions.size} Konsist versions, ${checks.get()} checks, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
