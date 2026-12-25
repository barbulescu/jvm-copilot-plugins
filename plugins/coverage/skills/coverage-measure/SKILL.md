---
name: coverage-measure
description: Set up and review code coverage for Java and Kotlin with JaCoCo and Kover, in Maven and Gradle - measure unit and integration tests, collect the coverage of tests in other modules, set a threshold that really fails the build, exclude generated code, and write the XML report that Sonar and CI read. Knows the traps, each tested with JaCoCo 0.8.16, Kover 0.9.11, Maven 3.9 and Gradle 9.9 on Java 25 - a surefire argLine that drops the agent while the check passes, the Gradle plugin that neither reports nor checks unless wired, an old JaCoCo that cannot read new class files, excludes with dots and rule includes with slashes that match nothing, the module report that misses tests of other modules, Kover's Maven plugin that ignores integration tests, and Lombok 1.18.34 that raises coverage. Use when adding or fixing coverage, a coverage rule, a coverage report for Sonar, or when the numbers look wrong. To use coverage to add tests to legacy code, use coverage-legacy.
---

# Measure code coverage

**Coverage tells which code ran during the tests, not which code was checked.** Use it to find code that no test runs,
and a threshold to stop coverage from falling; use PIT to check that the tests notice changes, see the pitest skills.
Read `references/pitfalls.md` before trusting a number, and `references/patterns.md` for the setup.

## Rules

- **Prove that the rule fails:** lower a test or raise the minimum once and see the build fail. A rule that never fails
  is worse than none.
- **Measure every test that runs code:** unit tests, integration tests and Spring Boot tests, in all modules.
- **Exclude generated code only,** never a legacy package to reach a number.
- **Re-measure when the tool changes:** JaCoCo and Kover count lines differently.

## 1. Find the state

| What | Where |
|---|---|
| The tool | `jacoco-maven-plugin`, `id("jacoco")` or `jacoco` in `plugins`, `org.jetbrains.kotlinx.kover` |
| The Java version of the classes | `maven.compiler.release`, the Gradle toolchain |
| A surefire or failsafe `argLine` | `<argLine>` in the plugin configuration or in `<properties>` |
| Modules | `<modules>`, `include(...)` in `settings.gradle.kts` |
| Lombok | Its version: 1.18.34 and newer leave its code out of the coverage |

| Java of the classes | JaCoCo that supports it officially |
|---|---|
| 27 | 0.8.16 |
| 26 | 0.8.15 |
| 25 | 0.8.14; 0.8.13 reads it as experimental support |
| 21 | 0.8.11 |
| 17 | 0.8.8 |
| 11 | 0.8.3 |

Gradle 9.9 uses JaCoCo 0.8.15 unless `jacoco { toolVersion }` says otherwise. Kover is at 0.9.11, for Gradle and for
Maven.

## 2. Choose the tool

| Project | Tool |
|---|---|
| Java, or Java and Kotlin | JaCoCo |
| Kotlin with Gradle | Kover or JaCoCo; Kover's `koverVerify` runs with `check` without wiring |
| Integration tests with failsafe | JaCoCo: Kover's Maven plugin measures only the tests of surefire |
| Sonar | Either: both write JaCoCo's XML format |

## 3. Set it up

Copy the block for the build from `references/patterns.md`:

| Build | Blocks |
|---|---|
| Maven, one module | `jacoco maven`, and `surefire argLine` if the build sets an `argLine` |
| Maven, several modules | The same in the parent, and `jacoco aggregate` in a module that depends on all others |
| Gradle | `gradle jacoco` |
| Gradle with Kover | `gradle kover` |
| Maven with Kover | `kover maven` |

The minimum goes on the line counter of the whole bundle. Start at the current value, rounded down; see coverage-legacy.

## 4. Exclude generated code

| Tool | How | Format |
|---|---|---|
| JaCoCo report and check in Maven | `<excludes><exclude>com/acme/shop/generated/**</exclude></excludes>` | Paths of class files, with `/` |
| JaCoCo rule in Maven | `<includes><include>com.acme.shop.billing</include></includes>` in a `<rule>` | Names, with `.` |
| Kover | `filters { excludes { classes("com.acme.shop.generated.*") } }` | Names, with `.` |
| JaCoCo | An annotation whose simple name contains `Generated`, with class or runtime retention, on the class or method | |

Lombok 1.18.34 and newer put `@lombok.Generated` on its code by default, so JaCoCo leaves it out.

## 5. Report

| Reader | Report |
|---|---|
| Sonar | `target/site/jacoco/jacoco.xml`, `build/reports/jacoco/test/jacocoTestReport.xml` or Kover's `report.xml`, in `sonar.coverage.jacoco.xmlReportPaths` |
| People | The HTML report |
| Scripts | `jacoco.csv`: one line per class, with the missed and covered counts |

Maven writes HTML, XML and CSV; Gradle writes only HTML unless `xml.required = true`.

## Verify

1. The build fails when the minimum is above the current coverage, with `Rule violated for bundle`.
2. The report shows coverage for a class that only a test in another module or an integration test runs.
3. No log line says `Skipping JaCoCo execution`.

## Sources

- [JaCoCo: Maven plugin](https://www.jacoco.org/jacoco/trunk/doc/maven.html)
- [JaCoCo: change history](https://www.jacoco.org/jacoco/trunk/doc/changes.html)
- [Gradle: the JaCoCo plugin](https://docs.gradle.org/current/userguide/jacoco_plugin.html)
- [Kover: Gradle plugin](https://kotlin.github.io/kotlinx-kover/gradle-plugin/)
- [Kover: Maven plugin](https://kotlin.github.io/kotlinx-kover/maven-plugin/)
- [Lombok: change log, 1.18.34](https://projectlombok.org/changelog)
