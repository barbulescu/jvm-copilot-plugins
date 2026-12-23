#!/usr/bin/env kotlin
/*
 * Checks the detekt plugin against detekt itself. Run from the repository root with JDK 21 or newer:
 * kotlin tests/detekt/VerifyConfig.main.kts
 *
 * It downloads detekt 1.23.8, detekt 2 and a Kotlin compiler from Maven Central (about 230 MB, kept in the temp directory) and
 * checks the SHA-256.
 *
 * - The tables for detekt.yml in to-2.0.md (renamed, removed and moved rules, renamed keys, rules that now need types, rules that
 *   are active by default now) are complete: they are the same as the difference between the two versions.
 * - Every YAML block in the skills that starts with "# detekt: 2" is valid. Each active rule reports something for the broken
 *   example code, and nothing for the clean example code.
 * - Every Kotlin block that starts with "// detekt: 2" compiles, and its rules report something. A rule that needs types reports
 *   nothing in light mode.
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
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/detekt/skills")
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-detekt")
val central = "https://repo1.maven.org/maven2/"
val java = System.getProperty("java.home") + "/bin/java"
val detekt1 = "io/gitlab/arturbosch/detekt/detekt-cli/1.23.8/detekt-cli-1.23.8-all"
val detekt2 = "dev/detekt/detekt-cli/2.0.0-alpha.8/detekt-cli-2.0.0-alpha.8-all"

/** The version that detekt 2 is built with. */
val kotlinVersion = "2.5.0"

/** File name without .jar to the SHA-256. */
val sha256: Map<String, String> = """
    ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478 annotations-13.0
    3afe89a11120303c73c9bdda3d8fe558dd9070a6937d27819ddc04b275381245 detekt-cli-1.23.8-all
    ccd64e300167dea08270c51b67d5aee0cf1d5f89b1be9f03da8a9dfd4f7dcc4c detekt-cli-2.0.0-alpha.8-all
    16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81 kotlin-compiler-embeddable-2.5.0
    ab765c9368e133d98b6de21f90c629248733b1a844147d0631321e4a79d8ca75 kotlin-reflect-2.5.0
    a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21 kotlin-script-runtime-2.5.0
    6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7 kotlin-stdlib-2.5.0
    ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a kotlinx-coroutines-core-jvm-1.9.0
""".trimIndent().lines().associate { it.split(" ").let { parts -> parts[1] to parts[0] } }

/** Follows all rules in the examples. */
val clean = """
    package com.acme.shop.domain
    import java.time.Clock
    import java.time.Instant
    data class Order(val id: Int, val created: Instant)
    class Orders(private val clock: Clock) { fun create(id: Int) = Order(id, Instant.now(clock)) }
    ---
    package com.acme.shop.web
    import com.acme.shop.domain.Orders
    class OrderController(private val orders: Orders) { fun post(id: Int) = orders.create(id) }
""".trimIndent() + "\n"

/** Breaks every rule in the examples. */
val broken = """
    package com.acme.shop.domain
    import com.acme.shop.infrastructure.OrderTable
    import java.time.Instant
    data class Order(var id: Int, val table: OrderTable, val created: Instant = Instant.now())
    class Money(val amount: Int, val cents: Int, val currency: String, val country: String, val bank: String, val iban: String) {
        private val unused = 1
        init { if (amount < 0) throw IllegalStateException("negative") }
    }
    fun length(text: String?): Int = text!!.length
    fun count(a: Int, b: Int, c: Int): Int {
        var result = 0
        for (i in 0..a) {
            if (i > b) {
                for (j in 0..c) {
                    if (j > i) {
                        while (result < j) {
                            if (result == 7) { result += 2 } else { result++ }
                        }
                    }
                }
            }
        }
        return result
    }
    ---
    package com.acme.shop.web
    import com.acme.shop.infrastructure.OrderTable
    class OrderController(private val table: OrderTable) {
        fun show() { println(table) }
        fun other() = com.acme.shop.domain.length("text")
        fun money(money: com.acme.shop.domain.Money) = money.amount
    }
    ---
    package com.acme.shop.infrastructure
    class OrderTable
""".trimIndent() + "\n"

// Tables

data class Rule(val ruleSet: String, val active: Boolean, val keys: MutableSet<String>, val needsTypes: Boolean)

