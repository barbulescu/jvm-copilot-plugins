#!/usr/bin/env kotlin
/*
 * Checks the Java parts of the simplify-code skill. Run from the repository root with JDK 25 or newer:
 * kotlin tests/simplify/VerifyJava.main.kts
 *
 * It downloads Guava, Commons Lang, Commons IO and SLF4J and checks their SHA-256, because it runs them. Tool JARs
 * (OpenRewrite, PMD, Error Prone) are only read.
 *
 * - Every row of the pattern tables in java.md and libraries.md has a probe. The probe compiles with --release of its
 *   "since" version, and not with the version before.
 * - Every entry in "Behaves differently" that is not "Nothing" and has no link is run, and gives the stated result.
 * - Every Java block that starts with "// java: N" compiles with that release and the newest.
 * - The OpenRewrite recipes and options, PMD rules, Error Prone checks and their JDK versions that the skill names.
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skill: Path = Path.of("plugins/simplify/skills/simplify-code")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify")
val problems = mutableListOf<String>()
var checks = 0

data class Jar(val name: String, val version: String, val path: String, val sha256: String)

val libraryJars = listOf(
    Jar("Guava", "33.8.0", "com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.jar", "97b79ec3f2c0a6313a0c2df51ce1abdf8907e6531803467b81efcaaf99b35161"),
    Jar("Commons Lang", "3.22.0", "org/apache/commons/commons-lang3/3.22.0/commons-lang3-3.22.0.jar", "2ea88052c8662bf51874f4159467ba24b040b22dfd54d2596e11936896c76192"),
    Jar("Commons IO", "2.22.0", "commons-io/commons-io/2.22.0/commons-io-2.22.0.jar", "2b9a7b1f726fb86216dbd2c8321eabe0221dbd5b1be81c18e1cb53811b104758"),
    Jar("SLF4J", "2.0.17", "org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar", "7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832"),
)

/** [code] is the body of a class. It must compile from [since] on. */
data class Probe(val file: String, val row: String, val since: Int, val code: String)

fun java(row: String, since: Int, code: String) = Probe("java.md", row, since, code)

fun library(row: String, since: Int, code: String) = Probe("libraries.md", row, since, code)

val probes = listOf(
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
    java(
        "`Order::name`, `order::name`, `Order::new`", 8,
        "Function<Object, String> f() { return Object::toString; } Supplier<String> g(Object o) { return o::toString; } Supplier<Object> h() { return Object::new; }",
    ),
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
    java(
        "`catch (IOException \\| SQLException e)`", 8,
        "void f() { try { if (true) throw new IOException(); throw new java.sql.SQLException(); } catch (IOException | java.sql.SQLException e) { } }",
    ),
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
    library("`val`, `var` of Lombok", 10, "void f() { final var x = 1; var y = x; }"),
)

/** [code] is the body of a method that returns the result, or throws. */
data class Claim(val file: String, val row: String, val code: String, val expected: String)

val badFile = "Path p = Files.write(Files.createTempFile(\"bad\", \".txt\"), new byte[] {'a', (byte) 0xC3});\n"

