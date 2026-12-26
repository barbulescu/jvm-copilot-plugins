#!/usr/bin/env kotlin
/*
 * Checks the spring-webflux plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-webflux/VerifySpringWebFlux.main.kts
 *
 * It reads the Spring Boot POMs, JARs and configuration metadata for the starters, properties and classes that the skills
 * name, and the default worker count of Reactor Netty with javap. It builds Spring Boot applications with Maven and calls
 * them over HTTP: the examples of patterns.md on Spring Boot 3.5 and 4.2, a probe application for each pitfall and each
 * upgrade row, both web starters together, each step of the move to Spring MVC with virtual threads, and Kotlin
 * coroutines with and without kotlinx-coroutines-reactor. The Kotlin 1.9 of Spring Boot 3.5 does not run on JDK 25: that
 * build needs JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. It checks every link. It needs no Docker. Everything is cached in
 * $TMPDIR/verify-spring-webflux, with its own local Maven repository, so ~/.m2 stays as it is.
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

val code: Path = Path.of("plugins/spring-webflux/skills/spring-webflux-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val migrateFile: Path = Path.of("plugins/spring-webflux/skills/spring-webflux-migrate/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-webflux")
val repository: Path = cache.resolve("repository")

// Reactor Netty brings the native epoll transport for Linux x86-64 only. Elsewhere, its event loop threads are "nio".
val transport = if (System.getProperty("os.name") == "Linux" && System.getProperty("os.arch") in setOf("amd64", "x86_64")) "epoll" else "nio"
val threadNames = "Named `webflux-http-epoll-*` on Linux x86-64, where Reactor Netty brings the native epoll transport, and `webflux-http-nio-*` elsewhere, such as macOS or Linux on ARM"
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- documentation and JARs

fun bootArtifact(name: String, boot: String, type: String) = download("org/springframework/boot/$name/$boot/$name-$boot.$type")

fun metadata(name: String, boot: String): String =
    ZipFile(bootArtifact(name, boot, "jar").toFile()).use { zip -> String(zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).readAllBytes()) }

fun javap(jar: Path, vararg arguments: String): String =
    exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", jar.toString()) + arguments).output

/** The JSON object of one property in the configuration metadata, flattened. */
fun property(metadata: String, name: String): String? =
    Regex("\\{[^{}]*\"name\": ?\"${Regex.escape(name)}\"[^{}]*(\\{[^{}]*\\}[^{}]*)?\\}").find(metadata)?.value?.let(::flat)

fun sources() {
    val old = metadata("spring-boot-autoconfigure", boots.getValue("3.5"))
    val codec = property(old, "spring.codec.max-in-memory-size") ?: ""
    check("\"deprecated\": true" in codec && "\"replacement\": \"spring.http.codecs.max-in-memory-size\"" in codec, "Spring Boot 3.5 should deprecate spring.codec.max-in-memory-size for spring.http.codecs.max-in-memory-size: $codec")
    check(property(old, "spring.http.codecs.max-in-memory-size") != null && property(old, "spring.reactor.context-propagation") != null, "Spring Boot 3.5 should have spring.http.codecs.max-in-memory-size and spring.reactor.context-propagation")
    val boot4 = boots.getValue("4.2")
    val codecs = metadata("spring-boot-http-codec", boot4)
    check(property(codecs, "spring.http.codecs.max-in-memory-size") != null && "spring.codec." !in codecs, "Spring Boot 4.2 should have spring.http.codecs.max-in-memory-size and no spring.codec properties")
    check(property(metadata("spring-boot-reactor", boot4), "spring.reactor.context-propagation") != null, "Spring Boot 4.2 should have spring.reactor.context-propagation")
    check(bootArtifact("spring-boot-starter-webflux-test", boot4, "pom").exists(), "spring-boot-starter-webflux-test should exist")
    ZipFile(bootArtifact("spring-boot-webtestclient", boot4, "jar").toFile()).use { zip ->
        check(zip.getEntry("org/springframework/boot/webtestclient/autoconfigure/AutoConfigureWebTestClient.class") != null, "spring-boot-webtestclient should have AutoConfigureWebTestClient")
    }
    val reactor = Regex("<reactor-bom.version>([^<]+)<").find(read(bootArtifact("spring-boot-dependencies", boot4, "pom")))!!.groupValues[1]
    val netty = Regex("<artifactId>reactor-netty-core</artifactId>\\s*<version>([^<]+)<").find(read(download("io/projectreactor/reactor-bom/$reactor/reactor-bom-$reactor.pom")))!!.groupValues[1]
    val loop = javap(download("io/projectreactor/netty/reactor-netty-core/$netty/reactor-netty-core-$netty.jar"), "-c", "-p", "reactor.netty.resources.LoopResources")
    val init = loop.substringAfter("static {};")
    check(Regex("ldc.*String reactor.netty.ioWorkerCount[\\s\\S]*availableProcessors[\\s\\S]*iconst_4[\\s\\S]*Math.max").containsMatchIn(init.take(1500)), "Reactor Netty $netty should default ioWorkerCount to max(processors, 4)")
    check("`reactor.netty.ioWorkerCount` sets how many, at least 4 by default" in read(codeFile), "spring-webflux-code should name the default worker count")
}

