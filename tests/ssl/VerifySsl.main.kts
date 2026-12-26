#!/usr/bin/env kotlin
/*
 * Checks the ssl plugin. Run from the repository root with JDK 21 or newer:
 * kotlin tests/ssl/VerifySsl.main.kts
 *
 * It reads the configuration metadata and the classes of Spring Boot 3.0 to 4.2 from Maven Central, for the version in
 * which each feature came and for every property that the skills name. It makes certificates with keytool, and runs a
 * probe for each pitfall on Spring Boot 3.5 and 4.2: Tomcat with mutual TLS, the RestClient of Spring Boot on the JDK
 * client and on Apache HttpClient against JDK HTTPS servers, reloads of the bundles, the ssl health and metric, and the
 * TLS settings of Kafka, Redis, RabbitMQ and MongoDB without their servers. It builds the examples of patterns.md and
 * to-bundles.md in Java and Kotlin with the certificates that the script of certificates.md makes, runs the commands of
 * certificates.md (the openssl ones only with OpenSSL 3) and the grep of ssl-upgrade, and checks every link. It needs no
 * Docker. Everything is cached in $TMPDIR/verify-ssl, with its own local Maven repository, so ~/.m2 stays as it is.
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
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.util.Base64
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-ssl")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
var work: Path = Path.of("")
var certs: Path = Path.of("")

val code: Path = Path.of("plugins/ssl/skills/ssl-code")
val upgrade: Path = Path.of("plugins/ssl/skills/ssl-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val certificatesFile: Path = code.resolve("references/certificates.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val toBundlesFile: Path = upgrade.resolve("references/to-bundles.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val mavenVersion = "3.9.16"
val kotlinVersion = "2.4.21"
val password = "changeit"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- certificates

fun keytool(dir: Path, vararg args: String, input: ByteArray? = null): ByteArray {
    val command = listOf(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()) + args
    val process = ProcessBuilder(command).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
    val out = process.inputStream.readAllBytes()
    if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) throw IOException("keytool ${args.joinToString(" ")} failed")
    return out
}

/** A key pair in [store].p12 with alias [alias], signed by the CA in [ca].p12, its chain imported, and the PEM files [store].crt and [store].key. */
fun signed(dir: Path, store: String, dname: String, ca: String = "ca", alias: String = store, extensions: List<String> = listOf("SAN=dns:localhost,ip:127.0.0.1"), validity: List<String> = listOf("-validity", "825")) {
    keytool(dir, "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dname, "-keystore", "$store.p12", "-storepass", password)
    val request = keytool(dir, "-certreq", "-alias", alias, "-keystore", "$store.p12", "-storepass", password)
    val ext = extensions.flatMap { listOf("-ext", it) }
    val certificate = keytool(dir, *(listOf("-gencert", "-alias", ca, "-keystore", "$ca.p12", "-storepass", password, "-rfc") + ext + validity).toTypedArray(), input = request)
    dir.resolve("$store-chain.pem").toFile().writeBytes(certificate + Files.readAllBytes(dir.resolve("$ca.pem")))
    keytool(dir, "-importcert", "-alias", alias, "-file", "$store-chain.pem", "-keystore", "$store.p12", "-storepass", password, "-noprompt")
    pem(dir, store, alias)
}

fun selfSigned(dir: Path, name: String, dname: String, validity: List<String> = listOf("-validity", "3650")) {
    keytool(dir, *(listOf("-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dname, "-ext", "bc:c", "-keystore", "$name.p12", "-storepass", password) + validity).toTypedArray())
    keytool(dir, "-exportcert", "-alias", name, "-keystore", "$name.p12", "-storepass", password, "-rfc", "-file", "$name.pem")
}

/** Writes [store].crt with the chain and [store].key with the PKCS#8 private key of [alias]. */
fun pem(dir: Path, store: String, alias: String) {
    val keyStore = KeyStore.getInstance("PKCS12")
    Files.newInputStream(dir.resolve("$store.p12")).use { keyStore.load(it, password.toCharArray()) }
    val key = keyStore.getKey(alias, password.toCharArray()) as PrivateKey
    val encoder = Base64.getMimeEncoder(64, "\n".toByteArray())
    dir.resolve("$store.key").writeText("-----BEGIN PRIVATE KEY-----\n" + encoder.encodeToString(key.encoded) + "\n-----END PRIVATE KEY-----\n")
    dir.resolve("$store.crt").writeText(keyStore.getCertificateChain(alias).joinToString("") {
        "-----BEGIN CERTIFICATE-----\n" + encoder.encodeToString(it.encoded) + "\n-----END CERTIFICATE-----\n"
    })
}

fun truststore(dir: Path, name: String, ca: String) {
    keytool(dir, "-importcert", "-alias", ca, "-file", "$ca.pem", "-keystore", "$name.p12", "-storepass", password, "-noprompt")
}

fun certificates(dir: Path) {
    Files.createDirectories(dir)
    selfSigned(dir, "ca", "CN=Demo CA")
    selfSigned(dir, "other-ca", "CN=Other CA")
    signed(dir, "server", "CN=localhost, O=First")
    signed(dir, "server2", "CN=localhost, O=Second")
    signed(dir, "server-nosan", "CN=localhost", extensions = emptyList())
    signed(dir, "server-dnsonly", "CN=localhost", extensions = listOf("SAN=dns:localhost"))
    signed(dir, "server-other", "CN=localhost, O=Other", ca = "other-ca")
    signed(dir, "server-expired", "CN=localhost, O=Expired", validity = listOf("-startdate", "-30d", "-validity", "2"))
    signed(dir, "server-expiring", "CN=localhost, O=Expiring", validity = listOf("-validity", "5"))
    signed(dir, "client", "CN=client-a", extensions = listOf("EKU=clientAuth"))
    signed(dir, "client-b", "CN=client-b", extensions = listOf("EKU=clientAuth"))
    // Two keys in one keystore: a and b.
    signed(dir, "twokeys", "CN=client-a", alias = "a", extensions = listOf("EKU=clientAuth"))
    keytool(dir, "-importkeystore", "-srckeystore", "client-b.p12", "-srcstorepass", password, "-srcalias", "client-b", "-destkeystore", "twokeys.p12", "-deststorepass", password, "-destalias", "b")
    // Two server keys in one keystore: a and b.
    signed(dir, "servers", "CN=localhost, O=First", alias = "a")
    keytool(dir, "-importkeystore", "-srckeystore", "server2.p12", "-srcstorepass", password, "-srcalias", "server2", "-destkeystore", "servers.p12", "-deststorepass", password, "-destalias", "b")
    selfSigned(dir, "expired-ca", "CN=Expired CA", listOf("-startdate", "-30d", "-validity", "2"))
    truststore(dir, "expired-ca-truststore", "expired-ca")
    truststore(dir, "truststore", "ca")
    truststore(dir, "other-truststore", "other-ca")
}

// ---------------------------------------------------------------- Maven projects

fun dependency(group: String, artifact: String, scope: String = "compile", version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>" + (version?.let { "<version>$it</version>" } ?: "") + "<scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

fun pom(name: String, boot: String, dependencies: String, properties: String = ""): String = """
    <project xmlns="http://maven.apache.org/POM/4.0.0">
      <modelVersion>4.0.0</modelVersion>
      <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
      <groupId>demo</groupId><artifactId>$name</artifactId><version>1.0</version>
      <properties><java.version>21</java.version>$properties</properties>
      <dependencies>
        $dependencies
      </dependencies>
    </project>
""".trimIndent() + "\n"

fun project(name: String, boot: String, dependencies: String, files: Map<String, String>, properties: String = ""): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom(name, boot, dependencies, properties))
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun web(boot: String) = if (boot.startsWith("4.")) boot("spring-boot-starter-webmvc") + boot("spring-boot-starter-restclient") else boot("spring-boot-starter-web")

// ---------------------------------------------------------------- probes

/** Prints OBSERVE key=value: the value, or the exception and its root cause. */
val probeObserve = """
    package probe;

    import java.util.concurrent.Callable;

    final class Observe {
        static void observe(String key, Callable<Object> action) {
            String value;
            try {
                value = String.valueOf(action.call());
            } catch (Throwable e) {
                value = describe(e);
            }
            System.out.println("OBSERVE " + key + "=" + value.replace('\n', ' '));
        }

        static String describe(Throwable e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            return "EXCEPTION " + e.getClass().getName() + " :: ROOT " + root.getClass().getName() + " " + root.getMessage();
        }
    }
""".trimIndent() + "\n"

/** TLS on the side of the probe: SSL contexts from the generated stores, a JDK HTTPS server that answers with what it saw, and a call that reports the server certificate. */
fun probeTls() = """
    package probe;

    import com.sun.net.httpserver.HttpsConfigurator;
    import com.sun.net.httpserver.HttpsExchange;
    import com.sun.net.httpserver.HttpsParameters;
    import com.sun.net.httpserver.HttpsServer;

    import javax.net.ssl.KeyManagerFactory;
    import javax.net.ssl.SSLContext;
    import javax.net.ssl.SSLPeerUnverifiedException;
    import javax.net.ssl.SSLSession;
    import javax.net.ssl.TrustManagerFactory;
    import java.io.InputStream;
    import java.net.InetSocketAddress;
    import java.net.URI;
    import java.net.http.HttpClient;
    import java.net.http.HttpRequest;
    import java.net.http.HttpResponse;
    import java.nio.charset.StandardCharsets;
    import java.nio.file.Files;
    import java.nio.file.Path;
    import java.security.KeyStore;
    import java.security.cert.X509Certificate;
    import java.time.Duration;
    import java.util.concurrent.Executors;

    final class Tls {
        static final String CERTS = "${certs.toString().replace("\\", "\\\\")}";
        static final char[] PASSWORD = "$password".toCharArray();

        static String file(String name) {
            return "file:" + Path.of(CERTS, name);
        }

        static KeyStore load(String name) throws Exception {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(Path.of(CERTS, name))) {
                store.load(in, PASSWORD);
            }
            return store;
        }

        static SSLContext context(String keystore, String truststore) throws Exception {
            KeyManagerFactory keys = null;
            if (keystore != null) {
                keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                keys.init(load(keystore), PASSWORD);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(load(truststore));
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys == null ? null : keys.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        }

        /** An HTTPS server that answers each request with its protocol and the subject of the client certificate, and closes the connection. */
        static HttpsServer server(String keystore, String clientTruststore, String... protocols) throws Exception {
            SSLContext context = context(keystore, clientTruststore == null ? "truststore.p12" : clientTruststore);
            HttpsServer server = HttpsServer.create(new InetSocketAddress(0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(context) {
                @Override
                public void configure(HttpsParameters parameters) {
                    var ssl = context.getDefaultSSLParameters();
                    ssl.setNeedClientAuth(clientTruststore != null);
                    if (protocols.length > 0) ssl.setProtocols(protocols);
                    parameters.setSSLParameters(ssl);
                }
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", exchange -> {
                SSLSession session = ((HttpsExchange) exchange).getSSLSession();
                String client;
                try {
                    client = ((X509Certificate) session.getPeerCertificates()[0]).getSubjectX500Principal().getName();
                } catch (SSLPeerUnverifiedException e) {
                    client = "none";
                }
                byte[] body = (session.getProtocol() + " client=" + client).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Connection", "close");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        }

        static String url(HttpsServer server, String host) {
            return "https://" + host + ":" + server.getAddress().getPort() + "/";
        }

        /** A GET with a new JDK client: the status, the body and the subject of the server certificate. */
        static String call(SSLContext context, String url) throws Exception {
            try (HttpClient client = HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(5)).build()) {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
                String server = response.sslSession().map(s -> {
                    try {
                        return ((X509Certificate) s.getPeerCertificates()[0]).getSubjectX500Principal().getName();
                    } catch (SSLPeerUnverifiedException e) {
                        return "unverified";
                    }
                }).orElse("plain");
                return response.statusCode() + " " + response.body() + " | server=" + server;
            }
        }
    }
""".trimIndent() + "\n"

/** Starts the probe application with properties and closes it. */
val probeApps = """
    package probe;

    import org.springframework.boot.builder.SpringApplicationBuilder;
    import org.springframework.context.ConfigurableApplicationContext;

    import java.util.LinkedHashMap;
    import java.util.Map;

    final class Apps {
        static ConfigurableApplicationContext start(Map<String, String> properties) {
            Map<String, Object> all = new LinkedHashMap<>();
            all.put("server.port", "0");
            all.put("spring.main.banner-mode", "off");
            all.putAll(properties);
            return new SpringApplicationBuilder(ProbeApp.class).properties(all).run();
        }

        static String port(ConfigurableApplicationContext context) {
            return context.getEnvironment().getProperty("local.server.port");
        }

        static String managementPort(ConfigurableApplicationContext context) {
            return context.getEnvironment().getProperty("local.management.port");
        }

        static Map<String, String> jks(String bundle, String keystore, String truststore) {
            Map<String, String> properties = new LinkedHashMap<>();
            String prefix = "spring.ssl.bundle.jks." + bundle + ".";
            if (keystore != null) {
                properties.put(prefix + "keystore.location", Tls.file(keystore));
                properties.put(prefix + "keystore.password", "$password");
                properties.put(prefix + "keystore.type", "PKCS12");
            }
            if (truststore != null) {
                properties.put(prefix + "truststore.location", Tls.file(truststore));
                properties.put(prefix + "truststore.password", "$password");
                properties.put(prefix + "truststore.type", "PKCS12");
            }
            return properties;
        }

        @SafeVarargs
        static Map<String, String> merge(Map<String, String>... maps) {
            Map<String, String> all = new LinkedHashMap<>();
            for (Map<String, String> map : maps) all.putAll(map);
            return all;
        }
    }
""".trimIndent() + "\n"

val probeApp = """
    package probe;

    import jakarta.servlet.http.HttpServletRequest;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.web.bind.annotation.GetMapping;
    import org.springframework.web.bind.annotation.RestController;

    import java.security.cert.X509Certificate;

    @SpringBootApplication
    public class ProbeApp {
    }

    @RestController
    class WhoController {
        @GetMapping("/who")
        String who(HttpServletRequest request) {
            X509Certificate[] chain = (X509Certificate[]) request.getAttribute("jakarta.servlet.request.X509Certificate");
            return "client=" + (chain == null ? "none" : chain[0].getSubjectX500Principal().getName());
        }
    }
""".trimIndent() + "\n"

val serverProbe = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.context.ConfigurableApplicationContext;

    import java.nio.file.Files;
    import java.nio.file.Path;
    import java.nio.file.StandardCopyOption;
    import java.util.Map;

    import static probe.Apps.jks;
    import static probe.Apps.merge;
    import static probe.Observe.observe;

    class ServerProbeTest {
        static Map<String, String> server() {
            return merge(jks("server", "server.p12", "truststore.p12"), Map.of("server.ssl.bundle", "server"));
        }

        static void start(String key, Map<String, String> properties, Action action) {
            ConfigurableApplicationContext context;
            try {
                context = Apps.start(properties);
            } catch (Throwable e) {
                observe(key + "-start", () -> Observe.describe(e));
                return;
            }
            observe(key + "-start", () -> "started");
            try (context) {
                action.run(context);
            } catch (Exception e) {
                observe(key + "-action", () -> Observe.describe(e));
            }
        }

        interface Action {
            void run(ConfigurableApplicationContext context) throws Exception;
        }

        @Test
        void clientAuth() {
            for (String mode : new String[] {"want", "need"}) {
                start("client-auth-" + mode, merge(server(), Map.of("server.ssl.client-auth", mode)), context -> {
                    String url = "https://localhost:" + Apps.port(context) + "/who";
                    observe("client-auth-" + mode + "-without-cert", () -> Tls.call(Tls.context(null, "truststore.p12"), url));
                    observe("client-auth-" + mode + "-with-cert", () -> Tls.call(Tls.context("client.p12", "truststore.p12"), url));
                    observe("client-auth-" + mode + "-other-ca-cert", () -> Tls.call(Tls.context("server-other.p12", "truststore.p12"), url));
                });
            }
            start("client-auth-need-no-truststore", merge(jks("server", "server.p12", null), Map.of("server.ssl.bundle", "server", "server.ssl.client-auth", "need")), context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                observe("client-auth-need-no-truststore-with-cert", () -> Tls.call(Tls.context("client.p12", "truststore.p12"), url));
            });
            start("client-auth-none", server(), context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                observe("client-auth-none-with-cert", () -> Tls.call(Tls.context("client.p12", "truststore.p12"), url));
            });
        }

        @Test
        void management() {
            Map<String, String> actuator = Map.of("management.server.port", "0", "management.endpoints.web.exposure.include", "health");
            start("management", merge(server(), actuator), context -> {
                observe("management-http", () -> Tls.call(Tls.context(null, "truststore.p12"), "http://localhost:" + Apps.managementPort(context) + "/actuator/health"));
                observe("management-https", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.managementPort(context) + "/actuator/health"));
            });
            start("management-bundle", merge(server(), actuator, Map.of("management.server.ssl.bundle", "server")), context -> {
                observe("management-bundle-http", () -> Tls.call(Tls.context(null, "truststore.p12"), "http://localhost:" + Apps.managementPort(context) + "/actuator/health"));
                observe("management-bundle-https", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.managementPort(context) + "/actuator/health"));
            });
        }

        @Test
        void keys() {
            Map<String, String> mismatch = Map.of(
                    "spring.ssl.bundle.pem.mismatch.keystore.certificate", Tls.file("server.crt"),
                    "spring.ssl.bundle.pem.mismatch.keystore.private-key", Tls.file("server2.key"),
                    "server.ssl.bundle", "mismatch");
            start("mismatch", mismatch, context -> observe("mismatch-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
            start("mismatch-verify", merge(mismatch, Map.of("spring.ssl.bundle.pem.mismatch.keystore.verify-keys", "true")), context -> {
            });
            start("both", merge(server(), Map.of("server.ssl.key-store", Tls.file("server2.p12"), "server.ssl.key-store-password", "$password")), context ->
                    observe("both-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
            start("alias-none", merge(jks("server", "servers.p12", null), Map.of("server.ssl.bundle", "server")), context ->
                    observe("alias-none-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
            start("alias-b", merge(jks("server", "servers.p12", null), Map.of("server.ssl.bundle", "server", "spring.ssl.bundle.jks.server.key.alias", "b")), context ->
                    observe("alias-b-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
            start("alias-missing", merge(jks("server", "servers.p12", null), Map.of("server.ssl.bundle", "server", "spring.ssl.bundle.jks.server.key.alias", "c")), context -> {
            });
        }

        @Test
        void expiry() {
            Map<String, String> health = Map.of("management.endpoints.web.exposure.include", "health,metrics", "management.endpoint.health.show-details", "always",
                    "management.endpoint.health.probes.enabled", "true");
            Map<String, Map<String, String>> cases = new java.util.LinkedHashMap<>();
            cases.put("expiring", merge(jks("expiring", "server-expiring.p12", null), jks("valid", "server.p12", null)));
            cases.put("expired", merge(jks("expired", "server-expired.p12", null), jks("valid", "server.p12", null)));
            cases.put("expired-truststore", merge(jks("old", null, "expired-ca-truststore.p12"), jks("valid", "server.p12", null)));
            cases.forEach((name, bundles) -> start("health-" + name, merge(bundles, health), context -> {
                for (String path : new String[] {"", "/ssl", "/liveness", "/readiness"}) {
                    observe("health-" + name + path.replace('/', '-'), () -> Tls.call(Tls.context(null, "truststore.p12"), "http://localhost:" + Apps.port(context) + "/actuator/health" + path));
                }
                String bundle = name.equals("expiring") ? "expiring" : name.equals("expired") ? "expired" : "old&tag=source:truststore";
                observe("metric-" + name, () -> Tls.call(Tls.context(null, "truststore.p12"), "http://localhost:" + Apps.port(context) + "/actuator/metrics/ssl.chain.expiry?tag=bundle:" + bundle));
            }));
            start("client-cert-server", merge(jks("server", "client.p12", null), Map.of("server.ssl.bundle", "server")), context ->
                    observe("client-cert-server-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
            start("expired-server", merge(jks("expired", "server-expired.p12", null), Map.of("server.ssl.bundle", "expired")), context ->
                    observe("expired-server-call", () -> Tls.call(Tls.context(null, "truststore.p12"), "https://localhost:" + Apps.port(context) + "/who")));
        }

        /** Copies [from].crt and [from].key over the files in [dir], each with an atomic move. */
        static void replace(Path dir, String from) throws Exception {
            for (String ext : new String[] {"crt", "key"}) {
                Path temp = dir.resolve("next." + ext);
                Files.copy(Path.of(Tls.CERTS, from + "." + ext), temp, StandardCopyOption.REPLACE_EXISTING);
                Files.move(temp, dir.resolve("tls." + ext), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        }

        /** Calls until the server certificate is that of the second server, for at most 20 seconds. */
        static String waitForSecond(String url) throws Exception {
            long start = System.nanoTime();
            String last = "";
            while (System.nanoTime() - start < 20_000_000_000L) {
                last = Tls.call(Tls.context(null, "truststore.p12"), url);
                if (last.contains("O=Second")) return "rotated";
                Thread.sleep(250);
            }
            return "not rotated: " + last;
        }

        @Test
        void rotation() throws Exception {
            Path dir = Files.createTempDirectory("rotation");
            Files.copy(Path.of(Tls.CERTS, "server.crt"), dir.resolve("tls.crt"));
            Files.copy(Path.of(Tls.CERTS, "server.key"), dir.resolve("tls.key"));
            Map<String, String> bundle = Map.of(
                    "spring.ssl.bundle.pem.server.keystore.certificate", "file:" + dir.resolve("tls.crt"),
                    "spring.ssl.bundle.pem.server.keystore.private-key", "file:" + dir.resolve("tls.key"),
                    "spring.ssl.bundle.pem.server.reload-on-update", "true",
                    "spring.ssl.bundle.watch.file.quiet-period", "1s",
                    "server.ssl.bundle", "server");
            start("rotation-bundle", bundle, context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                observe("rotation-bundle-before", () -> Tls.call(Tls.context(null, "truststore.p12"), url));
                replace(dir, "server2");
                observe("rotation-bundle-after", () -> waitForSecond(url));
            });

            Path plain = Files.createTempDirectory("rotation-plain");
            Files.copy(Path.of(Tls.CERTS, "server.crt"), plain.resolve("tls.crt"));
            Files.copy(Path.of(Tls.CERTS, "server.key"), plain.resolve("tls.key"));
            start("rotation-properties", Map.of("server.ssl.certificate", "file:" + plain.resolve("tls.crt"), "server.ssl.certificate-private-key", "file:" + plain.resolve("tls.key")), context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                replace(plain, "server2");
                observe("rotation-properties-after", () -> waitForSecond(url));
            });

            start("rotation-no-reload", merge(bundle, Map.of("spring.ssl.bundle.pem.server.reload-on-update", "false")), context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                replace(dir, "server");
                observe("rotation-no-reload-after", () -> Tls.call(Tls.context(null, "truststore.p12"), url));
            });

            // A Kubernetes secret volume: tls.crt -> ..data/tls.crt, and an update swaps the ..data link.
            Path secret = Files.createTempDirectory("secret");
            Path first = Files.createDirectory(secret.resolve("..2026_first"));
            Files.copy(Path.of(Tls.CERTS, "server.crt"), first.resolve("tls.crt"));
            Files.copy(Path.of(Tls.CERTS, "server.key"), first.resolve("tls.key"));
            Files.createSymbolicLink(secret.resolve("..data"), Path.of("..2026_first"));
            Files.createSymbolicLink(secret.resolve("tls.crt"), Path.of("..data/tls.crt"));
            Files.createSymbolicLink(secret.resolve("tls.key"), Path.of("..data/tls.key"));
            Map<String, String> k8s = merge(bundle, Map.of(
                    "spring.ssl.bundle.pem.server.keystore.certificate", "file:" + secret.resolve("tls.crt"),
                    "spring.ssl.bundle.pem.server.keystore.private-key", "file:" + secret.resolve("tls.key")));
            start("rotation-symlink", k8s, context -> {
                String url = "https://localhost:" + Apps.port(context) + "/who";
                Path second = Files.createDirectory(secret.resolve("..2026_second"));
                Files.copy(Path.of(Tls.CERTS, "server2.crt"), second.resolve("tls.crt"));
                Files.copy(Path.of(Tls.CERTS, "server2.key"), second.resolve("tls.key"));
                Files.createSymbolicLink(secret.resolve("..data_tmp"), Path.of("..2026_second"));
                Files.move(secret.resolve("..data_tmp"), secret.resolve("..data"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                observe("rotation-symlink-after", () -> waitForSecond(url));
            });
        }
    }
""".trimIndent() + "\n"

fun clientProbe(boot: String): String {
    val ssl = if (boot.startsWith("4.")) "org.springframework.boot.restclient.autoconfigure.RestClientSsl" else "org.springframework.boot.autoconfigure.web.client.RestClientSsl"
    val factory = if (boot.startsWith("4.")) "spring.http.clients.imperative.factory" else "spring.http.client.factory"
    return """
    package probe;

    import com.sun.net.httpserver.HttpsServer;
    import org.junit.jupiter.api.AfterAll;
    import org.junit.jupiter.api.BeforeAll;
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.ssl.SslBundles;
    import org.springframework.context.ConfigurableApplicationContext;
    import org.springframework.web.client.RestClient;
    import $ssl;

    import java.nio.file.Files;
    import java.nio.file.Path;
    import java.nio.file.StandardCopyOption;
    import java.util.Map;
    import java.util.concurrent.CountDownLatch;
    import java.util.concurrent.TimeUnit;

    import static probe.Apps.jks;
    import static probe.Apps.merge;
    import static probe.Observe.observe;

    class ClientProbeTest {
        static HttpsServer good, mtls, nosan, dnsonly, other, tls12;

        @BeforeAll
        static void servers() throws Exception {
            good = Tls.server("server.p12", null);
            mtls = Tls.server("server.p12", "truststore.p12");
            nosan = Tls.server("server-nosan.p12", null);
            dnsonly = Tls.server("server-dnsonly.p12", null);
            other = Tls.server("server-other.p12", null);
            tls12 = Tls.server("server.p12", null, "TLSv1.2");
        }

        @AfterAll
        static void stop() {
            for (HttpsServer server : new HttpsServer[] {good, mtls, nosan, dnsonly, other, tls12}) server.stop(0);
        }

        static Map<String, String> bundles() {
            return merge(jks("trust", null, "truststore.p12"), jks("client", "client.p12", "truststore.p12"),
                    jks("tls13", null, "truststore.p12"), Map.of("spring.ssl.bundle.jks.tls13.options.enabled-protocols", "TLSv1.3"),
                    jks("alias-b", "twokeys.p12", "truststore.p12"), Map.of("spring.ssl.bundle.jks.alias-b.key.alias", "b"),
                    jks("alias-none", "twokeys.p12", "truststore.p12"),
                    Map.of("spring.main.web-application-type", "none"));
        }

        static String get(RestClient client, String url) {
            return client.get().uri(url).retrieve().body(String.class);
        }

        @Test
        void factories() {
            for (String factory : new String[] {"jdk", "http-components"}) {
                try (ConfigurableApplicationContext context = Apps.start(merge(bundles(), Map.of("$factory", factory)))) {
                    RestClientSsl ssl = context.getBean(RestClientSsl.class);
                    java.util.function.Function<String, RestClient> client = bundle -> context.getBean(RestClient.Builder.class).apply(ssl.fromBundle(bundle)).build();
                    String f = factory + "-";
                    observe(f + "good", () -> get(client.apply("trust"), Tls.url(good, "localhost")));
                    observe(f + "nosan", () -> get(client.apply("trust"), Tls.url(nosan, "localhost")));
                    observe(f + "dnsonly-ip", () -> get(client.apply("trust"), Tls.url(dnsonly, "127.0.0.1")));
                    observe(f + "good-ip", () -> get(client.apply("trust"), Tls.url(good, "127.0.0.1")));
                    observe(f + "other-bundle", () -> get(client.apply("trust"), Tls.url(other, "localhost")));
                    observe(f + "other-default", () -> get(context.getBean(RestClient.Builder.class).build(), Tls.url(other, "localhost")));
                    observe(f + "good-default", () -> get(context.getBean(RestClient.Builder.class).build(), Tls.url(good, "localhost")));
                    observe(f + "mtls", () -> get(client.apply("client"), Tls.url(mtls, "localhost")));
                    observe(f + "mtls-trust-only", () -> get(client.apply("trust"), Tls.url(mtls, "localhost")));
                    observe(f + "tls12-with-tls13", () -> get(client.apply("tls13"), Tls.url(tls12, "localhost")));
                    observe(f + "tls12-default", () -> get(client.apply("trust"), Tls.url(tls12, "localhost")));
                    observe(f + "alias-b", () -> get(client.apply("alias-b"), Tls.url(mtls, "localhost")));
                    observe(f + "alias-none", () -> get(client.apply("alias-none"), Tls.url(mtls, "localhost")));
                }
            }
        }

        @Test
        void properties() {
            for (String property : new String[] {"spring.http.client.ssl.bundle", "spring.http.clients.ssl.bundle"}) {
                try (ConfigurableApplicationContext context = Apps.start(merge(bundles(), Map.of(property, "trust")))) {
                    observe("property-" + property, () -> get(context.getBean(RestClient.Builder.class).build(), Tls.url(good, "localhost")));
                } catch (Throwable e) {
                    observe("property-" + property, () -> Observe.describe(e));
                }
            }
        }

        @Test
        void rotation() throws Exception {
            Path dir = Files.createTempDirectory("client-rotation");
            Files.copy(Path.of(Tls.CERTS, "client.crt"), dir.resolve("tls.crt"));
            Files.copy(Path.of(Tls.CERTS, "client.key"), dir.resolve("tls.key"));
            Map<String, String> bundle = Map.of(
                    "spring.ssl.bundle.pem.rot.keystore.certificate", "file:" + dir.resolve("tls.crt"),
                    "spring.ssl.bundle.pem.rot.keystore.private-key", "file:" + dir.resolve("tls.key"),
                    "spring.ssl.bundle.pem.rot.truststore.certificate", Tls.file("ca.pem"),
                    "spring.ssl.bundle.pem.rot.reload-on-update", "true",
                    "spring.ssl.bundle.watch.file.quiet-period", "1s",
                    "spring.http.client.ssl.bundle", "rot",
                    "spring.http.clients.ssl.bundle", "rot",
                    "spring.main.web-application-type", "none");
            try (ConfigurableApplicationContext context = Apps.start(bundle)) {
                RestClientSsl ssl = context.getBean(RestClientSsl.class);
                RestClient before = context.getBean(RestClient.Builder.class).apply(ssl.fromBundle("rot")).build();
                RestClient autoBefore = context.getBean(RestClient.Builder.class).build();
                observe("client-rotation-before", () -> get(before, Tls.url(mtls, "localhost")));
                observe("client-rotation-auto-before", () -> get(autoBefore, Tls.url(mtls, "localhost")));
                CountDownLatch updated = new CountDownLatch(1);
                context.getBean(SslBundles.class).addBundleUpdateHandler("rot", b -> updated.countDown());
                for (String ext : new String[] {"crt", "key"}) {
                    Path temp = dir.resolve("next." + ext);
                    Files.copy(Path.of(Tls.CERTS, "client-b." + ext), temp);
                    Files.move(temp, dir.resolve("tls." + ext), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                }
                observe("client-rotation-updated", () -> updated.await(20, TimeUnit.SECONDS));
                observe("client-rotation-old-client", () -> get(before, Tls.url(mtls, "localhost")));
                observe("client-rotation-new-client", () -> get(context.getBean(RestClient.Builder.class).apply(ssl.fromBundle("rot")).build(), Tls.url(mtls, "localhost")));
                observe("client-rotation-auto-old", () -> get(autoBefore, Tls.url(mtls, "localhost")));
                observe("client-rotation-auto-new", () -> get(context.getBean(RestClient.Builder.class).build(), Tls.url(mtls, "localhost")));
            }
        }
    }
""".trimIndent() + "\n"
}

val integrationProbe = """
    package probe;

    import org.junit.jupiter.api.Test;
    import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
    import org.springframework.context.ConfigurableApplicationContext;
    import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
    import org.springframework.kafka.core.DefaultKafkaProducerFactory;
    import com.mongodb.MongoClientSettings;
    import java.lang.reflect.Method;

    import java.util.Map;
    import java.util.TreeMap;

    import static probe.Apps.jks;
    import static probe.Apps.merge;
    import static probe.Observe.observe;

    class IntegrationProbeTest {
        static final String CUSTOMIZER = "CUSTOMIZER_CLASS";
        static Map<String, String> base() {
            return merge(jks("client", "client.p12", "truststore.p12"), Map.of("spring.main.web-application-type", "none"));
        }

        static String kafka(ConfigurableApplicationContext context) {
            Map<String, Object> config = new TreeMap<>(context.getBean(DefaultKafkaProducerFactory.class).getConfigurationProperties());
            config.keySet().removeIf(key -> !key.startsWith("ssl.") && !key.equals("security.protocol"));
            config.replaceAll((key, value) -> value instanceof Class<?> c ? c.getSimpleName() : value);
            return config.toString();
        }

        @Test
        void kafka() {
            try (var context = Apps.start(merge(base(), Map.of("spring.kafka.ssl.bundle", "client")))) {
                observe("kafka-bundle-only", () -> kafka(context));
            }
            try (var context = Apps.start(merge(base(), Map.of("spring.kafka.ssl.bundle", "client", "spring.kafka.security.protocol", "SSL")))) {
                observe("kafka-bundle-ssl", () -> kafka(context));
            }
        }

        @Test
        void redis() {
            try (var context = Apps.start(merge(base(), Map.of("spring.data.redis.ssl.bundle", "client")))) {
                LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                observe("redis-bundle-only", () -> "ssl=" + factory.isUseSsl() + " verifyPeer=" + factory.isVerifyPeer());
            }
        }

        @Test
        void mongo() {
            for (String property : new String[] {"spring.data.mongodb.ssl.bundle", "spring.mongodb.ssl.bundle"}) {
                try (var context = Apps.start(merge(base(), Map.of(property, "client")))) {
                    observe("mongo-" + property, () -> {
                        // The customizers of Spring Boot apply the properties when it builds the MongoClient.
                        Class<?> type = Class.forName(CUSTOMIZER);
                        Method customize = type.getMethod("customize", MongoClientSettings.Builder.class);
                        MongoClientSettings.Builder builder = MongoClientSettings.builder();
                        for (Object customizer : context.getBeansOfType(type).values()) customize.invoke(customizer, builder);
                        return "ssl=" + builder.build().getSslSettings().isEnabled();
                    });
                }
            }
        }

        @Test
        void rabbit() {
            try (var context = Apps.start(merge(base(), Map.of("spring.rabbitmq.ssl.bundle", "client")))) {
                CachingConnectionFactory factory = context.getBean(CachingConnectionFactory.class);
                observe("rabbit-bundle-only", () -> "ssl=" + factory.getRabbitConnectionFactory().isSSL());
            }
            try (var context = Apps.start(merge(base(), Map.of("spring.rabbitmq.ssl.bundle", "client", "spring.rabbitmq.ssl.enabled", "true")))) {
                CachingConnectionFactory factory = context.getBean(CachingConnectionFactory.class);
                observe("rabbit-bundle-enabled", () -> "ssl=" + factory.getRabbitConnectionFactory().isSSL());
            }
        }
    }
""".trimIndent() + "\n"

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE ([\\w.-]+)=(.*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

fun probes(boot: String): Map<String, String> {
    val dependencies = web(boot) + boot("spring-boot-starter-actuator") + dependency("org.apache.httpcomponents.client5", "httpclient5") + boot("spring-boot-starter-test", "test")
    val files = mapOf(
        "src/main/java/probe/ProbeApp.java" to probeApp,
        "src/test/java/probe/Observe.java" to probeObserve,
        "src/test/java/probe/Tls.java" to probeTls(),
        "src/test/java/probe/Apps.java" to probeApps,
        "src/test/java/probe/ServerProbeTest.java" to serverProbe,
        "src/test/java/probe/ClientProbeTest.java" to clientProbe(boot),
    )
    // The default truststore of the JVM trusts only the other CA, which stands for the public CAs of cacerts.
    val argLine = "<argLine>-Djavax.net.ssl.trustStore=${certs.resolve("other-truststore.p12")} -Djavax.net.ssl.trustStorePassword=$password</argLine>"
    val dir = project("probes-$boot", boot, dependencies, files, argLine)
    val result = mvnTest(dir)
    for (test in listOf("ServerProbeTest", "ClientProbeTest")) check(passed(report(dir, test, "probe")), "The probe $test should run on Spring Boot $boot:\n${failure(dir, test, "probe", result)}")

    // Kafka, Redis, MongoDB and RabbitMQ in a project of their own: their health indicators would be DOWN in the others.
    val integrations = (if (boot.startsWith("4.")) boot("spring-boot-starter-kafka") + boot("spring-boot-starter-rabbitmq") else dependency("org.springframework.kafka", "spring-kafka") + boot("spring-boot-starter-amqp")) +
        boot("spring-boot-starter-data-redis") + boot("spring-boot-starter-data-mongodb") + web(boot) + boot("spring-boot-starter-test", "test")
    val customizer = if (boot.startsWith("4.")) "org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer" else "org.springframework.boot.autoconfigure.mongo.MongoClientSettingsBuilderCustomizer"
    val other = project("integrations-$boot", boot, integrations, files.filterKeys { "ServerProbe" !in it && "ClientProbe" !in it } + ("src/test/java/probe/IntegrationProbeTest.java" to integrationProbe.replace("CUSTOMIZER_CLASS", customizer)))
    val otherResult = mvnTest(other)
    check(passed(report(other, "IntegrationProbeTest", "probe")), "The probe IntegrationProbeTest should run on Spring Boot $boot:\n${failure(other, "IntegrationProbeTest", "probe", otherResult)}")
    return observations(result.output) + observations(otherResult.output)
}

// ---------------------------------------------------------------- versions and metadata

val modules4 = listOf(
    "spring-boot", "spring-boot-autoconfigure", "spring-boot-web-server", "spring-boot-tomcat", "spring-boot-actuator", "spring-boot-actuator-autoconfigure",
    "spring-boot-health", "spring-boot-http-client", "spring-boot-restclient", "spring-boot-webclient", "spring-boot-kafka", "spring-boot-amqp",
    "spring-boot-rabbitmq", "spring-boot-data-redis", "spring-boot-mongodb", "spring-boot-elasticsearch", "spring-boot-cassandra", "spring-boot-couchbase",
    "spring-boot-amqp-rabbitmq", "spring-boot-mail", "spring-boot-ldap", "spring-boot-grpc-server", "spring-boot-opentelemetry", "spring-boot-micrometer-metrics",
    "spring-boot-micrometer-tracing-opentelemetry", "spring-boot-rsocket",
)
val modules3 = listOf("spring-boot", "spring-boot-autoconfigure", "spring-boot-actuator", "spring-boot-actuator-autoconfigure")

fun bootJar(artifact: String, version: String): Path? = try {
    download("org/springframework/boot/$artifact/$version/$artifact-$version.jar")
} catch (e: IOException) {
    null
}

fun jarOf(artifact: String, version: String): Path = bootJar(artifact, version) ?: throw IOException("No $artifact $version")

val metadataCache = mutableMapOf<String, String>()

/** The configuration metadata of the modules of a Spring Boot version that hold SSL settings. */
fun metadata(version: String): String = metadataCache.getOrPut(version) {
    (if (version.startsWith("3.")) modules3 else modules4).mapNotNull { bootJar(it, version) }.joinToString("\n") { jar ->
        ZipFile(jar.toFile()).use { zip ->
            zip.getEntry("META-INF/spring-configuration-metadata.json")?.let { entry -> zip.getInputStream(entry).use { String(it.readAllBytes()) } } ?: ""
        }
    }
}

val namesCache = mutableMapOf<String, Set<String>>()

fun names(version: String): Set<String> = namesCache.getOrPut(version) {
    Regex("\"name\"\\s*:\\s*\"([a-z][a-z0-9.-]*\\.[a-z0-9.-]+)\"").findAll(metadata(version)).map { it.groupValues[1] }.toSet()
}

fun hasProperty(version: String, name: String) = name in names(version)

fun defaultValue(version: String, name: String): String? =
    Regex("\\{[^{}]*\"name\"\\s*:\\s*\"${Regex.escape(name)}\"[^{}]*\\}").find(metadata(version))?.value?.let { Regex("\"defaultValue\"\\s*:\\s*\"([^\"]*)\"").find(it)?.groupValues?.get(1) }

fun replacement(version: String, name: String): String? =
    Regex("\\{[^{}]*\"name\"\\s*:\\s*\"${Regex.escape(name)}\"[^{}]*\"deprecation\"\\s*:\\s*\\{[^}]*\"replacement\"\\s*:\\s*\"([^\"]+)\"").find(metadata(version))?.groupValues?.get(1)

fun hasClass(jar: Path?, name: String): Boolean = jar != null && name.replace('.', '/') + ".class" in entries(jar)

fun hasClass(version: String, name: String): Boolean = (if (version.startsWith("3.")) modules3 else modules4).any { hasClass(bootJar(it, version), name) }

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

fun classText(version: String, name: String): String = (if (version.startsWith("3.")) modules3 else modules4).mapNotNull { bootJar(it, version) }.firstNotNullOfOrNull { jar ->
    ZipFile(jar.toFile()).use { zip -> zip.getEntry(name.replace('.', '/') + ".class")?.let { entry -> zip.getInputStream(entry).use { String(it.readAllBytes(), Charsets.ISO_8859_1) } } }
} ?: ""

fun javap(jars: List<Path>, vararg args: String): String {
    val out = StringWriter()
    val writer = PrintWriter(out)
    ToolProvider.findFirst("javap").orElseThrow().run(writer, writer, "-cp", jars.joinToString(File.pathSeparator), *args)
    writer.flush()
    return out.toString()
}

/** The properties of a class from its setters, in kebab case. */
fun setters(jar: Path, className: String): Set<String> =
    Regex("public void set([A-Z]\\w*)\\(").findAll(javap(listOf(jar), className)).map { it.groupValues[1].replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase() }.toSet()

val bundleKeysCache = mutableMapOf<String, Set<String>>()

/** The keys under spring.ssl.bundle.<kind>.<name>. */
fun bundleKeys(kind: String, version: String): Set<String> = bundleKeysCache.getOrPut("$kind $version") {
    val jar = jarOf("spring-boot-autoconfigure", version)
    val prefix = "org.springframework.boot.autoconfigure.ssl."
    val store = setters(jar, prefix + (if (kind == "jks") "JksSslBundleProperties\$Store" else "PemSslBundleProperties\$Store"))
    setters(jar, prefix + "SslBundleProperties") + setters(jar, prefix + "SslBundleProperties\$Key").map { "key.$it" } +
        setters(jar, prefix + "SslBundleProperties\$Options").map { "options.$it" } + store.map { "keystore.$it" } + store.map { "truststore.$it" }
}

/** The keys under spring.http.serviceclient.<group> of Spring Boot 4. */
fun serviceClientKeys(version: String): Set<String> {
    val jar = jarOf("spring-boot-http-client", version)
    val prefix = "org.springframework.boot.http.client.autoconfigure."
    return setters(jar, prefix + "HttpClientProperties") + setters(jar, prefix + "HttpClientSettingsProperties") + setters(jar, prefix + "HttpClientSettingsProperties\$Ssl").map { "ssl.$it" }
}

/** A property name as the docs write it, with <name> or * for any part, exists in [version]. */
fun validProperty(name: String, version: String): Boolean {
    val bundle = Regex("^spring\\.ssl\\.bundle\\.(jks|pem)\\.[^.]+(?:\\.(.+))?$").find(name)
    if (bundle != null) {
        val rest = bundle.groupValues[2].removeSuffix(".*")
        val keys = bundleKeys(bundle.groupValues[1], version)
        return rest.isEmpty() || rest in keys || keys.any { it.startsWith("$rest.") }
    }
    val service = Regex("^spring\\.http\\.serviceclient\\.[^.]+\\.(.+)$").find(name)
    if (service != null) return version.startsWith("4.") && service.groupValues[1] in serviceClientKeys(version)
    val plain = name.removeSuffix(".*")
    return plain in names(version) || names(version).any { it.startsWith("$plain.") }
}

fun bootVersions(): List<String> = versionsOf("org/springframework/boot/spring-boot").filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }

fun latest(line: String): String = newest(bootVersions(), "$line.")

fun previous(line: String): String {
    val (major, minor) = line.split(".").map { it.toInt() }
    return if (minor == 0) "3.5" else "$major.${minor - 1}"
}

/** A row of the features table: it names [line], and [has] holds on line.0 and not on the newest release of the line before. */
fun feature(text: String, line: String, has: (String) -> Boolean) {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") }
    if (row == null) {
        check(false, "SKILL.md has no feature row $text")
        return
    }
    val cells = row.split("|").map { it.trim() }
    check(cells[2] == line, "SKILL.md, $text: should be Spring Boot $line, is ${cells[2]}")
    val before = latest(previous(line))
    check(has("$line.0"), "$text should be in Spring Boot $line.0")
    check(!has(before), "$text should not be in Spring Boot $before")
}

fun props(vararg names: String): (String) -> Boolean = { version -> names.all { hasProperty(version, it) } }

fun versions() {
    val all = bootVersions()
    for (line in listOf(boot35, boot42)) {
        val newest = newest(all, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skills name $line"
    }
    val newestBoot = all.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestBoot.substringBeforeLast('.'), boot42.substringBeforeLast('.')) > 0) notes += "Spring Boot $newestBoot is out; the skills go up to $boot42"
    check("Boot 3.5 is Spring Boot $boot35, Boot 4.2 is Spring Boot $boot42." in flat(read(pitfallsFile)), "pitfalls.md should name the tested versions")

    feature("`spring.ssl.bundle.jks.*`, `spring.ssl.bundle.pem.*`, `server.ssl.bundle`, `management.server.ssl.bundle`", "3.1",
        props("spring.ssl.bundle.jks", "spring.ssl.bundle.pem", "server.ssl.bundle", "management.server.ssl.bundle"))
    feature("Bundles for MongoDB, Redis, Elasticsearch, Cassandra and Couchbase", "3.1",
        props("spring.data.mongodb.ssl.bundle", "spring.data.redis.ssl.bundle", "spring.elasticsearch.restclient.ssl.bundle", "spring.cassandra.ssl.bundle", "spring.couchbase.env.ssl.bundle"))
    feature("`WebClientSsl`, `setSslBundle` on `RestTemplateBuilder`", "3.1") { v ->
        hasClass(v, "org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientSsl") &&
            "setSslBundle" in javap(listOf(jarOf("spring-boot", v)), "org.springframework.boot.web.client.RestTemplateBuilder")
    }
    feature("`RestClientSsl`", "3.2") { v -> hasClass(v, "org.springframework.boot.autoconfigure.web.client.RestClientSsl") }
    feature("Bundles for Kafka and RabbitMQ", "3.2", props("spring.kafka.ssl.bundle", "spring.rabbitmq.ssl.bundle"))
    feature("`reload-on-update`, `spring.ssl.bundle.watch.file.quiet-period`", "3.2") { v ->
        hasProperty(v, "spring.ssl.bundle.watch.file.quiet-period") && "reload-on-update" in bundleKeys("pem", v)
    }
    feature("`verify-keys` and `private-key-password` for PEM keystores", "3.2") { v ->
        bundleKeys("pem", v).containsAll(listOf("keystore.verify-keys", "keystore.private-key-password"))
    }
    feature("`server.ssl.server-name-bundles`: a certificate per host name (SNI)", "3.3", props("server.ssl.server-name-bundles"))
    feature("`spring.http.client.ssl.bundle` for the `RestClient.Builder` of Spring Boot", "3.4", props("spring.http.client.ssl.bundle"))
    feature("The `ssl` health indicator, `management.info.ssl.enabled`, a bundle for mail", "3.4") { v ->
        props("management.health.ssl.enabled", "management.info.ssl.enabled", "spring.mail.ssl.bundle")(v) && hasClass(v, "org.springframework.boot.actuate.ssl.SslHealthIndicator")
    }
    feature("`spring.http.reactiveclient.ssl.bundle` for the `WebClient.Builder`, the metric `ssl.chain.expiry`", "3.5") { v ->
        hasProperty(v, "spring.http.reactiveclient.ssl.bundle") && "ssl.chain.expiry" in classText(v, "org.springframework.boot.actuate.autoconfigure.ssl.SslMeterBinder")
    }
    feature("`spring.http.clients.ssl.bundle` for both builders, `spring.http.serviceclient.<group>.ssl.bundle`, `spring.mongodb.ssl.bundle`", "4.0") { v ->
        props("spring.http.clients.ssl.bundle", "spring.mongodb.ssl.bundle", "spring.http.serviceclient")(v) && "ssl.bundle" in serviceClientKeys(v)
    }
    feature("`ssl.chain.expiry` also for the chains of truststores, with the tag `source`", "4.1") { v ->
        "getTrustStoreCertificateChains" in classText(v, "org.springframework.boot.micrometer.metrics.autoconfigure.ssl.SslMeterBinder")
    }
    feature("Bundles for the OTLP export of metrics and logs, the gRPC server, embedded LDAP and RabbitMQ streams", "4.1",
        props("management.otlp.metrics.export.ssl.bundle", "management.opentelemetry.logging.export.otlp.ssl.bundle", "spring.grpc.server.ssl.bundle", "spring.ldap.embedded.ssl.bundle", "spring.rabbitmq.stream.ssl.bundle"))
    feature("Bundles for the OTLP export of traces, LDAP and AMQP 1.0 (`spring.amqp.rabbitmq`)", "4.2",
        props("management.opentelemetry.tracing.export.otlp.ssl.bundle", "spring.ldap.ssl.bundle", "spring.amqp.rabbitmq.ssl.bundle"))

    for (version in listOf(boot35, boot42)) {
        check(defaultValue(version, "spring.ssl.bundle.watch.file.quiet-period") == "10s", "The quiet period should be 10s by default on $version")
        check(defaultValue(version, "management.health.ssl.certificate-validity-warning-threshold") == "14d", "The warning threshold should be 14d by default on $version")
        val bundle = javap(listOf(jarOf("spring-boot", version)), "org.springframework.boot.ssl.SslBundle")
        check("createSslContext()" in bundle && "getOptions()" in bundle, "SslBundle should have createSslContext and getOptions on $version")
        check("addBundleUpdateHandler" in javap(listOf(jarOf("spring-boot", version)), "org.springframework.boot.ssl.SslBundles"), "SslBundles should have addBundleUpdateHandler on $version")
    }
    check("(10 seconds by default)" in flat(read(skillFile)), "SKILL.md should name the default quiet period")
}

// ---------------------------------------------------------------- properties in the docs

/** The keys of the YAML blocks, flattened: server.ssl.bundle and so on. */
fun yamlKeys(yaml: String): List<String> {
    val stack = mutableListOf<Pair<Int, String>>()
    val keys = mutableListOf<String>()
    for (line in yaml.lines()) {
        if (line.isBlank() || line.trimStart().startsWith("#")) continue
        val indent = line.length - line.trimStart().length
        val match = Regex("^([A-Za-z0-9_.-]+):(.*)$").find(line.trim()) ?: continue
        while (stack.isNotEmpty() && stack.last().first >= indent) stack.removeAt(stack.size - 1)
        stack += indent to match.groupValues[1]
        if (match.groupValues[2].isNotBlank()) keys += stack.joinToString(".") { it.second }
    }
    return keys
}

fun pluginFiles(): List<Path> = Files.walk(Path.of("plugins/ssl")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }

fun properties() {
    for (file in pluginFiles()) {
        val text = read(file)
        val named = Regex("`((?:spring|server|management)\\.[a-z0-9.<>*-]+)`").findAll(text).map { it.groupValues[1] }.toSet()
        for (name in named) check(validProperty(name, boot35) || validProperty(name, boot42), "${file.fileName}: $name is not a property of Spring Boot $boot35 or $boot42")
        for (yaml in Regex("```yaml\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }) {
            for (key in yamlKeys(yaml).filter { it.contains('.') && it.first().isLowerCase() }) {
                check(validProperty(key, boot42), "${file.fileName}: the YAML key $key is not a property of Spring Boot $boot42")
            }
        }
    }
    check(yamlKeys(block(read(skillFile), "server:", "yaml")).size >= 12, "The YAML of SKILL.md should be read")
}

// ---------------------------------------------------------------- upgrade tables

fun spans(cell: String): List<String> = Regex("`([^`]+)`").findAll(cell).map { it.groupValues[1] }.toList()

fun upgrades() {
    val toFour = toFourFile.readLines()
    val packages = toFour.filter { it.startsWith("| `org.springframework.boot.") }.map { spans(it) }
    check(packages.size == 3, "to-4.0.md should have 3 rows of packages, has ${packages.size}")
    for ((before, after, module) in packages) {
        check(hasClass(boot35, before), "$before should exist in Spring Boot $boot35")
        check(hasClass(bootJar(module, boot42), after) && hasClass(bootJar(module, latest("4.0")), after), "$after should exist in $module $boot42 and ${latest("4.0")}")
        check(!hasClass(boot42, before), "$before should be gone in Spring Boot $boot42")
    }
    for (name in listOf("SslBundles", "SslBundle", "SslBundleKey")) {
        check(hasClass(jarOf("spring-boot", boot35), "org.springframework.boot.ssl.$name") && hasClass(jarOf("spring-boot", boot42), "org.springframework.boot.ssl.$name"), "$name should keep its package")
    }
    val properties = toFour.filter { it.split("|").size == 4 }.map { spans(it) }.filter { it.size == 2 && it.all { name -> name.startsWith("spring.") } }
    check(properties.size == 4, "to-4.0.md should have 4 rows of properties, has ${properties.size}")
    for ((before, after) in properties) {
        check(hasProperty(boot35, before) && !hasProperty(boot35, after), "$before and not $after should exist in Spring Boot $boot35")
        check(hasProperty(boot42, after), "$after should exist in Spring Boot $boot42")
        check(replacement(boot42, before) == after, "Spring Boot $boot42 should name $after as the replacement of $before, names ${replacement(boot42, before)}")
    }
    val brings = { starter: String, module: String -> "<artifactId>$module</artifactId>" in read(download("org/springframework/boot/$starter/$boot42/$starter-$boot42.pom")) }
    check(brings("spring-boot-starter-restclient", "spring-boot-restclient") && brings("spring-boot-starter-webclient", "spring-boot-webclient"), "The client starters should bring the client modules")
    val starters = toFour.filter { it.startsWith("| `RestClientSsl`") || it.startsWith("| `WebClientSsl`") }.map { spans(it).takeLast(2) }
    check(starters == listOf(listOf("spring-boot-starter-web", "spring-boot-starter-restclient"), listOf("spring-boot-starter-webflux", "spring-boot-starter-webclient")), "to-4.0.md should name the starters, names $starters")

    // to-bundles.md: each server.ssl property exists on both versions, and the bundle key exists.
    val serverRows = toBundlesFile.readLines().filter { it.startsWith("| `server.ssl.") }.map { spans(it) }
    check(serverRows.size == 14, "to-bundles.md should map 14 server.ssl properties, maps ${serverRows.size}")
    for ((before, after) in serverRows) {
        for (version in listOf(boot35, boot42)) {
            check(hasProperty(version, before), "$before should exist in Spring Boot $version")
            check(validProperty(after, version), "$after should exist in Spring Boot $version")
        }
    }
    val unmapped = names(boot42).filter { it.startsWith("server.ssl.") && it.removePrefix("server.ssl.").let { rest -> rest.contains("store") || rest.startsWith("certificate") || rest.startsWith("key-") || rest in setOf("ciphers", "protocol", "enabled-protocols", "trust-certificate", "trust-certificate-private-key") } }
    for (name in unmapped.filter { it != "server.ssl.trust-certificate-private-key" && it != "server.ssl.key-store-provider" && it != "server.ssl.trust-store-provider" }) {
        check(serverRows.any { it[0] == name }, "to-bundles.md should map $name")
    }
}

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean, val since: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> {
    val markdown = read(patternsFile) + "\n" + read(toBundlesFile)
    return Regex("```(java|kotlin)\\n// ssl: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown)
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()
}

/** Spring Boot 3.5 names: the packages and the client property of to-4.0.md, backwards. */
fun toBoot3(source: String): String {
    val packages = toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") }.map { spans(it) }.map { it[1] to it[0] }
    return (packages + ("spring.http.clients.ssl.bundle" to "spring.http.client.ssl.bundle")).fold(source) { text, (after, before) -> text.replace(after, before) }
}

val whoAmI = """
    package PACKAGE;

    import org.springframework.web.bind.annotation.GetMapping;
    import org.springframework.web.bind.annotation.RequestAttribute;
    import org.springframework.web.bind.annotation.RestController;

    import java.security.cert.X509Certificate;

    @RestController
    class WhoAmIController {
        @GetMapping("/whoami")
        String whoAmI(@RequestAttribute("jakarta.servlet.request.X509Certificate") X509Certificate[] chain) {
            return chain[0].getSubjectX500Principal().getName();
        }
    }
""".trimIndent() + "\n"

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

/** Runs the script of certificates.md, and the line of patterns.md, in [dir]. */
fun makeCertificates(dir: Path) {
    Files.createDirectories(dir)
    val script = block(read(certificatesFile), "# ssl: certificates", "bash") + "\n" + block(read(patternsFile), "issue client-next", "bash")
    val result = bash(dir, script)
    check(result.exit == 0, "The script of certificates.md should run:\n${result.tail()}")
}

fun bash(dir: Path, script: String): Result {
    val file = Files.createTempFile(work, "script", ".sh")
    file.writeText(script)
    val builder = ProcessBuilder("bash", file.toString()).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["PATH"] = Path.of(System.getProperty("java.home"), "bin").toString() + File.pathSeparator + System.getenv("PATH")
    val process = builder.start()
    val output = process.inputStream.readAllBytes().decodeToString()
    process.waitFor(5, TimeUnit.MINUTES)
    return Result(process.exitValue(), output)
}

fun kotlinBuild() = $$"""
    <build>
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
""".trimIndent()

fun checkExamples() {
    val all = examples()
    check(all.count { !it.kotlin && it.since == "3.5" } == 4 && all.count { it.kotlin && it.since == "3.5" } == 1 && all.count { it.kotlin && it.since == "4.0" } == 1,
        "patterns.md and to-bundles.md should have 4 Java and 1 Kotlin examples for 3.5 and 1 Kotlin for 4.0, have ${all.map { it.since + if (it.kotlin) "k" else "j" }}")
    val yaml = block(read(patternsFile), "# ssl: src/test/resources/application.yaml", "yaml")
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.5") }
        val files = mutableMapOf("src/test/resources/application.yaml" to yaml)
        for (example in chosen) {
            val folder = if (example.kotlin) "kotlin" else "java"
            val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
            val source = if (boot.startsWith("3.")) toBoot3(example.source) else example.source
            files["src/test/$folder/${example.packageName}/${example.tests.first()}.${if (example.kotlin) "kt" else "java"}"] = header + source
            files["src/main/java/${example.packageName}/ExampleApplication.java"] = application(example.packageName)
            if ("class WhoAmIController" !in example.source) files["src/main/java/${example.packageName}/WhoAmIController.java"] = whoAmI.replace("PACKAGE", example.packageName)
        }
        val dependencies = (if (boot.startsWith("4.")) boot("spring-boot-starter-webmvc") + boot("spring-boot-starter-restclient") + boot("spring-boot-starter-webclient")
        else boot("spring-boot-starter-web") + boot("spring-boot-starter-webflux")) + boot("spring-boot-starter-test", "test") + dependency("io.projectreactor", "reactor-test", "test") +
            if (kotlin) dependency("org.jetbrains.kotlin", "kotlin-stdlib") + dependency("org.jetbrains.kotlin", "kotlin-reflect") else ""
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, dependencies, files, if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
        if (kotlin) dir.resolve("pom.xml").writeText(read(dir.resolve("pom.xml")).replace("</dependencies>", "</dependencies>\n" + kotlinBuild()))
        makeCertificates(dir.resolve("src/test/resources/certs"))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
        if (!kotlin && boot == boot42) exampleSources = dir.resolve("src")
    }
}

var exampleSources: Path = Path.of("")

// ---------------------------------------------------------------- certificates.md

fun checkCertificates() {
    val dir = work.resolve("certificates")
    makeCertificates(dir)
    for (file in listOf("ca.p12", "ca.pem", "server.p12", "client.p12", "truststore.p12")) check(Files.exists(dir.resolve(file)), "The script of certificates.md should make $file")
    val list = String(keytool(dir, "-list", "-v", "-keystore", "server.p12", "-storepass", password))
    check("Certificate chain length: 2" in list, "server.p12 should hold the chain of 2 certificates:\n$list")

    val inspect = block(read(certificatesFile), "# ssl: inspect", "bash").lines()
    val keytoolLine = inspect.first { it.startsWith("keytool") }
    val listed = bash(dir, keytoolLine)
    for (text in listOf("Owner: CN=localhost", "Issuer: CN=Test CA", "DNSName: localhost", "IPAddress: 127.0.0.1")) check(text in listed.output, "The keytool line of certificates.md should show $text:\n${listed.output}")

    // The default validity of keytool.
    val defaults = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "x", "-keyalg", "EC", "-dname", "CN=x", "-keystore", "default.p12", "-storepass", password)
        .directory(dir.toFile()).redirectErrorStream(true).start().let { process -> process.inputStream.readAllBytes().decodeToString().also { process.waitFor() } }
    check("validity of 90 days" in defaults, "keytool should make certificates for 90 days by default:\n$defaults")
    check("The JDK makes certificates for 90 days when `-validity` is missing." in flat(read(certificatesFile)), "certificates.md should name the default validity")

    // keytool -printcert -sslserver against an HTTPS server with server.p12.
    val server = com.sun.net.httpserver.HttpsServer.create(java.net.InetSocketAddress("localhost", 0), 0)
    val keys = javax.net.ssl.KeyManagerFactory.getInstance("PKIX")
    keys.init(KeyStore.getInstance("PKCS12").also { store -> Files.newInputStream(dir.resolve("server.p12")).use { store.load(it, password.toCharArray()) } }, password.toCharArray())
    val context = javax.net.ssl.SSLContext.getInstance("TLS")
    context.init(keys.keyManagers, null, null)
    server.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(context)
    server.start()
    try {
        check("keytool -printcert -sslserver localhost:8443" in read(skillFile) && "keytool -printcert -sslserver localhost:8443" in read(certificatesFile), "SKILL.md and certificates.md should name keytool -printcert -sslserver")
        val printed = bash(dir, "keytool -printcert -sslserver localhost:${server.address.port}")
        check("Owner: CN=localhost" in printed.output, "keytool -printcert -sslserver should print the server certificate:\n${printed.output}")
    } finally {
        server.stop(0)
    }

    val openssl = try {
        bash(dir, "openssl version").output
    } catch (e: IOException) {
        ""
    }
    if (!openssl.startsWith("OpenSSL 3")) {
        notes += "No OpenSSL 3 (found: ${openssl.trim().ifEmpty { "none" }}): the openssl commands of certificates.md were not run"
        return
    }
    val pem = bash(dir, block(read(certificatesFile), "# ssl: pem", "bash"))
    check(pem.exit == 0, "The openssl commands of certificates.md should run:\n${pem.tail()}")
    check("-----BEGIN CERTIFICATE-----" in read(dir.resolve("client.crt")) && "-----BEGIN PRIVATE KEY-----" in read(dir.resolve("client.key")), "openssl should write client.crt and an unencrypted client.key")
    val x509 = bash(dir, inspect.first { it.startsWith("openssl") })
    check(x509.exit == 0 && "CN=localhost" in x509.output.replace(" = ", "=") && "DNS:localhost" in x509.output, "The openssl line of certificates.md should show the subject and the SAN:\n${x509.output}")
}

// ---------------------------------------------------------------- grep of ssl-upgrade

val legacySamples = mapOf(
    "TrustAll.java" to "class TrustAll implements X509TrustManager {",
    "Extended.java" to "class Lenient extends X509ExtendedTrustManager {",
    "Builder.java" to "SSLContext context = new SSLContextBuilder().loadTrustMaterial(null, TrustAllStrategy.INSTANCE).build();",
    "SelfSigned.java" to "builder.loadTrustMaterial(TrustSelfSignedStrategy.INSTANCE);",
    "Noop.java" to "factory.setHostnameVerifier(NoopHostnameVerifier.INSTANCE);",
    "AllowAll.java" to "socketFactory.setHostnameVerifier(SSLSocketFactory.ALLOW_ALL_HOSTNAME_VERIFIER);",
    "Netty.kt" to "val context = SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build()",
    "Lambda.java" to "HttpsURLConnection.setDefaultHostnameVerifier((host, session) -> true);",
    "Factory.java" to "HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());",
    "Context.kt" to "val context = SSLContext.getInstance(\"TLS\")",
    "Main.java" to "System.setProperty(\"javax.net.ssl.trustStore\", \"/etc/app/truststore.jks\");",
    "application.properties" to "server.ssl.key-store=classpath:keystore.p12",
    "server.yml" to "    trust-store: classpath:truststore.p12",
    "pem.properties" to "server.ssl.certificate=classpath:server.crt",
    "key.yml" to "    certificate-private-key: classpath:server.key",
    "kafka.yml" to "      key-store-location: file:/etc/kafka/client.p12",
    "client.properties" to "spring.http.client.ssl.bundle=partner",
    "reactive.properties" to "spring.http.reactiveclient.ssl.bundle=partner",
    "mongo.properties" to "spring.data.mongodb.ssl.bundle=mongo",
)

fun checkGrep() {
    val command = block(read(upgradeFile), "# ssl: find", "bash").lines().first { it.startsWith("grep") }
    val legacy = work.resolve("legacy")
    for ((file, line) in legacySamples) {
        val target = legacy.resolve("src").resolve(file)
        Files.createDirectories(target.parent)
        target.writeText("$line\n")
    }
    val found = bash(legacy, command).output
    for ((file, line) in legacySamples) check("src/$file:1:" in found, "The grep of ssl-upgrade should find $line")
    val clean = bash(exampleSources.parent, command)
    check(clean.output.isBlank(), "The grep of ssl-upgrade should find nothing in the examples, finds:\n${clean.output}")
}

// ---------------------------------------------------------------- pitfalls

fun pitfalls(seen: Map<String, Map<String, String>>) {
    val doc = flat(read(pitfallsFile))
    val skill = flat(read(skillFile))
    val toFour = flat(read(toFourFile))
    for (boot in listOf(boot35, boot42)) {
        val v = { key: String -> seen.getValue(boot)[key] ?: "not observed: $key" }
        val failsWith = { key: String, text: String -> check(v(key).startsWith("EXCEPTION") && text in v(key), "On Spring Boot $boot, $key should fail with $text, gives ${v(key)}") }
        val gives = { key: String, text: String -> check(text in v(key) && !v(key).startsWith("EXCEPTION"), "On Spring Boot $boot, $key should give $text, gives ${v(key)}") }

        // client-auth
        gives("client-auth-want-without-cert", "200 client=none")
        gives("client-auth-want-other-ca-cert", "200 client=none")
        gives("client-auth-want-with-cert", "200 client=CN=client-a")
        failsWith("client-auth-need-without-cert", "certificate_required")
        failsWith("client-auth-need-other-ca-cert", "certificate_required")
        gives("client-auth-need-with-cert", "200 client=CN=client-a")
        gives("client-auth-need-no-truststore-start", "started")
        failsWith("client-auth-need-no-truststore-with-cert", "certificate_required")
        // Both server.ssl.bundle and server.ssl.key-store: the bundle wins.
        gives("both-call", "server=CN=localhost,O=First")
        // key.alias: the server uses it, the clients do not.
        gives("alias-b-call", "server=CN=localhost,O=Second")
        gives("alias-none-call", "server=CN=localhost,O=First")
        failsWith("alias-missing-start", "Alias name [c] does not identify a key entry")
        for (factory in listOf("jdk", "http-components")) {
            gives("$factory-alias-b", "client=CN=client-a")
            gives("$factory-mtls", "client=CN=client-a")
            check(v("$factory-mtls-trust-only").startsWith("EXCEPTION"), "On Spring Boot $boot, a client without a key should fail against mTLS, gives ${v("$factory-mtls-trust-only")}")
            // A bundle truststore replaces the default one.
            gives("$factory-other-default", "TLSv1.3")
            failsWith("$factory-other-bundle", "unable to find valid certification path to requested target")
            failsWith("$factory-good-default", "unable to find valid certification path to requested target")
            // Host names.
            gives("$factory-nosan", "TLSv1.3")
            gives("$factory-good-ip", "TLSv1.3")
            check(v("$factory-dnsonly-ip").startsWith("EXCEPTION"), "On Spring Boot $boot, $factory should fail on an IP that the SAN does not name, gives ${v("$factory-dnsonly-ip")}")
            // Protocols of the bundle.
            failsWith("$factory-tls12-with-tls13", "protocol_version")
            gives("$factory-tls12-default", "TLSv1.2")
        }
        failsWith("jdk-dnsonly-ip", "No subject alternative names matching IP address 127.0.0.1 found")
        // Client certificate in the server bundle.
        if (boot == boot35) {
            gives("client-cert-server-start", "started")
            failsWith("client-cert-server-call", "Extended key usage does not permit use for TLS server authentication")
        } else {
            failsWith("client-cert-server-start", "none has a certificate that is valid for TLS server authentication")
        }
        // PEM key and certificate that do not match.
        gives("mismatch-start", "started")
        failsWith("mismatch-call", "Invalid CertificateVerify signature")
        failsWith("mismatch-verify-start", "Private key in keystore matches none of the certificates in the chain")
        // Reload.
        check(v("rotation-bundle-after") == "rotated", "On Spring Boot $boot, the server bundle should reload, gives ${v("rotation-bundle-after")}")
        check(v("rotation-symlink-after") == "rotated", "On Spring Boot $boot, the bundle should reload when a Kubernetes secret swaps ..data, gives ${v("rotation-symlink-after")}")
        check(v("rotation-properties-after").startsWith("not rotated"), "On Spring Boot $boot, server.ssl.certificate should not reload, gives ${v("rotation-properties-after")}")
        gives("rotation-no-reload-after", "O=Second")
        check(v("client-rotation-updated") == "true", "On Spring Boot $boot, the client bundle should reload, gives ${v("client-rotation-updated")}")
        gives("client-rotation-old-client", "client=CN=client-a")
        gives("client-rotation-new-client", "client=CN=client-b")
        gives("client-rotation-auto-old", "client=CN=client-a")
        gives("client-rotation-auto-new", "client=CN=client-a")
        // Expiry.
        gives("expired-server-start", "started")
        failsWith("expired-server-call", "CertificateExpiredException")
        gives("health-expired", "503 ")
        gives("health-expired", "OUT_OF_SERVICE")
        for (path in listOf("liveness", "readiness")) {
            gives("health-expired-$path", "200 {\"status\":\"UP\"}")
            gives("health-expiring-$path", "200 {\"status\":\"UP\"}")
        }
        gives("health-expired-truststore-ssl", "200 ")
        check("\"status\":\"UP\"" in v("health-expired-truststore-ssl") && "Expired CA" !in v("health-expired-truststore-ssl"), "On Spring Boot $boot, an expired CA in a truststore should not be in the health, gives ${v("health-expired-truststore-ssl")}")
        gives("health-expiring-ssl", "200 ")
        val expiring = v("health-expiring-ssl")
        if (boot == boot35) {
            check(Regex("\"validChains\":\\[\\{\"alias\":\"server-expiring\".*?\"WILL_EXPIRE_SOON\"").containsMatchIn(expiring) && "expiringChains" !in expiring, "On Spring Boot $boot, an expiring certificate should be in validChains with WILL_EXPIRE_SOON, gives $expiring")
        } else {
            check(Regex("\"expiringChains\":\\[\\{\"alias\":\"server-expiring\".*?\"status\":\"VALID\"").containsMatchIn(expiring), "On Spring Boot $boot, an expiring certificate should be in expiringChains with VALID, gives $expiring")
        }
        val metric = v("metric-expiring")
        val seconds = Regex("\"value\":(-?[0-9.E]+)").find(metric)?.groupValues?.get(1)?.toDouble() ?: 0.0
        check("\"baseUnit\":\"seconds\"" in metric && seconds > 3 * 86400 && seconds < 6 * 86400, "On Spring Boot $boot, ssl.chain.expiry should be the seconds until the chain expires, gives $metric")
        check("\"tag\":\"chain\"" in metric, "On Spring Boot $boot, ssl.chain.expiry should have the tag chain, gives $metric")
        val trustMetric = v("metric-expired-truststore")
        val trustSeconds = Regex("\"value\":(-?[0-9.E]+)").find(trustMetric)?.groupValues?.get(1)?.toDouble() ?: 0.0
        if (boot == boot35) {
            check(trustMetric.startsWith("404"), "On Spring Boot $boot, ssl.chain.expiry should have no truststore chains, gives $trustMetric")
        } else {
            check(trustMetric.startsWith("200 ") && trustSeconds < 0, "On Spring Boot $boot, ssl.chain.expiry should count the expired CA of a truststore below zero, gives $trustMetric")
        }
        // Kafka, Redis, RabbitMQ, MongoDB.
        check("security.protocol" !in v("kafka-bundle-only") && "ssl.engine.factory.class" in v("kafka-bundle-only"), "On Spring Boot $boot, a Kafka bundle alone should set no security.protocol, gives ${v("kafka-bundle-only")}")
        gives("kafka-bundle-ssl", "security.protocol=SSL")
        gives("redis-bundle-only", "ssl=true verifyPeer=true")
        gives("rabbit-bundle-only", "ssl=true")
        val mongo = if (boot == boot35) "spring.data.mongodb.ssl.bundle" else "spring.mongodb.ssl.bundle"
        gives("mongo-$mongo", "ssl=true")
        // The management port and the client properties.
        gives("management-http", "400 ")
        gives("management-https", "200 ")
        gives("management-bundle-https", "200 ")
        val (works, ignored) = if (boot == boot35) "spring.http.client.ssl.bundle" to "spring.http.clients.ssl.bundle" else "spring.http.clients.ssl.bundle" to "spring.http.client.ssl.bundle"
        gives("property-$works", "TLSv1.3")
        failsWith("property-$ignored", "unable to find valid certification path to requested target")
        if (boot == boot42) gives("mongo-spring.data.mongodb.ssl.bundle", "ssl=false")
    }

    for (quote in listOf("certificate_required", "Invalid CertificateVerify signature", "Private key in keystore matches none of the certificates in the chain",
        "unable to find valid certification path to requested target", "No subject alternative names matching IP address 127.0.0.1 found", "CertificateExpiredException",
        "Extended key usage does not permit use for TLS server authentication", "none has a certificate that is valid for TLS server authentication")) {
        check(quote in doc, "pitfalls.md should quote $quote")
    }
    for (quote in listOf("unable to find valid certification path to requested target", "none has a certificate that is valid for TLS server authentication", "`WILL_EXPIRE_SOON`", "`expiringChains`")) {
        check(quote in toFour, "to-4.0.md should quote $quote")
    }
    check("uses the TLS of `server.ssl` too" in skill && "the JDK client and Apache HttpClient both apply them" in skill && "It also works with the symbolic links of a Kubernetes secret volume" in skill,
        "SKILL.md should state the management port, the protocols and the symbolic links as tested")
    check("`spring.kafka.ssl.bundle` **and** `spring.kafka.security.protocol: SSL`" in skill && "the bundle turns TLS on" in skill, "SKILL.md should name Kafka's protocol and the bundles that turn TLS on")

    val rows = listOf(
        "`server.ssl.client-auth: want`", "`client-auth: need` with a server bundle without a truststore", "`server.ssl.bundle` and `server.ssl.key-store` both set",
        "`key.alias` in a client bundle", "A client certificate (`EKU=clientAuth`) in the server bundle", "A keystore with several keys and no `key.alias` on the server",
        "A PEM private key that does not belong", "A truststore in a client bundle", "A call to an IP address", "`reload-on-update` and clients",
        "A bundle without `reload-on-update: true`", "`server.ssl.certificate` or `server.ssl.key-store` without a bundle", "An expired certificate |",
        "An expired CA in a truststore", "`spring.kafka.ssl.bundle` alone",
    )
    for (row in rows) testedOn(pitfallsFile, row, "3.5", "4.2")
    val tableRows = pitfallsFile.readLines().count { it.startsWith("| ") && !it.startsWith("| Pitfall") }
    check(tableRows == rows.size, "pitfalls.md has $tableRows rows, the check knows ${rows.size}")
    for (row in listOf("`spring.http.client.ssl.bundle` on Spring Boot 4", "`spring.data.mongodb.ssl.bundle` on Spring Boot 4", "A certificate that expires within", "A client certificate (`EKU=clientAuth`)")) {
        testedOn(toFourFile, row, "3.5", "4.2")
    }
}

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val last = rows[0].split("|").dropLastWhile { it.isBlank() }.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    for (file in pluginFiles()) Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]$"), "") }
    // The examples call the application they start, on localhost.
    for (url in urls.filterNot { it.startsWith("https://localhost") }) {
        val status = try {
            send(url.substringBefore('#')).statusCode()
        } catch (e: IOException) {
            -1
        }
        check(status == 200, "The link does not answer ($status): $url")
    }
}

/** Asks again after a 429, a 5xx or a dropped connection. */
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

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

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

// ---------------------------------------------------------------- helpers

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun mvnTest(dir: Path): Result = exec(dir, mvn("test"))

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

fun failure(dir: Path, test: String, packageName: String, result: Result): String = report(dir, test, packageName).ifEmpty { result.tail() }.take(3000)

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*skipped=\"0\"[^>]*>.*").matches(report)

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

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
work = Files.createTempDirectory("verify-ssl")
certs = work.resolve("certs")
certificates(certs)
versions()
properties()
upgrades()
checkCertificates()
checkExamples()
checkGrep()
pitfalls(listOf(boot35, boot42).associateWith { probes(it) })
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
