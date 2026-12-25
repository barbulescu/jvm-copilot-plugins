---
name: containers-run
description: Run the JVM well in containers and on Kubernetes, for Java and Kotlin applications and Spring Boot - heap and GC under memory and CPU limits, signals and PID 1, graceful shutdown, and liveness and readiness probes. Knows what the defaults do, each tested with Docker or Podman on Java 25 with Spring Boot 3.5 and 4.2 - a heap of a quarter of the limit, Serial GC under 2 CPUs or about 1.8 GB, -Xmx above the limit that gets the JVM killed with exit 137 and no error, a shell-form ENTRYPOINT or a script without exec that never passes SIGTERM to Java, immediate shutdown that cuts requests in flight, and probe endpoints that answer 404 on Spring Boot 3.5 outside Kubernetes. Use when setting JVM flags for containers, when pods are OOMKilled, restart slowly or drop requests on deploy, or when reviewing a Kubernetes deployment of a JVM application. To build the image, use containers-build.
---

# Run the JVM in containers

**The JVM sizes itself from the container, and the defaults are cautious.** Set the heap as a share of the limit, give
the JVM the signals, and let Spring Boot finish requests before it stops. Read `references/pitfalls.md` first, and
`references/patterns.md` for the flags and settings.

## Rules

- **Heap as a share of the limit,** `-XX:MaxRAMPercentage=75`, never an `-Xmx` that does not follow the limit.
- **At least 2 CPUs and 2 GB for a server,** or choose the GC yourself: below that the JVM picks Serial GC.
- **Java is PID 1:** exec-form `ENTRYPOINT`, or `exec java` as the last line of a script.
- **Graceful shutdown stays on,** and the stop timeout of the platform is longer than
  `spring.lifecycle.timeout-per-shutdown-phase`, 30 s by default.
- **Liveness and readiness probes switched on explicitly,** so that they answer the same everywhere.

## 1. Find the state

| What | How |
|---|---|
| Limits | `docker inspect` or the pod's `resources.limits`; `java -XshowSettings:system -version` in the container |
| Heap and GC the JVM chose | `java -XX:+PrintFlagsFinal -version`, look at `MaxHeapSize`, `UseSerialGC`, `UseG1GC` |
| JVM flags | `JAVA_TOOL_OPTIONS`, `JAVA_OPTS` in scripts, `ENTRYPOINT` and `CMD`, Jib's `jvmFlags` |
| PID 1 | `docker exec CONTAINER cat /proc/1/cmdline` shows `java`, not `sh` |
| Shutdown | `server.shutdown`, `spring.lifecycle.timeout-per-shutdown-phase`, the pod's `terminationGracePeriodSeconds` |
| Probes | `management.endpoint.health.probes.enabled`; `/actuator/health/liveness` and `/readiness` |

## 2. Set it up

| Setting | Value |
|---|---|
| Heap | `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75`; lower it for many threads or large direct buffers |
| GC | G1 from 2 CPUs and 1792 MB; below that `-XX:+UseG1GC` if pauses matter more than memory |
| Out of memory | `-XX:+ExitOnOutOfMemoryError`, and a heap dump to a volume if it is needed |
| Shutdown | Default `server.shutdown=graceful`; a `preStop` sleep of a few seconds on Kubernetes, so that the endpoints drop the pod first |
| Probes | `management.endpoint.health.probes.enabled=true`; liveness only checks the application, never a database |

## 3. Review

| Look for | Why |
|---|---|
| `-Xmx` fixed in the image | Killed with exit 137 when the limit is lower, without an error in the log |
| No heap flag | A quarter of the limit for the heap |
| `--cpus=1` or a CPU limit below 2 | Serial GC |
| `ENTRYPOINT java -jar ...`, or a script that calls `java` without `exec` | No SIGTERM: killed after the timeout, no shutdown hooks |
| `server.shutdown=immediate` | Requests in flight fail on every deploy |
| A liveness probe that includes the database | Restarts every pod when the database is down |

## Verify

1. `docker run --rm --memory=512m IMAGE` with `-XX:+PrintFlagsFinal` shows the heap and GC that were meant.
2. `docker stop` returns at once and the container exits with 143, not 137.
3. A request in flight during `docker stop` completes, and `/actuator/health/liveness` answers 200.

## Sources

- [Spring Boot: graceful shutdown](https://docs.spring.io/spring-boot/reference/web/graceful-shutdown.html)
- [Spring Boot: Kubernetes probes](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html#actuator.endpoints.kubernetes-probes)
- [Spring Boot: deploying to Kubernetes](https://docs.spring.io/spring-boot/how-to/deployment/cloud.html#howto.deployment.cloud.kubernetes)
- [Docker: ENTRYPOINT shell and exec form](https://docs.docker.com/reference/dockerfile/#shell-and-exec-form)
