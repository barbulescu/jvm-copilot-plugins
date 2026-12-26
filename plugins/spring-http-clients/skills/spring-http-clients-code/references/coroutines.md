# HTTP clients in Kotlin coroutines: timeouts and cancellation

Each row was tested on Spring Boot 3.5.16 (Boot 3.5: Kotlin 1.9.25, kotlinx.coroutines 1.8.1) and 4.2.1 (Boot 4.2:
Kotlin 2.4.21, kotlinx.coroutines 1.11.0), against a server that answers after 2 seconds, with a timeout of 300 ms in the
coroutine.

**A coroutine is cancelled, the blocking call in it is not.** `RestClient` blocks its thread, and `withTimeout` only marks
the coroutine as cancelled; the call goes on until the server answers or the read timeout of the client ends it.
`WebClient` is cancelled with the coroutine.

## Rules

- **Give every blocking client a read timeout** (`spring.http.clients.read-timeout`, `spring.http.client.read-timeout` on
  3.5). It is the only limit that works with every request factory.
- **In suspend code, prefer `WebClient` with `awaitBody()`,** or an HTTP interface with `suspend` methods on
  `WebClientAdapter`: a timeout or a failed sibling cancels the request at once.
- **A `RestClient` call in a coroutine goes into `runInterruptible(Dispatchers.IO) { ... }`.** With the JDK client or
  Reactor Netty, the cancellation interrupts it. Catch `ResourceAccessException` as well as the timeout.

Which request factory Spring Boot's `RestClient.Builder` uses decides whether an interrupt works: Apache HttpClient 5 when
it is on the class path, Reactor Netty when `WebClient` brings it, otherwise the JDK client.

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `withTimeout` around a `RestClient` call | The call is not stopped: `withTimeout(300)` returns the body after 2 seconds, without an exception. In `withContext(Dispatchers.IO)`, the `TimeoutCancellationException` comes after 2 seconds | `runInterruptible(Dispatchers.IO) { ... }` with the JDK client or Reactor Netty, the read timeout of the client, or `WebClient` | Boot 3.5, Boot 4.2 |
| `runInterruptible` with Apache HttpClient 5 or `SimpleClientHttpRequestFactory` | The interrupt does not stop the call: it ends after 2 seconds. With the JDK client or Reactor Netty it ends after 300 ms | The read timeout of the client | Boot 3.5, Boot 4.2 |
| `withTimeoutOrNull` around `runInterruptible` | No `null`: the interrupted call throws `ResourceAccessException`, caused by `InterruptedException`. `WebClient` gives `null` | Catch `ResourceAccessException` too, or use `WebClient` | Boot 3.5, Boot 4.2 |
| A blocking call in `async(Dispatchers.IO)` next to a call that fails | `coroutineScope` throws the failure only when the blocking call is over: after 2 seconds instead of 100 ms | `async { runInterruptible(Dispatchers.IO) { ... } }` with the JDK client or Reactor Netty | Boot 3.5, Boot 4.2 |
| A `suspend` method in an HTTP interface on `RestClientAdapter` | `IllegalStateException: Kotlin Coroutines are only supported with reactive implementations` when the client is created | `WebClientAdapter`; the request is cancelled with the coroutine | Boot 3.5, Boot 4.2 |
