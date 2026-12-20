import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Checks the java plugin against the compiler. Run from the repository root with JDK 25 or newer:
 * {@code java tests/java/VerifyFeatures.java}
 *
 * <ul>
 *   <li>Every probe compiles on exactly the releases it claims, from 8 up to the running JDK.
 *   <li>Every "since" version matches the row in features.md.
 *   <li>Every Java block in the skills that starts with {@code // release: N} compiles with that release.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/java/skills");
    static final int NEWEST = Runtime.version().feature();
    static final int STILL_THERE = Integer.MAX_VALUE;

    /** Works from {@code since} to {@code until}. {@code row} is text from the features.md row, or null. */
    record Probe(String row, int since, int until, String source) {}

    static Probe code(String row, int since, String statements) {
        return new Probe(row, since, STILL_THERE, "class T { void m() throws Throwable { " + statements + " } }");
    }

    static Probe member(String row, int since, String members) {
        return new Probe(row, since, STILL_THERE, "class T { " + members + " }");
    }

    static Probe file(String row, int since, String source) {
        return new Probe(row, since, STILL_THERE, source);
    }

    static Probe removed(int lastRelease, String statements) {
        return new Probe(null, 8, lastRelease, code(null, 8, statements).source());
    }

    static final List<Probe> PROBES = List.of(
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
            code("Patterns in `switch`", 21,
                    "Object o = \"\"; String r = switch (o) { case null -> \"\"; case String s when s.isEmpty() -> s; default -> \"\"; };"),
            member("Record patterns", 21, "record P(int a) {} int q(Object o) { return o instanceof P(int a) ? a : 0; }"),
            code("Unnamed variables", 22, "int _ = 1; int _ = 2;"),
            member("Statements before `super", 25,
                    "static class B { B(int a) {} } static class C extends B { C(int a) { if (a < 0) throw new IllegalArgumentException(); super(a); } }"),
            file("import module", 25, "import module java.base; class T {}"),
            file("Compact source files", 25, "void main() { IO.println(\"x\"); }"),

            // Collections, streams and Optional
            code("`List.of`", 9, "java.util.List.of(1); java.util.Set.of(1); java.util.Map.of(); java.util.Map.ofEntries();"),
            code("Stream.takeWhile", 9, "java.util.stream.Stream.of(1).takeWhile(i -> true).dropWhile(i -> true);"),
            code("`ofNullable`", 9, "java.util.stream.Stream.ofNullable(null); java.util.stream.Stream.iterate(1, i -> i < 3, i -> i + 1);"),
            code("ifPresentOrElse", 9,
                    "java.util.Optional<String> o = null; o.ifPresentOrElse(x -> {}, () -> {}); o.or(() -> o); o.stream();"),
            code("requireNonNullElse", 9, "java.util.Objects.requireNonNullElse(1, 2);"),
            code("List.copyOf", 10, "java.util.List.copyOf(new java.util.ArrayList<String>());"),
            code("toUnmodifiableList", 10, "java.util.stream.Collectors.toUnmodifiableList();"),
            code("`Optional.orElseThrow()`", 10, "java.util.Optional.of(1).orElseThrow();"),
            code("Optional.isEmpty", 11, "java.util.Optional.empty().isEmpty();"),
            code("Predicate.not", 11, "java.util.function.Predicate.not(x -> true);"),
            code("toArray(String[]::new)", 11, "new java.util.ArrayList<String>().toArray(String[]::new);"),
            code("Collectors.teeing", 12,
                    "java.util.stream.Collectors.teeing(java.util.stream.Collectors.counting(), java.util.stream.Collectors.counting(), (a, b) -> a);"),
            code("Stream.toList", 16, "java.util.stream.Stream.of(1).toList();"),
            code("Stream.mapMulti", 16, "java.util.stream.Stream.of(1).mapMulti((a, b) -> {});"),
            code("Map.Entry.copyOf", 17, "java.util.Map.Entry.copyOf(null);"),
            code("HashMap.newHashMap", 19, "java.util.HashMap.newHashMap(3);"),
            code("`getFirst`", 21,
                    "java.util.List<String> l = null; l.getFirst(); l.getLast(); l.reversed(); new java.util.LinkedHashSet<String>().reversed();"),
            code("Stream.gather", 24, "java.util.stream.Stream.of(1).gather(java.util.stream.Gatherers.windowFixed(2));"),
            code("Comparator.min", 26, "java.util.Comparator.<Integer>naturalOrder().min(1, 2);"),

            // Text, numbers and time
            code("String.isBlank", 11, "\"\".isBlank(); \"\".strip(); \"\".lines(); \"\".repeat(1);"),
            code("String.indent", 12, "\"\".indent(1); \"\".transform(x -> x); java.text.NumberFormat.getCompactNumberInstance();"),
            code("String.formatted", 15, "\"\".formatted(); \"\".stripIndent();"),
            code("`HexFormat`", 17,
                    "java.util.HexFormat.of(); java.time.InstantSource.system(); java.util.random.RandomGenerator.getDefault();"),
            code("Math.ceilDiv", 18, "Math.ceilDiv(1, 2);"),
            code("Locale.of", 19, "java.util.Locale.of(\"de\");"),
            code("Math.clamp", 21, "Math.clamp(1L, 1, 2); new StringBuilder().repeat(\"a\", 2);"),
            code("splitWithDelimiters", 21, "\"\".splitWithDelimiters(\",\", 0); \"\".indexOf(1, 2, 3);"),
            code("`ListFormat`", 22, "java.text.ListFormat.getInstance();"),
            code("Instant.until", 23, "java.time.Instant.now().until(java.time.Instant.now());"),
            code("UUID.ofEpochMillis", 26, "java.util.UUID.ofEpochMillis(1L);"),

            // Files, network and processes
            code("readAllBytes`, `transferTo", 9, "java.io.InputStream i = null; i.readAllBytes(); i.transferTo(null);"),
            code("`ProcessHandle`", 9,
                    "ProcessHandle.current(); StackWalker.getInstance(); java.lang.ref.Cleaner.create(); java.lang.invoke.VarHandle v = null; java.io.ObjectInputFilter f = null;"),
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
            code("orTimeout", 9,
                    "new java.util.concurrent.CompletableFuture<String>().orTimeout(1, java.util.concurrent.TimeUnit.SECONDS).completeOnTimeout(\"\", 1, java.util.concurrent.TimeUnit.SECONDS);"),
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
            removed(25, "java.applet.Applet a = null;"));

    static boolean compiles(String source, int release, Path out) {
        var name = Pattern.compile("^(?:public )?(?:final |sealed |non-sealed |abstract )*(?:class|record|interface) (\\w+)", Pattern.MULTILINE)
                .matcher(source);
        var unit = new SimpleJavaFileObject(URI.create("string:///" + (name.find() ? name.group(1) : "T") + ".java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        var options = List.of("--release", "" + release, "-proc:none", "-nowarn", "-d", out.toString());
        return ToolProvider.getSystemJavaCompiler()
                .getTask(new StringWriter(), null, diagnostic -> {}, options, null, List.of(unit))
                .call();
    }

    static void checkTable(Probe probe, List<String> rows, ConcurrentLinkedQueue<String> errors) {
        var matches = rows.stream().filter(row -> row.contains(probe.row())).toList();
        if (matches.size() != 1) {
            errors.add("features.md: expected one row with '" + probe.row() + "', found " + matches.size());
        } else if (!matches.getFirst().split("\\|")[2].strip().equals("" + probe.since())) {
            errors.add("features.md: wrong version, the compiler says " + probe.since() + ": " + matches.getFirst());
        }
    }

    public static void main(String[] args) throws Exception {
        if (NEWEST < 25) {
            System.err.println("JDK 25 or newer is required, this is " + NEWEST);
            System.exit(2);
        }
        var errors = new ConcurrentLinkedQueue<String>();
        var count = new AtomicInteger();
        var checks = new ArrayList<Runnable>();
        var root = Files.createTempDirectory("verify-java");

        var rows = Files.readAllLines(SKILLS.resolve("java-code/references/features.md")).stream()
                .filter(line -> line.matches("\\|.*\\| \\d+ \\|.*"))
                .toList();
        for (var probe : PROBES) {
            if (probe.row() != null) {
                checkTable(probe, rows, errors);
            }
            IntStream.rangeClosed(8, NEWEST).forEach(release -> checks.add(() -> {
                // String.formatted was a preview API in 13 and 14, but javac 25 accepts it for 13.
                if (release == 13 && "String.formatted".equals(probe.row())) {
                    return;
                }
                boolean expected = release >= probe.since() && release <= probe.until();
                if (compiles(probe.source(), release, newDirectory(root)) != expected) {
                    errors.add("Java " + release + ": expected " + (expected ? "to compile" : "an error") + ": " + probe.source());
                }
                count.incrementAndGet();
            }));
        }

        var block = Pattern.compile("```java\\n// release: (\\d+)\\n(.*?)```", Pattern.DOTALL);
        try (Stream<Path> files = Files.walk(SKILLS)) {
            for (var file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                block.matcher(Files.readString(file)).results().forEach(match -> checks.add(() -> {
                    if (!compiles(match.group(2), Integer.parseInt(match.group(1)), newDirectory(root))) {
                        errors.add(file + ": example does not compile with release " + match.group(1));
                    }
                    count.incrementAndGet();
                }));
            }
        }

        checks.parallelStream().forEach(Runnable::run);
        try (Stream<Path> files = Files.walk(root)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
        errors.stream().sorted().forEach(System.err::println);
        System.out.println(count + " compilations, " + errors.size() + " errors");
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    static Path newDirectory(Path root) {
        try {
            return Files.createTempDirectory(root, "c");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