val claimList = listOf(
    // java.md
    Claim("java.md", "`Objects.requireNonNullElse(x, fallback)`", "return t(() -> Objects.requireNonNullElse(null, null));", "NullPointerException"),
    Claim(
        "java.md", "`switch (o) { case A a",
        "Object o = null; return t(() -> switch (o) { case String s -> \"s\"; default -> \"d\"; }) + \" \" + (o instanceof String ? \"s\" : \"d\");",
        "NullPointerException d",
    ),
    Claim(
        "java.md", "| `record` |",
        "record Point(int x, int y) {} record Arr(int[] a) {}\n" +
            "return Point.class.getMethod(\"x\").getName() + \" \" + t(() -> Point.class.getMethod(\"getX\")) + \" \" + new Arr(new int[] {1}).equals(new Arr(new int[] {1}));",
        "x NoSuchMethodException false",
    ),
    Claim(
        "java.md", "| `List.of(a, b)` |",
        "return t(() -> List.of(\"a\", null)) + \" \" + t(() -> List.of(\"a\").contains(null)) + \" \" + t(() -> List.of(\"a\").add(\"b\"));",
        "NullPointerException NullPointerException UnsupportedOperationException",
    ),
    Claim("java.md", "`Map.of(k1, v1, k2, v2)`", "return t(() -> Map.of(\"a\", null));", "NullPointerException"),
    Claim("java.md", "`List.copyOf(list)`", "return t(() -> List.copyOf(Arrays.asList(\"a\", null)));", "NullPointerException"),
    Claim("java.md", "| `toList()` |", "return t(() -> Stream.of(1).toList().add(2)) + \" \" + Stream.of(1, null).toList();", "UnsupportedOperationException [1, null]"),
    Claim(
        "java.md", "`collect(Collectors.toUnmodifiableList())`",
        "return t(() -> Stream.of(1).collect(Collectors.toUnmodifiableList()).add(2)) + \" \" + t(() -> Stream.of(1, null).collect(Collectors.toUnmodifiableList()));",
        "UnsupportedOperationException NullPointerException",
    ),
    Claim(
        "java.md", "`map.get(k) != null ? map.get(k) : fallback`",
        "Map<String, String> m = new HashMap<>(); m.put(\"k\", null); return m.getOrDefault(\"k\", \"d\") + \" \" + (m.get(\"k\") != null ? m.get(\"k\") : \"d\");",
        "null d",
    ),
    Claim(
        "java.md", "`map.computeIfAbsent(k",
        "Map<String, List<String>> m = new HashMap<>(); m.put(\"k\", null);\n" +
            "String old = t(() -> { if (!m.containsKey(\"k\")) m.put(\"k\", new ArrayList<>()); m.get(\"k\").add(\"v\"); return \"ok\"; });\n" +
            "m.computeIfAbsent(\"k\", key -> new ArrayList<>()).add(\"v\"); return old + \" \" + m;",
        "NullPointerException {k=[v]}",
    ),
    Claim(
        "java.md", "`map.merge(k, 1, Integer::sum);`",
        "Map<String, Integer> m = new HashMap<>(); m.put(\"k\", null);\n" +
            "String old = t(() -> m.put(\"k\", m.getOrDefault(\"k\", 0) + 1)); m.merge(\"k\", 1, Integer::sum); return old + \" \" + m;",
        "NullPointerException {k=1}",
    ),
    Claim(
        "java.md", "`for (Item item : list)`",
        "List<Integer> a = new ArrayList<>(List.of(1)); for (int i = 0; i < a.size(); i++) { if (a.size() < 3) a.add(a.get(i)); }\n" +
            "List<Integer> b = new ArrayList<>(List.of(1));\n" +
            "return a + \" \" + t(() -> { for (Integer x : b) { if (b.size() < 3) b.add(x); } return b; });",
        "[1, 1, 1] ConcurrentModificationException",
    ),
    Claim(
        "java.md", "`list.getFirst()`, `list.getLast()`",
        "return t(() -> new ArrayList<>().get(0)) + \" \" + t(() -> new ArrayList<>().getFirst());",
        "IndexOutOfBoundsException NoSuchElementException",
    ),
    Claim("java.md", "`list.reversed()`", "List<Integer> l = new ArrayList<>(List.of(1, 2)); List<Integer> r = l.reversed(); l.add(3); return r;", "[3, 2, 1]"),
    Claim(
        "java.md", "`anyMatch(p)`",
        "int[] n = {0}; long c = Stream.of(1, 2, 3).filter(x -> { n[0]++; return x > 0; }).count(); int before = n[0]; n[0] = 0;\n" +
            "Stream.of(1, 2, 3).anyMatch(x -> { n[0]++; return x > 0; }); return before + \" \" + n[0];",
        "3 1",
    ),
    Claim(
        "java.md", "`Order::name`, `order::name`, `Order::new`",
        "String s = null;\n" +
            "return t(() -> { Supplier<Integer> x = () -> s.length(); return \"ok\"; }) + \" \" + t(() -> { Supplier<Integer> x = s::length; return \"ok\"; });",
        "ok NullPointerException",
    ),
    Claim(
        "java.md", "| A lambda |",
        "class Outer {\n" +
            "  String anonymous() { return new Supplier<String>() { public String get() { return this.getClass().getSimpleName(); } }.get(); }\n" +
            "  String lambda() { Supplier<String> s = () -> this.getClass().getSimpleName(); return s.get(); }\n" +
            "}\n" +
            "return \"[\" + new Outer().anonymous() + \"] \" + new Outer().lambda();",
        "[] Outer",
    ),
    Claim(
        "java.md", "`opt.orElse(other)`",
        "int[] n = {0}; Supplier<String> s = () -> { n[0]++; return \"x\"; };\n" +
            "Optional.of(\"a\").orElse(s.get()); int a = n[0]; Optional.of(\"a\").orElseGet(s); return a + \" \" + (n[0] - a);",
        "1 0",
    ),
    Claim(
        "java.md", "`s.isBlank()`",
        "return \"\\u2003\".trim().isEmpty() + \" \" + \"\\u2003\".isBlank() + \" \" + \"\\u0001\".trim().isEmpty() + \" \" + \"\\u0001\".isBlank();",
        "false true true false",
    ),
    Claim(
        "java.md", "`s.strip()`",
        "return \"\\u2003x\".strip() + \" \" + \"\\u2003x\".trim().length() + \" \" + \"\\u00A0x\".strip().length() + \" \" + \"\\u00A0x\".trim().length();",
        "x 2 2 2",
    ),
    Claim(
        "java.md", "A text block",
        "String text = \"\"\"\n        a  \n        b\n        \"\"\";\nreturn text.replace(\"\\n\", \"|\").replace(\" \", \"_\");",
        "a|b|",
    ),
    Claim(
        "java.md", "`Files.readString(path)`",
        badFile + "return t(() -> Files.readString(p)) + \" \" + new String(Files.readAllBytes(p), StandardCharsets.UTF_8).equals(\"a\\uFFFD\");",
        "MalformedInputException true",
    ),
    Claim("java.md", "`Math.clamp(value, min, max)`", "return t(() -> Math.clamp(5, 10, 1)) + \" \" + Math.max(10, Math.min(1, 5));", "IllegalArgumentException 10"),
    Claim(
        "java.md", "`try (resource) { ... }`",
        "class R implements AutoCloseable { public void close() { throw new IllegalStateException(); } }\n" +
            "String old = t(() -> { R r = new R(); try { throw new IllegalArgumentException(); } finally { r.close(); } });\n" +
            "String now = t(() -> { R r = new R(); try (r) { throw new IllegalArgumentException(); } catch (IllegalArgumentException e) { return \"IllegalArgumentException+\" + e.getSuppressed()[0].getClass().getSimpleName(); } });\n" +
            "return old + \" \" + now;",
        "IllegalStateException IllegalArgumentException+IllegalStateException",
    ),
    Claim(
        "java.md", "`try (ExecutorService executor = ...)",
        "AtomicBoolean first = new AtomicBoolean(), second = new AtomicBoolean();\n" +
            "ExecutorService a = Executors.newSingleThreadExecutor(); a.submit(() -> { Thread.sleep(300); first.set(true); return null; }); a.shutdown();\n" +
            "boolean afterShutdown = first.get(); a.awaitTermination(5, TimeUnit.SECONDS);\n" +
            "try (ExecutorService b = Executors.newSingleThreadExecutor()) { b.submit(() -> { Thread.sleep(300); second.set(true); return null; }); }\n" +
            "return afterShutdown + \" \" + second.get();",
        "false true",
    ),
    Claim("java.md", "`Objects.hash(a, b)`", "return (31 * \"a\".hashCode() + \"b\".hashCode()) + \" \" + Objects.hash(\"a\", \"b\");", "3105 4066"),
    // libraries.md
    Claim(
        "libraries.md", "`new ArrayList<>(List.of(a, b))`",
        "return com.google.common.collect.Lists.newArrayList(\"a\", null) + \" \" + t(() -> new ArrayList<>(List.of(\"a\", null)));",
        "[a, null] NullPointerException",
    ),
    Claim(
        "libraries.md", "| `ImmutableList.copyOf(list)` |",
        "return t(() -> com.google.common.collect.ImmutableList.copyOf(Arrays.asList(\"a\", null))) + \" \" + t(() -> List.copyOf(Arrays.asList(\"a\", null)));",
        "NullPointerException NullPointerException",
    ),
    Claim("libraries.md", "`Set.of(a, b)`", "return com.google.common.collect.ImmutableSet.of(\"e\", \"d\", \"c\", \"b\", \"a\");", "[e, d, c, b, a]"),
    Claim(
        "libraries.md", "`Map.of(k1, v1, k2, v2)`",
        "return com.google.common.collect.ImmutableMap.of(\"e\", 1, \"d\", 2, \"c\", 3, \"b\", 4, \"a\", 5).keySet();", "[e, d, c, b, a]",
    ),
    Claim(
        "libraries.md", "`java.util.Objects.equals(a, b)`",
        "return (com.google.common.base.Objects.hashCode(\"a\", \"b\") == Objects.hash(\"a\", \"b\")) + \" \" + (com.google.common.base.Objects.equal(null, null) == Objects.equals(null, null));",
        "true true",
    ),
    Claim(
        "libraries.md", "| `MoreObjects.firstNonNull(a, b)` |",
        "return t(() -> com.google.common.base.MoreObjects.firstNonNull(null, null)) + \" \" + t(() -> Objects.requireNonNullElse(null, null));",
        "NullPointerException NullPointerException",
    ),
    Claim(
        "libraries.md", "`Preconditions.checkNotNull",
        "return message(() -> com.google.common.base.Preconditions.checkNotNull(null, \"no order %s\", 7)) + \" | \" + message(() -> Objects.requireNonNull(null, \"no order %s\"));",
        "no order 7 | no order %s",
    ),
    Claim(
        "libraries.md", "`Joiner.on",
        "return t(() -> com.google.common.base.Joiner.on(\",\").join(Arrays.asList(\"a\", null))) + \" \" + String.join(\",\", Arrays.asList(\"a\", null));",
        "NullPointerException a,null",
    ),
    Claim(
        "libraries.md", "`Files.asCharSource",
        badFile + "return com.google.common.io.Files.asCharSource(p.toFile(), StandardCharsets.UTF_8).read().equals(\"a\\uFFFD\") + \" \" + t(() -> Files.readString(p));",
        "true MalformedInputException",
    ),
    Claim(
        "libraries.md", "Guava `Optional`",
        "return t(() -> com.google.common.base.Optional.of(\"a\").transform(x -> null)) + \" \" + Optional.of(\"a\").map(x -> null);",
        "NullPointerException Optional.empty",
    ),
    Claim(
        "libraries.md", "| `StringUtils.isBlank(s)` | `s == null",
        "boolean same = true; for (String s : new String[] {\" \", \"\\t\", \"\\u2003\", \"\\u00A0\", \"\\u0001\"}) same &= org.apache.commons.lang3.StringUtils.isBlank(s) == s.isBlank();\n" +
            "return same;",
        "true",
    ),
    Claim(
        "libraries.md", "`StringUtils.trim(s)`",
        "String s = null; return org.apache.commons.lang3.StringUtils.trim(s) + \" \" + t(() -> s.trim());", "null NullPointerException",
    ),
    Claim(
        "libraries.md", "`StringUtils.join(list, \",\")`",
        "List<String> l = Arrays.asList(\"a\", null, \"b\"); return org.apache.commons.lang3.StringUtils.join(l, \",\") + \" \" + String.join(\",\", l);",
        "a,,b a,null,b",
    ),
    Claim(
        "libraries.md", "`StringUtils.equals(a, b)`",
        "return org.apache.commons.lang3.StringUtils.equals(\"a\", new StringBuilder(\"a\")) + \" \" + Objects.equals(\"a\", new StringBuilder(\"a\"));",
        "true false",
    ),
    Claim(
        "libraries.md", "`ObjectUtils.defaultIfNull",
        "return t(() -> org.apache.commons.lang3.ObjectUtils.defaultIfNull(null, null)) + \" \" + t(() -> org.apache.commons.lang3.ObjectUtils.firstNonNull(null, null)) + \" \" + t(() -> Objects.requireNonNullElse(null, null));",
        "null null NullPointerException",
    ),
    Claim(
        "libraries.md", "`Validate.notNull",
        "return message(() -> org.apache.commons.lang3.Validate.notNull(null, \"no order %s\", 7)) + \" | \" + message(() -> Objects.requireNonNull(null, \"no order %s\"));",
        "no order 7 | no order %s",
    ),
    Claim(
        "libraries.md", "`IOUtils.toString(in, UTF_8)`",
        badFile + "try (InputStream in = Files.newInputStream(p)) { return org.apache.commons.io.IOUtils.toString(in, StandardCharsets.UTF_8).equals(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)); }",
        "true",
    ),
    Claim(
        "libraries.md", "| `FileUtils.readFileToString(file, UTF_8)` | `Files.readString(path)`",
        badFile + "return org.apache.commons.io.FileUtils.readFileToString(p.toFile(), StandardCharsets.UTF_8).equals(\"a\\uFFFD\") + \" \" + t(() -> Files.readString(p));",
        "true MalformedInputException",
    ),
    Claim(
        "libraries.md", "| `FileUtils.writeStringToFile(file, s, UTF_8)` | `Files.writeString",
        "Path d = Files.createTempDirectory(\"write\");\n" +
            "return t(() -> { org.apache.commons.io.FileUtils.writeStringToFile(d.resolve(\"x/y.txt\").toFile(), \"a\", StandardCharsets.UTF_8); return \"ok\"; }) + \" \" + t(() -> Files.writeString(d.resolve(\"z/y.txt\"), \"a\"));",
        "ok NoSuchFileException",
    ),
    Claim(
        "libraries.md", "`IOUtils.closeQuietly(x)`",
        "Closeable c = () -> { throw new IOException(\"close\"); };\n" +
            "return t(() -> { org.apache.commons.io.IOUtils.closeQuietly(c); return \"ok\"; }) + \" \" + t(() -> { try (Closeable r = c) { } return \"ok\"; });",
        "ok IOException",
    ),
    Claim(
        "libraries.md", "`@Value` class",
        "record Point(int x, int y) {} return new Point(1, 2) + \" \" + t(() -> Point.class.getMethod(\"getX\"));",
        "Point[x=1, y=2] NoSuchMethodException",
    ),
)

