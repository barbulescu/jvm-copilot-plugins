#!/usr/bin/env kotlin
/*
 * Checks the spring-http-clients-dry-run skill. Run from the repository root with JDK 21 or newer:
 * kotlin tests/spring-http-clients/VerifyHttpDryRun.main.kts
 *
 * It builds the startup check of startup-check.md in Kotlin and Java, on Spring Boot 4.2 and 3.5. The test of each
 * project starts, in one JVM, a real Spring Authorization Server, an orders API as a resource server with method
 * security and an OpenAPI document, and a fake token endpoint. Then it runs the application once for each row of the
 * table in SKILL.md, with a secret, a scope, an audience, a field or a server that is wrong or missing, and compares the
 * log with the skill. It also probes the traps: an invalid body that gets 400 without the permission, the default token
 * client that waits for ever, and that the checks store nothing. It needs no Docker. It checks every link. Downloads are
 * cached in $TMPDIR/verify-http-dry-run, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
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
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skill: Path = Path.of("plugins/spring-http-clients/skills/spring-http-clients-dry-run")
val skillFile: Path = skill.resolve("SKILL.md")
val referenceFile: Path = skill.resolve("references/startup-check.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-http-dry-run")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skill names. For a new version, change them here and in the skill.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val boots = Regex("<version>([^<]+)</version>").findAll(read(download(central, "org/springframework/boot/spring-boot-dependencies/maven-metadata.xml")))
        .map { it.groupValues[1] }.filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }.toList()
    for (line in listOf(boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skill names $line"
    }
    check("Tested with Spring Boot $boot42 and $boot35, against Spring Authorization Server and a Spring resource server." in flat(read(referenceFile)), "startup-check.md should name the tested versions")

    // The starters of the dependency table exist.
    for ((boot, starters) in mapOf(
        boot42 to listOf("spring-boot-starter-security-oauth2-client", "spring-boot-starter-restclient"),
        boot35 to listOf("spring-boot-starter-oauth2-client", "spring-boot-starter-web"),
    )) {
        val row = read(referenceFile).lines().firstOrNull { it.startsWith("| ${boot.substringBefore('.')}") && starters.all { s -> "`$s`" in it } }
        check(row != null, "startup-check.md should list ${starters.joinToString()} for Spring Boot $boot")
        for (starter in starters) {
            val status = http.send(HttpRequest.newBuilder(URI.create("${central}org/springframework/boot/$starter/$boot/$starter-$boot.pom")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            check(status == 200, "$starter $boot should exist on Maven Central ($status)")
        }
    }
}

// ---------------------------------------------------------------- the projects

data class Variant(val name: String, val boot: String, val kotlin: Boolean)

val variants = listOf(
    Variant("kotlin42", boot42, true),
    Variant("java42", boot42, false),
    Variant("kotlin35", boot35, true),
    Variant("java35", boot35, false),
).filter { variant -> System.getenv("VERIFY_VARIANTS")?.split(',')?.contains(variant.name) ?: true }

fun pom(variant: Variant): String {
    val starters = if (variant.boot.startsWith("4.")) {
        listOf("security-oauth2-client", "restclient", "webmvc").map { boot(it) } +
            listOf("security-oauth2-resource-server", "security-oauth2-authorization-server", "validation", "test").map { boot(it, "test") }
    } else {
        listOf("oauth2-client", "web").map { boot(it) } +
            listOf("oauth2-resource-server", "oauth2-authorization-server", "validation", "test").map { boot(it, "test") }
    }
    val dependencies = starters.joinToString("") +
        dependency("org.jetbrains.kotlin", "kotlin-stdlib") + dependency("org.jetbrains.kotlin", "kotlin-reflect") +
        dependency("com.fasterxml.jackson.module", "jackson-module-kotlin").takeIf { variant.kotlin && variant.boot.startsWith("3.") }.orEmpty() +
        dependency("tools.jackson.module", "jackson-module-kotlin").takeIf { variant.kotlin && variant.boot.startsWith("4.") }.orEmpty()
    return $$"""
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>@BOOT@</version><relativePath/></parent>
          <groupId>probe</groupId><artifactId>@NAME@</artifactId><version>1.0</version>
          <properties><java.version>21</java.version><kotlin.version>@KOTLIN@</kotlin.version></properties>
          <dependencies>
            @DEPENDENCIES@
          </dependencies>
          <build>
            <sourceDirectory>src/main/@LANGUAGE@</sourceDirectory>
            <testSourceDirectory>src/test/kotlin</testSourceDirectory>
            <plugins>
              <plugin>
                <groupId>org.jetbrains.kotlin</groupId>
                <artifactId>kotlin-maven-plugin</artifactId>
                <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
                <dependencies>
                  <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency>
                </dependencies>
              </plugin>
            </plugins>
          </build>
        </project>
    """.trimIndent().plus("\n")
        .replace("@BOOT@", variant.boot).replace("@NAME@", variant.name).replace("@KOTLIN@", kotlinVersion)
        .replace("@DEPENDENCIES@", dependencies).replace("@LANGUAGE@", if (variant.kotlin) "kotlin" else "java")
}

fun boot(starter: String, scope: String = "compile") = dependency("org.springframework.boot", "spring-boot-starter-$starter", scope)

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

/** The classes that the application sends and reads. */
fun dtos(variant: Variant): Map<String, String> =
    if (variant.kotlin) {
        mapOf("src/main/kotlin/probe/Orders.kt" to """
            package probe

            data class NewOrder(val item: String, val quantity: Int)

            data class Order(val id: String, val item: String, val quantity: Int, val total: Double)
        """.trimIndent() + "\n")
    } else {
        mapOf(
            "src/main/java/probe/NewOrder.java" to "package probe;\n\npublic record NewOrder(String item, int quantity) {\n}\n",
            "src/main/java/probe/Order.java" to "package probe;\n\npublic record Order(String id, String item, int quantity, double total) {\n}\n",
        )
    }