// ---------------------------------------------------------------- shared Java code

val application = """
package com.acme.shop;

import io.micrometer.context.ContextRegistry;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    static {
        ContextRegistry.getInstance().registerThreadLocalAccessor("tenant", TENANT::get, TENANT::set, TENANT::remove);
    }
}
""".trimStart()

val plainApplication = "package com.acme.shop;\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ShopApplication {\n}\n"

val tenantFilter = """
package com.acme.shop;

import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

@Component
class TenantFilter implements WebFilter {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        exchange.getResponse().getHeaders().add("X-Web-Filter", "yes");
        return chain.filter(exchange).contextWrite(Context.of("tenant", "t1"));
    }
}
""".trimStart()

val probeController = """
package com.acme.shop;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/probes")
class ProbeController {
    static final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

    record PlaceOrder(@NotBlank String sku, @Min(1) int quantity) {
    }

    record Item(int n) {
    }

    static AtomicInteger counter(String name) {
        return calls.computeIfAbsent(name, key -> new AtomicInteger());
    }

    static String load(String name) {
        counter(name).incrementAndGet();
        return "loaded";
    }

    static Mono<String> save(String name) {
        return Mono.fromCallable(() -> {
            counter(name).incrementAndGet();
            return "saved";
        });
    }

    static String slowCall() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "slow";
    }

    @GetMapping("/thread")
    Mono<String> thread() {
        return Mono.just(Thread.currentThread().toString());
    }

    @GetMapping("/block")
    String block() {
        return Mono.just("x").delayElement(Duration.ofMillis(10)).block();
    }

    @GetMapping("/slow/blocking")
    Mono<String> blocking() {
        return Mono.just(slowCall());
    }

    @GetMapping("/slow/offloaded")
    Mono<String> offloaded() {
        return Mono.fromCallable(ProbeController::slowCall).subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping("/fast")
    Mono<String> fast() {
        return Mono.just("fast");
    }

    @GetMapping("/eager")
    Mono<String> eager() {
        return Mono.just("cached").switchIfEmpty(Mono.just(load("eager")));
    }

    @GetMapping("/lazy")
    Mono<String> lazy() {
        return Mono.just("cached").switchIfEmpty(Mono.fromCallable(() -> load("lazy")));
    }

    @PostMapping("/forgotten")
    Mono<String> forgotten() {
        save("forgotten");
        return Mono.just("ok");
    }

    @PostMapping("/returned")
    Mono<String> returned() {
        return save("returned").thenReturn("ok");
    }

    @PostMapping("/fire")
    Mono<String> fire() {
        Mono.delay(Duration.ofMillis(300)).doOnNext(tick -> counter("fire").incrementAndGet()).then(Mono.error(new IllegalStateException("lost in subscribe"))).subscribe();
        return Mono.just("calls=" + counter("fire").get());
    }

    @GetMapping("/calls/{name}")
    String calls(@PathVariable String name) {
        return String.valueOf(counter(name).get());
    }

    @GetMapping("/empty")
    Mono<String> empty() {
        return Mono.empty();
    }

    @GetMapping("/flux")
    Flux<Item> flux() {
        return Flux.range(1, 3).map(Item::new);
    }

    @GetMapping("/endless")
    Flux<Item> endless() {
        return Flux.concat(Flux.just(new Item(1)), Flux.never());
    }

    @PostMapping("/echo")
    Mono<Integer> echo(@RequestBody Mono<String> body) {
        return body.map(String::length);
    }

    @PostMapping("/orders")
    Mono<PlaceOrder> place(@Valid @RequestBody PlaceOrder request) {
        return Mono.just(request);
    }

    @PostMapping("/unchecked")
    Mono<PlaceOrder> unchecked(@RequestBody PlaceOrder request) {
        return Mono.just(request);
    }

    @GetMapping("/tenant")
    Mono<String> tenant() {
        return Mono.delay(Duration.ofMillis(10)).map(tick -> String.valueOf(ShopApplication.TENANT.get()));
    }
}
""".trimStart()

