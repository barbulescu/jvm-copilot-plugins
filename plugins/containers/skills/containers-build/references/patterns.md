# Image build patterns

Each example built and ran with Docker or Podman on Java 25, with Spring Boot 3.5.16 and 4.2.1 and Jib 3.5.4. The
application is a Spring Boot jar built by `mvn package` as `target/shop-1.0.jar`.

## Layered Dockerfile with an AOT cache

```dockerfile
# containers: layered
FROM eclipse-temurin:25-jre AS builder
WORKDIR /builder
COPY target/shop-1.0.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 1001 app
WORKDIR /application
COPY --from=builder /builder/extracted/dependencies/ ./
COPY --from=builder /builder/extracted/spring-boot-loader/ ./
COPY --from=builder /builder/extracted/snapshot-dependencies/ ./
COPY --from=builder /builder/extracted/application/ ./
RUN java -XX:AOTCacheOutput=application.aot -Dspring.context.exit=onRefresh -jar application.jar
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-XX:AOTCache=application.aot", "-jar", "application.jar"]
```

| Result | Value |
|---|---|
| User | `app`, id 1001 |
| Heap with `--memory=512m` | 75 % of the limit |
| Start of the sample application | About half the time without the cache, for example 0.36 s instead of 0.78 s |

`JAVA_TOOL_OPTIONS` comes after the training run, so the training uses the defaults; both use compressed pointers, so the
cache fits. The application layer holds only `application.jar`, a small jar whose manifest lists the jars in `lib/`.

## Jib

```xml
<!-- containers: jib -->
<plugin>
  <groupId>com.google.cloud.tools</groupId>
  <artifactId>jib-maven-plugin</artifactId>
  <version>3.5.4</version>
  <configuration>
    <from>
      <image>eclipse-temurin:25-jre</image>
      <platforms>
        <platform><architecture>amd64</architecture><os>linux</os></platform>
        <platform><architecture>arm64</architecture><os>linux</os></platform>
      </platforms>
    </from>
    <to><image>registry.example.com/shop</image></to>
    <container>
      <user>1001</user>
      <jvmFlags><jvmFlag>-XX:MaxRAMPercentage=75</jvmFlag></jvmFlags>
    </container>
  </configuration>
</plugin>
```

| Command | Result |
|---|---|
| `mvn package jib:build` | Pushes one image for both platforms to the registry |
| `mvn package jib:buildTar` | Fails: `multi-platform image building not supported when building a local tar image` |
| `mvn package jib:buildTar -Djib.from.platforms=linux/arm64` | `target/jib-image.tar` for one platform, loaded with `docker load -i` |

The image starts `java -XX:MaxRAMPercentage=75 -cp @/app/jib-classpath-file com.acme.shop.ShopApplication` as user
1001.
