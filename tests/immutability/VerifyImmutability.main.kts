#!/usr/bin/env kotlin
/*
 * Checks the immutability plugin. Run from the repository root with JDK 25 or newer:
 * kotlin tests/immutability/VerifyImmutability.main.kts
 *
 * It reads the Spring Boot BOMs, the Kotlin standard library, JEP 500 and the Jackson 3 migration guide, and compares them
 * with the skills, and it compiles a probe for each Java feature with --release of its version and of the one before. Then
 * it builds Maven projects: plain Java with Lombok and plain Kotlin with their examples and a probe for each pitfall, and
 * Spring Boot 3.5 and 4.2 projects on H2 with the Spring examples and probes, also without -parameters, without
 * jackson-module-kotlin, and with JPA. It runs the search of immutability-refactor on samples and checks every link.
 * Everything is cached in $TMPDIR/verify-immutability, with its own local Maven repository, so ~/.m2 stays as it is. It
 * needs no Docker.
 */

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/immutability/skills/immutability-code")
val refactor: Path = Path.of("plugins/immutability/skills/immutability-refactor")
val skillFile: Path = code.resolve("SKILL.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val refactorFile: Path = refactor.resolve("SKILL.md")
val conversionsFile: Path = refactor.resolve("references/conversions.md")
val kotlinFeaturesFile: Path = Path.of("plugins/kotlin/skills/kotlin-code/references/features.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-immutability")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val jackson35 = "2.21.4"
val jackson42 = "3.1.9"
val hibernate35 = "6.6.53.Final"
val hibernate42 = "7.4.18.Final"
val kotlinVersion = "2.4.21"
val kotlinNext = "2.5.0"
val lombokVersion = "1.18.48"
val junitVersion = "5.14.5"
val mavenVersion = "3.9.16"
val jackson3Guide = "https://raw.githubusercontent.com/FasterXML/jackson/main/jackson3/MIGRATING_TO_JACKSON_3.md"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val skill = read(skillFile)
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    for (line in listOf("3.5", "4.0", "4.1", "4.2")) {
        val bom = read(download(bomPath(newest(boots, "$line."))))
        val jackson = property(bom, "jackson-bom.version").substringBefore('.')
        val hibernate = property(bom, "hibernate.version").split('.').take(2).joinToString(".")
        check("| $line | $jackson | $hibernate |" in skill, "immutability-code should list Spring Boot $line with Jackson $jackson and Hibernate $hibernate")
    }
    val bom35 = read(download(bomPath(boot35)))
    val bom42 = read(download(bomPath(boot42)))
    check(property(bom35, "jackson-bom.version") == jackson35 && property(bom35, "hibernate.version") == hibernate35, "Spring Boot $boot35 should manage Jackson $jackson35 and Hibernate $hibernate35")
    check(property(bom42, "jackson-bom.version") == jackson42 && property(bom42, "hibernate.version") == hibernate42, "Spring Boot $boot42 should manage Jackson $jackson42 and Hibernate $hibernate42")
    check(property(read(download(bomPath("4.0.0"))), "jackson-bom.version").startsWith("3.0."), "Spring Boot 4.0.0 should bring Jackson 3.0")
    val header = "Java is JDK 25, Kotlin is $kotlinVersion, Lombok is $lombokVersion. Boot 3.5 is Spring Boot $boot35 with Jackson $jackson35"
    check(header in flat(read(pitfallsFile)) && header in flat(read(conversionsFile)), "pitfalls.md and conversions.md should name the tested versions: $header")
    check(
        "and Hibernate ${hibernate35.removeSuffix(".Final")}, Boot 4.2 is Spring Boot $boot42 with Jackson $jackson42 and Hibernate ${hibernate42.removeSuffix(".Final")}" in flat(read(pitfallsFile)),
        "pitfalls.md should name the Hibernate versions",
    )
    if (newest(boots, "3.5.") != boot35) notes += "Spring Boot ${newest(boots, "3.5.")} is out, the skills name $boot35"
    if (newest(boots, "4.2.") != boot42) notes += "Spring Boot ${newest(boots, "4.2.")} is out, the skills name $boot42"
    val kotlins = versionsOf("org/jetbrains/kotlin/kotlin-stdlib").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    if (newest(kotlins, "2.4.") != kotlinVersion) notes += "Kotlin ${newest(kotlins, "2.4.")} is out, the skills name $kotlinVersion"
    if (newest(kotlins, "2.5.") != kotlinNext) notes += "Kotlin ${newest(kotlins, "2.5.")} is out, pitfalls.md names $kotlinNext"
    val lomboks = versionsOf("org/projectlombok/lombok").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    if (newest(lomboks, "1.") != lombokVersion) notes += "Lombok ${newest(lomboks, "1.")} is out, the skills name $lombokVersion"
}

/** Each Java feature compiles with --release of its version and not with the one before. */
fun javaFeatures() {
    val skill = read(skillFile)
    val features = listOf(
        Triple("| `List.of`, `Set.of`, `Map.of` | Java 9 |", 9, "Object f() { return java.util.List.of(1); }"),
        Triple("`Collectors.toUnmodifiableList()` | Java 10 |", 10, "Object f() { return java.util.List.copyOf(java.util.List.of()); } Object g() { return java.util.stream.Collectors.toUnmodifiableList(); }"),
        Triple("| Records, `Stream.toList()` | Java 16 |", 16, "record R(int a) {} Object f() { return java.util.stream.Stream.of(1).toList(); }"),
    )
    val compiler = ToolProvider.getSystemJavaCompiler()
    for ((row, release, body) in features) {
        check(row in skill, "immutability-code should have the row $row")
        val dir = Files.createTempDirectory(work, "since")
        val source = dir.resolve("P.java").also { it.writeText("class P { $body }\n") }
        fun compiles(version: Int): Boolean = compiler.run(null, ByteArrayOutputStream(), ByteArrayOutputStream(), "--release", "$version", "-d", dir.toString(), source.toString()) == 0
        check(compiles(release) && !compiles(release - 1), "$row should compile with --release $release and not with ${release - 1}")
    }
}

fun kotlinFeatures() {
    val skill = read(skillFile)
    check("| `buildList`, `buildSet`, `buildMap` | Kotlin 1.6 |" in skill, "immutability-code should list buildList from Kotlin 1.6")
    check("| `buildList`, `buildSet`, `buildMap` | 1.6 |" in read(kotlinFeaturesFile), "kotlin-code, whose check compiles it, should agree that buildList came in 1.6")
    check("| `@ConsistentCopyVisibility` | Kotlin 2.0.20 |" in skill, "immutability-code should list @ConsistentCopyVisibility from Kotlin 2.0.20")
    val entry = "kotlin/ConsistentCopyVisibility.class"
    val before = entries(download("org/jetbrains/kotlin/kotlin-stdlib/2.0.10/kotlin-stdlib-2.0.10.jar"))
    val after = entries(download("org/jetbrains/kotlin/kotlin-stdlib/2.0.20/kotlin-stdlib-2.0.20.jar"))
    check(entry !in before && entry in after, "@ConsistentCopyVisibility should come with kotlin-stdlib 2.0.20")
}

