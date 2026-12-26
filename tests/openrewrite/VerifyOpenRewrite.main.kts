#!/usr/bin/env kotlin
/*
 * Checks the openrewrite plugin. Run from the repository root with JDK 25:
 * kotlin tests/openrewrite/VerifyOpenRewrite.main.kts
 *
 * It reads from Maven Central and the Gradle Plugin Portal which OpenRewrite releases are public, which of them resolve,
 * their licenses and the parameters of the Maven plugin, and checks that the Code Genome Project repository asks for
 * credentials. Then it builds a sample project with Java and Kotlin sources for Maven and for Gradle, and runs on it the
 * commands, the init script and the build configurations of openrewrite-run, with a probe for each pitfall. It builds the
 * recipe module of openrewrite-recipes with its tests, a probe for each mistake, and runs the module's recipe on the
 * sample from its coordinates. It checks every link. Everything is cached in $TMPDIR/verify-openrewrite, with its own
 * local Maven repository and Gradle home, so ~/.m2 and ~/.gradle stay as they are. It needs no Docker and no account.
 */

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
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val run: Path = Path.of("plugins/openrewrite/skills/openrewrite-run")
val recipes: Path = Path.of("plugins/openrewrite/skills/openrewrite-recipes")
val runFile: Path = run.resolve("SKILL.md")
val buildsFile: Path = run.resolve("references/builds.md")
val runPitfalls: Path = run.resolve("references/pitfalls.md")
val recipesFile: Path = recipes.resolve("SKILL.md")
val examplesFile: Path = recipes.resolve("references/examples.md")
val recipePitfalls: Path = recipes.resolve("references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val portal = "https://plugins.gradle.org/m2/"
val codegenome = "https://artifacts.codegenomeproject.org/maven/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-openrewrite")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val mavenPlugin = "6.46.1"
val gradlePlugin = "7.39.0"
val rewrite = "8.90.4"
val recipeBom = "3.37.0"
val templating = "1.44.0"
val staticAnalysis = "2.41.1"
val recipeModules = mapOf("rewrite-static-analysis" to "2.41.1", "rewrite-migrate-java" to "3.42.1", "rewrite-testing-frameworks" to "3.44.0", "rewrite-spring" to "6.37.1")
val kotlinVersion = "2.5.0"
val gradleVersion = "9.9.4"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun pomText(repo: String, path: String): String? = try {
    read(download(path, repo))
} catch (e: IOException) {
    null
}

fun status(url: String): Int = http.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

fun onCentral(path: String): Boolean = status(central + path) == 200

fun managed(pom: String, artifact: String): String? =
    Regex("<artifactId>${Regex.escape(artifact)}</artifactId>\\s*<version>([^<]+)</version>").find(pom)?.groupValues?.get(1)

fun license(pom: String): String = Regex("<license>\\s*<name>([^<]+)</name>").find(pom)?.groupValues?.get(1) ?: "missing"

