# Patterns for KSP processors

Each block was built and run with KSP 2.3.16, Kotlin 2.5.0, KotlinPoet 2.5.0, Gradle 9.9.4 and Maven 3.9.16 on Java 25.
The Kotlin blocks leave out the `package` line. The tests of these processors are in `references/patterns.md` of
ksp-test.

## Modules

| Module | Holds | Depends on |
|---|---|---|
| `annotations` | The annotations, `@Retention(SOURCE)` when only the processor reads them | Nothing |
| `processor` | Processors, providers and `META-INF/services` | `annotations`, `symbol-processing-api`, `kotlinpoet-ksp` |
| `app` | The code that uses them | `implementation` of `annotations`, `ksp` of `processor` |

The annotations stay out of the processor, so that the application does not get KSP and KotlinPoet on its class path.

```kotlin
// ksp: annotations
/** Generates a builder named after the class, with the suffix Builder. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Builder

/** Lists the class in the generated `registered` property. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Registered
```

## The processor's build

```kotlin
// ksp: processor build
plugins { kotlin("jvm") }

kotlin { jvmToolchain(25) }

dependencies {
    implementation(project(":annotations"))
    implementation("com.google.devtools.ksp:symbol-processing-api:2.3.16")
    implementation("com.squareup:kotlinpoet-ksp:2.5.0")
}
```

## A builder: one isolating output per class

It defers what it cannot resolve yet, reports what it cannot handle at the class, and writes the types with
`toTypeName()`.

```kotlin
// ksp: builder processor
import com.acme.ksp.Builder
import com.google.devtools.ksp.buildApiFeatures
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.validate
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.addOriginatingKSFile
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import com.squareup.kotlinpoet.ksp.writeTo

class BuilderProcessor(private val codeGenerator: CodeGenerator, private val logger: KSPLogger) : SymbolProcessor {

    // KSP 2.3.14 and later; the features stay off until the processor handles them
    override val apiFeatures = buildApiFeatures { }

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val symbols = resolver.getSymbolsWithAnnotation(Builder::class.qualifiedName!!).toList()
        // A type that another processor generates in this round is not resolvable yet: try again in the next round
        val (valid, deferred) = symbols.partition { it.validate(apiFeatures = apiFeatures) }
        for (symbol in valid) {
            val type = symbol as? KSClassDeclaration
            val constructor = type?.primaryConstructor
            if (type == null || type.classKind != ClassKind.CLASS || constructor == null) {
                logger.error("@Builder needs a class with a primary constructor", symbol)
                continue
            }
            val withDefault = constructor.parameters.filter { it.hasDefault }
            if (withDefault.isNotEmpty()) {
                logger.error("@Builder does not support default values: ${withDefault.joinToString { it.name!!.asString() }}", type)
                continue
            }
            write(type)
        }
        return deferred
    }

    private fun write(type: KSClassDeclaration) {
        val target = type.toClassName()
        val builder = ClassName(target.packageName, "${target.simpleName}Builder")
        val spec = TypeSpec.classBuilder(builder)
            // The source the builder comes from: KSP regenerates the builder when that file changes
            .addOriginatingKSFile(type.containingFile!!)
        val arguments = mutableListOf<CodeBlock>()
        for (parameter in type.primaryConstructor!!.parameters) {
            val name = parameter.name!!.asString()
            // toTypeName keeps type arguments, nullability and type aliases
            val typeName = parameter.type.toTypeName()
            spec.addProperty(PropertySpec.builder(name, typeName.copy(nullable = true)).mutable().addModifiers(KModifier.PRIVATE).initializer("null").build())
            spec.addFunction(FunSpec.builder(name).addParameter(name, typeName).returns(builder).addStatement("this.%N = %N", name, name).addStatement("return this").build())
            arguments += if (typeName.isNullable) CodeBlock.of("%N = %N", name, name) else CodeBlock.of("%N = checkNotNull(%N) { %S }", name, name, "$name is not set")
        }
        spec.addFunction(FunSpec.builder("build").returns(target).addStatement("return %T(%L)", target, arguments.joinToCode()).build())
        // Isolating: the builder depends only on its own class
        FileSpec.builder(builder).addType(spec.build()).build().writeTo(codeGenerator, aggregating = false)
    }
}

class BuilderProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment) = BuilderProcessor(environment.codeGenerator, environment.logger)
}
```

