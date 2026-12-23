---
name: testcontainers-upgrade
description: Upgrade Testcontainers for Java in Maven and Gradle projects - from older 1.x to 1.21.4, which works with Docker Engine 29, and from 1.21 to 2.0, before or together with Spring Boot 4. Lists what stops building and what behaves differently, each tested on real Testcontainers and Spring Boot versions - the artifacts with the testcontainers- prefix, the module classes in their own packages without a type parameter, no constructors without an image, no JUnit 4 rules and no junit:junit, the new Ryuk image for registry mirrors. Use when asked to upgrade Testcontainers, when tests stop finding Docker after a Docker Engine update, or when Testcontainers fails to resolve or compile after a Spring Boot 4 upgrade. To write or review the tests themselves, use testcontainers-code.
---

# Testcontainers upgrade

Testcontainers 2.0 keeps the behavior of 1.21 and changes the names: the artifacts, the packages, the generics. Most of the
work is mechanical. **Count the tests that run, and the tests that are skipped, before and after each step.**

## Rules

- **One step at a time:** older 1.x → 1.21.4, then 2.0.5. Spring Boot 4 in its own step, see `spring-boot-upgrade`.
- Change the build first, then the code, in separate commits. The build passes after each commit.
- **Testcontainers 2 does not need Spring Boot 4.** On Spring Boot 3.5, set `testcontainers.version` to 2.0.5: the tests
  and `@ServiceConnection` work. This makes the Spring Boot step smaller.
- Never make a test pass by skipping it, or by adding `disabledWithoutDocker = true`.

## 1. Inspect

1. Find Testcontainers in the build: `org.testcontainers:*`, and the `testcontainers.version` property under the Spring Boot
   parent. In Maven, `./mvnw dependency:tree -Dincludes=org.testcontainers` shows them all.
2. Find the Spring Boot version and the Docker environment.
3. List what needs a decision:

   ```bash
   grep -rlE 'org\.junit\.(Rule|ClassRule|Test)\b|import org\.testcontainers\.containers\.[A-Za-z]+Container\b|PostgreSQLContainer<|MySQLContainer<|new [A-Za-z]+Container(<>)?\(\)' \
     --include='*.java' --include='*.kt' .
   ```

4. Run the tests and note the number that ran and were skipped. **If they fail now, stop and tell the user.**

## 2. Change Testcontainers

| Step | Guide |
|---|---|
| Older 1.x → 1.21.4 | Change the version. 1.21.4 works with Docker Engine 29; older versions fail with `Could not find a valid Docker environment`. Fix the deprecation warnings: they are the 2.0 changes |
| 1.21 → 2.0 | [references/to-2.0.md](references/to-2.0.md) |

Search the project for each entry of the guide before you change the version. Then change it, build, fix what the guide
lists, and compare the number of tests.

## 3. Finish the step

Run the whole suite. Check that the number of tests that ran is the same, and that no test is skipped that ran before.
Report the old and new versions, the changes, and the number of tests before and after.

## Sources

- [Testcontainers 2.0.0 release notes](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.0)
- [Testcontainers 1.21.4](https://github.com/testcontainers/testcontainers-java/releases/tag/1.21.4),
  [2.0.2](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.2),
  [2.0.3](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.3)
- [Docker Engine 29 release notes](https://docs.docker.com/engine/release-notes/29/)
