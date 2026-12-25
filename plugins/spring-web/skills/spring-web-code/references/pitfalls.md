# Pitfalls of Spring MVC

Each row was tested over HTTP on Java 25 with Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2), with Tomcat.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A controller method that returns `null` | 200 with an empty body | Throw an exception that the advice maps to 404 | Boot 3.5, Boot 4.2 |
| `@RequestBody` without `@Valid` | The constraints of the record do not run: `{"sku":"","quantity":0}` is accepted | `@Valid @RequestBody` | Boot 3.5, Boot 4.2 |
| Validation errors with the defaults | 400 without the field names, or with problem details only `"detail":"Invalid request content."` | Add the field errors in `handleMethodArgumentNotValid` | Boot 3.5, Boot 4.2 |
| An unknown field in the JSON | Dropped: a client that writes `quantitty` gets 200 | Validate the fields that matter; `spring.jackson.deserialization.fail-on-unknown-properties=true` for strict APIs | Boot 3.5, Boot 4.2 |
| A trailing slash | `/orders/1/` answers 404 | Clients use the path without the slash | Boot 3.5, Boot 4.2 |
| Constraints on `@RequestParam` | Validated without `@Validated`: `size=500` with `@Max(100)` answers 400 with `"detail":"Validation failure"` | Nothing; add the details in `handleHandlerMethodValidationException` if clients need them | Boot 3.5, Boot 4.2 |
| A Maven build that imports the Spring Boot BOM instead of the parent | No `-parameters`: `@PathVariable long id` answers 500 with `Name for argument of type [long] not specified, and parameter name information not available via reflection. Ensure that the compiler uses the '-parameters' flag.` | `<parameters>true</parameters>` in `maven-compiler-plugin`, or name each parameter | Boot 4.2 |
| An upload over 1 MB | 413 with an empty body | `spring.servlet.multipart.max-file-size` and `max-request-size` | Boot 3.5, Boot 4.2 |
| `allowedOrigins("*")` with `allowCredentials(true)` | 500 on each CORS request: `When allowCredentials is true, allowedOrigins cannot contain the special value "*"` | List the origins, or `allowedOriginPatterns` | Boot 3.5, Boot 4.2 |
| A CORS preflight without any CORS configuration | Spring Boot 3.5 answers 403 `Invalid CORS request`, 4.2 answers 200 without CORS headers; the browser blocks both | Configure CORS for the origins of the browser clients | Boot 3.5, Boot 4.2 |
| `version` on a mapping without a version strategy | The start fails with `API version specified, but no ApiVersionStrategy configured` | `spring.mvc.apiversion.use.header` or another `use.*` property | Boot 4.2 |
| A request without an API version | 400, unless `spring.mvc.apiversion.default` is set | A default for clients that send none | Boot 4.2 |
| A version that only a baseline such as `1.1+` serves | 400 for `1.2`: only versions named in mappings are supported | `spring.mvc.apiversion.supported=1.2` | Boot 4.2 |
| A Kotlin data class with default values, without `jackson-module-kotlin` | `{"sku":"A1"}` loses the default `quantity = 1`: Spring Boot 3.5 sets 0, 4.2 answers 400 | `jackson-module-kotlin` and `kotlin-reflect` | Boot 3.5, Boot 4.2 |
