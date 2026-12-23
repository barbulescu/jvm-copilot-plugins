import java.io.IOException;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * Checks the simplify-dependencies skill against Maven Central. Run from the repository root with JDK 21 or newer:
 * {@code java tests/simplify/VerifyDependencies.java}
 *
 * <p>It downloads POMs and JARs and keeps them in the temp directory. It only reads them; the one exception is the ASM
 * class {@code Opcodes}, which it loads without running any of its code, to read its constants.
 *
 * <ul>
 *   <li>The version table: the ASM version that each maven-dependency-plugin version uses, the newest Java version that ASM
 *       reads, and the Spring Boot lines whose parent manages that plugin version.
 *   <li>The ASM table, the parameters and the version that added each one, the Maven version that 3.7.0 needs, and the
 *       report section that 3.3.0 added.
 *   <li>The command in the skill uses the newest version of the table, and the version for older Maven needs less.
 *   <li>Every OpenRewrite recipe that the skill names exists.
 * </ul>
 */
class VerifyDependencies {
    static final Path SKILL = Path.of("plugins/simplify/skills/simplify-dependencies");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final String PLUGIN = "org/apache/maven/plugins/maven-dependency-plugin";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify");
    static final List<String> BOOT_LINES = List.of("2.0", "2.1", "2.2", "2.3", "2.4", "2.5", "2.6", "2.7",
            "3.0", "3.1", "3.2", "3.3", "3.4", "3.5", "4.0", "4.1", "4.2");
    static final Map<String, String> BOOT_PATCH = new LinkedHashMap<>();
    static final List<String> PROBLEMS = new ArrayList<>();
    static final List<String> NOTES = new ArrayList<>();
    static int checks;

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        var analyze = SKILL.resolve("references/analyze.md");
        var skill = Files.readString(SKILL.resolve("SKILL.md"));

        var releases = versions(PLUGIN).stream().filter(v -> v.startsWith("3.")).toList();
        var bootVersions = bootVersions();

        // The version table.
        var table = table(analyze, "maven-dependency-plugin");
        var listed = new ArrayList<String>();
        for (var row : table) {
            var version = row.get(0);
            listed.add(version);
            check(releases.contains(version), "maven-dependency-plugin " + version + " does not exist");
            var newestPatch = releases.stream().filter(v -> minor(v).equals(minor(version))).reduce((a, b) -> b).orElse(version);
            if (!newestPatch.equals(version)) NOTES.add("NOTE: maven-dependency-plugin " + newestPatch + " is newer than " + version);
            int java = maxJava(asmOf(version));
            check(row.get(1).equals(String.valueOf(java)),
                    "maven-dependency-plugin " + version + " reads up to Java " + java + ", the table says " + row.get(1));
            var lines = new TreeSet<String>();
            bootVersions.forEach((line, plugin) -> { if (plugin.equals(version)) lines.add(line); });
            check(lines.equals(expand(row.get(2))),
                    "Spring Boot parents with maven-dependency-plugin " + version + ": " + lines + ", the table says " + row.get(2));
        }
        releases.stream().map(VerifyDependencies::minor).distinct()
                .filter(minor -> listed.stream().noneMatch(v -> minor(v).equals(minor)))
                .forEach(minor -> NOTES.add("NOTE: maven-dependency-plugin " + minor + " is not in the version table"));
        bootVersions.values().stream().filter(v -> !listed.contains(v)).distinct()
                .forEach(v -> PROBLEMS.add("A Spring Boot parent uses maven-dependency-plugin " + v + ", which is not in the table"));

        // Maven requirement and the command in the skill.
        check("3.6.3".equals(requiredMaven("3.7.0")), "maven-dependency-plugin 3.7.0 should need Maven 3.6.3");
        check(!"3.6.3".equals(requiredMaven("3.6.1")), "maven-dependency-plugin 3.6.1 should need less than Maven 3.6.3");
        var newest = listed.getLast();
        check(skill.contains("maven-dependency-plugin:" + newest + ":analyze-only"), "The command in SKILL.md should use " + newest);
        check(skill.contains("reads Java up to " + table.getLast().get(1)), "SKILL.md should say that " + newest + " reads Java up to " + table.getLast().get(1));
        check(skill.contains("Version " + newest + " needs Maven " + requiredMaven(newest)), "SKILL.md should say that " + newest + " needs Maven " + requiredMaven(newest));
        var older = row(table, "3.6.1");
        check(skill.contains("use 3.6.1, which reads Java up to " + older.get(1)), "SKILL.md should say that 3.6.1 reads Java up to " + older.get(1));

        // The report section for test-only dependencies.
        var section = "Non-test scoped test only dependencies found";
        String firstWithSection = null;
        for (var version : releases) {
            if (jarContains(pluginJar(version), section)) {
                firstWithSection = version;
                break;
            }
        }
        check(skill.contains("Reported from " + firstWithSection + " |"), "SKILL.md should say that " + firstWithSection + " added \"" + section + "\"");

