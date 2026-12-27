#!/usr/bin/env kotlin
/*
 * Checks the ksp plugin. Run from the repository root with JDK 25:
 * kotlin tests/ksp/VerifyKsp.main.kts
 *
 * It builds the builder and registry processors of ksp-processor's patterns.md with Gradle, with the tests of ksp-test's
 * patterns.md (kctfork, ServiceLoader, KSP2's entry point and Gradle TestKit), runs the application, and runs the same
 * processor from Maven with the plugins of the Maven block. Copies of the processor with one mistake each (no services
 * file, a registry written as isolating, no deferral, symbols kept until finish()) show which test catches it. A probe
 * processor, chosen by the option "probe", runs one trap per Gradle module and reports with "PROBE" warnings; its own
 * tests probe kctfork and KSP2's entry point. Separate builds probe the versions: KSP 2.3.12 to 2.3.16, the Kotlin
 * Gradle plugin 2.2.0 to 2.5.0, kapt and KSP with Moshi, Dagger and Spring Boot's configuration processor, Kotlin
 * Multiplatform. It reads from the JARs what the skills say about the KSP API, kctfork and the old Maven plugin, and
 * checks every link. Each row of the three pitfalls.md must have been probed, and its last cell must list where. It
 * needs no Docker. Everything is cached in $TMPDIR/verify-ksp, with its own Gradle home and local Maven repository.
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
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val plugin: Path = Path.of("plugins/ksp")
val processorSkill: Path = plugin.resolve("skills/ksp-processor")
val testSkill: Path = plugin.resolve("skills/ksp-test")
val upgradeSkill: Path = plugin.resolve("skills/ksp-upgrade")
val processorPatterns: Path = processorSkill.resolve("references/patterns.md")
val testPatterns: Path = testSkill.resolve("references/patterns.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-ksp")
val repository: Path = cache.resolve("repository")
val gradleHome: Path = cache.resolve("gradle-home")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
var work: Path = Path.of("")

// The versions that the skills name. For a new version, change them here and in the skills.
val ksp = "2.3.16"
val kotlinVersion = "2.5.0"
val kotlin24 = "2.4.21"
val kotlinpoet = "2.5.0"
val kctfork = "0.16.0"
val kctforkKsp = "2.3.14"
val moshi = "1.15.2"
val dagger = "2.61"
val boot = "4.2.1"
val gradleVersion = "9.9.4"
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe processor

val probeAnnotations = $$"""
package com.acme.probe

import kotlin.reflect.KClass

/** Generates a class named after the annotated one with the suffix Dto. */
@Target(AnnotationTarget.CLASS)
annotation class Dto

/** Reads the types of the properties of the annotated class. */
@Target(AnnotationTarget.CLASS)
annotation class Mapper

/** Listed in a registry of all annotated classes. */
@Target(AnnotationTarget.CLASS)
annotation class Registered

enum class Kind { GET, POST }

@Target(AnnotationTarget.CLASS)
annotation class Route(val handler: KClass<*>, val kind: Kind = Kind.GET, val path: String = "/")

/** A general marker for the probes that read declarations. */
@Target(AnnotationTarget.CLASS)
annotation class Probe
"""

val probeProcessor = $$"""
package com.acme.probe.processor

import com.acme.probe.Route
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getAnnotationsByType
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.validate
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.ksp.toTypeName
import com.squareup.kotlinpoet.ksp.writeTo

/** Seen by every processor instance that the same class loader created: KSP may share it between modules. */
object Seen {
    val names = mutableListOf<String>()
}

/** One processor for each probe, chosen by the option "probe". It reports with warnings that start with PROBE. */
class ProbeProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        val probe = environment.options["probe"] ?: error("No option probe")
        val log = environment.logger
        val gen = environment.codeGenerator
        return when (probe) {
            "short-name" -> Report(log) { r -> "short=${r.getSymbolsWithAnnotation("Dto").count()} qualified=${r.getSymbolsWithAnnotation("com.acme.probe.Dto").count()}" }
            "no-defer" -> Both(DtoProcessor(gen), MapperProcessor(log, defer = false))
            "defer" -> Both(DtoProcessor(gen), MapperProcessor(log, defer = true))
            "registry-every-round" -> Both(DtoProcessor(gen), RegistryEveryRound(gen))
            "deferred-forever" -> MapperProcessor(log, defer = true)
            "error" -> ErrorProcessor(log)
            "throw" -> object : SymbolProcessor {
                override fun process(resolver: Resolver): List<KSAnnotated> {
                    resolver.getSymbolsWithAnnotation("com.acme.probe.Probe").forEach { error("Cannot handle ${it}") }
                    return emptyList()
                }
            }
            "warn" -> object : SymbolProcessor {
                override fun process(resolver: Resolver): List<KSAnnotated> {
                    resolver.getSymbolsWithAnnotation("com.acme.probe.Probe").forEach { log.warn("Deprecated usage", it) }
                    return emptyList()
                }
            }
            "arguments" -> ArgumentsProcessor(log)
            "declarations" -> DeclarationsProcessor(log)
            "library" -> LibraryProcessor(log)
            "static" -> StaticProcessor(log, gen)
            "dto" -> DtoProcessor(gen)
            "old-symbols" -> Both(DtoProcessor(gen), RegistryProcessor(gen, true))
            "features" -> FeaturesProcessor(log)
            "registry" -> RegistryProcessor(gen, environment.options["aggregating"] == "true")
            "no-origin" -> NoOriginProcessor(gen)
            else -> error("Unknown probe $probe")
        }
    }
}

class Report(private val log: KSPLogger, private val report: (Resolver) -> String) : SymbolProcessor {
    private var round = 0
    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (round++ == 0) log.warn("PROBE: ${report(resolver)}")
        return emptyList()
    }
}

class Both(private val first: SymbolProcessor, private val second: SymbolProcessor) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> = first.process(resolver) + second.process(resolver)
    override fun finish() { first.finish(); second.finish() }
}

/** Generates OrderDto for @Dto class Order. */
class DtoProcessor(private val gen: CodeGenerator) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (type in resolver.getSymbolsWithAnnotation("com.acme.probe.Dto").filterIsInstance<KSClassDeclaration>()) {
            val name = type.simpleName.asString() + "Dto"
            FileSpec.builder(type.packageName.asString(), name).addType(TypeSpec.classBuilder(name).build()).build()
                .writeTo(gen, Dependencies(false, type.containingFile!!))
        }
        return emptyList()
    }
}

/** Reads the property types of @Mapper classes, with or without deferring the invalid ones. */
class MapperProcessor(private val log: KSPLogger, private val defer: Boolean) : SymbolProcessor {
    private var round = 0
    override fun process(resolver: Resolver): List<KSAnnotated> {
        round++
        val symbols = resolver.getSymbolsWithAnnotation("com.acme.probe.Mapper").toList()
        val (valid, invalid) = if (defer) symbols.partition { it.validate() } else symbols to emptyList()
        for (type in valid.filterIsInstance<KSClassDeclaration>()) {
            for (property in type.getAllProperties()) {
                val resolved = property.type.resolve()
                val typeName = runCatching { property.type.toTypeName().toString() }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
                log.warn("PROBE: round=$round ${property.simpleName.asString()} isError=${resolved.isError} typeName=$typeName")
            }
        }
        return invalid
    }
}

/** Writes Registry.kt in every round. */
class RegistryEveryRound(private val gen: CodeGenerator) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val types = resolver.getSymbolsWithAnnotation("com.acme.probe.Registered").filterIsInstance<KSClassDeclaration>().toList()
        gen.createNewFile(Dependencies(true, *types.mapNotNull { it.containingFile }.toTypedArray()), "com.acme.shop", "Registry").use {
            it.write("package com.acme.shop\n\nval registered = listOf(${types.joinToString { "\"${it.simpleName.asString()}\"" }})\n".toByteArray())
        }
        return emptyList()
    }
}

class ErrorProcessor(private val log: KSPLogger) : SymbolProcessor {
    var finished = "none"
    override fun process(resolver: Resolver): List<KSAnnotated> {
        resolver.getSymbolsWithAnnotation("com.acme.probe.Probe").forEach { log.error("@Probe needs a data class", it) }
        return emptyList()
    }
    override fun finish() { log.warn("PROBE: finish called") }
    override fun onError() { log.warn("PROBE: onError called") }
}

@OptIn(KspExperimental::class)
class ArgumentsProcessor(private val log: KSPLogger) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (type in resolver.getSymbolsWithAnnotation("com.acme.probe.Route")) {
            val annotation = type.annotations.first { it.shortName.asString() == "Route" }
            val args = annotation.arguments.joinToString(" ") { "${it.name?.asString()}=${kind(it.value)}:${it.value}" }
            log.warn("PROBE arguments: $args defaults=${annotation.defaultArguments.joinToString { it.name?.asString().orEmpty() }}")
            val route = type.getAnnotationsByType(Route::class).first()
            log.warn("PROBE by-type-path: ${route.path} kind=${route.kind}")
            val handler = runCatching { route.handler.qualifiedName }.getOrElse { "${it.javaClass.name}: ${it.message}" }
            log.warn("PROBE by-type-handler: $handler")
        }
        return emptyList()
    }
}

class DeclarationsProcessor(private val log: KSPLogger) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (type in resolver.getSymbolsWithAnnotation("com.acme.probe.Probe").filterIsInstance<KSClassDeclaration>()) {
            val name = type.simpleName.asString()
            log.warn("PROBE $name origin=${type.origin} primaryConstructor=${type.primaryConstructor != null} functions=${type.getAllFunctions().map { it.simpleName.asString() }.filter { it.startsWith("component") || it == "copy" || it == "values" }.toList()} superTypes=${type.superTypes.map { it.resolve().declaration.qualifiedName?.asString() }.toList()}")
            for (p in type.getAllProperties()) {
                val decl = p.type.resolve().declaration
                log.warn("PROBE $name.${p.simpleName.asString()} declaration=${kind(decl)} qualified=${decl.qualifiedName?.asString()} typeName=${p.type.toTypeName()} alias=${decl is KSTypeAlias}")
            }
            for (tp in type.typeParameters) log.warn("PROBE $name<${tp.name.asString()}> bounds=${tp.bounds.map { it.resolve().toString() }.toList()}")
        }
        return emptyList()
    }
}

