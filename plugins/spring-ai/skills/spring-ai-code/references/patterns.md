# Spring AI patterns in Kotlin

Each example ran with Spring AI 2.1.1, Spring Boot 4.2.1, Kotlin 2.4.21 and Java 25, against a local server that answers
like the OpenAI Chat Completions API, and the tests at the end ran as they are.

The examples are one support application of a shop: a chat with memory that answers with the tools of the order
service, a triage that turns a message into a data class, and the same tools for other agents over MCP.

## Dependencies

```xml
<!-- spring-ai: dependencies -->
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.springframework.ai</groupId>
      <artifactId>spring-ai-bom</artifactId>
      <version>2.1.1</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webmvc</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-session-advisor</artifactId>
  </dependency>
  <dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server-webmvc</artifactId>
  </dependency>
  <dependency>
    <groupId>org.jetbrains.kotlin</groupId>
    <artifactId>kotlin-reflect</artifactId>
  </dependency>
  <dependency>
    <groupId>tools.jackson.module</groupId>
    <artifactId>jackson-module-kotlin</artifactId>
  </dependency>
  <dependency>
    <groupId>org.jetbrains.kotlinx</groupId>
    <artifactId>kotlinx-coroutines-reactor</artifactId>
  </dependency>
</dependencies>
```

With the Spring Boot parent, the `kotlin-maven-plugin` compiles with `-java-parameters`. In Gradle, the Spring Boot
plugin does the same:

```kotlin
// spring-ai: gradle
dependencies {
    implementation(platform("org.springframework.ai:spring-ai-bom:2.1.1"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.ai:spring-ai-starter-model-openai")
    implementation("org.springframework.ai:spring-ai-session-advisor")
    implementation("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
}
```

## Configuration

```yaml
# spring-ai: configuration
spring:
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}
      chat:
        model: gpt-5.4-mini
    mcp:
      server:
        protocol: STATELESS
```

For an OpenAI-compatible server, `spring.ai.openai.base-url` ends with `/v1`, such as `http://localhost:11434/v1`.

## Tools

Optional parameters are nullable without a default, and `required = false` goes with every description of one. Who asks
comes from the tool context, not from a `ThreadLocal`.

```kotlin
// spring-ai: tools
package com.acme.shop

import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.tool.annotation.Tool
import org.springframework.ai.tool.annotation.ToolParam
import org.springframework.stereotype.Component

@Component
class OrderTools(private val orders: OrderRepository) {

    @Tool(description = "Find the status of one order by its id")
    fun orderStatus(@ToolParam(description = "The order id, like A-1001") orderId: String): OrderStatus =
        orders.find(orderId) ?: OrderStatus(orderId, "unknown")

    @Tool(description = "List the last orders of the customer who asks")
    fun lastOrders(
        @ToolParam(description = "How many orders, 5 if not given", required = false) limit: Int?,
        toolContext: ToolContext,
    ): List<OrderStatus> {
        val customerId = toolContext.context.getValue("customerId") as String
        return orders.last(customerId, limit ?: 5)
    }
}
```

`OrderRepository` and `OrderStatus` are the order service of the application:

```kotlin
// spring-ai: orders
package com.acme.shop

import org.springframework.stereotype.Repository

data class OrderStatus(val orderId: String, val status: String)

@Repository
class OrderRepository {
    private val orders = mapOf("A-1001" to OrderStatus("A-1001", "shipped"), "A-1002" to OrderStatus("A-1002", "paid"))

    fun find(orderId: String): OrderStatus? = orders[orderId]

    fun last(customerId: String, limit: Int): List<OrderStatus> = orders.values.take(limit)
}
```

A function becomes a tool through a `ToolCallback`. The lambda goes in `Function { ... }`: as a trailing lambda, Kotlin
passes it as a `Consumer` and the model gets `null`. `inputType` is required. It is no bean, because the MCP server
starter publishes every `ToolCallback` bean as an MCP tool:

```kotlin
// spring-ai: function tool
package com.acme.shop

import java.util.function.Function
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.function.FunctionToolCallback

data class DeliveryRequest(val zipCode: String, val express: Boolean? = null)

data class DeliveryEstimate(val zipCode: String, val days: Int)

fun deliveryEstimate(): ToolCallback =
    FunctionToolCallback.builder(
        "deliveryEstimate",
        Function { request: DeliveryRequest -> DeliveryEstimate(request.zipCode, if (request.express == true) 1 else 3) },
    )
        .description("Estimate the days of delivery to a zip code")
        .inputType(DeliveryRequest::class.java)
        .build()
```

