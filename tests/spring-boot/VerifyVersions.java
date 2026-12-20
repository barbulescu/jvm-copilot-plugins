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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;

/**
 * Checks the spring-boot plugin against the published Spring artifacts. Run from the repository root with JDK 21 or newer:
 * {@code java tests/spring-boot/VerifyVersions.java}
 *
 * <p>It downloads POMs and JARs from Maven Central and keeps them in the temp directory. It only reads them and never runs
 * their code.
 *
 * <ul>
 *   <li>The version table in the upgrade skill matches the dependency management of each Spring Boot version.
 *   <li>Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one
 *       before.
 *   <li>Classes and starters that the upgrade guides call removed or new really are.
 *   <li>Every Java block in the skills that starts with {@code // boot: N} compiles with that version and the newest one.
 * </ul>
 */
class VerifyVersions {
    static final Path SKILLS = Path.of("plugins/spring-boot/skills");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-boot");
    static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();
    static final AtomicInteger CHECKS = new AtomicInteger();

    /** Spring Boot line, such as 3.5, to its last patch. Read from the version table in the upgrade skill. */
    static final Map<String, String> LINES = new LinkedHashMap<>();

    /**
     * {@code what} is a class name, {@code class#member}, or {@code property:name}. {@code artifacts} are tried in order, and
     * one that does not exist in a version counts as "not there".
     */
    record Probe(String row, String what, String... artifacts) {}

    static final String BOOT = "org.springframework.boot:spring-boot";
    static final String AUTO = "org.springframework.boot:spring-boot-autoconfigure";
    static final String FW = "org.springframework:spring-";
    static final String SEC = "org.springframework.security:spring-security-";

    /** A third part is a fixed version. The others use the version that Spring Boot manages. */
    static final List<String> EXAMPLE_CLASSPATH = List.of(FW + "core", FW + "beans", FW + "context", FW + "tx", FW + "web",
            SEC + "core", SEC + "config", SEC + "web", SEC + "crypto", "jakarta.servlet:jakarta.servlet-api:6.0.0",
            "jakarta.validation:jakarta.validation-api:3.0.2");

    static final List<Probe> FEATURES = List.of(
            new Probe("Immutable configuration properties", "org.springframework.boot.context.properties.ConstructorBinding", BOOT),
            new Probe("`@ConfigurationPropertiesScan`", "org.springframework.boot.context.properties.ConfigurationPropertiesScan", BOOT),
            new Probe("`spring.config.import`", "org.springframework.boot.context.config.ConfigDataLocation", BOOT),
            new Probe("SSL bundles", "org.springframework.boot.ssl.SslBundle", BOOT),
            new Probe("Graceful shutdown", "org.springframework.boot.web.server.Shutdown", BOOT),
            new Probe("Virtual threads", "property:spring.threads.virtual.enabled", AUTO),
            new Probe("`ProblemDetail`", "org.springframework.http.ProblemDetail", FW + "web"),
            new Probe("`RestClient`", "org.springframework.web.client.RestClient", FW + "web"),
            new Probe("`@HttpExchange` interfaces", "org.springframework.web.service.annotation.HttpExchange", FW + "web"),
            new Probe("`@ImportHttpServices`", "org.springframework.web.service.registry.ImportHttpServices", FW + "web"),
            new Probe("Constraints on controller parameters", "org.springframework.web.method.annotation.HandlerMethodValidationException", FW + "web"),
            new Probe("API versioning", "org.springframework.web.accept.ApiVersionStrategy", FW + "web"),
            new Probe("Block requests to internal addresses", "org.springframework.boot.http.client.InetAddressFilter",
                    "org.springframework.boot:spring-boot-http-client"),
            new Probe("`JdbcClient`", "org.springframework.jdbc.core.simple.JdbcClient", FW + "jdbc"),
            new Probe("`JmsClient`", "org.springframework.jms.core.JmsClient", FW + "jms"),
            new Probe("`@Retryable`, `@ConcurrencyLimit`", "org.springframework.resilience.annotation.Retryable", FW + "context"),
            new Probe("`@Fallback` beans", "org.springframework.context.annotation.Fallback", FW + "context"),
            new Probe("`BeanRegistrar`", "org.springframework.beans.factory.BeanRegistrar", FW + "beans"),
            new Probe("gRPC", "starter", "org.springframework.boot:spring-boot-starter-grpc-server"),
            new Probe("`SecurityFilterChain` bean",
                    "org.springframework.security.config.annotation.web.configuration.HttpSecurityConfiguration", SEC + "config"),
            new Probe("`authorizeHttpRequests`",
                    "org.springframework.security.config.annotation.web.builders.HttpSecurity#authorizeHttpRequests", SEC + "config"),
            new Probe("`csrf.spa()`",
                    "org.springframework.security.config.annotation.web.configurers.CsrfConfigurer#spa", SEC + "config"),
            new Probe("`@DynamicPropertySource`", "org.springframework.test.context.DynamicPropertySource", FW + "test"),
            new Probe("`@ServiceConnection`", "org.springframework.boot.testcontainers.service.connection.ServiceConnection",
                    "org.springframework.boot:spring-boot-testcontainers"),
            new Probe("`@MockitoBean`", "org.springframework.test.context.bean.override.mockito.MockitoBean", FW + "test"),
            new Probe("`MockMvcTester`", "org.springframework.test.web.servlet.assertj.MockMvcTester", FW + "test"),
            new Probe("`RestTestClient`", "org.springframework.test.web.servlet.client.RestTestClient", FW + "test"),
            new Probe("Liveness and readiness", "org.springframework.boot.availability.ApplicationAvailability", BOOT),
            new Probe("Docker Compose at development time", "starter", "org.springframework.boot:spring-boot-docker-compose"),
            new Probe("`Observation` API", "org.springframework.web.filter.ServerHttpObservationFilter", FW + "web"),
            new Probe("Structured logging", "org.springframework.boot.logging.structured.StructuredLogFormatter", BOOT));

