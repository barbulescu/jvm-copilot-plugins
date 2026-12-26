---
name: spring-ai-code
description: Write and review Spring AI 2.1 code in Kotlin, and in Java where it differs - ChatClient beans, structured output into data classes with entity<T>(), tools with @Tool and FunctionToolCallback, MCP server tools with @McpTool, streaming into a Flow from Spring MVC, session memory, and tests without a model. Knows the Kotlin traps, each tested on Spring AI 2.1.1 with Spring Boot 4.2.1, Kotlin 2.4.21 and Java 25 - a default value on a tool parameter that is never applied, @ToolParam(description) that makes a nullable parameter required, suspend tools that fail on every call, internal functions and value classes that change the tool name, a trailing lambda in FunctionToolCallback that returns null, the Jackson 3 Kotlin module, kotlin-reflect and -java-parameters that the schema needs, entity(List::class.java), and ThreadLocal and MDC that tools lose while streaming. Use when writing or reviewing Spring AI code, or when a tool or a structured answer misbehaves. To upgrade from Spring AI 1.x, use spring-ai-upgrade.
---

# Write Spring AI code in Kotlin

**The model sees only the JSON schema, and Spring AI builds it and calls the tools with Java reflection.** Kotlin default
values, `suspend`, `internal` and value classes are invisible to it, and most mistakes give no error: the model invents
a value or gets an error text as the tool result. Read `references/pitfalls.md` first, and `references/patterns.md` for
the code.

## Versions

| Spring AI | Spring Boot | Kotlin of that Boot | Jackson |
|---|---|---|---|
| 2.1.1 | 4.2 | 2.4.21 | 3 |
| 2.0.4 | 4.1 | 2.3.21 | 3 |
| 1.1.8 | 3.5 | 1.9.25 | 2 |

Spring AI 2.x has no coroutine API and no Kotlin DSL. Its Kotlin support is the extensions `entity<T>()` and
`responseEntity<T>()` in `org.springframework.ai.chat.client`, which are not in the Javadoc, the nullability of
constructor parameters in the JSON schema, read with `kotlin-reflect`, and Kotlin function types in
`FunctionToolCallback`. The API is annotated with JSpecify: in Kotlin, `content()` is `String?` and
`entity(Class)` returns `T?`.

## Rules

- **Three things on the classpath for Kotlin:** `tools.jackson.module:jackson-module-kotlin`, `kotlin-reflect`, and
  compilation with `-java-parameters`. The Spring Boot parent and the Spring Boot Gradle plugin set the last one.
- **Structured output into a data class:** non-null for what the answer must have, nullable with `= null` for what it
  may leave out. `entity<Triage>()` and `entity<List<Triage>>()`, never `entity(List::class.java)`.
- **Tools are plain public functions:** not `suspend`, not `internal`, and an explicit `@Tool(name = ...)` when a
  parameter is a value class. A lambda for `FunctionToolCallback` goes in `Function { ... }`, never as a trailing
  lambda.
- **An optional tool parameter is nullable, without a default value:** `limit: Int?` and `limit ?: 5` in the body.
  With `@ToolParam(description = ...)`, also `required = false`.
- **Request data reaches tools through `toolContext(...)`,** never through `ThreadLocal`, MDC or
  `SecurityContextHolder`: tools of a stream run on another thread.
- **`call()` blocks:** in a `suspend` function, run it in `withContext(Dispatchers.IO)`; stream with
  `stream().content().asFlow()`.
- **One session id per conversation on every call** with session memory: `advisors(SessionAdvisors.session(id))`.
  Take the id from the authenticated user's conversation, not from input that another user can send.
- **Test the schema of every tool:** the `required` list is the contract with the model, see `references/patterns.md`.

## 1. Find the state

| What | Where |
|---|---|
| Versions | `spring-ai-bom`, the Spring Boot parent or plugin, `kotlin.version` |
| Model | `spring-ai-starter-model-*`, `spring.ai.<provider>.*`, `spring.ai.model.chat` |
| Kotlin support | `jackson-module-kotlin` of group `tools.jackson.module`, `kotlin-reflect`, `javaParameters` or `-java-parameters` |
| Clients | `ChatClient.Builder` injections, `ChatClient` beans, `defaultSystem`, `defaultTools`, `defaultAdvisors` |
| Tools | `@Tool`, `@ToolParam`, `FunctionToolCallback`, `ToolCallback` beans, `toolContext` |
| MCP server | `spring-ai-starter-mcp-server-*`, `@McpTool`, `@McpToolParam`, `spring.ai.mcp.server.*` |
| Memory | `SessionAdvisors` and `SessionService` (2.1), or the deprecated `ChatMemory` and `MessageChatMemoryAdvisor` |
| Structured output | `entity(`, `responseEntity(`, `BeanOutputConverter`, data classes with `@JsonProperty` |

## 2. Write

