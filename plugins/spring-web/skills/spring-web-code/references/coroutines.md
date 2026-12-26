# Suspend controllers in Spring MVC

Each row was tested over HTTP with Tomcat on Spring Boot 3.5.16 (Boot 3.5: Kotlin 1.9.25, kotlinx.coroutines 1.8.1,
Java 21) and 4.2.1 (Boot 4.2: Kotlin 2.4.21, kotlinx.coroutines 1.11.0, Java 25).

Spring MVC starts a `suspend` handler on the request thread with `Dispatchers.Unconfined`. Up to the first suspension it
runs like any handler. After it, the code runs on the thread that resumed it: `kotlinx.coroutines.DefaultExecutor` after
a `delay`, a thread of the client after a call. **The thread locals stay behind: the MDC, the `SecurityContextHolder`,
the `RequestContextHolder`.** Spring Boot 4.2 can carry some of them; 3.5 cannot. For the security context, read the
coroutine page of spring-security-code. For the traps of coroutines themselves, read the one of kotlin-code.

## Rules

- **Take what you need from the request as parameters:** `UriComponentsBuilder`, `HttpServletRequest`, a header, the
  principal. Spring resolves them before the handler runs.
- **Start the handler with `withContext(MDCContext())`** when the logs need what a filter put into the MDC.
- **Each blocking call in `withContext(Dispatchers.IO)`:** JDBC, `RestClient`, files.
- **Set `spring.mvc.async.request-timeout`** to the time the clients wait. It is the only thing that cancels the
  coroutine.

The dependencies of a Kotlin MVC application with `suspend` handlers, on Boot 4.2 with context propagation:

```xml
<!-- coroutines: boot 4.2 -->
<dependency>
  <groupId>org.jetbrains.kotlinx</groupId>
  <artifactId>kotlinx-coroutines-reactor</artifactId>
</dependency>
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-reactor</artifactId>
</dependency>
<dependency>
  <groupId>io.micrometer</groupId>
  <artifactId>context-propagation</artifactId>
</dependency>
```

With `spring.reactor.context-propagation=auto`, Spring Framework 7 adds a `PropagationContextElement` to the coroutine.
It carries what is registered in the `ContextRegistry`. Spring Security registers its context there; the MDC needs an
accessor with the keys:

```kotlin
// coroutines: mdc accessor
import io.micrometer.context.ContextRegistry
import io.micrometer.context.integration.Slf4jThreadLocalAccessor
import org.springframework.context.annotation.Configuration

@Configuration
class MdcPropagation {
    init {
        ContextRegistry.getInstance().registerThreadLocalAccessor(Slf4jThreadLocalAccessor("requestId"))
    }
}
```

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A `suspend` handler without `kotlinx-coroutines-reactor` | The application starts. Each call of a `suspend` handler answers 500 with `NoClassDefFoundError: org/reactivestreams/Publisher` | Add `org.jetbrains.kotlinx:kotlinx-coroutines-reactor`; Spring Boot manages the version | Boot 3.5, Boot 4.2 |
| The MDC of a filter after the first suspension | The `requestId` is gone from the log lines after a `delay` or a suspending call: they run on `kotlinx.coroutines.DefaultExecutor` | `suspend fun find(...) = withContext(MDCContext()) { ... }` with `kotlinx-coroutines-slf4j` | Boot 3.5, Boot 4.2 |
| `ServletUriComponentsBuilder.fromCurrentRequest()` or `RequestContextHolder` after the first suspension | 500 with `IllegalStateException: No current ServletRequestAttributes`, also with context propagation | A `UriComponentsBuilder` or `HttpServletRequest` parameter | Boot 3.5, Boot 4.2 |
| A blocking call after the first suspension: JDBC, `RestClient`, `Thread.sleep` | It blocks `kotlinx.coroutines.DefaultExecutor`, the thread that ends every `delay` of the application: while one request blocks for a second, a `delay(50)` in another request takes more than 500 ms | `withContext(Dispatchers.IO) { ... }` around each blocking call | Boot 3.5, Boot 4.2 |
| A client that gives up | The coroutine runs to its end. Only `spring.mvc.async.request-timeout` cancels it: 503 for the client, `CancellationException` in the coroutine | Set the property to the time the clients wait | Boot 3.5, Boot 4.2 |
| `spring.reactor.context-propagation=auto` to keep the MDC | Boot 3.5: no effect, Spring Framework 6.2 does not propagate into coroutines. Boot 4.2: no effect without `spring-boot-reactor` and `io.micrometer:context-propagation`, which `spring-boot-starter-webmvc` does not bring; with them, the MDC survives only with a registered `Slf4jThreadLocalAccessor` | Boot 4.2: the dependencies and the accessor above. Boot 3.5: `MDCContext()` | Boot 3.5, Boot 4.2 |
