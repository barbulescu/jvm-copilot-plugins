# detekt 1.23 to 2.0

Written for 1.23.8 and 2.0.0-alpha.8. `tests/detekt/VerifyConfig.main.kts` in the repository of this plugin compares the tables for
`detekt.yml` with both published versions.

## Contents

- [Build files](#build-files)
- [detekt.yml](#detektyml): renamed, removed and moved rules, new keys, the `ktlint` rule set
- [Silent changes](#silent-changes): types, new rules, suppressions, baseline, reports
- [From one alpha to the next](#from-one-alpha-to-the-next)

## Build files

| Old | New |
|---|---|
| Plugin `io.gitlab.arturbosch.detekt` | `dev.detekt` |
| Group `io.gitlab.arturbosch.detekt`, `io.github.detekt` | `dev.detekt` |
| `detekt-formatting` | `detekt-rules-ktlint-wrapper` |
| `detekt-rules-documentation`, `-empty`, `-errorprone` | `detekt-rules-comments`, `-empty-blocks`, `-potential-bugs` |
| `detekt-report-xml`, `detekt-report-md` | `detekt-report-checkstyle`, `detekt-report-markdown` |
| Tasks `io.gitlab.arturbosch.detekt.Detekt`, `DetektCreateBaselineTask` | `dev.detekt.gradle.Detekt`, `dev.detekt.gradle.DetektCreateBaselineTask` |
| `reports { xml.required = true }`, `md` | `checkstyle`, `markdown`. `txt` is gone |
| `detekt { reports { } }` | On the task: `tasks.withType<dev.detekt.gradle.Detekt>().configureEach { reports { } }` |
| `basePath = projectDir.path` | `basePath = projectDir`, a directory and not a text |
| `maxIssues` in `detekt.yml`, `--max-issues` | `failOnSeverity` in Gradle, `--fail-on-severity` |
| Plugin `io.github.detekt.gradle.compiler-plugin` | Removed. Use the normal plugin |
| Command line: `--input a,b` | `--input a:b`, with `;` on Windows |
| Main class `io.gitlab.arturbosch.detekt.cli.Main` | `dev.detekt.cli.Main` |

If detekt runs out of memory afterwards: `org.gradle.jvmargs=-Xmx4g`.

## detekt.yml

2.x stops with exit code 3 and lists **all** wrong names. Work through the list until it is empty. Check first that the file does not
have `config.validation: false`: then nothing is reported, and the old settings are ignored.

Remove the blocks `build` and `output-reports`. Use `active: true` without quotes, and lists in place of text with commas.

### Renamed rules

| Old | New |
|---|---|
| `UnusedImports` | `UnusedImport` |
| `UnusedPrivateMember` | `UnusedPrivateFunction`, `UnusedVariable` |
| `UnnecessaryAbstractClass` | `AbstractClassCanBeConcreteClass`, `AbstractClassCanBeInterface` |
| `CommentOverPrivateFunction` | `DocumentationOverPrivateFunction` |
| `CommentOverPrivateProperty` | `DocumentationOverPrivateProperty` |
| `EmptyKtFile` | `EmptyKotlinFile` |
| `MayBeConst` | `MayBeConstant` |
| `FunctionMinLength` | `FunctionNameMinLength` |
| `FunctionMaxLength` | `FunctionNameMaxLength` |
| `SpacingBetweenPackageAndImports` | `SpacingAfterPackageAndImports` |
| `UntilInsteadOfRangeTo` | `RangeUntilInsteadOfRangeTo` |
| `RedundantVisibilityModifierRule` | `RedundantVisibilityModifier` |

### Removed rules

| Old | Use |
|---|---|
| `PreferToOverPairSyntax` | Nothing |
| `UnnecessaryAnnotationUseSiteTarget` | Nothing |

### Rules in the new rule set `standard-library`

Only the rule set changes, not the name of the rule.

| From | Rules |
|---|---|
| `complexity` | `NestedScopeFunctions`, `ReplaceSafeCallChainWithRun` |
| `performance` | `ArrayPrimitive`, `CouldBeSequence`, `ForEachOnRange` |
| `potential-bugs` | `DontDowncastCollectionTypes`, `DoubleMutabilityForCollection`, `IteratorHasNextCallsNextMethod`, `IteratorNotThrowingNoSuchElementException`, `MapGetWithNotNullAssertionOperator` |
| `style` | `AlsoCouldBeApply`, `MultilineRawStringIndentation`, `RedundantHigherOrderMapUsage`, `TrimMultilineRawString`, `UnnecessaryApply`, `UnnecessaryFilter`, `UnnecessaryLet`, `UseAnyOrNoneInsteadOfFind`, `UseCheckNotNull`, `UseCheckOrError`, `UseEmptyCounterpart`, `UseIfEmptyOrIfBlank`, `UseIsNullOrEmpty`, `UseLet`, `UseOrEmpty`, `UseRequire`, `UseRequireNotNull`, `UseSumOfInsteadOfFlatMapSize`, `UselessCallOnNotNull` |

### Renamed keys

`threshold` was the first value that is reported. `allowed...` is the last value that is fine. **So write the old value minus 1,**
except for the rules that say "same".

| Rule | Old | New | Value |
|---|---|---|---|
| `CognitiveComplexMethod` | `threshold` | `allowedComplexity` | minus 1 |
| `ComplexCondition` | `threshold` | `allowedConditions` | minus 1 |
| `ComplexInterface` | `threshold` | `allowedDefinitions` | minus 1 |
| `CouldBeSequence` | `threshold` | `allowedOperations` | minus 1 |
| `CyclomaticComplexMethod` | `threshold` | `allowedComplexity` | minus 1 |
| `LargeClass` | `threshold` | `allowedLines` | minus 1 |
| `LongMethod` | `threshold` | `allowedLines` | minus 1 |
| `LongParameterList` | `functionThreshold`, `constructorThreshold` | `allowedFunctionParameters`, `allowedConstructorParameters` | minus 1 |
| `MethodOverloading` | `threshold` | `allowedOverloads` | minus 1 |
| `NestedBlockDepth` | `threshold` | `allowedDepth` | minus 1 |
| `StringLiteralDuplication` | `threshold` | `allowedDuplications` | minus 1 |
| `StringLiteralDuplication` | `excludeStringsWithLessThan5Characters` | `allowedWithLengthLessThan` | `true` becomes `5` |
| `TooManyFunctions` | `thresholdInFiles`, `thresholdInClasses`, `thresholdInInterfaces`, `thresholdInObjects`, `thresholdInEnums` | `allowedFunctionsPerFile`, `allowedFunctionsPerClass`, `allowedFunctionsPerInterface`, `allowedFunctionsPerObject`, `allowedFunctionsPerEnum` | minus 1 |
| `NamedArguments` | `threshold` | `allowedArguments` | same |
| `NestedScopeFunctions` | `threshold` | `allowedDepth` | same |
| `ForbiddenImport` | `imports`, `forbiddenPatterns` | `forbiddenImports` | see below |
| `AbsentOrWrongFileLicense` | `licenseTemplateFile` | `licenseTemplate` | The text itself, not the name of a file |

- `forbiddenPatterns` was a regular expression that matched a part of the import. `forbiddenImports` is a pattern for the whole name:
  `org\.springframework\..*` becomes `org.springframework.*`.
- **If you did not set a limit, it can change too.** The defaults of `LargeClass` (600), `LongMethod` (60), `ComplexInterface` (10),
  `MethodOverloading` (6), `NestedBlockDepth` (4) and `TooManyFunctions` (11) have the same number, so they allow one more.
- Names that 1.23 still accepted with a warning, such as `values` of `ForbiddenComment` or `excludeAnnotatedClasses`, are gone. The
  error message says which ones are allowed.

### The `ktlint` rule set

`formatting:` is now `ktlint:`. `android: false` becomes `code_style: 'intellij_idea'`, or `'android_studio'` and
`'ktlint_official'`. `DiscouragedCommentLocation` is gone, and 28 more rules are active by default. Format the code in a commit of
its own, with `--auto-correct`, or keep the new rules off at first.

## Silent changes

### Rules that now need types

These rules worked without types in 1.23, and are active by default in 2.x. **In the task `detekt`, and so in `check`, they do not run
any more:**

`ImplicitDefaultLocale`, `InstanceOfCheckForException`, `LongParameterList`, `MapGetWithNotNullAssertionOperator`,
`MemberNameEqualsClassName`, `SpreadOperator`, `UnusedImport`, `UnusedParameter`, `UnusedPrivateFunction`, `UnusedPrivateProperty`,
`UseCheckOrError`, `UseRequire`

The same is true for these, if you switched them on: `CastToNullableType`, `OptionalUnit`, `UseDataClass`

So run `detektMain` and `detektTest` in place of `detekt`:

```kotlin
tasks.named("detekt") { enabled = false }
tasks.named("check") { dependsOn("detektMain", "detektTest") }
```

If the project ran only `detekt` before, this also brings findings from rules that never ran. Show the numbers to the user. On the
command line: `--analysis-mode full` with the whole `--classpath`.

### Rules that are active by default now

`CharArrayToStringCall`, `ErrorUsageWithThrowable`, `ExplicitCollectionElementAccessMethod`, `ExplicitItLambdaMultipleParameters`,
`MissingSuperCall`, `ObjectExtendsThrowable`, `RedundantConstructorKeyword`, `StringShouldBeRawString`,
`UnnecessaryBracesAroundTrailingLambda`, `UnusedImport`, `UseEmptyCounterpart`

### Suppressions

`@Suppress("UnusedPrivateMember")` and the other old names have no effect. Use the new names. `@Suppress("unused")` still works.

### Baseline

1. Delete nothing yet. On the same commit, 1.23.8 was green with the old baseline, so you know which findings are accepted.
2. Create it again with the tasks that belong to `detektMain` and `detektTest`: `./gradlew detektBaselineMain detektBaselineTest`.
   They write `detekt-baseline-main.xml` and `detekt-baseline-test.xml`. An old `detekt-baseline.xml` matches nothing: delete it.
3. Compare the entries for each rule, and explain what is new:

   ```bash
   grep -ho '<ID>[^:]*' detekt-baseline*.xml | sort | uniq -c
   ```

### Reports and output

- `xml:` and `md:` on the command line write no file and no message. Use `checkstyle:` and `markdown:`.
- Tools that read the report: the file has the same format, but maybe another name. Check that they still find it.
- In `console-reports: exclude:`, use `IssuesReport`, `FileBasedIssuesReport` and `LiteIssuesReport`. With the old names, each finding
  is printed several times. Remove names from `processors` that do not exist any more.

## From one alpha to the next

Each alpha can change names again. Read the changelog, and compile own rules again.

| Version | Change |
|---|---|
| alpha.2 | Module names such as `detekt-rules-comments`, `RuleSet.Id` → `RuleSetId`, the options of `ForbiddenImport` |
| alpha.7 | Java 17, the rule set `standard-library`, strict types in YAML, no compiler plugin, the complexity and statistics reports are plugins |
| alpha.8 | Kotlin 2.5. Own rules: `org.jetbrains.kotlin.analysis.api.analyze` → `org.jetbrains.kotlin.analysis.api.session.analyze`, and the artifacts `detekt-kotlin-analysis-api*` are gone |