    /** {@code version} is the first Spring Boot line without it ({@code gone}) or with it. */
    record Change(boolean gone, String version, String what, String artifact) {}

    static final List<Change> CHANGES = List.of(
            gone("3.0", "org.springframework.security.config.annotation.web.configuration.WebSecurityConfigurerAdapter", SEC + "config"),
            gone("3.0", "org.springframework.security.config.annotation.web.AbstractRequestMatcherRegistry#antMatchers", SEC + "config"),
            gone("4.0", "org.springframework.boot.test.mock.mockito.MockBean", "org.springframework.boot:spring-boot-test"),
            gone("4.0", "org.springframework.util.concurrent.ListenableFuture", FW + "core"),
            gone("4.0", "org.springframework.boot.autoconfigure.domain.EntityScan", AUTO),
            gone("4.0", "org.springframework.security.web.util.matcher.AntPathRequestMatcher", SEC + "web"),
            gone("4.0", "starter", "org.springframework.boot:spring-boot-starter-aop"),
            gone("4.0", "starter", "org.springframework.boot:spring-boot-starter-undertow"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-aspectj"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-webmvc"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-flyway"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-liquibase"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-batch-jdbc"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-tomcat-runtime"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-classic"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-test-classic"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-security-test"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-starter-webmvc-test"),
            added("4.0", "starter", "org.springframework.boot:spring-boot-jackson2"),
            added("4.0", "org.springframework.boot.persistence.autoconfigure.EntityScan", "org.springframework.boot:spring-boot-persistence"),
            added("4.0", "org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc",
                    "org.springframework.boot:spring-boot-webmvc-test"),
            added("4.2", "starter", "org.springframework.boot:spring-boot-starter-rabbitmq"),
            added("4.2", "starter", "org.springframework.boot:spring-boot-starter-amqp-rabbitmq"));

    static Change gone(String version, String what, String artifact) {
        return new Change(true, version, what, artifact);
    }

