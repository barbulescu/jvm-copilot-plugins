---
name: approval-testing-code
description: Write approval and snapshot tests in Java and Kotlin with ApprovalTests 32 and Selfie 3, in Maven and Gradle - verify text, JSON and combinations of inputs against an approved file, scrub dates and ids, name the file of each parameter, approve inline, and keep CI read-only. Knows the traps, each tested on JUnit 6 and Java 25 - a second verify in one test that fails with ApprovalsDuplicateVerifyException, JSON approvals that need Gson or Jackson on the test classpath, output that depends on the default locale, diff tools that open on a developer machine, the reporter that prints for an AI coding agent, Selfie snapshots that a CI server without CI=true rewrites instead of failing, and where each library puts its files for Kotlin tests. Use when asked to add approval, snapshot or golden master tests, to approve a changed output, or to choose between ApprovalTests and Selfie. To put legacy code under a golden master before refactoring it, use approval-testing-legacy.
---

# Write approval and snapshot tests

**An approval test compares the whole output with an approved copy.** The first run fails and writes the output as a
*received* file; a person reads it and approves it by turning it into the *approved* file, which is committed. Later
runs pass while the output stays the same. Read `references/pitfalls.md` before writing the first test.

## Rules

- **Read before approving.** An approved file is an assertion: approve only output that is right, or, for legacy code,
  that is today's behavior on purpose.
- **Make the output deterministic first:** scrub times, ids and random values; fix the locale.
- **Make the output readable:** one value per line, pretty JSON, labels. The diff of a change is what reviewers read.
- **Commit approved files, never received ones.** Add `*.received.*` to `.gitignore`.
- **CI never approves.** In CI a difference fails the build and nothing is written back.

## 1. Choose the library

| | ApprovalTests | Selfie |
|---|---|---|
| Artifact | `com.approvaltests:approvaltests` 32.2.0 | `com.diffplug.selfie:selfie-runner-junit5` 3.1.2 |
| Runs on | Java 8 class files; JUnit 4, 5 and 6, TestNG | Java 11 class files, brings `kotlin-stdlib` 2.2.21; ran on JUnit 6.1 |
| Where the expected output lives | `<Class>.<method>.approved.txt` next to the test source | A `.ss` file per test class, or inline in the test source |
| How to approve | Move the received file over the approved one | Write `_TODO` after the method name and run the test locally |
| Strength | Combinations of inputs, scrubbers, JSON, reporters for diff tools | Inline literals that the test rewrites; one file per class |

Use ApprovalTests for golden masters of legacy code: its combination approvals cover the inputs of a method in one
file. Use Selfie for many small expected values that read best next to the code.

## 2. Set it up

Add the dependency of `references/patterns.md`, and to `.gitignore`:

```text
*.received.*
```

For JSON, add Gson or use the Jackson helper of the Jackson version on the classpath; ApprovalTests declares both as
optional, and `verifyJson` fails with `NoClassDefFoundError` without them.

## 3. Write the test

The examples are in `references/patterns.md`:

| Output | Call |
|---|---|
| Text or `toString()` | `Approvals.verify(text)` |
| Text with times or ids | `Approvals.verify(text, new Options().withScrubber(...))` with `GuidScrubber`, `DateScrubber.getScrubberFor(example)` or `RegExScrubber` |
| JSON text, such as an HTTP response | `JsonApprovals.verifyJson(json)`: pretty-printed, needs Gson |
| An object as JSON | `JsonJackson3Approvals.verifyAsJson(object)` with Jackson 3, `JsonJacksonApprovals` with Jackson 2 |
| A method over many inputs | `CombinationApprovals.verifyAllCombinations(method, values1, values2, ...)`: one line per combination, also for exceptions |
| One file per parameter of a parameterized test | `new Options().forFile().withAdditionalInformation(parameter)` |
| The expected value in the test source | `new Options().inline(expected)` with a text block |
| A small value, inline | Selfie: `expectSelfie(value).toBe("...")` |
| A larger value in a file | Selfie: `expectSelfie(value).toMatchDisk()` |

## 4. Approve

| Library | First run or a change | Approve |
|---|---|---|
| ApprovalTests | Fails with `Failed Approval` and writes `<Class>.<method>.received.<ext>` | `mv` the received file to `.approved.<ext>`; the message has the command |
| ApprovalTests inline | Writes `<Class>.received.txt`, a copy of the test class with the new text block | Move it over the test source |
| Selfie, missing snapshot | Fails with `Snapshot not found` | Rename `toMatchDisk()` to `toMatchDisk_TODO()`, or `toBe(...)` to `toBe_TODO()`, and run locally: Selfie writes the value and removes `_TODO`. `// selfieonce` at the top of the file writes all snapshots of the file once |
| Selfie, changed value | Fails with `Snapshot mismatch` and a diff | The same |

Review the approved files in the pull request like code.

## 5. Keep CI read-only

| Library | What decides | In CI |
|---|---|---|
| ApprovalTests | The first reporter that works: PIT, the variable `APPROVAL_TESTS_USE_REPORTER`, an AI coding agent, then IntelliJ, a diff tool of the OS, JUnit's `assertEquals`, nothing | Set `APPROVAL_TESTS_USE_REPORTER=org.approvaltests.reporters.QuietReporter`, or `org.approvaltests.reporters.JunitReporter` for the diff in the test report |
| Selfie | `selfie` or `SELFIE` as variable or system property: `interactive`, `readonly` or `overwrite`; else `CI=true` means `readonly` | GitHub Actions and GitLab CI set `CI=true`. Jenkins does not: set `SELFIE=readonly`, or `_TODO` passes and rewrites the workspace |

## 6. Verify

1. Run the tests twice: the second run must pass without a change, else the output is not deterministic.
2. Run them with another default locale, as in `references/pitfalls.md`.
3. Check that `git status` shows no received file and that `.gitignore` covers them.

## Reviews

Flag: an approved file that nobody can read (one long line of JSON, an object hash); times, ids or ports in an approved
file; a received file in the repository; `APPROVAL_TESTS_USE_REPORTER` or a diff tool reporter that approves on its own,
such as `AutoApproveReporter`, in CI; Selfie on a CI server that does not set `CI=true`; approved files for code that
should have a focused assertion instead.

## Sources

- [ApprovalTests.Java](https://github.com/approvals/ApprovalTests.Java)
- [Selfie for the JVM](https://selfie.dev/jvm)
