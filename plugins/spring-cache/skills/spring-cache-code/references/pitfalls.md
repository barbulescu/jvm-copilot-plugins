# Pitfalls of caches with Spring and Caffeine

Each row was tested on Java 25 with Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2), Caffeine 3.2.4 and 3.3.1. A
probe counts how often the method body really ran.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `@Cacheable` without `@EnableCaching` | The method runs every time, without a warning | `@EnableCaching` on a configuration class | Boot 3.5, Boot 4.2 |
| A call from a method of the same class | No proxy in between: the method runs every time | Call it from another bean | Boot 3.5, Boot 4.2 |
| A `final` method | The proxy cannot override it: the method runs every time. A package-private method is cached | Not `final`; a `private` method can only be called from its own class, see the row above | Boot 3.5, Boot 4.2 |
| A Kotlin class without the `kotlin-spring` plugin | The context does not start: `Cannot subclass final class` | The `spring` compiler plugin in Maven or Gradle | Boot 4.2 |
| `key = "#id"` in classes compiled without `-parameters` | `IllegalArgumentException: Null key returned for cache operation`, at the call | `spring-boot-starter-parent` sets `-parameters`; set it in a build without it, or write `#p0` | Boot 3.5, Boot 4.2 |
| Two methods on one cache with the same parameters and no `key` | The default key is made of the parameters only: the second method gets the first one's value, or a `ClassCastException` | A cache for each method, or a `key` that tells them apart | Boot 3.5, Boot 4.2 |
| Two methods without parameters on one cache | Both use the same empty key: the second returns the first one's value | A cache for each method | Boot 3.5, Boot 4.2 |
| `@CacheEvict` on a method with more parameters than the `@Cacheable`, without `key` | The key is made of all its parameters: nothing is evicted | `key = "#id"`, the same as the `@Cacheable` | Boot 3.5, Boot 4.2 |
| `@CachePut` on a method that returns another type than the `@Cacheable` of the same cache | It puts its own result: the next read throws `ClassCastException` | Return the cached type, or `@CacheEvict` | Boot 3.5, Boot 4.2 |
| A key class without `equals` and `hashCode` | Every call misses and adds an entry | A record, or `equals` and `hashCode` | Boot 3.5, Boot 4.2 |
| A method that returns `null` | The `null` is cached: the method runs once | `unless = "#result == null"` | Boot 3.5, Boot 4.2 |
| `unless = "#result == null"` on a method that returns `Optional` | `#result` is the content: an empty `Optional` is not cached | Nothing, it is what most callers want | Boot 3.5, Boot 4.2 |
| A cached value that the caller changes | The next caller gets the changed object: Caffeine keeps the object, not a copy | Records, immutable collections, or copies | Boot 3.5, Boot 4.2 |
| No Caffeine on the class path | Spring Boot uses `ConcurrentMapCacheManager`: no size limit, no time to live | Add Caffeine | Boot 3.5, Boot 4.2 |
| `spring.cache.cache-names` | Only those caches exist: `IllegalArgumentException: Cannot find cache named '...'` for any other | All names in the list, or no list | Boot 3.5, Boot 4.2 |
| `spring.cache.caffeine.spec` | Applies to every cache created by name, not to the caches registered with `registerCustomCache` | A registered cache for each cache that needs its own settings | Boot 3.5, Boot 4.2 |
| `weakKeys` in the spec | Keys are compared with `==`: a `long` id of 7 hits, an id of 70000 never does | Leave it out | Boot 3.5, Boot 4.2 |
| `refreshAfterWrite` in the spec | `IllegalStateException: refreshAfterWrite requires a LoadingCache` | `expireAfterWrite` | Boot 3.5, Boot 4.2 |
| `setAllowNullValues(false)` | A method that returns `null` throws `IllegalArgumentException: Cache '...' is configured to not allow null values but null was provided` | `unless = "#result == null"` on those methods | Boot 3.5, Boot 4.2 |
| Many requests for the same missing key at once | Each runs the method: 8 threads, 8 calls | `sync = true`: 8 threads, 1 call | Boot 3.5, Boot 4.2 |
| `sync = true` with `unless` | `IllegalStateException: A sync=true operation does not support the unless attribute`, at the call | One or the other | Boot 3.5, Boot 4.2 |
| A method that returns `CompletableFuture` or `Mono` | `IllegalStateException: No Caffeine AsyncCache available: set CaffeineCacheManager.setAsyncCacheMode(true)` | `spring.cache.caffeine.cache-mode=async` on Spring Boot 4.2, `setAsyncCacheMode(true)` in a customizer on 3.5; methods that return a value still work | Boot 3.5, Boot 4.2 |
| `spring.cache.caffeine.cache-mode=async` on Spring Boot 3.5 | Ignored: the same `No Caffeine AsyncCache available` | The customizer | Boot 3.5 |
| A Kotlin `suspend` function | Cached with Caffeine in both modes, unlike `Mono`: the key is the parameters without the `Continuation`, the cache holds the result | Nothing | Boot 4.2 |
| `@CacheEvict` on a method called inside a transaction | It evicts before the commit; a request that reads before the commit caches the old value again | `TransactionAwareCacheManagerProxy`. On a method with its own `@Transactional`, the eviction came after the commit | Boot 3.5, Boot 4.2 |
| Several instances of the service | Each has its own cache: an eviction on one leaves the old value on the others | A time to live that the data can be stale for | Boot 3.5, Boot 4.2 |
| A Caffeine cache without `recordStats` | Micrometer registers only `cache.size`, no hits or misses | `recordStats` in the spec or the builder | Boot 3.5, Boot 4.2 |
| A cache created by name at the first call | No metrics: Spring Boot binds only the caches that exist at the start | `spring.cache.cache-names`, `registerCustomCache`, or `CacheMetricsRegistrar.bindCacheToRegistry` | Boot 3.5, Boot 4.2 |
| Test classes that share the test context | The caches keep the entries of the earlier tests: a method that should run once runs zero times | Clear the caches in `@BeforeEach` | Boot 3.5, Boot 4.2 |
| `spring.cache.type=none` or `@AutoConfigureCache` | A `NoOpCacheManager`: nothing is cached, so a test sees no cache trap | Test the caching with the real cache manager | Boot 3.5, Boot 4.2 |
