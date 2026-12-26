# SSL from Spring Boot 3.5 to 4.x

Spring Boot 4.0 moves the HTTP clients and the health indicators to their own modules, and renames the client
properties. The bundles themselves, `spring.ssl.bundle.*` and `server.ssl.bundle`, keep their names.

## Dependencies

| What the code uses | Spring Boot 3.5 | Spring Boot 4 |
|---|---|---|
| `RestClientSsl`, `spring.http.clients.ssl.bundle` for `RestClient` | `spring-boot-starter-web` | `spring-boot-starter-restclient` |
| `WebClientSsl`, `spring.http.clients.ssl.bundle` for `WebClient` | `spring-boot-starter-webflux` | `spring-boot-starter-webclient` |

## Properties

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `spring.http.client.ssl.bundle` | `spring.http.clients.ssl.bundle` |
| `spring.http.reactiveclient.ssl.bundle` | `spring.http.clients.ssl.bundle` |
| `spring.data.mongodb.ssl.bundle` | `spring.mongodb.ssl.bundle` |
| `spring.data.mongodb.ssl.enabled` | `spring.mongodb.ssl.enabled` |

## New packages

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.autoconfigure.web.client.RestClientSsl` | `org.springframework.boot.restclient.autoconfigure.RestClientSsl` | `spring-boot-restclient` |
| `org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientSsl` | `org.springframework.boot.webclient.autoconfigure.WebClientSsl` | `spring-boot-webclient` |
| `org.springframework.boot.actuate.ssl.SslHealthIndicator` | `org.springframework.boot.health.application.SslHealthIndicator` | `spring-boot-health` |

`SslBundles`, `SslBundle` and `SslBundleKey` keep their package, `org.springframework.boot.ssl`.

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| `spring.http.client.ssl.bundle` on Spring Boot 4 | Ignored, with no warning: the clients of the builder trust only the CAs of the JDK, and a call to a service with a certificate of your CA fails with `unable to find valid certification path to requested target` | `spring.http.clients.ssl.bundle` | Boot 3.5, 4.2 |
| `spring.data.mongodb.ssl.bundle` on Spring Boot 4 | Ignored, with no warning: the MongoDB client connects without TLS | `spring.mongodb.ssl.bundle` | Boot 3.5, 4.2 |
| A certificate that expires within `management.health.ssl.certificate-validity-warning-threshold` | Spring Boot 3.5 lists it under `validChains` with the status `WILL_EXPIRE_SOON`. Spring Boot 4 lists it under `expiringChains` with the status `VALID`. The health stays `UP` on both | Alerts that read the health: look in `expiringChains`, or alert on the metric `ssl.chain.expiry` | Boot 3.5, 4.2 |
| A client certificate (`EKU=clientAuth`) in the server bundle | Spring Boot 3.5 starts and fails every handshake; Spring Boot 4.2 does not start: `none has a certificate that is valid for TLS server authentication` | A server certificate with `EKU=serverAuth` | Boot 3.5, 4.2 |
