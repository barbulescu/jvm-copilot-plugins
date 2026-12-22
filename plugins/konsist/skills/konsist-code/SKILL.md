---
name: konsist-code
description: Write, review or refactor Konsist tests for Kotlin projects using only what the project's Konsist version supports. Covers layers with assertArchitecture, rules about Kotlin source such as val and var, visibility, data classes and use cases, suppressions, failure messages, several modules, Gradle builds that skip the test, and rules that always pass because they check nothing. Use when writing or reviewing Konsist tests, when a Konsist test passes but should not, or when asking whether a Konsist feature is available. To change the Konsist version, use konsist-upgrade.
---

# Konsist code

Three rules decide everything here:

1. **The project's Konsist version limits what you may use.** The API changed in almost every version. Never raise it as a side
   effect of another task.
2. **A test is only worth something if it can fail.** An empty list passes every assertion. Use `strict = true`, and see each new
   test fail once.
3. **Konsist reads Kotlin source text, and for dependencies only the imports.** It does not see Java files, and it does not see a
   class that is used with its full name.

If the skill `architecture-tests` is installed and the user wants a ready set of rules for a project, use that one. This skill is
for tests that you write or change yourself.

## 1. Find the versions

| Build | Look for |
|---|---|
| Gradle | `com.lemonappdev:konsist` in the build files and `gradle/libs.versions.toml` |
| Maven | `com.lemonappdev:konsist` in `pom.xml` and the parent |

- Find the Java version of the test task, the Kotlin version, and the test framework. **Use the framework of the project.**
- Find the existing Konsist tests and their module. Do they run in CI? In Gradle, see "The build" in
  [references/patterns.md](references/patterns.md): the test may be skipped although the code has changed.
- Find suppressions: `grep -rn '"konsist\.' --include='*.kt' .`

State the result in one line, for example: "Konsist 0.17.3, Kotlin 2.2, JUnit 5, 9 tests in the module `:konsist-test`."

Versions 1.0.0-beta are pre-releases. If the project does not use one, do not suggest it without saying so.

## 2. Is Konsist the right tool?

| You want to check | Use |
|---|---|
| Kotlin source: `val` or `var`, `internal`, data classes, functions of a class, KDoc, file and package names | Konsist |
| Layers in a project that is only Kotlin | Konsist or ArchUnit. ArchUnit also sees classes that are used with their full name |
| Dependencies in a project with Java and Kotlin, cycles, calls of a method | ArchUnit |
| One pattern in the code, with feedback in the IDE | detekt |
| Something the compiler can do: a Gradle module, `internal`, `sealed`, `explicitApi()` | **The compiler.** Then no test is needed |

## 3. Write the test

Read [references/features.md](references/features.md) for the features by version, and **read the traps at its end** before you
write or review a test. The examples, the build and the choice of rules are in [references/patterns.md](references/patterns.md).

1. Start with the smallest scope that is right, usually `Konsist.scopeFromProduction()`.
2. Filter with `with...()` and `without...()` from `com.lemonappdev.konsist.api.ext.list`.
3. Finish with one assertion and `strict = true`.

## 4. Verify

1. Run the test: `./gradlew :konsist-test:test --tests '*LayersTest' --rerun`, `./mvnw test -Dtest=LayersTest`.
2. **Make it fail once.** Add one violation to the production code, see the test fail with a useful message, and remove it again.
   If it stays green, read the traps.
3. Real violations: show them to the user with the number for each test. The user decides: fix the code, change the rule, or
   suppress. **Never** remove `strict`, widen a package pattern or add a suppression only to get a green build.
4. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Tests that cannot fail or that Gradle skips, see the traps in `features.md`
2. Layers that are used in the code but not declared in the test, and dependencies that the version does not report
3. Files that are not in the scope: other modules, Java
4. Suppressions without a reason
5. Rules that check names where they mean dependencies
6. Rules that the compiler or an existing detekt rule already covers

Mark suggestions that need a newer version as "after upgrading to Konsist N". Do not mix them with the rest.