/** The base class of each probe test: it prints PROBE class.name: status content-type location filter body. */
val probes = """
package com.acme.shop;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;

abstract class Probes {
    @Value("${'$'}{local.server.port}")
    int port;

    void print(String probe, String result) {
        System.out.println("PROBE " + getClass().getSimpleName() + "." + probe + ": " + result);
    }

    HttpRequest.Builder at(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    HttpRequest.Builder json(String path, String body) {
        return at(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    HttpRequest.Builder text(String path, String body) {
        return at(path).header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    HttpRequest.Builder post(String path) {
        return at(path).POST(HttpRequest.BodyPublishers.noBody());
    }

    String send(HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + " " + response.headers().firstValue("Content-Type").orElse("-") + " " + response.headers().firstValue("Location").orElse("-") + " " + response.headers().firstValue("X-Web-Filter").orElse("-") + " " + response.body().replace('\n', '|');
    }

    void probe(String probe, HttpRequest.Builder request) throws Exception {
        print(probe, send(request));
    }

    /** The first line of a response that may never end, or timeout. */
    void first(String probe, HttpRequest.Builder request) throws Exception {
        try {
            HttpResponse<Stream<String>> response = HttpClient.newHttpClient().sendAsync(request.build(), HttpResponse.BodyHandlers.ofLines()).get(3, TimeUnit.SECONDS);
            String line = CompletableFuture.supplyAsync(() -> response.body().findFirst().orElse("-")).get(3, TimeUnit.SECONDS);
            print(probe, response.statusCode() + " " + line);
        } catch (TimeoutException e) {
            print(probe, "timeout");
        }
    }

    /** The milliseconds that a fast request takes while a slow one runs. */
    void fastWhile(String probe, String slowPath) throws Exception {
        CompletableFuture<HttpResponse<String>> slow = HttpClient.newHttpClient().sendAsync(at(slowPath).build(), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(200);
        long start = System.nanoTime();
        send(at("/probes/fast"));
        print(probe, String.valueOf((System.nanoTime() - start) / 1_000_000));
        slow.join();
    }
}
""".trimStart()

fun test(name: String, properties: String, body: String, webEnvironment: String = "RANDOM_PORT") = """
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.$webEnvironment, properties = {$properties})
class $name extends Probes {
    @Test
    void probes() throws Exception {
${body.trimEnd()}
    }
}
""".trimStart()

/** Each test class runs in its own JVM with one event loop thread: the Reactor hooks of one do not reach the next. */
val surefire = """
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <forkCount>1</forkCount>
    <reuseForks>false</reuseForks>
    <systemPropertyVariables><reactor.netty.ioWorkerCount>1</reactor.netty.ioWorkerCount></systemPropertyVariables>
  </configuration>
</plugin>"""

fun bootPom(line: String, dependencies: String, javaVersion: Int = 25, plugins: String = surefire) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>$javaVersion</java.version></properties>
  <dependencies>
$dependencies
  </dependencies>
  <build><plugins>$plugins</plugins></build>
</project>
""".trimStart()

fun dependency(group: String, artifact: String, scope: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (scope != null) "<scope>$scope</scope>" else ""}</dependency>"

fun boot(artifact: String, scope: String? = null) = dependency("org.springframework.boot", artifact, scope)

fun mvcStarter(line: String) = if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web"

val immediate = "src/main/resources/application.properties" to "server.shutdown=immediate\n"

fun probeResults(result: Result): Map<String, String> =
    Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

// ---------------------------------------------------------------- the probe application

fun probeApp(line: String) {
    val token = "Boot $line"
    val calls = """
        probe("thread", at("/probes/thread"));
        probe("block", at("/probes/block"));
        fastWhile("fastWhileBlocking", "/probes/slow/blocking");
        fastWhile("fastWhileOffloaded", "/probes/slow/offloaded");
        probe("eager", at("/probes/eager"));
        probe("lazy", at("/probes/lazy"));
        probe("forgotten", post("/probes/forgotten"));
        probe("returned", post("/probes/returned"));
        probe("fire", post("/probes/fire"));
        Thread.sleep(600);
        for (String name : new String[] {"eager", "lazy", "forgotten", "returned", "fire"}) {
            probe("calls." + name, at("/probes/calls/" + name));
        }
        probe("empty", at("/probes/empty"));
        probe("flux", at("/probes/flux"));
        probe("ndjson", at("/probes/flux").header("Accept", "application/x-ndjson"));
        probe("sse", at("/probes/flux").header("Accept", "text/event-stream"));
        first("endlessJson", at("/probes/endless"));
        first("endlessNdjson", at("/probes/endless").header("Accept", "application/x-ndjson"));
        probe("small", text("/probes/echo", "x".repeat(200 * 1024)));
        probe("large", text("/probes/echo", "x".repeat(300 * 1024)));
        probe("invalid", json("/probes/orders", "{\"sku\":\"A1\",\"quantity\":0}"));
        probe("unchecked", json("/probes/unchecked", "{\"sku\":\"\",\"quantity\":0}"));
        probe("nullprimitive", json("/probes/unchecked", "{\"sku\":\"A1\",\"quantity\":null}"));
        probe("tenant", at("/probes/tenant"));
"""
    val limits = """
        probe("tenant", at("/probes/tenant"));
        probe("large", text("/probes/echo", "x".repeat(300 * 1024)));
