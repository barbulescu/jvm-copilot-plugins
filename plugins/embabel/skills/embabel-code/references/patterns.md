# Embabel patterns in Kotlin

Each example ran with Embabel 1.5.6, Spring Boot 4.1.1, Kotlin 2.3.21 and Java 25, and the tests at the end ran as they
are, without a model and without an API key.

The examples are one support agent of a shop: a triage that turns a message into a data class, a reply that looks up
orders with tools, a service that starts the agent, and the goal published to other agents over MCP.

## Dependencies

```xml
<!-- embabel: dependencies -->
<parent>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-parent</artifactId>
  <version>4.1.1</version>
  <relativePath/>
</parent>
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.embabel.agent</groupId>
      <artifactId>embabel-agent-dependencies</artifactId>
      <version>1.5.6</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>com.embabel.agent</groupId>
    <artifactId>embabel-agent-starter</artifactId>
  </dependency>
  <dependency>
    <groupId>com.embabel.agent</groupId>
    <artifactId>embabel-agent-starter-openai</artifactId>
  </dependency>
  <dependency>
    <groupId>com.embabel.agent</groupId>
    <artifactId>embabel-agent-starter-mcpserver</artifactId>
  </dependency>
  <dependency>
    <groupId>com.embabel.agent</groupId>
    <artifactId>embabel-agent-test</artifactId>
    <scope>test</scope>
  </dependency>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-test</artifactId>
    <scope>test</scope>
  </dependency>
</dependencies>
```

The BOM manages Embabel's artifacts, not those of Spring AI or Spring Boot: Spring AI comes in with them, 2.0.3 for
Embabel 1.5.6, and Kotlin and Jackson come from the Spring Boot parent. Leave `kotlin.version` to the parent, 2.3.21 for
Spring Boot 4.1; the Kotlin template of Embabel pins 2.1.10. The BOM does not manage
`embabel-agent-starter-openai-custom`: give it its version. In Gradle, with the Spring Boot plugin:

```kotlin
// embabel: gradle
dependencies {
    implementation(platform("com.embabel.agent:embabel-agent-dependencies:1.5.6"))
    implementation("com.embabel.agent:embabel-agent-starter")
    implementation("com.embabel.agent:embabel-agent-starter-openai")
    implementation("com.embabel.agent:embabel-agent-starter-mcpserver")
    testImplementation("com.embabel.agent:embabel-agent-test")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
```

## Configuration

```yaml
# embabel: configuration
embabel:
  models:
    default-llm: gpt-5.4-mini
  agent:
    platform:
      models:
        openai:
          api-key: ${OPENAI_API_KEY:}
      llm-operations:
        data-binding:
          max-attempts: 3
spring:
  ai:
    mcp:
      server:
        protocol: STREAMABLE
```

`default-llm` must name a model of the catalog of the starter, and a patch release can take one out. `max-attempts`
limits the retry around every model call, which is 10 by default. `protocol: STREAMABLE` serves MCP at `/mcp`; without
it, the server speaks the deprecated SSE transport at `/sse`.

For an OpenAI-compatible server, such as Groq or a local model, use `embabel-agent-starter-openai-custom` with a
`base-url` that ends with `/v1`. The OpenAI starter sends `gpt-5.4-mini` to the Responses API at
`<base-url>/responses`, which such servers often do not have:

```yaml
# embabel: openai-custom
embabel:
  models:
    default-llm: llama-3.3-70b-versatile
  agent:
    platform:
      models:
        openai:
          custom:
            base-url: https://api.groq.com/openai/v1
            api-key: ${GROQ_API_KEY}
            models: llama-3.3-70b-versatile
```

## The agent

The planner runs `triage` first, because only a `SupportRequest` is on the blackboard, then `reply`, which needs both
the request and the `Triage`. `reply` reaches the goal. The tools are a plain object, built for each call with the
customer id, so the model can only see the orders of that customer.

```kotlin
// embabel: agent
package com.acme.shop.support

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.Export
import com.embabel.agent.api.annotation.LlmTool
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.createObject
import jakarta.validation.constraints.NotBlank

enum class Category { DELIVERY, PAYMENT, OTHER }

data class SupportRequest(val customerId: String, val text: String)

data class Triage(
    val category: Category,
    val urgent: Boolean,
    @field:NotBlank val summary: String,
    val orderId: String? = null,
)

data class SupportReply(@field:NotBlank val text: String)

interface OrderService {
    fun status(customerId: String, orderId: String): String?
    fun last(customerId: String, limit: Int): List<String>
}

class OrderTools(private val orders: OrderService, private val customerId: String) {
    @LlmTool(description = "The status of one order of the customer")
    fun orderStatus(orderId: String): String = orders.status(customerId, orderId) ?: "No order $orderId"

    @LlmTool(description = "The last orders of the customer, newest first")
    fun lastOrders(@LlmTool.Param(description = "How many orders, 3 if not given", required = false) limit: Int = 3): List<String> =
        orders.last(customerId, limit)
}

@Agent(description = "Answers a customer support request")
class SupportAgent(private val orders: OrderService) {

    @Action
    fun triage(request: SupportRequest, context: OperationContext): Triage =
        context.ai().withDefaultLlm().createObject(
            """
            Classify this customer message, and give the order id if it names one.
            Message: ${request.text}
            """.trimIndent(),
        )

    @AchievesGoal(
        description = "The customer has an answer",
        export = Export(remote = true, name = "answerSupportRequest", startingInputTypes = [SupportRequest::class]),
    )
    @Action
    fun reply(request: SupportRequest, triage: Triage, context: OperationContext): SupportReply =
        context.ai().withDefaultLlm()
            .withToolObject(OrderTools(orders, request.customerId))
            .createObject(
                """
                Answer the customer in two sentences. Look up the order before you write about it.
                Category: ${triage.category}. Order: ${triage.orderId ?: "none"}. Summary: ${triage.summary}
                """.trimIndent(),
            )
}
```

