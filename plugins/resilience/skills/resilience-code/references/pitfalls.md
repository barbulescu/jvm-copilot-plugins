# Pitfalls of retries and circuit breakers

Each row was tested on Java 25 with Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2), Resilience4j 2.4.0 and Spring
Retry 2.0.13.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| Spring Framework's `@Retryable` without `@EnableResilientMethods` | The method runs once, without a warning | `@EnableResilientMethods` on a configuration class | Boot 4.2 |
| Spring Retry's `@Retryable` without `@EnableRetry` | The method runs once, without a warning | `@EnableRetry` | Boot 3.5 |
| Resilience4j without the AOP starter | `@Retry`, `@CircuitBreaker` and `@TimeLimiter` do nothing, without a warning: one call, a breaker that counts nothing | `spring-boot-starter-aspectj` on Spring Boot 4, `spring-boot-starter-aop` on Spring Boot 3 | Boot 3.5, Boot 4.2 |
| A call from a method of the same class | No proxy in between: one call | Call it from another bean | Boot 4.2 |
| A field of a bean with `@Retryable`, read from another class | The proxy's own field: `null`, and a `NullPointerException` | Read it through a method | Boot 4.2 |
| `maxRetries` and `maxAttempts` | Spring Framework's `maxRetries = 3`, the default, makes 4 calls; `maxAttempts = 3` of Resilience4j and Spring Retry makes 3 | Count the calls in a test | Boot 3.5, Boot 4.2 |
| `RetryTemplate.execute` | Throws the checked `RetryException: Retry policy for operation '...' exhausted; aborting execution`, with the last exception as its cause | `invoke`, since Spring Framework 7.0.3, throws the last exception as it is | Boot 4.2 |
| `fallbackMethod` on `@CircuitBreaker` with `@Retry` on the same method | No retry: the fallback answers the first failure, one call | `fallbackMethod` on `@Retry` | Boot 3.5, Boot 4.2 |
| A circuit breaker with the defaults | Stays `CLOSED` after 10 failures in a row: it decides only after `minimum-number-of-calls`, 100 | Set the window and the minimum for the traffic of the service | Boot 3.5, Boot 4.2 |
| `@Retry` and `@CircuitBreaker` on the same method | Each attempt counts in the breaker: one call with 3 attempts records 3 failures | Fewer attempts, or a larger minimum; ignore `CallNotPermittedException` in the retry | Boot 3.5, Boot 4.2 |
| An instance name in the properties with a typo | The annotation's instance gets the defaults, without a warning | The same name in the annotation and in `resilience4j.*.instances.<name>` | Boot 4.2 |
| A fallback without the `Throwable` parameter | Not used: the caller gets the exception | The method's parameters plus a `Throwable` or a subclass | Boot 3.5, Boot 4.2 |
| `@TimeLimiter` on a method that returns a value | `IllegalReturnTypeException: ... has unsupported by @TimeLimiter return type. CompletionStage expected.` at the call | Return a `CompletableFuture`, or use the timeout of the client | Boot 4.2 |
| `@ConcurrencyLimit` | Waits: two calls of 300 ms with a limit of 1 take 600 ms | `policy = REJECT` throws `InvocationRejectedException` at once | Boot 4.2 |
| `runCatching`, or `try` and `catch`, inside a method with `@Retryable`, `@Retry` or `@CircuitBreaker` | The proxy sees no exception: one call and no retry, and the breaker counts each failure as a success, `CLOSED` with 0 failed calls after 10 failures | Let the exception leave the method and catch it in the caller, outside the proxy: `runCatching { prices.price(sku) }` there makes all 4 calls first | Boot 4.2 |
| A Kotlin class without the `kotlin-spring` plugin | Spring cannot subclass the final class, and the context does not start | The `kotlin-spring` compiler plugin, or `open` | Boot 4.2 |
| `spring-boot-starter-aop` or `spring-retry` on Spring Boot 4 | `'dependencies.dependency.version' for org.springframework.boot:spring-boot-starter-aop:jar is missing.` | `spring-boot-starter-aspectj`; Spring Framework's `@Retryable` instead of Spring Retry | Boot 4.2 |
| `resilience4j-spring-boot3` on Spring Boot 4 | `Module 'io.github.resilience4j:resilience4j-spring-boot3' is only compatible with Spring Boot 3.x` | `resilience4j-spring-boot4` | Boot 4.2 |