## A registry: one aggregating output for all classes

It collects names and files over all rounds and writes once in `finish()`: a file written in every round fails with
`FileAlreadyExistsException`, and a `KSClassDeclaration` of an earlier round is invalid in `finish()` after a round that
generated files. The output is aggregating, so that KSP processes all files again when one is added, changed or deleted.

```kotlin
// ksp: registry processor
import com.acme.ksp.Registered
import com.google.devtools.ksp.buildApiFeatures
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.LIST
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.STRING
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.ksp.addOriginatingKSFile
import com.squareup.kotlinpoet.ksp.writeTo

class RegistryProcessor(private val codeGenerator: CodeGenerator, private val packageName: String) : SymbolProcessor {

    override val apiFeatures = buildApiFeatures { }

    // Collected over all rounds and written once. Only names and files: the symbols of a round are invalid in the next one
    private val names = sortedSetOf<String>()
    private val files = mutableSetOf<KSFile>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (type in resolver.getSymbolsWithAnnotation(Registered::class.qualifiedName!!).filterIsInstance<KSClassDeclaration>()) {
            names += type.qualifiedName!!.asString()
            files += type.containingFile!!
        }
        return emptyList()
    }

    override fun finish() {
        val property = PropertySpec.builder("registered", LIST.parameterizedBy(STRING))
            .initializer("listOf(%L)", names.map { CodeBlock.of("%S", it) }.joinToCode())
        files.forEach { property.addOriginatingKSFile(it) }
        // Aggregating: a new, changed or deleted file anywhere can change the list
        FileSpec.builder(packageName, "Registry").addProperty(property.build()).build().writeTo(codeGenerator, aggregating = true)
    }
}

class RegistryProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment) =
        RegistryProcessor(environment.codeGenerator, environment.options["registry.package"] ?: "registry")
}
```

## Registration

`processor/src/main/resources/META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider`, one
provider per line; `#` starts a comment:

```text
# ksp: services
com.acme.ksp.processor.BuilderProcessorProvider
com.acme.ksp.processor.RegistryProcessorProvider
```

A missing or wrong file fails the build with `No providers found in processor classpath.` when it is the only
processor; next to another processor it is skipped without a message.

## The application's build

```kotlin
// ksp: app build
plugins {
    kotlin("jvm")
    id("com.google.devtools.ksp")
    application
}

kotlin { jvmToolchain(25) }

dependencies {
    implementation(project(":annotations"))
    ksp(project(":processor"))
}

ksp {
    arg("registry.package", "com.acme.shop")
}

application { mainClass = "com.acme.shop.ShopKt" }
```

```kotlin
// ksp: app
import com.acme.ksp.Builder
import com.acme.ksp.Registered
import java.math.BigDecimal

typealias Money = BigDecimal

@Builder
@Registered
data class Order(val id: Long, val lines: List<String?>, val total: Money, val note: String?)

@Registered
class Invoice

fun main() {
    println(OrderBuilder().id(7).lines(listOf("book", null)).total(Money("9.50")).build())
    println(registered)
}
```

It prints `Order(id=7, lines=[book, null], total=9.50, note=null)` and `[com.acme.shop.Invoice, com.acme.shop.Order]`.

## Maven

The plugins of a Maven module that runs the processor, published as `com.acme:processor:1.0`. The executions of one
phase run in the order of the POM: clean, class path, KSP, source folder.