fun startupCheck(variant: Variant): Pair<String, String> {
    val language = if (variant.kotlin) "kotlin" else "java"
    val marker = if (variant.kotlin) "import org.slf4j" else "import java.lang.reflect"
    val source = block(read(referenceFile), marker, language)
    val file = "src/main/$language/probe/OrdersApiStartupCheck.${if (variant.kotlin) "kt" else "java"}"
    return file to (if (variant.kotlin) "package probe\n\n" else "package probe;\n\n") + source
}

/** The OpenAPI documents of the orders API, in the shape springdoc writes: the good one, and two that changed. */
fun openApi(kind: String): String {
    val newOrder = when (kind) {
        "renamed" -> """{"type":"object","required":["item","count"],"properties":{"item":{"type":"string"},"count":{"type":"integer","format":"int32"},"note":{"type":"string"}}}"""
        else -> """{"type":"object","required":["item","quantity"],"properties":{"item":{"type":"string"},"quantity":{"type":"integer","format":"int32"},"note":{"type":"string"}}}"""
    }
    val order = when (kind) {
        "renamed" -> """{"type":"object","properties":{"id":{"type":"string"},"item":{"type":"string"},"quantity":{"type":"integer","format":"int32"},"amount":{"type":"number","format":"double"},"status":{"type":"string"}}}"""
        else -> """{"type":"object","properties":{"id":{"type":"string"},"item":{"type":"string"},"quantity":{"type":"integer","format":"int32"},"total":{"type":"number","format":"double"},"status":{"type":"string"}}}"""
    }
    val orderRef = """{"${'$'}ref":"#/components/schemas/Order"}"""
    val ok = """{"200":{"description":"OK","content":{"*/*":{"schema":$orderRef}}}}"""
    val post = """"post":{"operationId":"create","parameters":[{"name":"dryRun","in":"query","required":false,"schema":{"type":"boolean","default":false}}],"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/NewOrder"}}},"required":true},"responses":$ok}"""
    val list = """"get":{"operationId":"list","parameters":[{"name":"size","in":"query","required":false,"schema":{"type":"integer","format":"int32","default":20}}],"responses":{"200":{"description":"OK","content":{"*/*":{"schema":{"type":"array","items":$orderRef}}}}}}"""
    val orders = if (kind == "moved") """"/v2/orders":{$list,$post},"/orders":{$list}""" else """"/orders":{$list,$post}"""
    return """{"openapi":"3.1.0","info":{"title":"orders","version":"1"},"paths":{$orders,"/orders/{id}":{"get":{"operationId":"get","parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"string"}}],"responses":$ok}}},"components":{"schemas":{"NewOrder":$newOrder,"Order":$order}}}"""
}

