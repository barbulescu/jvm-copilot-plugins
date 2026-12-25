# Pitfalls of image builds

Each row was tested with Docker or Podman on Java 25 with `eclipse-temurin:25-jre` (Temurin 25), Spring Boot 3.5.16
(Boot 3.5) or 4.2.1 (Boot 4.2), and Jib 3.5.4.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `-Djarmode=layertools` | Spring Boot 3.5 warns `This command is deprecated. Use '-Djarmode=tools extract --layers --launcher' instead.`, 4.2 fails with `Unsupported jarmode 'layertools'` | `java -Djarmode=tools -jar application.jar extract --layers --destination extracted` | Boot 3.5, Boot 4.2 |
| An image without `USER` | Runs as root: `id -u` prints 0, for the Temurin image and for Jib's default | `useradd` and `USER` in the Dockerfile, `<container><user>` in Jib | Temurin 25, Jib 3.5.4 |
| Jib without `<platforms>` | Builds `linux/amd64` only: ARM nodes and Apple Silicon run it emulated, Podman warns `image platform (linux/amd64) does not match the expected platform` on ARM | `<platforms>` with `amd64` and `arm64` | Jib 3.5.4 |
| Two platforms with `jib:buildTar` | Fails: `multi-platform image building not supported when building a local tar image` | `-Djib.from.platforms=linux/arm64` or `linux/amd64` for local builds | Jib 3.5.4 |
| Runtime flags that change compressed pointers, such as `-XX:+UseZGC` or `-Xmx40g`, with an AOT cache trained without them | The JVM logs `Unable to use AOT cache.` and starts without it, as slow as before | Train with the same GC and heap range; `-XX:AOTMode=on` makes the start fail instead | Temurin 25 |
