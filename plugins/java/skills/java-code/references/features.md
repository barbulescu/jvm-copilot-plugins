# Java features by version

"Since" is the first version where the feature works **without** preview flags. Versions 8 to 25 were checked by
compiling each entry against every release (`tests/java/VerifyFeatures.main.kts`). Versions 26 to 28 come from the OpenJDK release
notes. Java 28 is early access until its planned release in March 2027, so its entries may still change.

LTS versions: 8, 11, 17, 21, 25.

## Language

| Feature | Since | Before that |
|---|---|---|
| Lambdas, method references, default methods | 8 | |
| Private interface methods | 9 | Package-private helper class |
| `try (resource)` with an effectively final variable | 9 | Declare a new variable in the `try` |
| `<>` with anonymous classes | 9 | Write the type argument |
| `var` for local variables | 10 | Explicit type |
| `var` for lambda parameters | 11 | Explicit type |
| `switch` expressions, `->`, `yield` | 14 | `switch` statement, or a method with `return` per case |
| Text blocks `"""` | 15 | Concatenation or a resource file |
| Records | 16 | Final class with final fields, `equals` and `hashCode` |
| `instanceof` with a pattern | 16 | Cast after the check |
| Static members in inner classes | 16 | Static nested class |
| Sealed classes and interfaces | 17 | Package-private constructor, or an enum |
| Patterns in `switch`, `case null`, `when` | 21 | Interface method, or an `instanceof` chain |
| Record patterns | 21 | Call the accessors |
| Unnamed variables and patterns `_` | 22 | A name such as `ignored` |
| Statements before `super(...)` or `this(...)` | 25 | Static helper method or factory method |
| `import module java.base;` | 25 | Normal imports |
| Compact source files with instance `main` | 25 | Class with `public static void main`; keep that for applications |

## Collections, streams and Optional

| API | Since | Before that |
|---|---|---|
| `List.of`, `Set.of`, `Map.of`, `Map.ofEntries` | 9 | `Collections.unmodifiableList(new ArrayList<>(...))` |
| `Stream.takeWhile`, `dropWhile`, `ofNullable`, three-argument `iterate` | 9 | Loop |
| `Optional.ifPresentOrElse`, `or`, `stream` | 9 | `isPresent()` check |
| `Objects.requireNonNullElse` | 9 | Conditional expression |
| `List.copyOf`, `Set.copyOf`, `Map.copyOf` | 10 | `Collections.unmodifiable...` around a copy |
| `Collectors.toUnmodifiableList`, `...Set`, `...Map` | 10 | `Collectors.collectingAndThen` |
| `Optional.orElseThrow()` | 10 | `orElseThrow(supplier)` |
| `Optional.isEmpty`, `Predicate.not`, `toArray(String[]::new)` on collections | 11 | Negation; `toArray(new String[0])` |
| `Collectors.teeing` | 12 | Two passes, or a loop |
| `Stream.toList`, `Stream.mapMulti` | 16 | `collect(Collectors.toList())`; `flatMap` |
| `Map.Entry.copyOf` | 17 | `new SimpleImmutableEntry<>(entry)` |
| `HashMap.newHashMap(expectedSize)` | 19 | Constructor with a capacity, which is not the number of entries |
| `getFirst`, `getLast`, `reversed` on `List`, `Deque`, `LinkedHashSet`, ... | 21 | `get(0)`, `get(size() - 1)` |
| `Stream.gather` with `Gatherers` | 24 | Loop or custom collector |
| `Comparator.min(a, b)`, `max(a, b)` | 26 | `compare` with a conditional expression |

## Text, numbers and time

| API | Since | Before that |
|---|---|---|
| `String.isBlank`, `strip`, `lines`, `repeat` | 11 | `trim().isEmpty()`, manual code |
| `String.indent`, `transform`; compact number format | 12 | Manual code |
| `String.formatted`, `stripIndent` | 15 | `String.format` |
| `HexFormat`, `InstantSource`, `RandomGenerator` | 17 | Manual hex code, `Clock`, `Random` |
| `Math.ceilDiv` | 18 | Manual calculation |
| `Locale.of` | 19 | `new Locale(...)`, deprecated since 19 |
| `Math.clamp`, `StringBuilder.repeat`, `String.splitWithDelimiters`, `indexOf` with a range | 21 | `Math.max(min, Math.min(...))`, manual code |
| `ListFormat` | 22 | `String.join`, without locale support |
| `Instant.until(Instant)` | 23 | `Duration.between` |
| `UUID.ofEpochMillis` (UUIDv7) | 26 | Library |

## Files, network and processes

