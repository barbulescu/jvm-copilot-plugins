---
name: gradle-upgrade
description: Upgrade the Gradle version of a project step by step, from 6.x to 7, 8 and 9, and prepare it for Gradle 10, with a passing build after each step. Moves to the newest minor version of the current major first and removes every deprecation warning, then lists per major version what stops building and what silently behaves differently, each tested with real Gradle builds - tests that stop running, test tasks that fail without discovered tests, removed APIs, the Java needed to run Gradle. Updates the wrapper with a checksum. Use when asked to upgrade or migrate Gradle, when a build fails after a Gradle change, or to remove Gradle deprecation warnings. For build practices that do not depend on the upgrade, use gradle-build.
---

# Gradle upgrade

**A deprecation warning in one major version is an error in the next.** Gradle removes what it deprecated, so the step to a
new major version is small when the build has no warnings before it.

## Rules

- **One major version at a time:** 6.9.4 → 7.6.6 → 8.14.9 → 9.9.4. Do not skip one.
- **Before each major step,** move to the newest minor version of the current major and remove every deprecation warning.
- Each step is its own commit with a passing build. Upgrade plugins, such as the Kotlin or Spring Boot plugin, in their own
  commit before the Gradle step that needs them.
- Never skip or delete a failing test to finish a step. **Compare the number of tests before and after each step.**

## 1. Inspect

1. Find the Gradle version in `gradle/wrapper/gradle-wrapper.properties`, the Java that runs Gradle in CI and locally, and
   the plugins with their versions, in `plugins {}`, `build-logic`, `buildSrc` and the version catalog.
2. Gradle 9 needs **Java 17 to run**. Gradle 8.14 runs on Java 8 to 24. Change the Java of CI first if needed; the
   toolchain of the code can stay.
3. Check the plugins against the target Gradle version. The Kotlin plugin needs 2.0.0 for Gradle 9 and 1.6.10 for Gradle 8;
   for Spring Boot and Kotlin see `spring-boot-upgrade` and `kotlin-upgrade`.
4. Run `./gradlew build` and note the number of tests. **If the build fails now, stop and tell the user.**

## 2. Remove the deprecations

```bash
./gradlew build --warning-mode=all
```

Fix each warning. The message names the replacement and links to the upgrade guide. When none is left, make it stay that
way with `--warning-mode=fail` in CI. Commit.

## 3. Change Gradle

Read the guide for the step, and search the build for each entry before you change the version:

| Step | Guide |
|---|---|
| 6.x → 7.6 | [references/to-7.md](references/to-7.md) |
| 7.6 → 8.14 | [references/to-8.md](references/to-8.md) |
| 8.14 → 9.x | [references/to-9.md](references/to-9.md) |
| 9.x, before Gradle 10 | [references/to-10.md](references/to-10.md) |

Change the wrapper as described in `../gradle-build/references/wrapper.md`: with the checksum, and twice. Build, fix what
the guide lists, compare the number of tests, and commit.

## 4. Finish the step

Report the old and new Gradle version, the plugin upgrades, the fixes and the number of tests before and after. Continue
with the next step only when the user wants it.

## Sources

- Upgrade guides: [6 to 7](https://docs.gradle.org/current/userguide/upgrading_version_6.html),
  [7 to 8](https://docs.gradle.org/current/userguide/upgrading_version_7.html),
  [8 to 9](https://docs.gradle.org/current/userguide/upgrading_major_version_9.html),
  [within 9](https://docs.gradle.org/current/userguide/upgrading_version_9.html)
- [Compatibility matrix](https://docs.gradle.org/current/userguide/compatibility.html)
