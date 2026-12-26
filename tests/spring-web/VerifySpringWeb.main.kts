#!/usr/bin/env kotlin
/*
 * Checks the spring-web plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-web/VerifySpringWeb.main.kts
 *
 * It reads the Spring Boot POMs, JARs and documentation for the starters, properties and classes that the skills name.
 * It builds Spring Boot applications with Maven and calls them over HTTP with Tomcat: the examples of patterns.md on
 * Spring Boot 3.5 and 4.2, a probe application for each pitfall and each upgrade row on 3.5 and 4.2, and the rows for 2.7
 * on 2.7, Kotlin with and without jackson-module-kotlin, and builds without -parameters. Spring Boot 2.7 and the Kotlin
 * 1.9 of Spring Boot 3.5 do not run on JDK 25: those builds need JDK 21 in JAVA_HOME_21_X64 or in ~/.sdkman. It checks
 * every link. It needs no Docker. Everything is cached in $TMPDIR/verify-spring-web, with its own local Maven repository,
 * so ~/.m2 stays as it is.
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

val code: Path = Path.of("plugins/spring-web/skills/spring-web-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = Path.of("plugins/spring-web/skills/spring-web-upgrade/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-web")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("2.7" to "2.7.18", "3.5" to "3.5.16", "4.2" to "4.2.1")
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- documentation and JARs

fun bootArtifact(name: String, boot: String, type: String) = download("org/springframework/boot/$name/$boot/$name-$boot.$type")

fun metadata(name: String, boot: String): String =
    ZipFile(bootArtifact(name, boot, "jar").toFile()).use { zip -> String(zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).readAllBytes()) }

fun javap(jar: Path, type: String): String =
    exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", jar.toString(), type)).output

fun sources() {
    val boot4 = boots.getValue("4.2")
    check("deprecated in favor of spring-boot-starter-webmvc" in read(bootArtifact("spring-boot-starter-web", boot4, "pom")), "spring-boot-starter-web should be deprecated in favor of spring-boot-starter-webmvc")
    check(bootArtifact("spring-boot-starter-webmvc-test", boot4, "pom").exists(), "spring-boot-starter-webmvc-test should exist")
    val mvc = metadata("spring-boot-webmvc", boot4)
    for (property in listOf("spring.mvc.apiversion.use.header", "spring.mvc.apiversion.use.query-parameter", "spring.mvc.apiversion.use.path-segment", "spring.mvc.apiversion.use.media-type-parameter", "spring.mvc.apiversion.default", "spring.mvc.apiversion.supported", "spring.mvc.problemdetails.enabled")) {
        check("\"$property\"" in mvc, "Spring Boot 4.2 should have $property")
    }
    check("\"spring.jackson.use-jackson2-defaults\"" in metadata("spring-boot-jackson", boot4), "Spring Boot 4.2 should have spring.jackson.use-jackson2-defaults")
    val old = javap(download("org/springframework/spring-web/6.2.19/spring-web-6.2.19.jar"), "org.springframework.http.HttpHeaders")
    val new = javap(download("org/springframework/spring-web/7.1.1/spring-web-7.1.1.jar"), "org.springframework.http.HttpHeaders")
    check("implements org.springframework.util.MultiValueMap" in old && "MultiValueMap<java.lang.String, java.lang.String>," !in new.lines()[1] && " keySet()" !in new && " headerNames()" in new && " asMultiValueMap()" in new, "HttpHeaders should stop being a MultiValueMap in Spring Framework 7, with headerNames() and asMultiValueMap()")
    check(read(download("org/springframework/boot/spring-boot-dependencies/3.5.16/spring-boot-dependencies-3.5.16.pom")).contains("<spring-framework.version>6.2.19</spring-framework.version>"), "Spring Boot 3.5.16 should have Spring Framework 6.2.19")
    check("Configures any JavaCompile tasks to use the -parameters compiler argument." in flat(get("https://docs.spring.io/spring-boot/gradle-plugin/reacting.html").replace(Regex("<[^>]*>"), "")), "The Gradle plugin documentation should say that it sets -parameters")
    check("Compilation with -parameters." in flat(get("https://docs.spring.io/spring-boot/maven-plugin/using.html").replace(Regex("<[^>]*>"), "")), "The Maven plugin documentation should say that the parent sets -parameters")
    check("UrlHandlerFilter" in get("https://docs.spring.io/spring-framework/reference/web/webmvc/filters.html"), "The filter documentation should describe UrlHandlerFilter")
}

// ---------------------------------------------------------------- the probe application

val probeController = """
package com.acme.shop;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/orders")
class ProbeController {
    record PlaceOrder(@NotBlank String sku, @Min(1) int quantity) {
    }

    @GetMapping("/{id}")
    PlaceOrder get(@PathVariable long id) {
        return id == 404 ? null : new PlaceOrder("A1", 2);
    }

    @PostMapping
    PlaceOrder place(@Valid @RequestBody PlaceOrder request) {
        return request;
    }

    @PostMapping("/unchecked")
    PlaceOrder unchecked(@RequestBody PlaceOrder request) {
        return request;
    }

    @GetMapping
    List<PlaceOrder> list(@RequestParam @Max(100) int size) {
        return List.of();
    }

    @PostMapping("/upload")
    String upload(@RequestParam MultipartFile file) {
        return "size=" + file.getSize();
    }
}
""".trimStart()

val application = "package com.acme.shop;\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication;\n\n@SpringBootApplication\npublic class ShopApplication {\n}\n"

/** A test that calls the running application and prints PROBE name: status content-type body. */
fun probeTest(name: String, properties: String, calls: String) = """
package com.acme.shop;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {$properties})
class $name {
    @Value("${'$'}{local.server.port}")
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    void probe(String name, HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String headers = response.headers().firstValue("Content-Type").orElse("-") + " " + response.headers().firstValue("Access-Control-Allow-Origin").orElse("-") + " " + response.headers().firstValue("Location").orElse("-");
        System.out.println("PROBE " + name + ": " + response.statusCode() + " " + headers + " " + response.body().replace('\n', ' '));
    }

    HttpRequest.Builder at(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    HttpRequest.Builder json(String path, String body) {
        return at(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    HttpRequest.Builder preflight(String path, String origin) {
        return at(path).method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", origin).header("Access-Control-Request-Method", "POST");
    }

    HttpRequest.Builder upload(int bytes) {
        String boundary = "probe";
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes();
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes();
        byte[] body = new byte[head.length + bytes + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(tail, 0, body, head.length + bytes, tail.length);
        return at("/orders/upload").header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(HttpRequest.BodyPublishers.ofByteArray(body));
    }

    @Test
    void probes() throws Exception {
$calls
    }
}
""".trimStart()

