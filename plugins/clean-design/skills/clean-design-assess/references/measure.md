# Measure

The check runs each command and test on a sample shop with the packages `order`, `customer`, `billing` and `util`, and
two package cycles: `order` and `customer` call each other, and so do `order` and `billing`. The facade `Shop` in
`com.acme.shop` wires them. The values below are the
ones it prints.

## The package graph

`jdeps -verbose:package -e 'com\.acme\..*' target/classes` prints on the sample:

```text
   com.acme.shop                                      -> com.acme.shop.billing                              classes
   com.acme.shop                                      -> com.acme.shop.customer                             classes
   com.acme.shop                                      -> com.acme.shop.order                                classes
   com.acme.shop.billing                              -> com.acme.shop.order                                classes
   com.acme.shop.customer                             -> com.acme.shop.order                                classes
   com.acme.shop.order                                -> com.acme.shop.billing                              classes
   com.acme.shop.order                                -> com.acme.shop.customer                             classes
   com.acme.shop.order                                -> com.acme.shop.util                                 classes
```

## The metrics test

It needs `com.tngtech.archunit:archunit` 1.5.1 in the test scope, and no ArchUnit JUnit engine: plain JUnit tests call
the rule. Set the base package in the importer and in the rule.

```java
// measure: java
package com.acme.shop;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.metrics.ArchitectureMetrics;
import com.tngtech.archunit.library.metrics.ComponentDependencyMetrics;
import com.tngtech.archunit.library.metrics.LakosMetrics;
import com.tngtech.archunit.library.metrics.MetricsComponents;
import java.util.Comparator;
import org.junit.jupiter.api.Test;

class DesignMetricsTest {
    private static final String BASE = "com.acme.shop";

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(BASE);

    @Test
    void printPackageMetrics() {
        MetricsComponents<JavaClass> packages = MetricsComponents.fromPackages(classes.getPackage(BASE).getSubpackages());
        ComponentDependencyMetrics metrics = ArchitectureMetrics.componentDependencyMetrics(packages);
        System.out.println("package | Ce | Ca | I | A | D");
        packages.stream().map(c -> c.getIdentifier()).sorted().forEach(name -> System.out.printf("%s | %d | %d | %.2f | %.2f | %.2f%n",
                name, metrics.getEfferentCoupling(name), metrics.getAfferentCoupling(name), metrics.getInstability(name),
                metrics.getAbstractness(name), metrics.getNormalizedDistanceFromMainSequence(name)));
        LakosMetrics lakos = ArchitectureMetrics.lakosMetrics(packages);
        System.out.printf("CCD %d, ACD %.2f, RACD %.2f, NCCD %.2f%n", lakos.getCumulativeComponentDependency(),
                lakos.getAverageComponentDependency(), lakos.getRelativeAverageComponentDependency(),
                lakos.getNormalizedCumulativeComponentDependency());
    }

    @Test
    void printClassesWithMostDependencies() {
        classes.stream()
                .filter(c -> !c.isAnonymousClass() && !c.isNestedClass())
                .sorted(Comparator.comparingLong(DesignMetricsTest::dependencies).reversed())
                .limit(10)
                .forEach(c -> System.out.printf("%3d %s%n", dependencies(c), c.getName()));
    }

    @Test
    void packagesAreFreeOfCycles() {
        slices().matching(BASE + ".(*)..").should().beFreeOfCycles().check(classes);
    }

    private static long dependencies(JavaClass javaClass) {
        return javaClass.getDirectDependenciesFromSelf().stream()
                .map(d -> d.getTargetClass().getBaseComponentType())
                .filter(t -> t.getPackageName().startsWith(BASE) && !t.equals(javaClass))
                .distinct()
                .count();
    }
}
```

The same in Kotlin:

```kotlin
// measure: kotlin
package com.acme.shop

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import com.tngtech.archunit.library.metrics.ArchitectureMetrics
import com.tngtech.archunit.library.metrics.MetricsComponents
import org.junit.jupiter.api.Test

private const val BASE = "com.acme.shop"

class DesignMetricsTest {
    private val classes = ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(BASE)

    @Test
    fun `print package metrics`() {
        val packages = MetricsComponents.fromPackages(classes.getPackage(BASE).subpackages)
        val metrics = ArchitectureMetrics.componentDependencyMetrics(packages)
        println("package | Ce | Ca | I | A | D")
        packages.map { it.identifier }.sorted().forEach { name ->
            println("%s | %d | %d | %.2f | %.2f | %.2f".format(name, metrics.getEfferentCoupling(name), metrics.getAfferentCoupling(name),
                metrics.getInstability(name), metrics.getAbstractness(name), metrics.getNormalizedDistanceFromMainSequence(name)))
        }
        val lakos = ArchitectureMetrics.lakosMetrics(packages)
        println("CCD %d, ACD %.2f, RACD %.2f, NCCD %.2f".format(lakos.cumulativeComponentDependency, lakos.averageComponentDependency,
            lakos.relativeAverageComponentDependency, lakos.normalizedCumulativeComponentDependency))
    }

    @Test
    fun `print classes with most dependencies`() {
        classes.filter { !it.isAnonymousClass && !it.isNestedClass }
            .sortedByDescending { dependencies(it) }
            .take(10)
            .forEach { println("%3d %s".format(dependencies(it), it.name)) }
    }

    @Test
    fun `packages are free of cycles`() {
        slices().matching("$BASE.(*)..").should().beFreeOfCycles().check(classes)
    }

    private fun dependencies(javaClass: JavaClass): Int =
        javaClass.directDependenciesFromSelf
            .map { it.targetClass.baseComponentType }
            .filter { it.packageName.startsWith(BASE) && it != javaClass }
            .distinct()
            .size
}
```

On the sample it prints:

```text
com.acme.shop.billing | 1 | 1 | 0.50 | 0.00 | 0.50
com.acme.shop.customer | 1 | 1 | 0.50 | 0.00 | 0.50
com.acme.shop.order | 3 | 2 | 0.60 | 0.00 | 0.40
com.acme.shop.util | 0 | 1 | 0.00 | 0.00 | 1.00
CCD 13, ACD 3.25, RACD 0.81, NCCD 1.63
```

and fails with `Cycle detected: Slice billing -> Slice order -> Slice billing` and `Cycle detected: Slice customer ->
Slice order -> Slice customer`. After the moves of the `clean-design-refactor` skill, the cycles are gone and it prints
`CCD 7, ACD 1.75, RACD 0.44, NCCD 0.88`.

## Bean cycles in Spring

Each row was tested with Spring Boot 3.5.16 and 4.2.1, by starting a context with two services that need each other.

| Trap | What happens | What to do |
|---|---|---|
| Two services that need each other through their constructors | The startup fails: `The dependencies of some of the beans in the application context form a cycle` | Break the cycle in the code |
| `spring.main.allow-circular-references=true` with constructor injection | The startup still fails | It only lets field and setter injection through; break the cycle |
| `spring.main.allow-circular-references=true` with field injection | The context starts | A sign of a hidden cycle: find the pair and break it |
| `@Lazy` on a constructor parameter | The context starts: Spring injects a proxy | A sign of a hidden cycle: find the pair and break it |