/** The row whose difference the separate-compilation check below proves. */
val switchRowText = "A `switch` expression"

val imports = "import java.io.*; import java.nio.charset.*; import java.nio.file.*; import java.util.*; " +
    "import java.util.concurrent.*; import java.util.concurrent.atomic.*; import java.util.function.*; import java.util.stream.*;\n"

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

/** OpenRewrite recipes and options, PMD rules, Error Prone checks. */
fun tools() {
    val all = Files.walk(skill).use { files ->
        files.filter { it.toString().endsWith(".md") }.toList().joinToString("") { it.readText() + "\n" }
    }

    val artifacts = mapOf(
        "rewrite-static-analysis" to "org/openrewrite/recipe/rewrite-static-analysis",
        "rewrite-migrate-java" to "org/openrewrite/recipe/rewrite-migrate-java",
        "rewrite-java" to "org/openrewrite/rewrite-java",
    )
    val recipes = artifacts.mapValues { recipes(it.value) }
    val known = recipes.values.flatten().toSet()
    val recipe = Regex("`(org\\.openrewrite\\.[\\w.]+\\.[A-Z]\\w*)`")
    recipe.findAll(all).forEach { check(it.groupValues[1] in known, "No recipe ${it.groupValues[1]}") }
    for (row in table(skill.resolve("references/java.md"), "Pattern")) {
        val artifact = row[2].replace("`", "")
        recipe.findAll(row[1]).forEach { check(it.groupValues[1] in recipes[artifact].orEmpty(), "${it.groupValues[1]} is not in $artifact") }
    }
    val migrate = jar("org/openrewrite/recipe/rewrite-migrate-java")
    check(classContains(migrate, "org/openrewrite/java/migrate/util/ReplaceStreamCollectWithToList.class", "convertToList"), "ReplaceStreamCollectWithToList has no option convertToList")
    check(classContains(migrate, "org/openrewrite/java/migrate/lombok/LombokValueToRecord.class", "useExactToString"), "LombokValueToRecord has no option useExactToString")

    // javac has no lint category for unused code.
    val help = ByteArrayOutputStream()
    ToolProvider.getSystemJavaCompiler().run(null, PrintStream(help), PrintStream(help), "--help-lint")
    val lint = help.toString(Charsets.UTF_8)
    check("deprecation" in lint && "unused" !in lint.lowercase(Locale.ROOT), "javac --help-lint should list no category for unused code")

    // PMD rules in their categories, and no command-line property for rulesets.
    val unused = skill.resolve("references/unused.md").readText()
    val pmd = jar("net/sourceforge/pmd/pmd-java")
    var rules = 0
    for (group in Regex("((?:`\\w+`, )*`\\w+`) in `(category/java/\\w+\\.xml)`").findAll(unused)) {
        val xml = entryText(pmd, group.groupValues[2])
        for (name in Regex("`(\\w+)`").findAll(group.groupValues[1]).map { it.groupValues[1] }) {
            rules++
            check("<rule name=\"$name\"" in xml, "PMD has no rule $name in ${group.groupValues[2]}")
        }
    }
    check(rules >= 6, "unused.md should name the PMD rules with their categories")
    val pluginXml = entryText(jar("org/apache/maven/plugins/maven-pmd-plugin"), "META-INF/maven/plugin.xml")
    check(!Regex("""<rulesets [^>]*>\$\{""").containsMatchIn(pluginXml), "maven-pmd-plugin now has a property for rulesets")

    // Error Prone checks, and the JDK that each version needs to run.
    val errorProneRow = Regex("\\| Error Prone \\|([^|]*)\\|").find(unused)
    check(errorProneRow != null, "unused.md should have a row for Error Prone")
    val newest = jar("com/google/errorprone/error_prone_core")
    for (name in Regex("`(\\w+)`").findAll(errorProneRow!!.groupValues[1]).map { it.groupValues[1] }) {
        check(classMajor(newest, "com/google/errorprone/bugpatterns/$name.class") > 0, "Error Prone has no check $name")
    }
    check("Error Prone 2.32 to 2.42 runs on JDK 17 or newer, 2.43 and later on JDK 21 or newer" in unused, "unused.md should name the JDK versions of Error Prone")
    val probe = "com/google/errorprone/bugpatterns/UnusedVariable.class"
    check(classMajor(errorProne("2.31.0"), probe) < 61, "Error Prone 2.31.0 should run on JDK 11")
    check(classMajor(errorProne("2.32.0"), probe) == 61, "Error Prone 2.32.0 should need JDK 17")
    check(classMajor(errorProne("2.42.0"), probe) == 61, "Error Prone 2.42.0 should need JDK 17")
    check(classMajor(errorProne("2.43.0"), probe) == 65, "Error Prone 2.43.0 should need JDK 21")
    check(classMajor(newest, probe) == 65, "The newest Error Prone needs another JDK than 21: update unused.md")
}

