# Run patterns

Each example ran with Docker or Podman on `eclipse-temurin:25-jre`, and the Spring Boot ones with 3.5.16 and 4.2.1.

## JVM flags

```dockerfile
# containers: flags
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
```

| Limit | Heap | GC |
|---|---|---|
| `--memory=512m`, no flags | 128 MB | Serial |
| `--memory=512m` with the flags above | 384 MB | Serial |
| `--memory=4g --cpus=1` | 1 GB | Serial |
| `--memory=1792m --cpus=2` | 448 MB | G1 |

A heap that fills up then ends the JVM with exit code 3 and `Terminating due to java.lang.OutOfMemoryError: Java heap
space`, and the platform restarts the container, instead of a JVM that keeps running half broken.

## An entrypoint script

When the image needs a script, for example to read secrets into the environment, the last line starts Java with `exec`:

```sh
# containers: entrypoint
#!/bin/sh
set -e
exec java -cp /app Main "$@"
```

`docker stop` then sends SIGTERM to Java as PID 1: the shutdown hooks run and the container exits with 143.

## Spring Boot

```properties
# containers: spring boot
management.endpoint.health.probes.enabled=true
spring.lifecycle.timeout-per-shutdown-phase=20s
```

| Request | Answer |
|---|---|
| `GET /actuator/health/liveness` | 200 `{"status":"UP"}` on Spring Boot 3.5 and 4.2, also outside Kubernetes |
| A request in flight when the container gets SIGTERM | Completes with 200: graceful shutdown is the default |

On Kubernetes, `terminationGracePeriodSeconds` must be longer than the shutdown phase plus a `preStop` sleep.
