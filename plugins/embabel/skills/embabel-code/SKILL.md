---
name: embabel-code
description: Write and review Embabel Agent 1.5 code in Kotlin - @Action functions that the GOAP planner chains by their types toward an @AchievesGoal, model calls through OperationContext.ai() with createObject<T>() and Bean Validation, tools with @LlmTool, @State classes, goals exported over MCP, and tests without a model. Knows the Kotlin traps, each tested on Embabel 1.5.6 with Spring Boot 4.1.1, Kotlin 2.3.21 and Java 25 - suspend actions, default values on action parameters and null returns that leave a plan stuck or failing, inner @State classes, suspend and value class tools, @LlmTool.Param that makes a parameter required, createObject with a KClass, validation without @field:, goals that MCP does not publish, a base-url without /v1, ten retries of every failed call, and models that a patch release removes. Use when writing or reviewing Embabel agents, or when a plan gets stuck. To choose between Embabel and Spring AI, use embabel-or-spring-ai.
---

# Write Embabel agents in Kotlin

**The planner chains actions by the types of their parameters and return values.** An action can run when an object of
each of its non-null parameter types is on the blackboard, its return value goes on the blackboard, and the process ends
when the return type of a goal is there. A parameter that no action produces, or a return value that never comes, gives
no compile error and often no startup error: the process gets stuck, and `invoke` throws
`NullPointerException: get(...) must not be null`. Read `references/pitfalls.md` first, and `references/patterns.md`
for the code.

## Versions

| Embabel | Spring Boot | Spring AI | Kotlin of Embabel | Kotlin of that Boot |
|---|---|---|---|---|
| 1.5.6 | 4.1 | 2.0.3 | 2.2.21 | 2.3.21 |
| 1.0.0 | 3.5 | 1.1.7 | 2.1.10 | 1.9.25 |

Embabel 1.5 is Embabel 1.0 moved to Spring Boot 4, Spring AI 2 and Jackson 3. Embabel 1.5.6 with the Spring Boot 4.2.1
parent, Kotlin 2.4.21 and the Spring AI 2.1.1 BOM passed the same tool and structured output probes; Embabel itself is
built and tested on Spring Boot 4.1.

Embabel is written in Kotlin. It calls `@LlmTool` functions with Kotlin reflection, so a default value is applied and an
`internal` function keeps its name. `createObject<T>(prompt)` is an extension in `com.embabel.agent.api.common`, and a
nullable action parameter is optional. It has no coroutine API: actions and tools are plain blocking functions, and
`invokeAsync` returns a `CompletableFuture`.

## Rules

- **An action is a plain function:** `@Action fun triage(request: SupportRequest, context: OperationContext): Triage`.
  Not `suspend`, and no default values on its parameters. `internal` is fine.
- **An optional input is a nullable parameter:** `note: Note?` is `null` when no `Note` is on the blackboard.
- **A goal is `@AchievesGoal` on the action that returns the final type.** To publish it over MCP:
  `export = Export(remote = true, name = "...", startingInputTypes = [SupportRequest::class])`, and
  `spring.ai.mcp.server.protocol: STREAMABLE`.
- **Model calls go through `context.ai()`** in an action, or an injected `Ai` elsewhere. Typed answers with
  `createObject<Triage>(prompt)`, never `createObject(prompt, Triage::class)`.
- **Data classes for answers:** non-null for what the answer must have, nullable with `= null` for what it may leave
  out, and Bean Validation with `@field:`, such as `@field:NotBlank`: an invalid answer goes back to the model.
- **Tools are plain functions with `@LlmTool`:** not `suspend`, no value class parameters. An optional parameter has a
  default value, with `required = false` when it has `@LlmTool.Param`. `withToolObject(...)` also takes an object with
  Spring AI `@Tool` functions.
- **`@State` classes are nested without `inner`, or top-level.**
- **Limit the retry:** `embabel.agent.platform.llm-operations.data-binding.max-attempts`. The default, 10, sends a
  failing request ten times.
- **Start a goal with `AgentInvocation.create<T>(agentPlatform)`:** `invoke` blocks, `invokeAsync(...).await()` in a
  coroutine, and `run(...)` with `status` when the plan may not reach the goal.
- **Test each action** with `FakeOperationContext`, and each goal with `EmbabelMockitoIntegrationTest`, which fails when
  the plan gets stuck.

## 1. Find the state