fun errorProne(version: String): Path = download("com/google/errorprone/error_prone_core/$version/error_prone_core-$version.jar")

/** PMD 7.31 moved its rulesets under META-INF/pmd/, and still finds them by the old path. */
fun entryText(jar: Path, entry: String): String = ZipFile(jar.toFile()).use { zip ->
    val found = zip.getEntry(entry) ?: zip.getEntry("META-INF/pmd/$entry")
        ?: throw IllegalStateException("${jar.fileName} has no $entry")
    String(zip.getInputStream(found).readAllBytes(), Charsets.UTF_8)
}

val probeFile = Regex("""P(\d+)\.java""")

/** The probe ids that do not compile. One broken file can hide errors in others, so repeat until nothing fails. */
fun failing(sources: Map<Int, Path>, release: Int, classPath: String, out: Path): Set<Int> {
    val failed = TreeSet<Int>()
    while (true) {
        val files = sources.filterKeys { it !in failed }.values.toList()
        val errors = compile(files, release, classPath, out)
        if (errors.isEmpty()) return failed
        val before = failed.size
        for (error in errors) probeFile.find(error)?.let { failed += it.groupValues[1].toInt() }
        if (failed.size == before) throw IllegalStateException("javac failed for release $release: $errors")
    }
}

/** Compiles with --release, or for this JDK when [release] is null. Returns the errors. */
fun compile(files: List<Path>, release: Int?, classPath: String, out: Path): List<String> {
    Files.createDirectories(out)
    val compiler = ToolProvider.getSystemJavaCompiler()
    val diagnostics = DiagnosticCollector<JavaFileObject>()
    compiler.getStandardFileManager(diagnostics, Locale.ROOT, Charsets.UTF_8).use { manager ->
        val options = mutableListOf("-d", out.toString(), "-cp", classPath, "-Xlint:-options", "-nowarn", "-Xmaxerrs", "10000")
        if (release != null) options += listOf("--release", release.toString())
        compiler.getTask(null, manager, diagnostics, options, null, manager.getJavaFileObjectsFromPaths(files)).call()
    }
    return diagnostics.diagnostics.filter { it.kind == Diagnostic.Kind.ERROR }
        .map { (if (it.source == null) "" else "${Path.of(it.source.toUri()).fileName}: ") + it.getMessage(Locale.ROOT) }
}

