---
name: immutability-code
description: Write and review immutable types in Java and Kotlin and use them in Spring Boot - records and data classes that copy their collections, lists that cannot change behind the caller's back, @ConfigurationProperties records, values in caches, Jackson with records and Kotlin data classes, Spring Data JDBC and JPA entities - for the project's versions. Knows the pitfalls that let state change silently, each tested on Java 25, Kotlin 2.4 and Spring Boot 3.5 and 4.2 - a record that keeps the caller's list, Collections.unmodifiableList as a view, a Kotlin List that is only read-only, copy() around a private constructor, configuration lists that any bean can change, @Cacheable values changed by a caller, the shared ObjectMapper, Jackson ignoring Kotlin defaults or writing final fields, records as JPA entities, @Immutable entities that drop changes. Use when writing or reviewing values, DTOs, configuration, entities or collections. To make existing code immutable step by step, use immutability-refactor.
---

# Immutable types in Java, Kotlin and Spring

**`final`, `val`, records and data classes stop reassignment, not change.** A record keeps the list it was given: the
caller can still add to it, and so can every caller of the accessor. Spring Boot binds a configuration list as an
`ArrayList`, and a cache hands the same object to every caller. Look for collections that come in or go out without a
copy first, with `references/pitfalls.md`.

## Rules

- **Model values as records (Java 16+) or data classes with `val` (Kotlin).** Setters are for JPA entities only.
- **Copy each collection that comes in:** `List.copyOf` in the compact constructor (Java 10+), `toList()` in Kotlin.
  Then return it without another copy.
- **Validate in the constructor:** the compact constructor, or `init` in Kotlin. A copy goes through it too.
- **Change by copy:** a `withX` method that returns a new record, `copy(...)` in Kotlin.
- **No arrays, `Date` or `Calendar` in values.** Use `List`, `Instant`, `LocalDate`.
- **Beans keep no state that changes:** final fields from one constructor, `private val` in Kotlin, no field injection.
- **Configuration is a `@ConfigurationProperties` record or data class,** with its lists copied.
- **Never change what you got from a cache, a configuration bean or another bean.** Return immutable values from
  `@Cacheable` methods.

## 1. Find the versions

| What | Where |
|---|---|
| Java version | `maven.compiler.release`, `<release>`, `java.version` with the Spring Boot parent; `options.release` or the toolchain in Gradle |
| Kotlin version | `kotlin.version`, or the version of the Kotlin Gradle plugin |
| Spring Boot version, and with it Jackson and Hibernate | The parent POM, the Spring Boot plugin, or the BOM |
| Lombok | The `lombok` dependency; `@Value`, `@Data`, `@Builder` in the code |

| Spring Boot | Jackson | Hibernate |
|---|---|---|
| 3.5 | 2 | 6.6 |
| 4.0 | 3 | 7.2 |
| 4.1 | 3 | 7.4 |
| 4.2 | 3 | 7.4 |

Features by version:

| Feature | Version | Before that |
|---|---|---|
| `List.of`, `Set.of`, `Map.of` | Java 9 | `Collections.unmodifiableList(Arrays.asList(...))` |
| `List.copyOf`, `Set.copyOf`, `Map.copyOf`, `Collectors.toUnmodifiableList()` | Java 10 | `Collections.unmodifiableList(new ArrayList<>(list))` |
| Records, `Stream.toList()` | Java 16 | A final class with final fields, `equals` and `hashCode`; `Collectors.toList()` |
| A warning when deep reflection changes a `final` field ([JEP 500](https://openjdk.org/jeps/500)) | Java 26 | No warning |
| `buildList`, `buildSet`, `buildMap` | Kotlin 1.6 | `mutableListOf`, then `toList()` |
| `@ConsistentCopyVisibility` | Kotlin 2.0.20 | `copy()` is public, also with a private constructor |
| An immutable `ObjectMapper`: changes only through `rebuild()` | Jackson 3.0 (Spring Boot 4.0) | `configure` and `enable` change the mapper that the whole application shares |
| Jackson leaves `final` fields alone, and fails for a missing primitive | Jackson 3.0 (Spring Boot 4.0) | Jackson 2 writes `final` fields by reflection, and uses `0` |

## 2. Choose the form

| What | Java | Kotlin |
|---|---|---|
| A value, a DTO, a request or a response | A record with copied collections | A data class with `val` and `List` |
| A value with rules | A record that validates in the compact constructor | A data class with a private constructor, `@ConsistentCopyVisibility`, `init` and a factory |
| Configuration | A `@ConfigurationProperties` record with `@DefaultValue` | A `@ConfigurationProperties` data class with default values |
| A Spring Data JDBC entity | A record. Use the value that `save()` returns | A data class with `val`. Use the value that `save()` returns |
| A JPA entity | A class with a protected no-argument constructor, no setters, and methods that keep its rules. Records for `@Embeddable` | A class, not a data class |
| A list that nobody may change, also after a cast | `List.copyOf`, `Stream.toList()` | `buildList { }` |
| A Spring bean | Final fields, one constructor | `private val` in the primary constructor |

With Lombok, `@Value` makes the class and its fields final, but keeps the caller's list. `@Builder` with `@Singular`
copies into an unmodifiable list.

`references/patterns.md` has complete examples in Java and Kotlin, with their tests.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the code for each one and report which apply. Each one was tested on the versions
in the last column.

## 4. Verify

- For each value: a test that changes the list it was built from, and checks that the value stays the same, and that
  `add` on the accessor throws.
- For configuration: a test that the bound list refuses `add`, and that missing properties get their defaults.
- After a class became a record: run the tests of the JSON, also the order of the properties, and of the database, also
  the ids that `save()` returns.

## Report

List the classes you changed, the pitfalls you found, and what you could not check.

## Sources

- [Java: Record classes](https://docs.oracle.com/en/java/javase/25/language/records.html),
  [unmodifiable lists](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/List.html),
  [JEP 500: Prepare to make final mean final](https://openjdk.org/jeps/500)
- [Kotlin: Collections](https://kotlinlang.org/docs/collections-overview.html),
  [data classes](https://kotlinlang.org/docs/data-classes.html)
- [Spring Boot: Externalized configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html),
  [Spring Framework: Caching annotations](https://docs.spring.io/spring-framework/reference/integration/cache/annotations.html),
  [Spring Data: Object mapping](https://docs.spring.io/spring-data/relational/reference/object-mapping.html)
- [Migrating to Jackson 3](https://github.com/FasterXML/jackson/blob/main/jackson3/MIGRATING_TO_JACKSON_3.md),
  [jackson-module-kotlin](https://github.com/FasterXML/jackson-module-kotlin)
- [Hibernate ORM user guide](https://docs.jboss.org/hibernate/orm/7.0/userguide/html_single/Hibernate_User_Guide.html)
- [Lombok: @Value](https://projectlombok.org/features/Value), [@Singular](https://projectlombok.org/features/BuilderSingular)