        // Overriding the version through the Spring Boot parent.
        var bootPatch = BOOT_PATCH.get(bootVersions.lastKey());
        var boot = Files.readString(download("org/springframework/boot/spring-boot-dependencies/" + bootPatch
                + "/spring-boot-dependencies-" + bootPatch + ".pom"));
        check(boot.contains("<version>${maven-dependency-plugin.version}</version>"),
                "spring-boot-dependencies should manage the plugin with the property maven-dependency-plugin.version");

        // The ASM table.
        for (var row : table(analyze, "ASM")) {
            int java = maxJava(row.get(0));
            check(row.get(1).equals(String.valueOf(java)), "ASM " + row.get(0) + " reads up to Java " + java + ", the table says " + row.get(1));
        }

        // Parameters.
        var parameters = new LinkedHashMap<String, Set<String>>();
        for (var version : releases) parameters.put(version, parameters(version));
        for (var row : table(analyze, "Parameter")) {
            for (var name : names(row.get(0))) {
                var first = parameters.entrySet().stream().filter(e -> e.getValue().contains(name)).map(Map.Entry::getKey).findFirst();
                check(first.isPresent() && first.get().equals(row.get(1)),
                        "The parameter " + name + " came with " + first.orElse("no version") + ", the table says " + row.get(1));
            }
        }