/** Compiles an enum with A and B and a switch over it, then compiles the enum again with C, and calls the switch with C. */
fun enumSwitch(dir: Path, release: Int): String {
    val v1 = Files.createDirectories(dir.resolve("v1")).resolve("E.java").also { it.writeText("public enum E { A, B }\n") }
    val v2 = Files.createDirectories(dir.resolve("v2")).resolve("E.java").also { it.writeText("public enum E { A, B, C }\n") }
    val s = dir.resolve("S.java").also {
        it.writeText(
            """
            public class S {
                static String statement(E e) { String r = "none"; switch (e) { case A: r = "a"; break; case B: r = "b"; break; } return r; }
                static String expression(E e) { return switch (e) { case A -> "a"; case B -> "b"; }; }
                public static String run() {
                    String result = statement(E.valueOf("C"));
                    try { return result + " " + expression(E.valueOf("C")); } catch (Throwable t) { return result + " " + t.getClass().getSimpleName(); }
                }
            }
            """.trimIndent() + "\n",
        )
    }
    val out = dir.resolve("out")
    val errors = compile(listOf(v1, s), release, "", out) + compile(listOf(v2), release, "", out)
    if (errors.isNotEmpty()) return "compile errors $errors"
    return URLClassLoader(arrayOf(out.toUri().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
        loader.loadClass("S").getMethod("run").invoke(null) as String
    }
}

/** Rows of the tables whose header starts with Find, Library call or Lombok; libraries.md only up to "In Kotlin". */
fun patternRows(file: Path): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var inside = false
    for (line in file.readLines()) {
        if (line == "## In Kotlin") break
        if (line.startsWith("| Find |") || line.startsWith("| Library call |") || line.startsWith("| Lombok |")) {
            inside = true
        } else if (inside && line.startsWith("|---")) {
            continue
        } else if (inside && line.startsWith("|")) {
            val cells = cells(line)
            rows += listOf(line, cells[0], cells[2], cells[3])
        } else {
            inside = false
        }
    }
    return rows
}

