#!/usr/bin/env kotlin
/*
 * Checks the simplify-dependencies skill against Maven Central. Run from the repository root with JDK 21 or newer:
 * kotlin tests/simplify/VerifyDependencies.main.kts
 *
 * It downloads POMs and JARs and keeps them in the temp directory. It only reads them; the one exception is the ASM class
 * Opcodes, which it loads without running any of its code, to read its constants.
 *
 * - The version table: the ASM version that each maven-dependency-plugin version uses, the newest Java version that ASM
 *   reads, and the Spring Boot lines whose parent manages that plugin version.
 * - The ASM table, the parameters and the version that added each one, the Maven version that 3.7.0 needs, and the report
 *   section that 3.3.0 added.
 * - The command in the skill uses the newest version of the table, and the version for older Maven needs less.
 * - Every OpenRewrite recipe that the skill names exists.
 */

import java.io.IOException
import java.net.URI
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Arrays
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.system.exitProcess

val skillDir: Path = Path.of("plugins/simplify/skills/simplify-dependencies")
val central = "https://repo1.maven.org/maven2/"
val pluginPath = "org/apache/maven/plugins/maven-dependency-plugin"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify")
val bootLines = listOf("2.0", "2.1", "2.2", "2.3", "2.4", "2.5", "2.6", "2.7", "3.0", "3.1", "3.2", "3.3", "3.4", "3.5", "4.0", "4.1", "4.2")
val bootPatch = LinkedHashMap<String, String>()
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun minor(version: String): String = version.split(".").let { it[0] + "." + it[1] }

/** "2.1 to 2.5", "2.7, 3.0" or an empty cell, as a set of Spring Boot lines. */
fun expand(cell: String): Set<String> {
    val lines = TreeSet<String>()
    for (part in if (cell.isBlank()) emptyList() else cell.split(", ")) {
        val range = part.split(" to ")
        val from = bootLines.indexOf(range.first())
        val to = bootLines.indexOf(range.last())
        require(from >= 0 && to >= 0) { "Unknown Spring Boot line in $cell" }
        lines += bootLines.subList(from, to + 1)
    }
    return lines
}

fun names(cell: String): List<String> = Regex("`(\\w+)`").findAll(cell).map { it.groupValues[1] }.toList()

/** The newest patch of each Spring Boot line, sorted by line, to the version of maven-dependency-plugin it manages. */
fun bootVersions(): TreeMap<String, String> {
    val all = versions("org/springframework/boot/spring-boot-dependencies")
    val result = TreeMap<String, String>(compareBy { bootLines.indexOf(it) })
    for (line in bootLines) {
        val version = all.filter { it.matches(Regex(Regex.escape(line) + "\\.\\d+(\\.RELEASE)?")) }.maxBy { it.split(".")[2].toInt() }
        val pom = download("org/springframework/boot/spring-boot-dependencies/$version/spring-boot-dependencies-$version.pom").readText()
        result[line] = property(pom, "maven-dependency-plugin.version")
        bootPatch[line] = version
    }
    return result
}

/** Recipe names: Java recipe classes and declarative recipes in META-INF/rewrite. */
fun recipes(artifacts: List<String>): Set<String> {
    val names = TreeSet<String>()
    for (artifact in artifacts) {
        val version = release(artifact)
        val name = artifact.substringAfterLast('/')
        ZipFile(download("$artifact/$version/$name-$version.jar").toFile()).use { zip ->
            for (entry in zip.entries().toList()) {
                val path = entry.name
                if (path.endsWith(".class") && '$' !in path) names += path.replace('/', '.').replace(".class", "")
                if (path.startsWith("META-INF/rewrite/") && path.endsWith(".yml")) {
                    Regex("(?m)^name: (\\S+)").findAll(String(zip.getInputStream(entry).readAllBytes(), Charsets.UTF_8)).forEach { names += it.groupValues[1] }
                }
            }
        }
    }
    return names
}

/** The ASM version that a plugin version uses: its own dependency on ASM, else the one of maven-dependency-analyzer. */
fun asmOf(plugin: String): String {
    val pom = download("$pluginPath/$plugin/maven-dependency-plugin-$plugin.pom").readText()
    dependency(pom, "org.ow2.asm", "asm")?.let { return it }
    val analyzer = dependency(pom, "org.apache.maven.shared", "maven-dependency-analyzer")
    val analyzerPom = download("org/apache/maven/shared/maven-dependency-analyzer/$analyzer/maven-dependency-analyzer-$analyzer.pom").readText()
    return dependency(analyzerPom, "org.ow2.asm", "asm")!!
}

