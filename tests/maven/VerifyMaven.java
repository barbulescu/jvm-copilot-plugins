import java.io.IOException;
import java.io.InputStream;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * Checks the maven plugin. Run from the repository root with JDK 21 or newer: {@code java tests/maven/VerifyMaven.java}
 *
 * <p>It reads Maven and its plugins from Maven Central and compares them with the skills: the Java each Maven needs, the
 * plugin versions Maven uses when the POM names none, the Maven version each plugin needs. Then it runs real builds with
 * Maven 3.8, 3.9, 3.10 and 4.0, for the complete POM in {@code pom.md}, for each pitfall and for the wrapper. Everything is
 * cached in {@code $TMPDIR/verify-maven}, with its own local repository, so {@code ~/.m2} stays as it is.
 */
class VerifyMaven {
    static final Path BUILD = Path.of("plugins/maven/skills/maven-build");
    static final Path UPGRADE = Path.of("plugins/maven/skills/maven-upgrade");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-maven");
    static final Path REPO = CACHE.resolve("repository");
    static final List<String> PROBLEMS = new ArrayList<>();
    static final List<String> NOTES = new ArrayList<>();
    static int checks;
    static Path work;

    /** The Maven versions that the skills name. */
    static final String M36 = "3.6.3", M38 = "3.8.9", M39 = "3.9.16", M310_0 = "3.10.0", M310 = "3.10.3", M4 = "4.0.0-rc-7";

    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() < 21) {
            System.err.println("Run this with JDK 21 or newer.");
            System.exit(2);
        }
        Files.createDirectories(REPO);
        work = Files.createTempDirectory("verify-maven");
        versions();
        defaults();
        plugins();
        completePom();
        pitfalls();
        upgrades();
        wrapper();
        links();
        NOTES.forEach(n -> System.out.println("NOTE: " + n));
        PROBLEMS.forEach(System.out::println);
        System.out.println(checks + " checks, " + PROBLEMS.size() + " errors");
        System.exit(PROBLEMS.isEmpty() ? 0 : 1);
    }

    // ---------------------------------------------------------------- versions

    /** The table of Maven versions in maven-build, and the Java each one needs. */
    static void versions() throws Exception {
        var skill = read(BUILD.resolve("SKILL.md"));
        var all = versionsOf("org/apache/maven/apache-maven");
        var stable = all.stream().filter(v -> v.matches("\\d+\\.\\d+\\.\\d+")).toList();
        var newest39 = newest(stable, "3.9.");
        var newest310 = newest(stable, "3.10.");
        var newest38 = newest(stable, "3.8.");
        var newest4 = all.stream().filter(v -> v.startsWith("4.")).reduce((a, b) -> b).orElseThrow();
        check(newest38.equals(M38), "The newest 3.8 is " + newest38 + ", the test uses " + M38);
        check(skill.contains("| 3.9.x | 8 | Supported, newest " + M39 + " |"), "maven-build should name 3.9 with Java 8 and " + M39);
        check(skill.contains("| 3.10.x | 8 | Supported, newest " + M310 + " |"), "maven-build should name 3.10 with Java 8 and " + M310);
        check(skill.contains("| 4.0.0 | 17 | Release candidate, newest " + M4 + " |"), "maven-build should name 4.0.0 with Java 17 and " + M4);
        check(skill.contains("| 3.6.3, 3.8.x | 7 |"), "maven-build should name 3.6.3 and 3.8 with Java 7");
        if (!newest39.equals(M39)) NOTES.add("Maven " + newest39 + " is out; update the skills and the test");
        if (!newest310.equals(M310)) NOTES.add("Maven " + newest310 + " is out; update the skills and the test");
        if (!newest4.equals(M4)) NOTES.add("Maven " + newest4 + " is out; update the skills and the test");
        if (stable.stream().anyMatch(v -> v.startsWith("4."))) NOTES.add("Maven 4 is released; the skills still call it a release candidate");

        var java = Map.of(M36, 7, M38, 7, M39, 8, M310, 8, M4, 17);
        for (var entry : java.entrySet()) {
            int major = classMajor(mavenJar("maven-core", entry.getKey()), "org/apache/maven/DefaultMaven.class");
            check(major - 44 == entry.getValue(), "Maven " + entry.getKey() + " needs Java " + (major - 44) + ", the skill says " + entry.getValue());
        }
        var history = text(get("https://maven.apache.org/docs/history.html"));
        var supported = Pattern.compile("These are currently ([\\d.]+) and ([\\d.]+)").matcher(history);
        if (supported.find() && !(supported.group(1).equals(M310) && supported.group(2).equals(M39))) {
            NOTES.add("The Maven team now supports " + supported.group(1) + " and " + supported.group(2));
        }
        check(history.contains("4.0.0-rc-7 Java 17"), "The release history should list 4.0.0-rc-7 with Java 17");
        check(read(UPGRADE.resolve("references/to-4.md")).contains("The newest is " + M4 + ", from 2026-09-24"), "to-4.md should name " + M4 + " and its date");
    }

    // ---------------------------------------------------------------- default plugin versions

    static Map<String, String> defaultPlugins(String maven) throws Exception {
        var versions = new TreeMap<String, String>();
        try (var zip = new ZipFile(mavenJar("maven-core", maven).toFile())) {
            var bindings = zip.getEntry("META-INF/plexus/default-bindings.xml");
            if (bindings != null) {
                Pattern.compile("org\\.apache\\.maven\\.plugins:(maven-[a-z-]+-plugin):([^:<\\s]+):")
                        .matcher(new String(zip.getInputStream(bindings).readAllBytes(), StandardCharsets.UTF_8))
                        .results().forEach(m -> versions.putIfAbsent(m.group(1), m.group(2)));
            } else {
                Pattern.compile("(?m)^lifecycle\\.(maven-[a-z-]+-plugin)=(\\S+)")
                        .matcher(new String(zip.getInputStream(zip.getEntry("org/apache/maven/lifecycle/plugin-versions.properties")).readAllBytes(), StandardCharsets.UTF_8))
                        .results().forEach(m -> versions.put(m.group(1), m.group(2)));
            }
        }
        return versions;
    }

    static void defaults() throws Exception {
        var m38 = defaultPlugins(M38);
        var m39 = defaultPlugins(M39);
        var m36 = defaultPlugins(M36);
        check(m36.get("maven-surefire-plugin").equals("2.12.4") && m38.get("maven-surefire-plugin").equals("2.12.4"), "3.6.3 and 3.8.8 should use surefire 2.12.4");
        check(m36.get("maven-compiler-plugin").equals("3.1") && m38.get("maven-compiler-plugin").equals("3.1"), "3.6.3 and 3.8.8 should use compiler 3.1");
        var line = "compiler " + m38.get("maven-compiler-plugin") + " → " + m39.get("maven-compiler-plugin") + ", surefire "
                + m38.get("maven-surefire-plugin") + " → " + m39.get("maven-surefire-plugin") + ", jar " + m38.get("maven-jar-plugin")
                + " → " + m39.get("maven-jar-plugin") + " (" + M38 + " → " + M39 + ")";
        check(read(UPGRADE.resolve("references/to-3.9.md")).contains(line), "to-3.9.md should say: " + line);
        check(defaultPlugins(M4).containsKey("maven-surefire-plugin"), "Maven 4 should define a default surefire version");

        // The super POM sets the timestamp from 3.10.0 on.
        check(!superPom(M39).contains("outputTimestamp"), "The super POM of " + M39 + " should not set project.build.outputTimestamp");
        check(superPom(M310_0).contains("<project.build.outputTimestamp>1980-02-01T00:00:00Z</project.build.outputTimestamp>"),
                "The super POM of 3.10.0 should set project.build.outputTimestamp to 1980-02-01");
    }

    static String superPom(String maven) throws Exception {
        try (var zip = new ZipFile(mavenJar("maven-model-builder", maven).toFile())) {
            return new String(zip.getInputStream(zip.getEntry("org/apache/maven/model/pom-4.0.0.xml")).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---------------------------------------------------------------- plugins

    static void plugins() throws Exception {
        var pom = read(BUILD.resolve("references/pom.md"));
        var pinned = Pattern.compile("<artifactId>(maven-[a-z-]+-plugin)</artifactId><version>([^<]+)</version>").matcher(pom).results()
                .collect(LinkedHashMap<String, String>::new, (map, m) -> map.put(m.group(1), m.group(2)), Map::putAll);
        check(pinned.size() == 10, "pom.md should pin 10 plugins, it pins " + pinned.keySet());
        for (var entry : pinned.entrySet()) {
            var path = "org/apache/maven/plugins/" + entry.getKey();
            if (!versionsOf(path).contains(entry.getValue())) {
                check(false, entry.getKey() + " " + entry.getValue() + " does not exist");
                continue;
            }
            var newest = newest(versionsOf(path).stream().filter(v -> v.matches("[\\d.]+")).toList(), "");
            if (!newest.equals(entry.getValue())) NOTES.add(entry.getKey() + " " + newest + " is out, pom.md pins " + entry.getValue());
            var required = requiredMaven(path, entry.getValue());
            check(compare(required, "3.9.0") <= 0, entry.getKey() + " " + entry.getValue() + " needs Maven " + required + ", the POM allows 3.9.0");
        }
        // Surefire and failsafe: 3.7.0 needs 3.9.0, 3.6.1 is the last for 3.6.3.
        for (var plugin : List.of("maven-surefire-plugin", "maven-failsafe-plugin")) {
            var path = "org/apache/maven/plugins/" + plugin;
            check(requiredMaven(path, "3.7.0").equals("3.9.0"), plugin + " 3.7.0 should need Maven 3.9.0");
            String last = null;
            for (var v : versionsOf(path).stream().filter(v -> v.matches("3\\.[\\d.]+")).toList()) {
                if (compare(requiredMaven(path, v), "3.6.3") <= 0 && (last == null || compare(v, last) > 0)) last = v;
            }
            check("3.6.1".equals(last), "The last " + plugin + " for Maven 3.6.3 is " + last + ", pom.md says 3.6.1");
        }
        check(pom.contains("The last versions for Maven 3.6.3\n  are surefire and failsafe 3.6.1"), "pom.md should name surefire 3.6.1 for Maven 3.6.3");

        // Enforcer rules.
        var enforcer = pinned.get("maven-enforcer-plugin");
        var rules = jar("org/apache/maven/enforcer/enforcer-rules", enforcer);
        for (var rule : Pattern.compile("`((?:require|ban)[A-Za-z]+)`").matcher(pom + read(BUILD.resolve("references/pitfalls.md"))).results().map(m -> m.group(1)).distinct().toList()) {
            var name = Character.toUpperCase(rule.charAt(0)) + rule.substring(1);
            check(entries(rules).stream().anyMatch(e -> e.endsWith("/" + name + ".class")), "enforcer-rules " + enforcer + " has no rule " + rule);
        }
        // check-buildplan, the wrapper plugin, the flatten plugin.
        var artifact = "org/apache/maven/plugins/maven-artifact-plugin";
        check(pluginXml(artifact, newest(versionsOf(artifact).stream().filter(v -> v.matches("[\\d.]+")).toList(), "")).contains("<goal>check-buildplan</goal>"),
                "maven-artifact-plugin has no goal check-buildplan");
        var wrapper = "org/apache/maven/plugins/maven-wrapper-plugin";
        var wrapperNewest = newest(versionsOf(wrapper).stream().filter(v -> v.matches("[\\d.]+")).toList(), "");
        if (!wrapperNewest.equals("3.3.4")) NOTES.add("maven-wrapper-plugin " + wrapperNewest + " is out; wrapper.md uses 3.3.4");
        var wrapperXml = pluginXml(wrapper, "3.3.4");
        for (var property : List.of("${maven}", "${type}", "${distributionSha256Sum}")) {
            check(wrapperXml.contains(">" + property + "<"), "maven-wrapper-plugin 3.3.4 has no user property " + property);
        }
        var flatten = "org/codehaus/mojo/flatten-maven-plugin";
        var flattenNewest = newest(versionsOf(flatten).stream().filter(v -> v.matches("[\\d.]+")).toList(), "");
        if (!flattenNewest.equals("1.10.1")) NOTES.add("flatten-maven-plugin " + flattenNewest + " is out; pitfalls.md uses 1.10.1");
        check(requiredMaven(flatten, "1.10.1").equals("3.9.0"), "flatten-maven-plugin 1.10.1 should need Maven 3.9.0");
        check(Pattern.compile("<outputDirectory [^>]*default-value=\"\\$\\{project.build.directory}\"").matcher(pluginXml(flatten, "1.10.1")).find(),
                "flatten-maven-plugin 1.10.1 should write to the build directory");
    }

    // ---------------------------------------------------------------- the complete POM

    static void completePom() throws Exception {
        var pom = block(read(BUILD.resolve("references/pom.md")), "<!-- maven: 3.9.0 -->");
        for (var maven : List.of(M39, M310, M4)) {
            var dir = project("complete-" + maven, Map.of(
                    "pom.xml", pom,
                    ".mvn/.keep", "",
                    "src/main/java/com/example/Orders.java", "package com.example; public class Orders { public int count() { return 1; } }",
                    "src/test/java/com/example/OrdersTest.java", test("OrdersTest", "new Orders().count() == 1"),
                    "src/test/java/com/example/OrdersIT.java", test("OrdersIT", "new Orders().count() == 1")));
            var result = mvn(maven, dir, "verify");
            check(result.ok(), "The complete POM should build with Maven " + maven + ":\n" + result.tail());
            check(result.output().contains("Tests run: 1, Failures: 0") && count(result.output(), "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0\n") >= 2,
                    "The complete POM should run the unit test and the integration test with Maven " + maven);
        }
    }

    static String test(String name, String condition) {
        return "package com.example;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertTrue;\n"
                + "class " + name + " { @Test void check() { assertTrue(" + condition + "); } }\n";
    }

    // ---------------------------------------------------------------- pitfalls

    static final String JUNIT = "<dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>"
            + "<version>5.13.4</version><scope>test</scope></dependency></dependencies>";
    static final String FAILING = "package demo;\nimport org.junit.jupiter.api.Test;\nclass NAME { @Test void fails() { org.junit.jupiter.api.Assertions.fail(\"fails\"); } }\n";

    static String pom(String artifact, String inner) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n<modelVersion>4.0.0</modelVersion>\n<groupId>demo</groupId><artifactId>"
                + artifact + "</artifactId><version>1.0</version>\n" + inner + "\n</project>\n";
    }

    static final String ENCODING = "<project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>";

    static void pitfalls() throws Exception {
        var pitfalls = BUILD.resolve("references/pitfalls.md");

        // Surefire 2.12.4 does not run JUnit 5 tests.
        var noVersions = project("no-versions", Map.of(
                "pom.xml", pom("noversions", "<properties><maven.compiler.source>17</maven.compiler.source><maven.compiler.target>17</maven.compiler.target>" + ENCODING + "</properties>" + JUNIT),
                "src/test/java/demo/FailingTest.java", FAILING.replace("NAME", "FailingTest")));
        for (var maven : List.of(M36, M38)) {
            var result = mvn(maven, noVersions, "clean", "test");
            check(result.ok() && result.output().contains("Tests run: 0, Failures: 0"), "Maven " + maven + " should run no JUnit 5 test and pass:\n" + result.tail());
        }
        check(!mvn(M310, noVersions, "clean", "test").ok(), "Maven " + M310 + " should run the failing test and fail");
        testedOn(pitfalls, "No plugin versions, on Maven 3.8 or older", M36, M38);

        // Failsafe without verify.
        var failsafe = "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-failsafe-plugin</artifactId><version>3.7.0</version>"
                + "<executions><execution><goals><goal>integration-test</goal>GOALS</goals></execution></executions></plugin></plugins></build>";
        var properties = "<properties><maven.compiler.release>17</maven.compiler.release>" + ENCODING + "</properties>";
        for (var goals : List.of("", "<goal>verify</goal>")) {
            var dir = project("failsafe-" + goals.length(), Map.of("pom.xml", pom("failsafe", properties + JUNIT + failsafe.replace("GOALS", goals)),
                    "src/test/java/demo/FailingIT.java", FAILING.replace("NAME", "FailingIT")));
            var result = mvn(M39, dir, "verify");
            check(result.ok() == goals.isEmpty(), "Failsafe with goals integration-test" + (goals.isEmpty() ? "" : " and verify") + " should "
                    + (goals.isEmpty() ? "pass" : "fail") + " with a failing IT:\n" + result.tail());
        }
        testedOn(pitfalls, "Failsafe with only the `integration-test` goal", M39);

        // A plugin only in pluginManagement.
        var enforcer = "<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-enforcer-plugin</artifactId><version>3.7.0</version>"
                + "<executions><execution><id>never</id><goals><goal>enforce</goal></goals><configuration><rules><requireMavenVersion><version>[99,)</version>"
                + "</requireMavenVersion></rules></configuration></execution></executions></plugin>";
        var managed = project("managed", Map.of("pom.xml", pom("managed", "<packaging>pom</packaging><build><pluginManagement><plugins>" + enforcer + "</plugins></pluginManagement></build>")));
        check(mvn(M39, managed, "validate").ok(), "A plugin only in pluginManagement should not run");
        var used = project("used", Map.of("pom.xml", pom("used", "<packaging>pom</packaging><build><pluginManagement><plugins>" + enforcer
                + "</plugins></pluginManagement><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-enforcer-plugin</artifactId></plugin></plugins></build>")));
        check(!mvn(M39, used, "validate").ok(), "The plugin should run when it is also in <plugins>");
        testedOn(pitfalls, "A plugin only in `pluginManagement`", M39);

        // activeByDefault.
        var profiles = project("profiles", Map.of("pom.xml", pom("profiles", "<packaging>pom</packaging><profiles><profile><id>local</id><activation>"
                + "<activeByDefault>true</activeByDefault></activation></profile><profile><id>ci</id></profile></profiles>")));
        var help = "org.apache.maven.plugins:maven-help-plugin:3.5.1:active-profiles";
        check(mvn(M39, profiles, help).output().contains(" - local ("), "Without -P, the profile local should be active");
        var withCi = mvn(M39, profiles, help, "-Pci").output();
        check(withCi.contains(" - ci (") && !withCi.contains(" - local ("), "-Pci should turn the profile local off");
        testedOn(pitfalls, "A profile with `activeByDefault`", M39);

        // maven.test.skip and a test JAR.
        var testJar = project("test-jar", Map.of(
                "pom.xml", pom("p", "<packaging>pom</packaging><modules><module>a</module><module>b</module></modules>" + properties),
                "a/pom.xml", child("a", "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-jar-plugin</artifactId>"
                        + "<version>3.5.1</version><executions><execution><goals><goal>test-jar</goal></goals></execution></executions></plugin></plugins></build>"),
                "b/pom.xml", child("b", "<dependencies><dependency><groupId>demo</groupId><artifactId>a</artifactId><version>1.0</version><type>test-jar</type>"
                        + "<scope>test</scope></dependency></dependencies>"),
                "a/src/test/java/demo/Fixtures.java", "package demo; public class Fixtures { public static String name() { return \"x\"; } }",
                "b/src/test/java/demo/UsesFixtures.java", "package demo; class UsesFixtures { String n = Fixtures.name(); }"));
        check(mvn(M39, testJar, "clean", "package", "-DskipTests").ok(), "-DskipTests should build the test JAR");
        var skipped = mvn(M39, testJar, "clean", "package", "-Dmaven.test.skip=true");
        check(!skipped.ok() && skipped.output().contains("Could not resolve dependencies"), "-Dmaven.test.skip=true should break the module that uses the test JAR");
        testedOn(pitfalls, "`-Dmaven.test.skip=true` with a test JAR", M39);

        // Nearest wins.
        var graph = Files.createDirectories(work.resolve("graph-repo"));
        var repo = List.of("-Dmaven.repo.local=" + graph, "-Dmaven.repo.local.tail=" + REPO);
        installPom(graph, "x", "1.0", ""); installPom(graph, "x", "2.0", "");
        installPom(graph, "a", "1.0", dep("x", "1.0")); installPom(graph, "c", "1.0", dep("x", "2.0")); installPom(graph, "b", "1.0", dep("c", "1.0"));
        var app = project("app", Map.of("pom.xml", graphPom("app", dep("b", "1.0") + dep("a", "1.0"), "")));
        var tree = mvn(M39, app, args(repo, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree"));
        check(tree.output().contains("demo.graph:x:pom:1.0:compile") && !tree.output().contains("demo.graph:x:pom:2.0"), "Maven should pick x 1.0, the nearest:\n" + tree.tail());
        var upper = project("app-upper", Map.of("pom.xml", graphPom("app", dep("b", "1.0") + dep("a", "1.0"), "<build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>"
                + "<artifactId>maven-enforcer-plugin</artifactId><version>3.7.0</version><executions><execution><goals><goal>enforce</goal></goals><configuration><rules>"
                + "<requireUpperBoundDeps/></rules></configuration></execution></executions></plugin></plugins></build>")));
        check(!mvn(M39, upper, args(repo, "validate")).ok(), "requireUpperBoundDeps should fail for x 1.0 and 2.0");
        testedOn(pitfalls, "Two paths to the same dependency", M39);

        // BOMs.
        var databind = "<dependencies><dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId></dependency></dependencies>";
        var parentDir = project("bom-parent", Map.of(
                "pom.xml", pom("bomparent", "<packaging>pom</packaging><modules><module>child</module></modules><dependencyManagement><dependencies>"
                        + "<dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId><version>2.19.0</version></dependency>"
                        + "</dependencies></dependencyManagement>"),
                "child/pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo</groupId>"
                        + "<artifactId>bomparent</artifactId><version>1.0</version></parent><artifactId>child</artifactId><dependencyManagement><dependencies>"
                        + bom("2.17.0") + "</dependencies></dependencyManagement>" + databind + "</project>",
                ".mvn/.keep", ""));
        for (var maven : List.of(M39, M4)) {
            check(resolved(mvn(maven, parentDir.resolve("child"), "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree")).equals("2.19.0"),
                    "With Maven " + maven + ", the parent's direct entry should win over the child's BOM");
        }
        var twoBoms = project("two-boms", Map.of("pom.xml", pom("twoboms", "<dependencyManagement><dependencies>" + bom("2.17.0") + bom("2.18.0") + "</dependencies></dependencyManagement>" + databind)));
        check(resolved(mvn(M39, twoBoms, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree")).equals("2.17.0"), "The first imported BOM should win");
        testedOn(pitfalls, "A BOM imported after another BOM", M39, M4);
        var boot = "<parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>3.5.16</version><relativePath/></parent>";
        var bootImport = project("boot-import", Map.of("pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot
                + "<groupId>demo</groupId><artifactId>bootimport</artifactId><version>1.0</version><dependencyManagement><dependencies>" + bom("2.17.0")
                + "</dependencies></dependencyManagement>" + databind + "</project>"));
        check(resolved(mvn(M39, bootImport, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree")).equals("2.17.0"),
                "A BOM imported under the Spring Boot parent should win over the parent's BOM");
        var bootProperty = project("boot-property", Map.of("pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot
                + "<groupId>demo</groupId><artifactId>bootproperty</artifactId><version>1.0</version><properties><jackson-bom.version>2.17.0</jackson-bom.version></properties>"
                + databind + "</project>"));
        check(resolved(mvn(M39, bootProperty, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree")).equals("2.17.0"), "The property jackson-bom.version should change the version");
        check(read(BUILD.resolve("references/pom.md")).contains("Tested on Maven 3.9.16 and 4.0.0-rc-7:"), "pom.md should name the versions the BOM rules were tested on");

        // Duplicates.
        var dup = project("duplicate", Map.of("pom.xml", pom("duplicate", "<dependencies>" + lang3("3.17.0") + lang3("3.18.0") + "</dependencies>"), ".mvn/.keep", ""));
        var dup39 = mvn(M39, dup, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree");
        check(dup39.ok() && dup39.output().contains("must be unique") && dup39.output().contains("commons-lang3:jar:3.18.0"), "Maven 3.9 should warn and use the last declaration");
        for (var maven : List.of(M310_0, M310, M4)) check(!mvn(maven, dup, "validate").ok(), "Maven " + maven + " should fail for a duplicate dependency");
        testedOn(pitfalls, "The same dependency declared twice", M39, M310_0, M310, M4);

        // No Java version.
        var noJava = project("no-java", Map.of("pom.xml", pom("nojava", "<properties>" + ENCODING + "</properties>"), "src/main/java/demo/App.java", "package demo; public class App {}"));
        check(mvn(M38, noJava, "clean", "compile").output().contains("Source option 5 is no longer supported"), "Maven " + M38 + " should compile for Java 5 and fail");
        var compiled = mvn(M39, noJava, "clean", "compile");
        check(compiled.ok() && classMajor(noJava.resolve("target/classes/demo/App.class")) == 52, "Maven 3.9.16 should compile for Java 8");
        testedOn(pitfalls, "No Java version set", M38, M39);

        // source and target compared with release: the method descriptor that Java 8 does not have.
        var flip = "package demo; public class App { public static void main(String[] a) { java.nio.ByteBuffer.allocate(4).flip(); } }";
        for (var setting : List.of("<maven.compiler.source>8</maven.compiler.source><maven.compiler.target>8</maven.compiler.target>", "<maven.compiler.release>8</maven.compiler.release>")) {
            var dir = project("flip-" + setting.length(), Map.of("pom.xml", pom("flip", "<properties>" + setting + ENCODING + "</properties>"), "src/main/java/demo/App.java", flip));
            check(mvn(M39, dir, "clean", "compile").ok(), "The flip example should compile with " + setting);
            var bytes = new String(Files.readAllBytes(dir.resolve("target/classes/demo/App.class")), StandardCharsets.ISO_8859_1);
            boolean release = setting.contains("release");
            check(bytes.contains("()Ljava/nio/Buffer;") == release, (release ? "release 8" : "source and target 8") + " should " + (release ? "" : "not ")
                    + "call Buffer.flip(), the method that Java 8 has");
        }

        // ${revision} without flatten, and with the snippet from pitfalls.md.
        for (var maven : List.of(M39, M310, M4)) {
            var installed = revision(maven, "");
            check(installed.contains("${revision}") == !maven.equals(M4), "Maven " + maven + " should " + (maven.equals(M4) ? "not " : "") + "install ${revision}");
        }
        var snippet = block(read(pitfalls), "<artifactId>flatten-maven-plugin</artifactId>");
        check(!revision(M310, snippet).contains("${revision}"), "The flatten snippet should install the real version");
        testedOn(pitfalls, "`${revision}` in the version, without the flatten plugin", M39, M310, M4);

        // HTTP repositories.
        var http = project("http", Map.of("pom.xml", pom("http", "<repositories><repository><id>old</id><url>http://repo.example.com/maven2</url></repository></repositories>"
                + "<dependencies><dependency><groupId>demo.missing</groupId><artifactId>nothing</artifactId><version>1.0</version></dependency></dependencies>"), ".mvn/.keep", ""));
        for (var maven : List.of(M38, M39, M310, M4)) {
            check(mvn(maven, http, "-U", "dependency:resolve").output().contains("Blocked mirror for repositories"), "Maven " + maven + " should block HTTP repositories");
        }
        check(!settings("3.6.3").contains("maven-default-http-blocker") && settings("3.8.1").contains("maven-default-http-blocker"), "The HTTP blocker should come with 3.8.1");
        testedOn(pitfalls, "A repository with an `http://` URL", M38, M39, M310, M4);

        // Reproducible JARs.
        var jar = project("jar", Map.of("pom.xml", pom("jar", "<properties><maven.compiler.release>17</maven.compiler.release>" + ENCODING + "</properties>"),
                "src/main/java/demo/App.java", "package demo; public class App {}"));
        check(!jarTwice(M39, jar), "Maven 3.9 should build different JARs without project.build.outputTimestamp");
        check(jarTwice(M310, jar), "Maven 3.10 should build identical JARs");
        testedOn(pitfalls, "No `project.build.outputTimestamp` on Maven 3.9", M39, M310);

        // Spring Boot build-info.
        var buildInfo = "<build><plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId><executions><execution>"
                + "<goals><goal>build-info</goal></goals>CONFIG</execution></executions></plugin></plugins></build>";
        for (var config : List.of("", "<configuration><time>${maven.build.timestamp}</time></configuration>")) {
            var dir = project("build-info-" + config.length(), Map.of("pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot
                    + "<groupId>demo</groupId><artifactId>buildinfo</artifactId><version>1.0</version>" + buildInfo.replace("CONFIG", config) + "</project>"));
            check(mvn(M310, dir, "generate-resources").ok(), "build-info should run");
            var time = read(dir.resolve("target/classes/META-INF/build-info.properties"));
            check(time.contains("build.time=1980-02-01T00\\:00\\:00Z") == config.isEmpty(), "build-info " + (config.isEmpty() ? "should" : "should not") + " write 1980 with Maven 3.10");
        }
        testedOn(pitfalls, "Maven 3.10 and Spring Boot `build-info`", M310);

        // relativePath.
        var outer = project("relative", Map.of("pom.xml", pom("outer", "<packaging>pom</packaging>"),
                "child/pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" + boot.replace("<relativePath/>", "")
                        + "<groupId>demo</groupId><artifactId>child</artifactId><version>1.0</version></project>"));
        check(mvn(M310, outer.resolve("child"), "validate").output().contains("'parent.relativePath' of POM demo:child:1.0"), "Without relativePath, Maven should warn");

        // A version range resolves to the newest version.
        var range = project("range", Map.of("pom.xml", pom("range", "<dependencies>" + lang3("[3.0,)") + "</dependencies>")));
        var newestLang = newest(versionsOf("org/apache/commons/commons-lang3").stream().filter(v -> v.matches("[\\d.]+")).toList(), "");
        check(mvn(M310, range, "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree").output().contains("commons-lang3:jar:" + newestLang),
                "The range [3.0,) should resolve to commons-lang3 " + newestLang);
    }

    static String revision(String maven, String plugins) throws Exception {
        var repo = Files.createTempDirectory(work, "revision-repo");
        var dir = project("revision-" + maven + plugins.length(), Map.of(
                "pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><groupId>demo.rev</groupId><artifactId>root</artifactId>"
                        + "<version>${revision}</version><packaging>pom</packaging><properties><revision>1.2.3</revision></properties><modules><module>lib</module></modules>"
                        + (plugins.isEmpty() ? "" : "<build><plugins>" + plugins + "</plugins></build>") + "</project>",
                "lib/pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo.rev</groupId>"
                        + "<artifactId>root</artifactId><version>${revision}</version></parent><artifactId>lib</artifactId><packaging>pom</packaging></project>",
                ".mvn/.keep", ""));
        var result = mvn(maven, dir, "install", "-Dmaven.repo.local=" + repo, "-Dmaven.repo.local.tail=" + REPO);
        check(result.ok(), "install with ${revision} should work on Maven " + maven + ":\n" + result.tail());
        var consumer = project("revision-user-" + maven + plugins.length(), Map.of("pom.xml", pom("user", "<packaging>pom</packaging><dependencies><dependency><groupId>demo.rev</groupId>"
                + "<artifactId>lib</artifactId><version>1.2.3</version><type>pom</type></dependency></dependencies>")));
        var installed = read(repo.resolve("demo/rev/lib/1.2.3/lib-1.2.3.pom"));
        var used = mvn(M39, consumer, "dependency:resolve", "-Dmaven.repo.local=" + repo, "-Dmaven.repo.local.tail=" + REPO);
        check(used.ok() == !installed.contains("${revision}"), "A consumer should resolve the installed POM exactly when it has the real version");
        if (maven.equals(M4)) {
            check(Files.exists(repo.resolve("demo/rev/lib/1.2.3/lib-1.2.3-build.pom")), "Maven 4 should also install the -build.pom");
        }
        return installed;
    }

    static boolean jarTwice(String maven, Path dir) throws Exception {
        check(mvn(maven, dir, "clean", "package").ok(), "The JAR should build with " + maven);
        var first = sha256(dir.resolve("target/jar-1.0.jar"));
        Thread.sleep(2100);
        check(mvn(maven, dir, "clean", "package").ok(), "The JAR should build again with " + maven);
        return first.equals(sha256(dir.resolve("target/jar-1.0.jar")));
    }

    static String bom(String version) {
        return "<dependency><groupId>com.fasterxml.jackson</groupId><artifactId>jackson-bom</artifactId><version>" + version + "</version><type>pom</type><scope>import</scope></dependency>";
    }

    static String lang3(String version) {
        return "<dependency><groupId>org.apache.commons</groupId><artifactId>commons-lang3</artifactId><version>" + version + "</version></dependency>";
    }

    static String resolved(Result result) {
        var matcher = Pattern.compile("jackson-databind:jar:([\\d.]+)").matcher(result.output());
        return matcher.find() ? matcher.group(1) : "nothing: " + result.tail();
    }

    static String child(String artifact, String inner) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><parent><groupId>demo</groupId><artifactId>p</artifactId>"
                + "<version>1.0</version></parent><artifactId>" + artifact + "</artifactId>" + inner + "</project>";
    }

    static String dep(String artifact, String version) {
        return "<dependency><groupId>demo.graph</groupId><artifactId>" + artifact + "</artifactId><version>" + version + "</version><type>pom</type></dependency>";
    }

    static String graphPom(String artifact, String dependencies, String build) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion><groupId>demo.graph</groupId><artifactId>" + artifact
                + "</artifactId><version>1.0</version><packaging>pom</packaging><dependencies>" + dependencies + "</dependencies>" + build + "</project>";
    }

    /** Writes a POM-only artifact straight into a local repository. */
    static void installPom(Path repo, String artifact, String version, String dependencies) throws IOException {
        var dir = Files.createDirectories(repo.resolve("demo/graph/" + artifact + "/" + version));
        Files.writeString(dir.resolve(artifact + "-" + version + ".pom"), "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>"
                + "<groupId>demo.graph</groupId><artifactId>" + artifact + "</artifactId><version>" + version + "</version><packaging>pom</packaging><dependencies>"
                + dependencies + "</dependencies></project>");
    }

    // ---------------------------------------------------------------- upgrade guides

    static void upgrades() throws Exception {
        var to4 = read(UPGRADE.resolve("references/to-4.md"));
        // Maven 4 warns about plugins without versions and about a missing .mvn directory.
        var plain = project("maven4-plain", Map.of("pom.xml", pom("plain", "<properties><maven.compiler.release>17</maven.compiler.release>" + ENCODING + "</properties>"),
                "src/main/java/demo/App.java", "package demo; public class App {}"));
        var output = mvn(M4, plain, "compile").output();
        check(output.contains("Version not locked for default bindings plugins"), "Maven 4 should warn about plugins without versions");
        check(output.contains("Unable to find the root directory"), "Maven 4 should warn without a .mvn directory");
        check(to4.contains("`Version not locked for default bindings plugins`") && to4.contains("`Unable to find the\n  root directory`"), "to-4.md should quote both warnings");

        // Model 4.1.0.
        var model = project("model-410", Map.of(
                "pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.1.0\" root=\"true\"><modelVersion>4.1.0</modelVersion><groupId>demo</groupId>"
                        + "<artifactId>model</artifactId><version>1.0</version><packaging>pom</packaging><subprojects><subproject>core</subproject></subprojects></project>",
                "core/pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.1.0\"><modelVersion>4.1.0</modelVersion><parent/><artifactId>core</artifactId><packaging>pom</packaging></project>"));
        var repo = Files.createTempDirectory(work, "model-repo");
        check(mvn(M4, model, "install", "-Dmaven.repo.local=" + repo, "-Dmaven.repo.local.tail=" + REPO).ok(), "Maven 4 should build a 4.1.0 POM with subprojects");
        check(read(repo.resolve("demo/core/1.0/core-1.0.pom")).contains("<modelVersion>4.0.0</modelVersion>"), "Maven 4 should install a consumer POM in model 4.0.0");
        check(mvn(M39, model, "validate").output().contains("Unknown attribute 'root'"), "Maven 3.9 should not read a 4.1.0 POM");

        // mvnup exists.
        check(Files.exists(dist(M4).resolve("bin/mvnup")), "Maven 4 should bring mvnup");
        // Plugin validation values.
        try (var zip = new ZipFile(dist(M39).resolve("lib/maven-core-" + M39 + ".jar").toFile())) {
            var bytes = new String(zip.getInputStream(zip.getEntry("org/apache/maven/plugin/internal/DefaultPluginValidationManager.class")).readAllBytes(), StandardCharsets.ISO_8859_1);
            check(bytes.contains("VERBOSE"), "maven.plugin.validation should accept VERBOSE");
        }
    }

    // ---------------------------------------------------------------- wrapper

    static void wrapper() throws Exception {
        var doc = read(BUILD.resolve("references/wrapper.md"));
        var zip = "org/apache/maven/apache-maven/" + M39 + "/apache-maven-" + M39 + "-bin.zip";
        var sha = sha256(download(zip));
        check(doc.contains("distributionSha256Sum=" + sha), "wrapper.md should show the SHA-256 of Maven " + M39 + ": " + sha);
        check(status(CENTRAL + zip + ".sha512") == 200 && status(CENTRAL + zip + ".sha1") == 200 && status(CENTRAL + zip + ".sha256") == 404,
                "Maven Central should publish SHA-512 and SHA-1 files for the ZIP, but no SHA-256 file");

        var home = Files.createDirectories(work.resolve("wrapper-home"));
        var env = Map.of("MAVEN_USER_HOME", home.toString());
        var dir = project("wrapper", Map.of("pom.xml", pom("wrapper", "<packaging>pom</packaging>")));
        var goal = "org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper";
        check(mvn(M39, dir, goal, "-Dmaven=" + M39, "-DdistributionSha256Sum=" + sha).ok(), "The wrapper goal should run");
        var properties = read(dir.resolve(".mvn/wrapper/maven-wrapper.properties"));
        var expected = block(doc, "wrapperVersion=3.3.4");
        check(properties.strip().endsWith(expected.strip().substring(expected.strip().indexOf("wrapperVersion"))) || properties.contains(expected.strip()),
                "The generated properties should match wrapper.md:\n" + properties);
        check(!Files.exists(dir.resolve(".mvn/wrapper/maven-wrapper.jar")), "Plugin 3.3.4 should not create a JAR");
        var version = run(dir, env, "sh", "mvnw", "-v");
        check(version.output().contains("Apache Maven " + M39), "mvnw should run Maven " + M39 + ":\n" + version.tail());
        Files.writeString(dir.resolve(".mvn/wrapper/maven-wrapper.properties"), properties.replace(sha, "0".repeat(64)));
        deleteTree(home);
        check(run(dir, env, "sh", "mvnw", "-v").output().contains("Failed to validate Maven distribution SHA-256"), "mvnw should refuse a wrong checksum");
        var mvnw = read(dir.resolve("mvnw"));
        for (var variable : List.of("MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD")) check(mvnw.contains(variable), "mvnw should read " + variable);

        // Old wrappers have a JAR; 3.3.0 no longer creates one; 3.3.4 removes it.
        var old = project("wrapper-old", Map.of("pom.xml", pom("old", "<packaging>pom</packaging>")));
        check(mvn(M39, old, "org.apache.maven.plugins:maven-wrapper-plugin:3.2.0:wrapper", "-Dmaven=" + M38).ok(), "Plugin 3.2.0 should run");
        check(Files.exists(old.resolve(".mvn/wrapper/maven-wrapper.jar")), "Plugin 3.2.0 should create a JAR");
        check(mvn(M39, old, goal, "-Dmaven=" + M39).ok(), "Plugin 3.3.4 should replace the old wrapper");
        check(!Files.exists(old.resolve(".mvn/wrapper/maven-wrapper.jar")) && read(old.resolve(".mvn/wrapper/maven-wrapper.properties")).contains("distributionType=only-script"),
                "Plugin 3.3.4 should remove the JAR and write only-script");
        var fresh = project("wrapper-330", Map.of("pom.xml", pom("fresh", "<packaging>pom</packaging>")));
        check(mvn(M39, fresh, "org.apache.maven.plugins:maven-wrapper-plugin:3.3.0:wrapper", "-Dmaven=" + M39).ok()
                && !Files.exists(fresh.resolve(".mvn/wrapper/maven-wrapper.jar")), "Plugin 3.3.0 should already create only-script");
        check(doc.contains("Plugin 3.3.0 and newer create the type `only-script`"), "wrapper.md should say that 3.3.0 creates only-script");
    }

    // ---------------------------------------------------------------- helpers

    record Result(int exit, String output) {
        boolean ok() { return exit == 0; }
        String tail() {
            var lines = output.lines().filter(l -> l.contains("ERROR") || l.contains("BUILD") || l.contains("WARN")).toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 12), lines.size()));
        }
    }

    /** Every link in the plugin answers. */
    static void links() throws Exception {
        var urls = new java.util.TreeSet<String>();
        try (Stream<Path> files = Files.walk(Path.of("plugins/maven"))) {
            for (var file : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                Pattern.compile("https://[^\\s)`>\\]\"]+").matcher(read(file)).results().map(m -> m.group().replaceAll("[.,]$", "")).forEach(urls::add);
            }
        }
        for (var url : urls) {
            var code = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            check(code == 200, "The link does not answer (" + code + "): " + url);
        }
    }

    static Result mvn(String maven, Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("sh", dist(maven).resolve("bin/mvn").toString(), "-B", "-ntp"));
        if (Arrays.stream(args).noneMatch(a -> a.startsWith("-Dmaven.repo.local="))) command.add("-Dmaven.repo.local=" + REPO);
        command.addAll(List.of(args));
        return run(dir, Map.of(), command.toArray(String[]::new));
    }

    static Result run(Path dir, Map<String, String> env, String... command) throws Exception {
        var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().remove("MAVEN_OPTS");
        builder.environment().remove("MAVEN_ARGS");
        builder.environment().putAll(env);
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    static String[] args(List<String> first, String... rest) {
        var all = new ArrayList<>(first);
        all.addAll(List.of(rest));
        return all.toArray(String[]::new);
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

    /** The row of a table that contains {@code text} must list each version in its last cell. */
    static void testedOn(Path file, String text, String... versions) throws IOException {
        var rows = Files.readAllLines(file).stream().filter(l -> l.startsWith("|") && l.contains(text)).toList();
        check(rows.size() == 1, rows.size() + " rows of " + file.getFileName() + " contain " + text);
        if (rows.size() != 1) return;
        var cells = rows.get(0).split("(?<!\\\\)\\|");
        var last = cells[cells.length - 1].strip();
        for (var version : versions) check(last.contains(version), file.getFileName() + ", " + text + ": the last cell should name " + version);
    }

    static String block(String markdown, String marker) {
        var matcher = Pattern.compile("```\\w*\\n(.*?)```", Pattern.DOTALL).matcher(markdown);
        while (matcher.find()) if (matcher.group(1).contains(marker)) return matcher.group(1);
        throw new IllegalStateException("No block with " + marker);
    }

    static int count(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }

    static void check(boolean ok, String problem) {
        checks++;
        if (!ok) PROBLEMS.add(problem);
    }

    static String read(Path file) throws IOException {
        return Files.readString(file);
    }

    static String text(String html) {
        return html.replaceAll("(?s)<script.*?</script>|<style.*?</style>", "").replaceAll("<[^>]+>", " ").replace("&nbsp;", " ")
                .replace("&#8217;", "'").replaceAll("\\s+", " ");
    }

    static List<String> versionsOf(String artifact) throws Exception {
        return Pattern.compile("<version>([^<]+)</version>").matcher(read(download(artifact + "/maven-metadata.xml"))).results().map(m -> m.group(1)).toList();
    }

    static String newest(List<String> versions, String prefix) {
        return versions.stream().filter(v -> v.startsWith(prefix)).max(VerifyMaven::compare).orElseThrow();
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

    static Path jar(String artifact, String version) throws Exception {
        var name = artifact.substring(artifact.lastIndexOf('/') + 1);
        return download(artifact + "/" + version + "/" + name + "-" + version + ".jar");
    }

    static Path mavenJar(String module, String maven) throws Exception {
        return jar("org/apache/maven/" + module, maven);
    }

    static String pluginXml(String artifact, String version) throws Exception {
        try (var zip = new ZipFile(jar(artifact, version).toFile())) {
            return new String(zip.getInputStream(zip.getEntry("META-INF/maven/plugin.xml")).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static String requiredMaven(String artifact, String version) throws Exception {
        var matcher = Pattern.compile("<requiredMavenVersion>([^<]+)</requiredMavenVersion>").matcher(pluginXml(artifact, version));
        return matcher.find() ? matcher.group(1).replaceAll("[\\[(,)\\]]", "") : "0";
    }

    static List<String> entries(Path jar) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            return zip.stream().map(e -> e.getName()).toList();
        }
    }

    static int classMajor(Path jar, String entry) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            return major(zip.getInputStream(zip.getEntry(entry)));
        }
    }

    static int classMajor(Path file) throws IOException {
        try (var in = Files.newInputStream(file)) {
            return major(in);
        }
    }

    static int major(InputStream in) throws IOException {
        var bytes = in.readNBytes(8);
        return ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
    }

    static String settings(String maven) throws Exception {
        var file = download("org/apache/maven/apache-maven/" + maven + "/apache-maven-" + maven + "-bin.zip");
        try (var zip = new ZipFile(file.toFile())) {
            return new String(zip.getInputStream(zip.getEntry("apache-maven-" + maven + "/conf/settings.xml")).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Downloads and unpacks a Maven distribution, after checking its checksum. */
    static Path dist(String maven) throws Exception {
        var home = CACHE.resolve("apache-maven-" + maven);
        if (Files.exists(home.resolve("bin/mvn"))) return home;
        var path = "org/apache/maven/apache-maven/" + maven + "/apache-maven-" + maven + "-bin.zip";
        var file = download(path);
        // Old releases only have a SHA-1 file.
        var algorithm = status(CENTRAL + path + ".sha512") == 200 ? "SHA-512" : "SHA-1";
        var expected = read(download(path + (algorithm.equals("SHA-512") ? ".sha512" : ".sha1"))).strip().split("\\s+")[0];
        var actual = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)));
        if (!actual.equalsIgnoreCase(expected)) throw new IOException("Wrong " + algorithm + " for " + file);
        var part = Files.createTempDirectory(CACHE, "unpack");
        try (var zip = new ZipFile(file.toFile())) {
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
        Files.move(part.resolve("apache-maven-" + maven), home, StandardCopyOption.ATOMIC_MOVE);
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
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    static String get(String url) throws Exception {
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + url);
        return response.body();
    }

    /** Metadata is loaded again once a day; everything else is kept. */
    static Path download(String path) throws Exception {
        var target = CACHE.resolve("files").resolve(path.replace('/', '_'));
        boolean metadata = path.endsWith("maven-metadata.xml");
        if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
            return target;
        }
        Files.createDirectories(target.getParent());
        var part = Files.createTempFile(target.getParent(), "download", ".part");
        try {
            var response = HTTP.send(HttpRequest.newBuilder(URI.create(CENTRAL + path)).build(), HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " for " + path);
            return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
