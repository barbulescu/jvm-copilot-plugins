---
name: clean-design-assess
description: Assess the design of a legacy Java or Kotlin application and decide what to improve first, with numbers instead of opinions - git hotspots that show where change hurts, package dependencies and cycles from jdeps without touching the build, ArchUnit's architecture metrics (coupling, instability, distance from the main sequence, Lakos cumulative dependency) and the classes with the most dependencies, and the signs of bean cycles in Spring applications. Each command and test is checked on a sample with known cycles, and each Spring trap on Spring Boot 3.5 and 4.2 - spring.main.allow-circular-references that does not help constructor injection, @Lazy that hides a cycle. Produces a ranked list of problems with evidence and the first moves. Use when asked to review the design or architecture of an existing application, find technical debt, find out why changes are slow or risky, or plan a modernization. To carry out the moves, use clean-design-refactor.
---

# Assess a legacy design

**A rotten design shows in what changes together, not in how the code looks.** Start from where the team changes code
most often, measure the dependencies there, and only then name the smells. Every finding needs evidence: a hotspot, a
cycle, a metric or a failing rule. `references/measure.md` has the commands and the test, and the values they give on a
sample with two package cycles.

## Rules

- **Measure before judging:** hotspots, package graph, metrics. An opinion without a number is a guess.
- **Rank by pain:** a problem in a file that changes every week comes before a worse one in a file nobody touches.
- **Change nothing while assessing:** the commands need no build change; the metrics test goes into the test sources
  and can be deleted after.
- **Name the next move for each finding,** from the `clean-design-refactor` skill, and the safety net it needs first.

## 1. Find the setup

| What | Where |
|---|---|
| Language and versions | `pom.xml` or `build.gradle(.kts)`: Java release, Kotlin, Spring Boot |
| Existing architecture tests | ArchUnit, Konsist, Spring Modulith in the test dependencies |
| Tests | How many, of which kind, and whether `@SpringBootTest` starts; see the `spring-test-legacy` skill |
| History | `git log --oneline | wc -l` and the age of the repository: hotspots need a year of history or more |

## 2. Find the hotspots

Files that change often and are large are where design problems cost most. Run from the repository root:

```bash
git log --since=1.year --format= --name-only -- '*.java' '*.kt' | grep . | sort | uniq -c | sort -rn | head -20 |
  while read -r changes file; do [ -f "$file" ] && printf '%5d %6d %s\n' "$changes" "$(wc -l < "$file")" "$file"; done
```

Each line is the number of commits that touched the file, its number of lines, and its path. Read the top five: what
does each do, and why does it change so often?

## 3. Draw the package graph

Without a build change, on the compiled classes:

```bash
jdeps -verbose:package -e 'com\.acme\..*' target/classes
```

Replace `com\.acme\.` with the base package. Each line `a -> b` is a dependency; a pair `a -> b` and `b -> a` is a cycle.
Use `build/classes/java/main` or `build/classes/kotlin/main` with Gradle.

## 4. Measure

Copy the test from `references/measure.md` into the test sources, set the base package and run it. It prints for each
package the efferent coupling `Ce`, the afferent coupling `Ca`, the instability `I = Ce / (Ca + Ce)`, the abstractness
`A`, the distance from the main sequence `D = |A + I - 1|`, the Lakos metrics of the whole, and the classes with the most
dependencies, and it fails with every package cycle.

| Metric | Read it as |
|---|---|
| A cycle between packages | The packages cannot change, test or move apart; fix it first |
| `D` near 1 with `I` near 0 | A concrete package that many depend on: every change ripples, such as a `util` or `common` |
| `NCCD` above 1 | The packages depend on each other more than a balanced tree would; it goes down as cycles go |
| A class with many dependencies in a hotspot | A god class with many reasons to change |

## 5. Look for the smells in the hotspots

| Smell | How to find it | Move |
|---|---|---|
| Package cycles | The test of step 4, or `jdeps` pairs | Invert a dependency, or a listener |
| Bean cycles in Spring | `grep -rn 'allow-circular-references\|@Lazy' src/main` and setter injection | Break the cycle, then constructor injection |
| Static mutable state and static calls to I/O | `grep -rnE 'static (final )?(List|Map|Set)<' src/main`, static `send`, `save`, `call` methods | Inject a collaborator |
| Business rules inside services that do I/O | Conditions and arithmetic next to repository and client calls | A pure function |
| A god class | The class list of step 4, and a hotspot with many public methods | Split by use case behind a facade |
| Framework types in rules | `HttpServletRequest`, `ResponseEntity`, JPA entities passed into rule code | Map at the edge |
| One shared `util` or `common` package | `D` near 1 and a large `Ca` | Move each part to its only user, or make it a small library |

`references/measure.md` lists the Spring traps around bean cycles, each tested.

## 6. Report

1. The hotspots, with the changes and lines of each.
2. The package cycles and the metrics, before any change.
3. The ranked findings: each with the evidence, the cost it causes, the move, and the safety net it needs first.
4. The first three moves, small enough for one commit each.

## Sources

- [ArchUnit user guide: metrics](https://www.archunit.org/userguide/html/000_Index.html#_software_architecture_metrics)
- [jdeps](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jdeps.html)
- [Spring Boot 2.6 release notes: circular references prohibited by default](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-2.6-Release-Notes#circular-references-prohibited-by-default)