val probeCalls = """
        probe("null", at("/orders/404"));
        probe("unchecked", json("/orders/unchecked", "{\"sku\":\"\",\"quantity\":0}"));
        probe("invalid", json("/orders", "{\"sku\":\"A1\",\"quantity\":0}"));
        probe("unknown", json("/orders/unchecked", "{\"sku\":\"A1\",\"quantity\":1,\"quantitty\":5}"));
        probe("slash", at("/orders/1/"));
        probe("size", at("/orders?size=500"));
        probe("upload", upload(2 * 1024 * 1024));
        probe("preflight", preflight("/orders", "https://shop.example.com"));
        probe("nullprimitive", json("/orders/unchecked", "{\"sku\":\"A1\",\"quantity\":null}"));
        probe("trailing", json("/orders/unchecked", "{\"sku\":\"A1\",\"quantity\":1} {\"x\":1}"));
        probe("get", at("/orders/1"));
"""

fun bootPom(line: String, dependencies: String, javaVersion: Int = 25, plugins: String = "") = """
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

fun starters(line: String) = (if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web").let {
    "<dependency><groupId>org.springframework.boot</groupId><artifactId>$it</artifactId></dependency>\n" +
        "<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-validation</artifactId></dependency>\n" +
        "<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>"
}

fun probes(result: Result): Map<String, String> =
    Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

fun probeApp(line: String) {
    val token = "Boot $line"
    val files = mapOf(
        "pom.xml" to bootPom(line, starters(line)),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/ProbeController.java" to probeController,
        "src/test/java/com/acme/shop/DefaultsTest.java" to probeTest("DefaultsTest", "", probeCalls),
        "src/test/java/com/acme/shop/ProblemTest.java" to probeTest("ProblemTest", "\"spring.mvc.problemdetails.enabled=true\"", "        probe(\"problem\", json(\"/orders\", \"{\\\"sku\\\":\\\"A1\\\",\\\"quantity\\\":0}\"));\n        probe(\"problemsize\", at(\"/orders?size=500\"));\n"),
        "src/test/java/com/acme/shop/Jackson2Test.java" to probeTest("Jackson2Test", "\"spring.jackson.use-jackson2-defaults=true\"", "        probe(\"nullprimitive2\", json(\"/orders/unchecked\", \"{\\\"sku\\\":\\\"A1\\\",\\\"quantity\\\":null}\"));\n        probe(\"trailing2\", json(\"/orders/unchecked\", \"{\\\"sku\\\":\\\"A1\\\",\\\"quantity\\\":1} {\\\"x\\\":1}\"));\n"),
    )
    val dir = project("probe-$line", if (line == "4.2") files else files - "src/test/java/com/acme/shop/Jackson2Test.java")
    val run = exec(dir, mvn("test"))
    val p = probes(run)
    check(run.exit == 0, "Spring Boot $line: the probe application should run: ${run.tail()}")
    check(p["null"] == "200 - - -", "Spring Boot $line: null should answer 200 with an empty body: ${p["null"]}")
    testedOn("| A controller method that returns `null` |", token)
    check(p["unchecked"]?.startsWith("200 application/json - - {\"sku\":\"\",\"quantity\":0}") == true, "Spring Boot $line: a body without @Valid should be accepted: ${p["unchecked"]}")
    testedOn("| `@RequestBody` without `@Valid` |", token)
    check(p["invalid"]?.startsWith("400 application/json") == true && "quantity" !in p["invalid"]!! && p["problem"]?.contains("\"detail\":\"Invalid request content.\"") == true && "quantity" !in p["problem"]!!, "Spring Boot $line: validation errors should come without the field names: ${p["invalid"]}, ${p["problem"]}")
    testedOn("| Validation errors with the defaults |", token)
    check(p["unknown"]?.startsWith("200 ") == true, "Spring Boot $line: an unknown field should be dropped: ${p["unknown"]}")
    testedOn("| An unknown field in the JSON |", token)
    check(p["slash"]?.startsWith("404 ") == true, "Spring Boot $line: a trailing slash should answer 404: ${p["slash"]}")
    testedOn("| A trailing slash |", token)
    check(p["size"]?.startsWith("400 ") == true && p["problemsize"]?.contains("\"detail\":\"Validation failure\"") == true, "Spring Boot $line: @Max on a parameter should answer 400: ${p["size"]}, ${p["problemsize"]}")
    testedOn("| Constraints on `@RequestParam` |", token)
    check(p["upload"] == "413 - - -", "Spring Boot $line: an upload of 2 MB should answer 413 with an empty body: ${p["upload"]}")
    testedOn("| An upload over 1 MB |", token)
    val upgrade = read(upgradeFile)
    val timestamp = Regex("\"timestamp\":\"([^\"]+)\"").find(p["slash"] ?: "")?.groupValues?.get(1) ?: ""
    if (line == "3.5") {
        check(p["preflight"] == "403 - - - Invalid CORS request", "Spring Boot 3.5: a preflight without CORS configuration should answer 403: ${p["preflight"]}")
        check(p["nullprimitive"]?.startsWith("200 application/json - - {\"sku\":\"A1\",\"quantity\":0}") == true && p["trailing"]?.startsWith("200 ") == true, "Spring Boot 3.5: Jackson 2 should accept null for an int and trailing JSON: ${p["nullprimitive"]}, ${p["trailing"]}")
        check(p["problem"]?.contains("\"type\":\"about:blank\"") == true && p["problem"]?.contains("\"instance\":\"/orders\"") == true, "Spring Boot 3.5: problem details should have type and instance: ${p["problem"]}")
        check(timestamp.matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\+00:00")), "Spring Boot 3.5: the timestamp should end with +00:00: $timestamp")
    } else {
        check(p["preflight"] == "200 - - -", "Spring Boot 4.2: a preflight without CORS configuration should answer 200 without CORS headers: ${p["preflight"]}")
        check(p["nullprimitive"]?.startsWith("400 ") == true && p["trailing"]?.startsWith("400 ") == true, "Spring Boot 4.2: Jackson 3 should reject null for an int and trailing JSON: ${p["nullprimitive"]}, ${p["trailing"]}")
        check(p["nullprimitive2"]?.startsWith("200 ") == true && p["trailing2"]?.startsWith("200 ") == true, "Spring Boot 4.2: use-jackson2-defaults should accept both again: ${p["nullprimitive2"]}, ${p["trailing2"]}")
        check(p["problem"]?.endsWith("{\"detail\":\"Invalid request content.\",\"status\":400,\"title\":\"Bad Request\"}") == true, "Spring Boot 4.2: problem details should have neither type nor instance, in alphabetical order: ${p["problem"]}")
        check(timestamp.matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z")), "Spring Boot 4.2: the timestamp should end with Z: $timestamp")
    }
    testedOn("| A CORS preflight without any CORS configuration |", token)
    check(Regex("\\| `timestamp` of the error body \\| `\\d{4}-\\d\\d-\\d\\dT[0-9:.]+\\+00:00` \\| `\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z` \\|").containsMatchIn(upgrade), "spring-web-upgrade should show both timestamp formats")
}

/** Spring Boot 2.7, with javax and Java 17 classes, on JDK 21. */
fun boot27(jdk21: String) {
    val files = mapOf(
        "pom.xml" to bootPom("2.7", starters("2.7"), 17),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/ProbeController.java" to probeController.replace("jakarta.", "javax."),
        "src/test/java/com/acme/shop/DefaultsTest.java" to probeTest("DefaultsTest", "", probeCalls),
    )
    val run = exec(project("probe-2.7", files), mvn("test"), jdk21)
    val p = probes(run)
    check(run.exit == 0 && p["slash"]?.startsWith("200 ") == true, "Spring Boot 2.7: a trailing slash should answer 200: ${p["slash"]} ${run.tail()}")
    check(p["size"]?.startsWith("200 ") == true, "Spring Boot 2.7: @Max on a parameter without @Validated should be ignored: ${p["size"]}")
    val noParent = exec(project("params-2.7", files + ("pom.xml" to bomPom("2.7", 17, false))), mvn("test"), jdk21)
    check(probes(noParent)["get"]?.startsWith("200 ") == true, "Spring Boot 2.7 should find parameter names without -parameters: ${probes(noParent)["get"]}")
}

fun bomPom(line: String, release: Int, parameters: Boolean) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><maven.compiler.release>$release</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
  <dependencyManagement>
    <dependencies>
      <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-dependencies</artifactId><version>${boots.getValue(line)}</version><type>pom</type><scope>import</scope></dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
${starters(line)}
  </dependencies>
  <build><plugins>
    <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.16.0</version>${if (parameters) "<configuration><parameters>true</parameters></configuration>" else ""}</plugin>
    <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.7.0</version></plugin>
  </plugins></build>
</project>
""".trimStart()

