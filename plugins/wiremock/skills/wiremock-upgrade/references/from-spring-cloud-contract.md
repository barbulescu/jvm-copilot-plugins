# Spring Cloud Contract WireMock to wiremock-spring-boot

**Spring no longer maintains Spring Cloud Contract.** Since July 2026 it belongs to Stubborn.sh, and Spring Cloud removes
it from its release trains: 2025.0.3 still manages 4.3.4, 2025.1.2 manages 5.0.3, and 2025.1.3 and newer manage nothing.

| Spring Cloud Contract | Spring Boot | WireMock it brings |
|---|---|---|
| 4.3.x | 3.5 | `com.github.tomakehurst:wiremock-jre8-standalone` 2.35.2 |
| 5.0.x | 4.0 | `org.wiremock:wiremock-standalone` 3.13.2 |

So **a project on Spring Boot 3.5 with `@AutoConfigureWireMock` tests with WireMock 2.35.2,** even when it also declares
WireMock 3. With both on the class path, WireMock 3's classes win, and Spring Cloud Contract fails to start the context:
`NoSuchMethodError: 'void com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformer.<init>(boolean)'`.

## Which way

| The project uses | Move to |
|---|---|
| Only `@AutoConfigureWireMock` and stubs | `org.wiremock.integrations:wiremock-spring-boot` 4.4.5, below |
| Contracts, the stub runner, or the contract verifier | Stubborn Contract: the BOM `sh.stubborn:stubborn-contract-dependencies`, packages `sh.stubborn.contract` instead of `org.springframework.cloud.contract`. Follow its [transition guide](https://stubborn.sh/transition-guide/) |

## From @AutoConfigureWireMock to @EnableWireMock

1. Replace `spring-cloud-contract-wiremock` with `org.wiremock.integrations:wiremock-spring-boot` in the test scope. It
   brings `wiremock-jetty12` 3.13.3, which works with the Jetty 12 of Spring Boot 3 and 4. Remove other WireMock artifacts.
2. Replace `@AutoConfigureWireMock(port = 0)` with `@EnableWireMock`. It sets `wiremock.server.port`, as Spring Cloud
   Contract does, and `wiremock.server.baseUrl`.
3. Better, give each remote service its own server and property:
   `@EnableWireMock(@ConfigureWireMock(name = "user-service", baseUrlProperties = "user-service.url"))`, and inject it
   with `@InjectWireMock("user-service") WireMockServer userService`. See `wiremock-code`, `references/patterns.md`.
4. Mapping files: `wiremock-spring-boot` looks for them in the directories `wiremock`, `stubs` and `mappings` of the
   working directory. `@ConfigureWireMock(filesUnderClasspath = ...)` or `filesUnderDirectory` changes that. Move the files
   of `@AutoConfigureWireMock(stubs = ...)` there.
5. Add `checkForUnmatchedRequests()` in `@AfterEach`: neither library fails a test on an unmatched request.

Tested with Maven: Spring Cloud Contract 4.3.4 on Spring Boot 3.5.16 alone and next to WireMock 3.13.3, and
`wiremock-spring-boot` 4.4.5 on Spring Boot 3.5.16 and 4.2.1, with and without `@ConfigureWireMock`. The release trains
were read from the `spring-cloud-dependencies` BOMs, the mapping directories from the WireMock documentation.

## Sources

- [A New Home for Spring Cloud Contract: Transitioning to Stubborn.sh](https://spring.io/blog/2026/07/06/spring-cloud-contract-transition-to-stubbornsh)
- [WireMock Spring Boot integration](https://wiremock.org/docs/spring-boot/)