/** The newest Java version that ASM names in its Opcodes, such as V25 or V1_8. Loads the class without running it. */
fun maxJava(asm: String): Int {
    val jar = download("org/ow2/asm/asm/$asm/asm-$asm.jar")
    URLClassLoader(arrayOf(jar.toUri().toURL()), null).use { loader ->
        val opcodes = Class.forName("org.objectweb.asm.Opcodes", false, loader)
        val field = Regex("V(?:1_)?(\\d+)")
        return opcodes.fields.mapNotNull { field.matchEntire(it.name)?.groupValues?.get(1)?.toInt() }.maxOrNull() ?: 0
    }
}

fun pluginJar(version: String): Path = download("$pluginPath/$version/maven-dependency-plugin-$version.jar")

fun pluginXml(version: String): String = ZipFile(pluginJar(version).toFile()).use { zip ->
    String(zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes(), Charsets.UTF_8)
}

fun requiredMaven(version: String): String = tag(pluginXml(version), "requiredMavenVersion")

fun parameters(version: String): Set<String> {
    val mojo = Regex("<mojo>(.*?)</mojo>", RegexOption.DOT_MATCHES_ALL).findAll(pluginXml(version))
        .map { it.groupValues[1] }.first { "<goal>analyze-only</goal>" in it }
    return Regex("<parameter>\\s*<name>([^<]+)</name>").findAll(mojo).mapTo(TreeSet()) { it.groupValues[1] }
}

fun jarContains(jar: Path, text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    ZipFile(jar.toFile()).use { zip ->
        for (entry in zip.entries().toList()) {
            val content = zip.getInputStream(entry).readAllBytes()
            for (i in 0..content.size - bytes.size) {
                if (Arrays.equals(content, i, i + bytes.size, bytes, 0, bytes.size)) return true
            }
        }
    }
    return false
}

/** The rows of the first table whose header starts with [header], without the header. */
fun table(file: Path, header: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var inside = false
    for (line in file.readLines()) {
        if (line.startsWith("| $header |")) {
            inside = true
        } else if (inside && line.startsWith("|---")) {
            continue
        } else if (inside && line.startsWith("|")) {
            rows += line.substring(1, line.length - 1).split(Regex("""(?<!\\)\|""")).map { it.trim() }
        } else if (inside) {
            break
        }
    }
    if (rows.isEmpty()) throw IllegalStateException("No table $header in $file")
    return rows
}

fun row(table: List<List<String>>, first: String): List<String> = table.firstOrNull { it[0] == first } ?: throw IllegalStateException("No row $first")

fun versions(artifact: String): List<String> {
    val metadata = download("$artifact/maven-metadata.xml").readText()
    return Regex("<version>([^<]+)</version>").findAll(metadata).map { it.groupValues[1] }
        .filter { !it.matches(Regex(".*(-M\\d|-RC|-alpha|-beta|SNAPSHOT|\\.M\\d|\\.RC\\d).*")) }.toList()
}

fun release(artifact: String): String = tag(download("$artifact/maven-metadata.xml").readText(), "release")

/**
 * The version of a dependency, with a property of the same POM filled in, or null. The first match wins, so an entry in
 * dependencyManagement, which also sets the version of transitive dependencies, comes before the dependencies.
 */
fun dependency(pom: String, group: String, artifact: String): String? {
    for (dependency in Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL).findAll(pom)) {
        val body = dependency.groupValues[1]
        if (tag(body, "groupId") == group && tag(body, "artifactId") == artifact) {
            val version = tag(body, "version")
            return if (version.startsWith("\${")) property(pom, version.substring(2, version.length - 1)) else version
        }
    }
    return null
}

fun property(pom: String, name: String): String =
    Regex("<" + Regex.escape(name) + ">([^<]+)<").find(pom)?.groupValues?.get(1) ?: throw IllegalStateException("No property $name")

fun tag(xml: String, name: String): String = Regex("<$name>\\s*([^<]*?)\\s*</$name>").find(xml)?.groupValues?.get(1) ?: ""