fun tables(): List<Callable<String>> {
    val before = rules(detekt1, "RequiresTypeResolution")
    val after = rules(detekt2, "dev/detekt/api/RequiresAnalysisApi")
    val guide = skills.resolve("detekt-upgrade/references/to-2.0.md").readText()
    val renamed = LinkedHashMap<String, List<String>>()
    rows(guide, "### Renamed rules").forEach { renamed[names(it[0]).first()] = names(it[1]) }
    val removed = rows(guide, "### Removed rules").map { names(it[0]).first() }

    val gone = TreeSet(before.keys).apply { removeAll(after.keys) }
    val documentedGone = TreeSet(renamed.keys).apply { addAll(removed) }
    val wrongNames = renamed.values.flatten().filter { it !in after }.toCollection(TreeSet())

    val moved = TreeSet<String>()
    before.forEach { (name, rule) ->
        val now = after[name]
        if (now != null && now.ruleSet != rule.ruleSet) moved += "${rule.ruleSet} > $name > ${now.ruleSet}"
    }
    val documentedMoved = TreeSet<String>()
    rows(guide, "### Rules in the new rule set").forEach { cells ->
        names(cells[1]).forEach { documentedMoved += "${names(cells[0]).first()} > $it > standard-library" }
    }

    val keys = TreeSet<String>()
    before.forEach { (name, rule) -> rule.keys.filter { key -> name in after && key !in after.getValue(name).keys }.forEach { keys += "$name > $it" } }
    val documentedKeys = TreeSet<String>()
    val wrongKeys = TreeSet<String>()
    for (cells in rows(guide, "### Renamed keys")) {
        val name = names(cells[0]).first()
        names(cells[1]).forEach { documentedKeys += "$name > $it" }
        names(cells[2]).filter { it !in after.getValue(name).keys }.forEach { wrongKeys += "$name > $it" }
    }

    // Names in 2.x to their names in 1.x.
    val origin = HashMap<String, String>()
    before.keys.filter { it in after }.forEach { origin[it] = it }
    renamed.forEach { (old, names) -> names.forEach { origin[it] = old } }
    val types = TreeSet<String>()
    val inactiveTypes = TreeSet<String>()
    val nowActive = TreeSet<String>()
    after.forEach { (name, rule) ->
        val old = origin[name]?.let { before[it] }
        // UnusedVariable is new. It only shares a row with UnusedPrivateFunction.
        if (old != null && rule.needsTypes && !old.needsTypes && name != "UnusedVariable") (if (rule.active) types else inactiveTypes) += name
        if (rule.active && (old == null || !old.active)) nowActive += name
    }
    val typesText = section(guide, "### Rules that now need types").split("The same is true")
    val inactiveDocumented = TreeSet(names(typesText[1].split("\n\n")[0]))
    val activeDocumented = TreeSet(names(typesText[0].split(":**")[1]))
    val nowActiveDocumented = TreeSet(names(section(guide, "### Rules that are active by default now")))

    return listOf(
        Callable { compare("Renamed and removed rules", gone, documentedGone) },
        Callable { compare("New names of rules that do not exist", setOf(), wrongNames) },
        Callable { compare("Moved rules", moved, documentedMoved) },
        Callable { compare("Renamed keys", keys, documentedKeys) },
        Callable { compare("New keys that do not exist", setOf(), wrongKeys) },
        Callable { compare("Rules that now need types, active", types, activeDocumented) },
        Callable { compare("Rules that now need types, inactive", inactiveTypes, inactiveDocumented) },
        Callable { compare("Rules that are active by default now", nowActive, nowActiveDocumented) },
    )
}

fun compare(table: String, detekt: Set<String>, guide: Set<String>): String {
    val missing = TreeSet(detekt).apply { removeAll(guide) }
    val wrong = TreeSet(guide).apply { removeAll(detekt) }
    return if (missing.isEmpty() && wrong.isEmpty()) "" else "$table in to-2.0.md: missing $missing, wrong $wrong"
}