        // OpenRewrite recipes.
        var recipes = recipes(List.of("org/openrewrite/rewrite-maven"));
        try (Stream<Path> files = Files.walk(SKILL)) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                var matcher = Pattern.compile("`(org\\.openrewrite\\.[\\w.]+\\.[A-Z]\\w*)`").matcher(Files.readString(file));
                while (matcher.find()) check(recipes.contains(matcher.group(1)), "No recipe " + matcher.group(1) + " in " + file);
            }
        }

        NOTES.forEach(System.out::println);
        PROBLEMS.forEach(System.out::println);
        System.out.println(checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    static String minor(String version) {
        var parts = version.split("\\.");
        return parts[0] + "." + parts[1];
    }

    /** "2.1 to 2.5", "2.7, 3.0" or an empty cell, as a set of Spring Boot lines. */
    static Set<String> expand(String cell) {
        var lines = new TreeSet<String>();
        for (var part : cell.isBlank() ? new String[0] : cell.split(", ")) {
            var range = part.split(" to ");
            int from = BOOT_LINES.indexOf(range[0]), to = BOOT_LINES.indexOf(range[range.length - 1]);
            if (from < 0 || to < 0) throw new IllegalArgumentException("Unknown Spring Boot line in " + cell);
            lines.addAll(BOOT_LINES.subList(from, to + 1));
        }
        return lines;
    }

    static List<String> names(String cell) {
        var names = new ArrayList<String>();
        Pattern.compile("`(\\w+)`").matcher(cell).results().forEach(m -> names.add(m.group(1)));
        return names;
    }

    /** The newest patch of each Spring Boot line, sorted by line, to the version of maven-dependency-plugin it manages. */
    static java.util.TreeMap<String, String> bootVersions() throws Exception {
        var all = versions("org/springframework/boot/spring-boot-dependencies");
        var result = new java.util.TreeMap<String, String>(Comparator.comparingInt(BOOT_LINES::indexOf));
        for (var line : BOOT_LINES) {
            var version = all.stream().filter(v -> v.matches(Pattern.quote(line) + "\\.\\d+(\\.RELEASE)?"))
                    .max(Comparator.comparingInt(v -> Integer.parseInt(v.split("\\.")[2]))).orElseThrow();
            var pom = Files.readString(download("org/springframework/boot/spring-boot-dependencies/" + version
                    + "/spring-boot-dependencies-" + version + ".pom"));
            result.put(line, property(pom, "maven-dependency-plugin.version"));
            BOOT_PATCH.put(line, version);
        }
        return result;
    }

    /** Recipe names: Java recipe classes and declarative recipes in META-INF/rewrite. */
    static Set<String> recipes(List<String> artifacts) throws Exception {
        var names = new TreeSet<String>();
        for (var artifact : artifacts) {
            var version = release(artifact);
            var name = artifact.substring(artifact.lastIndexOf('/') + 1);
            try (var zip = new ZipFile(download(artifact + "/" + version + "/" + name + "-" + version + ".jar").toFile())) {
                for (var entry : java.util.Collections.list(zip.entries())) {
                    var path = entry.getName();
                    if (path.endsWith(".class") && !path.contains("$")) names.add(path.replace('/', '.').replace(".class", ""));
                    if (path.startsWith("META-INF/rewrite/") && path.endsWith(".yml")) {
                        Pattern.compile("(?m)^name: (\\S+)").matcher(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8))
                                .results().forEach(m -> names.add(m.group(1)));
                    }
                }
            }
        }
        return names;
    }

    /** The ASM version that a plugin version uses: its own dependency on ASM, else the one of maven-dependency-analyzer. */
    static String asmOf(String plugin) throws Exception {
        var pom = Files.readString(download(PLUGIN + "/" + plugin + "/maven-dependency-plugin-" + plugin + ".pom"));
        var own = dependency(pom, "org.ow2.asm", "asm");
        if (own != null) return own;
        var analyzer = dependency(pom, "org.apache.maven.shared", "maven-dependency-analyzer");
        var analyzerPom = Files.readString(download("org/apache/maven/shared/maven-dependency-analyzer/" + analyzer
                + "/maven-dependency-analyzer-" + analyzer + ".pom"));
        return dependency(analyzerPom, "org.ow2.asm", "asm");
    }

    /** The newest Java version that ASM names in its Opcodes, such as V25 or V1_8. Loads the class without running it. */
    static int maxJava(String asm) throws Exception {
        var jar = download("org/ow2/asm/asm/" + asm + "/asm-" + asm + ".jar");
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            var opcodes = Class.forName("org.objectweb.asm.Opcodes", false, loader);
            int max = 0;
            for (var field : opcodes.getFields()) {
                var matcher = Pattern.compile("V(?:1_)?(\\d+)").matcher(field.getName());
                if (matcher.matches()) max = Math.max(max, Integer.parseInt(matcher.group(1)));
            }
            return max;
        }
    }

    static Path pluginJar(String version) throws Exception {
        return download(PLUGIN + "/" + version + "/maven-dependency-plugin-" + version + ".jar");
    }

    static String pluginXml(String version) throws Exception {
        try (var zip = new ZipFile(pluginJar(version).toFile())) {
            return new String(zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static String requiredMaven(String version) throws Exception {
        return tag(pluginXml(version), "requiredMavenVersion");
    }

    static Set<String> parameters(String version) throws Exception {
        var mojo = Pattern.compile("<mojo>(.*?)</mojo>", Pattern.DOTALL).matcher(pluginXml(version)).results()
                .map(m -> m.group(1)).filter(m -> m.contains("<goal>analyze-only</goal>")).findFirst().orElseThrow();
        var names = new TreeSet<String>();
        Pattern.compile("<parameter>\\s*<name>([^<]+)</name>").matcher(mojo).results().forEach(m -> names.add(m.group(1)));
        return names;
    }

    static boolean jarContains(Path jar, String text) throws IOException {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        try (var zip = new ZipFile(jar.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                var content = zip.getInputStream(entry).readAllBytes();
                for (int i = 0; i <= content.length - bytes.length; i++) {
                    if (Arrays.equals(content, i, i + bytes.length, bytes, 0, bytes.length)) return true;
                }
            }
        }
        return false;
    }

    /** The rows of the first table whose header starts with {@code header}, without the header. */
    static List<List<String>> table(Path file, String header) throws IOException {
        var rows = new ArrayList<List<String>>();
        boolean inside = false;
        for (var line : Files.readAllLines(file)) {
            if (line.startsWith("| " + header + " |")) {
                inside = true;
            } else if (inside && line.startsWith("|---")) {
                continue;
            } else if (inside && line.startsWith("|")) {
                rows.add(List.of(line.substring(1, line.length() - 1).split("(?<!\\\\)\\|", -1)).stream().map(String::strip).toList());
            } else if (inside) {
                break;
            }
        }
        if (rows.isEmpty()) throw new IllegalStateException("No table " + header + " in " + file);
        return rows;
    }

    static List<String> row(List<List<String>> table, String first) {
        return table.stream().filter(r -> r.get(0).equals(first)).findFirst().orElseThrow(() -> new IllegalStateException("No row " + first));
    }

    static List<String> versions(String artifact) throws Exception {
        var metadata = Files.readString(download(artifact + "/maven-metadata.xml"));
        return Pattern.compile("<version>([^<]+)</version>").matcher(metadata).results().map(m -> m.group(1))
                .filter(v -> !v.matches(".*(-M\\d|-RC|-alpha|-beta|SNAPSHOT|\\.M\\d|\\.RC\\d).*")).toList();
    }

    static String release(String artifact) throws Exception {
        return tag(Files.readString(download(artifact + "/maven-metadata.xml")), "release");
    }

    /**
     * The version of a dependency, with a property of the same POM filled in, or null. The first match wins, so an entry in
     * {@code dependencyManagement}, which also sets the version of transitive dependencies, comes before the dependencies.
     */
    static String dependency(String pom, String group, String artifact) {
        Matcher dependency = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL).matcher(pom);
        while (dependency.find()) {
            if (tag(dependency.group(1), "groupId").equals(group) && tag(dependency.group(1), "artifactId").equals(artifact)) {
                var version = tag(dependency.group(1), "version");
                return version.startsWith("${") ? property(pom, version.substring(2, version.length() - 1)) : version;
            }
        }
        return null;
    }

    static String property(String pom, String name) {
        Matcher matcher = Pattern.compile("<" + Pattern.quote(name) + ">([^<]+)<").matcher(pom);
        if (!matcher.find()) throw new IllegalStateException("No property " + name);
        return matcher.group(1);
    }

    static String tag(String xml, String name) {
        Matcher matcher = Pattern.compile("<" + name + ">\\s*([^<]*?)\\s*</" + name + ">").matcher(xml);
        return matcher.find() ? matcher.group(1) : "";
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