/** JEP 500 and the Jackson 3 migration guide say what the version table claims. */
fun sources() {
    val jep = fetch("https://openjdk.org/jeps/500").replace(Regex("<[^>]*>"), " ").replace("&#8201;", " ").replace(Regex("\\s+"), " ")
    check("Release 26" in jep && "In JDK 26, we will restrict deep reflection so that, by default, mutating a final field causes a warning" in jep, "JEP 500 should warn about final field mutation from JDK 26")
    check("| A warning when deep reflection changes a `final` field ([JEP 500](https://openjdk.org/jeps/500)) | Java 26 |" in read(skillFile), "immutability-code should list JEP 500 for Java 26")
    val guide = fetch(jackson3Guide)
    check("`MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS` (disabled in 3.0)" in guide, "The Jackson 3 guide should say that final fields are no longer mutators")
    check("`DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES` (enabled in 3.0)" in guide, "The Jackson 3 guide should say that null primitives fail")
    check("`MapperFeature.SORT_PROPERTIES_ALPHABETICALLY` (enabled in 3.0)" in guide, "The Jackson 3 guide should say that properties are sorted")
    check("are fully immutable in 3.x" in guide, "The Jackson 3 guide should say that ObjectMapper is immutable")
    val skill = read(skillFile)
    check("| An immutable `ObjectMapper`: changes only through `rebuild()` | Jackson 3.0 (Spring Boot 4.0) |" in skill, "immutability-code should list the immutable ObjectMapper for Jackson 3.0")
    check("| Jackson leaves `final` fields alone, and fails for a missing primitive | Jackson 3.0 (Spring Boot 4.0) |" in skill, "immutability-code should list the Jackson 3.0 defaults")
}