/** The rules from the default configuration. A rule needs types if its class has the marker in its constant pool. */
fun rules(detekt: String, marker: String): Map<String, Rule> {
    val rules = LinkedHashMap<String, Rule>()
    ZipFile(download(detekt).toFile()).use { zip ->
        val needTypes = HashSet<String>()
        for (entry in zip.stream().filter { it.name.matches(Regex(".*detekt/rules/.*/\\w+\\.class")) }.toList()) {
            if (String(zip.getInputStream(entry).readAllBytes(), Charsets.ISO_8859_1).contains(marker)) {
                needTypes += entry.name.replace(Regex(".*/|\\.class"), "")
            }
        }
        var ruleSet = ""
        var rule = ""
        for (line in String(zip.getInputStream(zip.getEntry("default-detekt-config.yml")).readAllBytes()).lines()) {
            if (line.matches(Regex("[\\w-]+:\\s*"))) {
                ruleSet = line.trim().replace(":", "")
            } else if (line.matches(Regex("  \\w+:\\s*"))) {
                rule = line.trim().replace(":", "")
            } else if (line.matches(Regex("    active: \\w+\\s*"))) {
                rules[rule] = Rule(ruleSet, "true" in line, LinkedHashSet(), rule in needTypes)
            } else if (line.matches(Regex("    \\w+:.*")) && rule in rules) {
                rules.getValue(rule).keys += line.trim().split(":")[0]
            }
        }
    }
    return rules
}

fun section(guide: String, heading: String): String {
    val start = guide.indexOf("\n" + heading)
    if (start < 0) throw IllegalStateException("No section $heading")
    val end = guide.indexOf("\n##", start + heading.length)
    return guide.substring(start, if (end < 0) guide.length else end)
}

/** Table cells, like Java's String.split, which drops trailing empty cells. */
fun rows(guide: String, heading: String): List<List<String>> {
    val rows = section(guide, heading).lines().filter { it.startsWith("| `") }.map { it.substring(1).split("|").dropLastWhile { cell -> cell.isEmpty() } }
    if (rows.isEmpty()) throw IllegalStateException("No table in $heading")
    return rows
}

fun names(text: String): List<String> = Regex("`([\\w-]+)`").findAll(text).map { it.groupValues[1] }.toList()

// Examples

fun examples(clean: Path, broken: Path): List<Callable<String>> {
    val tasks = mutableListOf<Callable<String>>()
    Files.walk(skills).use { files ->
        for (file in files.filter { it.toString().endsWith(".md") }.sorted().toList()) {
            val text = file.readText()
            for (yaml in blocks(text, "```yaml\\R(# detekt: 2\\R.*?)```")) tasks += Callable { config(file, yaml, clean, broken) }
            for (kotlin in blocks(text, "```kotlin\\R(// detekt: 2\\R.*?)```")) tasks += Callable { customRules(file, kotlin, clean, broken) }
        }
    }
    if (tasks.size < 2) throw IllegalStateException("No examples found")
    return tasks
}

fun blocks(text: String, pattern: String): List<String> = Regex(pattern, RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }.toList()

fun config(file: Path, yaml: String, clean: Path, broken: Path): String {
    val config = Files.createTempDirectory(cache, "config").resolve("detekt.yml").also { it.writeText(yaml) }
    val active = Regex("^  ([\\w/]+):\\R    active: true", RegexOption.MULTILINE).findAll(yaml).mapTo(TreeSet()) { it.groupValues[1] }
    val problem = expect(active, detekt(broken, config, "full"), "broken code")
    val message = if (problem.isEmpty()) expect(setOf(), detekt(clean, config, "full"), "clean code") else problem
    return if (message.isEmpty()) "" else "$file: $message"
}

fun customRules(file: Path, kotlin: String, clean: Path, broken: Path): String {
    val work = Files.createTempDirectory(cache, "rules")
    val source = work.resolve("Rules.kt").also { it.writeText(kotlin) }
    val classes = work.resolve("classes")
    val compiled = execute(
        listOf(
            java, "-cp", kotlinClassPath(), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
            "-jvm-target", "17", "-d", classes.toString(), "-cp",
            download(detekt2).toString() + File.pathSeparator + download(kotlinPath("kotlin-stdlib")), source.toString(),
        ),
    )
    if (compiled.exitCode != 0) return "$file: the rules do not compile:\n${compiled.output}"
    val ruleSet = find("RuleSetId\\(\"(\\w+)\"\\)", kotlin)
    val service = Files.createDirectories(classes.resolve("META-INF/services")).resolve("dev.detekt.api.RuleSetProvider")
    service.writeText(find("package (\\S+)", kotlin) + "." + find("class (\\w+) : RuleSetProvider", kotlin))
    val jar = zip(classes, work.resolve("rules.jar"))

    val all = TreeSet<String>()
    val light = TreeSet<String>()
    val yaml = StringBuilder("$ruleSet:\n")
    for (rule in Regex("class (\\w+)\\(config: Config\\) : Rule\\((.*)").findAll(kotlin)) {
        all += rule.groupValues[1]
        if ("RequiresAnalysisApi" !in rule.groupValues[2]) light += rule.groupValues[1]
        yaml.append("  ").append(rule.groupValues[1]).append(":\n    active: true\n")
    }
    val config = work.resolve("detekt.yml").also { it.writeText(yaml) }
    for (
        problem in listOf(
            expect(all, detekt(broken, config, "full", "--plugins", jar.toString()), "broken code"),
            expect(light, detekt(broken, config, "light", "--plugins", jar.toString()), "broken code in light mode"),
            expect(setOf(), detekt(clean, config, "full", "--plugins", jar.toString()), "clean code"),
        )
    ) {
        if (problem.isNotEmpty()) return "$file: $problem"
    }
    return ""
}