`createObject<Triage>(...)` puts the JSON schema of `Triage` into the prompt and validates the answer: when `summary`
is blank, Embabel asks the model again. `orderId` is nullable with `= null`, so the schema does not require it.
`limit` has a default value and `required = false`, so the model may leave it out and the tool gets 3. With
`embabel-agent-starter-mcpserver`, `answerSupportRequest` is an MCP tool whose input is a `SupportRequest`.

## Starting the agent

```kotlin
// embabel: service
package com.acme.shop.support

import com.embabel.agent.api.invocation.AgentInvocation
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.AgentProcessStatusCode
import kotlinx.coroutines.future.await
import org.springframework.stereotype.Service

@Service
class SupportService(private val agentPlatform: AgentPlatform) {

    /** Blocks until the goal is reached, and throws when the process fails or gets stuck. */
    fun answer(request: SupportRequest): SupportReply =
        AgentInvocation.create<SupportReply>(agentPlatform).invoke(request)

    /** For coroutines: waits without blocking the thread. */
    suspend fun answerAsync(request: SupportRequest): SupportReply =
        AgentInvocation.create<SupportReply>(agentPlatform).invokeAsync(request).await()

    /** null when no plan reaches the goal. */
    fun tryAnswer(request: SupportRequest): SupportReply? {
        val process = AgentInvocation.create<SupportReply>(agentPlatform).run(request)
        return if (process.status == AgentProcessStatusCode.COMPLETED) process.resultOfType(SupportReply::class.java) else null
    }
}
```

`AgentInvocation.create<T>` picks the goal by its type, so the caller needs no agent name. `invoke` also takes a map,
to put several objects on the blackboard at once, and a nullable action parameter is `null` when its type is not there.

## Tests without a model

A unit test calls one action with a `FakeOperationContext`, which answers with the objects you give it and keeps each
prompt. `Tool.fromInstance` gives the schema of the tools, the contract with the model:

```kotlin
// embabel: unit test
package com.acme.shop.support

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SupportAgentTest {
    private val orders = object : OrderService {
        override fun status(customerId: String, orderId: String) = if (orderId == "A-1") "shipped" else null
        override fun last(customerId: String, limit: Int) = listOf("A-1", "A-0").take(limit)
    }
    private val request = SupportRequest("c-1", "Where is my parcel A-1?")
    private val triage = Triage(Category.DELIVERY, urgent = true, summary = "Parcel is late", orderId = "A-1")

    @Test
    fun `triage sends the message to the model`() {
        val context = FakeOperationContext.create()
        context.expectResponse(triage)

        val result = SupportAgent(orders).triage(request, context)

        assertEquals(triage, result)
        assertTrue("Where is my parcel A-1?" in context.llmInvocations.single().prompt)
    }

    @Test
    fun `reply gives the model the order tools`() {
        val context = FakeOperationContext.create()
        context.expectResponse(SupportReply("Your parcel A-1 is shipped."))

        SupportAgent(orders).reply(request, triage, context)

        val tools = context.llmInvocations.single().interaction.tools.map { it.definition.name }
        assertEquals(listOf("lastOrders", "orderStatus"), tools.sorted())
    }

    @Test
    fun `the model may leave out the limit`() {
        val schemas = Tool.fromInstance(OrderTools(orders, "c-1")).associate { it.definition.name to it.definition.inputSchema.toJsonSchema() }

        assertTrue(Regex("\"required\"\\s*:\\s*\\[\\s*\"orderId\"\\s*]").containsMatchIn(schemas.getValue("orderStatus")))
        assertTrue("required" !in schemas.getValue("lastOrders"), schemas.getValue("lastOrders"))
    }
}
```

A planning test starts the application with `EmbabelMockitoIntegrationTest`, which replaces the model with Mockito
mocks, and runs the whole plan. It fails when the plan gets stuck, which no unit test shows:

```kotlin
// embabel: integration test
package com.acme.shop.support

import com.embabel.agent.test.integration.EmbabelMockitoIntegrationTest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class SupportAgentIntegrationTest : EmbabelMockitoIntegrationTest() {
    @Autowired
    lateinit var support: SupportService

    @Test
    fun `plans from the request through triage to the reply`() {
        whenCreateObject({ "Classify" in it }, Triage::class.java)
            .thenReturn(Triage(Category.DELIVERY, urgent = true, summary = "Parcel is late", orderId = "A-1"))
        whenCreateObject({ "Answer the customer" in it }, SupportReply::class.java)
            .thenReturn(SupportReply("Your parcel A-1 is shipped."))
        val request = SupportRequest("c-1", "Where is A-1?")

        assertEquals("Your parcel A-1 is shipped.", support.answer(request).text)
        assertEquals("Your parcel A-1 is shipped.", runBlocking { support.answerAsync(request) }.text)
        assertEquals("Your parcel A-1 is shipped.", support.tryAnswer(request)?.text)
    }
}
```

The application needs an `OrderService` bean, and the model starter needs a key even when the model is a mock: without
one, the context fails with `OpenAI API key required`. In `src/test/resources/application.properties`:

```properties
# embabel: test properties
embabel.agent.platform.models.openai.api-key=test-key
```