fun versions() {
    val skill = flat(read(runFile))
    val newestPlugin = newest(versionsOf("org/openrewrite/maven/rewrite-maven-plugin"), "")
    if (newestPlugin != mavenPlugin) notes += "Maven Central has rewrite-maven-plugin $newestPlugin, the skills name $mavenPlugin as the last public one"
    val newestRewrite = newest(versionsOf("org/openrewrite/rewrite-bom"), "")
    if (newestRewrite != rewrite) notes += "Maven Central has rewrite $newestRewrite, the skills name $rewrite"
    check("| Apache 2.0 | rewrite $rewrite | Any account |" in skill, "openrewrite-run should name rewrite $rewrite as the last on Maven Central")
    check("| `rewrite-maven-plugin` | Apache 2.0 | $mavenPlugin | Any account |" in skill, "openrewrite-run should name the Maven plugin $mavenPlugin")
    for ((module, version) in recipeModules) {
        val newestModule = newest(versionsOf("org/openrewrite/recipe/$module"), "")
        if (newestModule != version) notes += "Maven Central has $module $newestModule, the skills name $version"
        check(license(pomText(central, "org/openrewrite/recipe/$module/$version/$module-$version.pom") ?: "") == "Moderne Source Available License", "$module $version should have the Moderne Source Available License")
    }
    check("| Moderne Source Available License | ${recipeModules.values.joinToString(", ")} | A Moderne subscription |" in skill, "openrewrite-run should list the last recipe modules on Maven Central")
    for (module in listOf("rewrite-core", "rewrite-java", "rewrite-maven", "rewrite-gradle", "rewrite-kotlin")) {
        check(license(pomText(central, "org/openrewrite/$module/$rewrite/$module-$rewrite.pom") ?: "") == "The Apache Software License, Version 2.0", "$module $rewrite should have the Apache license")
    }
    check(license(pomText(central, "org/openrewrite/rewrite-templating/$templating/rewrite-templating-$templating.pom") ?: "") == "The Apache Software License, Version 2.0", "rewrite-templating should have the Apache license")
    check(license(pomText(central, "org/openrewrite/maven/rewrite-maven-plugin/$mavenPlugin/rewrite-maven-plugin-$mavenPlugin.pom") ?: "") == "The Apache Software License, Version 2.0", "rewrite-maven-plugin should have the Apache license")

    // The recipe BOMs: 3.37.0 resolves from Maven Central, the newer ones do not
    val bomPath = "org/openrewrite/recipe/rewrite-recipe-bom"
    for (version in versionsOf(bomPath).filter { compare(it, recipeBom) >= 0 }) {
        val pom = pomText(central, "$bomPath/$version/rewrite-recipe-bom-$version.pom") ?: ""
        val core = managed(pom, "rewrite-bom")
        val resolves = core != null && onCentral("org/openrewrite/rewrite-bom/$core/rewrite-bom-$core.pom")
        if (version == recipeBom) {
            check(resolves && managed(pom, "rewrite-templating") == templating, "rewrite-recipe-bom $recipeBom should resolve from Maven Central and name rewrite-templating $templating: rewrite-bom $core")
        } else if (version == "3.38.0") {
            check(!resolves && core == "8.91.0", "rewrite-recipe-bom 3.38.0 should need rewrite-bom 8.91.0, which is not on Maven Central: $core")
        } else if (resolves) {
            notes += "rewrite-recipe-bom $version resolves from Maven Central: update the skills"
        }
    }
    check("`rewrite-recipe-bom` 3.37.0 is the last that resolves" in skill && "`rewrite-recipe-bom` 3.38.0 and the Gradle plugins 7.40.0 and 7.41.0 need `rewrite-bom` 8.91.0" in skill, "openrewrite-run should name the recipe BOM and Gradle plugins that do not resolve")

    // The Gradle plugin: 7.39.0 resolves, 7.40.0 and 7.41.0 do not
    val gradleVersions = versionsOf("org/openrewrite/plugin", portal)
    for (version in gradleVersions.filter { compare(it, gradlePlugin) >= 0 }) {
        val pom = pomText(portal, "org/openrewrite/plugin/$version/plugin-$version.pom") ?: ""
        val core = managed(pom, "rewrite-bom")
        val resolves = core != null && onCentral("org/openrewrite/rewrite-bom/$core/rewrite-bom-$core.pom")
        when (version) {
            gradlePlugin -> check(resolves, "The Gradle plugin $gradlePlugin should resolve from Maven Central: rewrite-bom $core")
            "7.40.0", "7.41.0" -> check(!resolves && core == "8.91.0", "The Gradle plugin $version should need rewrite-bom 8.91.0: $core")
            else -> if (resolves) notes += "The Gradle plugin $version resolves from Maven Central: update the skills" else notes += "The Gradle plugin $version does not resolve from Maven Central either"
        }
    }

    // The Code Genome Project repository asks for credentials
    check(status(codegenome + "org/openrewrite/rewrite-bom/maven-metadata.xml") == 401, "The Code Genome Project repository should answer 401 without credentials")
    check("Without credentials it answers 401." in flat(read(buildsFile)), "builds.md should say that the repository answers 401")

    // The parameters of the Maven plugin
    val descriptor = ZipFile(download("org/openrewrite/maven/rewrite-maven-plugin/$mavenPlugin/rewrite-maven-plugin-$mavenPlugin.jar").toFile()).use { zip ->
        zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes().decodeToString()
    }
    val dryRun = Regex("<mojo>\\s*<goal>dryRun</goal>.*?</mojo>", RegexOption.DOT_MATCHES_ALL).find(descriptor)?.value ?: ""
    check(Regex("<failOnDryRunResults [^>]*default-value=\"false\">\\$\\{failOnDryRunResults}</failOnDryRunResults>").containsMatchIn(dryRun), "dryRun should read failOnDryRunResults without a prefix")
    check("<activeRecipes implementation=\"java.util.LinkedHashSet\">\${rewrite.activeRecipes}</activeRecipes>" in dryRun || Regex("<activeRecipes [^>]*>\\$\\{rewrite.activeRecipes}</activeRecipes>").containsMatchIn(dryRun), "dryRun should read rewrite.activeRecipes")
    check(Regex("<exclusions [^>]*>\\$\\{rewrite.exclusions}</exclusions>").containsMatchIn(dryRun), "dryRun should read rewrite.exclusions")
    check(Regex("<executePhase>process-test-classes</executePhase>").containsMatchIn(dryRun), "dryRun should compile the project first")
    for (goal in listOf("dryRun", "dryRunNoFork", "run", "runNoFork")) check("<goal>$goal</goal>" in descriptor, "The Maven plugin should have the goal $goal")

    // The Spring Boot upgrades in the last public rewrite-spring
    val springVersion = recipeModules.getValue("rewrite-spring")
    val names = recipeNames(download("org/openrewrite/recipe/rewrite-spring/$springVersion/rewrite-spring-$springVersion.jar"))
    check("org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0" in names && "org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_1" !in names,
        "rewrite-spring $springVersion should have UpgradeSpringBoot_4_0 and nothing newer")
    check("`rewrite-spring` 6.37.1, the last on Maven Central, has Spring Boot upgrades up to `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0`" in skill, "openrewrite-run should name the last Spring Boot upgrade on Maven Central")
    val gradles = Regex("\"version\" : \"(\\d+\\.\\d+(?:\\.\\d+)?)\"").find(get("https://services.gradle.org/versions/current"))?.groupValues?.get(1)
    if (gradles != gradleVersion) notes += "Gradle $gradles is out, the check runs $gradleVersion"
}

