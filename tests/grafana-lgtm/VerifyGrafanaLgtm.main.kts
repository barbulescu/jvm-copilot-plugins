#!/usr/bin/env kotlin
/*
 * Checks the grafana-lgtm plugin. Run from the repository root with JDK 25:
 * kotlin tests/grafana-lgtm/VerifyGrafanaLgtm.main.kts
 *
 * It needs the docker or the podman command, and a Docker environment for Testcontainers (Docker, or Podman with
 * DOCKER_HOST set). It reads the grafana/otel-lgtm image: its versions, its start scripts, its data sources and its
 * dashboards. It builds a Spring Boot 3.5 and a 4.2 application with the dependencies, the Logback configuration, the
 * properties, the container, the dashboards and the alert rules of patterns.md, runs TelemetryTest of patterns.md and a
 * probe for each pitfall against the container, and runs every query of queries.md. It runs a Spring Boot 4.2
 * application with the OpenTelemetry Java agent against the image started with the engine's command, and runs the same
 * queries. It checks the documentation and every link. Maven, the agent and the jars are cached in
 * $TMPDIR/verify-grafana-lgtm, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val setupSkill: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-setup/SKILL.md")
val patterns: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-setup/references/patterns.md")
val setupPitfalls: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-setup/references/pitfalls.md")
val querySkill: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-query/SKILL.md")
val queries: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-query/references/queries.md")
val queryPitfalls: Path = Path.of("plugins/grafana-lgtm/skills/grafana-lgtm-query/references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-grafana-lgtm")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path
lateinit var engine: String

val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val testcontainers = mapOf("3.5" to "1.21.4", "4.2" to "2.0.5")
val opentelemetry = mapOf("3.5" to "1.49.0", "4.2" to "1.68.0")
val appenders = mapOf("3.5" to "2.15.0-alpha", "4.2" to "2.34.0-alpha")
val lgtmVersion = "0.44.0"
val image = "docker.io/grafana/otel-lgtm:$lgtmVersion"
val agentVersion = "2.34.0"
val mavenVersion = "3.9.16"
val sampleTraceId = "0af7651916cd43dd8448eb211c80319c"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

fun engine(vararg arguments: String): Result = exec(work, listOf(engine) + arguments)

// ---------------------------------------------------------------- the image

/** A file of the image, read with the engine. */
fun imageFile(path: String): String = engine("run", "--rm", "--entrypoint", "cat", image, path).output

fun imageEnvironment(): Map<String, String> =
    javaLines(engine("image", "inspect", "--format", "{{range .Config.Env}}{{println .}}{{end}}", image).output)
        .filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

/** The request rate of the image's "RED Metrics (classic histogram)" dashboard, for the job shop. */
fun redDashboardQuery(): String {
    val json = imageFile("/otel-lgtm/grafana-dashboard-red-metrics-classic.json")
    val expr = Regex("\"expr\": \"(sum\\(rate\\(\\{__name__=~\\\\\"[^\"\\\\]*_count[^\"\\\\]*\\\\\", job=~\\\\\"\\\$job\\\\\", instance=~\\\\\"\\\$instance\\\\\"\\}\\[5m\\]\\)\\))\"")
        .find(json)?.groupValues?.get(1) ?: return "missing"
    return expr.replace("\\\"", "\"").replace("\$job", "shop").replace("\$instance", ".*")
}

/** Stops when the clock of the containers is off: Prometheus, Loki and Tempo would drop or miss everything the host sends. */
fun clock() {
    val pulled = engine("pull", image)
    check(pulled.exit == 0, "The image should pull: ${pulled.tail()}")
    val inside = javaLines(engine("run", "--rm", "--entrypoint", "date", image, "+%s").output).lastOrNull()?.trim()?.toLongOrNull()
    val skew = inside?.let { Math.abs(it - System.currentTimeMillis() / 1000) }
    if (skew == null || skew > 30) {
        System.err.println("The clock of the containers is ${skew ?: "?"} s off the host's. With Podman on macOS after sleep: podman machine ssh \"sudo chronyc -a 'burst 4/4' && sleep 12 && sudo chronyc -a makestep\"")
        exitProcess(2)
    }
}

fun theImage() {
    val env = imageEnvironment()
    val versions = listOf("GRAFANA_VERSION" to "Grafana", "PROMETHEUS_VERSION" to "Prometheus", "TEMPO_VERSION" to "Tempo", "LOKI_VERSION" to "Loki",
        "PYROSCOPE_VERSION" to "Pyroscope", "OPENTELEMETRY_COLLECTOR_VERSION" to "Collector").map { (key, name) -> "$name ${env[key]?.removePrefix("v")}" }
    val sentence = "Version $lgtmVersion has ${versions.dropLast(1).joinToString(", ")} and ${versions.last()}."
    check(sentence in flat(read(setupSkill)), "grafana-lgtm-setup should say: $sentence")
    val pitfallVersions = "(Grafana ${env["GRAFANA_VERSION"]?.removePrefix("v")}, Prometheus ${env["PROMETHEUS_VERSION"]?.removePrefix("v")}, Tempo ${env["TEMPO_VERSION"]?.removePrefix("v")}, Loki ${env["LOKI_VERSION"]?.removePrefix("v")}"
    check(pitfallVersions in flat(read(setupPitfalls)), "The setup pitfalls should name the versions: $pitfallVersions")
    check("(Prometheus ${env["PROMETHEUS_VERSION"]?.removePrefix("v")}, Tempo ${env["TEMPO_VERSION"]?.removePrefix("v")}, Loki ${env["LOKI_VERSION"]?.removePrefix("v")})" in flat(read(queryPitfalls)), "The query pitfalls should name the versions")
    val grafana = imageFile("/otel-lgtm/run-grafana.sh")
    check("GF_AUTH_ANONYMOUS_ENABLED=\"\${GF_AUTH_ANONYMOUS_ENABLED:-true}\"" in grafana && "GF_AUTH_ANONYMOUS_ORG_ROLE=\"\${GF_AUTH_ANONYMOUS_ORG_ROLE:-Admin}\"" in grafana, "Grafana of the image should let everyone in as Admin")
    check("Grafana lets everyone in as `Admin`" in flat(read(setupSkill)), "grafana-lgtm-setup should say that Grafana lets everyone in as Admin")
    check("PROMETHEUS_EXTRA_ARGS" in imageFile("/otel-lgtm/run-prometheus.sh"), "run-prometheus.sh should read PROMETHEUS_EXTRA_ARGS")
    val datasources = imageFile("/otel-lgtm/grafana/conf/provisioning/datasources/grafana-datasources.yaml")
    val uids = Regex("\\buid: (\\w+)").findAll(datasources).map { it.groupValues[1] }.toList()
    check(uids == listOf("prometheus", "tempo", "loki", "pyroscope"), "The data sources should have the uids prometheus, tempo, loki, pyroscope: $uids")
    check("the `uid` values `prometheus`, `tempo`, `loki` and `pyroscope`" in flat(read(setupSkill)) && "the `uid` values `prometheus`, `tempo`, `loki` and `pyroscope`" in flat(read(patterns)), "The setup skill and patterns.md should name the uids")
    val red = redDashboardQuery()
    check("http_server_request_duration_seconds_count" in red && "http_server_requests" !in red, "The RED dashboard should query the names of the semantic conventions: $red")
}

// ---------------------------------------------------------------- the Spring Boot applications

val shopApplication = $$"""
package com.acme.shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }
}
"""

