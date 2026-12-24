---
name: junit-upgrade
description: Migrate tests from JUnit 4 (or 3) to JUnit 5 and from JUnit 5 to JUnit 6 in Maven and Gradle projects, with OpenRewrite for the routine work and a test count after each step. Covers runners, rules, parameterized classes, categories, the Vintage engine, Surefire and Gradle settings, and tests that silently stop running or checking. Use when asked to migrate, upgrade or raise JUnit, to remove JUnit 4 or the Vintage engine, or when tests disappear or "0 tests" run after a change. To write tests or use newer features without changing the version, use junit-code.
---

# JUnit upgrade

The compiler finds most of the work. The dangerous part stays green: tests that no longer run, and assertions that no
longer check anything. **So the number of executed tests is the most important result of every step.**

## Rules

- **Count the tests before and after each step,** for each module. A lower number needs an explanation for every test.
- **One major version at a time:** 4 → 5.14 → 6. Run JUnit 4 and 5 tests side by side while you migrate.
- **Change the build first, the tests second,** in different commits. The build passes after each commit.
- Do not change what a test checks. Never delete, disable or weaken a test to finish a step.
- **In a Spring Boot project, do not set the JUnit version.** Spring Boot manages it, see the table below.
- Use one version for all JUnit artifacts: import `org.junit:junit-bom`, unless Spring Boot does it already.

## 1. Inspect

1. Find the versions: `junit:junit`, `junit-jupiter`, `junit-vintage-engine`, `junit-bom`, Surefire **and Failsafe**, the
   Gradle version, Java, Kotlin and Spring Boot. Surefire may come from a parent POM: `./mvnw help:effective-pom`.
2. List what needs a decision, with the number of uses:

   ```bash
   grep -rhoE '@RunWith\([A-Za-z.]+|@(get:|field:)?(Class)?Rule|@Category|(extends|:) TestCase|@Theory' \
     --include='*.java' --include='*.kt' . | sort | uniq -c | sort -rn
   ```

3. Find custom rules and runners (subclasses of `TestRule`, `ExternalResource`, `BlockJUnit4ClassRunner`), and test libraries
   that bring their own, such as Testcontainers 1.x or WireMock. They decide the effort.
4. Run all tests on the current version, with the integration tests. **If they fail now, tell the user and stop.**
5. Save the number of tests. After a clean build, this works for Surefire, Failsafe and Gradle:

   ```bash
   find . -name 'TEST-*.xml' -exec cat {} + | grep -o '<testcase ' | wc -l
   ```

Show the plan with the numbers, then start.

## 2. Check the tools

**Maven Surefire and Failsafe** decide whether tests run at all. Tested with one failing test for each combination:

| Surefire | JUnit 5.0 to 5.11 | JUnit 5.12 to 5.14 | JUnit 6 | JUnit 4 tests without the Vintage engine |
|---|---|---|---|---|
| up to 2.21 | **0 tests, build passes** | **0 tests, build passes** | **0 tests, build passes** | Run, if there is no JUnit 5 |
| 2.22 | Works | **0 tests, build passes** | Error | **Skipped without a message** |
| 3.0 to 3.5 | Works | Works | Works | **Skipped without a message** |
| from 3.6 | Works | Works | Works | Run |

Use the latest 3.x of both plugins. Spring Boot up to 3.0 sets 2.22.2, so JUnit 5.12 or newer runs nothing there.

**Gradle** needs `useJUnitPlatform()`, and from Gradle 9 also
`testRuntimeOnly("org.junit.platform:junit-platform-launcher")`. Gradle 9 fails when it finds no tests at all. It does not
warn when only the JUnit 4 tests are skipped.

**Spring Boot** decides the JUnit version:

| Spring Boot | 2.2 | 2.3 | 2.4, 2.5 | 2.6, 2.7 | 3.0, 3.1 | 3.2, 3.3 | 3.4 | 3.5 | 4.0, 4.1 | 4.2 |
|---|---|---|---|---|---|---|---|---|---|---|
| JUnit | 5.5 | 5.6 | 5.7 | 5.8 | 5.9 | 5.10 | 5.11 | 5.12 | 6.0 | 6.1 |

JUnit 5 needs Java 8, JUnit 6 needs **Java 17** and Kotlin 2.2.

## 3. Migrate

| Step | Guide |
|---|---|
| JUnit 3 or 4 → 5 | [references/to-5.md](references/to-5.md) |
| JUnit 5 → 6 | [references/to-6.md](references/to-6.md) |

For each step:

1. Do what the guide lists under "Before", and commit it.
2. Change the build. Run all tests. The count must be the same.
3. Migrate one module or package at a time: first with OpenRewrite, then by hand with the guide.
4. Search for each entry under "Silent changes". The compiler does not find them.
5. Run all tests, compare the count, and read the warnings of the test run. From 5.13, JUnit reports tests that it cannot
   run as "discovery issues". Commit.

**A migrated test that passes may still check nothing.** For the most important classes, break the production code for a
moment and see that the test fails. Then restore it.

## 4. OpenRewrite

**Ask the user first:** the recipes have their own license (Moderne Source Available License). Run one without changing the
build, and review the whole diff:

```bash
./mvnw org.openrewrite.maven:rewrite-maven-plugin:run \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-testing-frameworks:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.testing.junit5.JUnit4to5Migration
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

| Recipe | Use it for |
|---|---|
| `org.openrewrite.java.testing.junit5.JUnit4to5Migration` | JUnit 3 and 4 → 5, without Spring |
| `org.openrewrite.java.spring.boot2.SpringBoot2JUnit4to5Migration`, from `rewrite-spring` | JUnit 3 and 4 → 5 **in every Spring project**. The plain recipe leaves `SpringRunner` and the Spring rules, and then nothing compiles |
| `org.openrewrite.java.testing.junit6.JUnit5to6Migration` | 5 → 6. **Does nothing below Java 17,** and still reports success |
| `org.openrewrite.java.testing.junit.JupiterBestPractices` | Style: no `public`, better assertions. Optional, as its own commit |
| `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0`, from `rewrite-spring` | Includes the recipe for JUnit 6 |

Recipes whose names end in `BestPractices` with a version, such as `JUnit5BestPractices`, do the migration and the style in
one diff. Prefer separate steps. The guides list what the recipes leave behind and what they get wrong. **For Kotlin sources, they
do much less.**

## 5. Finish the step

Report: the old and new version, the test count before and after with a reason for each difference, what OpenRewrite did and
what you did by hand, tests that stay on JUnit 4 and why, and what was not checked.

The migration from JUnit 4 is finished when `junit:junit` and the Vintage engine are gone from the dependency tree. Then
forbid the import of `org.junit.Test` with the project's lint tool or an architecture test, if it has one.

New features are optional and come last, as their own change. Use `junit-code` for that.

## Sources

- [Migrating from JUnit 4](https://docs.junit.org/current/migrating-from-junit4.html)
- [Release notes](https://docs.junit.org/current/release-notes.html)
- [OpenRewrite recipes for JUnit](https://docs.openrewrite.org/recipes/java/testing)