| Need | How |
|---|---|
| A client with a system prompt and tools | A `ChatClient` bean from the auto-configured `ChatClient.Builder`, see patterns |
| A typed answer | `call().entity<Triage>()`; the schema goes into the prompt, the answer is parsed with the Kotlin module |
| A typed answer that must match | `entity(Triage::class.java) { it.validateSchema() }` repeats the call with the error, `{ it.useProviderStructuredOutput() }` sends the schema to providers that support it; the Kotlin `entity<T>()` has no such parameter |
| A tool | A `@Component` with `@Tool` functions, passed with `defaultTools(...)` or `tools(...)` |
| A tool from a function | `FunctionToolCallback.builder(name, Function { request: Request -> ... }).inputType(Request::class.java).build()` in the `ChatClient` bean; `inputType` is required, and a `ToolCallback` bean is also published by an MCP server starter |
| Who calls, the tenant | `toolContext(mapOf("customerId" to id))`, read with `toolContext.context` in the tool |
| A tool that calls `suspend` code | `runBlocking { ... }` inside the tool function: the tool runs on a blocking thread |
| Streaming to a browser | `stream().content().asFlow()` returned from a Spring MVC handler with `TEXT_EVENT_STREAM_VALUE`, with `kotlinx-coroutines-reactor` |
| Memory of a conversation | `SessionAdvisors.builder(sessionService).build()` as default advisors, and the session id on each call |
| Tools for other agents | `@McpTool` on a Spring bean with `spring-ai-starter-mcp-server-webmvc`; the Kotlin rules of `@Tool` apply |
| A test without a model | A scripted `ChatModel` that answers with tool calls and text, and keeps each prompt, see patterns |

## 3. Review

| Look for | Why |
|---|---|
| A default value on a `@Tool` or `@McpTool` parameter | Never applied: the parameter is required, and a missing argument fails |
| `@ToolParam(description = ...)` or `@McpToolParam(description = ...)` on a nullable parameter without `required = false` | `required` is `true` by default: the model must send a value |
| `suspend`, `internal` or a value class parameter on a tool function | The call fails, or the tool name changes |
| `FunctionToolCallback.builder(name) { request: Request -> ... }`, a trailing lambda without type arguments | Kotlin passes it as a `Consumer`: the model gets `null` |
| `jackson-module-kotlin` of group `com.fasterxml.jackson.module` with Spring AI 2.x | That is Jackson 2; Spring AI 2.x reads with Jackson 3 |
| `entity(X::class.java)` and `!!` after it | `entity<X>()` is non-null and keeps generic types |
| `ThreadLocal`, `MDC.get` or `SecurityContextHolder` in a tool | `null` when the client streams |
| A `ToolCallback` bean in an application with an MCP server starter | The MCP server publishes it to every client, see pitfalls |
| `call()` directly in a `suspend` function | Blocks the thread of the coroutine for the whole model round trip |
| A session id from a request parameter or a constant | One user reads another user's conversation |
| `spring.ai.openai.base-url` of an OpenAI-compatible server without `/v1` | Spring AI 2.x sends to `<base-url>/chat/completions` |
| `@JsonProperty` or `@JsonPropertyDescription` on a constructor parameter, Kotlin 2.3 or older | The schema does not see it, see pitfalls |

## Verify

1. A test reads the schema of each tool with `ToolCallbacks.from(...)` and checks its `required` list and the tool names.
2. A test with a scripted chat model calls each tool through `ChatClient` and checks the tool result in the second prompt.
3. Structured output converts an answer that leaves out every optional property.
4. A streamed answer that calls a tool gets the same tool result as `call()`.

## Sources

- [Spring AI 2.1 reference](https://docs.spring.io/spring-ai/reference/2.1/index.html)
- [Structured output](https://docs.spring.io/spring-ai/reference/2.1/structured-output/index.html)
- [Defining tools](https://docs.spring.io/spring-ai/reference/2.1/tools/defining.html)
- [Tool specification reference](https://docs.spring.io/spring-ai/reference/2.1/tools/reference.html)
- [Session memory with ChatClient](https://docs.spring.io/spring-ai/reference/2.1/memory/session/chat-client.html)
- [MCP server annotations](https://docs.spring.io/spring-ai/reference/2.1/mcp/annotations/server.html)
- [Stateless MCP servers](https://docs.spring.io/spring-ai/reference/2.1/mcp/server/stateless.html)
- [Spring AI 2.1.1 API](https://docs.spring.io/spring-ai/docs/2.1.1/api/)
- [ToolParam API](https://docs.spring.io/spring-ai/docs/2.1.1/api/org/springframework/ai/tool/annotation/ToolParam.html)
- [Spring Boot Gradle plugin and Kotlin](https://docs.spring.io/spring-boot/gradle-plugin/reacting.html#reacting-to-other-plugins.kotlin)
