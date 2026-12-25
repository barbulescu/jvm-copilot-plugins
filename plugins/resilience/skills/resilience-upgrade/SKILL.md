---
name: resilience-upgrade
description: Upgrade retries and circuit breakers of Spring Boot applications in Java and Kotlin - from Spring Retry, which is archived, to the @Retryable, @ConcurrencyLimit and RetryTemplate of Spring Framework 7, and from Spring Boot 3.5 to 4.x with Resilience4j, where spring-boot-starter-aop became spring-boot-starter-aspectj and resilience4j-spring-boot3 became resilience4j-spring-boot4. Maps each attribute, including maxAttempts that counts calls to maxRetries that counts retries, and knows what has no counterpart, such as @Recover. Each step was tested on Spring Boot 3.5 and 4.2. Use when Spring Retry or Resilience4j must move to Spring Boot 4, or when Spring Retry should go. For writing new retries and circuit breakers, use resilience-code.
---

# Upgrade retries and circuit breakers

**The upgrade changes how many calls a retry makes if the numbers are copied.** Spring Retry's `maxAttempts` counts
calls, Spring Framework's `maxRetries` counts retries. Keep or write a test that counts the calls before the upgrade,
see resilience-code, and run it after each step.

## 1. Find what is there

| Found | Step |
|---|---|
| `org.springframework.retry:spring-retry` | 2 |
| `resilience4j-spring-boot3`, `spring-boot-starter-aop` | 3 |
| Spring Boot 3.5 | Upgrade Spring Boot first with the spring-boot skills; Spring Boot 4 does not manage `spring-retry` |

## 2. From Spring Retry to Spring Framework 7

Spring Retry is archived: its README says that Spring Framework 7 superseded it. Spring Boot 4 has no version for it,
so the build fails with `'dependencies.dependency.version' for org.springframework.retry:spring-retry:jar is missing.`

| Spring Retry | Spring Framework 7 |
|---|---|
| `@EnableRetry` | `@EnableResilientMethods` |
| `org.springframework.retry.annotation.Retryable` | `org.springframework.resilience.annotation.Retryable` |
| `retryFor = X.class` | `includes = X.class` |
| `noRetryFor = X.class` | `excludes = X.class` |
| `maxAttempts = 3` (3 calls) | `maxRetries = 2` (3 calls) |
| `backoff = @Backoff(delay = 100, multiplier = 2, maxDelay = 1000)` | `delay = 100, multiplier = 2, maxDelay = 1000` |
| `@Recover` | None: catch the exception in the caller, or use Resilience4j's `fallbackMethod` |
| `org.springframework.retry.support.RetryTemplate` | `org.springframework.core.retry.RetryTemplate` with `RetryPolicy.builder()`; `invoke` since 7.0.3 |
| `@CircuitBreaker` of Spring Retry | Resilience4j `@CircuitBreaker` |
| `spring-boot-starter-aop` for the proxies | Not needed |

Then remove `spring-retry`, and the AOP starter if nothing else needs it.

## 3. Resilience4j from Spring Boot 3.5 to 4.x

| Spring Boot 3.5 | Spring Boot 4.x |
|---|---|
| `resilience4j-spring-boot3` | `resilience4j-spring-boot4`, 2.4.0 or newer |
| `spring-boot-starter-aop` | `spring-boot-starter-aspectj` |
| `resilience4j.*` properties | Unchanged |

Left as it is, `resilience4j-spring-boot3` stops the start with
`Module 'io.github.resilience4j:resilience4j-spring-boot3' is only compatible with Spring Boot 3.x`, and the old starter
fails the build with `'dependencies.dependency.version' for org.springframework.boot:spring-boot-starter-aop:jar is missing.`

## Verify

1. The tests that count the calls pass unchanged.
2. `mvn dependency:tree` or `gradle dependencies` shows no `spring-retry` and no `resilience4j-spring-boot3`.
3. The application starts.

## Sources

- [Spring Retry on GitHub](https://github.com/spring-projects/spring-retry)
- [Spring Framework: resilience features](https://docs.spring.io/spring-framework/reference/core/resilience.html)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
