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
the rule. Set the base package in `BASE`, and `MAX_NCCD` to the value that the first run prints.

```java
// measure: java
package com.acme.shop;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.metrics.ArchitectureMetrics;
import com.tngtech.archunit.library.metrics.ComponentDependencyMetrics;
import com.tngtech.archunit.library.metrics.LakosMetrics;
import com.tngtech.archunit.library.metrics.MetricsComponents;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class DesignMetricsTest {
    private static final String BASE = "com.acme.shop";
    // The guard of the clean-design-refactor skill: today's value, lowered after each move.
    private static final double MAX_NCCD = 1.63;

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(BASE);

    private MetricsComponents<JavaClass> packages() {
        return MetricsComponents.fromPackages(classes.getPackage(BASE).getSubpackages());
    }

    @Test
    void printPackageMetrics() {
        MetricsComponents<JavaClass> packages = packages();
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
    void printUnrelatedParts() {
        // Records and data classes hold data: each field would be a part.
        classes.stream().filter(c -> c.isTopLevelClass() && !c.isInterface() && !c.isEnum() && !c.isRecord()
                        && c.getMethods().stream().noneMatch(m -> m.getName().equals("component1")))
                .sorted(Comparator.comparing(JavaClass::getName))
                .forEach(c -> print("class " + c.getName(), methodParts(c)));
        classes.stream().map(JavaClass::getPackageName).distinct().sorted().forEach(p -> print("package " + p, classParts(p)));
    }

    @Test
    void packagesAreFreeOfCycles() {
        slices().matching(BASE + ".(*)..").should().beFreeOfCycles().check(classes);
    }

    @Test
    void dependenciesDoNotGrow() {
        double nccd = ArchitectureMetrics.lakosMetrics(packages()).getNormalizedCumulativeComponentDependency();
        assertTrue(Math.round(nccd * 100) <= Math.round(MAX_NCCD * 100),
                () -> String.format("NCCD %.2f is above %.2f: a new dependency between packages", nccd, MAX_NCCD));
    }

    private static long dependencies(JavaClass javaClass) {
        return javaClass.getDirectDependenciesFromSelf().stream()
                .map(d -> d.getTargetClass().getBaseComponentType())
                .filter(t -> t.getPackageName().startsWith(BASE) && !t.equals(javaClass))
                .distinct()
                .count();
    }

    /** Methods that share no field and do not call each other. Getters and setters only join the methods that use them. */
    private static Collection<Set<String>> methodParts(JavaClass javaClass) {
        Map<String, String> parent = new HashMap<>();
        Set<String> methods = new TreeSet<>();
        for (JavaMethod method : javaClass.getMethods()) {
            if (method.getModifiers().contains(JavaModifier.SYNTHETIC)) {
                continue;
            }
            String name = method.getName();
            parent.putIfAbsent(name, name);
            if (!name.matches("(get|is|set)[A-Z].*") || method.getRawParameterTypes().size() > 1) {
                methods.add(name);
            }
            method.getFieldAccesses().stream().filter(a -> a.getTargetOwner().equals(javaClass))
                    .forEach(a -> union(parent, name, "field " + a.getName()));
            method.getMethodCallsFromSelf().stream().filter(c -> c.getTargetOwner().equals(javaClass))
                    .forEach(c -> union(parent, name, c.getName()));
        }
        return groups(parent, methods);
    }

    /** Classes of a package that do not use each other. */
    private Collection<Set<String>> classParts(String packageName) {
        Map<String, String> parent = new HashMap<>();
        for (JavaClass javaClass : classes) {
            JavaClass owner = topLevel(javaClass);
            if (!owner.getPackageName().equals(packageName)) {
                continue;
            }
            parent.putIfAbsent(owner.getSimpleName(), owner.getSimpleName());
            javaClass.getDirectDependenciesFromSelf().stream().map(d -> topLevel(d.getTargetClass().getBaseComponentType()))
                    .filter(t -> t.getPackageName().equals(packageName))
                    .forEach(t -> union(parent, owner.getSimpleName(), t.getSimpleName()));
        }
        return groups(parent, new TreeSet<>(parent.keySet()));
    }

    private static JavaClass topLevel(JavaClass javaClass) {
        return javaClass.getEnclosingClass().map(DesignMetricsTest::topLevel).orElse(javaClass);
    }

    private static void union(Map<String, String> parent, String a, String b) {
        parent.putIfAbsent(b, b);
        parent.put(find(parent, a), find(parent, b));
    }

    private static String find(Map<String, String> parent, String node) {
        String root = parent.get(node);
        return root.equals(node) ? node : find(parent, root);
    }

    private static Collection<Set<String>> groups(Map<String, String> parent, Set<String> members) {
        Map<String, Set<String>> groups = new TreeMap<>();
        members.forEach(m -> groups.computeIfAbsent(find(parent, m), k -> new TreeSet<>()).add(m));
        return groups.values();
    }

    private static void print(String name, Collection<Set<String>> parts) {
        if (parts.size() > 1) {
            System.out.printf("%s: %d parts: %s%n", name, parts.size(),
                    String.join(" ", parts.stream().map(Set::toString).sorted().toList()));
        }
    }
}
```

