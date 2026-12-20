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
import java.util.Collection;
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
 * Checks the junit plugin against JUnit itself. Run from the repository root with JDK 21 or newer:
 * {@code java tests/junit/VerifyFeatures.java}
 *
 * <p>It downloads the JUnit console launcher of each minor version and a Kotlin compiler from Maven Central (about 100 MB,
 * kept in the temp directory) and checks their SHA-256.
 *
 * <ul>
 *   <li>Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one
 *       before.
 *   <li>Every Java or Kotlin block in the skills that starts with {@code // junit: N} compiles with that version and with the newest
 *       one, and all its tests pass.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/junit/skills");
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-junit");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final AtomicInteger CHECKS = new AtomicInteger();

    record Jar(String group, String artifact, String version, String sha256) {
        Path file() {
            return CACHE.resolve("%s-%s.jar".formatted(artifact, version));
        }

        URI uri() {
            return URI.create("%s%s/%s/%s/%s-%s.jar"
                    .formatted(CENTRAL, group.replace('.', '/'), artifact, version, artifact, version));
        }
    }

    /** JUnit minor version to the console launcher of its last patch. JUnit 5.x has launcher 1.x. */
    static final Map<String, Jar> VERSIONS = new LinkedHashMap<>();

    /** On the class path of Kotlin examples. JUnit needs kotlin-reflect and the coroutines for suspend tests. */
    static final List<Jar> KOTLIN_LIBRARIES = List.of(
            kotlin("stdlib", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
            kotlin("reflect", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"),
            new Jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0",
                    "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"));

    static final List<Jar> KOTLIN_COMPILER = List.of(
            kotlin("compiler-embeddable", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
            kotlin("script-runtime", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
            new Jar("org.jetbrains", "annotations", "13.0",
                    "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"));

    /** The oldest Kotlin version that JUnit 6 supports. */
    static Jar kotlin(String artifact, String sha256) {
        return new Jar("org.jetbrains.kotlin", "kotlin-" + artifact, "2.2.21", sha256);
    }

    static {
        version("5.3", "1.3.2", "edcbe7e8b5a9efe50f2951500089a043602790dad53e062fe5eac51421453dbd");
        version("5.4", "1.4.2", "90a940df4dc5d03891aca4446a9fc9cedced9ceeb599929f9fcfed7ab3d7d6e3");
        version("5.5", "1.5.2", "423e2516cbf393c0c78300769601f6c64d374a7bfb41e55d3655e538deb5d075");
        version("5.6", "1.6.3", "0352edb6cb0b9471105b1be823f56dacac5a15df2f259d456fd90e8dba2c5170");
        version("5.7", "1.7.2", "ae2ac6ced57d230a294d951b00f8ba375b4297db3de4eb54702a326c0ee10b7c");
        version("5.8", "1.8.2", "dc498f234228f81c818becfb6b7f71f73df2b0e995f93f25c05fced0c77e6356");
        version("5.9", "1.9.3", "45e90d893561d813a64559554647eea5e74acaa9c8cb1fed1340d192f34689e2");
        version("5.10", "1.10.5", "defd77f4a1cc960c05ec8eb3edce7094bf043b496819a808e882935d889c085b");
        version("5.11", "1.11.4", "b016ef6b1c3454d6d7c2c88ce081dabf289699686af6622d6e4e2e1b54b4a2fc");
        version("5.12", "1.12.2", "329bd10288875a74d04c9ca6b7c9889c265ddf87b21a9ea42a7f7392f391472a");
        version("5.13", "1.13.4", "3fdfc37e29744a9a67dd5365e81467e26fbde0b7aa204e6f8bbe79eeaa7ae892");
        version("5.14", "1.14.5", "beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb");
        version("6.0", "6.0.3", "3ba0d6150af79214a1411f9ea2fbef864eef68b68c89a17f672c0b89bff9d3a2");
        version("6.1", "6.1.3", "e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec");
    }

    static void version(String minor, String launcher, String sha256) {
        VERSIONS.put(minor, new Jar("org.junit.platform", "junit-platform-console-standalone", launcher, sha256));
    }

    static final String API = "org.junit.jupiter.api.";
    static final String PARAMS = "org.junit.jupiter.params.";

    /** Row in features.md to a class, or {@code class#member}. */
    static final Map<String, String> PROBES = new HashMap<>();

    static {
        PROBES.put("`@TempDir`", API + "io.TempDir");
        PROBES.put("`@TestMethodOrder`", API + "TestMethodOrder");
        PROBES.put("`@DisplayNameGeneration`", API + "DisplayNameGeneration");
        PROBES.put("`@Timeout`", API + "Timeout");
        PROBES.put("`@EnabledForJreRange`", API + "condition.EnabledForJreRange");
        PROBES.put("`@EnabledIf` with a method", API + "condition.EnabledIf");
        PROBES.put("`@Isolated`", API + "parallel.Isolated");
        PROBES.put("`assertInstanceOf`, `assertThrowsExactly`", API + "Assertions#assertInstanceOf");
        PROBES.put("`@TestClassOrder`", API + "TestClassOrder");
        PROBES.put("`@TempDir(cleanup = ...)`", API + "io.TempDir#cleanup");
        PROBES.put("`@RepeatedTest(failureThreshold = ...)`", API + "RepeatedTest#failureThreshold");
        PROBES.put("`TempDirFactory`", API + "io.TempDirFactory");
        PROBES.put("`@AutoClose`", API + "AutoClose");
        PROBES.put("`@DefaultLocale`, `@DefaultTimeZone`", API + "util.DefaultLocale");
        PROBES.put("`@SetSystemProperty`", API + "util.SetSystemProperty");
        PROBES.put("`assertDoesNotThrow { ... }`, returns the result", API + "AssertionsKt#assertDoesNotThrow");
        PROBES.put("`assertInstanceOf<T>(value)`, with smart cast", API + "AssertionsKt#assertInstanceOf");
        PROBES.put("`assertNotNull(value)`, with smart cast", API + "AssertionsKt#assertNotNull");
        PROBES.put("`Sequence` in `@MethodSource` and `@TestFactory`", "org.junit.platform.commons.util.CollectionUtils#findIteratorMethod");
        PROBES.put("`assertThrowsExactly<T> { ... }`", API + "AssertionsKt#assertThrowsExactly");
        PROBES.put("`suspend` test methods", "org.junit.platform.commons.util.KotlinSuspendingFunctionUtils");
        PROBES.put("`TempDirDeletionStrategy`", API + "io.TempDirDeletionStrategy");
        PROBES.put("`@NullSource`, `@EmptySource`, `@NullAndEmptySource`", PARAMS + "provider.NullAndEmptySource");
        PROBES.put("`@CsvSource(textBlock = ...)`", PARAMS + "provider.CsvSource#textBlock");
        PROBES.put("`@CsvSource(useHeadersInDisplayName = true)`", PARAMS + "provider.CsvSource#useHeadersInDisplayName");
        PROBES.put("`Named.of(name, value)`", API + "Named");
        PROBES.put("`MATCH_NONE` in `@EnumSource`", PARAMS + "provider.EnumSource$Mode#MATCH_NONE");
        PROBES.put("`@FieldSource`", PARAMS + "provider.FieldSource");
        PROBES.put("`Arguments.argumentSet(name, ...)`", PARAMS + "provider.Arguments#argumentSet");
        PROBES.put("Several sources of the same type on one test", PARAMS + "provider.CsvSources");
        PROBES.put("`allowZeroInvocations`", PARAMS + "ParameterizedTest#allowZeroInvocations");
        PROBES.put("`argumentCountValidation`", PARAMS + "ParameterizedTest#argumentCountValidation");
        PROBES.put("`@ParameterizedClass`", PARAMS + "ParameterizedClass");
        PROBES.put("`@ClassTemplate`", API + "ClassTemplate");
        PROBES.put("`Arguments.argumentsFrom(list)`", PARAMS + "provider.Arguments#argumentsFrom");
        PROBES.put("`dynamicTest(configuration -> ...)`", API + "DynamicTest$Configuration");
        PROBES.put("`TestWatcher`", API + "extension.TestWatcher");
        PROBES.put("`InvocationInterceptor`", API + "extension.InvocationInterceptor");
        PROBES.put("`TypeBasedParameterResolver`", API + "extension.support.TypeBasedParameterResolver");
        PROBES.put("`@ExtendWith` on fields and parameters", API + "extension.ExtendWith#FIELD");
        PROBES.put("`AssertionFailureBuilder`", API + "AssertionFailureBuilder");
        PROBES.put("`Store.computeIfAbsent`", API + "extension.ExtensionContext$Store#computeIfAbsent");
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        List<String> errors = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<String>> downloads = new ArrayList<>();
            Stream.of(VERSIONS.values(), KOTLIN_LIBRARIES, KOTLIN_COMPILER).flatMap(Collection::stream)
                    .forEach(jar -> downloads.add(() -> download(jar)));
            for (var result : pool.invokeAll(downloads)) {
                result.get();
            }
            List<Callable<String>> tasks = new ArrayList<>(features());
            tasks.addAll(examples());
            for (var result : pool.invokeAll(tasks)) {
                if (!result.get().isEmpty()) {
                    errors.add(result.get());
                }
            }
        }
        errors.forEach(System.err::println);
        System.out.printf("%d JUnit versions, %d checks, %d errors%n", VERSIONS.size(), CHECKS.get(), errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    static List<Callable<String>> features() throws IOException {
        Map<String, String> probes = new HashMap<>(PROBES);
        List<Callable<String>> tasks = new ArrayList<>();
        for (String line : Files.readAllLines(SKILLS.resolve("junit-code/references/features.md"))) {
            String[] cells = line.split("\\|");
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

    static String check(String row, String since, String probe) throws IOException {
        CHECKS.incrementAndGet();
        List<String> minors = List.copyOf(VERSIONS.keySet());
        String before = minors.get(minors.indexOf(since) - 1);
        boolean now = contains(jar(since), probe);
        boolean earlier = contains(jar(before), probe);
        return now && !earlier ? "" : "%s: expected new in %s, but %s: %s, %s: %s".formatted(row, since, before, earlier, since, now);
    }

    static boolean contains(Path jar, String probe) throws IOException {
        String[] member = probe.split("#");
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(member[0].replace('.', '/') + ".class");
            if (entry == null || member.length == 1) {
                return entry != null;
            }
            // The name as it is stored in the constant pool of a class file.
            String constant = "\u0001" + (char) (member[1].length() >> 8) + (char) (member[1].length() & 0xff) + member[1];
            return new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1).contains(constant);
        }
    }

    static List<Callable<String>> examples() throws IOException {
        Pattern block = Pattern.compile("```(java|kotlin)\\R(// junit: (\\d\\.\\d+)\\R.*?)```", Pattern.DOTALL);
        String newest = List.copyOf(VERSIONS.keySet()).getLast();
        List<Callable<String>> tasks = new ArrayList<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                Matcher matcher = block.matcher(Files.readString(file));
                while (matcher.find()) {
                    boolean kotlin = matcher.group(1).equals("kotlin");
                    String code = matcher.group(2);
                    for (String version : List.of(matcher.group(3), newest)) {
                        tasks.add(() -> run(file, code, kotlin, version));
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No examples found");
        }
        return tasks;
    }

    static String run(Path file, String code, boolean kotlin, String version) throws Exception {
        CHECKS.incrementAndGet();
        Path work = Files.createTempDirectory(CACHE, "example");
        Path source = Files.writeString(work.resolve(kotlin ? "Example.kt" : "Example.java"), code);
        Path classes = Files.createDirectory(work.resolve("classes"));
        String libraries = kotlin ? classPath(List.of(VERSIONS.get(version)), KOTLIN_LIBRARIES) : jar(version).toString();
        String problems = kotlin ? compileKotlin(source, libraries, classes) : compileJava(source, libraries, classes);
        if (!problems.isEmpty()) {
            return "%s does not compile with JUnit %s:%n%s".formatted(file, version, problems);
        }

        List<String> command = new ArrayList<>(List.of(
                System.getProperty("java.home") + "/bin/java", "-cp", libraries + File.pathSeparator + classes,
                "org.junit.platform.console.ConsoleLauncher"));
        if (version.startsWith("6") || version.length() > 3) {
            command.add("execute"); // Since 5.10
        }
        command.addAll(List.of("--scan-class-path", classes.toString(), "--details", "tree", "--disable-ansi-colors"));
        Result result = execute(command, work.resolve("log.txt"));
        boolean found = Pattern.compile("\\[ +[1-9]\\d* tests successful").matcher(result.output()).find();
        if (result.exitCode() != 0 || !found || result.output().contains("[WARNING]")) {
            return "%s fails with JUnit %s:%n%s".formatted(file, version, result.output());
        }
        return "";
    }

    /** Returns the errors, or an empty string. */
    static String compileJava(Path source, String classPath, Path classes) {
        var output = new ByteArrayOutputStream();
        int exitCode = ToolProvider.getSystemJavaCompiler().run(null, output, output, "--release", "17", "-parameters",
                "-proc:none", "-cp", classPath, "-d", classes.toString(), source.toString());
        return exitCode == 0 ? "" : output.toString();
    }

    /** Returns the errors, or an empty string. */
    static String compileKotlin(Path source, String classPath, Path classes) throws Exception {
        Result result = execute(List.of(System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp",
                        classPath(KOTLIN_COMPILER, KOTLIN_LIBRARIES), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                        "-no-reflect", "-java-parameters", "-jvm-target", "17", "-cp", classPath, "-d", classes.toString(),
                        source.toString()),
                source.resolveSibling("compiler.txt"));
        return result.exitCode() == 0 ? "" : result.output();
    }

    record Result(int exitCode, String output) {}

    static Result execute(List<String> command, Path log) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return new Result(-1, "No result after 2 minutes: " + command);
        }
        return new Result(process.exitValue(), Files.readString(log));
    }

    @SafeVarargs
    static String classPath(List<Jar>... jars) {
        return Stream.of(jars).flatMap(Collection::stream).map(jar -> jar.file().toString())
                .collect(Collectors.joining(File.pathSeparator));
    }

    static Path jar(String minor) {
        return VERSIONS.get(minor).file();
    }

    static String download(Jar jar) throws Exception {
        Path target = jar.file();
        if (!Files.exists(target)) {
            Path part = Files.createTempFile(CACHE, "download", ".part");
            try (var in = jar.uri().toURL().openStream()) {
                Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target));
        if (!HexFormat.of().formatHex(digest).equals(jar.sha256())) {
            Files.delete(target);
            throw new IllegalStateException("Wrong SHA-256 for " + target);
        }
        return "";
    }
}
