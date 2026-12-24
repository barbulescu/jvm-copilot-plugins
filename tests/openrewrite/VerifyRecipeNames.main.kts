#!/usr/bin/env kotlin
/*
 * Checks every OpenRewrite recipe that a skill names. Run from the repository root with any JDK from 17:
 * kotlin tests/openrewrite/VerifyRecipeNames.main.kts
 *
 * A command with `RELEASE` takes the newest release on Maven Central, so this reads the newest release of each recipe module
 * there. It checks that each recipe named in plugins/ exists, that each command names the module that has its recipe, that
 * a recipe said to come from a module is in it, that the short names next to a full one exist, that the recipes said to
 * include others do, that the versions named as tested exist, and the licenses. It prints a NOTE when a module has a newer
 * release than the version a skill names. Everything is cached in $TMPDIR/verify-recipe-names.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.system.exitProcess

val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-recipe-names")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0

// The modules whose recipes the skills name, with their path on Maven Central
val modules = mapOf(
    "rewrite-core" to "org/openrewrite/rewrite-core",
    "rewrite-java" to "org/openrewrite/rewrite-java",
    "rewrite-maven" to "org/openrewrite/rewrite-maven",
    "rewrite-gradle" to "org/openrewrite/rewrite-gradle",
    "rewrite-static-analysis" to "org/openrewrite/recipe/rewrite-static-analysis",
    "rewrite-migrate-java" to "org/openrewrite/recipe/rewrite-migrate-java",
    "rewrite-testing-frameworks" to "org/openrewrite/recipe/rewrite-testing-frameworks",
    "rewrite-spring" to "org/openrewrite/recipe/rewrite-spring",
)
val recipeName = Regex("`(org\\.openrewrite\\.[\\w.]+\\.[A-Z]\\w*)`")

class Module(val version: String, val recipes: Set<String>, val includes: Map<String, List<String>>, val license: String)

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = name == "maven-metadata.xml"
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) return target
    Files.createDirectories(cache)
    val part = Files.createTempFile(cache, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

fun versionsOf(path: String): List<String> =
    Regex("<version>(\\d+\\.\\d+\\.\\d+)</version>").findAll(download("$path/maven-metadata.xml").readText()).map { it.groupValues[1] }.toList()

fun compare(a: String, b: String): Int {
    val x = a.split(".").map { it.toInt() }
    val y = b.split(".").map { it.toInt() }
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = x.getOrElse(i) { 0 }
        val q = y.getOrElse(i) { 0 }
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun newest(path: String): String = versionsOf(path).maxWithOrNull { a, b -> compare(a, b) }!!

/** The recipe lists of the YAML recipes: the items at the first level of recipeList. */
fun includes(yaml: String): Map<String, List<String>> {
    val result = TreeMap<String, List<String>>()
    for (document in yaml.split(Regex("(?m)^---\\s*$"))) {
        val name = Regex("(?m)^name: (\\S+)").find(document)?.groupValues?.get(1) ?: continue
        val lines = document.lines()
        val start = lines.indexOfFirst { it.startsWith("recipeList:") }
        if (start < 0) continue
        val section = lines.drop(start + 1).takeWhile { it.isBlank() || it.startsWith(" ") || it.startsWith("-") }
        val indent = section.filter { it.trimStart().startsWith("- ") }.minOfOrNull { it.length - it.trimStart().length } ?: continue
        result[name] = section.filter { it.length - it.trimStart().length == indent && it.trimStart().startsWith("- ") }
            .map { it.trimStart().removePrefix("- ").trim().removeSuffix(":").trim() }
    }
    return result
}

fun load(name: String, path: String): Module {
    val version = newest(path)
    val artifact = path.substringAfterLast('/')
    val recipes = TreeSet<String>()
    val lists = TreeMap<String, List<String>>()
    ZipFile(download("$path/$version/$artifact-$version.jar").toFile()).use { zip ->
        for (entry in zip.entries().toList()) {
            if (entry.name.endsWith(".class") && '$' !in entry.name) recipes += entry.name.removeSuffix(".class").replace('/', '.')
            if (entry.name.startsWith("META-INF/rewrite/") && entry.name.endsWith(".yml")) {
                val yaml = zip.getInputStream(entry).readAllBytes().decodeToString()
                Regex("(?m)^name: (\\S+)").findAll(yaml).forEach { recipes += it.groupValues[1] }
                lists += includes(yaml)
            }
        }
    }
    val pom = download("$path/$version/$artifact-$version.pom").readText()
    val license = Regex("<license>\\s*<name>([^<]+)</name>").find(pom)?.groupValues?.get(1) ?: "missing"
    return Module(version, recipes, lists, license)
}