fun parameters() {
    val files = mapOf(
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/ProbeController.java" to probeController,
        "src/test/java/com/acme/shop/DefaultsTest.java" to probeTest("DefaultsTest", "", "        probe(\"get\", at(\"/orders/1\"));\n"),
    )
    val without = exec(project("params-4.2", files + ("pom.xml" to bomPom("4.2", 25, false))), mvn("test"))
    val message = "Name for argument of type [long] not specified, and parameter name information not available via reflection. Ensure that the compiler uses the '-parameters' flag."
    check(probes(without)["get"]?.startsWith("500 ") == true && message in without.output && message in read(pitfallsFile), "Spring Boot 4.2 without -parameters should answer 500 with: $message")
    val with = exec(project("params-4.2-fixed", files + ("pom.xml" to bomPom("4.2", 25, true))), mvn("test"))
    check(probes(with)["get"]?.startsWith("200 ") == true, "<parameters>true</parameters> should fix it: ${probes(with)["get"]}")
    testedOn("| A Maven build that imports the Spring Boot BOM instead of the parent |", "Boot 4.2")
}

// ---------------------------------------------------------------- the examples

val orders = mapOf(
    "src/main/java/com/acme/shop/Order.java" to "package com.acme.shop;\n\npublic record Order(long id, String sku, int quantity) {\n}\n",
    "src/main/java/com/acme/shop/Orders.java" to "package com.acme.shop;\n\nimport java.util.List;\nimport java.util.Optional;\n\npublic interface Orders {\n    Optional<Order> find(long id);\n\n    List<Order> latest(int size);\n\n    Order place(String sku, int quantity);\n}\n",
    "src/main/java/com/acme/shop/InMemoryOrders.java" to "package com.acme.shop;\n\nimport java.util.List;\nimport java.util.Optional;\nimport org.springframework.stereotype.Service;\n\n@Service\nclass InMemoryOrders implements Orders {\n    public Optional<Order> find(long id) {\n        return id == 1 ? Optional.of(new Order(1, \"A1\", 2)) : Optional.empty();\n    }\n\n    public List<Order> latest(int size) {\n        return List.of(new Order(1, \"A1\", 2));\n    }\n\n    public Order place(String sku, int quantity) {\n        return new Order(7, sku, quantity);\n    }\n}\n",
)

