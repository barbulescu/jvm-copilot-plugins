# JUnit 5 to 6

A small step. The packages are the same, and most tests do not change. JUnit 6 removes deprecated code, needs Java 17, and
is stricter in a few places. Platform, Jupiter and Vintage now have one version number.

## Before, on the latest 5.14

1. Upgrade to Java 17 or newer, and Kotlin to 2.2 or newer.
2. Upgrade Surefire and Failsafe to 3.x, see the table in `SKILL.md`.
3. Finish the migration from JUnit 4. The Vintage engine still exists in JUnit 6, but it is deprecated, and so is
   `junit-jupiter-migrationsupport`.
4. Fix all deprecation warnings.
5. **Fix the discovery issues.** From 5.13, JUnit warns about tests that it cannot run, for example `private` ones. To make the
   build fail on them, add this to `src/test/resources/junit-platform.properties`, and keep it:

   ```properties
   junit.platform.discovery.issue.severity.critical=warning
   ```

**With Spring Boot, JUnit 6 comes with version 4.0.** On Spring Boot 3.5, setting `junit-jupiter.version` to 6.1.3 worked in a
test, but Spring Framework 6.2 was not made for it. Upgrade Spring Boot instead.

## Does not compile or start

| Change | What to do |
|---|---|
| **"OutputDirectoryCreator not available; probably due to unaligned versions"**, or a `NoClassDefFoundError` in `org.junit.platform` | Some library brings an old `junit-platform-launcher` 1.x, such as `junit-pioneer` 2.3.0. Import `org.junit:junit-bom` in `dependencyManagement` |
| An invalid value in `junit-platform.properties`, such as `per-class` for `per_class` | Fix it. JUnit 5 only logged a warning and used the default, **so the setting may become active for the first time** |
| `MethodOrderer.Alphanumeric` | `MethodOrderer.MethodName` |
| `lineSeparator` in `@CsvFileSource` | Remove it. It is detected |
| `@EnabledForJreRange(max = JRE.JAVA_11)` fails | The lowest version is now 17. The test can never run: ask the user whether to delete it |
| `junit-platform-runner`, `junit-platform-jfr`, `junit-platform-suite-commons` | Removed. Use `@Suite`. JFR events are now in the launcher |
| `InvocationInterceptor.interceptDynamicTest` with two parameters | Use the one with three |
| `org.junit.jupiter.engine.Constants` | `org.junit.jupiter.api.Constants`, from 6.1 |
| Kotlin: `Store.get(...)` and `getOrComputeIfAbsent(...)` now return a nullable type | For the second, use `computeIfAbsent`. For the first, handle the `null` |
| Kotlin: a `val` that gets its value inside `assertTimeout { ... }` | Use the result: `val x = assertTimeout(limit) { ... }` |

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| Text after a closing quote in `@CsvSource`, such as `'foo'INVALID, bar` | 6.0 | Fails. Before, the whole text including the quotes was the value |
| `ignoreLeadingAndTrailingWhitespace` and `nullValues` also apply to CSV headers | 6.0 | Display names |
| Kotlin: an empty first line in `@CsvSource(useHeadersInDisplayName = true, textBlock = """...""")` | 6.0 | Fails: "exceeds the number of supplied headers". Start the header directly after the quotes |
| `Locale` parameters use language tags | 5.13 | Write `en-US`. `en_US` gives an **empty** locale |
| Display names of parameterized tests: `name = "apple"`, before `name=apple` | 6.0 | Build filters, reports and flaky-test lists that use these names |
| `@TestMethodOrder` also applies to `@Nested` classes | 6.0 | Nested tests that depend on an order. `MethodOrderer.Default` switches it off |
| Order of `@Nested` classes changed | 6.0 | Tests that depend on each other. Better: remove the dependency |
| `junit.jupiter.tempdir.scope` is ignored | 6.0 | Every `@TempDir` is its own directory |
| `Store.getOrComputeIfAbsent`, `CloseableResource` are deprecated | 6.0, 5.13 | In your extensions: `computeIfAbsent`, `AutoCloseable` |

**If your extensions are a published library,** they can support JUnit 5 and 6 together, as long as they use no removed code.
Test against both.

## OpenRewrite

`org.openrewrite.java.testing.junit6.JUnit5to6Migration`, tested with version 3.44.0. It changed the versions, Surefire, the
CSV attribute, the orderer, the property for the temporary directory, and the JUnit Pioneer annotations that are now part of
JUnit. Check these in the diff:

| Result | What to do |
|---|---|
| **Test methods that need an old Java version are deleted,** such as `@EnabledOnJre(JRE.JAVA_11)` | Tell the user. Was this the only test for something? |
| `junit-jupiter-migrationsupport` is removed, but not its uses | Convert the rules first, see [to-5.md](to-5.md) |
| No BOM is added, so versions can be mixed | Import `junit-bom` |
| Malformed CSV and invalid settings stay | See above |
| Nothing changes, and the build passes | The project compiles for a Java version below 17, **or has only Kotlin sources** |
| Kotlin sources do not change. In a project with Java and Kotlin, only the build file does | Fix the compile errors with the table above |
