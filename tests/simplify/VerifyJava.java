import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * Checks the Java parts of the simplify-code skill. Run from the repository root with JDK 25 or newer:
 * {@code java tests/simplify/VerifyJava.java}
 *
 * <p>It downloads Guava, Commons Lang, Commons IO and SLF4J and checks their SHA-256, because it runs them. Tool JARs
 * (OpenRewrite, PMD, Error Prone) are only read.
 *
 * <ul>
 *   <li>Every row of the pattern tables in java.md and libraries.md has a probe. The probe compiles with {@code --release}
 *       of its "since" version, and not with the version before.
 *   <li>Every entry in "Behaves differently" that is not "Nothing" and has no link is run, and gives the stated result.
 *   <li>Every Java block that starts with {@code // java: N} compiles with that release and the newest.
 *   <li>The OpenRewrite recipes and options, PMD rules, Error Prone checks and their JDK versions that the skill names.
 * </ul>
 */
class VerifyJava {
    static final Path SKILL = Path.of("plugins/simplify/skills/simplify-code");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify");
    static final List<String> PROBLEMS = new ArrayList<>();
    static int checks;

    record Jar(String name, String version, String path, String sha256) {}

    static final List<Jar> LIBRARIES = List.of(
            new Jar("Guava", "33.8.0", "com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.jar",
                    "97b79ec3f2c0a6313a0c2df51ce1abdf8907e6531803467b81efcaaf99b35161"),
            new Jar("Commons Lang", "3.22.0", "org/apache/commons/commons-lang3/3.22.0/commons-lang3-3.22.0.jar",
                    "2ea88052c8662bf51874f4159467ba24b040b22dfd54d2596e11936896c76192"),
            new Jar("Commons IO", "2.22.0", "commons-io/commons-io/2.22.0/commons-io-2.22.0.jar",
                    "2b9a7b1f726fb86216dbd2c8321eabe0221dbd5b1be81c18e1cb53811b104758"),
            new Jar("SLF4J", "2.0.17", "org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar",
                    "7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832"));

    /** {@code code} is the body of a class. It must compile from {@code since} on. */
    record Probe(String file, String row, int since, String code) {}

    static Probe java(String row, int since, String code) {
        return new Probe("java.md", row, since, code);
    }

    static Probe library(String row, int since, String code) {
        return new Probe("libraries.md", row, since, code);
    }

    static final List<Probe> PROBES = List.of(
            // java.md: conditions and types
            java("`return c;`", 8, "boolean f(boolean c) { return c; }"),
            java("`Objects.requireNonNull(x, \"x\");`", 8, "void f(Object x) { Objects.requireNonNull(x, \"x\"); }"),
            java("`Objects.equals(a, b)`", 8, "boolean f(Object a, Object b) { return Objects.equals(a, b); }"),
            java("`Objects.requireNonNullElse(x, fallback)`", 9, "Object f(Object x, Object d) { return Objects.requireNonNullElse(x, d); }"),
            java("`o instanceof Order order && order.isOpen()`", 16, "boolean f(Object o) { return o instanceof String s && s.isEmpty(); }"),
            java("A `switch` expression", 14, "enum E { A, B } String f(E e) { return switch (e) { case A -> \"a\"; case B -> \"b\"; }; }"),
            java("`switch (o) { case A a", 21, "String f(Object o) { return switch (o) { case String s -> s; case Integer i -> \"i\"; default -> \"d\"; }; }"),
            java("| `record` |", 16, "record R(int a) {}"),
            // java.md: collections
            java("| `List.of(a, b)` |", 9, "List<String> f() { return List.of(\"a\", \"b\"); }"),
            java("`Map.of(k1, v1, k2, v2)`", 9, "Map<String, Integer> f() { return Map.of(\"a\", 1, \"b\", 2); } Map<String, Integer> g() { return Map.ofEntries(Map.entry(\"a\", 1)); }"),
            java("`List.copyOf(list)`", 10, "List<String> f(List<String> l) { return List.copyOf(l); }"),
            java("| `toList()` |", 16, "List<Integer> f() { return Stream.of(1).toList(); }"),
            java("`collect(Collectors.toUnmodifiableList())`", 10, "List<Integer> f() { return Stream.of(1).collect(Collectors.toUnmodifiableList()); }"),
            java("`map.containsKey(k) ? map.get(k) : fallback`", 8, "String f(Map<String, String> m) { return m.getOrDefault(\"k\", \"d\"); }"),
            java("`map.get(k) != null ? map.get(k) : fallback`", 8, "String f(Map<String, String> m) { return m.getOrDefault(\"k\", \"d\"); }"),
            java("`map.computeIfAbsent(k", 8, "void f(Map<String, List<String>> m) { m.computeIfAbsent(\"k\", key -> new ArrayList<>()).add(\"v\"); }"),
            java("`map.merge(k, 1, Integer::sum);`", 8, "void f(Map<String, Integer> m) { m.merge(\"k\", 1, Integer::sum); }"),
            java("`list.removeIf(x -> ...)`", 8, "void f(List<String> l) { l.removeIf(x -> x.isEmpty()); }"),
            java("`for (Item item : list)`", 8, "void f(List<String> l) { for (String s : l) { s.length(); } }"),
            java("`list.getFirst()`, `list.getLast()`", 21, "String f(List<String> l) { return l.getFirst() + l.getLast(); }"),
            java("`list.reversed()`", 21, "List<String> f(List<String> l) { return l.reversed(); }"),
            java("`list.toArray(String[]::new)`", 11, "String[] f(List<String> l) { return l.toArray(String[]::new); }"),
            // java.md: streams, lambdas and Optional
            java("`anyMatch(p)`", 8, "boolean f(List<String> l) { return l.stream().anyMatch(String::isEmpty); }"),
            java("`Order::name`, `order::name`, `Order::new`", 8, "Function<Object, String> f() { return Object::toString; } Supplier<String> g(Object o) { return o::toString; } Supplier<Object> h() { return Object::new; }"),
            java("| A lambda |", 8, "Runnable f() { return () -> {}; }"),
            java("`opt.orElse(other)`", 8, "String f(Optional<String> o) { return o.orElse(\"x\"); }"),
            java("`opt.isEmpty()`", 11, "boolean f(Optional<String> o) { return o.isEmpty(); }"),
            java("`opt.stream()`", 9, "Stream<String> f(Optional<String> o) { return o.stream(); }"),
            java("`opt.ifPresentOrElse(", 9, "void f(Optional<String> o) { o.ifPresentOrElse(String::length, () -> {}); }"),
            // java.md: text and files
            java("`s.isBlank()`", 11, "boolean f(String s) { return s.isBlank(); }"),
            java("`s.strip()`", 11, "String f(String s) { return s.strip(); }"),
            java("A text block", 15, "String f() { return \"\"\"\n    a\n    \"\"\"; }"),
            java("`Collectors.joining(\", \")`", 8, "String f(List<String> l) { return String.join(\", \", l) + l.stream().collect(Collectors.joining(\", \")); }"),
            java("`\"-\".repeat(n)`", 11, "String f(int n) { return \"-\".repeat(n); }"),
            java("`Files.readString(path)`", 11, "String f(Path p) throws IOException { return Files.readString(p); }"),
            java("`Path.of(...)`", 11, "Path f() { return Path.of(\"a\"); }"),
            java("`Math.clamp(value, min, max)`", 21, "int f(long v) { return Math.clamp(v, 1, 5); }"),
            // java.md: resources, errors and threads
            java("`try (resource) { ... }`", 9, "void f(InputStream in) throws IOException { try (in) { in.read(); } }"),
            java("`catch (IOException \\| SQLException e)`", 8,
                    "void f() { try { if (true) throw new IOException(); throw new java.sql.SQLException(); } catch (IOException | java.sql.SQLException e) { } }"),
            java("`try (ExecutorService executor = ...)", 19, "void f() { try (ExecutorService e = Executors.newSingleThreadExecutor()) { } }"),
            java("`Objects.hash(a, b)`", 8, "int f(Object a, Object b) { return Objects.hash(a, b); }"),
            java("`catch (Exception _)`", 22, "void f() { try { } catch (RuntimeException _) { } BiFunction<Integer, Integer, Integer> g = (_, v) -> v; }"),
            // libraries.md: Guava
            library("`new ArrayList<>()`, `new HashMap<>()`", 8, "Object f() { return new ArrayList<String>().equals(new HashMap<String, String>()) || new HashSet<String>().isEmpty(); }"),
            library("`new ArrayList<>(List.of(a, b))`", 9, "List<String> f() { return new ArrayList<>(List.of(\"a\", \"b\")); }"),
            library("| `ImmutableList.of(a, b)` | `List.of(a, b)` |", 9, "List<String> f() { return List.of(\"a\", \"b\"); }"),
            library("| `ImmutableList.copyOf(list)` |", 10, "List<String> f(List<String> l) { return List.copyOf(l); }"),
            library("`Set.of(a, b)`", 9, "Set<String> f() { return Set.of(\"a\", \"b\"); }"),
            library("`Map.of(k1, v1, k2, v2)`", 9, "Map<String, Integer> f() { return Map.of(\"a\", 1, \"b\", 2); }"),
            library("`java.util.Objects.equals(a, b)`", 8, "int f(Object a, Object b) { return Objects.equals(a, b) ? Objects.hash(a, b) : 0; }"),
            library("| `MoreObjects.firstNonNull(a, b)` |", 9, "Object f(Object a, Object b) { return Objects.requireNonNullElse(a, b); }"),
            library("`Preconditions.checkNotNull", 8, "void f(Object x, int id) { Objects.requireNonNull(x, () -> \"no order \" + id); }"),
            library("`Joiner.on", 8, "String f(List<String> l) { return String.join(\", \", l); }"),
            library("`StandardCharsets.UTF_8`", 8, "Charset f() { return StandardCharsets.UTF_8; }"),
            library("`Files.asCharSource", 11, "String f(Path p) throws IOException { return Files.readString(p); }"),
            library("`ByteStreams.toByteArray(in)`", 9, "byte[] f(InputStream in) throws IOException { return in.readAllBytes(); }"),
            library("Guava `Optional`", 8, "Object f(String x) { return Optional.empty().equals(Optional.ofNullable(x).map(String::length).orElse(null)); }"),
            // libraries.md: Commons Lang
            library("`StringUtils.isEmpty(s)`", 8, "boolean f(String s) { return s == null || s.isEmpty(); }"),
            library("| `StringUtils.isBlank(s)` | `s == null", 11, "boolean f(String s) { return s == null || s.isBlank(); }"),
            library("`StringUtils.defaultString(s)`", 9, "String f(String s) { return Objects.requireNonNullElse(s, \"\"); }"),
            library("`StringUtils.trim(s)`", 8, "String f(String s) { return s.trim(); }"),
            library("`StringUtils.strip(s)`", 11, "String f(String s) { return s.strip(); }"),
            library("`StringUtils.repeat(s, n)`", 11, "String f(String s, int n) { return s.repeat(n); }"),
            library("`StringUtils.join(list, \",\")`", 8, "String f(List<String> l) { return String.join(\",\", l); }"),
            library("`StringUtils.equals(a, b)`", 8, "boolean f(Object a, Object b) { return Objects.equals(a, b); }"),
            library("`ObjectUtils.defaultIfNull", 9, "Object f(Object a, Object b) { return Objects.requireNonNullElse(a, b); }"),
            library("`Validate.notNull", 8, "void f(Object x, int id) { Objects.requireNonNull(x, () -> \"no order \" + id); }"),
            // libraries.md: Commons IO
            library("`IOUtils.toByteArray(in)`", 9, "byte[] f(InputStream in) throws IOException { return in.readAllBytes(); }"),
            library("`IOUtils.toString(in, UTF_8)`", 9, "String f(InputStream in) throws IOException { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }"),
            library("`IOUtils.copy(in, out)`", 9, "long f(InputStream in, OutputStream out) throws IOException { return in.transferTo(out); }"),
            library("| `FileUtils.readFileToString(file, UTF_8)` | `Files.readString(path)`", 11, "String f(Path p) throws IOException { return Files.readString(p); }"),
            library("| `FileUtils.writeStringToFile(file, s, UTF_8)` | `Files.writeString", 11, "void f(Path p) throws IOException { Files.writeString(p, \"a\"); }"),
            library("`IOUtils.closeQuietly(x)`", 8, "void f(InputStream in) throws IOException { try (InputStream i = in) { i.read(); } }"),
            // libraries.md: Lombok
            library("`@Value` class", 16, "record Point(int x, int y) {}"),
            library("`val`, `var` of Lombok", 10, "void f() { final var x = 1; var y = x; }"));

    /** {@code code} is the body of a method that returns the result, or throws. */
    record Claim(String file, String row, String code, String expected) {}

    static final String BAD_FILE = "Path p = Files.write(Files.createTempFile(\"bad\", \".txt\"), new byte[] {'a', (byte) 0xC3});\n";

    static final List<Claim> CLAIMS = List.of(
            // java.md
            new Claim("java.md", "`Objects.requireNonNullElse(x, fallback)`", "return t(() -> Objects.requireNonNullElse(null, null));", "NullPointerException"),
            new Claim("java.md", "`switch (o) { case A a",
                    "Object o = null; return t(() -> switch (o) { case String s -> \"s\"; default -> \"d\"; }) + \" \" + (o instanceof String ? \"s\" : \"d\");",
                    "NullPointerException d"),
            new Claim("java.md", "| `record` |",
                    "record Point(int x, int y) {} record Arr(int[] a) {}\n"
                            + "return Point.class.getMethod(\"x\").getName() + \" \" + t(() -> Point.class.getMethod(\"getX\")) + \" \" + new Arr(new int[] {1}).equals(new Arr(new int[] {1}));",
                    "x NoSuchMethodException false"),
            new Claim("java.md", "| `List.of(a, b)` |",
                    "return t(() -> List.of(\"a\", null)) + \" \" + t(() -> List.of(\"a\").contains(null)) + \" \" + t(() -> List.of(\"a\").add(\"b\"));",
                    "NullPointerException NullPointerException UnsupportedOperationException"),
            new Claim("java.md", "`Map.of(k1, v1, k2, v2)`", "return t(() -> Map.of(\"a\", null));", "NullPointerException"),
            new Claim("java.md", "`List.copyOf(list)`", "return t(() -> List.copyOf(Arrays.asList(\"a\", null)));", "NullPointerException"),
            new Claim("java.md", "| `toList()` |", "return t(() -> Stream.of(1).toList().add(2)) + \" \" + Stream.of(1, null).toList();",
                    "UnsupportedOperationException [1, null]"),
            new Claim("java.md", "`collect(Collectors.toUnmodifiableList())`",
                    "return t(() -> Stream.of(1).collect(Collectors.toUnmodifiableList()).add(2)) + \" \" + t(() -> Stream.of(1, null).collect(Collectors.toUnmodifiableList()));",
                    "UnsupportedOperationException NullPointerException"),
            new Claim("java.md", "`map.get(k) != null ? map.get(k) : fallback`",
                    "Map<String, String> m = new HashMap<>(); m.put(\"k\", null); return m.getOrDefault(\"k\", \"d\") + \" \" + (m.get(\"k\") != null ? m.get(\"k\") : \"d\");",
                    "null d"),
            new Claim("java.md", "`map.computeIfAbsent(k",
                    "Map<String, List<String>> m = new HashMap<>(); m.put(\"k\", null);\n"
                            + "String old = t(() -> { if (!m.containsKey(\"k\")) m.put(\"k\", new ArrayList<>()); m.get(\"k\").add(\"v\"); return \"ok\"; });\n"
                            + "m.computeIfAbsent(\"k\", key -> new ArrayList<>()).add(\"v\"); return old + \" \" + m;",
                    "NullPointerException {k=[v]}"),
            new Claim("java.md", "`map.merge(k, 1, Integer::sum);`",
                    "Map<String, Integer> m = new HashMap<>(); m.put(\"k\", null);\n"
                            + "String old = t(() -> m.put(\"k\", m.getOrDefault(\"k\", 0) + 1)); m.merge(\"k\", 1, Integer::sum); return old + \" \" + m;",
                    "NullPointerException {k=1}"),
            new Claim("java.md", "`for (Item item : list)`",
                    "List<Integer> a = new ArrayList<>(List.of(1)); for (int i = 0; i < a.size(); i++) { if (a.size() < 3) a.add(a.get(i)); }\n"
                            + "List<Integer> b = new ArrayList<>(List.of(1));\n"
                            + "return a + \" \" + t(() -> { for (Integer x : b) { if (b.size() < 3) b.add(x); } return b; });",
                    "[1, 1, 1] ConcurrentModificationException"),
            new Claim("java.md", "`list.getFirst()`, `list.getLast()`",
                    "return t(() -> new ArrayList<>().get(0)) + \" \" + t(() -> new ArrayList<>().getFirst());",
                    "IndexOutOfBoundsException NoSuchElementException"),
            new Claim("java.md", "`list.reversed()`", "List<Integer> l = new ArrayList<>(List.of(1, 2)); List<Integer> r = l.reversed(); l.add(3); return r;", "[3, 2, 1]"),
            new Claim("java.md", "`anyMatch(p)`",
                    "int[] n = {0}; long c = Stream.of(1, 2, 3).filter(x -> { n[0]++; return x > 0; }).count(); int before = n[0]; n[0] = 0;\n"
                            + "Stream.of(1, 2, 3).anyMatch(x -> { n[0]++; return x > 0; }); return before + \" \" + n[0];",
                    "3 1"),
            new Claim("java.md", "`Order::name`, `order::name`, `Order::new`",
                    "String s = null;\n"
                            + "return t(() -> { Supplier<Integer> x = () -> s.length(); return \"ok\"; }) + \" \" + t(() -> { Supplier<Integer> x = s::length; return \"ok\"; });",
                    "ok NullPointerException"),
            new Claim("java.md", "| A lambda |",
                    "class Outer {\n"
                            + "  String anonymous() { return new Supplier<String>() { public String get() { return this.getClass().getSimpleName(); } }.get(); }\n"
                            + "  String lambda() { Supplier<String> s = () -> this.getClass().getSimpleName(); return s.get(); }\n"
                            + "}\n"
                            + "return \"[\" + new Outer().anonymous() + \"] \" + new Outer().lambda();",
                    "[] Outer"),
            new Claim("java.md", "`opt.orElse(other)`",
                    "int[] n = {0}; Supplier<String> s = () -> { n[0]++; return \"x\"; };\n"
                            + "Optional.of(\"a\").orElse(s.get()); int a = n[0]; Optional.of(\"a\").orElseGet(s); return a + \" \" + (n[0] - a);",
                    "1 0"),
            new Claim("java.md", "`s.isBlank()`",
                    "return \"\\u2003\".trim().isEmpty() + \" \" + \"\\u2003\".isBlank() + \" \" + \"\\u0001\".trim().isEmpty() + \" \" + \"\\u0001\".isBlank();",
                    "false true true false"),
            new Claim("java.md", "`s.strip()`",
                    "return \"\\u2003x\".strip() + \" \" + \"\\u2003x\".trim().length() + \" \" + \"\\u00A0x\".strip().length() + \" \" + \"\\u00A0x\".trim().length();",
                    "x 2 2 2"),
            new Claim("java.md", "A text block",
                    "String text = \"\"\"\n        a  \n        b\n        \"\"\";\nreturn text.replace(\"\\n\", \"|\").replace(\" \", \"_\");",
                    "a|b|"),
            new Claim("java.md", "`Files.readString(path)`",
                    BAD_FILE + "return t(() -> Files.readString(p)) + \" \" + new String(Files.readAllBytes(p), StandardCharsets.UTF_8).equals(\"a\\uFFFD\");",
                    "MalformedInputException true"),
            new Claim("java.md", "`Math.clamp(value, min, max)`", "return t(() -> Math.clamp(5, 10, 1)) + \" \" + Math.max(10, Math.min(1, 5));",
                    "IllegalArgumentException 10"),
            new Claim("java.md", "`try (resource) { ... }`",
                    "class R implements AutoCloseable { public void close() { throw new IllegalStateException(); } }\n"
                            + "String old = t(() -> { R r = new R(); try { throw new IllegalArgumentException(); } finally { r.close(); } });\n"
                            + "String now = t(() -> { R r = new R(); try (r) { throw new IllegalArgumentException(); } catch (IllegalArgumentException e) { return \"IllegalArgumentException+\" + e.getSuppressed()[0].getClass().getSimpleName(); } });\n"
                            + "return old + \" \" + now;",
                    "IllegalStateException IllegalArgumentException+IllegalStateException"),
            new Claim("java.md", "`try (ExecutorService executor = ...)",
                    "AtomicBoolean first = new AtomicBoolean(), second = new AtomicBoolean();\n"
                            + "ExecutorService a = Executors.newSingleThreadExecutor(); a.submit(() -> { Thread.sleep(300); first.set(true); return null; }); a.shutdown();\n"
                            + "boolean afterShutdown = first.get(); a.awaitTermination(5, TimeUnit.SECONDS);\n"
                            + "try (ExecutorService b = Executors.newSingleThreadExecutor()) { b.submit(() -> { Thread.sleep(300); second.set(true); return null; }); }\n"
                            + "return afterShutdown + \" \" + second.get();",
                    "false true"),
            new Claim("java.md", "`Objects.hash(a, b)`", "return (31 * \"a\".hashCode() + \"b\".hashCode()) + \" \" + Objects.hash(\"a\", \"b\");", "3105 4066"),
            // libraries.md
            new Claim("libraries.md", "`new ArrayList<>(List.of(a, b))`",
                    "return com.google.common.collect.Lists.newArrayList(\"a\", null) + \" \" + t(() -> new ArrayList<>(List.of(\"a\", null)));",
                    "[a, null] NullPointerException"),
            new Claim("libraries.md", "| `ImmutableList.copyOf(list)` |",
                    "return t(() -> com.google.common.collect.ImmutableList.copyOf(Arrays.asList(\"a\", null))) + \" \" + t(() -> List.copyOf(Arrays.asList(\"a\", null)));",
                    "NullPointerException NullPointerException"),
            new Claim("libraries.md", "`Set.of(a, b)`", "return com.google.common.collect.ImmutableSet.of(\"e\", \"d\", \"c\", \"b\", \"a\");", "[e, d, c, b, a]"),
            new Claim("libraries.md", "`Map.of(k1, v1, k2, v2)`",
                    "return com.google.common.collect.ImmutableMap.of(\"e\", 1, \"d\", 2, \"c\", 3, \"b\", 4, \"a\", 5).keySet();", "[e, d, c, b, a]"),
            new Claim("libraries.md", "`java.util.Objects.equals(a, b)`",
                    "return (com.google.common.base.Objects.hashCode(\"a\", \"b\") == Objects.hash(\"a\", \"b\")) + \" \" + (com.google.common.base.Objects.equal(null, null) == Objects.equals(null, null));",
                    "true true"),
            new Claim("libraries.md", "| `MoreObjects.firstNonNull(a, b)` |",
                    "return t(() -> com.google.common.base.MoreObjects.firstNonNull(null, null)) + \" \" + t(() -> Objects.requireNonNullElse(null, null));",
                    "NullPointerException NullPointerException"),
            new Claim("libraries.md", "`Preconditions.checkNotNull",
                    "return message(() -> com.google.common.base.Preconditions.checkNotNull(null, \"no order %s\", 7)) + \" | \" + message(() -> Objects.requireNonNull(null, \"no order %s\"));",
                    "no order 7 | no order %s"),
            new Claim("libraries.md", "`Joiner.on",
                    "return t(() -> com.google.common.base.Joiner.on(\",\").join(Arrays.asList(\"a\", null))) + \" \" + String.join(\",\", Arrays.asList(\"a\", null));",
                    "NullPointerException a,null"),
            new Claim("libraries.md", "`Files.asCharSource",
                    BAD_FILE + "return com.google.common.io.Files.asCharSource(p.toFile(), StandardCharsets.UTF_8).read().equals(\"a\\uFFFD\") + \" \" + t(() -> Files.readString(p));",
                    "true MalformedInputException"),
            new Claim("libraries.md", "Guava `Optional`",
                    "return t(() -> com.google.common.base.Optional.of(\"a\").transform(x -> null)) + \" \" + Optional.of(\"a\").map(x -> null);",
                    "NullPointerException Optional.empty"),
            new Claim("libraries.md", "| `StringUtils.isBlank(s)` | `s == null",
                    "boolean same = true; for (String s : new String[] {\" \", \"\\t\", \"\\u2003\", \"\\u00A0\", \"\\u0001\"}) same &= org.apache.commons.lang3.StringUtils.isBlank(s) == s.isBlank();\n"
                            + "return same;",
                    "true"),
            new Claim("libraries.md", "`StringUtils.trim(s)`",
                    "String s = null; return org.apache.commons.lang3.StringUtils.trim(s) + \" \" + t(() -> s.trim());", "null NullPointerException"),
            new Claim("libraries.md", "`StringUtils.join(list, \",\")`",
                    "List<String> l = Arrays.asList(\"a\", null, \"b\"); return org.apache.commons.lang3.StringUtils.join(l, \",\") + \" \" + String.join(\",\", l);",
                    "a,,b a,null,b"),
            new Claim("libraries.md", "`StringUtils.equals(a, b)`",
                    "return org.apache.commons.lang3.StringUtils.equals(\"a\", new StringBuilder(\"a\")) + \" \" + Objects.equals(\"a\", new StringBuilder(\"a\"));",
                    "true false"),
            new Claim("libraries.md", "`ObjectUtils.defaultIfNull",
                    "return t(() -> org.apache.commons.lang3.ObjectUtils.defaultIfNull(null, null)) + \" \" + t(() -> org.apache.commons.lang3.ObjectUtils.firstNonNull(null, null)) + \" \" + t(() -> Objects.requireNonNullElse(null, null));",
                    "null null NullPointerException"),
            new Claim("libraries.md", "`Validate.notNull",
                    "return message(() -> org.apache.commons.lang3.Validate.notNull(null, \"no order %s\", 7)) + \" | \" + message(() -> Objects.requireNonNull(null, \"no order %s\"));",
                    "no order 7 | no order %s"),
            new Claim("libraries.md", "`IOUtils.toString(in, UTF_8)`",
                    BAD_FILE + "try (InputStream in = Files.newInputStream(p)) { return org.apache.commons.io.IOUtils.toString(in, StandardCharsets.UTF_8).equals(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)); }",
                    "true"),
            new Claim("libraries.md", "| `FileUtils.readFileToString(file, UTF_8)` | `Files.readString(path)`",
                    BAD_FILE + "return org.apache.commons.io.FileUtils.readFileToString(p.toFile(), StandardCharsets.UTF_8).equals(\"a\\uFFFD\") + \" \" + t(() -> Files.readString(p));",
                    "true MalformedInputException"),
            new Claim("libraries.md", "| `FileUtils.writeStringToFile(file, s, UTF_8)` | `Files.writeString",
                    "Path d = Files.createTempDirectory(\"write\");\n"
                            + "return t(() -> { org.apache.commons.io.FileUtils.writeStringToFile(d.resolve(\"x/y.txt\").toFile(), \"a\", StandardCharsets.UTF_8); return \"ok\"; }) + \" \" + t(() -> Files.writeString(d.resolve(\"z/y.txt\"), \"a\"));",
                    "ok NoSuchFileException"),
            new Claim("libraries.md", "`IOUtils.closeQuietly(x)`",
                    "Closeable c = () -> { throw new IOException(\"close\"); };\n"
                            + "return t(() -> { org.apache.commons.io.IOUtils.closeQuietly(c); return \"ok\"; }) + \" \" + t(() -> { try (Closeable r = c) { } return \"ok\"; });",
                    "ok IOException"),
            new Claim("libraries.md", "`@Value` class",
                    "record Point(int x, int y) {} return new Point(1, 2) + \" \" + t(() -> Point.class.getMethod(\"getX\"));",
                    "Point[x=1, y=2] NoSuchMethodException"));

    /** The row whose difference the separate-compilation check below proves. */
    static final String SWITCH_ROW = "A `switch` expression";

    static final String IMPORTS = "import java.io.*; import java.nio.charset.*; import java.nio.file.*; import java.util.*; "
            + "import java.util.concurrent.*; import java.util.concurrent.atomic.*; import java.util.function.*; import java.util.stream.*;\n";

    public static void main(String[] args) throws Exception {
        int jdk = Runtime.version().feature();
        if (jdk < 25) {
            System.err.println("Run this with JDK 25 or newer, not " + jdk + ".");
            System.exit(2);
        }
        Files.createDirectories(CACHE);
        var libraries = new ArrayList<Path>();
        for (var jar : LIBRARIES) libraries.add(verified(jar));
        var classPath = String.join(java.io.File.pathSeparator, libraries.stream().map(Path::toString).toList());
        var work = Files.createTempDirectory("simplify-java");

        // Rows of the pattern tables.
        var rows = new HashMap<String, List<List<String>>>();
        rows.put("java.md", patternRows(SKILL.resolve("references/java.md")));
        rows.put("libraries.md", patternRows(SKILL.resolve("references/libraries.md")));
        var probed = new HashSet<List<String>>();
        var claimed = new HashSet<List<String>>();

        // Probes: compile with "since" and the release before.
        var sources = new TreeMap<Integer, Path>();
        for (int id = 0; id < PROBES.size(); id++) {
            sources.put(id, Files.writeString(work.resolve("P" + id + ".java"), IMPORTS + "class P" + id + " {\n" + PROBES.get(id).code() + "\n}\n"));
        }
        var releases = new TreeSet<Integer>();
        for (var probe : PROBES) {
            releases.add(probe.since());
            if (probe.since() > 8) releases.add(probe.since() - 1);
        }
        var failures = new HashMap<Integer, Set<Integer>>();
        for (int release : releases) failures.put(release, failing(sources, release, classPath, work.resolve("out-" + release)));
        for (int id = 0; id < PROBES.size(); id++) {
            var probe = PROBES.get(id);
            var row = row(rows, probe.file(), probe.row());
            if (row == null) continue;
            probed.add(row);
            check(row.get(2).equals(String.valueOf(probe.since())), probe.file() + " says " + row.get(2) + ", the probe " + probe.since() + ": " + probe.row());
            check(!failures.get(probe.since()).contains(id), "Should compile with --release " + probe.since() + ": " + probe.row());
            if (probe.since() > 8) check(failures.get(probe.since() - 1).contains(id), "Should not compile with --release " + (probe.since() - 1) + ": " + probe.row());
        }

        // Claims: run each one on this JDK.
        var claims = new StringBuilder(IMPORTS + "public class Claims {\n"
                + "  static String t(Callable<?> c) { try { return String.valueOf(c.call()); } catch (Throwable e) { return e.getClass().getSimpleName(); } }\n"
                + "  static String message(Callable<?> c) { try { c.call(); return \"-\"; } catch (Throwable e) { return e.getMessage(); } }\n");
        for (int id = 0; id < CLAIMS.size(); id++) {
            claims.append("  public static Object c").append(id).append("() throws Throwable {\n").append(CLAIMS.get(id).code()).append("\n  }\n");
        }
        var claimDir = work.resolve("claims");
        var claimFile = Files.writeString(Files.createDirectories(claimDir).resolve("Claims.java"), claims.append("}\n").toString());
        var errors = compile(List.of(claimFile), null, classPath, claimDir);
        if (!errors.isEmpty()) throw new IllegalStateException("The claims do not compile:\n" + String.join("\n", errors));
        var urls = new ArrayList<URL>(List.of(claimDir.toUri().toURL()));
        for (var library : libraries) urls.add(library.toUri().toURL());
        try (var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            var type = loader.loadClass("Claims");
            for (int id = 0; id < CLAIMS.size(); id++) {
                var claim = CLAIMS.get(id);
                var row = row(rows, claim.file(), claim.row());
                if (row != null) claimed.add(row);
                String actual;
                try {
                    actual = String.valueOf(type.getMethod("c" + id).invoke(null));
                } catch (java.lang.reflect.InvocationTargetException e) {
                    actual = "threw " + e.getCause();
                }
                check(actual.equals(claim.expected()), claim.file() + ", " + claim.row() + ": expected " + claim.expected() + ", got " + actual);
            }
        }

        // The switch expression over an enum that gets a new constant after the switch was compiled.
        var switchRow = row(rows, "java.md", SWITCH_ROW);
        if (switchRow != null) claimed.add(switchRow);
        for (int release : List.of(14, 17, 21, 25)) {
            var expected = release < 21 ? "none IncompatibleClassChangeError" : "none MatchException";
            var actual = enumSwitch(work.resolve("switch-" + release), release);
            check(actual.equals(expected), "Enum switch compiled for " + release + ": expected " + expected + ", got " + actual);
        }

        // Every row has a probe; every difference has a claim or a link.
        rows.forEach((file, list) -> list.forEach(row -> {
            check(probed.contains(row), "No probe for this row of " + file + ": " + row.get(1));
            var difference = row.get(row.size() - 1);
            check(difference.startsWith("Nothing") || claimed.contains(row) || difference.contains("](http"),
                    "No claim and no source for the difference in " + file + ": " + row.get(1));
        }));

        // Java blocks.
        int blocks = 0;
        var block = Pattern.compile("```java\\n(// java: (\\d+)\\n.*?)```", Pattern.DOTALL);
        try (Stream<Path> files = Files.walk(SKILL)) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                for (var match : block.matcher(Files.readString(file)).results().toList()) {
                    blocks++;
                    var dir = Files.createDirectories(work.resolve("block-" + blocks));
                    var name = Pattern.compile("class (\\w+)").matcher(match.group(1)).results().findFirst().orElseThrow().group(1);
                    var source = Files.writeString(dir.resolve(name + ".java"), match.group(1));
                    for (int release : List.of(Integer.parseInt(match.group(2)), jdk)) {
                        var blockErrors = compile(List.of(source), release, classPath, dir.resolve("out-" + release));
                        check(blockErrors.isEmpty(), file + ", block " + blocks + " should compile with --release " + release + ": " + blockErrors);
                    }
                }
            }
        }

        // Libraries named in libraries.md.
        var libraryText = Files.readString(SKILL.resolve("references/libraries.md"));
        for (var jar : LIBRARIES.subList(0, 3)) check(libraryText.contains(jar.name() + " " + jar.version()), "libraries.md should name " + jar.name() + " " + jar.version());

        tools();

        PROBLEMS.forEach(System.out::println);
        System.out.println(PROBES.size() + " probes, " + CLAIMS.size() + " claims, " + blocks + " blocks, " + checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    /** OpenRewrite recipes and options, PMD rules, Error Prone checks. */
    static void tools() throws Exception {
        var text = new StringBuilder();
        try (Stream<Path> files = Files.walk(SKILL)) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).toList()) text.append(Files.readString(file)).append('\n');
        }
        var all = text.toString();

        var artifacts = Map.of("rewrite-static-analysis", "org/openrewrite/recipe/rewrite-static-analysis",
                "rewrite-migrate-java", "org/openrewrite/recipe/rewrite-migrate-java", "rewrite-java", "org/openrewrite/rewrite-java");
        var recipes = new HashMap<String, Set<String>>();
        for (var entry : artifacts.entrySet()) recipes.put(entry.getKey(), recipes(entry.getValue()));
        var known = new HashSet<String>();
        recipes.values().forEach(known::addAll);
        var recipe = Pattern.compile("`(org\\.openrewrite\\.[\\w.]+\\.[A-Z]\\w*)`");
        recipe.matcher(all).results().forEach(m -> check(known.contains(m.group(1)), "No recipe " + m.group(1)));
        for (var row : table(SKILL.resolve("references/java.md"), "Pattern")) {
            var artifact = row.get(2).replace("`", "");
            recipe.matcher(row.get(1)).results().forEach(m -> check(recipes.getOrDefault(artifact, Set.of()).contains(m.group(1)),
                    m.group(1) + " is not in " + artifact));
        }
        var migrate = jar("org/openrewrite/recipe/rewrite-migrate-java");
        check(classContains(migrate, "org/openrewrite/java/migrate/util/ReplaceStreamCollectWithToList.class", "convertToList"), "ReplaceStreamCollectWithToList has no option convertToList");
        check(classContains(migrate, "org/openrewrite/java/migrate/lombok/LombokValueToRecord.class", "useExactToString"), "LombokValueToRecord has no option useExactToString");

        // javac has no lint category for unused code.
        var help = new ByteArrayOutputStream();
        ToolProvider.getSystemJavaCompiler().run(null, new PrintStream(help), new PrintStream(help), "--help-lint");
        var lint = help.toString(StandardCharsets.UTF_8);
        check(lint.contains("deprecation") && !lint.toLowerCase(Locale.ROOT).contains("unused"), "javac --help-lint should list no category for unused code");

        // PMD rules in their categories, and no command-line property for rulesets.
        var unused = Files.readString(SKILL.resolve("references/unused.md"));
        var pmd = jar("net/sourceforge/pmd/pmd-java");
        var group = Pattern.compile("((?:`\\w+`, )*`\\w+`) in `(category/java/\\w+\\.xml)`").matcher(unused);
        int rules = 0;
        while (group.find()) {
            String xml;
            try (var zip = new ZipFile(pmd.toFile())) {
                xml = new String(zip.getInputStream(zip.getEntry(group.group(2))).readAllBytes(), StandardCharsets.UTF_8);
            }
            for (var name : Pattern.compile("`(\\w+)`").matcher(group.group(1)).results().map(m -> m.group(1)).toList()) {
                rules++;
                check(xml.contains("<rule name=\"" + name + "\""), "PMD has no rule " + name + " in " + group.group(2));
            }
        }
        check(rules >= 6, "unused.md should name the PMD rules with their categories");
        String pluginXml;
        try (var zip = new ZipFile(jar("org/apache/maven/plugins/maven-pmd-plugin").toFile())) {
            pluginXml = new String(zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes(), StandardCharsets.UTF_8);
        }
        check(!Pattern.compile("<rulesets [^>]*>\\$\\{").matcher(pluginXml).find(), "maven-pmd-plugin now has a property for rulesets");

        // Error Prone checks, and the JDK that each version needs to run.
        var errorProne = Pattern.compile("\\| Error Prone \\|([^|]*)\\|").matcher(unused);
        check(errorProne.find(), "unused.md should have a row for Error Prone");
        var newest = jar("com/google/errorprone/error_prone_core");
        for (var name : Pattern.compile("`(\\w+)`").matcher(errorProne.group(1)).results().map(m -> m.group(1)).toList()) {
            check(classMajor(newest, "com/google/errorprone/bugpatterns/" + name + ".class") > 0, "Error Prone has no check " + name);
        }
        check(unused.contains("Error Prone 2.32 to 2.42 runs on JDK 17 or newer, 2.43 and later on JDK 21 or newer"), "unused.md should name the JDK versions of Error Prone");
        var probe = "com/google/errorprone/bugpatterns/UnusedVariable.class";
        check(classMajor(errorProne("2.31.0"), probe) < 61, "Error Prone 2.31.0 should run on JDK 11");
        check(classMajor(errorProne("2.32.0"), probe) == 61, "Error Prone 2.32.0 should need JDK 17");
        check(classMajor(errorProne("2.42.0"), probe) == 61, "Error Prone 2.42.0 should need JDK 17");
        check(classMajor(errorProne("2.43.0"), probe) == 65, "Error Prone 2.43.0 should need JDK 21");
        check(classMajor(newest, probe) == 65, "The newest Error Prone needs another JDK than 21: update unused.md");
    }

    static Path errorProne(String version) throws Exception {
        return download("com/google/errorprone/error_prone_core/" + version + "/error_prone_core-" + version + ".jar");
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    /** The probe ids that do not compile. One broken file can hide errors in others, so repeat until nothing fails. */
    static Set<Integer> failing(Map<Integer, Path> sources, int release, String classPath, Path out) throws IOException {
        var failed = new TreeSet<Integer>();
        while (true) {
            var files = new ArrayList<Path>();
            sources.forEach((id, file) -> { if (!failed.contains(id)) files.add(file); });
            var errors = compile(files, release, classPath, out);
            if (errors.isEmpty()) return failed;
            int before = failed.size();
            for (var error : errors) {
                var matcher = Pattern.compile("P(\\d+)\\.java").matcher(error);
                if (matcher.find()) failed.add(Integer.valueOf(matcher.group(1)));
            }
            if (failed.size() == before) throw new IllegalStateException("javac failed for release " + release + ": " + errors);
        }
    }

    /** Compiles with {@code --release}, or for this JDK when {@code release} is null. Returns the errors. */
    static List<String> compile(List<Path> files, Integer release, String classPath, Path out) throws IOException {
        Files.createDirectories(out);
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            var options = new ArrayList<>(List.of("-d", out.toString(), "-cp", classPath, "-Xlint:-options", "-nowarn", "-Xmaxerrs", "10000"));
            if (release != null) options.addAll(List.of("--release", release.toString()));
            compiler.getTask(null, manager, diagnostics, options, null, manager.getJavaFileObjectsFromPaths(files)).call();
        }
        return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> (d.getSource() == null ? "" : Path.of(d.getSource().toUri()).getFileName() + ": ") + d.getMessage(Locale.ROOT)).toList();
    }

    /** Compiles an enum with A and B and a switch over it, then compiles the enum again with C, and calls the switch with C. */
    static String enumSwitch(Path dir, int release) throws Exception {
        var v1 = Files.writeString(Files.createDirectories(dir.resolve("v1")).resolve("E.java"), "public enum E { A, B }\n");
        var v2 = Files.writeString(Files.createDirectories(dir.resolve("v2")).resolve("E.java"), "public enum E { A, B, C }\n");
        var s = Files.writeString(dir.resolve("S.java"), """
                public class S {
                    static String statement(E e) { String r = "none"; switch (e) { case A: r = "a"; break; case B: r = "b"; break; } return r; }
                    static String expression(E e) { return switch (e) { case A -> "a"; case B -> "b"; }; }
                    public static String run() {
                        String result = statement(E.valueOf("C"));
                        try { return result + " " + expression(E.valueOf("C")); } catch (Throwable t) { return result + " " + t.getClass().getSimpleName(); }
                    }
                }
                """);
        var out = dir.resolve("out");
        var errors = new ArrayList<>(compile(List.of(v1, s), release, "", out));
        errors.addAll(compile(List.of(v2), release, "", out));
        if (!errors.isEmpty()) return "compile errors " + errors;
        try (var loader = new URLClassLoader(new URL[] {out.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            return (String) loader.loadClass("S").getMethod("run").invoke(null);
        }
    }

    /** Rows of the tables whose header starts with Find, Library call or Lombok; libraries.md only up to "In Kotlin". */
    static List<List<String>> patternRows(Path file) throws IOException {
        var rows = new ArrayList<List<String>>();
        boolean inside = false;
        for (var line : Files.readAllLines(file)) {
            if (line.equals("## In Kotlin")) break;
            if (line.startsWith("| Find |") || line.startsWith("| Library call |") || line.startsWith("| Lombok |")) {
                inside = true;
            } else if (inside && line.startsWith("|---")) {
                continue;
            } else if (inside && line.startsWith("|")) {
                var cells = cells(line);
                rows.add(List.of(line, cells.get(0), cells.get(2), cells.get(3)));
            } else {
                inside = false;
            }
        }
        return rows;
    }

    static List<List<String>> table(Path file, String header) throws IOException {
        var rows = new ArrayList<List<String>>();
        boolean inside = false;
        for (var line : Files.readAllLines(file)) {
            if (line.startsWith("| " + header + " |")) inside = true;
            else if (inside && line.startsWith("|---")) continue;
            else if (inside && line.startsWith("|")) rows.add(cells(line));
            else if (inside) break;
        }
        return rows;
    }

    static List<String> cells(String line) {
        return Arrays.stream(line.substring(1, line.length() - 1).split("(?<!\\\\)\\|", -1)).map(String::strip).toList();
    }

    /** The one row of {@code file} that contains {@code text}, as the line, "find", "since" and "behaves differently". */
    static List<String> row(Map<String, List<List<String>>> rows, String file, String text) {
        var found = rows.get(file).stream().filter(r -> r.get(0).contains(text)).toList();
        check(found.size() == 1, found.size() + " rows of " + file + " contain " + text);
        if (found.size() != 1) return null;
        return found.get(0);
    }

    static Set<String> recipes(String artifact) throws Exception {
        var names = new TreeSet<String>();
        try (var zip = new ZipFile(jar(artifact).toFile())) {
            for (var entry : Collections.list(zip.entries())) {
                var path = entry.getName();
                if (path.endsWith(".class") && !path.contains("$")) names.add(path.replace('/', '.').replace(".class", ""));
                if (path.startsWith("META-INF/rewrite/") && path.endsWith(".yml")) {
                    Pattern.compile("(?m)^name: (\\S+)").matcher(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8))
                            .results().forEach(m -> names.add(m.group(1)));
                }
            }
        }
        return names;
    }

    static boolean classContains(Path jar, String entry, String text) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var found = zip.getEntry(entry);
            return found != null && new String(zip.getInputStream(found).readAllBytes(), StandardCharsets.ISO_8859_1).contains(text);
        }
    }

    /** The class-file major version, or 0 when the class is missing. */
    static int classMajor(Path jar, String entry) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var found = zip.getEntry(entry);
            if (found == null) return 0;
            var bytes = zip.getInputStream(found).readNBytes(8);
            return ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
        }
    }

    /** The newest release of an artifact. */
    static Path jar(String artifact) throws Exception {
        var metadata = Files.readString(download(artifact + "/maven-metadata.xml"));
        var matcher = Pattern.compile("<release>([^<]+)</release>").matcher(metadata);
        if (!matcher.find()) throw new IllegalStateException("No release of " + artifact);
        var name = artifact.substring(artifact.lastIndexOf('/') + 1);
        return download(artifact + "/" + matcher.group(1) + "/" + name + "-" + matcher.group(1) + ".jar");
    }

    static Path verified(Jar jar) throws Exception {
        var file = download(jar.path());
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        if (!digest.equals(jar.sha256())) throw new IOException("Wrong SHA-256 for " + file + ": " + digest);
        return file;
    }

    /** Metadata is loaded again once a day; everything else is kept. */
    static Path download(String path) throws Exception {
        var target = CACHE.resolve(path.replace('/', '_'));
        boolean metadata = path.endsWith("maven-metadata.xml");
        if (Files.exists(target) && (!metadata
                || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
            return target;
        }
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
