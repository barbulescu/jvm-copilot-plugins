---
name: spring-web-code
description: Write and review REST APIs with Spring MVC in Spring Boot 3.5 and 4.x, Java and Kotlin - controllers with records, explicit status codes and Location headers, validation, RFC 9457 problem details with the field errors, API versioning of Spring Framework 7, CORS, uploads and Kotlin suspend handlers. Knows the defaults that surprise, tested over HTTP on Spring Boot 3.5 and 4.2 - a controller that returns null and answers 200, a body without @Valid that accepts anything, validation errors without the field names, unknown JSON fields that are dropped, a trailing slash that gives 404, a build without -parameters that answers 500, a version without a strategy that stops the start, uploads over 1 MB, Kotlin data classes that lose their defaults without jackson-module-kotlin, and suspend handlers that lose the MDC and the request after the first suspension. Use when writing or reviewing a controller, an error handler or an API version. To upgrade from Spring Boot 2.7 or 3.5, use spring-web-upgrade.
---

# Write REST APIs with Spring MVC

**Spring MVC answers something for every mistake, and rarely the right status.** A missing `@Valid`, a `null`, a
typo in a JSON field all pass without an error. Read `references/pitfalls.md` before writing a controller, and
`references/patterns.md` for the code. For `suspend` handlers in Kotlin, read `references/coroutines.md`.

## Rules

- **Records for requests and responses,** never entities: the API stays when the table changes.
- **Thin controllers:** map HTTP to a call of a service and back; no business rules, no transactions.
- **Explicit status codes:** 201 with `Location` for a creation, 204 for no content, 404 for what is not there; never
  `null`.
- **Validate at the boundary:** `@Valid` on every `@RequestBody`, constraints on parameters, and the field errors in the
  answer.
- **One error format:** problem details (`application/problem+json`) from one `@RestControllerAdvice`.
- **Version only when an incompatible change must live next to the old one,** with the API versioning of Spring
  Framework 7.

## 1. Find the state

| What | Where |
|---|---|
| Spring Boot | 4.x: `spring-boot-starter-webmvc`; 3.5: `spring-boot-starter-web`, deprecated in 4.x |
| Jackson | 3 (`tools.jackson`) on Spring Boot 4, 2 (`com.fasterxml.jackson`) before |
| Validation | `spring-boot-starter-validation`; without it `@Valid` does nothing |
| Problem details | `spring.mvc.problemdetails.enabled`, or an advice that extends `ResponseEntityExceptionHandler` |
| `-parameters` | Set by `spring-boot-starter-parent` and the Spring Boot Gradle plugin; not by a BOM import alone |
| Kotlin | `jackson-module-kotlin`: `tools.jackson.module` on Spring Boot 4, `com.fasterxml.jackson.module` before |
| `suspend` handlers | `kotlinx-coroutines-reactor`; on Spring Boot 4.2 also `spring-boot-reactor`, `context-propagation` and `spring.reactor.context-propagation` |

## 2. Write the controller

| Case | How |
|---|---|
| Read one | `@GetMapping("/{id}")`; throw an exception that the advice maps to 404 when it is not there |
| Create | `@PostMapping` with `@Valid @RequestBody`, answer `ResponseEntity.created(location).body(...)` |
| Parameters | `@RequestParam` with constraints such as `@Max(100)`: Spring validates them without `@Validated` |
| Kotlin | Non-null parameters are required, nullable ones optional; `jackson-module-kotlin` for default values |
| Upload | `MultipartFile`; set `spring.servlet.multipart.max-file-size`, 1 MB by default |
| Another origin in a browser | A global CORS configuration with the origins listed, see `references/patterns.md` |

## 3. Answer errors

The advice in `references/patterns.md` extends `ResponseEntityExceptionHandler`, so that Spring's own exceptions answer
problem details, adds the field errors to `400`, and maps the application's exceptions to `404` or `409`.

## 4. Version the API

| Setting | Effect |
|---|---|
| `spring.mvc.apiversion.use.header=API-Version` | The version comes from that header; also `query-parameter`, `path-segment`, `media-type-parameter` |
| `@GetMapping(path = "/{id}", version = "1.0")` | Only that version |
| `version = "1.1+"` | 1.1 and every later supported version |
| `spring.mvc.apiversion.default=1.0` | Requests without a version get 1.0; without it they get 400 |
| `spring.mvc.apiversion.supported=1.2` | A version that no mapping names, such as one that only `1.1+` serves |

## 5. Review

| Look for | Why |
|---|---|
| A controller that can return `null` | 200 with an empty body |
| `@RequestBody` without `@Valid` | The constraints do not run |
| An entity as request or response | Fields leak, and the API changes with the table |
| `@ExceptionHandler` in each controller | Several error formats |
| `allowedOrigins("*")` with `allowCredentials(true)` | 500 on every CORS request |
| A plain BOM import in Maven, or Gradle without the Spring Boot plugin | No `-parameters`: unnamed parameters answer 500 |
| MDC, `RequestContextHolder` or a blocking call after a suspension in a `suspend` handler | Lost values, and every `delay` of the application stalls, see `references/coroutines.md` |

## Verify

1. Tests call each endpoint with a valid and an invalid request and check the status, the `Location` and the problem
   details, see the spring-test skills.
2. A request for something that is not there answers 404.
3. `curl -i -X OPTIONS -H 'Origin: ...' -H 'Access-Control-Request-Method: POST'` shows the CORS headers for the allowed
   origins only.

## Sources

- [Spring Framework: error responses](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html)
- [Spring Framework: API versioning](https://docs.spring.io/spring-framework/reference/web/webmvc-versioning.html)
- [Spring Framework: CORS](https://docs.spring.io/spring-framework/reference/web/webmvc-cors.html)
- [Spring Boot: servlet web applications](https://docs.spring.io/spring-boot/reference/web/servlet.html)
- [Spring Boot Gradle plugin: reacting to the Java plugin](https://docs.spring.io/spring-boot/gradle-plugin/reacting.html)
