---
name: archunit-upgrade
description: Upgrade ArchUnit in Maven and Gradle projects from 0.x to 1.x and up to 1.5, and move its tests from JUnit 4 to JUnit 5 or 6, without losing rules or silently accepting new violations. Covers rules that check nothing after the upgrade, frozen rules and their violation store, layeredArchitecture, the Java version ArchUnit can read, and OpenRewrite. Use when asked to upgrade or raise ArchUnit, when ArchUnit does not support a new Java version, when rules fail or suddenly pass after a change of the version, or when moving to archunit-junit5 or archunit-junit6. To write rules without changing the version, use archunit-code.
---

# ArchUnit upgrade

The compiler finds most of the work. Two things stay silent: rules that no longer see any classes, and frozen rules that accept all
violations of today because their text changed.

## Rules

- **Count before and after:** the number of rules that ran, and the number of violations in the store.
- Change only the version and what it needs. New rules and new features are a separate change.
- Never delete, weaken or freeze a rule to finish the upgrade. New violations after an upgrade are often real ones that the old
  version did not see. Show them to the user.
- All `com.tngtech.archunit` artifacts have the same version.

## 1. Inspect

1. Find the version and the artifacts, the Java version of the compiled classes, and the JUnit version.
2. Choose the target with the table "Newest Java version" in the features of `archunit-code`: 1.4.1 reads Java 25, 1.4.2
   reads 26, 1.5 reads 27. ArchUnit 1.x needs Java 8 to run.
3. Find frozen rules: `grep -rn 'FreezingArchRule\|freeze\.' --include='*.java' --include='*.kt' --include='*.properties' .`
4. Run the rules on the current version. **If they fail now, tell the user and stop.**
5. Save the numbers:

   ```bash
   find . -name 'TEST-*.xml' -exec cat {} + | grep -o '<testcase ' | wc -l   # all tests, after a clean build
   find . -path '*archunit_store*' -type f ! -name stored.rules -exec cat {} + | wc -l   # violations in the store
   ```

## 2. Protect the frozen rules

Do this before every step, if there are frozen rules:

1. The store must be committed and clean.
2. Run with the new version and `-Darchunit.freeze.store.default.allowStoreUpdate=false`.
3. `StoreUpdateFailedException` means: the text of a rule changed, or violations disappeared. Compare the rule texts in
   `stored.rules` with the new ones.
4. If only the text changed, correct the key in `stored.rules`, and keep the file with the violations. If also the text of the
   violations changed, refreeze with `-Darchunit.freeze.refreeze=true` on a commit **without other changes**, and compare the
   number of violations. It must not grow without an explanation.

## 3. Upgrade

| Step | Guide |
|---|---|
| 0.x → 1.0 | [references/to-1.0.md](references/to-1.0.md) |
| 1.0 → 1.5, and JUnit 6 | [references/to-1.5.md](references/to-1.5.md) |

From 0.x, go to 1.0.1 first, then to the target. For each step: change the version, compile, run the rules, compare the numbers,
read the list "Behaves differently", commit.

## 4. Finish

Run one rule against a deliberate violation, see it fail, and remove the violation. Then report: the old and new version, the
number of rules and of frozen violations before and after, new violations that the new version found, and what you did not check.

## Sources

- [Release notes](https://github.com/TNG/ArchUnit/releases)
- [User guide](https://www.archunit.org/userguide/html/000_Index.html)