val credentials = mapOf(
    "src/main/java/com/acme/shop/CredentialsConfiguration.java" to "package com.acme.shop;\n\nimport org.springframework.context.annotation.Configuration;\nimport org.springframework.web.servlet.config.annotation.CorsRegistry;\nimport org.springframework.web.servlet.config.annotation.WebMvcConfigurer;\n\n@Configuration\nclass CredentialsConfiguration implements WebMvcConfigurer {\n    @Override\n    public void addCorsMappings(CorsRegistry registry) {\n        registry.addMapping(\"/credentials/**\").allowedOrigins(\"*\").allowCredentials(true);\n    }\n}\n",
    "src/main/java/com/acme/shop/CredentialsController.java" to "package com.acme.shop;\n\nimport org.springframework.web.bind.annotation.GetMapping;\nimport org.springframework.web.bind.annotation.RestController;\n\n@RestController\nclass CredentialsController {\n    @GetMapping(\"/credentials/me\")\n    String me() {\n        return \"me\";\n    }\n}\n",
)

fun examples(line: String) {
    val md = read(patternsFile)
    val token = "Boot $line"
    val dependencies = code(md, if (line == "4.2") "<!-- web: boot 4 -->" else "<!-- web: boot 3 -->", "xml")
    var test = code(md, "// web: test", "java")
    if (line == "3.5") {
        test = test.replace("org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest", "org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest")
        check("On Spring Boot 3.5, `WebMvcTest` is in `org.springframework.boot.test.autoconfigure.web.servlet`." in flat(md), "patterns.md should name the package of WebMvcTest on 3.5")
    }
    val calls = """
        probe("created", json("/orders", "{\"sku\":\"A1\",\"quantity\":2}"));
        probe("invalid", json("/orders", "{\"sku\":\"A1\",\"quantity\":0}"));
        probe("missing", at("/orders/9"));
        probe("allowed", preflight("/orders", "https://shop.example.com"));
        probe("refused", preflight("/orders", "https://evil.example.com"));
        probe("credentials", at("/credentials/me").header("Origin", "https://shop.example.com"));
        probe("slash", at("/orders/1/"));
"""
    val files = orders + credentials + mapOf(
        "pom.xml" to bootPom(line, dependencies),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/OrderController.java" to code(md, "// web: controller", "java"),
        "src/main/java/com/acme/shop/OrderNotFound.java" to code(md, "// web: not found", "java"),
        "src/main/java/com/acme/shop/ApiErrors.java" to code(md, "// web: errors", "java"),
        "src/main/java/com/acme/shop/WebConfiguration.java" to code(md, "// web: cors", "java"),
        "src/test/java/com/acme/shop/OrderControllerTest.java" to test,
        "src/test/java/com/acme/shop/HttpTest.java" to probeTest("HttpTest", "", calls),
    ).let {
        // On 3.5, the filter of spring-web-upgrade keeps the trailing slash
        if (line == "3.5") it + ("src/main/java/com/acme/shop/TrailingSlashConfiguration.java" to "package com.acme.shop;\n\nimport org.springframework.boot.web.servlet.FilterRegistrationBean;\nimport org.springframework.context.annotation.Bean;\nimport org.springframework.context.annotation.Configuration;\nimport org.springframework.web.filter.UrlHandlerFilter;\n\n@Configuration\nclass TrailingSlashConfiguration {\n" + code(read(upgradeFile), "// upgrade: trailing slash", "java").prependIndent("    ") + "\n}\n") else it
    }
    val run = exec(project("examples-$line", files), mvn("test"))
    val p = probes(run)
    check(run.exit == 0 && Regex("Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: [0-9.]+ s -- in com.acme.shop.OrderControllerTest").containsMatchIn(run.output), "Spring Boot $line: the test of patterns.md should pass: ${run.tail()}")
    check(Regex("^201 application/json - http://localhost:\\d+/orders/7 \\{\"id\":7,\"sku\":\"A1\",\"quantity\":2\\}$").matches(p["created"] ?: ""), "Spring Boot $line: a creation should answer 201 with Location: ${p["created"]}")
    val invalid = block(md, "{\"detail\":\"Invalid request content.\"", "json").trim()
    val missing = block(md, "{\"detail\":\"Order 9 does not exist\"", "json").trim()
    if (line == "4.2") {
        check(p["invalid"] == "400 application/problem+json - - $invalid", "Spring Boot 4.2: the invalid order should answer the JSON of the page: ${p["invalid"]}")
        check(p["missing"] == "404 application/problem+json - - $missing", "Spring Boot 4.2: the missing order should answer the JSON of the page: ${p["missing"]}")
        check(p["slash"]?.startsWith("404 ") == true, "Spring Boot 4.2 without the filter: the trailing slash should answer 404")
    } else {
        check(p["invalid"]?.startsWith("400 application/problem+json") == true && "\"errors\":[{\"field\":\"quantity\",\"message\":\"must be greater than or equal to 1\"}]" in p["invalid"]!!, "Spring Boot 3.5: the invalid order should list the field: ${p["invalid"]}")
        check(p["missing"]?.startsWith("404 application/problem+json") == true && "Order 9 does not exist" in p["missing"]!!, "Spring Boot 3.5: the missing order should answer 404: ${p["missing"]}")
        check(p["slash"]?.startsWith("200 ") == true, "Spring Boot 3.5 with UrlHandlerFilter: the trailing slash should answer 200: ${p["slash"]}")
    }
    check(p["allowed"]?.startsWith("200 - https://shop.example.com -") == true && p["refused"] == "403 - - - Invalid CORS request", "Spring Boot $line: CORS should allow only the listed origin: ${p["allowed"]}, ${p["refused"]}")
    check("one from another origin gets 403 `Invalid CORS request`" in flat(md), "patterns.md should say that other origins get 403")
    val credentialsMessage = "When allowCredentials is true, allowedOrigins cannot contain the special value \"*\""
    check(p["credentials"]?.startsWith("500 ") == true && credentialsMessage in run.output && credentialsMessage in read(pitfallsFile), "Spring Boot $line: credentials with * should answer 500: ${p["credentials"]}")
    testedOn("| `allowedOrigins(\"*\")` with `allowCredentials(true)` |", token)
}

