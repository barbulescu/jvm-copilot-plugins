#!/usr/bin/env kotlin
/*
 * Checks the java plugin against the compiler. Run from the repository root with JDK 25 or newer:
 * kotlin tests/java/VerifyFeatures.main.kts
 *
 * - Every probe compiles on exactly the releases it claims, from 8 up to the running JDK.
 * - Every "since" version matches the row in features.md.
 * - Every Java block in the skills that starts with "// release: N" compiles with that release.
 */

import java.io.StringWriter
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/java/skills")
val newest = Runtime.version().feature()
val stillThere = Int.MAX_VALUE

/** Works from [since] to [until]. [row] is text from the features.md row, or null. */
data class Probe(val row: String?, val since: Int, val until: Int, val source: String)

fun code(row: String?, since: Int, statements: String) = Probe(row, since, stillThere, "class T { void m() throws Throwable { $statements } }")

fun member(row: String, since: Int, members: String) = Probe(row, since, stillThere, "class T { $members }")

fun file(row: String, since: Int, source: String) = Probe(row, since, stillThere, source)

fun removed(lastRelease: Int, statements: String) = Probe(null, 8, lastRelease, code(null, 8, statements).source)

val probes = listOf(
    // Language
    code("Lambdas", 8, "Runnable r = () -> {};"),
    member("Private interface methods", 9, "interface I { private void p() {} }"),
    code("effectively final variable", 9, "java.io.StringReader r = new java.io.StringReader(\"\"); try (r) {}"),
    code("`<>` with anonymous", 9, "java.util.List<String> l = new java.util.ArrayList<>() {};"),
    code("`var` for local", 10, "var x = 1;"),
    code("`var` for lambda", 11, "java.util.function.IntUnaryOperator f = (var a) -> a;"),
    code("`switch` expressions", 14, "int k = 1; int y = switch (k) { case 1 -> 2; default -> { yield 3; } };"),
    code("Text blocks", 15, "String s = \"\"\"\n  a\n  \"\"\";"),
    code("Records |", 16, "record R(int a) {}"),
    code("`instanceof` with a pattern", 16, "Object o = \"\"; if (o instanceof String s) s.length();"),
    member("Static members in inner", 16, "class In { static int z; }"),
    member("Sealed classes", 17, "sealed interface S permits A {} static final class A implements S {}"),
    code(
        "Patterns in `switch`", 21,
        "Object o = \"\"; String r = switch (o) { case null -> \"\"; case String s when s.isEmpty() -> s; default -> \"\"; };",
    ),
    member("Record patterns", 21, "record P(int a) {} int q(Object o) { return o instanceof P(int a) ? a : 0; }"),
    code("Unnamed variables", 22, "int _ = 1; int _ = 2;"),
    member(
        "Statements before `super", 25,
        "static class B { B(int a) {} } static class C extends B { C(int a) { if (a < 0) throw new IllegalArgumentException(); super(a); } }",
    ),
    file("import module", 25, "import module java.base; class T {}"),
    file("Compact source files", 25, "void main() { IO.println(\"x\"); }"),

    // Collections, streams and Optional
    code("`List.of`", 9, "java.util.List.of(1); java.util.Set.of(1); java.util.Map.of(); java.util.Map.ofEntries();"),
    code("Stream.takeWhile", 9, "java.util.stream.Stream.of(1).takeWhile(i -> true).dropWhile(i -> true);"),
    code("`ofNullable`", 9, "java.util.stream.Stream.ofNullable(null); java.util.stream.Stream.iterate(1, i -> i < 3, i -> i + 1);"),
    code("ifPresentOrElse", 9, "java.util.Optional<String> o = null; o.ifPresentOrElse(x -> {}, () -> {}); o.or(() -> o); o.stream();"),
    code("requireNonNullElse", 9, "java.util.Objects.requireNonNullElse(1, 2);"),
    code("List.copyOf", 10, "java.util.List.copyOf(new java.util.ArrayList<String>());"),
    code("toUnmodifiableList", 10, "java.util.stream.Collectors.toUnmodifiableList();"),
    code("`Optional.orElseThrow()`", 10, "java.util.Optional.of(1).orElseThrow();"),
    code("Optional.isEmpty", 11, "java.util.Optional.empty().isEmpty();"),
    code("Predicate.not", 11, "java.util.function.Predicate.not(x -> true);"),
    code("toArray(String[]::new)", 11, "new java.util.ArrayList<String>().toArray(String[]::new);"),
    code(
        "Collectors.teeing", 12,
        "java.util.stream.Collectors.teeing(java.util.stream.Collectors.counting(), java.util.stream.Collectors.counting(), (a, b) -> a);",
    ),
    code("Stream.toList", 16, "java.util.stream.Stream.of(1).toList();"),
    code("Stream.mapMulti", 16, "java.util.stream.Stream.of(1).mapMulti((a, b) -> {});"),
    code("Map.Entry.copyOf", 17, "java.util.Map.Entry.copyOf(null);"),
    code("HashMap.newHashMap", 19, "java.util.HashMap.newHashMap(3);"),
    code(
        "`getFirst`", 21,
        "java.util.List<String> l = null; l.getFirst(); l.getLast(); l.reversed(); new java.util.LinkedHashSet<String>().reversed();",
    ),
    code("Stream.gather", 24, "java.util.stream.Stream.of(1).gather(java.util.stream.Gatherers.windowFixed(2));"),
    code("Comparator.min", 26, "java.util.Comparator.<Integer>naturalOrder().min(1, 2);"),

    // Text, numbers and time
    code("String.isBlank", 11, "\"\".isBlank(); \"\".strip(); \"\".lines(); \"\".repeat(1);"),
    code("String.indent", 12, "\"\".indent(1); \"\".transform(x -> x); java.text.NumberFormat.getCompactNumberInstance();"),
    code("String.formatted", 15, "\"\".formatted(); \"\".stripIndent();"),
    code("`HexFormat`", 17, "java.util.HexFormat.of(); java.time.InstantSource.system(); java.util.random.RandomGenerator.getDefault();"),
    code("Math.ceilDiv", 18, "Math.ceilDiv(1, 2);"),
    code("Locale.of", 19, "java.util.Locale.of(\"de\");"),
    code("Math.clamp", 21, "Math.clamp(1L, 1, 2); new StringBuilder().repeat(\"a\", 2);"),
    code("splitWithDelimiters", 21, "\"\".splitWithDelimiters(\",\", 0); \"\".indexOf(1, 2, 3);"),
    code("`ListFormat`", 22, "java.text.ListFormat.getInstance();"),
    code("Instant.until", 23, "java.time.Instant.now().until(java.time.Instant.now());"),
    code("UUID.ofEpochMillis", 26, "java.util.UUID.ofEpochMillis(1L);"),

    // Files, network and processes
    code("readAllBytes`, `transferTo", 9, "java.io.InputStream i = null; i.readAllBytes(); i.transferTo(null);"),
    code(
        "`ProcessHandle`", 9,
        "ProcessHandle.current(); StackWalker.getInstance(); java.lang.ref.Cleaner.create(); java.lang.invoke.VarHandle v = null; java.io.ObjectInputFilter f = null;",
    ),
    code("Files.readString", 11, "java.nio.file.Files.readString(null); java.nio.file.Files.writeString(null, \"\"); java.nio.file.Path.of(\"a\");"),
    code("java.net.http.HttpClient", 11, "java.net.http.HttpClient.newHttpClient();"),
    code("Files.mismatch", 12, "java.nio.file.Files.mismatch(null, null);"),
    code("URL.of", 20, "java.net.URL.of(null, null);"),
    code("HttpClient.close()", 21, "java.net.http.HttpClient h = null; h.close();"),
    code("Foreign function", 22, "java.lang.foreign.Arena.ofConfined();"),
    code("Reader.of", 24, "java.io.Reader.of(\"\"); java.lang.classfile.ClassFile.of();"),
    code("Process.waitFor(Duration)", 24, "Process p = null; p.waitFor(java.time.Duration.ZERO);"),
    code("Process.close()", 26, "Process p = null; p.close();"),

    // Concurrency
    code(
        "orTimeout", 9,
        "new java.util.concurrent.CompletableFuture<String>().orTimeout(1, java.util.concurrent.TimeUnit.SECONDS).completeOnTimeout(\"\", 1, java.util.concurrent.TimeUnit.SECONDS);",
    ),
    code("ExecutorService.close()", 19, "try (java.util.concurrent.ExecutorService e = null) {}"),
    code("Future.resultNow", 19, "java.util.concurrent.Future<String> f = null; f.resultNow();"),
    code("Virtual threads |", 21, "java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor(); Thread.ofVirtual();"),
    code("`ScopedValue`", 25, "ScopedValue.newInstance();"),
    code("`StructuredTaskScope` |", 28, "java.util.concurrent.StructuredTaskScope.open();"),

    // Used in the upgrade guides
    code(null, 18, "javax.security.auth.Subject.current();"),
    removed(8, "javax.xml.bind.JAXBContext c = null;"),
    removed(8, "javax.annotation.PostConstruct c = null;"),
    removed(8, "javax.jws.WebService c = null;"),
    removed(8, "int _ = 1; int z = _ + 1;"),
    removed(13, "java.util.jar.Pack200.newPacker();"),
    removed(13, "java.security.acl.Acl a = null;"),
    removed(14, "jdk.nashorn.api.scripting.NashornScriptEngine n = null;"),
    removed(16, "java.rmi.activation.Activator a = null;"),
    removed(22, "Thread.currentThread().suspend();"),
    removed(25, "Thread.currentThread().stop();"),
    removed(25, "java.applet.Applet a = null;"),
)