## The chat client and session memory

```kotlin
// spring-ai: chat client
package com.acme.shop

import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.session.SessionService
import org.springframework.ai.session.advisor.SessionAdvisors
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AiConfiguration {

    @Bean
    fun supportClient(
        builder: ChatClient.Builder,
        orderTools: OrderTools,
        sessionService: SessionService,
    ): ChatClient =
        builder
            .defaultSystem("You answer questions about the orders of the shop. Use the tools, never guess an order status.")
            .defaultTools(orderTools, deliveryEstimate())
            .defaultAdvisors(SessionAdvisors.builder(sessionService).build())
            .build()
}
```

The in-memory session service is for tests and demos. In production, `spring-ai-starter-model-session-jdbc` creates a
`SessionService` on the `DataSource` instead:

```kotlin
// spring-ai: session service
package com.acme.shop

import org.springframework.ai.session.DefaultSessionService
import org.springframework.ai.session.InMemorySessionRepository
import org.springframework.ai.session.SessionService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class SessionConfiguration {

    @Bean
    fun sessionService(): SessionService =
        DefaultSessionService.builder()
            .sessionRepository(InMemorySessionRepository.builder().build())
            .build()
}
```

## Structured output

The data class is the schema: `orderId` may be left out, the other properties must be there.

```kotlin
// spring-ai: structured output
package com.acme.shop

import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.client.entity
import org.springframework.stereotype.Service

enum class Category { DELIVERY, PAYMENT, RETURN, OTHER }

data class Triage(
    val category: Category,
    val urgent: Boolean,
    val summary: String,
    val orderId: String? = null,
)

@Service
class TriageService(builder: ChatClient.Builder) {
    private val chatClient = builder.build()

    fun triage(message: String): Triage =
        chatClient.prompt()
            .system("Classify the customer message. Answer with JSON only.")
            .user(message)
            .call()
            .entity<Triage>()
}
```

## A controller with coroutines

`call()` blocks, so the `suspend` handlers move it to `Dispatchers.IO`. The stream is a `Flow` of text parts, sent as
server-sent events. The customer and the conversation come from headers here; take them from the authenticated user.

```kotlin
// spring-ai: controller
package com.acme.shop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.withContext
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.session.advisor.SessionAdvisors
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

data class Question(val text: String)

@RestController
class SupportController(private val supportClient: ChatClient, private val triageService: TriageService) {

    @PostMapping("/support/answer")
    suspend fun answer(
        @RequestBody question: Question,
        @RequestHeader("X-Customer") customerId: String,
        @RequestHeader("X-Conversation") conversationId: String,
    ): String =
        withContext(Dispatchers.IO) {
            supportClient.prompt()
                .user(question.text)
                .advisors(SessionAdvisors.session(conversationId))
                .toolContext(mapOf("customerId" to customerId))
                .call()
                .content()
                .orEmpty()
        }

    @PostMapping("/support/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun stream(
        @RequestBody question: Question,
        @RequestHeader("X-Customer") customerId: String,
        @RequestHeader("X-Conversation") conversationId: String,
    ): Flow<String> =
        supportClient.prompt()
            .user(question.text)
            .advisors(SessionAdvisors.session(conversationId))
            .toolContext(mapOf("customerId" to customerId))
            .stream()
            .content()
            .asFlow()

    @PostMapping("/support/triage")
    suspend fun triage(@RequestBody question: Question): Triage =
        withContext(Dispatchers.IO) { triageService.triage(question.text) }
}
```

## Tools for other agents over MCP

With `spring-ai-starter-mcp-server-webmvc` and `spring.ai.mcp.server.protocol: STATELESS`, the server answers MCP
requests at `/mcp`. The rules of `@Tool` apply to `@McpTool`:

