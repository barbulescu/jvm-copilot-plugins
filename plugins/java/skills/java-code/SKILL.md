---
name: java-code
description: Write, review or refactor Java code using only what the project's Java version (8 to 28) supports, with strong design rules (single responsibility, high cohesion, low coupling). Detects the version per module, then picks language features and APIs from a compiler-verified table. Use when writing or reviewing Java, modernizing Java code without changing the Java version, or asking whether a Java feature or API is available. To raise the Java version itself, use java-upgrade.
---

# Java code

Two rules decide everything here:

1. **The project's Java version limits what you may use.** Never use a newer feature, and never raise the version as a
   side effect of another task.
2. **Design comes before syntax.** New syntax in a class with three responsibilities is still a bad class.

## 1. Find the Java version

Read the build files of the module you are changing. The first match wins:

| Build | Look for, in this order |
|---|---|
| Maven | `maven.compiler.release` or `<release>`, then `<source>`/`<target>`, then `java.version` (Spring Boot parent). Check parent POMs and profiles. |
| Gradle | `options.release`, then `sourceCompatibility`/`targetCompatibility`, then `toolchain.languageVersion`. Check convention plugins in `buildSrc` and `build-logic`. |
| Neither | `.java-version`, `.sdkmanrc`, the CI file, the Docker base image |

- `java -version` shows what is installed, not what the project targets. Do not use it as evidence.
- Modules can differ. Use the version of the module you edit. A library's version is a promise to its users.
- **With `source`/`target` but no `release`, the compiler accepts newer JDK APIs that then fail at runtime** with
  `NoSuchMethodError`. Stay within the target version and suggest switching to `release`.
- Sources conflict or nothing is found: ask.

State the result in one line, for example: "Java 17, from `maven.compiler.release` in `pom.xml`."

## 2. Pick features

Read [references/features.md](references/features.md). It lists each feature with the first version that supports it and
what to use before that.

- Use a feature when it makes the code clearer, not because it is available.
- Preview and incubator features need `--enable-preview` or `--add-modules`, and may change in every release. Use them
  only if the build already enables them or the user asks.
- Match the style of the surrounding code. Do not modernize code outside the task.

## 3. Design

Read [references/design.md](references/design.md) before you add a class, split one, or review a design. In short:

- **Single responsibility:** one reason to change per class. Name the reasons; two names means two classes.
- **High cohesion:** methods of a class use the same fields. Code that changes together lives together, packaged by
  feature.
- **Low coupling:** depend on few, stable types. Pass what is needed, not the object that contains it.
- **No speculative abstraction:** an interface needs a second implementation or a boundary to protect.

## 4. Verify

1. Compile and run the tests with the project's own wrapper (`./mvnw`, `./gradlew`), for the changed module first.
2. Check that no API is newer than the target version. With `release` set, the compiler does this for you.
3. Report what you ran and the result. If you could not run it, say so.

## Reviews

Report problems in this order, each with the file, the line and the consequence:

1. Wrong behavior, including the traps at the end of `features.md`
2. Code that does not work on the project's Java version
3. Responsibility, cohesion and coupling
4. Older style where a supported feature would be clearly better

Mark suggestions that need a newer version as "after upgrading to Java N". Do not mix them with the rest.