fun bomPath(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

fun property(pom: String, name: String): String = Regex("<${Regex.escape(name)}>([^<]+)</").find(pom)?.groupValues?.get(1) ?: "missing"

// ---------------------------------------------------------------- Maven projects

fun plainPom(name: String, kotlin: Boolean, kotlinRelease: String = kotlinVersion): String {
    val build = if (kotlin) {
        """
        <build>
          <testSourceDirectory>src/test/kotlin</testSourceDirectory>
          <plugins>
            <plugin>
              <groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId><version>$kotlinRelease</version>
              <executions><execution><id>test-compile</id><goals><goal>test-compile</goal></goals></execution></executions>
              <configuration><jvmTarget>21</jvmTarget></configuration>
            </plugin>
          </plugins>
        </build>
        """
    } else {
        """
        <build>
          <plugins>
            <plugin>
              <groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
              <configuration>
                <annotationProcessorPaths><path><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombokVersion</version></path></annotationProcessorPaths>
              </configuration>
            </plugin>
          </plugins>
        </build>
        """
    }
    val extra = if (kotlin) {
        "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId><version>$kotlinRelease</version></dependency>"
    } else {
        "<dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>$lombokVersion</version><scope>provided</scope></dependency>"
    }
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>demo</groupId><artifactId>$name</artifactId><version>1.0</version>
          <properties><maven.compiler.release>21</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
          <dependencyManagement><dependencies>
            <dependency><groupId>org.junit</groupId><artifactId>junit-bom</artifactId><version>$junitVersion</version><type>pom</type><scope>import</scope></dependency>
          </dependencies></dependencyManagement>
          <dependencies>
            <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
            $extra
          </dependencies>
          $build
        </project>
    """.trimIndent() + "\n"
}

fun bootPom(name: String, boot: String, dependencies: String, kotlin: Boolean, parameters: Boolean = true): String {
    val plugins = StringBuilder()
    if (kotlin) {
        plugins.append($$"""
            <plugin>
              <groupId>org.jetbrains.kotlin</groupId>
              <artifactId>kotlin-maven-plugin</artifactId>
              <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
              <dependencies>
                <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency>
              </dependencies>
            </plugin>
        """)
    }
    if (!parameters) {
        plugins.append("<plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><configuration><parameters>false</parameters></configuration></plugin>")
    }
    val kotlinDependencies = """
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId></dependency>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-reflect</artifactId></dependency>
    """
    val test = if (kotlin) "<testSourceDirectory>src/test/kotlin</testSourceDirectory>" else ""
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
          <groupId>demo</groupId><artifactId>$name</artifactId><version>1.0</version>
          <properties><java.version>21</java.version>${if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else ""}</properties>
          <dependencies>
            $dependencies
            ${if (kotlin) kotlinDependencies else ""}
          </dependencies>
          <build>$test<plugins>$plugins</plugins></build>
        </project>
    """.trimIndent() + "\n"
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

fun h2() = dependency("com.h2database", "h2", "runtime")

fun testStarter() = boot("spring-boot-starter-test", "test")

fun web(boot: String) = boot(if (boot.startsWith("3.")) "spring-boot-starter-web" else "spring-boot-starter-webmvc")

fun jacksonStarter(boot: String) = boot(if (boot.startsWith("3.")) "spring-boot-starter-json" else "spring-boot-starter-jackson")

fun kotlinModule(boot: String) = dependency(if (boot.startsWith("3.")) "com.fasterxml.jackson.module" else "tools.jackson.module", "jackson-module-kotlin")

fun project(name: String, pom: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom)
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

/** Spring Boot 3 names for code written for Spring Boot 4, as patterns.md says. */
fun toBoot3(source: String): String = source
    .replace("tools.jackson.databind.json.JsonMapper", "com.fasterxml.jackson.databind.ObjectMapper")
    .replace("tools.jackson", "com.fasterxml.jackson")
    .replace(Regex("\\bJsonMapper\\b"), "ObjectMapper")

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean, val marker: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> =
    Regex("```(java|kotlin)\\n// immutability: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(patternsFile))
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()

fun exampleFiles(examples: List<Example>, spring: Boolean, convert: (String) -> String): Map<String, String> = examples.flatMap { example ->
    val folder = if (example.kotlin) "kotlin" else "java"
    val extension = if (example.kotlin) "kt" else "java"
    val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
    val files = mutableListOf("src/test/$folder/${example.packageName}/${example.tests.first()}.$extension" to header + convert(example.source))
    if (spring) files += "src/main/java/${example.packageName}/ExampleApplication.java" to application(example.packageName)
    files
}.toMap()

fun checkExamplesRan(dir: Path, chosen: List<Example>, label: String, result: Result) {
    for (example in chosen) for (test in example.tests) {
        check(passed(report(dir, test, example.packageName)), "$test should pass on $label:\n${failure(dir, test, example.packageName, result)}")
    }
}

// ---------------------------------------------------------------- plain Java and Kotlin

val javaProbe = """
    package probe;

    import java.util.ArrayList;
    import java.util.Arrays;
    import java.util.Date;
    import java.util.HashSet;
    import java.util.List;
    import java.util.Set;
    import java.util.concurrent.Callable;
    import java.util.stream.Collectors;
    import java.util.stream.Stream;
    import org.junit.jupiter.api.Test;

    class JavaProbeTest {
        record Order(String id, List<String> lines) {}
        record Key(List<String> parts) {}
        record Bytes(byte[] data) {}
        record Meeting(String title, Date at) {}

        static final class Holder {
            final String name;

            Holder(String name) {
                this.name = name;
            }
        }

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                return e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        @Test
        void probes() {
            List<String> lines = new ArrayList<>(List.of("a"));
            Order order = new Order("1", lines);
            lines.add("b");
            observe("record-caller-list", order.lines());
            observe("record-accessor-add", t(() -> { order.lines().add("c"); return order.lines(); }));
            List<String> base = new ArrayList<>(List.of("a"));
            List<String> view = java.util.Collections.unmodifiableList(base);
            base.add("b");
            observe("unmodifiable-view", view);
            observe("unmodifiable-add", t(() -> view.add("x")));
            observe("copyof-null-element", t(() -> List.copyOf(Arrays.asList("a", null))));
            observe("copyof-null-list", t(() -> List.copyOf(null)));
            observe("listof-contains-null", t(() -> List.of("a").contains(null)));
            observe("collector-null", t(() -> Stream.of("a", null).collect(Collectors.toUnmodifiableList())));
            observe("stream-tolist-null", t(() -> Stream.of("a", null).toList()));
            String[] array = {"a", "b"};
            List<String> asList = Arrays.asList(array);
            asList.set(0, "z");
            observe("aslist-set-array", array[0]);
            observe("aslist-add", t(() -> asList.add("c")));
            observe("aslist-remove", t(() -> asList.remove(0)));
            observe("bytes-equals", new Bytes(new byte[] {1}).equals(new Bytes(new byte[] {1})));
            Bytes bytes = new Bytes(new byte[] {1});
            bytes.data()[0] = 9;
            observe("bytes-changed", bytes.data()[0]);
            List<String> parts = new ArrayList<>(List.of("a"));
            Set<Key> keys = new HashSet<>(Set.of(new Key(parts)));
            parts.add("b");
            observe("key-contains", keys.contains(new Key(parts)) + " size=" + keys.size());
            Meeting meeting = new Meeting("m", new Date(0));
            meeting.at().setTime(86_400_000L);
            observe("date-changed", meeting.at().getTime());
            observe("reflect-class-final", t(() -> {
                Holder holder = new Holder("a");
                var field = Holder.class.getDeclaredField("name");
                field.setAccessible(true);
                field.set(holder, "b");
                return holder.name;
            }));
            observe("reflect-record-final", t(() -> {
                Order record = new Order("a", List.of());
                var field = Order.class.getDeclaredField("id");
                field.setAccessible(true);
                field.set(record, "b");
                return record.id();
            }));
        }
    }
""".trimIndent() + "\n"

val lombokProbe = """
    package probe;

    import java.lang.reflect.Modifier;
    import java.util.ArrayList;
    import java.util.List;
    import lombok.Builder;
    import lombok.Singular;
    import lombok.Value;
    import org.junit.jupiter.api.Test;

    class LombokProbeTest {
        @Value
        static class Order {
            String id;
            List<String> lines;
        }

        @Value
        @Builder
        static class Cart {
            String id;
            @Singular
            List<String> items;
        }

        @Test
        void probes() throws Exception {
            List<String> lines = new ArrayList<>(List.of("a"));
            Order order = new Order("1", lines);
            lines.add("b");
            JavaProbeTest.observe("value-caller-list", order.getLines());
            JavaProbeTest.observe("value-final", Modifier.isFinal(Order.class.getModifiers()) + " " + Modifier.isFinal(Order.class.getDeclaredField("lines").getModifiers()));
            List<String> source = new ArrayList<>(List.of("p", "q"));
            Cart cart = Cart.builder().id("c").items(source).build();
            source.add("r");
            JavaProbeTest.observe("singular-caller-list", cart.getItems());
            JavaProbeTest.observe("singular-add", JavaProbeTest.t(() -> cart.getItems().add("y")));
        }
    }
""".trimIndent() + "\n"

val kotlinProbe = $$"""
    package probe

    import org.junit.jupiter.api.Test

    data class KOrder(val id: String, val lines: List<String>)

    class KSafeOrder(val id: String, lines: List<String>) {
        val lines: List<String> = lines.toList()
    }

    data class Basket(val items: MutableList<String>)

    data class Email private constructor(val value: String) {
        companion object {
            fun of(value: String): Email {
                require("@" in value)
                return Email(value)
            }
        }
    }

    fun t(block: () -> Any?): String = try { block().toString() } catch (e: Exception) { "${e::class.simpleName}: ${e.message}" }

    fun observe(key: String, value: Any?) = println("OBSERVE $key=$value")

    class KotlinProbeTest {
        @Test
        @Suppress("UNCHECKED_CAST")
        fun probes() {
            val two = listOf("a", "b")
            observe("listof-class", two.javaClass.name)
            observe("listof-cast-set", t { (two as MutableList<String>).set(0, "z"); two })
            val lines = mutableListOf("a")
            val order = KOrder("1", lines)
            lines.add("b")
            observe("data-caller-list", order.lines)
            val given = mutableListOf("a", "b")
            val safe = KSafeOrder("1", given)
            given.add("c")
            observe("tolist-caller-list", safe.lines)
            val built = buildList { add("a"); add("b") }
            observe("buildlist-cast-add", t { (built as MutableList<String>).add("c") })
            observe("buildlist-cast-set", t { (built as MutableList<String>).set(0, "z") })
            val basket = Basket(mutableListOf("a"))
            basket.copy().items.add("b")
            observe("copy-shallow", basket.items)
            observe("copy-private-ctor", t { Email.of("a@b").copy(value = "invalid") })
        }
    }
""".trimIndent() + "\n"

val copyVisibility = """
    package probe

    @ConsistentCopyVisibility
    data class Email private constructor(val value: String) {
        companion object {
            fun of(value: String) = Email(value)
        }
    }

    fun changed() = Email.of("a@b").copy(value = "invalid")
""".trimIndent() + "\n"

fun plain(all: List<Example>) {
    val pitfalls = read(pitfallsFile)

    // Java with Lombok, and the Java examples
    val javaExamples = all.filter { it.marker == "java" }
    check(javaExamples.size == 1 && !javaExamples[0].kotlin, "patterns.md should have one plain Java example")
    val javaDir = project(
        "plain-java", plainPom("plain-java", false),
        exampleFiles(javaExamples, false) { it } + mapOf("src/test/java/probe/JavaProbeTest.java" to javaProbe, "src/test/java/probe/LombokProbeTest.java" to lombokProbe),
    )
    val java = mvnTest(javaDir)
    checkExamplesRan(javaDir, javaExamples, "Java 21", java)
    val seen = observations(java.output)
    check(seen["record-caller-list"] == "[a, b]" && seen["record-accessor-add"] == "[a, b, c]", "A record should keep the caller's list: $seen")
    check(seen["value-caller-list"] == "[a, b]" && seen["value-final"] == "true true", "Lombok @Value should make the class and fields final and keep the caller's list: $seen")
    check(seen["singular-caller-list"] == "[p, q]" && seen["singular-add"]?.startsWith("UnsupportedOperationException") == true, "@Singular should copy into a list that refuses add: $seen")
    check(seen["unmodifiable-view"] == "[a, b]" && seen["unmodifiable-add"]?.startsWith("UnsupportedOperationException") == true, "Collections.unmodifiableList should be a view: $seen")
    check(listOf("copyof-null-element", "copyof-null-list", "listof-contains-null", "collector-null").all { seen[it]?.startsWith("NullPointerException") == true }, "List.copyOf, List.of and toUnmodifiableList should throw for null: $seen")
    check(seen["stream-tolist-null"] == "[a, null]", "Stream.toList should keep null: $seen")
    check(seen["aslist-set-array"] == "z" && seen["aslist-add"]?.startsWith("UnsupportedOperationException") == true && seen["aslist-remove"]?.startsWith("UnsupportedOperationException") == true, "Arrays.asList should write through and refuse add and remove: $seen")
    check(seen["bytes-equals"] == "false" && seen["bytes-changed"] == "9", "A record with an array should compare by reference and change: $seen")
    check(seen["key-contains"] == "false size=1", "A changed key should not be found in the set that holds it: $seen")
    check(seen["date-changed"] == "86400000", "A Date in a record should change: $seen")
    check(seen["reflect-class-final"] == "b", "Reflection should change a final field of a class: $seen")
    val refused = quote(pitfalls, "`IllegalAccessException`, ")
    check(seen["reflect-record-final"]?.startsWith("IllegalAccessException: $refused") == true, "Reflection should not change a record field, with '$refused': $seen")
    check("`java.util.Arrays\$ArrayList`" in pitfalls, "pitfalls.md should name the class of listOf")
    for (row in listOf("A record or a Lombok `@Value` class", "`Collections.unmodifiableList(list)` stored", "`List.copyOf`, `List.of` or `Collectors.toUnmodifiableList()`", "`Arrays.asList(array)`", "An array in a record", "as a key of a `HashMap`", "`java.util.Date` or `Calendar`", "Trusting `final` in a class")) {
        testedOn(pitfallsFile, row, "25")
    }
    testedOn(pitfallsFile, "A record or a Lombok `@Value` class", lombokVersion)

    // Kotlin, and the Kotlin examples
    val kotlinExamples = all.filter { it.marker == "kotlin" }
    check(kotlinExamples.size == 1 && kotlinExamples[0].kotlin, "patterns.md should have one plain Kotlin example")
    val kotlinDir = project("plain-kotlin", plainPom("plain-kotlin", true), exampleFiles(kotlinExamples, false) { it } + mapOf("src/test/kotlin/probe/KotlinProbeTest.kt" to kotlinProbe))
    val kotlin = mvnTest(kotlinDir)
    checkExamplesRan(kotlinDir, kotlinExamples, "Kotlin $kotlinVersion", kotlin)
    val k = observations(kotlin.output)
    check(k["listof-class"] == "java.util.Arrays\$ArrayList" && k["listof-cast-set"] == "[z, b]", "listOf should be an Arrays\$ArrayList that a cast can change: $k")
    check(k["data-caller-list"] == "[a, b]" && k["tolist-caller-list"] == "[a, b]", "A data class should keep the caller's list, toList() should copy: $k")
    check(k["buildlist-cast-add"]?.startsWith("UnsupportedOperationException") == true && k["buildlist-cast-set"]?.startsWith("UnsupportedOperationException") == true, "buildList should refuse changes after a cast: $k")
    check(k["copy-shallow"] == "[a, b]", "copy() should share the list: $k")
    check(k["copy-private-ctor"] == "Email(value=invalid)", "copy() should go around the private constructor: $k")
    val warning = quote(pitfalls, "The compiler warns: ")
    check(warning in kotlin.output, "Kotlin $kotlinVersion should warn: $warning")
    check("This will become an error in language version 2.5" in kotlin.output, "Kotlin $kotlinVersion should say that the call of copy() becomes an error in 2.5")
    for (row in listOf("A Kotlin `List` taken as immutable", "`copy()` of a data class |", "A data class with a private constructor")) testedOn(pitfallsFile, row, "2.4")
    testedOn(pitfallsFile, "A data class with a private constructor", "2.5")

    // Kotlin 2.5 still only warns
    val nextDir = project("plain-kotlin-$kotlinNext", plainPom("plain-kotlin-next", true, kotlinNext), mapOf("src/test/kotlin/probe/KotlinProbeTest.kt" to kotlinProbe))
    val next = mvnTest(nextDir)
    check(warning in next.output && "This will become an error in a future release" in next.output && observations(next.output)["copy-private-ctor"] == "Email(value=invalid)", "Kotlin $kotlinNext should still only warn about copy():\n${next.tail()}")
    check("Kotlin 2.4 says the call will become an error in language version 2.5, but Kotlin $kotlinNext still only warns" in flat(pitfalls), "pitfalls.md should say that Kotlin $kotlinNext still only warns")

    // @ConsistentCopyVisibility makes copy() private
    val copyDir = project("copy-visibility", plainPom("copy-visibility", true), mapOf("src/test/kotlin/probe/Email.kt" to copyVisibility))
    val copy = exec(copyDir, mvn("test-compile"))
    check(copy.exit != 0 && "cannot access 'fun copy(" in copy.output.lowercase() && "it is private in 'probe.Email'" in copy.output, "@ConsistentCopyVisibility should make copy() private:\n${copy.tail()}")
}

// ---------------------------------------------------------------- Spring probes

val springMain = """
    package probe;

    import java.util.ArrayList;
    import java.util.List;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.boot.context.properties.ConfigurationProperties;
    import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
    import org.springframework.boot.context.properties.bind.DefaultValue;
    import org.springframework.cache.annotation.Cacheable;
    import org.springframework.cache.annotation.EnableCaching;
    import org.springframework.data.annotation.Id;
    import org.springframework.data.repository.ListCrudRepository;
    import org.springframework.stereotype.Service;

    @SpringBootApplication
    @EnableCaching
    @ConfigurationPropertiesScan
    public class ProbeApp {
    }

    @ConfigurationProperties("shop")
    record ShopProperties(List<String> servers, Retry retry, @DefaultValue Retry backoff) {
        record Retry(int attempts) {}
    }

    @ConfigurationProperties("safe")
    record SafeProperties(@DefaultValue List<String> servers, List<String> unset) {
        SafeProperties {
            servers = List.copyOf(servers);
        }
    }

    @ConfigurationProperties("timeouts")
    class TimeoutBean {
        private int connect = 30;

        public int getConnect() { return connect; }
        public void setConnect(int connect) { this.connect = connect; }
    }

    @ConfigurationProperties("timeouts")
    record Timeouts(int connect) {}

    @ConfigurationProperties("timeouts")
    record TimeoutsWithDefault(@org.springframework.boot.context.properties.bind.DefaultValue("30") int connect) {}

    @Service
    class CatalogService {
        @Cacheable("products")
        public List<String> products() {
            return new ArrayList<>(List.of("a"));
        }

        @Cacheable("frozen")
        public List<String> frozen() {
            return List.of("a");
        }
    }

    record Customer(@Id Long id, String name) {}

    interface CustomerRepository extends ListCrudRepository<Customer, Long> {}
""".trimIndent() + "\n"

val springTypes = mapOf(
    "Money" to """
        package probe;

        public final class Money {
            private final String currency;
            private final long cents;

            public Money(String currency, long cents) {
                this.currency = currency;
                this.cents = cents;
            }

            public String getCurrency() { return currency; }
            public long getCents() { return cents; }
        }
    """,
    "Legacy" to """
        package probe;

        public class Legacy {
            private final String name;

            public Legacy() {
                this.name = "default";
            }

            public String getName() { return name; }
        }
    """,
    "Point" to "package probe;\n\npublic record Point(int x, int y) {}\n",
    "AccountBean" to """
        package probe;

        public class AccountBean {
            private String name;
            private boolean active;
            private String ownerId;

            public String getName() { return name; }
            public void setName(String name) { this.name = name; }
            public boolean isActive() { return active; }
            public void setActive(boolean active) { this.active = active; }
            public String getOwnerId() { return ownerId; }
            public void setOwnerId(String ownerId) { this.ownerId = ownerId; }
        }
    """,
    "Account" to "package probe;\n\npublic record Account(String name, boolean active, String ownerId) {}\n",
).map { (name, source) -> "src/main/java/probe/$name.java" to source.trimIndent() + "\n" }.toMap()

val probesHelper = """
    package probe;

    import java.util.concurrent.Callable;

    final class Probes {
        private Probes() {}

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        static AccountBean bean() {
            AccountBean bean = new AccountBean();
            bean.setName("a");
            bean.setActive(true);
            bean.setOwnerId("o");
            return bean;
        }
    }
""".trimIndent() + "\n"

val commonProbe = """
    package probe;

    import static probe.Probes.observe;
    import static probe.Probes.t;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.expression.spel.standard.SpelExpressionParser;
    import org.springframework.expression.spel.support.StandardEvaluationContext;

    @SpringBootTest
    class CommonProbeTest {
        @Autowired ShopProperties shop;
        @Autowired SafeProperties safe;
        @Autowired TimeoutBean timeoutBean;
        @Autowired Timeouts timeouts;
        @Autowired TimeoutsWithDefault timeoutsWithDefault;
        @Autowired CatalogService catalog;
        @Autowired CustomerRepository customers;

        @Test
        void probes() {
            observe("props-list-class", shop.servers().getClass().getName());
            observe("props-list-add", t(() -> { shop.servers().add("evil"); return shop.servers(); }));
            observe("props-nested", shop.retry() + " default=" + shop.backoff());
            observe("safe-add", t(() -> safe.servers().add("x")) + " unset=" + safe.unset());
            observe("defaults", "bean=" + timeoutBean.getConnect() + " record=" + timeouts.connect() + " withDefault=" + timeoutsWithDefault.connect());
            catalog.products().add("x");
            observe("cache-mutable", catalog.products());
            observe("cache-frozen", t(() -> catalog.frozen().add("x")));
            Customer unsaved = new Customer(null, "Ada");
            Customer saved = customers.save(unsaved);
            observe("jdbc-ids", unsaved.id() + " " + saved.id());
            customers.save(unsaved);
            observe("jdbc-count", customers.count());
            observe("spel-record", t(() -> new SpelExpressionParser().parseExpression("name").getValue(new StandardEvaluationContext(new Account("a", true, "o")))));
        }
    }
""".trimIndent() + "\n"

val jackson2Probe = """
    package probe;

    import static probe.Probes.observe;
    import static probe.Probes.t;

    import com.fasterxml.jackson.databind.ObjectMapper;
    import com.fasterxml.jackson.databind.SerializationFeature;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
    import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

    @SpringBootTest
    class JacksonProbeTest {
        @Autowired ObjectMapper mapper;
        @Autowired RequestMappingHandlerAdapter adapter;

        @Test
        void probes() throws Exception {
            observe("json-record-read", t(() -> mapper.readValue("{\"x\":1,\"y\":2}", Point.class)));
            observe("json-final-class", t(() -> mapper.readValue("{\"currency\":\"EUR\",\"cents\":5}", Money.class).getCurrency()));
            observe("json-final-field", t(() -> mapper.readValue("{\"name\":\"changed\"}", Legacy.class).getName()));
            observe("json-bean", mapper.writeValueAsString(Probes.bean()));
            observe("json-record", mapper.writeValueAsString(new Account("a", true, "o")));
            ObjectMapper mvc = adapter.getMessageConverters().stream()
                    .filter(converter -> converter instanceof MappingJackson2HttpMessageConverter)
                    .map(converter -> ((MappingJackson2HttpMessageConverter) converter).getObjectMapper())
                    .findFirst().orElseThrow();
            observe("mapper-shared", mvc == mapper);
            ObjectMapper copy = mapper.copy().enable(SerializationFeature.WRAP_ROOT_VALUE);
            observe("mapper-copy", copy.writeValueAsString(new Point(1, 2)) + " mvc=" + mvc.writeValueAsString(new Point(1, 2)));
            mapper.enable(SerializationFeature.WRAP_ROOT_VALUE);
            observe("mapper-changed", mvc.writeValueAsString(new Point(1, 2)));
            mapper.disable(SerializationFeature.WRAP_ROOT_VALUE);
        }
    }
""".trimIndent() + "\n"

val jackson3Probe = """
    package probe;

    import static probe.Probes.observe;
    import static probe.Probes.t;

    import java.util.Arrays;
    import java.util.TreeSet;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import tools.jackson.databind.ObjectMapper;
    import tools.jackson.databind.SerializationFeature;
    import tools.jackson.databind.json.JsonMapper;

    @SpringBootTest
    class JacksonProbeTest {
        @Autowired JsonMapper mapper;

        @Test
        void probes() {
            observe("json-record-read", t(() -> mapper.readValue("{\"x\":1,\"y\":2}", Point.class)));
            observe("json-final-class", t(() -> mapper.readValue("{\"currency\":\"EUR\",\"cents\":5}", Money.class).getCurrency()));
            observe("json-final-field", t(() -> mapper.readValue("{\"name\":\"changed\"}", Legacy.class).getName()));
            observe("json-bean", mapper.writeValueAsString(Probes.bean()));
            observe("json-record", mapper.writeValueAsString(new Account("a", true, "o")));
            observe("json-null-primitive", t(() -> mapper.readValue("{\"x\":1}", Point.class)));
            observe("mapper-methods", new TreeSet<>(Arrays.stream(ObjectMapper.class.getMethods()).map(m -> m.getName())
                    .filter(n -> n.startsWith("configure") || n.startsWith("enable") || n.startsWith("disable") || n.equals("registerModule") || n.equals("rebuild")).toList()));
            JsonMapper wrapped = mapper.rebuild().enable(SerializationFeature.WRAP_ROOT_VALUE).build();
            observe("mapper-rebuild", wrapped.writeValueAsString(new Point(1, 2)) + " original=" + mapper.writeValueAsString(new Point(1, 2)));
        }
    }

    @SpringBootTest(properties = "spring.jackson.use-jackson2-defaults=true")
    class Jackson2DefaultsTest {
        @Autowired JsonMapper mapper;

        @Test
        void probes() {
            observe("j2-json-bean", mapper.writeValueAsString(Probes.bean()));
            observe("j2-final-field", t(() -> mapper.readValue("{\"name\":\"changed\"}", Legacy.class).getName()));
            observe("j2-null-primitive", t(() -> mapper.readValue("{\"x\":1}", Point.class)));
        }
    }
""".trimIndent() + "\n"

val poolProperties = """
    package pool;

    import org.springframework.boot.context.properties.ConfigurationProperties;

    @ConfigurationProperties("pool")
    public class PoolProperties {
        private final int size;
        private final String name;

        public PoolProperties(int size, String name) {
            this.size = size;
            this.name = name;
        }

        public int getSize() { return size; }
        public String getName() { return name; }
    }
""".trimIndent() + "\n"

fun noParametersProbe(boot: String) = """
    package probe;

    import static probe.Probes.observe;
    import static probe.Probes.t;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.context.properties.EnableConfigurationProperties;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.context.TestConfiguration;

    @SpringBootTest
    class NoParametersTest {
        @Autowired ${if (boot.startsWith("3.")) "com.fasterxml.jackson.databind.ObjectMapper" else "tools.jackson.databind.json.JsonMapper"} mapper;

        @Test
        void probes() {
            observe("noparams-final-class", t(() -> mapper.readValue("{\"currency\":\"EUR\",\"cents\":5}", Money.class).getCurrency()));
            observe("noparams-record", t(() -> mapper.readValue("{\"x\":1,\"y\":2}", Point.class)));
        }
    }

    @SpringBootTest
    class PoolTest {
        @TestConfiguration
        @EnableConfigurationProperties(pool.PoolProperties.class)
        static class Config {
        }

        @Autowired pool.PoolProperties pool;

        @Test
        void binds() {
            observe("pool", pool.getSize());
        }
    }
""".trimIndent() + "\n"

fun kotlinSpringProbe(boot: String): String {
    val mapper = if (boot.startsWith("3.")) "com.fasterxml.jackson.databind.ObjectMapper" else "tools.jackson.databind.json.JsonMapper"
    return $$"""
        package probe

        import org.junit.jupiter.api.Test
        import org.springframework.beans.factory.annotation.Autowired
        import org.springframework.boot.autoconfigure.SpringBootApplication
        import org.springframework.boot.context.properties.ConfigurationProperties
        import org.springframework.boot.context.properties.ConfigurationPropertiesScan
        import org.springframework.boot.test.context.SpringBootTest
        import org.springframework.data.annotation.Id
        import org.springframework.data.repository.ListCrudRepository

        @SpringBootApplication
        @ConfigurationPropertiesScan
        class ProbeApp

        @ConfigurationProperties("kshop")
        data class KShopProperties(val servers: List<String> = emptyList(), val timeout: Int = 30, val retry: Retry = Retry()) {
            data class Retry(val attempts: Int = 3)
        }

        data class OrderLine(val id: String, val quantity: Int = 1, val tags: List<String> = emptyList())

        data class Qty(val id: String, val quantity: Int = 1)

        data class Customer(@Id val id: Long?, val name: String)

        interface CustomerRepository : ListCrudRepository<Customer, Long>

        @SpringBootTest
        class KotlinProbeTest(@Autowired val props: KShopProperties, @Autowired val customers: CustomerRepository, @Autowired val mapper: $$mapper) {
            fun t(block: () -> Any?): String = try { block().toString() } catch (e: Exception) { "${e::class.simpleName}: ${e.message?.replace('\n', ' ')}" }

            fun observe(key: String, value: Any?) = println("OBSERVE $key=$value")

            @Test
            fun probes() {
                observe("kprops", props)
                observe("kjackson-defaults", t { mapper.readValue("{\"id\":\"a\"}", OrderLine::class.java) })
                observe("kjackson-qty", t { mapper.readValue("{\"id\":\"a\"}", Qty::class.java) })
                val unsaved = Customer(null, "Ada")
                val saved = customers.save(unsaved)
                observe("kjdbc-ids", "${unsaved.id} ${saved.id}")
            }
        }
    """.trimIndent() + "\n"
}

val jpaModel = """
    package probe;

    import jakarta.persistence.Embeddable;
    import jakarta.persistence.Embedded;
    import jakarta.persistence.Entity;
    import jakarta.persistence.GeneratedValue;
    import jakarta.persistence.Id;
    import org.hibernate.annotations.Immutable;
    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ProbeApp {
    }

    @Entity
    record Product(@Id Long id, String name) {}

    @Embeddable
    record Address(String street, String city) {}

    @Entity
    class Buyer {
        @Id @GeneratedValue Long id;
        @Embedded Address address;

        protected Buyer() {}

        Buyer(Address address) {
            this.address = address;
        }
    }

    @Entity
    @Immutable
    class Country {
        @Id String code;
        String name;

        protected Country() {}

        Country(String code, String name) {
            this.code = code;
            this.name = name;
        }
    }
""".trimIndent() + "\n"

val jpaProbe = """
    package probe;

    import jakarta.persistence.EntityManager;
    import java.util.concurrent.Callable;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.transaction.support.TransactionTemplate;

    @SpringBootTest
    class JpaProbeTest {
        @Autowired EntityManager em;
        @Autowired TransactionTemplate tx;

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        @Test
        void probes() {
            observe("jpa-record-persist", t(() -> { tx.executeWithoutResult(s -> em.persist(new Product(1L, "a"))); return "ok"; }));
            em.clear();
            observe("jpa-record-find", t(() -> tx.execute(s -> em.find(Product.class, 1L))));
            em.clear();
            Long id = tx.execute(s -> { Buyer buyer = new Buyer(new Address("Main 1", "Zurich")); em.persist(buyer); return buyer.id; });
            em.clear();
            observe("jpa-embeddable", tx.execute(s -> em.find(Buyer.class, id).address));
            tx.executeWithoutResult(s -> em.persist(new Country("CH", "Switzerland")));
            em.clear();
            observe("immutable-dirty", t(() -> { tx.executeWithoutResult(s -> em.find(Country.class, "CH").name = "Changed"); return "no error"; }));
            em.clear();
            observe("immutable-after-dirty", tx.execute(s -> em.find(Country.class, "CH").name));
            observe("immutable-jpql", t(() -> tx.execute(s -> em.createQuery("update Country c set c.name = 'Jpql' where c.code = 'CH'").executeUpdate())));
            em.clear();
            observe("immutable-after-jpql", tx.execute(s -> em.find(Country.class, "CH").name));
            observe("immutable-remove", t(() -> { tx.executeWithoutResult(s -> em.remove(em.find(Country.class, "CH"))); return "no error"; }));
            em.clear();
            observe("immutable-after-remove", tx.execute(s -> em.find(Country.class, "CH")));
        }
    }
""".trimIndent() + "\n"

val probeSchema = "create table customer (id bigint generated by default as identity primary key, name varchar(100));\n"

fun spring(all: List<Example>) {
    val pitfalls = read(pitfallsFile)
    val flatPitfalls = flat(pitfalls)
    val conversions = read(conversionsFile)
    val patterns = flat(read(patternsFile))
    check("For Spring Boot 3, replace `tools.jackson` with `com.fasterxml.jackson` and `JsonMapper` with `ObjectMapper`." in patterns, "patterns.md should say how to write the examples for Spring Boot 3")
    val schema = block(read(patternsFile), "create table", "sql")
    check("The table of the JDBC example is in `src/test/resources/schema.sql`:" in patterns, "patterns.md should say where the table is")
    val springExamples = all.filter { it.marker == "3.5" }
    check(springExamples.count { !it.kotlin } == 2 && springExamples.count { it.kotlin } == 2, "patterns.md should have two Java and two Kotlin examples for Spring Boot 3.5")

    for (boot in listOf(boot35, boot42)) {
        val three = boot.startsWith("3.")
        val label = "Spring Boot $boot"

        // The examples
        val convert: (String) -> String = { if (three) toBoot3(it) else it }
        for (kotlin in listOf(false, true)) {
            val chosen = springExamples.filter { it.kotlin == kotlin }
            val dependencies = boot("spring-boot-starter-data-jdbc") + boot("spring-boot-starter-cache") + jacksonStarter(boot) + h2() + testStarter() +
                (if (kotlin) kotlinModule(boot) else "")
            val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
            val dir = project(name, bootPom(name, boot, dependencies, kotlin), exampleFiles(chosen, true, convert) + mapOf("src/test/resources/schema.sql" to schema))
            checkExamplesRan(dir, chosen, label, mvnTest(dir))
        }

        // Java probes
        val javaDependencies = boot("spring-boot-starter-data-jdbc") + web(boot) + boot("spring-boot-starter-cache") + h2() + testStarter()
        val files = springTypes + mapOf(
            "src/main/java/probe/ProbeApp.java" to springMain,
            "src/main/resources/schema.sql" to probeSchema,
            "src/main/resources/application.properties" to "shop.servers=a,b\nsafe.servers=a,b\npool.size=7\npool.name=main\n",
            "src/test/java/probe/Probes.java" to probesHelper,
        )
        val javaDir = project("probes-$boot", bootPom("probes-$boot", boot, javaDependencies, false), files + mapOf(
            "src/test/java/probe/CommonProbeTest.java" to commonProbe,
            "src/test/java/probe/JacksonProbeTest.java" to if (three) jackson2Probe else jackson3Probe,
        ))
        val java = mvnTest(javaDir)
        val seen = observations(java.output)
        check(passed(report(javaDir, "CommonProbeTest", "probe")) && passed(report(javaDir, "JacksonProbeTest", "probe")), "The probes should run on $label:\n${java.tail()}")
        check(seen["props-list-class"] == "java.util.ArrayList" && seen["props-list-add"] == "[a, b, evil]", "On $label, a configuration list should be an ArrayList that a bean can change: $seen")
        check(seen["safe-add"] == "UnsupportedOperationException: null unset=null", "On $label, List.copyOf should protect the list, and a list without @DefaultValue should be null: $seen")
        check(seen["props-nested"] == "null default=Retry[attempts=0]", "On $label, a nested record should be null without @DefaultValue: $seen")
        check(seen["defaults"] == "bean=30 record=0 withDefault=30", "On $label, a record should need @DefaultValue for the old initial value: $seen")
        check(seen["cache-mutable"] == "[a, x]" && seen["cache-frozen"]?.startsWith("UnsupportedOperationException") == true, "On $label, the cache should hand out the same mutable list: $seen")
        check(seen["jdbc-ids"] == "null 1" && seen["jdbc-count"] == "2", "On $label, save() should give the id only to the copy, and saving the original again should insert: $seen")
        check(seen["spel-record"] == "a", "On $label, SpEL should read a record: $seen")
        check(seen["json-record-read"] == "Point[x=1, y=2]" && seen["json-final-class"] == "EUR", "On $label, Jackson should read records and final classes: $seen")
        val beanJson = quote(conversions, "alphabetical order and a record in the order of its components: ")
        val recordJson = quote(conversions, "$beanJson` becomes ")
        if (three) {
            check(seen["json-final-field"] == "changed", "On $label, Jackson 2 should write a final field: $seen")
            check(seen["json-bean"] == seen["json-record"] && seen["json-record"] == recordJson, "On $label, a bean and a record should give the same JSON: $seen")
            check(seen["mapper-shared"] == "true" && seen["mapper-changed"] == "{\"Point\":{\"x\":1,\"y\":2}}", "On $label, the ObjectMapper should be the one of Spring MVC: $seen")
            check(seen["mapper-copy"] == "{\"Point\":{\"x\":1,\"y\":2}} mvc={\"x\":1,\"y\":2}", "On $label, a copy of the ObjectMapper should change alone: $seen")
        } else {
            check(seen["json-final-field"] == "default", "On $label, Jackson 3 should leave a final field alone: $seen")
            check(seen["json-bean"] == beanJson && seen["json-record"] == recordJson, "On $label, a bean should be sorted and a record not, as conversions.md quotes: $seen")
            check(seen["json-null-primitive"]?.contains("FAIL_ON_NULL_FOR_PRIMITIVES") == true, "On $label, a missing primitive should fail: $seen")
            check(seen["mapper-methods"] == "[rebuild]", "On $label, ObjectMapper should have rebuild() and no configure or enable: $seen")
            check(seen["mapper-rebuild"] == "{\"Point\":{\"x\":1,\"y\":2}} original={\"x\":1,\"y\":2}", "On $label, rebuild() should make a new mapper: $seen")
            check(passed(report(javaDir, "Jackson2DefaultsTest", "probe")), "Jackson2DefaultsTest should run on $label")
            check(seen["j2-json-bean"] == recordJson && seen["j2-final-field"] == "changed" && seen["j2-null-primitive"] == "Point[x=1, y=0]", "On $label, spring.jackson.use-jackson2-defaults should bring back the Jackson 2 behavior: $seen")
        }

        // Without -parameters
        val noDir = project("no-parameters-$boot", bootPom("no-parameters-$boot", boot, javaDependencies, false, parameters = false), files + mapOf(
            "src/main/java/pool/PoolProperties.java" to poolProperties,
            "src/test/java/probe/NoParametersTest.java" to noParametersProbe(boot),
        ))
        val no = mvnTest(noDir)
        val noSeen = observations(no.output)
        for (part in listOf(quote(flatPitfalls, "Jackson: "), quote(flatPitfalls, "Jackson: `Cannot construct instance of`, "))) {
            check(noSeen["noparams-final-class"]?.contains(part) == true, "On $label without -parameters, Jackson should fail with '$part': $noSeen")
        }
        check(noSeen["noparams-record"] == "Point[x=1, y=2]", "On $label without -parameters, records should work: $noSeen")
        val pool = report(noDir, "PoolTest", "probe")
        for (part in listOf(quote(flatPitfalls, "`@ConfigurationProperties`: "), quote(flatPitfalls, "`Failed to bind properties under`, "))) {
            check(part in pool && !passed(pool), "On $label without -parameters, the properties class should fail with '$part':\n${pool.take(1500)}")
        }

        // Kotlin with and without jackson-module-kotlin
        for (module in listOf(true, false)) {
            val name = "kotlin-$boot" + if (module) "" else "-no-module"
            val dependencies = boot("spring-boot-starter-data-jdbc") + web(boot) + h2() + testStarter() + (if (module) kotlinModule(boot) else "")
            val dir = project(name, bootPom(name, boot, dependencies, true), mapOf(
                "src/test/kotlin/probe/KotlinProbeTest.kt" to kotlinSpringProbe(boot),
                "src/test/resources/schema.sql" to probeSchema,
                "src/test/resources/application.properties" to "kshop.servers=a,b\n",
            ))
            val result = mvnTest(dir)
            val k = observations(result.output)
            check(passed(report(dir, "KotlinProbeTest", "probe")), "The Kotlin probe should run on $label (module: $module):\n${result.tail()}")
            check(k["kprops"] == "KShopProperties(servers=[a, b], timeout=30, retry=Retry(attempts=3))", "On $label, a properties data class should get its defaults: $k")
            check(k["kjdbc-ids"] == "null 1", "On $label, save() should give the id only to the copy of a data class: $k")
            if (module) {
                check(k["kjackson-defaults"] == "OrderLine(id=a, quantity=1, tags=[])" && k["kjackson-qty"] == "Qty(id=a, quantity=1)", "On $label with jackson-module-kotlin, the defaults should apply: $k")
            } else if (three) {
                check(k["kjackson-qty"] == "Qty(id=a, quantity=0)", "On $label without jackson-module-kotlin, a missing Int should be 0: $k")
                val message = quote(flatPitfalls, "and fails for a missing `List`: ")
                check(k["kjackson-defaults"]?.contains(message) == true, "On $label without jackson-module-kotlin, a missing List should fail with '$message': $k")
            } else {
                check(k["kjackson-qty"]?.contains("FAIL_ON_NULL_FOR_PRIMITIVES") == true, "On $label without jackson-module-kotlin, a missing Int should fail: $k")
            }
        }
        check("`com.fasterxml.jackson.module` for Spring Boot 3, `tools.jackson.module` for Spring Boot 4" in flatPitfalls, "pitfalls.md should name both groups of jackson-module-kotlin")

        // JPA
        val jpaDir = project("jpa-$boot", bootPom("jpa-$boot", boot, boot("spring-boot-starter-data-jpa") + h2() + testStarter(), false), mapOf(
            "src/main/java/probe/ProbeApp.java" to jpaModel,
            "src/test/java/probe/JpaProbeTest.java" to jpaProbe,
        ))
        val jpa = mvnTest(jpaDir)
        val j = observations(jpa.output)
        check(passed(report(jpaDir, "JpaProbeTest", "probe")), "The JPA probe should run on $label:\n${jpa.tail()}")
        val noConstructor = quote(flatPitfalls, "Loading fails: ")
        check(j["jpa-record-persist"] == "ok" && j["jpa-record-find"]?.contains(noConstructor) == true, "On $label, a record entity should persist and fail on load with '$noConstructor': $j")
        check(j["jpa-embeddable"] == "Address[street=Main 1, city=Zurich]", "On $label, a record should work as @Embeddable: $j")
        check(j["immutable-dirty"] == "no error" && j["immutable-after-dirty"] == "Switzerland", "On $label, a change to an @Immutable entity should be dropped: $j")
        if (three) {
            check(j["immutable-jpql"] == "1" && j["immutable-after-jpql"] == "Jpql" && quote(flatPitfalls, "runs with the warning ") in jpa.output, "On $label, a JPQL update of an @Immutable entity should run with a warning: $j")
        } else {
            val message = quote(flatPitfalls, "and fails on Hibernate 7.4: ")
            check(j["immutable-jpql"]?.contains(message) == true && j["immutable-after-jpql"] == "Switzerland", "On $label, a JPQL update of an @Immutable entity should fail with '$message': $j")
        }
        check(j["immutable-remove"] == "no error" && j["immutable-after-remove"] == "null", "On $label, remove should delete an @Immutable entity: $j")
    }

    for (row in listOf(
        "A `List`, `Set` or `Map` in a `@ConfigurationProperties` record", "A nested record in `@ConfigurationProperties`", "A `@Cacheable` method",
        "`configure`, `enable` or `registerModule`", "compiled without `-parameters`", "a no-argument constructor, filled by Jackson",
        "without `jackson-module-kotlin`", "as a Spring Data JDBC entity", "A record as a JPA `@Entity`", "A Hibernate `@Immutable` entity",
    )) testedOn(pitfallsFile, row, "3.5", "4.2")
    for (row in listOf(
        "A JavaBean or a Lombok `@Data` class", "A `@ConfigurationProperties` class with setters", "A Spring Data JDBC entity with setters",
        "A JPA entity with public setters", "that Jackson fills",
    )) testedOn(conversionsFile, row, "3.5", "4.2")
    for (row in listOf("A Lombok `@Value` class", "A Lombok `@Builder` with `@Singular`")) testedOn(conversionsFile, row, lombokVersion)
    testedOn(conversionsFile, "`Collections.unmodifiableList(list)` in a field", "25")
    for (row in listOf("`var` in a data class", "`MutableList` in a public property")) testedOn(conversionsFile, row, "2.4")
    check("spring.jackson.use-jackson2-defaults=true" in read(refactorFile) && "`spring.jackson.use-jackson2-defaults=true` brings back writing `final` fields, the order of declaration, and `0` for a missing primitive" in flat(conversions), "The refactor skill should name spring.jackson.use-jackson2-defaults and what it brings back")
}

// ---------------------------------------------------------------- the search of immutability-refactor

fun search() {
    val command = block(read(refactorFile), "grep -rnE", "bash").trim()
    val dir = Files.createDirectories(work.resolve("search"))
    val found = mapOf(
        "src/Data.java" to "@Data\npublic class Data {\n}\n",
        "src/SetterAnnotation.java" to "@Setter\nclass SetterAnnotation {\n}\n",
        "src/FieldLine.java" to "class FieldLine {\n    @Autowired\n    private Repo repo;\n}\n",
        "src/FieldInline.java" to "class FieldInline {\n    @Autowired private Repo repo;\n}\n",
        "src/Late.kt" to "class Late {\n    @Autowired lateinit var repo: Repo\n}\n",
        "src/Setter.java" to "class Setter {\n    public void setName(String name) {\n    }\n}\n",
        "src/View.java" to "class View {\n    List<String> lines = Collections.unmodifiableList(source);\n}\n",
        "src/AsList.java" to "class AsList {\n    List<String> lines = Arrays.asList(a, b);\n}\n",
        "src/When.java" to "import java.util.Date;\nclass When {\n}\n",
        "src/Cal.java" to "class Cal {\n    java.util.Calendar at;\n}\n",
        "src/Mutable.kt" to "class Mutable(val lines: MutableList<String>)\n",
        "src/Var.kt" to "data class Var(var name: String)\n",
        "src/VarLater.kt" to "data class VarLater(val id: String, var name: String)\n",
    )
    val clean = mapOf(
        "src/Clean.java" to "@DataJdbcTest\nrecord Clean(String id, List<String> lines) {\n    Clean {\n        lines = List.copyOf(lines);\n    }\n}\n",
        "src/Service.java" to "class Service {\n    private final Repo repo;\n\n    Service(Repo repo) {\n        this.repo = repo;\n    }\n}\n",
        "src/Clean.kt" to "data class CleanKt(val id: String, val lines: List<String>)\nval values = buildList { add(1) }\n",
    )
    for ((file, text) in found + clean) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(text)
    }
    val result = exec(dir, listOf("sh", "-c", command))
    val hits = javaLines(result.output).map { it.substringBefore(':') }.toSet()
    for (file in found.keys) check(file in hits, "The search of immutability-refactor should find $file:\n${result.output}")
    for (file in clean.keys) check(file !in hits, "The search of immutability-refactor should not find $file:\n${result.output}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/immutability")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val status = http.send(HttpRequest.newBuilder(URI.create(url.substringBefore('#'))).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun mvnTest(dir: Path): Result = exec(dir, mvn("test"))

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().remove("JAVA_OPTS")
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun observations(output: String): Map<String, String> =
    Regex("(?m)^OBSERVE ([\\w.-]+)=(.*)$").findAll(output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun failure(dir: Path, test: String, packageName: String, result: Result): String = report(dir, test, packageName).ifEmpty { result.tail() }.take(3000)

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*skipped=\"0\"[^>]*>.*").matches(report)

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before]. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.toList()

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file))).equals(expected, ignoreCase = true)) {
        throw IOException("Wrong SHA-512 for $file")
    }
    val part = Files.createTempDirectory(cache, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

fun fetch(url: String): String = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body()

if (Runtime.version().feature() < 25) {
    System.err.println("Run this with JDK 25 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-immutability")
val allExamples = examples()
versions()
javaFeatures()
kotlinFeatures()
sources()
plain(allExamples)
spring(allExamples)
search()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