@OptIn(KspExperimental::class)
class LibraryProcessor(private val log: KSPLogger) : SymbolProcessor {
    private var round = 0
    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (round++ > 0) return emptyList()
        val annotated = resolver.getSymbolsWithAnnotation("com.acme.probe.Dto").map { it.toString() }.toList()
        val fromPackage = resolver.getDeclarationsFromPackage("com.acme.lib").filter { d -> d.annotations.any { it.shortName.asString() == "Dto" } }.map { it.simpleName.asString() }.toList()
        val byName = resolver.getClassDeclarationByName(resolver.getKSNameFromString("com.acme.lib.Customer"))?.annotations?.map { it.shortName.asString() }?.toList()
        log.warn("PROBE: annotated=$annotated fromPackage=$fromPackage byName=$byName")
        return emptyList()
    }
}

class StaticProcessor(private val log: KSPLogger, private val gen: CodeGenerator) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val types = resolver.getSymbolsWithAnnotation("com.acme.probe.Registered").filterIsInstance<KSClassDeclaration>().toList()
        if (types.isEmpty()) return emptyList()
        Seen.names += types.map { it.simpleName.asString() }
        log.warn("PROBE: seen=${Seen.names}")
        return emptyList()
    }
}

/** Writes Registry.kt with all @Registered classes in finish(), as an aggregating or an isolating output. */
class RegistryProcessor(private val gen: CodeGenerator, private val aggregating: Boolean) : SymbolProcessor {
    private val types = mutableListOf<KSClassDeclaration>()
    override fun process(resolver: Resolver): List<KSAnnotated> {
        types += resolver.getSymbolsWithAnnotation("com.acme.probe.Registered").filterIsInstance<KSClassDeclaration>()
        return emptyList()
    }
    override fun finish() {
        val names = types.map { it.qualifiedName!!.asString().substringAfterLast('.') }.sorted()
        gen.createNewFile(Dependencies(aggregating, *types.mapNotNull { it.containingFile }.toTypedArray()), "com.acme.shop", "Registry").use {
            it.write("package com.acme.shop\n\nval registered = listOf(${names.joinToString { "\"$it\"" }})\n".toByteArray())
        }
    }
}

/** Generates a Dto with the properties of each @Dto class, written by KotlinPoet without an originating file. */
class NoOriginProcessor(private val gen: CodeGenerator) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (type in resolver.getSymbolsWithAnnotation("com.acme.probe.Dto").filterIsInstance<KSClassDeclaration>()) {
            val name = type.simpleName.asString() + "Dto"
            val ctor = com.squareup.kotlinpoet.FunSpec.constructorBuilder()
            val spec = TypeSpec.classBuilder(name)
            for (p in type.getAllProperties()) {
                val n = p.simpleName.asString()
                ctor.addParameter(n, p.type.toTypeName())
                spec.addProperty(com.squareup.kotlinpoet.PropertySpec.builder(n, p.type.toTypeName()).initializer(n).build())
            }
            FileSpec.builder(type.packageName.asString(), name).addType(spec.primaryConstructor(ctor.build()).build()).build().writeTo(gen, aggregating = false)
        }
        return emptyList()
    }
}

/** Uses the ApiFeatures of KSP 2.3.14. */
class FeaturesProcessor(private val log: KSPLogger) : SymbolProcessor {
    override val apiFeatures = com.google.devtools.ksp.buildApiFeatures { }
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val (valid, invalid) = resolver.getSymbolsWithAnnotation("com.acme.probe.Dto").partition { it.validate(apiFeatures = apiFeatures) }
        log.warn("PROBE: valid=${valid.size}")
        return invalid
    }
}

/** The KSP interface of a value. */
fun kind(value: Any?): String = when (value) {
    is KSTypeAlias -> "KSTypeAlias"
    is KSTypeParameter -> "KSTypeParameter"
    is KSClassDeclaration -> "KSClassDeclaration"
    is KSType -> "KSType"
    null -> "null"
    else -> value.javaClass.simpleName
}
"""

val probeTests = $$"""
package com.acme.probe.processor

import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSNode
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspIncremental
import com.tschuchort.compiletesting.kspProcessorOptions
import com.tschuchort.compiletesting.sourcesGeneratedBySymbolProcessor
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi

@OptIn(ExperimentalCompilerApi::class)
class TestProbes {

    private fun kct(probe: String, inherit: Boolean, vararg sources: SourceFile, incremental: Boolean = false) = KotlinCompilation().apply {
        this.sources = sources.toList()
        inheritClassPath = inherit
        configureKsp { symbolProcessorProviders += ProbeProvider() }
        kspIncremental = incremental
        kspProcessorOptions = mutableMapOf("probe" to probe, "aggregating" to "false")
    }.compile()

    private fun report(name: String, value: Any?) = println("PROBE $name: $value")

    @Test
    fun noInherit() {
        val r = kct("dto", false, SourceFile.kotlin("Order.kt", "package com.acme.shop\n@com.acme.probe.Dto class Order"))
        report("kct-no-inherit", "exit=${r.exitCode} generated=${r.sourcesGeneratedBySymbolProcessor.count()} ${r.messages.lines().firstOrNull { it.startsWith("e:") }}")
        val ok = kct("dto", true, SourceFile.kotlin("Order.kt", "package com.acme.shop\n@com.acme.probe.Dto class Order"))
        report("kct-inherit", "exit=${ok.exitCode} generated=${ok.sourcesGeneratedBySymbolProcessor.count()}")
    }

    @Test
    fun isolatingRegistry() {
        val r = kct("registry", true,
            SourceFile.kotlin("Alpha.kt", "package com.acme.shop\n@com.acme.probe.Registered class Alpha"),
            SourceFile.kotlin("Beta.kt", "package com.acme.shop\n@com.acme.probe.Registered class Beta"))
        report("kct-isolating-registry", "exit=${r.exitCode} " + r.sourcesGeneratedBySymbolProcessor.first { it.name == "Registry.kt" }.readText().lines().last { it.isNotBlank() })
    }

    @Test
    fun oldSymbols() {
        val r = kct("old-symbols", true,
            SourceFile.kotlin("Alpha.kt", "package com.acme.shop\n@com.acme.probe.Registered @com.acme.probe.Dto class Alpha"))
        report("kct-old-symbols", "exit=${r.exitCode} ${r.messages.lines().filter { "xception" in it }.take(3)}")
        val inc = kct("old-symbols", true, SourceFile.kotlin("Alpha.kt", "package com.acme.shop\n@com.acme.probe.Registered @com.acme.probe.Dto class Alpha"), incremental = true)
        report("kct-old-symbols-incremental", "exit=${inc.exitCode} ${inc.messages.lines().firstOrNull { it.startsWith("e:") }?.take(200)}")
        val single = kct("registry", true, SourceFile.kotlin("Alpha.kt", "package com.acme.shop\n@com.acme.probe.Registered class Alpha"))
        report("kct-old-symbols-one-round", "exit=${single.exitCode}")
    }

    private class Messages : KSPLogger {
        val all = mutableListOf<String>()
        override fun logging(message: String, symbol: KSNode?) {}
        override fun info(message: String, symbol: KSNode?) {}
        override fun warn(message: String, symbol: KSNode?) { all += message }
        override fun error(message: String, symbol: KSNode?) { all += "e: $message" }
        override fun exception(e: Throwable) { all += "e: $e" }
    }

    private fun entry(probe: String, libraries: Boolean, jdk: Boolean, source: String): String {
        val dir = Files.createTempDirectory("entry")
        val src = dir.resolve("src").createDirectories()
        src.resolve("Order.kt").writeText(source)
        val out = dir.resolve("out")
        val config = KSPJvmConfig.Builder().apply {
            moduleName = "main"
            sourceRoots = listOf(src.toFile())
            if (libraries) this.libraries = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
            if (jdk) jdkHome = File(System.getProperty("java.home"))
            jvmTarget = "25"; languageVersion = "2.5"; apiVersion = "2.5"
            projectBaseDir = dir.toFile(); outputBaseDir = out.toFile(); cachesDir = out.resolve("caches").toFile()
            classOutputDir = out.resolve("classes").toFile(); kotlinOutputDir = out.resolve("kotlin").toFile()
            javaOutputDir = out.resolve("java").toFile(); resourceOutputDir = out.resolve("resources").toFile()
            processorOptions = mapOf("probe" to probe)
        }.build()
        val messages = Messages()
        val exit = KotlinSymbolProcessing(config, listOf<SymbolProcessorProvider>(ProbeProvider()), messages).execute()
        val generated = out.resolve("kotlin").toFile().walk().filter { it.isFile }.map { it.name }.toList()
        return "exit=$exit generated=$generated messages=${messages.all}"
    }

    @Test
    fun entryPoint() {
        val dto = "package com.acme.shop\n@com.acme.probe.Dto class Order\n"
        report("entry-libraries", entry("dto", true, true, dto))
        report("entry-no-libraries", entry("dto", false, true, dto))
        val mapper = "package com.acme.shop\n@com.acme.probe.Mapper class Order(val total: java.math.BigDecimal, val at: java.time.Instant)\n"
        report("entry-jdk", entry("deferred-forever", true, true, mapper))
        report("entry-no-jdk", entry("deferred-forever", true, false, mapper))
    }

