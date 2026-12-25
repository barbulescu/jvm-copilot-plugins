---
name: spring-web-upgrade
description: Upgrade the web layer of Spring MVC applications in Java and Kotlin from Spring Boot 2.7 to 3.5 and from 3.5 to 4.x - the changes that do not fail the build but change what clients get - trailing slashes that answer 404, parameter constraints that start to answer 400, unnamed parameters that answer 500 without -parameters, Jackson 3 that rejects null for primitives and trailing JSON, problem details without type and instance, CORS preflights that answer 200, the Kotlin module under a new group, and HttpHeaders that is no longer a MultiValueMap. Each change was tested over HTTP on Spring Boot 2.7, 3.5 and 4.2, with the fix or the setting that keeps the old behavior. Use when upgrading a Spring MVC application, or when clients report other answers after an upgrade. For writing controllers, use spring-web-code; for the rest of an upgrade, the spring-boot skills.
---

# Upgrade the web layer

**The web layer upgrades without compile errors and still answers differently.** Before the upgrade, record the
answers of the important endpoints for valid and invalid requests, with tests or a golden master (see the
approval-testing skills), and compare after each step.

## Spring Boot 2.7 to 3.x

| Change | Before | After | What to do |
|---|---|---|---|
| Trailing slash | `/orders/1/` answers 200 | 404 | Clients drop the slash, or a `UrlHandlerFilter` bean, since Spring Framework 6.2 |
| Constraints on `@RequestParam` without `@Validated` | Ignored: `size=500` with `@Max(100)` answers 200 | 400 | Expect 400; check clients that send such values |
| Parameter names without `-parameters` | Read from the debug information | 500 since Spring Boot 3.2 | `spring-boot-starter-parent`, the Spring Boot Gradle plugin, or `<parameters>true</parameters>` |
| `javax.validation`, `javax.servlet` | `javax` | `jakarta` | The spring-boot-upgrade skill, or OpenRewrite |

The filter that keeps answering paths with a trailing slash:

```java
// upgrade: trailing slash
@Bean
FilterRegistrationBean<UrlHandlerFilter> trailingSlash() {
    return new FilterRegistrationBean<>(UrlHandlerFilter.trailingSlashHandler("/**").wrapRequest().build());
}
```

## Spring Boot 3.5 to 4.x

| Change | Spring Boot 3.5 | Spring Boot 4.2 | What to do |
|---|---|---|---|
| Starter | `spring-boot-starter-web` | `spring-boot-starter-webmvc`; the old one still works, deprecated | Rename; `spring-boot-starter-webmvc-test` for the test slice |
| `null` for an `int` in JSON | 0 | 400 | Send a value, use `Integer`, or `spring.jackson.use-jackson2-defaults=true` |
| JSON after the body, such as `{...} {...}` | Accepted | 400 | The same setting, until clients are fixed |
| Problem details | `type` and `instance` | Neither; the standard fields in alphabetical order, added properties after them | Set them yourself if clients read them |
| `timestamp` of the error body | `2026-12-25T05:28:14.644+00:00` | `2026-12-25T05:28:20.556Z` | Clients that parse it as ISO 8601 read both |
| CORS preflight without a CORS configuration | 403 `Invalid CORS request` | 200 without CORS headers | Nothing for browsers: both are refused |
| Kotlin module | `com.fasterxml.jackson.module:jackson-module-kotlin` | `tools.jackson.module:jackson-module-kotlin` | Change the group; without the module default values are lost |
| `HttpHeaders` | A `MultiValueMap` | Not a map: `keySet()` is gone | `headerNames()`, and `asMultiValueMap()` where a map is needed |

`spring.jackson.use-jackson2-defaults=true` brings back the lenient reading of Spring Boot 3.5 for both JSON rows; plan
to remove it.

## Verify

1. The recorded answers match, or each difference is in the tables above and accepted.
2. No `spring-boot-starter-web` and no `com.fasterxml.jackson` artifacts are left on Spring Boot 4, unless a library
   needs Jackson 2.
3. The application compiles without `HttpHeaders` used as a map.

## Sources

- [Spring Boot 3.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.0-Migration-Guide)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Framework: URL handler filter](https://docs.spring.io/spring-framework/reference/web/webmvc/filters.html)
