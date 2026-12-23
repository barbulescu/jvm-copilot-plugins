# WireMock 2.x to 3.13

Upgrade to 2.35.2 first. WireMock 3 needs Java 11, `wiremock-jetty12` needs Java 17. The JSON API and the mapping files
stay compatible.

## The artifact

| 2.x | 3.x |
|---|---|
| `com.github.tomakehurst:wiremock-jre8` | `org.wiremock:wiremock`, or `org.wiremock:wiremock-jetty12` in a Spring Boot 3 or 4 project |
| `com.github.tomakehurst:wiremock-jre8-standalone` | `org.wiremock:wiremock-standalone` |
| `org.wiremock:wiremock-webhooks-extension` | Nothing: webhooks are part of WireMock since 3.1.0 |

The Java packages stay the same, `com.github.tomakehurst.wiremock`.

## Behaves differently

These come first, because the tests can stay green.

| Change | What to check |
|---|---|
| Templates work for each stub with `withTransformers("response-template")`, without registering anything. On 2.35.2, the same stub returned the template text unless the transformer was registered | Tests that expected the text `{{...}}` in an answer |
| Two WireMock artifacts on the class path, for example `wiremock-jre8-standalone` from Spring Cloud Contract 4.x and `org.wiremock:wiremock-standalone`, have the same classes. The first one on the class path wins | `dependency:tree`. Remove one, see `from-spring-cloud-contract.md` |
| The extension interfaces `ResponseDefinitionTransformer` and `ResponseTransformer` are deprecated; 3.x has `ResponseDefinitionTransformerV2` and `ResponseTransformerV2` | Custom extensions. Move them to the V2 interfaces now |
| The main class of the standalone JAR is `wiremock.Run` | Scripts that start WireMock with `WireMockServerRunner` |

## Does not build or does not start

| Change | What to do |
|---|---|
| `new ResponseTemplateTransformer(false)` does not compile | Remove it. Use `withTransformers("response-template")` on the stubs, or `wireMockConfig().globalTemplating(true)` |
| `org.wiremock:wiremock` in a Spring Boot 3 or 4 project fails: `Jetty 11 is not present and no suitable HttpServerFactory extension was found` | `org.wiremock:wiremock-jetty12`, `org.wiremock:wiremock-standalone`, or `wiremock-spring-boot` |
| Guava types in the public API are replaced by Java types | Custom extensions and code that uses WireMock's model classes. The compiler names them |

## Sources

- [WireMock 3.0.0 release notes](https://github.com/wiremock/wiremock/releases/tag/3.0.0)
- [Using WireMock with Jetty 12](https://wiremock.org/docs/jetty-12/)

Tested on 2.35.2 and 3.13.3: templates, the constructor of `ResponseTemplateTransformer`, the deprecated interfaces, and
`globalTemplating`. Tested with Maven on Spring Boot 3.5.16 and 4.2.1: the Jetty error and the three artifacts that work.
The artifact names, webhooks, the main class and Guava come from the release notes.
