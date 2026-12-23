---
name: maven-upgrade
description: Upgrade the Maven version of a project step by step, from 3.6.3 or 3.8 to 3.9, 3.10 and 4.0, with a passing build after each step. Pins the plugin versions first, so that the Maven upgrade changes only Maven, then lists per step what stops building and what silently behaves differently, each tested with real Maven builds - tests that suddenly run, duplicate dependencies that fail, a build time of 1980 in Spring Boot. Updates the Maven Wrapper with a checksum. Use when asked to upgrade or migrate Maven, to try Maven 4, or when a build fails or changes after a Maven change. For POM practices and pitfalls that do not depend on the upgrade, use maven-build.
---

# Maven upgrade

**Plugins without a version change with Maven.** Going from 3.8 to 3.9 moves surefire from 2.12.4 to 3.x: JUnit 5 tests
that never ran start to run, and some of them fail. Pin the plugins first, so that each change has its own cause.

## Rules

- **One step at a time:** 3.6.3 or 3.8 → 3.9 → 3.10, and later 4.0. Each step is its own commit with a passing build.
- **Pin the plugins before you change Maven,** to the versions the current Maven uses. Upgrade the plugins after Maven, as
  their own step.
- Change Maven everywhere in the same commit: the wrapper, CI images, Dockerfiles, `.sdkmanrc`, `requireMavenVersion`.
- **Maven 4 is a release candidate** (4.0.0-rc-7). Try it in a branch. Keep CI on 3.10 until it is released and the team
  agrees.
- Never skip or delete a failing test to finish a step. A test that runs for the first time and fails shows a real problem.

## 1. Inspect

1. Find the Maven version, the Java that runs Maven, and every place that names a version: `.mvn/wrapper`, CI files,
   Docker images such as `maven:3.8-eclipse-temurin-17`, `.sdkmanrc`, `prerequisites` and the enforcer rule
   `requireMavenVersion`.
2. Check the Java that runs Maven: Maven 3.9 and 3.10 need Java 8, Maven 4 needs Java 17.
3. Run `./mvnw -B -ntp verify` on the current version. **If it fails now, stop and tell the user:** you could not tell old
   failures from new ones. Note the number of tests that ran.

## 2. Pin the plugins

```bash
./mvnw -B -ntp help:effective-pom -Doutput=effective-pom.xml
```

Copy the version of every plugin that the POMs do not pin, from the effective POM to `pluginManagement` in the root POM.
Build, check that the number of tests is the same, and commit.

## 3. Change Maven

Read the guide for the step, and search the project for each entry before you build:

| Step | Guide |
|---|---|
| 3.6.3 or 3.8 → 3.9 | [references/to-3.9.md](references/to-3.9.md) |
| 3.9 → 3.10 | [references/to-3.10.md](references/to-3.10.md) |
| 3.9 or 3.10 → 4.0 | [references/to-4.md](references/to-4.md) |

Change the wrapper as described in `../maven-build/references/wrapper.md`, with the checksum of the new version. Build,
fix what the guide lists, and commit.

## 4. Upgrade the plugins

With the new Maven, raise the pinned plugin versions to the newest ones that support it. `versions:display-plugin-updates`
from `org.codehaus.mojo:versions-maven-plugin` lists them. New plugin releases need Maven 3.9.0; surefire and failsafe
3.7.0, for example. Upgrade surefire and failsafe in their own commit and compare the number of tests before and after.

## 5. Finish the step

Report the old and new Maven version, the plugin versions, the fixes, and what changed in behavior. Continue with the next
step only when the user wants it.

## Sources

- [Release history](https://maven.apache.org/docs/history.html), with the release notes of each version
- [What's new in Maven 4](https://maven.apache.org/whatsnewinmaven4.html),
  [Starting with Maven 4](https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html)
- [Maven plugins compatibility plan](https://maven.apache.org/developers/compatibility-plan.html)
