---
name: gradle-build
description: Write, review and fix Gradle builds in the Kotlin or Groovy DSL (settings, build scripts, version catalog, convention plugins in build-logic, gradle.properties, the Gradle Wrapper) with the practices the project's Gradle version supports, from 7.6 to 9.9. Uses the lazy task API, toolchains, the configuration cache and the build cache, and knows the pitfalls that pass silently, each tested with real Gradle builds - JUnit tests that never run, custom Test tasks that stop running tests, highest-version conflict resolution, BOMs that downgrade, JVM arguments that drop the defaults. Sets up and upgrades the wrapper with a checksum. Use when writing or reviewing build.gradle(.kts) or settings.gradle(.kts), structuring a multi-project build, setting up Gradle for CI, or when a Gradle build passes or fails unexpectedly. To change the Gradle version itself, use gradle-upgrade.
---

# Gradle build

The worst Gradle mistakes do not fail the build. On Gradle 8, JUnit 5 tests without `useJUnitPlatform()` never run and the
build passes; on Gradle 9, a custom `Test` task can stop running tests without a warning. Look for them on purpose, with
`references/pitfalls.md`.

## Rules

- **Run every build through `./gradlew`,** in CI and locally.
- **Shared build logic lives in convention plugins** in an included build, `build-logic`. Not in `allprojects` or
  `subprojects`, and not copied between build files.
- **Versions live in `gradle/libs.versions.toml`.** Repositories are declared once, in `settings.gradle.kts`.
- **Use the lazy API:** `tasks.register`, `named`, `configureEach`, `providers.gradleProperty`. No `tasks.create`, and no
  Kotlin DSL delegates such as `by tasks.registering` or `by project`, which Gradle 10 removes.
- **The build works with the configuration cache.** Gradle 10 turns it on by default.
- Never make a build pass by skipping or ignoring tests, or by removing a check. Find out why it fails.
- Change only the build in a build change. Code and version upgrades get their own commits.

## 1. Find the setup

| What | Where |
|---|---|
| Gradle version | `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties` |
| Java that runs Gradle | `JAVA_HOME`, the CI image, `org.gradle.java.home` in `gradle.properties` |
| Java version of the code | `java { toolchain { ... } }`, or `sourceCompatibility` and `options.release` in older builds |
| DSL | `.gradle.kts` is Kotlin, `.gradle` is Groovy. Keep the DSL of the project unless asked to change it |
| Build logic | `build-logic` or `buildSrc`, `allprojects` and `subprojects` blocks in the root build file |
| Versions | `gradle/libs.versions.toml`, `extra` or `ext` properties, versions in build files |
| Settings | `gradle.properties` in the project, and in `~/.gradle`, which wins. Ask before you read `~/.gradle/gradle.properties`: it can hold passwords |

Gradle versions in December 2026:

| Gradle | Runs on Java | Status |
|---|---|---|
| 6.9.4 | 8 to 15 | Old. Upgrade with `gradle-upgrade` |
| 7.6.6 | 8 to 19 | Old. Upgrade with `gradle-upgrade` |
| 8.14.9 | 8 to 24 | The last 8.x line, still receives fixes |
| 9.9.4 | 17 to 27 | Current |

Gradle 9 needs Java 17 to run. With a toolchain, it still compiles for older Java versions.

## 2. Write or review the build

Read `references/practices.md`. It has a complete multi-project build and a table of what to write instead of the usual
old forms. Check in this order:

1. Tests: `useJUnitPlatform()` and `junit-platform-launcher` in `testRuntimeOnly`, for every `Test` task.
2. The Java version comes from a toolchain.
3. Settings: plugin and dependency repositories, `FAIL_ON_PROJECT_REPOS`, the version catalog, `includeBuild("build-logic")`.
4. Build scripts apply plugins in `plugins {}` and use the lazy API.
5. Dependencies use `implementation` unless consumers need the type; then `api`, with `java-library`.
6. `gradle.properties` turns on the build cache, parallel builds and the configuration cache.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the project for each one and report which apply. Each one was tested with real Gradle
builds; the table says which versions.

## 4. Set up the wrapper

Read `references/wrapper.md` to add or update the wrapper, with the checksum of the distribution.

## 5. Verify

```bash
./gradlew build --warning-mode=all
./gradlew build --configuration-cache
./gradlew :orders-api:dependencies --configuration runtimeClasspath
```

- Each deprecation warning is an error in the next major version. `--warning-mode=fail` makes them fail the build.
- Count the tests in `build/test-results`. No results with test classes in the project means that the tests do not run.
- Make a test fail on purpose once, and check that the build fails.
- Run the build twice. The second run should say `Reusing configuration cache.`

## Report

List what you changed, which pitfalls you found, and what you could not check, for example a CI system that you cannot run.

## Sources

- [Gradle best practices](https://docs.gradle.org/current/userguide/best_practices_general.html), with pages on
  structuring builds, dependencies, tasks, performance and security
- [Compatibility matrix](https://docs.gradle.org/current/userguide/compatibility.html)
- [Gradle Wrapper](https://docs.gradle.org/current/userguide/gradle_wrapper.html)