val typeName = Regex("""^(?:public )?(?:final |sealed |non-sealed |abstract )*(?:class|record|interface) (\w+)""", RegexOption.MULTILINE)

fun compiles(source: String, release: Int, out: Path): Boolean {
    val name = typeName.find(source)?.groupValues?.get(1) ?: "T"
    val unit = object : SimpleJavaFileObject(URI.create("string:///$name.java"), JavaFileObject.Kind.SOURCE) {
        override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = source
    }
    val options = listOf("--release", "$release", "-proc:none", "-nowarn", "-d", out.toString())
    return ToolProvider.getSystemJavaCompiler().getTask(StringWriter(), null, { }, options, null, listOf(unit)).call()
}

fun checkTable(probe: Probe, rows: List<String>, errors: MutableCollection<String>) {
    val matches = rows.filter { probe.row!! in it }
    if (matches.size != 1) {
        errors += "features.md: expected one row with '${probe.row}', found ${matches.size}"
    } else if (matches.first().split("|")[2].trim() != "${probe.since}") {
        errors += "features.md: wrong version, the compiler says ${probe.since}: ${matches.first()}"
    }
}

if (newest < 25) {
    System.err.println("JDK 25 or newer is required, this is $newest")
    exitProcess(2)
}
val errors = ConcurrentLinkedQueue<String>()
val count = AtomicInteger()
val checks = mutableListOf<() -> Unit>()
val root: Path = Files.createTempDirectory("verify-java")

