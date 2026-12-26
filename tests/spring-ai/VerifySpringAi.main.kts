#!/usr/bin/env kotlin
/*
 * Checks the spring-ai plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-ai/VerifySpringAi.main.kts
 *
 * It reads the Spring AI and Spring Boot POMs for the version tables, and the Spring AI JARs, their configuration metadata
 * and the Javadoc for the classes, methods, properties and annotation defaults that the skills name. It builds Kotlin
 * projects with Maven and runs them: a probe for each pitfall on Spring AI 2.1.1 with a scripted chat model, again
 * without the Jackson 3 Kotlin module, with the one of Jackson 2, without kotlin-reflect, without -java-parameters and with
 * Kotlin 2.3; a stateless MCP server with the same traps, called over HTTP; the examples of patterns.md and their tests
 * against a local server that answers like the OpenAI Chat Completions API; and each upgrade row on Spring AI 1.1.8 with
 * Spring Boot 3.5 and Kotlin 1.9 against 2.1.1. Kotlin 1.9 does not run on JDK 25: those builds need JDK 21 in
 * JAVA_HOME_21_X64 or in ~/.sdkman. It checks every link. It needs no Docker and no API key. Everything is cached in
 * $TMPDIR/verify-spring-ai, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val plugin: Path = Path.of("plugins/spring-ai")
val code: Path = plugin.resolve("skills/spring-ai-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = plugin.resolve("skills/spring-ai-upgrade/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-ai")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val ai = mapOf("2.1" to "2.1.1", "2.0" to "2.0.4", "1.1" to "1.1.8")
val boots = mapOf("2.1" to "4.2.1", "1.1" to "3.5.16")
val kotlin23 = "2.3.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- POMs, JARs, metadata and Javadoc

fun aiFile(artifact: String, version: String, type: String) = download("org/springframework/ai/$artifact/$version/$artifact-$version.$type")

fun entry(jar: Path, name: String): String? =
    ZipFile(jar.toFile()).use { zip -> zip.getEntry(name)?.let { String(zip.getInputStream(it).readAllBytes()) } }

fun javap(classpath: List<Path>, vararg arguments: String): String =
    exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", classpath.joinToString(java.io.File.pathSeparator)) + arguments).output

/** The JSON object of one property in the configuration metadata, flattened. */
fun property(metadata: String, name: String): String? =
    Regex("\\{[^{}]*\"name\": ?\"${Regex.escape(name)}\"[^{}]*(\\{[^{}]*\\}[^{}]*)?\\}").find(metadata)?.value?.let(::flat)

