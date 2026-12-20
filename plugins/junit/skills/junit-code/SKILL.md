---
name: junit-code
description: Write, review or refactor JUnit 5 and 6 tests in Java or Kotlin using only what the project's JUnit version supports, with strong design rules (one reason to fail, independent tests, low coupling to the implementation). Covers parameterized tests and classes, dynamic tests with test factories, constructor injection with and without Spring, temporary directories, extensions, nested tests, time limits, tests in Kotlin with coroutines, and tests that silently never run. Use when writing or reviewing tests, when a test passes but should not, or when asking whether a JUnit feature is available. To change the JUnit version or migrate from JUnit 4, use junit-upgrade.
---

# JUnit code

Three rules decide everything here:

1. **The project's JUnit version limits what you may use.** Never use a newer feature, and never raise a version as a side
   effect of another task.
2. **A test is only worth something if it can fail.** See it fail once, for the right reason.
3. **JUnit ignores many mistakes.** A `private` test, a `@Test` that returns a value, an annotation from JUnit 4: the code
   compiles, the build passes, and nothing was checked. Look at the number of tests that ran.

## 1. Find the versions

| Build | Look for |
|---|---|
| Maven | `junit-bom` or `junit-jupiter`, the Spring Boot parent, and the version of `maven-surefire-plugin` |
| Gradle | `junit-bom` or `junit-jupiter`, the version catalog `gradle/libs.versions.toml`, and `useJUnitPlatform()` |

- In a Spring Boot project, Spring Boot sets the version. **Do not add one.** For example, 2.7 has JUnit 5.8, 3.5 has 5.12,
  4.0 has 6.0 and 4.2 has 6.1.
- Find the assertion library (JUnit, AssertJ, Hamcrest, Kotest) and the mock library. **Use what the project uses,** and do
  not add another one.
- `import org.junit.Test` means JUnit 4. Do not mix the two in one class.

State the result in one line, for example: "JUnit 5.12.2 from Spring Boot 3.5.16, AssertJ, Mockito, Surefire 3.5.6."

## 2. Pick features

Read [references/features.md](references/features.md). It lists each feature with the first version that has it, and what to
use before that. **Read the traps at its end** before you write or review a test.

| Topic | Read |
|---|---|
| Parameterized tests, test factories, temporary directories, constructor injection, extensions, time limits | [references/patterns.md](references/patterns.md) |
| Constructor injection and other topics with Spring | [references/spring.md](references/spring.md) |
| **Every test in Kotlin:** functions that never run, smart casts, coroutines, test data | [references/kotlin.md](references/kotlin.md) |
| What to test, names, test data, mocks | [references/design.md](references/design.md) |

Which kind of test?

| Situation | Use |
|---|---|
| One behavior, one example | `@Test` |
| The same check with several values | `@ParameterizedTest` |
| Several checks with the same set of values | `@ParameterizedClass`, from 5.13 |
| The cases are only known at runtime, for example one for each file, or form a tree | `@TestFactory` |
| The same test again, to find a race condition | `@RepeatedTest`. Never to hide an unstable test |

## 3. Verify

1. Run the test with the project's own wrapper: `./mvnw test -Dtest=OrderTest`, `./gradlew test --tests OrderTest`.
2. **Check the number of executed tests,** not only the result of the build.
3. Make the test fail once: change the expected value or the production code, look at the message, and restore it. The message
   must explain the problem without a debugger.
4. Run the whole module. Tests that fail only together share some state.
5. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Tests that never run or cannot fail, see the traps in `features.md`
2. Tests that depend on the order, the time, the locale, the network or other tests
3. Tests that check the implementation, for example mocks that repeat the code
4. Missing cases: limits, empty input, `null`, errors
5. Readability: names, size, hidden test data
6. Older style where a supported feature would be clearly better

Mark suggestions that need a newer version as "after upgrading to JUnit N". Do not mix them with the rest.