```xml
<!-- ksp: maven -->
<plugin>
  <artifactId>maven-clean-plugin</artifactId>
  <executions>
    <execution>
      <id>ksp-clean</id>
      <phase>generate-sources</phase>
      <goals><goal>clean</goal></goals>
      <configuration>
        <excludeDefaultDirectories>true</excludeDefaultDirectories>
        <filesets>
          <fileset><directory>${project.build.directory}/generated-sources/ksp</directory></fileset>
          <fileset><directory>${project.build.directory}/generated-resources/ksp</directory></fileset>
        </filesets>
      </configuration>
    </execution>
  </executions>
</plugin>
<plugin>
  <artifactId>maven-dependency-plugin</artifactId>
  <version>3.11.0</version>
  <executions>
    <execution>
      <id>ksp-libraries</id>
      <phase>generate-sources</phase>
      <goals><goal>build-classpath</goal></goals>
      <configuration>
        <includeScope>compile</includeScope>
        <outputProperty>ksp.libraries</outputProperty>
      </configuration>
    </execution>
  </executions>
</plugin>
<plugin>
  <groupId>org.codehaus.mojo</groupId>
  <artifactId>exec-maven-plugin</artifactId>
  <version>3.8.0</version>
  <executions>
    <execution>
      <id>ksp</id>
      <phase>generate-sources</phase>
      <goals><goal>exec</goal></goals>
      <configuration>
        <executable>${java.home}/bin/java</executable>
        <!-- The class path: the dependencies of the module and of this plugin -->
        <includePluginDependencies>true</includePluginDependencies>
        <arguments>
          <argument>-classpath</argument>
          <classpath/>
          <argument>com.google.devtools.ksp.cmdline.KSPJvmMain</argument>
          <argument>-module-name=${project.artifactId}</argument>
          <argument>-jvm-target=25</argument>
          <argument>-language-version=2.5</argument>
          <argument>-api-version=2.5</argument>
          <argument>-jdk-home=${java.home}</argument>
          <argument>-source-roots=${project.basedir}/src/main/kotlin</argument>
          <argument>-libraries=${ksp.libraries}</argument>
          <argument>-project-base-dir=${project.basedir}</argument>
          <argument>-output-base-dir=${project.build.directory}/ksp</argument>
          <argument>-caches-dir=${project.build.directory}/ksp/caches</argument>
          <argument>-class-output-dir=${project.build.directory}/ksp/classes</argument>
          <argument>-kotlin-output-dir=${project.build.directory}/generated-sources/ksp</argument>
          <argument>-java-output-dir=${project.build.directory}/generated-sources/ksp</argument>
          <argument>-resource-output-dir=${project.build.directory}/generated-resources/ksp</argument>
          <argument>-processor-options=registry.package=com.acme.shop</argument>
          <!-- The processor, last: the plugin dependency below puts it into the local repository -->
          <argument>${settings.localRepository}/com/acme/processor/1.0/processor-1.0.jar</argument>
        </arguments>
      </configuration>
    </execution>
  </executions>
  <dependencies>
    <dependency>
      <groupId>com.google.devtools.ksp</groupId>
      <artifactId>symbol-processing-aa-embeddable</artifactId>
      <version>2.3.16</version>
    </dependency>
    <dependency>
      <groupId>com.acme</groupId>
      <artifactId>processor</artifactId>
      <version>1.0</version>
    </dependency>
  </dependencies>
</plugin>
<plugin>
  <groupId>org.codehaus.mojo</groupId>
  <artifactId>build-helper-maven-plugin</artifactId>
  <version>3.9.0</version>
  <executions>
    <execution>
      <id>ksp-sources</id>
      <phase>generate-sources</phase>
      <goals><goal>add-source</goal></goals>
      <configuration>
        <sources><source>${project.build.directory}/generated-sources/ksp</source></sources>
      </configuration>
    </execution>
  </executions>
</plugin>
```

`-processor-options` takes `key=value` pairs separated by `:` (`;` on Windows), like the paths of `-libraries`. Set
`-jvm-target`, `-language-version` and `-api-version` to the values of `kotlin-maven-plugin`. A module with Java sources
also needs `-java-source-roots`.
