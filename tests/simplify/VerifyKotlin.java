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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Checks the Kotlin parts of the simplify-code skill. Run from the repository root with JDK 21 to 24:
 * {@code java tests/simplify/VerifyKotlin.java}
 *
 * <p>No single compiler supports all language versions, so this downloads three, and Guava, Commons Lang and Commons IO
 * for the claims. It checks the SHA-256 of each, because it runs them. Kotlin 1.9 does not run on JDK 25, and the check of
 * {@code removeFirst()} needs JDK 21.
 *
 * <ul>
 *   <li>Every row of the pattern tables in kotlin.md and of "In Kotlin" in libraries.md has a probe that compiles from its
 *       "since" version on, and not with the version before. The functions that became errors are errors from 2.1.
 *   <li>Every entry in "Behaves differently" that is not "Nothing" and has no link is run with a Turkish default locale.
 *   <li>The compiler warnings for unused code that unused.md describes, and the detekt rules and their defaults.
 * </ul>
 */
class VerifyKotlin {
    static final Path SKILL = Path.of("plugins/simplify/skills/simplify-code");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify");
    static final List<String> VERSIONS = List.of("1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "2.0", "2.1", "2.2", "2.3", "2.4", "2.5");
    static final int FOREVER = Integer.MAX_VALUE;
    static final List<String> PROBLEMS = new ArrayList<>();
    static int checks;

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

    static final Compiler KOTLIN_1_9 = new Compiler(List.of("1.4", "1.5", "1.6", "1.7", "1.8", "1.9"), List.of(
            kotlin("compiler-embeddable", "1.9.25", "e39ee0b62f0ad79fd45e84334f34aaee99c7291f591ddf68e2cdcdd09b73a472"),
            kotlin("stdlib", "1.9.25", "f9cdcdbff1f5de85380ae526977e683726c2aa42db1ed6e6e50ae89e496e95fd"),
            kotlin("script-runtime", "1.9.25", "9933edd6677b6aac46d1b5effda1adee9063fbb04c746e78b403398158abaf47"),
            REFLECT, COROUTINES, ANNOTATIONS, TROVE));
    static final Compiler KOTLIN_2_2 = new Compiler(List.of("2.0", "2.1", "2.2"), List.of(
            kotlin("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
            kotlin("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
            kotlin("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
            REFLECT, COROUTINES, ANNOTATIONS));
    static final Compiler KOTLIN_2_5 = new Compiler(List.of("2.3", "2.4", "2.5"), List.of(
            kotlin("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
            kotlin("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
            kotlin("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
            REFLECT, COROUTINES, ANNOTATIONS));
    static final List<Compiler> COMPILERS = List.of(KOTLIN_1_9, KOTLIN_2_2, KOTLIN_2_5);

    static final List<Jar> LIBRARIES = List.of(
            new Jar("com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.jar", "97b79ec3f2c0a6313a0c2df51ce1abdf8907e6531803467b81efcaaf99b35161"),
            new Jar("org/apache/commons/commons-lang3/3.22.0/commons-lang3-3.22.0.jar", "2ea88052c8662bf51874f4159467ba24b040b22dfd54d2596e11936896c76192"),
            new Jar("commons-io/commons-io/2.22.0/commons-io-2.22.0.jar", "2b9a7b1f726fb86216dbd2c8321eabe0221dbd5b1be81c18e1cb53811b104758"));

    static Jar kotlin(String artifact, String version, String sha256) {
        var name = "kotlin-" + artifact;
        return new Jar("org/jetbrains/kotlin/%s/%s/%s-%s.jar".formatted(name, version, name, version), sha256);
    }

    /** Compiles from version index {@code since} up to, not including, {@code until}. */
    record Probe(String file, String row, int since, int until, String source) {}

    static int index(String version) {
        int index = VERSIONS.indexOf(version);
        if (index < 0) throw new IllegalArgumentException("Unknown Kotlin version " + version);
        return index;
    }

    static Probe pattern(String since, String row, String source) {
        return new Probe("kotlin.md", row, index(since), FOREVER, source);
    }

    static Probe library(String since, String row, String source) {
        return new Probe("libraries.md", row, index(since), FOREVER, source);
    }

    static final List<Probe> PROBES = List.of(
            // kotlin.md: null handling and checks
            pattern("1.4", "`x?.name`", "fun f(x: String?) = x?.length"),
            pattern("1.4", "`x ?: fallback`", "fun f(x: String?) = x ?: \"d\""),
            pattern("1.4", "`require(valid) { \"...\" }`", "fun f(valid: Boolean) = require(valid) { \"x\" }"),
            pattern("1.4", "`check(ready) { \"...\" }`, `error(\"...\")`", "fun f(ready: Boolean) { check(ready) { \"x\" }; if (!ready) error(\"x\") }"),
            pattern("1.4", "`x.isNullOrEmpty()`", "fun f(x: String?) = x.isNullOrEmpty()"),
            pattern("1.4", "`x.orEmpty()`", "fun f(x: String?) = x.orEmpty()"),
            pattern("1.4", "`map[key] ?: fallback`", "fun f(m: Map<String, String?>) = m[\"k\"] ?: \"d\""),
            pattern("1.8", "`optional.getOrNull()`", "import kotlin.jvm.optionals.getOrNull\nfun f(o: java.util.Optional<String>) = o.getOrNull()"),
            // kotlin.md: collections
            pattern("1.4", "`filterNotNull()`", "fun f(l: List<String?>) = l.filterNotNull()"),
            pattern("1.4", "`mapNotNull { f(it) }`", "fun f(l: List<String>) = l.mapNotNull { it.toIntOrNull() }"),
            pattern("1.4", "`first { p(it) }`", "fun f(l: List<Int>) = l.first { it > 0 } + (l.firstOrNull { it > 0 } ?: 0)"),
            pattern("1.4", "`any { p(it) }`", "fun f(l: List<Int>) = l.any { it > 0 }"),
            pattern("1.4", "`flatMap { ... }`", "fun f(l: List<List<Int>>) = l.flatMap { it }"),
            pattern("1.4", "`sortedByDescending { it.rank }`", "fun f(l: List<Pair<String, Int>>) = l.sortedByDescending { it.second }"),
            pattern("1.4", "`associateBy { it.id }`", "fun f(l: List<Pair<String, Int>>) = l.associateBy { it.first }"),
            pattern("1.4", "`groupingBy { it.type }.eachCount()`", "fun f(l: List<Pair<String, Int>>) = l.groupingBy { it.first }.eachCount()"),
            pattern("1.4", "`listOfNotNull(a, b)`", "fun f(a: String?, b: String?) = listOfNotNull(a, b)"),
            pattern("1.5", "`firstNotNullOf { f(it) }`", "fun f(l: List<String>) = l.firstNotNullOf { it.toIntOrNull() }"),
            pattern("1.6", "`buildList { add(a) }`", "fun f(a: Int) = buildList { add(a) }"),
            pattern("1.9", "`Status.entries`", "enum class Status { A }\nval x = Status.entries"),
            pattern("1.9", "`0..<n`", "fun f(n: Int) = 0..<n"),
            pattern("1.4", "`list.removeFirst()`", "fun f(l: MutableList<Int>) = l.removeFirst() + l.removeLast()"),
            // kotlin.md: text
            pattern("1.5", "`lowercase()`, `uppercase()`", "fun f(s: String) = s.lowercase() + s.uppercase()"),
            pattern("1.5", "`c.code`", "fun f(c: Char) = c.code"),
            pattern("1.4", "`\"$a-$b\"`", "fun f(a: Int, b: Int) = \"$a-$b\""),
            pattern("2.2", "`$$\"$price\"`", "val x = $$\"$price\""),
            // kotlin.md: control flow and declarations
            pattern("1.4", "`r.use { it.read() }`", "fun f(r: java.io.Reader) = r.use { it.read() }"),
            pattern("1.9", "`data object Done : State()`", "sealed class State\ndata object Done : State()"),
            pattern("2.2", "`is Order if order.paid -> ship()`", "fun f(o: Any) = when (o) { is String if o.isEmpty() -> 1\n is String -> 2\n else -> 3 }"),
            pattern("2.3", "Remove the `else`", "enum class E { A, B }\nfun f(e: E): Int { if (e == E.A) return 1\n return when (e) { E.B -> 2 } }"),
            pattern("2.4", "`field = mutableListOf()`", "class C { val items: List<Int>\n field = mutableListOf() }"),
            pattern("1.4", "`compareBy<User>({ it.name }, { it.id })`", "class User(val name: String, val id: Int)\nval c = compareBy<User>({ it.name }, { it.id })"),
            // libraries.md: in Kotlin
            library("1.4", "`s.isNullOrBlank()`", "fun f(s: String?) = s.isNullOrBlank()"),
            library("1.4", "`s.isNullOrEmpty()`", "fun f(s: String?) = s.isNullOrEmpty()"),
            library("1.4", "`listOf(a, b)`", "fun f(a: Int, b: Int) = listOf(a, b)"),
            library("1.4", "`mutableListOf(a, b)`", "fun f(a: Int, b: Int) = mutableListOf(a, b)"),
            library("1.4", "`file.readText()`", "fun f(file: java.io.File) = file.readText()"),
            library("1.5", "`path.readText()`", "import kotlin.io.path.readText\nfun f(path: java.nio.file.Path) = path.readText()"),
            library("1.4", "`file.writeText(s)`", "fun f(file: java.io.File) = file.writeText(\"a\")"),
            library("1.4", "`dir.deleteRecursively()`", "fun f(dir: java.io.File) = dir.deleteRecursively()"));

    /** Functions that became errors. The sentence in kotlin.md names the version. */
    static final List<Probe> REMOVED = List.of(
            new Probe("kotlin.md", null, index("1.4"), index("2.1"), "fun f(s: String) = s.toLowerCase() + s.toUpperCase()"),
            new Probe("kotlin.md", null, index("1.4"), FOREVER, "fun f(s: String) = s.capitalize()"));

    /** {@code code} is the body of a function that returns the result. */
    record Claim(String file, String row, String code, String expected) {}

    static final String DECLARATIONS = """
            import java.io.File
            import kotlin.io.path.readText

            fun t(f: () -> Any?): String = try { f().toString() } catch (e: Throwable) { e.javaClass.simpleName }

            fun badFile(): File = File.createTempFile("bad", ".txt").apply { writeBytes(byteArrayOf('a'.code.toByte(), 0xC3.toByte())) }

            sealed class State
            object OldDone : State()
            data object Done : State()

            fun nested(o: Any) = when (o) { is String -> if (o.isEmpty()) "ship" else "remind"; is CharSequence -> "other"; else -> "else" }
            fun guarded(o: Any) = when (o) { is String if o.isEmpty() -> "ship"; is CharSequence -> "other"; else -> "else" }

            class Closing : AutoCloseable { override fun close() { throw IllegalStateException() } }
            """;

    static final List<Claim> CLAIMS = List.of(
            new Claim("kotlin.md", "`require(valid) { \"...\" }`",
                    "return t { require(false) } + \" \" + t { check(false) } + \" \" + t { error(\"x\") }",
                    "IllegalArgumentException IllegalStateException IllegalStateException"),
            new Claim("kotlin.md", "`map[key] ?: fallback`",
                    "val m: Map<String, String?> = mapOf(\"k\" to null)\nreturn \"${m.getOrDefault(\"k\", \"d\")} ${m[\"k\"] ?: \"d\"}\"", "null d"),
            new Claim("kotlin.md", "`first { p(it) }`",
                    "var n = 0\nlistOf(1, 2, 3).filter { n++; it > 0 }.first()\nval before = n\nn = 0\nlistOf(1, 2, 3).first { n++; it > 0 }\nreturn \"$before $n\"", "3 1"),
            new Claim("kotlin.md", "`any { p(it) }`",
                    "var n = 0\nval c = listOf(1, 2, 3).count { n++; it > 0 } > 0\nval before = n\nn = 0\nlistOf(1, 2, 3).any { n++; it > 0 }\nreturn \"$before $n\"", "3 1"),
            new Claim("kotlin.md", "`sortedByDescending { it.rank }`",
                    "val l = listOf(\"a\" to 1, \"b\" to 1, \"c\" to 2)\nreturn \"${l.sortedBy { it.second }.reversed().map { it.first }} ${l.sortedByDescending { it.second }.map { it.first }}\"",
                    "[c, b, a] [c, a, b]"),
            new Claim("kotlin.md", "`firstNotNullOf { f(it) }`",
                    "var n = 0\nlistOf(1, 2, 3).mapNotNull { n++; it }.first()\nval before = n\nn = 0\nlistOf(1, 2, 3).firstNotNullOf { n++; it }\nreturn \"$before $n\"", "3 1"),
            new Claim("kotlin.md", "`buildList { add(a) }`",
                    "return t { (buildList { add(1) } as MutableList<Int>).add(2) } + \" \" + t { (mutableListOf(1) as MutableList<Int>).add(2) }",
                    "UnsupportedOperationException true"),
            new Claim("kotlin.md", "`lowercase()`, `uppercase()`",
                    "@Suppress(\"DEPRECATION_ERROR\") val old = \"TITLE\".toLowerCase()\nreturn old + \" \" + \"TITLE\".lowercase()", "tıtle title"),
            new Claim("kotlin.md", "`\"$a-$b\"`", "return \"%.2f\".format(1.5) + \" \" + \"%s\".format(1.5) + \" \" + \"${1.5}\"", "1,50 1.5 1.5"),
            new Claim("kotlin.md", "`r.use { it.read() }`",
                    "val old = t { val r = Closing(); try { throw IllegalArgumentException() } finally { r.close() } }\n"
                            + "val now = try { Closing().use { throw IllegalArgumentException() } } catch (e: IllegalArgumentException) { \"IllegalArgumentException+\" + e.suppressed.map { it.javaClass.simpleName } }\n"
                            + "return \"$old $now\"",
                    "IllegalStateException IllegalArgumentException+[IllegalStateException]"),
            new Claim("kotlin.md", "`data object Done : State()`", "return \"${OldDone.toString().startsWith(\"OldDone@\")} $Done\"", "true Done"),
            new Claim("kotlin.md", "`is Order if order.paid -> ship()`", "return \"${nested(\"x\")} ${guarded(\"x\")}\"", "remind other"),
            new Claim("kotlin.md", "`compareBy<User>({ it.name }, { it.id })`", "return listOf(\"b\", null, \"a\").sortedWith(compareBy { it }).toString()", "[null, a, b]"),
            new Claim("libraries.md", "`s.isNullOrBlank()`",
                    "val javaBlank = String::class.java.getMethod(\"isBlank\").invoke(\"\\u00A0\")\n"
                            + "return \"${\"\\u00A0\".isNullOrBlank()} ${org.apache.commons.lang3.StringUtils.isBlank(\"\\u00A0\")} $javaBlank\"",
                    "true false false"),
            new Claim("libraries.md", "`listOf(a, b)`",
                    "val l = listOf(1, 2) as MutableList<Int>\nl[0] = 5\n"
                            + "return \"$l \" + t { (com.google.common.collect.ImmutableList.of(1, 2) as MutableList<Int>).set(0, 5) }",
                    "[5, 2] UnsupportedOperationException"),
            new Claim("libraries.md", "`file.readText()`",
                    "val bad = badFile()\nreturn (bad.readText() == org.apache.commons.io.FileUtils.readFileToString(bad, Charsets.UTF_8)).toString()", "true"),
            new Claim("libraries.md", "`path.readText()`",
                    "val bad = badFile().toPath()\nreturn \"${bad.readText() == \"a\\uFFFD\"} \" + t { java.nio.file.Files.readString(bad) }", "true MalformedInputException"),
            new Claim("libraries.md", "`file.writeText(s)`",
                    "val d = java.nio.file.Files.createTempDirectory(\"write\").toFile()\n"
                            + "return t { org.apache.commons.io.FileUtils.writeStringToFile(File(d, \"x/y.txt\"), \"a\", Charsets.UTF_8); \"ok\" } + \" \" + t { File(d, \"z/y.txt\").writeText(\"a\") }",
                    "ok FileNotFoundException"));

    static final String REMOVE_FIRST_ROW = "`list.removeFirst()`";

    public static void main(String[] args) throws Exception {
        int jdk = Runtime.version().feature();
        if (jdk < 21 || jdk > 24) {
            System.err.println("Run this with JDK 21 to 24, not " + jdk + ". Kotlin 1.9 fails on 25, and the removeFirst check needs 21.");
            System.exit(2);
        }
        Files.createDirectories(CACHE);
        var work = Files.createTempDirectory("simplify-kotlin");
        var compilers = new HashMap<Compiler, List<Path>>();
        for (var compiler : COMPILERS) {
            var jars = new ArrayList<Path>();
            for (var jar : compiler.jars()) jars.add(verified(jar));
            compilers.put(compiler, jars);
        }
        var libraries = new ArrayList<Path>();
        for (var jar : LIBRARIES) libraries.add(verified(jar));

        var rows = new HashMap<String, List<List<String>>>();
        rows.put("kotlin.md", patternRows(SKILL.resolve("references/kotlin.md"), false));
        rows.put("libraries.md", patternRows(SKILL.resolve("references/libraries.md"), true));
        var probed = new HashSet<List<String>>();
        var claimed = new HashSet<List<String>>();

        // Probes with every language version.
        var probes = new ArrayList<>(PROBES);
        probes.addAll(REMOVED);
        var sources = new TreeMap<Integer, Path>();
        for (int id = 0; id < probes.size(); id++) {
            sources.put(id, Files.writeString(work.resolve("P" + id + ".kt"), "package p" + id + "\n" + probes.get(id).source() + "\n"));
        }
        var pool = Executors.newFixedThreadPool(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
        var results = new ArrayList<Map<Integer, String>>();
        try {
            var tasks = new ArrayList<Callable<Map<Integer, String>>>();
            for (var compiler : COMPILERS) {
                for (var version : compiler.languageVersions()) {
                    tasks.add(() -> compile(compilers.get(compiler), version, sources, work.resolve("out-" + version)));
                }
            }
            for (var result : pool.invokeAll(tasks)) results.add(result.get());
        } finally {
            pool.shutdownNow();
        }
        for (int id = 0; id < probes.size(); id++) {
            var probe = probes.get(id);
            var name = probe.row() == null ? probe.source() : probe.row();
            for (int v = 0; v < VERSIONS.size(); v++) {
                var error = results.get(v).get(id);
                boolean expected = v >= probe.since() && v < probe.until();
                check(!expected || error == null, "Kotlin " + VERSIONS.get(v) + " should compile: " + name + "\n    " + error);
                check(expected || error != null, "Kotlin " + VERSIONS.get(v) + " should not compile: " + name);
            }
            if (probe.row() == null) continue;
            var row = row(rows, probe.file(), probe.row());
            if (row == null) continue;
            probed.add(row);
            check(row.get(2).equals(VERSIONS.get(probe.since())), probe.file() + " says " + row.get(2) + ", the probe " + VERSIONS.get(probe.since()) + ": " + probe.row());
        }
        var kotlinText = Files.readString(SKILL.resolve("references/kotlin.md"));
        check(kotlinText.contains("`toLowerCase()` and `toUpperCase()` are compile errors from API version 2.1")
                && kotlinText.contains("`capitalize()` is still only deprecated in 2.5"),
                "kotlin.md should say from which version toLowerCase() is an error");

        // Claims, with a Turkish default locale.
        var claimed2 = claims(compilers.get(KOTLIN_2_2), libraries, work.resolve("claims"));
        for (int id = 0; id < CLAIMS.size(); id++) {
            var claim = CLAIMS.get(id);
            var row = row(rows, claim.file(), claim.row());
            if (row != null) claimed.add(row);
            var actual = claimed2.getOrDefault(id, "no result");
            check(actual.equals(claim.expected()), claim.file() + ", " + claim.row() + ": expected " + claim.expected() + ", got " + actual);
        }

        // removeFirst() goes to the Java 21 method unless -Xjdk-release is set.
        var removeRow = row(rows, "kotlin.md", REMOVE_FIRST_ROW);
        if (removeRow != null) claimed.add(removeRow);
        var source = Files.writeString(work.resolve("Remove.kt"), "fun f(l: MutableList<Int>) = l.removeFirst()\n");
        check(!callsKotlin(compilers.get(KOTLIN_2_2), source, List.of(), work.resolve("remove-jdk")), "removeFirst() should call the Java method when built with JDK " + jdk);
        check(callsKotlin(compilers.get(KOTLIN_2_2), source, List.of("-Xjdk-release=17"), work.resolve("remove-17")), "removeFirst() should call the Kotlin function with -Xjdk-release=17");

        // Every row has a probe; every difference has a claim or a link.
        rows.forEach((file, list) -> list.forEach(row -> {
            check(probed.contains(row), "No probe for this row of " + file + ": " + row.get(1));
            var difference = row.get(3);
            check(difference.startsWith("Nothing") || claimed.contains(row) || difference.contains("](http"),
                    "No claim and no source for the difference in " + file + ": " + row.get(1));
        }));

        warnings(compilers, work);
        detekt();

        PROBLEMS.forEach(System.out::println);
        System.out.println(probes.size() + " probes, " + CLAIMS.size() + " claims, " + VERSIONS.size() + " language versions, "
                + checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    /** Compiles the claims with Kotlin 2.2 and runs them with a Turkish default locale. Returns claim index to result. */
    static Map<Integer, String> claims(List<Path> jars, List<Path> libraries, Path dir) throws Exception {
        var code = new StringBuilder(DECLARATIONS);
        for (int id = 0; id < CLAIMS.size(); id++) code.append("\nfun c").append(id).append("(): Any? {\n").append(CLAIMS.get(id).code()).append("\n}\n");
        code.append("\nfun main() {\n");
        for (int id = 0; id < CLAIMS.size(); id++) code.append("    println(\"").append(id).append("\\t\" + t { c").append(id).append("() }.replace(\"\\n\", \" \"))\n");
        code.append("}\n");
        var file = Files.writeString(Files.createDirectories(dir).resolve("Claims.kt"), code.toString());
        var classPath = new ArrayList<Path>(List.of(jars.get(1)));
        classPath.addAll(libraries);
        var out = dir.resolve("out");
        var result = run(kotlinc(jars, "2.2", classPath, out, List.of(), List.of(file)));
        if (result.exit() != 0) throw new IllegalStateException("The claims do not compile:\n" + result.output());
        classPath.add(0, out);
        var run = run(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.language=tr", "-Duser.country=TR",
                "-cp", join(classPath), "ClaimsKt"));
        var results = new TreeMap<Integer, String>();
        for (var line : run.output().split("\n")) {
            var parts = line.split("\t", 2);
            if (parts.length == 2 && parts[0].matches("\\d+")) results.put(Integer.valueOf(parts[0]), parts[1]);
        }
        return results;
    }

    /** True when the compiled class calls the Kotlin function, false when it calls the Java method. */
    static boolean callsKotlin(List<Path> jars, Path source, List<String> flags, Path out) throws Exception {
        var result = run(kotlinc(jars, "2.2", List.of(jars.get(1)), out, flags, List.of(source)));
        if (result.exit() != 0) throw new IllegalStateException("Remove.kt does not compile:\n" + result.output());
        var bytes = new String(Files.readAllBytes(out.resolve("RemoveKt.class")), StandardCharsets.ISO_8859_1);
        return bytes.contains("kotlin/collections/CollectionsKt");
    }

    /** The warnings for unused code in unused.md. */
    static void warnings(Map<Compiler, List<Path>> compilers, Path work) throws Exception {
        var source = Files.writeString(work.resolve("Unused.kt"), """
                class Unused {
                    fun f(unusedParam: Int): Int {
                        val unusedLocal = 3
                        var assignedTwice = 1
                        assignedTwice = 2
                        return 0
                    }
                }
                """);
        var k1 = run(kotlinc(compilers.get(KOTLIN_1_9), "1.9", List.of(compilers.get(KOTLIN_1_9).get(1)), work.resolve("w19"), List.of(), List.of(source))).output();
        check(k1.contains("parameter 'unusedParam' is never used") && k1.contains("variable 'unusedLocal' is never used")
                && k1.contains("is assigned but never accessed"), "Kotlin 1.9 should warn about the unused parameter and variables:\n" + k1);
        for (var version : List.of("2.0", "2.2")) {
            var k2 = run(kotlinc(compilers.get(KOTLIN_2_2), version, List.of(compilers.get(KOTLIN_2_2).get(1)), work.resolve("w" + version), List.of(), List.of(source))).output();
            check(!k2.contains("unused") && !k2.contains("never"), "Kotlin " + version + " should not warn about unused code:\n" + k2);
        }
        var k25 = run(kotlinc(compilers.get(KOTLIN_2_5), "2.5", List.of(compilers.get(KOTLIN_2_5).get(1)), work.resolve("w25"), List.of(), List.of(source))).output();
        check(!k25.contains("unused") && !k25.contains("never"), "Kotlin 2.5 should not warn about unused code:\n" + k25);
        var extra = run(kotlinc(compilers.get(KOTLIN_2_2), "2.2", List.of(compilers.get(KOTLIN_2_2).get(1)), work.resolve("wextra"), List.of("-Wextra"), List.of(source))).output();
        check(extra.contains("variable is unused") && extra.contains("assigned value is never read") && !extra.contains("unusedParam"),
                "-Wextra should warn about the variables and not the parameter:\n" + extra);
    }

    /** The detekt rules that unused.md and kotlin.md name, and whether they are on by default. */
    static void detekt() throws Exception {
        var old = config("io/gitlab/arturbosch/detekt/detekt-core/1.23.8/detekt-core-1.23.8.jar");
        var two = config("dev/detekt/detekt-core/2.0.0-alpha.8/detekt-core-2.0.0-alpha.8.jar");
        var unused = Files.readString(SKILL.resolve("references/unused.md"));
        var row23 = cell(unused, "detekt 1.23");
        for (var rule : names(row23)) check(old.containsKey(rule), "detekt 1.23 has no rule " + rule);
        check(row23.contains("`UnusedImports`, which is off by default") && "false".equals(old.get("UnusedImports")), "UnusedImports should be off by default in detekt 1.23");
        for (var rule : names(cell(unused, "detekt 2.0"))) check(two.containsKey(rule), "detekt 2.0 has no rule " + rule);
        check(!two.containsKey("UnusedPrivateMember"), "detekt 2.0 should no longer have UnusedPrivateMember");

        var kotlin = Files.readString(SKILL.resolve("references/kotlin.md"));
        var off = Pattern.compile("off by default in detekt 1.23 and 2.0: ([^\\n]*(?:\\n  [^\\n]*)*)").matcher(kotlin);
        var on = Pattern.compile("On by default: ([^\\n]*(?:\\n  [^\\n]*)*)").matcher(kotlin);
        check(off.find() && on.find(), "kotlin.md should list the detekt rules that are off and on by default");
        for (var rule : names(off.group(1))) check("false".equals(old.get(rule)) && "false".equals(two.get(rule)), "detekt rule " + rule + " should be off by default in 1.23 and 2.0");
        for (var rule : names(on.group(1))) check("true".equals(old.get(rule)) && "true".equals(two.get(rule)), "detekt rule " + rule + " should be on by default in 1.23 and 2.0");
    }

    static String cell(String text, String first) {
        var matcher = Pattern.compile("\\| " + Pattern.quote(first) + " \\|([^\\n]*)\\|").matcher(text);
        if (!matcher.find()) throw new IllegalStateException("No row " + first);
        return matcher.group(1);
    }

    static List<String> names(String text) {
        return Pattern.compile("`(\\w+)`").matcher(text).results().map(m -> m.group(1)).toList();
    }

    /** Rule name to "true" or "false", from the default configuration of detekt. */
    static Map<String, String> config(String path) throws Exception {
        String yml;
        try (var zip = new ZipFile(download(path).toFile())) {
            yml = new String(zip.getInputStream(zip.getEntry("default-detekt-config.yml")).readAllBytes(), StandardCharsets.UTF_8);
        }
        var rules = new HashMap<String, String>();
        Pattern.compile("\\n  (\\w+):\\n    active: (\\w+)").matcher(yml).results().forEach(m -> rules.put(m.group(1), m.group(2)));
        return rules;
    }

    /** Returns the first error of each probe that does not compile. */
    static Map<Integer, String> compile(List<Path> jars, String version, Map<Integer, Path> sources, Path out) throws Exception {
        var errors = new TreeMap<Integer, String>();
        var error = Pattern.compile("P(\\d+)\\.kt:\\d+:\\d+: error: (.*)");
        // One broken file can hide errors in others, so repeat with the remaining files until nothing fails.
        while (true) {
            var files = new ArrayList<Path>();
            sources.forEach((id, file) -> { if (!errors.containsKey(id)) files.add(file); });
            var result = run(kotlinc(jars, version, List.of(jars.get(1)), out, List.of(), files));
            if (result.exit() == 0) return errors;
            int before = errors.size();
            error.matcher(result.output()).results().forEach(m -> errors.putIfAbsent(Integer.valueOf(m.group(1)), m.group(2)));
            if (errors.size() == before) throw new IllegalStateException("Compiler failed for " + version + ":\n" + result.output().substring(0, Math.min(2000, result.output().length())));
        }
    }

    static List<String> kotlinc(List<Path> jars, String version, List<Path> classPath, Path out, List<String> flags, List<Path> files) {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", join(jars), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-cp", join(classPath),
                "-language-version", version, "-api-version", version, "-jvm-target", "17", "-d", out.toString()));
        command.addAll(flags);
        files.forEach(f -> command.add(f.toString()));
        return command;
    }

    record Result(int exit, String output) {}

    static Result run(List<String> command) throws Exception {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    static String join(List<Path> paths) {
        return String.join(java.io.File.pathSeparator, paths.stream().map(Path::toString).toList());
    }

    /** Rows of the tables whose header starts with Find, or of "In Kotlin" in libraries.md, as line, find, since, difference. */
    static List<List<String>> patternRows(Path file, boolean onlyInKotlin) throws IOException {
        var rows = new ArrayList<List<String>>();
        boolean section = !onlyInKotlin, inside = false;
        for (var line : Files.readAllLines(file)) {
            if (line.startsWith("## ")) section = !onlyInKotlin || line.equals("## In Kotlin");
            if (section && (line.startsWith("| Find |") || line.startsWith("| Library call |"))) {
                inside = true;
            } else if (inside && line.startsWith("|---")) {
                continue;
            } else if (inside && line.startsWith("|")) {
                var cells = Arrays.stream(line.substring(1, line.length() - 1).split("(?<!\\\\)\\|", -1)).map(String::strip).toList();
                rows.add(List.of(line, cells.get(0), cells.get(2), cells.get(3)));
            } else {
                inside = false;
            }
        }
        return rows;
    }

    static List<String> row(Map<String, List<List<String>>> rows, String file, String text) {
        var found = rows.get(file).stream().filter(r -> r.get(0).contains(text)).toList();
        check(found.size() == 1, found.size() + " rows of " + file + " contain " + text);
        return found.size() == 1 ? found.get(0) : null;
    }

    static Path verified(Jar jar) throws Exception {
        var file = download(jar.path());
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        if (!digest.equals(jar.sha256())) throw new IOException("Wrong SHA-256 for " + file + ": " + digest);
        return file;
    }

    static Path download(String path) throws Exception {
        var target = CACHE.resolve(path.replace('/', '_'));
        if (Files.exists(target)) return target;
        var part = Files.createTempFile(CACHE, "download", ".part");
        try {
            var response = HTTP.send(HttpRequest.newBuilder(URI.create(CENTRAL + path)).build(), HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + path);
            return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
