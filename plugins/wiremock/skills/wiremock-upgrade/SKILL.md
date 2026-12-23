---
name: wiremock-upgrade
description: Upgrade WireMock in Maven and Gradle projects - from 2.x (com.github.tomakehurst) to 3.x (org.wiremock), from Spring Cloud Contract WireMock (@AutoConfigureWireMock), which Spring no longer maintains, to wiremock-spring-boot (@EnableWireMock), and toward WireMock 4.0, which is still in beta. Lists what stops building and what silently behaves differently in each step, each tested on real WireMock and Spring Boot versions - the Jetty that Spring Boot manages, templates returned as text, two WireMock versions on one class path, JUnit classes in their own artifact, immutable stub mappings, several Content-Type headers. Use when asked to upgrade WireMock, to leave Spring Cloud Contract, when WireMock does not start after a Spring Boot upgrade, or when WireMock tests fail after a dependency change. To write or review the tests themselves, use wiremock-code.
---

# WireMock upgrade

WireMock keeps its JSON format and most of its Java API between major versions. The changes that hurt are around it:
the artifact, the Jetty version, and what Spring Boot brings with it. **Count the tests, and the requests they verify,
before and after each step.**

## Rules

- **One step at a time:** 2.35 → 3.13, then 4.0 when it is released. Leave Spring Cloud Contract in its own step.
- Change the build first, then the code, in separate commits. The build passes after each commit.
- Never make a test pass by loosening a stub or removing a `verify`. If a stub no longer matches, find out what changed.
- **Do not upgrade production builds to a 4.0 beta.** The betas still change the API. Prepare on 3.13 instead.

## 1. Inspect

1. Find WireMock in the build: `com.github.tomakehurst:wiremock-jre8` (2.x), `org.wiremock:*` (3.x or 4.0),
   `spring-cloud-contract-wiremock`, `org.wiremock.integrations:wiremock-spring-boot`. In Maven,
   `./mvnw dependency:tree -Dincludes=com.github.tomakehurst,org.wiremock` shows all, also the ones that come with
   other libraries. **Two WireMock artifacts in the tree are a problem in themselves**, see `to-3.md`.
2. Find the Java version and the Spring Boot version. WireMock 3 needs Java 11, `wiremock-jetty12` and WireMock 4 need 17.
3. List what needs a decision:

   ```bash
   grep -rlE 'ResponseTemplateTransformer|ResponseDefinitionTransformer|ResponseTransformer\b|AutoConfigureWireMock|WireMockRule|jettySettings|setRequest\(|setResponse\(' \
     --include='*.java' --include='*.kt' .
   ```

4. Run the tests and note their number. **If they fail now, stop and tell the user.**

## 2. Change WireMock

| Step | Guide |
|---|---|
| 2.x → 3.13 | [references/to-3.md](references/to-3.md) |
| Spring Cloud Contract WireMock → `wiremock-spring-boot` | [references/from-spring-cloud-contract.md](references/from-spring-cloud-contract.md) |
| 3.13, before 4.0 | [references/to-4.md](references/to-4.md) |

Search the project for each entry of the guide before you change the version. Then change it, build, fix what the guide
lists, and compare the number of tests.

## 3. Finish the step

Run the tests twice: once as they are, once with one stub broken on purpose, to see that they still check the calls.
Report the old and new versions, the changes, and the number of tests before and after.

## Sources

- [WireMock 3.0.0 release notes](https://github.com/wiremock/wiremock/releases/tag/3.0.0)
- [WireMock 4 beta](https://wiremock.org/docs/v4/) and the [4.0 beta release notes](https://github.com/wiremock/wiremock/releases)
- [Spring Cloud Contract moves to Stubborn.sh](https://spring.io/blog/2026/07/06/spring-cloud-contract-transition-to-stubbornsh)
- [WireMock Spring Boot integration](https://wiremock.org/docs/spring-boot/)
