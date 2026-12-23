---
name: spring-test-upgrade
description: Upgrade Spring tests in Java and Kotlin with Spring Boot - from @MockBean and @SpyBean to @MockitoBean and @MockitoSpyBean (Spring Boot 3.4+), and from Spring Boot 3.5 to 4.x, where the test slices moved to new packages and modules, test starters replace spring-boot-starter-test, TestRestTemplate and RestTestClient need an annotation, @Mock fields are no longer set in Spring tests and unused contexts pause. Covers the changes that compile but behave differently, each tested on Spring Boot 3.5 and 4.2 - @MockitoBean in a @TestConfiguration is ignored, @MockitoSpyBean does not create a missing bean, @Mock fields are null, a @WebMvcTest without the security test starter does not start. Use when upgrading Spring Boot in a project with tests, when replacing @MockBean, or when tests break after a Spring Boot upgrade. For the application code use spring-boot-upgrade, for JUnit junit-upgrade, to write tests spring-test-code.
---

# Upgrade Spring tests

**Replace `@MockBean` before the upgrade to Spring Boot 4.** `@MockitoBean` exists from Spring Boot 3.4, so the tests can
move on 3.4 or 3.5 and pass there. Spring Boot 4.0 then removes `@MockBean` and `@SpyBean`, moves the test slices and
splits the test dependencies, and the build shows each of those as a compile error. The changes to look for are the ones
that compile: mocks that are no longer mocks, and fields that stay null.

## Rules

- **Upgrade the tests in steps,** each with a green build: first `@MockitoBean` on Spring Boot 3.4 or 3.5, then Spring
  Boot 4.
- **Compare the number of tests and of contexts** before and after each step: the cache statistics in
  `spring-test-code` show the contexts.
- **Do not hide a failure** with `@Disabled`, a looser assertion or `@DirtiesContext`.
- The application code has its own skill, `spring-boot-upgrade`, and JUnit has `junit-upgrade`.

## 1. Inspect

1. Find the Spring Boot version, and the test dependencies: `spring-boot-starter-test`, `spring-security-test`, and
   the slices that the tests use.
2. Find what the steps change:

```bash
grep -rlE "@(MockBean|SpyBean)\b|org\.springframework\.boot\.test\.(autoconfigure|mock|web\.client)|TestRestTemplate|@Mock\b|@Captor\b|SpringRunner|SpringJUnit4ClassRunner" src/test
```

3. Run the tests, and write down the number of tests and of contexts.

## 2. Upgrade in steps

| From | To | Guide |
|---|---|---|
| `@MockBean`, `@SpyBean` on Spring Boot 3.4 or 3.5 | `@MockitoBean`, `@MockitoSpyBean` | `references/mockito-bean.md` |
| Spring Boot 3.5 | Spring Boot 4.0, 4.1 or 4.2 | `references/to-4.0.md` |

Before Spring Boot 3.4, upgrade Spring Boot first: the `spring-boot-upgrade` skill. `@MockBean` works up to 3.5.

## 3. Verify

- Run the whole suite on each step. The number of tests must stay the same, and the number of contexts should not grow.
- Search for the patterns of step 1 again: none should be left after the last step.
- Read the build warnings: `TestRestTemplate` and `@AutoConfigureTestRestTemplate` are deprecated in Spring Boot 4.2, and
  the JUnit 4 runners in Spring Framework 7.

## Report

List the steps, the files and the number of changes in each step, the tests and contexts before and after, and the
changes you could not make.

## Sources

- [Spring Boot 4.0 Migration Guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Boot 3.4 Release Notes](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.4-Release-Notes),
  [Spring Boot 4.2 Release Notes](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.2-Release-Notes)
- [Spring Framework 7.0 Release Notes](https://github.com/spring-projects/spring-framework/wiki/Spring-Framework-7.0-Release-Notes)
- [Spring Framework: Bean overriding in tests](https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/bean-overriding.html)
