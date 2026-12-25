# Pitfalls of code coverage

Each row was tested on Java 25 with JaCoCo 0.8.16 and Maven 3.9.16 (Maven), JaCoCo in Gradle 9.9.4 (Gradle), Kover
0.9.11 in Gradle 9.9.4 (Kover Gradle) or in Maven (Kover Maven), and Lombok 1.18.32, 1.18.34 and 1.18.48 on Java 21
(Lombok).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| An `argLine` of its own in surefire | The agent is gone: `Skipping JaCoCo execution due to missing execution data file`, and `jacoco:check` passes | `<argLine>@{argLine} -Xmx512m</argLine>` | Maven |
| A module without tests | No execution data: `Skipping JaCoCo execution due to missing execution data file`, and the rule passes | Know that a rule does not prove that a module has tests; look at the aggregate report | Maven |
| `@{argLine}` in a build without JaCoCo, such as a profile that is off | `The forked VM terminated without properly saying goodbye`: java gets `'@{argLine}'` as an argument | An empty `<argLine></argLine>` in `<properties>` | Maven |
| A JaCoCo older than the Java version of the classes | JaCoCo 0.8.12 on Java 25: `Unsupported class file major version 69`; the tests pass and the report fails | JaCoCo 0.8.14 or newer for Java 25 | Maven |
| Report `excludes` with dots | `com.acme.core.Shipping*` excludes nothing, without a warning | Paths of class files: `com/acme/core/Shipping*` | Maven |
| Rule `includes` with slashes | `com/acme/shop` matches no package, and the check says `All coverage checks have been met.` | Names: `com.acme.shop` | Maven |
| Tests in one module that run code in another | The module's own report shows that code as missed: 2 of 6 lines, where all tests cover 5 | `report-aggregate` in a module that depends on all others | Maven |
| Integration tests with failsafe | JaCoCo counts them without more goals: failsafe reads the same `argLine`, and `report` runs after them in `verify` | Nothing; run `verify`, not `test` | Maven |
| The Gradle `jacoco` plugin alone | `./gradlew build` passes with a rule at 0.80 and coverage at 0.25: no report, no verification | `finalizedBy(tasks.jacocoTestReport)` and `tasks.check { dependsOn(tasks.jacocoTestCoverageVerification) }` | Gradle |
| The report formats of Gradle | Only HTML: Sonar finds no XML | `reports { xml.required = true }` | Gradle |
| The JaCoCo version of Gradle | Gradle 9.9 uses 0.8.15 | `jacoco { toolVersion = "0.8.16" }` | Gradle |
| Kover's Maven plugin with failsafe | Integration tests are not measured: 75 % of the branches where JaCoCo finds 100 % | JaCoCo when integration tests matter | Kover Maven |
| The same Kotlin code with JaCoCo and with Kover | JaCoCo finds 50 % of the lines, Kover 42.9 % | Measure again and set the minimum again after a switch | Gradle, Kover Gradle |
| An upgrade to Lombok 1.18.34 or newer | Coverage goes up: Lombok marks its code with `@lombok.Generated`, and JaCoCo leaves it out; 1.18.32 counted it | Expect the jump; `lombok.addLombokGeneratedAnnotation = false` in `lombok.config` counts it again | Lombok |
| An annotation named `Generated` | JaCoCo leaves out the method, even if a person wrote it | Use it only on generated code | Maven |
| The Kover Gradle plugin 0.9.11 on Gradle 9.9 | Warns `The Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11.` | Nothing until Gradle 11 | Kover Gradle |