fun recipeNames(jar: Path): Set<String> = ZipFile(jar.toFile()).use { zip ->
    val names = TreeSet<String>()
    for (entry in zip.entries().toList()) {
        if (entry.name.endsWith(".class") && '$' !in entry.name) names += entry.name.removeSuffix(".class").replace('/', '.')
        if (entry.name.startsWith("META-INF/rewrite/") && entry.name.endsWith(".yml")) {
            Regex("(?m)^name: (\\S+)").findAll(zip.getInputStream(entry).readAllBytes().decodeToString()).forEach { names += it.groupValues[1] }
        }
    }
    names
}

// ---------------------------------------------------------------- the sample project

val greeter = """
    package demo;

    import java.util.List;
    import java.util.Map;

    public class Greeter {
        public String hello(String name) {
            return "Hello " + name;
        }

        private String unused() {
            return "unused";
        }

        public List<String> all(List<String> names) {
            return names.stream().map(this::hello).toList();
        }
    }
""".trimIndent() + "\n"

val generatedClient = """
    package demo;

    import java.util.Set;

    public class GeneratedClient {
        public String call(Greeter greeter) {
            return greeter.hello("generated");
        }

        private int unusedCount() {
            return 0;
        }
    }
""".trimIndent() + "\n"

val emptiness = """
    package demo;

    import java.util.List;

    public class Emptiness {
        public boolean none(List<String> names, String text) {
            return names.size() == 0 || text.length() == 0;
        }
    }
""".trimIndent() + "\n"

val broken = """
    package demo;

    import java.util.List;

    public class Broken {
        public String name() {
            return missing();
        }
    }
""".trimIndent() + "\n"

val report = """
    package demo

    import java.util.UUID

    class Report(private val greeter: Greeter) {
        fun text(): String = greeter.hello("report")
    }
""".trimIndent() + "\n"

val renameRecipe = """
    ---
    type: specs.openrewrite.org/v1beta/recipe
    name: demo.RenameHello
    displayName: Rename Greeter.hello to greet
    description: Renames the method and its calls.
    recipeList:
      - org.openrewrite.java.ChangeMethodName:
          methodPattern: demo.Greeter hello(String)
          newMethodName: greet
""".trimIndent() + "\n"

val sources = mapOf(
    "src/main/java/demo/Greeter.java" to greeter,
    "src/main/java/demo/GeneratedClient.java" to generatedClient,
    "src/main/java/demo/Emptiness.java" to emptiness,
    "src/main/kotlin/demo/Report.kt" to report,
    "rewrite.yml" to renameRecipe,
)