fun versions() {
    for ((line, version) in ai) {
        val pom = read(aiFile("spring-ai-autoconfigure-model-chat-client", version, "pom"))
        val boot = Regex("<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot-[a-z-]+</artifactId>\\s*<version>([^<]+)<").find(pom)!!.groupValues[1]
        val dependencies = read(download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"))
        val kotlin = Regex("<kotlin.version>([^<]+)<").find(dependencies)!!.groupValues[1]
        val jackson = Regex("<jackson-bom.version>(\\d+)\\.").find(dependencies)!!.groupValues[1]
        val row = "| $version | ${boot.substringBeforeLast('.')} | $kotlin | $jackson |"
        for (file in listOf(codeFile, upgradeFile)) check(row in read(file), "${file.parent.fileName}: the versions table should have $row")
        boots[line]?.let { check(it.substringBeforeLast('.') == boot.substringBeforeLast('.'), "Spring AI $version is built on Spring Boot $boot, the builds use $it") }
        if (line == "2.0") check(kotlin == kotlin23, "Spring Boot $boot of Spring AI $version has Kotlin $kotlin, the Kotlin 2.3 probe uses $kotlin23")
    }
    check("Spring AI 2.0 needs Spring Boot 4.1 and 2.1 needs 4.2" in read(upgradeFile), "spring-ai-upgrade should say which Spring Boot each line needs")
}

fun apis() {
    val new = ai.getValue("2.1")
    val old = ai.getValue("1.1")
    val cp21 = listOf("spring-ai-client-chat", "spring-ai-model", "spring-ai-commons").map { aiFile(it, new, "jar") }
    val cp11 = listOf("spring-ai-client-chat", "spring-ai-model", "spring-ai-commons").map { aiFile(it, old, "jar") }
    val spec = "org.springframework.ai.chat.client.ChatClient\$ChatClientRequestSpec"
    val builder = "org.springframework.ai.chat.client.ChatClient\$Builder"
    check(" toolNames(" in javap(cp11, spec) && " toolNames(" !in javap(cp21, spec), "toolNames should exist in $old and not in $new")
    check(" defaultToolNames(" in javap(cp11, builder) && " defaultToolNames(" !in javap(cp21, builder), "defaultToolNames should exist in $old and not in $new")
    check("options(T)" in javap(cp11, spec) && Regex("<B extends org.springframework.ai.chat.prompt.ChatOptions\\\$Builder<\\?>> \\S+ options\\(B\\)").containsMatchIn(javap(cp21, spec)), "options should take ChatOptions in $old and a builder in $new")
    val toolOptions = "org.springframework.ai.model.tool.ToolCallingChatOptions\$Builder"
    check("internalToolExecutionEnabled" in javap(cp11, toolOptions) && "internalToolExecutionEnabled" !in javap(cp21, toolOptions), "internalToolExecutionEnabled should be gone in $new")
    val context = "org.springframework.ai.chat.model.ToolContext"
    check("getToolCallHistory" in javap(cp11, context) && "TOOL_CALL_HISTORY" in javap(cp11, context) && "getToolCallHistory" !in javap(cp21, context), "getToolCallHistory should be gone in $new")
    val utils = "org.springframework.ai.model.ModelOptionsUtils"
    check("toJsonString(" in javap(cp11, utils) && "jsonToMap(" in javap(cp11, utils) && "toJsonString(" !in javap(cp21, utils) && "jsonToMap(" !in javap(cp21, utils), "ModelOptionsUtils.toJsonString and jsonToMap should be gone in $new")
    check(entry(cp21[2], "org/springframework/ai/util/JsonHelper.class") != null, "JsonHelper should be in spring-ai-commons $new")
    val parser = javap(cp21, "-v", "org.springframework.ai.util.json.JsonParser")
    check("Ljava/lang/Deprecated;" in parser && "forRemoval" in parser, "JsonParser should be deprecated for removal in $new")
    val options = "org.springframework.ai.chat.prompt.ChatOptions"
    check(" copy();" in javap(cp11, options) && " copy();" !in javap(cp21, options) && " mutate();" in javap(cp21, options), "ChatOptions should have copy() in $old and mutate() instead in $new")
    check("org.springaicommunity" in read(aiFile("spring-ai-mcp-annotations", old, "pom")) && entry(aiFile("spring-ai-mcp-annotations", new, "jar"), "org/springframework/ai/mcp/annotation/McpTool.class") != null, "The MCP annotations should come from org.springaicommunity in $old and from Spring AI in $new")
    // the Kotlin extensions, which the Javadoc does not show
    val extensions = javap(cp21, "org.springframework.ai.chat.client.ChatClientExtensionsKt")
    check(" T entity(org.springframework.ai.chat.client.ChatClient\$CallResponseSpec)" in extensions && " responseEntity(org.springframework.ai.chat.client.ChatClient\$CallResponseSpec)" in extensions, "ChatClientExtensions.kt should have entity and responseEntity: $extensions")
    val javadoc = "https://docs.spring.io/spring-ai/docs/$new/api/org/springframework/ai/chat/client/"
    check(status(javadoc + "ChatClientExtensionsKt.html") == 404 && status(javadoc + "ChatClient.CallResponseSpec.html") == 200, "The Javadoc should have ChatClient.CallResponseSpec and not ChatClientExtensionsKt")
    check("which are not in the Javadoc" in read(codeFile), "spring-ai-code should say that the extensions are not in the Javadoc")
    check(entry(cp21[1], "org/springframework/ai/model/KotlinModule.class") != null, "spring-ai-model should have KotlinModule")
    // required = true by default
    val toolParam = javap(cp21, "-v", "org.springframework.ai.tool.annotation.ToolParam")
    val mcpToolParam = javap(listOf(aiFile("spring-ai-mcp-annotations", new, "jar")), "-v", "org.springframework.ai.mcp.annotation.McpToolParam")
    for ((name, text) in listOf("ToolParam" to toolParam, "McpToolParam" to mcpToolParam)) {
        check(Regex("boolean required\\(\\);[\\s\\S]*?AnnotationDefault:\\s*default_value: Z#\\d+\\s*true").containsMatchIn(text), "$name.required should default to true")
    }
    // configuration properties
    val openAi = entry(aiFile("spring-ai-autoconfigure-model-openai", new, "jar"), "META-INF/spring-configuration-metadata.json")!!
    check(property(openAi, "spring.ai.openai.chat.model") != null && property(openAi, "spring.ai.openai.base-url") != null, "$new should have spring.ai.openai.chat.model and base-url")
    check(property(openAi, "spring.ai.openai.chat.options.model")?.contains("\"replacement\": \"spring.ai.openai.chat.model\"") == true, "$new should deprecate spring.ai.openai.chat.options.model for spring.ai.openai.chat.model")
    val mcp = entry(aiFile("spring-ai-autoconfigure-mcp-server-common", new, "jar"), "META-INF/spring-configuration-metadata.json")!!
    check(property(mcp, "spring.ai.mcp.server.protocol") != null, "$new should have spring.ai.mcp.server.protocol")
}

// ---------------------------------------------------------------- shared Kotlin code

/** Prints probe results; the script reads them from the build output. */
val probesKt = $$"""
package com.acme.shop

import org.springframework.ai.model.tool.ToolCallingChatOptions

fun probe(name: String, value: Any?) = println("PROBE $name: ${value.toString().replace('\n', '|')}")

fun failure(e: Throwable): String =
    "${e.javaClass.simpleName}: ${e.message?.lines()?.first()}" + (e.cause?.let { " <- ${it.javaClass.simpleName}: ${it.message?.lines()?.first()}" } ?: "")

inline fun attempt(name: String, block: () -> Any?) {
    try {
        probe(name, block())
    } catch (e: Throwable) {
        probe(name, failure(e))
    }
}

fun flat(json: String?): String = json.orEmpty().replace(Regex("\\s+"), "")

/** The name and schema of each tool that the model got in its first prompt. */
fun ScriptedChatModel.toolSchemas(): Map<String, String> =
    (prompts.first().options as ToolCallingChatOptions).toolCallbacks.orEmpty().associate { it.toolDefinition.name() to flat(it.toolDefinition.inputSchema()) }

/** What the tool returned to the model, read from the second prompt. */
fun ScriptedChatModel.toolResult(): String? =
    (prompts.getOrNull(1)?.instructions?.last() as? org.springframework.ai.chat.messages.ToolResponseMessage)?.responses?.joinToString { it.responseData() }
""".trimStart().replace("'''", "\"\"\"")

val trapsKt = $$"""
package com.acme.shop

import com.acme.shop.ScriptedChatModel.Companion.text
import com.acme.shop.ScriptedChatModel.Companion.toolCall
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyDescription
import java.util.function.Function
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.client.entity
import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.converter.BeanOutputConverter
import org.springframework.ai.tool.annotation.Tool
import org.springframework.ai.tool.annotation.ToolParam
import org.springframework.ai.tool.function.FunctionToolCallback

data class Film(val title: String, val year: Int, val rating: Double? = null, val tags: List<String> = emptyList(), val director: String?)

data class Described(@JsonPropertyDescription("The title in English") val title: String, @field:JsonPropertyDescription("Year of release") val year: Int)

data class Renamed(@JsonProperty("final_answer") val finalAnswer: String, @field:JsonProperty("by_field") val byField: String)

@JvmInline
value class OrderId(val value: String)

data class WeatherRequest(val city: String, val unit: String? = null)

data class Weather(val city: String, val celsius: Int)

class WeatherService {
    fun weather(request: WeatherRequest) = Weather(request.city, 22)
}

class DefaultIntTools {
    @Tool(description = "Forecast")
    fun forecast(city: String, days: Int = 3): String = "$days days in $city"
}

class DefaultStringTools {
    @Tool(description = "Weather")
    fun weather(city: String, unit: String = "C"): String = "sunny in $city in $unit"
}

class NullableTools {
    @Tool(description = "Weather")
    fun weather(city: String, unit: String?): String = "sunny in $city in ${unit ?: "C"}"
}

class DescribedTools {
    @Tool(description = "Described")
    fun described(@ToolParam(description = "Unit") unit: String?): String = "unit $unit"

    @Tool(description = "Described and optional")
    fun optional(@ToolParam(description = "Unit", required = false) unit: String?): String = "unit $unit"
}

class NotRequiredTools {
    @Tool(description = "Customer")
    fun customer(@ToolParam(description = "The id", required = false) id: String): String = "customer $id"
}

class SuspendTools {
    @Tool(description = "Weather")
    suspend fun weather(city: String): String {
        delay(10)
        return "sunny in $city"
    }
}

class BridgeTools {
    suspend fun fetch(city: String): String {
        delay(10)
        return "sunny in $city"
    }

    @Tool(description = "Weather")
    fun weather(city: String): String = runBlocking { fetch(city) }
}

class InternalTools {
    @Tool(description = "Lookup")
    internal fun lookup(id: String): String = "found $id"
}

class NamedInternalTools {
    @Tool(name = "lookup", description = "Lookup")
    internal fun lookup(id: String): String = "found $id"
}

class ValueTools {
    @Tool(description = "Order")
    fun order(id: OrderId): String = "order ${id.value}"
}

class NamedValueTools {
    @Tool(name = "order", description = "Order")
    fun order(id: OrderId): String = "order ${id.value}"
}

object Tenant {
    val current = ThreadLocal<String>()
}

class ContextTools {
    @Tool(description = "Who calls")
    fun whoAmI(ignored: String?, toolContext: ToolContext): String =
        "thread=${Tenant.current.get()} mdc=${MDC.get("tenant")} context=${toolContext.context["tenant"]} on=${Thread.currentThread().name.substringBefore('-')}"
}

class TrapsTest {
    fun tool(name: String, tools: Any, call: String, arguments: String, stream: Boolean = false) {
        val model = ScriptedChatModel(toolCall(call, arguments), text("done"))
        attempt("$name.call") {
            val spec = ChatClient.create(model).prompt("go").tools(tools)
            if (stream) spec.stream().content().collectList().block() else spec.call().content()
        }
        probe("$name.schema", model.toolSchemas())
        probe("$name.result", model.toolResult())
    }

    @Test
    fun probes() {
        tool("defaultInt", DefaultIntTools(), "forecast", '''{"city":"Paris"}''')
        tool("defaultString", DefaultStringTools(), "weather", '''{"city":"Paris"}''')
        tool("nullable", NullableTools(), "weather", '''{"city":"Paris"}''')
        tool("described", DescribedTools(), "optional", "{}")
        tool("notRequired", NotRequiredTools(), "customer", "{}")
        tool("suspend", SuspendTools(), "weather", '''{"city":"Paris"}''')
        tool("bridge", BridgeTools(), "weather", '''{"city":"Paris"}''')
        tool("bridgeStream", BridgeTools(), "weather", '''{"city":"Paris"}''', stream = true)
        tool("internal", InternalTools(), "lookup", '''{"id":"7"}''')
        tool("namedInternal", NamedInternalTools(), "lookup", '''{"id":"7"}''')
        tool("value", ValueTools(), "order", '''{"id":"A-1"}''')
        tool("namedValue", NamedValueTools(), "order", '''{"id":"A-1"}''')

        Tenant.current.set("t1")
        MDC.put("tenant", "t1")
        val call = ScriptedChatModel(toolCall("whoAmI", "{}"), text("done"))
        ChatClient.create(call).prompt("go").tools(ContextTools()).toolContext(mapOf("tenant" to "t1")).call().content()
        probe("context.call", call.toolResult())
        val stream = ScriptedChatModel(toolCall("whoAmI", "{}"), text("done"))
        ChatClient.create(stream).prompt("go").tools(ContextTools()).toolContext(mapOf("tenant" to "t1")).stream().content().collectList().block()
        probe("context.stream", stream.toolResult())
        Tenant.current.remove()
        MDC.clear()

        probe("schema.film", flat(BeanOutputConverter(Film::class.java).jsonSchema))
        probe("schema.described", flat(BeanOutputConverter(Described::class.java).jsonSchema))
        probe("schema.renamed", flat(BeanOutputConverter(Renamed::class.java).jsonSchema))
        attempt("entity.defaults") { ChatClient.create(ScriptedChatModel(text('''{"title":"Alien","year":1979}'''))).prompt("film").call().entity<Film>() }
        attempt("entity.renamed") { ChatClient.create(ScriptedChatModel(text('''{"finalAnswer":"a","by_field":"b"}'''))).prompt("r").call().entity<Renamed>() }
        attempt("entity.renamedJson") { ChatClient.create(ScriptedChatModel(text('''{"final_answer":"a","by_field":"b"}'''))).prompt("r").call().entity<Renamed>() }
        val films = '''[{"title":"Alien","year":1979,"director":"Scott"}]'''
        attempt("entity.list") { ChatClient.create(ScriptedChatModel(text(films))).prompt("films").call().entity<List<Film>>().first().javaClass.simpleName }
        attempt("entity.rawList") { ChatClient.create(ScriptedChatModel(text(films))).prompt("films").call().entity(List::class.java)?.first()?.javaClass?.simpleName }
        attempt("entity.validated") { ChatClient.create(ScriptedChatModel(text('''{"title":"Alien","year":1979}'''))).prompt("film").call().entity(Film::class.java) { it.validateSchema() } }
        attempt("function.noInputType") { FunctionToolCallback.builder("noType") { request: WeatherRequest -> Weather(request.city, 21) }.description("x").build() }
        val oslo = '''{"city":"Oslo"}'''
        tool("function.trailing", FunctionToolCallback.builder("weather") { request: WeatherRequest -> Weather(request.city, 21) }.description("x").inputType(WeatherRequest::class.java).build(), "weather", oslo)
        tool("function.sam", FunctionToolCallback.builder("weather", Function { request: WeatherRequest -> Weather(request.city, 21) }).description("x").inputType(WeatherRequest::class.java).build(), "weather", oslo)
        tool("function.typed", FunctionToolCallback.builder<WeatherRequest, Weather>("weather") { request -> Weather(request.city, 21) }.description("x").inputType(WeatherRequest::class.java).build(), "weather", oslo)
        tool("function.reference", FunctionToolCallback.builder("weather", WeatherService()::weather).description("x").inputType(WeatherRequest::class.java).build(), "weather", oslo)
    }
}
""".trimStart().replace("'''", "\"\"\"")

/** A local endpoint that answers like the OpenAI Chat Completions API at /v1/chat/completions, by simple rules. */
val fakeOpenAiKt = $$"""
package com.acme.shop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.json.BasicJsonParser

object FakeOpenAi {
    val requests = CopyOnWriteArrayList<Map<String, Any?>>()
    val paths = CopyOnWriteArrayList<String>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
        createContext("/") { exchange ->
            val raw = String(exchange.requestBody.readAllBytes())
            paths.add("${exchange.requestMethod} ${exchange.requestURI.path}")
            if (exchange.requestURI.path != "/v1/chat/completions") {
                val error = '''{"error":{"message":"Unknown path","type":"invalid_request_error"}}'''.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(404, error.size.toLong())
                exchange.responseBody.use { it.write(error) }
                return@createContext
            }
            val body = BasicJsonParser().parseMap(raw)
            requests.add(body)
            val stream = body["stream"].toString() == "true"
            val (content, toolCall) = answer(body)
            val bytes = (if (stream) sse(content, toolCall) else completion(content, toolCall)).toByteArray()
            exchange.responseHeaders.add("Content-Type", if (stream) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val baseUrl: String get() = "http://localhost:${server.address.port}"

    @Suppress("UNCHECKED_CAST")
    fun messages(request: Map<String, Any?>): List<Map<String, Any?>> = request["messages"] as List<Map<String, Any?>>

    fun text(message: Map<String, Any?>): String = when (val content = message["content"]) {
        is String -> content
        is List<*> -> content.joinToString(" ") { (it as? Map<*, *>)?.get("text")?.toString().orEmpty() }
        else -> ""
    }

    @Suppress("UNCHECKED_CAST")
    fun tools(request: Map<String, Any?>): List<Map<String, Any?>> =
        (request["tools"] as List<Map<String, Any?>>?).orEmpty().map { it["function"] as Map<String, Any?> }

    private fun answer(body: Map<String, Any?>): Pair<String?, Pair<String, String>?> {
        val messages = messages(body)
        val last = messages.last()
        val all = messages.joinToString(" ") { text(it) }
        val tools = body.containsKey("tools")
        val order = Regex("A-\\d+").find(text(last))?.value
        return when {
            last["role"] == "tool" -> "Answer: ${text(last)}" to null
            tools && "last orders" in all -> null to ("lastOrders" to "{}")
            tools && order != null -> null to ("orderStatus" to "{\"orderId\":\"$order\"}")
            "Classify" in all -> '''{"category":"DELIVERY","urgent":true,"summary":"Parcel is late"}''' to null
            else -> "Hello" to null
        }
    }

    private fun quote(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun toolCalls(call: Pair<String, String>, index: Boolean) =
        '''[{${if (index) "\"index\":0," else ""}"id":"call_1","type":"function","function":{"name":"${call.first}","arguments":${quote(call.second)}}}]'''

    private fun completion(content: String?, call: Pair<String, String>?): String {
        val message = if (call != null) '''{"role":"assistant","content":null,"tool_calls":${toolCalls(call, false)}}''' else '''{"role":"assistant","content":${quote(content.orEmpty())}}'''
        val finish = if (call != null) "tool_calls" else "stop"
        return '''{"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"gpt-test","choices":[{"index":0,"message":$message,"finish_reason":"$finish"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}'''
    }

    private fun chunk(delta: String, finish: String?) =
        '''data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"gpt-test","choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]}''' + "\n\n"

    private fun sse(content: String?, call: Pair<String, String>?): String = buildString {
        if (call != null) {
            append(chunk('''{"role":"assistant","tool_calls":${toolCalls(call, true)}}''', null))
            append(chunk("{}", "tool_calls"))
        } else {
            val text = content.orEmpty()
            val half = text.length / 2
            append(chunk('''{"role":"assistant","content":${quote(text.take(half))}}''', null))
            append(chunk('''{"content":${quote(text.drop(half))}}''', null))
            append(chunk("{}", "stop"))
        }
        append("data: [DONE]\n\n")
    }
}
""".trimStart().replace("'''", "\"\"\"")

val httpProbesKt = $$"""
package com.acme.shop

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

fun post(port: Int, path: String, body: String, vararg headers: Pair<String, String>): String {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
    headers.forEach { (name, value) -> request.header(name, value) }
    val response = HttpClient.newHttpClient().send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    return "${response.statusCode()} ${response.body().replace("\n", "|")}"
}

fun rpc(port: Int, method: String, params: String): String =
    post(port, "/mcp", '''{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}''')
""".trimStart().replace("'''", "\"\"\"")

val application = """
package com.acme.shop

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ShopApplication

fun main(args: Array<String>) {
    runApplication<ShopApplication>(*args)
}
""".trimStart().replace("'''", "\"\"\"")

fun kotlinPlugin(configuration: String = "") = $$"""
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins>$${configuration}</configuration>
  <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency></dependencies>
</plugin>"""

fun pom(line: String, dependencies: String, javaVersion: Int, plugin: String = kotlinPlugin(), properties: String = "") = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>$javaVersion</java.version>$properties</properties>
  <dependencyManagement><dependencies>
    <dependency><groupId>org.springframework.ai</groupId><artifactId>spring-ai-bom</artifactId><version>${ai.getValue(line)}</version><type>pom</type><scope>import</scope></dependency>
  </dependencies></dependencyManagement>
  <dependencies>
$dependencies
  </dependencies>
  <build>
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <testSourceDirectory>src/test/kotlin</testSourceDirectory>
    <plugins>$plugin</plugins>
  </build>
</project>
""".trimStart().replace("'''", "\"\"\"")

fun dependency(group: String, artifact: String, scope: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (scope != null) "<scope>$scope</scope>" else ""}</dependency>"

val kotlinReflect = dependency("org.jetbrains.kotlin", "kotlin-reflect")
val kotlinModule = dependency("tools.jackson.module", "jackson-module-kotlin")
val coroutines = dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-reactor")
val bootTest = dependency("org.springframework.boot", "spring-boot-starter-test", "test")

fun probeResults(result: Result): Map<String, String> =
    Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

/** The patterns.md block that starts with the marker, without the marker line. */
fun pattern(name: String, language: String = "kotlin"): String {
    val marker = if (language == "xml") "<!-- spring-ai: $name -->" else if (language == "yaml") "# spring-ai: $name" else "// spring-ai: $name"
    return code(read(patternsFile), marker, language)
}

fun required(schema: String?): List<String>? =
    Regex("\"required\":\\[([^\\]]*)]").find(schema ?: "")?.groupValues?.get(1)?.split(",")?.filter { it.isNotBlank() }?.map { it.trim('"') }?.sorted()

// ---------------------------------------------------------------- the pitfalls with a scripted chat model

val trapFiles get() = mapOf(
    "src/test/kotlin/com/acme/shop/ScriptedChatModel.kt" to pattern("scripted chat model"),
    "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
    "src/test/kotlin/com/acme/shop/TrapsTest.kt" to trapsKt,
)

val trapDependencies = listOf(dependency("org.springframework.ai", "spring-ai-client-chat"), kotlinReflect, kotlinModule, coroutines, bootTest)

fun traps(name: String, dependencies: List<String> = trapDependencies, plugin: String = kotlinPlugin(), properties: String = ""): Map<String, String> {
    val result = exec(project(name, trapFiles + ("pom.xml" to pom("2.1", dependencies.joinToString("\n"), 25, plugin, properties))), mvn("test"))
    val p = probeResults(result)
    check(p.isNotEmpty(), "$name: no probe results: ${result.tail()}")
    return p
}

fun pitfalls() {
    val pitfalls = read(pitfallsFile)
    val p = traps("traps")
    val schema = { name: String, tool: String -> Regex("$tool=(\\{.*?\\})(?:, |\\}$)").find(p["$name.schema"] ?: "")?.groupValues?.get(1) }

    // a default value is never applied
    check(required(schema("defaultInt", "forecast")) == listOf("city", "days"), "A tool parameter with a default should be required: ${p["defaultInt.schema"]}")
    check(p["defaultInt.call"]?.startsWith("IllegalArgumentException") == true, "A missing Int with a default should fail call() with IllegalArgumentException: ${p["defaultInt.call"]}")
    check(p["defaultString.result"]?.startsWith("Parameter specified as non-null is null: method com.acme.shop.DefaultStringTools.weather, parameter unit") == true, "A missing String with a default should give the model the null check: ${p["defaultString.result"]}")
    check("`IllegalArgumentException`" in pitfalls && "`Parameter specified as non-null is null`" in pitfalls, "pitfalls.md should name both failures of a default value")
    testedOn("| A Kotlin default value on a tool parameter", "Tool")
    // nullable parameters
    check(required(schema("nullable", "weather")) == listOf("city") && p["nullable.result"] == "\"sunny in Paris in C\"", "A nullable tool parameter should be optional and arrive as null: ${p["nullable.schema"]} ${p["nullable.result"]}")
    check(required(schema("described", "described")) == listOf("unit") && required(schema("described", "optional")) == emptyList<String>(), "@ToolParam(description) should make a nullable parameter required, required = false optional: ${p["described.schema"]}")
    testedOn("| `@ToolParam(description = ...)` on a nullable parameter", "Tool")
    check(required(schema("notRequired", "customer")) == emptyList<String>() && p["notRequired.result"]?.startsWith("Parameter specified as non-null is null: method com.acme.shop.NotRequiredTools.customer, parameter id") == true, "@ToolParam(required = false) on a non-null parameter: ${p["notRequired.schema"]} ${p["notRequired.result"]}")
    testedOn("| `@ToolParam(required = false)` on a non-null parameter", "Tool")
    // suspend
    val message = "Exception occurred in tool: weather (NullPointerException)"
    check(required(schema("suspend", "weather")) == listOf("city") && p["suspend.result"] == message && "`$message`" in pitfalls, "A suspend tool should have the right schema and fail with $message: ${p["suspend.schema"]} ${p["suspend.result"]}")
    check(p["bridge.result"] == "\"sunny in Paris\"" && p["bridgeStream.result"] == "\"sunny in Paris\"", "runBlocking inside a tool should work with call() and stream(): ${p["bridge.result"]} ${p["bridgeStream.result"]}")
    testedOn("| A `suspend` tool function", "Tool")
    // internal and value classes
    check(p["internal.schema"]?.startsWith("{lookup\$shop=") == true && p["internal.call"] == "IllegalStateException: No ToolCallback found for tool name: lookup" && p["namedInternal.result"] == "\"found 7\"", "An internal tool should be called lookup\$shop: ${p["internal.schema"]} ${p["internal.call"]} ${p["namedInternal.result"]}")
    check("`lookup\$shop`" in pitfalls && "`No ToolCallback found for tool name: lookup`" in pitfalls, "pitfalls.md should name lookup\$shop and the error")
    val valueName = Regex("\\{(order-[\\w-]+)=").find(p["value.schema"] ?: "")?.groupValues?.get(1)
    check(valueName != null && "`$valueName`" in pitfalls && p["value.call"] == "IllegalStateException: No ToolCallback found for tool name: order" && p["namedValue.result"] == "\"order A-1\"", "A value class should change the tool name to the one in pitfalls.md: ${p["value.schema"]} ${p["namedValue.result"]}")
    testedOn("| A value class parameter", "Tool")
    // ThreadLocal and MDC
    check(p["context.call"] == "\"thread=t1 mdc=t1 context=t1 on=main\"" && p["context.stream"] == "\"thread=null mdc=null context=t1 on=boundedElastic\"", "A stream should lose ThreadLocal and MDC but keep the tool context: ${p["context.call"]} ${p["context.stream"]}")
    testedOn("| `ThreadLocal`, MDC or `SecurityContextHolder` in a tool while streaming", "Tool")
    // entity
    check(p["entity.list"] == "Film" && p["entity.rawList"] == "LinkedHashMap", "entity<List<Film>>() should give Film and entity(List::class.java) LinkedHashMap: ${p["entity.list"]} ${p["entity.rawList"]}")
    testedOn("| `entity(List::class.java)`", "Tool")
    check(p["entity.defaults"] == "Film(title=Alien, year=1979, rating=null, tags=[], director=null)", "entity<Film>() with the Kotlin module should apply the defaults: ${p["entity.defaults"]}")
    check(p["entity.validated"] == "Film(title=Alien, year=1979, rating=null, tags=[], director=null)", "entity(Film::class.java) { it.validateSchema() } should compile and convert: ${p["entity.validated"]}")
    check(p["function.noInputType"] == "IllegalArgumentException: inputType cannot be null", "FunctionToolCallback should need inputType: ${p["function.noInputType"]}")
    val weather21 = "{\"city\":\"Oslo\",\"celsius\":21}"
    check(p["function.trailing.call"] == "done" && p["function.trailing.result"] == "null" && p["function.sam.result"] == weather21 && p["function.typed.result"] == weather21 && p["function.reference.result"] == weather21.replace("21", "22"), "A trailing lambda should become a Consumer, the other forms a Function: ${p["function.trailing.result"]} ${p["function.sam.result"]} ${p["function.typed.result"]} ${p["function.reference.result"]}")
    testedOn("| `FunctionToolCallback.builder(\"weather\") { request", "Tool")
    // the schema of data classes on Spring AI 2.1 with Kotlin 2.4
    check(required(p["schema.film"]) == listOf("title", "year"), "Spring AI 2.1 should require only non-null properties without a default: ${p["schema.film"]}")
    check("\"description\":\"ThetitleinEnglish\"" in (p["schema.described"] ?: "") && "\"final_answer\"" in (p["schema.renamed"] ?: "") && p["entity.renamedJson"] == "Renamed(finalAnswer=a, byField=b)", "Kotlin 2.4 should put constructor parameter annotations into the schema: ${p["schema.described"]} ${p["schema.renamed"]}")
    upgradeSchema21 = p

    // without -java-parameters
    val noParameters = traps("no-java-parameters", plugin = kotlinPlugin("<javaParameters>false</javaParameters>"))
    val weather = Regex("weather=(\\{.*\\})").find(noParameters["nullable.schema"] ?: "")?.groupValues?.get(1) ?: ""
    check("\"arg0\"" in weather && "\"arg1\"" in weather && noParameters["nullable.result"]?.startsWith("Parameter specified as non-null is null: method com.acme.shop.NullableTools.weather, parameter city") == true, "Without -java-parameters the parameters should be arg0 and arg1: $weather ${noParameters["nullable.result"]}")
    testedOn("| No `-java-parameters`", "Tool")
    // without kotlin-reflect
    val noReflect = traps("no-kotlin-reflect", trapDependencies - kotlinReflect - kotlinModule)
    val noReflectWeather = Regex("weather=(\\{.*\\})").find(noReflect["nullable.schema"] ?: "")?.groupValues?.get(1)
    check(required(noReflect["schema.film"]) == listOf("director", "rating", "tags", "title", "year") && required(noReflectWeather) == listOf("city", "unit"), "Without kotlin-reflect everything should be required: ${noReflect["schema.film"]} $noReflectWeather")
    testedOn("| No `kotlin-reflect`", "Tool")
    // without the Jackson 3 Kotlin module, or with the one of Jackson 2
    val failure = "Parameter specified as non-null is null: method com.acme.shop.Film.<init>, parameter tags"
    val noModule = traps("no-kotlin-module", trapDependencies - kotlinModule)
    val jackson2 = traps("jackson-2-kotlin-module", trapDependencies - kotlinModule + dependency("com.fasterxml.jackson.module", "jackson-module-kotlin"))
    for ((name, q) in listOf("without the Kotlin module" to noModule, "with the Jackson 2 Kotlin module" to jackson2)) {
        check(q["entity.defaults"]?.contains(failure) == true, "entity<Film>() $name should fail with $failure: ${q["entity.defaults"]}")
    }
    testedOn("| No Jackson 3 Kotlin module, or only the one of Jackson 2", "Tool")
    // Kotlin 2.3
    val old = traps("kotlin-2.3", properties = "<kotlin.version>$kotlin23</kotlin.version>")
    check("\"finalAnswer\"" in (old["schema.renamed"] ?: "") && "\"by_field\"" in (old["schema.renamed"] ?: ""), "Kotlin 2.3 should keep finalAnswer in the schema, and @field: should rename: ${old["schema.renamed"]}")
    check("ThetitleinEnglish" !in (old["schema.described"] ?: "") && "Yearofrelease" in (old["schema.described"] ?: ""), "Kotlin 2.3 should lose the description on the parameter and keep the one on the field: ${old["schema.described"]}")
    check(old["entity.renamed"]?.contains("Parameter specified as non-null is null") == true || old["entity.renamed"]?.contains("final_answer") == true, "Kotlin 2.3: an answer that follows the schema should not convert: ${old["entity.renamed"]}")
    upgradeSchema23 = old
    testedOn("| `@JsonProperty` or `@JsonPropertyDescription` on a constructor parameter", "Kotlin 2.3")
}

var upgradeSchema21: Map<String, String> = emptyMap()
var upgradeSchema23: Map<String, String> = emptyMap()

// ---------------------------------------------------------------- MCP

val mcpTrapsKt = $$"""
package com.acme.shop

import java.util.function.Function
import kotlinx.coroutines.delay
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.function.FunctionToolCallback
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component

data class ChatRequest(val text: String)

@Configuration(proxyBeanMethods = false)
class ChatToolConfiguration {
    @Bean
    fun chatOnly(): ToolCallback =
        FunctionToolCallback.builder("chatOnly", Function { request: ChatRequest -> "chat ${request.text}" })
            .description("For the chat only").inputType(ChatRequest::class.java).build()
}

@Component
class ChatTools {
    @org.springframework.ai.tool.annotation.Tool(description = "For the chat only")
    fun chatTool(text: String): String = "chat $text"
}

@Component
class TrapMcpTools {
    @McpTool(description = "Forecast")
    fun forecast(city: String, days: Int = 3): String = "$days days in $city"

    @McpTool(description = "Weather")
    fun weather(city: String, unit: String?): String = "sunny in $city in ${unit ?: "C"}"

    @McpTool(description = "Described")
    fun described(@McpToolParam(description = "Unit") unit: String?): String = "unit $unit"

    @McpTool(description = "Slow")
    suspend fun slow(city: String): String {
        delay(10)
        return "slow $city"
    }
}
""".trimStart().replace("'''", "\"\"\"")

val mcpInternalKt = """
package com.acme.shop

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.stereotype.Component

@Component
class InternalMcpTools {
    @McpTool(description = "Lookup")
    internal fun lookup(id: String): String = "found ${'$'}id"
}
""".trimStart().replace("'''", "\"\"\"")

val mcpTestKt = $$"""
package com.acme.shop

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["spring.ai.mcp.server.protocol=STATELESS"])
class McpTrapsTest {
    @Value("\${local.server.port}")
    var port = 0