/** The authorization server: Spring Authorization Server, with the key and the security chains of Spring Boot. */
val authServer = $$"""
    package provider.auth

    import org.springframework.boot.autoconfigure.SpringBootApplication
    import org.springframework.context.annotation.Bean
    import org.springframework.security.oauth2.core.AuthorizationGrantType
    import org.springframework.security.oauth2.core.ClientAuthenticationMethod
    import org.springframework.security.oauth2.server.authorization.OAuth2TokenType
    import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository
    import org.springframework.security.oauth2.server.authorization.client.RegisteredClient
    import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository
    import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext
    import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer

    @SpringBootApplication
    class AuthServer {
        /** orders-app may read and write orders, orders-reader only read them; billing-app gets its tokens for billing. */
        @Bean
        fun clients(): RegisteredClientRepository = InMemoryRegisteredClientRepository(
            client("orders-app", "orders.read", "orders.write"),
            client("orders-reader", "orders.read"),
            client("billing-app", "orders.read", "orders.write"),
        )

        fun client(id: String, vararg scopes: String): RegisteredClient =
            RegisteredClient.withId(id).clientId(id).clientSecret("{noop}$id-secret")
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .scopes { it.addAll(scopes) }
                .build()

        /** The audience of a token: "billing" for billing-app, "orders" for the others. */
        @Bean
        fun audience(): OAuth2TokenCustomizer<JwtEncodingContext> = OAuth2TokenCustomizer { context ->
            if (OAuth2TokenType.ACCESS_TOKEN == context.tokenType) {
                context.claims.audience(listOf(if (context.registeredClient.clientId == "billing-app") "billing" else "orders"))
            }
        }
    }
""".trimIndent() + "\n"

/** The orders API: a resource server with a read scope on the URLs and a write scope on the method. */
val ordersApi = $$"""
    package provider.api

    import jakarta.servlet.http.HttpServletRequest
    import jakarta.validation.Valid
    import jakarta.validation.constraints.NotBlank
    import jakarta.validation.constraints.Positive
    import org.springframework.boot.autoconfigure.SpringBootApplication
    import org.springframework.context.annotation.Bean
    import org.springframework.http.HttpMethod
    import org.springframework.http.HttpStatus
    import org.springframework.http.MediaType
    import org.springframework.security.access.prepost.PreAuthorize
    import org.springframework.security.config.Customizer
    import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
    import org.springframework.security.config.annotation.web.builders.HttpSecurity
    import org.springframework.security.web.SecurityFilterChain
    import org.springframework.web.bind.annotation.GetMapping
    import org.springframework.web.bind.annotation.PathVariable
    import org.springframework.web.bind.annotation.PostMapping
    import org.springframework.web.bind.annotation.RequestBody
    import org.springframework.web.bind.annotation.RequestParam
    import org.springframework.web.bind.annotation.RestController
    import org.springframework.web.server.ResponseStatusException
    import java.util.UUID
    import java.util.concurrent.ConcurrentHashMap

    @SpringBootApplication
    @EnableMethodSecurity
    class OrdersApi {
        @Bean
        fun security(http: HttpSecurity): SecurityFilterChain {
            http.authorizeHttpRequests {
                it.requestMatchers("/v3/**", "/count").permitAll()
                    .requestMatchers(HttpMethod.GET, "/orders/**").hasAuthority("SCOPE_orders.read")
                    .anyRequest().authenticated()
            }
            http.oauth2ResourceServer { it.jwt(Customizer.withDefaults()) }
            http.csrf { it.disable() }
            return http.build()
        }
    }

    data class ApiNewOrder(@field:NotBlank val item: String?, @field:Positive val quantity: Int?, val note: String?)

    data class ApiOrder(val id: String, val item: String, val quantity: Int, val total: Double, val status: String)

    @RestController
    class OrdersController {
        val orders = ConcurrentHashMap<String, ApiOrder>()

        @GetMapping("/orders")
        fun list(@RequestParam(defaultValue = "20") size: Int): List<ApiOrder> = orders.values.take(size)

        @GetMapping("/orders/{id}")
        fun get(@PathVariable id: String): ApiOrder = orders[id] ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

        /** The body is validated before the method security runs. A dry run validates and authorizes, and stores nothing. */
        @PostMapping("/orders")
        @PreAuthorize("hasAuthority('SCOPE_orders.write')")
        fun create(@Valid @RequestBody order: ApiNewOrder, @RequestParam(defaultValue = "false") dryRun: Boolean): ApiOrder {
            val created = ApiOrder(UUID.randomUUID().toString(), order.item!!, order.quantity!!, order.quantity * 9.5, "NEW")
            if (!dryRun) orders[created.id] = created
            return created
        }

        @GetMapping("/count")
        fun count(): Int = orders.size

        @GetMapping("/v3/api-docs", "/v3/api-docs-renamed", "/v3/api-docs-moved", produces = [MediaType.APPLICATION_JSON_VALUE])
        fun docs(request: HttpServletRequest): String =
            javaClass.getResource("/docs/" + request.requestURI.substringAfterLast('/') + ".json")!!.readText()
    }
""".trimIndent() + "\n"

