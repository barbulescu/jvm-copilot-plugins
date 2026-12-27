# Patterns for KSP processor tests

Each block was run with KSP 2.3.16, kctfork 0.16.0, Kotlin 2.5.0, JUnit 6 and Gradle 9.9.4 on Java 25, against the
builder and the registry of `references/patterns.md` of ksp-processor. The blocks leave out the `package` line.

## The test dependencies

Next to the processor's build of ksp-processor:

```kotlin
// ksp: test build
dependencies {
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:ksp:0.16.0")
    // The KSP of the builds that use the processor: kctfork 0.16.0 brings 2.3.14
    testImplementation("com.google.devtools.ksp:symbol-processing-aa-embeddable:2.3.16")
    // KSPJvmConfig, for tests that call KSP2 without kctfork
    testImplementation("com.google.devtools.ksp:symbol-processing-common-deps:2.3.16")
    testImplementation(gradleTestKit())
}

tasks.test {
    useJUnitPlatform()
    // For the Gradle TestKit test: the processor and what it needs, as a build that uses it gets them
    dependsOn(tasks.jar)
    systemProperty("processor.classpath", (tasks.jar.get().outputs.files + configurations.runtimeClasspath.get()).asPath)
}
```

## Compile tests with kctfork

Each test compiles a source with the processor, then calls the generated code. The second provider in
`waits for a type that another processor generates` writes `Money` in the first round: without `validate` and the
deferral, the builder fails with `Error type '<ERROR TYPE: Money>' is not resolvable in the current round of
processing.`

```kotlin
// ksp: builder test
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.KotlinCompilation.ExitCode
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.sourcesGeneratedBySymbolProcessor
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi

@OptIn(ExperimentalCompilerApi::class)
class BuilderProcessorTest {

    private fun compile(source: String, vararg others: SymbolProcessorProvider): JvmCompilationResult = KotlinCompilation().apply {
        sources = listOf(SourceFile.kotlin("Order.kt", source))
        // The annotations and the standard library of the test class path
        inheritClassPath = true
        configureKsp { symbolProcessorProviders += listOf(BuilderProcessorProvider(), *others) }
    }.compile()

    /** Generates the class Money in the first round, as another processor of the build would. */
    private class MoneyProvider : SymbolProcessorProvider {
        override fun create(environment: SymbolProcessorEnvironment) = object : SymbolProcessor {
            private var written = false

            override fun process(resolver: Resolver): List<KSAnnotated> {
                if (!written) {
                    written = true
                    environment.codeGenerator.createNewFile(Dependencies.ALL_FILES, "com.acme.shop", "Money").use {
                        it.write("package com.acme.shop\n\nclass Money(val cents: Long)\n".toByteArray())
                    }
                }
                return emptyList()
            }
        }
    }

    /** Calls a top-level function of the compiled sources. */
    private fun JvmCompilationResult.call(function: String): Any? =
        classLoader.loadClass("com.acme.shop.OrderKt").getMethod(function).invoke(null)

    @Test
    fun `builds the class with the values that were set`() {
        val result = compile(
            """
            package com.acme.shop
            import com.acme.ksp.Builder
            typealias Money = java.math.BigDecimal
            @Builder data class Order(val id: Long, val lines: List<String?>, val total: Money, val note: String?)
            fun order() = OrderBuilder().id(7).lines(listOf("book", null)).total(Money("9.50")).build()
            """,
        )
        assertEquals(ExitCode.OK, result.exitCode, result.messages)
        assertEquals(listOf("OrderBuilder.kt"), result.sourcesGeneratedBySymbolProcessor.map { it.name }.toList())
        assertEquals("Order(id=7, lines=[book, null], total=9.50, note=null)", result.call("order").toString())
    }

    @Test
    fun `waits for a type that another processor generates`() {
        val result = compile(
            """
            package com.acme.shop
            import com.acme.ksp.Builder
            @Builder class Order(val total: Money)
            fun order() = OrderBuilder().total(Money(950)).build().total.cents
            """,
            MoneyProvider(),
        )
        assertEquals(ExitCode.OK, result.exitCode, result.messages)
        assertEquals(950L, result.call("order"))
    }

    @Test
    fun `fails when a required value is missing`() {
        val result = compile(
            """
            package com.acme.shop
            import com.acme.ksp.Builder
            @Builder class Order(val id: Long)
            fun order() = OrderBuilder().build()
            """,
        )
        assertEquals(ExitCode.OK, result.exitCode, result.messages)
        val failure = assertFailsWith<InvocationTargetException> { result.call("order") }
        assertEquals("id is not set", failure.cause?.message)
    }

    @Test
    fun `reports a default value at the class`() {
        val result = compile(
            """
            package com.acme.shop
            import com.acme.ksp.Builder
            @Builder class Order(val id: Long, val note: String = "")
            """,
        )
        assertEquals(ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "Order.kt:3: @Builder does not support default values: note")
    }
}
```

```kotlin
// ksp: registry test
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.KotlinCompilation.ExitCode
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspProcessorOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi

@OptIn(ExperimentalCompilerApi::class)
class RegistryProcessorTest {

    @Test
    fun `lists the registered classes of all files`() {
        val result = KotlinCompilation().apply {
            sources = listOf(
                SourceFile.kotlin("Order.kt", "package com.acme.shop\n@com.acme.ksp.Registered class Order"),
                SourceFile.kotlin("Invoice.kt", "package com.acme.shop\n@com.acme.ksp.Registered class Invoice"),
            )
            inheritClassPath = true
            configureKsp { symbolProcessorProviders += RegistryProcessorProvider() }
            kspProcessorOptions = mutableMapOf("registry.package" to "com.acme.shop")
        }.compile()

        assertEquals(ExitCode.OK, result.exitCode, result.messages)
        val registered = result.classLoader.loadClass("com.acme.shop.RegistryKt").getMethod("getRegistered").invoke(null)
        assertEquals(listOf("com.acme.shop.Invoice", "com.acme.shop.Order"), registered)
    }
}
```