    @Test
    fun optionsBeforeConfigure() {
        val failure = runCatching { KotlinCompilation().apply { kspProcessorOptions = mutableMapOf("probe" to "dto") } }.exceptionOrNull()
        report("kct-options-before-configure", "${failure?.javaClass?.simpleName}: ${failure?.message}")
    }
}
"""

// ---------------------------------------------------------------- builds

fun settings(name: String, includes: List<String> = emptyList(), kspVersion: String = ksp, extraRepository: String = "") = """
pluginManagement {
    val kspVersion = providers.gradleProperty("kspVersion").getOrElse("$kspVersion")
    plugins { id("com.google.devtools.ksp") version kspVersion }
    repositories { gradlePluginPortal(); mavenCentral() }
}
dependencyResolutionManagement { repositories { mavenCentral()$extraRepository } }
rootProject.name = "$name"
${if (includes.isEmpty()) "" else includes.joinToString(", ", "include(", ")") { "\"$it\"" }}
"""

// Compiles in the Gradle JVM, so that no Kotlin daemon stays behind.
val gradleProperties = "kotlin.compiler.execution.strategy=in-process\n"

fun rootBuild(kotlin: String = kotlinVersion) = """
plugins {
    kotlin("jvm") version "$kotlin" apply false
    id("com.google.devtools.ksp") apply false
}
allprojects {
    group = "com.acme"
    version = "1.0"
}
"""

fun publishing(repo: Path) = """
apply(plugin = "maven-publish")
configure<PublishingExtension> {
    publications { create<MavenPublication>("main") { from(components["java"]) } }
    repositories { maven { url = uri("${repo.toUri()}") } }
}
"""

val kotlinModule = "plugins { kotlin(\"jvm\") }\n\nkotlin { jvmToolchain(25) }\n"

fun probeConsumer(probe: String, extra: String = "") = """
plugins {
    kotlin("jvm")
    id("com.google.devtools.ksp")
}
kotlin { jvmToolchain(25) }
dependencies {
    implementation(project(":probe-annotations"))
    ksp(project(":probe-processor"))
}
ksp {
    arg("probe", "$probe")
    $extra
}
"""

fun shopSource(pkg: String, text: String) = "package $pkg\n\n$text"

// ---------------------------------------------------------------- the shop of patterns.md

val shopRepo: Path get() = work.resolve("shop-repo")

fun processorSources(prefix: String, builder: String = code(read(processorPatterns), "// ksp: builder processor", "kotlin"),
                     registry: String = code(read(processorPatterns), "// ksp: registry processor", "kotlin"), services: Boolean = true): Map<String, String> {
    val p = read(processorPatterns)
    val t = read(testPatterns)
    val main = "$prefix/src/main/kotlin/com/acme/ksp/processor"
    val test = "$prefix/src/test/kotlin/com/acme/ksp/processor"
    val pkg = "com.acme.ksp.processor"
    val files = mutableMapOf(
        "$prefix/build.gradle.kts" to code(p, "// ksp: processor build", "kotlin") + "\n" + code(t, "// ksp: test build", "kotlin"),
        "$main/BuilderProcessor.kt" to shopSource(pkg, builder),
        "$main/RegistryProcessor.kt" to shopSource(pkg, registry),
        "$test/BuilderProcessorTest.kt" to shopSource(pkg, code(t, "// ksp: builder test", "kotlin")),
        "$test/RegistryProcessorTest.kt" to shopSource(pkg, code(t, "// ksp: registry test", "kotlin")),
        "$test/RegistrationTest.kt" to shopSource(pkg, code(t, "// ksp: registration test", "kotlin")),
        "$test/EntryPointTest.kt" to shopSource(pkg, code(t, "// ksp: entry point test", "kotlin")),
        "$test/IncrementalTest.kt" to shopSource(pkg, code(t, "// ksp: incremental test", "kotlin")),
    )
    if (services) {
        files["$prefix/src/main/resources/META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider"] = code(p, "# ksp: services", "text")
    }
    return files
}

fun annotationsModule(): Map<String, String> = mapOf(
    "annotations/build.gradle.kts" to kotlinModule,
    "annotations/src/main/kotlin/com/acme/ksp/Annotations.kt" to shopSource("com.acme.ksp", code(read(processorPatterns), "// ksp: annotations", "kotlin")),
)

fun appModule(prefix: String, build: String, source: String) = mapOf(
    "$prefix/build.gradle.kts" to build,
    "$prefix/src/main/kotlin/com/acme/shop/Shop.kt" to shopSource("com.acme.shop", source),
)

/** Test results of a module: class name to (tests, failures, failure messages). */
data class Tests(val tests: Int, val failures: Int, val messages: List<String>)

fun testResults(module: Path): Map<String, Tests> {
    val dir = module.resolve("build/test-results/test")
    if (!Files.isDirectory(dir)) return emptyMap()
    return Files.list(dir).use { files -> files.filter { it.toString().endsWith(".xml") }.toList() }.associate { file ->
        val xml = read(file)
        val counts = Regex("""tests="(\d+)" skipped="\d+" failures="(\d+)" errors="(\d+)"""").find(xml)!!.groupValues
        val messages = Regex("""<failure message="(.*?)"""", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { unescape(it.groupValues[1]) }.toList()
        file.fileName.toString().removePrefix("TEST-").removeSuffix(".xml").substringAfterLast('.') to Tests(counts[1].toInt(), counts[2].toInt() + counts[3].toInt(), messages)
    }
}

fun unescape(xml: String) = xml.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#10;", "\n").replace("&amp;", "&")

fun shop() {
    val p = read(processorPatterns)
    val files = mapOf(
        "settings.gradle.kts" to settings("shop", listOf("annotations", "processor", "app")),
        "build.gradle.kts" to rootBuild(),
        "gradle.properties" to gradleProperties,
    ) + annotationsModule() + processorSources("processor") + appModule("app", code(p, "// ksp: app build", "kotlin"), code(p, "// ksp: app", "kotlin"))
    val dir = project("shop", files)
    for (module in listOf("annotations", "processor")) dir.resolve("$module/build.gradle.kts").toFile().appendText(publishing(shopRepo))
    val run = exec(dir, gradle("--continue", ":app:run", ":processor:test", ":annotations:publish", ":processor:publish"))
    check(run.exit == 0, "The shop of patterns.md should build, run and pass its tests:\n${run.tail()}")
    val printed = Regex("It prints `([^`]+)` and `([^`]+)`").find(p)?.groupValues
    check(printed != null && printed[1] in run.output && printed[2] in run.output, "The application should print what patterns.md says: ${printed?.drop(1)}\n${run.tail()}")
    val results = testResults(dir.resolve("processor"))
    val expected = mapOf("BuilderProcessorTest" to 4, "RegistryProcessorTest" to 1, "RegistrationTest" to 1, "EntryPointTest" to 1, "IncrementalTest" to 1)
    for ((name, count) in expected) {
        val r = results[name]
        check(r != null && r.tests == count && r.failures == 0, "$name of ksp-test should pass its $count tests: $r")
    }
    check(dir.resolve("app/build/generated/ksp/main/kotlin/com/acme/shop/OrderBuilder.kt").exists(), "KSP should write build/generated/ksp/main/kotlin")
    check(run.output.lines().none { it.startsWith("e: ") }, "The shop should build without errors")
}

/** Copies of the processor with one mistake each, and the tests that catch it. */
fun mutants() {
    val p = read(processorPatterns)
    val builder = code(p, "// ksp: builder processor", "kotlin")
    val registry = code(p, "// ksp: registry processor", "kotlin")
    val noDefer = builder.replace("val (valid, deferred) = symbols.partition { it.validate(apiFeatures = apiFeatures) }", "val valid = symbols\n        val deferred = emptyList<KSAnnotated>()")
    check(noDefer != builder, "The builder of patterns.md should defer with symbols.partition { it.validate(apiFeatures = apiFeatures) }")
    val isolating = registry.replace("writeTo(codeGenerator, aggregating = true)", "writeTo(codeGenerator, aggregating = false)")
    check(isolating != registry, "The registry of patterns.md should be written with aggregating = true")
    val oldSymbols = registry.replace(Regex("""    // Collected over all rounds.*?\n    override fun finish\(\) \{\n""", RegexOption.DOT_MATCHES_ALL), """
    private val types = mutableListOf<KSClassDeclaration>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        types += resolver.getSymbolsWithAnnotation(Registered::class.qualifiedName!!).filterIsInstance<KSClassDeclaration>()
        return emptyList()
    }

    override fun finish() {
        val names = types.map { it.qualifiedName!!.asString() }.sorted()
        val files = types.map { it.containingFile!! }
""".removePrefix("\n"))
    check(oldSymbols != registry, "The registry of patterns.md should keep names and files over the rounds")
    val app = code(p, "// ksp: app", "kotlin")
    val appBuild = code(p, "// ksp: app build", "kotlin")
    fun appOf(processor: String, more: String = "") = appBuild.replace("ksp(project(\":processor\"))", "ksp(project(\":$processor\"))$more").replace(Regex("\napplication \\{.*\\}\n"), "\n")
    val noBuilderUse = "import com.acme.ksp.Builder\n\n@Builder\ndata class Order(val id: Long)\n"
    val modules = listOf("annotations", "processor-no-services", "processor-isolating", "processor-no-defer", "processor-old-symbols", "app-no-services", "app-no-services-moshi", "app-old-symbols")
    val files = mapOf("settings.gradle.kts" to settings("mutants", modules), "build.gradle.kts" to rootBuild(), "gradle.properties" to gradleProperties) +
        annotationsModule() +
        processorSources("processor-no-services", services = false) +
        processorSources("processor-isolating", registry = isolating) +
        processorSources("processor-no-defer", builder = noDefer) +
        processorSources("processor-old-symbols", registry = oldSymbols) +
        appModule("app-no-services", appOf("processor-no-services"), noBuilderUse) +
        appModule("app-no-services-moshi", appOf("processor-no-services", "\n    ksp(\"com.squareup.moshi:moshi-kotlin-codegen:$moshi\")"), noBuilderUse) +
        appModule("app-old-symbols", appOf("processor-old-symbols"), app)
    val dir = project("mutants", files)
    val run = exec(dir, gradle("--continue",
        ":processor-no-services:test", "--tests", "*BuilderProcessorTest", "--tests", "*RegistrationTest",
        ":processor-isolating:test", "--tests", "*RegistryProcessorTest", "--tests", "*IncrementalTest",
        ":processor-no-defer:test", "--tests", "*BuilderProcessorTest",
        ":app-no-services:kspKotlin", ":app-no-services-moshi:kspKotlin", ":app-old-symbols:kspKotlin"))

    val noServices = testResults(dir.resolve("processor-no-services"))
    val noServicesApp = taskOutput(run.output, ":app-no-services:kspKotlin")
    val ok1 = noServices["BuilderProcessorTest"]?.failures == 0 && noServices["RegistrationTest"]?.failures == 1 &&
        "e: [ksp] No providers found in processor classpath." in noServicesApp
    check(ok1, "Without the services file the compile tests should pass, the ServiceLoader test fail, and the build fail: $noServices\n$noServicesApp")
    if (ok1) testedOn(testPitfalls, "| A compile test that creates the provider |", "kctfork")
    val mixed = taskOutput(run.output, ":app-no-services-moshi:kspKotlin")
    val ok2 = ok1 && mixed.isNotEmpty() && "FAILED" !in mixed.lines().first() && !dir.resolve("app-no-services-moshi/build/generated/ksp/main/kotlin/com/acme/shop/OrderBuilder.kt").exists()
    check(ok2, "Next to another processor, a processor without services file should be skipped without a message:\n$mixed")
    if (ok2) testedOn(processorPitfalls, "| No `META-INF/services` file, or a wrong name in it |", "Gradle")

    val iso = testResults(dir.resolve("processor-isolating"))
    val ok3 = iso["RegistryProcessorTest"]?.failures == 0 && iso["IncrementalTest"]?.failures == 1 &&
        iso["IncrementalTest"]!!.messages.any { "listOf(\"com.acme.shop.Refund\")" in it }
    check(ok3, "With aggregating = false the kctfork test should pass and the TestKit test fail with only Refund: $iso")
    if (ok3) testedOn(testPitfalls, "| A compile test of an aggregating output |", "kctfork", "Gradle")
    check(ok3 && "the second build writes only `listOf(\"com.acme.shop.Refund\")`" in flat(read(testPatterns)), "ksp-test's patterns.md should quote the registry of the failing TestKit test")

    val noDeferResults = testResults(dir.resolve("processor-no-defer"))
    val errorType = "Error type '<ERROR TYPE: Money>' is not resolvable in the current round of processing."
    val ok4 = noDeferResults["BuilderProcessorTest"]?.let { it.failures == 1 && it.messages.any { m -> errorType in m } } == true
    check(ok4, "Without the deferral only the test with the second provider should fail, with $errorType: $noDeferResults")
    if (ok4) testedOn(testPitfalls, "| A compile test with only the processor under test |", "kctfork")
    check(errorType in flat(read(testPatterns)), "ksp-test's patterns.md should quote: $errorType")

    val old = taskOutput(run.output, ":app-old-symbols:kspKotlin")
    val ok5 = "KaInvalidLifetimeOwnerAccessException" in old && "PSI has changed since creation" in old
    check(ok5, "A registry that keeps KSClassDeclarations until finish() should fail in Gradle:\n${old.take(2000)}")
    if (ok5) oldSymbolsIn += "Gradle"
}

val oldSymbolsIn = mutableSetOf<String>()

// ---------------------------------------------------------------- Maven

fun mavenPom(name: String, plugins: String, repo: Path) = """
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>$name</artifactId>
  <version>1.0</version>
  <properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <kotlin.version>$kotlinVersion</kotlin.version>
    <kotlin.compiler.daemon>false</kotlin.compiler.daemon>
  </properties>
  <repositories><repository><id>shop</id><url>${repo.toUri()}</url></repository></repositories>
  <pluginRepositories><pluginRepository><id>shop</id><url>${repo.toUri()}</url></pluginRepository></pluginRepositories>
  <dependencies>
    <dependency><groupId>com.acme</groupId><artifactId>annotations</artifactId><version>1.0</version></dependency>
    <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>${'$'}{kotlin.version}</version></dependency>
  </dependencies>
  <build>
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <plugins>
$plugins
    </plugins>
  </build>
</project>
""".trimStart()

val kotlinMavenPlugin = """
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <version>${'$'}{kotlin.version}</version>
  <configuration><jvmTarget>25</jvmTarget></configuration>
  <executions><execution><id>compile</id><goals><goal>compile</goal></goals></execution></executions>
</plugin>
"""

fun maven() {
    val p = read(processorPatterns)
    val block = code(p, "<!-- ksp: maven -->", "xml")
    val app = code(p, "// ksp: app", "kotlin")
    val source = "src/main/kotlin/com/acme/shop/Shop.kt"
    val printed = Regex("It prints `([^`]+)` and `([^`]+)`").find(p)!!.groupValues
    val stdlib = repository.resolve("org/jetbrains/kotlin/kotlin-stdlib/$kotlinVersion/kotlin-stdlib-$kotlinVersion.jar")

    val dir = project("maven", mapOf("pom.xml" to mavenPom("maven", block + kotlinMavenPlugin, shopRepo), source to shopSource("com.acme.shop", app)))
    val build = exec(dir, mvn("compile"))
    check(build.exit == 0, "The Maven block of patterns.md should build the shop:\n${build.tail()}")
    val run = exec(dir, listOf(System.getProperty("java.home") + "/bin/java", "-cp", "${dir.resolve("target/classes")}${java.io.File.pathSeparator}$stdlib", "com.acme.shop.ShopKt"))
    check(run.exit == 0 && printed[1] in run.output && printed[2] in run.output, "The Maven build should print what patterns.md says:\n${run.tail()}")

    // A source deleted without clean: with and without the clean execution of the block
    val withoutClean = block.replace(Regex("<plugin>\\s*<artifactId>maven-clean-plugin</artifactId>.*?</plugin>\\s*", RegexOption.DOT_MATCHES_ALL), "")
    check(withoutClean != block, "The Maven block should empty the output folders with maven-clean-plugin")
    val stale = mutableMapOf<String, String>()
    for ((name, plugins) in mapOf("maven-clean" to block, "maven-no-clean" to withoutClean)) {
        val d = project(name, mapOf("pom.xml" to mavenPom(name, plugins + kotlinMavenPlugin, shopRepo), source to shopSource("com.acme.shop", app)))
        val first = exec(d, mvn("compile"))
        check(first.exit == 0, "$name: the first Maven build should pass:\n${first.tail()}")
        // Order and its builder go
        d.resolve(source).writeText(shopSource("com.acme.shop", "import com.acme.ksp.Registered\n\n@Registered\nclass Invoice\n\nfun main() = println(registered)\n"))
        val second = exec(d, mvn("compile"))
        val unresolved = "Unresolved reference 'Order'" in second.output
        stale[name] = "exit=${if (second.exit == 0) 0 else 1} builder=${d.resolve("target/generated-sources/ksp/com/acme/shop/OrderBuilder.kt").exists()} unresolved=$unresolved"
    }
    // The class files of the first build stay too, so the old builder still compiles
    val ok1 = stale["maven-no-clean"] == "exit=0 builder=true unresolved=false" && stale["maven-clean"] == "exit=0 builder=false unresolved=false"
    check(ok1, "Without clean the builder of the deleted class should stay and be compiled, with the block's clean it should go: $stale")
    if (ok1) testedOn(processorPitfalls, "| Maven: a source deleted without `clean` |", "Maven")

    // No -libraries
    val noLibraries = block.replace(Regex("\\s*<argument>-libraries=[^<]*</argument>"), "")
    check(noLibraries != block, "The Maven block should pass -libraries")
    val d = project("maven-no-libraries", mapOf("pom.xml" to mavenPom("maven-no-libraries", noLibraries + kotlinMavenPlugin, shopRepo), source to shopSource("com.acme.shop", app)))
    val r = exec(d, mvn("compile"))
    val out = d.resolve("target/generated-sources/ksp/com/acme/shop")
    val registry = out.resolve("Registry.kt").let { if (it.exists()) flat(read(it)) else "missing" }
    val ok2 = r.exit != 0 && "Unresolved reference 'OrderBuilder'" in r.output && !out.resolve("OrderBuilder.kt").exists() && "= listOf()" in registry
    check(ok2, "Without -libraries KSP should write no builder and an empty registry, and the compiler fail at OrderBuilder: $registry\n${r.tail()}")
    if (ok2) librariesIn += "Maven"

    // The old Maven plugin
    val dyescape = """
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <version>${'$'}{kotlin.version}</version>
  <configuration>
    <jvmTarget>25</jvmTarget>
    <compilerPlugins><compilerPlugin>ksp</compilerPlugin></compilerPlugins>
    <pluginOptions><option>ksp:apoption=registry.package=com.acme.shop</option></pluginOptions>
  </configuration>
  <executions><execution><id>compile</id><goals><goal>compile</goal></goals></execution></executions>
  <dependencies>
    <dependency><groupId>com.dyescape</groupId><artifactId>kotlin-maven-symbol-processing</artifactId><version>1.6</version></dependency>
    <dependency><groupId>com.acme</groupId><artifactId>processor</artifactId><version>1.0</version></dependency>
  </dependencies>
</plugin>
"""
    val dy = project("maven-dyescape", mapOf("pom.xml" to mavenPom("maven-dyescape", dyescape, shopRepo), source to shopSource("com.acme.shop", app)))
    val dr = exec(dy, mvn("compile"))
    val ok3 = dr.exit != 0 && "NoSuchMethodError: 'void org.jetbrains.kotlin.cli.common.CLICompiler.parseArguments(" in dr.output
    check(ok3, "The dyescape plugin should fail with Kotlin $kotlinVersion:\n${dr.tail()}")
    if (ok3) testedOn(processorPitfalls, "| Maven: `com.dyescape:kotlin-maven-symbol-processing` 1.6 |", "Maven")
}

val librariesIn = mutableSetOf<String>()

// ---------------------------------------------------------------- the probes

val probeRepo: Path get() = work.resolve("probe-repo")

fun sourceFile(module: String, name: String, text: String, set: String = "main", language: String = "kotlin") =
    "$module/src/$set/$language/com/acme/shop/$name" to text

fun probes() {
    val ann = "import com.acme.probe."
    val files = mutableMapOf(
        "probe-annotations/build.gradle.kts" to kotlinModule + publishing(probeRepo),
        "probe-annotations/src/main/kotlin/com/acme/probe/Annotations.kt" to probeAnnotations.trimStart(),
        "probe-processor/build.gradle.kts" to kotlinModule + """
dependencies {
    implementation(project(":probe-annotations"))
    implementation("com.google.devtools.ksp:symbol-processing-api:$ksp")
    implementation("com.squareup:kotlinpoet-ksp:$kotlinpoet")
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:ksp:$kctfork")
    testImplementation("com.google.devtools.ksp:symbol-processing-aa-embeddable:$ksp")
    testImplementation("com.google.devtools.ksp:symbol-processing-common-deps:$ksp")
}
tasks.test {
    useJUnitPlatform()
    testLogging { showStandardStreams = true }
}
""" + publishing(probeRepo),
        "probe-processor/src/main/kotlin/com/acme/probe/processor/Probes.kt" to probeProcessor.trimStart(),
        "probe-processor/src/main/resources/META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider" to "com.acme.probe.processor.ProbeProvider\n",
        "probe-processor/src/test/kotlin/com/acme/probe/processor/TestProbes.kt" to probeTests.trimStart(),
    )
    fun module(name: String, probe: String, vararg sources: Pair<String, String>, extra: String = "", more: String = "") {
        files["$name/build.gradle.kts"] = probeConsumer(probe, extra) + more
        for ((file, text) in sources) files[file] = text
    }
    val order = "package com.acme.shop\n${ann}Dto\n@Dto class Order\n"
    module("short-name", "short-name", sourceFile("short-name", "Order.kt", order))
    val mapper = "package com.acme.shop\n${ann}Dto\n${ann}Mapper\n@Dto class Order(val id: Long)\n@Mapper class OrderMapper(val dto: OrderDto, val id: Long)\n"
    module("no-defer", "no-defer", sourceFile("no-defer", "Order.kt", mapper))
    module("defer", "defer", sourceFile("defer", "Order.kt", mapper))
    module("registry-every-round", "registry-every-round", sourceFile("registry-every-round", "Order.kt",
        "package com.acme.shop\n${ann}Dto\n${ann}Registered\n@Dto @Registered class Order\n@Registered class Invoice\n"))
    module("deferred-forever", "deferred-forever", sourceFile("deferred-forever", "Order.kt", "package com.acme.shop\n${ann}Mapper\n@Mapper class OrderMapper(val dto: MissingDto)\n"))
    val probed = "package com.acme.shop\n${ann}Probe\n\n@Probe\nclass Order(val id: Long)\n"
    module("error", "error", sourceFile("error", "Order.kt", probed))
    module("throw", "throw", sourceFile("throw", "Order.kt", probed))
    module("warn", "warn", sourceFile("warn", "Order.kt", probed))
    module("warn-as-error", "warn", sourceFile("warn-as-error", "Order.kt", probed), extra = "allWarningsAsErrors = true")
    module("arguments", "arguments", sourceFile("arguments", "Orders.kt",
        "package com.acme.shop\n${ann}Kind\n${ann}Route\nclass OrderHandler\n@Route(handler = OrderHandler::class, kind = Kind.POST)\nclass Orders\n"))
    module("declarations", "declarations",
        sourceFile("declarations", "Types.kt", "package com.acme.shop\n${ann}Probe\nimport java.math.BigDecimal\ntypealias Money = BigDecimal\n" +
            "@Probe data class Line(val price: Money, val tags: List<String?>?, val note: String?)\n@Probe enum class Status { NEW, DONE }\n@Probe class Box<T>(val content: T)\n"),
        sourceFile("declarations", "Customer.java", "package com.acme.shop;\n\nimport com.acme.probe.Probe;\n\n@Probe\npublic class Customer {\n    private final String name;\n\n" +
            "    public Customer(String name) {\n        this.name = name;\n    }\n\n    public String getName() {\n        return name;\n    }\n}\n", language = "java"))
    files["library-lib/build.gradle.kts"] = kotlinModule + "dependencies { implementation(project(\":probe-annotations\")) }\n"
    files["library-lib/src/main/kotlin/com/acme/lib/Customer.kt"] = "package com.acme.lib\n${ann}Dto\n@Dto class Customer\n"
    module("library", "library", sourceFile("library", "Order.kt", order), more = "dependencies { implementation(project(\":library-lib\")) }\n")
    module("static-a", "static", sourceFile("static-a", "A.kt", "package com.acme.shop\n${ann}Registered\n@Registered class Alpha\n"))
    module("static-b", "static", sourceFile("static-b", "B.kt", "package com.acme.shop\n${ann}Registered\n@Registered class Beta\n"), more = "dependencies { implementation(project(\":static-a\")) }\n")
    val fixture = "package com.acme.shop\n${ann}Dto\n@Dto class Fixture\nval dto = FixtureDto()\n"
    module("test-sources", "dto", sourceFile("test-sources", "Order.kt", order), sourceFile("test-sources", "Fixture.kt", fixture, set = "test"))
    module("test-sources-ksptest", "dto", sourceFile("test-sources-ksptest", "Order.kt", order), sourceFile("test-sources-ksptest", "Fixture.kt", fixture, set = "test"),
        more = "dependencies { kspTest(project(\":probe-processor\")) }\n")
    val modules = files.keys.map { it.substringBefore('/') }.distinct()
    files["settings.gradle.kts"] = settings("probes", modules)
    files["build.gradle.kts"] = rootBuild()
    files["gradle.properties"] = gradleProperties
    val dir = project("probes", files)
    val run = exec(dir, gradle("--continue", "assemble", "testClasses", ":probe-processor:test", ":probe-annotations:publish", ":probe-processor:publish"))
    check("probe-processor:compileKotlin FAILED" !in run.output, "The probe processor should compile:\n${run.tail()}")

    fun ksp(module: String) = taskOutput(run.output, ":$module:kspKotlin")
    // The outcome is on the header of the last part.
    fun failed(module: String, task: String = "kspKotlin") = "> Task :$module:$task FAILED" in taskOutput(run.output, ":$module:$task").lines()
    fun row(file: Path, row: String, ok: Boolean, problem: String, vararg where: String = arrayOf("Gradle")) {
        check(ok, problem)
        if (ok) testedOn(file, row, *where)
    }

    row(processorPitfalls, "| `getSymbolsWithAnnotation` with the simple name |", "PROBE: short=0 qualified=1" in ksp("short-name"), "The simple name should find nothing: ${ksp("short-name")}")
    val errorType = "round=1 dto isError=true typeName=IllegalArgumentException: Error type '<ERROR TYPE: OrderDto>' is not resolvable in the current round of processing."
    row(processorPitfalls, "| A type that another processor generates, read without `validate` |",
        errorType in ksp("no-defer") && "round=2 dto isError=false typeName=com.acme.shop.OrderDto" in ksp("defer") && "round=1 dto" !in ksp("defer"),
        "The generated type should be an error type in round 1, and resolve in round 2 with deferral:\n${ksp("no-defer")}\n${ksp("defer")}")
    row(processorPitfalls, "| A symbol that stays deferred until the end |",
        !failed("deferred-forever") && failed("deferred-forever", "compileKotlin") && "Unresolved reference 'MissingDto'" in run.output && "Unable to process" !in run.output,
        "A symbol deferred to the end should pass KSP without a message and fail the compiler:\n${ksp("deferred-forever")}")
    row(processorPitfalls, "| A file with a fixed name written in every round |",
        failed("registry-every-round") && Regex("kotlin\\.io\\.FileAlreadyExistsException: \\S*/Registry\\.kt").containsMatchIn(ksp("registry-every-round")),
        "Writing Registry.kt in every round should fail in round 2:\n${ksp("registry-every-round")}")
    row(processorPitfalls, "| An exception in the processor |",
        Regex("e: \\[ksp\\] \\S*/error/src/main/kotlin/com/acme/shop/Order\\.kt:5: @Probe needs a data class").containsMatchIn(ksp("error")) &&
            "PROBE: onError called" in ksp("error") && "finish called" !in ksp("error") && "e: [ksp] java.lang.IllegalStateException: Cannot handle Order" in ksp("throw"),
        "logger.error should name file and line and call onError, an exception not:\n${ksp("error")}\n${ksp("throw")}")
    row(processorPitfalls, "| `allWarningsAsErrors = true` in `ksp { }` |", !failed("warn") && failed("warn-as-error") && "Deprecated usage" in ksp("warn"),
        "A warning should fail KSP only with allWarningsAsErrors:\n${ksp("warn-as-error")}")
    val args = ksp("arguments")
    row(processorPitfalls, "| A `KClass` argument read with `getAnnotationsByType` |",
        "PROBE by-type-handler: com.google.devtools.ksp.KSTypeNotPresentException: java.lang.ClassNotFoundException: com.acme.shop.OrderHandler" in args &&
            "PROBE by-type-path: / kind=POST" in args && "handler=KSType:OrderHandler" in args, "A KClass value should fail with getAnnotationsByType and be a KSType in arguments:\n$args")
    val enumOk = "kind=KSClassDeclaration:Kind.POST" in args
    row(processorPitfalls, "| An enum entry as an argument |", enumOk, "An enum value should be a KSClassDeclaration:\n$args")
    row(upgradePitfalls, "| A processor that reads enum entries in annotation arguments as `KSType` |", enumOk, "An enum value should be a KSClassDeclaration", "Kotlin $kotlinVersion")
    row(processorPitfalls, "| An argument that the user left out |", "path=String:/" in args && "defaults=kind, path" in args, "Left-out arguments should be in arguments with their defaults:\n$args")
    val decl = ksp("declarations")
    row(processorPitfalls, "| Types written from `declaration.qualifiedName` |",
        "PROBE Line.tags declaration=KSClassDeclaration qualified=kotlin.collections.List typeName=kotlin.collections.List<kotlin.String?>?" in decl &&
            "PROBE Line.note declaration=KSClassDeclaration qualified=kotlin.String typeName=kotlin.String?" in decl, "qualifiedName should lose type arguments and ?:\n$decl")
    val aliasOk = "PROBE Line.price declaration=KSTypeAlias qualified=com.acme.shop.Money typeName=com.acme.shop.Money" in decl
    row(processorPitfalls, "| A property whose type is a type alias |", aliasOk, "A type alias should stay a KSTypeAlias:\n$decl")
    row(upgradePitfalls, "| A processor that expects type aliases expanded |", aliasOk, "A type alias should stay a KSTypeAlias", "Kotlin $kotlinVersion")
    row(processorPitfalls, "| A Java class with the annotation |", "PROBE Customer origin=JAVA primaryConstructor=false" in decl, "A Java class should be processed without primary constructor:\n$decl")
    row(upgradePitfalls, "| A processor that lists the functions of a data class |", "functions=[component1, component2, component3, copy]" in decl, "A data class should have componentN and copy:\n$decl", "Kotlin $kotlinVersion")
    row(upgradePitfalls, "| A processor that reads the super types of an enum class |", "PROBE Status origin=KOTLIN primaryConstructor=true functions=[] superTypes=[kotlin.Enum]" in decl,
        "An enum class should have kotlin.Enum as super type:\n$decl", "Kotlin $kotlinVersion")
    row(upgradePitfalls, "| A processor that reads the bounds of a type parameter |", "PROBE Box<T> bounds=[Any?]" in decl, "An unbounded T should have the bound Any?:\n$decl", "Kotlin $kotlinVersion")
    row(processorPitfalls, "| A class with the annotation in a library |", "PROBE: annotated=[Order] fromPackage=[Customer]" in ksp("library"),
        "Library classes should come only from getDeclarationsFromPackage:\n${ksp("library")}")
    val testSources = taskOutput(run.output, ":test-sources:compileTestKotlin")
    row(processorPitfalls, "| Test sources and only `ksp(...)` |",
        "Unresolved reference 'FixtureDto'" in testSources && dir.resolve("test-sources-ksptest/build/generated/ksp/test/kotlin/com/acme/shop/FixtureDto.kt").exists(),
        "ksp should not process test sources, kspTest should:\n$testSources")
    val staticDefault = "PROBE: seen=[Alpha, Beta]" in ksp("static-b")
    check(staticDefault, "KSP $ksp should share the processor class loader between modules: ${ksp("static-b")}")
    val noCache = exec(dir, gradle("--rerun-tasks", "-Pksp.classloader.cache.processors=false", ":static-b:kspKotlin"))
    val older = exec(dir, gradle("--rerun-tasks", "-PkspVersion=2.3.15", ":static-b:kspKotlin"))
    val staticOk = staticDefault && "PROBE: seen=[Beta]" in taskOutput(noCache.output, ":static-b:kspKotlin") && "PROBE: seen=[Beta]" in taskOutput(older.output, ":static-b:kspKotlin")
    check(staticOk, "Without the class loader cache, and on KSP 2.3.15, the second module should see only Beta:\n${noCache.tail()}\n${older.tail()}")
    if (staticOk) testedOn(processorPitfalls, "| State in an `object` or a companion |", "KSP 2.3.15", "KSP $ksp")

    // The tests of the probe processor: kctfork and KSP2's entry point
    val t = Regex("PROBE ([a-z-]+): (.*)").findAll(taskOutput(run.output, ":probe-processor:test")).associate { it.groupValues[1] to it.groupValues[2].trim() }
    check(t.size >= 10, "The tests of the probe processor should report: $t\n${run.tail()}")
    row(testPitfalls, "| kctfork without `inheritClassPath` |",
        t["kct-no-inherit"]?.let { it.startsWith("exit=COMPILATION_ERROR generated=0") && "Unresolved reference 'probe'" in it } == true && t["kct-inherit"] == "exit=OK generated=1",
        "Without inheritClassPath the annotation should not resolve: ${t["kct-no-inherit"]}", "kctfork")
    check(t["kct-isolating-registry"] == "exit=OK val registered = listOf(\"Alpha\", \"Beta\")", "kctfork should not show the isolating registry bug: ${t["kct-isolating-registry"]}")
    val oldKct = t["kct-old-symbols"]?.let { it.startsWith("exit=INTERNAL_ERROR") && "KaInvalidLifetimeOwnerAccessException" in it } == true &&
        t["kct-old-symbols-incremental"]?.startsWith("exit=OK") == true && t["kct-old-symbols-one-round"] == "exit=OK"
    check(oldKct, "kctfork should fail on old symbols only without its incremental mode: ${t["kct-old-symbols"]}, ${t["kct-old-symbols-incremental"]}")
    if (oldKct) oldSymbolsIn += "kctfork"
    row(testPitfalls, "| `kspIncremental` or `kspProcessorOptions` before `configureKsp` |", t["kct-options-before-configure"] == "IllegalStateException: KSP not configured",
        "Options before configureKsp should fail: ${t["kct-options-before-configure"]}", "kctfork")
    val entryOk = t["entry-libraries"] == "exit=OK generated=[OrderDto.kt] messages=[]" && t["entry-no-libraries"] == "exit=OK generated=[] messages=[]"
    check(entryOk, "KSP2 without libraries should generate nothing without a message: ${t["entry-libraries"]}, ${t["entry-no-libraries"]}")
    if (entryOk) librariesIn += "KSP2 API"
    row(testPitfalls, "| No `jdkHome` in KSP2's configuration |",
        t["entry-jdk"]?.let { "total isError=false typeName=java.math.BigDecimal" in it && "at isError=false typeName=java.time.Instant" in it } == true &&
            t["entry-no-jdk"] == "exit=OK generated=[] messages=[]",
        "Without jdkHome the JDK types should not resolve and the class be deferred silently: ${t["entry-jdk"]}, ${t["entry-no-jdk"]}", "KSP2 API")
}

/** The registries and the builder without originating file, built incrementally. */
fun incremental() {
    val files = mutableMapOf(
        "probe-annotations/build.gradle.kts" to kotlinModule,
        "probe-annotations/src/main/kotlin/com/acme/probe/Annotations.kt" to probeAnnotations.trimStart(),
        "probe-processor/build.gradle.kts" to kotlinModule + "dependencies {\n    implementation(project(\":probe-annotations\"))\n    implementation(\"com.google.devtools.ksp:symbol-processing-api:$ksp\")\n    implementation(\"com.squareup:kotlinpoet-ksp:$kotlinpoet\")\n}\n",
        "probe-processor/src/main/kotlin/com/acme/probe/processor/Probes.kt" to probeProcessor.trimStart(),
        "probe-processor/src/main/resources/META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider" to "com.acme.probe.processor.ProbeProvider\n",
        "isolating/build.gradle.kts" to probeConsumer("registry", "arg(\"aggregating\", \"false\")"),
        "aggregating/build.gradle.kts" to probeConsumer("registry", "arg(\"aggregating\", \"true\")"),
        "no-origin/build.gradle.kts" to probeConsumer("no-origin"),
        "settings.gradle.kts" to settings("incremental", listOf("probe-annotations", "probe-processor", "isolating", "aggregating", "no-origin")),
        "build.gradle.kts" to rootBuild(),
        "gradle.properties" to gradleProperties + "ksp.incremental.log=true\n",
    )
    fun registered(name: String) = "package com.acme.shop\nimport com.acme.probe.Registered\n@Registered class $name\n"
    for (m in listOf("isolating", "aggregating")) for (n in listOf("Alpha", "Beta")) files[sourceFile(m, "$n.kt", "").first] = registered(n)
    files[sourceFile("no-origin", "Order.kt", "").first] = "package com.acme.shop\nimport com.acme.probe.Dto\n@Dto class Order(val id: Long)\n"
    files[sourceFile("no-origin", "Other.kt", "").first] = "package com.acme.shop\nclass Other\n"
    val dir = project("incremental", files)
    fun registry(m: String) = dir.resolve("$m/build/generated/ksp/main/kotlin/com/acme/shop/Registry.kt").let { if (it.exists()) read(it).lines().last { l -> l.isNotBlank() } else "missing" }
    val dto = dir.resolve("no-origin/build/generated/ksp/main/kotlin/com/acme/shop/OrderDto.kt")
    val first = exec(dir, gradle("assemble"))
    val before = listOf(registry("isolating"), registry("aggregating"), dto.exists())
    for (m in listOf("isolating", "aggregating")) dir.resolve(sourceFile(m, "Gamma.kt", "").first).writeText(registered("Gamma"))
    dir.resolve(sourceFile("no-origin", "Other.kt", "").first).writeText("package com.acme.shop\nclass Other(val x: Int)\n")
    val second = exec(dir, gradle("assemble"))
    check(first.exit == 0 && second.exit == 0, "The incremental builds should pass:\n${second.tail()}")
    val all = "val registered = listOf(\"Alpha\", \"Beta\")"
    check(before == listOf(all, all, true), "The first build should write both registries and the Dto: $before")
    val ok1 = registry("isolating") == "val registered = listOf(\"Gamma\")" && registry("aggregating") == "val registered = listOf(\"Alpha\", \"Beta\", \"Gamma\")"
    check(ok1, "After adding Gamma the isolating registry should hold only Gamma, the aggregating one all: ${registry("isolating")}, ${registry("aggregating")}")
    if (ok1) testedOn(processorPitfalls, "| A list of all annotated classes written with `aggregating = false` |", "Gradle")
    val ok2 = before[2] == true && !dto.exists()
    check(ok2, "After a change of another file the Dto without originating file should be gone")
    if (ok2) testedOn(processorPitfalls, "| An output without originating files |", "Gradle")
    check(dir.resolve("isolating/build/kspCaches/main/logs").let { Files.isDirectory(it) && Files.list(it).use { s -> s.count() } > 0 },
        "ksp.incremental.log=true should write build/kspCaches/main/logs/")
}

// ---------------------------------------------------------------- builds with other versions

/** A one-module build with the probe processor of probeRepo. */
fun consumer(name: String, kotlin: String = kotlinVersion, kspVersion: String = ksp, plugins: String = "", dependencies: String, extra: String = "", source: String,
             properties: String = ""): Path {
    val build = """
plugins {
    kotlin("jvm") version "$kotlin"
    id("com.google.devtools.ksp") version "$kspVersion"
$plugins
}
kotlin { jvmToolchain(25) }
dependencies {
$dependencies
}
$extra
"""
    return project(name, mapOf(
        "settings.gradle.kts" to settings(name, kspVersion = kspVersion, extraRepository = "; maven { url = uri(\"${probeRepo.toUri()}\") }").replace(Regex("\n    val kspVersion.*\n    plugins \\{.*\\}"), ""),
        "build.gradle.kts" to build,
        "gradle.properties" to gradleProperties + properties,
        "src/main/kotlin/com/acme/shop/Shop.kt" to source,
    ))
}

fun versions() {
    val probeDeps = "    implementation(\"com.acme:probe-annotations:1.0\")\n    ksp(\"com.acme:probe-processor:1.0\")"
    val dtoUse = "package com.acme.shop\nimport com.acme.probe.Dto\n@Dto class Order\n"
    fun run(dir: Path, vararg tasks: String) = exec(dir, gradle(*tasks))

    val ksp1 = run(consumer("use-ksp1", dependencies = probeDeps, extra = "ksp { arg(\"probe\", \"dto\") }", source = dtoUse, properties = "ksp.useKSP2=false\n"), "assemble")
    val ok1 = ksp1.exit != 0 && "KSP1 is no longer available. Please use KSP2 instead and do not explicitly set ksp.useKsp2 to false via the DSL or the Gradle property." in ksp1.output
    check(ok1, "ksp.useKSP2=false should stop the build:\n${ksp1.tail()}")
    if (ok1) testedOn(upgradePitfalls, "| `ksp.useKSP2=false` |", "Kotlin $kotlinVersion")

    val old = run(consumer("kgp-2.2.0", kotlin = "2.2.0", dependencies = probeDeps, extra = "ksp { arg(\"probe\", \"dto\") }", source = dtoUse), "kspKotlin")
    val min = consumer("kgp-2.2.10", kotlin = "2.2.10", dependencies = probeDeps, extra = "ksp { arg(\"probe\", \"dto\") }", source = dtoUse)
    val minRun = run(min, "kspKotlin")
    val ok2 = old.exit != 0 && "The minimum supported Kotlin Gradle Plugin version is 2.2.10 (found 2.2.0)." in old.output &&
        minRun.exit == 0 && min.resolve("build/generated/ksp/main/kotlin/com/acme/shop/OrderDto.kt").exists()
    check(ok2, "KSP $ksp should refuse the Kotlin Gradle plugin 2.2.0 and run with 2.2.10:\n${old.tail()}\n${minRun.tail()}")
    if (ok2) testedOn(upgradePitfalls, "| A Kotlin Gradle plugin below 2.2.10 |", "Kotlin 2.2.0", "Kotlin 2.2.10")

    val skew = listOf("2.3.12", "2.3.13", "2.3.14").associateWith { v ->
        run(consumer("skew-$v", kspVersion = v, dependencies = probeDeps, extra = "ksp { arg(\"probe\", \"features\") }", source = dtoUse), "kspKotlin")
    }
    val noSuchMethod = "NoSuchMethodError: 'boolean com.google.devtools.ksp.UtilsKt.validate\$default("
    val ok3 = skew.getValue("2.3.12").exit != 0 && noSuchMethod in skew.getValue("2.3.12").output && skew.getValue("2.3.13").exit != 0 && noSuchMethod in skew.getValue("2.3.13").output &&
        skew.getValue("2.3.14").exit == 0 && "PROBE: valid=1" in skew.getValue("2.3.14").output
    check(ok3, "A processor with apiFeatures should fail on KSP 2.3.12 and 2.3.13 and run on 2.3.14:\n${skew.values.joinToString("\n") { it.tail() }}")
    if (ok3) testedOn(processorPitfalls, "| A processor built on the API of KSP 2.3.14 or later |", "KSP 2.3.12", "KSP 2.3.13", "KSP 2.3.14")

    val propsSource = "package com.acme.shop\nimport org.springframework.boot.context.properties.ConfigurationProperties\n@ConfigurationProperties(\"shop\")\nclass ShopProperties(val name: String = \"acme\")\n"
    val apKsp = run(consumer("java-processor-ksp", dependencies = "    implementation(\"org.springframework.boot:spring-boot:$boot\")\n    ksp(\"org.springframework.boot:spring-boot-configuration-processor:$boot\")", source = propsSource), "assemble")
    val apKaptDir = consumer("java-processor-kapt", plugins = "    kotlin(\"kapt\") version \"$kotlinVersion\"",
        dependencies = "    implementation(\"org.springframework.boot:spring-boot:$boot\")\n    kapt(\"org.springframework.boot:spring-boot-configuration-processor:$boot\")", source = propsSource)
    val apKapt = run(apKaptDir, "assemble")
    val ok4 = apKsp.exit != 0 && "e: [ksp] No providers found in processor classpath." in apKsp.output && apKapt.exit == 0 &&
        apKaptDir.resolve("build/tmp/kapt3/classes/main/META-INF/spring-configuration-metadata.json").exists()
    check(ok4, "The configuration processor should fail in ksp and work in kapt:\n${apKsp.tail()}\n${apKapt.tail()}")
    if (ok4) testedOn(upgradePitfalls, "| A Java annotation processor in `ksp(...)` |", "Kotlin $kotlinVersion")

    val moshiSource = "package com.acme.shop\nimport com.squareup.moshi.JsonClass\nimport com.squareup.moshi.Moshi\n@JsonClass(generateAdapter = true)\ndata class Order(val id: Long, val note: String?)\n" +
        "fun main() = println(Moshi.Builder().build().adapter(Order::class.java).toJson(Order(7, null)))\n"
    val moshiKsp = run(consumer("moshi-ksp", plugins = "    application", dependencies = "    implementation(\"com.squareup.moshi:moshi:$moshi\")\n    ksp(\"com.squareup.moshi:moshi-kotlin-codegen:$moshi\")",
        extra = "application { mainClass = \"com.acme.shop.ShopKt\" }", source = moshiSource), "run")
    val moshiKapt = run(consumer("moshi-kapt", plugins = "    kotlin(\"kapt\") version \"$kotlinVersion\"", dependencies = "    implementation(\"com.squareup.moshi:moshi:$moshi\")\n    kapt(\"com.squareup.moshi:moshi-kotlin-codegen:$moshi\")", source = moshiSource), "assemble")
    val daggerSource = "package com.acme.shop\nimport dagger.Component\nimport javax.inject.Inject\nclass Shop @Inject constructor()\n@Component interface ShopComponent { fun shop(): Shop }\n"
    fun daggerBuild(name: String, kotlin: String, kapt: Boolean, kspToo: Boolean) = consumer(name, kotlin = kotlin, plugins = if (kapt) "    kotlin(\"kapt\") version \"$kotlin\"" else "",
        dependencies = "    implementation(\"com.google.dagger:dagger:$dagger\")" + (if (kspToo) "\n    ksp(\"com.google.dagger:dagger-compiler:$dagger\")" else "") + (if (kapt) "\n    kapt(\"com.google.dagger:dagger-compiler:$dagger\")" else ""),
        source = daggerSource)
    val daggerKspDir = daggerBuild("dagger-ksp", kotlinVersion, kapt = false, kspToo = true)
    val daggerKsp = run(daggerKspDir, "assemble")
    val daggerKapt = run(daggerBuild("dagger-kapt", kotlinVersion, kapt = true, kspToo = false), "assemble")
    val daggerKapt24Dir = daggerBuild("dagger-kapt-2.4", kotlin24, kapt = true, kspToo = false)
    val daggerKapt24 = run(daggerKapt24Dir, "assemble")
    val ok5 = moshiKsp.exit == 0 && "{\"id\":7}" in moshiKsp.output && moshiKapt.exit != 0 && "IllegalStateException: Could not parse metadata!" in moshiKapt.output &&
        daggerKsp.exit == 0 && daggerKspDir.resolve("build/generated/ksp/main/java/com/acme/shop/DaggerShopComponent.java").exists() &&
        daggerKapt.exit != 0 && "IllegalArgumentException: Provided Metadata instance has version 2.5.0, while maximum supported version is 2.4.0." in daggerKapt.output &&
        daggerKapt24.exit == 0 && daggerKapt24Dir.resolve("build/generated/source/kapt/main/com/acme/shop/DaggerShopComponent.java").exists()
    check(ok5, "Moshi and Dagger should fail in kapt on Kotlin $kotlinVersion, work in ksp, and Dagger in kapt on $kotlin24:\n" +
        listOf(moshiKsp, moshiKapt, daggerKsp, daggerKapt, daggerKapt24).joinToString("\n---\n") { it.tail() })
    if (ok5) testedOn(upgradePitfalls, "| Moshi 1.15.2 or Dagger 2.61 in `kapt` on Kotlin 2.5 |", "Kotlin $kotlin24", "Kotlin $kotlinVersion")
    val both = run(daggerBuild("dagger-both", kotlin24, kapt = true, kspToo = true), "assemble")
    val ok6 = both.exit != 0 && "error: duplicate class: com.acme.shop.DaggerShopComponent" in both.output
    check(ok6, "Dagger in kapt and ksp should generate the component twice:\n${both.tail()}")
    if (ok6) testedOn(upgradePitfalls, "| One processor in `kapt` and in `ksp` |", "Kotlin $kotlin24")

    fun kmp(name: String, configuration: String): Pair<Result, Path> {
        val dir = project(name, mapOf(
            "settings.gradle.kts" to settings(name, extraRepository = "; maven { url = uri(\"${probeRepo.toUri()}\") }"),
            "gradle.properties" to gradleProperties,
            "build.gradle.kts" to """
plugins {
    kotlin("multiplatform") version "$kotlinVersion"
    id("com.google.devtools.ksp")
}
kotlin {
    jvmToolchain(25)
    jvm()
    sourceSets { jvmMain { dependencies { implementation("com.acme:probe-annotations:1.0") } } }
}
dependencies {
    add("$configuration", "com.acme:probe-processor:1.0")
}
ksp { arg("probe", "dto") }
""",
            "src/jvmMain/kotlin/com/acme/shop/Order.kt" to dtoUse,
        ))
        return exec(dir, gradle("assemble")) to dir
    }
    val (kmpKsp, _) = kmp("kmp-ksp", "ksp")
    val (kmpJvm, kmpJvmDir) = kmp("kmp-ksp-jvm", "kspJvm")
    val ok7 = kmpKsp.exit != 0 && "The 'ksp' configuration is deprecated in Kotlin Multiplatform projects. Please use target-specific configurations like 'kspJvm' instead." in kmpKsp.output &&
        kmpJvm.exit == 0 && kmpJvmDir.resolve("build/generated/ksp/jvm/jvmMain/kotlin/com/acme/shop/OrderDto.kt").exists()
    check(ok7, "ksp(...) should stop a Kotlin Multiplatform build, kspJvm(...) work:\n${kmpKsp.tail()}\n${kmpJvm.tail()}")
    if (ok7) testedOn(upgradePitfalls, "| `ksp(...)` in Kotlin Multiplatform |", "Kotlin $kotlinVersion")
}

// ---------------------------------------------------------------- JARs, POMs and versions

fun jar(group: String, artifact: String, version: String) = download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")

fun pom(group: String, artifact: String, version: String) = read(download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom"))

fun javap(jar: Path, type: String): String =
    exec(work, listOf(System.getProperty("java.home") + "/bin/javap", "-v", "-c", "-p", "-cp", jar.toString(), type)).output

fun has(jar: Path, entry: String): Boolean = ZipFile(jar.toFile()).use { it.getEntry(entry) != null }

fun artifacts() {
    // ApiFeatures and the deprecations of validate()
    val api = { v: String -> jar("com.google.devtools.ksp", "symbol-processing-api", v) }
    check(!has(api("2.3.13"), "com/google/devtools/ksp/ApiFeatures.class") && has(api("2.3.14"), "com/google/devtools/ksp/ApiFeatures.class"),
        "ApiFeatures should come with KSP 2.3.14")
    val utils = listOf("2.3.11", "2.3.12", "2.3.14").associateWith { javap(api(it), "com.google.devtools.ksp.UtilsKt") }
    val ok1 = "deprecated in favor" !in utils.getValue("2.3.11") &&
        "KSNode.validate is deprecated in favor of KSNode.validate(predicate, enableNewFeatures)." in utils.getValue("2.3.12") &&
        "KSNode.validate(predicate) is deprecated in favor of KSNode.validate(predicate, apiFeatures)." in utils.getValue("2.3.14")
    check(ok1, "validate() should be deprecated from KSP 2.3.12, for apiFeatures from 2.3.14")
    if (ok1) testedOn(processorPitfalls, "| `validate()` without arguments |", "KSP 2.3.11", "KSP 2.3.12", "KSP 2.3.14")

    // The command line calls exitProcess
    val main = javap(jar("com.google.devtools.ksp", "symbol-processing-aa-embeddable", ksp), "com.google.devtools.ksp.cmdline.KSPCommonMainKt")
    check("java/lang/System.exit" in main || "kotlin/system/ProcessKt" in main, "KSP2's command line should call exitProcess, as ksp-processor says")

    // kctfork brings its own KSP and Kotlin
    val kctPom = pom("dev.zacsweers.kctfork", "ksp", kctfork)
    val corePom = pom("dev.zacsweers.kctfork", "core", kctfork)
    val ok2 = Regex("<artifactId>symbol-processing-aa-embeddable</artifactId>\\s*<version>$kctforkKsp</version>").containsMatchIn(kctPom) &&
        Regex("<artifactId>kotlin-compiler-embeddable</artifactId>\\s*<version>$kotlinVersion</version>").containsMatchIn(corePom)
    check(ok2, "kctfork $kctfork should bring KSP $kctforkKsp and Kotlin $kotlinVersion")
    if (ok2) testedOn(testPitfalls, "| kctfork 0.16.0 alone |", "kctfork")
    val tschuchort = read(download("com/github/tschuchortdev/kotlin-compile-testing-ksp/maven-metadata.xml"))
    val lastUpdated = Regex("<lastUpdated>(\\d{4})").find(tschuchort)?.groupValues?.get(1)
    val tPom = pom("com.github.tschuchortdev", "kotlin-compile-testing-ksp", Regex("<latest>([^<]+)</latest>").find(tschuchort)!!.groupValues[1])
    check(lastUpdated == "2024" && Regex("<artifactId>symbol-processing</artifactId>\\s*<version>1\\.9\\.24-1\\.0\\.20</version>").containsMatchIn(tPom),
        "kotlin-compile-testing should have had no release since 2024 and run KSP1 ($lastUpdated)")

    // The old Maven plugin
    val dyPom = pom("com.dyescape", "kotlin-maven-symbol-processing", "1.6")
    check(Regex("<artifactId>symbol-processing-cmdline</artifactId>\\s*<version>1\\.9\\.0-1\\.0\\.11</version>").containsMatchIn(dyPom) &&
        Regex("<latest>1\\.6</latest>").containsMatchIn(read(download("com/dyescape/kotlin-maven-symbol-processing/maven-metadata.xml"))),
        "The dyescape plugin 1.6 should be the last one and run KSP 1.9.0-1.0.11")

    // Newer versions
    for ((path, used) in listOf("com/google/devtools/ksp/symbol-processing-api" to ksp, "dev/zacsweers/kctfork/ksp" to kctfork, "com/squareup/kotlinpoet-ksp" to kotlinpoet,
        "org/jetbrains/kotlin/kotlin-stdlib" to kotlinVersion)) {
        val newest = newest(versionsOf(path))
        if (compare(newest, used) > 0) notes += "$path $newest is out; the skills use $used"
    }
    val gradleCurrent = Regex("\"version\" : \"([^\"]+)\"").find(send("https://services.gradle.org/versions/current").body())?.groupValues?.get(1)
    if (gradleCurrent != null && compare(gradleCurrent, gradleVersion) > 0) notes += "Gradle $gradleCurrent is out; the check uses $gradleVersion"

    // The versions in the skills
    val text = flat(listOf(processorSkill.resolve("SKILL.md"), processorPatterns, testSkill.resolve("SKILL.md"), testPatterns, upgradeSkill.resolve("SKILL.md")).joinToString(" ") { read(it) })
    for (v in listOf("ksp\") version \"$ksp\"", "symbol-processing-api:$ksp", "kotlinpoet-ksp:$kotlinpoet", "kctfork:ksp:$kctfork", "aa-embeddable:$ksp", "<version>$ksp</version>")) {
        check(v in text, "The skills should name $v")
    }
}

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(plugin).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

val processorPitfalls: Path = processorSkill.resolve("references/pitfalls.md")
val testPitfalls: Path = testSkill.resolve("references/pitfalls.md")
val upgradePitfalls: Path = upgradeSkill.resolve("references/pitfalls.md")
val tested = mutableMapOf<Path, MutableMap<String, MutableSet<String>>>()

fun testedOn(file: Path, text: String, vararg where: String) {
    tested.getOrPut(file) { mutableMapOf() }.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of each pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    if (oldSymbolsIn.isNotEmpty()) testedOn(processorPitfalls, "| A `KSClassDeclaration` of an earlier round, used in `finish()` |", *oldSymbolsIn.toTypedArray())
    if (librariesIn.isNotEmpty()) testedOn(testPitfalls, "| No `libraries` in KSP2's configuration |", *librariesIn.toTypedArray())
    for (file in listOf(processorPitfalls, testPitfalls, upgradePitfalls)) {
        val rows = read(file).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
        val probed = tested[file].orEmpty()
        for (row in rows) {
            val keys = probed.keys.filter { row.startsWith(it) }
            check(keys.size == 1, "$file: no probe, or more than one, for the pitfall: ${row.take(80)}")
            if (keys.size != 1) continue
            val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
            check(last.split(Regex(",\\s*")).toSet() == probed.getValue(keys[0]), "$file, ${keys[0]}: the last cell should be ${probed.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
        }
        for (key in probed.keys) check(rows.any { it.startsWith(key) }, "$file: a probe for a row that it does not have: $key")
    }
}

/**
 * The lines that Gradle printed for one task, with their headers. Tasks of different modules run at the same time, even
 * without --parallel, and the plain console prints a task's output in parts, each under its own "> Task" header, when
 * another task prints in between. On the slower CI runners a part can end after the first class that KSP reports.
 */
fun taskOutput(output: String, task: String): String {
    var inTask = false
    return output.lines().filter { line ->
        if (line.startsWith("> Task ")) inTask = line == "> Task $task" || line.startsWith("> Task $task ")
        inTask
    }.joinToString("\n")
}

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

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = output.lines().filter { it.isNotBlank() && !it.startsWith("WARNING: ") }.takeLast(30).joinToString("\n").take(4000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", mavenHome().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun gradle(vararg arguments: String): List<String> =
    listOf("sh", gradleDistribution().resolve("bin/gradle").toString(), "--no-daemon", "--console=plain") + arguments

fun exec(dir: Path, command: List<String>): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment()["GRADLE_USER_HOME"] = gradleHome.toString()
    // A script run by kotlin exports KOTLIN_RUNNER, which changes the Kotlin tools of the children
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS", "KOTLIN_RUNNER")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(20, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 20 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String = block(md, "$marker\n", language).removePrefix("$marker\n")

/** The first block in [language] that starts with [start]. */
fun block(markdown: String, start: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(start) }
        ?: throw IllegalStateException("No $language block that starts with $start")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

fun newest(versions: List<String>): String = versions.maxWithOrNull { a, b -> compare(a, b) }!!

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
fun mavenHome(): Path {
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
        val part = Files.createTempFile(cache, "gradle", ".part")
        val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
        Files.move(part, file, StandardCopyOption.ATOMIC_MOVE)
    }
    val expected = send("$url.sha256").body().trim()
    if (!sha("SHA-256", file).equals(expected, ignoreCase = true)) {
        Files.delete(file)
        throw IOException("Wrong SHA-256 for $file")
    }
    return unzip(file, cache, "gradle-$gradleVersion")
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val metadata = name == "maven-metadata.xml"
    val target = cache.resolve(if (metadata) path.replace('/', '_') else name)
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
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
Files.createDirectories(gradleHome)
work = Files.createTempDirectory("verify-ksp")
shop()
mutants()
maven()
probes()
incremental()
versions()
artifacts()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
