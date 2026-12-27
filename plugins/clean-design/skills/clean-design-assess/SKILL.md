---
name: clean-design-assess
description: Assess the design of a legacy Java or Kotlin application with numbers instead of opinions - git hotspots, files that change together, package cycles from jdeps, ArchUnit's architecture metrics, unrelated parts, PMD's god classes and copied code, Spring bean cycles - and rank what to improve first. Use when asked to review the design or architecture of an existing application, find coupling, low cohesion or technical debt, explain why changes are slow or risky, or plan a modernization. To carry out the moves, use clean-design-refactor.
---

# Assess a legacy design

**A rotten design shows in what changes together, not in how the code looks.** Start from where the team changes code
most often, measure the dependencies there, and only then name the smells. Every finding needs evidence: a hotspot, a
cycle, a pair of files that change together, a metric or a failing rule. `references/measure.md` has the commands and
the test, and the values they give on a sample with two package cycles.

## Rules

- **Measure before judging:** hotspots, files that change together, package graph, metrics. An opinion without a number is a guess.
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

## 3. Find what changes together

Two files in different packages that change in the same commits share knowledge that no import shows: the same rule, a
status value, a format, or one feature's model that the other reads. Run from the repository root:

```bash
git log --since=1.year --format=@%h --name-only -- '*.java' '*.kt' ':!*src/test/*' | awk '
  function dir(path) { sub(/\/[^\/]*$/, "", path); return path }
  function flush(  i, j) {
    if (n <= 20) for (i = 1; i < n; i++) for (j = i + 1; j <= n; j++)
      if (dir(f[i]) != dir(f[j])) pairs[f[i] < f[j] ? f[i] " " f[j] : f[j] " " f[i]]++
    n = 0
  }
  /^@/ { flush(); next }
  NF { f[++n] = $0 }
  END { flush(); for (p in pairs) if (pairs[p] >= 3) print pairs[p], p }' | sort -rn |
  while read -r count a b; do [ -f "$a" ] && [ -f "$b" ] && echo "$count $a $b"; done | head -20
```

Each line is the number of commits that changed both files, and their paths. Tests and commits of more than 20 files,
such as a reformat, are left out. For each of the top pairs, open a commit that changed both and name what they share.

## 4. Draw the package graph

Without a build change, on the compiled classes:

```bash
jdeps -verbose:package -e 'com\.acme\..*' target/classes
```

Replace `com\.acme\.` with the base package. Each line `a -> b` is a dependency; a pair `a -> b` and `b -> a` is a cycle.
Use `build/classes/java/main` or `build/classes/kotlin/main` with Gradle.

## 5. Measure

Copy the test from `references/measure.md` into the test sources, set the base package and run it. It prints for each
package the efferent coupling `Ce`, the afferent coupling `Ca`, the instability `I = Ce / (Ca + Ce)`, the abstractness
`A`, the distance from the main sequence `D = |A + I - 1|`, the Lakos metrics of the whole, the classes with the most
dependencies, and the classes and packages that consist of unrelated parts. It fails with every package cycle.

| Metric | Read it as |
|---|---|
| A cycle between packages | The packages cannot change, test or move apart; fix it first |
| `D` near 1 with `I` near 0 | A concrete package that many depend on: every change ripples, such as a `util` or `common` |
| `NCCD` above 1 | The packages depend on each other more than a balanced tree would; it goes down as cycles go |
| A class with many dependencies in a hotspot | A god class with many reasons to change |
| A class or package of 2 or more parts | Concerns that share nothing: each part is a candidate class or package. A facade is the exception |

## 6. Find god classes and copied code

In Java, PMD finds both without a build change. Get its command line from `references/pmd.md`, then run in the module:

```bash
pmd check --no-cache --no-progress -d src/main/java -R category/java/design.xml/GodClass -f text
pmd cpd --minimum-tokens 50 -d src/main/java
pmd cpd --minimum-tokens 50 --ignore-identifiers -d src/main/java
```

GodClass reports a class whose methods add up to a complexity (WMC) of 47 or more, that reads the data of other classes
more than 5 times (ATFD), and whose methods share few fields (TCC below one third). CPD reports copied code of at least
50 tokens; with `--ignore-identifiers` also copies with renamed variables. For Kotlin, run CPD with `--language kotlin
-d src/main/kotlin`: without the language it finds no files and passes. GodClass is Java only; for Kotlin, use the parts
of step 5.

## 7. Look for the smells in the hotspots

| Smell | How to find it | Move |
|---|---|---|
| Package cycles | The test of step 5, or `jdeps` pairs | Invert a dependency, or a listener |
| Bean cycles in Spring | `grep -rn 'allow-circular-references\|@Lazy' src/main` and setter injection | Break the cycle, then constructor injection |
| Static mutable state and static calls to I/O | `grep -rnE 'static (final )?(List|Map|Set)<' src/main`, static `send`, `save`, `call` methods | Inject a collaborator |
| Business rules inside services that do I/O | Conditions and arithmetic next to repository and client calls | A pure function |
| A god class | GodClass of step 6, the class list of step 5, its parts, and a hotspot with many public methods | Split by use case behind a facade |
| Framework types in rules | `HttpServletRequest`, `ResponseEntity`, JPA entities passed into rule code | Map at the edge |
| One shared `util` or `common` package | `D` near 1, a large `Ca`, and its parts | Move each part to its only user, or make it a small library |
| The same rule in several features | CPD of step 6 for copied blocks, a pair of step 3; then search for its condition or number, such as `>= 3` | One home for the rule |
| A value whose meaning several places know | `grep -rnE 'status(\(\))? *[!=]= *[0-9]+' src/main`, the same for `state` or `type`, and the pairs of step 3 | A type instead of the value |
| A feature that reads another feature's model | Imports of another feature's classes outside its API, and the pairs of step 3 | Publish a contract |

`references/measure.md` lists the Spring traps around bean cycles, each tested.

## 8. Report

1. The hotspots, with the changes and lines of each.
2. The pairs that change together, the package cycles, the metrics, the parts, the god classes and the copies, before
   any change.
3. The ranked findings: each with the evidence, the cost it causes, the move, and the safety net it needs first.
4. The first three moves, small enough for one commit each.

## Sources

- [ArchUnit user guide: metrics](https://www.archunit.org/userguide/html/000_Index.html#_software_architecture_metrics)
- [jdeps](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jdeps.html)
- [PMD 7.30.0: GodClass](https://docs.pmd-code.org/pmd-doc-7.30.0/pmd_rules_java_design.html#godclass)
- [PMD: finding duplicated code](https://docs.pmd-code.org/pmd-doc-7.30.0/pmd_userdocs_cpd.html)
- [Spring Boot 2.6 release notes: circular references prohibited by default](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-2.6-Release-Notes#circular-references-prohibited-by-default)
