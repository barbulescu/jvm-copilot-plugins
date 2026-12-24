# Conversions

Each conversion was tested on the versions in the last column. Java is JDK 25, Kotlin is 2.4.21, Lombok is 1.18.48. Boot
3.5 is Spring Boot 3.5.16 with Jackson 2.21.4, Boot 4.2 is Spring Boot 4.2.1 with Jackson 3.1.9. "Rule" means it follows
from the language and needs no test.

| Find | Write | Behaves differently | Tested on |
|---|---|---|---|
| A JavaBean or a Lombok `@Data` class for JSON | A record | The JSON names stay the same, also for `isActive()`, which becomes `active`. Callers write `name()` instead of `getName()`; SpEL reads both. On Spring Boot 4 (Jackson 3), a class writes its properties in alphabetical order and a record in the order of its components: `{"active":true,"name":"a","ownerId":"o"}` becomes `{"name":"a","active":true,"ownerId":"o"}` | Boot 3.5, Boot 4.2 |
| A Lombok `@Value` class | A record that copies its collections in the compact constructor | `@Value` keeps the caller's list, as a record without the copy does. Accessor names and `toString()`: the `libraries.md` of the simplify-code skill | Lombok 1.18.48, Java 25 |
| A Lombok `@Builder` with `@Singular` | Keep it, or a record with a copy | Nothing: `@Singular` already copies into a list that refuses `add` | Lombok 1.18.48 |
| A `@ConfigurationProperties` class with setters and initial values, such as `int connect = 30` | A record with `@DefaultValue("30") int connect` | Without `@DefaultValue`, a missing property is `0` or `null`, not the old initial value. A nested record is `null` unless it has `@DefaultValue` | Boot 3.5, Boot 4.2 |
| `Collections.unmodifiableList(list)` in a field | `List.copyOf(list)` | Throws for `null` elements and a `null` list. Later changes to `list` no longer show | Java 25 |
| `@Autowired` on fields | One constructor with final fields. One constructor needs no `@Autowired` | Tests that set the fields call the constructor | Rule |
| `lateinit var` with `@Autowired` in Kotlin | `private val` in the primary constructor | Tests that set the property call the constructor | Rule |
| `var` in a data class, and code that sets it | `val`, and `copy(...)` where the code set it | `copy()` is shallow: a `MutableList` is shared by the original and the copy | Kotlin 2.4 |
| `MutableList` in a public property or parameter | `List`, copied with `toList()` when stored | Callers can no longer add. A cast to `MutableList` still can; `buildList { }` refuses that too | Kotlin 2.4 |
| A Spring Data JDBC entity with setters | A record, or a data class with `val` | `save()` returns a new instance with the id. The original keeps `null`, and saving it again inserts a second row: write `customer = repository.save(customer)` | Boot 3.5, Boot 4.2 |
| A JPA entity with public setters | Methods that change it and keep its rules, a protected no-argument constructor, no setters. Records only for `@Embeddable` | A record as `@Entity` starts and persists, but fails on load: `No default constructor for entity` | Boot 3.5, Boot 4.2 |
| A class with final fields and a no-argument constructor that Jackson fills | A record, or one constructor with all fields | Spring Boot 4 (Jackson 3) keeps the values of the constructor, without an error, where Jackson 2 wrote the JSON values. `spring.jackson.use-jackson2-defaults=true` brings back writing `final` fields, the order of declaration, and `0` for a missing primitive | Boot 3.5, Boot 4.2 |