fun versions() {
    val md = read(patternsFile)
    val controller = code(md, "// web: versioned controller", "java")
    val calls = listOf("none" to null, "v1.0" to "1.0", "v1.1" to "1.1", "v1.2" to "1.2").joinToString("\n") { (name, version) ->
        "        probe(\"$name\", at(\"/products/1\")${if (version != null) ".header(\"API-Version\", \"$version\")" else ""});"
    }
    val none = "\"spring.config.location=optional:classpath:none.properties\""
    val files = mapOf(
        "pom.xml" to bootPom("4.2", starters("4.2")),
        "src/main/java/com/acme/shop/ShopApplication.java" to application,
        "src/main/java/com/acme/shop/ProductController.java" to controller,
        "src/main/resources/application.properties" to code(md, "# web: api version", "properties"),
        "src/test/java/com/acme/shop/DefaultTest.java" to probeTest("DefaultTest", "", calls.replace("probe(\"", "probe(\"default.")),
        "src/test/java/com/acme/shop/HeaderTest.java" to probeTest("HeaderTest", "$none, \"spring.mvc.apiversion.use.header=API-Version\"", calls.replace("probe(\"", "probe(\"header.")),
        "src/test/java/com/acme/shop/SupportedTest.java" to probeTest("SupportedTest", "$none, \"spring.mvc.apiversion.use.header=API-Version\", \"spring.mvc.apiversion.supported=1.2\"", calls.replace("probe(\"", "probe(\"supported.")),
        "src/test/java/com/acme/shop/NoStrategyTest.java" to probeTest("NoStrategyTest", none, calls.replace("probe(\"", "probe(\"nostrategy.")),
    )
    val run = exec(project("versions", files), mvn("test"))
    val p = probes(run)
    fun body(name: String) = p[name]?.substringAfter(" - - ")
    check(body("default.none") == "{\"name\":\"tea\"}" && body("default.v1.1") == "{\"name\":\"tea\",\"category\":\"drinks\"}" && p["default.v1.2"]?.startsWith("400 ") == true, "The versioned example should answer as its table says: ${p.filterKeys { it.startsWith("default.") }}")
    check(p["header.none"]?.startsWith("400 ") == true, "Without a default, a request without a version should answer 400: ${p["header.none"]}")
    testedOn("| A request without an API version |", "Boot 4.2")
    check(p["header.v1.2"]?.startsWith("400 ") == true && body("supported.v1.2") == "{\"name\":\"tea\",\"category\":\"drinks\"}", "1.2 should need spring.mvc.apiversion.supported: ${p["header.v1.2"]}, ${p["supported.v1.2"]}")
    testedOn("| A version that only a baseline such as `1.1+` serves |", "Boot 4.2")
    check(p.keys.none { it.startsWith("nostrategy.") } && "API version specified, but no ApiVersionStrategy configured" in run.output, "A version without a strategy should stop the start")
    testedOn("| `version` on a mapping without a version strategy |", "Boot 4.2")
}