val orderController = $$"""
package com.acme.shop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {
    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    @GetMapping("/orders/{id}")
    String order(@PathVariable int id) throws InterruptedException {
        log.info("looking up order {}", id);
        if (id == 0) {
            throw new IllegalArgumentException("no order 0");
        }
        if (id == 9) {
            Thread.sleep(300);
        }
        return "order " + id;
    }
}
"""

val plainLogback = """
<configuration>
  <include resource="org/springframework/boot/logging/logback/base.xml"/>
</configuration>
""".trimStart()

val probeBase = $$"""
package com.acme.shop;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.grafana.LgtmStackContainer;

abstract class Probe {
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static String get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    static HttpResponse<String> post(String url, String json) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    static String query(LgtmStackContainer lgtm, String kind, String query) throws Exception {
        if (kind.equals("promql")) {
            return get(lgtm.getPrometheusHttpUrl() + "/api/v1/query?query=" + encode(query));
        }
        if (kind.equals("logql")) {
            long now = System.currentTimeMillis() * 1_000_000L;
            return get(lgtm.getLokiUrl() + "/loki/api/v1/query_range?query=" + encode(query) + "&start=" + (now - 600_000_000_000L) + "&end=" + now + "&limit=100");
        }
        return get(lgtm.getTempoUrl() + "/api/search?q=" + encode(query) + "&limit=50");
    }

    static String prom(LgtmStackContainer lgtm, String query) throws Exception {
        return query(lgtm, "promql", query);
    }

    /** The number of results, and the first value of a Prometheus vector; "error" and the start of the answer otherwise. */
    static String summary(String body) {
        if (body.contains("\"status\":\"error\"") || !(body.contains("\"result\"") || body.contains("\"traces\""))) {
            return "error " + body.substring(0, Math.min(300, body.length()));
        }
        int count = count(body, "\"traceID\":") + count(body, "\"metric\":") + count(body, "\"stream\":");
        Matcher value = Pattern.compile("\"value\":\\[[0-9.]+,\"([^\"]+)\"\\]").matcher(body);
        return count + (value.find() ? " " + value.group(1) : "");
    }

    static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
            count++;
        }
        return count;
    }

    static boolean found(String body) {
        String summary = summary(body);
        return !summary.startsWith("0") && !summary.startsWith("error");
    }

    static String first(String body, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(body);
        return matcher.find() ? matcher.group(1) : "none";
    }

    static String eventually(Callable<String> call, Predicate<String> done, long millis) throws Exception {
        long end = System.currentTimeMillis() + millis;
        String last = call.call();
        while (!done.test(last) && System.currentTimeMillis() < end) {
            Thread.sleep(500);
            last = call.call();
        }
        return last;
    }

    static void observe(String key, Object value) {
        System.out.println("OBSERVE " + key + "=" + String.valueOf(value).replace('\n', ' '));
    }

    static void traffic(int port) throws Exception {
        for (int id : new int[] {1, 2, 3, 4, 0, 9}) {
            get("http://localhost:" + port + "/orders/" + id);
        }
    }

    /** Runs each query of queries.md and of the pitfalls, and writes how many results it found. */
    static void allQueries(String prefix, LgtmStackContainer lgtm, String traceId) throws Exception {
        for (Map.Entry<String, String[]> entry : Queries.ALL.entrySet()) {
            String text = entry.getValue()[1].replace("$${sampleTraceId}", traceId);
            observe(prefix + "." + entry.getKey(), summary(query(lgtm, entry.getValue()[0], text)));
        }
    }

    /** The state of an alert rule in Grafana, and the states of its alerts. */
    static String rule(LgtmStackContainer lgtm, String uid) throws Exception {
        String rules = get(lgtm.getGrafanaHttpUrl() + "/api/prometheus/grafana/api/v1/rules");
        int at = rules.indexOf("\"uid\":\"" + uid + "\"");
        if (at < 0) {
            return "missing";
        }
        int start = rules.lastIndexOf("{\"state\":", at);
        String part = rules.substring(start, at);
        return first(part, "^\\{\"state\":\"([^\"]+)\"") + " " + first(part, "\"alerts\":\\[\\{[^\\]]*?\"state\":\"([^\"]+)\"");
    }
}
"""

fun annotations(line: String) = if (line == "4.2") "@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics\n@org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing" else "@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability"

/** A @SpringBootTest of the shop against the container of patterns.md, with [properties] and [body]. */
fun springProbe(name: String, line: String, properties: List<String>, body: String, observed: Boolean = true, profile: Boolean = true, configuration: String = "LgtmConfiguration.class", web: Boolean = true): String = $$"""
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.testcontainers.grafana.LgtmStackContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.$${if (web) "RANDOM_PORT" else "NONE"}, properties = {$${properties.joinToString(", ") { "\"" + it.replace("\"", "\\\"") + "\"" }}})
@Import($$configuration)
$${if (profile) "@org.springframework.test.context.ActiveProfiles(\"lgtm\")" else ""}
$${if (observed) annotations(line) else ""}
class $${name}Test extends Probe {
    $${if (web) "@LocalServerPort\n    int port;" else ""}

    @Autowired
    LgtmStackContainer lgtm;

    @Test
    void probe() throws Exception {
$$body
    }
}
"""

/** The pattern's alert rule, without noDataState and for 504, and an exported dashboard. */
fun noDataRules(): String = code(read(patterns), "# lgtm: alert rules", "yaml")
    .replace("shop-5xx", "shop-504").replace("Shop answers with 5xx", "Shop answers with 504").replace("status=~\"5..\"", "status=\"504\"")
    .lines().filterNot { "noDataState" in it || "execErrState" in it }.joinToString("\n")

fun exportedDashboard(): String = dashboard()
    .replace("\"uid\": \"shop-red\"", "\"__inputs\": [{\"name\": \"DS_PROMETHEUS\", \"label\": \"Prometheus\", \"type\": \"datasource\", \"pluginId\": \"prometheus\"}],\n  \"uid\": \"shop-exported\"")
    .replace("\"title\": \"Shop RED\"", "\"title\": \"Shop exported\"")
    .replace("\"uid\": \"prometheus\"", "\"uid\": \"\${DS_PROMETHEUS}\"")

fun dashboard(): String = block(read(patterns), "{\n  \"uid\": \"shop-red\"", "json")

/** The query of the dashboard's panel, as Grafana gets it. */
fun panelExpression(): String = Regex("\"expr\": \"((?:[^\"\\\\]|\\\\.)*)\"").find(dashboard())!!.groupValues[1].replace("\\\"", "\"")

