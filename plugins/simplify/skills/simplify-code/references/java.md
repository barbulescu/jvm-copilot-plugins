# Simpler Java

"Since" is the first Java version that compiles the new code; 8 means 8 or older. `tests/simplify/VerifyJava.main.kts` in the
repository of this plugin compiles each new form with `--release` of that version and of the version before. It also runs
each entry of "Behaves differently" on JDK 25, apart from the few that link to the Javadoc.

**"Nothing" means: the same result, the same exceptions, the same order.** All other entries are changes that a test can
see. Keep the old code where it matters.

## Conditions and types

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `if (c) return true; else return false;`, `c ? true : false`, `c == true` | `return c;`, `c` | 8 | Nothing |
| `if (x == null) throw new NullPointerException("x");` | `Objects.requireNonNull(x, "x");` | 8 | Nothing |
| `a == null ? b == null : a.equals(b)` | `Objects.equals(a, b)` | 8 | Nothing |
| `x != null ? x : fallback` | `Objects.requireNonNullElse(x, fallback)` | 9 | Throws `NullPointerException` when `fallback` is `null` too |
| `o instanceof Order && ((Order) o).isOpen()` | `o instanceof Order order && order.isOpen()` | 16 | Nothing |
| A `switch` statement that sets one variable in each case | A `switch` expression: `var label = switch (status) { case OPEN -> "open"; case CLOSED -> "closed"; };` | 14 | Over an enum without `default`: for a constant added later, without compiling this code again, the statement did nothing. The expression throws `IncompatibleClassChangeError` when compiled for 14 to 17, `MatchException` when compiled for 21 or 25. In exchange, the compiler now reports a missing constant |
| A chain of `if (o instanceof A a) ... else if (o instanceof B b) ...` | `switch (o) { case A a -> ...; case B b -> ...; default -> ...; }` | 21 | A `null` value throws `NullPointerException`, unless there is `case null`. The chain went to its `else` |
| A value class with `equals`, `hashCode` and `toString` | `record` | 16 | Accessors are `name()`, not `getName()`: frameworks and templates that look for getters no longer find them. `equals` compares array fields by reference |

