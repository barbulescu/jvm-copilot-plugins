# The logged-in user in Kotlin coroutines

Each row was tested over HTTP with Tomcat, HTTP Basic and `@EnableMethodSecurity` on Spring Boot 3.5.16 (Boot 3.5:
Spring Security 6.5.11, Kotlin 1.9.25, kotlinx.coroutines 1.8.1) and 4.2.1 (Boot 4.2: Spring Security 7.2.1, Kotlin
2.4.21, kotlinx.coroutines 1.11.0).

The `SecurityContextHolder` is a thread local. Spring MVC starts a `suspend` handler on the request thread, and after the
first suspension the handler goes on on another thread: `kotlinx.coroutines.DefaultExecutor` after a `delay`, a thread of
the client after a call. **The user stays behind, and `@PreAuthorize` refuses a user who may do it.** WebFlux with
`@EnableReactiveMethodSecurity` does not have this problem: it keeps the user in the Reactor context.

## Rules

- **Take the user as a parameter:** `@AuthenticationPrincipal user: UserDetails` or `principal: Principal`. Spring resolves it
  on the request thread, before the handler runs.
- **Call `@PreAuthorize` methods before the first suspension,** or keep the user on every thread: on Boot 4.2 with context
  propagation, on Boot 3.5 with the element below.
- **No `@PostAuthorize` with `returnObject` on a `suspend` function.** Check the object in the function, with the user as a
  parameter, or keep the function without `suspend`.

On Boot 4.2, context propagation keeps the user: add `spring-boot-reactor` and `io.micrometer:context-propagation` and set
`spring.reactor.context-propagation=auto`, as the coroutine page of spring-web-code shows. Spring Security registers its
context for it. On Boot 3.5, create this element at the start of the handler, before the first suspension:

```kotlin
// coroutines: security element
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import org.springframework.security.core.context.SecurityContext
import org.springframework.security.core.context.SecurityContextHolder

class SecurityContextElement(
    private val securityContext: SecurityContext = SecurityContextHolder.getContext(),
) : ThreadContextElement<SecurityContext>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SecurityContextElement>

    override fun updateThreadContext(context: CoroutineContext): SecurityContext =
        SecurityContextHolder.getContext().also { SecurityContextHolder.setContext(securityContext) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: SecurityContext) =
        SecurityContextHolder.setContext(oldState)
}
```

```kotlin
@PostMapping("/orders/{id}/cancel")
suspend fun cancel(@PathVariable id: Long) = withContext(SecurityContextElement()) {
    orders.cancel(id)
}
```

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `SecurityContextHolder` in a `suspend` handler after the first suspension, or inside `withContext(Dispatchers.IO)` | `authentication` is `null` | `@AuthenticationPrincipal` or a `Principal` parameter; for code further down, context propagation on Boot 4.2 or `SecurityContextElement` on Boot 3.5 | Boot 3.5, Boot 4.2 |
| A `@PreAuthorize` method called after the first suspension | 401 for a user who has the role: there is no user on that thread. Called before the first suspension, it decides right: 403 for a user without the role, 200 for one with it | Call it before the first suspension, or keep the user as in the first row | Boot 3.5, Boot 4.2 |
| `@PostAuthorize` with `returnObject` on a `suspend` function | 500 for every user, also for the owner: the expression gets the `Mono` that Spring's proxy makes of the call. `Property or field 'owner' cannot be found on object of type 'reactor.core.publisher.MonoOnErrorResume'` | Check the object in the function, or keep the function without `suspend` | Boot 3.5, Boot 4.2 |
| `spring.reactor.context-propagation=auto` to keep the user | Boot 3.5: no effect, Spring Framework 6.2 does not propagate into coroutines. Boot 4.2: no effect without `spring-boot-reactor` and `io.micrometer:context-propagation`; with them, the user is there after a suspension, in `withContext(Dispatchers.IO)` and for `@PreAuthorize` | Boot 4.2: add both. Boot 3.5: `SecurityContextElement` | Boot 3.5, Boot 4.2 |
