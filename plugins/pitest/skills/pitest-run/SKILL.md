---
name: pitest-run
description: Set up and run PIT mutation testing in Maven and Gradle projects for the project's JUnit version, on legacy code one package at a time, and keep a mutation threshold in CI. Knows the setup that works - pitest-maven 1.31 or the Gradle plugin 1.19 with pitest-junit5-plugin 1.2.3, which also runs JUnit 6 - and the behavior that surprises, each tested on Java 25 - line coverage that looks good while mutants survive, a suite that must be green, -DskipFailingTests that is ignored, incremental analysis that fails the build without a history plugin since PIT 1.23, the removed SCM goal, and which generated code of records, Lombok and Kotlin data classes PIT leaves alone. Use when asked to set up or run mutation testing or PIT, to measure how good tests are, or to add a mutation threshold. To write the tests that kill surviving mutants, use pitest-improve-tests.
---

# Run PIT mutation testing

**Line coverage says which code ran; mutation testing says which changes the tests notice.** PIT changes the compiled
code one small change at a time, a mutant, and runs the tests that cover it. A mutant that no test notices survives.
Read `references/pitfalls.md` before the first run.

## Rules

- **The suite must be green** before PIT runs. Fix or exclude failing tests first, and say which.
- **Start small:** one package, unit tests only. A full run on a large legacy project takes hours.
- **Read the survivors, not only the score.** A score hides where the gaps are.
- **A threshold only goes up.** Set it at today's score for the code that PIT covers, and raise it with each improvement.
- **Do not count equivalent mutants against the tests:** some mutants change nothing that can be observed.

## 1. Find the versions

| What | Where |
|---|---|
| Build tool and Java | `mvnw`, `pom.xml`, `gradlew`, `build.gradle(.kts)`, `maven.compiler.release` or the toolchain |
| JUnit | `junit-bom` or `junit-jupiter`; JUnit 4 is `junit:junit` |
| PIT already set up | `pitest-maven` in `pom.xml`, `info.solidsoft.pitest` in the Gradle plugins |

| Part | Version | Note |
|---|---|---|
| `org.pitest:pitest-maven` | 1.31.1 | Needs Java 16 or newer to run the build, since 1.31.0; 1.30.2 is the last for Java 11 and 1.17.4 the last for Java 8 |
| `info.solidsoft.pitest` Gradle plugin | 1.19.0 | Gradle 9.9 warns that it uses `Configuration.setVisible`, which Gradle 11 removes |
| `org.pitest:pitest-junit5-plugin` | 1.2.3 | Needed for JUnit 5; also ran JUnit 6.1 |

The JDK that runs Maven or Gradle decides the PIT version, not the release the code is compiled for.

State the result in one line, for example "Maven with JUnit 5.13 on Java 21, no PIT yet: pitest-maven 1.31.1 with
pitest-junit5-plugin 1.2.3".

## 2. Set it up

Add the plugin as in `references/setup.md`, with the JUnit plugin, the XML and HTML reports, and no threshold yet. On a
legacy project:

1. **Choose the target:** `targetClasses` with the package you work on. Without it, PIT takes all packages it finds in
   the compiled classes.
2. **Leave out slow tests:** tests that start Spring, a database or a container. Tag them and use `excludedGroups`;
   PIT also takes `excludedGroups` from the Surefire configuration.
3. **Make the suite green:** a failing test stops PIT with `did not pass without mutation`. Fix it, or exclude it, or set
   `<skipFailingTests>true</skipFailingTests>` for a first look and say so.

## 3. Run it

```bash
./mvnw -B test-compile org.pitest:pitest-maven:mutationCoverage -DtargetClasses='com.acme.pricing.*' -Dthreads=4
```

```bash
./gradlew pitest
```

The report is `target/pit-reports/index.html` with Maven and `build/reports/pitest/index.html` with Gradle, without a
timestamp in the path. `mutations.xml` has each mutant with its class, method, line, mutator and status.

## 4. Read the report

| Status | Meaning | What to do |
|---|---|---|
| `KILLED` | A test failed with the mutant | Nothing |
| `SURVIVED` | Tests ran over the line, none failed | A missing assertion or case: see the pitest-improve-tests skill |
| `NO_COVERAGE` | No test ran over the line | A missing test |
| `TIMED_OUT` | The mutant made the code loop | Counts as killed |

Report the mutation score, the line coverage, and the survivors grouped by class and method. A high line coverage with a
low mutation score means tests that run code without checking its result.

## 5. Keep it in CI

1. Set `mutationThreshold` to today's score, rounded down; the build fails below it with `Mutation score of ... is below
   threshold of ...`.
2. Run PIT in its own CI job, or on a schedule: it takes longer than the tests.
3. Raise the threshold with each change that kills more mutants.

PIT 1.31 has no free way to mutate only changed code: the SCM goal was removed in 1.18.0, and `withHistory` needs a
history plugin since 1.23.0. Limit the run with `targetClasses` instead.

## 6. Verify

1. Run PIT and open the report.
2. Report the versions, the target, what was excluded and why, the score, the line coverage, and the survivors.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. `skipFailingTests` or excluded tests without a reason
2. A threshold above today's score, or one that went down
3. `withHistory` on PIT 1.23 or newer without a history plugin
4. JUnit 5 or 6 without `pitest-junit5-plugin`
5. A run over all packages of a large project in every build

## Sources

- [PIT quick start](https://pitest.org/quickstart/), [Maven](https://pitest.org/quickstart/maven/),
  [mutators](https://pitest.org/quickstart/mutators/)
- [PIT releases](https://github.com/hcoles/pitest/releases), [Gradle plugin](https://github.com/szpak/gradle-pitest-plugin)
