# Coroutine rules

Tested with detekt 2.0.0-alpha.8, Kotlin 2.5.0 and kotlinx.coroutines 1.9.0. `tests/detekt/VerifyCoroutines.main.kts` in
the repository of this plugin runs detekt on code that breaks each rule and on code that follows them, with the default
configuration and with the one below, in light and in full mode.

**The coroutine rules that are on by default all need types: `./gradlew check` runs none of them.** Run `detektMain` and
`detektTest`, see [config.md](config.md). Of the ten rules, only `GlobalCoroutineUsage` works without types, and it is off
by default.

## The rules

| Rule | Reports | Default | Needs types |
|---|---|---|---|
| `InjectDispatcher` | `Dispatchers.IO`, `Default` or `Unconfined` written in the code: `Dispatcher IO is used without dependency injection.` | On | Yes |
| `RedundantSuspendModifier` | `suspend` on a function without a suspending call | On | Yes |
| `SleepInsteadOfDelay` | `Thread.sleep()` in a suspend function | On | Yes |
| `SuspendFunWithFlowReturnType` | `suspend` on a function that returns a `Flow` | On | Yes |
| `GlobalCoroutineUsage` | `GlobalScope` | Off | No |
| `SuspendFunSwallowedCancellation` | `catch (e: Exception)` or `runCatching` around a suspend call that does not rethrow `CancellationException` | Off | Yes |
| `SuspendFunInFinallySection` | A suspend call in `finally` outside `withContext(NonCancellable)` | Off | Yes |
| `SuspendFunWithCoroutineScopeReceiver` | `suspend fun CoroutineScope.refresh()`: write a suspend function with `coroutineScope { }`, or a plain extension that launches | Off | Yes |
| `CoroutineLaunchedInTestWithoutRunTest` | A `@Test` that launches coroutines outside `runTest` | Off | Yes |
| `MissingStackTraceRecoverable` | An exception class with fields, such as `class OrderFailed(val orderId: Long)`: when it is rethrown in another coroutine, the stack trace recovery of kotlinx.coroutines cannot copy it | Off | Yes |

## Switch them on

With these rules and two forbidden calls, detekt finds these traps of the coroutine page of kotlin-code: `catch (e: Exception)`
or `runCatching` around a suspend call, a suspend call in `finally`, `GlobalScope`, `runBlocking` and `withTimeout`.
`InjectDispatcher`, which is on by default, also finds `Dispatchers.Unconfined`. `MissingStackTraceRecoverable` is left out:
it reports each exception class with a field, such as an id, and a stack trace is a matter of debugging, not of behavior.

```yaml
# detekt: coroutines
coroutines:
  GlobalCoroutineUsage:
    active: true
  SuspendFunSwallowedCancellation:
    active: true
  SuspendFunInFinallySection:
    active: true
  SuspendFunWithCoroutineScopeReceiver:
    active: true
  CoroutineLaunchedInTestWithoutRunTest:
    active: true
style:
  ForbiddenMethodCall/coroutines:
    active: true
    excludes: ['**/src/test/**']
    methods:
      - value: 'kotlinx.coroutines.runBlocking'
        reason: 'Blocks the thread. Call the suspend function, or use runBlocking only in main and in tests.'
      - value: 'kotlinx.coroutines.withTimeout'
        reason: 'Its exception ends a coroutine silently. Use withTimeoutOrNull and handle null.'
```

- The name after the slash keeps an existing `ForbiddenMethodCall` configuration as it is. Suppress it on `main` with
  `@Suppress("ForbiddenMethodCall/coroutines")`.
- `InjectDispatcher` reports each `Dispatchers.IO` in production code. Inject the dispatcher in a constructor, or set
  `dispatcherNames` to `['Unconfined']` if the team does not want that.

## What no rule finds

| Trap | Instead |
|---|---|
| `launch(Job())` or `launch(SupervisorJob())` | kotlinx.coroutines 1.11 makes the compiler warn: treat warnings as errors |
| `try` around `await()` inside `coroutineScope`, `CoroutineExceptionHandler` on a child | Review |
| Blocking calls in suspend functions, other than `Thread.sleep()`: JDBC, `RestClient`, files | Review; a JDBC or HTTP client in a suspend function needs `withContext(Dispatchers.IO)` |
| `limitedParallelism` used as a limit or a lock, `MDC.put` in coroutines, flows collected twice | Review |