    @Test
    fun probes() {
        probe("list", rpc(port, "tools/list", "{}"))
        probe("forecast", rpc(port, "tools/call", '''{"name":"forecast","arguments":{"city":"Paris"}}'''))
        probe("weather", rpc(port, "tools/call", '''{"name":"weather","arguments":{"city":"Paris"}}'''))
        probe("described", rpc(port, "tools/call", '''{"name":"described","arguments":{}}'''))
        probe("slow", rpc(port, "tools/call", '''{"name":"slow","arguments":{"city":"Paris"}}'''))
    }
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.ai.mcp.server.protocol=STATELESS", "spring.ai.mcp.server.tool-callback-converter=false"],
)
class McpNoConverterTest {
    @Value("\${local.server.port}")
    var port = 0

    @Test
    fun probes() {
        probe("noConverter.list", rpc(port, "tools/list", "{}"))
    }
}
""".trimStart().replace("'''", "\"\"\"")

/** The input schema of one MCP tool in a tools/list answer. */
fun mcpSchema(list: String?, tool: String): String? =
    list?.substringAfter("\"name\":\"$tool\"", "")?.substringBefore("\"name\":\"")?.takeIf { it.isNotEmpty() }

fun mcp() {
    val files = mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/main/kotlin/com/acme/shop/TrapMcpTools.kt" to mcpTrapsKt,
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt.substringBefore("/** The name and schema").replace("import org.springframework.ai.model.tool.ToolCallingChatOptions\n", ""),
        "src/test/kotlin/com/acme/shop/HttpProbes.kt" to httpProbesKt,
        "src/test/kotlin/com/acme/shop/McpTrapsTest.kt" to mcpTestKt,
    )
    val dependencies = listOf(dependency("org.springframework.ai", "spring-ai-starter-mcp-server-webmvc"), kotlinReflect, kotlinModule, coroutines, bootTest).joinToString("\n")
    val result = exec(project("mcp-traps", files + ("pom.xml" to pom("2.1", dependencies, 25))), mvn("test"))
    val p = probeResults(result)
    check(required(mcpSchema(p["list"], "forecast")) == listOf("city", "days") && p["forecast"]?.contains("required property 'days' not found") == true && p["forecast"]?.contains("\"isError\":true") == true, "MCP: a default value should be required and a missing one rejected: ${mcpSchema(p["list"], "forecast")} ${p["forecast"]}")
    check("`required property 'days' not found`" in read(pitfallsFile), "pitfalls.md should quote the MCP error")
    testedOn("| A Kotlin default value on a tool parameter", "MCP")
    check(required(mcpSchema(p["list"], "weather")) == listOf("city") && p["weather"]?.contains("sunny in Paris in C") == true, "MCP: a nullable parameter should be optional: ${mcpSchema(p["list"], "weather")} ${p["weather"]}")
    check(required(mcpSchema(p["list"], "described")) == listOf("unit") && p["described"]?.contains("required property 'unit' not found") == true, "MCP: @McpToolParam(description) should make a nullable parameter required: ${mcpSchema(p["list"], "described")} ${p["described"]}")
    testedOn("| `@ToolParam(description = ...)` on a nullable parameter", "MCP")
    check(required(mcpSchema(p["list"], "slow")) == listOf("city") && p["slow"]?.contains("\"text\":\"null") == true && p["slow"]?.contains("\"isError\":true") == true, "MCP: a suspend tool should fail with null: ${p["slow"]}")
    testedOn("| A `suspend` tool function", "MCP")
    val names = { list: String? -> Regex("\"name\":\"(\\w+)\",\"(title|description)\"").findAll(list ?: "").map { it.groupValues[1] }.toSet() }
    check(names(p["list"]) == setOf("chatOnly", "forecast", "weather", "described", "slow") && names(p["noConverter.list"]) == emptySet<String>(), "MCP: a ToolCallback bean should be an MCP tool, a @Tool function not, and tool-callback-converter=false should remove all tools: ${names(p["list"])} ${names(p["noConverter.list"])}")
    val metadata = entry(aiFile("spring-ai-autoconfigure-mcp-server-common", ai.getValue("2.1"), "jar"), "META-INF/spring-configuration-metadata.json")!!
    check("tool-callback-converter" !in metadata && "`spring.ai.mcp.server.tool-callback-converter`" in read(pitfallsFile), "spring.ai.mcp.server.tool-callback-converter should be missing from the configuration metadata, as pitfalls.md says")
    testedOn("| A `ToolCallback` bean next to an MCP server starter", "MCP")

    val internal = exec(project("mcp-internal", files + ("src/main/kotlin/com/acme/shop/InternalMcpTools.kt" to mcpInternalKt) + ("pom.xml" to pom("2.1", dependencies, 25))), mvn("test"))
    val error = "Tool name contains invalid characters (allowed: A-Z, a-z, 0-9, _, -, .): 'lookup\$shop'"
    check(internal.exit != 0 && error in internal.output && "`Tool name contains invalid characters`" in read(pitfallsFile), "MCP: an internal tool should stop the server with $error: ${internal.tail()}")
    testedOn("| An `internal` tool function", "Tool", "MCP")
}

// ---------------------------------------------------------------- the examples against a local OpenAI endpoint

val exampleTestKt = $$"""
package com.acme.shop

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExampleTest {
    @Value("\${local.server.port}")
    var port = 0

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("spring.ai.openai.base-url") { FakeOpenAi.baseUrl + "/v1" }
            registry.add("spring.ai.openai.api-key") { "test-key" }
        }
    }

    fun ask(path: String, text: String, conversation: String) =
        post(port, path, '''{"text":"$text"}''', "X-Customer" to "c-7", "X-Conversation" to conversation)

    @Test
    fun probes() {
        FakeOpenAi.requests.clear()
        FakeOpenAi.paths.clear()
        probe("answer", ask("/support/answer", "Where is order A-1001?", "conv-1"))
        probe("answer.requests", FakeOpenAi.requests.size)
        probe("answer.path", FakeOpenAi.paths.last())
        probe("answer.model", FakeOpenAi.requests.first()["model"])
        FakeOpenAi.tools(FakeOpenAi.requests.first()).forEach {
            probe("tool.${it["name"]}", "strict=${it["strict"]} required=${(it["parameters"] as Map<*, *>)["required"]}")
        }
        FakeOpenAi.requests.clear()
        probe("memory", ask("/support/answer", "Show my last orders", "conv-1"))
        probe("memory.messages", FakeOpenAi.messages(FakeOpenAi.requests.first()).map { "${it["role"]}:${FakeOpenAi.text(it).take(30)}" })
        FakeOpenAi.requests.clear()
        probe("other", ask("/support/answer", "Hello there", "conv-2"))
        probe("other.messages", FakeOpenAi.messages(FakeOpenAi.requests.first()).map { "${it["role"]}:${FakeOpenAi.text(it).take(30)}" })
        FakeOpenAi.requests.clear()
        val stream = ask("/support/stream", "Where is order A-1002?", "conv-3")
        probe("stream", stream.substringBefore(' ') + " " + stream.substringAfter(' ').split("|").filter { it.startsWith("data:") }.joinToString("") { it.removePrefix("data:").removePrefix(" ") })
        FakeOpenAi.requests.clear()
        probe("triage", post(port, "/support/triage", '''{"text":"My parcel A-1001 is late!"}'''))
        probe("triage.prompt", FakeOpenAi.messages(FakeOpenAi.requests.first()).joinToString("|") { "${it["role"]}:${FakeOpenAi.text(it)}" }.replace(Regex("\\s+"), ""))
        probe("mcp.list", rpc(port, "tools/list", "{}"))
        probe("mcp.lastOrders", rpc(port, "tools/call", '''{"name":"lastOrders","arguments":{"customerId":"c-7"}}'''))
    }
}
""".trimStart().replace("'''", "\"\"\"")

val baseUrlTestKt = $$"""
package com.acme.shop

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class BaseUrlTest {
    @Autowired
    lateinit var triageService: TriageService

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("spring.ai.openai.base-url") { FakeOpenAi.baseUrl }
            registry.add("spring.ai.openai.api-key") { "test-key" }
        }
    }

    @Test
    fun probes() {
        FakeOpenAi.paths.clear()
        attempt("baseUrl.call") { triageService.triage("My parcel is late") }
        probe("baseUrl.path", FakeOpenAi.paths.last())
    }
}
""".trimStart().replace("'''", "\"\"\"")

fun examples() {
    val md = read(patternsFile)
    // the Gradle block names the same artifacts as the Maven block
    val maven = Regex("<groupId>([^<]+)</groupId>\\s*<artifactId>([^<]+)</artifactId>").findAll(pattern("dependencies", "xml")).map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toSet()
    val gradle = Regex("\"([\\w.-]+:[\\w.-]+)(:[\\w.-]+)?\"").findAll(pattern("gradle")).map { it.groupValues[1] }.toSet()
    check(maven == gradle, "The Gradle block should name the artifacts of the Maven block: $maven vs $gradle")
    check("spring-ai-bom:${ai.getValue("2.1")}" in pattern("gradle") && "<version>${ai.getValue("2.1")}</version>" in pattern("dependencies", "xml"), "The dependency blocks should name Spring AI ${ai.getValue("2.1")}")
    val dependencies = pattern("dependencies", "xml").substringAfter("</dependencyManagement>").substringAfter("<dependencies>").substringBeforeLast("</dependencies>") + "\n" + bootTest
    val sources = listOf("tools", "orders", "function tool", "chat client", "session service", "structured output", "controller", "mcp tools")
        .associate { "src/main/kotlin/com/acme/shop/${it.split(' ').joinToString("") { word -> word.replaceFirstChar(Char::uppercase) }}.kt" to pattern(it) }
    val files = sources + mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/main/resources/application.yaml" to pattern("configuration", "yaml"),
        "src/test/kotlin/com/acme/shop/ScriptedChatModel.kt" to pattern("scripted chat model"),
        "src/test/kotlin/com/acme/shop/PatternTests.kt" to pattern("tests"),
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt,
        "src/test/kotlin/com/acme/shop/HttpProbes.kt" to httpProbesKt,
        "src/test/kotlin/com/acme/shop/FakeOpenAi.kt" to fakeOpenAiKt,
        "src/test/kotlin/com/acme/shop/ExampleTest.kt" to exampleTestKt,
        "src/test/kotlin/com/acme/shop/BaseUrlTest.kt" to baseUrlTestKt,
    )
    val result = exec(project("examples", files + ("pom.xml" to pom("2.1", dependencies, 25))), mvn("test"))
    val p = probeResults(result)
    for (test in listOf("OrderToolsTest", "DeliveryToolTest", "TriageServiceTest")) {
        check(Regex("Tests run: \\d+, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: [^\\n]* in com.acme.shop.$test").containsMatchIn(result.output), "The test $test of patterns.md should pass: ${result.tail()}")
    }
    check(p["answer"] == "200 Answer: {\"orderId\":\"A-1001\",\"status\":\"shipped\"}" && p["answer.requests"] == "2", "The chat should call orderStatus and answer with its result: ${p["answer"]} ${p["answer.requests"]} ${result.tail()}")
    check(p["answer.path"] == "POST /v1/chat/completions" && p["answer.model"] == "gpt-5.4-mini", "The chat should go to /v1/chat/completions with the configured model: ${p["answer.path"]} ${p["answer.model"]}")
    check(p["tool.orderStatus"] == "strict=false required=[orderId]" && p["tool.lastOrders"] == "strict=false required=[]" && p["tool.deliveryEstimate"] == "strict=false required=[zipCode]", "The tools should reach the model with these schemas: ${p["tool.orderStatus"]} ${p["tool.lastOrders"]} ${p["tool.deliveryEstimate"]}")
    check("`\"strict\": false`" in read(upgradeFile), "spring-ai-upgrade should say that tools are sent with strict false")
    check(p["memory"] == "200 Answer: [{\"orderId\":\"A-1001\",\"status\":\"shipped\"},{\"orderId\":\"A-1002\",\"status\":\"paid\"}]", "lastOrders should read the customer from the tool context: ${p["memory"]}")
    check(p["memory.messages"]?.contains("user:Where is order A-1001?") == true && p["other.messages"]?.contains("A-1001") == false, "Session memory should keep conv-1 and not show it in conv-2: ${p["memory.messages"]} ${p["other.messages"]}")
    check(p["stream"] == "200 Answer: {\"orderId\":\"A-1002\",\"status\":\"paid\"}", "The stream should call the tool and send the answer as events: ${p["stream"]}")
    check(p["triage"] == "200 {\"category\":\"DELIVERY\",\"urgent\":true,\"summary\":\"Parcel is late\",\"orderId\":null}", "The triage should convert an answer without orderId: ${p["triage"]}")
    check(required(p["triage.prompt"]) == listOf("category", "summary", "urgent"), "The triage prompt should carry the schema with the required properties: ${p["triage.prompt"]}")
    val list = p["mcp.list"]
    check(required(mcpSchema(list, "orderStatus")) == listOf("orderId") && required(mcpSchema(list, "lastOrders")) == listOf("customerId"), "The MCP tools should have these schemas: $list")
    check(p["mcp.lastOrders"]?.contains("A-1002") == true && p["mcp.lastOrders"]?.contains("\"isError\":true") == false, "lastOrders over MCP should answer without limit: ${p["mcp.lastOrders"]}")
    val mcpNames = Regex("\"name\":\"(\\w+)\",\"(title|description)\"").findAll(list ?: "").map { it.groupValues[1] }.toSet()
    check(mcpNames == setOf("orderStatus", "lastOrders"), "The MCP server of the example should have only the @McpTool tools: $mcpNames")
    // the base URL without /v1
    check(p["baseUrl.path"] == "POST /chat/completions" && p["baseUrl.call"]?.contains("404") == true, "A base URL without /v1 should go to /chat/completions and get 404: ${p["baseUrl.path"]} ${p["baseUrl.call"]}")
    testedOn("| `spring.ai.openai.base-url` without `/v1`", "OpenAI")
    check("`http://localhost:11434/v1`" in md && "`http://host:port/v1`" in read(pitfallsFile), "patterns.md and pitfalls.md should show a base URL with /v1")
}

// ---------------------------------------------------------------- the upgrade from 1.1 to 2.1

val upgradeTestKt = $$"""
package com.acme.shop