fun mavenPom(plugins: String) = """
    <project xmlns="http://maven.apache.org/POM/4.0.0">
      <modelVersion>4.0.0</modelVersion>
      <groupId>demo</groupId><artifactId>sample</artifactId><version>1.0</version>
      <properties>
        <maven.compiler.release>21</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
      </properties>
      <dependencies>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinVersion</version></dependency>
      </dependencies>
      <build>
        <plugins>
          <plugin>
            <groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinVersion</version>
            <extensions>true</extensions>
            <configuration><jvmTarget>21</jvmTarget></configuration>
          </plugin>
    $plugins
        </plugins>
      </build>
    </project>
""".trimIndent() + "\n"

fun gradleBuild(plugins: String, rest: String) = """
    plugins {
        kotlin("jvm") version "$kotlinVersion"
    $plugins
    }

    repositories {
        mavenCentral()
    }

    java {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }
    $rest
""".trimIndent() + "\n"

class Sample(val dir: Path, val files: Map<String, String>) {
    fun changed(): List<String> = files.filter { (name, text) -> Files.exists(dir.resolve(name)) && read(dir.resolve(name)) != text }.keys.map { it.substringAfterLast('/') }.sorted()
    fun patch(gradle: Boolean = false): String = dir.resolve(if (gradle) "build/reports/rewrite/rewrite.patch" else "target/rewrite/rewrite.patch").let { if (Files.exists(it)) read(it) else "" }
    fun patched(gradle: Boolean = false): List<String> = Regex("(?m)^\\+\\+\\+ b/(\\S+)").findAll(patch(gradle)).map { it.groupValues[1].substringAfterLast('/') }.toList().sorted()
}

fun sample(name: String, build: Map<String, String>, extra: Map<String, String> = emptyMap()): Sample {
    val files = sources + extra
    val dir = work.resolve(name)
    for ((file, text) in files + build) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(text)
    }
    return Sample(dir, files)
}

fun mavenSample(name: String, plugins: String = "", extra: Map<String, String> = emptyMap()) = sample(name, mapOf("pom.xml" to mavenPom(plugins)), extra)

fun gradleSample(name: String, plugins: String = "", rest: String = "", extra: Map<String, String> = emptyMap()) =
    sample(name, mapOf("settings.gradle.kts" to "rootProject.name = \"sample\"\n", "build.gradle.kts" to gradleBuild(plugins, rest)), extra)

// ---------------------------------------------------------------- probes of openrewrite-run

