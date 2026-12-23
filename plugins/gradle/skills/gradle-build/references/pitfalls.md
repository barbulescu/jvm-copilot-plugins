# Gradle pitfalls

Each entry was tested with real Gradle builds, on the versions in the last column. The test of this skill repeats them.

## Tests that do not run

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| JUnit 5 or 6 tests without `useJUnitPlatform()` | Gradle 8 looks for JUnit 4 tests, finds none, and the build passes, also with a failing test. Gradle 9 fails: `the test task did not discover any tests` | `tasks.withType<Test>().configureEach { useJUnitPlatform() }` | 8.14.9, 9.9.4 |
| No `junit-platform-launcher` in `testRuntimeOnly` | Gradle 9 fails with `Failed to load JUnit Platform`. Gradle 8 uses its own, older launcher, which does not fit JUnit 5.13 or 6: `TestEngine with ID 'junit-jupiter' failed to discover tests` | `testRuntimeOnly("org.junit.platform:junit-platform-launcher")` | 8.14.9, 9.9.4 |
| A custom `Test` task without `testClassesDirs` and `classpath` | Gradle 8 runs the tests of the `test` source set, with a deprecation warning. **Gradle 9 runs no tests, says `NO-SOURCE`, and the build passes** | Set both from the source set, or use a test suite of `jvm-test-suite` | 8.14.9, 9.9.4 |

## The wrong version is used

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| Two paths to the same dependency | Gradle takes the **highest** version: App → b → c → x 2.0 and App → a → x 1.0 gives x 2.0. Maven takes 1.0 for the same graph. A build moved from Maven can change versions | Check with `dependencyInsight`; pin with a `platform()` or a constraint if needed | 9.9.4 |
| `enforcedPlatform()` | Forces the BOM's version on everything, also on dependencies you declared with a newer version | `platform()` | 9.9.4 |
| `io.spring.dependency-management` with a BOM | Pulls versions that come with other libraries down to the BOM, while the versions you declared stay. A module 2.19.0 then runs with `jackson-databind` 2.17.0 | `platform()`, or the BOM version that fits | 9.9.4 |

## Configuration and settings

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| `api(...)` with the `java` plugin | `Unresolved reference 'api'`: only `java-library` has `api` | Apply `java-library` | 9.9.4 |
| `tasks.create` | The task is configured in every build, even for `help` | `tasks.register` | 8.14.9, 9.9.4 |
| `org.gradle.jvmargs=-Xmx1g` | **Replaces all default JVM arguments.** The daemon loses `-XX:MaxMetaspaceSize=384m` and `-XX:+HeapDumpOnOutOfMemoryError`; Metaspace can then grow without a limit | `org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=512m -XX:+HeapDumpOnOutOfMemoryError -Dfile.encoding=UTF-8` | 8.14.9, 9.9.4 |
| The same property in the project's `gradle.properties` and in `~/.gradle/gradle.properties` | The one in `~/.gradle` wins, and `-P` on the command line wins over both. A developer's machine or CI builds differently | Keep project settings in the project; check `~/.gradle` and CI when builds differ | 9.9.4 |
| `project` in a task action (`doLast`) | With the configuration cache, the build fails: `invocation of 'Task.project' at execution time is unsupported` | Read the value into a `val` at configuration time, or declare a task input | 8.14.9, 9.9.4 |
| `val x: String by project` in a subproject for a property of the root project | Gradle 9.6 and newer warn: implicit lookup in parent projects fails in Gradle 10 | `providers.gradleProperty("x")`, or put the value in a convention plugin | 9.9.4 |
