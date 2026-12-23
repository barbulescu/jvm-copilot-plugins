# Gradle 8.14 to 9

Gradle 9 needs **Java 17 to run**, and the Kotlin plugin 2.0.0 or newer. Build scripts in the Kotlin DSL are compiled with
Kotlin 2.2, build scripts in the Groovy DSL with Groovy 4.

## Behaves differently

These come first, because the build stays green.

| Change | What to check |
|---|---|
| **A custom `Test` task without `testClassesDirs` and `classpath` runs no tests.** It says `NO-SOURCE` and the build passes. Gradle 8 ran the tests of `test`, with a deprecation warning | Every `tasks.register<Test>`. Set both from the source set, or use a test suite. Compare the number of tests |
| Archives are reproducible: fixed order, dates of 1980-02-01, **permissions 0644 for files and 0755 for directories** | Scripts that you add to an archive lose their executable bit. The start scripts of the `application` plugin keep it. Fix with `filesMatching("**/*.sh") { permissions { unix("rwxr-xr-x") } }` |
| Test suites use JUnit Jupiter 5.12.2 when no version is given | Give the version |
| Stale outputs outside the build directory are no longer deleted | Tasks that write outside `build` |

## Does not build

| Change | What to do |
|---|---|
| `test` fails when it finds no tests: `the test task did not discover any tests`. Often JUnit 5 tests without `useJUnitPlatform()`, which never ran on Gradle 8 | Add `useJUnitPlatform()`. Then expect failing tests that never ran before |
| JUnit Platform tests fail with `Failed to load JUnit Platform` | `testRuntimeOnly("org.junit.platform:junit-platform-launcher")` |
| `jcenter()` is removed: `Unresolved reference 'jcenter'` | `mavenCentral()` |
| Conventions are removed, for example `archivesBaseName`: `Could not set unknown property` | `base { archivesName = "..." }` |
| `Project.exec` and `Project.javaexec` are removed | `providers.exec`, an `Exec` task, or `ExecOperations` |
| `JavaExec.main` is removed: `Could not set unknown property 'main'` | `mainClass` |
| The Kotlin DSL syntax `"name"()` for tasks is removed | `named("name")` |
| Project directories must exist and be writable | Remove `include` of projects without a directory |

## Sources

- [Upgrading to Gradle 9](https://docs.gradle.org/current/userguide/upgrading_major_version_9.html)

Tested on 8.14.9 and 9.9.4: the custom `Test` task, the archive permissions and their fix, tests without
`useJUnitPlatform()`, the missing launcher, `jcenter()`, `archivesBaseName` and `JavaExec.main`. The other entries come from
the upgrade guide.
