# Pitfalls of `runCatching`

`runCatching` catches every `Throwable`, not only the exceptions the code expects. Each row was tested with Kotlin 2.5.0
(Kotlin 2.5), kotlinx.coroutines 1.11.0 and Java 25; the warning also with Kotlin 2.2.21 (Kotlin 2.2).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `runCatching` around a suspend call, such as `runCatching { delay(200) }` | It catches the `CancellationException`: a cancelled coroutine runs on to its end. Each later suspend call throws at once and is caught again: 5 of 5 steps instead of 1 | Catch the exception you expect, or rethrow: `.onFailure { if (it is CancellationException) throw it }` | Kotlin 2.5 |
| `runCatching` around `Thread.sleep` or another blocking call | It catches the `InterruptedException`, which clears the interrupt flag: `shutdownNow()` does not stop the task, and `awaitTermination` runs out | `catch (e: InterruptedException) { Thread.currentThread().interrupt() }`, or let it pass | Kotlin 2.5 |
| `runCatching` around code that can run out of memory or stack | It returns `OutOfMemoryError` and `StackOverflowError` as failures, and the program goes on in an unknown state | `try` with the exceptions you expect | Kotlin 2.5 |
| `runCatching { ... }.map { ... }` | An exception in `map` is not caught: `ArithmeticException: / by zero` leaves the chain | `mapCatching` | Kotlin 2.5 |
| `runCatching { ... }.getOrNull()` | `null`, and the exception is gone: no log, no stack trace, and `null` looks like "no value" | Log in `onFailure` first, or catch the expected exception and return `null` there | Kotlin 2.5 |
| A `runCatching` whose result is not used | The failure is dropped without a trace. Kotlin 2.5 warns: `unused return value of 'runCatching'.`; Kotlin 2.2 compiles it silently | Use the result, or `try` with the exception you expect | Kotlin 2.2, Kotlin 2.5 |

In Spring applications, `runCatching` also hides failures from the transaction and from retries: see the pitfalls of
spring-jdbc-code and resilience-code.
