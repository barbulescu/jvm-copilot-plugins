# JUnit 4 to 5

JUnit 5 is a new framework. The engine for new tests is called Jupiter, and the Vintage engine runs the old ones. Both can
run in the same module, so you can migrate class by class. Go directly to the latest 5.14.x, unless Spring Boot sets another
version.

## Before

1. Upgrade to JUnit 4.13.2. The Vintage engine needs at least 4.12.
2. Upgrade Surefire and Failsafe to the latest 3.x, or add `useJUnitPlatform()` in Gradle.
3. Add `junit-jupiter` **and** `junit-vintage-engine`, both with test scope and the version from `junit-bom`.
4. Run all tests. The old tests now run with the Vintage engine, and the count is the same. Commit.

Spring Boot 2.2 and 2.3 bring the Vintage engine. From 2.4 it is missing, and old tests stop running without a message.

## Silent changes

These compile and pass. Tested on all versions from 5.4 to 6.1:

| Code after the migration | What happens |
|---|---|
| `assertNotNull("message", value)` and `assertNotEquals("message", a, b)` | **Always pass.** The message is last in JUnit 5, so here the message itself is checked |
| `org.junit.Before`, `After`, `BeforeClass` or `AfterClass` next to a Jupiter `@Test` | Never called |
| `org.junit.Ignore` next to a Jupiter `@Test` | The test runs |
| `@Rule` next to a Jupiter `@Test` | Ignored. With `ExpectedException`, **the test passes although no exception is thrown** |
| `@RunWith` next to a Jupiter `@Test` | Ignored. Fields with `@Mock` or `@Autowired` are `null` |
| `org.junit.Test` in a class without the Vintage engine | Never runs, see the Surefire table in `SKILL.md` |
| `@Test` method that returns a value, or is `private` | Never runs. JUnit 4 reported an error. Often in Kotlin: `fun test() = runBlocking { ... }` |
| Inner class without `@Nested`, or a `static` class with it | Never runs as part of the outer class |
| `@Tag("Slow")` in place of `@Category(Slow.class)`, but the build still filters `com.acme.Slow` | **0 tests, build passes.** Change `groups` in Surefire and the filters in Gradle and CI |

After the migration, no file may mix both:

```bash
grep -rlE 'import (static )?org\.junit\.(jupiter|platform)' --include='*.java' --include='*.kt' . \
  | xargs grep -lE 'import (static )?org\.junit\.(Test|Before|After|Ignore|Rule|ClassRule|Assert|Assume|runner|rules)'
```

## Annotations and assertions

| JUnit 4 | JUnit 5 |
|---|---|
| `@Before`, `@After`, `@BeforeClass`, `@AfterClass` | `@BeforeEach`, `@AfterEach`, `@BeforeAll`, `@AfterAll` |
| `@Ignore` | `@Disabled`, with a reason |
| `@Category(Slow.class)` | `@Tag("slow")` |
| `@Test(expected = X.class)` | `assertThrows(X.class, () -> ...)`, with only the failing call inside |
| `@Test(timeout = 500)` | `@Timeout(value = 500, unit = MILLISECONDS)`. Without `threadMode = SEPARATE_THREAD`, it cannot stop a loop that ignores interrupts |
| `@FixMethodOrder` | `@TestMethodOrder`. Better: remove the dependency between the tests |
| `Assert.assertEquals("message", a, b)` | `Assertions.assertEquals(a, b, "message")` |
| `Assert.assertThat` | `MatcherAssert.assertThat` from Hamcrest, or AssertJ if the project uses it |
| `Assume.assumeThat`, `assumeNotNull` | `assumeTrue(condition)` |
| `extends TestCase` (JUnit 3) | `@Test` on each method, `@BeforeEach` in place of `setUp` |

## Rules

| JUnit 4 rule | JUnit 5 |
|---|---|
| `TemporaryFolder` | `@TempDir Path dir`, as a field or a parameter |
| `ExpectedException` | `assertThrows`, then check the returned exception |
| `TestName` | `TestInfo` as a parameter |
| `Timeout` | `@Timeout` on the class |
| `ErrorCollector` | `assertAll` |
| `ExternalResource` | `@BeforeEach` and `@AfterEach`. If several classes use it, an extension |
| `RuleChain` | `@Order` on fields with `@RegisterExtension` |
| `MockitoRule`, `SpringMethodRule` | `@ExtendWith(MockitoExtension.class)`, `@ExtendWith(SpringExtension.class)` |
| Your own `TestRule` | An extension with `BeforeEachCallback` and `AfterEachCallback`, or `InvocationInterceptor` if it must wrap the call |

```java
// junit: 5.8
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;

// Before: class ServerRule extends ExternalResource
class ServerExtension implements BeforeEachCallback, AfterEachCallback {
    private boolean running;

    @Override
    public void beforeEach(ExtensionContext context) {
        running = true;
    }

    @Override
    public void afterEach(ExtensionContext context) {
        running = false;
    }

    boolean isRunning() {
        return running;
    }
}

class ClientTest {
    // As a static field, it can also use BeforeAllCallback, like @ClassRule.
    @RegisterExtension
    final ServerExtension server = new ServerExtension();

    @Test
    void connects() {
        assertTrue(server.isRunning());
    }
}
```

