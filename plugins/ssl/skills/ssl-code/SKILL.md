---
name: ssl-code
description: Write, review and fix TLS in Spring Boot applications in Java and Kotlin with SSL bundles (Spring Boot 3.1 to 4.2) - keystores and truststores in PKCS12, JKS and PEM under spring.ssl.bundle, HTTPS servers with server.ssl.bundle, mutual TLS, clients with RestClientSsl, WebClientSsl, spring.http.clients.ssl.bundle and HTTP service groups, Kafka, Redis, RabbitMQ, MongoDB and the other connections, certificates that rotate without a restart, expiry in health and metrics, and test certificates made with keytool. Knows the traps, each tested on Spring Boot 3.5 and 4.2 - client-auth want that lets clients in without a certificate, key.alias that clients ignore, reload-on-update that never reaches a RestClient, a bundle truststore that replaces cacerts, a Kafka bundle that stays PLAINTEXT, an expired certificate in any bundle that turns /actuator/health 503. Use when configuring HTTPS, mTLS, keystores or truststores, or when a handshake fails or a certificate rotates. For legacy code and upgrades, use ssl-upgrade.
---

# TLS with Spring SSL bundles

**`server.ssl.client-auth: want` is not mutual TLS.** A client without a certificate, or with one from a CA that the
truststore does not hold, gets its `200`: the request reaches the controller without a certificate. Only `need` rejects
it in the handshake. **And `reload-on-update` reaches the server, not the clients:** a `RestClient` keeps the key it was
built with until it is built again. Look for both first, with `references/pitfalls.md`.

## Rules

- **Configure every store as a bundle** under `spring.ssl.bundle.pem.<name>` or `spring.ssl.bundle.jks.<name>`, and point
  the server, the clients and the connections to it by name. Not `server.ssl.key-store`, not `javax.net.ssl.*`, and not
  an `SSLContext` built in code.
- **One bundle per identity and per destination:** the server, each client certificate, the internal CA. A truststore in
  a bundle replaces the CAs of the JDK; it does not add to them.
- **Never trust all certificates or skip the host name check,** not in tests either: make test certificates with
  `references/certificates.md`.
- **Keep passwords out of the files:** `password: ${SERVER_KEYSTORE_PASSWORD}`, from the environment or a secret store.
- **Put every name and IP address that clients use in the subject alternative names (SAN)** of the server certificate.
- **Let certificates rotate without a restart** (`reload-on-update: true`) and rebuild the clients when a bundle changes.
- **Watch expiry:** the metric `ssl.chain.expiry`, and the `ssl` health in detail.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot version | The parent POM, the Spring Boot plugin, or the BOM |
| Stores | `spring.ssl.bundle.*`, `server.ssl.*`, `*.ssl.*` of each library, `javax.net.ssl.*` in scripts, Dockerfiles and `JAVA_TOOL_OPTIONS` |
| Code that builds TLS itself | `SSLContext`, `TrustManager`, `KeyManagerFactory`, `HostnameVerifier`, `SslContextBuilder`: move it with the `ssl-upgrade` skill |
| The web server | Tomcat, Jetty or Reactor Netty, from the starters |
| Where the certificates come from | Files from cert-manager or a secret volume (PEM), a PKCS12 file, or the tests |

Features by version:

| Feature | Spring Boot | Before that |
|---|---|---|
| `spring.ssl.bundle.jks.*`, `spring.ssl.bundle.pem.*`, `server.ssl.bundle`, `management.server.ssl.bundle` | 3.1 | `server.ssl.key-store` and the SSL properties of each library |
| Bundles for MongoDB, Redis, Elasticsearch, Cassandra and Couchbase | 3.1 | The SSL settings of each library |
| `WebClientSsl`, `setSslBundle` on `RestTemplateBuilder` | 3.1 | An `SSLContext` in the client |
| `RestClientSsl` | 3.2 | - |
| Bundles for Kafka and RabbitMQ | 3.2 | `spring.kafka.ssl.key-store-location` and the like |
| `reload-on-update`, `spring.ssl.bundle.watch.file.quiet-period` | 3.2 | A restart |
| `verify-keys` and `private-key-password` for PEM keystores | 3.2 | - |
| `server.ssl.server-name-bundles`: a certificate per host name (SNI) | 3.3 | One certificate with all names |
| `spring.http.client.ssl.bundle` for the `RestClient.Builder` of Spring Boot | 3.4 | `RestClientSsl` in each client |
| The `ssl` health indicator, `management.info.ssl.enabled`, a bundle for mail | 3.4 | - |
| `spring.http.reactiveclient.ssl.bundle` for the `WebClient.Builder`, the metric `ssl.chain.expiry` | 3.5 | - |
| `ssl.chain.expiry` also for the chains of truststores, with the tag `source` | 4.1 | Only keystores |
| `spring.http.clients.ssl.bundle` for both builders, `spring.http.serviceclient.<group>.ssl.bundle`, `spring.mongodb.ssl.bundle` | 4.0 | The 3.x names, which 4.x ignores: see `ssl-upgrade` |
| Bundles for the OTLP export of metrics and logs, the gRPC server, embedded LDAP and RabbitMQ streams | 4.1 | - |
| Bundles for the OTLP export of traces, LDAP and AMQP 1.0 (`spring.amqp.rabbitmq`) | 4.2 | - |

## 2. Configure

The server, mutual TLS and a client, from PEM files that cert-manager or a secret volume writes (Spring Boot 4; on 3.4
and 3.5 the client property is `spring.http.client.ssl.bundle`):

