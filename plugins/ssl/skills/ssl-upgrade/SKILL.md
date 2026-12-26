---
name: ssl-upgrade
description: Move the TLS setup of a Spring Boot application in Java and Kotlin to SSL bundles, and upgrade it from Spring Boot 3.5 to 4.x - trust-all TrustManagers, NoopHostnameVerifier and hand-built SSLContexts, javax.net.ssl system properties, server.ssl.key-store and server.ssl.certificate, and the key store properties of Kafka and the other libraries, each to a spring.ssl.bundle with a test that runs real TLS. Knows what changes without an error, each tested on Spring Boot 3.5 and 4.2 - spring.http.client.ssl.bundle that Spring Boot 4 ignores so the clients fall back to the CAs of the JDK, a bundle truststore that ignores javax.net.ssl.trustStore, a Kafka bundle without security.protocol that stays PLAINTEXT, expiring certificates that move from validChains to expiringChains in the health, a client certificate in the server bundle that stops the start on 4.2. Use when modernizing legacy SSL code, removing trust-all code, or upgrading Spring Boot in an application with TLS. For new configuration use ssl-code.
---

# Move TLS to SSL bundles

**On Spring Boot 4, `spring.http.client.ssl.bundle` does nothing:** the clients go back to the CAs of the JDK, and the
first call to an internal service fails with `unable to find valid certification path to requested target`, at run time
and not at the start. Rename it first, with `references/to-4.0.md`.

## Rules

- **Keep the handshake real in every step:** a test that calls with the client certificate, one without it, and one to a
  host name that the certificate does not name. Make the certificates with the `ssl-code` skill, not with a trust-all
  shortcut.
- **Remove trust-all code first:** a `TrustManager` that accepts everything or a host name check that is switched off is
  a security bug today, not a cleanup for later.
- **Move one store at a time** to a bundle with the same files, then change the files or the format in a later step.
- **Remove `javax.net.ssl.*` last:** code without a bundle, such as JDBC drivers, still reads them.
- **Upgrade Spring Boot on its own commit,** not with the move to bundles.

## 1. Find what to change

```bash
# ssl: find
grep -rnE "X509TrustManager|X509ExtendedTrustManager|TrustAllStrategy|TrustSelfSignedStrategy|NoopHostnameVerifier|ALLOW_ALL_HOSTNAME_VERIFIER|InsecureTrustManagerFactory|HostnameVerifier|setDefaultSSLSocketFactory|SSLContext\.getInstance|SSLContextBuilder|javax\.net\.ssl\.(trustStore|keyStore)|(key|trust)-store|certificate-private-key|server\.ssl\.certificate|spring\.http\.(client|reactiveclient)\.ssl|spring\.data\.mongodb\.ssl" src
```

It finds the dotted names of `.properties` files and the YAML keys `key-store` and `trust-store`. Read the `spring.http`
and `spring.data.mongodb` sections of YAML files yourself. Then search the deployment for the same names: Dockerfiles,
Helm charts, `JAVA_TOOL_OPTIONS` and start scripts. Read the build for the Spring Boot version: bundles need 3.1, and `RestClientSsl` 3.2.

## 2. Move in steps

| Step | Reference | Done when |
|---|---|---|
| Spring Boot before 3.1 | The `spring-boot-upgrade` skill | Spring Boot 3.1 or newer |
| Trust-all code and hand-built `SSLContext`s to bundles | `references/to-bundles.md` | The grep finds no `TrustManager`, `HostnameVerifier` or `SSLContext` in the code, and the tests call with real certificates |
| `server.ssl.key-store` and `server.ssl.certificate` to `server.ssl.bundle` | `references/to-bundles.md` | The server serves the same certificate from the bundle, and reloads it when the files change |
| The SSL properties of Kafka and the other libraries to bundles | `references/to-bundles.md` | Each connection names a bundle, and Kafka has `security.protocol: SSL` |
| `javax.net.ssl.*` to bundles | `references/to-bundles.md` | No `-Djavax.net.ssl` is left, and the calls to public services still pass |
| Spring Boot 3.5 to 4.x | `references/to-4.0.md` | The renamed properties are in place, and a client call with the bundle passes |

## 3. Verify

- Run the TLS tests after each step: with and without the client certificate, and with a wrong host name.
- After the upgrade to Spring Boot 4, call each internal service once from the running application: the ignored client
  property fails only there.
- Compare `/actuator/health/ssl` before and after: the expiring certificates have a new place.

## Report

List the stores you moved, the trust-all code you removed, the properties you renamed, and what you could not check, such
as the certificates in production.

## Sources

- [Spring Boot: SSL](https://docs.spring.io/spring-boot/reference/features/ssl.html)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Boot: Configure SSL for the web server](https://docs.spring.io/spring-boot/how-to/webserver.html#howto.webserver.configure-ssl)
- [Apache Kafka: Encryption with SSL](https://kafka.apache.org/documentation/#security_ssl)