"""
    val files = mapOf(
        "pom.xml" to bootPom(line, listOf(boot("spring-boot-starter-webflux"), boot("spring-boot-starter-validation"), dependency("io.micrometer", "context-propagation"), boot("spring-boot-starter-test", "test")).joinToString("\n")),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/TenantFilter.java" to tenantFilter,
        "src/main/java/com/acme/shop/ProbeController.java" to probeController,
        "src/test/java/com/acme/shop/Probes.java" to probes,
        "src/test/java/com/acme/shop/DefaultsTest.java" to test("DefaultsTest", "", calls),
        "src/test/java/com/acme/shop/TunedTest.java" to test("TunedTest", "\"spring.reactor.context-propagation=auto\", \"spring.http.codecs.max-in-memory-size=1MB\"", limits),
        "src/test/java/com/acme/shop/OldCodecTest.java" to test("OldCodecTest", "\"spring.codec.max-in-memory-size=1MB\"", limits),
        immediate,
    )
    val run = exec(project("probe-$line", files), mvn("test"))
    val all = probeResults(run)
    val p = all.filterKeys { it.startsWith("DefaultsTest.") }.mapKeys { it.key.removePrefix("DefaultsTest.") }
    check(run.exit == 0 && all.size == 30, "Spring Boot $line: the probe application should run: ${all.size} probes ${run.tail()}")
    val pitfalls = read(pitfallsFile)
    val skill = read(codeFile)

    check(Regex("^200 text/plain;charset=UTF-8 - yes Thread\\[#\\d+,webflux-http-$transport-\\d+,5,main]$").matches(p["thread"] ?: "") && threadNames in skill, "Spring Boot $line: handlers should run on webflux-http-$transport threads: ${p["thread"]}")
    val nettyPoms = Files.list(repository.resolve("io/projectreactor/netty/reactor-netty-core")).use { it.toList() }
        .flatMap { dir -> Files.list(dir).use { files -> files.filter { it.toString().endsWith(".pom") }.toList() } }
    val transports = nettyPoms.flatMap { pom ->
        Regex("<artifactId>netty-transport-native-(\\w+)</artifactId>\\s*<version>[^<]*</version>\\s*<classifier>([^<]+)</classifier>").findAll(read(pom)).map { it.groupValues[1] + ":" + it.groupValues[2] }
    }.toSet()
    check(nettyPoms.isNotEmpty() && transports == setOf("epoll:linux-x86_64"), "Spring Boot $line: Reactor Netty should bring a native transport only for Linux x86-64: $transports")
    check("Netty started on port" in run.output && "Tomcat started" !in run.output, "Spring Boot $line: the WebFlux starter should start Netty")
    val blocking = p["fastWhileBlocking"]?.toIntOrNull() ?: -1
    val offloaded = p["fastWhileOffloaded"]?.toIntOrNull() ?: -1
    check(blocking in 600..1000 && offloaded in 0..300, "Spring Boot $line: with one worker, a fast request should wait about 0.8 s behind a blocking call and not behind an offloaded one: $blocking ms, $offloaded ms")
    testedOn("| A blocking call in a handler, such as JDBC, `RestTemplate` or `Thread.sleep` |", token)
    val blockMessage = Regex("block\\(\\)/blockFirst\\(\\)/blockLast\\(\\) are blocking, which is not supported in thread webflux-http-$transport-\\d+").find(run.output)?.value
    check(p["block"]?.startsWith("500 ") == true && blockMessage != null && "`block()/blockFirst()/blockLast() are blocking, which is not supported in thread webflux-http-nio-2`, or `webflux-http-epoll-2` on Linux x86-64" in pitfalls, "Spring Boot $line: block() should answer 500 with the message of pitfalls.md: ${p["block"]}, $blockMessage")
    testedOn("| `block()` in a handler |", token)
    check(p["forgotten"]?.endsWith(" ok") == true && p["calls.forgotten"]?.endsWith(" 0") == true && p["calls.returned"]?.endsWith(" 1") == true, "Spring Boot $line: a Mono that is not returned should never run: ${p["calls.forgotten"]}, ${p["calls.returned"]}")
    check("`return save(order).thenReturn(\"ok\");`" in pitfalls, "pitfalls.md should show the returned Mono as the probe has it")
    testedOn("| A `Mono` that the handler creates but does not return, such as `save(order); return Mono.just(\"ok\");` |", token)
    check(p["fire"]?.endsWith(" calls=0") == true && p["calls.fire"]?.endsWith(" 1") == true && "ErrorCallbackNotImplemented: java.lang.IllegalStateException: lost in subscribe" in run.output, "Spring Boot $line: subscribe() should answer before the work and log ErrorCallbackNotImplemented: ${p["fire"]}, ${p["calls.fire"]}")
    testedOn("| `subscribe()` inside a handler |", token)
    check(p["eager"]?.endsWith(" cached") == true && p["calls.eager"]?.endsWith(" 1") == true && p["calls.lazy"]?.endsWith(" 0") == true, "Spring Boot $line: Mono.just(load()) should call load() although the value is there: ${p["calls.eager"]}, ${p["calls.lazy"]}")
    testedOn("| `Mono.just(load())` as the fallback of `switchIfEmpty` |", token)
    check(p["empty"] == "200 - - yes", "Spring Boot $line: an empty Mono should answer 200 with an empty body: ${p["empty"]}")
    testedOn("| A handler that returns an empty `Mono` |", token)
    check(p["unchecked"]?.endsWith(" {\"sku\":\"\",\"quantity\":0}") == true && p["unchecked"]?.startsWith("200 ") == true, "Spring Boot $line: a body without @Valid should be accepted: ${p["unchecked"]}")
    testedOn("| `@RequestBody` without `@Valid` |", token)
    check(p["invalid"]?.startsWith("400 application/json") == true && "quantity" !in p["invalid"]!!, "Spring Boot $line: validation errors should come without the field names: ${p["invalid"]}")
    testedOn("| Validation errors with the defaults |", token)
    val tuned = all["TunedTest.large"] ?: ""
    check(p["small"]?.endsWith(" 204800") == true && p["large"]?.startsWith("413 ") == true && tuned.endsWith(" 307200"), "Spring Boot $line: 256 KB should be the limit, and spring.http.codecs.max-in-memory-size should raise it: ${p["small"]}, ${p["large"]}, $tuned")
    testedOn("| A request body over 256 KB |", token)
    check(p["flux"]?.endsWith("application/json - yes [{\"n\":1},{\"n\":2},{\"n\":3}]") == true && p["ndjson"]?.endsWith("application/x-ndjson - yes {\"n\":1}|{\"n\":2}|{\"n\":3}|") == true, "Spring Boot $line: a Flux should be one array as JSON and one line each as NDJSON: ${p["flux"]}, ${p["ndjson"]}")
    check(p["endlessJson"] == "timeout" && p["endlessNdjson"] == "200 {\"n\":1}", "Spring Boot $line: a Flux that does not end should never answer as JSON and answer at once as NDJSON: ${p["endlessJson"]}, ${p["endlessNdjson"]}")
    testedOn("| A `Flux` sent as `application/json` |", token)
    check(p["tenant"]?.endsWith(" null") == true && all["TunedTest.tenant"]?.endsWith(" t1") == true, "Spring Boot $line: the ThreadLocal should be null without context propagation and t1 with it: ${p["tenant"]}, ${all["TunedTest.tenant"]}")
    testedOn("| A `ThreadLocal` or the MDC read after an operator that switches threads |", token)

    val migrate = read(migrateFile)
    val old = all["OldCodecTest.large"] ?: ""
    val sse = p["sse"]?.substringAfter(" yes ") ?: ""
    if (line == "3.5") {
        check(old.endsWith(" 307200"), "Spring Boot 3.5 should still read spring.codec.max-in-memory-size: $old")
        check(sse == "data:{\"n\":1}||data:{\"n\":2}||data:{\"n\":3}||", "Spring Boot 3.5: events should have no space after data: $sse")
        check("\"error\":\"Payload Too Large\"" in (p["large"] ?: ""), "Spring Boot 3.5: a 413 should say Payload Too Large: ${p["large"]}")
        check(p["nullprimitive"]?.startsWith("200 ") == true, "Spring Boot 3.5: null for an int should be accepted: ${p["nullprimitive"]}")
    } else {
        check(old.startsWith("413 "), "Spring Boot 4.2 should ignore spring.codec.max-in-memory-size: $old")
        check(sse == "data: {\"n\":1}||data: {\"n\":2}||data: {\"n\":3}||", "Spring Boot 4.2: events should have a space after data: $sse")
        check("\"error\":\"Content Too Large\"" in (p["large"] ?: ""), "Spring Boot 4.2: a 413 should say Content Too Large: ${p["large"]}")
        check(p["nullprimitive"]?.startsWith("400 ") == true, "Spring Boot 4.2: null for an int should answer 400: ${p["nullprimitive"]}")
    }
    check("| Server-sent events | `data:{\"n\":1}` | `data: {\"n\":1}` |" in migrate && "| `error` of a 413 | `Payload Too Large` | `Content Too Large` |" in migrate, "spring-webflux-migrate should show the events and the 413 as the probes see them")
}

// ---------------------------------------------------------------- the examples

val orders = mapOf(
    "src/main/java/com/acme/shop/Order.java" to "package com.acme.shop;\n\npublic record Order(long id, String sku, int quantity) {\n}\n",
    "src/main/java/com/acme/shop/Orders.java" to "package com.acme.shop;\n\nimport reactor.core.publisher.Flux;\nimport reactor.core.publisher.Mono;\n\npublic interface Orders {\n    Mono<Order> find(long id);\n\n    Flux<Order> latest(int size);\n\n    Mono<Order> place(String sku, int quantity);\n}\n",
    "src/main/java/com/acme/shop/InMemoryOrders.java" to "package com.acme.shop;\n\nimport org.springframework.stereotype.Service;\nimport reactor.core.publisher.Flux;\nimport reactor.core.publisher.Mono;\n\n@Service\nclass InMemoryOrders implements Orders {\n    public Mono<Order> find(long id) {\n        return id == 1 ? Mono.just(new Order(1, \"A1\", 2)) : Mono.empty();\n    }\n\n    public Flux<Order> latest(int size) {\n        return Flux.just(new Order(1, \"A1\", 2), new Order(2, \"B2\", 1));\n    }\n\n    public Mono<Order> place(String sku, int quantity) {\n        return Mono.just(new Order(7, sku, quantity));\n    }\n}\n",
    "src/main/java/com/acme/shop/LegacyPrices.java" to "package com.acme.shop;\n\nimport java.math.BigDecimal;\n\npublic interface LegacyPrices {\n    BigDecimal price(String sku);\n}\n",
    "src/main/java/com/acme/shop/BlockingPrices.java" to "package com.acme.shop;\n\nimport java.math.BigDecimal;\nimport org.springframework.stereotype.Service;\n\n@Service\nclass BlockingPrices implements LegacyPrices {\n    public BigDecimal price(String sku) {\n        return new BigDecimal(Thread.currentThread().getName().startsWith(\"boundedElastic-\") ? \"4.60\" : \"-1\");\n    }\n}\n",
)

fun examples(line: String) {
    val md = read(patternsFile)
    var dependencies = code(md, "<!-- webflux: boot 4 -->", "xml")
    var test = code(md, "// webflux: test", "java")
    if (line == "3.5") {
        dependencies = dependencies.replace("spring-boot-starter-webflux-test", "spring-boot-starter-test")
        test = test.replace("org.springframework.boot.webflux.test.autoconfigure.WebFluxTest", "org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest")
        check("On Spring Boot 3.5 the test starter is `spring-boot-starter-test`." in md, "patterns.md should name the test starter of 3.5")
        check("On Spring Boot 3.5, `WebFluxTest` is in `org.springframework.boot.test.autoconfigure.web.reactive`." in flat(md), "patterns.md should name the package of WebFluxTest on 3.5")
        check("| `@WebFluxTest` | `org.springframework.boot.test.autoconfigure.web.reactive` | `org.springframework.boot.webflux.test.autoconfigure` |" in read(migrateFile), "spring-webflux-migrate should name both packages of WebFluxTest")
    }
    val calls = """
        probe("created", json("/orders", "{\"sku\":\"A1\",\"quantity\":2}"));
        probe("invalid", json("/orders", "{\"sku\":\"A1\",\"quantity\":0}"));
        probe("missing", at("/orders/9"));
        probe("found", at("/orders/1"));
        probe("stream", at("/orders"));
        probe("price", at("/orders/price/A1"));
