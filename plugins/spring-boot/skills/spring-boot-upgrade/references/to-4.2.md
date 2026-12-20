# Spring Boot 4.0 to 4.2

## 4.0 to 4.1

| Change | What to do or check |
|---|---|
| Code that was deprecated in 4.0 can be gone | Fix the warnings first |
| **`logging.file.max-history`, `max-size` and `total-size-cap` are ignored** | `logging.logback.rollingpolicy.max-history`, `max-file-size`, `total-size-cap`. Otherwise log files grow or disappear with the default limits |
| jOOQ 3.20 needs Java 21 | Upgrade Java, or set an older `jooq.version` |
| `-DskipTests` still runs the AOT processing of tests | `-Dmaven.test.skip=true` skips it |
| `layertools` JAR mode is removed | `java -Djarmode=tools -jar app.jar extract --layers`. Look in Dockerfiles |
| `spring.data.jpa.repositories.bootstrap-mode=deferred` fails without a task executor | Define one, or remove the setting |
| Derby support is deprecated | Move to H2 or HSQL |
| The temporary Tomcat directory is deleted at shutdown | Set `server.tomcat.basedir`, if you need its files |

## 4.1 to 4.2

| Change | What to do or check |
|---|---|
| **`spring-boot-starter-amqp` is now AMQP 1.0** | For RabbitMQ as before: `spring-boot-starter-rabbitmq`. The packages change from `org.springframework.boot.amqp` to `org.springframework.boot.rabbitmq`, the properties stay |
| **`X-Forwarded-Prefix` is ignored** | Links and redirects behind a proxy that removes a path. `server.request.header.forwarded.use-prefix=true`. With Tomcat or Jetty, also set `server.request.header.forwarded.strategy=framework`, or the start fails |
| `server.forward-headers-strategy` is deprecated | `server.request.header.forwarded.strategy`, with `web-server` in place of `native`. The start fails if both are set |
| Redirects from Tomcat are relative | `server.tomcat.servlet.use-relative-redirects=false` |
| `RestTemplate` and `TestRestTemplate` are deprecated | `RestClient` and `RestTestClient`. They are deprecated for removal, so do not use them in new code |
| **`spring.data.redis.database` now also works with master/replica nodes** | It was ignored before, so the data is in database 0. Remove the setting to keep using it |
| WebFlux uploads: at most 1 MB on disk per part, and 50 parts | `spring.webflux.multipart.max-disk-usage-per-part`, `max-parts` |
| Form and query parameters nested more than 5 levels return 400 | `setMaxNestedPathDepth` in an `@InitBinder` method |
| Duplicate or empty parameters in `Accept` and `Content-Type` are rejected | Old clients that send them |
| XML from JAXB classes is not configured on the server | Register the converter, if you return XML |
| `ProblemDetail` has no `instance` value | Set it yourself, if clients use it |
| Metrics for 5xx responses contain the exception name in `error` | Alerts that count `error` |
| `classpath:/` as a location for static files stops the start | Use a folder such as `classpath:/static/`. The old value exposed all files |
| `EnvironmentPostProcessor` in the old package `org.springframework.boot.env` is gone | `org.springframework.boot.EnvironmentPostProcessor`, also in `spring.factories`. Paketo images: set `BP_SPRING_CLOUD_BINDINGS_DISABLED=true` until Spring Cloud Bindings supports 4.2 |
| SSL bundles with `options` fail for gRPC, LDAP and OTLP | Use a separate bundle without options |
| Pulsar support is deprecated | It moved to the Apache Pulsar project, with its own starter |
| `build-image` uses Ubuntu 26.04 | Set `builder` to keep the old one |

The properties migrator can now fail the start, which makes it useful in CI: set
`spring.properties.migrator.fail` to `on-warning` or `on-error`.
