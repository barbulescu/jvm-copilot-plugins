---
name: resilience-code
description: Write and review retries, circuit breakers, concurrency limits and fallbacks for calls to other services in Spring Boot 3.5 and 4.x, in Java and Kotlin - with Spring Framework 7's @Retryable, @ConcurrencyLimit and RetryTemplate, Resilience4j 2.4, or Spring Retry on Spring Boot 3.5 - and test them by counting the calls. Knows the traps, each tested on Spring Boot 3.5 and 4.2 - @Retryable without @EnableResilientMethods or @EnableRetry and Resilience4j without AspectJ, which do nothing silently, maxRetries that counts retries where maxAttempts counts calls, a fallback on @CircuitBreaker that switches off @Retry, a breaker that needs 100 calls before it opens, an instance name with a typo, a fallback without its Throwable, calls from the same class, runCatching inside the guarded method, and @TimeLimiter on a method without a CompletionStage. Use when a call to another service needs a retry, a breaker or a limit, or when reviewing one. To move from Spring Retry or Spring Boot 3.5 to 4.x, use resilience-upgrade.
---

# Make calls to other services resilient

**A retry, a circuit breaker or a limit that does not run looks exactly like one that does.** Each needs a proxy,
and most switch off without an error. Write a test that counts the calls for each one. Read `references/pitfalls.md`
before the first annotation, and `references/patterns.md` for the code.

## Rules

- **A timeout on every remote call first:** a retry without a timeout waits as long as the slowest call, times the
  attempts. See spring-http-clients for the timeouts of the HTTP clients.
- **Retry only what can succeed on a second try and is safe to repeat:** a read, or a write with an idempotency key;
  never a 400 or a validation error.
- **Back off and add jitter,** so that many instances do not retry at the same moment.
- **Put the fallback on the outermost annotation,** and only where a default answer is correct for the caller.
- **Count the calls in a test,** for the success, the retries and the error that must not be retried.

## 1. Find the state

| What | Where |
|---|---|
| Spring Boot and Spring Framework | Spring Boot 4.x has Spring Framework 7 with `@Retryable` and `@ConcurrencyLimit` in `spring-context` |
| Spring Retry | `org.springframework.retry:spring-retry`, `@EnableRetry`; archived, see resilience-upgrade |
| Resilience4j | `resilience4j-spring-boot3` or `resilience4j-spring-boot4`, properties `resilience4j.*` |
| AOP | `spring-boot-starter-aop` (Spring Boot 3) or `spring-boot-starter-aspectj` (Spring Boot 4): Resilience4j and Spring Retry need it |
| Timeouts | The HTTP client's connect and read timeouts |

## 2. Choose the tool

| Need | Spring Boot 4.x | Spring Boot 3.5 |
|---|---|---|
| Retry with backoff | `@Retryable` of Spring Framework | Resilience4j `@Retry`, or Spring Retry |
| Retry in code, not on a method | `org.springframework.core.retry.RetryTemplate` | Resilience4j `Retry.decorateSupplier` |
| At most n calls at once | `@ConcurrencyLimit` | Resilience4j `@Bulkhead` |
| Circuit breaker, rate limiter, time limiter | Resilience4j | Resilience4j |

Spring Framework 7 needs no AspectJ; Resilience4j and Spring Retry do.

| Spring Framework 7 feature | Since |
|---|---|
| `@Retryable`, `@ConcurrencyLimit`, `@EnableResilientMethods`, `RetryTemplate.execute` | 7.0 (Spring Boot 4.0) |
| `RetryTemplate.invoke` | 7.0.3 (Spring Boot 4.0.2) |
| `@Retryable(timeout = ...)` | 7.0.2 (Spring Boot 4.0.1) |
| `@ConcurrencyLimit(policy = REJECT)` | 7.0.3 (Spring Boot 4.0.2) |
| `@ConcurrencyLimit(accessTimeout = ...)` | 7.1.1 (Spring Boot 4.2.1) |

## 3. Write it

| Case | How |
|---|---|
| Retry a call | `@Retryable(includes = ..., maxRetries = 2, delay = 100, multiplier = 2, jitter = 20)` on a public method of a bean, called from another bean |
| Stop calling a failing service | Resilience4j `@CircuitBreaker` with a window that fits the traffic: `minimum-number-of-calls` 100 by default |
| Retry and circuit breaker | `@Retry` and `@CircuitBreaker` on the same method: each attempt counts in the breaker; ignore `CallNotPermittedException` in the retry |
| Limit parallel calls | `@ConcurrencyLimit(4)` waits; `policy = REJECT` throws `InvocationRejectedException` |
| A default answer | `fallbackMethod` on `@Retry`, with the same parameters plus a `Throwable` |

## 4. Test it

Replace the client with a mock, let it fail n times, and verify the number of calls; see the test in
`references/patterns.md`. Test also that an error that must not be retried is called once.

## 5. Review

| Look for | Why |
|---|---|
| `@Retryable` and no `@EnableResilientMethods` or `@EnableRetry` | Runs once |
| Resilience4j or Spring Retry without the AOP starter | Runs once |
| A call from the same class | No proxy, runs once |
| `fallbackMethod` on `@CircuitBreaker` next to `@Retry` | No retry: the fallback answers first |
| An instance name in the properties that is not on any annotation | The annotation gets the defaults |
| A retry of a POST without an idempotency key | Duplicates orders, payments, mails |

## Verify

1. A test shows the number of calls for success, for each retry and for an error without retry.
2. A test opens the circuit breaker with the configured window and sees `CallNotPermittedException` or the fallback.
3. Each remote call has a timeout.

## Sources

- [Spring Framework: resilience features](https://docs.spring.io/spring-framework/reference/core/resilience.html)
- [Resilience4j: getting started with Spring Boot](https://resilience4j.readme.io/docs/getting-started-3)
- [Resilience4j on GitHub](https://github.com/resilience4j/resilience4j)
