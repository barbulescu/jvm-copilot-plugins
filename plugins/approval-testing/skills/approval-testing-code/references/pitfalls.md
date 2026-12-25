# Pitfalls of approval and snapshot tests

Each row was tested with ApprovalTests 32.2.0, Selfie 3.1.2 and JUnit 6.1.3 on Java 25, with Maven unless the last cell
says Gradle; Source means the row was read from the library's code.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| Output with the current time or a new id | The second run fails: the received file differs from the approved one | Scrub them: `GuidScrubber`, `DateScrubber.getScrubberFor(example)`, `RegExScrubber` | Maven |
| Numbers or dates formatted with the default locale | On a machine with a German locale, `String.format("%.2f", 7.0)` prints `7,00` and the approved file no longer matches | Set `user.language` and `user.country` for the test JVM: `argLine` of Surefire, `systemProperty` of Gradle's `test` task | Maven, Gradle |
| Two `verify` calls for the same file, such as a parameterized test | The second fails with `ApprovalsDuplicateVerifyException`: `By default, ApprovalTests only allows one verify() call per test.` | `new Options().forFile().withAdditionalInformation(parameter)` | Maven |
| `JsonApprovals` without Gson | `NoClassDefFoundError: com/google/gson/...` | Add Gson as a test dependency | Maven |
| `JsonJackson3Approvals` without Jackson 3 | `NoClassDefFoundError: tools/jackson/core/JacksonException` | Use the helper of the Jackson version on the classpath: `JsonJacksonApprovals` for Jackson 2 | Maven |
| No reporter set, on a developer machine | ApprovalTests opens the first diff tool it finds, such as IntelliJ, Beyond Compare or FileMerge | Fine locally; in CI set `APPROVAL_TESTS_USE_REPORTER` | Source |
| `APPROVAL_TESTS_USE_REPORTER=org.approvaltests.reporters.JunitReporter` | The test fails with an `AssertionFailedError` that has both texts, and logs `To approve run : mv -f ...` | Use it in CI for a readable diff in the test report | Maven |
| Tests run by an AI coding agent | With a variable such as `CLAUDECODE`, `CURSOR_AGENT` or `GEMINI_CLI` set, ApprovalTests prints `APPROVAL TEST FAILED` with the approved and received paths and an `approve_with: mv -f ...` line, and opens no tool | Read the received file before running the `mv` | Maven |
| Line endings | An approved file with CRLF still matches output with LF | Nothing to do | Maven |
| Received files in git | Reviews show output that nobody approved | `*.received.*` in `.gitignore`; the JSON one ends in `.received.json` | Rule |
| Selfie, `toMatchDisk()` without a snapshot | Fails with `Snapshot not found`, also locally | `toMatchDisk_TODO()` or `// selfieonce` at the top of the file, then run locally | Maven |
| Selfie with `CI=true` | Read-only: `toBe_TODO()` fails with `Can't call toBe_TODO in readonly mode!` | Approve locally and commit | Maven |
| Selfie on a CI server without `CI=true`, such as Jenkins | Interactive: `toBe_TODO()` passes and rewrites the test in the workspace | Set `SELFIE=readonly` in the CI job | Maven |
| Selfie in a project with Java and Kotlin tests | The `.ss` file of a Kotlin test goes to `src/test/java`, the first of `src/test/java`, `src/test/kotlin`, `src/test/groovy`, `src/test/scala` and `src/test/resources` that exists | Expect it there | Maven |
| A Kotlin test name in backticks | The approved file name has the spaces: `ReceiptKotlinTest.prints the items.approved.txt` | Works; quote the name in shell commands | Maven |