```yaml
server:
  port: 8443
  ssl:
    bundle: server
    client-auth: need
spring:
  ssl:
    bundle:
      pem:
        server:
          reload-on-update: true
          keystore:
            certificate: file:/etc/tls/server/tls.crt
            private-key: file:/etc/tls/server/tls.key
            verify-keys: true
          truststore:
            certificate: file:/etc/tls/server/ca.crt
        inventory:
          reload-on-update: true
          keystore:
            certificate: file:/etc/tls/client/tls.crt
            private-key: file:/etc/tls/client/tls.key
            verify-keys: true
          truststore:
            certificate: file:/etc/tls/client/ca.crt
  http:
    clients:
      ssl:
        bundle: inventory
```

- **PEM or PKCS12:** both work in every bundle. PEM fits Kubernetes secrets and cert-manager; PKCS12 fits files from
  `keytool`. Avoid JKS for new stores: it is the old format of the JDK.
- **`location`, `certificate` and `private-key`** take `classpath:` and `file:` locations, or the PEM text itself.
- **Several keys in one keystore:** the server needs `key.alias`. A client ignores it: give each client identity its own
  keystore.
- **The management port** (`management.server.port`) uses the TLS of `server.ssl` too, unless `management.server.ssl.*`
  says otherwise.
- **Protocols and ciphers:** `options.enabled-protocols` and `options.ciphers` in the bundle; the JDK client and Apache
  HttpClient both apply them.

`references/patterns.md` has complete examples in Java and Kotlin with their tests: the server with mutual TLS, a
`RestClient`, an HTTP service group, a `WebClient`, and a client that rebuilds itself when its bundle changes.

## 3. Connect clients and other services

| Client | How it gets the bundle |
|---|---|
| `RestClient` | `builder.apply(ssl.fromBundle("name"))` with `RestClientSsl`, or `spring.http.clients.ssl.bundle` for all |
| HTTP interfaces in `@ImportHttpServices` groups | `spring.http.serviceclient.<group>.ssl.bundle` (Spring Boot 4) |
| `WebClient` | `builder.apply(ssl.fromBundle("name"))` with `WebClientSsl`, or `spring.http.clients.ssl.bundle` |
| `RestTemplate` | `RestTemplateBuilder.sslBundle(bundle)`; move it to `RestClient` (`spring-http-clients-upgrade`) |
| Kafka | `spring.kafka.ssl.bundle` **and** `spring.kafka.security.protocol: SSL`, or the clients stay `PLAINTEXT` |
| Redis, RabbitMQ, MongoDB | `spring.data.redis.ssl.bundle`, `spring.rabbitmq.ssl.bundle`, `spring.mongodb.ssl.bundle`: the bundle turns TLS on |
| Elasticsearch, Cassandra, Couchbase, mail | `spring.elasticsearch.restclient.ssl.bundle`, `spring.cassandra.ssl.bundle`, `spring.couchbase.env.ssl.bundle`, `spring.mail.ssl.bundle` |
| JDBC | No bundle: the driver's own settings, such as `sslmode=verify-full&sslrootcert=/etc/tls/ca.crt` for PostgreSQL |
| Your own code | Inject `SslBundles`, and use `getBundle("name").createSslContext()` |

```yaml
spring:
  kafka:
    bootstrap-servers: kafka:9093
    security:
      protocol: SSL
    ssl:
      bundle: kafka
```

## 4. Rotate and watch

- `reload-on-update: true` reloads a bundle when its files change, after `spring.ssl.bundle.watch.file.quiet-period`
  (10 seconds by default). The web server serves the new certificate on new connections. It also works with the
  symbolic links of a Kubernetes secret volume.
- **Clients are not rebuilt:** register `SslBundles.addBundleUpdateHandler(name, ...)` and build the client again, as
  `references/patterns.md` shows, or restart the application when the certificate changes.
- The `ssl` health (Spring Boot 3.4+) turns `OUT_OF_SERVICE` when a certificate of any bundle has expired, and with it
  `/actuator/health` answers `503`. Point load balancers and Kubernetes probes at `/actuator/health/liveness` and
  `/actuator/health/readiness`, which do not include it.
- Alert on `ssl.chain.expiry` (Spring Boot 3.5+), the seconds until each chain expires, with the tags `bundle` and
  `chain`. From Spring Boot 4.1 it covers the chains of truststores too, with `source=truststore`; the health never does.

## 5. Check the pitfalls

Read `references/pitfalls.md`. Search the configuration and the code for each one and report which apply.

## 6. Verify

- Run the tests with certificates made by `references/certificates.md`: a call with the client certificate passes, a call
  without one and a call with a certificate of another CA fail in the handshake.
- Read the certificate the server sends: `keytool -printcert -sslserver localhost:8443`.
- Replace the certificate files in a test, and check that the server and the clients use the new ones.

## Report

List the bundles and what uses each, the pitfalls you found, and what you could not check, such as the certificates in
production.

## Sources

- [Spring Boot: SSL](https://docs.spring.io/spring-boot/reference/features/ssl.html)
- [Spring Boot: Configure SSL for the web server](https://docs.spring.io/spring-boot/how-to/webserver.html#howto.webserver.configure-ssl)
- [Spring Boot: Calling REST services](https://docs.spring.io/spring-boot/reference/io/rest-client.html)
- [JDK: keytool](https://docs.oracle.com/en/java/javase/25/docs/specs/man/keytool.html)