"""
    val files = orders + mapOf(
        "pom.xml" to bootPom(line, dependencies),
        "src/main/java/com/acme/shop/ShopApplication.java" to plainApplication,
        "src/main/java/com/acme/shop/OrderController.java" to code(md, "// webflux: controller", "java"),
        "src/main/java/com/acme/shop/OrderNotFound.java" to code(md, "// webflux: not found", "java"),
        "src/main/java/com/acme/shop/ApiErrors.java" to code(md, "// webflux: errors", "java"),
        "src/main/resources/application.properties" to "server.shutdown=immediate\n" + code(md, "# webflux: context propagation", "properties"),
        "src/test/java/com/acme/shop/OrderControllerTest.java" to test,
        "src/test/java/com/acme/shop/Probes.java" to probes,
        "src/test/java/com/acme/shop/HttpTest.java" to test("HttpTest", "", calls),
    )
    val run = exec(project("examples-$line", files), mvn("test"))
    val p = probeResults(run).mapKeys { it.key.removePrefix("HttpTest.") }
    check(run.exit == 0 && Regex("Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: [0-9.]+ s -- in com.acme.shop.OrderControllerTest").containsMatchIn(run.output), "Spring Boot $line: the test of patterns.md should pass: ${run.tail()}")
    check(Regex("^201 application/json http://localhost:\\d+/orders/7 - \\{\"id\":7,\"sku\":\"A1\",\"quantity\":2\\}$").matches(p["created"] ?: ""), "Spring Boot $line: a creation should answer 201 with Location: ${p["created"]}")
    val errors = "\"errors\":[{\"field\":\"quantity\",\"message\":\"must be greater than or equal to 1\"}]"
    check(p["invalid"]?.startsWith("400 application/problem+json") == true && errors in p["invalid"]!! && "`$errors`" in flat(md), "Spring Boot $line: the invalid order should list the field: ${p["invalid"]}")
    check(p["missing"]?.startsWith("404 application/problem+json") == true && "\"detail\":\"Order 9 does not exist\"" in p["missing"]!!, "Spring Boot $line: the missing order should answer 404: ${p["missing"]}")
    check(p["found"]?.endsWith(" {\"id\":1,\"sku\":\"A1\",\"quantity\":2}") == true, "Spring Boot $line: order 1 should be found: ${p["found"]}")
    check(p["stream"] == "200 application/x-ndjson - - {\"id\":1,\"sku\":\"A1\",\"quantity\":2}|{\"id\":2,\"sku\":\"B2\",\"quantity\":1}|", "Spring Boot $line: the latest orders should stream as NDJSON: ${p["stream"]}")
    check(p["price"]?.endsWith(" 4.60") == true, "Spring Boot $line: the blocking client should run on boundedElastic: ${p["price"]}")
}

// ---------------------------------------------------------------- both starters and the move to Spring MVC

val reactiveHandlers = """
package com.acme.shop;

