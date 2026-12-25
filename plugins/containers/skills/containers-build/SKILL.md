---
name: containers-build
description: Build container images for Java and Kotlin applications, Spring Boot or not - a layered Dockerfile that extracts the Spring Boot jar with -Djarmode=tools, trains a Java 25 AOT cache during the build and runs as a non-root user, or Jib without a Dockerfile and without a Docker daemon, with platforms for ARM and x86. Knows the traps, each tested with Docker or Podman on Java 25 with Spring Boot 3.5 and 4.2 and Jib 3.5.4 - -Djarmode=layertools that Spring Boot 4 rejects, base images and Jib images that run as root, Jib images that are linux/amd64 only and run emulated on ARM, two platforms that buildTar refuses, and an AOT cache that the JVM drops when the runtime flags differ. Use when writing or reviewing a Dockerfile or Jib configuration for a JVM application, or when an image is slow to start, large or rebuilt on every change. For memory, CPU, signals and health probes at run time, use containers-run; for tests with containers, the testcontainers skills.
---

# Build images for JVM applications

**An image is a deployment artifact: small, layered, non-root, and fast to start.** Read `references/pitfalls.md`
before writing the build, and `references/patterns.md` for the files.

## Choose the build

| Situation | Build |
|---|---|
| Spring Boot, Java 25, startup time matters | Layered Dockerfile with an AOT cache, `references/patterns.md` |
| No Docker daemon on the build machine, or no Dockerfile wanted | Jib: builds and pushes from Maven, but runs no commands, so no AOT cache |
| Several services with one company base image | A shared base image with the JRE and the user, a Dockerfile per service |

## Rules

- **A JRE base of the Java version of the build,** `eclipse-temurin:25-jre` for Java 25; no JDK and no build tools in
  the final image.
- **Layers from rarely to often changed:** dependencies, the Spring Boot loader, snapshots, then the application, so that a
  code change rebuilds only the last layer.
- **Not root:** a user with a fixed id, `USER` in the Dockerfile or `<user>` in Jib.
- **Exec form:** `ENTRYPOINT ["java", ...]`, so that Java is PID 1 and gets the signals, see containers-run.
- **The AOT cache is trained in the image** with the JVM and class path it runs with, and the same GC and heap range.
- **Images for every platform that runs them:** `linux/amd64` and `linux/arm64` for ARM nodes and Apple Silicon.

## 1. Find the state

| What | Where |
|---|---|
| Java version | `maven.compiler.release`, `java.version`, the Gradle toolchain; the base image must be the same or newer |
| Spring Boot | 3.3 and newer: `-Djarmode=tools`; 4.x has no `layertools` |
| Build | `Dockerfile` or `Containerfile`, `jib-maven-plugin`, `com.google.cloud.tools.jib`, `spring-boot:build-image` |
| User | `USER` in the Dockerfile, `<container><user>` in Jib; `docker run --rm --entrypoint id IMAGE -u` prints 0 for root |
| Platform | `docker image inspect IMAGE --format '{{.Architecture}}'` |

## 2. Write the build

| Step | How |
|---|---|
| Extract the layers | `java -Djarmode=tools -jar application.jar extract --layers --destination extracted` |
| Copy them | One `COPY --from=builder` per layer, in the order of the rules |
| Train the AOT cache | `RUN java -XX:AOTCacheOutput=application.aot -Dspring.context.exit=onRefresh -jar application.jar` |
| Start with it | `ENTRYPOINT ["java", "-XX:AOTCache=application.aot", "-jar", "application.jar"]` |
| Jib | Base image, both platforms, the user and the JVM flags in the plugin; `jib:build` pushes both platforms |

The training run starts the application context and stops: it needs no database if the context starts without one, see
the spring-test-legacy skill for contexts that do.

## 3. Review

| Look for | Why |
|---|---|
| `-Djarmode=layertools` | Deprecated in Spring Boot 3.5, rejected by 4.x |
| No `USER` | Runs as root |
| `COPY target/*.jar` into the final image without layers | Every build changes the whole jar layer |
| A JDK, Maven or Gradle in the final image | Larger, more to patch |
| `ENTRYPOINT java ...` without brackets | Java is not PID 1 and never sees SIGTERM |
| Jib without `<platforms>` | `linux/amd64` only |
| `-XX:+UseZGC` or `-Xmx` over 32 GB at run time but not in training | The AOT cache is dropped |

## Verify

1. `docker build` passes, and `docker run --rm --entrypoint id IMAGE -u` prints the user id, not 0.
2. The start logs no `Unable to use AOT cache`; `-XX:AOTMode=on` in a smoke test fails if the cache cannot be used.
3. A code change rebuilds only the application layer: `docker history IMAGE` shows the dependency layers unchanged.

## Sources

- [Spring Boot: efficient container images](https://docs.spring.io/spring-boot/reference/packaging/container-images/efficient-images.html)
- [Spring Boot: Dockerfiles](https://docs.spring.io/spring-boot/reference/packaging/container-images/dockerfiles.html)
- [JEP 514: ahead-of-time command-line ergonomics](https://openjdk.org/jeps/514)
- [JEP 515: ahead-of-time method profiling](https://openjdk.org/jeps/515)
- [Jib Maven plugin](https://github.com/GoogleContainerTools/jib/tree/master/jib-maven-plugin)