`junit-jupiter-migrationsupport` can run some old rules. It is deprecated in JUnit 6, so use it only for a short time.

## Runners

| JUnit 4 runner | JUnit 5 |
|---|---|
| `MockitoJUnitRunner` | `@ExtendWith(MockitoExtension.class)` from `mockito-junit-jupiter` |
| `SpringRunner`, `SpringJUnit4ClassRunner` | `@ExtendWith(SpringExtension.class)`. Not needed next to `@SpringBootTest` and the slice annotations |
| `Parameterized` | `@ParameterizedClass` from 5.13, otherwise `@ParameterizedTest`. See below |
| `Enclosed` | `@Nested` on inner classes that are not `static`, or simply several classes |
| `Theories` | `@ParameterizedTest`. The number of tests grows, because each value counts |
| `Suite`, `Categories` | Usually not needed: use tags. Otherwise `@Suite` and `@SelectClasses` from `junit-platform-suite` |

## Parameterized classes

From 5.13, the structure can stay as it is. This is the safest way:

```java
// junit: 5.13
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

// Before: @RunWith(Parameterized.class)
@ParameterizedClass(name = "{0} -> {1}")
@MethodSource("data")
class DoublingTest {
    private final int input;
    private final int expected;
    private int factor;

    DoublingTest(int input, int expected) {
        this.input = input;
        this.expected = expected;
    }

    // Before: @Parameters(name = "{0} -> {1}")
    static Stream<Arguments> data() {
        return Stream.of(Arguments.of(1, 2), Arguments.of(2, 4));
    }

    @BeforeEach
    void computeFactor() {
        factor = expected / input;
    }

    @Test
    void doubles() {
        assertEquals(expected, input * factor);
    }
}
```

Before 5.13, each method becomes a `@ParameterizedTest` with the values as parameters. **Then `@BeforeEach` cannot see the
values.** Call the setup from the test.

## OpenRewrite

Tested with `rewrite-testing-frameworks` 3.44.0 on a sample with 21 tests that covers the tables above. Annotations,
assertions with messages, `ExpectedException`, `TemporaryFolder`, `TestName`, `Timeout`, Mockito, `Enclosed`, categories and
JUnit 3 classes were converted correctly.

**In a Spring project, use `SpringBoot2JUnit4to5Migration`.** In a test with Spring Boot 2.7, it converted `SpringRunner`,
`SpringJUnit4ClassRunner`, the Spring rules and `OutputCaptureRule`, and all tests ran. The plain recipe left all of them, and
the project did not compile.

This is left for you:

| Left over | What to do |
|---|---|
| `Suite`, `Theories`, `ErrorCollector` and your own `TestRule` are not converted, **but `junit:junit` is removed, so the project does not compile** | Convert them by hand first, or keep JUnit 4 and the Vintage engine until you have |
| `ExternalResource` gets `ExternalResourceSupport` from `junit-jupiter-migrationsupport`, but the dependency is missing | Write `@BeforeEach` or an extension |
| **`Parameterized` becomes `@ParameterizedTest`, and a method such as `initDoublingTest(...)` sets the fields.** It runs after `@BeforeEach`, which then works with empty fields | Use `@ParameterizedClass`. Check every such class that has a `@BeforeEach` |
| The build file still filters by the name of the category class | See "Silent changes" |
| **Mockito classes get `@MockitoSettings(strictness = Strictness.WARN)`, which is weaker than before.** `MockitoJUnitRunner` fails on unused stubs, now they are only logged | Remove the annotation. `MockitoExtension` alone is strict again. For the old `MockitoJUnitRunner.Silent`, use `LENIENT` |
| Surefire becomes 3.1.2 | Use the latest 3.x |
| Only `junit-jupiter-params` is added, without a BOM | Import `junit-bom`, and depend on `junit-jupiter` |

### Kotlin sources

Tested with Kotlin 2.2 and the same version of the recipe. **It does only a part of the work in Kotlin, and can produce broken code:**

| Code | Result |
|---|---|
| Annotations, assertions with a message | Converted. Some become `@org.junit.jupiter.api.Test`: add the import |
| `ExpectedException` | **The recipe stops with an error and changes no file at all** |
| `TemporaryFolder` | **The result is not valid Kotlin** |
| `Parameterized`, `@Test(expected = ...)` | Not converted |

Exclude the files with rules, and convert them by hand: `-Drewrite.exclusions=**/FolderTest.kt,**/OtherTest.kt`.

By hand, also look at these. The `junit-code` skill explains them in [kotlin.md](../../junit-code/references/kotlin.md):

- `@get:Rule val folder = TemporaryFolder()` becomes `@TempDir lateinit var folder: Path`.
- `@BeforeClass` in a `companion object` becomes `@BeforeAll`. **Keep `@JvmStatic`,** otherwise it is never called.
- A class for `Enclosed` becomes `@Nested inner class`. Without `inner`, it never runs.
- `@Test fun rejects() = assertThrows<X> { ... }` never runs. Write a body in braces.

## After

1. Remove `junit:junit`, `junit-vintage-engine` and `junit-jupiter-migrationsupport`.
2. Check `dependency:tree`: other libraries may still bring `junit:junit`. Then the wrong `@Test` can be imported again.
3. Remove `public` from classes and methods, as a separate commit, if the user wants it.
