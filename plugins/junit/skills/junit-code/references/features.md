# JUnit features by version

"Since" is the first minor version that has the feature in its last patch. `tests/junit/VerifyFeatures.main.kts` in the repository
of this plugin checks it against the published artifacts. If a feature is not listed, read `@since` in its Javadoc.

## Writing tests

| Feature | Since | Before that |
|---|---|---|
| `@TempDir` | 5.4 | Create and delete the directory yourself |
| `@TestMethodOrder` | 5.4 | No order |
| `@DisplayNameGeneration` | 5.4 | `@DisplayName` on each test |
| `@Timeout` | 5.5 | `assertTimeout` |
| `@EnabledForJreRange` | 5.6 | `@EnabledOnJre` with all versions |
| `@EnabledIf` with a method | 5.7 | `assumeTrue` at the start of the test |
| `@Isolated` | 5.7 | `@ResourceLock` |
| `assertInstanceOf`, `assertThrowsExactly` | 5.8 | `assertTrue(x instanceof T)`, `assertThrows` and a check of the class |
| `@TestClassOrder` | 5.8 | No order |
| `@TempDir(cleanup = ...)` | 5.9 | Always deleted |
| `@RepeatedTest(failureThreshold = ...)` | 5.10 | All repetitions run |
| `TempDirFactory` | 5.10 | Own extension |
| `@AutoClose` | 5.11 | `@AfterEach` |
| `@DefaultLocale`, `@DefaultTimeZone` | 6.1 | JUnit Pioneer, or set and restore it yourself |
| `@SetSystemProperty` | 6.1 | JUnit Pioneer, or set and restore it yourself |
| `TempDirDeletionStrategy` | 6.1 | A file that cannot be deleted fails the test |

## Parameterized and dynamic tests

| Feature | Since | Before that |
|---|---|---|
| `@NullSource`, `@EmptySource`, `@NullAndEmptySource` | 5.4 | `@MethodSource` |
| `@CsvSource(textBlock = ...)` | 5.8 | An array of strings |
| `@CsvSource(useHeadersInDisplayName = true)` | 5.8 | `name` in `@ParameterizedTest` |
| `Named.of(name, value)` | 5.8 | A useful `toString()` |
| `MATCH_NONE` in `@EnumSource` | 5.9 | `EXCLUDE` with names |
| `@FieldSource` | 5.11 | `@MethodSource` |
| `Arguments.argumentSet(name, ...)` | 5.11 | `Arguments.of`, and `Named` for one argument |
| Several sources of the same type on one test | 5.11 | One `@MethodSource` that joins them |
| `allowZeroInvocations` | 5.12 | No arguments is always an error |
| `argumentCountValidation` | 5.12 | Extra arguments are ignored |
| `@ParameterizedClass` | 5.13 | `@ParameterizedTest` on each method |
| `@ClassTemplate` | 5.13 | Own `TestTemplateInvocationContextProvider` |
| `Arguments.argumentsFrom(list)` | 6.1 | `Arguments.of(list.toArray())` |
| `dynamicTest(configuration -> ...)` | 6.1 | `dynamicTest(name, executable)` |

## Extensions

| Feature | Since | Before that |
|---|---|---|
| `TestWatcher` | 5.4 | `AfterTestExecutionCallback` |
| `InvocationInterceptor` | 5.5 | Callbacks before and after |
| `TypeBasedParameterResolver` | 5.6 | `ParameterResolver` |
| `@ExtendWith` on fields and parameters | 5.8 | On the class or method, or `@RegisterExtension` |
| `AssertionFailureBuilder` | 5.9 | `new AssertionFailedError(...)` |
| `Store.computeIfAbsent` | 6.0 | `Store.getOrComputeIfAbsent`, deprecated from 6.0 |

## Kotlin

Functions from the package `org.junit.jupiter.api`, not from `Assertions`. See [kotlin.md](kotlin.md) for examples and traps.

| Feature | Since | Before that |
|---|---|---|
| `assertDoesNotThrow { ... }`, returns the result | 5.5 | Call the code directly |
| `assertInstanceOf<T>(value)`, with smart cast | 5.11 | `assertInstanceOf(T::class.java, value)`, returns the value |
| `assertNotNull(value)`, with smart cast | 5.12 | `assertNotNull` from `kotlin.test`, or `value!!` |
| `Sequence` in `@MethodSource` and `@TestFactory` | 5.13 | `List`, or `asStream()` |
| `suspend` test methods | 6.0 | `= runTest { ... }` |
| `assertThrowsExactly<T> { ... }` | 6.1 | `assertThrows<T>` and a check of the class |

## Traps

All of these compile. Tested with each version from 5.4 to 6.1, if no other version is given:

| Code | What really happens |
|---|---|
| `@Test` method that returns a value | **Never runs.** Often in Kotlin, see [kotlin.md](kotlin.md) |
| `private` test method, `static` class with `@Nested`, inner class without `@Nested` | **Never runs** |
| `org.junit.Before`, `@Rule`, `@Ignore` or `@RunWith` next to a Jupiter `@Test` | Ignored. They belong to JUnit 4 |
| `assertNotNull("message", value)`, `assertNotEquals("message", a, b)` | **Always passes.** The message must be last |
| `@TestFactory` that returns an empty stream | Passes without a test. Check that the source is not empty |
| `@BeforeEach` in a class with `@TestFactory` | Runs once for the factory method, **not for each dynamic test** |
| `@Timeout` on a `@TestFactory` | Limits only the factory method. Use `assertTimeout` inside the dynamic test |
| `@CsvSource` with more columns than parameters | The rest is ignored. From 5.12: `junit.jupiter.params.argumentCountValidation=strict` |
| `@Timeout` on a loop that ignores interrupts | Fails only after the loop has ended. From 5.9: `threadMode = SEPARATE_THREAD` |
| `assertTimeoutPreemptively` | Runs in another thread, without its `ThreadLocal` values. **With Spring, changes to the database are committed** |
| `AutoCloseable` argument that several invocations share | Closed after the first one, from 5.8: `autoCloseArguments = false` |
| Two `@TempDir` in one test | The same directory before 5.8 |
| `"yes"` for a `boolean` parameter | `false` before 5.10, then an error |
| `"en_US"` for a `Locale` parameter | Not the locale you expect. From 5.13, write `en-US` |
| `assertThrows` around several statements | Passes when the wrong one throws. Put only one call inside |

From 5.13, JUnit logs a warning for the first two. This setting in `src/test/resources/junit-platform.properties` makes the
build fail instead:

```properties
junit.platform.discovery.issue.severity.critical=warning
```
