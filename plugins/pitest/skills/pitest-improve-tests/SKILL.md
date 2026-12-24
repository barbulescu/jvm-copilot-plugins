---
name: pitest-improve-tests
description: Write the tests that kill the mutants PIT reports as surviving or without coverage, in Java and Kotlin, and decide which survivors are equivalent and need no test. Knows, for each default mutator, the change PIT made and the test that notices it - a case at the boundary, both sides of a condition, an assertion on the value or the side effect - and the cases where a survivor means a redundant line or dead code to remove instead of a test to add. Covers legacy code without tests, where characterization tests pin today's behavior first. Tested with PIT 1.31 on JDK 25. Use when asked to improve tests after a PIT run, to kill surviving mutants, to raise a mutation score, or to make legacy tests check what they run. To set up and run PIT, use pitest-run.
---

# Kill surviving mutants

A surviving mutant is a change to the code that no test noticed. Each one asks a question: **is this a missing test, a
weak assertion, or code that does nothing?** Read `references/examples.md` for a class whose weak test kills 2 of 16
mutants and whose improved test kills all of them.

## Rules

- **One survivor at a time:** read the mutant, write the smallest test that fails with it, run PIT again.
- **Assert the result, not only that the code ran.** A test without an assertion kills almost nothing.
- **Test behavior, not the mutant:** name the test after the rule it checks, never after the mutator.
- **Remove code before testing it:** a survivor on a line that changes nothing is a line to delete.
- **Leave equivalent mutants alone:** say why each one cannot be killed, and do not lower the threshold for them.

## 1. List the survivors

Read `target/pit-reports/mutations.xml` or `build/reports/pitest/mutations.xml`. Group the mutants with the status
`SURVIVED` or `NO_COVERAGE` by class and method, with the line, the mutator and the description. Start with the
classes that matter most to the business, not with the easiest.

## 2. Find the test that kills each one

| Mutator | What PIT changed | The test that kills it |
|---|---|---|
| `ConditionalsBoundaryMutator` | `>` to `>=`, `<=` to `<` | A case exactly at the boundary: the limit itself |
| `NegateConditionalsMutator` | `>` to `<=`, `==` to `!=` | A case on each side of the condition |
| `MathMutator` | `+` to `-`, `*` to `/` | An assertion on the computed value, with operands where the operators give different results |
| `PrimitiveReturnsMutator` | The returned number becomes 0 | An assertion on a result that is not 0 |
| `EmptyObjectReturnValsMutator` | The returned list, string, `Optional` or boxed number becomes empty or 0 | An assertion on the content |
| `NullReturnValsMutator` | The returned object becomes `null` | An assertion on the object |
| `BooleanTrueReturnValsMutator` | The method returns `true` | A case that returns `false` |
| `BooleanFalseReturnValsMutator` | The method returns `false` | A case that returns `true` |
| `VoidMethodCallMutator` | A call to a `void` method is removed | An assertion on the side effect: a fake that records the call, or the state after it |
| `InvertNegsMutator` | `-x` becomes `x` | An assertion on the sign |

A `NO_COVERAGE` mutant needs a test that runs the line at all. A for loop's counter is not mutated: PIT leaves out
changes that would make the loop endless.

## 3. Or change the code

| Survivor | What it means | What to do |
|---|---|---|
| A removed call that changes nothing, such as a log line | The call is not behavior | Leave it, or assert it if the log is a requirement |
| A boundary that gives the same result on both sides | An equivalent mutant: `if (value > 100) return 100;` returns 100 for 100 either way | Leave it and say why |
| A condition that is always true or always false | Dead code | Remove the branch |
| A value computed and never used | Dead code | Remove it |

## 4. Legacy code without tests

1. **Pin today's behavior** with characterization tests: call the code with typical and edge inputs, and assert what it
   returns today, even when it looks wrong. Write a comment on a result that looks wrong, and ask.
2. **Run PIT on the class** and kill the survivors with more cases.
3. **Refactor only with the tests green**, and run PIT again: a refactoring must not let new mutants survive.

## 5. Kotlin

The same tests work. PIT mutates the property getters of a data class, but not `equals`, `hashCode`, `toString`,
`copy`, `componentN` or the null checks of parameters. **A call to a `(T) -> Unit` function is not mutated:** its
`invoke` returns `Unit`, not `void`, so `VoidMethodCallMutator` does not remove it. Test such callbacks without waiting
for PIT to ask.

## 6. Verify

1. Run PIT again on the class: every survivor you worked on is `KILLED`, or listed as equivalent with the reason.
2. Report the score before and after, the tests added, the code removed, and the equivalent mutants.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. Tests without an assertion, or with `assertNotNull` as the only one
2. Tests named after a mutator instead of a rule
3. Survivors on dead code that got a test instead of a removal
4. Equivalent mutants without a reason
5. A threshold lowered to make the build pass

## Sources

- [PIT mutators](https://pitest.org/quickstart/mutators/), [PIT FAQ](https://pitest.org/faq/)
