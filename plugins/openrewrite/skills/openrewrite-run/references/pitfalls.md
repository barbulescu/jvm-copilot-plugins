# OpenRewrite behavior that surprises

Tested with the Maven plugin 6.46.1 on Maven 3.9 and the Gradle plugin 7.39.0 on Gradle 9.9, on Java 25, with a project
of Java 21 and Kotlin 2.5 sources. "Rule" means no test: the row follows from the documentation.

| Pitfall | What happens | Instead | Tested on |
|---|---|---|---|
| `dryRun` | It changes no file, logs the files that would change, and writes `target/rewrite/rewrite.patch` (Gradle: `build/reports/rewrite/rewrite.patch`) | Read the patch, then run `run` | Maven, Gradle |
| `-Drewrite.failOnDryRunResults=true` in CI | Ignored: the build passes although recipes would make changes. The Maven property is `failOnDryRunResults`, without `rewrite.` | `-DfailOnDryRunResults=true`, or `<failOnDryRunResults>` in the plugin's configuration | Maven |
| `failOnDryRunResults` | The build fails with `Applying recipes would make changes` | Use it for recipes that keep code clean, not for migrations | Maven, Gradle |
| A misspelled recipe | The build fails with `Recipe(s) not found` and names the recipe you probably meant | Nothing to do | Maven |
| Code that does not compile | `dryRun` and `run` compile first and fail. `dryRunNoFork` runs, but `RemoveUnusedImports` left the unused import in the file with the error, without a warning | Run recipes on code that compiles | Maven |
| Java recipes on Kotlin files, on Maven | The Kotlin files were parsed without types. `ChangeMethodName` renamed the Java method and its Java callers, not the Kotlin caller: after `run`, Kotlin did not compile with `Unresolved reference` | Check the Kotlin files by hand, and compile | Maven |
| Java recipes on Kotlin files, on Gradle | The Kotlin files had types: `ChangeMethodName` also renamed the Kotlin call | Compile all the same | Gradle |
| `RemoveUnusedImports` on Kotlin files | An unused Kotlin import stayed, on both | Use the Kotlin compiler's warnings, or detekt | Maven, Gradle |
| `exclusions` | The files that match the pattern stay as they are | Exclude generated code | Maven, Gradle |
| The recipe property on Gradle | `-Drewrite.activeRecipe` and `-Drewrite.activeRecipes` both work | Nothing to do | Gradle |
| `rewrite-recipe-bom` 3.38.0, Gradle plugin 7.40.0 and 7.41.0 | They do not resolve without an account: they need `rewrite-bom` 8.91.0, which is not on Maven Central | `rewrite-recipe-bom` 3.37.0 and Gradle plugin 7.39.0, or an account | Maven, Gradle |
| A large recipe, such as a framework upgrade | It also changes style, dependencies and code you did not ask about | Read what it includes, and commit its clean-up apart | Rule |
