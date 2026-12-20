# Rule catalog

Each rule group is one file in `../rules/`, depends only on its tool (`presets` also on the groups it combines), and is tested in
github.com/barbulescu/archtests against passing and failing fixtures.

**ArchUnit** reads compiled bytecode: its rules cover Java **and** Kotlin.
**Konsist** reads Kotlin source: use it for Kotlin-only concepts (`val`/`var`, imports, file layout).
**detekt** is static analysis on Kotlin source: its fragments give feedback in the IDE and before the tests run.

**Every rule takes a root package** (e.g. `com.acme.shop`) and checks only that package and its sub-packages.
All other package parameters are **relative to the root**: `"web"` means `com.acme.shop.web` and everything below
it, `"domain.model"` means `com.acme.shop.domain.model..`, and `""` means the root package itself. Code outside
the root (generated code, a vendored library, another module's packages on the classpath) is never reported.

## Overview

| Id | Tool | File | Catches | Recommend when |
|---|---|---|---|---|
| `presets` | ArchUnit | `java/PresetRules.java` | everything the rules it combines catch, in one test | a new or small project whose packages follow the conventional names; needs the files of the groups it combines |
| `baseline` | ArchUnit | `java/BaselineRules.java` | nothing itself: records a rule's existing violations so only new ones fail | a rule has violations the user wants to fix later (step 6) |
| `layers` | ArchUnit | `java/LayeredArchitectureRules.java` | web, application, domain and infrastructure packages depending in the wrong direction | packages named like web/application/domain/infrastructure exist |
| `hexagonal` | ArchUnit | `java/HexagonalArchitectureRules.java` | domain depending outwards, adapters depending on each other | `adapter(s)`/`port(s)` packages, or `domain.model` + `domain.service` |
| `cycles` | ArchUnit | `java/CycleRules.java` | dependency cycles between the top-level packages | always (two or more top-level packages) |
| `coding` | ArchUnit | `java/CodingRules.java` | `System.out`, java.util.logging, generic exceptions, Joda-Time, field injection | always; pick the individual methods that fit (see below) |
| `naming` | ArchUnit | `java/NamingRules.java` | a class whose suffix promises a role living in the wrong package | a suffix convention (`Controller`, `Repository`, …) is used consistently |
| `test-presence` | ArchUnit | `java/TestPresenceRules.java` | a class of a kind that must be tested having no `<Name>Test` | a class kind that should always have its own test (`UseCase`, `Service`) |
| `spring` | ArchUnit | `java/SpringRules.java` | controllers using repositories, `@Transactional` outside services | Spring is a dependency |
| `kotlin-immutability` | Konsist | `kotlin/ImmutabilityRules.kt.txt` | `var` and mutable collection properties in e.g. the domain | Kotlin domain/model package with data classes |
| `kotlin-framework-free` | Konsist | `kotlin/FrameworkFreeRules.kt.txt` | framework imports in e.g. the domain | Kotlin domain package in a project that uses a framework |
| `kotlin-file-layout` | Konsist | `kotlin/FileLayoutRules.kt.txt` | a file with one class not named after it | Kotlin project (optional, a convention rule) |
| `detekt-domain-imports` | detekt | `detekt/domain-imports.yml` | domain files importing frameworks or outer layers | Kotlin + Gradle, and detekt used or welcome |

## Details

### `presets`

```java
PresetRules.layeredApplication("com.acme.shop")         // layers (default names), cycles, no System.out, no JUL
PresetRules.springLayeredApplication("com.acme.shop")   // + no field injection, controllers without repositories,
                                                        //   @Transactional only in application
PresetRules.hexagonalApplication("com.acme.shop", Map.of("rest", "adapter.rest"))       // hexagonal instead of layers
PresetRules.springHexagonalApplication("com.acme.shop", Map.of("rest", "adapter.rest"))
```

One rule combining the rules most projects of that kind start with, checked by one test method. The javadoc of
each method lists the calls it combines. Recommend it instead of the separate rules when the project uses the
conventional package names (`web`/`application`/`domain`/`infrastructure`, or `domain.model`/`domain.service`/
`application`/adapters) and the user wants a quick start; recommend the separate rules when parameters differ,
when only some of the rules fit, or when existing violations should get separate baselines.
Copy `LayeredArchitectureRules`/`HexagonalArchitectureRules`, `CycleRules`, `CodingRules` and `SpringRules` with it:
it calls them.

### `baseline`

```java
BaselineRules.frozen(CycleRules.noCyclesBetweenTopLevelPackages("com.acme.shop")).check(PRODUCTION);
```

ArchUnit's `FreezingArchRule`, configured so it needs no `archunit.properties`: the first run records the rule's
violations in `archunit_store/` (commit it) and passes, later runs fail only on new violations, and fixed ones
leave the store. Settings in `archunit.properties` or `-Darchunit.freeze...` still win. The store is keyed by the
rule text: a changed text starts a new record. Re-recording on purpose is `-Darchunit.freeze.refreeze=true`, which
Gradle passes to the tests only when the build forwards it (see `build-setup.md`).

### `layers`

```java
LayeredArchitectureRules.webApplicationDomainInfrastructure("com.acme.shop")   // web, application, domain, infrastructure
LayeredArchitectureRules.webApplicationDomainInfrastructure("com.acme.shop", "api", "usecase", "model", "persistence")
```

Web may use application and domain; application may use domain; infrastructure implements domain ports; nothing
uses web or infrastructure. A class outside every layer (the main class, a Spring `@Configuration` in the base
package) is the composition root and may use everything. For a different layering, start from
`LayeredArchitectureRules.layers()` and add `.layer(...).definedBy("com.acme.shop.x..")`/`.whereLayer(...)` calls
in the test; layers defined below the root package limit the rule to it.
Parameters: the root package and the four layer sub-packages, which default to the conventional names. The rule text (with `because`) is stable: frozen baselines depend on it.

### `hexagonal`

```java
HexagonalArchitectureRules.hexagonal("com.acme.shop",   // domain.model, domain.service, application
        Map.of("rest", "adapter.rest", "persistence", "adapter.persistence"))
HexagonalArchitectureRules.hexagonal("com.acme.shop", "core.model", "core.service", "app", Map.of(...))
```

Parameters: the root package; domain model, domain service and application sub-packages, which default to
`domain.model`, `domain.service` and `application`; one entry per adapter. Empty layers are allowed.
Do not select together with `layers` for the same packages.

### `cycles`

```java
CycleRules.noCyclesBetweenTopLevelPackages("com.acme.shop")
```

Parameter: the root package. Each direct sub-package (with everything below it) is a slice.

### `coding`

| Method | Recommend |
|---|---|
| `noStandardStreams()` | always, except CLI tools that print on purpose |
| `noJavaUtilLogging()` | when the project uses SLF4J/Log4j/Logback |
| `noGenericExceptions()` | optional: noisy in older code bases, a good candidate for a baseline |
| `noJodaTime()` | only if Joda-Time is (or was) a dependency |
| `noFieldInjection()` | when a DI framework (Spring, Jakarta, Micronaut) is used |

Each method takes the root package, e.g. `CodingRules.noStandardStreams("com.acme.shop")`. One test method per
selected method.

### `naming`

```java
NamingRules.classesWithSuffixResideIn("com.acme.shop", "Controller", "web")
```

Parameters: root package, suffix and sub-package. One test method per convention. Fails when no class has the suffix (catches typos).

### `test-presence`

```java
TestPresenceRules.classesHaveATestClass("com.acme.shop", "application", "UseCase", PRODUCTION_AND_TESTS)
```

Checks that `FooUseCase` has a class named `FooUseCaseTest` (any package), not what that test does.
Must be checked against classes imported **including** tests (`PRODUCTION_AND_TESTS` in the template).
Fails when nothing matches (catches a wrong package or suffix).

### `spring`

```java
SpringRules.controllersDoNotAccessRepositories("com.acme.shop")
SpringRules.transactionalOnlyIn("com.acme.shop", "service")
```

Annotations are matched by name; no Spring dependency is needed to compile. Passes when nothing matches.
For field injection use `coding`'s `noFieldInjection()`.

### `kotlin-immutability`

```kotlin
ImmutabilityRules.assertImmutable(production, "com.acme.shop", "domain")
```

No `var`, no `Mutable*`/`ArrayList`/`HashMap`-style types, no `mutableListOf()`-style initialisers, in top-level,
constructor, class, object and interface properties of the package. Local variables are fine.
Existing offenders: `@Suppress("konsist.kotlin-immutability")`. Every Konsist rule has such an id (`RULE_ID`), also
shown in its failure message; pass `testName` to tell several uses of a rule apart.

### `kotlin-framework-free`

```kotlin
FrameworkFreeRules.assertNoImports(production, "com.acme.shop", "domain")                   // common frameworks
FrameworkFreeRules.assertNoImports(production, "com.acme.shop", "domain", listOf("org.springframework."))
```

Reported per import with file and line.

### `kotlin-file-layout`

```kotlin
FileLayoutRules.assertSingleDeclarationFilesAreNamedAfterIt(production, "com.acme.shop")
```

Kotlin coding convention. Files with several top-level classes are ignored.

### `detekt-domain-imports`

A `ForbiddenImport` configuration limited to the domain package below the root package. Merge into `detekt.yml`
(see `build-setup.md`) and replace the example root `com.acme.shop` in both lines marked `EDIT`; detekt reports
nothing for a line left unchanged, so check that no `acme` remains: as a directory path in
`includes` (detekt matches file paths; Kotlin projects may omit the root package from their directories, so use the
real source path) and as a package in `forbiddenPatterns`. detekt has one `ForbiddenImport` configuration per project, so merge with an existing one.
Gradle only: detekt has no official Maven plugin. Overlaps with `layers` and `kotlin-framework-free` on purpose:
detekt reports in the IDE and pre-commit, the tests are the safety net in CI.

## What a failure looks like

Real reports from the failing fixtures, with the fixture package shortened to `com.acme.shop`. The first line
names the rule and why it exists; each following line is one violation, with the class, member and source file.
Long rule texts are cut short with `…`.

`layers`:

```
Architecture Violation [Priority: MEDIUM] - Rule 'Layered architecture considering only dependencies in layers, …
where layer 'Infrastructure' may not be accessed by any layer, because the web layer talks to use cases, and only the composition root wires in infrastructure' was violated (1 times):
Field <com.acme.shop.web.OrderController.orders> has type <com.acme.shop.infrastructure.InMemoryOrders> in (OrderController.java:0)
```

`hexagonal`:

```
Architecture Violation [Priority: MEDIUM] - Rule 'Onion architecture consisting of (optional) …
adapter 'rest' ('com.acme.shop.adapter.rest..'), because the domain must not depend on technology, and adapters must not depend on each other; let the adapter implement or call a port (an interface) in the domain or application instead' was violated (1 times):
Field <com.acme.shop.adapter.persistence.OrderTable.resource> has type <com.acme.shop.adapter.rest.OrderResource> in (OrderTable.java:0)
```

`cycles`:

```
Architecture Violation [Priority: MEDIUM] - Rule 'slices matching 'com.acme.shop.(*)..' should be free of cycles, because packages in a cycle can only be understood and changed together; move the class that closes the cycle, or let one side depend on an interface it owns instead of the other side's class' was violated (1 times):
Cycle detected: Slice a -> 
                Slice b -> 
                Slice a
  1. Dependencies of Slice a
    - Field <com.acme.shop.a.A.b> has type <com.acme.shop.b.B> in (A.java:0)
  2. Dependencies of Slice b
    - Field <com.acme.shop.b.B.a> has type <com.acme.shop.a.A> in (B.java:0)
```

`coding` (`noStandardStreams()`):

```
Architecture Violation [Priority: MEDIUM] - Rule 'no classes that reside in a package 'com.acme.shop..' should access standard streams, because output belongs in a logger, which can be configured and routed; log instead, and pass exceptions to the logger instead of calling printStackTrace()' was violated (1 times):
Method <com.acme.shop.Printing.run()> gets field <java.lang.System.out> in (Printing.java:3)
```

`naming`:

```
Architecture Violation [Priority: MEDIUM] - Rule 'classes that reside in a package 'com.acme.shop..' and have simple name ending with 'Controller' should reside in a package 'com.acme.shop.web..', because the name promises a role that lives in that package; move the class there, or rename it if it has another role' was violated (1 times):
Class <com.acme.shop.service.OrderController> does not reside in a package 'com.acme.shop.web..' in (OrderController.java:0)
```

`test-presence`:

```
Architecture Violation [Priority: MEDIUM] - Rule 'classes that reside in a package 'com.acme.shop..' and have simple name ending with 'UseCase' and are top level classes should have a test class named <Name>Test, because a missing test is easy to overlook in review; add one named after the class' was violated (1 times):
CancelOrderUseCase has no CancelOrderUseCaseTest
```

`spring` (`controllersDoNotAccessRepositories()`):

```
Architecture Violation [Priority: MEDIUM] - Rule 'no classes that reside in a package 'com.acme.shop..' and annotated with @Controller or annotated with @RestController should depend on classes that are annotated with @Repository or should depend on classes that are assignable to org.springframework.data.repository.Repository, because controllers go through a service, which owns the transaction and the business rules' was violated (2 times):
Field <com.acme.shop.web.CustomerController.customers> has type <com.acme.shop.persistence.CustomerRepository> in (CustomerController.java:0)
Field <com.acme.shop.web.OrderController.orders> has type <com.acme.shop.persistence.OrderRepository> in (OrderController.java:0)
```

Konsist rules report the rule id, the number of violations and each declaration with its file and position
(`kotlin-immutability`):

```
Assert 'kotlin-immutability' was violated (1 time). Invalid declarations:
└── Property items file:///…/src/main/kotlin/com/acme/shop/domain/Cart.kt:4:5
```
