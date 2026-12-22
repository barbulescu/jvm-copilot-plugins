# Patterns

The examples check `com.acme.shop` with the packages `web`, `application`, `domain` and `infrastructure`. The verifier of this
plugin runs each one twice: it must pass on clean code, and **each rule must fail on broken code**.

## Contents

- [Layers](#layers)
- [Dependencies and cycles](#dependencies-and-cycles)
- [Features as modules](#features-as-modules)
- [Rules from the library](#rules-from-the-library)
- [Custom conditions](#custom-conditions)
- [Frozen rules](#frozen-rules)
- [JUnit](#junit)
- [Kotlin](#kotlin)

## Layers

```java
// archunit: 1.0
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.acme.shop", importOptions = ImportOption.DoNotIncludeTests.class)
class LayersTest {

    @ArchTest
    static final ArchRule layers = layeredArchitecture().consideringOnlyDependenciesInLayers()
            .layer("Web").definedBy("com.acme.shop.web..")
            .layer("Application").definedBy("com.acme.shop.application..")
            .layer("Domain").definedBy("com.acme.shop.domain..")
            .layer("Infrastructure").definedBy("com.acme.shop.infrastructure..")
            .whereLayer("Web").mayNotBeAccessedByAnyLayer()
            .whereLayer("Application").mayOnlyBeAccessedByLayers("Web")
            .whereLayer("Infrastructure").mayNotBeAccessedByAnyLayer()
            // The main class in the root package connects everything. Nothing else may be outside the layers.
            .ensureAllClassesAreContainedInArchitectureIgnoring("com.acme.shop")
            .because("the domain must not know about the web or the database");
}
```

- A layer that matches no class fails. That is good: it finds typos. Use `optionalLayer(...)` only for a layer that may be empty.
- For ports and adapters, use `onionArchitecture()`. It also forbids dependencies between adapters.

## Dependencies and cycles

```java
// archunit: 0.23
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.acme.shop", importOptions = ImportOption.DoNotIncludeTests.class)
class DependenciesTest {

    @ArchTest
    static final ArchRule domain_depends_only_on_itself = classes()
            .that().resideInAPackage("com.acme.shop.domain..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("com.acme.shop.domain..", "java..")
            .because("business rules must work without a framework; define an interface in the domain instead");

    @ArchTest
    static final ArchRule no_cycles = slices().matching("com.acme.shop.(*)..")
            .should().beFreeOfCycles();
}
```

- **Prefer a list of what is allowed** (`onlyDependOnClassesThat`) over a list of what is forbidden. It also finds the library that
  is added next year, and a typo in the list makes it fail, not pass.
- The two dots at the end of `(*)..` are important. They put the sub-packages into the slice. `(**)` makes each sub-package its
  own slice, which is much stricter.

## Features as modules

For packages by feature, such as `com.acme.store.order` and `com.acme.store.billing`. It says which feature may use which other
one, and through which package.

```java
// archunit: 1.2
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.library.modules.syntax.AllowedModuleDependencies.allow;
import static com.tngtech.archunit.library.modules.syntax.ModuleDependencyScope.consideringOnlyDependenciesInAnyPackage;
import static com.tngtech.archunit.library.modules.syntax.ModuleRuleDefinition.modules;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.acme.store", importOptions = ImportOption.DoNotIncludeTests.class)
class FeaturesTest {

    @ArchTest
    static final ArchRule allowed_dependencies = modules()
            .definedByPackages("com.acme.store.(*)..").derivingNameFromPattern("$1")
            .should().respectTheirAllowedDependencies(
                    allow().fromModule("billing").toModules("order"),
                    consideringOnlyDependenciesInAnyPackage("com.acme.store.."));

    @ArchTest
    static final ArchRule features_use_only_the_api = modules()
            .definedByPackages("com.acme.store.(*)..").derivingNameFromPattern("$1")
            .should().onlyDependOnEachOtherThroughClassesThat(resideInAPackage("com.acme.store.*.api.."))
            .because("the rest of a feature can then change without breaking the others");
}
```

## Rules from the library

```java
// archunit: 0.23
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.acme.shop", importOptions = ImportOption.DoNotIncludeTests.class)
class CodingRulesTest {

    @ArchTest
    static final ArchRule use_a_logger = NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

    @ArchTest
    static final ArchRule specific_exceptions = NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS;
}
```

## Custom conditions

Only if no method of the API does it. The message must name the class, the problem and the place.

```java
// archunit: 1.0
import static com.tngtech.archunit.core.domain.JavaModifier.PUBLIC;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

@AnalyzeClasses(packages = "com.acme.shop", importOptions = ImportOption.DoNotIncludeTests.class)
class UseCasesTest {

    @ArchTest
    static final ArchRule one_public_method = classes()
            .that().resideInAPackage("com.acme.shop.application..").and().areTopLevelClasses()
            .should(haveOnePublicMethod())
            .because("a use case does one thing; move the second method to its own class");

    private static ArchCondition<JavaClass> haveOnePublicMethod() {
        return new ArchCondition<>("have one public method") {
            @Override
            public void check(JavaClass useCase, ConditionEvents events) {
                long count = useCase.getMethods().stream()
                        .filter(method -> method.getModifiers().contains(PUBLIC))
                        .count();
                String message = "%s has %d public methods in %s"
                        .formatted(useCase.getFullName(), count, useCase.getSourceCodeLocation());
                events.add(new SimpleConditionEvent(useCase, count == 1, message));
            }
        };
    }
}
```

Add an event for **each** class, also if it is fine: `noClasses().should(condition)` turns the result around and needs it.

## Frozen rules

For a rule with too many violations to fix now. It accepts the violations of today and fails for new ones.

```java
@ArchTest
static final ArchRule layers = FreezingArchRule.freeze(layeredArchitecture()...);
```

```properties
# src/test/resources/archunit.properties
freeze.store.default.path=src/test/archunit_store
```

1. Create the store once: `./mvnw test -Dtest=ArchitectureTest -Darchunit.freeze.store.default.allowStoreCreation=true`. With
   Gradle, the build must pass the property on:

   ```kotlin
   tasks.test {
       listOf("archunit.freeze.store.default.allowStoreCreation", "archunit.freeze.store.default.allowStoreUpdate",
           "archunit.freeze.refreeze", "archunit.junit.testFilter").forEach { name ->
           providers.systemProperty(name).orNull?.let { systemProperty(name, it) }
       }
   }
   ```

2. **Commit the store.** It is part of the rule. Fixed violations disappear from it, so commit these changes too.
3. **In CI, use `-Darchunit.freeze.store.default.allowStoreUpdate=false`.** The text of a rule is its key in the store. If
   somebody changes the text, ArchUnit finds no entry and accepts all violations of today, the new ones too, and the test is
   green. `allowStoreCreation=false` does not stop this, because the store already exists. With `allowStoreUpdate=false`, the
   test fails. It then also fails if somebody fixes a violation and does not commit the smaller store.
4. To change the text on purpose: compare the number of violations before and after, and say so in the commit.

Line numbers do not count. Renaming a class or a method makes an old violation a new one.

## JUnit

| Project | Artifact |
|---|---|
| JUnit 6 | `archunit-junit6` from 1.5. `archunit-junit5` also works |
| JUnit 5 | `archunit-junit5` |
| JUnit 4 | `archunit-junit4`, with `@RunWith(ArchUnitRunner.class)` |
| TestNG, Kotest, or only a few rules | `archunit`, and call `rule.check(classes)` yourself |

`@AnalyzeClasses` imports the classes once and shares them between test classes with the same locations. With plain `@Test`
methods, keep the `JavaClasses` in a `static final` field. Do not import them again in each test.

A rule can be used in several projects: put the fields in a class of a library, and include it with
`@ArchTest static final ArchTests common = ArchTests.in(CommonRules.class);`.

## Kotlin

ArchUnit checks Kotlin classes like Java classes. A `val` works without `@JvmField` or `companion object`:

```kotlin
@AnalyzeClasses(packages = ["com.acme.shop"], importOptions = [ImportOption.DoNotIncludeTests::class])
class ArchitectureTest {

    @ArchTest
    val `no cycles`: ArchRule = slices().matching("com.acme.shop.(*)..").should().beFreeOfCycles()

    @ArchTest
    fun `domain depends only on itself`(classes: JavaClasses) {
        classes().that().resideInAPackage("com.acme.shop.domain..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("com.acme.shop.domain..", "java..", "kotlin..", "org.jetbrains.annotations..")
            .check(classes)
    }
}
```

- **Never write `fun rule(classes: JavaClasses) = noClasses()...` without `.check(classes)`.** It returns the rule and passes.
- What the bytecode says: `internal` is public, top-level functions are in a class `OrdersKt`, a companion object is a class of its
  own, and the body of an `inline` function is in the class that calls it.
- For rules about `internal`, `val` or data classes, use Konsist or detekt.