fun runProbes() {
    val skill = read(runFile)
    val builds = read(buildsFile)
    val pitfalls = flat(read(runPitfalls))
    val plugin = "org.openrewrite.maven:rewrite-maven-plugin:$mavenPlugin"

    // The Maven command of the skill
    val command = block(skill, "./mvnw -B org.openrewrite.maven", "bash")
    val dry = mavenSample("maven-dryrun")
    val dryResult = exec(dry.dir, mvn(*arguments(command)))
    check(dryResult.exit == 0 && dry.changed().isEmpty() && dry.patched() == listOf("GeneratedClient.java", "Greeter.java") && "These recipes would make changes" in dryResult.output,
        "The Maven command of openrewrite-run should change no file and write a patch for both Java files: ${dry.changed()} ${dry.patched()}\n${dryResult.tail()}")
    check(quote(pitfalls, "and writes ") == "target/rewrite/rewrite.patch", "pitfalls.md should name the patch of Maven")

    // failOnDryRunResults with and without its prefix, and Kotlin with RemoveUnusedImports
    val prefixed = mavenSample("maven-prefixed")
    val prefixedResult = exec(prefixed.dir, mvn("$plugin:dryRun", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImports", "-Drewrite.failOnDryRunResults=true"))
    check(prefixedResult.exit == 0 && prefixed.patched() == listOf("GeneratedClient.java", "Greeter.java"), "-Drewrite.failOnDryRunResults=true should be ignored, and RemoveUnusedImports leave the Kotlin file: ${prefixed.patched()}\n${prefixedResult.tail()}")
    val plain = mavenSample("maven-plain")
    val plainResult = exec(plain.dir, mvn("$plugin:dryRun", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImports", "-DfailOnDryRunResults=true"))
    check(plainResult.exit != 0 && quote(pitfalls, "The build fails with ") in plainResult.output, "-DfailOnDryRunResults=true should fail the build:\n${plainResult.tail()}")

    // A misspelled recipe
    val typo = mavenSample("maven-typo")
    val typoResult = exec(typo.dir, mvn("$plugin:run", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImport"))
    check(typoResult.exit != 0 && "Recipe(s) not found: org.openrewrite.java.RemoveUnusedImport" in typoResult.output && "Did you mean: org.openrewrite.java.RemoveUnusedImports" in typoResult.output,
        "A misspelled recipe should fail the build with a suggestion:\n${typoResult.tail()}")

    // Code that does not compile
    val brokenFork = mavenSample("maven-broken-fork", extra = mapOf("src/main/java/demo/Broken.java" to broken))
    val forkResult = exec(brokenFork.dir, mvn("$plugin:dryRun", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImports"))
    check(forkResult.exit != 0 && "COMPILATION ERROR" in forkResult.output, "dryRun should compile first and fail:\n${forkResult.tail()}")
    val brokenNoFork = mavenSample("maven-broken-nofork", extra = mapOf("src/main/java/demo/Broken.java" to broken))
    val noForkResult = exec(brokenNoFork.dir, mvn("$plugin:dryRunNoFork", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImports"))
    check(noForkResult.exit == 0 && brokenNoFork.patched() == listOf("GeneratedClient.java", "Greeter.java"), "dryRunNoFork should run, and leave the unused import in the file that does not compile: ${brokenNoFork.patched()}\n${noForkResult.tail()}")

    // Kotlin on Maven: the rename leaves the Kotlin caller, which then does not compile
    val kotlin = mavenSample("maven-kotlin")
    val renameResult = exec(kotlin.dir, mvn("$plugin:run", "-Drewrite.activeRecipes=demo.RenameHello"))
    val compileResult = exec(kotlin.dir, mvn("compile"))
    check(renameResult.exit == 0 && kotlin.changed() == listOf("GeneratedClient.java", "Greeter.java") && compileResult.exit != 0 && "Unresolved reference 'hello'" in compileResult.output,
        "On Maven, the rename should leave the Kotlin caller, which then does not compile: ${kotlin.changed()}\n${compileResult.tail()}")

    // exclusions on the command line
    val excluded = mavenSample("maven-exclusions")
    val excludedResult = exec(excluded.dir, mvn("$plugin:run", "-Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-static-analysis:$staticAnalysis",
        "-Drewrite.activeRecipes=org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods", "-Drewrite.exclusions=**/Generated*.java"))
    check(excludedResult.exit == 0 && excluded.changed() == listOf("Greeter.java"), "The excluded file should stay as it is: ${excluded.changed()}\n${excludedResult.tail()}")

    // The Maven plugin in the build
    val pluginBlock = Regex("```xml\\n<!-- openrewrite: maven plugin -->\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(builds)?.groupValues?.get(1) ?: ""
    val inBuild = mavenSample("maven-in-build", plugins = pluginBlock)
    val inBuildResult = exec(inBuild.dir, mvn("rewrite:dryRun"))
    check(inBuildResult.exit != 0 && "Applying recipes would make changes" in inBuildResult.output && inBuild.patched() == listOf("Greeter.java"),
        "The Maven plugin of builds.md should fail rewrite:dryRun, with the generated file excluded: ${inBuild.patched()}\n${inBuildResult.tail()}")

    // Gradle: the init script and the command of the skill
    val initScript = block(builds, "// openrewrite: init script", "groovy").substringAfter('\n')
    val gradleCommand = block(skill, "./gradlew rewriteDryRun", "bash").trim()
    val init = gradleSample("gradle-init", extra = mapOf("init.gradle" to initScript))
    val initResult = exec(init.dir, gradle(*gradleCommand.removePrefix("./gradlew ").split(Regex("\\s+")).toTypedArray()))
    check(initResult.exit == 0 && init.changed().isEmpty() && init.patched(true) == listOf("GeneratedClient.java", "Greeter.java"),
        "The Gradle command with the init script should change no file and write a patch: ${init.changed()} ${init.patched(true)}\n${initResult.tail()}")
    check("`build/reports/rewrite/rewrite.patch`" in pitfalls, "pitfalls.md should name the patch of Gradle")
    val plural = gradleSample("gradle-plural", extra = mapOf("init.gradle" to initScript))
    val pluralResult = exec(plural.dir, gradle("rewriteDryRun", "--init-script", "init.gradle", "-Drewrite.activeRecipes=org.openrewrite.java.RemoveUnusedImports"))
    check(pluralResult.exit == 0 && plural.patched(true) == listOf("GeneratedClient.java", "Greeter.java"), "On Gradle, -Drewrite.activeRecipes should work too, and leave the Kotlin import: ${plural.patched(true)}\n${pluralResult.tail()}")
    val gradleKotlin = gradleSample("gradle-kotlin", extra = mapOf("init.gradle" to initScript))
    val gradleKotlinResult = exec(gradleKotlin.dir, gradle("rewriteRun", "--init-script", "init.gradle", "-Drewrite.activeRecipe=demo.RenameHello"))
    check(gradleKotlinResult.exit == 0 && gradleKotlin.changed() == listOf("GeneratedClient.java", "Greeter.java", "Report.kt") && "greeter.greet(\"report\")" in read(gradleKotlin.dir.resolve("src/main/kotlin/demo/Report.kt")),
        "On Gradle, the rename should change the Kotlin caller too: ${gradleKotlin.changed()}\n${gradleKotlinResult.tail()}")

    // The Gradle plugin in the build
    val gradleBlock = block(builds, "// openrewrite: gradle plugin", "kotlin")
    val pluginLine = Regex("id\\(\"org.openrewrite.rewrite\"\\) version \"[^\"]+\"").find(gradleBlock)?.value ?: "missing"
    val rest = gradleBlock.substringAfter("}\n").trim()
    val gradleInBuild = gradleSample("gradle-in-build", plugins = "    $pluginLine", rest = "\n$rest\n")
    val gradleInBuildResult = exec(gradleInBuild.dir, gradle("rewriteDryRun"))
    check(gradleInBuildResult.exit != 0 && "Applying recipes would make changes" in gradleInBuildResult.output && gradleInBuild.patched(true) == listOf("Greeter.java"),
        "The Gradle plugin of builds.md should fail rewriteDryRun, with the generated file excluded: ${gradleInBuild.patched(true)}\n${gradleInBuildResult.tail()}")

    for (row in listOf("| `dryRun` |", "| `failOnDryRunResults` |", "| `exclusions` |", "`RemoveUnusedImports` on Kotlin files", "`rewrite-recipe-bom` 3.38.0")) testedOn(runPitfalls, row, "Maven", "Gradle")
    for (row in listOf("`-Drewrite.failOnDryRunResults=true` in CI", "A misspelled recipe", "Code that does not compile", "Java recipes on Kotlin files, on Maven")) testedOn(runPitfalls, row, "Maven")
    for (row in listOf("Java recipes on Kotlin files, on Gradle", "The recipe property on Gradle")) testedOn(runPitfalls, row, "Gradle")
}

fun arguments(command: String): Array<String> =
    command.replace("\\\n", " ").trim().split(Regex("\\s+")).drop(1).filter { it != "-B" }.toTypedArray()

// ---------------------------------------------------------------- probes of openrewrite-recipes

val shout = """
    package com.example.recipes;

    import org.openrewrite.ExecutionContext;
    import org.openrewrite.Recipe;
    import org.openrewrite.TreeVisitor;
    import org.openrewrite.java.JavaIsoVisitor;
    import org.openrewrite.java.tree.J;

    public class Shout extends Recipe {
        @Override
        public String getDisplayName() {
            return "Shout";
        }

        @Override
        public String getDescription() {
            return "Appends an exclamation mark to string literals.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new JavaIsoVisitor<>() {
                @Override
                public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
                    if (literal.getValue() instanceof String s) {
                        return literal.withValue(s + "!").withValueSource("\"" + s + "!\"");
                    }
                    return literal;
                }
            };
        }
    }
""".trimIndent() + "\n"

val mistakesTest = """
    package com.example.recipes;

    import static org.openrewrite.java.Assertions.java;

    import org.junit.jupiter.api.Test;
    import org.openrewrite.test.RewriteTest;

    class MistakesTest implements RewriteTest {
        @Test
        void cycles() {
            rewriteRun(spec -> spec.recipe(new Shout()),
                java("class A {\n    String s = \"a\";\n}\n", "class A {\n    String s = \"a!\";\n}\n"));
        }

        @Test
        void missingType() {
            rewriteRun(spec -> spec.recipe(new SizeZeroToIsEmpty()),
                java("import com.example.orders.Orders;\nclass A {\n    boolean none(Orders orders) {\n        return orders.all().size() == 0;\n    }\n}\n",
                    "import com.example.orders.Orders;\nclass A {\n    boolean none(Orders orders) {\n        return orders.all().isEmpty();\n    }\n}\n"));
        }
    }
""".trimIndent() + "\n"

fun recipeModule(name: String, pom: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((file, text) in files + ("pom.xml" to pom)) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(text)
    }
    return dir
}

fun recipeProbes() {
    val markdown = read(examplesFile)
    val pom = block(markdown, "<!-- openrewrite: recipe pom -->", "xml").substringAfter('\n')
    val javaBlocks = Regex("```java\\n// openrewrite: (recipe|test)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] to it.groupValues[2] }.toList()
    val yaml = block(markdown, "# openrewrite: declarative", "yaml").substringAfter('\n')
    val files = javaBlocks.associate { (kind, source) ->
        val type = Regex("(?m)^(?:public )?class (\\w+)").find(source)!!.groupValues[1]
        "src/${if (kind == "test") "test" else "main"}/java/com/example/recipes/$type.java" to source
    } + ("src/main/resources/META-INF/rewrite/cleanup.yml" to yaml)
    check(files.keys.map { it.substringAfterLast('/') }.toSet() == setOf("SizeZeroToIsEmpty.java", "StringIsEmpty.java", "RecipesTest.java", "cleanup.yml"), "examples.md should have two recipes, a declarative recipe and a test: ${files.keys}")
    val pitfalls = flat(read(recipePitfalls))

    // The module: its tests pass, and it is installed for the run on the sample
    val module = recipeModule("recipes", pom, files)
    val installed = exec(module, mvn("install"))
    val reportText = report(module, "com.example.recipes.RecipesTest")
    check(passed(reportText, 6), "The tests of examples.md should pass:\n${failure(reportText, installed)}")
    check(Files.exists(module.resolve("target/generated-sources/annotations/com/example/recipes/StringIsEmptyRecipe.java")), "rewrite-templating should generate StringIsEmptyRecipe")
    val bom = pomText(central, "org/openrewrite/recipe/rewrite-recipe-bom/$recipeBom/rewrite-recipe-bom-$recipeBom.pom") ?: ""
    check(managed(bom, "rewrite-bom")?.startsWith("8.89.") == true, "rewrite-recipe-bom $recipeBom should name rewrite 8.89")

    // A JavaIsoVisitor that returns a method call, a recipe that changes its result again, a test without types
    val recipe = files.getValue("src/main/java/com/example/recipes/SizeZeroToIsEmpty.java")
    val iso = recipe.replace("import org.openrewrite.java.JavaVisitor;", "import org.openrewrite.java.JavaIsoVisitor;").replace("new JavaVisitor<>()", "new JavaIsoVisitor<>()")
        .replace("public J visitBinary", "public J.Binary visitBinary").replace("return visited;", "return (J.Binary) visited;")
    check(iso != recipe && "JavaIsoVisitor" in iso, "The recipe of examples.md should use a JavaVisitor")
    val mistakes = recipeModule("mistakes", pom, files + mapOf(
        "src/main/java/com/example/recipes/SizeZeroToIsEmpty.java" to iso,
        "src/main/java/com/example/recipes/Shout.java" to shout,
        "src/test/java/com/example/recipes/MistakesTest.java" to mistakesTest,
    ))
    val mistakesResult = exec(mistakes, mvn("test"))
    val recipesReport = report(mistakes, "com.example.recipes.RecipesTest")
    check(testCase(recipesReport, "sizeZeroBecomesIsEmpty").let { "<failure" in it && "cannot be cast to class org.openrewrite.java.tree.J\$Binary" in it }
            && "cannot be cast to class org.openrewrite.java.tree.J\$Binary" in pitfalls,
        "A JavaIsoVisitor that returns a method call should fail with ClassCastException:\n${failure(recipesReport, mistakesResult)}")
    val mistakesReport = report(mistakes, "com.example.recipes.MistakesTest")
    check(testCase(mistakesReport, "cycles").let { "<failure" in it && "Expected recipe to complete in 1 cycle, but took at least one more cycle" in it }
            && "`Expected recipe to complete in 1 cycle, but took at least one more cycle`" in pitfalls,
        "A recipe that changes its result again should fail the test:\n${failure(mistakesReport, mistakesResult)}")
    check(testCase(mistakesReport, "missingType").let { ("<error" in it || "<failure" in it) && "LST contains missing or invalid type information" in it }
            && "`LST contains missing or invalid type information`" in pitfalls,
        "A test source without types should fail the test:\n${failure(mistakesReport, mistakesResult)}")

    // Only the parser for Java 17, on Java 25
    val onlySeventeen = pom.replace(Regex("\\s*<dependency>\\s*<groupId>org.openrewrite</groupId>\\s*<artifactId>rewrite-java-(21|25)</artifactId>\\s*<scope>runtime</scope>\\s*</dependency>"), "")
    check(onlySeventeen != pom && "rewrite-java-21" !in onlySeventeen, "The pom of examples.md should name the parsers for Java 21 and 25")
    val seventeen = recipeModule("parser-17", onlySeventeen, files)
    val seventeenResult = exec(seventeen, mvn("test"))
    val seventeenReport = report(seventeen, "com.example.recipes.RecipesTest")
    check(testCase(seventeenReport, "sizeZeroBecomesIsEmpty").let { "<failure" in it && "NoSuchMethodError" in it && "DocCommentTable" in it },
        "Only rewrite-java-17 on Java 25 should fail with NoSuchMethodError in DocCommentTable:\n${failure(seventeenReport, seventeenResult)}")

    // Without javax.annotation-api
    val noAnnotation = pom.replace(Regex("\\s*<dependency>\\s*<groupId>javax.annotation</groupId>.*?</dependency>", RegexOption.DOT_MATCHES_ALL), "")
    check(noAnnotation != pom, "The pom of examples.md should name javax.annotation-api")
    val annotationResult = exec(recipeModule("no-annotation", noAnnotation, files), mvn("compile"))
    check(annotationResult.exit != 0 && "package javax.annotation does not exist" in annotationResult.output, "Without javax.annotation-api the generated recipe should not compile:\n${annotationResult.tail()}")

    // The module's recipe on the sample, from its coordinates
    val command = block(read(recipesFile), "./mvnw -B org.openrewrite.maven", "bash")
    val target = mavenSample("maven-own-recipe")
    val ownResult = exec(target.dir, mvn(*arguments(command)))
    check(ownResult.exit == 0 && "-        return names.size() == 0 || text.length() == 0;\n+        return names.isEmpty() || text.isEmpty();" in target.patch(),
        "The module's recipe should run on the sample from its coordinates:\n${target.patch().take(1500)}\n${ownResult.tail()}")

    for (row in listOf("A `JavaIsoVisitor`", "A recipe that changes its own result again", "A test source that uses a type", "Only `rewrite-java-17`", "A Refaster template without", "A test with only a `before` source")) {
        testedOn(recipePitfalls, row, "8.89")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/openrewrite")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        if (url.startsWith("https://artifacts.codegenomeproject.org")) continue
        val code = send(url.substringBefore('#')).statusCode()
        check(code == 200, "The link does not answer ($code): $url")
    }
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain", "-q") + arguments

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["GRADLE_USER_HOME"] = gradleHome.toString()
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

/** The element of one test case in a Surefire report, up to the next test case. */
fun testCase(report: String, name: String): String {
    val start = report.indexOf("<testcase name=\"$name\"")
    if (start < 0) return ""
    val end = report.indexOf("<testcase ", start + 1).takeIf { it > 0 } ?: report.length
    return report.substring(start, end)
}

fun failure(report: String, result: Result): String = report.ifEmpty { result.tail() }.take(3000)

fun passed(report: String, tests: Int): Boolean = Regex("<testsuite [^>]*tests=\"$tests\"").containsMatchIn(report) &&
    Regex("<testsuite [^>]*errors=\"0\"").containsMatchIn(report) && Regex("<testsuite [^>]*failures=\"0\"").containsMatchIn(report) &&
    Regex("<testsuite [^>]*skipped=\"0\"").containsMatchIn(report)

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val last = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before]. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

fun versionsOf(artifact: String, repo: String = central): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml", repo))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Downloads and unpacks Gradle, after checking its SHA-256. */
fun gradleDistribution(): Path {
    val home = cache.resolve("gradle-$gradleVersion")
    if (Files.exists(home.resolve("bin/gradle"))) return home
    val url = "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip"
    val file = cache.resolve("gradle-$gradleVersion-bin.zip")
    if (!Files.exists(file)) {
        val part = Files.createTempFile(cache, "download", ".part")
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part))
            if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
            if (sha("SHA-256", part) != get("$url.sha256").trim()) throw IOException("Wrong SHA-256 for $url")
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(part)
        }
    }
    return unzip(file, cache, "gradle-$gradleVersion")
}

/** Metadata is loaded again once a day. */
fun download(path: String, repo: String = central): Path {
    val name = path.substringAfterLast('/')
    val prefix = if (repo == portal) "portal_" else ""
    val target = cache.resolve(prefix + if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(repo + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-openrewrite")
versions()
recipeProbes()
runProbes()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
