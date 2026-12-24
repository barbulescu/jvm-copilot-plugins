# PIT pitfalls

Each row was tested with PIT 1.31.1 and pitest-junit5-plugin 1.2.3 on JDK 25, with the build tool in the last cell: the
Gradle rows with the Gradle plugin 1.19.0 on Gradle 9.9.4. The row about Java 11 was also tested with PIT 1.30.2 on JDK 11
and PIT 1.17.4 on JDK 8.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| JUnit 5 without `pitest-junit5-plugin` | PIT fails with `Please check you have correctly installed the pitest plugin for your project's test library` | Add `pitest-junit5-plugin` | Maven |
| PIT 1.31 on a build that runs on Java 11 | The build fails with `UnsupportedClassVersionError` and `class file version 60.0` | PIT 1.30.2 on Java 11, PIT 1.17.4 on Java 8 | Maven |
| JUnit 6 | `pitest-junit5-plugin` 1.2.3 runs JUnit 6.1 tests | The same plugin for JUnit 5 and 6 | Maven, Gradle |
| A failing test | PIT stops with `tests did not pass without mutation when calculating line coverage. Mutation testing requires a green suite.` | Fix the test, or exclude it and say why | Maven |
| `-DskipFailingTests` on the command line | Ignored: the parameter has no property, and PIT still stops | `<skipFailingTests>true</skipFailingTests>` in the configuration | Maven |
| `-DskipTests` | PIT skips the project too: `Test execution should be skipped (-DskipTests).` | Leave it out of the PIT command | Maven |
| `-DwithHistory` for incremental runs | PIT stops with `History has been enabled but no history plugin has been installed/activated.` since 1.23.0 | Limit the run with `targetClasses` | Maven |
| No `targetClasses` | PIT mutates all packages it finds in the compiled classes, whatever the `groupId` | Set `targetClasses` to the package you work on | Maven |
| Line coverage as the goal | 90% line coverage with 42% of the mutants surviving: the tests run the code without checking it | Read the survivors | Maven, Gradle |
| `mutationThreshold` | The build fails with `Mutation score of 58 is below threshold of 80` | Set it at today's score and raise it | Maven |
| Integration tests in the run | Excluded by `excludedGroups` in the PIT configuration, and also by `excludedGroups` of Surefire | Tag them and exclude the tag | Maven |
| Records | The compact constructor is mutated; the generated accessors, `equals`, `hashCode` and `toString` are not | Test the validation in the constructor | Maven |
| Lombok `@Data` | No mutants in the class, with or without `lombok.addLombokGeneratedAnnotation` | Test the code you wrote, not the generated code | Maven |
| Kotlin data classes | The property getters are mutated; `equals`, `hashCode`, `toString`, `copy`, `componentN` and the null checks of parameters are not | Expect `NO_COVERAGE` on getters that the tests do not call | Maven |
| Kotlin calls to a `(T) -> Unit` function | Not mutated: `invoke` returns `Unit`, not `void`, so no mutant removes the call | Test callbacks without waiting for a survivor | Maven |
| The report path | `target/pit-reports/index.html` and `build/reports/pitest/index.html`, without the timestamp folder of older guides | Open the path without a timestamp | Maven, Gradle |
| The Gradle plugin on Gradle 9.9 | `Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11.` | Nothing to do until a new plugin release | Gradle |
| A run over all packages in every build | Takes hours on a large legacy project | A profile or CI job with `targetClasses` | Rule |
