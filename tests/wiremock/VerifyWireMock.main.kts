#!/usr/bin/env kotlin
/*
 * Checks the wiremock plugin. Run from the repository root with JDK 21 or newer: kotlin tests/wiremock/VerifyWireMock.main.kts
 *
 * It reads WireMock, wiremock-spring-boot, Spring Cloud Contract and the Spring Cloud release trains from Maven Central and
 * compares them with the skills. It runs the examples in patterns.md on WireMock 3.13 and 4.0 beta, and a probe for each
 * pitfall on WireMock 2.35, 3.13 and 4.0 beta, with the JUnit console launcher and a Kotlin compiler. Then it builds Spring
 * Boot 3.5 and 4.2 projects with Maven: the WireMock artifacts, wiremock-spring-boot with the Spring Boot example, and
 * Spring Cloud Contract. Everything is cached in $TMPDIR/verify-wiremock, with its own local Maven repository, so ~/.m2
 * stays as it is.
 */

import java.io.ByteArrayOutputStream
import java.io.File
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
import java.util.jar.JarFile
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/wiremock/skills/wiremock-code")
val upgrade: Path = Path.of("plugins/wiremock/skills/wiremock-upgrade")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-wiremock")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

/** The versions that the skills name. */
val w2 = "2.35.2"
val w3 = "3.13.3"
val w4 = "4.0.0-beta.47"
val boot3 = "3.5.16"
val boot4 = "4.2.1"
val springWiremock = "4.4.5"
val mavenVersion = "3.9.16"

data class Jar(val path: String, val sha256: String?) {
    val file: Path get() = cache.resolve(path.substringAfterLast('/'))
}

fun artifact(group: String, artifact: String, version: String, sha256: String?) =
    Jar("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar", sha256)

