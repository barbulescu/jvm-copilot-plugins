# Coroutines

Structured concurrency, cancellation and timeouts, dispatchers, context such as the MDC, and flows. The rules first,
then the traps: each row was tested on Java 25 with Kotlin 2.5.0 and kotlinx.coroutines 1.8.1 (Coroutines 1.8, the
version of Spring Boot 3.5) and 1.11.0 (Coroutines 1.11, the version of Spring Boot 4.2).

## Rules

- **Every coroutine has an owner** that waits for it and cancels it: `coroutineScope` inside a suspend function, or the
  scope of a component that is cancelled when the component stops. Never `GlobalScope`, never a `Job()` passed to
  `launch` or `async`.
- **Parallel calls:** `coroutineScope { ids.map { async { load(it) } }.awaitAll() }`. If one fails, the others are
  cancelled. Use `supervisorScope` only where the other results are still useful, and catch inside each `async`.
  `async { ... }.await()` right after each other runs nothing in parallel: call the suspend function.
- **Catch inside the coroutine** with the exceptions you expect. `CoroutineExceptionHandler` is a last resort for
  logging, on the scope of a component.
- **Pick the dispatcher by the work:** `Dispatchers.Default` for computing, `Dispatchers.IO` for blocking calls,
  `Dispatchers.IO.limitedParallelism(n)` for blocking calls that need more or fewer threads than 64, such as JDBC with
  a pool of `n` connections. Inject the dispatcher where tests must control it.
- **A suspend function does not block its caller:** wrap blocking calls in `withContext(Dispatchers.IO)`, or in
  `runInterruptible(Dispatchers.IO)` when a timeout must stop them.
- **Timeouts:** `withTimeoutOrNull`, and handle `null`. A blocking call needs its own timeout too.
- **Limits and locks:** `Semaphore(n).withPermit { }` and `Mutex().withLock { }`, not `limitedParallelism`. State
  that one coroutine owns needs no lock.
- **Thread-local values travel as context elements:** `MDCContext()` from `kotlinx-coroutines-slf4j` for the MDC,
  `ThreadLocal.asContextElement()` for your own.
- **Flows:** `flow { }` emits from one coroutine; `channelFlow { }` when producers run in parallel. Share a cold flow
  with `stateIn` or `shareIn` when several collectors need it. Values in a `StateFlow` are immutable. Expose the
  `StateFlow`, not the `MutableStateFlow`: from Kotlin 2.4 with an explicit backing field,
  `val state: StateFlow<Int>` and `field = MutableStateFlow(0)`, before that with `_state.asStateFlow()`.
