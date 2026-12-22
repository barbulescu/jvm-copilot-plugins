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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Checks the konsist plugin against Konsist itself. Run from the repository root with JDK 21 or newer:
 * {@code java tests/konsist/VerifyFeatures.java}
 *
 * <p>It downloads the last patch of each Konsist minor version and two Kotlin compilers from Maven Central (about 160 MB, kept in
 * the temp directory) and checks the SHA-256.
 *
 * <ul>
 *   <li>Every feature in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 *   <li>Every Konsist version in the Java table is compiled for that Java version.
 *   <li>Every Kotlin block in the skills that starts with {@code // konsist: N} compiles with each Konsist version from N on.
 *       All its tests pass for the clean example code, and <b>all of them fail</b> for the broken example code.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/konsist/skills");
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-konsist");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final String JAVA = System.getProperty("java.home") + "/bin/java";
    static final AtomicInteger CHECKS = new AtomicInteger();

    /** Minor version to its last patch. */
    static final Map<String, String> VERSIONS = new LinkedHashMap<>();

    /** File name without .jar to the SHA-256. */
    static final Map<String, String> SHA256 = new HashMap<>();

    static {
        for (String patch : List.of("0.15.1", "0.16.1", "0.17.3", "0.18.1", "1.0.0-beta.1")) {
            VERSIONS.put(patch.split("\\.")[0] + "." + patch.split("\\.")[1], patch);
        }
        for (String line : """
                ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478 annotations-13.0
                beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb junit-platform-console-standalone-1.14.5
                14fe23bf92f4ed2f736e253bbbc61c3615234196f2e8e2968ada430b6e85d239 konsist-0.15.1
                ba08aa18481fd11df9c85c5512fa1746b9e10526146e398339d41f61fea7c7ad konsist-0.16.1
                ba7a5b08838c36d6b04395869680fb40110c1821aae3898d2932644eb372d744 konsist-0.17.3
                9d2d0d3ca6871089794e0e98c102ac5fd1c0d5335b85fa94ab37cf5812cab2a5 konsist-0.18.1
                0e06981bd390891ca4d3d8ff7610087865ff381d81d4566507d04702f13b62b0 konsist-1.0.0-beta.1
                9fa8cdd1de0dccffe154c997d423ec6b5f53cd6d9177e3a77a9b0de03fb1bc81 kotlin-compiler-embeddable-2.0.21
                ef19419c765e7ac8404465fa026ca8fc4dbb8a822de0fc79aa53c8dce29f1d02 kotlin-compiler-embeddable-2.4.21
                3ad2fcad0c09ddc0922debab4444d612144b7b465b75a8bb7587e20ddfafd799 kotlin-reflect-2.0.21
                7c9e8bda3cafa85b65692065acd22578b2843292b4e4baa8361bdc9175746e88 kotlin-reflect-2.4.21
                9c111f8d08ade455566272d561921adc2b2cb6b7a4ccee38d9829c5e3a1ca6a3 kotlin-script-runtime-2.0.21
                a658cf5902a1525a06c264a5e42b437e97a6679ddeef8ca641246f270cf6a013 kotlin-script-runtime-2.4.21
                f31cc53f105a7e48c093683bbd5437561d1233920513774b470805641bedbc09 kotlin-stdlib-2.0.21
                bd8250210584cb659847dce9cda660f8e9906e5def7fbebcea93dc6dcb6a88a3 kotlin-stdlib-2.4.21
                ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a kotlinx-coroutines-core-jvm-1.9.0
                c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d trove4j-1.0.20200330
                """.lines().toList()) {
            SHA256.put(line.split(" ")[1], line.split(" ")[0]);
        }
    }

    /** Compiles the examples. Konsist 0.17 cannot read files with it, see {@link #kotlin(String)}. */
    static final String NEWEST_KOTLIN = "2.4.21";

    static final String JUNIT = "org/junit/platform/junit-platform-console-standalone/1.14.5/junit-platform-console-standalone-1.14.5";

    /** Row in features.md to {@code class#member}, relative to com.lemonappdev.konsist.api. */
    static final Map<String, String> PROBES = new HashMap<>();

    static {
        PROBES.put("`layer.doesNotDependOn(other)`", "architecture.DependencyRules#doesNotDependOn");
        PROBES.put("`layer.include()`", "architecture.LayerDependencies#include");
        PROBES.put("`dependsOn(other, strict = true)`: the dependency must exist", "architecture.LayerDependencies#strict");
        PROBES.put("`isVal`, `isVar`, `withVal()`, `withVar()`", "provider.KoIsVarProvider");
        PROBES.put("`sourceDeclaration`, from a type or a parent to its declaration", "provider.KoSourceDeclarationProvider");
        PROBES.put("`typeArguments`", "provider.KoTypeArgumentProvider");
        PROBES.put("`isExtension`", "provider.KoIsExtensionProvider");
        PROBES.put("`companionObjects()`, `hasCompanionObject()`", "provider.KoCompanionObjectProvider");
        PROBES.put("`withName(\"order\", ignoreCase = true)` and the other name functions", "provider.KoNameProvider#ignoreCase");
        PROBES.put("`KoRule`, a reason and a fix in the failure message", "verify.KoRule");
        PROBES.put("`addFailureReason(\"...\")` for each declaration", "verify.KoAssertScope#addFailureReason");
        PROBES.put("`allowFilesOutsideLayers = true`", "architecture.KoArchitectureCreator#allowFilesOutsideLayers");
        PROBES.put("`Layer(..., optional = true)`", "architecture.Layer#optional");
        PROBES.put("`residesInPackage(...)`", "provider.KoResideInPackageProvider#residesInPackage");
        PROBES.put("`hasContextParameter { }`", "provider.KoContextParametersProvider#hasContextParameter");
        PROBES.put("`hasExplicitBackingField`", "provider.KoExplicitBackingFieldProvider");
        PROBES.put("`isImmutableType`", "provider.KoIsMutableTypeProvider#isImmutableType");
        PROBES.put("`KoJUnitExtension`, `KoKotestExtension`: the right test name", "verify.KoJUnitExtension");
    }

    /** Follows all rules in the examples. */
    static final String CLEAN = """
            package com.acme.shop
            import com.acme.shop.application.PlaceOrder
            import com.acme.shop.infrastructure.InMemoryOrders
            import com.acme.shop.web.OrderController
            fun main() = OrderController(PlaceOrder(InMemoryOrders())).post(1)
            ---
            package com.acme.shop.web
            import com.acme.shop.application.PlaceOrder
            class OrderController(private val placeOrder: PlaceOrder) { fun post(id: Int) = placeOrder(id) }
            ---
            package com.acme.shop.application
            import com.acme.shop.domain.Order
            import com.acme.shop.domain.Orders
            class PlaceOrder(private val orders: Orders) {
                operator fun invoke(id: Int) = orders.save(create(id))
                private fun create(id: Int) = Order(id)
            }
            ---
            package com.acme.shop.domain
            import java.time.Instant
            data class Order(val id: Int, val created: Instant = Instant.EPOCH)
            interface Orders { fun save(order: Order) }
            ---
            package com.acme.shop.infrastructure
            import com.acme.shop.domain.Order
            import com.acme.shop.domain.Orders
            internal class InMemoryOrders : Orders {
                private val saved = mutableListOf<Order>()
                override fun save(order: Order) { saved += order }
            }
            """;

    /** Breaks every rule in the examples. Between the layers, only web to infrastructure is wrong. */
    static final String BROKEN = """
            package com.acme.shop
            fun main() = Unit
            ---
            package com.acme.shop.web
            import com.acme.shop.infrastructure.InMemoryOrders
            class OrderController(private val orders: InMemoryOrders)
            ---
            package com.acme.shop.application
            class PlaceOrder {
                operator fun invoke(id: Int) = id
                fun cancel(id: Int) = id
            }
            ---
            package com.acme.shop.domain
            import org.springframework.data.annotation.Id
            data class Order(@Id var id: Int)
            ---
            package com.acme.shop.infrastructure
            class InMemoryOrders
            """;

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        Path clean = fixture("clean", CLEAN);
        Path broken = fixture("broken", BROKEN);
        List<Callable<String>> tasks = new ArrayList<>(tables());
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
        System.out.printf("%d Konsist versions, %d checks, %d errors%n", VERSIONS.size(), CHECKS.get(), errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    // Tables

    static List<Callable<String>> tables() throws IOException {
        Map<String, String> probes = new HashMap<>(PROBES);
        Set<String> withJava = new LinkedHashSet<>();
        List<Callable<String>> tasks = new ArrayList<>();
        for (String line : Files.readAllLines(SKILLS.resolve("konsist-code/references/features.md"))) {
            String[] cells = line.split("\\|");
            if (cells.length == 4 && VERSIONS.containsKey(cells[2].strip())) {
                String row = cells[1].strip();
                String since = cells[2].strip();
                String probe = probes.remove(row);
                tasks.add(() -> probe == null ? "No probe for the row in features.md: " + row : feature(row, since, probe));
            } else if (cells.length == 3 && VERSIONS.containsValue(cells[1].strip())) {
                withJava.add(cells[1].strip());
                tasks.add(() -> javaVersion(cells[1].strip(), Integer.parseInt(cells[2].strip())));
            }
        }
        probes.keySet().forEach(row -> tasks.add(() -> "features.md has no row for the probe " + row));
        if (withJava.isEmpty()) {
            throw new IllegalStateException("No table with Java versions found");
        }
        return tasks;
    }

    static String feature(String row, String since, String probe) throws Exception {
        CHECKS.incrementAndGet();
        List<String> minors = List.copyOf(VERSIONS.keySet());
        String before = minors.get(minors.indexOf(since) - 1);
        boolean now = contains(since, probe);
        boolean earlier = contains(before, probe);
        return now && !earlier ? "" : "%s: expected new in %s, but %s: %s, %s: %s".formatted(row, since, before, earlier, since, now);
    }

    static boolean contains(String minor, String probe) throws Exception {
        String[] parts = probe.split("#");
        byte[] classFile = classFile(VERSIONS.get(minor), parts[0]);
        if (classFile == null || parts.length == 1) {
            return classFile != null;
        }
        // The name as it is stored in the constant pool of a class file. Names of parameters are there for Kotlin metadata.
        String constant = "\u0001" + (char) (parts[1].length() >> 8) + (char) (parts[1].length() & 0xff) + parts[1];
        return new String(classFile, StandardCharsets.ISO_8859_1).contains(constant);
    }

    static String javaVersion(String version, int expected) throws Exception {
        CHECKS.incrementAndGet();
        int actual = classFile(version, "Konsist")[7] - 44;
        return actual == expected ? "" : "Konsist %s is compiled for Java %d, not %d".formatted(version, actual, expected);
    }

    static byte[] classFile(String version, String name) throws Exception {
        try (ZipFile zip = new ZipFile(konsist(version).toFile())) {
            ZipEntry entry = zip.getEntry("com/lemonappdev/konsist/api/" + name.replace('.', '/') + ".class");
            return entry == null ? null : zip.getInputStream(entry).readAllBytes();
        }
    }

    // Examples

    static List<Callable<String>> examples(Path clean, Path broken) throws IOException {
        Pattern block = Pattern.compile("```kotlin\\R(// konsist: (\\d\\.\\d+)\\R.*?)```", Pattern.DOTALL);
        List<String> minors = List.copyOf(VERSIONS.keySet());
        Map<String, StringBuilder> sources = new LinkedHashMap<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).sorted().toList()) {
                Matcher matcher = block.matcher(Files.readString(file));
                while (matcher.find()) {
                    for (String minor : minors.subList(minors.indexOf(matcher.group(2)), minors.size())) {
                        sources.computeIfAbsent(minor, key -> new StringBuilder()).append(matcher.group(1)).append("---\n");
                    }
                }
            }
        }
        if (sources.isEmpty()) {
            throw new IllegalStateException("No examples found");
        }
        List<Callable<String>> tasks = new ArrayList<>();
        sources.forEach((minor, code) -> tasks.add(() -> run(code.toString(), minor, clean, broken)));
        return tasks;
    }

    /** One compiler run for all examples of a version, because the start of the compiler takes most of the time. */
    static String run(String code, String minor, Path clean, Path broken) throws Exception {
        Path work = Files.createTempDirectory(CACHE, "examples");
        Path classes = work.resolve("classes");
        List<String> arguments = new ArrayList<>(List.of(JAVA, "-cp", kotlin(NEWEST_KOTLIN), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-language-version", "2.1", "-api-version", "2.0", "-jvm-target", "17",
                "-Xskip-metadata-version-check", "-d", classes.toString(), "-cp",
                classPath(kotlin(NEWEST_KOTLIN), konsist(VERSIONS.get(minor)), download(JUNIT))));
        for (String example : code.split("---\\R")) {
            CHECKS.incrementAndGet();
            arguments.add(Files.writeString(work.resolve("Example" + arguments.size() + ".kt"), example).toString());
        }
        Result compiled = execute(arguments, work);
        if (compiled.exitCode() != 0) {
            return "An example does not compile with Konsist %s:%n%s".formatted(minor, compiled.output());
        }
        // Konsist 0.17 works only with a Kotlin compiler from its own time.
        String libraries = classPath(kotlin(minor.equals("0.17") ? "2.0.21" : NEWEST_KOTLIN), konsist(VERSIONS.get(minor)), download(JUNIT));
        String passed = tests(libraries, classes, clean);
        if (!passed.matches("(?s).*\\[ +[1-9]\\d* tests successful.*") || !passed.matches("(?s).*\\[ +0 tests failed.*")) {
            return "A test fails for clean code with Konsist %s:%n%s".formatted(minor, passed);
        }
        String failed = tests(libraries, classes, broken);
        if (!failed.matches("(?s).*\\[ +0 tests successful.*") || !failed.matches("(?s).*\\[ +[1-9]\\d* tests failed.*")) {
            return "A test passes for broken code with Konsist %s:%n%s".formatted(minor, failed);
        }
        return "";
    }

    static String tests(String libraries, Path classes, Path project) throws Exception {
        return execute(List.of(JAVA, "-cp", classPath(libraries, classes), "org.junit.platform.console.ConsoleLauncher", "execute",
                "--scan-class-path", classes.toString(), "--details", "tree", "--disable-ansi-colors"), project).output();
    }

    /** A project with one file for each unit. Konsist finds its root because of gradlew, and from 1.0 also needs the settings file. */
    static Path fixture(String name, String code) throws IOException {
        Path project = Files.createTempDirectory(CACHE, name);
        Files.createFile(project.resolve("gradlew"));
        Files.createFile(project.resolve("settings.gradle.kts"));
        for (String unit : code.split("---\\R")) {
            Path directory = project.resolve("src/main/kotlin").resolve(unit.lines().findFirst().orElseThrow().substring(8).replace('.', '/'));
            Files.writeString(Files.createDirectories(directory).resolve("Code.kt"), unit);
        }
        return project;
    }

    record Result(int exitCode, String output) {}

    static Result execute(List<String> command, Path directory) throws Exception {
        Path log = Files.createTempFile(CACHE, "log", ".txt");
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!process.waitFor(3, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return new Result(-1, "No result after 3 minutes: " + command);
        }
        return new Result(process.exitValue(), Files.readString(log));
    }

    // Artifacts

    static String classPath(Object... entries) {
        return String.join(File.pathSeparator, List.of(entries).stream().map(Object::toString).toList());
    }

    static Path konsist(String version) throws Exception {
        return download("com/lemonappdev/konsist/%s/konsist-%s".formatted(version, version));
    }

    static String kotlin(String version) throws Exception {
        List<Object> jars = new ArrayList<>();
        for (String artifact : List.of("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-script-runtime", "kotlin-reflect")) {
            jars.add(download("org/jetbrains/kotlin/%s/%s/%s-%s".formatted(artifact, version, artifact, version)));
        }
        jars.add(download("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0"));
        jars.add(download("org/jetbrains/annotations/13.0/annotations-13.0"));
        jars.add(download("org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330"));
        return classPath(jars.toArray());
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
