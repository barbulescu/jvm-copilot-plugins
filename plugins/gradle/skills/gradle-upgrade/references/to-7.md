# Gradle 6.x to 7.6

Gradle 7.6 runs on Java 8 to 19. Upgrade to 6.9.4 first and remove its deprecation warnings.

## Does not build

| Change | What to do |
|---|---|
| The configurations `compile`, `runtime`, `testCompile` and `testRuntime` are removed: `Could not find method compile()` | `implementation`, `runtimeOnly`, `testImplementation`, `testRuntimeOnly`. Use `api` with the `java-library` plugin when consumers need the types |
| The `maven` plugin and the `uploadArchives` task are removed | The `maven-publish` plugin |
| A build without a settings file is an error | Add `settings.gradle(.kts)` with `rootProject.name` |
| `afterEvaluate` after the project was evaluated is an error | Configure the value lazily instead |
| A copy, for example `processResources` or `jar`, that meets the same file twice fails unless a duplicates strategy is set | Remove the duplicate. Set `duplicatesStrategy` on that task only when the duplicate is intended |
| Task validation problems are errors | Annotate the inputs and outputs of custom tasks |

## Behaves differently

| Change | What to check |
|---|---|
| `jcenter()` is deprecated; Gradle 9 removes it | Replace it with `mavenCentral()` now |
| Dependency locking writes one file per project | Only builds that use locking. Run `--write-locks` once |
| Module path inference is on by default | Projects with a `module-info.java` compile on the module path |

## Sources

- [Upgrading from 6.x](https://docs.gradle.org/current/userguide/upgrading_version_6.html),
  [upgrading within 7.x](https://docs.gradle.org/current/userguide/upgrading_version_7.html)

Tested: the removed `compile` configuration, on 6.9.4, where it only warns, and on 7.6.6. The other entries come from the
upgrade guides.
