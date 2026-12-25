---
name: approval-testing-legacy
description: Put legacy Java and Kotlin code under a golden master with ApprovalTests before refactoring it - find the output to capture, choose the inputs from the conditions in the code, scrub what changes between runs, approve today's behavior, and measure with PIT that the golden master notices changes. Covers a method with tangled conditions, text output with times and ids, and a Spring Boot endpoint as JSON on Spring Boot 3.5 and 4.2. Knows the trap that makes PIT report every mutant killed - ApprovalTests refuses a second verify of the same file in one JVM, and PIT reruns the test in one JVM - and how to see which boundaries the inputs miss. Use when legacy code without tests must change, when asked for characterization or golden master tests, or before a refactoring of code nobody understands. To write approval tests for new code, use approval-testing-code.
---

# Put legacy code under a golden master

**A golden master pins what the code does today, right or wrong,** so that a refactoring that changes behavior fails a
test. It needs no understanding of the code, only its output for many inputs. Read the approval-testing-code skill for
the setup, and `references/golden-master.md` for the example.

## Rules

- **Pin, then change.** Do not fix bugs while pinning: approve today's output, then fix the bug in its own commit with an
  approved diff.
- **Choose inputs from the code,** not at random: each value on both sides of each condition.
- **Measure the golden master with PIT** before relying on it: a surviving mutant is a change the golden master would
  not notice.
- **Keep the golden master until focused tests replace it,** then delete it.

## 1. Find the output

| The code | Capture |
|---|---|
| A method that returns a value | The value for each combination of inputs: `CombinationApprovals.verifyAllCombinations` |
| A method that prints or writes a file | The text, with times and ids scrubbed |
| A method that changes state | The state after the call, printed: fields, rows of a table |
| An HTTP endpoint | The response body as JSON, from `MockMvcTester` or a real HTTP call |
| A batch job | The files or rows it writes, sorted |

If the output depends on the clock, a random number or a remote call, scrub it, or pass a fixed `Clock` or a stub
through a seam: a constructor parameter or an overridable method.

## 2. Choose the inputs

Read each condition of the code and take the values on both sides:

| Condition | Values |
|---|---|
| `grams <= 500` | 500 and 501 |
| `grams < 1000` | 999 and 1000 |
| `country.equals("CH")` | `"CH"` and another country |
| A `null` check | `null` and a value |
| A loop or a list | Empty, one, many |
| An exception | A value that throws: the combination prints the exception as the result |

`verifyAllCombinations` takes up to nine arrays and writes one line per combination: `[CH, 500, false] => 7.00`.

## 3. Approve today's behavior

1. Run the test; it fails and writes the received file.
2. Read the received file for output that changes between runs; scrub it.
3. Approve it, run again: the test must pass twice in a row.
4. Commit the test and the approved file before changing any code.

## 4. Measure it with PIT

Allow the second verify of the same file before PIT runs the test again, in each approval test class:

```java
@BeforeEach
void allowRepeatedRuns() {
    Approvals.settings().allowMultipleVerifyCallsForThisClass();
}
```

Without it, every mutant after the first in a PIT process fails with `ApprovalsDuplicateVerifyException` and counts as
killed, whatever the golden master checks. Then run PIT as the pitest-run skill says, on the classes the golden master
covers. Each surviving `ConditionalsBoundaryMutator` is a boundary that the inputs miss: add the two values around it and
approve again. Stop when no mutant survives or the survivors are equivalent.

## 5. Refactor

Change the code in small steps and run the golden master after each. A failure is a change of behavior: undo it, or, if
the change is wanted, approve the new output in its own commit and say why. When the code has focused tests, delete the
golden master.

## Spring Boot

Approve the JSON of an endpoint with `@WebMvcTest` and `MockMvcTester`, as in `references/golden-master.md`, with Gson
as a test dependency for `JsonApprovals.verifyJson`. On Spring Boot 3.5, `WebMvcTest` is in
`org.springframework.boot.test.autoconfigure.web.servlet`; on 4.x in `org.springframework.boot.webmvc.test.autoconfigure`
of `spring-boot-starter-webmvc-test`. For an application whose context does not start in a test, start with the
spring-test-legacy skill.

## Verify

1. The golden master passes twice in a row and with another locale.
2. PIT on the covered classes, with repeated verify allowed: no surviving mutant that is not equivalent.
3. The approved files are committed, the received files ignored.

## Reviews

Flag: a golden master whose inputs were not chosen from the conditions; a mutation score of an approval test without
`allowMultipleVerifyCallsForThisClass`; a bug fixed in the same commit that approves the golden master; a golden master
kept after focused tests cover the code.

## Sources

- [ApprovalTests.Java: test combinations](https://github.com/approvals/ApprovalTests.Java/blob/master/approvaltests/docs/how_to/TestCombinations.md)
- [ApprovalTests.Java: several approved files in one test](https://github.com/approvals/ApprovalTests.Java/blob/master/approvaltests/docs/how_to/MultipleApprovedFilesInOneTest.md)
