import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;

/**
 * Checks the archunit plugin against ArchUnit itself. Run from the repository root with JDK 21 or newer:
 * {@code java tests/archunit/VerifyFeatures.java}
 *
 * <p>It downloads the last patch of each ArchUnit minor version from Maven Central (about 60 MB, kept in the temp directory) and
 * checks the SHA-256.
 *
 * <ul>
 *   <li>Every feature in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 *   <li>Every ArchUnit version in the Java table imports a class file of that Java version, and not of the next one.
 *   <li>Every Java block in the skills that starts with {@code // archunit: N} compiles with that version and with the newest one.
 *       All its rules pass for the clean example code, and <b>all of them fail</b> for the broken example code.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/archunit/skills");
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-archunit");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final String JAVA = System.getProperty("java.home") + "/bin/java";
    static final AtomicInteger CHECKS = new AtomicInteger();

    /** Minor version to its last patch. */
    static final Map<String, String> VERSIONS = new LinkedHashMap<>();

    /** File name without .jar to the SHA-256. An ArchUnit artifact that is not here must not exist. */
    static final Map<String, String> SHA256 = new HashMap<>();

    static {
        for (String patch : List.of("0.22.0", "0.23.1", "1.0.1", "1.1.1", "1.2.2", "1.3.2", "1.4.2", "1.5.1")) {
            VERSIONS.put(patch.substring(0, patch.lastIndexOf('.')), patch);
        }
        for (String line : """
                43211622eddf9f917c456b663725d403aa51145f1a57f70991dffce77a74f921 archunit-0.22.0
                0372a005be20ea3023ca4eb0c134b39699d8fed4792c6d5ac4df0c23da9b1d8c archunit-0.23.1
                be4f5adc09b564d058bb6f458f73624b80b46446c8c1cde84157db2a9e1ffdd2 archunit-1.0.1
                b64fb7d266eb22f3e9f305b6db3069860e75d57e7a96797e6e8ccf3bf78ded25 archunit-1.1.1
                9f701d2f57c78ac3ca05c1968ec415c19cbb1270b4ed3cae86964bc542bc0ab9 archunit-1.2.2
                5362404cb595b31bd92a4d0faef40adcc4bd273da0c8811abef7fcc879e7cb26 archunit-1.3.0
                541980239f010d4c3a56d36d677332d28c41c59b32ad5b072410024650cbd723 archunit-1.3.1
                e170d48f34e7167659fc58f53eb89b7c714ca6108e9a11164e60012ecf8119da archunit-1.3.2
                f4a4b420288d310c6380a1028d01138590d8b0b442ea52e4afafc61be837a482 archunit-1.4.0
                6a92458c544308e42ca534cfcbdb6f1947ea4a9ca8717e087cd671d31f2d9b0c archunit-1.4.1
                6d8adf69a3f109ebe1b395764feb07f919e9e0e2ab5e2ea141d2e6251ba7d17f archunit-1.4.2
                a4dbfc51c90005ad6ac9967672a7efb43aa6928287a57238b28e60e0a75c5c6f archunit-1.5.1
                b32e2372172ddbb39826e39a2464421677d87ab27f411f57c07e8594603dbd0a archunit-junit5-api-0.23.1
                8703f94286f664d6dee1147154bf18be2e782d5e84af7eb32b53ed3048aa16dd archunit-junit5-api-1.0.1
                6dd17024268470833a5ad0e5473ede0bdfd7224d318be15d4b2b0dcabacd6ebe archunit-junit5-api-1.2.2
                d51544cc48e1c9c805670da3876e28bb2b07e90984f5e493d15b061d11dbb71e archunit-junit5-api-1.4.2
                dc93df23e0113a82ab913a63135febe8b563a38d7e26aae12c3c7475893eeb26 archunit-junit5-api-1.5.1
                89268d7984ae364cad9cd659fadef5c3933ab75f2fbac3eedcb0a713a0e4aaf6 archunit-junit5-engine-0.23.1
                1fcd39f171d46b905466abaa613e1310818b6e14b1731b752a177fdaa360c7c3 archunit-junit5-engine-1.0.1
                c58889b7af79df3c4023199e5114830d65e8b869355bf32248bb99cb6684ede3 archunit-junit5-engine-1.2.2
                96852c6527b1b7d290f26e5e3b9d1df9df2e89375bf96279ecc5a076ab41d088 archunit-junit5-engine-1.3.2
                a3a9db142ea31a7bfd124580839dd7ffc83b292f6b09e32d2025ac24be7bc04d archunit-junit5-engine-1.5.1
                5f0106e3bfeef20c82dd20d8af13109842164a7f5935562ee2ab6aaee15ced0d archunit-junit5-engine-api-0.23.1
                d9c722c3eaf3813b537824750bd2aafc68e6e595e139eb4ac9ff82c1372467fb archunit-junit5-engine-api-1.0.1
                5dfecaa51dd3c19e654a7785aa6e443ae5767577bed53c105eacb342501e0eff archunit-junit5-engine-api-1.2.2
                d8a4c1e51fecf593abcf1a52925a48525c9fa0e0d93d9018e588b1211341fdf3 archunit-junit5-engine-api-1.5.1
                24e6d89927c7d7f36a87b083ac087df3a2c76440bea579addf3e6f8d3b052506 archunit-junit6-api-1.5.1
                beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb junit-platform-console-standalone-1.14.5
                7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832 slf4j-api-2.0.17
                3716f83649ec66161a2edefd4f49df34d1dd1c51cdcf941996c6987260f0a829 slf4j-nop-2.0.17
                """.lines().toList()) {
            SHA256.put(line.split(" ")[1], line.split(" ")[0]);
        }
    }

    static final List<String> LIBRARIES = List.of(
            "org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17", "org/slf4j/slf4j-nop/2.0.17/slf4j-nop-2.0.17");
    static final String JUNIT = "org/junit/platform/junit-platform-console-standalone/1.14.5/junit-platform-console-standalone-1.14.5";

    /** Row in features.md to {@code artifact:class#member}, relative to com.tngtech.archunit. */
    static final Map<String, String> PROBES = new HashMap<>();

    static {
        PROBES.put("A rule without any class to check fails, `allowEmptyShould(true)`", "archunit:lang.ArchRule#allowEmptyShould");
        PROBES.put("`consideringOnlyDependenciesInLayers()` and the other choices",
                "archunit:library.Architectures$LayeredArchitecture$DependencySettings#consideringOnlyDependenciesInLayers");
        PROBES.put("`ensureAllClassesAreContainedInArchitecture()`",
                "archunit:library.Architectures$LayeredArchitecture#ensureAllClassesAreContainedInArchitecture");
        PROBES.put("`ArchCondition.from(predicate)`", "archunit:lang.ArchCondition#from");
        PROBES.put("`testClassesShouldResideInTheSamePackageAsImplementation()`",
                "archunit:library.GeneralCodingRules#testClassesShouldResideInTheSamePackageAsImplementation");
        PROBES.put("`DoNotIncludeGradleTestFixtures`", "archunit:core.importer.ImportOption$DoNotIncludeGradleTestFixtures");
        PROBES.put("`DEPRECATED_API_SHOULD_NOT_BE_USED`", "archunit:library.GeneralCodingRules#DEPRECATED_API_SHOULD_NOT_BE_USED");
        PROBES.put("`modules()`, rules for modules and their allowed dependencies", "archunit:library.modules.syntax.ModuleRuleDefinition");
        PROBES.put("`fields().should().notBeAccessedByMethodsThat(...)`", "archunit:lang.syntax.elements.FieldsShould#notBeAccessedByMethodsThat");
        PROBES.put("`archunit.junit.testFilter`, run a single rule", 
                "archunit-junit5-engine:junit.internal.ArchUnitSystemPropertyTestFilterJUnit5");
        PROBES.put("`OLD_DATE_AND_TIME_CLASSES_SHOULD_NOT_BE_USED`",
                "archunit:library.GeneralCodingRules#OLD_DATE_AND_TIME_CLASSES_SHOULD_NOT_BE_USED");
        PROBES.put("`anyParameterThat(...)`, `allParameters(...)`", "archunit:core.domain.JavaCodeUnit$Predicates#anyParameterThat");
        PROBES.put("`JavaClass.isSealed()`, `getPermittedSubclasses()`", "archunit:core.domain.JavaClass#getPermittedSubclasses");
        PROBES.put("`haveAnyDependenciesThat(...)`", "archunit:lang.conditions.ArchConditions#haveAnyDependenciesThat");
        PROBES.put("`@AnalyzeClasses(classes = ...)`", "archunit-junit5-api:junit.AnalyzeClasses#classes");
        PROBES.put("`archunit-junit6`", "archunit-junit6-api:junit.ArchTest");
    }

    /** Follows all rules in the examples. */
    static final String CLEAN = """
            package com.acme.shop;
            public class Shop {
                public static void main(String[] args) {
                    new com.acme.shop.web.OrderController(
                            new com.acme.shop.application.PlaceOrder(new com.acme.shop.infrastructure.InMemoryOrders())).post(1);
                }
            }
            ---
            package com.acme.shop.web;
            import com.acme.shop.application.PlaceOrder;
            public class OrderController {
                private final PlaceOrder placeOrder;
                public OrderController(PlaceOrder placeOrder) { this.placeOrder = placeOrder; }
                public void post(int id) { placeOrder.place(id); }
            }
            ---
            package com.acme.shop.application;
            import com.acme.shop.domain.Order;
            import com.acme.shop.domain.Orders;
            public class PlaceOrder {
                private final Orders orders;
                public PlaceOrder(Orders orders) { this.orders = orders; }
                public void place(int id) { orders.save(new Order(id)); }
            }
            ---
            package com.acme.shop.domain;
            public record Order(int id) {}
            ---
            package com.acme.shop.domain;
            public interface Orders { void save(Order order); }
            ---
            package com.acme.shop.infrastructure;
            import com.acme.shop.domain.Order;
            import com.acme.shop.domain.Orders;
            public class InMemoryOrders implements Orders {
                private final java.util.List<Order> saved = new java.util.ArrayList<>();
                @Override public void save(Order order) { saved.add(order); }
            }
            ---
            package com.acme.store.order.api;
            public interface OrderApi {}
            ---
            package com.acme.store.order.internal;
            public class OrderTable implements com.acme.store.order.api.OrderApi {}
            ---
            package com.acme.store.billing;
            public class Invoice { com.acme.store.order.api.OrderApi order; }
            """;

    /** Breaks every rule in the examples. */
    static final String BROKEN = """
            package com.acme.shop;
            public class Shop {}
            ---
            package com.acme.shop.web;
            public class OrderController {
                com.acme.shop.infrastructure.InMemoryOrders orders;
                void print() { System.out.println(orders); }
            }
            ---
            package com.acme.shop.application;
            public class PlaceOrder {
                public void place(int id) { throw new RuntimeException("not yet"); }
                public void cancel(int id) {}
            }
            ---
            package com.acme.shop.domain;
            public class Order { com.acme.shop.infrastructure.InMemoryOrders orders; }
            ---
            package com.acme.shop.infrastructure;
            public class InMemoryOrders { com.acme.shop.domain.Order order; }
            ---
            package com.acme.store.order.internal;
            public class OrderTable { com.acme.store.billing.Invoice invoice; }
            ---
            package com.acme.store.billing;
            public class Invoice {}
            """;

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        Path clean = fixture("clean", CLEAN);
        Path broken = fixture("broken", BROKEN);
        List<Callable<String>> tasks = new ArrayList<>(features());
        tasks.addAll(javaVersions(clean));
        tasks.addAll(examples(clean, broken));
        List<String> errors = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var result : pool.invokeAll(tasks)) {
                if (!result.get().isEmpty()) {
                    errors.add(result.get());
                }
            }
        }
        errors.forEach(System.err::println);
        System.out.printf("%d ArchUnit versions, %d checks, %d errors%n", VERSIONS.size(), CHECKS.get(), errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    // Features

    static List<Callable<String>> features() throws IOException {
        Map<String, String> probes = new HashMap<>(PROBES);
        List<Callable<String>> tasks = new ArrayList<>();
        for (String[] cells : rows()) {
            if (cells.length != 4 || !VERSIONS.containsKey(cells[2].strip())) {
                continue;
            }
            String row = cells[1].strip();
            String since = cells[2].strip();
            String probe = probes.remove(row);
            tasks.add(() -> probe == null ? "No probe for the row in features.md: " + row : check(row, since, probe));
        }
        probes.keySet().forEach(row -> tasks.add(() -> "features.md has no row for the probe " + row));
        return tasks;
    }

    static List<String[]> rows() throws IOException {
        return Files.readAllLines(SKILLS.resolve("archunit-code/references/features.md")).stream().map(line -> line.split("\\|")).toList();
    }

    static String check(String row, String since, String probe) throws Exception {
        CHECKS.incrementAndGet();
        List<String> minors = List.copyOf(VERSIONS.keySet());
        String before = minors.get(minors.indexOf(since) - 1);
        boolean now = contains(since, probe);
        boolean earlier = contains(before, probe);
        return now && !earlier ? "" : "%s: expected new in %s, but %s: %s, %s: %s".formatted(row, since, before, earlier, since, now);
    }

    static boolean contains(String minor, String probe) throws Exception {
        String[] parts = probe.split("[:#]");
        String version = VERSIONS.get(minor);
        if (!SHA256.containsKey(parts[0] + "-" + version)) {
            if (exists(parts[0], version)) {
                throw new IllegalStateException("No SHA-256 for " + parts[0] + " " + version);
            }
            return false;
        }
        try (ZipFile zip = new ZipFile(archunit(parts[0], version).toFile())) {
            ZipEntry entry = zip.getEntry("com/tngtech/archunit/" + parts[1].replace('.', '/') + ".class");
            if (entry == null || parts.length == 2) {
                return entry != null;
            }
            // The name as it is stored in the constant pool of a class file.
            String constant = "\u0001" + (char) (parts[2].length() >> 8) + (char) (parts[2].length() & 0xff) + parts[2];
            return new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1).contains(constant);
        }
    }

    // Java versions

    static List<Callable<String>> javaVersions(Path clean) throws IOException {
        byte[] order = Files.readAllBytes(clean.resolve("com/acme/shop/domain/Order.class"));
        Path source = Files.writeString(Files.createTempDirectory(CACHE, "import").resolve("Import.java"), """
                import com.tngtech.archunit.core.importer.ClassFileImporter;
                class Import {
                    public static void main(String[] directories) {
                        for (String directory : directories) {
                            System.out.print(new ClassFileImporter().importPath(java.nio.file.Path.of(directory)).size());
                        }
                    }
                }
                """);
        List<Callable<String>> tasks = new ArrayList<>();
        for (String[] cells : rows()) {
            if (cells.length == 3 && cells[1].strip().matches("\\d+\\.\\d+\\.\\d+")) {
                String version = cells[1].strip();
                int newest = Integer.parseInt(cells[2].strip());
                tasks.add(() -> {
                    CHECKS.incrementAndGet();
                    Result result = execute(List.of(JAVA, "-cp", classPath(archunit("archunit", version), libraries()), source.toString(),
                            withJavaVersion(order, newest), withJavaVersion(order, newest + 1)));
                    return result.output().endsWith("10") ? "" : "ArchUnit %s: expected Java %d as the newest, but imported %s"
                            .formatted(version, newest, result.output());
                });
            }
        }
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No table with Java versions found");
        }
        return tasks;
    }

    /** A directory with a class file that looks as if it was compiled for another Java version. */
    static String withJavaVersion(byte[] classFile, int version) throws IOException {
        byte[] copy = classFile.clone();
        copy[7] = (byte) (version + 44);
        Path directory = Files.createTempDirectory(CACHE, "java" + version);
        Files.write(directory.resolve("Order.class"), copy);
        return directory.toString();
    }

    // Examples

    static List<Callable<String>> examples(Path clean, Path broken) throws IOException {
        Pattern block = Pattern.compile("```java\\R(// archunit: (\\d\\.\\d+)\\R.*?)```", Pattern.DOTALL);
        String newest = List.copyOf(VERSIONS.keySet()).getLast();
        List<Callable<String>> tasks = new ArrayList<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                Matcher matcher = block.matcher(Files.readString(file));
                while (matcher.find()) {
                    String code = matcher.group(1);
                    for (String version : List.of(matcher.group(2), newest)) {
                        tasks.add(() -> run(file, code, version, clean, broken));
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No examples found");
        }
        return tasks;
    }

    static String run(Path file, String code, String minor, Path clean, Path broken) throws Exception {
        CHECKS.incrementAndGet();
        Path work = Files.createTempDirectory(CACHE, "example");
        Path source = Files.writeString(work.resolve("Example.java"), code);
        Path classes = Files.createDirectory(work.resolve("classes"));
        String version = VERSIONS.get(minor);
        String libraries = classPath(archunit("archunit", version), archunit("archunit-junit5-api", version),
                archunit("archunit-junit5-engine", version), archunit("archunit-junit5-engine-api", version), libraries(), download(JUNIT));
        String problems = compile(List.of(source), libraries, classes);
        if (!problems.isEmpty()) {
            return "%s does not compile with ArchUnit %s:%n%s".formatted(file, minor, problems);
        }
        String passed = rules(libraries, classes, clean);
        if (!passed.matches("(?s).*\\[ +[1-9]\\d* tests successful.*") || !passed.matches("(?s).*\\[ +0 tests failed.*")) {
            return "%s fails for clean code with ArchUnit %s:%n%s".formatted(file, minor, passed);
        }
        String failed = rules(libraries, classes, broken);
        if (!failed.matches("(?s).*\\[ +0 tests successful.*") || !failed.matches("(?s).*\\[ +[1-9]\\d* tests failed.*")) {
            return "%s has a rule that passes for broken code with ArchUnit %s:%n%s".formatted(file, minor, failed);
        }
        return "";
    }

    static String rules(String libraries, Path classes, Path code) throws Exception {
        return execute(List.of(JAVA, "-cp", String.join(File.pathSeparator, libraries, classes.toString(), code.toString()),
                "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-class-path", classes.toString(), "--details", "tree",
                "--disable-ansi-colors")).output();
    }

    static Path fixture(String name, String code) throws IOException {
        Path sources = Files.createTempDirectory(CACHE, name);
        List<Path> files = new ArrayList<>();
        for (String unit : code.split("---\\R")) {
            Matcher type = Pattern.compile("(?:class|record|interface) (\\w+)").matcher(unit);
            if (!type.find()) {
                throw new IllegalStateException("No type in " + unit);
            }
            files.add(Files.writeString(Files.createTempDirectory(sources, "unit").resolve(type.group(1) + ".java"), unit));
        }
        Path classes = Files.createDirectory(sources.resolve("classes"));
        String problems = compile(files, "", classes);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(problems);
        }
        return classes;
    }

    /** Returns the errors, or an empty string. Java 17, because ArchUnit 0.23 cannot read newer classes than 18. */
    static String compile(List<Path> sources, String classPath, Path classes) {
        var output = new ByteArrayOutputStream();
        List<String> arguments = new ArrayList<>(List.of("--release", "17", "-proc:none", "-cp", classPath, "-d", classes.toString()));
        sources.forEach(source -> arguments.add(source.toString()));
        int exitCode = ToolProvider.getSystemJavaCompiler().run(null, output, output, arguments.toArray(String[]::new));
        return exitCode == 0 ? "" : output.toString();
    }

    record Result(int exitCode, String output) {}

    static Result execute(List<String> command) throws Exception {
        Path log = Files.createTempFile(CACHE, "log", ".txt");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return new Result(-1, "No result after 2 minutes: " + command);
        }
        return new Result(process.exitValue(), Files.readString(log));
    }

    // Artifacts

    static String classPath(Object... entries) {
        return Stream.of(entries).map(Object::toString).collect(Collectors.joining(File.pathSeparator));
    }

    static String libraries() throws Exception {
        return classPath(download(LIBRARIES.get(0)), download(LIBRARIES.get(1)));
    }

    static String path(String artifact, String version) {
        return "com/tngtech/archunit/%s/%s/%s-%s".formatted(artifact, version, artifact, version);
    }

    static Path archunit(String artifact, String version) throws Exception {
        return download(path(artifact, version));
    }

    static boolean exists(String artifact, String version) throws IOException {
        var connection = (java.net.HttpURLConnection) URI.create(CENTRAL + path(artifact, version) + ".jar").toURL().openConnection();
        connection.setRequestMethod("HEAD");
        return switch (connection.getResponseCode()) {
            case 200 -> true;
            case 404 -> false;
            default -> throw new IOException("HTTP " + connection.getResponseCode() + " for " + connection.getURL());
        };
    }

    static synchronized Path download(String path) throws Exception {
        String name = path.substring(path.lastIndexOf('/') + 1);
        Path target = CACHE.resolve(name + ".jar");
        if (!Files.exists(target)) {
            Path part = Files.createTempFile(CACHE, "download", ".part");
            try (var in = URI.create(CENTRAL + path + ".jar").toURL().openStream()) {
                Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(part));
            if (!HexFormat.of().formatHex(digest).equals(SHA256.get(name))) {
                throw new IllegalStateException("Wrong SHA-256 for " + name + ": " + HexFormat.of().formatHex(digest));
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        }
        return target;
    }
}