import org.junit.jupiter.api.Test
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.support.ToolCallbacks
import org.springframework.ai.tool.annotation.Tool
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

class OrderTools {
    @Tool(description = "Find the status of one order")
    fun orderStatus(orderId: String): String = "shipped $orderId"
}

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["spring.ai.openai.api-key=test-key", "spring.ai.openai.chat.options.model=legacy-model", "spring.ai.openai.chat.options.temperature=0.3"],
)
class UpgradeTest {
    @Autowired
    lateinit var chatModel: ChatModel

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("spring.ai.openai.base-url") { FakeOpenAi.baseUrl + System.getProperty("base.suffix", "") }
        }
    }

    @Test
    fun probes() {
        FakeOpenAi.requests.clear()
        FakeOpenAi.paths.clear()
        val options = OpenAiChatOptions.builder().toolCallbacks(ToolCallbacks.from(OrderTools()).toList()).build()
        val response = chatModel.call(Prompt("Where is order A-1001?", options))
        probe("chatModel.text", response.result?.output?.text)
        probe("chatModel.toolCalls", response.result?.output?.toolCalls?.map { it.name() })
        probe("chatModel.requests", FakeOpenAi.requests.size)
        probe("model", FakeOpenAi.requests.first()["model"])
        probe("temperature", FakeOpenAi.requests.first()["temperature"])
        probe("strict", FakeOpenAi.tools(FakeOpenAi.requests.first()).map { it["strict"] })
        probe("path", FakeOpenAi.paths.first())
    }
}
""".trimStart().replace("'''", "\"\"\"")

val schemaTestKt = $$"""
package com.acme.shop

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyDescription
import org.junit.jupiter.api.Test
import org.springframework.ai.converter.BeanOutputConverter
import org.springframework.ai.support.ToolCallbacks
import org.springframework.ai.tool.annotation.Tool