## Collections

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `new ArrayList<>(Arrays.asList(a, b))` or `Arrays.asList(a, b)` that nobody changes | `List.of(a, b)` | 9 | Throws for a `null` element, and `contains(null)` throws. The list cannot change |
| A `HashMap` filled with `put` for fixed values | `Map.of(k1, v1, k2, v2)`, `Map.ofEntries(...)` | 9 | The order of iteration is not defined and can change between runs ([Javadoc](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/Map.html#unmodifiable)). No `null` keys or values |
| `Collections.unmodifiableList(new ArrayList<>(list))` | `List.copyOf(list)` | 10 | Throws for a `null` element |
| `collect(Collectors.toList())` | `toList()` | 16 | The list cannot change: `add` throws `UnsupportedOperationException`. `null` elements are still allowed |
| `collect(Collectors.toList())` for a list that nobody changes | `collect(Collectors.toUnmodifiableList())` | 10 | The list cannot change, and a `null` element throws |
| `map.containsKey(k) ? map.get(k) : fallback` | `map.getOrDefault(k, fallback)` | 8 | Nothing |
| `map.get(k) != null ? map.get(k) : fallback` | `map.getOrDefault(k, fallback)` | 8 | Returns `null`, not `fallback`, when the key is there with the value `null` |
| `if (!map.containsKey(k)) map.put(k, new ArrayList<>()); map.get(k).add(v);` | `map.computeIfAbsent(k, key -> new ArrayList<>()).add(v);` | 8 | For a key with the value `null`, the old code threw `NullPointerException`. The new code stores a new list |
| `map.put(k, map.getOrDefault(k, 0) + 1);` | `map.merge(k, 1, Integer::sum);` | 8 | For a key with the value `null`, the old code threw `NullPointerException`. The new code stores 1 |
| A loop with `iterator.remove()` | `list.removeIf(x -> ...)` | 8 | Nothing |
| `for (int i = 0; i < list.size(); i++)` | `for (Item item : list)` | 8 | The loop body can no longer add to the list: that throws `ConcurrentModificationException` |
| `list.get(0)`, `list.get(list.size() - 1)` | `list.getFirst()`, `list.getLast()` | 21 | An empty list throws `NoSuchElementException`, not `IndexOutOfBoundsException` |
| A reversed copy with `Collections.reverse(copy)` | `list.reversed()` | 21 | It is a view: later changes of the list show through. For a copy, write `new ArrayList<>(list.reversed())` |
| `list.toArray(new String[0])` | `list.toArray(String[]::new)` | 11 | Nothing |

## Streams, lambdas and Optional

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `filter(p).findFirst().isPresent()`, `filter(p).count() > 0` | `anyMatch(p)` | 8 | Compared with `count() > 0`, `p` runs only until the first match |
| `x -> x.name()`, `() -> order.name()`, `() -> new Order()` | `Order::name`, `order::name`, `Order::new` | 8 | `order::name` reads `order` when the reference is created: a `null` throws at once, not on the first call |
| An anonymous class with one method | A lambda | 8 | `this` is the outer object, not the anonymous one |
| `opt.isPresent() ? opt.get() : other` | `opt.orElse(other)` | 8 | `other` is computed even when a value is present. For a call with a cost or a side effect, write `opt.orElseGet(() -> ...)` |
| `!opt.isPresent()` | `opt.isEmpty()` | 11 | Nothing |
| `opt.isPresent() ? Stream.of(opt.get()) : Stream.empty()` | `opt.stream()` | 9 | Nothing |
| `if (opt.isPresent()) use(opt.get()); else missing();` | `opt.ifPresentOrElse(this::use, this::missing);` | 9 | Nothing |

## Text and files

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `s.trim().isEmpty()` | `s.isBlank()` | 11 | Other characters count: `"\u2003"`, an em space, is blank, but `trim()` keeps it. `"\u0001"` is not blank, but `trim()` removes it |
| `s.trim()` | `s.strip()` | 11 | The same difference. Neither removes `"\u00A0"`, the no-break space |
| Concatenated lines with `"\n"` | A text block `"""` | 15 | Spaces at the end of each line are removed. With the closing `"""` on its own line, the text ends with `\n` |
| A `StringBuilder` loop that adds separators | `String.join(", ", list)`, `Collectors.joining(", ")` | 8 | Nothing |
| A loop that repeats a text | `"-".repeat(n)` | 11 | Nothing |
| `new String(Files.readAllBytes(path), UTF_8)` | `Files.readString(path)` | 11 | Invalid UTF-8 throws `MalformedInputException`. Before, it became `\uFFFD` |
| `Paths.get(...)` | `Path.of(...)` | 11 | Nothing |
| `Math.max(min, Math.min(max, value))` | `Math.clamp(value, min, max)` | 21 | Throws `IllegalArgumentException` when `min > max`. Before, the result was `min` |

## Resources, errors and threads

| Find | Write | Since | Behaves differently |
|---|---|---|---|
| `try { ... } finally { resource.close(); }` | `try (resource) { ... }` | 9 | When the body and `close()` both throw, the exception of the body comes out, with the other one as suppressed. Before, the exception of `close()` replaced it |
| Two `catch` blocks with the same body | `catch (IOException \| SQLException e)` | 8 | Nothing |
| `executor.shutdown()` at the end | `try (ExecutorService executor = ...) { ... }` | 19 | `close()` waits until all tasks end. `shutdown()` returned at once |
| A `hashCode` written with `31 * ...` | `Objects.hash(a, b)` | 8 | Other hash values. Hash values that are stored or sent elsewhere change |
| `catch (Exception ignored)`, unused lambda parameters | `catch (Exception _)`, `(_, value) -> ...` | 22 | Nothing |

## OpenRewrite

Each recipe applies one pattern. Run it with `dryRun` and read `target/rewrite/rewrite.patch`:

```bash
./mvnw -B org.openrewrite.maven:rewrite-maven-plugin:dryRun \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-migrate-java:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.migrate.util.ListFirstAndLast
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

| Pattern | Recipe | Artifact |
|---|---|---|
| Boolean expressions and returns | `org.openrewrite.staticanalysis.SimplifyBooleanExpression`, `org.openrewrite.staticanalysis.SimplifyBooleanReturn` | `rewrite-static-analysis` |
| `instanceof` with a pattern | `org.openrewrite.staticanalysis.InstanceOfPatternMatch` | `rewrite-static-analysis` |
| Lambdas and method references | `org.openrewrite.staticanalysis.UseLambdaForFunctionalInterface`, `org.openrewrite.staticanalysis.ReplaceLambdaWithMethodReference` | `rewrite-static-analysis` |
| `switch` expressions | `org.openrewrite.java.migrate.lang.SwitchCaseAssignmentsToSwitchExpression`, `org.openrewrite.java.migrate.lang.SwitchCaseReturnsToSwitchExpression` | `rewrite-migrate-java` |
| Text blocks | `org.openrewrite.java.migrate.lang.UseTextBlocks` | `rewrite-migrate-java` |
| `List.of`, `Map.of` | `org.openrewrite.java.migrate.util.UseListOf`, `org.openrewrite.java.migrate.util.UseMapOf` | `rewrite-migrate-java` |
| `Stream.toList()` | `org.openrewrite.java.migrate.util.ReplaceStreamCollectWithToList` | `rewrite-migrate-java` |
| `getFirst()`, `getLast()` | `org.openrewrite.java.migrate.util.ListFirstAndLast` | `rewrite-migrate-java` |
| `_` for unused variables | `org.openrewrite.java.migrate.lang.ReplaceUnusedVariablesWithUnderscore` | `rewrite-migrate-java` |

`ReplaceStreamCollectWithToList` replaces only `Collectors.toUnmodifiableList()` by default. With the option
`convertToList: true`, it also replaces `Collectors.toList()`, and the lists can no longer change. Options need a
`rewrite.yml`. Avoid the large recipes such as `org.openrewrite.java.migrate.UpgradeToJava21` here: they also change APIs
and dependencies, which is an upgrade.
