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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Checks the detekt plugin against detekt itself. Run from the repository root with JDK 21 or newer:
 * {@code java tests/detekt/VerifyConfig.java}
 *
 * <p>It downloads detekt 1.23.8, detekt 2 and a Kotlin compiler from Maven Central (about 230 MB, kept in the temp directory) and
 * checks the SHA-256.
 *
 * <ul>
 *   <li>The tables for detekt.yml in to-2.0.md (renamed, removed and moved rules, renamed keys, rules that now need types, rules that
 *       are active by default now) are complete: they are the same as the difference between the two versions.
 *   <li>Every YAML block in the skills that starts with {@code # detekt: 2} is valid. Each active rule reports something for the
 *       broken example code, and nothing for the clean example code.
 *   <li>Every Kotlin block that starts with {@code // detekt: 2} compiles, and its rules report something. A rule that needs types
 *       reports nothing in light mode.
 * </ul>
 */
class VerifyConfig {
    static final Path SKILLS = Path.of("plugins/detekt/skills");
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-detekt");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final String JAVA = System.getProperty("java.home") + "/bin/java";
    static final String DETEKT_1 = "io/gitlab/arturbosch/detekt/detekt-cli/1.23.8/detekt-cli-1.23.8-all";
    static final String DETEKT_2 = "dev/detekt/detekt-cli/2.0.0-alpha.8/detekt-cli-2.0.0-alpha.8-all";
    /** The version that detekt 2 is built with. */
    static final String KOTLIN = "2.5.0";

    /** File name without .jar to the SHA-256. */
    static final Map<String, String> SHA256 = """
            ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478 annotations-13.0
            3afe89a11120303c73c9bdda3d8fe558dd9070a6937d27819ddc04b275381245 detekt-cli-1.23.8-all
            ccd64e300167dea08270c51b67d5aee0cf1d5f89b1be9f03da8a9dfd4f7dcc4c detekt-cli-2.0.0-alpha.8-all
            16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81 kotlin-compiler-embeddable-2.5.0
            ab765c9368e133d98b6de21f90c629248733b1a844147d0631321e4a79d8ca75 kotlin-reflect-2.5.0
            a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21 kotlin-script-runtime-2.5.0
            6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7 kotlin-stdlib-2.5.0
            ad89c2892235e670f222d819cb3d81188143cb19a05b59df9889ae4269f5c70a kotlinx-coroutines-core-jvm-1.9.0
            """.lines().collect(Collectors.toMap(line -> line.split(" ")[1], line -> line.split(" ")[0]));

    /** Follows all rules in the examples. */
    static final String CLEAN = """
            package com.acme.shop.domain
            import java.time.Clock
            import java.time.Instant
            data class Order(val id: Int, val created: Instant)
            class Orders(private val clock: Clock) { fun create(id: Int) = Order(id, Instant.now(clock)) }
            ---
            package com.acme.shop.web
            import com.acme.shop.domain.Orders
            class OrderController(private val orders: Orders) { fun post(id: Int) = orders.create(id) }
            """;

    /** Breaks every rule in the examples. */
    static final String BROKEN = """
            package com.acme.shop.domain
            import com.acme.shop.infrastructure.OrderTable
            import java.time.Instant
            data class Order(var id: Int, val table: OrderTable, val created: Instant = Instant.now())
            class Money(val amount: Int, val cents: Int, val currency: String, val country: String, val bank: String, val iban: String) {
                private val unused = 1
                init { if (amount < 0) throw IllegalStateException("negative") }
            }
            fun length(text: String?): Int = text!!.length
            fun count(a: Int, b: Int, c: Int): Int {
                var result = 0
                for (i in 0..a) {
                    if (i > b) {
                        for (j in 0..c) {
                            if (j > i) {
                                while (result < j) {
                                    if (result == 7) { result += 2 } else { result++ }
                                }
                            }
                        }
                    }
                }
                return result
            }
            ---
            package com.acme.shop.web
            import com.acme.shop.infrastructure.OrderTable
            class OrderController(private val table: OrderTable) {
                fun show() { println(table) }
                fun other() = com.acme.shop.domain.length("text")
                fun money(money: com.acme.shop.domain.Money) = money.amount
            }
            ---
            package com.acme.shop.infrastructure
            class OrderTable
            """;

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        List<Callable<String>> tasks = new ArrayList<>(tables());
        int tables = tasks.size();
        tasks.addAll(examples(fixture("clean", CLEAN), fixture("broken", BROKEN)));
        List<String> errors = new ArrayList<>();
        // Each detekt process needs about 1 GB.
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (var result : pool.invokeAll(tasks)) {
                if (!result.get().isEmpty()) {
                    errors.add(result.get());
                }
            }
        }
        errors.forEach(System.err::println);
        System.out.printf("%d tables, %d examples, %d errors%n", tables, tasks.size() - tables, errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    // Tables

    record Rule(String ruleSet, boolean active, Set<String> keys, boolean needsTypes) {}

    static List<Callable<String>> tables() throws Exception {
        Map<String, Rule> before = rules(DETEKT_1, "RequiresTypeResolution");
        Map<String, Rule> after = rules(DETEKT_2, "dev/detekt/api/RequiresAnalysisApi");
        String guide = Files.readString(SKILLS.resolve("detekt-upgrade/references/to-2.0.md"));
        Map<String, List<String>> renamed = new LinkedHashMap<>();
        rows(guide, "### Renamed rules").forEach(cells -> renamed.put(names(cells.get(0)).getFirst(), names(cells.get(1))));
        List<String> removed = rows(guide, "### Removed rules").stream().map(cells -> names(cells.get(0)).getFirst()).toList();

        Set<String> gone = new TreeSet<>(before.keySet());
        gone.removeAll(after.keySet());
        Set<String> documentedGone = new TreeSet<>(renamed.keySet());
        documentedGone.addAll(removed);
        Set<String> wrongNames = renamed.values().stream().flatMap(List::stream).filter(name -> !after.containsKey(name))
                .collect(Collectors.toCollection(TreeSet::new));

        Set<String> moved = new TreeSet<>();
        before.forEach((name, rule) -> {
            if (after.containsKey(name) && !after.get(name).ruleSet().equals(rule.ruleSet())) {
                moved.add(rule.ruleSet() + " > " + name + " > " + after.get(name).ruleSet());
            }
        });
        Set<String> documentedMoved = new TreeSet<>();
        rows(guide, "### Rules in the new rule set").forEach(cells -> names(cells.get(1))
                .forEach(name -> documentedMoved.add(names(cells.get(0)).getFirst() + " > " + name + " > standard-library")));

        Set<String> keys = new TreeSet<>();
        before.forEach((name, rule) -> rule.keys().stream()
                .filter(key -> after.containsKey(name) && !after.get(name).keys().contains(key)).forEach(key -> keys.add(name + " > " + key)));
        Set<String> documentedKeys = new TreeSet<>();
        Set<String> wrongKeys = new TreeSet<>();
        for (List<String> cells : rows(guide, "### Renamed keys")) {
            String name = names(cells.get(0)).getFirst();
            names(cells.get(1)).forEach(key -> documentedKeys.add(name + " > " + key));
            names(cells.get(2)).stream().filter(key -> !after.get(name).keys().contains(key)).forEach(key -> wrongKeys.add(name + " > " + key));
        }

        // Names in 2.x to their names in 1.x.
        Map<String, String> origin = new HashMap<>();
        before.keySet().stream().filter(after::containsKey).forEach(name -> origin.put(name, name));
        renamed.forEach((old, names) -> names.forEach(name -> origin.put(name, old)));
        Set<String> types = new TreeSet<>();
        Set<String> inactiveTypes = new TreeSet<>();
        Set<String> nowActive = new TreeSet<>();
        after.forEach((name, rule) -> {
            Rule old = origin.containsKey(name) ? before.get(origin.get(name)) : null;
            // UnusedVariable is new. It only shares a row with UnusedPrivateFunction.
            if (old != null && rule.needsTypes() && !old.needsTypes() && !name.equals("UnusedVariable")) {
                (rule.active() ? types : inactiveTypes).add(name);
            }
            if (rule.active() && (old == null || !old.active())) {
                nowActive.add(name);
            }
        });
        String[] typesText = section(guide, "### Rules that now need types").split("The same is true");
        Set<String> inactiveDocumented = new TreeSet<>(names(typesText[1].split("\n\n")[0]));
        Set<String> activeDocumented = new TreeSet<>(names(typesText[0].split(":\\*\\*")[1]));
        Set<String> nowActiveDocumented = new TreeSet<>(names(section(guide, "### Rules that are active by default now")));

        return List.of(
                () -> compare("Renamed and removed rules", gone, documentedGone),
                () -> compare("New names of rules that do not exist", Set.of(), wrongNames),
                () -> compare("Moved rules", moved, documentedMoved),
                () -> compare("Renamed keys", keys, documentedKeys),
                () -> compare("New keys that do not exist", Set.of(), wrongKeys),
                () -> compare("Rules that now need types, active", types, activeDocumented),
                () -> compare("Rules that now need types, inactive", inactiveTypes, inactiveDocumented),
                () -> compare("Rules that are active by default now", nowActive, nowActiveDocumented));
    }

    static String compare(String table, Set<String> detekt, Set<String> guide) {
        Set<String> missing = new TreeSet<>(detekt);
        missing.removeAll(guide);
        Set<String> wrong = new TreeSet<>(guide);
        wrong.removeAll(detekt);
        return missing.isEmpty() && wrong.isEmpty() ? "" : "%s in to-2.0.md: missing %s, wrong %s".formatted(table, missing, wrong);
    }

    /** The rules from the default configuration. A rule needs types if its class has the marker in its constant pool. */
    static Map<String, Rule> rules(String detekt, String marker) throws Exception {
        Map<String, Rule> rules = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(download(detekt).toFile())) {
            Set<String> needTypes = new HashSet<>();
            for (ZipEntry entry : zip.stream().filter(file -> file.getName().matches(".*detekt/rules/.*/\\w+\\.class")).toList()) {
                if (new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1).contains(marker)) {
                    needTypes.add(entry.getName().replaceAll(".*/|\\.class", ""));
                }
            }
            String ruleSet = "";
            String rule = "";
            for (String line : new String(zip.getInputStream(zip.getEntry("default-detekt-config.yml")).readAllBytes()).lines().toList()) {
                if (line.matches("[\\w-]+:\\s*")) {
                    ruleSet = line.strip().replace(":", "");
                } else if (line.matches("  \\w+:\\s*")) {
                    rule = line.strip().replace(":", "");
                } else if (line.matches("    active: \\w+\\s*")) {
                    rules.put(rule, new Rule(ruleSet, line.contains("true"), new LinkedHashSet<>(), needTypes.contains(rule)));
                } else if (line.matches("    \\w+:.*") && rules.containsKey(rule)) {
                    rules.get(rule).keys().add(line.strip().split(":")[0]);
                }
            }
        }
        return rules;
    }

    static String section(String guide, String heading) {
        int start = guide.indexOf("\n" + heading);
        if (start < 0) {
            throw new IllegalStateException("No section " + heading);
        }
        int end = guide.indexOf("\n##", start + heading.length());
        return guide.substring(start, end < 0 ? guide.length() : end);
    }

    static List<List<String>> rows(String guide, String heading) {
        List<List<String>> rows = section(guide, heading).lines().filter(line -> line.startsWith("| `"))
                .map(line -> List.of(line.substring(1).split("\\|"))).toList();
        if (rows.isEmpty()) {
            throw new IllegalStateException("No table in " + heading);
        }
        return rows;
    }

    static List<String> names(String text) {
        return Pattern.compile("`([\\w-]+)`").matcher(text).results().map(result -> result.group(1)).toList();
    }

    // Examples

    static List<Callable<String>> examples(Path clean, Path broken) throws IOException {
        List<Callable<String>> tasks = new ArrayList<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).sorted().toList()) {
                String text = Files.readString(file);
                for (String yaml : blocks(text, "```yaml\\R(# detekt: 2\\R.*?)```")) {
                    tasks.add(() -> config(file, yaml, clean, broken));
                }
                for (String kotlin : blocks(text, "```kotlin\\R(// detekt: 2\\R.*?)```")) {
                    tasks.add(() -> customRules(file, kotlin, clean, broken));
                }
            }
        }
        if (tasks.size() < 2) {
            throw new IllegalStateException("No examples found");
        }
        return tasks;
    }

    static List<String> blocks(String text, String pattern) {
        return Pattern.compile(pattern, Pattern.DOTALL).matcher(text).results().map(result -> result.group(1)).toList();
    }

    static String config(Path file, String yaml, Path clean, Path broken) throws Exception {
        Path config = Files.writeString(Files.createTempDirectory(CACHE, "config").resolve("detekt.yml"), yaml);
        Set<String> active = new TreeSet<>();
        Matcher rule = Pattern.compile("^  ([\\w/]+):\\R    active: true", Pattern.MULTILINE).matcher(yaml);
        while (rule.find()) {
            active.add(rule.group(1));
        }
        String problem = expect(active, detekt(broken, config, "full"), "broken code");
        return (problem.isEmpty() ? expect(Set.of(), detekt(clean, config, "full"), "clean code") : problem)
                .transform(message -> message.isEmpty() ? "" : file + ": " + message);
    }

    static String customRules(Path file, String kotlin, Path clean, Path broken) throws Exception {
        Path work = Files.createTempDirectory(CACHE, "rules");
        Path source = Files.writeString(work.resolve("Rules.kt"), kotlin);
        Path classes = work.resolve("classes");
        String compiler = kotlin();
        Result compiled = execute(List.of(JAVA, "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                "-jvm-target", "17", "-d", classes.toString(), "-cp",
                download(DETEKT_2) + File.pathSeparator + download(kotlin("kotlin-stdlib")), source.toString()));
        if (compiled.exitCode() != 0) {
            return "%s: the rules do not compile:%n%s".formatted(file, compiled.output());
        }
        String ruleSet = find("RuleSetId\\(\"(\\w+)\"\\)", kotlin);
        Path service = Files.createDirectories(classes.resolve("META-INF/services")).resolve("dev.detekt.api.RuleSetProvider");
        Files.writeString(service, find("package (\\S+)", kotlin) + "." + find("class (\\w+) : RuleSetProvider", kotlin));
        Path jar = zip(classes, work.resolve("rules.jar"));

        Set<String> all = new TreeSet<>();
        Set<String> light = new TreeSet<>();
        StringBuilder yaml = new StringBuilder(ruleSet + ":\n");
        Matcher rule = Pattern.compile("class (\\w+)\\(config: Config\\) : Rule\\((.*)").matcher(kotlin);
        while (rule.find()) {
            all.add(rule.group(1));
            if (!rule.group(2).contains("RequiresAnalysisApi")) {
                light.add(rule.group(1));
            }
            yaml.append("  ").append(rule.group(1)).append(":\n    active: true\n");
        }
        Path config = Files.writeString(work.resolve("detekt.yml"), yaml);
        for (String problem : List.of(
                expect(all, detekt(broken, config, "full", "--plugins", jar.toString()), "broken code"),
                expect(light, detekt(broken, config, "light", "--plugins", jar.toString()), "broken code in light mode"),
                expect(Set.of(), detekt(clean, config, "full", "--plugins", jar.toString()), "clean code"))) {
            if (!problem.isEmpty()) {
                return file + ": " + problem;
            }
        }
        return "";
    }

    static String find(String pattern, String text) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        if (!matcher.find()) {
            throw new IllegalStateException("Not found: " + pattern);
        }
        return matcher.group(1);
    }

    static String expect(Set<String> rules, Result result, String code) {
        Set<String> reported = Pattern.compile("^[ew]: .* \\[([\\w/]+)]$", Pattern.MULTILINE).matcher(result.output()).results()
                .map(finding -> finding.group(1)).collect(Collectors.toCollection(TreeSet::new));
        boolean ended = result.exitCode() == 0 || result.exitCode() == 2;
        return ended && reported.equals(rules) && !result.output().contains("compiler errors found") ? ""
                : "expected findings of %s for %s, but got %s, exit code %d:%n%s"
                        .formatted(rules, code, reported, result.exitCode(), result.output());
    }

    static Result detekt(Path project, Path config, String mode, String... more) throws Exception {
        List<String> command = new ArrayList<>(List.of(JAVA, "-Xmx1g", "-jar", download(DETEKT_2).toString(), "--input", project.toString(),
                "--config", config.toString(), "--analysis-mode", mode, "--classpath", download(kotlin("kotlin-stdlib")).toString(),
                "--jvm-target", "17"));
        command.addAll(List.of(more));
        return execute(command);
    }

    static Path fixture(String name, String code) throws IOException {
        Path project = Files.createTempDirectory(CACHE, name);
        for (String unit : code.split("---\\R")) {
            Path directory = project.resolve("src/main/kotlin").resolve(unit.lines().findFirst().orElseThrow().substring(8).replace('.', '/'));
            Files.writeString(Files.createDirectories(directory).resolve("Code.kt"), unit);
        }
        return project;
    }

    record Result(int exitCode, String output) {}

    static Result execute(List<String> command) throws Exception {
        Path log = Files.createTempFile(CACHE, "log", ".txt");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(3, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return new Result(-1, "No result after 3 minutes: " + command);
        }
        return new Result(process.exitValue(), Files.readString(log));
    }

    // Artifacts

    static Path zip(Path directory, Path target) throws IOException {
        try (var out = new ZipOutputStream(Files.newOutputStream(target)); var files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new ZipEntry(directory.relativize(file).toString().replace(File.separatorChar, '/')));
                Files.copy(file, out);
            }
        }
        return target;
    }

    static String kotlin(String artifact) {
        return "org/jetbrains/kotlin/%s/%s/%s-%s".formatted(artifact, KOTLIN, artifact, KOTLIN);
    }

    /** The class path of the Kotlin compiler. */
    static String kotlin() throws Exception {
        List<String> jars = new ArrayList<>();
        for (String path : List.of(kotlin("kotlin-compiler-embeddable"), kotlin("kotlin-stdlib"), kotlin("kotlin-script-runtime"),
                kotlin("kotlin-reflect"), "org/jetbrains/annotations/13.0/annotations-13.0",
                "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0")) {
            jars.add(download(path).toString());
        }
        return String.join(File.pathSeparator, jars);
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
