# Pitfalls of Embabel in Kotlin

Each row was tested on Java 25 with Embabel 1.5.6, Spring Boot 4.1.1 and Kotlin 2.3.21: planning with
`EmbabelMockitoIntegrationTest` (Agent), model calls through `embabel-agent-starter-openai-custom` (Custom) or
`embabel-agent-starter-openai` (OpenAI) against a local server that answers like the OpenAI API, an MCP client over HTTP
(MCP), building (Compile) or starting (Startup) a project, and the examples of patterns.md (Examples). Kotlin 2.4 is the
Custom probe on Spring Boot 4.2.1 with Kotlin 2.4.21.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A `suspend` action | Embabel registers it twice and logs `DUPLICATE_ACTION_NAME` at startup, and both need a `kotlin.coroutines.Continuation` on the blackboard: the process gets stuck, and `invoke` throws `NullPointerException: get(...) must not be null` | A plain function, with `runBlocking` around the `suspend` calls inside | Agent |
| A default value on an action parameter, `priority: Int = 3` | The planner reads the parameter as an input of type `int`, and the run fails with `ClassNotFoundException: int` | No default value: a constant or a constructor property, or a nullable parameter of a domain type for an optional input | Agent |
| An action that returns `null` | Embabel plans again; when no other action reaches the goal, the process is `STUCK` and `invoke` throws `NullPointerException: get(...) must not be null` | `run(...)`, and `status` before `resultOfType(...)`, see patterns | Agent |
| An `inner class` with `@State` | The application does not start: `@State class 'Open' is a non-static inner class` | A nested class without `inner`, or a top-level one, with what it needs in its constructor | Agent, Startup |
| `@Export(remote = true)` without `startingInputTypes` | The MCP server does not publish the goal, and logs no warning | `Export(remote = true, name = "...", startingInputTypes = [SupportRequest::class])` | MCP |
| No `spring.ai.mcp.server.protocol` with `embabel-agent-starter-mcpserver` | The server speaks the deprecated SSE transport at `/sse`, and `/mcp` answers 404, though the guide says that Streamable HTTP is the default | `spring.ai.mcp.server.protocol: STREAMABLE` | MCP |
| A `suspend` function with `@LlmTool` | The schema is right, but the model gets `Tool invocation failed` | A plain function, with `runBlocking` around the `suspend` calls inside | Custom |
| A value class parameter on an `@LlmTool` function | The model gets `object of type java.lang.String is not an instance of com.acme.shop.OrderId` | A `String` parameter, and the value class built in the body | Custom |
| A nullable `@LlmTool` parameter without a default value, `unit: String?` | The schema requires it, unlike a nullable `@Tool` parameter in Spring AI | `unit: String? = null` | Custom |
| `@LlmTool.Param(description = ...)` on a parameter with a default value | `required` is `true` by default, so the schema requires the parameter; when the model leaves it out, the default still applies | `@LlmTool.Param(description = "...", required = false)` | Custom |
| `createObject(prompt, Film::class)`, as in the Kotlin examples of the guide | It does not compile: `PromptRunner` takes a `Class`, and there is no overload for `KClass` | `createObject<Film>(prompt)` with `import com.embabel.agent.api.common.createObject` | Compile |
| A Bean Validation annotation without `@field:`, `@NotBlank val name: String` | Kotlin 2.3 puts it on the constructor parameter, where the validator does not look: a blank answer is returned, and the model is not asked again. Kotlin 2.4, of Spring Boot 4.2, puts it on the field too | `@field:NotBlank` | Custom, Kotlin 2.4 |
| `base-url` of an OpenAI-compatible server without `/v1`, as in the Groq example of the guide | Embabel 1.5 sends to `<base-url>/chat/completions`: a 404, ten times, then `NotFoundException` | `base-url: https://api.groq.com/openai/v1` | Custom |
| A failing model call with the default retry | Embabel wraps each model call in a retry of 10 attempts, 30 ms apart, which also repeats a 404; the `max-attempts` of the provider does not limit it | `embabel.agent.platform.llm-operations.data-binding.max-attempts` | Custom |
| A model that a patch release removed from the catalog, `gpt-5` | `NoSuitableModelException` on the first call, without a request: Embabel 1.5.6 removed the `gpt-5` models from its OpenAI catalog, and deprecated their constants in `OpenAiModels` | A model of the catalog in `default-llm` and `withLlm(...)`, checked after each upgrade | OpenAI |
| Spring AI's `ChatClient.Builder` in an Embabel application | The bean exists, but its first use fails: `No qualifying bean of type 'org.springframework.ai.chat.model.ChatModel'`. Embabel creates its models without Spring AI beans | `context.ai()` or an injected `Ai`; for Spring AI code, a Spring AI model starter with its own `spring.ai.*` properties | Custom, OpenAI |
| `EmbabelMockitoIntegrationTest` with a model starter and no API key | The context fails with `OpenAI API key required`, though the model is a mock | A test key in `src/test/resources/application.properties`, see patterns | Examples |
