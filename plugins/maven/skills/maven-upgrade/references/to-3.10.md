# Maven 3.9 to 3.10

Maven 3.10 still runs on Java 8. It uses Resolver 2, the same as Maven 4, and keeps the rest of Maven 3 mostly as it was.

## Does not build

| Change | What to do |
|---|---|
| A dependency declared twice is an error. 3.9 warned `must be unique` and used the last declaration | Keep the declaration that 3.9 used: the last one |
| The resolver validates coordinates. A `${...}` that was never replaced, in a dependency, fails | Find where the property should come from. `-Dmaven.resolver.validation=mild` or `off` turns the check down while you look |
| A toolchain that a plugin requests but that is configured wrong fails the build. 3.9 used the JDK that runs Maven | Fix `~/.m2/toolchains.xml`, or the toolchain in CI |
| POMs from a repository cannot bring dependencies with `system` scope | Replace the library that does this. `-Dmaven.model.dependencyInterpolation.full` is the opt-out |

## Behaves differently

| Change | What to check |
|---|---|
| The super POM sets `project.build.outputTimestamp` to 1980-02-01. Builds are reproducible by default | Everything that shows the build time. Spring Boot's `build-info` writes `build.time=1980-02-01T00:00:00Z`; configure it with `<time>${maven.build.timestamp}</time>`. The entries in JARs are dated 1980 |
| Credentials of a `<server>` in `settings.xml` are only sent to repositories whose id matches exactly, and only to their scheme, host and port | `401 Unauthorized` after the upgrade. Give the server entry the exact id of the repository or mirror. A `<server>` can now list several ids in `<aliases>` |
| A POM from a repository contributes less: restricted interpolation, profile activation only by platform criteria | Dependencies that came only through a profile of a dependency's POM. Compare `dependency:tree` before and after |
| `session.rootDirectory`, `project.rootDirectory` and `session.topDirectory` are normal properties | Nothing to do. You can now use them in profile activation and interpolation |

## Sources

- [Maven 3.10.0 release notes](https://maven.apache.org/docs/3.10.0/release-notes.html)

Tested: duplicate dependencies on 3.10.0 and 3.10.3, the 1980 timestamp in JARs and in Spring Boot 3.5.16 `build-info` on
3.10.3. The other entries come from the release notes.