fun javaString(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** Every query of queries.md, without its marker, with a range for $__rate_interval, and the probes of the pitfalls. */
fun allQueries(): Map<String, Pair<String, String>> {
    val found = Regex("```(promql|logql|traceql)\\n# \\1: ([^\\n]+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(queries))
        .associate { it.groupValues[2].replace(' ', '-') to (it.groupValues[1] to it.groupValues[3].trim().replace(Regex("\\s*\\n\\s*"), " ").replace("\$__rate_interval", "1m")) }
    return found + mapOf(
        "pit-seconds" to ("promql" to "count(http_server_requests_seconds_count{job=\"shop\"})"),
        "pit-milliseconds" to ("promql" to "count(http_server_requests_milliseconds_count{job=\"shop\"})"),
        "pit-agent-names" to ("promql" to "count(http_server_request_duration_seconds_count{job=\"shop\"})"),
        "pit-team-label" to ("promql" to "count(http_server_requests_seconds_count{team=\"checkout\"})"),
        "pit-team-target" to ("promql" to "count(target_info{job=\"shop\", team=\"checkout\"})"),
        "pit-instance" to ("promql" to "count(http_server_requests_seconds_count{job=\"shop\", instance!=\"\"}) or count(http_server_request_duration_seconds_count{job=\"shop\", instance!=\"\"})"),
        "pit-sdk" to ("promql" to "count(target_info{job=\"shop\", telemetry_sdk_name=\"io.micrometer\"})"),
        "pit-distro" to ("promql" to "count(target_info{job=\"shop\", telemetry_distro_name=\"opentelemetry-java-instrumentation\"})"),
        "pit-trace-label" to ("logql" to "{trace_id=\"$sampleTraceId\"}"),
        "pit-servlet-error" to ("logql" to "{service_name=\"shop\"} | severity_text=\"ERROR\" |= \"Servlet.service()\""),
        "pit-servlet-severe" to ("logql" to "{service_name=\"shop\"} | severity_text=\"SEVERE\" |= \"Servlet.service()\""),
        "pit-servlet-number" to ("logql" to "{service_name=\"shop\"} | severity_number >= 17 |= \"Servlet.service()\""),
        "pit-semconv-route" to ("traceql" to "{resource.service.name=\"shop\" && span.http.route=\"/orders/{id}\"}"),
        "pit-spring-name" to ("traceql" to "{resource.service.name=\"shop\" && name=\"http get /orders/{id}\"}"),
        "pit-agent-name" to ("traceql" to "{resource.service.name=\"shop\" && name=\"GET /orders/{id}\"}"),
        "pit-red-dashboard" to ("promql" to redDashboardQuery()),
    )
}

fun queriesClass(): String = $$"""
package com.acme.shop;

import java.util.LinkedHashMap;
import java.util.Map;

final class Queries {
    static final Map<String, String[]> ALL = new LinkedHashMap<>();

    static {
$${allQueries().entries.joinToString("\n") { (name, query) -> "        ALL.put(${javaString(name)}, new String[] {${javaString(query.first)}, ${javaString(query.second)}});" }}
    }
}
"""

/** The run that every check of the pattern and the queries reads: one error first, then traffic, then every query. */
fun patternProbe(line: String) = springProbe("PatternProbe", line, listOf("management.opentelemetry.resource-attributes.team=checkout"), $$"""
        observe("pattern.rule-before", eventually(() -> rule(lgtm, "shop-5xx"), state -> !state.startsWith("missing"), 30_000));
        get("http://localhost:" + port + "/orders/0");
        String series = "http_server_requests_seconds_count{job=\"shop\", status=\"500\"}";
        observe("pattern.series", summary(eventually(() -> prom(lgtm, series), Probe::found, 30_000)));
        observe("pattern.first-increase", summary(prom(lgtm, "sum(increase(" + series + "[5m]))")));
        long start = System.currentTimeMillis();
        String state = eventually(() -> rule(lgtm, "shop-5xx"), s -> s.startsWith("firing"), 45_000);
        observe("pattern.rule-after", state + " " + ((System.currentTimeMillis() - start) / 1000));
        traffic(port);
        Thread.sleep(3000);
        traffic(port);
        observe("pattern.rate", summary(eventually(() -> prom(lgtm, "sum(rate(http_server_requests_seconds_count{job=\"shop\"}[1m]))"), body -> found(body) && !summary(body).endsWith(" 0"), 30_000)));
        String traces = eventually(() -> query(lgtm, "traceql", "{resource.service.name=\"shop\" && span.uri=\"/orders/{id}\" && duration > 200ms}"), Probe::found, 30_000);
        String traceId = first(traces, "\"traceID\":\"([0-9a-f]+)\"");
        observe("pattern.trace", traceId);
        eventually(() -> query(lgtm, "logql", "{service_name=\"shop\"} | trace_id=\"" + traceId + "\""), Probe::found, 30_000);
        allQueries("pattern", lgtm, traceId);
        observe("pattern.loki-labels", get(lgtm.getLokiUrl() + "/loki/api/v1/labels"));
        observe("pattern.span-tags", get(lgtm.getTempoUrl() + "/api/v2/search/tags?scope=span"));
        observe("pattern.names", get(lgtm.getPrometheusHttpUrl() + "/api/v1/label/__name__/values?match[]=" + encode("{__name__=~\"http_server.*\"}")));
        String grafana = lgtm.getGrafanaHttpUrl();
        observe("pattern.dashboard", first(get(grafana + "/api/dashboards/uid/shop-red"), "\"title\":\"([^\"]+)\",\"uid\":\"shop-red\""));
        String expr = $${javaString(panelExpression())};
        String panel = "{\"queries\":[{\"refId\":\"A\",\"datasource\":{\"type\":\"prometheus\",\"uid\":\"prometheus\"},\"expr\":\"" + expr.replace("\"", "\\\"") + "\",\"range\":true,\"intervalMs\":1000,\"maxDataPoints\":100}],\"from\":\"now-5m\",\"to\":\"now\"}";
        var answer = post(grafana + "/api/ds/query", panel);
        observe("pattern.panel", answer.statusCode() + " " + count(answer.body(), "\"values\":[[") + " " + answer.body().substring(0, Math.min(200, answer.body().length())));
        observe("pattern.provisioned", !first(get(grafana + "/api/v1/provisioning/alert-rules"), "(\"uid\":\"shop-5xx\".*?\"provenance\":\"file\")").equals("none"));
""")

/** The 4.2 probe of the pitfalls of Grafana: an exported dashboard and an alert rule without noDataState. */
val grafanaConfiguration = $$"""
package com.acme.shop;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.grafana.LgtmStackContainer;
import org.testcontainers.utility.MountableFile;

@TestConfiguration(proxyBeanMethods = false)
class GrafanaProbeConfiguration {
    @Bean
    @ServiceConnection
    LgtmStackContainer lgtm() {
        return new LgtmConfiguration().lgtm()
                .withCopyFileToContainer(MountableFile.forClasspathResource("probe/exported.json"), "/otel-lgtm/dashboards/shop/exported.json")
                .withCopyFileToContainer(MountableFile.forClasspathResource("probe/nodata.yaml"), "/otel-lgtm/grafana/conf/provisioning/alerting/nodata.yaml");
    }
}
"""

val grafanaBody = $$"""
        String grafana = lgtm.getGrafanaHttpUrl();
        observe("grafana.exported", first(eventually(() -> get(grafana + "/api/dashboards/uid/shop-exported"), body -> body.contains("\"title\""), 30_000), "\"title\":\"([^\"]+)\",\"uid\":\"shop-exported\""));
        String panel = "{\"queries\":[{\"refId\":\"A\",\"datasource\":{\"type\":\"prometheus\",\"uid\":\"${DS_PROMETHEUS}\"},\"expr\":\"up\",\"instant\":true}],\"from\":\"now-5m\",\"to\":\"now\"}";
        var answer = post(grafana + "/api/ds/query", panel);
        observe("grafana.exported-query", answer.statusCode() + " " + answer.body());
        String state = eventually(() -> rule(lgtm, "shop-504"), s -> s.startsWith("nodata") || s.contains("NoData"), 45_000);
        observe("grafana.nodata-rule", state);
        String alerts = eventually(() -> get(grafana + "/api/alertmanager/grafana/api/v2/alerts"), body -> body.contains("DatasourceNoData"), 30_000);
        observe("grafana.nodata-alert", first(alerts, "(\"alertname\":\"DatasourceNoData\"[^}]*\"rulename\":\"Shop answers with 504\")").equals("none") == false);
        observe("grafana.5xx-rule", rule(lgtm, "shop-5xx"));
"""

/** A container without the flag of patterns.md, to show what increase() does over a new series. */
val plainConfiguration = $$"""
package com.acme.shop;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.grafana.LgtmStackContainer;

@TestConfiguration(proxyBeanMethods = false)
class PlainConfiguration {
    @Bean
    @ServiceConnection
    LgtmStackContainer lgtm() {
        return new LgtmStackContainer("grafana/otel-lgtm:$${lgtmVersion}");
    }
}
"""

fun twinsBody(line: String) = $$"""
        String endpoint = lgtm.getOtlpHttpUrl() + "/v1/metrics";
        var one = twin(endpoint, false);
        var two = twin(endpoint, false);
        hit(one, 5);
        hit(two, 1);
        String same = eventually(() -> prom(lgtm, "http_server_requests_seconds_count{job=\"twin\"}"), Probe::found, 30_000);
        Thread.sleep(3000);
        same = prom(lgtm, "http_server_requests_seconds_count{job=\"twin\"}");
        observe("twins.same", summary(same) + " instance=" + same.contains("\"instance\""));
        one.close();
        two.close();
        var three = twin(endpoint, true);
        var four = twin(endpoint, true);
        hit(three, 5);
        hit(four, 1);
        String apart = eventually(() -> prom(lgtm, "http_server_requests_seconds_count{job=\"twin-id\"}"), body -> summary(body).startsWith("2"), 30_000);
        observe("twins.apart", summary(apart) + " instance=" + apart.contains("\"instance\"") + " values=" + count(apart, ",\"5\"]") + count(apart, ",\"1\"]"));
        three.close();
        four.close();
    }

    org.springframework.context.ConfigurableApplicationContext twin(String endpoint, boolean id) {
        var args = new java.util.ArrayList<>(java.util.List.of("--server.port=0", "--management.otlp.metrics.export.url=" + endpoint, "--management.otlp.metrics.export.step=1s",
                "--management.tracing.enabled=false", "--management.tracing.export.enabled=false", "--logging.config=classpath:logback-plain.xml"));
        if (id) {
            args.add("--spring.application.name=twin-id");
        } else {
            args.addAll(java.util.List.of("--spring.config.name=twin-none", "--spring.application.name=twin", "--management.otlp.metrics.export.base-time-unit=seconds"));
        }
        return new org.springframework.boot.builder.SpringApplicationBuilder(ShopApplication.class).run(args.toArray(String[]::new));
    }

    void hit(org.springframework.context.ConfigurableApplicationContext context, int n) throws Exception {
        String port = context.getEnvironment().getProperty("local.server.port");
        for (int i = 1; i <= n; i++) {
            get("http://localhost:" + port + "/orders/" + i);
        }
"""

fun devProbe(chain: String) = $$"""
package com.acme.shop;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.testcontainers.grafana.LgtmStackContainer;

class DevProbeTest extends Probe {
    @Test
    void probe() throws Exception {
        var running = $${chain.replace("run(args)", "run(\"--server.port=0\")")};
        try (var context = running.getApplicationContext()) {
            LgtmStackContainer lgtm = context.getBean(LgtmStackContainer.class);
            get("http://localhost:" + context.getEnvironment().getProperty("local.server.port") + "/orders/5");
            observe("dev.trace", summary(eventually(() -> query(lgtm, "traceql", "{resource.service.name=\"shop\"}"), Probe::found, 30_000)));
        }
    }
}
"""

fun pom(line: String, dependencies: String) = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>shop</artifactId>
  <version>1.0</version>
  <properties><java.version>25</java.version></properties>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>${if (line == "4.2") "spring-boot-starter-webmvc" else "spring-boot-starter-web"}</artifactId></dependency>
$dependencies
  </dependencies>
  <build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build>
</project>
""".trimStart()

fun telemetryTest(line: String): String {
    val test = code(read(patterns), "// lgtm: test", "java")
    if (line == "4.2") return test
    return test
        .replace("import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;\nimport org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;\n", "")
        .replace("import org.springframework.boot.test.context.SpringBootTest;\n", "import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;\nimport org.springframework.boot.test.context.SpringBootTest;\n")
        .replace("@AutoConfigureMetrics\n@AutoConfigureTracing\n", "@AutoConfigureObservability\n")
}

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE ([\\w.-]+)=(.*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2].trim() }

/** Builds the shop of patterns.md on [line], runs TelemetryTest and every probe, each in its own JVM, and returns what they saw. */
fun spring(line: String): Map<String, String> {
    val md = read(patterns)
    val files = mutableMapOf(
        "pom.xml" to pom(line, code(md, "<!-- lgtm: maven $line -->", "xml")),
        "src/main/java/com/acme/shop/ShopApplication.java" to shopApplication,
        "src/main/java/com/acme/shop/OrderController.java" to orderController,
        "src/main/java/com/acme/shop/InstallOpenTelemetryAppender.java" to code(md, "// lgtm: appender", "java"),
        "src/main/resources/logback-spring.xml" to code(md, "<!-- lgtm: logback -->", "xml"),
        "src/main/resources/application.properties" to code(md, "# lgtm: application properties", "properties"),
        "src/test/resources/application-lgtm.properties" to code(md, "# lgtm: profile properties", "properties"),
        "src/test/resources/logback-plain.xml" to plainLogback,
        "src/test/resources/grafana/dashboards.yaml" to code(md, "# lgtm: dashboards provider", "yaml"),
        "src/test/resources/grafana/dashboards/shop-red.json" to dashboard(),
        "src/test/resources/grafana/alerts.yaml" to code(md, "# lgtm: alert rules", "yaml"),
        "src/test/java/com/acme/shop/LgtmConfiguration.java" to code(md, "// lgtm: container", "java"),
        "src/test/java/com/acme/shop/TestShopApplication.java" to code(md, "// lgtm: dev application", "java"),
        "src/test/java/com/acme/shop/TelemetryTest.java" to telemetryTest(line),
        "src/test/java/com/acme/shop/Probe.java" to probeBase,
        "src/test/java/com/acme/shop/Queries.java" to queriesClass(),
        "src/test/java/com/acme/shop/PlainConfiguration.java" to plainConfiguration,
        "src/test/java/com/acme/shop/PatternProbeTest.java" to patternProbe(line),
        "src/test/java/com/acme/shop/DevProbeTest.java" to devProbe(Regex("SpringApplication\\.from\\(.*\\)\\.run\\(args\\)").find(code(md, "// lgtm: dev application", "java"))!!.value),
        "src/test/java/com/acme/shop/StepProbeTest.java" to springProbe("StepProbe", line, emptyList(), $$"""
        observe("step.default", context.getBean(io.micrometer.registry.otlp.OtlpConfig.class).step());
""", profile = false, web = false).replace("    @Autowired\n    LgtmStackContainer lgtm;", "    @Autowired\n    LgtmStackContainer lgtm;\n\n    @Autowired\n    org.springframework.context.ApplicationContext context;"),
        "src/test/java/com/acme/shop/DefaultsProbeTest.java" to springProbe("DefaultsProbe", line, listOf("spring.config.name=defaults-none", "spring.application.name=shop", "management.otlp.metrics.export.step=1s", "management.tracing.sampling.probability=1.0"), $$"""
        traffic(port);
        String names = eventually(() -> prom(lgtm, "count(http_server_requests_milliseconds_count{job=\"shop\"})"), Probe::found, 30_000);
        observe("defaults.milliseconds", summary(names));
        observe("defaults.seconds", summary(prom(lgtm, "count(http_server_requests_seconds_count{job=\"shop\"})")));
        observe("defaults.names", get(lgtm.getPrometheusHttpUrl() + "/api/v1/label/__name__/values?match[]=" + encode("{__name__=~\"http_server_requests.*\"}")));
        observe("defaults.buckets", get(lgtm.getPrometheusHttpUrl() + "/api/v1/label/le/values?match[]=" + encode("http_server_requests_milliseconds_bucket")));
        observe("defaults.p99", summary(prom(lgtm, "histogram_quantile(0.99, sum by (le) (http_server_requests_milliseconds_bucket{job=\"shop\"}))")));
        observe("defaults.instance", summary(prom(lgtm, "count(http_server_requests_milliseconds_count{job=\"shop\", instance!=\"\"})")));
"""),
        "src/test/java/com/acme/shop/NoExportProbeTest.java" to springProbe("NoExportProbe", line, emptyList(), $$"""
        traffic(port);
        observe("noexport.logs", summary(eventually(() -> query(lgtm, "logql", "{service_name=\"shop\"} |= \"looking up order\""), Probe::found, 30_000)));
        Thread.sleep(8000);
        observe("noexport.metrics", summary(prom(lgtm, "count({job=\"shop\"})")));
        observe("noexport.traces", summary(query(lgtm, "traceql", "{resource.service.name=\"shop\"}")));
""", observed = false),
        "src/test/java/com/acme/shop/NoAppenderProbeTest.java" to springProbe("NoAppenderProbe", line, listOf("logging.config=classpath:logback-plain.xml"), $$"""
        traffic(port);
        observe("noappender.traces", summary(eventually(() -> query(lgtm, "traceql", "{resource.service.name=\"shop\"}"), Probe::found, 30_000)));
        observe("noappender.metrics", summary(eventually(() -> prom(lgtm, "count(http_server_requests_seconds_count{job=\"shop\"})"), Probe::found, 30_000)));
        Thread.sleep(6000);
        observe("noappender.logs", summary(query(lgtm, "logql", "{service_name=~\".+\"}")));
        observe("noappender.labels", get(lgtm.getLokiUrl() + "/loki/api/v1/labels"));
"""),
        "src/test/java/com/acme/shop/FirstErrorProbeTest.java" to springProbe("FirstErrorProbe", line, emptyList(), $$"""
        get("http://localhost:" + port + "/orders/0");
        String series = "http_server_requests_seconds_count{job=\"shop\", status=\"500\"}";
        observe("first.series", summary(eventually(() -> prom(lgtm, series), Probe::found, 30_000)));
        Thread.sleep(3000);
        observe("first.increase", summary(prom(lgtm, "sum(increase(" + series + "[5m]))")));
        get("http://localhost:" + port + "/orders/0");
        observe("first.second", summary(eventually(() -> prom(lgtm, "sum(increase(" + series + "[5m]))"), body -> found(body) && !summary(body).endsWith(" 0"), 30_000)));
""", configuration = "PlainConfiguration.class"),
        "src/test/java/com/acme/shop/NativeProbeTest.java" to springProbe("NativeProbe", line, listOf("management.otlp.metrics.export.histogram-flavor=base2_exponential_bucket_histogram"), $$"""
        traffic(port);
        Thread.sleep(3000);
        traffic(port);
        observe("native.series", summary(eventually(() -> prom(lgtm, "count(http_server_requests_seconds{job=\"shop\"})"), Probe::found, 30_000)));
        Thread.sleep(2000);
        observe("native.count", summary(prom(lgtm, "count(http_server_requests_seconds_count{job=\"shop\"})")));
        observe("native.bucket", summary(prom(lgtm, "count(http_server_requests_seconds_bucket{job=\"shop\"})")));
        observe("native.names", get(lgtm.getPrometheusHttpUrl() + "/api/v1/label/__name__/values?match[]=" + encode("{__name__=~\"http_server_requests.*\"}")));
        for (String name : new String[] {"p99-native", "native-request-rate"}) {
            observe("native." + name, summary(prom(lgtm, Queries.ALL.get(name)[1])));
        }
        observe("native.count-function", summary(prom(lgtm, "sum(histogram_count(http_server_requests_seconds{job=\"shop\"}))")));
"""),
        "src/test/java/com/acme/shop/TwinsProbeTest.java" to springProbe("TwinsProbe", line, emptyList(), twinsBody(line), web = false),
    )
    if (line == "4.2") {
        files["src/test/java/com/acme/shop/GrafanaProbeConfiguration.java"] = grafanaConfiguration
        files["src/test/resources/probe/exported.json"] = exportedDashboard()
        files["src/test/resources/probe/nodata.yaml"] = noDataRules()
        files["src/test/java/com/acme/shop/GrafanaProbeTest.java"] = springProbe("GrafanaProbe", line, emptyList(), grafanaBody, configuration = "GrafanaProbeConfiguration.class", web = false)
    }
    val dir = project("shop-$line", files)
    val result = exec(dir, mvn("-DreuseForks=false", "test"))
    val tests = listOf("TelemetryTest", "DevProbeTest", "PatternProbeTest", "StepProbeTest", "DefaultsProbeTest", "NoExportProbeTest", "NoAppenderProbeTest", "FirstErrorProbeTest", "NativeProbeTest", "TwinsProbeTest") +
        (if (line == "4.2") listOf("GrafanaProbeTest") else emptyList())
    for (test in tests) check(passed(report(dir, test)), "$test should pass on Spring Boot $line:\n${failure(dir, test, result)}")
    check("Access to the Grafana dashboard: http://localhost:" in result.output, "Testcontainers ${testcontainers[line]} should log the address of Grafana")
    return observations(result.output)
}

fun report(dir: Path, test: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-com.acme.shop.$test.xml")
    return if (Files.exists(file)) read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&") else ""
}

/** The failure or error of the report and the end of the test's output, else of Maven's: the head of a report holds only properties. */
fun failure(dir: Path, test: String, result: Result): String {
    val report = report(dir, test)
    val problem = Regex("<(failure|error)\\b[^>]*?(/>|>.*?</\\1>)", RegexOption.DOT_MATCHES_ALL).find(report)?.value ?: return report.ifEmpty { result.tail() }.take(3000)
    val output = Regex("<system-out>(.*?)</system-out>", RegexOption.DOT_MATCHES_ALL).find(report)?.groupValues?.get(1)?.trim()?.takeLast(2000).orEmpty()
    return problem.take(3000) + if (output.isEmpty()) "" else "\n... output:\n$output"
}

fun passed(report: String): Boolean = Regex("<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>").containsMatchIn(report) &&
    Regex("<testsuite [^>]*errors=\"0\"[^>]*>").containsMatchIn(report) && Regex("<testsuite [^>]*failures=\"0\"[^>]*>").containsMatchIn(report)

fun count(summary: String?): Int = summary?.substringBefore(' ')?.toIntOrNull() ?: -1

fun value(summary: String?): Double? = summary?.substringAfter(' ', "")?.toDoubleOrNull()

/** Compares what one Spring Boot line saw with the skills. */
fun compareSpring(line: String, seen: Map<String, String>) {
    val on = "on Spring Boot $line"
    val boot = "Boot $line"
    // patterns.md
    check(count(seen["dev.trace"]) > 0, "TestShopApplication of patterns.md should send traces to Tempo $on: ${seen["dev.trace"]}")
    check(seen["pattern.rule-before"]?.startsWith("inactive") == true, "The alert rule should be inactive before the first error $on: ${seen["pattern.rule-before"]}")
    val after = seen["pattern.rule-after"]?.split(' ')
    check(after?.firstOrNull() == "firing" && (after.lastOrNull()?.toIntOrNull() ?: 99) <= 20, "The alert rule should fire within two intervals of the first error $on: ${seen["pattern.rule-after"]}")
    check((value(seen["pattern.first-increase"]) ?: 0.0) > 0.0, "With the flag of patterns.md, increase() should count the first error $on: ${seen["pattern.first-increase"]}")
    check(seen["pattern.dashboard"] == "Shop RED", "The dashboard of patterns.md should load $on: ${seen["pattern.dashboard"]}")
    check(seen["pattern.panel"]?.startsWith("200 ") == true && (seen["pattern.panel"]?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0) > 0, "The panel of the dashboard should return data through Grafana $on: ${seen["pattern.panel"]}")
    check(seen["pattern.provisioned"] == "true", "Grafana should list the alert rule as provisioned from a file $on")
    // queries.md, for Spring Boot
    for (name in listOf("request-rate", "error-ratio", "p99", "resource-attribute", "by-trace", "errors", "errors-per-logger", "spring-route", "slow")) {
        check(count(seen["pattern.$name"]) > 0, "The query $name of queries.md should find data $on: ${seen["pattern.$name"]}")
    }
    check(value(seen["pattern.p99"])?.isNaN() == false, "The p99 of queries.md should be a number $on: ${seen["pattern.p99"]}")
    check(value(seen["pattern.error-ratio"])?.let { it > 0 && it < 1 } == true, "The error ratio should be between 0 and 1 $on: ${seen["pattern.error-ratio"]}")
    check(count(seen["pattern.pit-sdk"]) > 0 && count(seen["pattern.pit-distro"]) == 0, "target_info should name Micrometer as the SDK $on")
    check(count(seen["pattern.pit-instance"]) > 0, "service.instance.id should give the instance label $on")
    check(count(seen["pattern.pit-spring-name"]) > 0 && count(seen["pattern.pit-agent-name"]) == 0, "Spring Boot's server spans should be called http get /orders/{id} $on")
    check(listOf("\"service_name\"", "\"service_instance_id\"").all { seen["pattern.loki-labels"]?.contains(it) == true } && seen["pattern.loki-labels"]?.contains("trace_id") == false, "Loki should have service_name and service_instance_id but not trace_id as labels $on: ${seen["pattern.loki-labels"]}")
    val tags = seen["pattern.span-tags"] ?: ""
    check(listOf("\"uri\"", "\"method\"", "\"status\"", "\"outcome\"", "\"exception\"", "\"http.url\"").all { it in tags } && "\"http.route\"" !in tags, "Spring Boot's spans should have the attributes of queries.md $on: $tags")
    // setup pitfalls
    check(seen["step.default"] == "PT1M", "The OTLP step should be one minute by default $on: ${seen["step.default"]}")
    testedOn(setupPitfalls, "The default export step", boot)
    check(count(seen["noexport.logs"]) > 0 && count(seen["noexport.metrics"]) == 0 && count(seen["noexport.traces"]) == 0, "Without the annotations, only logs should arrive $on: ${seen["noexport.logs"]}, ${seen["noexport.metrics"]}, ${seen["noexport.traces"]}")
    testedOn(setupPitfalls, "A `@SpringBootTest` against the container", boot)
    check(count(seen["noappender.traces"]) > 0 && count(seen["noappender.metrics"]) > 0 && count(seen["noappender.logs"]) == 0, "Without the appender, Loki should stay empty while traces and metrics arrive $on: ${seen["noappender.traces"]}, ${seen["noappender.metrics"]}, ${seen["noappender.logs"]} ${seen["noappender.labels"]}")
    testedOn(setupPitfalls, "No OpenTelemetry Logback appender", boot)
    val same = seen["twins.same"] ?: ""
    check(same.startsWith("1 ") && (same.contains(" 5 ") || same.contains(" 1 ")) && same.endsWith("instance=false"), "Two instances without service.instance.id should share one series $on: $same")
    check(seen["twins.apart"]?.startsWith("2 ") == true && seen["twins.apart"]?.contains("instance=true") == true, "Two instances with service.instance.id should have two series $on: ${seen["twins.apart"]}")
    testedOn(setupPitfalls, "Two instances of a Spring Boot application", boot)
    check(count(seen["pattern.pit-red-dashboard"]) == 0, "The image's RED dashboard should stay empty for Spring Boot $on: ${seen["pattern.pit-red-dashboard"]}")
    testedOn(setupPitfalls, "The dashboards that come with the image", boot)
    // query pitfalls
    check(count(seen["defaults.milliseconds"]) > 0 && count(seen["defaults.seconds"]) == 0 && seen["defaults.names"]?.contains("http_server_requests_milliseconds_bucket") == true, "Without base-time-unit, the names should end in _milliseconds $on: ${seen["defaults.names"]}")
    check((seen["defaults.names"]?.contains("http_server_requests_max_milliseconds") == true) == (line == "4.2"), "Only Spring Boot 4.2 should send http_server_requests_max $on: ${seen["defaults.names"]}")
    check(count(seen["pattern.pit-servlet-error"]) > 0 && count(seen["pattern.pit-servlet-number"]) > 0 && count(seen["pattern.pit-servlet-severe"]) == 0, "Tomcat's error should reach Loki as ERROR through Logback $on")
    testedOn(queryPitfalls, "`http_server_requests_seconds_count` for Spring Boot's metrics", boot)
    check(count(seen["pattern.pit-agent-names"]) == 0 && count(seen["pattern.agent-request-rate"]) == 0 && count(seen["pattern.agent-route"]) == 0, "The agent's queries should find nothing for Spring Boot $on")
    testedOn(queryPitfalls, "A query written for the other instrumentation", boot)
    check(seen["defaults.buckets"]?.contains("\"data\":[\"+Inf\"]") == true && value(seen["defaults.p99"])?.isNaN() == true, "Without percentiles-histogram, only +Inf and NaN $on: ${seen["defaults.buckets"]}, ${seen["defaults.p99"]}")
    testedOn(queryPitfalls, "`histogram_quantile` over Spring Boot's request timer", boot)
    check(count(seen["native.series"]) > 0 && count(seen["native.count"]) == 0 && count(seen["native.bucket"]) == 0 && seen["native.names"]?.contains("\"http_server_requests_seconds\"") == true, "Exponential histograms should give one native histogram without _count $on: ${seen["native.names"]}")
    check(value(seen["native.p99-native"])?.isNaN() == false && (value(seen["native.native-request-rate"]) ?: 0.0) > 0.0 && value(seen["native.count-function"]) == 12.0, "The native queries of queries.md should work $on: ${seen["native.p99-native"]}, ${seen["native.native-request-rate"]}, ${seen["native.count-function"]}")
    testedOn(queryPitfalls, "`_count`, `_sum` or `_bucket` with exponential histograms", boot)
    check(count(seen["pattern.pit-team-label"]) == 0 && count(seen["pattern.pit-team-target"]) > 0 && count(seen["pattern.resource-attribute"]) > 0, "team should be only in target_info $on")
    testedOn(queryPitfalls, "A resource attribute as a label", boot)
    check(seen["first.increase"] == "1 0" && (value(seen["first.second"]) ?: 0.0) > 0.0, "Without the flag, increase() should miss the first error and see the second $on: ${seen["first.increase"]}, ${seen["first.second"]}")
    testedOn(queryPitfalls, "`increase()` or `rate()` over the first event", boot)
    check(count(seen["pattern.pit-trace-label"]) == 0 && count(seen["pattern.by-trace"]) > 0, "trace_id should work after the selector, not in it $on")
    testedOn(queryPitfalls, "`trace_id` in Loki's stream selector", boot)
    check(count(seen["pattern.pit-semconv-route"]) == 0 && count(seen["pattern.spring-route"]) > 0, "span.http.route should find nothing for Spring Boot $on")
    testedOn(queryPitfalls, "TraceQL with the semantic conventions", boot)
}

fun compareGrafana(seen: Map<String, String>) {
    check(seen["grafana.exported"] == "Shop exported", "The exported dashboard should load without an error: ${seen["grafana.exported"]}")
    val message = quote(flat(read(setupPitfalls)), "each query fails with ")
    check(seen["grafana.exported-query"]?.contains(message) == true && seen["grafana.exported-query"]?.startsWith("200") == false, "A query of the exported dashboard should fail with $message: ${seen["grafana.exported-query"]}")
    testedOn(setupPitfalls, "A dashboard exported \"for sharing externally\"", "Grafana 13.4")
    check(seen["grafana.nodata-rule"]?.contains("NoData") == true && seen["grafana.nodata-alert"] == "true", "A rule without noDataState should be NoData and fire DatasourceNoData: ${seen["grafana.nodata-rule"]}, ${seen["grafana.nodata-alert"]}")
    check(seen["grafana.5xx-rule"]?.startsWith("inactive") == true, "The rule of patterns.md should stay inactive without errors: ${seen["grafana.5xx-rule"]}")
    testedOn(setupPitfalls, "An alert rule without `noDataState`", "Grafana 13.4")
}

// ---------------------------------------------------------------- the agent

fun agent(): Path {
    val path = "io/opentelemetry/javaagent/opentelemetry-javaagent/$agentVersion/opentelemetry-javaagent-$agentVersion.jar"
    val jar = download(path)
    val expected = read(download("$path.sha1")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-1", jar).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-1 for $jar")
    return jar
}

fun freePort(): Int = ServerSocket(0).use { it.localPort }

fun httpGet(url: String): String = try {
    http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString()).body()
} catch (e: IOException) {
    "error ${e.message}"
}

fun httpStatus(url: String): Int = try {
    http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
} catch (e: IOException) {
    -1
}

fun encode(text: String): String = URLEncoder.encode(text, StandardCharsets.UTF_8)

/** The same summary as Probe.summary of the Java probes. */
fun summary(body: String): String {
    if ("\"status\":\"error\"" in body || !("\"result\"" in body || "\"traces\"" in body)) return "error ${body.take(300)}"
    val count = listOf("\"traceID\":", "\"metric\":", "\"stream\":").sumOf { part -> Regex(Regex.escape(part)).findAll(body).count() }
    val first = Regex("\"value\":\\[[0-9.]+,\"([^\"]+)\"\\]").find(body)?.groupValues?.get(1)
    return "$count" + (first?.let { " $it" } ?: "")
}

class Ports(val grafana: Int, val otlp: Int, val prometheus: Int, val tempo: Int, val loki: Int)

fun query(ports: Ports, kind: String, text: String): String = when (kind) {
    "promql" -> httpGet("http://localhost:${ports.prometheus}/api/v1/query?query=${encode(text)}")
    "logql" -> {
        val now = System.currentTimeMillis() * 1_000_000L
        httpGet("http://localhost:${ports.loki}/loki/api/v1/query_range?query=${encode(text)}&start=${now - 600_000_000_000L}&end=$now&limit=100")
    }
    else -> httpGet("http://localhost:${ports.tempo}/api/search?q=${encode(text)}&limit=50")
}

fun eventually(millis: Long, call: () -> String, done: (String) -> Boolean): String {
    val end = System.currentTimeMillis() + millis
    var last = call()
    while (!done(last) && System.currentTimeMillis() < end) {
        Thread.sleep(500)
        last = call()
    }
    return last
}

fun found(body: String) = summary(body).let { !it.startsWith("0") && !it.startsWith("error") }

/** Runs a Spring Boot 4.2 application with the agent against the image started with the engine, and runs every query. */
fun withAgent(): Map<String, String> {
    val dir = project("agent-shop", mapOf(
        "pom.xml" to pom("4.2", ""),
        "src/main/java/com/acme/shop/ShopApplication.java" to shopApplication,
        "src/main/java/com/acme/shop/OrderController.java" to orderController,
        "src/main/resources/application.properties" to "spring.application.name=shop\n",
    ))
    val built = exec(dir, mvn("package", "-DskipTests"))
    val jar = dir.resolve("target/shop-1.0.jar")
    check(built.exit == 0 && jar.exists(), "The application for the agent should build: ${built.tail()}")
    if (!jar.exists()) return emptyMap()
    val name = "verify-lgtm-agent"
    engine("stop", "-t", "2", name)
    val started = engine("run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::3000", "-p", "127.0.0.1::4318", "-p", "127.0.0.1::9090", "-p", "127.0.0.1::3200", "-p", "127.0.0.1::3100", image)
    check(started.exit == 0, "The image should start: ${started.tail()}")
    val seen = mutableMapOf<String, String>()
    var process: Process? = null
    try {
        fun port(port: Int) = javaLines(engine("port", name, "$port").output).firstOrNull { ':' in it }?.substringAfterLast(':')?.trim()?.toIntOrNull() ?: -1
        val ports = Ports(port(3000), port(4318), port(9090), port(3200), port(3100))
        val ready = listOf("http://localhost:${ports.grafana}/api/health", "http://localhost:${ports.prometheus}/-/ready", "http://localhost:${ports.tempo}/ready", "http://localhost:${ports.loki}/ready", "http://localhost:${ports.otlp}/v1/traces")
        val end = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < end && ready.any { httpStatus(it) !in setOf(200, 405) }) Thread.sleep(1000)
        Thread.sleep(3000)
        val serverPort = freePort()
        val log = Files.createTempFile(work, "agent", ".txt")
        val builder = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-javaagent:${agent()}", "-Dserver.port=$serverPort", "-jar", jar.toString())
            .directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment().keys.removeIf { it.startsWith("OTEL_") || it.startsWith("MANAGEMENT_") || it in setOf("JAVA_TOOL_OPTIONS", "JAVA_OPTS", "JDK_JAVA_OPTIONS") }
        builder.environment()["OTEL_EXPORTER_OTLP_ENDPOINT"] = "http://localhost:${ports.otlp}"
        builder.environment()["OTEL_METRIC_EXPORT_INTERVAL"] = "1000"
        process = builder.start()
        for (attempt in 1..240) {
            if ("Started ShopApplication" in read(log) || !process.isAlive) break
            Thread.sleep(500)
        }
        fun traffic() = listOf(1, 2, 3, 4, 0, 9).forEach { httpGet("http://localhost:$serverPort/orders/$it") }
        traffic()
        Thread.sleep(3000)
        traffic()
        seen["agent.rate"] = summary(eventually(30_000, { query(ports, "promql", "sum(rate(http_server_request_duration_seconds_count{job=\"shop\"}[1m]))") }, { found(it) && !summary(it).endsWith(" 0") }))
        val traces = eventually(30_000, { query(ports, "traceql", "{resource.service.name=\"shop\" && duration > 200ms}") }, ::found)
        val traceId = Regex("\"traceID\":\"([0-9a-f]+)\"").find(traces)?.groupValues?.get(1) ?: "none"
        eventually(30_000, { query(ports, "logql", "{service_name=\"shop\"} | trace_id=\"$traceId\"") }, ::found)
        for ((key, query) in allQueries()) seen["agent.$key"] = summary(query(ports, query.first, query.second.replace(sampleTraceId, traceId)))
        seen["agent.loki-labels"] = httpGet("http://localhost:${ports.loki}/loki/api/v1/labels")
        seen["agent.span-tags"] = httpGet("http://localhost:${ports.tempo}/api/v2/search/tags?scope=span")
        seen["agent.output"] = javaLines(read(log)).takeLast(5).joinToString(" | ").take(800)
    } finally {
        process?.destroy()
        process?.waitFor(30, TimeUnit.SECONDS)
        engine("stop", "-t", "2", name)
    }
    return seen
}

fun compareAgent(seen: Map<String, String>) {
    check((value(seen["agent.rate"]) ?: 0.0) > 0.0, "The agent's requests should reach Prometheus: ${seen["agent.rate"]} ${seen["agent.output"]}")
    for (name in listOf("agent-request-rate", "agent-p99", "by-trace", "errors", "errors-per-logger", "agent-route", "slow", "pit-agent-names", "pit-distro")) {
        check(count(seen["agent.$name"]) > 0, "The query $name should find the agent's data: ${seen["agent.$name"]}")
    }
    check(value(seen["agent.agent-p99"])?.isNaN() == false, "The agent's p99 should be a number: ${seen["agent.agent-p99"]}")
    check(count(seen["agent.pit-instance"]) > 0, "The agent should set the instance label")
    testedOn(setupPitfalls, "Two instances of a Spring Boot application", "Agent")
    check(count(seen["agent.pit-red-dashboard"]) > 0, "The image's RED dashboard should show the agent's requests: ${seen["agent.pit-red-dashboard"]}")
    testedOn(setupPitfalls, "The dashboards that come with the image", "Agent")
    check(count(seen["agent.request-rate"]) == 0 && count(seen["agent.spring-route"]) == 0 && count(seen["agent.pit-seconds"]) == 0, "Spring Boot's queries should find nothing for the agent")
    testedOn(queryPitfalls, "A query written for the other instrumentation", "Agent")
    check(count(seen["agent.pit-servlet-severe"]) > 0 && count(seen["agent.pit-servlet-number"]) > 0 && count(seen["agent.pit-servlet-error"]) == 0, "With the agent, Tomcat's error should reach Loki as SEVERE only: ${seen["agent.pit-servlet-severe"]}, ${seen["agent.pit-servlet-number"]}, ${seen["agent.pit-servlet-error"]}")
    testedOn(queryPitfalls, "`severity_text=\"ERROR\"` to find the error logs", "Agent")
    check(count(seen["agent.pit-trace-label"]) == 0, "trace_id should not be a Loki label for the agent")
    testedOn(queryPitfalls, "`trace_id` in Loki's stream selector", "Agent")
    check(count(seen["agent.pit-semconv-route"]) > 0 && count(seen["agent.pit-agent-name"]) > 0 && count(seen["agent.pit-spring-name"]) == 0, "The agent's spans should have http.route and upper-case names")
    testedOn(queryPitfalls, "TraceQL with the semantic conventions", "Agent")
    val labels = seen["agent.loki-labels"] ?: ""
    check("\"service_name\"" in labels && "\"service_instance_id\"" in labels && "trace_id" !in labels, "The agent's Loki labels should be service_name and service_instance_id: $labels")
    val tags = seen["agent.span-tags"] ?: ""
    check(listOf("\"http.route\"", "\"http.request.method\"", "\"http.response.status_code\"", "\"url.path\"").all { it in tags }, "The agent's spans should have the attributes of queries.md: $tags")
}

// ---------------------------------------------------------------- documentation

fun sources() {
    check("intended for development, demo, and testing environments" in get("https://raw.githubusercontent.com/grafana/docker-otel-lgtm/main/README.md"), "The README of docker-otel-lgtm should say that the image is for development, demo and testing")
    for ((line, boot) in boots) {
        val bom = get("${central}org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")
        val managed = { property: String -> Regex("<$property>([^<]+)<").find(bom)?.groupValues?.get(1) }
        check(managed("testcontainers.version") == testcontainers[line], "Spring Boot $boot should manage Testcontainers ${testcontainers[line]}: ${managed("testcontainers.version")}")
        check(managed("opentelemetry.version") == opentelemetry[line], "Spring Boot $boot should manage OpenTelemetry ${opentelemetry[line]}: ${managed("opentelemetry.version")}")
        val appender = appenders.getValue(line)
        val pom = get("${central}io/opentelemetry/instrumentation/opentelemetry-logback-appender-1.0/$appender/opentelemetry-logback-appender-1.0-$appender.pom")
        val api = Regex("<artifactId>opentelemetry-api</artifactId>\\s*<version>([^<]+)<").find(pom)?.groupValues?.get(1)
        check(api == opentelemetry[line], "The appender $appender should use opentelemetry-api ${opentelemetry[line]}: $api")
        check("$appender uses ${opentelemetry[line]} like Spring Boot $boot" in flat(read(patterns)), "patterns.md should match the appender $appender with Spring Boot $boot")
    }
    check("on Spring Boot 3.5.16 with Testcontainers 1.21.4 and on Spring Boot 4.2.1 with Testcontainers 2.0.5" in flat(read(patterns)), "patterns.md should name the versions")
    for ((path, version) in listOf("io/opentelemetry/javaagent/opentelemetry-javaagent" to agentVersion, "io/opentelemetry/instrumentation/opentelemetry-logback-appender-1.0" to appenders.getValue("4.2"))) {
        val latest = Regex("<release>([^<]+)<").find(get("$central$path/maven-metadata.xml"))?.groupValues?.get(1)
        if (latest != null && latest != version) notes += "${path.substringAfterLast('/')} $latest is out, the skills name $version"
    }
    try {
        val latest = Regex("\"tag_name\":\\s*\"v?([^\"]+)\"").find(get("https://api.github.com/repos/grafana/docker-otel-lgtm/releases/latest"))?.groupValues?.get(1)
        if (latest != null && latest != lgtmVersion) notes += "grafana/otel-lgtm $latest is out, the skills name $lgtmVersion"
    } catch (e: IOException) {
        notes += "The latest release of docker-otel-lgtm could not be read: ${e.message}"
    }
    for (file in listOf(setupSkill, patterns, setupPitfalls, querySkill, queries, queryPitfalls)) {
        val pinned = Regex("otel-lgtm:(\\d[\\w.]*)").findAll(read(file)).map { it.groupValues[1] }.toSet()
        check(pinned.all { it == lgtmVersion }, "$file should pin otel-lgtm $lgtmVersion: $pinned")
    }
}

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/grafana-lgtm")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

val tested = mutableMapOf<Pair<Path, String>, MutableSet<String>>()

fun testedOn(file: Path, text: String, vararg where: String) {
    tested.getOrPut(file to text) { mutableSetOf() } += where
}

/** Each row of a pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn(file: Path) {
    val rows = read(file).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { it.first == file && row.startsWith("| " + it.second) }
        check(keys.size == 1, "$file: no probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "$file, ${keys[0].second}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
}

fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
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

fun exec(dir: Path, command: List<String>): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(30, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 30 minutes: $command")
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
engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
    ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-grafana-lgtm")
clock()
sources()
theImage()
for (line in boots.keys) {
    val seen = spring(line)
    compareSpring(line, seen)
    if (line == "4.2") compareGrafana(seen)
}
compareAgent(withAgent())
links()
compareTestedOn(setupPitfalls)
compareTestedOn(queryPitfalls)
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