| What | Where |
|---|---|
| Versions | `embabel-agent-dependencies` BOM, the Spring Boot parent or plugin, `kotlin.version` |
| Models | `embabel-agent-starter-<provider>`, `embabel.agent.platform.models.*`, `embabel.models.default-llm`, `withLlm(...)` |
| Agents | `@Agent`, `@EmbabelComponent`, `@Action`, `@AchievesGoal`, `@Condition`, `@State` |
| Model calls | `context.ai()`, `Ai`, `PromptRunner`, `createObject`, `generateText`, `LlmOptions` |
| Tools | `@LlmTool`, `@LlmTool.Param`, `withToolObject`, `withToolGroup`, Spring AI `@Tool` |
| Starting agents | `AgentInvocation`, `AgentPlatform`; `embabel-agent-starter-mcpserver` and `Export(remote = true)` |
| Retry | `embabel.agent.platform.llm-operations.data-binding.*` |
| Tests | `FakeOperationContext`, `FakePromptRunner`, `EmbabelMockitoIntegrationTest`, `whenCreateObject` |

## 2. Write

| Need | How |
|---|---|
| A step that calls the model | `@Action` with an `OperationContext` parameter: `context.ai().withDefaultLlm().createObject<T>(prompt)` |
| Another model for one step | `context.ai().withLlm(LlmOptions.withModel("..."))`, or `withLlm(LlmOptions.withAutoLlm().withTemperature(0.2))` |
| Plain text | `generateText(prompt)` |
| Tools for one call | `withToolObject(OrderTools(orders, customerId))`, built per call with what the model may see, see patterns |
| Branches and loops | `@State` classes that actions return; actions on the state class run while it is the current state |
| A goal for Claude Desktop or another agent | `Export(remote = true, ...)` with `startingInputTypes`, and `embabel-agent-starter-mcpserver` |
| A goal from a controller or service | `AgentInvocation.create<SupportReply>(agentPlatform).invoke(request)`, see patterns |
| An OpenAI-compatible server | `embabel-agent-starter-openai-custom` with `base-url` ending in `/v1`, `models` and `default-llm` |
| Spring AI code in the same application | A Spring AI model starter with its own `spring.ai.*` properties: Embabel creates no `ChatModel` bean |
| A test of one action | `FakeOperationContext.create()`, `expectResponse(answer)`, then `llmInvocations` for the prompt and tools |
| A test of the plan | `EmbabelMockitoIntegrationTest`, `whenCreateObject({ "..." in it }, T::class.java).thenReturn(...)`, a test API key |
| The schema of the tools | `Tool.fromInstance(tools)` and `definition.inputSchema.toJsonSchema()` |

## 3. Review

| Look for | Why |
|---|---|
| `suspend` on an `@Action` or `@LlmTool` function | The plan gets stuck, or every tool call fails |
| A default value on an `@Action` parameter | Every run fails with `ClassNotFoundException` |
| An action that returns `T?` | When it returns `null` and no other action reaches the goal, `invoke` throws a `NullPointerException` |
| `inner class` with `@State` | The application does not start |
| `createObject(prompt, X::class)` | Does not compile; the guide's Kotlin examples have it |
| `@NotBlank`, `@Size` and the like without `@field:` on Kotlin 2.3 | Not checked: an invalid answer is returned |
| A nullable `@LlmTool` parameter without `= null`, or `@LlmTool.Param` without `required = false` on a defaulted one | The model must send it |
| A value class parameter on an `@LlmTool` function | Every call fails |
| `Export(remote = true)` without `startingInputTypes`, or an MCP server without `protocol: STREAMABLE` | The goal is not published, or `/mcp` is 404 |
| `base-url` of `openai.custom` without `/v1` | 404 on every call |
| No `data-binding.max-attempts` | A failing request is sent ten times |
| A model name in `default-llm` or `withLlm(...)` | It must be in the catalog of the Embabel version, see pitfalls |
| An injected `ChatClient.Builder` without a Spring AI model starter | Fails on first use |
| Tools that take a customer id from the model | Build the tool object per call with the id of the authenticated caller instead |

## Verify

1. A planning test with `EmbabelMockitoIntegrationTest` reaches each goal from its starting input.
2. A unit test of each action with `FakeOperationContext` checks the prompt and the tools.
3. A test reads the schema of each tool object with `Tool.fromInstance` and checks its `required` list.
4. The startup log has no `DUPLICATE_ACTION_NAME`, and an MCP client lists each exported goal.

## Sources

- [Embabel Agent guide 1.5.6](https://docs.embabel.com/embabel-agent/guide/1.5.6/)
- [Annotation model](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.annotations)
- [Tools](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.tools)
- [Using states](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.states)
- [Testing](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.testing)
- [MCP](https://docs.embabel.com/embabel-agent/guide/1.5.6/#reference.integrations__mcp)
- [OpenAI-compatible models](https://docs.embabel.com/embabel-agent/guide/1.5.6/#openai-custom)
- [embabel-agent on GitHub](https://github.com/embabel/embabel-agent)
- [Kotlin agent template](https://github.com/embabel/kotlin-agent-template)
