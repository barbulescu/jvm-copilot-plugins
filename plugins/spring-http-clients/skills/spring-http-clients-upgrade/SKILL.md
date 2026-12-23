---
name: spring-http-clients-upgrade
description: Upgrade the HTTP clients of a Spring application in Java and Kotlin - from RestTemplate to RestClient, from Spring Cloud OpenFeign to HTTP interfaces with @HttpExchange and @ImportHttpServices, and from Spring Boot 3.5 to 4.x, with the new starters, the spring.http.clients properties, the new packages and Jackson 3. Knows what changes without a compile error, each tested on Spring Boot 3.5 and 4.2 - the old spring.http.client timeouts that Spring Boot 4 ignores, the RestClient.Builder bean that spring-boot-starter-web no longer brings, an ObjectMapper bean that the clients no longer use, a plus sign that RestClient encodes and RestTemplate does not. Use when moving off RestTemplate or Feign, when RestTemplate shows as deprecated, or when upgrading Spring Boot in a project with HTTP clients. For new client code use spring-http-clients-code, for the tests of the whole upgrade use spring-test-upgrade.
---

# Upgrade HTTP clients

**On Spring Boot 4, `spring.http.client.read-timeout` does nothing:** the clients run without the timeout, and the log
says nothing about it. Rename the properties first, with `references/to-4.0.md`, or the upgraded application waits for
slow services for as long as they take.

## 1. Find what to change

```bash
grep -rlE "RestTemplate|@FeignClient|spring\.http\.(client|reactiveclient)\.|org\.springframework\.boot\.web\.client|org\.springframework\.boot\.autoconfigure\.(http|web\.client)|ClientHttpRequestFactorySettings" src
```

Read the build for the Spring Boot version, `spring-boot-starter-web`, `spring-boot-starter-webflux`, and
`spring-cloud-starter-openfeign`.

## 2. Upgrade in steps

| Step | Reference | Done when |
|---|---|---|
| `RestTemplate` to `RestClient` | `references/to-rest-client.md` | No `RestTemplate` is left, and the tests of each client pass |
| Feign clients to HTTP interfaces | `references/to-rest-client.md` | No `@FeignClient` is left |
| Spring Boot 3.5 to 4.x | `references/to-4.0.md` | The tests pass, and a slow answer still times out |

Change one client at a time, and keep its tests green after each one. Upgrade Spring Boot on its own commit, not with
the move to `RestClient`.

## 3. Verify

- Run the tests of the clients, against a fake server: `spring-http-clients-code` has examples.
- Check one timeout with a slow answer after the upgrade: it is the change that does not fail anywhere else.
- Compare the requests before and after: the path, the query string and the JSON field names.

## Report

List the clients you moved, the properties you renamed, and what you could not check.

## Sources

- [Spring Framework: Migrating to RestClient](https://docs.spring.io/spring-framework/reference/integration/rest-clients.html#migrating-to-restclient)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Boot: Calling REST services](https://docs.spring.io/spring-boot/reference/io/rest-client.html)
- [Spring Cloud OpenFeign](https://docs.spring.io/spring-cloud-openfeign/reference/)
