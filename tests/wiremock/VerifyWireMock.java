import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;

/**
 * Checks the wiremock plugin. Run from the repository root with JDK 21 or newer: {@code java tests/wiremock/VerifyWireMock.java}
 *
 * <p>It reads WireMock, wiremock-spring-boot, Spring Cloud Contract and the Spring Cloud release trains from Maven Central
 * and compares them with the skills. It runs the examples in {@code patterns.md} on WireMock 3.13 and 4.0 beta, and a probe
 * for each pitfall on WireMock 2.35, 3.13 and 4.0 beta, with the JUnit console launcher and a Kotlin compiler. Then it
 * builds Spring Boot 3.5 and 4.2 projects with Maven: the WireMock artifacts, wiremock-spring-boot with the Spring Boot
 * example, and Spring Cloud Contract. Everything is cached in {@code $TMPDIR/verify-wiremock}, with its own local Maven
 * repository, so {@code ~/.m2} stays as it is.
 */
class VerifyWireMock {
    static final Path CODE = Path.of("plugins/wiremock/skills/wiremock-code");
    static final Path UPGRADE = Path.of("plugins/wiremock/skills/wiremock-upgrade");
    static final Path PATTERNS = CODE.resolve("references/patterns.md");
    static final Path PITFALLS = CODE.resolve("references/pitfalls.md");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-wiremock");
    static final Path REPO = CACHE.resolve("repository");
    static final List<String> PROBLEMS = new ArrayList<>();
    static final List<String> NOTES = new ArrayList<>();
    static int checks;
    static Path work;

    /** The versions that the skills name. */
    static final String W2 = "2.35.2", W3 = "3.13.3", W4 = "4.0.0-beta.47";
    static final String BOOT3 = "3.5.16", BOOT4 = "4.2.1", SPRING_WIREMOCK = "4.4.5", MAVEN = "3.9.16";

    record Jar(String path, String sha256) {
        Path file() {
            return CACHE.resolve(path.substring(path.lastIndexOf('/') + 1));
        }
    }

    static Jar jar(String group, String artifact, String version, String sha256) {
        return new Jar(group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version + ".jar", sha256);
    }

