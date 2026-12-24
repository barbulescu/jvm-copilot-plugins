---
name: java-upgrade
description: Upgrade a Maven or Gradle project to a newer Java version (from 8 up to 25, with notes for 26 to 28), one LTS at a time with a passing build after each step. Lists what stops compiling, what silently behaves differently and which tool versions are needed. Use when asked to upgrade, migrate or raise the Java/JDK version, or when a build or application fails after a JDK change. To use newer syntax without changing the version, use java-code.
---

# Java upgrade

Compile errors are the easy part. Most production problems after an upgrade come from code that still compiles but
behaves differently, so check both lists in each guide.

## Rules

- **One LTS at a time:** 8 → 11 → 17 → 21 → 25. Do not skip a step, even if the target is 25.
- **One kind of change per commit:** tools, Java version, fixes, then new syntax. Never mix them with refactoring.
- **The build passes after each commit.** If it does not, fix it before you continue.
- **Upgrade the library before you add a JVM flag.** `--add-opens` and similar flags are the last choice.
- Never skip or delete a failing test to finish a step. It may be the only sign of changed behavior.

## 1. Inspect

1. Find the current version per module, as described in step 1 of `../java-code/SKILL.md`. Ask for the target if it was
   not given.
2. Find every place that sets a Java version: build files, CI, Dockerfiles, `.sdkmanrc`, `.java-version`, start scripts.
3. Find frameworks that limit the version, above all Spring Boot. Check the range it supports. If a framework upgrade
   is needed first, stop and propose that as its own step.
4. Run the build on the current version. **If it fails now, tell the user and stop:** you could not tell old failures
   from new ones.
5. Scan for JDK internals and removed APIs, with the tools of the **target** JDK:

   ```bash
   jdeps --jdk-internals --multi-release <target> --class-path '<dependencies>' <classes or jar>
   jdeprscan --release <target> --for-removal --class-path '<dependencies>' <classes or jar>
   ```

   Both miss reflection and generated code. A clean result does not prove that everything works.

Show the steps you plan and the risks you found, then start.

## 2. Upgrade the tools, still on the old Java version

First versions that support each Java release:

| | 11 | 17 | 21 | 25 | 26 | 27 |
|---|---|---|---|---|---|---|
| Gradle, to run on it | 5.0 | 7.3 | 8.5 | 9.1.0 | 9.4.0 | 9.8.0 |
| Lombok | 1.18.4 | 1.18.22 | 1.18.30 | 1.18.40 | 1.18.46 | 1.18.48 |
| JaCoCo | 0.8.3 | 0.8.8 | 0.8.11 | 0.8.14 | 0.8.15 | 0.8.16 |

- Gradle 9 itself needs Java 17 or newer to run. It can still compile for older versions with a toolchain.
- Byte Buddy, which Mockito and Hibernate use, needs 1.17.5 for Java 25. Upgrade the library that brings it in, not Byte
  Buddy alone.
- `Unsupported class file major version N` means a tool is too old. Java version = N - 44, so 69 is Java 25.
- Also check: Maven compiler and Surefire plugins, Error Prone, SpotBugs, the Sonar scanner, Kotlin, the APM agent.

Build and commit.

## 3. Raise the version

Read only the guide for this step:

| Step | Guide |
|---|---|
| 8 → 11 | [references/to-11.md](references/to-11.md) |
| 11 → 17 | [references/to-17.md](references/to-17.md) |
| 17 → 21 | [references/to-21.md](references/to-21.md) |
| 21 → 25 | [references/to-25.md](references/to-25.md) |
| 25 → 26, 27, 28 | [references/to-28.md](references/to-28.md) |

1. Search the project for each entry in the guide before you build. Report which ones apply.
2. Set the version with `release`, not with `source` and `target`:
   - Maven: `<maven.compiler.release>21</maven.compiler.release>`. With the Spring Boot parent, set `<java.version>`.
   - Gradle: `java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }`
   - **Moving from 8:** `release` hides JDK-internal classes such as `sun.misc.Unsafe`. Replace their use.
3. Change CI, Docker images and scripts in the same commit.
4. Fix the errors, then run all tests, not only the unit tests.
5. Start the application and read the first lines of the log. Each `WARNING` from the JVM is an error in a later version.

For many modules, OpenRewrite saves work. Its recipes are `org.openrewrite.java.migrate.Java8toJava11`, `UpgradeToJava17`,
`UpgradeToJava21` and `UpgradeToJava25`, in `rewrite-migrate-java`. They also modernize code, so review the diff and commit it
separately. Ask before you add the plugin to the build. The openrewrite-run skill says which versions you can use without an
account, and how to run a recipe without changing the build.

## 4. Check the behavior

Tests often miss these. Check each one that applies, and say which you could not check:

- Dates, numbers and currencies as text: in files, messages, API responses and user interfaces
- Text files and `getBytes()` without a charset
- TLS connections to old servers. **A patch update can break these too:** security changes are also delivered to older
  Java versions
- Serialized data in caches, sessions and queues while old and new versions run side by side
- Memory and garbage collection in the container, with the real limits

## 5. Finish the step

Report: the old and new version, tool upgrades, the fixes, flags that you added and when they can go, and what was not
checked. Continue with the next step only when the user wants it; ideally this one runs in production first.

New language features are optional and come last, as their own change. Use `java-code` for that.

## Sources

- Release notes: `https://www.oracle.com/java/technologies/javase/<version>-relnote-issues.html`
- Migration guide: `https://docs.oracle.com/en/java/javase/<version>/migrate/`
- Tools: [Gradle](https://docs.gradle.org/current/userguide/compatibility.html),
  [Lombok](https://projectlombok.org/changelog), [JaCoCo](https://www.jacoco.org/jacoco/trunk/doc/changes.html)

Read the release notes of the target version when a problem is not in the guide. The guides list what affects typical
server applications, not every change.
