---
name: archunit-code
description: Write, review or refactor ArchUnit rules for Java and Kotlin projects using only what the project's ArchUnit version supports. Covers layers, dependencies between packages, cycles, modules and features, custom conditions, frozen rules with a violation store, JUnit 4, 5 and 6, and rules that always pass because they check nothing. Use when writing or reviewing ArchUnit tests, when a rule passes but should not, when a frozen rule or its store causes trouble, or when asking whether an ArchUnit feature is available. To change the ArchUnit version, use archunit-upgrade.
---

# ArchUnit code

Three rules decide everything here:

1. **The project's ArchUnit version limits what you may use,** and also which Java version it can read. Never raise it as a side
   effect of another task.
2. **A rule is only worth something if it can fail.** A typo in a package name gives a rule that is always green. See each new
   rule fail once.
3. **ArchUnit sees bytecode, and only the classes that were imported.** What is not in the class files, or not on the test class
   path, is not checked, and nobody tells you.

If the skill `architecture-tests` is installed and the user wants a ready set of rules for a project, use that one. This skill is
for rules that you write or change yourself.

## 1. Find the versions

| Build | Look for |
|---|---|
| Maven | `com.tngtech.archunit` in `pom.xml` and the parent: `./mvnw dependency:tree -Dincludes=com.tngtech.archunit` |
| Gradle | `com.tngtech.archunit` in the build files and `gradle/libs.versions.toml` |

- Which artifact? `archunit` alone is called from a normal `@Test`. `archunit-junit4`, `archunit-junit5` and `archunit-junit6` add
  `@AnalyzeClasses` and `@ArchTest`. **Use what the project uses.**
- Compare the Java version of the **compiled classes** with the table in [references/features.md](references/features.md). If it
  is too new, ArchUnit skips the classes.
- Find `archunit.properties`, the store of frozen rules (`archunit_store`, or `freeze.store.default.path`), and the existing rules.

State the result in one line, for example: "ArchUnit 1.4.1 with archunit-junit5, Java 21, 12 rules, 3 of them frozen."

## 2. Is ArchUnit the right tool?

| You want to check | Use |
|---|---|
| Dependencies between packages, layers, cycles, in Java and Kotlin | ArchUnit |
| Inheritance, annotations that stay in the class file, calls of a method | ArchUnit |
| Kotlin source: `val` or `var`, `internal`, data classes, KDoc, file names | Konsist or detekt |
| Imports and calls in Kotlin, with feedback in the IDE | detekt |
| Something the compiler can do: a separate Gradle or Maven module, `private`, package-private, a sealed type | **The compiler.** Then no test is needed |

## 3. Write the rule

Read [references/features.md](references/features.md) for the features by version, and **read the traps at its end** before you
write or review a rule.

| Topic | Read |
|---|---|
| Layers, dependencies, cycles, modules, custom conditions, frozen rules, Kotlin | [references/patterns.md](references/patterns.md) |
| Which rules are worth it, low coupling and high cohesion, exceptions, baselines | [references/design.md](references/design.md) |

Look in `GeneralCodingRules`, `Architectures`, `SlicesRuleDefinition` and `ModuleRuleDefinition` before you write a condition
yourself.

## 4. Verify

1. Run the rule: `./mvnw test -Dtest=ArchitectureTest`, `./gradlew test --tests '*ArchitectureTest'`.
2. **Make it fail once.** Add one forbidden dependency to the production code, see the rule fail with a useful message, and remove
   it again. If it stays green, read the traps.
3. Real violations: show them to the user with the number for each rule. The user decides: fix the code, change the rule, or
   record a baseline. **Never** widen a package pattern, add `allowEmptyShould(true)` or ignore a class only to get a green build.
4. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Rules that never run or cannot fail, see the traps in `features.md`
2. Classes that are not imported: other modules, a Java version that is too new, a wrong root package
3. Frozen rules: a store that is not committed, or that CI may change
4. Rules that check names where they mean dependencies
5. Missing `because(...)`, rules nobody can explain
6. Own code where the library already has the rule

Mark suggestions that need a newer version as "after upgrading to ArchUnit N". Do not mix them with the rest.
