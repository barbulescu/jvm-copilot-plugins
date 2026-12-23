---
name: observability-upgrade
description: Upgrade metrics and tracing in Spring Boot applications in Java and Kotlin from Spring Boot 3.5 to 4.x - from Micrometer 1.15, Micrometer Tracing 1.5 and OpenTelemetry 1.49 to the versions of Spring Boot 4 - with the new starters, the renamed OTLP, Zipkin and tracing properties, the new packages of the customizers and the health indicators, and the new test annotations. Knows what changes without a compile error, each tested on Spring Boot 3.5 and 4.2 - the tracing dependencies of 3.5 that give no tracer on Spring Boot 4, and the old property names that Spring Boot 4 ignores, so that spans go nowhere. Use when upgrading Spring Boot in a project with Micrometer, tracing or OpenTelemetry, or when traces stop after an upgrade. For new instrumentation use observability-code.
---

# Upgrade observability

**On Spring Boot 4, the tracing dependencies of 3.5 trace nothing:** with `micrometer-tracing-bridge-otel` and
`opentelemetry-exporter-otlp` there is no `Tracer` bean and no `traceparent` header, while the application starts
without an error. **And the old property names are ignored:** with `management.otlp.tracing.endpoint` no span reaches
the endpoint. Change both first, with `references/to-4.0.md`.

## 1. Find what to change

```bash
grep -rlE "management\.(otlp\.(tracing|logging)|zipkin\.tracing|tracing\.(enabled|opentelemetry))|micrometer-tracing-bridge|opentelemetry-exporter-otlp|zipkin-reporter-brave|spring-boot-starter-aop|AutoConfigureObservability|org\.springframework\.boot\.actuate\.(autoconfigure\.(metrics|observation|tracing)|health)" src pom.xml build.gradle build.gradle.kts gradle/libs.versions.toml 2>/dev/null
```

Read the build for the Spring Boot version and the dependencies of Micrometer and OpenTelemetry.

## 2. Upgrade

| Step | Reference | Done when |
|---|---|---|
| The starters | `references/to-4.0.md` | A `Tracer` bean exists, and requests carry `traceparent` |
| The packages and the test annotations | `references/to-4.0.md` | The build compiles |
| The properties | `references/to-4.0.md` | No `management.otlp.tracing`, `management.zipkin.tracing` or `management.tracing.enabled` is left |
| What behaves differently | `references/to-4.0.md` | Spans reach the collector |

Upgrade Spring Boot on its own commit, and keep the tests of the observations green after each step.

## 3. Verify

- Send a request and find its trace in the backend, with the same trace ID in the logs.
- Compare the metrics in the backend with those before the upgrade: the same names and tags.
- Run once with `spring-boot-properties-migrator`: it logs each renamed property that it finds. Remove it after.

## Report

List what you changed, the properties you renamed, and what you could not check.

## Sources

- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Boot: tracing](https://docs.spring.io/spring-boot/reference/actuator/tracing.html)
- [Spring Boot: metrics](https://docs.spring.io/spring-boot/reference/actuator/metrics.html)
- [Micrometer Tracing](https://docs.micrometer.io/tracing/reference/)
