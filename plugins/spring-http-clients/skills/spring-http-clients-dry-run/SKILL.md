---
name: spring-http-clients-dry-run
description: Check at startup, without calling an operation that changes anything, that a Spring application in Java or Kotlin can use the REST APIs it calls (Spring Boot 3.5 to 4.2) - the OAuth2 client credentials token and its scopes, a read call with the reason of a 401 or 403, the OpenAPI document against the request and response classes, and documented dry runs. Use when a deployment should show a wrong secret, scope, audience, URL or field at once, not at the first call. For the clients themselves, use spring-http-clients-code.
---

# REST API dry run

**An invalid body is no safe test of a write:** when the API checks the permission on the method, with
`@PreAuthorize`, the body is validated first, so `{}` gets `400` even without the permission. And a body that happens
to be valid creates a real order. Check writes only through the token's scopes, the OpenAPI document, or a dry run that
the API documents.

## Rules

- **Only read:** the token request, one `GET` that changes nothing, and the OpenAPI document. Call a write only when the
  API documents a dry run, such as `?dryRun=true`, a `/validate` endpoint or a sandbox.
- **Log each check as `OK` or `FAILED`, and never stop the startup:** an `ApplicationRunner` that throws stops the
  application.
- **Bound the wait:** 5 seconds to connect and to read, also for the token. The token client that Spring Security
  builds has no read timeout: with a token endpoint that does not answer, it still waited after 30 seconds.
- **Stop at the first failure of a chain:** without a token, no call; without the read call, no OpenAPI.
- **Log the reason of a 401 or 403:** a Spring resource server says it in `WWW-Authenticate`, such as a wrong audience.

## 1. Find what the application calls

| What | Where |
|---|---|
| The token | `spring.security.oauth2.client.registration.*` with `authorization-grant-type: client_credentials`, and its `scope` |
| The APIs and their base URLs | `RestClient.Builder.baseUrl`, `@HttpExchange`, `spring.http.serviceclient.<group>.base-url`, `app.*` properties |
| The operations | The methods of the HTTP interfaces, or the `get()`, `post()` calls of each client |
| The classes sent and read | The bodies and the return types of those calls |
| The contract | The provider's OpenAPI document: `/v3/api-docs` with springdoc |
| A dry run | The provider's API documentation: a query parameter, a header, a validation endpoint, a sandbox |

## 2. What it checks

| What | How | When it fails |
|---|---|---|
| The token, with every scope needed | `AuthorizedClientServiceOAuth2AuthorizedClientManager`, then the scopes of the token response | `[invalid_client]`: a wrong secret. `[invalid_scope]`: Spring Authorization Server refuses a scope the client may not have. `missing scopes [orders.write], has [orders.read]`: a server that grants less, or a registration that asks for less |
| The API answers and accepts the token | One `GET` that only reads, such as `/orders?size=1` | `401` with `invalid_token` and the reason, such as the audience; `404`: a wrong base URL; `ResourceAccessException`: the API is down |
| The operations exist | The OpenAPI document: the path and the method | `the API has no POST /orders` |
| The request fits | The `required` and `properties` of the request schema against the fields of the class | `NewOrder lacks the required [count]`; `NewOrder sends [quantity], which the API does not know`: a Spring API drops it without an error |
| The response fits | The `properties` of the response schema against the fields of the class | `Order reads [total], which the API does not return` |
| A write, only where documented | The documented dry run, such as `POST /orders?dryRun=true` | `403`; `400` for a body the API refuses |
| A server that does not answer | 5 seconds to connect and to read | `I/O error on POST request ... Request cancelled` |

## 3. Add the check

`references/startup-check.md` has the `ApplicationRunner` in Kotlin and Java, the starters and `application.yaml`.

1. Replace the registration, the scopes, the read call and the operations with those of the application; one
   `Operation` for each call, with the class it sends and the class it reads.
2. Pick a read call that answers `200` when all is well: a list with one entry, not an id that may not exist, because
   an unknown path also answers `404`.
3. Delete `checkDryRun` unless the API documents a dry run.
4. For each other API, add its base URL, its read call and its operations, or one check class for each API.

## 4. Read the log

Search the log for `Startup check FAILED`. The checks run before the application is ready: when the authorization
server or the API does not answer, they hold it about 5 seconds.

## Limits

- **A token response without `scope`** gives a token without scopes on Spring Boot 3.5 and 4.2, so the scope check
  fails, although the server then grants the scopes asked for. For such a server, drop the scope check and rely on the
  read call.
- **Write permission:** the read call proves only the read permission. The write permission shows in the scopes, if the
  API maps them to its permissions, or in a documented dry run.
- **The OpenAPI comparison** covers the operations and the top-level fields, by the names of the fields of the class:
  not their types, nested objects, enum values, or names that `@JsonProperty` or a naming strategy changes.
- **Without an OpenAPI document,** only the token and the read call are checked. It may need the token, as in the
  example.
- **Tested with** Spring Authorization Server and a Spring resource server with method security, on Spring Boot 4.2.1
  and 3.5.16.

## Verify

1. Start the application against each environment, and search the log for `Startup check FAILED`.
2. Start it once with a wrong secret: the log should have `FAILED: token for`, and the application should keep running.
3. Compare the number of orders, or whatever the API stores, before and after the start: the checks store nothing.

## Report

List the APIs, the operations and the scopes that the check covers, the checks that failed in each environment, and the
writes it cannot check without a dry run.

## Sources

- [Spring Security: OAuth2 client credentials](https://docs.spring.io/spring-security/reference/servlet/oauth2/client/authorization-grants.html)
- [Spring Security: resource server errors in WWW-Authenticate](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html)
- [Spring Security: method security](https://docs.spring.io/spring-security/reference/servlet/authorization/method-security.html)
- [RFC 6749: the scope of an access token response](https://www.rfc-editor.org/rfc/rfc6749.html#section-5.1)
- [OpenAPI Specification](https://spec.openapis.org/oas/v3.1.0.html)
- [springdoc-openapi](https://springdoc.org/)
