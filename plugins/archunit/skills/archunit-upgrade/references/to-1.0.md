# ArchUnit 0.x to 1.0

## Before, on 0.23.1

Upgrade to 0.23.1 first. From 0.23, **a rule fails if it checks no class.** This finds rules that never worked:

- Fix the package name. If the package is gone, ask the user whether to delete the rule.
- Only if the package may really be empty: `.allowEmptyShould(true)` on this one rule.
- Do not set `archRule.failOnEmptyShould=false` in `archunit.properties`. It hides all of them again. If it is already there, remove it.

From older versions, also: `JavaClass.getInterfaces()` is now `getRawInterfaces()` (0.18), and `JavaClassList` is gone (0.21).

## Does not compile

| Old | New |
|---|---|
| `layeredArchitecture().layer(...)` | `layeredArchitecture().consideringAllDependencies().layer(...)` keeps the old behavior. **Changes the text,** see below |
| `DescribedPredicate.apply(...)` | `test(...)`. In your own predicates, rename the method that you override |
| `com.tngtech.archunit.base.Function`, `Predicate`, `Optional` | The types of the JDK: `java.util.function`, `java.util.Optional`. `absent()` becomes `empty()` |
| `com.tngtech.archunit.base.PackageMatcher` | `com.tngtech.archunit.core.domain.PackageMatcher` |
| `ConditionEvents.getAllowed()` and similar | Removed. Keep the events in your own list |
| `JavaPackage.getAllClasses()`, `getAllSubpackages()`, `accept(...)` | `getClassesInPackageTree()`, `getSubpackagesInTree()`, `traversePackageTree(...)` |
| `JavaPackage.getClassDependenciesFromSelf()` and similar | `getClassDependenciesFromThisPackageTree()` and similar |
| `com.tngtech.archunit.library.plantuml` | `com.tngtech.archunit.library.plantuml.rules` |
| `ImportOptions` | `Collection<ImportOption>` |

## Behaves differently

| Change | What to check |
|---|---|
| `@AnalyzeClasses` without packages reads only the package of the test class, before the whole class path | **Rules in a package `architecture` now see nothing but themselves.** Add `packages = "com.acme.shop"` |
| The text of `layeredArchitecture()` now contains "considering all dependencies" | Frozen rules: the old entry in the store is not found, and all violations of today are accepted. See "Protect the frozen rules" |
| Calls inside lambdas belong to the method around them, and calls between nested classes to the real method | New or different violations. Frozen rules |
| `importClasspath()` no longer leaves out JAR files | Much slower, and violations in libraries. Add `new ImportOption.DoNotIncludeJars()` |
| SLF4J 2 | A binding for SLF4J 1.7 is ignored: the log, with the warnings about skipped classes, is empty |
| Primitive types are in the package `java.lang` | Rules with a list of allowed packages |

After this step, choose on purpose: `consideringOnlyDependenciesInLayers()` is usually what people want, because
`consideringAllDependencies()` also reports `java.lang.Object`. This is its own commit.

## OpenRewrite

`org.openrewrite.java.testing.archunit.ArchUnit0to1Migration` from `rewrite-testing-frameworks` (3.44.0) raises the version to the
latest 1.x and renames the `JavaPackage` methods and the PlantUML package. **It does not do the rest of the table,** so the code
may not compile afterwards. It has its own license (Moderne Source Available License): ask the user first.

```bash
./mvnw org.openrewrite.maven:rewrite-maven-plugin:run \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-testing-frameworks:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.testing.archunit.ArchUnit0to1Migration
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.