The same in Kotlin:

```kotlin
// measure: kotlin
package com.acme.shop

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import com.tngtech.archunit.library.metrics.ArchitectureMetrics
import com.tngtech.archunit.library.metrics.MetricsComponents
import kotlin.math.roundToLong
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val BASE = "com.acme.shop"

// The guard of the clean-design-refactor skill: today's value, lowered after each move.
private const val MAX_NCCD = 1.63

class DesignMetricsTest {
    private val classes = ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(BASE)

    private fun packages() = MetricsComponents.fromPackages(classes.getPackage(BASE).subpackages)

    @Test
    fun `print package metrics`() {
        val packages = packages()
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
    fun `print unrelated parts`() {
        // Records and data classes hold data: each field would be a part.
        classes.filter { it.isTopLevelClass && !it.isInterface && !it.isEnum && !it.isRecord && it.methods.none { m -> m.name == "component1" } }
            .sortedBy { it.name }
            .forEach { print("class ${it.name}", methodParts(it)) }
        classes.map { it.packageName }.distinct().sorted().forEach { print("package $it", classParts(it)) }
    }

    @Test
    fun `packages are free of cycles`() {
        slices().matching("$BASE.(*)..").should().beFreeOfCycles().check(classes)
    }

    @Test
    fun `dependencies do not grow`() {
        val nccd = ArchitectureMetrics.lakosMetrics(packages()).normalizedCumulativeComponentDependency
        assertTrue((nccd * 100).roundToLong() <= (MAX_NCCD * 100).roundToLong(),
            "NCCD %.2f is above %.2f: a new dependency between packages".format(nccd, MAX_NCCD))
    }

    private fun dependencies(javaClass: JavaClass): Int =
        javaClass.directDependenciesFromSelf
            .map { it.targetClass.baseComponentType }
            .filter { it.packageName.startsWith(BASE) && it != javaClass }
            .distinct()
            .size

    /** Functions that share no field and do not call each other. Getters and setters only join the functions that use them. */
    private fun methodParts(javaClass: JavaClass): Collection<Set<String>> {
        val parent = mutableMapOf<String, String>()
        val methods = sortedSetOf<String>()
        for (method in javaClass.methods.filter { JavaModifier.SYNTHETIC !in it.modifiers }) {
            parent.putIfAbsent(method.name, method.name)
            if (!method.name.matches(Regex("(get|is|set)[A-Z].*")) || method.rawParameterTypes.size > 1) methods += method.name
            method.fieldAccesses.filter { it.targetOwner == javaClass }.forEach { union(parent, method.name, "field ${it.name}") }
            method.methodCallsFromSelf.filter { it.targetOwner == javaClass }.forEach { union(parent, method.name, it.name) }
        }
        return groups(parent, methods)
    }

    /** Classes of a package that do not use each other. */
    private fun classParts(packageName: String): Collection<Set<String>> {
        val parent = mutableMapOf<String, String>()
        for (javaClass in classes) {
            val owner = topLevel(javaClass)
            if (owner.packageName != packageName) continue
            parent.putIfAbsent(owner.simpleName, owner.simpleName)
            javaClass.directDependenciesFromSelf.map { topLevel(it.targetClass.baseComponentType) }
                .filter { it.packageName == packageName }
                .forEach { union(parent, owner.simpleName, it.simpleName) }
        }
        return groups(parent, parent.keys.toSortedSet())
    }

    private fun topLevel(javaClass: JavaClass): JavaClass = javaClass.enclosingClass.map { topLevel(it) }.orElse(javaClass)

    private fun union(parent: MutableMap<String, String>, a: String, b: String) {
        parent.putIfAbsent(b, b)
        parent[find(parent, a)] = find(parent, b)
    }

    private fun find(parent: Map<String, String>, node: String): String = parent.getValue(node).let { if (it == node) node else find(parent, it) }

    private fun groups(parent: Map<String, String>, members: Set<String>): Collection<Set<String>> =
        members.groupBy { find(parent, it) }.values.map { it.toSortedSet() }

    private fun print(name: String, parts: Collection<Set<String>>) {
        if (parts.size > 1) println("$name: ${parts.size} parts: ${parts.map { it.toString() }.sorted().joinToString(" ")}")
    }
}
```

