---
name: coverage-legacy
description: Use code coverage to add tests to legacy Java and Kotlin applications with few tests - measure what all existing tests cover, rank the classes that change often and that no test runs, pin them before a change, set a threshold at today's value that stops coverage from falling, raise it as tests come, and hold new packages to a higher bar. Works with the JaCoCo CSV report and git, with commands that were tested on a sample repository. Use when a legacy application needs tests and it is unclear where to start, when a team wants a coverage gate without failing every build on day one, or when coverage numbers are used to steer refactoring. To set up JaCoCo or Kover, use coverage-measure.
---

# Add tests to legacy code with coverage

**On legacy code, coverage answers one question: which risky code does no test run?** Risky means it changes often.
Test that code first, and let a threshold keep what you gained. Follow `references/steps.md` for the commands.

## Rules

- **Never write a test only for the number.** A test without an assertion raises coverage and checks nothing; PIT
  finds such tests, see the pitest skills.
- **Never lower the threshold, and never exclude a legacy package to pass it.**
- **Pin behavior before you change it:** a golden master for code that has no tests, see approval-testing-legacy.

## Steps

| Step | What | How |
|---|---|---|
| 1 | Measure all tests that run today | The setup of coverage-measure, with the integration tests and an aggregate report for several modules |
| 2 | Rank the risky untested classes | Changes in the last year times missed lines, from git and `jacoco.csv` |
| 3 | Pin the class at the top before the next change | A characterization test or a golden master |
| 4 | Stop the fall | A rule at today's line coverage, rounded down |
| 5 | Raise the bar | Raise the minimum when coverage rises; a higher minimum for new packages |
| 6 | Check the tests | PIT on the classes from step 2 |

Spring Boot applications whose context does not start in a test: add the first Spring Boot test with spring-test-legacy,
then measure again.

## Verify

1. The ranking shows the classes that change often and have missed lines.
2. The build passes at today's coverage, and fails when a test is removed.
3. A new package below its own minimum fails the build.

## Sources

- [JaCoCo: check goal](https://www.jacoco.org/jacoco/trunk/doc/check-mojo.html)
- [JaCoCo: coverage counters](https://www.jacoco.org/jacoco/trunk/doc/counters.html)