val rows = skills.resolve("java-code/references/features.md").readLines().filter { it.matches(Regex("""\|.*\| \d+ \|.*""")) }
for (probe in probes) {
    if (probe.row != null) checkTable(probe, rows, errors)
    for (release in 8..newest) {
        checks += check@{
            // String.formatted was a preview API in 13 and 14, but javac 25 accepts it for 13.
            if (release == 13 && probe.row == "String.formatted") return@check
            val expected = release >= probe.since && release <= probe.until
            if (compiles(probe.source, release, Files.createTempDirectory(root, "c")) != expected) {
                errors += "Java $release: expected ${if (expected) "to compile" else "an error"}: ${probe.source}"
            }
            count.incrementAndGet()
        }
    }
}

val block = Regex("```java\\n// release: (\\d+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
Files.walk(skills).use { files ->
    for (file in files.filter { it.toString().endsWith(".md") }.toList()) {
        for (match in block.findAll(file.readText())) {
            checks += {
                if (!compiles(match.groupValues[2], match.groupValues[1].toInt(), Files.createTempDirectory(root, "c"))) {
                    errors += "$file: example does not compile with release ${match.groupValues[1]}"
                }
                count.incrementAndGet()
            }
        }
    }
}

checks.parallelStream().forEach { it() }
root.toFile().deleteRecursively()
errors.sorted().forEach(System.err::println)
println("$count compilations, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
