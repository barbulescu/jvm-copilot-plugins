# Custom rules from detekt 1.23 to 2.0

For the result, see the example in the skill `detekt-code`, "Custom rules". It is compiled and run with 2.0.0-alpha.8.

## Before, on 1.23.8

1. Each rule needs a test for code that it reports and for code that it must not report. Write the missing ones **before** the upgrade.
2. Mark the rules with `@RequiresTypeResolution` or `bindingContext`. They need new code. The others need only new names.
3. Is there a rule in 2.x that does the same? Look at `ForbiddenMethodCall`, `ForbiddenImport`, `ForbiddenSuperclass`,
   `ForbiddenNamedParam` and `ForbiddenOptIn`. Then delete your own rule.

## New names

| Old | New |
|---|---|
| `io.gitlab.arturbosch.detekt.api` | `dev.detekt.api` |
| `org.jetbrains.kotlin.com.intellij` | `com.intellij` |
| `io.gitlab.arturbosch.detekt.rules`, `io.github.detekt.psi` | `dev.detekt.psi` |
| `META-INF/services/io.gitlab.arturbosch.detekt.api.RuleSetProvider` | `META-INF/services/dev.detekt.api.RuleSetProvider`. **With the old name, the rules do not exist** |
| `override val issue = Issue(id, severity, description, debt)` | The description is a parameter: `Rule(config, "...")`. The severity is in `detekt.yml` |
| `CodeSmell(issue, entity, message)` | `Finding(entity, message)` |
| `ThresholdedCodeSmell`, `ThresholdRule` | `Finding`, with the number in the message |
| `override val ruleSetId = "shop"` | `override val ruleSetId = RuleSetId("shop")` |
| `instance(config: Config) = RuleSet(ruleSetId, listOf(MyRule(config)))` | `instance() = RuleSet(ruleSetId, listOf(::MyRule))` |
| `MultiRule` | Removed. Separate rules |
| `@RequiresTypeResolution` | The interface `RequiresAnalysisApi` |
| A rule that changes code | Also implements `AutoCorrectable`. **Without it, `autoCorrect` is always `false`** |
| `aliases` in the rule | The annotation `@Alias` |

The id of a rule is the name of its class. If the old `Issue` had another id, rename the class or override `ruleName`. Otherwise
`detekt.yml` and `@Suppress` do not find it.

## Rules with types

`bindingContext` is gone. The code inside `analyze(element) { }` uses the Analysis API of Kotlin:

| Old | New |
|---|---|
| `expression.getResolvedCall(bindingContext)?.resultingDescriptor` | `expression.resolveToCall()?.singleFunctionCallOrNull()?.symbol` |
| `descriptor.fqNameOrNull()` | `symbol.callableId?.asSingleFqName()` |
| `expression.getType(bindingContext)` | `expression.expressionType` |

Do not translate line by line. Read the test, and write the rule again with the new API. The
[guide from JetBrains](https://kotlin.github.io/analysis-api/migrating-from-k1.html) has the other cases.

**The old test `if (bindingContext == BindingContext.EMPTY) return` has no successor.** A rule with `RequiresAnalysisApi` does not run in
light mode at all. If a part of it works without types, make that part a rule of its own.

## Tests

| Old | New |
|---|---|
| `detekt-test` | Also `detekt-test-assertj` and `detekt-test-junit` |
| `compileAndLint(code)` | `lint(code)` |
| `compileAndLintWithContext(env, code)` | `lintWithContext(env, code)`, with `env: KotlinEnvironmentContainer` |
| `io.gitlab.arturbosch.detekt.test.assertThat` | `dev.detekt.test.assertj.assertThat` |
| `hasStartSourceLocations`, `hasTextLocations("...")` | `singleElement().hasStartSourceLocation(line, column)` |

## Run it

The tests do not find a missing service file, and own rules are not active by default. Add a violation to real code, run
`./gradlew detektMain`, and see the finding.
