# Custom rules

Tested with detekt 2.0.0-alpha.8 and Kotlin 2.5.0. `tests/detekt/VerifyConfig.main.kts` in the repository of this plugin compiles the
example and runs it.

## First: is a custom rule needed?

| You want to | Use |
|---|---|
| Forbid a function, an import, an annotation, a parent class, a named argument | `ForbiddenMethodCall`, `ForbiddenImport`, `ForbiddenAnnotation`, `ForbiddenSuperclass`, `ForbiddenNamedParam` |
| Names | The `naming` rules with your pattern |
| A rule about the structure of the project | ArchUnit or Konsist |

A custom rule depends on the internal syntax tree of the Kotlin compiler, and must be changed for new versions. Write one only for a
problem that comes back, and that no existing rule finds.

## The rules

```kotlin
// detekt: 2
package com.acme.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.components.resolveToCall
import org.jetbrains.kotlin.analysis.api.resolution.singleFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtThrowExpression

/** Works with the text only, so it also runs in light mode. */
class NoThrowInInit(config: Config) : Rule(config, "Creating an object must not fail for a reason that the caller cannot see.") {

    private val allowed: List<String> by config(listOf("IllegalArgumentException"))

    override fun visitThrowExpression(expression: KtThrowExpression) {
        super.visitThrowExpression(expression)
        val initializer = generateSequence(expression.parent) { it.parent }.any { it is KtAnonymousInitializer }
        val type = (expression.thrownExpression as? KtCallExpression)?.calleeExpression?.text
        if (initializer && type !in allowed) {
            report(Finding(Entity.from(expression), "Move this check to a factory function that returns a result."))
        }
    }
}

/** Needs to know which function is called, so it runs only in full mode. */
class NoSystemClock(config: Config) : Rule(config, "The time comes from an injected Clock."), RequiresAnalysisApi {

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val function = analyze(expression) {
            expression.resolveToCall()?.singleFunctionCallOrNull()?.symbol?.callableId?.asSingleFqName()?.asString()
        }
        if (function == "java.time.Instant.now" && expression.valueArguments.isEmpty()) {
            report(Finding(Entity.from(expression), "Use Instant.now(clock)."))
        }
    }
}

class ShopRuleSetProvider : RuleSetProvider {
    override val ruleSetId = RuleSetId("shop")
    override fun instance() = RuleSet(ruleSetId, listOf(::NoThrowInInit, ::NoSystemClock))
}
```

- Call `super.visit...`. Without it, detekt does not visit the code inside, such as a call in a lambda.
- **Compare types, not text.** `Instant.now()` can be another class, an import alias or a full name. If the text is enough, do not
  add `RequiresAnalysisApi`, because then the rule also runs in light mode.
- Nothing from `analyze { }` may leave the block, except simple values such as a `String`. So the rule must not keep a symbol or a
  type.
- The message says what to do instead. The description says why.

## The build

1. The file `src/main/resources/META-INF/services/dev.detekt.api.RuleSetProvider` with one line:
   `com.acme.rules.ShopRuleSetProvider`. **Without it, the rules do not exist.**
2. A Gradle module of its own:

   ```kotlin
   dependencies {
       compileOnly("dev.detekt:detekt-api:2.0.0-alpha.8")
       testImplementation("dev.detekt:detekt-test:2.0.0-alpha.8")
       testImplementation("dev.detekt:detekt-test-assertj:2.0.0-alpha.8")
       testImplementation("dev.detekt:detekt-test-junit:2.0.0-alpha.8")
   }
   ```

3. In the modules that use it: `detektPlugins(project(":rules"))`.
4. **Switch each rule on.** Own rules are not active by default:

   ```yaml
   shop:
     NoThrowInInit:
       active: true
     NoSystemClock:
       active: true
   ```

The version of `detekt-api` must be the version of detekt. With each alpha, compile the rules again.

## Tests

`lint` is for rules without types, `lintWithContext` for the others. Test also the code that must **not** be reported.

```kotlin
@KotlinCoreEnvironmentTest
class NoSystemClockTest(private val env: KotlinEnvironmentContainer) {

    @Test
    fun `reports the system clock`() {
        val code = """
            import java.time.Instant
            fun created() = Instant.now()
        """.trimIndent()

        assertThat(NoSystemClock(Config.empty).lintWithContext(env, code)).singleElement().hasStartSourceLocation(2, 25)
    }

    @Test
    fun `accepts a clock`() {
        val code = """
            import java.time.Clock
            import java.time.Instant
            fun created(clock: Clock) = Instant.now(clock)
        """.trimIndent()

        assertThat(NoSystemClock(Config.empty).lintWithContext(env, code)).isEmpty()
    }
}
```

`assertThat` is from `dev.detekt.test.assertj`, `lint` and `lintWithContext` are from `dev.detekt.test`.

The tests do not check the service file or the configuration. Run detekt once on real code with a violation.