/** Metadata is loaded again once a day; everything else is kept. */
fun download(path: String): Path {
    val target = cache.resolve(path.replace('/', '_'))
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    val part = Files.createTempFile(cache, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

Files.createDirectories(cache)
val analyze: Path = skillDir.resolve("references/analyze.md")
val skill = skillDir.resolve("SKILL.md").readText()

val releases = versions(pluginPath).filter { it.startsWith("3.") }
val bootVersions = bootVersions()

// The version table.
val versionTable = table(analyze, "maven-dependency-plugin")
val listed = mutableListOf<String>()
for (row in versionTable) {
    val version = row[0]
    listed += version
    check(version in releases, "maven-dependency-plugin $version does not exist")
    val newestPatch = releases.lastOrNull { minor(it) == minor(version) } ?: version
    if (newestPatch != version) notes += "NOTE: maven-dependency-plugin $newestPatch is newer than $version"
    val java = maxJava(asmOf(version))
    check(row[1] == java.toString(), "maven-dependency-plugin $version reads up to Java $java, the table says ${row[1]}")
    val lines = bootVersions.filterValues { it == version }.keys.toCollection(TreeSet())
    check(lines == expand(row[2]), "Spring Boot parents with maven-dependency-plugin $version: $lines, the table says ${row[2]}")
}
releases.map(::minor).distinct().filter { minor -> listed.none { minor(it) == minor } }
    .forEach { notes += "NOTE: maven-dependency-plugin $it is not in the version table" }
bootVersions.values.filter { it !in listed }.distinct()
    .forEach { problems += "A Spring Boot parent uses maven-dependency-plugin $it, which is not in the table" }

// Maven requirement and the command in the skill.
check(requiredMaven("3.7.0") == "3.6.3", "maven-dependency-plugin 3.7.0 should need Maven 3.6.3")
check(requiredMaven("3.6.1") != "3.6.3", "maven-dependency-plugin 3.6.1 should need less than Maven 3.6.3")
val newest = listed.last()
check("maven-dependency-plugin:$newest:analyze-only" in skill, "The command in SKILL.md should use $newest")
check("reads Java up to ${versionTable.last()[1]}" in skill, "SKILL.md should say that $newest reads Java up to ${versionTable.last()[1]}")
check("Version $newest needs Maven ${requiredMaven(newest)}" in skill, "SKILL.md should say that $newest needs Maven ${requiredMaven(newest)}")
val older = row(versionTable, "3.6.1")
check("use 3.6.1, which reads Java up to ${older[1]}" in skill, "SKILL.md should say that 3.6.1 reads Java up to ${older[1]}")

// The report section for test-only dependencies.
val section = "Non-test scoped test only dependencies found"
val firstWithSection = releases.firstOrNull { jarContains(pluginJar(it), section) }
check("Reported from $firstWithSection |" in skill, "SKILL.md should say that $firstWithSection added \"$section\"")

// Overriding the version through the Spring Boot parent.
val newestBoot = bootPatch.getValue(bootVersions.lastKey())
val bootPom = download("org/springframework/boot/spring-boot-dependencies/$newestBoot/spring-boot-dependencies-$newestBoot.pom").readText()
check(
    "<version>\${maven-dependency-plugin.version}</version>" in bootPom,
    "spring-boot-dependencies should manage the plugin with the property maven-dependency-plugin.version",
)

// The ASM table.
for (row in table(analyze, "ASM")) {
    val java = maxJava(row[0])
    check(row[1] == java.toString(), "ASM ${row[0]} reads up to Java $java, the table says ${row[1]}")
}

// Parameters.
val parametersByVersion = LinkedHashMap<String, Set<String>>()
for (version in releases) parametersByVersion[version] = parameters(version)
for (row in table(analyze, "Parameter")) {
    for (name in names(row[0])) {
        val first = parametersByVersion.entries.firstOrNull { name in it.value }?.key
        check(first != null && first == row[1], "The parameter $name came with ${first ?: "no version"}, the table says ${row[1]}")
    }
}

// OpenRewrite recipes.
val knownRecipes = recipes(listOf("org/openrewrite/rewrite-maven"))
Files.walk(skillDir).use { files ->
    for (file in files.filter { it.toString().endsWith(".md") }.toList()) {
        for (match in Regex("`(org\\.openrewrite\\.[\\w.]+\\.[A-Z]\\w*)`").findAll(file.readText())) {
            check(match.groupValues[1] in knownRecipes, "No recipe ${match.groupValues[1]} in $file")
        }
    }
}

notes.forEach(::println)
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