import java.time.Duration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
class ItemController {
    record Item(String name) {
    }

    @GetMapping("/items/1")
    Mono<Item> one() {
        return Mono.just(new Item("tea"));
    }

    @GetMapping("/items")
    Flux<Item> all() {
        return Flux.concat(Flux.just(new Item("tea")), Flux.never());
    }

    @PostMapping("/items")
    Mono<Item> add(@RequestBody Mono<Item> item) {
        return item;
    }

    @GetMapping("/thread")
    Mono<String> thread() {
        return Mono.fromSupplier(() -> Thread.currentThread().toString());
    }

    @GetMapping("/later")
    Mono<String> later() {
        return Mono.delay(Duration.ofMillis(10)).map(tick -> "later");
    }
}
""".trimStart()

val bothCalls = """
        probe("thread", at("/thread"));
        probe("one", at("/items/1"));
        probe("later", at("/later"));
        first("stream", at("/items").header("Accept", "application/x-ndjson"));
        probe("add", json("/items", "{\"name\":\"tea\"}"));
"""

fun both(line: String) {
    val token = "Boot $line"
    val files = mapOf(
        "pom.xml" to bootPom(line, listOf(boot(mvcStarter(line)), boot("spring-boot-starter-webflux"), dependency("io.micrometer", "context-propagation"), boot("spring-boot-starter-test", "test")).joinToString("\n")),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/TenantFilter.java" to tenantFilter,
        "src/main/java/com/acme/shop/ItemController.java" to reactiveHandlers,
        "src/test/java/com/acme/shop/Probes.java" to probes,
        "src/test/java/com/acme/shop/BothTest.java" to test("BothTest", "", bothCalls),
        "src/test/java/com/acme/shop/VirtualTest.java" to test("VirtualTest", "\"spring.threads.virtual.enabled=true\"", bothCalls),
        "src/test/java/com/acme/shop/ReactiveTest.java" to test("ReactiveTest", "\"spring.main.web-application-type=reactive\"", bothCalls),
        immediate,
    )
    val run = exec(project("both-$line", files), mvn("test"))
    val p = probeResults(run)
    check(Regex("^200 text/plain;charset=UTF-8 - - Thread\\[#\\d+,http-nio-auto-\\d+-exec-\\d+,5,main]$").matches(p["BothTest.thread"] ?: ""), "Spring Boot $line with both starters: handlers should run on Tomcat threads without the WebFilter: ${p["BothTest.thread"]}")
    check(p["BothTest.one"] == "200 application/json - - {\"name\":\"tea\"}" && p["BothTest.later"]?.endsWith(" later") == true, "Spring Boot $line with both starters: Mono handlers should answer: ${p["BothTest.one"]}, ${p["BothTest.later"]}")
    check(p["ReactiveTest.one"]?.endsWith(" yes {\"name\":\"tea\"}") == true, "Spring Boot $line: web-application-type=reactive should run WebFlux with its WebFilter: ${p["ReactiveTest.one"]}")
    testedOn("| Both the Spring MVC and the WebFlux starter, for example to get `WebClient` |", token)
    check(p["BothTest.stream"] == "200 {\"name\":\"tea\"}", "Spring Boot $line: Spring MVC should stream a Flux as NDJSON: ${p["BothTest.stream"]}")
    val virtual = p["VirtualTest.thread"] ?: ""
    check(Regex("^200 text/plain;charset=UTF-8 - - VirtualThread\\[#\\d+,tomcat-handler-\\d+]/runnable@ForkJoinPool-\\d+-worker-\\d+$").matches(virtual), "Spring Boot $line: handlers should run on virtual threads: $virtual")
    check(Regex("Handlers run on `VirtualThread\\[#\\d+,tomcat-handler-\\d+]`").containsMatchIn(read(migrateFile)), "spring-webflux-migrate should show the name of a virtual handler thread")
    val typeError = "Type definition error: [simple type, class reactor.core.publisher.Mono]"
    check(p["BothTest.add"]?.startsWith("500 ") == true && typeError in run.output && "`$typeError`" in read(migrateFile), "Spring Boot $line: @RequestBody Mono should fail on Spring MVC: ${p["BothTest.add"]}")
}

fun migrate(line: String) {
    val skill = read(migrateFile)
    var test = code(skill, "// migrate: test", "java")
    var dependencies = code(skill, "<!-- migrate: test dependencies -->", "xml")
    if (line == "3.5") {
        test = test.replace("org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc", "org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc")
            .replace("import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;\n", "").replace("@AutoConfigureWebTestClient\n", "")
        dependencies = dependencies.replace("spring-boot-starter-webmvc-test", "spring-boot-starter-test").replace(Regex("<dependency>\\s*<groupId>org.springframework.boot</groupId>\\s*<artifactId>spring-boot-webtestclient</artifactId>\\s*<scope>test</scope>\\s*</dependency>\\s*"), "")
    }
    val main = listOf(boot(mvcStarter(line)), dependency("io.projectreactor", "reactor-core")).joinToString("\n")
    val files = mapOf(
        "pom.xml" to bootPom(line, "$main\n$dependencies"),
        "src/main/java/com/acme/shop/ShopApplication.java" to plainApplication,
        "src/main/java/com/acme/shop/ItemController.java" to reactiveHandlers,
        "src/test/java/com/acme/shop/ItemsTest.java" to test,
    )
    val run = exec(project("migrate-$line", files), mvn("test"))
    check(run.exit == 0 && "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0" in run.output, "Spring Boot $line: the WebTestClient test should run over MockMvc: ${run.tail()}")
    if (line == "4.2") {
        val without = exec(project("migrate-4.2-without", files + ("src/test/java/com/acme/shop/ItemsTest.java" to test.replace("@AutoConfigureWebTestClient\n", ""))), mvn("test"))
        val message = "No qualifying bean of type 'org.springframework.test.web.reactive.server.WebTestClient'"
        check(without.exit != 0 && message in without.output && "`$message`" in skill, "Spring Boot 4.2: without @AutoConfigureWebTestClient there should be no WebTestClient: ${without.tail()}")
    }
}

// ---------------------------------------------------------------- Kotlin

fun kotlin(line: String, jdk: String) {
    val md = read(patternsFile)
    val controller = code(md, "// webflux: kotlin controller", "kotlin")
    val modules = code(md, "<!-- webflux: kotlin -->", "xml").let { if (line == "3.5") it.replace("tools.jackson.module", "com.fasterxml.jackson.module") else it }
    val plugin = """
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
  <executions><execution><id>compile</id><phase>compile</phase><goals><goal>compile</goal></goals><configuration><sourceDirs><sourceDir>src/main/kotlin</sourceDir></sourceDirs></configuration></execution></executions>
  <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