| API | Since | Before that |
|---|---|---|
| `InputStream.readAllBytes`, `transferTo` | 9 | Loop with a buffer |
| `ProcessHandle`, `StackWalker`, `Cleaner`, `VarHandle`, `ObjectInputFilter` | 9 | |
| `Files.readString`, `writeString`, `Path.of` | 11 | `new String(Files.readAllBytes(path), UTF_8)`, `Paths.get` |
| `java.net.http.HttpClient` | 11 | `HttpURLConnection` or the project's HTTP library |
| `Files.mismatch` | 12 | Compare manually |
| `URL.of(uri, handler)` | 20 | `URI.create(text).toURL()`, good on every version |
| `HttpClient.close()` | 21 | Share one client for the application's lifetime |
| Foreign function and memory API | 22 | JNI or JNA |
| `Reader.of(CharSequence)`, `Process.waitFor(Duration)`, class-file API | 24 | `StringReader`, `waitFor(long, TimeUnit)`, ASM |
| `Process.close()`; HTTP/3 in `HttpClient` | 26 | Close the streams and destroy the process |

## Concurrency

| API | Since | Before that |
|---|---|---|
| `CompletableFuture.orTimeout`, `completeOnTimeout` | 9 | `ScheduledExecutorService` |
| `ExecutorService.close()`, `Future.resultNow` | 19 | `shutdown` and `awaitTermination` |
| Virtual threads | 21 | Bounded thread pool |
| `ScopedValue` | 25 | `ThreadLocal` with `remove()` in `finally` |
| `StructuredTaskScope` | 28 | `ExecutorService` in `try`; before 19 with `shutdown` in `finally` |

**Virtual threads** help when many tasks wait for I/O. They do not speed up calculations.

- Do not pool them. Create one per task with `Executors.newVirtualThreadPerTaskExecutor()`.
- A thread pool also limited how many calls ran at once. Replace that limit with a `Semaphore`.
- Do not cache expensive objects in a `ThreadLocal`: each task gets a new thread, so nothing is reused.
- **On 21 to 23**, blocking inside `synchronized` also blocks the carrier thread and can stall the application. Use
  `ReentrantLock` around slow calls and check the JDBC driver and other libraries. Java 24 fixed this; calls through
  native code still block.

## Preview and incubator

Do not use these in production code unless the build already enables them.

| Feature | Status |
|---|---|
| Primitive types in patterns | Preview in 23 to 27 |
| Structured concurrency | Incubator in 19 and 20, preview in 21 to 27, final in 28. The API changed a lot: `ShutdownOnFailure` and `new StructuredTaskScope()` from 21 to 24 no longer exist |
| Stable values, renamed lazy constants in 26 | Preview in 25 to 28 |
| PEM encoding of keys and certificates | Preview in 25 to 27, final in 28 |
| Value objects | Preview in 28 |
| JSON API | Incubator in 28 |
| Vector API | Incubator in 16 to 28 |
| String templates | **Withdrawn.** Preview in 21 and 22 only, removed in 23. Never use |

## Traps

| Code | What happens |
|---|---|
| Replacing `collect(Collectors.toList())` with `toList()` | The new list is unmodifiable. Later `add` or `sort` calls throw |
| Replacing it with `Collectors.toUnmodifiableList()` | Also throws if an element is `null`; `toList()` allows `null` |
| `List.of("a").contains(null)` | Throws `NullPointerException` |
| `Map.of` in logic or tests that depend on the order | The order is not defined and can change between runs. Use `LinkedHashMap` |
| Record with an array field | `equals` compares the array reference, so equal content is not equal. Use a `List` |
| Record with a list field | The list can still change. Copy it with `List.copyOf` in the compact constructor |
| Record as a JPA entity | Not possible: entities need a no-argument constructor and mutable fields. Use records for DTOs and projections |
| `synchronized` or `==` on `Integer`, `Optional`, `LocalDate` and similar | Already unreliable. It gets worse when they become value classes (preview in 28) |
| `getBytes()`, `new FileReader(file)` without a charset | Depends on the machine before 18, UTF-8 from 18. Always name the charset |
| Localized date formats in tests or machine-readable data | The text changes between Java versions. Use ISO formats, or a pattern with a locale |
| `new Integer(1)`, `finalize`, `Thread.stop` | Deprecated for removal or already removed. Use `valueOf`, try-with-resources or `Cleaner`, and interruption |

## Sources

- Features per release: `https://openjdk.org/projects/jdk/<version>/`
- Release notes: `https://www.oracle.com/java/technologies/javase/<version>-relnote-issues.html`
- Java 28: <https://jdk.java.net/28/release-notes>
- Virtual threads: [JEP 444](https://openjdk.org/jeps/444), [JEP 491](https://openjdk.org/jeps/491)
