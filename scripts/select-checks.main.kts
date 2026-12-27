#!/usr/bin/env kotlin
/*
 * Chooses the checks under tests/ that CI runs, and prints them as the JSON matrix of .github/workflows/validate.yml.
 *
 *   kotlin scripts/select-checks.main.kts all              every check
 *   git diff --name-only A B | kotlin scripts/select-checks.main.kts
 *                                                         the checks that the changed files, one per line, can affect
 *
 * A changed file affects the checks of its folder under tests/, the checks that name its plugin as "plugins/NAME", and the
 * checks that walk all of Path.of("plugins") when it is a plugin file. Markdown outside plugins/ and tests/ and the marketplace,
 * which validate.main.kts reads, affect no check. Any other file, such as this script or the workflow, runs every check.
 */

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.system.exitProcess

// The checks that need JDK 21; the others run on JDK 25.
val jdk21 = setOf(
    "apache-camel/VerifyApacheCamel",
    "clean-design/VerifyCleanDesign",
    "flowable/VerifyFlowable",
    "gradle/VerifyGradle",
    "kotlin/VerifyFeatures",
    "simplify/VerifyKotlin",
    "spring-test/VerifyLegacy",
)

// The checks whose downloads CI does not cache: 1.2, 1.9 and 0.9 GB, so that the others fit in the 10 GB of the repository's caches.
val uncached = setOf(
    "gradle/VerifyGradle",
    "ksp/VerifyKsp",
    "openrewrite/VerifyOpenRewrite",
)

class Check(val script: Path) {
    val name = "${script.parent.name}/${script.name.removeSuffix(".main.kts")}"
    val text = script.readText()
    val plugins = Regex("\"plugins/([a-z0-9-]+)").findAll(text).map { it.groupValues[1] }.toSet() + script.parent.name
    val walksAllPlugins = "Path.of(\"plugins\")" in text
    // The folder in java.io.tmpdir where the check keeps its downloads, which CI caches.
    val jdk = if (name in jdk21) 21 else 25
    val cache = if (name in uncached) "" else
        Regex("Path\\.of\\(System\\.getProperty\\(\"java\\.io\\.tmpdir\"\\), \"(verify-[a-z0-9-]+)\"\\)").find(text)?.groupValues?.get(1).orEmpty()

    fun affectedBy(file: String): Boolean {
        if (file.startsWith("tests/")) return file.startsWith("tests/${script.parent.name}/")
        val plugin = Regex("^plugins/([^/]+)/").find(file)?.groupValues?.get(1) ?: return false
        return walksAllPlugins || plugin in plugins
    }

    fun json() = """{"check":"tests/$name.main.kts","name":"$name","id":"${name.replace('/', '-')}","jdk":$jdk,"cache":"$cache"}"""
}

fun affectsNoCheck(file: String) = file.endsWith(".md") || file == ".github/plugin/marketplace.json"

val checks = Files.list(Path.of("tests")).use { dirs -> dirs.filter(Files::isDirectory).toList() }
    .flatMap { dir -> Files.list(dir).use { files -> files.filter { it.name.endsWith(".main.kts") }.toList() } }
    .map(::Check)
    // The longest checks are the largest scripts: they start first, while the runners are limited.
    .sortedByDescending { it.text.length }

val unknown = (jdk21 + uncached) - checks.map { it.name }.toSet()
if (unknown.isNotEmpty()) {
    System.err.println("jdk21 or uncached names checks that do not exist: $unknown")
    exitProcess(2)
}

val selected = if (args.firstOrNull() == "all") {
    System.err.println("Every check")
    checks
} else {
    val changed = generateSequence(::readLine).map(String::trim).filter(String::isNotEmpty).toList()
    val everything = changed.filter { !it.startsWith("plugins/") && !it.startsWith("tests/") && !affectsNoCheck(it) }
    if (everything.isNotEmpty()) {
        System.err.println("Every check, for ${everything.joinToString()}")
        checks
    } else {
        System.err.println("The checks that ${changed.size} changed files can affect")
        checks.filter { check -> changed.any(check::affectedBy) }
    }
}
System.err.println("${selected.size} of ${checks.size} checks: ${selected.joinToString { it.name }}")
println(selected.joinToString(",", "[", "]") { it.json() })
