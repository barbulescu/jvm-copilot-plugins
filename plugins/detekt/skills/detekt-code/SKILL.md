---
name: detekt-code
description: Set up, configure, run or review detekt 2.x in Kotlin projects with Gradle, Maven or the command line, and write or review custom detekt rules with the Kotlin Analysis API. Covers rules that are skipped silently without type information, the coroutine rules (all but GlobalCoroutineUsage need types, and the useful ones are off by default), light and full analysis, detekt.yml, rules for forbidden imports and calls, several instances of one rule, baselines, suppressions, severities and reports. Use when adding detekt, changing its configuration, fixing or suppressing findings, writing a custom rule, or when detekt reports nothing although it should. To move from detekt 1.x to 2.x, use detekt-upgrade.
---

# detekt 2 code

Three rules decide everything here:

1. **A rule that needs type information is skipped without a message** if detekt runs in light mode. In Gradle, `check` runs only
   the light task. 52 of the 129 rules that are active by default need types.
2. **detekt checks the names in `detekt.yml`, but nothing else.** A wrong path pattern, an old baseline, an unknown report or an old
   name in `@Suppress` has no effect, and nobody tells you.
3. **The version decides the names.** 1.x and 2.x have other rule names, keys and packages. Never raise the version as a side effect
   of another task.

## 1. Find the versions

| Version | Plugin id and group | Kotlin packages |
|---|---|---|
| 2.x | `dev.detekt` | `dev.detekt.api` |
| 1.x | `io.gitlab.arturbosch.detekt` | `io.gitlab.arturbosch.detekt.api` |

- Find the configuration files, the baselines (`detekt-baseline*.xml`), the rule sets in `detektPlugins(...)`, and own rules.
- Which tasks run in CI? Look for `detekt`, `detektMain`, `detektTest` and `check`.

State the result in one line, for example: "detekt 2.0.0-alpha.8, Gradle 9.5, Kotlin 2.4, `check` runs only the light task, baseline
with 212 entries."

**On 2026-12-20, detekt 2 has only alpha versions.** Names and packages still change between them. Use the skill for a project that is
on 2.x, or if the user wants 2.x. For a project on 1.23, keep 1.23, use the rule names in its own configuration, and say that the names
here are from 2.x.

## 2. Is detekt the right tool?

| You want to check | Use |
|---|---|
| Patterns in Kotlin code, complexity, forbidden calls and imports, with feedback in the IDE | detekt |
| Format | detekt with the `ktlint` rule set, or ktlint or Spotless alone. Not two of them |
| Layers and cycles, Java and Kotlin together | ArchUnit |
| "Each class in this package must ...", about Kotlin source | Konsist |
| Something the compiler can do: warnings as errors, `explicitApi()`, modules | **The compiler.** Then no rule is needed |

Look for an existing rule before you write one: `./gradlew detektGenerateConfig` writes all rules with their options.

## 3. Do the work

| Topic | Read |
|---|---|
| Gradle, Maven, `detekt.yml`, forbidden imports and calls, baseline, suppressions, reports. **Read the traps at its end** | [references/config.md](references/config.md) |
| Custom rules, with and without types, and their tests | [references/rules.md](references/rules.md) |
| Coroutine rules: which are on, which need types, a configuration for the coroutine traps, and what no rule finds | [references/coroutines.md](references/coroutines.md) |

For a finding, in this order: fix the code, change the configuration of the rule if the team does not want it like this, suppress one
place with a reason, add it to the baseline. Findings about complexity are about design: split the function by its reasons to change.
Do not cut it into pieces only to get below a number.

## 4. Verify

1. Run the tasks with types: `./gradlew detektMain detektTest`.
2. **Make a new or changed rule report something once.** Add one violation, see the finding, and remove it again. If nothing is
   reported, run it with `--debug` on the command line, or with `detekt { debug = true }`, and look for "requires type resolution".
3. Is "There were N compiler errors found during analysis" in the output? Then types are missing, and findings too. Fix the class
   path.
4. Show new findings to the user with the number for each rule. **Never** raise a limit, switch a rule off or write a new baseline
   only to get a green build.
5. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Rules that do not run: light mode, `excludes`, a path pattern that matches nothing, `config.validation: false`
2. A build that does not fail: `ignoreFailures`, `failOnSeverity`, tasks that CI does not run
3. Baselines that only grow, suppressions without a reason
4. Limits that are so high that they never report
5. Own rules that compare text where they mean a type
6. Rules that nobody in the team wants. Switch them off, in place of many suppressions
