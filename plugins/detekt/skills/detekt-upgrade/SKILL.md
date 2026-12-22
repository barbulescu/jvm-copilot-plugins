---
name: detekt-upgrade
description: Upgrade detekt from 1.23 to 2.x in Gradle, Maven and command line builds, or from one 2.0 alpha to the next, without losing rules that silently stop running. Covers the new plugin id and artifacts, renamed and moved rules and keys in detekt.yml, thresholds that change by one, rules that now need type information, baselines that must be created again, reports, suppressions, the ktlint rule set, and custom rules that move to the Kotlin Analysis API. Use when asked to upgrade or migrate detekt, when detekt 1.23 does not run with a new Kotlin version, or when detekt reports nothing or everything after a change of the version. To configure detekt 2 or write rules without changing the version, use detekt-code.
---

# detekt upgrade

detekt stops if the configuration has old names. That is the easy part. Four things change without a message: rules that now need
types are skipped, limits move by one, the old baseline matches nothing, and old names in `@Suppress` have no effect.

## Rules

- **detekt 2 is a pre-release.** On 2026-12-20, the newest version is 2.0.0-alpha.8, and the newest stable version is 1.23.8. Tell the
  user, and check [Maven Central](https://central.sonatype.com/artifact/dev.detekt/detekt-gradle-plugin) for a newer one.
  **Upgrade only if the user agrees.**
- **Compare the findings for each rule before and after,** not only the result of the build.
- Change only the version and what it needs. Do not fix findings, format code or change limits in the same commit.
- Never switch a rule off, raise a limit or set `config.validation: false` to finish the upgrade.

## 1. Inspect

| Needs | 1.23.8 | 2.0.0-alpha.8 |
|---|---|---|
| Java to run it | 8 | 17 |
| Gradle | 6.8.3 | 8.14 |
| Android Gradle plugin | 4 | 8.8.2 |

1. Find the version, all modules with the plugin, the configuration files, the baselines, the reports that other tools read (Sonar,
   Jenkins, GitHub), and the tasks in CI.
2. Find own rules: `detektPlugins(...)` and `META-INF/services/*RuleSetProvider`. Rule sets from others need a version for 2.x.
   If there is none, tell the user **before** you start.
3. Find suppressions with old names:

   ```bash
   grep -rnE 'Suppress.*"(detekt[.:])?(UnusedPrivateMember|UnusedImports|UnnecessaryAbstractClass|MayBeConst|EmptyKtFile|FunctionM(ax|in)Length)"' \
     --include='*.kt' --include='*.kts' .
   ```

4. Run detekt on 1.23.8, with the tasks that CI uses. **If it fails now, tell the user and stop.** One exception: "detekt was compiled
   with Kotlin 2.0.21 but is currently running with ..." comes from a build that forces another Kotlin version. 2.x solves it.
5. Save the numbers. Switch the baseline off for this run, and enable the XML report:

   ```bash
   find . -path '*reports/detekt*' -name '*.xml' -exec grep -ho 'source="detekt\.[^"]*"' {} + | sort | uniq -c > before.txt
   ```

## 2. Upgrade

| Topic | Guide |
|---|---|
| Plugin, configuration, limits, types, baseline, reports, suppressions, and from one alpha to the next | [references/to-2.0.md](references/to-2.0.md) |
| Own rules | [references/custom-rules.md](references/custom-rules.md) |

Order: build files, `detekt.yml`, own rules, full analysis, suppressions, baseline. The baseline is the last step, because it accepts
everything that is reported at this moment.

## 3. Compare

Run the same command as above into `after.txt`, with the baseline switched off, and compare the two files. Explain each difference:

| Difference | Reason |
|---|---|
| A rule is gone | Renamed, or it needs types and only the light task ran |
| A little less | The limit was not lowered by one |
| A new rule | Active by default in 2.x. The user decides: fix, switch off, or baseline |
| Many more from one rule | It knows types now, and finds more. Look at some of them |

## 4. Finish

Make one rule without types and one with types report a deliberate violation through the same command as in CI, then remove the
violations. Report: the old and new version, the findings for each rule before and after, the size of the baseline before and after,
the rules that are new, and what you did not check.

## Sources

- [Migration guide](https://detekt.dev/docs/next/introduction/migration)
- [Changelog of 2.0](https://detekt.dev/changelog-2.0.0)