val wiremock2 = artifact("com.github.tomakehurst", "wiremock-jre8-standalone", w2, "be5a09bacc11965758137944998893ae005a6c79c139ec6f8f5b3279c1e5a669")
val wiremock3 = artifact("org.wiremock", "wiremock-standalone", w3, "baf145ab716e450b541d29e991d15bd9d54a413ef443c526b0db1298cef6b5ac")
val wiremock4 = artifact("org.wiremock", "wiremock-standalone", w4, "bf9f97b5d797f742eac4c7d420ed513bbaa95602f81b7b018b9c03fd31e57e70")
val junit5For4 = artifact("org.wiremock", "wiremock-junit5", w4, "1c9e091ff09f4641f88011071b89ba92583258caadcc9b3339b62f0ee786941d")
val console = artifact("org.junit.platform", "junit-platform-console-standalone", "6.1.3", "e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec")
val kotlinLibraries = listOf(
    artifact("org.jetbrains.kotlin", "kotlin-stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
    artifact("org.jetbrains.kotlin", "kotlin-reflect", "2.2.21", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"),
)
val kotlinCompiler = listOf(
    artifact("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
    artifact("org.jetbrains.kotlin", "kotlin-script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
    artifact("org.jetbrains", "annotations", "13.0", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
    artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"),
)

/** The class path of each WireMock version; "4-core" is WireMock 4 without its JUnit module. */
val classPaths = mapOf("2" to listOf(wiremock2), "3" to listOf(wiremock3), "4" to listOf(wiremock4, junit5For4), "4-core" to listOf(wiremock4))

/** Lines as Java's String.lines() gives them: no empty last line after a final line break. */
fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val skill = flat(read(code.resolve("SKILL.md")))
    val all = versionsOf("org/wiremock/wiremock")
    val stable = all.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    val newest3 = newest(stable, "3.")
    if (newest3 != w3) notes += "WireMock $newest3 is out, the skills name $w3"
    stable.firstOrNull { it.startsWith("4.") }?.let { notes += "WireMock $it is released: update to-4.md and the tables" }
    val newestBeta = all.filter { it.startsWith("4.0.0-beta.") }.maxBy { beta(it) }
    if (newestBeta != w4) notes += "WireMock $newestBeta is out, the skills name $w4"
    val newest2 = newest(versionsOf("com/github/tomakehurst/wiremock-jre8").filter { it.matches(Regex("2\\.\\d+\\.\\d+")) }, "2.")
    check(newest2 == w2, "The newest WireMock 2 is $newest2, the skills name $w2")
    val spring = newest(versionsOf("org/wiremock/integrations/wiremock-spring-boot").filter { it.matches(Regex("[\\d.]+")) }, "")
    if (spring != springWiremock) notes += "wiremock-spring-boot $spring is out, the skills name $springWiremock"
    check(
        "`org.wiremock.integrations:wiremock-spring-boot` $springWiremock, which brings `wiremock-jetty12`" in skill,
        "wiremock-code should name wiremock-spring-boot $springWiremock",
    )
    for (boot in listOf(boot3, boot4)) {
        val line = boot.substring(0, boot.lastIndexOf('.') + 1)
        val newest = newest(versionsOf("org/springframework/boot/spring-boot-starter-parent").filter { it.matches(Regex("[\\d.]+")) }, line)
        if (newest != boot) notes += "Spring Boot $newest is out, the test uses $boot"
    }

    // The Java and Jetty of each artifact.
    val jetty12 = download(artifact("org.wiremock", "wiremock-jetty12", w3, null))
    val rows = listOf(
        listOf(w2, "`com.github.tomakehurst:wiremock-jre8`, `-standalone`", wiremock2.file.toString(), "com/github/tomakehurst/wiremock-jre8/$w2/wiremock-jre8-$w2.pom"),
        listOf(w3, "`org.wiremock:wiremock`, `-standalone`", wiremock3.file.toString(), "org/wiremock/wiremock/$w3/wiremock-$w3.pom"),
        listOf(w3, "`org.wiremock:wiremock-jetty12`", jetty12.toString(), "org/wiremock/wiremock-jetty12/$w3/wiremock-jetty12-$w3.pom"),
        listOf(w4, "`org.wiremock:wiremock`, `-standalone`, with `wiremock-junit5`", wiremock4.file.toString(), "org/wiremock/wiremock/$w4/wiremock-$w4.pom"),
    )
    for (row in rows) {
        val java = javaOf(Path.of(row[2]))
        val jetty = jettyOf(read(download(row[3])))
        val expected = "| ${row[0]} | ${row[1]} | $java | $jetty |"
        check(expected in skill, "wiremock-code should have the row $expected")
    }
    check(
        Regex("(?s).*<artifactId>wiremock-jetty12</artifactId>\\s*<version>" + Regex.escape(w3) + "</version>.*")
            .matches(read(download("org/wiremock/integrations/wiremock-spring-boot/$springWiremock/wiremock-spring-boot-$springWiremock.pom"))),
        "wiremock-spring-boot should bring wiremock-jetty12 $w3",
    )

    // Spring Cloud Contract and the release trains.
    val contract = flat(read(upgrade.resolve("references/from-spring-cloud-contract.md")))
    check(
        contractOf("2025.0.3") == "4.3.4" && contractOf("2025.1.2") == "5.0.3" && contractOf("2025.1.3").isEmpty() && contractOf(newestTrain()).isEmpty(),
        "The release trains should manage Spring Cloud Contract 4.3.4, 5.0.3, and nothing from 2025.1.3",
    )
    check(
        "2025.0.3 still manages 4.3.4, 2025.1.2 manages 5.0.3, and 2025.1.3 and newer manage nothing" in contract,
        "from-spring-cloud-contract.md should name the release trains",
    )
    check(wiremockOf("4.3.4") == "com.github.tomakehurst:wiremock-jre8-standalone $w2", "Spring Cloud Contract 4.3.4 should bring wiremock-jre8-standalone $w2")
    check(wiremockOf("5.0.3") == "org.wiremock:wiremock-standalone 3.13.2", "Spring Cloud Contract 5.0.3 should bring wiremock-standalone 3.13.2")
    check(
        "| 4.3.x | 3.5 | `com.github.tomakehurst:wiremock-jre8-standalone` 2.35.2 |" in contract && "| 5.0.x | 4.0 | `org.wiremock:wiremock-standalone` 3.13.2 |" in contract,
        "from-spring-cloud-contract.md should name the WireMock of each Spring Cloud Contract",
    )
    check(
        "Spring Cloud Contract will be removed from all future Spring Cloud release trains" in text(get("https://spring.io/blog/2026/07/06/spring-cloud-contract-transition-to-stubbornsh")),
        "The Spring blog should say that Spring Cloud Contract leaves the release trains",
    )
    check("sh.stubborn:stubborn-contract-dependencies" in text(get("https://stubborn.sh/transition-guide/")), "The Stubborn guide should name its BOM")
}

fun beta(version: String): Int = version.substringAfterLast('.').toInt()

/** The Java version of the classes of a JAR, from the class file major version. */
fun javaOf(jar: Path): Int = ZipFile(jar.toFile()).use { zip ->
    val entry = zip.entries().asSequence().first { it.name.startsWith("com/github/tomakehurst/wiremock/") && it.name.endsWith(".class") }
    val bytes = zip.getInputStream(entry).readNBytes(8)
    (((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)) - 44
}

/** The major and minor version of the Jetty BOM in a POM: 9.4, 11 or 12.1. */
fun jettyOf(pom: String): String {
    val match = Regex("<artifactId>jetty-bom</artifactId>\\s*<version>(\\d+)\\.(\\d+)").find(pom) ?: return "none"
    return if (match.groupValues[1] == "11") "11" else match.groupValues[1] + "." + match.groupValues[2]
}

fun contractOf(train: String): String =
    Regex("<spring-cloud-contract.version>([^<]+)<").find(read(download("org/springframework/cloud/spring-cloud-dependencies/$train/spring-cloud-dependencies-$train.pom")))
        ?.groupValues?.get(1) ?: ""

fun newestTrain(): String = newest(versionsOf("org/springframework/cloud/spring-cloud-dependencies").filter { it.matches(Regex("\\d{4}\\.\\d+\\.\\d+")) }, "")

fun wiremockOf(contract: String): String {
    val pom = read(download("org/springframework/cloud/spring-cloud-contract-wiremock/$contract/spring-cloud-contract-wiremock-$contract.pom"))
    val match = Regex("<groupId>([^<]+)</groupId>\\s*<artifactId>(wiremock[^<]*)</artifactId>\\s*<version>([^<]+)</version>").find(pom) ?: return "none"
    return match.groupValues[1] + ":" + match.groupValues[2] + " " + match.groupValues[3]
}

// ---------------------------------------------------------------- examples

/** Each block that starts with "// wiremock: 3" runs on WireMock 3 and 4. */
fun examples() {
    var count = 0
    for (block in Regex("(?s)```(java|kotlin)\\n(// wiremock: (\\d)\\n.*?)```").findAll(read(patternsFile))) {
        count++
        val kotlin = block.groupValues[1] == "kotlin"
        for (version in listOf("3", "4")) {
            if (block.groupValues[3].toInt() > version.toInt()) continue
            val result = junit(version, "Example$count", block.groupValues[2], kotlin)
            check(result.passed() > 0 && result.failed() == 0, "Example $count of patterns.md should pass on WireMock $version:\n${result.tail()}")
        }
    }
    check(count == 4, "patterns.md should have 4 examples for WireMock 3, has $count")
}

// ---------------------------------------------------------------- probes

val imports = """
    import com.github.tomakehurst.wiremock.WireMockServer;
    import com.github.tomakehurst.wiremock.client.VerificationException;
    import com.github.tomakehurst.wiremock.http.Fault;
    import com.github.tomakehurst.wiremock.junit5.*;
    import org.junit.jupiter.api.*;
    import org.junit.jupiter.api.extension.RegisterExtension;
    import static com.github.tomakehurst.wiremock.client.WireMock.*;
    import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
    import static org.junit.jupiter.api.Assertions.*;
""".trimIndent() + "\n"

val helpers = """
    final class Http {
        static final java.net.http.HttpClient CLIENT = java.net.http.HttpClient.newHttpClient();
        static java.net.http.HttpResponse<String> get(String url) throws Exception {
            return CLIENT.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
        static java.net.http.HttpResponse<String> post(String url, String json) throws Exception {
            return CLIENT.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.replace('\'', '"'))).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
        static void out(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }
        static String json(String text) {
            return text.replace('\'', '"');
        }
    }
""".trimIndent() + "\n"

val behaviorProbe = """
    class BehaviorTest {
        @RegisterExtension static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).failOnUnmatchedRequests(false).build();

        @Test void query() throws Exception {
            wm.stubFor(get(urlEqualTo("/users")).willReturn(ok("all")));
            Http.out("urlEqualTo with a query", Http.get(wm.baseUrl() + "/users?page=2").statusCode());
            wm.stubFor(get(urlPathEqualTo("/users")).withQueryParam("page", equalTo("2")).willReturn(ok("page 2")));
            Http.out("urlPathEqualTo with a query", Http.get(wm.baseUrl() + "/users?page=2").statusCode());
        }

        @Test void order() throws Exception {
            wm.stubFor(get(urlPathEqualTo("/users/1")).willReturn(ok("specific")));
            wm.stubFor(get(urlPathMatching("/users/.*")).willReturn(ok("general")));
            Http.out("two stubs", Http.get(wm.baseUrl() + "/users/1").body());
            wm.stubFor(get(urlPathEqualTo("/users/1")).atPriority(1).willReturn(ok("priority")));
            Http.out("with priority", Http.get(wm.baseUrl() + "/users/1").body());
        }

        @Test void verifyCount() throws Exception {
            wm.stubFor(post("/orders").willReturn(ok()));
            for (int i = 0; i < 3; i++) Http.post(wm.baseUrl() + "/orders", "{}");
            try { wm.verify(postRequestedFor(urlEqualTo("/orders"))); Http.out("verify after 3 requests", "passes"); }
            catch (VerificationException e) { Http.out("verify after 3 requests", "fails"); }
            try { wm.verify(exactly(1), postRequestedFor(urlEqualTo("/orders"))); Http.out("verify exactly 1 after 3 requests", "passes"); }
            catch (VerificationException e) { Http.out("verify exactly 1 after 3 requests", "fails"); }
        }

        @Test void templating() throws Exception {
            wm.stubFor(get("/plain").willReturn(ok("{{request.path}}")));
            Http.out("template without transformer", Http.get(wm.baseUrl() + "/plain").body());
            wm.stubFor(get("/templated").willReturn(ok("{{request.path}}").withTransformers("response-template")));
            Http.out("template with transformer", Http.get(wm.baseUrl() + "/templated").body());
        }

        @Test void json() throws Exception {
            wm.stubFor(post("/strict").withRequestBody(equalToJson(Http.json("{'id':1}"))).willReturn(ok()));
            Http.out("equalToJson and an extra field", Http.post(wm.baseUrl() + "/strict", "{'id':1,'extra':true}").statusCode());
            wm.stubFor(post("/extra").withRequestBody(equalToJson(Http.json("{'id':1}"), false, true)).willReturn(ok()));
            Http.out("equalToJson ignoring extra elements", Http.post(wm.baseUrl() + "/extra", "{'id':1,'extra':true}").statusCode());
            wm.stubFor(post("/order").withRequestBody(equalToJson(Http.json("{'ids':[1,2]}"))).willReturn(ok()));
            Http.out("equalToJson and another array order", Http.post(wm.baseUrl() + "/order", "{'ids':[2,1]}").statusCode());
            wm.stubFor(post("/any-order").withRequestBody(equalToJson(Http.json("{'ids':[1,2]}"), true, false)).willReturn(ok()));
            Http.out("equalToJson ignoring array order", Http.post(wm.baseUrl() + "/any-order", "{'ids':[2,1]}").statusCode());
            wm.stubFor(post("/spaces").withRequestBody(equalToJson(Http.json("{ 'id' : 1 }"))).willReturn(ok()));
            Http.out("equalToJson and spaces", Http.post(wm.baseUrl() + "/spaces", "{'id':1}").statusCode());
        }

        @Test void staticDsl() {
            try { stubFor(get("/x").willReturn(ok())); Http.out("static DSL", "works"); }
            catch (Exception e) { Http.out("static DSL", e.getMessage()); }
        }
    }
""".trimIndent() + "\n"

fun behavior() {
    for (version in listOf("2", "3", "4")) {
        val result = junit(version, "Behavior", imports + behaviorProbe + helpers, false)
        check(result.failed() == 0 && result.passed() == 6, "The behavior probe should pass on WireMock $version:\n${result.tail()}")
        val seen = result.observations()
        observe(seen, version, "urlEqualTo with a query", "404")
        observe(seen, version, "urlPathEqualTo with a query", "200")
        observe(seen, version, "two stubs", "general")
        observe(seen, version, "with priority", "priority")
        observe(seen, version, "verify after 3 requests", "passes")
        observe(seen, version, "verify exactly 1 after 3 requests", "fails")
        observe(seen, version, "template without transformer", "{{request.path}}")
        observe(seen, version, "template with transformer", if (version == "2") "{{request.path}}" else "/templated")
        observe(seen, version, "equalToJson and an extra field", "404")
        observe(seen, version, "equalToJson ignoring extra elements", "200")
        observe(seen, version, "equalToJson and another array order", "404")
        observe(seen, version, "equalToJson ignoring array order", "200")
        observe(seen, version, "equalToJson and spaces", "200")
        val dsl = seen["static DSL"] ?: ""
        check("localhost:8080" in dsl && "Connection refused" in dsl, "On WireMock $version, the static DSL should talk to localhost:8080: $dsl")
    }
    testedOn(pitfallsFile, "`verify(postRequestedFor(...))`", "2", "3", "4")
    testedOn(pitfallsFile, "`{{...}}` in a body without", "3", "4")
    testedOn(pitfallsFile, "`withTransformers(\"response-template\")` on WireMock 2", "2")
    testedOn(pitfallsFile, "Two stubs match the same request", "2", "3", "4")
    testedOn(pitfallsFile, "`urlEqualTo(\"/users\")` and a query", "2", "3", "4")
    testedOn(pitfallsFile, "`equalToJson` and a field", "2", "3", "4")
    testedOn(pitfallsFile, "`equalToJson` and an array", "2", "3", "4")
    testedOn(pitfallsFile, "The static `stubFor(...)`", "2", "3", "4")
    val pitfalls = flat(read(pitfallsFile))
    check("`equalToJson(json, false, true)`" in pitfalls && "`equalToJson(json, true, false)`" in pitfalls, "pitfalls.md should show both flags of equalToJson")
    check("Spaces and line breaks in JSON do not matter for `equalToJson`." in pitfalls, "pitfalls.md should say that spaces do not matter")
}

val unmatchedProbe = """
    @WireMockTest
    class DeclarativeTest {
        @Test void declarativeUnmatched(WireMockRuntimeInfo wm) throws Exception {
            assertEquals(404, Http.get(wm.getHttpBaseUrl() + "/users/1").statusCode());
        }
    }

    class DefaultExtensionTest {
        @RegisterExtension static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();
        @Test void defaultUnmatched() throws Exception {
            assertEquals(404, Http.get(wm.baseUrl() + "/users/1").statusCode());
        }
    }

    class FailingExtensionTest {
        @RegisterExtension static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).failOnUnmatchedRequests(true).build();
        @Test void failingUnmatched() throws Exception {
            assertEquals(404, Http.get(wm.baseUrl() + "/users/1").statusCode());
        }
    }

    class ServerTest {
        static WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
        @BeforeAll static void start() { server.start(); }
        @AfterAll static void stop() { server.stop(); }
        @Test void serverUnmatched() throws Exception {
            assertEquals(404, Http.get(server.baseUrl() + "/users/1").statusCode());
        }
    }

    class CheckedServerTest {
        static WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
        @BeforeAll static void start() { server.start(); }
        @AfterAll static void stop() { server.stop(); }
        @AfterEach void noUnmatchedRequests() { server.checkForUnmatchedRequests(); }
        @Test void checkedUnmatched() throws Exception {
            assertEquals(404, Http.get(server.baseUrl() + "/users/1").statusCode());
        }
    }
""".trimIndent() + "\n"

val unmatchedMessage = "A request was unmatched by any stub mapping"

fun unmatched() {
    val pitfalls = flat(read(pitfallsFile))
    check("the test fails with `$unmatchedMessage`" in pitfalls, "pitfalls.md should quote the message for unmatched requests")
    for (version in listOf("2", "3", "4")) {
        val result = junit(version, "Unmatched", imports + unmatchedProbe + helpers, false)
        check(
            result.passedTest("declarativeUnmatched") && result.passedTest("defaultUnmatched") && result.passedTest("serverUnmatched"),
            "On WireMock $version, @WireMockTest, a default extension and a server should pass with an unmatched request:\n${result.tail()}",
        )
        check(
            result.failedTest("failingUnmatched", unmatchedMessage) && result.failedTest("checkedUnmatched", unmatchedMessage),
            "On WireMock $version, failOnUnmatchedRequests(true) and checkForUnmatchedRequests() should fail the test:\n${result.tail()}",
        )
    }
    testedOn(pitfallsFile, "with `@WireMockTest` or a default `WireMockExtension`", "2", "3", "4")
    testedOn(pitfallsFile, "with a `WireMockServer` started by hand", "2", "3", "4", boot3, boot4)
}

val resetsProbe = """
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    class StaticServerTest {
        static WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
        @BeforeAll static void start() { server.start(); }
        @AfterAll static void stop() { server.stop(); }
        @Test @Order(1) void first() throws Exception { server.stubFor(get("/a").willReturn(ok())); assertEquals(200, Http.get(server.baseUrl() + "/a").statusCode()); }
        @Test @Order(2) void second() throws Exception { Http.out("static server, stub of the first test", Http.get(server.baseUrl() + "/a").statusCode()); }
    }

    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    class ResetServerTest {
        static WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
        @BeforeAll static void start() { server.start(); }
        @AfterAll static void stop() { server.stop(); }
        @BeforeEach void reset() { server.resetAll(); }
        @Test @Order(1) void first() throws Exception { server.stubFor(get("/a").willReturn(ok())); assertEquals(200, Http.get(server.baseUrl() + "/a").statusCode()); }
        @Test @Order(2) void second() throws Exception { Http.out("reset server, stub of the first test", Http.get(server.baseUrl() + "/a").statusCode()); }
    }

    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    class ExtensionResetTest {
        @RegisterExtension static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();
        @Test @Order(1) void first() throws Exception { wm.stubFor(get("/a").willReturn(ok())); assertEquals(200, Http.get(wm.baseUrl() + "/a").statusCode()); }
        @Test @Order(2) void second() throws Exception { Http.out("extension, stub of the first test", Http.get(wm.baseUrl() + "/a").statusCode()); }
    }
""".trimIndent() + "\n"

fun resets() {
    for (version in listOf("2", "3", "4")) {
        val result = junit(version, "Resets", imports + resetsProbe + helpers, false)
        check(result.failed() == 0, "The reset probe should pass on WireMock $version:\n${result.tail()}")
        observe(result.observations(), version, "static server, stub of the first test", "200")
        observe(result.observations(), version, "reset server, stub of the first test", "404")
        observe(result.observations(), version, "extension, stub of the first test", "404")
    }
    testedOn(pitfallsFile, "One `WireMockServer` in a static field", "2", "3", "4")
}

fun templates() {
    val registered = """
        class RegisteredTest {
            @Test void registered() throws Exception {
                var server = new WireMockServer(wireMockConfig().dynamicPort()
                        .extensions(new com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformer(false)));
                server.start();
                try {
                    server.stubFor(get("/templated").willReturn(ok("{{request.path}}").withTransformers("response-template")));
                    Http.out("registered transformer", Http.get(server.baseUrl() + "/templated").body());
                } finally { server.stop(); }
            }
        }
    """.trimIndent() + "\n"
    val result2 = junit("2", "Registered", imports + registered + helpers, false)
    observe(result2.observations(), "2", "registered transformer", "/templated")
    val result3 = junit("3", "Registered", imports + registered + helpers, false)
    check(!result3.compiled && "ResponseTemplateTransformer" in result3.output, "new ResponseTemplateTransformer(false) should not compile on WireMock 3")
    check(
        "`wireMockConfig().extensions(new ResponseTemplateTransformer(false))`" in flat(read(patternsFile)) &&
            "`wireMockConfig().extensions(new ResponseTemplateTransformer(false))`" in flat(read(pitfallsFile)),
        "patterns.md and pitfalls.md should show how WireMock 2 registers templates",
    )
    check("`new ResponseTemplateTransformer(false)` does not compile" in flat(read(upgrade.resolve("references/to-3.md"))), "to-3.md should say that the constructor does not compile")

    val global = """
        class GlobalTest {
            @Test void global() throws Exception {
                var server = new WireMockServer(wireMockConfig().dynamicPort().globalTemplating(true));
                server.start();
                try {
                    server.stubFor(get("/plain").willReturn(ok("{{request.path}}")));
                    Http.out("global templating", Http.get(server.baseUrl() + "/plain").body());
                } finally { server.stop(); }
            }
        }
    """.trimIndent() + "\n"
    for (version in listOf("3", "4")) observe(junit(version, "Global", imports + global + helpers, false).observations(), version, "global templating", "/plain")
}

// ---------------------------------------------------------------- upgrades

fun upgrades() {
    val to3 = flat(read(upgrade.resolve("references/to-3.md")))
    val to4 = flat(read(upgrade.resolve("references/to-4.md")))

    // Deprecated extension interfaces, and the V2 interfaces.
    val deprecation = """
        class DeprecationTest {
            @Test void deprecated() {
                Http.out("V1 deprecated", com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformer.class.isAnnotationPresent(Deprecated.class)
                        && com.github.tomakehurst.wiremock.extension.ResponseTransformer.class.isAnnotationPresent(Deprecated.class));
                Http.out("V2", com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2.class.getSimpleName());
            }
        }
    """.trimIndent() + "\n"
    for (version in listOf("3", "4")) {
        val seen = junit(version, "Deprecation", imports + deprecation + helpers, false).observations()
        observe(seen, version, "V1 deprecated", "true")
        observe(seen, version, "V2", "ResponseDefinitionTransformerV2")
    }
    check("`ResponseDefinitionTransformerV2`" in to3 && "`ResponseDefinitionTransformerV2`" in to4, "to-3.md and to-4.md should name the V2 interfaces")

    // The main class of the standalone JAR.
    JarFile(wiremock3.file.toFile()).use { standalone ->
        check(standalone.manifest.mainAttributes.getValue("Main-Class") == "wiremock.Run", "The main class of wiremock-standalone 3 should be wiremock.Run")
    }
    check("The main class of the standalone JAR is `wiremock.Run`" in to3, "to-3.md should name the main class")

    // WireMock 4 has the JUnit classes in their own artifacts.
    val entries = entries(wiremock4.file)
    check(
        entries.none { it.startsWith("com/github/tomakehurst/wiremock/junit5/") } && "com/github/tomakehurst/wiremock/junit/WireMockRule.class" !in entries,
        "wiremock-standalone 4 should have neither the JUnit 5 extension nor the JUnit 4 rule",
    )
    val junit4 = download(artifact("org.wiremock", "wiremock-junit4", w4, null))
    check("com/github/tomakehurst/wiremock/junit/WireMockRule.class" in entries(junit4), "wiremock-junit4 4 should have WireMockRule")
    check("com/github/tomakehurst/wiremock/junit5/WireMockExtension.class" in entries(junit5For4.file), "wiremock-junit5 4 should have WireMockExtension")
    val declarative = "@WireMockTest class OnlyCoreTest { @Test void works(WireMockRuntimeInfo wm) {} }\n"
    val core = junit("4-core", "OnlyCore", imports + declarative + helpers, false)
    check(!core.compiled && quote(to4, "are in their own artifact: ") in core.output, "Without wiremock-junit5, WireMock 4 should not compile a JUnit test:\n${core.tail()}")
    check(junit("4", "WithJunit", imports + declarative + helpers, false).passed() == 1, "With wiremock-junit5, WireMock 4 should run a JUnit test")

    // jettySettings() and the Jetty server factory.
    val jettySettings = "class JettyTest { @Test void settings() { Http.out(\"jetty\", wireMockConfig().jettySettings()); } }\n"
    check(junit("3", "JettySettings", imports + jettySettings + helpers, false).compiled, "jettySettings() should compile on WireMock 3")
    check(!junit("4", "JettySettings", imports + jettySettings + helpers, false).compiled, "jettySettings() should not compile on WireMock 4")
    val factory = Regex("`(wireMockConfig\\(\\)\\.extensions\\(new JettyHttpServerFactory\\([^`]+\\)\\))`").find(to4)?.groupValues?.get(1) ?: "missing()"
    val factoryProbe = """
        import com.github.tomakehurst.wiremock.jetty.JettyHttpServerFactory;
        import com.github.tomakehurst.wiremock.jetty.JettySettings;
        class FactoryTest {
            @Test void factory() throws Exception {
                var server = new WireMockServer(FACTORY.dynamicPort());
                server.start();
                try { server.stubFor(get("/a").willReturn(ok("jetty"))); Http.out("factory", Http.get(server.baseUrl() + "/a").body()); }
                finally { server.stop(); }
            }
        }
    """.trimIndent().plus("\n").replace("FACTORY", factory)
    val factoryLines = javaLines(factoryProbe)
    val factorySource = factoryLines.filter { it.startsWith("import") }.joinToString("\n") + "\n" + imports +
        factoryLines.filter { !it.startsWith("import") }.joinToString("\n") + "\n" + helpers
    observe(junit("4", "Factory", factorySource, false).observations(), "4", "factory", "jetty")

    // Immutable stub mappings.
    val setter = "class SetterTest { @Test void setter() { var m = get(\"/a\").willReturn(ok()).build(); m.setRequest(m.getRequest()); } }\n"
    check(junit("3", "Setter", imports + setter + helpers, false).compiled, "StubMapping.setRequest should compile on WireMock 3")
    check(!junit("4", "Setter", imports + setter + helpers, false).compiled, "StubMapping.setRequest should not compile on WireMock 4")
    val transform = Regex("`(stubMapping\\.transform\\([^`]+\\))`").find(to4)?.groupValues?.get(1) ?: "missing()"
    val transformProbe = "class TransformTest { @Test void transform() { var stubMapping = get(\"/a\").willReturn(ok()).build(); var pattern = stubMapping.getRequest(); " +
        "Http.out(\"transform\", $transform.getRequest().equals(pattern)); } }\n"
    observe(junit("4", "Transform", imports + transformProbe + helpers, false).observations(), "4", "transform", "true")

    // Two Content-Type headers, and mapping files with uuid.
    val files = Files.createDirectories(work.resolve("files/mappings")).parent
    files.resolve("mappings/user.json").writeText(
        """
        {
          "id": "0b8c3b4e-1d2a-4f5e-9a6b-7c8d9e0f1a2b",
          "uuid": "0b8c3b4e-1d2a-4f5e-9a6b-7c8d9e0f1a2b",
          "request": { "method": "GET", "url": "/users/1" },
          "response": { "status": 200, "body": "from file" }
        }
        """.trimIndent() + "\n",
    )
    val headers = """
        class HeadersTest {
            @Test void headers() throws Exception {
                var server = new WireMockServer(wireMockConfig().dynamicPort().usingFilesUnderDirectory("FILES"));
                server.start();
                try {
                    server.stubFor(get("/two").willReturn(ok("{}").withHeader("Content-Type", "text/plain").withHeader("Content-Type", "application/json")));
                    Http.out("two content types", Http.get(server.baseUrl() + "/two").headers().allValues("Content-Type"));
                    Http.out("mapping file with uuid", Http.get(server.baseUrl() + "/users/1").body());
                } finally { server.stop(); }
            }
        }
    """.trimIndent().plus("\n").replace("FILES", files.toString().replace("\\", "\\\\"))
    for (version in listOf("3", "4")) {
        val seen = junit(version, "Headers", imports + headers + helpers, false).observations()
        observe(seen, version, "two content types", if (version == "3") "[application/json]" else "[text/plain, application/json]")
        observe(seen, version, "mapping file with uuid", "from file")
    }
    check("A stub with two `Content-Type` headers sends both. WireMock 3 sent only the last one" in to4, "to-4.md should describe two Content-Type headers")
    check("Files with `uuid` still load" in to4, "to-4.md should say that files with uuid still load")
    check("4.0.0-beta.47 in December 2026" in to4, "to-4.md should name the newest beta")
}

// ---------------------------------------------------------------- Spring Boot

val plainTest = """
    package demo;
    import com.github.tomakehurst.wiremock.junit5.*;
    import org.junit.jupiter.api.Test;
    import static com.github.tomakehurst.wiremock.client.WireMock.*;
    import static org.junit.jupiter.api.Assertions.assertEquals;
    @WireMockTest
    class PlainTest {
        @Test void stub(WireMockRuntimeInfo wm) {
            stubFor(get("/users/1").willReturn(okJson("{}")));
            assertEquals("{}", org.springframework.web.client.RestClient.create(wm.getHttpBaseUrl()).get().uri("/users/1").retrieve().body(String.class));
        }
    }
""".trimIndent() + "\n"

// The Spring placeholders ${...} stay as they are: in a $$ string, a single $ is not a template.
val defaultsTest = $$"""
    package demo;
    import org.junit.jupiter.api.*;
    import org.springframework.beans.factory.annotation.Value;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Configuration;
    import org.springframework.web.client.*;
    import org.wiremock.spring.EnableWireMock;
    import static com.github.tomakehurst.wiremock.client.WireMock.*;
    import static org.junit.jupiter.api.Assertions.*;
    @SpringBootTest(classes = DefaultsTest.Config.class)
    @EnableWireMock
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    class DefaultsTest {
        @Configuration static class Config {}
        @Value("${wiremock.server.baseUrl}") String url;
        @Value("${wiremock.server.port}") int port;
        @Test @Order(1) void staticDsl() {
            stubFor(get("/a").willReturn(ok("static")));
            assertEquals("static", RestClient.create("http://localhost:" + port).get().uri("/a").retrieve().body(String.class));
            System.out.println("OBSERVE default properties=" + url.equals("http://localhost:" + port));
        }
        @Test @Order(2) void resetAndUnmatched() {
            assertThrows(HttpClientErrorException.NotFound.class, () -> RestClient.create(url).get().uri("/a").retrieve().body(String.class));
            System.out.println("OBSERVE stub of the first test=404");
        }
    }
""".trimIndent() + "\n"

val contractTest = $$"""
    package demo;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Value;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;
    import org.springframework.context.annotation.Configuration;
    import org.springframework.web.client.RestClient;
    import static com.github.tomakehurst.wiremock.client.WireMock.*;
    import static org.junit.jupiter.api.Assertions.assertEquals;
    @SpringBootTest(classes = ContractTest.Config.class)
    @AutoConfigureWireMock(port = 0)
    class ContractTest {
        @Configuration static class Config {}
        @Value("${wiremock.server.port}") int port;
        @Test void stub() {
            System.out.println("OBSERVE WireMock JAR=" + com.github.tomakehurst.wiremock.WireMockServer.class.getProtectionDomain().getCodeSource().getLocation().getPath().replaceAll(".*/", ""));
            stubFor(get("/users/1").willReturn(okJson("{}")));
            assertEquals("{}", RestClient.create("http://localhost:" + port).get().uri("/users/1").retrieve().body(String.class));
        }
    }
""".trimIndent() + "\n"

fun spring() {
    val skill = flat(read(code.resolve("SKILL.md")))
    val pitfalls = flat(read(pitfallsFile))
    val jettyMessage = "Jetty 11 is not present and no suitable HttpServerFactory extension was found"
    check("`$jettyMessage`" in skill && "`$jettyMessage`" in pitfalls, "wiremock-code and pitfalls.md should quote the Jetty message")

    // The three artifacts under the Spring Boot parent.
    for (boot in listOf(boot3, boot4)) {
        for (name in listOf("wiremock", "wiremock-standalone", "wiremock-jetty12")) {
            val dir = mavenProject("plain-$boot-$name", boot, "", dependency("org.wiremock", name, w3), mapOf("PlainTest" to plainTest))
            val result = mvnTest(dir)
            val plainReport = report(dir, "PlainTest")
            if (name == "wiremock") {
                check(jettyMessage in plainReport, "org.wiremock:wiremock should not start on Spring Boot $boot:\n${result.tail()}")
            } else {
                check(passed(plainReport), "$name should work on Spring Boot $boot:\n${result.tail()}")
            }
        }
    }
    testedOn(pitfallsFile, "`org.wiremock:wiremock` 3 with Spring Boot 3 or 4", boot3, boot4)

    // wiremock-spring-boot with the example of patterns.md.
    val example = block(read(patternsFile), "// wiremock-spring-boot")
    val unmatched = example.replace("class UserServiceTest", "class UnmatchedTest").replace("UserServiceTest.Clients", "UnmatchedTest.Clients")
        .replaceFirst(
            Regex("(?s)(@Test\\s+void findsUser\\(\\) \\{)"),
            "@Test\n    void callsAnUnknownPath() {\n        try { userClient.get().uri(\"/unknown\").retrieve().toBodilessEntity(); } catch (Exception expected) { }\n    }\n\n    \$1",
        )
    val silent = unmatched.replace("class UnmatchedTest", "class SilentTest").replace("UnmatchedTest.Clients", "SilentTest.Clients")
        .replaceFirst(Regex("(?s)@AfterEach\\s+void noUnmatchedRequests\\(\\) \\{[^}]*}"), "")
    for (boot in listOf(boot3, boot4)) {
        val dir = mavenProject(
            "spring-wiremock-$boot", boot, "", dependency("org.wiremock.integrations", "wiremock-spring-boot", springWiremock),
            mapOf("UserServiceTest" to example, "UnmatchedTest" to unmatched, "SilentTest" to silent, "DefaultsTest" to defaultsTest),
        )
        val result = mvnTest(dir)
        check(passed(report(dir, "UserServiceTest")), "The Spring Boot example should pass on Spring Boot $boot:\n${result.tail()}")
        check(unmatchedMessage in report(dir, "UnmatchedTest"), "checkForUnmatchedRequests() should fail the Spring test on Spring Boot $boot:\n${report(dir, "UnmatchedTest")}")
        check(passed(report(dir, "SilentTest")), "wiremock-spring-boot should not fail on an unmatched request on Spring Boot $boot")
        check(
            passed(report(dir, "DefaultsTest")) && "OBSERVE default properties=true" in result.output && "OBSERVE stub of the first test=404" in result.output,
            "wiremock-spring-boot should set the default properties, configure the static DSL and reset on Spring Boot $boot:\n${result.tail()}",
        )
    }
    val patterns = flat(read(patternsFile))
    check("It works with Spring Boot 3.5 and 4.2." in patterns, "patterns.md should name the tested Spring Boot versions")
    check("Without `@ConfigureWireMock`, it sets `wiremock.server.baseUrl` and `wiremock.server.port`." in patterns, "patterns.md should name the default properties")

    // Spring Cloud Contract 4.3 brings WireMock 2.35.2, and fails next to WireMock 3.
    val cloud = "<dependencyManagement><dependencies>" +
        dependency("org.springframework.cloud", "spring-cloud-dependencies", "2025.0.3").replace("<scope>test</scope>", "<type>pom</type><scope>import</scope>") +
        "</dependencies></dependencyManagement>"
    val contract = "<dependency><groupId>org.springframework.cloud</groupId><artifactId>spring-cloud-contract-wiremock</artifactId><scope>test</scope></dependency>"
    val alone = mavenProject("contract-alone", boot3, cloud, contract, mapOf("ContractTest" to contractTest))
    val aloneResult = mvnTest(alone)
    check(
        passed(report(alone, "ContractTest")) && "OBSERVE WireMock JAR=wiremock-jre8-standalone-$w2.jar" in aloneResult.output,
        "Spring Cloud Contract 4.3.4 should run WireMock $w2:\n${aloneResult.tail()}",
    )
    val both = mavenProject("contract-and-wiremock-3", boot3, cloud, dependency("org.wiremock", "wiremock-standalone", w3) + contract, mapOf("ContractTest" to contractTest))
    mvnTest(both)
    val error = quote(pitfalls, "the context fails: ")
    check(error.replace("NoSuchMethodError: ", "") in report(both, "ContractTest"), "Spring Cloud Contract next to WireMock 3 should fail with $error")
    check("`$error`" in flat(read(upgrade.resolve("references/from-spring-cloud-contract.md"))), "from-spring-cloud-contract.md should quote the same error")
    testedOn(pitfallsFile, "Spring Cloud Contract WireMock 4.x", boot3)
}

fun dependency(group: String, artifact: String, version: String) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version><scope>test</scope></dependency>"

fun mavenProject(name: String, boot: String, management: String, dependencies: String, tests: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir.resolve("src/test/java/demo"))
    dir.resolve("pom.xml").writeText(
        """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>BOOT</version><relativePath/></parent>
          <groupId>demo</groupId><artifactId>NAME</artifactId><version>1.0</version>
          <properties><java.version>21</java.version></properties>
          MANAGEMENT
          <dependencies>
            <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
            <dependency><groupId>org.springframework</groupId><artifactId>spring-web</artifactId></dependency>
            DEPENDENCIES
          </dependencies>
        </project>
        """.trimIndent().plus("\n").replace("BOOT", boot).replace("NAME", name).replace("MANAGEMENT", management).replace("DEPENDENCIES", dependencies),
    )
    for ((test, source) in tests) dir.resolve("src/test/java/demo/$test.java").writeText(source)
    return dir
}

fun mvnTest(dir: Path): Result =
    exec(dir, listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true", "test"))

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-demo.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report)

// ---------------------------------------------------------------- JUnit runs

data class JUnitResult(val compiled: Boolean, val output: String) {
    fun passed(): Int = Regex("\\[\\s+(\\d+) tests successful").find(output)?.groupValues?.get(1)?.toInt() ?: 0

    fun failed(): Int = Regex("\\[\\s+(\\d+) tests failed").find(output)?.groupValues?.get(1)?.toInt() ?: 0

    fun passedTest(method: String): Boolean = output.lines().any { "$method(" in it && "✔" in it }

    fun failedTest(method: String, message: String): Boolean = output.lines().any { "$method(" in it && "✘" in it && message in it }

    fun observations(): Map<String, String> {
        val seen = LinkedHashMap<String, String>()
        output.lines().filter { it.startsWith("OBSERVE ") }.forEach { seen[it.substring(8, it.indexOf('='))] = it.substring(it.indexOf('=') + 1) }
        return seen
    }

    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

/** Compiles a Java or Kotlin source against a WireMock version and runs its tests with the console launcher. */
fun junit(version: String, name: String, source: String, kotlin: Boolean): JUnitResult {
    val dir = Files.createDirectories(work.resolve("junit-$version-$name"))
    val file = dir.resolve(if (kotlin) "$name.kt" else "$name.java").also { it.writeText(source) }
    val classes = Files.createDirectories(dir.resolve("classes"))
    val libraries = classPaths.getValue(version).toMutableList()
    libraries += console
    if (kotlin) libraries += kotlinLibraries
    val classPath = classPath(libraries)
    val compileProblems = if (kotlin) {
        val compiler = exec(
            dir,
            listOf(
                System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp", classPath(kotlinCompiler + kotlinLibraries),
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-cp", classPath, "-d", classes.toString(), file.toString(),
            ),
        )
        if (compiler.exit == 0) "" else compiler.output
    } else {
        val output = ByteArrayOutputStream()
        val exit = ToolProvider.getSystemJavaCompiler().run(null, output, output, "--release", "17", "-proc:none", "-cp", classPath, "-d", classes.toString(), file.toString())
        if (exit == 0) "" else output.toString()
    }
    if (compileProblems.isNotEmpty()) return JUnitResult(false, compileProblems)
    val result = exec(
        dir,
        listOf(
            System.getProperty("java.home") + "/bin/java", "-cp", classPath + File.pathSeparator + classes,
            "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-class-path", classes.toString(), "--details", "tree",
            "--disable-ansi-colors", "--disable-banner",
        ),
    )
    return JUnitResult(true, result.output)
}

fun observe(seen: Map<String, String>, version: String, key: String, expected: String) {
    check(expected == seen[key], "On WireMock $version, $key should be $expected, is ${seen[key]}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/wiremock")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val status = send(url).statusCode()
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    val log = dir.resolve("log-${System.nanoTime()}.txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun classPath(jars: List<Jar>): String = jars.joinToString(File.pathSeparator) { it.file.toString() }

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before]. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

fun block(markdown: String, marker: String): String =
    Regex("```\\w*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun text(html: String): String = html.replace(Regex("(?s)<script.*?</script>|<style.*?</style>"), "").replace(Regex("<[^>]+>"), " ").replace("&nbsp;", " ")
    .replace("&#8217;", "'").replace("&#39;", "'").replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.toList()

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

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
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
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun get(url: String): String {
    val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

/** A JAR with a SHA-256 is checked; metadata is loaded again once a day. */
fun download(jar: Jar): Path {
    val file = download(jar.path)
    if (jar.sha256 != null) {
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
        if (actual != jar.sha256) {
            Files.delete(file)
            throw IOException("Wrong SHA-256 for $file")
        }
    }
    return file
}

fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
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

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-wiremock")
for (jar in listOf(wiremock2, wiremock3, wiremock4, junit5For4, console) + kotlinLibraries + kotlinCompiler) download(jar)
versions()
examples()
behavior()
unmatched()
resets()
templates()
upgrades()
spring()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
