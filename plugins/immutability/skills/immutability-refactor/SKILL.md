---
name: immutability-refactor
description: Make existing Java and Kotlin code immutable step by step, without changing what it does - JavaBeans and Lombok @Data and @Value classes to records, setter-based @ConfigurationProperties to records and data classes, field injection to constructor injection, var to val, mutable collections in signatures to copied lists, Spring Data JDBC entities with setters to records, and JPA entities without setters. Lists for each conversion what to search for and what then behaves differently - the order of JSON properties on Jackson 3, defaults that move to @DefaultValue, the id that only the copy from save() has, lists that throw on add or on null, final fields that Jackson 3 no longer writes - each tested on Java 25, Kotlin 2.4 and Spring Boot 3.5 and 4.2. Use when asked to make classes immutable, remove setters, convert classes to records or data classes, or find shared mutable state. To write new immutable code, use immutability-code.
---

# Make existing code immutable

Three rules decide everything here:

1. **The behavior stays the same.** Each conversion in `references/conversions.md` lists what behaves differently
   afterwards. If the code depends on it, keep the old code, or write the difference out and tell the user.
2. **The project's versions limit the conversions.** Records need Java 16, `List.copyOf` Java 10, and
   `@ConsistentCopyVisibility` Kotlin 2.0.20. Never raise a version as a side effect.
3. **One kind of change per commit,** with the tests run before and after.

## 1. Find the versions

As in step 1 of the immutability-code skill: Java, Kotlin, Spring Boot, and with it Jackson 2 or 3, and Lombok. State the
result in one line, for example "Java 21, Kotlin 2.2, Spring Boot 3.5 with Jackson 2, from `pom.xml`".

## 2. Find the candidates

```bash
grep -rnE "@Data( |$)|@Setter( |$|\()|@Autowired *$|@Autowired +(private|protected|lateinit)|lateinit var|void set[A-Z]|Collections\.unmodifiable|Arrays\.asList|java\.util\.Date|java\.util\.Calendar|MutableList<|(^|[ (,])var [a-z][A-Za-z0-9_]*:" --include='*.java' --include='*.kt' src
```

The search finds candidates, not proof: a setter can be needed by JPA or by a framework that binds forms, and
`@Autowired` on a line of its own also marks a constructor. Read the callers before you change a class.

## 3. Work in this order

1. **Values, DTOs, requests and responses:** records or data classes. No framework stands in the way, except Jackson.
2. **Configuration:** `@ConfigurationProperties` classes with setters to records or data classes.
3. **Beans:** field injection to one constructor with final fields.
4. **Collections in signatures:** `List` instead of `MutableList` or `ArrayList`, copied when stored.
5. **Entities:** Spring Data JDBC entities to records or data classes; JPA entities without setters, but no records.

For each step, read the rows of `references/conversions.md` that apply, and write the new code as the immutability-code
skill shows.

## 4. Before the upgrade to Spring Boot 4

Jackson 3 no longer writes `final` fields, sorts the properties of a class alphabetically, and fails for a missing
primitive. Search for classes with final fields and a no-argument constructor that Jackson fills, and convert them first.
`spring.jackson.use-jackson2-defaults=true` brings back the Jackson 2 behavior while you convert; remove it afterwards.

## 5. Verify

1. Run all tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. Search the whole repository for each setter and getter you removed, also in templates, resources and configuration.
3. Compare the JSON of each converted class before and after, also the order of the properties.
4. Report what you ran and the result. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. State that is shared and changed: configuration lists, cached values, the shared `ObjectMapper`, fields of beans
2. Values that keep the caller's collection, or return their own to be changed
3. Setters and `var` that only exist because of habit
4. Conversions that need a newer version: mark them "after upgrading to Java N" or "Kotlin N"
