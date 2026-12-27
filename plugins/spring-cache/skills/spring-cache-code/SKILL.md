---
name: spring-cache-code
description: Write and review caching with Spring's cache abstraction and Caffeine in Spring Boot 3.5 and 4.x, in Java and Kotlin - @Cacheable, @CachePut and @CacheEvict with explicit keys, a size and a time to live for each cache, sync against stampedes, nulls, Optional, Mono and suspend functions, evictions after the commit, metrics, and tests that count the calls. Knows the traps, each tested on Spring Boot 3.5 and 4.2 - no @EnableCaching, calls from the same class, final methods and Kotlin classes without kotlin-spring, which cache nothing; a default key that lets two methods return each other's values; @CacheEvict with more parameters, which evicts nothing; key = "#id" without -parameters; weakKeys and refreshAfterWrite in the spec; Mono without the async mode; an eviction inside a transaction that leaves the old value; one cache per instance; caches without metrics or shared between tests. Use when adding, changing or reviewing a cache. For upgrades and legacy caches, use spring-cache-upgrade.
---

# Cache method results with Spring and Caffeine

**A cache that does nothing looks exactly like one that works, and a wrong key returns another method's value.**
Write a test that counts the calls for each cached method. Read `references/pitfalls.md` before the first annotation,
and `references/patterns.md` for the code.

## Rules

- **Cache only what may be stale for the time to live:** prices for 30 seconds, a product name for 10 minutes; never a
  balance or a stock level that a decision depends on.
- **A size and a time to live for every cache:** `maximumSize` and `expireAfterWrite`. A cache without them grows until
  the heap is full.
- **An explicit `key` on every annotation,** the same for `@Cacheable`, `@CachePut` and `@CacheEvict` of one cache.
- **One value type for each cache.**
- **Each instance has its own Caffeine cache:** an eviction reaches only the instance that ran it. Choose the time to
  live so that the other instances may serve the old value until it expires.
- **Immutable values:** records or copies; the caller gets the cached object itself.
- **Count the calls in a test,** for a hit, a miss, a null and an eviction.

## 1. Find the state

| What | Where |
|---|---|
| Spring Boot | 3.5 or 4.x; Spring Boot 4 moved the cache classes into `spring-boot-cache`, see spring-cache-upgrade |
| Starter | `spring-boot-starter-cache`, and `com.github.ben-manes.caffeine:caffeine` with no version |
| On | `@EnableCaching` on a configuration class |
| Cache manager | `spring.cache.type`; with Caffeine on the class path and no `CacheManager` bean, Spring Boot creates a `CaffeineCacheManager` |
| Settings | `spring.cache.cache-names`, `spring.cache.caffeine.spec`, `CacheManagerCustomizer<CaffeineCacheManager>` beans |
| Hand-made caches | `Map` fields, Guava `CacheBuilder`, `net.sf.ehcache`: see spring-cache-upgrade |
| Security data | Tokens, users, keys of the identity provider: see spring-security's `references/caching.md` |

## 2. Configure the caches

| Need | How |
|---|---|
| Same settings for all caches | `spring.cache.caffeine.spec=maximumSize=10000,expireAfterWrite=10m,recordStats` |
| Its own size and time to live | `registerCustomCache` in a `CacheManagerCustomizer<CaffeineCacheManager>`, see `references/patterns.md` |
| Only known cache names | `spring.cache.cache-names`: any other name fails with `Cannot find cache named` |
| Metrics | `recordStats` and the actuator: `cache.gets`, `cache.puts`, `cache.evictions`, `cache.size` |
| `CompletableFuture`, `Mono` or `Flux` results | Spring Boot 4.2: `spring.cache.caffeine.cache-mode=async`; Spring Boot 3.5: `setAsyncCacheMode(true)` in a customizer |
| Evict or put after the commit | `TransactionAwareCacheManagerProxy` around the `CaffeineCacheManager` |

Not in the spec: `weakKeys` (it compares the keys with `==`) and `refreshAfterWrite` (it needs a loader that
`@Cacheable` does not give).

## 3. Write it

| Case | How |
|---|---|
| Cache a read | `@Cacheable(cacheNames = "products", key = "#id", unless = "#result == null")` on a public method of a bean, called from another bean |
| Many requests ask for the same missing key | `sync = true`: one call, the others wait. It cannot have `unless` |
| Change an entry after a write | `@CachePut(key = "#result.id()")` on a method that returns the same type as the `@Cacheable` |
| Remove an entry | `@CacheEvict(key = "#id")`, the same key expression as the `@Cacheable` |
| Remove all | `@CacheEvict(allEntries = true)` |
| Several annotations of one cache in a class | `@CacheConfig(cacheNames = "products")` on the class |
| Kotlin `suspend` function | `@Cacheable` works with Caffeine in both modes; the key leaves out the `Continuation` |

## 4. Test it

Replace the source with a mock, call twice and verify the number of calls; clear the caches in `@BeforeEach`, because
the test context, and so the caches, are shared by the test classes. See the test in `references/patterns.md`.

## 5. Review

| Look for | Why |
|---|---|
| `@Cacheable` and no `@EnableCaching` | Runs every time |
| A call from the same class, a `final` method | No proxy: runs every time |
| No `key` and two methods on one cache, or methods without parameters | They share entries: `ClassCastException`, or the other method's value |
| `@CacheEvict` with other parameters than the `@Cacheable` and no `key` | Evicts nothing |
| A `@CachePut` that returns another type | `ClassCastException` at the next read |
| A key class without `equals` and `hashCode` | Never hits, and fills the cache |
| A cache without a size or a time to live | Grows until the heap is full |
| A mutable value | The next caller gets the changed object |
| `@CacheEvict` in a method called inside a transaction | Another request caches the old value before the commit |
| A decision on cached data, such as a balance or a stock level | Stale for up to the time to live, on each instance |

## Verify

1. A test shows the number of calls for a hit, a miss, a `null` and an eviction.
2. `/actuator/metrics/cache.gets?tag=cache:products&tag=result:hit` grows in a running application.
3. Every cache has a size and a time to live.

## Sources

- [Spring Framework: cache abstraction](https://docs.spring.io/spring-framework/reference/integration/cache.html)
- [Spring Boot: caching](https://docs.spring.io/spring-boot/reference/io/caching.html)
- [Caffeine on GitHub](https://github.com/ben-manes/caffeine)