fun find(pattern: String, text: String): String = Regex(pattern).find(text)?.groupValues?.get(1) ?: throw IllegalStateException("Not found: $pattern")

fun expect(rules: Set<String>, result: Result, code: String): String {
    val reported = Regex("^[ew]: .* \\[([\\w/]+)]\$", RegexOption.MULTILINE).findAll(result.output).mapTo(TreeSet()) { it.groupValues[1] }
    val ended = result.exitCode == 0 || result.exitCode == 2
    return if (ended && reported == rules && "compiler errors found" !in result.output) {
        ""
    } else {
        "expected findings of $rules for $code, but got $reported, exit code ${result.exitCode}:\n${result.output}"
    }
}

fun detekt(project: Path, config: Path, mode: String, vararg more: String): Result {
    val command = mutableListOf(
        java, "-Xmx1g", "-jar", download(detekt2).toString(), "--input", project.toString(),
        "--config", config.toString(), "--analysis-mode", mode, "--classpath", download(kotlinPath("kotlin-stdlib")).toString(),
        "--jvm-target", "17",
    )
    command += more
    return execute(command)
}

fun fixture(name: String, code: String): Path {
    val project = Files.createTempDirectory(cache, name)
    for (unit in code.split(Regex("---\\R")).dropLastWhile { it.isEmpty() }) {
        val directory = project.resolve("src/main/kotlin").resolve(unit.lines().first().substring(8).replace('.', '/'))
        Files.createDirectories(directory).resolve("Code.kt").writeText(unit)
    }
    return project
}

data class Result(val exitCode: Int, val output: String)

fun execute(command: List<String>): Result {
    val log = Files.createTempFile(cache, "log", ".txt")
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(3, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 3 minutes: $command")
    }
    return Result(process.exitValue(), log.readText())
}

// Artifacts

fun zip(directory: Path, target: Path): Path {
    ZipOutputStream(Files.newOutputStream(target)).use { out ->
        Files.walk(directory).use { files ->
            for (file in files.filter { Files.isRegularFile(it) }.toList()) {
                out.putNextEntry(ZipEntry(directory.relativize(file).toString().replace(File.separatorChar, '/')))
                Files.copy(file, out)
            }
        }
    }
    return target
}

fun kotlinPath(artifact: String) = "org/jetbrains/kotlin/$artifact/$kotlinVersion/$artifact-$kotlinVersion"

/** The class path of the Kotlin compiler. */
fun kotlinClassPath(): String = listOf(
    kotlinPath("kotlin-compiler-embeddable"), kotlinPath("kotlin-stdlib"), kotlinPath("kotlin-script-runtime"), kotlinPath("kotlin-reflect"),
    "org/jetbrains/annotations/13.0/annotations-13.0", "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0",
).joinToString(File.pathSeparator) { download(it).toString() }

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
val tableTasks = tables()
val tasks = tableTasks + examples(fixture("clean", clean), fixture("broken", broken))
val errors = mutableListOf<String>()
// Each detekt process needs about 1 GB.
Executors.newFixedThreadPool(2).use { pool ->
    for (result in pool.invokeAll(tasks)) if (result.get().isNotEmpty()) errors += result.get()
}
errors.forEach(System.err::println)
println("${tableTasks.size} tables, ${tasks.size - tableTasks.size} examples, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
