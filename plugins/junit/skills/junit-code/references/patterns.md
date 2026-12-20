# JUnit patterns

The comment `// junit: 5.8` at the start of an example is the first version that it works with.

## Parameterized tests

Use them when the **same check** runs with different values. If the test needs an `if` for some of the values, write two tests.

| Source | Use it for |
|---|---|
| `@ValueSource` | One simple parameter |
| `@CsvSource` with a text block | Input and expected result side by side, as a table |
| `@EnumSource` | All constants. A new constant is then tested automatically |
| `@MethodSource`, `@FieldSource` from 5.11 | Objects, lists, anything that is not text |
| `@CsvFileSource` | Many rows that somebody else maintains |
| `@NullAndEmptySource` | Added to `@ValueSource` for text and collections |

```java
// junit: 5.11
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class DiscountTest {
    // The first line is the header. The limit has a row on each side.
    @ParameterizedTest
    @CsvSource(useHeadersInDisplayName = true, textBlock = """
            TOTAL,  DISCOUNT
            99.99,  0
            100.00, 5
            500.00, 10
            """)
    void dependsOnTheTotal(BigDecimal total, int discount) {
        assertEquals(discount, Discount.percentFor(total));
    }

    @ParameterizedTest
    @MethodSource("baskets")
    void addsThePrices(List<BigDecimal> prices, BigDecimal total) {
        assertEquals(total, Discount.total(prices));
    }

    static Stream<Arguments> baskets() {
        return Stream.of(
                argumentSet("empty basket", List.of(), BigDecimal.ZERO),
                argumentSet("two items", List.of(BigDecimal.ONE, BigDecimal.TEN), new BigDecimal("11")));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void rejectsBlankCodes(String code) {
        assertThrows(IllegalArgumentException.class, () -> Discount.forCode(code));
    }
}

class Discount {
    static int percentFor(BigDecimal total) {
        if (total.compareTo(new BigDecimal("500")) >= 0) {
            return 10;
        }
        return total.compareTo(new BigDecimal("100")) >= 0 ? 5 : 0;
    }

    static BigDecimal total(List<BigDecimal> prices) {
        return prices.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static Discount forCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code is blank");
        }
        return new Discount();
    }
}
```

- In CSV, an empty column is `null` and `''` is an empty string.
- The method for `@MethodSource` is `static`, unless the class has `@TestInstance(PER_CLASS)`.
- Write expected values as literals. Do not compute them with the same formula as the code.
- Give the cases names: `argumentSet` from 5.11, `Named` from 5.8, or `name = "{0}"`.
- More than about four parameters, or a `boolean` that decides what is checked, means several tests in one.

**Parameterized classes,** from 5.13, run all tests of a class for each set of values. The values come through the constructor:

```java
// junit: 5.13
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

// Both implementations must fulfill the same contract.
@ParameterizedClass
@MethodSource("implementations")
class CollectionContractTest {
    private final Collection<String> collection;

    CollectionContractTest(Supplier<Collection<String>> factory) {
        this.collection = factory.get();
    }

    static Stream<Named<Supplier<Collection<String>>>> implementations() {
        return Stream.of(Named.of("list", ArrayList::new), Named.of("deque", ArrayDeque::new));
    }

    @Test
    void startsEmpty() {
        assertTrue(collection.isEmpty());
    }

    @Test
    void keepsTheOrder() {
        collection.addAll(List.of("a", "b"));
        assertEquals(List.of("a", "b"), List.copyOf(collection));
    }
}
```

## Test factories

A `@TestFactory` creates tests at runtime. Use it when the cases are not known at compile time or form a tree: one test for
each file in a folder, or for each endpoint in a specification. For a fixed list of values, `@ParameterizedTest` is simpler
and has a lifecycle for each case.

```java
// junit: 5.4
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

class MigrationScriptsTest {
    @TempDir
    static Path folder;

    @TestFactory
    Stream<DynamicNode> scripts() throws IOException {
        Files.write(folder.resolve("V1__create.sql"), List.of("create table t (id int);"));
        List<Path> files;
        try (Stream<Path> found = Files.list(folder)) {
            files = found.sorted().collect(Collectors.toList());
        }
        // Without this, an empty folder passes with no test at all.
        assertFalse(files.isEmpty(), "no scripts in " + folder);

        return files.stream().map(file -> dynamicContainer(file.getFileName().toString(), Stream.of(
                dynamicTest("has a version", () -> assertTrue(file.getFileName().toString().matches("V\\d+__.+\\.sql"))),
                dynamicTest("is not empty", () -> assertTrue(Files.size(file) > 0)))));
    }
}
```

