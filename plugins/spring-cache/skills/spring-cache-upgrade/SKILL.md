---
name: spring-cache-upgrade
description: Upgrade caching in Spring applications, in Java and Kotlin - from Spring Boot 3.5 to 4.x, where CacheManagerCustomizer, CacheMetricsRegistrar and @AutoConfigureCache moved to new packages and modules and Spring Boot 4.2 added spring.cache.caffeine.cache-mode; and from hand-made caches in Map fields, Guava's CacheBuilder and Ehcache 2, whose Spring support was removed in Spring Framework 5.0 and 6.0, to Spring's cache abstraction with Caffeine. Maps each class and setting, and each step was tested on Spring Boot 3.5 and 4.2. Use when an application with caches moves to Spring Boot 4, or when a legacy cache should go. For writing and reviewing caches, use spring-cache-code.
---

# Upgrade caches

**A cache that stops working does not fail: the application gets slower, or returns stale data for longer.** Before
each step, keep or write a test that counts the calls of each cached method, see spring-cache-code, and run it after.

## 1. Find what is there

| Found | Step |
|---|---|
| Spring Boot 3.5 with `spring-boot-starter-cache` | 2 |
| `Map` or `ConcurrentHashMap` fields that hold results | 3 |
| `com.google.common.cache.CacheBuilder` | 4 |
| `net.sf.ehcache`, `ehcache.xml`, `EhCacheCacheManager` | 5 |

## 2. From Spring Boot 3.5 to 4.x

Upgrade Spring Boot first with the spring-boot skills. The annotations, `CaffeineCacheManager` and the `spring.cache.*`
properties stay the same. These classes moved:

| Spring Boot 3.5 | Spring Boot 4.x |
|---|---|
| `org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer` | `org.springframework.boot.cache.autoconfigure.CacheManagerCustomizer`, in `spring-boot-cache` |
| `org.springframework.boot.actuate.metrics.cache.CacheMetricsRegistrar` | `org.springframework.boot.cache.metrics.CacheMetricsRegistrar`, in `spring-boot-cache` |
| `org.springframework.boot.test.autoconfigure.core.AutoConfigureCache`, in `spring-boot-starter-test` | `org.springframework.boot.cache.test.autoconfigure.AutoConfigureCache`, in `spring-boot-starter-cache-test` |
| `setAsyncCacheMode(true)` in a customizer | Also `spring.cache.caffeine.cache-mode=async`, since Spring Boot 4.2 |

The old `CacheManagerCustomizer` fails the build with `cannot find symbol` and
`location: package org.springframework.boot.autoconfigure.cache`, and the new `AutoConfigureCache` without
`spring-boot-starter-cache-test` with `package org.springframework.boot.cache.test.autoconfigure does not exist`.

## 3. From a `Map` field to `@Cacheable`

A field like `private final Map<Long, Product> products = new ConcurrentHashMap<>()` that `computeIfAbsent` fills
has no size limit and no time to live, and tests cannot clear it.

1. Move the loading code into a public method of a bean with `@Cacheable(cacheNames = "products", key = "#id")`, and
   call it from the other beans.
2. Give the cache a size and a time to live, see `references/patterns.md` of spring-cache-code.
3. Replace `remove` and `clear` with `@CacheEvict(key = "#id")` and `@CacheEvict(allEntries = true)`.
4. A test counts the calls; it clears the caches in `@BeforeEach`.

## 4. From Guava's cache to Caffeine

Spring Framework 5.0 removed `GuavaCacheManager`. Caffeine has almost the same builder:

| Guava | Caffeine |
|---|---|
| `CacheBuilder.newBuilder()` | `Caffeine.newBuilder()` |
| `maximumSize`, `expireAfterWrite`, `expireAfterAccess`, `recordStats` | The same, also with a `Duration` |
| `build(CacheLoader)` | `build(CacheLoader)`, a lambda `key -> load(key)` |
| `LoadingCache.getUnchecked(key)` | `LoadingCache.get(key)`: it throws no checked exception |
| `Cache.get(key, Callable)` | `Cache.get(key, Function)` |
| `invalidate`, `invalidateAll`, `getIfPresent`, `asMap` | The same |

A Guava cache that a method fills is better as `@Cacheable` with a registered Caffeine cache, step 3.

## 5. From Ehcache 2 to Caffeine

Spring Framework 6.0 removed `org.springframework.cache.ehcache.EhCacheCacheManager`: Spring Boot 3 and 4 have no cache
manager for Ehcache 2. The annotations stay; replace the cache manager and move each `<cache>` of `ehcache.xml`:

| `ehcache.xml` | Caffeine |
|---|---|
| `maxEntriesLocalHeap="1000"` | `maximumSize(1000)` |
| `timeToLiveSeconds="600"` | `expireAfterWrite(Duration.ofSeconds(600))` |
| `timeToIdleSeconds="300"` | `expireAfterAccess(Duration.ofSeconds(300))` |
| `eternal="true"` | No expiry, but a `maximumSize` |
| `overflowToDisk`, `diskPersistent` | None: Caffeine keeps entries on the heap only |

Each cache becomes a `registerCustomCache` in a customizer, see `references/patterns.md` of spring-cache-code. Remove
`net.sf.ehcache:ehcache` and `ehcache.xml`.

## Verify

1. The tests that count the calls pass unchanged.
2. `mvn dependency:tree` or `gradle dependencies` shows no `net.sf.ehcache` and no Guava that only the cache needed.
3. `/actuator/metrics/cache.gets` lists every cache.

## Sources

- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Caffeine: Guava migration](https://github.com/ben-manes/caffeine/wiki/Guava)
