# ArchUnit features by version

"Since" is the first minor version that has the feature in its last patch. `tests/archunit/VerifyFeatures.main.kts` in the repository
of this plugin checks both tables against the published artifacts.

## Newest Java version it can read

| ArchUnit | Newest Java |
|---|---|
| 0.22.0 | 18 |
| 0.23.1 | 18 |
| 1.0.1 | 20 |
| 1.1.1 | 21 |
| 1.2.2 | 22 |
| 1.3.0 | 23 |
| 1.3.1 | 24 |
| 1.3.2 | 25 |
| 1.4.0 | 24 |
| 1.4.1 | 25 |
| 1.4.2 | 26 |
| 1.5.1 | 27 |

What counts is the version of the class files (`--release`, `jvmTarget`), not the JDK that runs the tests. **Classes that are too
new are skipped,** with a warning in the log that nobody sees without an SLF4J binding. Before 0.23, every rule then passes.

## Features

| Feature | Since | Before that |
|---|---|---|
| A rule without any class to check fails, `allowEmptyShould(true)` | 0.23 | It passes. Check the number of classes yourself |
| `consideringOnlyDependenciesInLayers()` and the other choices | 1.0 | `layeredArchitecture()` always considers all dependencies |
| `ensureAllClassesAreContainedInArchitecture()` | 1.0 | Own rule: classes outside all layers |
| `ArchCondition.from(predicate)` | 1.0 | Own `ArchCondition` |
| `testClassesShouldResideInTheSamePackageAsImplementation()` | 1.0 | Own `ArchCondition` |
| `DoNotIncludeGradleTestFixtures` | 1.1 | Own `ImportOption` |
| `DEPRECATED_API_SHOULD_NOT_BE_USED` | 1.1 | Own rule |
| `modules()`, rules for modules and their allowed dependencies | 1.2 | `slices()` with `ignoreDependency(...)` |
| `fields().should().notBeAccessedByMethodsThat(...)` | 1.2 | Own `ArchCondition` |
| `archunit.junit.testFilter`, run a single rule | 1.3 | The whole test class |
| `OLD_DATE_AND_TIME_CLASSES_SHOULD_NOT_BE_USED` | 1.4 | `noClasses().should().dependOnClassesThat()...` |
| `anyParameterThat(...)`, `allParameters(...)` | 1.4 | Own `DescribedPredicate` |
| `JavaClass.isSealed()`, `getPermittedSubclasses()` | 1.5 | Not available |
| `haveAnyDependenciesThat(...)` | 1.5 | Own `ArchCondition` |
| `@AnalyzeClasses(classes = ...)` | 1.5 | `packagesOf`, or a `LocationProvider` |
| `archunit-junit6` | 1.5 | `archunit-junit5`, which also works with JUnit 6 |

## Traps

All of these compile. Tested with 1.5.1, and the ones about packages, constants and frozen rules also with older versions:

| Code | What really happens |
|---|---|
| A typo after `should()`: `noClasses()...dependOnClassesThat().resideInAPackage("..persistance..")` | **Always passes.** ArchUnit only checks that `that()` matches something |
| `resideInAPackage("persistence")` | Only a package with exactly this name. Write `..persistence..`, or better the full name `com.acme.shop.persistence..` |
| `accessClassesThat()` instead of `dependOnClassesThat()` | Ignores types of fields and parameters, annotations, `extends`. Use `dependOnClassesThat()` |
| Use of a constant: `static final String TABLE = "orders"` | **Not seen.** The compiler copies the value. The same for annotations with `SOURCE` retention |
| `@ArchTest` method that creates a rule and does not call `check(classes)`, or returns the rule | **Always passes** |
| `ArchRule` field without `@ArchTest`, or a class without `@AnalyzeClasses` | **Never runs** |
| `@Disabled` on an `@ArchTest` | No effect. Use `@ArchIgnore` with a reason |
| `@AnalyzeClasses` without packages | Only the package of the test class. Before 1.0: the whole class path |
| `consideringOnlyDependenciesInLayers()` and a package that is in no layer | Its dependencies are not checked. Add `ensureAllClassesAreContainedInArchitecture()` |
| Frozen rule with a changed text, also in `because(...)` | **A new rule for the store:** all violations of today are accepted without a message. See [patterns.md](patterns.md) |
| `allowEmptyShould(true)` | Hides a wrong package name. Only for a package that may really be empty |
| Classes of another Maven or Gradle module | Not checked if the module is not on the test class path |
| `-Dtest=ArchitectureTest#layers`, `--tests '*ArchitectureTest.layers'` | Runs **all** rules of the class. From 1.3: `-Darchunit.junit.testFilter=layers`, which Gradle must pass on to the tests |