This test passes with `aggregating = false` too: kctfork runs KSP from scratch. The Gradle TestKit test below fails
then.

## The services file

```kotlin
// ksp: registration test
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals

/** KSP finds the providers as this test does; the compile tests create them directly and do not see a broken file. */
class RegistrationTest {

    @Test
    fun `KSP finds both providers`() {
        val providers = ServiceLoader.load(SymbolProcessorProvider::class.java).map { it::class.simpleName }.toSet()
        assertEquals(setOf("BuilderProcessorProvider", "RegistryProcessorProvider"), providers)
    }
}
```

## KSP2 without kctfork

The generated source as text, without compiling it.

```kotlin
// ksp: entry point test
import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.KSNode
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir

/** Runs KSP2 itself, without compiling: the generated source as text. */
class EntryPointTest {

    @TempDir
    lateinit var dir: Path

    private class Messages : KSPLogger {
        val errors = mutableListOf<String>()
        override fun logging(message: String, symbol: KSNode?) {}
        override fun info(message: String, symbol: KSNode?) {}
        override fun warn(message: String, symbol: KSNode?) {}
        override fun error(message: String, symbol: KSNode?) { errors += message }
        override fun exception(e: Throwable) { errors += e.toString() }
    }

    @Test
    fun `writes the builder`() {
        val sources = dir.resolve("src").createDirectories()
        sources.resolve("Order.kt").writeText("package com.acme.shop\n\n@com.acme.ksp.Builder\nclass Order(val id: Long, val note: String?)\n")
        val out = dir.resolve("out")
        val config = KSPJvmConfig.Builder().apply {
            moduleName = "main"
            sourceRoots = listOf(sources.toFile())
            // The class path of the sources: without it, KSP finds no @Builder and generates nothing
            libraries = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
            jdkHome = File(System.getProperty("java.home"))
            jvmTarget = "25"
            languageVersion = "2.5"
            apiVersion = "2.5"
            projectBaseDir = dir.toFile()
            outputBaseDir = out.toFile()
            cachesDir = out.resolve("caches").toFile()
            classOutputDir = out.resolve("classes").toFile()
            kotlinOutputDir = out.resolve("kotlin").toFile()
            javaOutputDir = out.resolve("java").toFile()
            resourceOutputDir = out.resolve("resources").toFile()
        }.build()
        val messages = Messages()

        val exitCode = KotlinSymbolProcessing(config, listOf(BuilderProcessorProvider()), messages).execute()

        assertEquals(KotlinSymbolProcessing.ExitCode.OK, exitCode, messages.errors.joinToString())
        assertEquals(
            """
            package com.acme.shop

            import kotlin.Long
            import kotlin.String

            public class OrderBuilder {
              private var id: Long? = null

              private var note: String? = null

              public fun id(id: Long): OrderBuilder {
                this.id = id
                return this
              }

              public fun note(note: String?): OrderBuilder {
                this.note = note
                return this
              }

              public fun build(): Order = Order(id = checkNotNull(id) { "id is not set" }, note = note)
            }

            """.trimIndent(),
            out.resolve("kotlin/com/acme/shop/OrderBuilder.kt").readText(),
        )
    }
}
```

## Two Gradle builds with TestKit

```kotlin
// ksp: incremental test
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir

/** Builds a project with Gradle twice: only Gradle runs KSP incrementally, the compile tests always start from scratch. */
class IncrementalTest {

    @TempDir
    lateinit var dir: File

    private fun source(name: String) =
        dir.resolve("src/main/kotlin/$name.kt").apply { parentFile.mkdirs() }.writeText("package com.acme.shop\n\n@com.acme.ksp.Registered\nclass $name\n")

    private fun build() = GradleRunner.create().withProjectDir(dir).withArguments("kspKotlin").build()

    private fun registry() = dir.resolve("build/generated/ksp/main/kotlin/com/acme/shop/Registry.kt").readText()

    @Test
    fun `keeps the classes of the files that did not change`() {
        val processor = System.getProperty("processor.classpath").split(File.pathSeparator).joinToString { "\"${it.replace('\\', '/')}\"" }
        dir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
            dependencyResolutionManagement { repositories { mavenCentral() } }
            rootProject.name = "shop"
            """.trimIndent(),
        )
        dir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.5.0"
                id("com.google.devtools.ksp") version "2.3.16"
            }
            kotlin { jvmToolchain(25) }
            dependencies {
                compileOnly(files($processor))
                ksp(files($processor))
            }
            ksp { arg("registry.package", "com.acme.shop") }
            """.trimIndent(),
        )
        source("Order")
        source("Invoice")
        build()

        source("Refund")
        val second = build()

        assertEquals(TaskOutcome.SUCCESS, second.task(":kspKotlin")?.outcome)
        assertContains(registry(), """listOf("com.acme.shop.Invoice", "com.acme.shop.Order", "com.acme.shop.Refund")""")
    }
}
```

With `aggregating = false` in the registry, the second build writes only `listOf("com.acme.shop.Refund")` and the test
fails.
