# Replace libraries with the JDK

Replace a call when the JDK call is as short, or when the library can then go away completely. A library that stays for
other calls costs nothing extra. "Since" is the Java version, or the Kotlin version in the last section.

The tests in the repository of this plugin run each entry of "Behaves differently" with Guava 33.8.0, Commons Lang 3.22.0
and Commons IO 2.22.0.

**The library methods accept `null`. The JDK methods called on a `null` throw `NullPointerException`.** `StringUtils.trim(null)`
returns `null`, `s.trim()` throws. Keep a `null` check where the value can be `null`. "Nothing" below means: nothing
else.

## Guava

| Library call | JDK | Since | Behaves differently |
|---|---|---|---|
| `Lists.newArrayList()`, `Maps.newHashMap()`, `Sets.newHashSet()` | `new ArrayList<>()`, `new HashMap<>()`, `new HashSet<>()` | 8 | Nothing |
| `Lists.newArrayList(a, b)` | `new ArrayList<>(List.of(a, b))` | 9 | `List.of` throws for a `null` element. Write `new ArrayList<>(Arrays.asList(a, b))` when one can be `null` |
| `ImmutableList.of(a, b)` | `List.of(a, b)` | 9 | Nothing. The type in method signatures changes |
| `ImmutableList.copyOf(list)` | `List.copyOf(list)` | 10 | Nothing |
| `ImmutableSet.of(a, b)` | `Set.of(a, b)` | 9 | `ImmutableSet` keeps the order of insertion. The order of `Set.of` is not defined ([Javadoc](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/Set.html#unmodifiable)) |
| `ImmutableMap.of(k1, v1, k2, v2)` | `Map.of(k1, v1, k2, v2)` | 9 | `ImmutableMap` keeps the order of insertion. The order of `Map.of` is not defined ([Javadoc](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/Map.html#unmodifiable)) |
| `Objects.equal(a, b)`, `Objects.hashCode(a, b)` of Guava | `java.util.Objects.equals(a, b)`, `java.util.Objects.hash(a, b)` | 8 | Nothing, also the same hash values |
| `MoreObjects.firstNonNull(a, b)` | `Objects.requireNonNullElse(a, b)` | 9 | Nothing: both throw when both are `null` |
| `Preconditions.checkNotNull(x, "no order %s", id)` | `Objects.requireNonNull(x, () -> "no order " + id)` | 8 | `requireNonNull(x, "no order %s")` does not fill in `%s`. Write the message out |
| `Joiner.on(", ").join(list)` | `String.join(", ", list)` | 8 | `Joiner` throws for a `null` element. `String.join` writes `null` |
| `Charsets.UTF_8` | `StandardCharsets.UTF_8` | 8 | Nothing |
| `Files.asCharSource(file, UTF_8).read()` | `Files.readString(path)` | 11 | Invalid UTF-8 throws `MalformedInputException`. Guava replaced it with `\uFFFD` |
| `ByteStreams.toByteArray(in)` | `in.readAllBytes()` | 9 | Nothing |
| Guava `Optional`: `absent()`, `fromNullable(x)`, `or(other)`, `transform(f)`, `orNull()` | `Optional.empty()`, `ofNullable(x)`, `orElse(other)`, `map(f)`, `orElse(null)` | 8 | When `f` returns `null`, `transform` throws `NullPointerException` and `map` returns an empty `Optional` |

Recipes: `org.openrewrite.java.migrate.guava.NoGuava` runs all Guava recipes of `rewrite-migrate-java`. Single ones, such as
`org.openrewrite.java.migrate.guava.PreferJavaStringJoin`, are easier to review.

## Apache Commons Lang

| Library call | JDK | Since | Behaves differently |
|---|---|---|---|
| `StringUtils.isEmpty(s)` | `s == null \|\| s.isEmpty()` | 8 | Nothing |
| `StringUtils.isBlank(s)` | `s == null \|\| s.isBlank()` | 11 | Nothing: the same characters count as blank. Checked with a space, a tab, an em space, a no-break space and `\u0001` |
| `StringUtils.defaultString(s)` | `Objects.requireNonNullElse(s, "")` | 9 | Nothing |
| `StringUtils.trim(s)` | `s.trim()` | 8 | Nothing |
| `StringUtils.strip(s)` | `s.strip()` | 11 | Nothing |
| `StringUtils.repeat(s, n)` | `s.repeat(n)` | 11 | Nothing |
| `StringUtils.join(list, ",")` | `String.join(",", list)` | 8 | `StringUtils.join` writes nothing for a `null` element. `String.join` writes `null` |
| `StringUtils.equals(a, b)` | `Objects.equals(a, b)` | 8 | For a `String` and a `StringBuilder` with the same text, `StringUtils.equals` is `true` and `Objects.equals` is `false` |
| `ObjectUtils.defaultIfNull(a, b)`, `ObjectUtils.firstNonNull(a, b)` | `Objects.requireNonNullElse(a, b)` | 9 | Throws `NullPointerException` when both are `null`. `ObjectUtils` returned `null` |
| `Validate.notNull(x, "no order %s", id)` | `Objects.requireNonNull(x, () -> "no order " + id)` | 8 | `requireNonNull(x, "no order %s")` does not fill in `%s`. Write the message out |

## Apache Commons IO

| Library call | JDK | Since | Behaves differently |
|---|---|---|---|
| `IOUtils.toByteArray(in)` | `in.readAllBytes()` | 9 | Nothing |
| `IOUtils.toString(in, UTF_8)` | `new String(in.readAllBytes(), UTF_8)` | 9 | Nothing: both replace invalid UTF-8 with `\uFFFD` |
| `IOUtils.copy(in, out)` | `in.transferTo(out)` | 9 | Nothing. It returns a `long` |
| `FileUtils.readFileToString(file, UTF_8)` | `Files.readString(path)` | 11 | Invalid UTF-8 throws `MalformedInputException`. `FileUtils` replaced it with `\uFFFD` |
| `FileUtils.writeStringToFile(file, s, UTF_8)` | `Files.writeString(path, s)` | 11 | A missing parent directory throws `NoSuchFileException`. `FileUtils` created it |
| `IOUtils.closeQuietly(x)` in `finally` | try-with-resources | 8 | An exception of `close()` now comes out. `closeQuietly` hid it |

## SLF4J

`if (log.isDebugEnabled()) log.debug("total " + total(order));` becomes `log.debug("total {}", total(order));` only when
the argument is cheap: the arguments are still computed when debug is off. For a call with a cost, keep the check, or pass
a supplier with the fluent API of SLF4J 2.0:

```java
// java: 8
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class Totals {
    private static final Logger log = LoggerFactory.getLogger(Totals.class);

    void report(String order) {
        log.atDebug().addArgument(() -> total(order)).log("total {}");
    }

    private long total(String order) {
        return order.length();
    }
}
```

## Lombok

| Lombok | JDK | Since | Behaves differently |
|---|---|---|---|
| `@Value` class | `record` | 16 | Accessors are `name()`, not `getName()`: every caller changes, and frameworks and templates that look for getters no longer find them. `toString()` writes `Point[x=1, y=2]` instead of `Point(x=1, y=2)` ([Lombok](https://projectlombok.org/features/ToString)) |
| `val`, `var` of Lombok | `final var`, `var` | 10 | Nothing |

A class with `@Data` or setters is no record. Recipes: `org.openrewrite.java.migrate.lombok.LombokValueToRecord` (option
`useExactToString` keeps the format of `toString()`) and `org.openrewrite.java.migrate.lombok.LombokValToFinalVar`.

## In Kotlin

| Library call | Kotlin | Since | Behaves differently |
|---|---|---|---|
| `StringUtils.isBlank(s)` | `s.isNullOrBlank()` | 1.4 | Kotlin also counts the no-break space `\u00A0` as blank. Java and Commons Lang do not |
| `StringUtils.isEmpty(s)` | `s.isNullOrEmpty()` | 1.4 | Nothing |
| `ImmutableList.of(a, b)` | `listOf(a, b)` | 1.4 | `listOf` is read-only, not immutable: after a cast to `MutableList`, `set` works. `ImmutableList` throws |
| `Lists.newArrayList(a, b)` | `mutableListOf(a, b)` | 1.4 | Nothing |
| `FileUtils.readFileToString(file, UTF_8)` | `file.readText()` | 1.4 | Nothing: both replace invalid UTF-8 with `\uFFFD` |
| `Files.readString(path)` of Java | `path.readText()` | 1.5 | Invalid UTF-8 becomes `\uFFFD`. `Files.readString` threw |
| `FileUtils.writeStringToFile(file, s, UTF_8)` | `file.writeText(s)` | 1.4 | A missing parent directory throws `FileNotFoundException`. `FileUtils` created it |
| `FileUtils.deleteDirectory(dir)` | `dir.deleteRecursively()` | 1.4 | Returns `false` when it fails, and may have deleted a part. `FileUtils` threw ([KDoc](https://kotlinlang.org/api/core/kotlin-stdlib/kotlin.io/delete-recursively.html)) |
