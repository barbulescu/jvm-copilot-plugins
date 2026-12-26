---
name: spring-ai-upgrade
description: Upgrade Spring AI from 1.1 on Spring Boot 3.5 to 2.0 on Spring Boot 4.1 and 2.1 on Spring Boot 4.2, in Kotlin and Java, with the changes that give no error first, each tested on Spring AI 1.1.8 with Kotlin 1.9.25 and Java 21 against 2.1.1 with Kotlin 2.4.21 and Java 25 - nullable and defaulted properties of data classes and nullable tool parameters that are no longer required, so the model leaves them out, the Jackson 2 Kotlin module that Spring AI no longer reads, ChatModel.call that no longer runs tools, spring.ai.openai.chat.options.* properties that are ignored, a base URL that no longer gets /v1, and Kotlin 2.4 annotations that change the schema - then the compile errors of JSpecify nullability, removed function beans and toolNames, options builders, chat memory and MCP annotations. Use when upgrading Spring AI or the Spring Boot of an application that uses Spring AI. For new code, use spring-ai-code.
---

# Upgrade Spring AI

**Spring AI 2.0 changes what the model sees and what `ChatModel` does, without an error.** The schema of data classes
and tools loses required properties, and `ChatModel.call` returns tool calls instead of running them. Before the
upgrade, write a test that keeps the schema of every tool and structured answer, see spring-ai-code, and compare it
after.

| Spring AI | Spring Boot | Kotlin of that Boot | Jackson |
|---|---|---|---|
| 1.1.8 | 3.5 | 1.9.25 | 2 |
| 2.0.4 | 4.1 | 2.3.21 | 3 |
| 2.1.1 | 4.2 | 2.4.21 | 3 |

Spring AI 2.0 needs Spring Boot 4.1 and 2.1 needs 4.2: upgrade both together, and Spring Boot first with its own guide.
From Spring AI 1.0, go to 1.1 first with the 1.x notes of the official guide.

## 1. Changes without an error

| Change | 1.1.8 | 2.1.1 | What to do |
|---|---|---|---|
| Schema of a data class for `entity` | Every property is required, also `String?` and those with a default | Only non-null properties without a default | The model now leaves out the others: check that their defaults are right, and that the Jackson 3 Kotlin module is there |
| Nullable tool parameters | Required | Optional | The model now sends `null`: handle it with `?:` in the tool |
| `com.fasterxml.jackson.module:jackson-module-kotlin` | Used | Not read, Spring AI uses Jackson 3 | `tools.jackson.module:jackson-module-kotlin`, or `entity` fails on a left-out property with a default |
| `ChatModel.call(prompt)` with tools | Runs the tools and calls the model again | Returns the tool calls; the text is empty | `ChatClient`, which runs the tools; or drive the loop with `ToolCallingManager` |
| `spring.ai.openai.chat.options.model` and the other `.options.` properties | Applied | Ignored: the default model `gpt-5.4-mini` is sent | `spring.ai.openai.chat.model`, without `.options` |
| `spring.ai.openai.base-url` | `/v1/chat/completions` is added | `/chat/completions` is added | Add `/v1` to a base URL of your own |
| `@JsonProperty` and `@JsonPropertyDescription` on constructor parameters | Not in the schema with Kotlin 1.9 | In the schema with Kotlin 2.4 (Spring Boot 4.2), not with Kotlin 2.3 (Spring Boot 4.1) | Compare the schema: a renamed property now matches what Jackson reads |

With the OpenAI starter of 2.x, tool definitions are sent with `"strict": false`. Spring AI 2.0 also changed these
defaults, according to its upgrade notes: tools that the request does not name are no longer resolved from beans
(`spring.ai.tools.resolution.fallback.enabled`), the chat memory advisors run outside the tool loop, and `entity` throws
`ContentFilteredException` for a filtered answer (2.1).

## 2. Compile errors

| Error | Cause | Fix |
|---|---|---|
| `Initializer type mismatch: expected 'String', actual 'String?'` for `val text: String = ...content()` | Spring AI 2.x is annotated with JSpecify, which Kotlin reads as strict; with 1.1 it was the warning `Type mismatch: inferred type is String? but String was expected` | `.orEmpty()`; `entity<T>()` from `org.springframework.ai.chat.client.entity` instead of `entity(T::class.java)!!` |
| `Unresolved reference 'toolNames'`, also `defaultToolNames` | Function beans resolved by name are gone, Kotlin function beans included | `FunctionToolCallback.builder(name, Function { request: Request -> ... }).inputType(Request::class.java).build()`, passed with `tools(...)`, or a `@Tool` function; a trailing lambda becomes a `Consumer`, and a `ToolCallback` bean becomes an MCP tool, see spring-ai-code |
| `options(...)` with a built `ChatOptions` | `ChatClient` takes a builder | `options(OpenAiChatOptions.builder().temperature(0.2))`, without `build()` |
| `internalToolExecutionEnabled` unresolved | The tool loop left `ChatModel` | Remove it |
| `ToolContext.getToolCallHistory()`, `TOOL_CALL_HISTORY` | The history is no longer in the tool context | Pass what the tool needs in `toolContext` |
| `org.springaicommunity.mcp.annotation.McpTool` unresolved | The MCP annotations moved into Spring AI | `org.springframework.ai.mcp.annotation.*`; the OpenRewrite recipe of Spring AI changes `.java` files only, so change the imports of `.kt` files yourself |
| `ModelOptionsUtils.toJsonString`, `jsonToMap` | Moved to `JsonHelper` and `JacksonUtils` | `JsonHelper().toJson(...)`; `JsonParser` still compiles, deprecated |
| `copy()` on options | Options are immutable | `mutate()....build()` |

## 3. Spring AI 2.1

| Change | What to do |
|---|---|
| `ChatMemory`, `MessageChatMemoryAdvisor` and the chat memory repositories are deprecated for removal in 3.0 | Move to session memory: `spring-ai-session-advisor`, `SessionAdvisors`, `spring-ai-starter-model-session-jdbc` |
| `AssistantMessage` holds ordered parts | Read reasoning with `getReasoning()`; `getToolCalls()` and `getMedia()` are unmodifiable |
| `entity` throws `ContentFilteredException` for a filtered answer, `GuardrailRefusalException` for a refusal of `SafeGuardAdvisor` | Catch them where a refusal is expected; `responseEntity` returns a `null` entity instead |

## Verify

1. The schema test of spring-ai-code shows the expected `required` lists, and the structured answers convert when the
   model leaves out every optional property.
2. No `ChatModel.call` with tools is left outside `ChatClient`, or each one drives the loop itself.
3. The startup log and the first request show the model and the URL that you configured.

## Sources

- [Upgrading to Spring AI 2.0](https://docs.spring.io/spring-ai/reference/2.1/upgrading/spring-ai-2-0.html)
- [Upgrading to Spring AI 2.1](https://docs.spring.io/spring-ai/reference/2.1/upgrading/spring-ai-2-1.html)
- [Upgrading within 1.x](https://docs.spring.io/spring-ai/reference/2.1/upgrading/spring-ai-1-x.html)
- [Migrating to session memory](https://docs.spring.io/spring-ai/reference/2.1/upgrading/session-memory.html)
- [Kotlin 2.4 annotation targets, in the kotlin plugin](../../../kotlin/skills/kotlin-upgrade/references/to-2.5.md)