fun table(file: Path, header: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var inside = false
    for (line in file.readLines()) {
        if (line.startsWith("| $header |")) {
            inside = true
        } else if (inside && line.startsWith("|---")) {
            continue
        } else if (inside && line.startsWith("|")) {
            rows += cells(line)
        } else if (inside) {
            break
        }
    }
    return rows
}

fun cells(line: String): List<String> = line.substring(1, line.length - 1).split(Regex("""(?<!\\)\|""")).map { it.trim() }

/** The one row of [file] that contains [text], as the line, "find", "since" and "behaves differently". */
fun row(rows: Map<String, List<List<String>>>, file: String, text: String): List<String>? {
    val found = rows.getValue(file).filter { text in it[0] }
    check(found.size == 1, "${found.size} rows of $file contain $text")
    return if (found.size == 1) found[0] else null
}

val yamlName = Regex("(?m)^name: (\\S+)")

fun recipes(artifact: String): Set<String> {
    val names = TreeSet<String>()
    ZipFile(jar(artifact).toFile()).use { zip ->
        for (entry in zip.entries()) {
            val path = entry.name
            if (path.endsWith(".class") && '$' !in path) names += path.replace('/', '.').replace(".class", "")
            if (path.startsWith("META-INF/rewrite/") && path.endsWith(".yml")) {
                yamlName.findAll(String(zip.getInputStream(entry).readAllBytes(), Charsets.UTF_8)).forEach { names += it.groupValues[1] }
            }
        }
    }
    return names
}