</plugin>"""
    val calls = """
        probe("one", at("/products/1"));
        probe("missing", at("/products/404"));
        probe("all", at("/products"));
"""
    val web = listOf(boot("spring-boot-starter-webflux"), dependency("org.jetbrains.kotlinx", "kotlinx-coroutines-core"), boot("spring-boot-starter-test", "test")).joinToString("\n")
    val files = mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to "package com.acme.shop\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication\n\n@SpringBootApplication\nclass ShopApplication\n",
        "src/main/kotlin/com/acme/shop/ProductController.kt" to controller,
        "src/test/java/com/acme/shop/Probes.java" to probes,
        "src/test/java/com/acme/shop/KotlinTest.java" to test("KotlinTest", "", calls),
        immediate,
    )
    val javaVersion = if (line == "4.2") 25 else 21
    val with = exec(project("kotlin-$line", files + ("pom.xml" to bootPom(line, "$web\n$modules", javaVersion, surefire + plugin))), mvn("test"), jdk)
    val p = probeResults(with)
    check(p["KotlinTest.one"] == "200 application/json - - {\"id\":1,\"name\":\"tea\"}" && p["KotlinTest.missing"]?.startsWith("404 ") == true, "Spring Boot $line: the suspend handler should answer: ${p["KotlinTest.one"]}, ${p["KotlinTest.missing"]} ${with.tail()}")
    check(p["KotlinTest.all"] == "200 application/x-ndjson - - {\"id\":1,\"name\":\"tea\"}|{\"id\":2,\"name\":\"tea\"}|{\"id\":3,\"name\":\"tea\"}|", "Spring Boot $line: the Flow should stream as NDJSON: ${p["KotlinTest.all"]}")
    val reactorModule = Regex("<dependency>\\s*<groupId>org.jetbrains.kotlinx</groupId>\\s*<artifactId>kotlinx-coroutines-reactor</artifactId>\\s*</dependency>\\s*")
    val without = exec(project("kotlin-$line-without", files + ("pom.xml" to bootPom(line, "$web\n${modules.replace(reactorModule, "")}", javaVersion, surefire + plugin))), mvn("test"), jdk)
    val q = probeResults(without)
    val message = "NoClassDefFoundError: kotlinx/coroutines/reactor/MonoKt"
    check(q["KotlinTest.one"]?.startsWith("500 ") == true && message in without.output && "`$message`" in read(pitfallsFile), "Spring Boot $line without kotlinx-coroutines-reactor: suspend should answer 500 with $message: ${q["KotlinTest.one"]}")
    check(q["KotlinTest.all"] == "200 application/x-ndjson - - {}" || q["KotlinTest.all"]?.endsWith(" {}") == true, "Spring Boot $line without kotlinx-coroutines-reactor: a Flow should answer {}: ${q["KotlinTest.all"]}")
    testedOn("| Kotlin `suspend` handlers without `kotlinx-coroutines-reactor` |", "Boot $line")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-webflux")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "example.com" in it }?.let { urls += it } }
    for (url in urls) {
        val response = send(url.substringBefore('#'))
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
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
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

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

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
work = Files.createTempDirectory("verify-spring-webflux")
sources()
for (line in listOf("3.5", "4.2")) {
    probeApp(line)
    examples(line)
    both(line)
    migrate(line)
}
kotlin("4.2", System.getProperty("java.home"))
val jdk21 = jdk(21)
if (jdk21 == null) {
    problems += "No JDK 21 in JAVA_HOME_21_X64 or ~/.sdkman: Kotlin on Spring Boot 3.5 needs it"
} else {
    kotlin("3.5", jdk21)
}
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
