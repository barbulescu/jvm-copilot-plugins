---
name: simplify-code
description: Find and remove unused code, and simplify Java and Kotlin code with the patterns that the project's Java or Kotlin version supports, without changing what the code does. Lists for each pattern what to search for, what to write instead, the first version that supports it, and what then behaves differently (unmodifiable lists, exceptions, locale, order, null handling). Covers the tools that find candidates (OpenRewrite, PMD, Error Prone, detekt, the Kotlin compiler), code that looks unused but is called by frameworks or reflection, and replacing Guava, Apache Commons and Lombok with the JDK or the Kotlin standard library. Use when asked to simplify, clean up, modernize or shorten code, to remove dead or unused code, or to review code for needless complexity. For unused Maven dependencies, use simplify-dependencies.
---

# Simplify code

Three rules decide everything here:

1. **The behavior stays the same.** Every pattern in the references lists what behaves differently afterwards. If that
   matters for the code, keep the code. A change of behavior is a fix or a bug, never a simplification: name it and let
   the user decide.
2. **The project's version limits the patterns.** Never raise the Java or Kotlin version as a side effect.
3. **A tool finds candidates, not proof.** Code without a call in the code base can still run: frameworks, reflection,
   serialization and other repositories call it.

## 1. Find the versions

| Build | Java | Kotlin |
|---|---|---|
| Maven | `maven.compiler.release`, `<release>`, then `<source>`; `java.version` with the Spring Boot parent | `kotlin.version`, and `languageVersion` or `apiVersion` of kotlin-maven-plugin if set |
| Gradle | `options.release`, `toolchain.languageVersion`, then `sourceCompatibility` | The version of the Kotlin plugin, and `languageVersion` or `apiVersion` in `compilerOptions` if set |

Check convention plugins in `buildSrc` and `build-logic`, and parent POMs. Modules can differ: use the version of the
module you change. State the result in one line, for example "Java 17 and Kotlin 2.1, from `pom.xml`".

## 2. Agree on the scope

- Only the code the user named. Do not simplify the whole code base as a side effect of another task.
- **Run the tests first.** If they fail, stop and tell the user. If the code you change has no test, write one that pins
  the current behavior first, also for the odd cases: `null`, empty, duplicates, order.
- One kind of change per commit: remove unused code, apply one pattern, replace one library. A reviewer can then check
  each commit for one thing.

## 3. Remove unused code

Read [references/unused.md](references/unused.md): the tools that find unused code in Java and Kotlin, what each one
misses, and the code that frameworks and reflection call without a reference in the code.

## 4. Simplify

Read [references/java.md](references/java.md) or [references/kotlin.md](references/kotlin.md). Each table lists what to
search for, what to write instead, the first version that supports it, and what then behaves differently.

- Use a pattern when the result is clearer, not because the version allows it.
- Read the column "Behaves differently" for each change. If the code depends on it, keep the code, or write the
  difference out.
- OpenRewrite applies many patterns at once. Run one recipe at a time with `dryRun`, and read the patch before you run it.

## 5. Replace libraries

Read [references/libraries.md](references/libraries.md) for Guava, Apache Commons and Lombok. Replace a library call only
when the JDK or the Kotlin standard library call is as short, or when the library can go away completely. Then remove the
dependency with the simplify-dependencies skill.

## 6. Verify

1. Compile and run all tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. Search the whole repository for each name you removed, also in resources, templates and configuration files.
3. Report what you ran and the result. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. Simplifications that changed behavior: the column "Behaves differently" in the references
2. Unused code: private members, parameters, variables, imports; then classes and public members
3. Code that a supported pattern or JDK call makes clearly shorter
4. Library calls that the JDK or the standard library can replace

Mark suggestions that need a newer version as "after upgrading to Java N" or "Kotlin N". Do not mix them with the rest.
