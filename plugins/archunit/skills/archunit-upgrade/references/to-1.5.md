# ArchUnit 1.0 to 1.5

The API is compatible, so the code compiles. Go to the latest patch directly, but read the list first: each entry can give new
violations.

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| `NO_CLASSES_SHOULD_USE_FIELD_INJECTION` also knows the Jakarta annotations | 1.3 | New violations after the move to `jakarta.inject` are real |
| `testClassesShouldResideInTheSamePackageAsImplementation()` ignores classes without a test in their package | 1.4 | Fewer violations |
| **A `catch` of an exception is a dependency** | 1.5 | New violations, for example a web class that catches an exception of the database. They are real |
| `DoNotIncludeTests` and `OnlyIncludeTests` know the test source sets that you define in Gradle, such as `integrationTest` | 1.5 | Before, `integrationTest` classes were checked like production code |
| New texts for `originOwner` and `targetOwner` predicates | 1.5 | Frozen rules, see "Protect the frozen rules" |
| `java.lang.IO` counts as a standard stream | 1.5.1 | `IO.println` in Java 25 code |

1.3.2 and 1.4.1 read Java 25, **1.4.0 does not.** 1.3.1 and 1.3.2 only exist to read newer Java versions.

## JUnit 4 to 5

1. `archunit-junit4` → `archunit-junit5`. The packages of the annotations stay the same.
2. Remove `@RunWith(ArchUnitRunner.class)`. Keep `@AnalyzeClasses` and `@ArchTest`.
3. `@Ignore` → `@ArchIgnore`. **`@Disabled` does not work** for `@ArchTest`.
4. Remove `archunit-junit4`, and do not keep both. Compare the number of rules: without the JUnit Platform (Surefire below 2.22, Gradle
   without `useJUnitPlatform()`) no rule runs, and the build passes.

## JUnit 5 to 6

`archunit-junit5` 1.5.1 also works with JUnit 6.1, and `archunit-junit6` with JUnit 5.14 (tested with Surefire 3.5.4). So the order does not
matter. Afterwards, use the artifact that fits: `archunit-junit5` → `archunit-junit6`, from 1.5. No code changes. Use only one of
them.

## Optional, as separate changes

- `ensureAllClassesAreContainedInArchitecture()` on each `layeredArchitecture()`, from 1.0.
- `modules()` in place of many `slices()` with `ignoreDependency(...)`, from 1.2.
- `allowStoreUpdate=false` in CI, if there are frozen rules.