- The method returns a stream, a collection, an array or a single node, and is not `private`.
- **`@BeforeEach` and `@AfterEach` run once for the factory method,** not for each dynamic test. Create fresh objects inside
  the dynamic test.
- `@Timeout` on the method does not limit the dynamic tests.
- JUnit closes the returned stream, but not streams that you use inside, such as `Files.list`.

## Temporary directories

```java
// junit: 5.12
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportTest {
    private final Path folder;

    // From 5.12. Before that, use a field that is not final, or a parameter of the test method.
    ReportTest(@TempDir Path folder) {
        this.folder = folder;
    }

    @Test
    void writesOneLine() throws IOException {
        Path file = folder.resolve("report.txt");

        Files.writeString(file, "total: 3");

        assertEquals("total: 3", Files.readString(file));
    }
}
```

| Topic | Version | Rule |
|---|---|---|
| Field | 5.4 | Not `final`. May be `private` from 5.8 |
| `static` field, or parameter of `@BeforeAll` | 5.4 | **All tests of the class share the directory.** Only for files that no test changes |
| Two directories in one test | 5.8 | Before that, both are the same directory |
| Constructor parameter | 5.12 | Before that, an error |
| Keep the files to look at them | 5.9 | `cleanup = CleanupMode.ON_SUCCESS` keeps them after a failure |
| Deletion fails | 5.4 | Usually a stream that the code did not close, above all on Windows. **Fix the leak,** it may be a real bug |

Let the code under test take a `Path`. Then no test needs `user.dir`, `/tmp` or a file name that is the same for all tests.

## Constructor injection

JUnit creates a new object for each test method, so fields set in the constructor can be `final`. For parameters, JUnit asks
the registered extensions. These work without Spring:

| Parameter | Comes from |
|---|---|
| `TestInfo`, `TestReporter` | JUnit |
| `@TempDir Path` | JUnit, from 5.12 |
| `@Mock Orders` | `MockitoExtension` |
| The values of a `@ParameterizedClass` | JUnit, from 5.13. They come first |
| Your own type | Your own `ParameterResolver` |

```java
// junit: 5.8
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.support.TypeBasedParameterResolver;

class FixedClock extends TypeBasedParameterResolver<Clock> {
    @Override
    public Clock resolveParameter(ParameterContext parameter, ExtensionContext context) {
        return Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC);
    }
}

@ExtendWith(FixedClock.class)
class InvoiceTest {
    private final Clock clock;
    private final String testClass;

    InvoiceTest(Clock clock, TestInfo info) {
        this.clock = clock;
        this.testClass = info.getTestClass().orElseThrow().getSimpleName();
    }

    @Test
    void usesTheGivenTime() {
        assertEquals("2030-01-01T00:00:00Z", clock.instant().toString());
        assertEquals("InvoiceTest", testClass);
    }
}
```

**Exactly one extension may feel responsible for a parameter.** Two lead to "Discovered multiple competing
ParameterResolvers", none to "No ParameterResolver registered". A resolver for a common type, such as `String`, will collide
with others. For Spring, see [spring.md](spring.md).

**Limit:** for plain objects, a field with an initial value is simpler: `private final Orders orders = new InMemoryOrders();`.

## Extensions in place of base classes

A test class has only one superclass, and an `AbstractIntegrationTest` grows until every test starts everything. An extension
does one job, and a test lists the ones it needs.

- `@ExtendWith(X.class)` when it needs no settings, `@RegisterExtension` on a field when it does.
- `static` field: active for the whole class. Other field: for each test.
- Share an expensive resource for the whole run through `context.getRoot().getStore(...)`. JUnit closes it at the end:
  `AutoCloseable` from 5.13, `CloseableResource` before that.
- Combine several annotations in your own one, for example `@DatabaseTest`.

## Nested tests

`@Nested` groups tests by a state: "when the cart is empty". The setup of the outer class runs first, then that of the inner
class. Do not go deeper than two levels, because the reader must collect the setup from all of them.

## Time limits

- `@Timeout` on a class or a method stops tests that hang. For all tests:
  `junit.jupiter.execution.timeout.default=30 s` in `junit-platform.properties`.
- Do not measure performance with it. Build servers are slow at times.
- Wait for a condition, for example with Awaitility, not with `Thread.sleep`.

## Parallel tests

Parallel tests are off by default. Before you switch them on, remove shared state: static fields, system properties, default
locale, fixed ports, fixed file names. Start with classes in parallel and methods one after the other:

```properties
junit.jupiter.execution.parallel.enabled=true
junit.jupiter.execution.parallel.mode.default=same_thread
junit.jupiter.execution.parallel.mode.classes.default=concurrent
```

Mark the rest with `@ResourceLock`, or with `@Isolated` from 5.7.