```kotlin
// spring-ai: mcp tools
package com.acme.shop

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class OrderMcpTools(private val orders: OrderRepository) {

    @McpTool(name = "orderStatus", description = "Find the status of one order by its id")
    fun orderStatus(@McpToolParam(description = "The order id, like A-1001") orderId: String): OrderStatus =
        orders.find(orderId) ?: OrderStatus(orderId, "unknown")

    @McpTool(name = "lastOrders", description = "List the last orders of a customer")
    fun lastOrders(
        @McpToolParam(description = "The customer id") customerId: String,
        @McpToolParam(description = "How many orders, 5 if not given", required = false) limit: Int?,
    ): List<OrderStatus> = orders.last(customerId, limit ?: 5)
}
```

## Tests without a model

A scripted chat model answers with tool calls and text in a given order and keeps every prompt, so a test sees what
the model would have seen:

```kotlin
// spring-ai: scripted chat model
package com.acme.shop

import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import reactor.core.publisher.Flux

class ScriptedChatModel(vararg replies: AssistantMessage) : ChatModel {
    private val replies = ArrayDeque(replies.toList())
    val prompts = mutableListOf<Prompt>()

    override fun call(prompt: Prompt): ChatResponse {
        prompts += prompt
        return ChatResponse(listOf(Generation(replies.removeFirst())))
    }

    override fun stream(prompt: Prompt): Flux<ChatResponse> = Flux.defer { Flux.just(call(prompt)) }

    override fun getOptions(): ChatOptions = ToolCallingChatOptions.builder().build()

    companion object {
        fun text(content: String): AssistantMessage = AssistantMessage.builder().content(content).build()

        fun toolCall(name: String, arguments: String): AssistantMessage =
            AssistantMessage.builder()
                .content("")
                .toolCalls(listOf(AssistantMessage.ToolCall("call-1", "function", name, arguments)))
                .build()
    }
}
```

The `required` list of each tool is the contract with the model; a test catches a default value, a missing
`required = false`, a changed tool name and a function tool that returns nothing. On Jackson 3, `JsonNode.map` maps the
node itself: read the elements with `values()`.

```kotlin
// spring-ai: tests
package com.acme.shop

import com.acme.shop.ScriptedChatModel.Companion.text
import com.acme.shop.ScriptedChatModel.Companion.toolCall
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.support.ToolCallbacks
import tools.jackson.databind.json.JsonMapper

class OrderToolsTest {
    private val tools = OrderTools(OrderRepository())

    private fun required(schema: String): List<String> =
        JsonMapper.builder().build().readTree(schema).get("required").values().map { it.asString() }

    @Test
    fun `the model sees the tool names and the required parameters`() {
        val schemas = ToolCallbacks.from(tools).associate { it.toolDefinition.name() to it.toolDefinition.inputSchema() }

        assertThat(schemas.keys).containsExactlyInAnyOrder("orderStatus", "lastOrders")
        assertThat(required(schemas.getValue("orderStatus"))).containsExactly("orderId")
        assertThat(required(schemas.getValue("lastOrders"))).isEmpty()
    }

    @Test
    fun `a tool call of the model reaches the tool`() {
        val model = ScriptedChatModel(toolCall("orderStatus", """{"orderId":"A-1001"}"""), text("It is shipped."))

        val answer = ChatClient.create(model).prompt("Where is A-1001?").tools(tools).call().content()

        assertThat(answer).isEqualTo("It is shipped.")
        val result = model.prompts[1].instructions.last() as ToolResponseMessage
        assertThat(result.responses.single().responseData()).isEqualTo("""{"orderId":"A-1001","status":"shipped"}""")
    }
}

class DeliveryToolTest {
    @Test
    fun `the function tool returns its result`() {
        val tool = deliveryEstimate()

        assertThat(tool.toolDefinition.name()).isEqualTo("deliveryEstimate")
        assertThat(tool.call("""{"zipCode":"8001"}""")).isEqualTo("""{"zipCode":"8001","days":3}""")
    }
}

class TriageServiceTest {
    @Test
    fun `an answer without the optional properties converts`() {
        val model = ScriptedChatModel(text("""{"category":"DELIVERY","urgent":true,"summary":"Parcel is late"}"""))

        val triage = TriageService(ChatClient.builder(model)).triage("My parcel is late")

        assertThat(triage).isEqualTo(Triage(Category.DELIVERY, urgent = true, summary = "Parcel is late"))
    }
}
```