/** Runs the application once for each scenario, and writes what the log says to target/observations.txt. */
val harness = $$"""
    package probe

    import com.sun.net.httpserver.HttpServer
    import org.junit.jupiter.api.Test
    import org.junit.jupiter.api.extension.ExtendWith
    import org.springframework.boot.SpringApplication
    import org.springframework.boot.autoconfigure.SpringBootApplication
    import org.springframework.boot.builder.SpringApplicationBuilder
    import org.springframework.boot.test.system.CapturedOutput
    import org.springframework.boot.test.system.OutputCaptureExtension
    import org.springframework.context.ConfigurableApplicationContext
    import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager
    import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService
    import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
    import org.springframework.security.oauth2.client.registration.ClientRegistration
    import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository
    import org.springframework.security.oauth2.core.AuthorizationGrantType
    import provider.api.OrdersApi
    import provider.auth.AuthServer
    import java.io.File
    import java.net.InetSocketAddress
    import java.net.ServerSocket
    import java.net.URI
    import java.net.http.HttpClient
    import java.net.http.HttpRequest
    import java.net.http.HttpResponse
    import java.util.Base64

    @SpringBootApplication
    class ProbeApp

    @ExtendWith(OutputCaptureExtension::class)
    class ProbeTest {
        val observations = mutableListOf<String>()
        val client: HttpClient = HttpClient.newHttpClient()
        lateinit var output: CapturedOutput
        lateinit var base: List<String>

        fun observe(name: String, value: Any?) {
            observations += "$name=$value"
        }

        fun port(context: ConfigurableApplicationContext): Int = context.environment.getProperty("local.server.port")!!.toInt()

        /** A provider: its own configuration name, so that it does not read the application.yaml of the application. */
        fun provider(type: Class<*>, vararg properties: String): ConfigurableApplicationContext =
            SpringApplicationBuilder(type).properties("spring.config.name=provider", "server.port=0", "spring.main.banner-mode=off", *properties).run()

        /** One argument for each property: a scenario replaces a property of base, as the same argument twice would join both values. */
        fun arguments(properties: Array<out String>): List<String> =
            (base + properties).associate { it.substringBefore('=') to it.substringAfter('=') }.map { (key, value) -> "--$key=$value" }

        /** Starts the application with these properties as arguments, which win over application.yaml. */
        fun run(name: String, vararg properties: String) {
            val before = output.all.length
            val start = System.nanoTime()
            try {
                SpringApplication.run(ProbeApp::class.java, *arguments(properties).toTypedArray()).close()
            } catch (e: Exception) {
                observe("$name-startup", e)
            }
            observe("$name-ms", (System.nanoTime() - start) / 1_000_000)
            output.all.substring(before).lines().filter { "OrdersApiStartupCheck " in it }.forEach { observe(name, it.take(500)) }
        }

        fun token(clientId: String, scope: String, tokenUri: String): String {
            val basic = Base64.getEncoder().encodeToString("$clientId:$clientId-secret".toByteArray())
            val request = HttpRequest.newBuilder(URI.create(tokenUri)).header("Authorization", "Basic $basic")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials&scope=$scope")).build()
            return Regex("\"access_token\":\"([^\"]+)\"").find(client.send(request, HttpResponse.BodyHandlers.ofString()).body())!!.groupValues[1]
        }

        fun post(url: String, token: String, body: String): Int =
            client.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

        @Test
        fun scenarios(output: CapturedOutput) {
            this.output = output
            val auth = provider(AuthServer::class.java)
            val issuer = "http://localhost:${port(auth)}"
            val api = provider(OrdersApi::class.java,
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=$issuer",
                "spring.security.oauth2.resourceserver.jwt.audiences=orders")
            val apiUrl = "http://localhost:${port(api)}"
            // A token endpoint that grants less than asked, or leaves out the scope, as some authorization servers do.
            val fake = HttpServer.create(InetSocketAddress("localhost", 0), 0)
            for ((path, scope) in listOf("subset" to ",\"scope\":\"orders.read\"", "noscope" to "")) {
                fake.createContext("/$path/oauth2/token") { exchange ->
                    val body = "{\"access_token\":\"fake\",\"token_type\":\"Bearer\",\"expires_in\":300$scope}".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
            fake.start()
            val silent = ServerSocket(0)
            Thread { runCatching { while (true) silent.accept() } }.apply { isDaemon = true }.start()
            try {
                base = listOf(
                    "server.port=0",
                    "spring.main.banner-mode=off",
                    "spring.security.oauth2.client.registration.orders.client-secret=orders-app-secret",
                    "spring.security.oauth2.client.provider.idp.token-uri=$issuer/oauth2/token",
                    "app.orders.base-url=$apiUrl",
                    "logging.pattern.console=%-5level %logger{0} %msg | %ex{short}%n",
                )
                all(issuer, apiUrl, "http://localhost:${fake.address.port}", "http://localhost:${silent.localPort}")
            } finally {
                File("target/observations.txt").writeText(observations.joinToString("\n", postfix = "\n"))
                fake.stop(0)
                silent.close()
                api.close()
                auth.close()
            }
        }

        fun all(issuer: String, apiUrl: String, fake: String, silent: String) {
            val registration = "spring.security.oauth2.client.registration.orders"
            run("good")
            run("secret", "$registration.client-secret=wrong")
            run("reader", "$registration.client-id=orders-reader", "$registration.client-secret=orders-reader-secret")
            run("reader-scoped", "$registration.client-id=orders-reader", "$registration.client-secret=orders-reader-secret", "$registration.scope=orders.read")
            run("audience", "$registration.client-id=billing-app", "$registration.client-secret=billing-app-secret")
            run("subset", "spring.security.oauth2.client.provider.idp.token-uri=$fake/subset/oauth2/token")
            run("noscope", "spring.security.oauth2.client.provider.idp.token-uri=$fake/noscope/oauth2/token")
            run("silent-token", "spring.security.oauth2.client.provider.idp.token-uri=$silent/oauth2/token")
            run("api-down", "app.orders.base-url=http://localhost:1")
            run("api-silent", "app.orders.base-url=$silent")
            run("base-path", "app.orders.base-url=$apiUrl/v9")
            run("renamed", "app.orders.api-docs=/v3/api-docs-renamed")
            run("moved", "app.orders.api-docs=/v3/api-docs-moved")

            // An invalid body gets 400 without the write scope, because validation runs before the method security.
            val reader = token("orders-reader", "orders.read", "$issuer/oauth2/token")
            observe("reader-invalid-body", post("$apiUrl/orders", reader, "{}"))
            observe("reader-valid-body", post("$apiUrl/orders", reader, "{\"item\":\"book\",\"quantity\":1}"))
            val writer = token("orders-app", "orders.read orders.write".replace(" ", "%20"), "$issuer/oauth2/token")
            // A field the API does not know is dropped without an error: a dry run, so that nothing is stored.
            observe("writer-unknown-field", post("$apiUrl/orders?dryRun=true", writer, "{\"item\":\"book\",\"quantity\":1,\"colour\":\"red\"}"))
            observe("reader-dry-run", post("$apiUrl/orders?dryRun=true", reader, "{\"item\":\"book\",\"quantity\":1}"))
            observe("writer-dry-run-invalid", post("$apiUrl/orders?dryRun=true", writer, "{}"))
            observe("count-before-write", count(apiUrl))
            observe("writer-valid-body", post("$apiUrl/orders", writer, "{\"item\":\"book\",\"quantity\":1}"))
            observe("count-after-write", count(apiUrl))

            // The token client that Spring Security builds has no read timeout.
            val registrations = InMemoryClientRegistrationRepository(
                ClientRegistration.withRegistrationId("silent").clientId("orders-app").clientSecret("orders-app-secret")
                    .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS).tokenUri("$silent/oauth2/token").build(),
            )
            val manager = AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, InMemoryOAuth2AuthorizedClientService(registrations))
            val started = System.nanoTime()
            val waiting = Thread {
                val error = runCatching { manager.authorize(OAuth2AuthorizeRequest.withClientRegistrationId("silent").principal("probe").build()) }.exceptionOrNull()
                observe("default-token-client-error", "${(System.nanoTime() - started) / 1_000_000} ms $error")
            }
            waiting.isDaemon = true
            waiting.start()
            waiting.join(30_000)
            observe("default-token-client-waiting", waiting.isAlive)
        }

        fun count(apiUrl: String): String = client.send(HttpRequest.newBuilder(URI.create("$apiUrl/count")).build(), HttpResponse.BodyHandlers.ofString()).body()
    }
""".trimIndent() + "\n"