data class Film(val title: String, val year: Int, val rating: Double? = null, val tags: List<String> = emptyList(), val director: String?)

data class Described(@JsonPropertyDescription("The title in English") val title: String, @JsonProperty("final_answer") val finalAnswer: String)

class WeatherTools {
    @Tool(description = "Weather")
    fun weather(city: String, unit: String?): String = "sunny in $city"
}

class SchemaTest {
    fun flat(json: String?) = json.orEmpty().replace(Regex("\\s+"), "")

    @Test
    fun probes() {
        probe("schema.film", flat(BeanOutputConverter(Film::class.java).jsonSchema))
        probe("schema.described", flat(BeanOutputConverter(Described::class.java).jsonSchema))
        probe("schema.tool", flat(ToolCallbacks.from(WeatherTools()).first().toolDefinition.inputSchema()))
    }
}
""".trimStart().replace("'''", "\"\"\"")

val functionBeanKt = $$"""
package com.acme.shop

import org.junit.jupiter.api.Test
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Description
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

data class OrderRequest(val orderId: String)

@Configuration(proxyBeanMethods = false)
class FunctionBeans {
    @Bean
    @Description("Find the status of one order")
    fun orderStatus(): (OrderRequest) -> String = { "shipped ${it.orderId}" }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["spring.ai.openai.api-key=test-key"])
