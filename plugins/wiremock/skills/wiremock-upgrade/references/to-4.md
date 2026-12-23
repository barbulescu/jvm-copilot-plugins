# WireMock 3.13 before 4.0

WireMock 4.0 is in beta: 4.0.0-beta.47 in December 2026, with breaking changes between betas. **Stay on 3.13 for now.**
Prepare the project, so that the step is small when 4.0.0 is released.

## Prepare on 3.13

- Java 17, and `org.wiremock:wiremock-jetty12` instead of `org.wiremock:wiremock`. WireMock 4 runs on Jetty 12.1 only.
- Move custom extensions to the V2 interfaces, such as `ResponseDefinitionTransformerV2`.
- Do not change `StubMapping`, `ResponseDefinition` or `RequestPattern` objects with their setters.
- Configure one `Content-Type` header per stub.

## Does not build

| Change in 4.0 beta | What to do |
|---|---|
| `WireMockExtension` and `@WireMockTest` are in their own artifact: `package com.github.tomakehurst.wiremock.junit5 does not exist` | Add `org.wiremock:wiremock-junit5`. The standalone JAR has no JUnit classes either |
| `WireMockRule` for JUnit 4 is in `org.wiremock:wiremock-junit4` | Add it, or move the tests to JUnit 5 with the `junit-upgrade` skill |
| `Options.jettySettings()` and the `jetty...` options of `wireMockConfig()`, such as `jettyAcceptors`, are removed | Give the settings to the Jetty server factory: `wireMockConfig().extensions(new JettyHttpServerFactory(JettySettings.Builder.aJettySettings().withAcceptors(4).build()))` |
| `StubMapping`, `ResponseDefinition`, `RequestPattern`, `Metadata`, `Parameters` and `GlobalSettings` are immutable: the setters are gone | `stubMapping.transform(builder -> builder.setRequest(pattern))` |
| No transitive `jetty-webapp`, `jetty-proxy`, `jetty-client` and other Jetty modules | Declare the Jetty modules that the project's own code uses |
| The legacy recorder is removed | Record with `startRecording` and `stopRecording` |

## Behaves differently

| Change | What to check |
|---|---|
| A stub with two `Content-Type` headers sends both. WireMock 3 sent only the last one | Clients that fail on two headers. Keep one |
| Stub mappings are written without the `uuid` field. Files with `uuid` still load | Tools that read the saved mappings |

## Sources

- [WireMock v4 Beta](https://wiremock.org/docs/v4/)
- [WireMock releases](https://github.com/wiremock/wiremock/releases), the sections "Breaking Changes" of the 4.0.0 betas

Tested on 3.13.3 and 4.0.0-beta.47: the JUnit classes in the JARs, `jettySettings()` and the Jetty server factory, the
setters of `StubMapping` and `transform`, two `Content-Type` headers, and a mapping file with `uuid`. The other entries come from the documentation and the release notes.