fun project(variant: Variant): Path {
    val dir = work.resolve(variant.name)
    val files = dtos(variant) + startupCheck(variant) + mapOf(
        "pom.xml" to pom(variant),
        "src/main/resources/application.yaml" to block(read(referenceFile), "spring:", "yaml"),
        "src/test/kotlin/provider/auth/AuthServer.kt" to authServer,
        "src/test/kotlin/provider/api/OrdersApi.kt" to ordersApi,
        "src/test/kotlin/probe/ProbeTest.kt" to harness,
        "src/test/resources/docs/api-docs.json" to openApi("good"),
        "src/test/resources/docs/api-docs-renamed.json" to openApi("renamed"),
        "src/test/resources/docs/api-docs-moved.json" to openApi("moved"),
    )
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun probes() {
    for (variant in variants) {
        val dir = project(variant)
        val result = exec(dir, mvn("test"))
        val file = dir.resolve("target/observations.txt")
        if (!passed(report(dir, "ProbeTest", "probe")) || !file.exists()) {
            check(false, "The probe ${variant.name} should run:\n${report(dir, "ProbeTest", "probe").ifEmpty { result.tail() }.take(4000)}")
            continue
        }
        val observed = javaLines(read(file)).map { it.substringBefore('=') to it.substringAfter('=') }.groupBy({ it.first }, { it.second })
        expectations(variant, observed)
    }
}

fun expectations(variant: Variant, observed: Map<String, List<String>>) {
    val v = variant.name
    fun lines(scenario: String) = observed[scenario].orEmpty()
    fun has(scenario: String, vararg parts: String) =
        check(lines(scenario).any { line -> parts.all { it in line } }, "$v, $scenario: the log should have a line with ${parts.toList()}, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun hasNot(scenario: String, part: String) =
        check(lines(scenario).none { part in it }, "$v, $scenario: the log should have no $part, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun one(key: String) = observed[key]?.firstOrNull()
    fun ms(scenario: String) = one("$scenario-ms")?.toLong() ?: -1

    check(observed.keys.none { it.endsWith("-startup") }, "$v: the application should start in every scenario: ${observed.filterKeys { it.endsWith("-startup") }}")
    for (ok in listOf("token for orders with [orders.read, orders.write]", "GET /orders?size=1", "OpenAPI at /v3/api-docs",
        "GET /orders/{id} in the OpenAPI", "POST /orders in the OpenAPI", "POST /orders?dryRun=true")) {
        has("good", "Startup check OK: $ok")
    }
    hasNot("good", "FAILED")
    has("secret", "FAILED: token for orders", "invalid_client")
    hasNot("secret", "GET /orders")
    has("reader", "FAILED: token for orders", "invalid_scope")
    has("reader-scoped", "FAILED: token for orders", "missing scopes [orders.write], has [orders.read]")
    has("audience", "FAILED: GET /orders?size=1", "401", "invalid_token", "aud")
    has("subset", "FAILED: token for orders", "missing scopes [orders.write], has [orders.read]")
    // A response without scope gives a token without scopes, although the scopes are then those asked for.
    has("noscope", "FAILED: token for orders", "missing scopes [orders.read, orders.write], has []")
    has("silent-token", "FAILED: token for orders", "I/O error on POST request", "Request cancelled")
    check(ms("silent-token") in 5_000..12_000, "$v: a token endpoint that does not answer should hold the startup about 5 s, took ${ms("silent-token")} ms")
    has("api-down", "FAILED: GET /orders?size=1", "ResourceAccessException")
    has("api-silent", "FAILED: GET /orders?size=1", "I/O error on GET request", "Request cancelled")
    hasNot("api-silent", "OpenAPI")
    check(ms("api-silent") in 5_000..12_000, "$v: an API that does not answer should hold the startup about 5 s, took ${ms("api-silent")} ms")
    has("base-path", "FAILED: GET /orders?size=1", "404")
    has("renamed", "FAILED: GET /orders/{id} in the OpenAPI", "Order reads [total], which the API does not return")
    has("renamed", "FAILED: POST /orders in the OpenAPI", "NewOrder lacks the required [count]", "NewOrder sends [quantity], which the API does not know")
    has("moved", "OK: GET /orders/{id} in the OpenAPI")
    has("moved", "FAILED: POST /orders in the OpenAPI", "the API has no POST /orders")

    check(one("reader-invalid-body") == "400", "$v: an invalid body should get 400 without the write scope: ${one("reader-invalid-body")}")
    check(one("reader-valid-body") == "403", "$v: a valid body should get 403 without the write scope: ${one("reader-valid-body")}")
    check(one("writer-unknown-field") == "200", "$v: the API should accept a field it does not know: ${one("writer-unknown-field")}")
    check(one("reader-dry-run") == "403" && one("writer-dry-run-invalid") == "400", "$v: a dry run should get 403 without the write scope and 400 for a body the API refuses: ${one("reader-dry-run")}, ${one("writer-dry-run-invalid")}")
    check(one("writer-valid-body") == "200", "$v: a valid body should create an order with the write scope: ${one("writer-valid-body")}")
    // Nothing that the startup checks did, the dry runs included, stored an order: only the last write did.
    check(one("count-before-write") == "0" && one("count-after-write") == "1", "$v: the checks should store nothing: ${one("count-before-write")}, then ${one("count-after-write")}")
    check(one("default-token-client-waiting") == "true", "$v: the default token client should still wait after 30 s: ${one("default-token-client-waiting")}")
}

// ---------------------------------------------------------------- the texts of the skill

fun texts() {
    val text = flat(read(skillFile))
    for (part in listOf(
        "`[invalid_client]`: a wrong secret", "`[invalid_scope]`: Spring Authorization Server refuses a scope the client may not have",
        "`missing scopes [orders.write], has [orders.read]`", "`401` with `invalid_token` and the reason, such as the audience; `404`: a wrong base URL; `ResourceAccessException`: the API is down",
        "`the API has no POST /orders`", "`NewOrder lacks the required [count]`; `NewOrder sends [quantity], which the API does not know`: a Spring API drops it without an error",
        "`Order reads [total], which the API does not return`", "`403`; `400` for a body the API refuses", "`I/O error on POST request ... Request cancelled`",
        "so `{}` gets `400` even without the permission", "with a token endpoint that does not answer, it still waited after 30 seconds",
        "gives a token without scopes on Spring Boot 3.5 and 4.2", "because an unknown path also answers `404`", "they hold it about 5 seconds",
        "on Spring Boot 4.2.1 and 3.5.16",
    )) {
        check(part in text, "SKILL.md should say $part")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(skill).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    // The examples call hosts of the reserved .example domain, which do not exist.
    for (url in urls.filterNot { it.removePrefix("https://").substringBefore('/').endsWith(".example") }) {
        val status = try {
            send(url.substringBefore('#')).statusCode()
        } catch (e: IOException) {
            -1
        }
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().remove("JAVA_OPTS")
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*skipped=\"0\"[^>]*>.*").matches(report)

fun javap(jars: List<Path>, vararg args: String): String {
    val out = StringWriter()
    val writer = PrintWriter(out)
    ToolProvider.findFirst("javap").orElseThrow().run(writer, writer, "-cp", jars.joinToString(File.pathSeparator), *args)
    writer.flush()
    return out.toString()
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(central, path)
    val expected = read(download(central, "$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file))).equals(expected, ignoreCase = true)) {
        throw IOException("Wrong SHA-512 for $file")
    }
    val part = Files.createTempDirectory(cache, "unpack")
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
    if (Files.exists(home)) home.toFile().deleteRecursively()
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(repositoryUrl: String, path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(repositoryUrl + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-http-dry-run")
versions()
texts()
probes()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