    static Change added(String version, String what, String artifact) {
        return new Change(false, version, what, artifact);
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        List<Callable<String>> tasks = new ArrayList<>(versionTable());
        tasks.addAll(features());
        for (Change change : CHANGES) {
            tasks.add(() -> check(change.what + " in " + change.artifact, change.version, !change.gone, change.what, change.artifact));
        }
        tasks.addAll(examples());
        List<String> errors = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var result : pool.invokeAll(tasks)) {
                String error = result.get();
                if (!error.isEmpty()) {
                    errors.add(error);
                }
            }
        }
        errors.forEach(System.err::println);
        System.out.printf("%d Spring Boot versions, %d checks, %d errors%n", LINES.size(), CHECKS.get(), errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    /** Columns: Spring Boot, Last patch, Java, Framework, Security, Hibernate, ... */
    static List<Callable<String>> versionTable() throws IOException {
        List<Callable<String>> tasks = new ArrayList<>();
        for (List<String> row : rows(SKILLS.resolve("spring-boot-upgrade/SKILL.md"))) {
            if (row.size() < 6 || !row.get(0).matches("\\d\\.\\d")) {
                continue;
            }
            LINES.put(row.get(0), row.get(1));
            tasks.add(() -> {
                String pom = bom(row.get(1));
                StringBuilder errors = new StringBuilder();
                String[][] columns = {{row.get(3), "spring-framework"}, {row.get(4), "spring-security"}, {row.get(5), "hibernate"}};
                for (String[] column : columns) {
                    CHECKS.incrementAndGet();
                    String managed = property(pom, column[1]);
                    if (!managed.startsWith(column[0] + ".")) {
                        errors.append("Spring Boot %s: the table says %s %s, but it manages %s%n"
                                .formatted(row.get(1), column[1], column[0], managed));
                    }
                }
                return errors.toString().strip();
            });
        }
        if (LINES.size() < 17) {
            throw new IllegalStateException("Version table not found or incomplete: " + LINES);
        }
        return tasks;
    }

    static List<Callable<String>> features() throws IOException {
        Map<String, String> since = new LinkedHashMap<>();
        for (List<String> row : rows(SKILLS.resolve("spring-boot-code/references/features.md"))) {
            if (row.size() == 3 && LINES.containsKey(row.get(1))) {
                since.put(row.get(0), row.get(1));
            }
        }
        List<Callable<String>> tasks = new ArrayList<>();
        for (Probe probe : FEATURES) {
            String version = since.remove(probe.row);
            tasks.add(() -> version == null
                    ? "features.md has no row for the probe " + probe.row
                    : check(probe.row, version, true, probe.what, probe.artifacts));
        }
        since.keySet().forEach(row -> tasks.add(() -> "No probe for the row in features.md: " + row));
        return tasks;
    }

    /** Compares the version with the line before it: there and not before, or before and no longer there. */
    static String check(String name, String version, boolean added, String what, String... artifacts) throws Exception {
        CHECKS.incrementAndGet();
        List<String> lines = new ArrayList<>(LINES.keySet());
        String before = lines.get(lines.indexOf(version) - 1);
        boolean now = exists(what, version, artifacts);
        boolean earlier = exists(what, before, artifacts);
        if (now == added && earlier != added) {
            return "";
        }
        return "%s: expected %s in %s, but %s: %s, %s: %s"
                .formatted(name, added ? "new" : "gone", version, before, earlier, version, now);
    }

    static List<Callable<String>> examples() throws IOException {
        Pattern block = Pattern.compile("```java\\R(// boot: (\\d\\.\\d)\\R.*?)```", Pattern.DOTALL);
        List<Callable<String>> tasks = new ArrayList<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                Matcher matcher = block.matcher(Files.readString(file));
                while (matcher.find()) {
                    String code = matcher.group(1);
                    for (String line : List.of(matcher.group(2), List.copyOf(LINES.keySet()).getLast())) {
                        tasks.add(() -> compile(file, code, line));
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No examples found");
        }
        return tasks;
    }

    static String compile(Path file, String code, String line) throws Exception {
        CHECKS.incrementAndGet();
        List<String> classpath = new ArrayList<>();
        for (String artifact : EXAMPLE_CLASSPATH) {
            String[] parts = artifact.split(":");
            String version = parts.length == 3 ? parts[2] : version(parts[0], LINES.get(line));
            String name = parts[1] + "-" + version + ".jar";
            Path jar = download(parts[0].replace('.', '/') + "/" + parts[1] + "/" + version + "/" + name);
            if (jar == null) {
                return "Not on Maven Central: " + name;
            }
            classpath.add(jar.toString());
        }
        Path work = Files.createTempDirectory(CACHE, "example");
        Path source = Files.writeString(work.resolve("Example.java"), code);
        var output = new ByteArrayOutputStream();
        int result = ToolProvider.getSystemJavaCompiler().run(null, output, output, "--release", "17", "-proc:none",
                "-cp", String.join(File.pathSeparator, classpath), "-d", work.toString(), source.toString());
        return result == 0 ? "" : "%s does not compile with Spring Boot %s:%n%s".formatted(file, line, output);
    }

    static boolean exists(String what, String line, String... artifacts) throws Exception {
        for (String artifact : artifacts) {
            String[] parts = artifact.split(":");
            String version = version(parts[0], LINES.get(line));
            String base = parts[0].replace('.', '/') + "/" + parts[1] + "/" + version + "/" + parts[1] + "-" + version;
            if (what.equals("starter")) {
                return download(base + ".pom") != null;
            }
            Path jar = download(base + ".jar");
            if (jar != null && contains(jar, what)) {
                return true;
            }
        }
        return false;
    }

    static boolean contains(Path jar, String what) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            if (what.startsWith("property:")) {
                String metadata = read(zip, "META-INF/spring-configuration-metadata.json");
                return metadata.contains("\"" + what.substring("property:".length()) + "\"");
            }
            String[] member = what.split("#");
            String entry = member[0].replace('.', '/') + ".class";
            return member.length == 1 ? zip.getEntry(entry) != null : read(zip, entry).contains(constant(member[1]));
        }
    }

    /** The name as it is stored in the constant pool of a class file, so that it does not match a part of a message. */
    static String constant(String name) {
        return "\u0001" + (char) (name.length() >> 8) + (char) (name.length() & 0xff) + name;
    }

    static String read(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        return entry == null ? "" : new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    static String version(String group, String boot) throws Exception {
        return switch (group) {
            case "org.springframework" -> property(bom(boot), "spring-framework");
            case "org.springframework.security" -> property(bom(boot), "spring-security");
            default -> boot;
        };
    }

    static String bom(String boot) throws Exception {
        Path pom = download("org/springframework/boot/spring-boot-dependencies/" + boot + "/spring-boot-dependencies-" + boot + ".pom");
        if (pom == null) {
            throw new IllegalStateException("Spring Boot " + boot + " is not on Maven Central");
        }
        return Files.readString(pom);
    }

    /** Spring Boot 2.0 names the version of the framework {@code spring.version}. */
    static String property(String pom, String name) {
        for (String candidate : List.of(name, name.equals("spring-framework") ? "spring" : name)) {
            Matcher matcher = Pattern.compile("<" + candidate + "\\.version>([^<$]+)<").matcher(pom);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        throw new IllegalStateException("No version for " + name);
    }

    /** Returns null when Maven Central does not have the file. */
    static Path download(String path) throws Exception {
        Path target = CACHE.resolve(path.substring(path.lastIndexOf('/') + 1));
        synchronized (LOCKS.computeIfAbsent(path, key -> new Object())) {
            if (Files.exists(target)) {
                return target;
            }
            Path part = Files.createTempFile(CACHE, "download", ".part");
            try {
                var response = HTTP.send(HttpRequest.newBuilder(URI.create(CENTRAL + path)).build(), HttpResponse.BodyHandlers.ofFile(part));
                if (response.statusCode() == 404) {
                    return null;
                }
                if (response.statusCode() != 200) {
                    throw new IOException("HTTP " + response.statusCode() + " for " + path);
                }
                return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(part);
            }
        }
    }

    static List<List<String>> rows(Path file) throws IOException {
        try (var lines = Files.lines(file)) {
            return lines.map(String::strip)
                    .filter(line -> line.startsWith("|") && !line.startsWith("|---"))
                    .map(line -> List.of(line.substring(1, line.length() - 1).split("\\|")).stream().map(String::strip).toList())
                    .toList();
        }
    }
}
