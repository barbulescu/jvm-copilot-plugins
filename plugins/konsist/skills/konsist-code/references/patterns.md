# Patterns

The examples check `com.acme.shop` with the packages `web`, `application`, `domain` and `infrastructure`. The verifier of this
plugin runs each one twice: it must pass on clean code, and **each test must fail on broken code**.

## Contents

- [Layers](#layers)
- [What the domain may import](#what-the-domain-may-import)
- [Rules about Kotlin source](#rules-about-kotlin-source)
- [Failure messages](#failure-messages)
- [Exceptions and old violations](#exceptions-and-old-violations)
- [The build](#the-build)
- [Which rules are worth it](#which-rules-are-worth-it)

## Layers

For 0.17 and 0.18. It also works with 1.0.

```kotlin
// konsist: 0.17
import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.architecture.KoArchitectureCreator.assertArchitecture
import com.lemonappdev.konsist.api.architecture.Layer
import com.lemonappdev.konsist.api.ext.list.withoutPackage
import org.junit.jupiter.api.Test

class LayersTest {

    @Test
    fun `layers depend on each other in one direction`() {
        val web = Layer("Web", "com.acme.shop.web..")
        val application = Layer("Application", "com.acme.shop.application..")
        val domain = Layer("Domain", "com.acme.shop.domain..")
        val infrastructure = Layer("Infrastructure", "com.acme.shop.infrastructure..")

        Konsist.scopeFromProduction().files
            .withoutPackage("com.acme.shop") // the main function connects everything
            .assertArchitecture {
                web.dependsOn(application, domain)
                web.doesNotDependOn(infrastructure) // dependsOn alone does not forbid it before 1.0
                application.dependsOn(domain)
                application.doesNotDependOn(web, infrastructure)
                domain.dependsOnNothing()
                infrastructure.dependsOn(domain)
                infrastructure.doesNotDependOn(web, application)
            }
    }
}
```

From 1.0, the list in `dependsOn` is complete, and each file must be in a layer. A package without dots at the end is one package:

```kotlin
// konsist: 1.0
import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.architecture.KoArchitectureCreator.assertArchitecture
import com.lemonappdev.konsist.api.architecture.Layer
import org.junit.jupiter.api.Test

class StrictLayersTest {

    @Test
    fun `layers depend on each other in one direction`() {
        val app = Layer("App", "com.acme.shop")
        val web = Layer("Web", "com.acme.shop.web..")
        val application = Layer("Application", "com.acme.shop.application..")
        val domain = Layer("Domain", "com.acme.shop.domain..")
        val infrastructure = Layer("Infrastructure", "com.acme.shop.infrastructure..")

        Konsist.scopeFromProduction().assertArchitecture {
            app.dependsOn(web, application, domain, infrastructure)
            web.dependsOn(application, domain)
            application.dependsOn(domain)
            domain.dependsOnNothing()
            infrastructure.dependsOn(domain)
        }
    }
}
```

`dependsOnNothing()` means: on no other **layer**. It does not stop the domain from using Spring. For that, see the next section.

## What the domain may import

**Prefer a list of what is allowed.** It also finds the library that is added next year. Check the files, not the imports: the list
of files is empty only if the package is wrong, so `strict = true` works.

```kotlin
// konsist: 0.17
import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.assertTrue
import org.junit.jupiter.api.Test

class DomainTest {

    private val allowed = listOf("com.acme.shop.domain.", "java.", "kotlin.", "kotlinx.coroutines.")

    @Test
    fun `domain imports only itself and the standard libraries`() {
        Konsist.scopeFromProduction().files
            .withPackage("com.acme.shop.domain..")
            .assertTrue(
                strict = true,
                additionalMessage = "Define an interface in the domain, and implement it in the infrastructure.",
            ) { file -> file.imports.all { import -> allowed.any { import.name.startsWith(it) } } }
    }
}
```

## Rules about Kotlin source

These are the strength of Konsist: the bytecode does not show them, or not clearly.

```kotlin
// konsist: 0.17
import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.ext.list.properties
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.assertFalse
import com.lemonappdev.konsist.api.verify.assertTrue
import org.junit.jupiter.api.Test

class KotlinRulesTest {

    private val production = Konsist.scopeFromProduction()

    @Test
    fun `domain objects do not change`() {
        production.classes()
            .withPackage("com.acme.shop.domain..")
            .properties()
            .assertFalse(strict = true) { it.isVar }
    }

    @Test
    fun `a use case has one public function`() {
        production.classes(includeNested = false, includeLocal = false)
            .withPackage("com.acme.shop.application..")
            .assertTrue(strict = true) { useCase ->
                useCase.countFunctions(includeNested = false, includeLocal = false) { it.hasPublicOrDefaultModifier } == 1
            }
    }

    @Test
    fun `adapters are internal`() {
        production.classes(includeNested = false, includeLocal = false)
            .withPackage("com.acme.shop.infrastructure..")
            .assertTrue(strict = true) { it.hasInternalModifier || it.hasPrivateModifier }
    }
}
```

Keep the scope in a property if several tests use it. Konsist keeps parsed files, but the filters run again for each scope.

## Failure messages

Before 1.0, the name of the test is the message, so write it as a full sentence, and use `additionalMessage` for the fix. From 1.0:

```kotlin
// konsist: 1.0
import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.KoRule
import com.lemonappdev.konsist.api.verify.assertTrue
import org.junit.jupiter.api.Test

class UseCaseTest {

    private val onePublicFunction = KoRule(
        id = "one-public-function",
        title = "A use case has one public function.",
        reason = "A class with two use cases has two reasons to change.",
        howToFix = "Move the other function to a class of its own.",
    )

    @Test
    fun `a use case has one public function`() {
        Konsist.scopeFromProduction().classes(includeNested = false, includeLocal = false)
            .withPackage("com.acme.shop.application..")
            .assertTrue(strict = true, rule = onePublicFunction) { useCase ->
                val functions = useCase.functions(includeNested = false, includeLocal = false).filter { it.hasPublicOrDefaultModifier }
                addFailureReason("Public functions: ${functions.joinToString { it.name }}")
                functions.size == 1
            }
    }
}
```

In dynamic tests and in Kotest, Konsist does not know the name of the test. Set `testName`, or from 1.0 register
`KoJUnitExtension` or `KoKotestExtension`. Without it, the message and the suppression have the wrong name.

## Exceptions and old violations

Konsist has no baseline. In this order:

1. Change the code.
2. Change the rule, if it does not describe what the team really wants.
3. `@Suppress("konsist.a use case has one public function")` on the declaration, with a comment that says why. The text is the name
   of the test. **If you rename the test, the suppression stops working.** It has no effect on `assertArchitecture`.
4. Many old violations: a list of names in the test, which may only get shorter. A name that is not needed any more must fail too.

   ```kotlin
   val known = setOf("com.acme.shop.application.LegacyExport")
   val violations = useCases.filterNot { it.hasOnePublicFunction() }.mapNotNull { it.fullyQualifiedName }.toSet()
   assertEquals(known, violations)
   ```

## The build

Konsist reads files that Gradle does not know about. **If the test is in a module of its own, or checks other modules, Gradle says
`UP-TO-DATE` or takes the result from the build cache, and new violations stay green.** Tell Gradle which files the test reads:

```kotlin
tasks.test {
    inputs.files(rootProject.fileTree(rootDir) { include("*/src/**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("kotlinSources")
}
```

Adapt the pattern for nested modules and for a `src` folder in the root. Then change a file in another module, and check that the
task runs again. Maven always runs the test.

Konsist looks for the root of the project with the files `gradlew`, `mvnw` or the `.git` folder. From 1.0, `gradlew` counts only
next to `settings.gradle` or `settings.gradle.kts`. A container without all of them fails with "Project directory not found".

## Which rules are worth it

Start with the direction of the dependencies. It decides which parts can change alone (low coupling). Then rules that show a class
with more than one reason to change (high cohesion), such as the use case with one public function. Everything else, such as names
or KDoc, only if the team has a real problem with it.

- One test for each decision, with a name that says the decision.
- **Rules about names are weak.** `withNameEndingWith("UseCase")` does not see the class that has another name. Prefer a package,
  an annotation or a parent type.
- Do not write numbers, such as "at most 10 functions". detekt has rules for that, with a configuration.
- If a rule must never be broken and the packages are stable, make them separate Gradle modules, or use `internal`. Then the
  compiler checks it.