fun classContains(jar: Path, entry: String, text: String): Boolean = ZipFile(jar.toFile()).use { zip ->
    val found = zip.getEntry(entry)
    found != null && String(zip.getInputStream(found).readAllBytes(), Charsets.ISO_8859_1).contains(text)
}

/** The class-file major version, or 0 when the class is missing. */
fun classMajor(jar: Path, entry: String): Int = ZipFile(jar.toFile()).use { zip ->
    val found = zip.getEntry(entry) ?: return 0
    val bytes = zip.getInputStream(found).readNBytes(8)
    ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
}

/** The newest release of an artifact. */
fun jar(artifact: String): Path {
    val metadata = download("$artifact/maven-metadata.xml").readText()
    val release = Regex("<release>([^<]+)</release>").find(metadata)?.groupValues?.get(1) ?: throw IllegalStateException("No release of $artifact")
    val name = artifact.substringAfterLast('/')
    return download("$artifact/$release/$name-$release.jar")
}

fun verified(jar: Jar): Path {
    val file = download(jar.path)
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    if (digest != jar.sha256) throw IOException("Wrong SHA-256 for $file: $digest")
    return file
}

/** Metadata is loaded again once a day; everything else is kept. */
fun download(path: String): Path {
    val target = cache.resolve(path.replace('/', '_'))
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    val part = Files.createTempFile(cache, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

val jdk = Runtime.version().feature()
if (jdk < 25) {
    System.err.println("Run this with JDK 25 or newer, not $jdk.")
    exitProcess(2)
}
Files.createDirectories(cache)
val libraries = libraryJars.map { verified(it) }
val classPath = libraries.joinToString(File.pathSeparator)
val work: Path = Files.createTempDirectory("simplify-java")

// Rows of the pattern tables.
val rows = mapOf(
    "java.md" to patternRows(skill.resolve("references/java.md")),
    "libraries.md" to patternRows(skill.resolve("references/libraries.md")),
)
val probed = HashSet<List<String>>()
val claimed = HashSet<List<String>>()

// Probes: compile with "since" and the release before.
val sources = TreeMap<Int, Path>()
for (id in probes.indices) {
    sources[id] = work.resolve("P$id.java").also { it.writeText(imports + "class P$id {\n${probes[id].code}\n}\n") }
}
val releases = TreeSet<Int>()
for (probe in probes) {
    releases += probe.since
    if (probe.since > 8) releases += probe.since - 1
}
val failures = releases.associateWith { failing(sources, it, classPath, work.resolve("out-$it")) }
for (id in probes.indices) {
    val probe = probes[id]
    val row = row(rows, probe.file, probe.row) ?: continue
    probed += row
    check(row[2] == probe.since.toString(), "${probe.file} says ${row[2]}, the probe ${probe.since}: ${probe.row}")
    check(id !in failures.getValue(probe.since), "Should compile with --release ${probe.since}: ${probe.row}")
    if (probe.since > 8) check(id in failures.getValue(probe.since - 1), "Should not compile with --release ${probe.since - 1}: ${probe.row}")
}

// Claims: run each one on this JDK.
val claimSource = StringBuilder(
    imports + "public class Claims {\n" +
        "  static String t(Callable<?> c) { try { return String.valueOf(c.call()); } catch (Throwable e) { return e.getClass().getSimpleName(); } }\n" +
        "  static String message(Callable<?> c) { try { c.call(); return \"-\"; } catch (Throwable e) { return e.getMessage(); } }\n",
)
for (id in claimList.indices) claimSource.append("  public static Object c").append(id).append("() throws Throwable {\n").append(claimList[id].code).append("\n  }\n")
val claimDir: Path = Files.createDirectories(work.resolve("claims"))
val claimFile = claimDir.resolve("Claims.java").also { it.writeText(claimSource.append("}\n").toString()) }
val claimErrors = compile(listOf(claimFile), null, classPath, claimDir)
if (claimErrors.isNotEmpty()) throw IllegalStateException("The claims do not compile:\n" + claimErrors.joinToString("\n"))
val urls = listOf(claimDir.toUri().toURL()) + libraries.map { it.toUri().toURL() }
URLClassLoader(urls.toTypedArray<URL>(), ClassLoader.getPlatformClassLoader()).use { loader ->
    val type = loader.loadClass("Claims")
    for (id in claimList.indices) {
        val claim = claimList[id]
        row(rows, claim.file, claim.row)?.let { claimed += it }
        val actual = try {
            type.getMethod("c$id").invoke(null).toString()
        } catch (e: InvocationTargetException) {
            "threw ${e.cause}"
        }
        check(actual == claim.expected, "${claim.file}, ${claim.row}: expected ${claim.expected}, got $actual")
    }
}

// The switch expression over an enum that gets a new constant after the switch was compiled.
row(rows, "java.md", switchRowText)?.let { claimed += it }
for (release in listOf(14, 17, 21, 25)) {
    val expected = if (release < 21) "none IncompatibleClassChangeError" else "none MatchException"
    val actual = enumSwitch(work.resolve("switch-$release"), release)
    check(actual == expected, "Enum switch compiled for $release: expected $expected, got $actual")
}

// Every row has a probe; every difference has a claim or a link.
rows.forEach { (file, list) ->
    list.forEach { row ->
        check(row in probed, "No probe for this row of $file: ${row[1]}")
        val difference = row.last()
        check(difference.startsWith("Nothing") || row in claimed || "](http" in difference, "No claim and no source for the difference in $file: ${row[1]}")
    }
}

// Java blocks.
var blocks = 0
val block = Regex("```java\\n(// java: (\\d+)\\n.*?)```", RegexOption.DOT_MATCHES_ALL)
val markdown = Files.walk(skill).use { files -> files.filter { it.toString().endsWith(".md") }.sorted().toList() }
for (file in markdown) {
    for (match in block.findAll(file.readText())) {
        blocks++
        val dir = Files.createDirectories(work.resolve("block-$blocks"))
        val name = Regex("class (\\w+)").find(match.groupValues[1])!!.groupValues[1]
        val source = dir.resolve("$name.java").also { it.writeText(match.groupValues[1]) }
        for (release in listOf(match.groupValues[2].toInt(), jdk)) {
            val blockErrors = compile(listOf(source), release, classPath, dir.resolve("out-$release"))
            check(blockErrors.isEmpty(), "$file, block $blocks should compile with --release $release: $blockErrors")
        }
    }
}

// Libraries named in libraries.md.
val libraryText = skill.resolve("references/libraries.md").readText()
for (jar in libraryJars.subList(0, 3)) check("${jar.name} ${jar.version}" in libraryText, "libraries.md should name ${jar.name} ${jar.version}")

tools()

problems.forEach(::println)
println("${probes.size} probes, ${claimList.size} claims, $blocks blocks, $checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