class FunctionBeanTest {
    @Autowired
    lateinit var chatModel: ChatModel

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun openAi(registry: DynamicPropertyRegistry) {
            registry.add("spring.ai.openai.base-url") { FakeOpenAi.baseUrl }
        }
    }

    @Test
    fun probes() {
        attempt("functionBean") { ChatClient.create(chatModel).prompt("Where is order A-1001?").toolNames("orderStatus").call().content() }
    }
}
""".trimStart().replace("'''", "\"\"\"")

val contentKt = """
package com.acme.shop

import org.springframework.ai.chat.client.ChatClient

fun answer(client: ChatClient): String {
    val text: String = client.prompt("Hello").call().content()
    return text
}
""".trimStart().replace("'''", "\"\"\"")

val toolNamesKt = """
package com.acme.shop

import org.springframework.ai.chat.client.ChatClient

fun named(client: ChatClient) = client.prompt("Hello").toolNames("orderStatus").call().content()
""".trimStart().replace("'''", "\"\"\"")

fun upgrade(jdk21: String?) {
    val upgrade = read(upgradeFile)
    val tests = mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to application,
        "src/test/kotlin/com/acme/shop/Probes.kt" to probesKt.substringBefore("/** The name and schema").replace("import org.springframework.ai.model.tool.ToolCallingChatOptions\n", ""),
        "src/test/kotlin/com/acme/shop/FakeOpenAi.kt" to fakeOpenAiKt,
        "src/test/kotlin/com/acme/shop/UpgradeTest.kt" to upgradeTestKt,
        "src/test/kotlin/com/acme/shop/SchemaTest.kt" to schemaTestKt,
    )
    fun dependencies(jackson: String) = listOf(dependency("org.springframework.ai", "spring-ai-starter-model-openai"), kotlinReflect, dependency(jackson, "jackson-module-kotlin"), bootTest).joinToString("\n")
    val new = exec(project("upgrade-2.1", tests + ("pom.xml" to pom("2.1", dependencies("tools.jackson.module"), 25))), mvn("test", "-Dbase.suffix=/v1"))
    val n = probeResults(new)
    if (jdk21 == null) {
        problems += "No JDK 21 in JAVA_HOME_21_X64 or ~/.sdkman: Spring AI 1.1 with Kotlin 1.9 needs it"
        return
    }
    val oldFiles = tests + ("src/test/kotlin/com/acme/shop/FunctionBeanTest.kt" to functionBeanKt) + ("src/main/kotlin/com/acme/shop/Content.kt" to contentKt)
    val old = exec(project("upgrade-1.1", oldFiles + ("pom.xml" to pom("1.1", dependencies("com.fasterxml.jackson.module"), 21))), mvn("test"), jdk21)
    val o = probeResults(old)
    check(o.isNotEmpty() && n.isNotEmpty(), "The upgrade probes should run: ${old.tail()} ${new.tail()}")

    // the schema
    check(required(o["schema.film"]) == listOf("director", "rating", "tags", "title", "year") && required(n["schema.film"]) == listOf("title", "year"), "The data class schema should require everything in 1.1 and only non-null properties without a default in 2.1: ${o["schema.film"]} ${n["schema.film"]}")
    check(required(o["schema.tool"]) == listOf("city", "unit") && required(n["schema.tool"]) == listOf("city"), "A nullable tool parameter should be required in 1.1 and optional in 2.1: ${o["schema.tool"]} ${n["schema.tool"]}")
    check("\"finalAnswer\"" in (o["schema.described"] ?: "") && "ThetitleinEnglish" !in (o["schema.described"] ?: "") && "\"final_answer\"" in (n["schema.described"] ?: "") && "ThetitleinEnglish" in (n["schema.described"] ?: ""), "Constructor parameter annotations should be missing in the schema with Kotlin 1.9 and there with 2.4: ${o["schema.described"]} ${n["schema.described"]}")
    check("finalAnswer" in (upgradeSchema23["schema.renamed"] ?: "") && "final_answer" in (upgradeSchema21["schema.renamed"] ?: ""), "Kotlin 2.3 and 2.4 should differ in the schema")
    // ChatModel.call
    check(o["chatModel.text"] == "Answer: \"shipped A-1001\"" && o["chatModel.requests"] == "2" && n["chatModel.text"] == "" && n["chatModel.toolCalls"] == "[orderStatus]" && n["chatModel.requests"] == "1", "ChatModel.call should run the tools in 1.1 and return the tool calls in 2.1: ${o["chatModel.text"]} ${n["chatModel.text"]} ${n["chatModel.toolCalls"]}")
    // .options. properties
    check(o["model"] == "legacy-model" && o["temperature"] == "0.3" && n["model"] == "gpt-5.4-mini" && n["temperature"] == "null", "spring.ai.openai.chat.options.* should apply in 1.1 and be ignored in 2.1: ${o["model"]} ${o["temperature"]} ${n["model"]} ${n["temperature"]}")
    check("the default model `gpt-5.4-mini` is sent" in upgrade, "spring-ai-upgrade should name the default model")
    // the base URL
    check(o["path"] == "POST /v1/chat/completions" && n["path"] == "POST /v1/chat/completions", "1.1 should add /v1 to the base URL, 2.1 nothing: ${o["path"]} ${n["path"]}")
    check(o["strict"] == "[null]" && n["strict"] == "[false]", "Tools should have no strict in 1.1 and strict false in 2.1: ${o["strict"]} ${n["strict"]}")
    // Kotlin function beans by name
    check(o["functionBean"] == "Answer: \"shipped A-1001\"", "1.1 should resolve a Kotlin function bean by name: ${o["functionBean"]}")
    // content() nullability
    val warning = "Type mismatch: inferred type is String? but String was expected"
    check(warning in old.output && "`$warning`" in upgrade, "Kotlin 1.9 should warn on a String? from content(): ${old.tail()}")
    val broken = exec(project("upgrade-2.1-compile", mapOf("src/main/kotlin/com/acme/shop/Content.kt" to contentKt, "src/main/kotlin/com/acme/shop/ToolNames.kt" to toolNamesKt, "pom.xml" to pom("2.1", dependencies("tools.jackson.module"), 25))), mvn("compile"))
    for (error in listOf("Initializer type mismatch: expected 'String', actual 'String?'", "Unresolved reference 'toolNames'")) {
        check(broken.exit != 0 && error in broken.output && "`$error`" in upgrade, "Spring AI 2.1 should fail with $error: ${broken.tail()}")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(plugin).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "localhost" in it }?.let { urls += it } }
        Regex("\\]\\((\\.\\.?/[^)]+)\\)").findAll(read(file)).forEach { link ->
            check(file.parent.resolve(link.groupValues[1]).normalize().exists(), "${file}: the relative link does not resolve: ${link.groupValues[1]}")
        }
    }
    for (url in urls) {
        val response = fetch(url.substringBefore('#'))
        check(response.statusCode() == 200, "The link does not answer (${response.statusCode()}): $url")
        val anchor = url.substringAfter('#', "")
        if (anchor.isNotEmpty() && response.statusCode() == 200) check(Regex("id=\"?${Regex.escape(anchor)}[\"\\s>]").containsMatchIn(response.body()), "The anchor is missing: $url")
    }
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(pitfallsFile).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "pitfalls.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

fun jdk(feature: Int): String? {
    System.getenv("JAVA_HOME_${feature}_X64")?.let { if (Path.of(it, "bin/java").exists()) return it }
    val sdkman = Path.of(System.getProperty("user.home"), ".sdkman/candidates/java")
    if (!Files.isDirectory(sdkman)) return null
    return Files.list(sdkman).use { list -> list.filter { it.fileName.toString().startsWith("$feature.") && it.resolve("bin/java").exists() }.findFirst().orElse(null)?.toString() }
}

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>, javaHome: String = System.getProperty("java.home")): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = javaHome
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "OPENAI_API_KEY")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String = block(md, "$marker\n", language).removePrefix("$marker\n")

/** The first block in [language] that starts with [start]. */
fun block(markdown: String, start: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(start) }
        ?: throw IllegalStateException("No $language block that starts with $start")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

/** Follows redirects, also those of docs.spring.io from a versioned page of the current version to http://. */
fun fetch(url: String): HttpResponse<String> {
    var target = url
    repeat(5) {
        val response = send(target)
        val location = response.headers().firstValue("location").orElse(null)
        if (response.statusCode() !in 300..399 || location == null) return response
        target = URI.create(target).resolve(location).toString().replaceFirst(Regex("^http://"), "https://")
    }
    throw IOException("Too many redirects: $url")
}

fun status(url: String): Int = send(url).statusCode()

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Downloads a file of Maven Central once. */
fun download(path: String): Path {
    val target = cache.resolve(path.substringAfterLast('/'))
    if (Files.exists(target)) return target
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-ai")
versions()
apis()
pitfalls()
mcp()
examples()
upgrade(jdk(21))
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