val loaded = modules.mapValues { (name, path) -> load(name, path) }
val all = loaded.values.flatMap { it.recipes }.toSet()
val graph = loaded.values.flatMap { it.includes.entries }.associate { it.key to it.value }

/** Whether [recipe] includes [other], directly or through the recipes it includes. */
fun contains(recipe: String, other: String, seen: MutableSet<String> = HashSet()): Boolean {
    if (!seen.add(recipe)) return false
    val children = graph[recipe] ?: return false
    return other in children || children.any { contains(it, other, seen) }
}

val files = Files.walk(Path.of("plugins")).use { walk -> walk.filter { it.toString().endsWith(".md") }.sorted().toList() }

for (file in files) {
    val text = file.readText()

    // Each recipe exists
    for (match in recipeName.findAll(text)) check(match.groupValues[1] in all, "$file: no recipe ${match.groupValues[1]} in the newest releases on Maven Central")

    // Each command names the module that has its recipe
    for (command in Regex("```bash\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }) {
        val coordinates = Regex("-Drewrite\\.recipeArtifactCoordinates=([\\w.-]+):([\\w.-]+):([\\w.-]+)").find(command)
        val active = Regex("-Drewrite\\.activeRecipes?=([\\w.,]+)").find(command)?.groupValues?.get(1)?.split(",") ?: continue
        if (coordinates == null && "gradlew" in command) continue
        if (coordinates == null) {
            for (recipe in active) check(recipe in loaded.getValue("rewrite-java").recipes || recipe in loaded.getValue("rewrite-maven").recipes || recipe in loaded.getValue("rewrite-core").recipes || !recipe.startsWith("org.openrewrite"),
                "$file: $recipe needs rewrite.recipeArtifactCoordinates")
            continue
        }
        val (group, artifact, version) = coordinates.destructured
        val module = loaded[artifact]
        if (group == "org.openrewrite.recipe") {
            check(module != null, "$file: the command names $artifact, which this check does not know")
            if (module == null) continue
            check(version == "RELEASE" || version in versionsOf(modules.getValue(artifact)), "$file: $artifact $version is not on Maven Central")
            if (version != "RELEASE" && version != module.version) notes += "$file names $artifact $version, Maven Central has ${module.version}"
            for (recipe in active) check(recipe in module.recipes, "$file: $recipe is not in $artifact ${module.version}")
        }
    }

    // A recipe said to come from a module is in it
    for (line in text.lines()) {
        val from = Regex("from `(rewrite-[\\w-]+)`").find(line)?.groupValues?.get(1) ?: continue
        val module = loaded[from] ?: continue
        for (match in recipeName.findAll(line)) check(match.groupValues[1] in module.recipes, "$file: ${match.groupValues[1]} is not in $from")
    }

    // The versions named as tested exist
    for (match in Regex("(rewrite-[\\w-]+)`? \\(?(\\d+\\.\\d+\\.\\d+)").findAll(text)) {
        val (artifact, version) = match.destructured
        val path = modules[artifact] ?: continue
        check(version in versionsOf(path), "$file: $artifact $version is not on Maven Central")
        if (version != loaded.getValue(artifact).version) notes += "$file names $artifact $version, Maven Central has ${loaded.getValue(artifact).version}"
    }
    for (match in Regex("[Tt]ested with version (\\d+\\.\\d+\\.\\d+)").findAll(text)) {
        val version = match.groupValues[1]
        check(loaded.values.any { it.version == version } || modules.values.any { version in versionsOf(it) }, "$file: no recipe module has the version $version")
    }

    // The license
    if ("Moderne Source Available License" in text) {
        for (match in Regex("-Drewrite\\.recipeArtifactCoordinates=org\\.openrewrite\\.recipe:([\\w-]+):").findAll(text)) {
            check(loaded[match.groupValues[1]]?.license == "Moderne Source Available License", "$file: ${match.groupValues[1]} should have the Moderne Source Available License")
        }
    }
}

// The short names next to a full one
val migrate = "org.openrewrite.java.migrate"
for (short in listOf("UpgradeToJava17", "UpgradeToJava21", "UpgradeToJava25")) check("$migrate.$short" in all, "No recipe $migrate.$short")
check("`UpgradeToJava17`" in Path.of("plugins/java/skills/java-upgrade/SKILL.md").readText(), "java-upgrade should name UpgradeToJava17")
val security = Path.of("plugins/spring-security/skills/spring-security-upgrade/SKILL.md").readText()
check("`_5_8`" in security && "UpgradeSpringSecurity_6_0` to `_6_5`" in security, "spring-security-upgrade should name the short names of the security recipes")
for (short in listOf("security5.UpgradeSpringSecurity_5_8") + (0..5).map { "security6.UpgradeSpringSecurity_6_$it" }) {
    check("org.openrewrite.java.spring.$short" in all, "No recipe org.openrewrite.java.spring.$short")
}
check("org.openrewrite.java.testing.junit5.JUnit5BestPractices" in all, "No recipe JUnit5BestPractices")

// The recipes said to include others
val boot4 = "org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0"
val includesClaims = listOf(
    Triple(boot4, "org.openrewrite.java.testing.junit6.JUnit5to6Migration", "junit-upgrade: UpgradeSpringBoot_4_0 includes the recipe for JUnit 6"),
    Triple(boot4, "org.openrewrite.java.jspecify.MigrateFromSpringFrameworkAnnotations", "jspecify and spring-boot-upgrade: UpgradeSpringBoot_4_0 includes the Spring recipe of jspecify"),
    Triple("org.openrewrite.java.jspecify.JSpecifyBestPractices", "org.openrewrite.java.jspecify.MigrateToJSpecify", "jspecify: JSpecifyBestPractices includes MigrateToJSpecify"),
    Triple("org.openrewrite.java.migrate.JavaBestPractices", "org.openrewrite.java.jspecify.JSpecifyBestPractices", "jspecify: JavaBestPractices includes JSpecifyBestPractices"),
    Triple("org.openrewrite.java.spring.boot3.UpgradeSpringBoot_3_5", "org.openrewrite.java.spring.security6.UpgradeSpringSecurity_6_5", "spring-security-upgrade: the Spring Boot 3.5 recipe includes the security recipe"),
    Triple(boot4, "org.openrewrite.java.spring.security7.UpgradeSpringSecurity_7_0", "spring-security-upgrade: the Spring Boot 4.0 recipe includes the security recipe"),
    Triple("org.openrewrite.java.testing.junit5.JUnit5BestPractices", "org.openrewrite.java.testing.junit5.JUnit4to5Migration", "junit-upgrade: JUnit5BestPractices does the migration and the style"),
)
for ((recipe, other, claim) in includesClaims) check(contains(recipe, other), "$claim: $recipe does not include $other")
check("org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_1" !in all, "spring-boot-upgrade: rewrite-spring ${loaded.getValue("rewrite-spring").version} has a recipe for 4.1 now")

// The note about Maven Central in the skills with a command
for (file in files.filter { "rewrite.recipeArtifactCoordinates=org.openrewrite.recipe:" in it.readText() && ":RELEASE" in it.readText() }) {
    check("`RELEASE` takes the last release on Maven Central" in file.readText().replace(Regex("\\s+"), " "), "$file should say that RELEASE takes the last release on Maven Central")
}
for ((name, module) in loaded) {
    val expected = if (modules.getValue(name).startsWith("org/openrewrite/recipe/")) "Moderne Source Available License" else "The Apache Software License, Version 2.0"
    check(module.license == expected, "$name ${module.version} should have the license $expected: ${module.license}")
}

notes.toSortedSet().forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors, recipes from ${loaded.entries.joinToString { "${it.key} ${it.value.version}" }}")
exitProcess(if (problems.isEmpty()) 0 else 1)