    static final Jar WIREMOCK_2 = jar("com.github.tomakehurst", "wiremock-jre8-standalone", W2, "be5a09bacc11965758137944998893ae005a6c79c139ec6f8f5b3279c1e5a669");
    static final Jar WIREMOCK_3 = jar("org.wiremock", "wiremock-standalone", W3, "baf145ab716e450b541d29e991d15bd9d54a413ef443c526b0db1298cef6b5ac");
    static final Jar WIREMOCK_4 = jar("org.wiremock", "wiremock-standalone", W4, "bf9f97b5d797f742eac4c7d420ed513bbaa95602f81b7b018b9c03fd31e57e70");
    static final Jar JUNIT5_4 = jar("org.wiremock", "wiremock-junit5", W4, "1c9e091ff09f4641f88011071b89ba92583258caadcc9b3339b62f0ee786941d");
    static final Jar CONSOLE = jar("org.junit.platform", "junit-platform-console-standalone", "6.1.3", "e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec");
    static final List<Jar> KOTLIN_LIBRARIES = List.of(
            jar("org.jetbrains.kotlin", "kotlin-stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
            jar("org.jetbrains.kotlin", "kotlin-reflect", "2.2.21", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"));
    static final List<Jar> KOTLIN_COMPILER = List.of(
            jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
            jar("org.jetbrains.kotlin", "kotlin-script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
            jar("org.jetbrains", "annotations", "13.0", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
            jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"));

    /** The class path of each WireMock version; "4-core" is WireMock 4 without its JUnit module. */
    static final Map<String, List<Jar>> CLASSPATHS = Map.of(
            "2", List.of(WIREMOCK_2), "3", List.of(WIREMOCK_3), "4", List.of(WIREMOCK_4, JUNIT5_4), "4-core", List.of(WIREMOCK_4));

    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() < 21) {
            System.err.println("Run this with JDK 21 or newer.");
            System.exit(2);
        }
        Files.createDirectories(REPO);
        work = Files.createTempDirectory("verify-wiremock");
        for (var jar : Stream.of(List.of(WIREMOCK_2, WIREMOCK_3, WIREMOCK_4, JUNIT5_4, CONSOLE), KOTLIN_LIBRARIES, KOTLIN_COMPILER).flatMap(List::stream).toList()) {
            download(jar);
        }
        versions();
        examples();
        behavior();
        unmatched();
        resets();
        templates();
        upgrades();
        spring();
        links();
        NOTES.forEach(n -> System.out.println("NOTE: " + n));
        PROBLEMS.forEach(System.out::println);
        System.out.println(checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    // ---------------------------------------------------------------- versions

    static void versions() throws Exception {
        var skill = flat(read(CODE.resolve("SKILL.md")));
        var all = versionsOf("org/wiremock/wiremock");
        var stable = all.stream().filter(v -> v.matches("\\d+\\.\\d+\\.\\d+")).toList();
        var newest3 = newest(stable, "3.");
        if (!newest3.equals(W3)) NOTES.add("WireMock " + newest3 + " is out, the skills name " + W3);
        stable.stream().filter(v -> v.startsWith("4.")).findFirst().ifPresent(v -> NOTES.add("WireMock " + v + " is released: update to-4.md and the tables"));
        var newestBeta = all.stream().filter(v -> v.startsWith("4.0.0-beta.")).max((a, b) -> Integer.compare(beta(a), beta(b))).orElseThrow();
        if (!newestBeta.equals(W4)) NOTES.add("WireMock " + newestBeta + " is out, the skills name " + W4);
        var newest2 = newest(versionsOf("com/github/tomakehurst/wiremock-jre8").stream().filter(v -> v.matches("2\\.\\d+\\.\\d+")).toList(), "2.");
        check(newest2.equals(W2), "The newest WireMock 2 is " + newest2 + ", the skills name " + W2);
        var spring = newest(versionsOf("org/wiremock/integrations/wiremock-spring-boot").stream().filter(v -> v.matches("[\\d.]+")).toList(), "");
        if (!spring.equals(SPRING_WIREMOCK)) NOTES.add("wiremock-spring-boot " + spring + " is out, the skills name " + SPRING_WIREMOCK);
        check(skill.contains("`org.wiremock.integrations:wiremock-spring-boot` " + SPRING_WIREMOCK + ", which brings `wiremock-jetty12`"), "wiremock-code should name wiremock-spring-boot " + SPRING_WIREMOCK);
        for (var boot : List.of(BOOT3, BOOT4)) {
            var line = boot.substring(0, boot.lastIndexOf('.') + 1);
            var newest = newest(versionsOf("org/springframework/boot/spring-boot-starter-parent").stream().filter(v -> v.matches("[\\d.]+")).toList(), line);
            if (!newest.equals(boot)) NOTES.add("Spring Boot " + newest + " is out, the test uses " + boot);
        }

        // The Java and Jetty of each artifact.
        var jetty12 = download(jar("org.wiremock", "wiremock-jetty12", W3, null));
        String[][] rows = {
                {W2, "`com.github.tomakehurst:wiremock-jre8`, `-standalone`", WIREMOCK_2.file().toString(), "com/github/tomakehurst/wiremock-jre8/" + W2 + "/wiremock-jre8-" + W2 + ".pom"},
                {W3, "`org.wiremock:wiremock`, `-standalone`", WIREMOCK_3.file().toString(), "org/wiremock/wiremock/" + W3 + "/wiremock-" + W3 + ".pom"},
                {W3, "`org.wiremock:wiremock-jetty12`", jetty12.toString(), "org/wiremock/wiremock-jetty12/" + W3 + "/wiremock-jetty12-" + W3 + ".pom"},
                {W4, "`org.wiremock:wiremock`, `-standalone`, with `wiremock-junit5`", WIREMOCK_4.file().toString(), "org/wiremock/wiremock/" + W4 + "/wiremock-" + W4 + ".pom"},
        };
        for (var row : rows) {
            var java = javaOf(Path.of(row[2]));
            var jetty = jettyOf(read(download(row[3])));
            var expected = "| " + row[0] + " | " + row[1] + " | " + java + " | " + jetty + " |";
            check(skill.contains(expected), "wiremock-code should have the row " + expected);
        }
        check(read(download("org/wiremock/integrations/wiremock-spring-boot/" + SPRING_WIREMOCK + "/wiremock-spring-boot-" + SPRING_WIREMOCK + ".pom"))
                .matches("(?s).*<artifactId>wiremock-jetty12</artifactId>\\s*<version>" + Pattern.quote(W3) + "</version>.*"), "wiremock-spring-boot should bring wiremock-jetty12 " + W3);

        // Spring Cloud Contract and the release trains.
        var contract = flat(read(UPGRADE.resolve("references/from-spring-cloud-contract.md")));
        check(contractOf("2025.0.3").equals("4.3.4") && contractOf("2025.1.2").equals("5.0.3") && contractOf("2025.1.3").isEmpty() && contractOf(newestTrain()).isEmpty(),
                "The release trains should manage Spring Cloud Contract 4.3.4, 5.0.3, and nothing from 2025.1.3");
        check(contract.contains("2025.0.3 still manages 4.3.4, 2025.1.2 manages 5.0.3, and 2025.1.3 and newer manage nothing"), "from-spring-cloud-contract.md should name the release trains");
        check(wiremockOf("4.3.4").equals("com.github.tomakehurst:wiremock-jre8-standalone " + W2), "Spring Cloud Contract 4.3.4 should bring wiremock-jre8-standalone " + W2);
        check(wiremockOf("5.0.3").equals("org.wiremock:wiremock-standalone 3.13.2"), "Spring Cloud Contract 5.0.3 should bring wiremock-standalone 3.13.2");
        check(contract.contains("| 4.3.x | 3.5 | `com.github.tomakehurst:wiremock-jre8-standalone` 2.35.2 |") && contract.contains("| 5.0.x | 4.0 | `org.wiremock:wiremock-standalone` 3.13.2 |"),
                "from-spring-cloud-contract.md should name the WireMock of each Spring Cloud Contract");
        check(text(get("https://spring.io/blog/2026/07/06/spring-cloud-contract-transition-to-stubbornsh")).contains("Spring Cloud Contract will be removed from all future Spring Cloud release trains"),
                "The Spring blog should say that Spring Cloud Contract leaves the release trains");
        check(text(get("https://stubborn.sh/transition-guide/")).contains("sh.stubborn:stubborn-contract-dependencies"), "The Stubborn guide should name its BOM");
    }

    static int beta(String version) {
        return Integer.parseInt(version.substring(version.lastIndexOf('.') + 1));
    }

    /** The Java version of the classes of a JAR, from the class file major version. */
    static int javaOf(Path jar) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var entry = zip.stream().filter(e -> e.getName().startsWith("com/github/tomakehurst/wiremock/") && e.getName().endsWith(".class")).findFirst().orElseThrow();
            var bytes = zip.getInputStream(entry).readNBytes(8);
            return (((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff)) - 44;
        }
    }

    /** The major and minor version of the Jetty BOM in a POM: 9.4, 11 or 12.1. */
    static String jettyOf(String pom) {
        var matcher = Pattern.compile("<artifactId>jetty-bom</artifactId>\\s*<version>(\\d+)\\.(\\d+)").matcher(pom);
        if (!matcher.find()) return "none";
        return matcher.group(1).equals("11") ? "11" : matcher.group(1) + "." + matcher.group(2);
    }

    static String contractOf(String train) throws Exception {
        var matcher = Pattern.compile("<spring-cloud-contract.version>([^<]+)<").matcher(read(download("org/springframework/cloud/spring-cloud-dependencies/" + train + "/spring-cloud-dependencies-" + train + ".pom")));
        return matcher.find() ? matcher.group(1) : "";
    }

    static String newestTrain() throws Exception {
        return newest(versionsOf("org/springframework/cloud/spring-cloud-dependencies").stream().filter(v -> v.matches("\\d{4}\\.\\d+\\.\\d+")).toList(), "");
    }

    static String wiremockOf(String contract) throws Exception {
        var pom = read(download("org/springframework/cloud/spring-cloud-contract-wiremock/" + contract + "/spring-cloud-contract-wiremock-" + contract + ".pom"));
        var matcher = Pattern.compile("<groupId>([^<]+)</groupId>\\s*<artifactId>(wiremock[^<]*)</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        return matcher.find() ? matcher.group(1) + ":" + matcher.group(2) + " " + matcher.group(3) : "none";
    }

    // ---------------------------------------------------------------- examples

    /** Each block that starts with "// wiremock: 3" runs on WireMock 3 and 4. */
    static void examples() throws Exception {
        var blocks = Pattern.compile("(?s)```(java|kotlin)\\n(// wiremock: (\\d)\\n.*?)```").matcher(read(PATTERNS));
        int count = 0;
        while (blocks.find()) {
            count++;
            boolean kotlin = blocks.group(1).equals("kotlin");
            for (var version : List.of("3", "4")) {
                if (Integer.parseInt(blocks.group(3)) > Integer.parseInt(version)) continue;
                var result = junit(version, "Example" + count, blocks.group(2), kotlin);
                check(result.passed() > 0 && result.failed() == 0, "Example " + count + " of patterns.md should pass on WireMock " + version + ":\n" + result.tail());
            }
        }
        check(count == 4, "patterns.md should have 4 examples for WireMock 3, has " + count);
    }

    // ---------------------------------------------------------------- probes

    static final String IMPORTS = """
            import com.github.tomakehurst.wiremock.WireMockServer;
            import com.github.tomakehurst.wiremock.client.VerificationException;
            import com.github.tomakehurst.wiremock.http.Fault;
            import com.github.tomakehurst.wiremock.junit5.*;
            import org.junit.jupiter.api.*;
            import org.junit.jupiter.api.extension.RegisterExtension;
            import static com.github.tomakehurst.wiremock.client.WireMock.*;
            import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
            import static org.junit.jupiter.api.Assertions.*;
            """;

    static final String HELPERS = """
            final class Http {
                static final java.net.http.HttpClient CLIENT = java.net.http.HttpClient.newHttpClient();
                static java.net.http.HttpResponse<String> get(String url) throws Exception {
                    return CLIENT.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                }
                static java.net.http.HttpResponse<String> post(String url, String json) throws Exception {
                    return CLIENT.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.replace('\\'', '"'))).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                }
                static void out(String key, Object value) {
                    System.out.println("OBSERVE " + key + "=" + value);
                }
                static String json(String text) {
                    return text.replace('\\'', '"');
                }
            }
            """;

    static final String BEHAVIOR = """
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
            """;

    static void behavior() throws Exception {
        for (var version : List.of("2", "3", "4")) {
            var result = junit(version, "Behavior", IMPORTS + BEHAVIOR + HELPERS, false);
            check(result.failed() == 0 && result.passed() == 6, "The behavior probe should pass on WireMock " + version + ":\n" + result.tail());
            var seen = result.observations();
            observe(seen, version, "urlEqualTo with a query", "404");
            observe(seen, version, "urlPathEqualTo with a query", "200");
            observe(seen, version, "two stubs", "general");
            observe(seen, version, "with priority", "priority");
            observe(seen, version, "verify after 3 requests", "passes");
            observe(seen, version, "verify exactly 1 after 3 requests", "fails");
            observe(seen, version, "template without transformer", "{{request.path}}");
            observe(seen, version, "template with transformer", version.equals("2") ? "{{request.path}}" : "/templated");
            observe(seen, version, "equalToJson and an extra field", "404");
            observe(seen, version, "equalToJson ignoring extra elements", "200");
            observe(seen, version, "equalToJson and another array order", "404");
            observe(seen, version, "equalToJson ignoring array order", "200");
            observe(seen, version, "equalToJson and spaces", "200");
            var dsl = seen.getOrDefault("static DSL", "");
            check(dsl.contains("localhost:8080") && dsl.contains("Connection refused"), "On WireMock " + version + ", the static DSL should talk to localhost:8080: " + dsl);
        }
        testedOn(PITFALLS, "`verify(postRequestedFor(...))`", "2", "3", "4");
        testedOn(PITFALLS, "`{{...}}` in a body without", "3", "4");
        testedOn(PITFALLS, "`withTransformers(\"response-template\")` on WireMock 2", "2");
        testedOn(PITFALLS, "Two stubs match the same request", "2", "3", "4");
        testedOn(PITFALLS, "`urlEqualTo(\"/users\")` and a query", "2", "3", "4");
        testedOn(PITFALLS, "`equalToJson` and a field", "2", "3", "4");
        testedOn(PITFALLS, "`equalToJson` and an array", "2", "3", "4");
        testedOn(PITFALLS, "The static `stubFor(...)`", "2", "3", "4");
        var pitfalls = flat(read(PITFALLS));
        check(pitfalls.contains("`equalToJson(json, false, true)`") && pitfalls.contains("`equalToJson(json, true, false)`"), "pitfalls.md should show both flags of equalToJson");
        check(pitfalls.contains("Spaces and line breaks in JSON do not matter for `equalToJson`."), "pitfalls.md should say that spaces do not matter");
    }

    static final String UNMATCHED = """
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
            """;

    static final String UNMATCHED_MESSAGE = "A request was unmatched by any stub mapping";

    static void unmatched() throws Exception {
        var pitfalls = flat(read(PITFALLS));
        check(pitfalls.contains("the test fails with `" + UNMATCHED_MESSAGE + "`"), "pitfalls.md should quote the message for unmatched requests");
        for (var version : List.of("2", "3", "4")) {
            var result = junit(version, "Unmatched", IMPORTS + UNMATCHED + HELPERS, false);
            check(result.passedTest("declarativeUnmatched") && result.passedTest("defaultUnmatched") && result.passedTest("serverUnmatched"),
                    "On WireMock " + version + ", @WireMockTest, a default extension and a server should pass with an unmatched request:\n" + result.tail());
            check(result.failedTest("failingUnmatched", UNMATCHED_MESSAGE) && result.failedTest("checkedUnmatched", UNMATCHED_MESSAGE),
                    "On WireMock " + version + ", failOnUnmatchedRequests(true) and checkForUnmatchedRequests() should fail the test:\n" + result.tail());
        }
        testedOn(PITFALLS, "with `@WireMockTest` or a default `WireMockExtension`", "2", "3", "4");
        testedOn(PITFALLS, "with a `WireMockServer` started by hand", "2", "3", "4", BOOT3, BOOT4);
    }

    static final String RESETS = """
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
            """;

    static void resets() throws Exception {
        for (var version : List.of("2", "3", "4")) {
            var result = junit(version, "Resets", IMPORTS + RESETS + HELPERS, false);
            check(result.failed() == 0, "The reset probe should pass on WireMock " + version + ":\n" + result.tail());
            observe(result.observations(), version, "static server, stub of the first test", "200");
            observe(result.observations(), version, "reset server, stub of the first test", "404");
            observe(result.observations(), version, "extension, stub of the first test", "404");
        }
        testedOn(PITFALLS, "One `WireMockServer` in a static field", "2", "3", "4");
    }

    static void templates() throws Exception {
        var registered = """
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
                """;
        var result2 = junit("2", "Registered", IMPORTS + registered + HELPERS, false);
        observe(result2.observations(), "2", "registered transformer", "/templated");
        var result3 = junit("3", "Registered", IMPORTS + registered + HELPERS, false);
        check(!result3.compiled() && result3.output().contains("ResponseTemplateTransformer"), "new ResponseTemplateTransformer(false) should not compile on WireMock 3");
        check(flat(read(PATTERNS)).contains("`wireMockConfig().extensions(new ResponseTemplateTransformer(false))`") && flat(read(PITFALLS)).contains("`wireMockConfig().extensions(new ResponseTemplateTransformer(false))`"),
                "patterns.md and pitfalls.md should show how WireMock 2 registers templates");
        check(flat(read(UPGRADE.resolve("references/to-3.md"))).contains("`new ResponseTemplateTransformer(false)` does not compile"), "to-3.md should say that the constructor does not compile");

        var global = """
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
                """;
        for (var version : List.of("3", "4")) observe(junit(version, "Global", IMPORTS + global + HELPERS, false).observations(), version, "global templating", "/plain");
    }

    // ---------------------------------------------------------------- upgrades

    static void upgrades() throws Exception {
        var to3 = flat(read(UPGRADE.resolve("references/to-3.md")));
        var to4 = flat(read(UPGRADE.resolve("references/to-4.md")));

        // Deprecated extension interfaces, and the V2 interfaces.
        var deprecation = """
                class DeprecationTest {
                    @Test void deprecated() {
                        Http.out("V1 deprecated", com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformer.class.isAnnotationPresent(Deprecated.class)
                                && com.github.tomakehurst.wiremock.extension.ResponseTransformer.class.isAnnotationPresent(Deprecated.class));
                        Http.out("V2", com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2.class.getSimpleName());
                    }
                }
                """;
        for (var version : List.of("3", "4")) {
            var seen = junit(version, "Deprecation", IMPORTS + deprecation + HELPERS, false).observations();
            observe(seen, version, "V1 deprecated", "true");
            observe(seen, version, "V2", "ResponseDefinitionTransformerV2");
        }
        check(to3.contains("`ResponseDefinitionTransformerV2`") && to4.contains("`ResponseDefinitionTransformerV2`"), "to-3.md and to-4.md should name the V2 interfaces");

        // The main class of the standalone JAR.
        try (var jar = new JarFile(WIREMOCK_3.file().toFile())) {
            check("wiremock.Run".equals(jar.getManifest().getMainAttributes().getValue("Main-Class")), "The main class of wiremock-standalone 3 should be wiremock.Run");
        }
        check(to3.contains("The main class of the standalone JAR is `wiremock.Run`"), "to-3.md should name the main class");

        // WireMock 4 has the JUnit classes in their own artifacts.
        var entries = entries(WIREMOCK_4.file());
        check(entries.stream().noneMatch(e -> e.startsWith("com/github/tomakehurst/wiremock/junit5/")) && !entries.contains("com/github/tomakehurst/wiremock/junit/WireMockRule.class"),
                "wiremock-standalone 4 should have neither the JUnit 5 extension nor the JUnit 4 rule");
        var junit4 = download(jar("org.wiremock", "wiremock-junit4", W4, null));
        check(entries(junit4).contains("com/github/tomakehurst/wiremock/junit/WireMockRule.class"), "wiremock-junit4 4 should have WireMockRule");
        check(entries(JUNIT5_4.file()).contains("com/github/tomakehurst/wiremock/junit5/WireMockExtension.class"), "wiremock-junit5 4 should have WireMockExtension");
        var declarative = "@WireMockTest class OnlyCoreTest { @Test void works(WireMockRuntimeInfo wm) {} }\n";
        var core = junit("4-core", "OnlyCore", IMPORTS + declarative + HELPERS, false);
        check(!core.compiled() && core.output().contains(quote(to4, "are in their own artifact: ")), "Without wiremock-junit5, WireMock 4 should not compile a JUnit test:\n" + core.tail());
        check(junit("4", "WithJunit", IMPORTS + declarative + HELPERS, false).passed() == 1, "With wiremock-junit5, WireMock 4 should run a JUnit test");

        // jettySettings() and the Jetty server factory.
        var jettySettings = "class JettyTest { @Test void settings() { Http.out(\"jetty\", wireMockConfig().jettySettings()); } }\n";
        check(junit("3", "JettySettings", IMPORTS + jettySettings + HELPERS, false).compiled(), "jettySettings() should compile on WireMock 3");
        check(!junit("4", "JettySettings", IMPORTS + jettySettings + HELPERS, false).compiled(), "jettySettings() should not compile on WireMock 4");
        var factoryMatcher = Pattern.compile("`(wireMockConfig\\(\\)\\.extensions\\(new JettyHttpServerFactory\\([^`]+\\)\\))`").matcher(to4);
        var factory = factoryMatcher.find() ? factoryMatcher.group(1) : "missing()";
        var factoryProbe = """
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
                """.replace("FACTORY", factory);
        observe(junit("4", "Factory", factoryProbe.lines().filter(l -> l.startsWith("import")).collect(Collectors.joining("\n")) + "\n" + IMPORTS
                + factoryProbe.lines().filter(l -> !l.startsWith("import")).collect(Collectors.joining("\n")) + "\n" + HELPERS, false).observations(), "4", "factory", "jetty");

        // Immutable stub mappings.
        var setter = "class SetterTest { @Test void setter() { var m = get(\"/a\").willReturn(ok()).build(); m.setRequest(m.getRequest()); } }\n";
        check(junit("3", "Setter", IMPORTS + setter + HELPERS, false).compiled(), "StubMapping.setRequest should compile on WireMock 3");
        check(!junit("4", "Setter", IMPORTS + setter + HELPERS, false).compiled(), "StubMapping.setRequest should not compile on WireMock 4");
        var transformMatcher = Pattern.compile("`(stubMapping\\.transform\\([^`]+\\))`").matcher(to4);
        var transform = transformMatcher.find() ? transformMatcher.group(1) : "missing()";
        var transformProbe = "class TransformTest { @Test void transform() { var stubMapping = get(\"/a\").willReturn(ok()).build(); var pattern = stubMapping.getRequest(); "
                + "Http.out(\"transform\", " + transform + ".getRequest().equals(pattern)); } }\n";
        observe(junit("4", "Transform", IMPORTS + transformProbe + HELPERS, false).observations(), "4", "transform", "true");

        // Two Content-Type headers, and mapping files with uuid.
        var files = Files.createDirectories(work.resolve("files/mappings")).getParent();
        Files.writeString(files.resolve("mappings/user.json"), """
                {
                  "id": "0b8c3b4e-1d2a-4f5e-9a6b-7c8d9e0f1a2b",
                  "uuid": "0b8c3b4e-1d2a-4f5e-9a6b-7c8d9e0f1a2b",
                  "request": { "method": "GET", "url": "/users/1" },
                  "response": { "status": 200, "body": "from file" }
                }
                """);
        var headers = """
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
                """.replace("FILES", files.toString().replace("\\", "\\\\"));
        for (var version : List.of("3", "4")) {
            var seen = junit(version, "Headers", IMPORTS + headers + HELPERS, false).observations();
            observe(seen, version, "two content types", version.equals("3") ? "[application/json]" : "[text/plain, application/json]");
            observe(seen, version, "mapping file with uuid", "from file");
        }
        check(to4.contains("A stub with two `Content-Type` headers sends both. WireMock 3 sent only the last one"), "to-4.md should describe two Content-Type headers");
        check(to4.contains("Files with `uuid` still load"), "to-4.md should say that files with uuid still load");
        check(to4.contains("4.0.0-beta.47 in December 2026"), "to-4.md should name the newest beta");
    }

    // ---------------------------------------------------------------- Spring Boot

    static final String PLAIN_TEST = """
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
            """;

    static final String DEFAULTS_TEST = """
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
            """;

    static final String CONTRACT_TEST = """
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
            """;

    static void spring() throws Exception {
        var skill = flat(read(CODE.resolve("SKILL.md")));
        var pitfalls = flat(read(PITFALLS));
        var jettyMessage = "Jetty 11 is not present and no suitable HttpServerFactory extension was found";
        check(skill.contains("`" + jettyMessage + "`") && pitfalls.contains("`" + jettyMessage + "`"), "wiremock-code and pitfalls.md should quote the Jetty message");

        // The three artifacts under the Spring Boot parent.
        for (var boot : List.of(BOOT3, BOOT4)) {
            for (var artifact : List.of("wiremock", "wiremock-standalone", "wiremock-jetty12")) {
                var dir = mavenProject("plain-" + boot + "-" + artifact, boot, "", dependency("org.wiremock", artifact, W3), Map.of("PlainTest", PLAIN_TEST));
                var result = mvnTest(dir);
                var report = report(dir, "PlainTest");
                if (artifact.equals("wiremock")) check(report.contains(jettyMessage), "org.wiremock:wiremock should not start on Spring Boot " + boot + ":\n" + result.tail());
                else check(passed(report), artifact + " should work on Spring Boot " + boot + ":\n" + result.tail());
            }
        }
        testedOn(PITFALLS, "`org.wiremock:wiremock` 3 with Spring Boot 3 or 4", BOOT3, BOOT4);

        // wiremock-spring-boot with the example of patterns.md.
        var example = block(read(PATTERNS), "// wiremock-spring-boot");
        var unmatched = example.replace("class UserServiceTest", "class UnmatchedTest").replace("UserServiceTest.Clients", "UnmatchedTest.Clients")
                .replaceFirst("(?s)(@Test\\s+void findsUser\\(\\) \\{)", "@Test\n    void callsAnUnknownPath() {\n        try { userClient.get().uri(\"/unknown\").retrieve().toBodilessEntity(); } catch (Exception expected) { }\n    }\n\n    $1");
        var silent = unmatched.replace("class UnmatchedTest", "class SilentTest").replace("UnmatchedTest.Clients", "SilentTest.Clients")
                .replaceFirst("(?s)@AfterEach\\s+void noUnmatchedRequests\\(\\) \\{[^}]*}", "");
        for (var boot : List.of(BOOT3, BOOT4)) {
            var dir = mavenProject("spring-wiremock-" + boot, boot, "", dependency("org.wiremock.integrations", "wiremock-spring-boot", SPRING_WIREMOCK),
                    Map.of("UserServiceTest", example, "UnmatchedTest", unmatched, "SilentTest", silent, "DefaultsTest", DEFAULTS_TEST));
            var result = mvnTest(dir);
            check(passed(report(dir, "UserServiceTest")), "The Spring Boot example should pass on Spring Boot " + boot + ":\n" + result.tail());
            check(report(dir, "UnmatchedTest").contains(UNMATCHED_MESSAGE), "checkForUnmatchedRequests() should fail the Spring test on Spring Boot " + boot + ":\n" + report(dir, "UnmatchedTest"));
            check(passed(report(dir, "SilentTest")), "wiremock-spring-boot should not fail on an unmatched request on Spring Boot " + boot);
            check(passed(report(dir, "DefaultsTest")) && result.output().contains("OBSERVE default properties=true") && result.output().contains("OBSERVE stub of the first test=404"),
                    "wiremock-spring-boot should set the default properties, configure the static DSL and reset on Spring Boot " + boot + ":\n" + result.tail());
        }
        var patterns = flat(read(PATTERNS));
        check(patterns.contains("It works with Spring Boot 3.5 and 4.2."), "patterns.md should name the tested Spring Boot versions");
        check(patterns.contains("Without `@ConfigureWireMock`, it sets `wiremock.server.baseUrl` and `wiremock.server.port`."), "patterns.md should name the default properties");

        // Spring Cloud Contract 4.3 brings WireMock 2.35.2, and fails next to WireMock 3.
        var cloud = "<dependencyManagement><dependencies>" + dependency("org.springframework.cloud", "spring-cloud-dependencies", "2025.0.3").replace("<scope>test</scope>", "<type>pom</type><scope>import</scope>")
                + "</dependencies></dependencyManagement>";
        var contract = "<dependency><groupId>org.springframework.cloud</groupId><artifactId>spring-cloud-contract-wiremock</artifactId><scope>test</scope></dependency>";
        var alone = mavenProject("contract-alone", BOOT3, cloud, contract, Map.of("ContractTest", CONTRACT_TEST));
        var aloneResult = mvnTest(alone);
        check(passed(report(alone, "ContractTest")) && aloneResult.output().contains("OBSERVE WireMock JAR=wiremock-jre8-standalone-" + W2 + ".jar"),
                "Spring Cloud Contract 4.3.4 should run WireMock " + W2 + ":\n" + aloneResult.tail());
        var both = mavenProject("contract-and-wiremock-3", BOOT3, cloud, dependency("org.wiremock", "wiremock-standalone", W3) + contract, Map.of("ContractTest", CONTRACT_TEST));
        mvnTest(both);
        var error = quote(pitfalls, "the context fails: ");
        check(report(both, "ContractTest").contains(error.replace("NoSuchMethodError: ", "")), "Spring Cloud Contract next to WireMock 3 should fail with " + error);
        check(flat(read(UPGRADE.resolve("references/from-spring-cloud-contract.md"))).contains("`" + error + "`"), "from-spring-cloud-contract.md should quote the same error");
        testedOn(PITFALLS, "Spring Cloud Contract WireMock 4.x", BOOT3);
    }

    static String dependency(String group, String artifact, String version) {
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId><version>" + version + "</version><scope>test</scope></dependency>";
    }

    static Path mavenProject(String name, String boot, String management, String dependencies, Map<String, String> tests) throws IOException {
        var dir = work.resolve(name);
        Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(dir.resolve("pom.xml"), """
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
                """.replace("BOOT", boot).replace("NAME", name).replace("MANAGEMENT", management).replace("DEPENDENCIES", dependencies));
        for (var test : tests.entrySet()) Files.writeString(dir.resolve("src/test/java/demo/" + test.getKey() + ".java"), test.getValue());
        return dir;
    }

    static Result mvnTest(Path dir) throws Exception {
        var command = List.of("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=" + REPO, "-Dmaven.test.failure.ignore=true", "test");
        return run(dir, command);
    }

    /** The Surefire report of a test class, or an empty string. */
    static String report(Path dir, String test) throws IOException {
        var file = dir.resolve("target/surefire-reports/TEST-demo." + test + ".xml");
        return Files.exists(file) ? read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&") : "";
    }

    static boolean passed(String report) {
        return report.matches("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*") && report.matches("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*")
                && report.matches("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*");
    }

    // ---------------------------------------------------------------- JUnit runs

    record JUnitResult(boolean compiled, String output) {
        int passed() {
            var matcher = Pattern.compile("\\[\\s+(\\d+) tests successful").matcher(output);
            return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
        }

        int failed() {
            var matcher = Pattern.compile("\\[\\s+(\\d+) tests failed").matcher(output);
            return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
        }

        boolean passedTest(String method) {
            return output.lines().anyMatch(l -> l.contains(method + "(") && l.contains("✔"));
        }

        boolean failedTest(String method, String message) {
            return output.lines().anyMatch(l -> l.contains(method + "(") && l.contains("✘") && l.contains(message));
        }

        Map<String, String> observations() {
            var seen = new LinkedHashMap<String, String>();
            output.lines().filter(l -> l.startsWith("OBSERVE ")).forEach(l -> seen.put(l.substring(8, l.indexOf('=')), l.substring(l.indexOf('=') + 1)));
            return seen;
        }

        String tail() {
            var lines = output.lines().toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 25), lines.size()));
        }
    }

    /** Compiles a Java or Kotlin source against a WireMock version and runs its tests with the console launcher. */
    static JUnitResult junit(String version, String name, String source, boolean kotlin) throws Exception {
        var dir = Files.createDirectories(work.resolve("junit-" + version + "-" + name));
        var file = Files.writeString(dir.resolve(kotlin ? name + ".kt" : name + ".java"), source);
        var classes = Files.createDirectories(dir.resolve("classes"));
        var libraries = new ArrayList<>(CLASSPATHS.get(version));
        libraries.add(CONSOLE);
        if (kotlin) libraries.addAll(KOTLIN_LIBRARIES);
        var classPath = classPath(libraries);
        String problems;
        if (kotlin) {
            var compiler = run(dir, List.of(System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp", classPath(Stream.concat(KOTLIN_COMPILER.stream(), KOTLIN_LIBRARIES.stream()).toList()),
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-cp", classPath, "-d", classes.toString(), file.toString()));
            problems = compiler.exit() == 0 ? "" : compiler.output();
        } else {
            var output = new ByteArrayOutputStream();
            int exit = ToolProvider.getSystemJavaCompiler().run(null, output, output, "--release", "17", "-proc:none", "-cp", classPath, "-d", classes.toString(), file.toString());
            problems = exit == 0 ? "" : output.toString();
        }
        if (!problems.isEmpty()) return new JUnitResult(false, problems);
        var result = run(dir, List.of(System.getProperty("java.home") + "/bin/java", "-cp", classPath + File.pathSeparator + classes,
                "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-class-path", classes.toString(), "--details", "tree",
                "--disable-ansi-colors", "--disable-banner"));
        return new JUnitResult(true, result.output());
    }

    static void observe(Map<String, String> seen, String version, String key, String expected) {
        check(expected.equals(seen.get(key)), "On WireMock " + version + ", " + key + " should be " + expected + ", is " + seen.get(key));
    }

    // ---------------------------------------------------------------- links

    static void links() throws Exception {
        var urls = new TreeSet<String>();
        try (Stream<Path> files = Files.walk(Path.of("plugins/wiremock"))) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                Pattern.compile("https://[^\\s)`>\\]\"]+").matcher(read(file)).results().map(m -> m.group().replaceAll("[.,]$", "")).forEach(urls::add);
            }
        }
        for (var url : urls) {
            var code = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            check(code == 200, "The link does not answer (" + code + "): " + url);
        }
    }

    // ---------------------------------------------------------------- helpers

    record Result(int exit, String output) {
        String tail() {
            var lines = output.lines().toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 25), lines.size()));
        }
    }

