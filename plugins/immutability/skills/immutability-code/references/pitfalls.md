# Immutability pitfalls

Each pitfall was tested on the versions in the last column. Java is JDK 25, Kotlin is 2.4.21, Lombok is 1.18.48. Boot 3.5
is Spring Boot 3.5.16 with Jackson 2.21.4 and Hibernate 6.6.53, Boot 4.2 is Spring Boot 4.2.1 with Jackson 3.1.9 and
Hibernate 7.4.18, both on H2.

## Java and Kotlin

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A record or a Lombok `@Value` class with a `List`, `Set` or `Map` component, without a copy | It keeps the caller's list: when the caller adds to it, the record changes too. Callers of the accessor can add to it as well | `List.copyOf` in the compact constructor. With Lombok: `@Builder` with `@Singular`, which copies | Java 25, Lombok 1.18.48 |
| `Collections.unmodifiableList(list)` stored as the copy | It is a view: later changes to `list` show through. Only the view refuses `add` | `List.copyOf(list)` | Java 25 |
| `List.copyOf`, `List.of` or `Collectors.toUnmodifiableList()` with a `null` element, or `List.copyOf(null)` | `NullPointerException`. `List.of("a").contains(null)` throws as well | Reject `null` where the value comes in. `Stream.toList()` keeps `null` elements | Java 25 |
| `Arrays.asList(array)` as a list that cannot change | `set` writes through to the array. Only `add` and `remove` throw | `List.of(array)` | Java 25 |
| An array in a record | `equals` compares the arrays by reference, and `bytes.data()[0] = 9` changes the record | A `List`, or copy the array in the constructor and in the accessor | Java 25 |
| A record with a mutable list as a key of a `HashMap` or `HashSet` | After the list changes, `contains` misses the key that the set still holds | Keys that cannot change: records with copied lists | Java 25 |
| `java.util.Date` or `Calendar` in a record | `meeting.at().setTime(...)` changes the record | `Instant`, `LocalDate`, `LocalDateTime` | Java 25 |
| Trusting `final` in a class | `Field.set` after `setAccessible(true)` changes a `final` field without a warning. The fields of a record refuse: `IllegalAccessException`, `Can not set final` | Records. From Java 26, the change logs a warning ([JEP 500](https://openjdk.org/jeps/500)) | Java 25 |
| A Kotlin `List` taken as immutable | `List` is read-only. `listOf("a", "b")` is a `java.util.Arrays$ArrayList`: after a cast to `MutableList`, `set` changes it. A `List` property that holds the caller's `MutableList` changes when the caller adds to it | `toList()` when you store it. `buildList { }` for a list that refuses changes also after a cast | Kotlin 2.4 |
| `copy()` of a data class | The copy is shallow: it shares lists and other mutable objects with the original | Properties of types that cannot change: `List` copied with `toList()` | Kotlin 2.4 |
| A data class with a private constructor and the validation in a factory | `copy()` is public and skips the factory: `Email.of("a@b").copy(value = "invalid")` works. The compiler warns: `Non-public primary constructor is exposed via the generated 'copy()' method of the 'data' class.` Kotlin 2.4 says the call will become an error in language version 2.5, but Kotlin 2.5.0 still only warns | `@ConsistentCopyVisibility` (Kotlin 2.0.20+): `copy()` gets the visibility of the constructor. Or validate in `init` | Kotlin 2.4, Kotlin 2.5 |

## Spring Boot, Jackson and JPA

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A `List`, `Set` or `Map` in a `@ConfigurationProperties` record | Spring Boot binds an `ArrayList`: any bean can add to it, and every bean that uses the properties sees the change | `List.copyOf` in the compact constructor, and `@DefaultValue` on the list, so that a missing property is an empty list, not `null` | Boot 3.5, Boot 4.2 |
| A nested record in `@ConfigurationProperties` without a property under it | The component is `null` | `@DefaultValue` on the component: an instance with its defaults | Boot 3.5, Boot 4.2 |
| A `@Cacheable` method that returns a mutable object, such as an `ArrayList` | The default cache keeps the object, not a copy: a caller that adds to it changes what every later caller gets | Return values that cannot change: `List.of`, `List.copyOf`, records | Boot 3.5, Boot 4.2 |
| `configure`, `enable` or `registerModule` on the injected `ObjectMapper` | On Spring Boot 3, it is the mapper of Spring MVC too: the change applies to every response of the application | `mapper.copy()`, and change the copy. Jackson 3 (Spring Boot 4) has no such methods: `rebuild()` builds a new mapper | Boot 3.5, Boot 4.2 |
| A class with final fields and one constructor, compiled without `-parameters` | Jackson: `Cannot construct instance of`, `(no Creators, like default constructor, exist)`. `@ConfigurationProperties`: `Failed to bind properties under`, `Unable to create instance for`. Records work | Compile with `-parameters`: `spring-boot-starter-parent` and the [Spring Boot Gradle plugin](https://docs.spring.io/spring-boot/gradle-plugin/reacting.html) set it. Or use records | Boot 3.5, Boot 4.2 |
| A class with final fields and a no-argument constructor, filled by Jackson | Jackson 2 (Spring Boot 3) writes the JSON values into the `final` fields by reflection. Jackson 3 (Spring Boot 4) keeps the values of the constructor, without an error | A record, or one constructor with all fields | Boot 3.5, Boot 4.2 |
| A Kotlin data class with default values, without `jackson-module-kotlin` | Jackson ignores the defaults. Jackson 2 uses `0` for a missing `Int`, so `quantity` is `0`, not `1`, and fails for a missing `List`: `Parameter specified as non-null is null`. Jackson 3 fails for the `Int` and names `FAIL_ON_NULL_FOR_PRIMITIVES` | Add `jackson-module-kotlin`: `com.fasterxml.jackson.module` for Spring Boot 3, `tools.jackson.module` for Spring Boot 4 | Boot 3.5, Boot 4.2 |
| A record or a Kotlin data class as a Spring Data JDBC entity, and the value of `save()` not used | The id is only in the copy that `save()` returns. The original keeps `null`, and saving it again inserts a second row | `customer = repository.save(customer)` | Boot 3.5, Boot 4.2 |
| A record as a JPA `@Entity` | The application starts, and `persist` works. Loading fails: `No default constructor for entity` | A class with a protected no-argument constructor and no setters. Records for `@Embeddable` | Boot 3.5, Boot 4.2 |
| A Hibernate `@Immutable` entity changed in a transaction | The change is dropped without an error. A JPQL `update` runs with the warning `HHH000487` on Hibernate 6.6, and fails on Hibernate 7.4: `The query attempts to update an immutable entity`. `remove` still deletes it | Do not change it. A test that reads it back after the change | Boot 3.5, Boot 4.2 |
