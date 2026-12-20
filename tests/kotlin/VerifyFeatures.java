import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Checks the kotlin plugin against the compiler. Run from the repository root with JDK 17 to 24:
 * {@code java tests/kotlin/VerifyFeatures.java}
 *
 * <p>No single compiler supports all language versions, so this downloads three from Maven Central (about 200 MB, kept in
 * the temp directory) and checks their SHA-256. Kotlin 1.9 does not run on JDK 25.
 *
 * <ul>
 *   <li>Every probe compiles with exactly the language versions it claims, from 1.4 to 2.5.
 *   <li>Every row in features.md has a probe, and its "since" version matches.
 *   <li>Every experimental feature fails without its flag and compiles with it.
 *   <li>Every Kotlin block in the skills that starts with {@code // kotlin: N} compiles from that version on.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/kotlin/skills");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final List<String> VERSIONS =
            List.of("1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "2.0", "2.1", "2.2", "2.3", "2.4", "2.5");
    static final int FOREVER = Integer.MAX_VALUE;

    record Jar(String path, String sha256) {}

    /** {@code jars} starts with the compiler and the standard library. */
    record Compiler(List<String> languageVersions, List<Jar> jars) {}

    static final Jar REFLECT = kotlin("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203");
    static final Jar COROUTINES = new Jar("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar",
            "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5");
    static final Jar TROVE = new Jar("org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar",
            "c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d");

    static final Jar ANNOTATIONS = new Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar",
            "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478");

    static final List<Compiler> COMPILERS = List.of(
            new Compiler(List.of("1.4", "1.5", "1.6", "1.7", "1.8", "1.9"), List.of(
                    kotlin("compiler-embeddable", "1.9.25", "e39ee0b62f0ad79fd45e84334f34aaee99c7291f591ddf68e2cdcdd09b73a472"),
                    kotlin("stdlib", "1.9.25", "f9cdcdbff1f5de85380ae526977e683726c2aa42db1ed6e6e50ae89e496e95fd"),
                    kotlin("script-runtime", "1.9.25", "9933edd6677b6aac46d1b5effda1adee9063fbb04c746e78b403398158abaf47"),
                    REFLECT, COROUTINES, ANNOTATIONS, TROVE)),
            new Compiler(List.of("2.0", "2.1", "2.2"), List.of(
                    kotlin("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
                    kotlin("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
                    kotlin("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
                    REFLECT, COROUTINES, ANNOTATIONS)),
            new Compiler(List.of("2.3", "2.4", "2.5"), List.of(
                    kotlin("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
                    kotlin("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
                    kotlin("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
                    REFLECT, COROUTINES, ANNOTATIONS)));

    static Jar kotlin(String artifact, String version, String sha256) {
        var name = "kotlin-" + artifact;
        return new Jar("org/jetbrains/kotlin/%s/%s/%s-%s.jar".formatted(name, version, name, version), sha256);
    }

    /**
     * Compiles from version index {@code since} up to, not including, {@code until}. {@code row} is text from the
     * features.md row, or null. {@code flag} is set for experimental features.
     */
    record Probe(String row, int since, int until, String flag, String source) {}

    static int index(String version) {
        int index = VERSIONS.indexOf(version);
        if (index < 0) throw new IllegalArgumentException("Unknown Kotlin version " + version);
        return index;
    }

    static Probe since(String version, String row, String source) {
        return new Probe(row, index(version), FOREVER, null, source);
    }

    static Probe experimental(String row, String flag, String source) {
        return new Probe(row, FOREVER, FOREVER, flag, source);
    }

    /** Used in the upgrade guides: compiles from {@code first} and is an error from {@code errorSince}. */
    static Probe removed(String first, String errorSince, String source) {
        return new Probe(null, index(first), index(errorSince), null, source);
    }

    static final List<Probe> PROBES = List.of(
            // Language
            since("1.4", "Trailing commas", "fun f(a: Int,) = listOf(1, 2,)\nfun interface A { fun a(): Int }\nval x = A { 1 }"),
            since("1.5", "Sealed interfaces", "sealed interface S\nclass A : S"),
            since("1.5", "value class`", "@JvmInline value class V(val s: String)"),
            since("1.5", "`@JvmRecord`", "@JvmRecord data class R(val a: Int)"),
            since("1.6", "annotation instances", "annotation class An(val a: Int)\nval x = An(1)"),
            since("1.7", "`T & Any`", "fun <T> f(t: T & Any): T & Any = t"),
            since("1.7", "inferred type arguments", "inline fun <reified K, T> f(t: T): K? = null\nval x = f<String, _>(1)"),
            since("1.8", "Generic value classes", "@JvmInline value class V<T>(val s: T)"),
            since("1.9", "`..<`", "val x = 1..<3"),
            since("1.9", "`data object`", "data object D"),
            since("1.9", "`entries` on enums", "enum class E { A }\nval x = E.entries"),
            since("2.0", "Smart casts", "interface S { fun s() }\ninterface A : S\ninterface B : S\nfun f(a: Any) { if (a is A || a is B) a.s() }"),
            since("2.0", "through a local `val`", "fun f(a: Any) { val b = a is String\n if (b) println(a.length) }"),
            since("2.2", "Guards in `when`", "fun f(a: Any) = when (a) { is String if a.isEmpty() -> 1 else -> 2 }"),
            since("2.2", "`break` and `continue`", "fun f() { for (i in 1..3) { i.let { if (it == 2) break } } }"),
            since("2.2", "`$$\"...\"`", "val x = $$\"a $b $${1 + 1}\""),
            since("2.3", "Type aliases inside", "class C { typealias A = String }"),
            since("2.3", "`return` in an expression body", "fun f(a: String?): Int = a?.length ?: return 0"),
            since("2.3", "earlier checks", "enum class E { A, B }\nfun f(e: E): Int { if (e == E.A) return 1\n return when (e) { E.B -> 2 } }"),
            since("2.4", "Context parameters", "class C\ncontext(c: C) fun f() {}"),
            since("2.4", "`@all:`", "annotation class An\nclass C(@all:An val a: Int)"),
            since("2.4", "Explicit backing fields", "class C { val a: List<Int>\n field = mutableListOf<Int>() }"),
            since("2.4", "Reified type in `catch`", "inline fun <reified E : Throwable> f() { try {} catch (e: E) {} }"),
            since("2.5", "Destructuring by name", "data class U(val id: Int, val name: String)\nfun f(user: U) { (val id, val name) = user }"),
            since("2.5", "`@IntroducedAt`", "fun f(a: Int, @IntroducedAt(\"2\") b: Int = 1) = a"),

            // Standard library
            since("1.4", "`sumOf`", "val l = listOf(1)\nval a = l.sumOf { it }\nval b = l.maxOrNull()\nval c = l.maxOf { it }\nval d = l.maxByOrNull { it }\n"
                    + "val e = l.randomOrNull()\nval f = l.runningFold(0) { a, b -> a + b }\nval g = ArrayDeque<Int>()"),
            since("1.5", "`firstNotNullOf`", "val x = listOf(1).firstNotNullOf { it }\nval y = listOf(1).firstNotNullOfOrNull { it }"),
            since("1.5", "`lowercase`", "val x = \"a\".uppercase().lowercase().replaceFirstChar { it.uppercase() }"),
            since("1.5", "`Char.code`", "val x = '1'.digitToInt() + '1'.code"),
            since("1.5", "`toBooleanStrict`", "val x = \"true\".toBooleanStrict()"),
            since("1.5", "`mod`", "val x = (-1).mod(3) + (-1).floorDiv(3)"),
            since("1.5", "`kotlin.io.path`", "import kotlin.io.path.*\nval x = (Path(\"a\") / \"b\").readText()"),
            since("1.6", "`buildList`", "val x = buildList { add(1) }\nval y = buildSet { add(1) }\nval z = buildMap { put(1, 2) }"),
            since("1.6", "`5.seconds`", "import kotlin.time.Duration\nimport kotlin.time.Duration.Companion.seconds\nval x: Duration = 5.seconds"),
            since("1.6", "`readln`", "val x = readln()\nval y = readlnOrNull()"),
            since("1.6", "`typeOf<T>()`", "import kotlin.reflect.typeOf\nval x = typeOf<Int>()\nval y = Regex(\"a\").splitToSequence(\"a\")"),
            since("1.7", "`max()`, `min()`", "val x: Int = listOf(1).max() + listOf(1).min()"),
            since("1.7", "`Regex.matchAt`", "val x = Regex(\"a\").matchAt(\"a\", 0)\nval y = DeepRecursiveFunction<Int, Int> { it }"),
            since("1.8", "`Optional.getOrNull()`", "import kotlin.jvm.optionals.*\nval x = java.util.Optional.of(1).getOrNull()\nval y = java.util.Optional.of(1).getOrElse { 2 }"),
            since("1.9", "`measureTime`", "import kotlin.time.*\nval x = measureTime {}\nval y = TimeSource.Monotonic.markNow()"),
            since("1.9", "`Path.createParentDirectories`", "import kotlin.io.path.*\nval x = Path(\"a\").createParentDirectories()"),
            since("2.0", "`enumEntries<T>()`", "import kotlin.enums.enumEntries\nenum class E { A }\nval x = enumEntries<E>()"),
            since("2.1", "`Path.walk`", "import kotlin.io.path.*\nval x = Path(\"a\").walk()"),
            since("2.2", "`Base64`", "import kotlin.io.encoding.Base64\nval x = Base64.encode(byteArrayOf())\nval y = byteArrayOf().toHexString().hexToByteArray()"),
            since("2.3", "`kotlin.time.Clock`", "import kotlin.time.*\nval x: Instant = Clock.System.now()"),
            since("2.4", "`kotlin.uuid.Uuid`", "import kotlin.uuid.Uuid\nval x = Uuid.random()\nval y = Uuid.parse(\"\")"),
            since("2.4", "`isSorted`", "val x = listOf(1).isSorted()"),
            since("2.5", "`Uuid.generateV4`", "import kotlin.uuid.Uuid\nval x = Uuid.generateV4()\nval y = Uuid.generateV7()"),

            // Experimental
            experimental("Collection literals", "-Xcollection-literals", "val x: List<Int> = [1, 2]"),
            experimental("without their prefix", "-Xcontext-sensitive-resolution", "enum class E { A, B }\nfun f(e: E) = when (e) { A -> 1\n B -> 2 }"),
            experimental("Companion blocks", "-Xcompanion-blocks-and-extensions", "class C { companion { val a = 1 } }\ncompanion fun C.b() = 1"),
            experimental("more than one property", "-Xfull-value-classes", "value class C(val a: Int, val b: Int)"),
            experimental("Own contracts", "kotlin.contracts.ExperimentalContracts",
                    "import kotlin.contracts.*\nfun f(a: Any?) { contract { returns() implies (a != null) }\n requireNotNull(a) }"),
            experimental("`kotlin.concurrent.atomics`", "kotlin.concurrent.atomics.ExperimentalAtomicApi", "import kotlin.concurrent.atomics.AtomicInt\nval x = AtomicInt(1)"),
            experimental("`allDistinct`", "kotlin.ExperimentalStdlibApi", "val x = listOf(1).allDistinct()\nval y = listOf(1).allEqual()"),
            experimental("`getOrElseIfMissing`", "kotlin.ExperimentalStdlibApi",
                    "val x = mapOf(1 to 2).getOrElseIfMissing(1) { 3 }\nval y = mutableMapOf(1 to 2).getOrPutIfMissing(1) { 3 }"),
            experimental("`Path.copyToRecursively`", "kotlin.io.path.ExperimentalPathApi",
                    "import kotlin.io.path.*\nfun f() { Path(\"a\").copyToRecursively(Path(\"b\"), followLinks = false, overwrite = false)\n Path(\"a\").deleteRecursively() }"),

            // Used in features.md and the upgrade guides
            removed("1.4", "1.5", "val x = 1.0.toByte()"),
            new Probe("Missing `when` branch", index("1.4"), index("1.7"), null,
                    "sealed class S { object A : S()\n object B : S() }\nfun f(s: S) { when (s) { S.A -> {} } }"),
            removed("1.4", "1.7", "fun f(s: String) { val x: Int = s?.length }"),
            removed("1.4", "1.8", "class C { @Synchronized suspend fun f() {} }"),
            removed("1.4", "1.8", "fun f(a: Int?) { a ?: if (true) println() }"),
            removed("1.4", "1.9", "enum class E { A }\nval x = E.A.declaringClass"),
            removed("1.4", "2.0", "open class C { open val a: Int\n init { a = 1 } }"),
            removed("1.4", "2.1", "val x = \"A\".toLowerCase()"),
            removed("1.4", "2.1", "val x = StringBuilder().appendln(\"a\")"),
            removed("1.4", "2.3", "val x = createTempFile()"),
            removed("1.4", "2.3", "val x = (97 as Number).toChar()"),
            removed("1.4", "2.3", "val x = \"abc\".subSequence(start = 0, end = 1)"),
            removed("2.0", "2.4", "fun f(a: String) = a is Int"),
            removed("1.4", "2.5", "val x = StringBuilder().append(obj = \"a\")"));

    static Path download(Jar jar, Path cache) throws Exception {
        var file = cache.resolve(jar.path().substring(jar.path().lastIndexOf('/') + 1));
        if (!Files.exists(file)) {
            var part = Files.createTempFile(cache, "download", ".part");
            try (var in = URI.create(CENTRAL + jar.path()).toURL().openStream()) {
                Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
        }
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        if (!digest.equals(jar.sha256())) throw new IOException("Wrong SHA-256 for " + file + ": " + digest);
        return file;
    }

    /** Returns the first error of each probe that does not compile. */
    static Map<Integer, String> compile(List<Path> jars, String version, List<String> flags, Map<Integer, Path> sources, Path out)
            throws Exception {
        var errors = new TreeMap<Integer, String>();
        var error = Pattern.compile("P(\\d+)\\.kt:\\d+:\\d+: error: (.*)");
        // One broken file can hide errors in others, so repeat with the remaining files until nothing fails.
        while (true) {
            var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", String.join(java.io.File.pathSeparator, jars.stream().map(Path::toString).toList()),
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-cp", jars.get(1).toString(),
                    "-language-version", version, "-api-version", version, "-jvm-target", "17", "-d", out.toString()));
            command.addAll(flags);
            sources.forEach((id, file) -> { if (!errors.containsKey(id)) command.add(file.toString()); });
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var output = new String(process.getInputStream().readAllBytes());
            if (process.waitFor() == 0) return errors;
            int before = errors.size();
            error.matcher(output).results().forEach(m -> errors.putIfAbsent(Integer.valueOf(m.group(1)), m.group(2)));
            if (errors.size() == before) throw new IllegalStateException("Compiler failed for " + version + ":\n" + output.substring(0, Math.min(2000, output.length())));
        }
    }

    static Path write(Path dir, int id, String source) throws IOException {
        return Files.writeString(dir.resolve("P" + id + ".kt"), "package p" + id + "\n" + source + "\n");
    }

    public static void main(String[] args) throws Exception {
        int jdk = Runtime.version().feature();
        if (jdk < 17 || jdk > 24) {
            System.err.println("Run this with JDK 17 to 24, not " + jdk + ". Kotlin 2.5 needs 17 or newer, Kotlin 1.9 fails on 25.");
            System.exit(2);
        }
        var probes = new ArrayList<>(PROBES);
        var names = new HashMap<Integer, String>();
        var block = Pattern.compile("```kotlin\\n(// kotlin: (\\S+)\\n.*?)```", Pattern.DOTALL);
        int blocks = 0;
        try (Stream<Path> files = Files.walk(SKILLS)) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                for (var match : block.matcher(Files.readString(file)).results().toList()) {
                    names.put(probes.size(), SKILLS.relativize(file) + ", block " + ++blocks);
                    probes.add(since(match.group(2), null, match.group(1)));
                }
            }
        }

        var cache = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "verify-kotlin-features"));
        var work = Files.createTempDirectory("kotlin-probes");
        var sources = new TreeMap<Integer, Path>();
        for (int id = 0; id < probes.size(); id++) sources.put(id, write(work, id, probes.get(id).source()));

        var problems = new ArrayList<String>();
        var pool = Executors.newFixedThreadPool(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
        try {
            var tasks = new ArrayList<Callable<Map<Integer, String>>>();
            List<Path> newest = List.of();
            for (var compiler : COMPILERS) {
                var jars = new ArrayList<Path>();
                for (var jar : compiler.jars()) jars.add(download(jar, cache));
                for (var version : compiler.languageVersions()) {
                    tasks.add(() -> compile(jars, version, List.of(), sources, work.resolve("out-" + version)));
                }
                newest = jars;
            }
            var flags = probes.stream().map(Probe::flag).filter(f -> f != null).distinct()
                    .map(f -> f.startsWith("-X") ? f : "-opt-in=" + f).toList();
            var experimental = new TreeMap<>(sources);
            experimental.keySet().removeIf(id -> probes.get(id).flag() == null);
            var jars = newest;
            var last = VERSIONS.get(VERSIONS.size() - 1);
            tasks.add(() -> compile(jars, last, flags, experimental, work.resolve("out-experimental")));

            var results = new ArrayList<Map<Integer, String>>();
            for (var result : pool.invokeAll(tasks)) results.add(result.get());
            for (int id = 0; id < probes.size(); id++) {
                var probe = probes.get(id);
                var name = names.getOrDefault(id, probe.source().replace('\n', ' '));
                for (int v = 0; v < VERSIONS.size(); v++) {
                    var error = results.get(v).get(id);
                    boolean expected = v >= probe.since() && v < probe.until();
                    if (expected && error != null) problems.add("Kotlin " + VERSIONS.get(v) + " should compile: " + name + "\n    " + error);
                    // A block may compile with older versions too; its marker is only a promise for newer ones.
                    if (!expected && error == null && !names.containsKey(id)) problems.add("Kotlin " + VERSIONS.get(v) + " should not compile: " + name);
                }
                var error = results.get(VERSIONS.size()).get(id);
                if (error != null) problems.add("Should compile with its flag: " + name + "\n    " + error);
            }
        } finally {
            pool.shutdownNow();
        }

        var rows = Files.readAllLines(SKILLS.resolve("kotlin-code/references/features.md")).stream()
                .filter(line -> line.startsWith("| ") && !line.contains("|---")).toList();
        var covered = new ArrayList<String>();
        for (var probe : PROBES) {
            if (probe.row() == null) continue;
            var found = rows.stream().filter(line -> line.split(" \\| ")[0].contains(probe.row())).toList();
            // The probe for "missing branch is an error" compiles until that version, all others from it.
            int version = probe.until() == FOREVER ? probe.since() : probe.until();
            var cell = probe.flag() == null ? VERSIONS.get(version) : "`" + probe.flag() + "`";
            if (found.size() != 1) problems.add(found.size() + " rows in features.md contain: " + probe.row());
            else if (!found.get(0).split(" \\| ")[1].replace(" |", "").equals(cell)) problems.add("features.md should say " + cell + ": " + found.get(0));
            covered.addAll(found);
        }
        rows.stream().filter(line -> !covered.contains(line) && !line.matches("\\| (Feature|API) \\|.*"))
                .forEach(line -> problems.add("No probe for this row: " + line));

        problems.forEach(System.out::println);
        System.out.println(probes.size() + " probes (" + blocks + " from the skills), " + VERSIONS.size() + " language versions, "
                + problems.size() + " errors");
        System.exit(problems.isEmpty() ? 0 : 1);
    }
}