On the sample it prints:

```text
com.acme.shop.billing | 1 | 1 | 0.50 | 0.00 | 0.50
com.acme.shop.customer | 1 | 1 | 0.50 | 0.00 | 0.50
com.acme.shop.order | 3 | 2 | 0.60 | 0.00 | 0.40
com.acme.shop.util | 0 | 1 | 0.00 | 0.00 | 1.00
CCD 13, ACD 3.25, RACD 0.81, NCCD 1.63
class com.acme.shop.Shop: 4 parts: [create] [invoices] [place] [register]
```

and fails with `Cycle detected: Slice billing -> Slice order -> Slice billing` and `Cycle detected: Slice customer ->
Slice order -> Slice customer`. After the moves of the `clean-design-refactor` skill, the cycles are gone and it prints
`CCD 7, ACD 1.75, RACD 0.44, NCCD 0.88`.

## Unrelated parts

A part of a class is a group of methods that share fields or call each other; a part of a package is a group of
classes that use each other. Two parts that share nothing are two concerns in one place. Getters and setters only join
the methods that use them, and records and data classes are left out: each of their fields would be a part.

- `Shop` is a facade: each method delegates to another class, so each is a part. Leave it.
- In a service, each part is a candidate class: split it by use case when it is a hotspot.
- A Kotlin file of top-level functions compiles to one class, such as `TextsKt`: its parts are the functions that have
  nothing to do with each other.
- In a package, each part is a candidate package, or a candidate for the only package that uses it.

The `clean-design-refactor` skill keeps this test as a guard: `dependenciesDoNotGrow` fails when a new dependency
between packages raises `NCCD` above `MAX_NCCD`, which goes down after each move.

## Bean cycles in Spring

Each row was tested with Spring Boot 3.5.16 and 4.2.1, by starting a context with two services that need each other.

| Trap | What happens | What to do |
|---|---|---|
| Two services that need each other through their constructors | The startup fails: `The dependencies of some of the beans in the application context form a cycle` | Break the cycle in the code |
| `spring.main.allow-circular-references=true` with constructor injection | The startup still fails | It only lets field and setter injection through; break the cycle |
| `spring.main.allow-circular-references=true` with field injection | The context starts | A sign of a hidden cycle: find the pair and break it |
| `@Lazy` on a constructor parameter | The context starts: Spring injects a proxy | A sign of a hidden cycle: find the pair and break it |