fun kotlin(line: String, jdk: String) {
    val md = read(patternsFile)
    val controller = code(md, "// web: kotlin controller", "kotlin")
    val module = code(md, "<!-- web: kotlin boot 4 -->", "xml").let { if (line == "3.5") it.replace("tools.jackson.module", "com.fasterxml.jackson.module") else it }
    val plugin = """
<plugin>
  <groupId>org.jetbrains.kotlin</groupId>
  <artifactId>kotlin-maven-plugin</artifactId>
  <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
  <executions><execution><id>compile</id><phase>compile</phase><goals><goal>compile</goal></goals><configuration><sourceDirs><sourceDir>src/main/kotlin</sourceDir></sourceDirs></configuration></execution></executions>
  <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
</plugin>"""
    val web = "<dependency><groupId>org.springframework.boot</groupId><artifactId>${if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web"}</artifactId></dependency>\n<dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>"
    val calls = "        probe(\"default\", json(\"/carts/1/items\", \"{\\\"sku\\\":\\\"A1\\\"}\"));\n        probe(\"nosku\", json(\"/carts/1/items\", \"{\\\"quantity\\\":2}\"));\n"
    val files = mapOf(
        "src/main/kotlin/com/acme/shop/ShopApplication.kt" to "package com.acme.shop\n\nimport org.springframework.boot.autoconfigure.SpringBootApplication\n\n@SpringBootApplication\nclass ShopApplication\n",
        "src/main/kotlin/com/acme/shop/CartController.kt" to controller,
        "src/test/java/com/acme/shop/KotlinTest.java" to probeTest("KotlinTest", "", calls),
    )
    val javaVersion = if (line == "4.2") 25 else 21
    val with = exec(project("kotlin-$line", files + ("pom.xml" to bootPom(line, "$web\n$module", javaVersion, plugin))), mvn("test"), jdk)
    val p = probes(with)
    check(p["default"]?.endsWith("{\"sku\":\"A1\",\"quantity\":1}") == true && p["nosku"]?.startsWith("400 ") == true, "Spring Boot $line: the Kotlin example should keep the default and reject a missing sku: ${p["default"]}, ${p["nosku"]} ${with.tail()}")
    val without = exec(project("kotlin-$line-no-module", files + ("pom.xml" to bootPom(line, "$web\n<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-reflect</artifactId></dependency>", javaVersion, plugin))), mvn("test"), jdk)
    val q = probes(without)
    if (line == "4.2") {
        check(q["default"]?.startsWith("400 ") == true, "Spring Boot 4.2 without the Kotlin module should answer 400: ${q["default"]}")
    } else {
        check(q["default"]?.endsWith("{\"sku\":\"A1\",\"quantity\":0}") == true, "Spring Boot 3.5 without the Kotlin module should set 0: ${q["default"]}")
    }
    testedOn("| A Kotlin data class with default values, without `jackson-module-kotlin` |", "Boot $line")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-web")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { url -> url.value.replace(Regex("[.,]\$"), "").takeUnless { "example.com" in it }?.let { urls += it } }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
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
work = Files.createTempDirectory("verify-spring-web")
sources()
for (line in listOf("3.5", "4.2")) {
    probeApp(line)
    examples(line)
}
versions()
parameters()
kotlin("4.2", System.getProperty("java.home"))
val jdk21 = jdk(21)
if (jdk21 == null) {
    problems += "No JDK 21 in JAVA_HOME_21_X64 or ~/.sdkman: Spring Boot 2.7 and Kotlin on 3.5 need it"
} else {
    boot27(jdk21)
    kotlin("3.5", jdk21)
}
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
