import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * Checks the gradle plugin. Run from the repository root with JDK 21 to 24, which runs both Gradle 8.14 and 9:
 * {@code java tests/gradle/VerifyGradle.java}
 *
 * <p>It compares the skills with the Gradle versions, the compatibility matrix, the upgrade guides and the release notes.
 * Then it runs real builds with Gradle 8.14 and 9.9: the complete build in {@code practices.md}, each pitfall, the
 * changes of the step to Gradle 9 and the wrapper. Everything is cached in {@code $TMPDIR/verify-gradle}, with its own
 * Gradle user home, so {@code ~/.gradle} stays as it is. The daemons it starts are stopped at the end.
 */
class VerifyGradle {
    static final Path BUILD = Path.of("plugins/gradle/skills/gradle-build");
    static final Path UPGRADE = Path.of("plugins/gradle/skills/gradle-upgrade");
    static final Path PRACTICES = BUILD.resolve("references/practices.md");
    static final Path PITFALLS = BUILD.resolve("references/pitfalls.md");
    static final Path WRAPPER = BUILD.resolve("references/wrapper.md");
    static final String DOCS = "https://docs.gradle.org/current/userguide/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-gradle");
    static final Path HOME = CACHE.resolve("home");
    static final List<String> PROBLEMS = new ArrayList<>();
    static final List<String> NOTES = new ArrayList<>();
    static final Map<String, String> PAGES = new LinkedHashMap<>();
    static int checks;
    static Path work;

    /** The Gradle versions that the skills name. */
    static final String G6 = "6.9.4", G7 = "7.6.6", G8 = "8.14.9", G9 = "9.9.4";
    static final String SPRING_PLUGIN = "1.1.7";

    public static void main(String[] args) throws Exception {
        int feature = Runtime.version().feature();
        if (feature < 21 || feature > 24) {
            System.err.println("Run this with JDK 21 to 24: Gradle 8.14 runs on Java 24 at most, and the example builds for Java 21.");
            System.exit(2);
        }
        Files.createDirectories(HOME);
        work = Files.createTempDirectory("verify-gradle");
        try {
            versions();
            guides();
            links();
            completeBuild();
            pitfalls();
            upgrades();
            wrapper();
        } finally {
            for (var gradle : List.of(G8, G9)) {
                if (Files.exists(CACHE.resolve("gradle-" + gradle))) gradle(gradle, work, "--stop");
            }
        }
        NOTES.forEach(n -> System.out.println("NOTE: " + n));
        PROBLEMS.forEach(System.out::println);
        System.out.println(checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    // ---------------------------------------------------------------- versions

    /** The table of Gradle versions in gradle-build, the Java each one runs on, and the Kotlin that compiles build scripts. */
    static void versions() throws Exception {
        var stable = new ArrayList<String>();
        var objects = Pattern.compile("\\{[^{}]*}").matcher(get("https://services.gradle.org/versions/all"));
        while (objects.find()) {
            var object = objects.group();
            var version = field(object, "version");
            if (version.matches("\\d+\\.\\d+(\\.\\d+)?") && !object.matches("(?s).*\"(snapshot|nightly|releaseNightly|broken)\"\\s*:\\s*true.*")) {
                stable.add(version);
            }
        }
        var skill = flat(read(BUILD.resolve("SKILL.md")));
        for (var gradle : List.of(G6, G7, G8, G9)) {
            check(stable.contains(gradle), "Gradle " + gradle + " is not a release");
            var line = gradle.substring(0, gradle.indexOf('.') + 1);
            var newest = stable.stream().filter(v -> v.startsWith(line)).max(VerifyGradle::compare).orElseThrow();
            if (!newest.equals(gradle)) NOTES.add("Gradle " + newest + " is out, the skills name " + gradle);
            var java = "| " + gradle + " | " + minJava(gradle) + " to " + maxJava(gradle) + " |";
            check(skill.contains(java), "gradle-build should have the row " + java);
        }
        var current = field(get("https://services.gradle.org/versions/current"), "version");
        if (!current.equals(G9)) NOTES.add("The current Gradle is " + current + ", the skills name " + G9);

        check(skill.contains("Gradle 9 needs Java " + minJava("9.0.0") + " to run"), "gradle-build should say that Gradle 9 needs Java " + minJava("9.0.0"));
        var upgrade = flat(read(UPGRADE.resolve("SKILL.md")));
        check(upgrade.contains("Gradle 9 needs **Java " + minJava("9.0.0") + " to run**"), "gradle-upgrade should say that Gradle 9 needs Java " + minJava("9.0.0"));
        check(upgrade.contains("Gradle 8.14 runs on Java " + minJava(G8) + " to " + maxJava(G8)),
                "gradle-upgrade should say that Gradle 8.14 runs on Java " + minJava(G8) + " to " + maxJava(G8));
        check(upgrade.contains("6.9.4 → 7.6.6 → 8.14.9 → 9.9.4"), "gradle-upgrade should name the steps with the newest versions");

        check(flat(read(UPGRADE.resolve("references/to-8.md"))).contains("Build scripts are compiled with Kotlin " + kotlinLanguage("8.0")),
                "to-8.md should name Kotlin " + kotlinLanguage("8.0") + " for build scripts");
        check(flat(read(UPGRADE.resolve("references/to-9.md"))).contains("Kotlin DSL are compiled with Kotlin " + kotlinLanguage("9.0.0")),
                "to-9.md should name Kotlin " + kotlinLanguage("9.0.0") + " for build scripts");
    }

    /** The rows of the table "Java version, Support for toolchains, Support for running Gradle". */
    static List<String[]> table(String header) throws Exception {
        var html = page(DOCS + "compatibility.html");
        var tables = Pattern.compile("(?s)<table.*?</table>").matcher(html);
        while (tables.find()) {
            var rows = Pattern.compile("(?s)<tr>(.*?)</tr>").matcher(tables.group()).results()
                    .map(r -> Pattern.compile("(?s)<t[dh][^>]*>(.*?)</t[dh]>").matcher(r.group(1)).results().map(c -> text(c.group(1)).strip()).toArray(String[]::new))
                    .toList();
            if (!rows.isEmpty() && rows.get(0).length > 0 && rows.get(0)[0].equals(header)) return rows.subList(1, rows.size());
        }
        throw new IllegalStateException("No table " + header);
    }

    static boolean runs(String[] row, String gradle) {
        var running = row[2];
        var from = running.split(" ")[0];
        if (compare(gradle, from) < 0) return false;
        var to = Pattern.compile("to (\\d+\\.\\d+)").matcher(running);
        return !to.find() || compare(gradle, to.group(1) + ".999") <= 0;
    }

    static int minJava(String gradle) throws Exception {
        return table("Java version").stream().filter(r -> runs(r, gradle)).mapToInt(r -> Integer.parseInt(r[0])).min().orElseThrow();
    }

    static int maxJava(String gradle) throws Exception {
        return table("Java version").stream().filter(r -> runs(r, gradle)).mapToInt(r -> Integer.parseInt(r[0])).max().orElseThrow();
    }

    /** The Kotlin language version of the build scripts of a Gradle version. */
    static String kotlinLanguage(String gradle) throws Exception {
        return table("Embedded Kotlin version").stream().filter(r -> compare(r[1], gradle) <= 0).max((a, b) -> compare(a[1], b[1])).orElseThrow()[2];
    }

    // ---------------------------------------------------------------- guides

    /** The entries that the test does not build come from the upgrade guides and release notes. */
    static void guides() throws Exception {
        String[][] entries = {
                // file, text in the skill, page, text on the page
                {"to-7.md", "The configurations `compile`, `runtime`, `testCompile` and `testRuntime` are removed", "upgrading_version_6", "Removal of compile and runtime configurations"},
                {"to-7.md", "The `maven` plugin and the `uploadArchives` task are removed", "upgrading_version_6", "Removal of the legacy maven plugin"},
                {"to-7.md", "The `maven` plugin and the `uploadArchives` task are removed", "upgrading_version_6", "Removal of the uploadArchives task"},
                {"to-7.md", "A build without a settings file is an error", "upgrading_version_6", "Executing a Gradle build without a settings file is now an error"},
                {"to-7.md", "`afterEvaluate` after the project was evaluated is an error", "upgrading_version_6", "Calling Project.afterEvaluate() after project evaluation is now an error"},
                {"to-7.md", "meets the same file twice fails unless a duplicates strategy is set", "upgrading_version_6", "Gradle 7 now fails when a copy operation"},
                {"to-7.md", "Task validation problems are errors", "upgrading_version_6", "Task validation problems are now errors"},
                {"to-7.md", "`jcenter()` is deprecated", "upgrading_version_6", "The jcenter() convenience method is now deprecated"},
                {"to-7.md", "Dependency locking writes one file per project", "upgrading_version_6", "Dependency locking now defaults to a single file per project"},
                {"to-7.md", "Module path inference is on by default", "upgrading_version_6", "modularity.inferModulePath defaults to 'true'"},
                {"to-8.md", "Downloading a toolchain without a repository is an error", "upgrading_version_7", "Using automatic toolchain downloading without having a repository configured"},
                {"to-8.md", "Validation warnings of tasks and transforms from 7.x are errors", "upgrading_version_7", "Task and transform validation warnings introduced in Gradle 7.x are now errors"},
                {"to-8.md", "A configuration used directly as a dependency fails", "upgrading_version_7", "Configurations no longer allowed as Dependencies"},
                {"to-8.md", "Changing the test framework after setting its options fails", "upgrading_version_7", "Changing test framework after setting test framework options is now an error"},
                {"to-8.md", "`buildSrc` no longer runs its own `build` task", "upgrading_version_7", "Gradle no longer runs the build task for buildSrc builds"},
                {"to-8.md", "`./gradlew buildSrc:build`", "upgrading_version_7", "gradle buildSrc:build"},
                {"to-8.md", "Gradle uses another compression library", "upgrading_version_7", "Reproducible archives can change compared to past versions"},
                {"../SKILL.md", "1.6.10 for Gradle 8", "upgrading_version_7", "Gradle 8.x supports Kotlin Gradle Plugin 1.6.10 and above"},
                {"../SKILL.md", "The Kotlin plugin needs 2.0.0 for Gradle 9", "upgrading_major_version_9", "the minimum supported Kotlin Gradle Plugin version is 2.0.0"},
                {"to-9.md", "Groovy 4", "upgrading_major_version_9", "Upgrade to Groovy 4"},
                {"to-9.md", "**permissions 0644 for files and 0755 for directories**", "upgrading_major_version_9", "All directories have fixed permissions set to 0755. All files have fixed permissions set to 0644"},
                {"to-9.md", "Test suites use JUnit Jupiter 5.12.2", "upgrading_major_version_9", "The default version of JUnit Jupiter is 5.12.2"},
                {"to-9.md", "Stale outputs outside the build directory are no longer deleted", "upgrading_major_version_9", "Stale outputs outside the build directory are no longer deleted"},
                {"to-9.md", "`Project.exec` and `Project.javaexec` are removed", "upgrading_major_version_9", "Removal of Project#exec, Project#javaexec"},
                {"to-9.md", "The Kotlin DSL syntax `\"name\"()` for tasks is removed", "upgrading_major_version_9", "Removal of \"name\"() task reference syntax in Kotlin DSL"},
                {"to-9.md", "Project directories must exist and be writable", "upgrading_major_version_9", "Project directories must exist and be writeable"},
                {"to-10.md", "Gradle 9 still finds it; Groovy 4 and Gradle 10 do not", "upgrading_major_version_9", "prefixed Boolean properties no longer recognized by Groovy"},
                {"to-10.md", "Gradle 9 still finds it; Groovy 4 and Gradle 10 do not", "upgrading_major_version_9", "this behavior will change in Gradle 10"},
                {"to-10.md", "turns the configuration cache on by default", "upgrading_version_9", "the Configuration Cache will be enabled by default in Gradle 10"},
        };
        for (var entry : entries) {
            var file = entry[0].startsWith("..") ? UPGRADE.resolve("SKILL.md") : UPGRADE.resolve("references").resolve(entry[0]);
            check(flat(read(file)).contains(entry[1]), file.getFileName() + " should say: " + entry[1]);
            check(guide(entry[2]).contains(entry[3]), entry[2] + " should say: " + entry[3]);
        }

        // buildDir is deprecated since 8.3: the entry is under "Upgrading from 8.2 and earlier".
        check(since(guide("upgrading_version_8"), "Deprecated Project.buildDir is to be replaced").equals("8.3"), "upgrading_version_8 should deprecate buildDir in 8.3");
        check(flat(read(UPGRADE.resolve("references/to-8.md"))).contains("`buildDir` is deprecated since 8.3"), "to-8.md should say that buildDir is deprecated since 8.3");

        // The "Deprecated since" column of to-10.md.
        var to10 = UPGRADE.resolve("references/to-10.md");
        var deprecations = new LinkedHashMap<String, String>();
        deprecations.put("Kotlin DSL delegates", "Deprecation of Kotlin DSL delegated properties");
        deprecations.put("only in a parent project", "Deprecation of implicit lookup of properties and methods in parent projects");
        deprecations.put("`getProperties()`", "Deprecation of getProperties()");
        deprecations.put("A `Project` object as a dependency", "Deprecation of using Project objects as dependency notation");
        deprecations.put("Starting a process at configuration time", "Deprecation of starting external processes at configuration time");
        deprecations.put("Turning on the build cache from build logic", "Deprecation of enabling the Build Cache from build logic");
        deprecations.put("The Ant integration", "Deprecation of the Ant integration");
        for (var deprecation : deprecations.entrySet()) {
            var expected = since(guide("upgrading_version_9"), deprecation.getValue());
            var row = Files.readAllLines(to10).stream().filter(l -> l.startsWith("| ") && l.contains(deprecation.getKey())).findFirst().orElse("");
            check(row.startsWith("| " + expected + " |"), "to-10.md: " + deprecation.getKey() + " is deprecated since " + expected);
        }
        var delegates = flat(guide("upgrading_version_9"));
        for (var delegate : List.of("registering", "creating", "existing", "getting", "project", "extra")) {
            check(delegates.contains("by " + delegate), "upgrading_version_9 should deprecate the delegate by " + delegate);
            check(read(to10).contains("by " + delegate + "`") || read(to10).contains("by tasks." + delegate + "`"), "to-10.md should name the delegate by " + delegate);
        }

        // Release notes.
        var practices = flat(read(PRACTICES));
        String[][] notes = {
                {"7.4", "Version catalogs is promoted to a stable feature", "Stable since Gradle 7.4"},
                {"8.1", "the configuration cache is now stable", "Stable since 8.1"},
                {"8.2", "Simple property assignment in Kotlin DSL enabled by default", "Works by default since Gradle 8.2"},
        };
        for (var note : notes) {
            check(text(page("https://docs.gradle.org/" + note[0] + "/release-notes.html")).contains(note[1]), "The release notes of " + note[0] + " should say: " + note[1]);
            check(practices.contains(note[2]), "practices.md should say: " + note[2]);
        }
    }

    /** The Gradle version that made a change: the section "Upgrading from 9.5.0 and earlier" belongs to 9.6. */
    static String since(String guide, String heading) {
        int at = guide.indexOf(heading);
        if (at < 0) return "missing";
        var matcher = Pattern.compile("Upgrading from (\\d+)\\.(\\d+)(\\.\\d+)? and earlier").matcher(guide.substring(0, at));
        String found = "missing";
        while (matcher.find()) found = matcher.group(1) + "." + (Integer.parseInt(matcher.group(2)) + 1);
        return found;
    }

    static String guide(String name) throws Exception {
        return text(page(DOCS + name + ".html"));
    }

    /** Every link in the plugin answers. */
    static void links() throws Exception {
        var urls = new TreeSet<String>();
        try (Stream<Path> files = Files.walk(Path.of("plugins/gradle"))) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                Pattern.compile("https://[^\\s)`>\\]\"]+").matcher(read(file)).results().map(m -> m.group().replaceAll("[.,]$", "")).forEach(urls::add);
            }
        }
        for (var url : urls) check(status(url) == 200, "The link does not answer: " + url);
    }

    // ---------------------------------------------------------------- the complete build

    static final String ORDERS = "package com.example.core; public class Orders { public String name() { return org.apache.commons.lang3.StringUtils.capitalize(\"orders\"); } }";
    static final String ORDERS_TEST = "package com.example.core;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass OrdersTest { @Test void name() { assertEquals(\"EXPECTED\", new Orders().name()); } }\n";

    /** The files of practices.md, built twice with Gradle 8.14 and 9, without warnings. */
    static void completeBuild() throws Exception {
        var files = new LinkedHashMap<String, String>();
        var blocks = Pattern.compile("(?s)```\\w*\\n((?://|#) file: (\\S+)\\n.*?)```").matcher(read(PRACTICES));
        while (blocks.find()) files.put(blocks.group(2), blocks.group(1));
        check(files.size() == 8, "practices.md should have 8 files, has " + files.keySet());
        files.put("orders-core/src/main/java/com/example/core/Orders.java", ORDERS);
        files.put("orders-core/src/test/java/com/example/core/OrdersTest.java", ORDERS_TEST.replace("EXPECTED", "Orders"));
        files.put("orders-api/src/main/java/com/example/api/Api.java", "package com.example.api; public class Api { String name() { return new com.example.core.Orders().name(); } }");
        for (var gradle : List.of(G8, G9)) {
            var dir = project("complete-" + gradle, files);
            var first = gradle(gradle, dir, "build", "--warning-mode=fail");
            check(first.exit() == 0, "The complete build should pass without warnings on Gradle " + gradle + ":\n" + first.tail());
            check(tests(dir.resolve("orders-core"), "test") == 1, "The complete build should run 1 test on Gradle " + gradle);
            var second = gradle(gradle, dir, "build", "--warning-mode=fail");
            check(second.output().contains("Reusing configuration cache."), "The second complete build should reuse the configuration cache on Gradle " + gradle);
        }
        var failing = new LinkedHashMap<>(files);
        failing.put("orders-core/src/test/java/com/example/core/OrdersTest.java", ORDERS_TEST.replace("EXPECTED", "Other"));
        check(gradle(G9, project("complete-failing", failing), "build").exit() != 0, "The complete build should fail with a failing test");

        var jvmargs = Pattern.compile("org\\.gradle\\.jvmargs=([^\\n`]+)").matcher(files.get("gradle.properties"));
        check(jvmargs.find() && read(PITFALLS).contains("`org.gradle.jvmargs=" + jvmargs.group(1).strip() + "`"), "pitfalls.md should recommend the JVM arguments of practices.md");
    }

    // ---------------------------------------------------------------- pitfalls

    static final String JUNIT = """
            dependencies {
                testImplementation(platform("org.junit:junit-bom:6.1.3"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            """;
    static final String TEST = "package demo;\nimport org.junit.jupiter.api.Test;\nclass AppTest { @Test void works() { BODY } }\n";

    static Path javaProject(String name, String build, String testBody) throws IOException {
        return project(name, Map.of(
                "settings.gradle.kts", "rootProject.name = \"demo\"\n",
                "build.gradle.kts", "plugins { java }\nrepositories { mavenCentral() }\n" + build,
                "src/test/java/demo/AppTest.java", TEST.replace("BODY", testBody)));
    }

    static void pitfalls() throws Exception {
        var pitfalls = flat(read(PITFALLS));

        // JUnit 5 without useJUnitPlatform(): Gradle 8 passes without running the failing test, Gradle 9 fails.
        var noPlatform = javaProject("no-platform", JUNIT, "org.junit.jupiter.api.Assertions.fail(\"fails\");");
        var noPlatform8 = gradle(G8, noPlatform, "test");
        check(noPlatform8.exit() == 0 && tests(noPlatform, "test") == 0, "Gradle 8.14 should pass and run no test without useJUnitPlatform():\n" + noPlatform8.tail());
        var noPlatform9 = gradle(G9, noPlatform, "test");
        check(noPlatform9.exit() != 0 && noPlatform9.output().contains(quote(pitfalls, "Gradle 9 fails: ")), "Gradle 9 should fail without useJUnitPlatform():\n" + noPlatform9.tail());
        testedOn(PITFALLS, "without `useJUnitPlatform()`", G8, G9);

        // No launcher.
        var noLauncher = javaProject("no-launcher", JUNIT.replace("    testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n", "")
                + "tasks.test { useJUnitPlatform() }\n", "");
        var noLauncher8 = gradle(G8, noLauncher, "test");
        check(noLauncher8.exit() != 0 && results(noLauncher, "test").contains(quote(pitfalls, "which does not fit JUnit 5.13 or 6: ")),
                "Gradle 8.14 should fail without the launcher, with JUnit 6:\n" + noLauncher8.tail());
        var noLauncher9 = gradle(G9, noLauncher, "test");
        check(noLauncher9.exit() != 0 && noLauncher9.output().contains(quote(pitfalls, "Gradle 9 fails with ")), "Gradle 9 should fail without the launcher:\n" + noLauncher9.tail());
        testedOn(PITFALLS, "No `junit-platform-launcher`", G8, G9);

        // A custom Test task.
        var custom = javaProject("custom-test", JUNIT + "tasks.withType<Test>().configureEach { useJUnitPlatform() }\ntasks.register<Test>(\"otherTest\")\n", "");
        var custom8 = gradle(G8, custom, "otherTest", "--warning-mode=all");
        check(custom8.exit() == 0 && tests(custom, "otherTest") == 1 && custom8.output().contains("Relying on the convention for Test.classpath"),
                "Gradle 8.14 should run the tests of a custom Test task, with a deprecation warning:\n" + custom8.tail());
        deleteTree(custom.resolve("build"));
        var custom9 = gradle(G9, custom, "otherTest");
        check(custom9.exit() == 0 && custom9.output().contains(":otherTest NO-SOURCE") && tests(custom, "otherTest") == 0,
                "Gradle 9 should run no tests in a custom Test task and pass:\n" + custom9.tail());
        var fixed = javaProject("custom-test-fixed", JUNIT + """
                tasks.withType<Test>().configureEach { useJUnitPlatform() }
                tasks.register<Test>("otherTest") {
                    testClassesDirs = sourceSets.test.get().output.classesDirs
                    classpath = sourceSets.test.get().runtimeClasspath
                }
                """, "");
        var fixed9 = gradle(G9, fixed, "otherTest", "--warning-mode=fail");
        check(fixed9.exit() == 0 && tests(fixed, "otherTest") == 1, "Gradle 9 should run the tests of a custom Test task with testClassesDirs and classpath:\n" + fixed9.tail());
        testedOn(PITFALLS, "A custom `Test` task", G8, G9);

        // The highest version wins.
        var repo = work.resolve("repo");
        module(repo, "x", "1.0", "");
        module(repo, "x", "2.0", "");
        module(repo, "a", "1.0", "x:1.0");
        module(repo, "c", "1.0", "x:2.0");
        module(repo, "b", "1.0", "c:1.0");
        var highest = project("highest", Map.of(
                "settings.gradle.kts", "rootProject.name = \"demo\"\n",
                "build.gradle.kts", "plugins { java }\nrepositories { maven { url = uri(\"" + repo.toUri() + "\") } }\n"
                        + "dependencies {\n    implementation(\"demo:a:1.0\")\n    implementation(\"demo:b:1.0\")\n}\n"));
        var highest9 = gradle(G9, highest, "dependencies", "--configuration", "runtimeClasspath");
        check(highest9.output().contains("demo:x:1.0 -> 2.0"), "Gradle should resolve x 1.0 to 2.0:\n" + highest9.tail());
        check(pitfalls.contains("App → b → c → x 2.0 and App → a → x 1.0 gives x 2.0"), "pitfalls.md should describe the graph that the test builds");
        testedOn(PITFALLS, "Two paths to the same dependency", G9);

        // Platforms.
        var spring = newest(versionsOf("https://plugins.gradle.org/m2/io/spring/gradle/dependency-management-plugin/maven-metadata.xml"));
        if (!spring.equals(SPRING_PLUGIN)) NOTES.add("io.spring.dependency-management " + spring + " is out, the test uses " + SPRING_PLUGIN);
        var platform = jackson("platform", "plugins { java }\n", "implementation(platform(\"com.fasterxml.jackson:jackson-bom:2.17.0\"))");
        check(platform.equals("2.19.0 2.19.0"), "platform() should give module and databind 2.19.0, gives " + platform);
        var enforced = jackson("enforced", "plugins { java }\n", "implementation(enforcedPlatform(\"com.fasterxml.jackson:jackson-bom:2.17.0\"))");
        check(enforced.equals("2.17.0 2.17.0"), "enforcedPlatform() should give module and databind 2.17.0, gives " + enforced);
        var managed = jackson("spring-plugin", "plugins {\n    java\n    id(\"io.spring.dependency-management\") version \"" + SPRING_PLUGIN + "\"\n}\n"
                + "dependencyManagement { imports { mavenBom(\"com.fasterxml.jackson:jackson-bom:2.17.0\") } }\n", "");
        check(managed.equals("2.19.0 2.17.0"), "The Spring plugin should give module 2.19.0 and databind 2.17.0, gives " + managed);
        check(flat(read(PRACTICES)).contains("Tested on 9.9.4 with `jackson-bom` 2.17.0 and `jackson-module-parameter-names` 2.19.0"), "practices.md should name the versions of the platform test");
        testedOn(PITFALLS, "`enforcedPlatform()`", G9);
        testedOn(PITFALLS, "`io.spring.dependency-management` with a BOM", G9);

        // api() needs java-library.
        var api = gradle(G9, javaProject("api", "dependencies { api(\"org.apache.commons:commons-lang3:3.22.0\") }\n", ""), "help");
        check(api.exit() != 0 && api.output().contains(quote(pitfalls, "| `api(...)` with the `java` plugin | ")), "api() should not exist with the java plugin:\n" + api.tail());
        testedOn(PITFALLS, "`api(...)` with the `java` plugin", G9);

        // tasks.create configures the task in every build.
        for (var gradle : List.of(G8, G9)) {
            // A new script each time: the Kotlin DSL only warns when it compiles the script, and it caches the result.
            var unique = "// " + System.nanoTime() + "\n";
            var create = gradle(gradle, javaProject("create-" + gradle, unique + "tasks.create(\"hello\") { println(\"configured hello\") }\n", ""), "help");
            check(create.output().contains("configured hello"), "tasks.create should configure the task for help on " + gradle);
            var register = gradle(gradle, javaProject("register-" + gradle, "tasks.register(\"hello\") { println(\"configured hello\") }\n", ""), "help");
            check(register.exit() == 0 && !register.output().contains("configured hello"), "tasks.register should not configure the task for help on " + gradle);
            check(create.output().matches("(?s).*w: [^\\n]*build\\.gradle\\.kts[^\\n]*create\\([^\\n]*is deprecated.*"), "The Kotlin DSL of " + gradle + " should mark tasks.create as deprecated:\n" + create.tail());
        }
        testedOn(PITFALLS, "| `tasks.create` |", G8, G9);

        // org.gradle.jvmargs replaces the defaults.
        var defaults = List.of("-XX:MaxMetaspaceSize=384m", "-XX:+HeapDumpOnOutOfMemoryError");
        for (var gradle : List.of(G8, G9)) {
            var none = jvmArgs(gradle, "none", null);
            for (var flag : defaults) check(none.contains(flag), "The daemon of " + gradle + " should have " + flag + " by default: " + none);
            var small = jvmArgs(gradle, "small", "-Xmx1g");
            check(small.contains("-Xmx1g") && defaults.stream().noneMatch(small::contains), "org.gradle.jvmargs=-Xmx1g should drop the defaults on " + gradle + ": " + small);
            var recommended = fix(pitfalls, "org.gradle.jvmargs=");
            var fixedArgs = jvmArgs(gradle, "recommended", recommended);
            check(fixedArgs.contains("-XX:MaxMetaspaceSize=512m") && fixedArgs.contains("-XX:+HeapDumpOnOutOfMemoryError"), "The recommended JVM arguments should keep the limits on " + gradle + ": " + fixedArgs);
        }
        for (var flag : defaults) check(pitfalls.contains("`" + flag + "`"), "pitfalls.md should name the default " + flag);
        testedOn(PITFALLS, "| `org.gradle.jvmargs=-Xmx1g` |", G8, G9);

        // gradle.properties in the Gradle user home wins over the project, -P wins over both.
        var properties = HOME.resolve("gradle.properties");
        var original = Files.exists(properties) ? read(properties) : null;
        try {
            Files.writeString(properties, (original == null ? "" : original + "\n") + "verifyPrecedence=home\n");
            var precedence = project("precedence", Map.of(
                    "settings.gradle.kts", "rootProject.name = \"demo\"\n",
                    "gradle.properties", "verifyPrecedence=project\n",
                    "build.gradle.kts", "val value = providers.gradleProperty(\"verifyPrecedence\")\ntasks.register(\"show\") { doLast { println(\"value \" + value.get()) } }\n"));
            check(gradle(G9, precedence, "show").output().contains("value home"), "gradle.properties in the Gradle user home should win");
            check(gradle(G9, precedence, "show", "-PverifyPrecedence=cli").output().contains("value cli"), "-P should win over gradle.properties");
        } finally {
            if (original == null) Files.delete(properties);
            else Files.writeString(properties, original);
        }
        testedOn(PITFALLS, "`~/.gradle/gradle.properties`", G9);

        // project at execution time with the configuration cache.
        for (var gradle : List.of(G8, G9)) {
            var dir = project("task-project-" + gradle, Map.of(
                    "settings.gradle.kts", "rootProject.name = \"demo\"\n",
                    "build.gradle.kts", "tasks.register(\"printVersion\") { doLast { println(project.version) } }\n"));
            var result = gradle(gradle, dir, "printVersion", "--configuration-cache");
            check(result.exit() != 0 && result.output().contains(quote(pitfalls, "With the configuration cache, the build fails: ")),
                    "project in a task action should fail with the configuration cache on " + gradle + ":\n" + result.tail());
        }
        testedOn(PITFALLS, "`project` in a task action", G8, G9);

        // Properties of a parent project, and the Kotlin DSL delegates.
        var parent = project("parent-lookup", Map.of(
                "settings.gradle.kts", "rootProject.name = \"demo\"\ninclude(\"child\")\n",
                "build.gradle.kts", "extra[\"shared\"] = \"from-root\"\nval hello by tasks.registering { doLast { println(\"hello\") } }\n",
                "child/build.gradle.kts", "val shared: String by project\nprintln(\"child sees \" + shared)\n"));
        var lookup = gradle(G9, parent, "help", "--warning-mode=all");
        check(lookup.exit() == 0 && lookup.output().contains("child sees from-root"), "The child should still see the property of the root project on 9:\n" + lookup.tail());
        check(lookup.output().contains("Implicit lookup of properties in parent projects has been deprecated. This will fail with an error in Gradle 10."),
                "Gradle 9 should deprecate the lookup in parent projects:\n" + lookup.tail());
        check(lookup.output().contains("The 'val name by registering { }' property delegate syntax has been deprecated. This is scheduled to be removed in Gradle 10."),
                "Gradle 9 should deprecate by registering");
        check(lookup.output().contains("The 'val name: Type by project' property delegate syntax has been deprecated. This is scheduled to be removed in Gradle 10."),
                "Gradle 9 should deprecate by project");
        testedOn(PITFALLS, "`val x: String by project`", G9);
        check(flat(read(UPGRADE.resolve("references/to-10.md"))).contains("Tested on 9.9.4: the warnings for `by tasks.registering`, `by project` and a property found in the parent project."),
                "to-10.md should say what the test checks");
    }

    static String jvmArgs(String gradle, String name, String jvmargs) throws Exception {
        var files = new LinkedHashMap<String, String>();
        files.put("settings.gradle.kts", "rootProject.name = \"demo\"\n");
        files.put("build.gradle.kts", "import java.lang.management.ManagementFactory\n"
                + "tasks.register(\"jvmArgs\") { doLast { println(\"JVM \" + ManagementFactory.getRuntimeMXBean().inputArguments.joinToString(\" \")) } }\n");
        if (jvmargs != null) files.put("gradle.properties", "org.gradle.jvmargs=" + jvmargs + "\n");
        var result = gradle(gradle, project("jvmargs-" + name + "-" + gradle, files), "jvmArgs");
        var matcher = Pattern.compile("JVM (.*)").matcher(result.output());
        return matcher.find() ? matcher.group(1) : result.tail();
    }

    /** The versions of jackson-module-parameter-names and jackson-databind. */
    static String jackson(String name, String plugins, String bom) throws Exception {
        var dir = project("jackson-" + name, Map.of(
                "settings.gradle.kts", "rootProject.name = \"demo\"\n",
                "build.gradle.kts", plugins + "repositories { mavenCentral() }\n"
                        + "dependencies {\n    " + bom + "\n    implementation(\"com.fasterxml.jackson.module:jackson-module-parameter-names:2.19.0\")\n}\n"
                        + "tasks.register(\"versions\") {\n"
                        + "    val ids = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts.map { all -> all.map { it.id.componentIdentifier.displayName } }\n"
                        + "    doLast { ids.get().forEach { println(\"resolved \" + it) } }\n"
                        + "}\n"));
        var output = gradle(G9, dir, "versions").output();
        return version(output, "jackson-module-parameter-names") + " " + version(output, "jackson-databind");
    }

    static String version(String output, String artifact) {
        var matcher = Pattern.compile("resolved [\\w.]+:" + artifact + ":(\\S+)").matcher(output);
        return matcher.find() ? matcher.group(1) : "none";
    }

    /** A module in a Maven repository: a POM and an empty JAR. */
    static void module(Path repo, String artifact, String version, String dependency) throws IOException {
        var dir = repo.resolve("demo/" + artifact + "/" + version);
        Files.createDirectories(dir);
        var dependencies = dependency.isEmpty() ? "" : "<dependencies><dependency><groupId>demo</groupId><artifactId>" + dependency.split(":")[0]
                + "</artifactId><version>" + dependency.split(":")[1] + "</version></dependency></dependencies>";
        Files.writeString(dir.resolve(artifact + "-" + version + ".pom"), "<project><modelVersion>4.0.0</modelVersion><groupId>demo</groupId><artifactId>" + artifact
                + "</artifactId><version>" + version + "</version>" + dependencies + "</project>");
        try (var jar = new JarOutputStream(Files.newOutputStream(dir.resolve(artifact + "-" + version + ".jar")), new Manifest())) {
            jar.flush();
        }
    }

    // ---------------------------------------------------------------- upgrades

    static void upgrades() throws Exception {
        var to9 = flat(read(UPGRADE.resolve("references/to-9.md")));

        // JavaExec.main, in the Groovy DSL.
        var javaExec = project("java-exec", Map.of(
                "settings.gradle", "rootProject.name = 'demo'\n",
                "build.gradle", "plugins { id 'java' }\ntasks.register('runApp', JavaExec) {\n    main = 'demo.App'\n    classpath = sourceSets.main.runtimeClasspath\n}\n",
                "src/main/java/demo/App.java", "package demo; public class App { public static void main(String[] a) { System.out.println(\"ran App\"); } }"));
        var javaExec8 = gradle(G8, javaExec, "runApp", "--warning-mode=all");
        check(javaExec8.exit() == 0 && javaExec8.output().contains("ran App") && javaExec8.output().matches("(?s).*main property has been deprecated.*"),
                "Gradle 8.14 should run JavaExec.main with a deprecation warning:\n" + javaExec8.tail());
        var javaExec9 = gradle(G9, javaExec, "runApp");
        check(javaExec9.exit() != 0 && javaExec9.output().contains("Could not set unknown property 'main'") && to9.contains("`Could not set unknown property 'main'`"),
                "Gradle 9 should fail on JavaExec.main:\n" + javaExec9.tail());

        // jcenter().
        var jcenter = project("jcenter", Map.of("settings.gradle.kts", "rootProject.name = \"demo\"\n", "build.gradle.kts", "plugins { java }\nrepositories { jcenter() }\n"));
        var jcenter8 = gradle(G8, jcenter, "help", "--warning-mode=all");
        check(jcenter8.exit() == 0 && jcenter8.output().matches("(?s).*jcenter.*deprecated.*"), "Gradle 8.14 should deprecate jcenter():\n" + jcenter8.tail());
        var jcenter9 = gradle(G9, jcenter, "help");
        check(jcenter9.exit() != 0 && jcenter9.output().contains("Unresolved reference 'jcenter'") && to9.contains("`Unresolved reference 'jcenter'`"), "Gradle 9 should not know jcenter():\n" + jcenter9.tail());

        // archivesBaseName, in the Groovy DSL.
        var base = project("archives-base-name", Map.of("settings.gradle", "rootProject.name = 'demo'\n", "build.gradle", "plugins { id 'base' }\narchivesBaseName = 'other'\n"));
        var base8 = gradle(G8, base, "help", "--warning-mode=all");
        check(base8.exit() == 0 && base8.output().matches("(?s).*BasePluginConvention.*deprecated.*"), "Gradle 8.14 should deprecate archivesBaseName:\n" + base8.tail());
        var base9 = gradle(G9, base, "help");
        check(base9.exit() != 0 && base9.output().contains("Could not set unknown property 'archivesBaseName'") && to9.contains("`Could not set unknown property`"),
                "Gradle 9 should fail on archivesBaseName:\n" + base9.tail());

        // Archives: dates and permissions, and the fix from to-9.md.
        var fixMatcher = Pattern.compile("Fix with `([^`]+)`").matcher(to9);
        var fix = fixMatcher.find() ? fixMatcher.group(1) : "missing";
        for (var gradle : List.of(G8, G9)) {
            var plain = distribution(gradle, "plain", "");
            var expected = gradle.equals(G8) ? 0755 : 0644;
            check(plain.mode("app/extra.sh") == expected, "On " + gradle + ", a script in the distribution should have " + Integer.toOctalString(expected) + ", has " + Integer.toOctalString(plain.mode("app/extra.sh")));
            check(plain.mode("app/bin/app") == 0755, "On " + gradle + ", the start script should stay executable");
            if (gradle.equals(G9)) check(plain.date().equals("1980-02-01"), "Gradle 9 should date archive entries 1980-02-01, not " + plain.date());
            var fixed = distribution(gradle, "fixed", "distributions { main { contents { " + fix + " } } }\n");
            check(fixed.mode("app/extra.sh") == 0755, "On " + gradle + ", the fix in to-9.md should make the script executable");
        }
        check(to9.contains("dates of 1980-02-01"), "to-9.md should name the date of archive entries");
    }

    record Archive(Map<String, Integer> modes, String date) {
        int mode(String entry) {
            return modes.getOrDefault(entry, -1);
        }
    }

    static Archive distribution(String gradle, String name, String extra) throws Exception {
        var dir = project("dist-" + name + "-" + gradle, Map.of(
                "settings.gradle.kts", "rootProject.name = \"app\"\n",
                "build.gradle.kts", "plugins { application }\napplication { mainClass = \"demo.App\" }\n" + extra,
                "src/main/java/demo/App.java", "package demo; public class App { public static void main(String[] a) {} }",
                "src/dist/extra.sh", "#!/bin/sh\necho extra\n"));
        Files.setPosixFilePermissions(dir.resolve("src/dist/extra.sh"), PosixFilePermissions.fromString("rwxr-xr-x"));
        var result = gradle(gradle, dir, "distZip", "--warning-mode=fail");
        check(result.exit() == 0, "distZip should pass on " + gradle + ":\n" + result.tail());
        var zip = dir.resolve("build/distributions/app.zip");
        if (!Files.exists(zip)) return new Archive(Map.of(), "none");
        String date;
        try (var file = new ZipFile(zip.toFile())) {
            date = file.getEntry("app/extra.sh").getTimeLocal().toLocalDate().toString();
        }
        return new Archive(unixModes(zip), date);
    }

    /** The Unix permissions of each entry, from the central directory of a ZIP file. */
    static Map<String, Integer> unixModes(Path zip) throws IOException {
        var bytes = Files.readAllBytes(zip);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int end = bytes.length - 22;
        while (end >= 0 && buffer.getInt(end) != 0x06054b50) end--;
        int entries = buffer.getShort(end + 10) & 0xffff;
        int at = buffer.getInt(end + 16);
        var modes = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < entries; i++) {
            int name = buffer.getShort(at + 28) & 0xffff, extra = buffer.getShort(at + 30) & 0xffff, comment = buffer.getShort(at + 32) & 0xffff;
            modes.put(new String(bytes, at + 46, name, StandardCharsets.UTF_8), (buffer.getInt(at + 38) >>> 16) & 0777);
            at += 46 + name + extra + comment;
        }
        return modes;
    }

    // ---------------------------------------------------------------- wrapper

    static void wrapper() throws Exception {
        var doc = read(WRAPPER);
        var flatDoc = flat(doc);
        var sha8 = get("https://services.gradle.org/distributions/gradle-" + G8 + "-bin.zip.sha256").strip();
        var sha9 = get("https://services.gradle.org/distributions/gradle-" + G9 + "-bin.zip.sha256").strip();
        check(doc.contains("distributionSha256Sum=" + sha9), "wrapper.md should show the SHA-256 of Gradle " + G9 + ": " + sha9);
        check(doc.contains("curl -sL https://services.gradle.org/distributions/gradle-" + G9 + "-bin.zip.sha256"), "wrapper.md should fetch the checksum of " + G9);

        // The properties that 9.9 writes.
        var generated = project("wrapper-9", Map.of("settings.gradle.kts", "rootProject.name = \"demo\"\n"));
        check(doc.contains("./gradlew wrapper --gradle-version " + G9 + " --distribution-type bin --gradle-distribution-sha256-sum <sha-256>\n./gradlew wrapper\n"),
                "wrapper.md should show the two wrapper commands for " + G9);
        var result = gradle(G9, generated, "wrapper", "--gradle-version", G9, "--distribution-type", "bin", "--gradle-distribution-sha256-sum", sha9);
        check(result.exit() == 0, "The wrapper task should pass:\n" + result.tail());
        var properties = properties(generated);
        check(properties.equals(String.join("\n", block(doc, "distributionBase=").strip().lines().sorted().toList())),
                "The generated properties should match wrapper.md:\n" + properties);

        // The keys that 8.14 writes.
        var old = project("wrapper-8", Map.of("settings.gradle.kts", "rootProject.name = \"demo\"\n"));
        gradle(G8, old, "wrapper", "--gradle-version", G8);
        var oldProperties = properties(old);
        check(!oldProperties.contains("retries=") && !oldProperties.contains("retryBackOffMs=") && oldProperties.contains("validateDistributionUrl=true"),
                "Gradle 8.14 should write validateDistributionUrl but not retries and retryBackOffMs:\n" + oldProperties);
        check(flatDoc.contains("8.14.9 has neither `retries` nor `retryBackOffMs`"), "wrapper.md should name the keys that 8.14.9 lacks");

        // From an 8.14 wrapper to 9.9: the first run changes only the properties, the second the JAR and the scripts.
        var url8 = zip(G8).toUri().toString();
        var url9 = zip(G9).toUri().toString();
        var upgrade = project("wrapper-upgrade", Map.of("settings.gradle.kts", "rootProject.name = \"demo\"\n"));
        gradle(G8, upgrade, "wrapper", "--gradle-distribution-url", url8, "--gradle-distribution-sha256-sum", sha8);
        var files8 = wrapperFiles(upgrade);
        var step1 = run(upgrade, Map.of(), "sh", "gradlew", "--console=plain", "wrapper", "--gradle-distribution-url", url9, "--gradle-distribution-sha256-sum", sha9);
        check(step1.exit() == 0 && properties(upgrade).contains("gradle-" + G9 + "-bin.zip"), "The first wrapper run should change the URL:\n" + step1.tail());
        check(wrapperFiles(upgrade).equals(files8), "The first wrapper run should keep the JAR and the scripts of " + G8);
        var step2 = run(upgrade, Map.of(), "sh", "gradlew", "--console=plain", "wrapper");
        check(step2.exit() == 0 && wrapperFiles(upgrade).equals(wrapperFiles(generated)), "The second wrapper run should write the JAR and the scripts of " + G9 + ":\n" + step2.tail());
        if (files8.equals(wrapperFiles(generated))) NOTES.add("The wrapper files of " + G8 + " and " + G9 + " are the same; the two-step check proves nothing");
        check(properties(upgrade).contains("distributionSha256Sum=" + sha9) && properties(upgrade).contains("distributionUrl=https\\://services.gradle.org/distributions/gradle-" + G9 + "-bin.zip"),
                "Gradle 9.9 should keep the checksum and write the URL on services.gradle.org:\n" + properties(upgrade));
        check(flatDoc.contains("Tested from 7.6.6 and 8.14.9 to 9.9.4"), "wrapper.md should name the versions of the two-step test");

        // 9.9 does not change the version without a new checksum.
        var drop = gradle(G9, upgrade, "wrapper", "--gradle-version", "9.9.3");
        check(drop.exit() != 0 && drop.output().contains("contains distributionSha256Sum property, but the wrapper configuration does not have one"),
                "Gradle 9.9 should not change the version without a checksum:\n" + drop.tail());
        check(flatDoc.contains("`--gradle-version` without `--gradle-distribution-sha256-sum` fails"), "wrapper.md should say that a new version needs a new checksum");

        // A mirror URL is lost; 9.9 keeps networkTimeout and the distribution type, 8.14 does not.
        for (var gradle : List.of(G8, G9)) {
            var keep = project("wrapper-keep-" + gradle, Map.of("settings.gradle.kts", "rootProject.name = \"demo\"\n"));
            gradle(gradle, keep, "wrapper", "--gradle-version", gradle, "--distribution-type", "all");
            var file = keep.resolve("gradle/wrapper/gradle-wrapper.properties");
            Files.writeString(file, read(file).replace("networkTimeout=10000", "networkTimeout=20000"));
            gradle(gradle, keep, "wrapper");
            boolean kept = properties(keep).contains("networkTimeout=20000") && properties(keep).contains("gradle-" + gradle + "-all.zip");
            check(kept == gradle.equals(G9), "Gradle " + gradle + " should " + (gradle.equals(G9) ? "keep" : "reset") + " networkTimeout and the distribution type:\n" + properties(keep));
            var mirror = "https://downloads.gradle.org/distributions/gradle-" + gradle + "-bin.zip";
            gradle(gradle, keep, "wrapper", "--gradle-distribution-url", mirror);
            check(properties(keep).contains("downloads.gradle.org"), "The wrapper task should write the mirror URL on " + gradle);
            gradle(gradle, keep, "wrapper");
            check(properties(keep).contains("distributionUrl=https\\://services.gradle.org/"), "Gradle " + gradle + " should write the URL on services.gradle.org again:\n" + properties(keep));
        }
        check(flatDoc.contains("Gradle 9.9 keeps `networkTimeout` and the distribution type of the existing file. 8.14.9 resets them to the defaults."),
                "wrapper.md should say what 9.9 keeps");

        // A wrong checksum stops the wrapper.
        var wrongHome = CACHE.resolve("wrong-checksum-home");
        deleteTree(wrongHome);
        var file = upgrade.resolve("gradle/wrapper/gradle-wrapper.properties");
        Files.writeString(file, read(file).replace(sha9, "0".repeat(64)).replaceAll("distributionUrl=.*", Matcher.quoteReplacement("distributionUrl=" + url9.replace(":", "\\:"))));
        var wrong = run(upgrade, Map.of("GRADLE_USER_HOME", wrongHome.toString()), "sh", "gradlew", "--console=plain", "help");
        check(wrong.exit() != 0 && wrong.output().contains("Verification of Gradle distribution failed!") && doc.contains("`Verification of Gradle distribution failed!`"),
                "A wrong checksum should stop the wrapper:\n" + wrong.tail());
        deleteTree(wrongHome);

        // GitHub Actions.
        var setup = get("https://raw.githubusercontent.com/gradle/actions/v6/setup-gradle/action.yml");
        check(setup.contains("When 'true' (the default) the action will automatically validate all wrapper jars"), "setup-gradle should validate the wrapper by default");
        check(status("https://raw.githubusercontent.com/gradle/actions/v6/wrapper-validation/action.yml") == 200, "gradle/actions/wrapper-validation@v6 should exist");
        check(doc.contains("`gradle/actions/wrapper-validation@v6`") && doc.contains("`gradle/actions/setup-gradle@v6`"), "wrapper.md should name the actions with v6");
        var latest = HTTP.send(HttpRequest.newBuilder(URI.create("https://github.com/gradle/actions/releases/latest")).build(), HttpResponse.BodyHandlers.discarding()).uri().toString();
        if (!latest.contains("/tag/v6.")) NOTES.add("The newest gradle/actions release is " + latest);
    }

    static String properties(Path dir) throws IOException {
        return String.join("\n", read(dir.resolve("gradle/wrapper/gradle-wrapper.properties")).strip().lines().filter(l -> !l.startsWith("#")).sorted().toList());
    }

    static List<String> wrapperFiles(Path dir) throws Exception {
        var shas = new ArrayList<String>();
        for (var file : List.of("gradle/wrapper/gradle-wrapper.jar", "gradlew", "gradlew.bat")) shas.add(sha256(dir.resolve(file)));
        return shas;
    }

    // ---------------------------------------------------------------- helpers

    record Result(int exit, String output) {
        String tail() {
            var lines = output.lines().toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 15), lines.size()));
        }
    }

    static Result gradle(String gradle, Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("sh", dist(gradle).resolve("bin/gradle").toString(), "--console=plain"));
        command.addAll(List.of(args));
        return run(dir, Map.of(), command.toArray(String[]::new));
    }

    static Result run(Path dir, Map<String, String> env, String... command) throws Exception {
        var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().put("GRADLE_USER_HOME", HOME.toString());
        builder.environment().remove("GRADLE_OPTS");
        builder.environment().remove("JAVA_OPTS");
        builder.environment().putAll(env);
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    static Path project(String name, Map<String, String> files) throws IOException {
        var dir = work.resolve(name);
        for (var file : files.entrySet()) {
            var path = dir.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
        return dir;
    }

    /** The XML results of a test task. */
    static String results(Path dir, String task) throws IOException {
        var results = dir.resolve("build/test-results/" + task);
        if (!Files.isDirectory(results)) return "";
        var all = new StringBuilder();
        try (Stream<Path> files = Files.list(results)) {
            for (var file : files.filter(f -> f.toString().endsWith(".xml")).toList()) all.append(read(file));
        }
        return all.toString();
    }

    /** The number of tests in the XML results of a test task. */
    static int tests(Path dir, String task) throws IOException {
        var results = dir.resolve("build/test-results/" + task);
        if (!Files.isDirectory(results)) return 0;
        int count = 0;
        try (Stream<Path> files = Files.list(results)) {
            for (var file : files.filter(f -> f.toString().endsWith(".xml")).toList()) {
                var matcher = Pattern.compile("<testsuite [^>]*tests=\"(\\d+)\"").matcher(read(file));
                if (matcher.find()) count += Integer.parseInt(matcher.group(1));
            }
        }
        return count;
    }

    /** The row of a table that contains {@code text} must list each version in its last cell. */
    static void testedOn(Path file, String text, String... versions) throws IOException {
        var rows = Files.readAllLines(file).stream().filter(l -> l.startsWith("|") && l.contains(text)).toList();
        check(rows.size() == 1, rows.size() + " rows of " + file.getFileName() + " contain " + text);
        if (rows.size() != 1) return;
        var cells = rows.get(0).split("(?<!\\\\)\\|");
        var last = cells[cells.length - 1].strip();
        for (var version : versions) check(last.contains(version), file.getFileName() + ", " + text + ": the last cell should name " + version);
    }

    /** The code span that follows {@code before}, for example the error message that a skill quotes. */
    static String quote(String markdown, String before) {
        int at = markdown.indexOf(before);
        if (at < 0) return "missing: " + before;
        var matcher = Pattern.compile("`([^`]+)`").matcher(markdown.substring(at + before.length()));
        return matcher.find() ? matcher.group(1) : "missing";
    }

    /** The value of the code span in pitfalls.md that starts with {@code start}, without {@code start}. */
    static String fix(String markdown, String start) {
        var matcher = Pattern.compile("`" + Pattern.quote(start) + "([^`]+)`").matcher(markdown);
        String found = "missing";
        while (matcher.find()) found = matcher.group(1);
        return found;
    }

    static String block(String markdown, String marker) {
        var matcher = Pattern.compile("```\\w*\\n(.*?)```", Pattern.DOTALL).matcher(markdown);
        while (matcher.find()) if (matcher.group(1).contains(marker)) return matcher.group(1);
        throw new IllegalStateException("No block with " + marker);
    }

    static String field(String json, String name) {
        var matcher = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return matcher.find() ? matcher.group(1) : "";
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    static String read(Path file) throws IOException {
        return Files.readString(file);
    }

    /** Markdown with each run of white space as one space, so that sentences can be found across line breaks. */
    static String flat(String markdown) {
        return markdown.replaceAll("\\s+", " ");
    }

    static String text(String html) {
        var text = html.replaceAll("(?s)<script.*?</script>|<style.*?</style>", "").replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"");
        var entities = Pattern.compile("&#(\\d+);").matcher(text);
        var decoded = entities.replaceAll(m -> Matcher.quoteReplacement(switch (m.group(1)) {
            case "8216", "8217", "39" -> "'";
            case "8220", "8221" -> "\"";
            default -> String.valueOf((char) Integer.parseInt(m.group(1)));
        }));
        return decoded.replaceAll("\\s+", " ").replace(" .", ".").replace(" ,", ",").replace("( ", "(").replace(" )", ")");
    }

    static List<String> versionsOf(String metadata) throws Exception {
        return Pattern.compile("<version>([^<]+)</version>").matcher(get(metadata)).results().map(m -> m.group(1)).toList();
    }

    static String newest(List<String> versions) {
        return versions.stream().filter(v -> v.matches("[\\d.]+")).max(VerifyGradle::compare).orElseThrow();
    }

    static int compare(String a, String b) {
        var x = a.split("\\.");
        var y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i].replaceAll("\\D.*", "")) : 0;
            int q = i < y.length ? Integer.parseInt(y[i].replaceAll("\\D.*", "")) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    /** The distribution, downloaded once and checked against its published SHA-256. */
    static Path zip(String gradle) throws Exception {
        var file = CACHE.resolve("gradle-" + gradle + "-bin.zip");
        if (Files.exists(file)) return file;
        var url = "https://services.gradle.org/distributions/gradle-" + gradle + "-bin.zip";
        Files.createDirectories(CACHE);
        var part = Files.createTempFile(CACHE, "download", ".part");
        try {
            var response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + url);
            if (!sha256(part).equals(get(url + ".sha256").strip())) throw new IOException("Wrong SHA-256 for " + url);
            return Files.move(part, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** The unpacked distribution. */
    static Path dist(String gradle) throws Exception {
        var home = CACHE.resolve("gradle-" + gradle);
        if (Files.exists(home.resolve("bin/gradle"))) return home;
        var part = Files.createTempDirectory(CACHE, "unpack");
        try (var zip = new ZipFile(zip(gradle).toFile())) {
            for (var entry : zip.stream().toList()) {
                var target = part.resolve(entry.getName()).normalize();
                if (!target.startsWith(part)) throw new IOException("Bad entry " + entry.getName());
                if (entry.isDirectory()) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    try (var in = zip.getInputStream(entry)) {
                        Files.copy(in, target);
                    }
                }
            }
        }
        Files.move(part.resolve("gradle-" + gradle), home, StandardCopyOption.ATOMIC_MOVE);
        deleteTree(part);
        return home;
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> paths = Files.walk(dir)) {
            for (var path : paths.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) Files.delete(path);
        }
    }

    static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    static int status(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    static String get(String url) throws Exception {
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + url);
        return response.body();
    }

    static String page(String url) throws Exception {
        var page = PAGES.get(url);
        if (page == null) PAGES.put(url, page = get(url));
        return page;
    }
}
