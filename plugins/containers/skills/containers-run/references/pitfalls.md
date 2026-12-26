# Pitfalls of the JVM in containers

Each row was tested with Docker or Podman on Java 25 with `eclipse-temurin:25-jre` (Temurin 25), and the Spring Boot
rows with 3.5.16 (Boot 3.5) and 4.2.1 (Boot 4.2).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| No heap flag | The heap is a quarter of the limit: 128 MB of 512 MB | `-XX:MaxRAMPercentage=75`: 384 MB of 512 MB | Temurin 25 |
| Fewer than 2 CPUs or less than 1792 MB | Serial GC: with 1 GB and 2 CPUs, or with 4 GB and 1 CPU | 2 CPUs and 1792 MB or more for G1, or `-XX:+UseG1GC` | Temurin 25 |
| `-Xmx` above the memory limit | Without swap, as on Kubernetes, the kernel kills the JVM with exit 137 when the heap grows past the limit, after about 400 MB of 512 MB, without an `OutOfMemoryError` in the log | `-XX:MaxRAMPercentage`: the JVM throws `java.lang.OutOfMemoryError: Java heap space` instead | Temurin 25 |
| A shell-form `ENTRYPOINT`, such as `ENTRYPOINT java -cp /app Main` | The shell is PID 1 and Java, a child of it, never gets SIGTERM: `docker stop` kills it after the timeout with exit 137, and the shutdown hooks do not run | Exec form `ENTRYPOINT ["java", "-cp", "/app", "Main"]`: exit 143 at once, the hooks run | Temurin 25 |
| An entrypoint script that calls `java` without `exec` | The same as the shell form: exit 137 after the timeout | `exec java ...` as the last line | Temurin 25 |
| `server.shutdown=immediate` | A request in flight when the container stops gets no answer | Keep the default, graceful: the request completes with 200 | Boot 3.5, Boot 4.2 |
| Liveness and readiness probes without configuration | Spring Boot 3.5 answers 404 for `/actuator/health/liveness` unless it runs on Kubernetes; 4.2 switches them on everywhere | `management.endpoint.health.probes.enabled=true` | Boot 3.5, Boot 4.2 |