- **Tests:** `runTest` from `kotlinx-coroutines-test`; see the Kotlin page of the junit-code skill.

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `try` around `await()` inside `coroutineScope` | The failed `async` also fails the scope: the `catch` runs, but `coroutineScope` throws the exception anyway, and its other children are cancelled | `supervisorScope`, or catch inside the `async` block and return a fallback | Coroutines 1.8, Coroutines 1.11 |
| `try` around `launch` | Catches nothing: `launch` returns at once, and the exception fails the parent scope later | Catch inside the `launch` block | Coroutines 1.8, Coroutines 1.11 |
| `CoroutineExceptionHandler` on a `launch` inside `coroutineScope` or `withContext` | Never called: the exception goes to the parent, and `coroutineScope` throws it. The handler works only on a root coroutine and on a direct child of `supervisorScope` or of a `SupervisorJob` | Catch inside the coroutine; put the handler on the scope of a component | Coroutines 1.8, Coroutines 1.11 |
| `GlobalScope.launch`, `launch(Job())` or `launch(SupervisorJob())` | The coroutine has no parent: the caller does not wait for it, cancelling the caller does not stop it, and its exception goes to the uncaught exception handler, `Exception in thread "DefaultDispatcher-worker-1"` on `System.err`, not to the logger. Coroutines 1.11 warns about a `Job` argument: `Passing a Job to coroutine builders breaks structured concurrency` | Launch in the scope that owns the work | Coroutines 1.8, Coroutines 1.11 |
| `withTimeout` around a blocking call, such as `Thread.sleep`, JDBC or `RestClient` | No timeout: `withTimeout(100) { Thread.sleep(1000); "done" }` returns `"done"` after one second. Inside `withContext(Dispatchers.IO)` it throws `TimeoutCancellationException`, also only after the second | `runInterruptible(Dispatchers.IO) { ... }` for calls that stop when interrupted; the client's own timeout for the others, such as a JDBC query timeout or an HTTP read timeout | Coroutines 1.8, Coroutines 1.11 |
| `withTimeout` in a coroutine that does not catch it, such as in `launch` | `TimeoutCancellationException` is a `CancellationException`: the coroutine ends as cancelled, without the `CoroutineExceptionHandler` and without a log line, and the parent goes on | `withTimeoutOrNull`, and handle `null` | Coroutines 1.8, Coroutines 1.11 |
| `catch (e: Exception)` around a suspend call | It catches the `CancellationException`: a cancelled coroutine runs on, 5 of 5 steps instead of 1. The same for `runCatching`, see [run-catching.md](run-catching.md) | Catch the exceptions you expect, or rethrow `CancellationException` first, or call `ensureActive()` in the `catch` | Coroutines 1.8, Coroutines 1.11 |
| A loop that computes without suspending, or with `delay(0)` | `cancel()` does not stop it: 10 of 10 rounds | `ensureActive()` or `yield()` in each round: it stops at the end of the round | Coroutines 1.8, Coroutines 1.11 |
| A suspend call in the `finally` block of a cancelled coroutine | It throws `CancellationException` at once: the cleanup after it does not run | `withContext(NonCancellable) { ... }` in the `finally` block | Coroutines 1.8, Coroutines 1.11 |
| `runBlocking` with `async` around blocking calls | `runBlocking` runs its coroutines on one thread: 3 calls of 300 ms take 900 ms | `async(Dispatchers.IO)` | Coroutines 1.8, Coroutines 1.11 |
| `runBlocking` inside a coroutine, such as in a suspend function | It blocks the thread. When the work it waits for needs the same dispatcher, it never ends: one coroutine on `limitedParallelism(1)`, or twice as many coroutines as cores on `Dispatchers.Default` | Call the suspend function, or `withContext`; `runBlocking` only in `main`, in tests and at the border to blocking code | Coroutines 1.8, Coroutines 1.11 |
| More than 64 blocking calls at once on `Dispatchers.IO` | `Dispatchers.IO` has 64 threads: 100 calls of 300 ms take two rounds | `Dispatchers.IO.limitedParallelism(100)`, a view with its own limit that can go beyond 64 | Coroutines 1.8, Coroutines 1.11 |
| `limitedParallelism(n)` to limit calls, or `limitedParallelism(1)` as a lock | It limits threads, not coroutines: 10 coroutines that suspend inside all run at once, and on one thread a read and write around a `delay` counts 1 instead of 100. Only blocking calls are limited | `Semaphore(n).withPermit { }` to limit calls, `Mutex().withLock { }` as a lock | Coroutines 1.8, Coroutines 1.11 |
| `MDC.put` before `withContext` or `launch` with another dispatcher, or inside a coroutine that has `MDCContext()` | The value is `null` on the other thread. With `MDCContext()`, the coroutine sets the map it captured at the next dispatch, and the new value is lost | `withContext(MDCContext())` after `MDC.put`, from `kotlinx-coroutines-slf4j` | Coroutines 1.8, Coroutines 1.11 |
| `Dispatchers.Unconfined`, which Spring MVC uses for `suspend` controllers | After `delay`, the coroutine runs on the thread `kotlinx.coroutines.DefaultExecutor`, which resumes every `delay` and timeout. A blocking call there holds them all up: a `delay(50)` elsewhere takes 500 ms | `withContext(Dispatchers.IO)` around blocking calls | Coroutines 1.8, Coroutines 1.11 |
| `emit` inside `launch` or `withContext` in `flow { }` | `IllegalStateException`: `Flow invariant is violated` | `channelFlow { launch { send(item) } }` for producers in parallel, `flowOn(Dispatchers.IO)` for another dispatcher | Coroutines 1.8, Coroutines 1.11 |
| A cold `flow { }` collected twice | Its block runs twice, with each call in it: two HTTP calls for two collectors | `stateIn(scope)` or `shareIn(scope, SharingStarted.Lazily, replay = 1)` in a scope that lives as long as the data | Coroutines 1.8, Coroutines 1.11 |
| `catch { }` meant for errors of `collect { }` | `catch` sees only errors upstream: an exception in `collect { }` escapes | Do the work in `onEach { }` before `catch { }`, then `collect()` | Coroutines 1.8, Coroutines 1.11 |
| A mutable value in a `MutableStateFlow`, changed in place and set again | The same instance is equal to itself: collectors see only the first state | Immutable values, and `update { it + item }` | Coroutines 1.8, Coroutines 1.11 |
| An explicit backing field, `field = MutableStateFlow(0)`, in place of `_state.asStateFlow()` | The property returns the `MutableStateFlow` itself: it is read-only only for the compiler, and `(counter.state as MutableStateFlow<Int>).value = 42` sets it from outside. `asStateFlow()` returns a read-only wrapper, where the cast throws `ClassCastException` | Keep `asStateFlow()` where other code must not set the value, such as in a library | Coroutines 1.8, Coroutines 1.11 |

For coroutines in Spring, see the coroutines pages of spring-web-code (`suspend` controllers in Spring MVC),
spring-security-code (the logged-in user), spring-jdbc-code (transactions), spring-http-clients-code (cancelled calls)
and opentelemetry-code (spans and trace IDs). The coroutine page of detekt-code shows which of these traps detekt finds.