    static Result run(Path dir, List<String> command) throws Exception {
        var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().remove("MAVEN_OPTS");
        builder.environment().remove("MAVEN_ARGS");
        var log = dir.resolve("log-" + System.nanoTime() + ".txt");
        builder.redirectOutput(log.toFile());
        var process = builder.start();
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return new Result(-1, "No result after 10 minutes: " + command);
        }
        return new Result(process.exitValue(), read(log));
    }

    static String classPath(List<Jar> jars) {
        return jars.stream().map(j -> j.file().toString()).collect(Collectors.joining(File.pathSeparator));
    }

    static List<String> entries(Path jar) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            return zip.stream().map(e -> e.getName()).toList();
        }
    }

    /** The row of a table that contains {@code text} must list each version in its last cell. */
    static void testedOn(Path file, String text, String... versions) throws IOException {
        var rows = Files.readAllLines(file).stream().filter(l -> l.startsWith("|") && l.contains(text)).toList();
        check(rows.size() == 1, rows.size() + " rows of " + file.getFileName() + " contain " + text);
        if (rows.size() != 1) return;
        var cells = rows.get(0).split("(?<!\\\\)\\|");
        var last = cells[cells.length - 1].strip();
        for (var version : versions) check(List.of(last.split(",\\s*|\\s+")).contains(version), file.getFileName() + ", " + text + ": the last cell should name " + version);
    }

    /** The code span that follows {@code before}. */
    static String quote(String markdown, String before) {
        int at = markdown.indexOf(before);
        if (at < 0) return "missing: " + before;
        var matcher = Pattern.compile("`([^`]+)`").matcher(markdown.substring(at + before.length()));
        return matcher.find() ? matcher.group(1) : "missing";
    }

    static String block(String markdown, String marker) {
        var matcher = Pattern.compile("```\\w*\\n(.*?)```", Pattern.DOTALL).matcher(markdown);
        while (matcher.find()) if (matcher.group(1).startsWith(marker)) return matcher.group(1);
        throw new IllegalStateException("No block with " + marker);
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    static String read(Path file) throws IOException {
        return Files.readString(file);
    }

    static String flat(String markdown) {
        return markdown.replaceAll("\\s+", " ");
    }

    static String text(String html) {
        return html.replaceAll("(?s)<script.*?</script>|<style.*?</style>", "").replaceAll("<[^>]+>", " ").replace("&nbsp;", " ")
                .replace("&#8217;", "'").replace("&#39;", "'").replaceAll("\\s+", " ");
    }

    static List<String> versionsOf(String artifact) throws Exception {
        return Pattern.compile("<version>([^<]+)</version>").matcher(read(download(artifact + "/maven-metadata.xml"))).results().map(m -> m.group(1)).toList();
    }

    static String newest(List<String> versions, String prefix) {
        return versions.stream().filter(v -> v.startsWith(prefix)).max(VerifyWireMock::compare).orElseThrow();
    }

    static int compare(String a, String b) {
        var x = a.split("\\.");
        var y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i].replaceAll("\\D.*", "").isEmpty() ? "0" : x[i].replaceAll("\\D.*", "")) : 0;
            int q = i < y.length ? Integer.parseInt(y[i].replaceAll("\\D.*", "").isEmpty() ? "0" : y[i].replaceAll("\\D.*", "")) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    /** Downloads and unpacks Maven, after checking its SHA-512. */
    static Path maven() throws Exception {
        var home = CACHE.resolve("apache-maven-" + MAVEN);
        if (Files.exists(home.resolve("bin/mvn"))) return home;
        var path = "org/apache/maven/apache-maven/" + MAVEN + "/apache-maven-" + MAVEN + "-bin.zip";
        var file = download(path);
        var expected = read(download(path + ".sha512")).strip().split("\\s+")[0];
        if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file))).equalsIgnoreCase(expected)) {
            throw new IOException("Wrong SHA-512 for " + file);
        }
        var part = Files.createTempDirectory(CACHE, "unpack");
        try (var zip = new ZipFile(file.toFile())) {
            for (var entry : zip.stream().toList()) {
                var target = part.resolve(entry.getName()).normalize();
                if (!target.startsWith(part)) throw new IOException("Bad entry " + entry.getName());
                if (entry.isDirectory()) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    try (var in = zip.getInputStream(entry)) {
                        Files.copy(in, target);
                    }
                }
            }
        }
        Files.move(part.resolve("apache-maven-" + MAVEN), home, StandardCopyOption.ATOMIC_MOVE);
        return home;
    }

    static String get(String url) throws Exception {
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + url);
        return response.body();
    }

    /** A JAR with a SHA-256 is checked; metadata is loaded again once a day. */
    static Path download(Jar jar) throws Exception {
        var file = download(jar.path());
        if (jar.sha256() != null) {
            var actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
            if (!actual.equals(jar.sha256())) {
                Files.delete(file);
                throw new IOException("Wrong SHA-256 for " + file);
            }
        }
        return file;
    }

    static Path download(String path) throws Exception {
        var target = CACHE.resolve(path.substring(path.lastIndexOf('/') + 1).equals("maven-metadata.xml") ? path.replace('/', '_') : path.substring(path.lastIndexOf('/') + 1));
        boolean metadata = path.endsWith("maven-metadata.xml");
        if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
            return target;
        }
        Files.createDirectories(target.getParent());
        var part = Files.createTempFile(target.getParent(), "download", ".part");
        try {
            var response = HTTP.send(HttpRequest.newBuilder(URI.create(CENTRAL + path)).build(), HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + path);
            return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
