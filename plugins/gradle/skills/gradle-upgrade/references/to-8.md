# Gradle 7.6 to 8.14

Gradle 8.14 runs on Java 8 to 24. It needs the Kotlin plugin 1.6.10 or newer.

## Does not build

| Change | What to do |
|---|---|
| Downloading a toolchain without a repository is an error | Add `id("org.gradle.toolchains.foojay-resolver-convention")` to the `plugins {}` of `settings.gradle.kts` |
| Build scripts are compiled with Kotlin 1.8 | Kotlin DSL scripts that use removed Kotlin APIs. The compiler names them |
| Validation warnings of tasks and transforms from 7.x are errors | Annotate the inputs and outputs of custom tasks |
| A configuration used directly as a dependency fails | Depend on the project or the files instead |
| Changing the test framework after setting its options fails | Call `useJUnitPlatform()` before you configure its options |

## Behaves differently

| Change | What to check |
|---|---|
| `buildSrc` no longer runs its own `build` task, so its tests no longer run in the main build | Run them with `./gradlew buildSrc:build`, or move the logic to `build-logic` |
| Archives are no longer byte-for-byte the same as with 7.x: Gradle uses another compression library | Checksums of archives that other systems compare |
| `JavaExec.main` is deprecated; Gradle 9 removes it | Use `mainClass` now |
| `buildDir` is deprecated since 8.3 | Use `layout.buildDirectory` now |

## Sources

- [Upgrading from 7.x](https://docs.gradle.org/current/userguide/upgrading_version_7.html),
  [upgrading within 8.x](https://docs.gradle.org/current/userguide/upgrading_version_8.html)

Tested: `JavaExec.main` on 7.6.6 and 8.14.9, where it only warns, and on 9.9.4, where it fails. The other entries come from
the upgrade guides.
