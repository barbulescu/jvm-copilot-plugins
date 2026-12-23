---
name: maven-build
description: Write, review and fix Maven builds (pom.xml, .mvn, the Maven Wrapper) with the practices the project's Maven version supports, from 3.6.3 to 4.0. Pins every plugin version, sets the Java version with release, manages versions in one place, and knows the pitfalls that pass silently, each tested with real Maven builds - tests that never run, failsafe without verify, profiles that switch off, nearest-wins versions, BOM order, ${revision} without flatten. Sets up the Maven Wrapper with a checksum, or replaces an old wrapper that has a JAR. Use when writing or reviewing a pom.xml, setting up Maven for CI, adding or fixing mvnw, or when a Maven build passes or fails unexpectedly. To change the Maven version itself, use maven-upgrade.
---

# Maven build

The worst Maven mistakes do not fail the build. Tests that never run, an integration test that fails without effect and a
plugin that never runs all end with `BUILD SUCCESS`. Look for them on purpose, with `references/pitfalls.md`.

## Rules

- **Pin the version of every plugin,** including the ones Maven adds by itself: clean, resources, compiler, surefire,
  jar, install, deploy and site. Without a version, the Maven version decides, and a Maven upgrade changes the plugins
  without a diff.
- **One place for each version:** `dependencyManagement` and `pluginManagement` in the root or parent POM. Modules
  declare dependencies and plugins without versions.
- **Set the Java version with `maven.compiler.release`,** not with `source` and `target`.
- **Run every build through `./mvnw`,** in CI and locally, so that everyone uses the same Maven.
- Never make a build pass by skipping or ignoring tests, or by removing a check. Find out why it fails.
- Change only the build in a build change. Code and version upgrades get their own commits.

## 1. Find the setup

| What | Where |
|---|---|
| Maven version | `distributionUrl` in `.mvn/wrapper/maven-wrapper.properties`, else `mvn -v` |
| Java that runs Maven | `mvn -v`, CI image, `.sdkmanrc`, `JAVA_HOME` in CI |
| Java version of the code | `maven.compiler.release`, `<release>`, `source` and `target`, or `java.version` with the Spring Boot parent |
| Parent | `<parent>`. The Spring Boot parent pins the plugin versions; do not pin them again |
| Modules | `<modules>`, or `<subprojects>` with Maven 4 |
| Settings | `.mvn/maven.config`, `.mvn/jvm.config`. Ask before you read `~/.m2/settings.xml`: it can hold passwords |

Supported Maven versions:

| Maven | Needs Java | Status in December 2026 |
|---|---|---|
| 3.6.3, 3.8.x | 7 | End of life. New plugin releases need Maven 3.9.0 |
| 3.9.x | 8 | Supported, newest 3.9.16 |
| 3.10.x | 8 | Supported, newest 3.10.3 |
| 4.0.0 | 17 | Release candidate, newest 4.0.0-rc-7 |

On 3.6.3 or 3.8, upgrade Maven first with `maven-upgrade`. Do not pin plugin versions that need a newer Maven.

## 2. Write or review the POM

Read `references/pom.md`. It has a complete POM and a table of what to write instead of the usual old forms. Check in this
order, because the first points decide whether the others even run:

1. Every plugin has a version, also those Maven adds by itself. `./mvnw help:effective-pom` shows the versions in use.
2. The Java version comes from `maven.compiler.release`.
3. Tests: surefire runs the unit tests; failsafe runs `*IT` classes with both goals, `integration-test` and `verify`.
4. Versions are managed in one place. BOMs are imported in the right order.
5. Scopes: `test` for test libraries, `provided` for what the server supplies, `runtime` for drivers and logging backends.
6. The enforcer stops a build with the wrong Maven or Java version, with plugins without versions, and with version
   conflicts.
7. Repositories use HTTPS. Company repositories belong in `settings.xml` as a mirror, not in each POM.
8. Builds are reproducible: `project.build.outputTimestamp` is set. Maven 3.10 sets it by itself.

## 3. Check the pitfalls

Read `references/pitfalls.md`. Search the project for each one and report which apply. Each one was tested with real
Maven builds; the table says which versions.

## 4. Set up the wrapper

Read `references/wrapper.md` to add the wrapper, to replace an old one that has a `maven-wrapper.jar`, or to add a checksum.

## 5. Verify

```bash
./mvnw -B -ntp clean verify
./mvnw -B -ntp dependency:tree -Dverbose
```

- Read every `WARNING` about the model, such as `must be unique`, `is deprecated` or `Version not locked`. Each one can be
  an error in a later Maven: duplicate dependencies only warn on 3.9 and fail the build from 3.10.
- Count the tests in the output. `Tests run: 0` with test classes in the project means that the tests do not run.
- Make a test fail on purpose once, and check that the build fails. Do the same for an integration test.

## Report

List what you changed, which pitfalls you found, the plugin versions before and after, and what you could not check, for
example a CI system that you cannot run.

## Sources

- [Maven releases and the Java they need](https://maven.apache.org/docs/history.html)
- [Introduction to the POM](https://maven.apache.org/guides/introduction/introduction-to-the-pom.html),
  [dependency mechanism](https://maven.apache.org/guides/introduction/introduction-to-dependency-mechanism.html)
- [Maven Wrapper](https://maven.apache.org/tools/wrapper/)
