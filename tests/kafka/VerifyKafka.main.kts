#!/usr/bin/env kotlin
/*
 * Checks the kafka plugin. Run from the repository root with JDK 21 or newer: kotlin tests/kafka/VerifyKafka.main.kts
 *
 * It reads the Spring Boot BOMs from Maven Central and compares them with the skills. It reads the Spring for Apache
 * Kafka, kafka-clients and Spring Boot JARs: the version in which each feature came, the classes and the properties of
 * Spring Boot 3.5 and 4.2, and the defaults of the producer. Then it builds Maven projects against an embedded broker:
 * the examples in patterns.md in Java and Kotlin on Spring Boot 4.2 and 3.5, a probe for each pitfall on Spring Boot 3.5
 * and 4.2, and a probe for each change of the upgrade. It also checks every link. Everything is cached in
 * $TMPDIR/verify-kafka, with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URI
import java.net.URLClassLoader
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
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/kafka/skills/kafka-code")
val upgrade: Path = Path.of("plugins/kafka/skills/kafka-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val toFourFile: Path = upgrade.resolve("references/to-4.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-kafka")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot40 = "4.0.6"
val boot42 = "4.2.1"
val springKafka35 = "3.3.16"
val springKafka42 = "4.2.1"
val clients35 = "3.9.2"
val clients42 = "4.4.0"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

val minor = { v: String -> v.split(".").take(2).joinToString(".") }

// ---------------------------------------------------------------- versions

fun versions() {
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }
    for (line in listOf(boot35, boot42)) {
        val newest = newest(boots, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Spring Boot $newest is out; the skills name $line"
    }
    val newestBoot = boots.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestBoot.substringBeforeLast('.'), boot42.substringBeforeLast('.')) > 0) notes += "Spring Boot $newestBoot is out; the skills go up to $boot42"

    check(springKafka(boot35) == springKafka35 && clients(boot35) == clients35, "Spring Boot $boot35 should manage Spring for Apache Kafka $springKafka35 and kafka-clients $clients35")
    check(springKafka(boot42) == springKafka42 && clients(boot42) == clients42, "Spring Boot $boot42 should manage Spring for Apache Kafka $springKafka42 and kafka-clients $clients42")
    check(
        "Boot 3.5 is Spring Boot $boot35 with Spring for Apache Kafka $springKafka35 and kafka-clients $clients35, Boot 4.2 is Spring Boot $boot42 with Spring for Apache Kafka $springKafka42 and kafka-clients $clients42." in flat(read(pitfallsFile)),
        "pitfalls.md should name the tested versions",
    )

    // The table of versions in SKILL.md.
    val rows = skillFile.readLines().filter { Regex("\\| \\d\\.\\d \\| \\d\\.\\d \\| \\d\\.\\d \\|").matches(it) }
    check(rows.size == 4, "SKILL.md should have 4 rows of versions, has ${rows.size}")
    for (row in rows) {
        val (boot, kafka, kafkaClients) = row.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        check(minor(springKafka("$boot.0")) == kafka, "Spring Boot $boot should bring Spring for Apache Kafka $kafka, brings ${springKafka("$boot.0")}")
        check(minor(clients("$boot.0")) == kafkaClients, "Spring Boot $boot should bring kafka-clients $kafkaClients, brings ${clients("$boot.0")}")
    }
    check(
        "Spring Boot 4.0 brings Spring for Apache Kafka ${minor(springKafka("4.0.0"))} and kafka-clients ${minor(clients("4.0.0"))}, 4.1 brings Spring for Apache Kafka ${minor(springKafka("4.1.0"))} and kafka-clients ${minor(clients("4.1.0"))}, and 4.2 brings Spring for Apache Kafka ${minor(springKafka("4.2.0"))} and kafka-clients ${minor(clients("4.2.0"))}. Spring Boot 3.5 has Spring for Apache Kafka ${minor(springKafka35)} and kafka-clients ${minor(clients35)}." in flat(read(toFourFile)),
        "to-4.0.md should name the versions that Spring Boot 4.0, 4.1 and 4.2 bring",
    )

    // The features table: the Spring Boot version brings the Spring for Apache Kafka version that has the feature, and the one before does not.
    val template = "org.springframework.kafka.core.KafkaTemplate"
    feature("`CompletableFuture` from `KafkaTemplate.send`", "3.0", "3.0") {
        "ListenableFuture<org.springframework.kafka.support.SendResult" in javap(listOf(kafkaJar("spring-kafka", "2.9.13")), template) &&
            "CompletableFuture<org.springframework.kafka.support.SendResult" in javap(listOf(kafkaJar("spring-kafka", "3.0.0")), template)
    }
    val serializer = "org.springframework.kafka.support.serializer."
    feature("Jackson 3 serializers: `JacksonJsonSerializer`, `JacksonJsonDeserializer`", "4.0", "4.0") {
        listOf("JacksonJsonSerializer", "JacksonJsonDeserializer").all { !hasClass(kafkaJar("spring-kafka", springKafka35), serializer + it) && hasClass(kafkaJar("spring-kafka", "4.0.0"), serializer + it) }
    }
    feature("`@BackOff` on `@RetryableTopic`, without Spring Retry", "4.0", "4.0") {
        val retryable = "org.springframework.kafka.annotation.RetryableTopic"
        "org.springframework.retry.annotation.Backoff backoff()" in javap(listOf(kafkaJar("spring-kafka", springKafka35)), retryable) &&
            "org.springframework.kafka.annotation.BackOff backOff()" in javap(listOf(kafkaJar("spring-kafka", "4.0.0")), retryable) &&
            "<artifactId>spring-retry</artifactId>" in read(download("org/springframework/kafka/spring-kafka/$springKafka35/spring-kafka-$springKafka35.pom")) &&
            "<artifactId>spring-retry</artifactId>" !in read(download("org/springframework/kafka/spring-kafka/4.0.0/spring-kafka-4.0.0.pom"))
    }
    feature("Kafka queues: `ShareKafkaListenerContainerFactory`", "4.0", "4.0") {
        val factory = "org.springframework.kafka.config.ShareKafkaListenerContainerFactory"
        !hasClass(kafkaJar("spring-kafka", springKafka35), factory) && hasClass(kafkaJar("spring-kafka", "4.0.0"), factory)
    }
}

/** A row of the features table: its Spring Boot and Spring for Apache Kafka versions, the Spring Boot version manages that version, and [has] holds. */
fun feature(text: String, boot: String, kafka: String, has: () -> Boolean) {
    val row = skillFile.readLines().firstOrNull { it.startsWith("| $text |") }
    if (row == null) {
        check(false, "SKILL.md has no feature row $text")
        return
    }
    val cells = row.split("|").map { it.trim() }
    check(cells[2] == boot && cells[3] == kafka, "SKILL.md, $text: should be Spring Boot $boot and Spring for Apache Kafka $kafka, is ${cells[2]} and ${cells[3]}")
    check(springKafka("$boot.0").startsWith("$kafka."), "Spring Boot $boot.0 should bring Spring for Apache Kafka $kafka, brings ${springKafka("$boot.0")}")
    check(has(), "$text should come with Spring for Apache Kafka $kafka and Spring Boot $boot")
}

fun managed(boot: String, property: String): String =
    Regex("<$property>([^<]+)<").find(read(download(bootPom(boot))))?.groupValues?.get(1) ?: "none"

fun springKafka(boot: String): String = managed(boot, "spring-kafka.version")

fun clients(boot: String): String = managed(boot, "kafka.version")

fun bootPom(boot: String) = "org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom"

// ---------------------------------------------------------------- JARs and metadata

fun jars() {
    val rows = packageRows()
    check(rows.size == 5, "to-4.0.md should have 5 rows of new packages, has ${rows.size}")
    for ((before, after, module) in rows) {
        check(hasClass(bootJar("spring-boot-autoconfigure", boot35), before), "$before should exist in Spring Boot $boot35")
        for (boot in listOf(boot40, boot42)) check(hasClass(bootJar(module, boot), after), "$after should exist in $module $boot")
        check(!hasClass(bootJar(module, boot42), before) && !hasClass(bootJar("spring-boot-autoconfigure", boot42), before), "$before should be gone in Spring Boot $boot42")
    }

    // The Jackson 3 classes: new in 4.0, and the old ones deprecated for removal.
    val jackson = jacksonRows()
    check(jackson.size == 5, "to-4.0.md should have 5 rows of Jackson classes, has ${jackson.size}")
    for ((old, new) in jackson) {
        check(hasClass(kafkaJar("spring-kafka", springKafka35), old) && !hasClass(kafkaJar("spring-kafka", springKafka35), new), "$old and not $new should exist in Spring for Apache Kafka $springKafka35")
        check(hasClass(kafkaJar("spring-kafka", "4.0.0"), new) && hasClass(kafkaJar("spring-kafka", springKafka42), new), "$new should exist from Spring for Apache Kafka 4.0")
        val deprecation = javap(listOf(kafkaJar("spring-kafka", springKafka42)), "-v", old)
        check("forRemoval=true" in deprecation && "since=\"4.0\"" in deprecation, "$old should be deprecated for removal since 4.0")
    }

    // The starters.
    val brings = { group: String, artifact: String, module: String, version: String -> "<artifactId>$module</artifactId>" in read(download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom")) }
    check(brings("org.springframework.boot", "spring-boot-starter-kafka", "spring-boot-kafka", boot42) && brings("org.springframework.boot", "spring-boot-kafka", "spring-kafka", boot42), "spring-boot-starter-kafka should bring spring-boot-kafka and spring-kafka")
    check(brings("org.springframework.boot", "spring-boot-starter-kafka-test", "spring-kafka-test", boot42), "spring-boot-starter-kafka-test should bring spring-kafka-test")
    val dependencyRows = toFourFile.readLines().map { spans(it) }.filter { it.size == 2 && it.all { span -> span.startsWith("spring-") && '.' !in span } }
    check(dependencyRows == listOf(listOf("spring-kafka", "spring-boot-starter-kafka"), listOf("spring-kafka-test", "spring-boot-starter-kafka-test")), "to-4.0.md should list the starters, lists $dependencyRows")

    // Spring Retry: in 3.3 it comes with spring-kafka, in 4 Spring Framework has a RetryTemplate.
    check(hasClass(download("org/springframework/spring-core/7.0.0/spring-core-7.0.0.jar"), "org.springframework.core.retry.RetryTemplate"), "Spring Framework 7.0 should have org.springframework.core.retry.RetryTemplate")

    // Properties: the old name exists in 3.5, and the metadata of 4.2 names the new one as its replacement.
    val properties = propertyRows()
    check(properties.size == 4, "to-4.0.md should have 4 rows of properties, has ${properties.size}")
    val old = metadata(bootJar("spring-boot-autoconfigure", boot35))
    val new = metadata(bootJar("spring-boot-kafka", boot42))
    for ((before, after) in properties) {
        check(hasProperty(old, before), "$before should exist in Spring Boot $boot35")
        check(hasProperty(new, after), "$after should exist in Spring Boot $boot42")
        check(Regex("\\{[^{}]*\"name\":\\s*\"${Regex.escape(before)}\"[^{}]*\"deprecation\":\\s*\\{[^}]*\"replacement\":\\s*\"${Regex.escape(after)}\"").containsMatchIn(new), "Spring Boot $boot42 should name $after as the replacement of $before")
    }

    // linger.ms: the defaults of the producer, read from kafka-clients.
    val linger = mapOf(clients35 to "0", "4.0.0" to "5", clients42 to "5").mapValues { (version, _) -> producerDefault(version, "linger.ms") }
    check(linger == mapOf(clients35 to "0", "4.0.0" to "5", clients42 to "5"), "linger.ms should be 0 in kafka-clients $clients35 and 5 from 4.0, is $linger")
    check("kafka-clients 4.0 changes the default from 0 to 5" in flat(read(toFourFile)), "to-4.0.md should name the defaults of linger.ms")
    testedOn(toFourFile, "`linger.ms` of the producer", "3.9", "4.4")
}

/** The default of a producer setting, from ProducerConfig of that kafka-clients version. */
fun producerDefault(version: String, key: String): String {
    val jars = listOf(kafkaClients(version), download("org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar"))
    // ProducerConfig loads its classes through the context class loader.
    val previous = Thread.currentThread().contextClassLoader
    URLClassLoader(jars.map { it.toUri().toURL() }.toTypedArray(), null).use { loader ->
        Thread.currentThread().contextClassLoader = loader
        try {
            val config = loader.loadClass("org.apache.kafka.clients.producer.ProducerConfig")
            val definition = config.getMethod("configDef").invoke(null)
            val defaults = definition.javaClass.getMethod("defaultValues").invoke(definition) as Map<*, *>
            return defaults[key].toString()
        } finally {
            Thread.currentThread().contextClassLoader = previous
        }
    }
}

/** The rows of the new packages table: Spring Boot 3.5 class, Spring Boot 4 class, module. */
fun packageRows(): List<Triple<String, String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.boot.") && spans(it).size == 3 }.map { row ->
        val (before, after, module) = spans(row)
        Triple(before, after, module)
    }

/** The rows of the Jackson table: the class for Jackson 2, the class for Jackson 3. */
fun jacksonRows(): List<Pair<String, String>> =
    toFourFile.readLines().filter { it.startsWith("| `org.springframework.kafka.") }.map { spans(it) }.filter { it.size == 2 }.map { it[0] to it[1] }

/** The rows of the properties table: Spring Boot 3.5 name, Spring Boot 4 name. */
fun propertyRows(): List<Pair<String, String>> =
    toFourFile.readLines().map { spans(it) }.filter { it.size == 2 && it.all { span -> span.startsWith("spring.kafka.") } }.map { it[0] to it[1] }

fun metadata(jar: Path): String = ZipFile(jar.toFile()).use { zip ->
    zip.getEntry("META-INF/spring-configuration-metadata.json")?.let { entry -> zip.getInputStream(entry).use { String(it.readAllBytes()) } } ?: ""
}

fun hasProperty(metadata: String, name: String): Boolean = Regex("\"name\":\\s*\"${Regex.escape(name)}\"").containsMatchIn(metadata)

fun kafkaJar(artifact: String, version: String): Path = download("org/springframework/kafka/$artifact/$version/$artifact-$version.jar")

fun kafkaClients(version: String): Path = download("org/apache/kafka/kafka-clients/$version/kafka-clients-$version.jar")

fun bootJar(artifact: String, version: String): Path = download("org/springframework/boot/$artifact/$version/$artifact-$version.jar")

fun hasClass(jar: Path, name: String): Boolean = name.replace('.', '/') + ".class" in entries(jar)

// ---------------------------------------------------------------- Maven projects

fun pom(name: String, boot: String, dependencies: String, kotlin: Boolean): String {
    val kotlinBuild = $$"""
        <build>
          <testSourceDirectory>src/test/kotlin</testSourceDirectory>
          <plugins>
            <plugin>
              <groupId>org.jetbrains.kotlin</groupId>
              <artifactId>kotlin-maven-plugin</artifactId>
              <configuration><compilerPlugins><plugin>spring</plugin></compilerPlugins></configuration>
              <dependencies>
                <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${kotlin.version}</version></dependency>
              </dependencies>
            </plugin>
          </plugins>
        </build>
    """.trimIndent()
    val kotlinDependencies = """
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId></dependency>
        <dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-reflect</artifactId></dependency>
    """.trimIndent()
    return """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>BOOT</version><relativePath/></parent>
          <groupId>demo</groupId><artifactId>NAME</artifactId><version>1.0</version>
          <properties><java.version>21</java.version>PROPERTIES</properties>
          <dependencies>
            DEPENDENCIES
          </dependencies>
          BUILD
        </project>
    """.trimIndent().plus("\n")
        .replace("BOOT", boot).replace("NAME", name).replace("PROPERTIES", if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "compile") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><scope>$scope</scope></dependency>\n"

fun boot(artifact: String, scope: String = "compile") = dependency("org.springframework.boot", artifact, scope)

/** Kafka with JSON and its tests: the dependencies that patterns.md names. */
fun kafkaDependencies(boot: String): String =
    if (boot.startsWith("4.")) {
        boot("spring-boot-starter-kafka") + boot("spring-boot-starter-jackson") + boot("spring-boot-starter-kafka-test", "test")
    } else {
        dependency("org.springframework.kafka", "spring-kafka") + boot("spring-boot-starter-json") +
            dependency("org.springframework.kafka", "spring-kafka-test", "test") + boot("spring-boot-starter-test", "test")
    }

fun project(name: String, boot: String, dependencies: String, kotlin: Boolean, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom(name, boot, dependencies, kotlin))
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

/** Spring for Apache Kafka 3.3 names: the Jackson table of to-4.0.md, backwards. */
fun toBoot3(source: String): String = jacksonRows().fold(source) { text, (old, new) -> text.replace(new, old) }

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean, val since: String, val index: Int) {
    val packageName = "ex$index"
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> =
    Regex("```(java|kotlin)\\n// kafka: (\\S+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(patternsFile))
        .mapIndexed { index, match -> Example(match.groupValues[3], match.groupValues[1] == "kotlin", match.groupValues[2], index + 1) }
        .toList()

/** The records of the examples are in com.example.orders; in the check they are in the package of the example. */
fun exampleFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> =
    examples.flatMap { example ->
        val folder = if (example.kotlin) "kotlin" else "java"
        val extension = if (example.kotlin) "kt" else "java"
        val header = if (example.kotlin) "package ${example.packageName}\n\n" else "package ${example.packageName};\n\n"
        listOf(
            "src/test/$folder/${example.packageName}/${example.tests.first()}.$extension" to header + convert(example.source).replace("com.example.orders", example.packageName),
            "src/main/java/${example.packageName}/ExampleApplication.java" to application(example.packageName),
        )
    }.toMap()

fun checkExamples() {
    val all = examples()
    check(
        all.count { !it.kotlin && it.since == "3.5" } == 1 && all.count { it.kotlin && it.since == "3.5" } == 1 && all.count { it.since == "4.0" } == 1,
        "patterns.md should have 1 Java and 1 Kotlin example for 3.5 and 1 for 4.0, has ${all.map { it.since }}",
    )
    check(
        "They need `spring-boot-starter-kafka` and `spring-boot-starter-jackson` on Spring Boot 4, `spring-kafka` and `spring-boot-starter-json` on Spring Boot 3, and for the tests `spring-boot-starter-kafka-test` on Spring Boot 4, `spring-kafka-test` and `spring-boot-starter-test` on Spring Boot 3." in flat(read(patternsFile)),
        "patterns.md should name the dependencies of the examples",
    )
    check("The records are in the package `com.example.orders`" in flat(read(patternsFile)), "patterns.md should say where the records are")
    for ((boot, kotlin) in listOf(boot42 to false, boot35 to false, boot42 to true, boot35 to true)) {
        val chosen = all.filter { it.kotlin == kotlin && (boot.startsWith("4.") || it.since == "3.5") }
        val convert: (String) -> String = { if (boot.startsWith("3.")) toBoot3(it) else it }
        val name = "examples-$boot" + if (kotlin) "-kotlin" else ""
        val dir = project(name, boot, kafkaDependencies(boot), kotlin, exampleFiles(chosen, convert))
        val result = mvnTest(dir)
        for (example in chosen) for (test in example.tests) {
            check(passed(report(dir, test, example.packageName)), "$test should pass on Spring Boot $boot:\n${failure(dir, test, example.packageName, result)}")
        }
    }
}

// ---------------------------------------------------------------- probes

val probeObserve = """
    package probe;

    import ch.qos.logback.classic.Logger;
    import ch.qos.logback.classic.spi.ILoggingEvent;
    import ch.qos.logback.classic.spi.IThrowableProxy;
    import ch.qos.logback.core.Appender;
    import ch.qos.logback.core.AppenderBase;
    import org.slf4j.LoggerFactory;

    import java.util.concurrent.Callable;
    import java.util.concurrent.atomic.AtomicInteger;
    import java.util.concurrent.atomic.AtomicReference;
    import java.util.function.BooleanSupplier;

    final class Observe {
        static void observe(String key, Callable<Object> action) {
            String value;
            try {
                value = String.valueOf(action.call());
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                value = "EXCEPTION " + e.getClass().getName() + " :: " + e.getMessage() + " :: ROOT " + root.getClass().getName() + " " + root.getMessage();
            }
            System.out.println("OBSERVE " + key + "=" + value.replace('\n', ' '));
        }

        static boolean waitFor(BooleanSupplier condition, long millis) {
            long end = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < end) {
                if (condition.getAsBoolean()) return true;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return condition.getAsBoolean();
        }

        /** Runs [action] with the console log replaced by a counter of the events whose exceptions contain [text]. */
        static String countLogged(String text, Runnable action) {
            Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
            Appender<ILoggingEvent> console = root.getAppender("CONSOLE");
            AtomicInteger count = new AtomicInteger();
            AtomicReference<String> first = new AtomicReference<>();
            AppenderBase<ILoggingEvent> counter = new AppenderBase<>() {
                @Override
                protected void append(ILoggingEvent event) {
                    for (IThrowableProxy cause = event.getThrowableProxy(); cause != null; cause = cause.getCause()) {
                        if (cause.getMessage() != null && cause.getMessage().contains(text)) {
                            count.incrementAndGet();
                            first.compareAndSet(null, cause.getMessage());
                            return;
                        }
                    }
                }
            };
            counter.start();
            if (console != null) root.detachAppender(console);
            root.addAppender(counter);
            try {
                action.run();
            } finally {
                root.detachAppender(counter);
                if (console != null) root.addAppender(console);
            }
            return count.get() + " " + first.get();
        }
    }
""".trimIndent() + "\n"

val probeApp = """
    package probe;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ProbeApp {
    }
""".trimIndent() + "\n"

val probeOrder = "package probe;\n\npublic record Order(String id) {\n}\n"

fun probeFiles(tests: Map<String, String>): Map<String, String> =
    mapOf(
        "src/main/java/probe/ProbeApp.java" to probeApp,
        "src/main/java/probe/Order.java" to probeOrder,
        "src/test/java/probe/Observe.java" to probeObserve,
    ) + tests.mapKeys { (name, _) -> "src/test/java/probe/$name.java" }

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE ([\\w-]+)=(.*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

/** Runs the probe tests and returns the output and what they observed; each test class must pass. */
fun probe(name: String, boot: String, dependencies: String, tests: Map<String, String>): Pair<String, Map<String, String>> {
    val dir = project(name, boot, dependencies, false, probeFiles(tests))
    val result = mvnTest(dir)
    for (test in tests.keys) check(passed(report(dir, test, "probe")), "The probe $test should run on Spring Boot $boot:\n${failure(dir, test, "probe", result)}")
    return result.output to observations(result.output)
}

val probeImports = """
    package probe;

    import org.apache.kafka.clients.admin.AdminClient;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.context.annotation.Bean;
    import org.springframework.context.annotation.Import;
    import org.springframework.kafka.annotation.KafkaListener;
    import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
    import org.springframework.kafka.core.KafkaAdmin;
    import org.springframework.kafka.core.KafkaTemplate;
    import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
    import org.springframework.kafka.listener.DefaultErrorHandler;
    import org.springframework.kafka.test.context.EmbeddedKafka;
    import org.springframework.kafka.test.utils.ContainerTestUtils;
    import org.springframework.util.backoff.FixedBackOff;

    import java.util.List;
    import java.util.TreeSet;
    import java.util.concurrent.CompletableFuture;
    import java.util.concurrent.CopyOnWriteArrayList;
    import java.util.concurrent.TimeUnit;
    import java.util.concurrent.atomic.AtomicInteger;
    import java.util.concurrent.atomic.AtomicReference;

    import static probe.Observe.countLogged;
    import static probe.Observe.observe;
    import static probe.Observe.waitFor;
""".trimIndent() + "\n\n"

fun brokers(vararg more: String) = (listOf("\"spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}\"") + more.map { "\"$it\"" }).joinToString(", ", "{", "}")

/** A listener on [topic] that starts only when the test starts it, so that the log can be counted. */
fun deserializerProbe(name: String, topic: String, properties: String, send: String, text: String) = probeImports + """
    @SpringBootTest(properties = $properties)
    @EmbeddedKafka(partitions = 1, topics = "$topic")
    @Import($name.Listener.class)
    class $name {
        static final List<Order> received = new CopyOnWriteArrayList<>();

        static class Listener {
            @KafkaListener(id = "$topic", topics = "$topic", groupId = "$topic", autoStartup = "false")
            void on(Order order) {
                received.add(order);
            }
        }

        @Autowired
        KafkaTemplate<String, Object> template;

        @Autowired
        KafkaListenerEndpointRegistry registry;

        @Test
        void run() throws Exception {
            $send
            String logged = countLogged("$text", () -> {
                registry.getListenerContainer("$topic").start();
                waitFor(() -> !received.isEmpty(), 5_000);
                registry.getListenerContainer("$topic").stop();
            });
            observe("$name-received", () -> received);
            observe("$name-logged", () -> logged);
        }
    }
""".trimIndent() + "\n"

fun kafkaProbes(boot: String): Map<String, String> {
    val jackson = if (boot.startsWith("4.")) "Jackson" else ""
    val deserializer = "org.springframework.kafka.support.serializer.${jackson}JsonDeserializer"
    val serializer = "org.springframework.kafka.support.serializer.${jackson}JsonSerializer"
    return mapOf(
        "PoisonProbeTest" to deserializerProbe(
            "PoisonProbeTest", "poison",
            brokers("spring.kafka.consumer.auto-offset-reset=earliest", "spring.kafka.consumer.value-deserializer=$deserializer", "spring.kafka.consumer.properties.spring.json.value.default.type=probe.Order"),
            "template.send(\"poison\", \"not json\").get();\n            template.send(\"poison\", \"{\\\"id\\\":\\\"o-2\\\"}\").get();",
            "cannot process 'SerializationException's directly",
        ),
        "PoisonFixProbeTest" to deserializerProbe(
            "PoisonFixProbeTest", "fixed",
            brokers(
                "spring.kafka.consumer.auto-offset-reset=earliest", "spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.ErrorHandlingDeserializer",
                "spring.kafka.consumer.properties.spring.deserializer.value.delegate.class=$deserializer", "spring.kafka.consumer.properties.spring.json.value.default.type=probe.Order",
            ),
            "template.send(\"fixed\", \"not json\").get();\n            template.send(\"fixed\", \"{\\\"id\\\":\\\"o-2\\\"}\").get();",
            "cannot process 'SerializationException's directly",
        ),
        "TrustedProbeTest" to deserializerProbe(
            "TrustedProbeTest", "typed",
            brokers("spring.kafka.consumer.auto-offset-reset=earliest", "spring.kafka.producer.value-serializer=$serializer", "spring.kafka.consumer.value-deserializer=$deserializer"),
            "template.send(\"typed\", new Order(\"o-1\")).get();",
            "is not in the trusted packages",
        ),
        "ErrorProbeTest" to probeImports + """
            @SpringBootTest(properties = ${brokers("spring.kafka.consumer.auto-offset-reset=earliest")})
            @EmbeddedKafka(partitions = 1, topics = "orders")
            @Import(ErrorProbeTest.Listener.class)
            class ErrorProbeTest {
                static final AtomicInteger attempts = new AtomicInteger();
                static final List<String> processed = new CopyOnWriteArrayList<>();

                static class Listener {
                    @KafkaListener(topics = "orders", groupId = "errors")
                    void on(String value) {
                        if (value.equals("bad")) {
                            attempts.incrementAndGet();
                            throw new IllegalStateException("bad order");
                        }
                        processed.add(value);
                    }
                }

                @Autowired
                KafkaTemplate<String, String> template;

                @Autowired
                KafkaAdmin admin;

                @Test
                void retries() throws Exception {
                    template.send("orders", "bad").get();
                    template.send("orders", "good").get();
                    waitFor(() -> processed.contains("good"), 30_000);
                    observe("error-attempts", attempts::get);
                    observe("error-processed", () -> processed);
                    try (AdminClient client = AdminClient.create(admin.getConfigurationProperties())) {
                        observe("error-topics", () -> new TreeSet<>(client.listTopics().names().get()));
                    }
                }
            }
        """.trimIndent() + "\n",
        "DltProbeTest" to probeImports + """
            @SpringBootTest(properties = ${brokers("spring.kafka.consumer.auto-offset-reset=earliest")})
            @EmbeddedKafka(partitions = 1, topics = "payments")
            @Import({DltProbeTest.Listener.class, DltProbeTest.Errors.class})
            class DltProbeTest {
                static final AtomicInteger attempts = new AtomicInteger();

                static class Listener {
                    @KafkaListener(topics = "payments", groupId = "payments")
                    void on(String value) {
                        attempts.incrementAndGet();
                        throw new IllegalStateException("cannot pay");
                    }
                }

                @TestConfiguration(proxyBeanMethods = false)
                static class Errors {
                    @Bean
                    DefaultErrorHandler errorHandler(KafkaTemplate<Object, Object> template) {
                        return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), new FixedBackOff(100, 2));
                    }
                }

                @Autowired
                KafkaTemplate<String, String> template;

                @Autowired
                KafkaAdmin admin;

                @Test
                void deadLetter() throws Exception {
                    template.send("payments", "p-1").get();
                    try (AdminClient client = AdminClient.create(admin.getConfigurationProperties())) {
                        waitFor(() -> { try { return client.listTopics().names().get().size() > 1; } catch (Exception e) { return false; } }, 20_000);
                        observe("dlt-topics", () -> new TreeSet<>(client.listTopics().names().get()));
                    }
                    observe("dlt-attempts", attempts::get);
                }
            }
        """.trimIndent() + "\n",
        "SendProbeTest" to probeImports + """
            @SpringBootTest(properties = ${brokers()})
            @EmbeddedKafka(partitions = 1, topics = "big", brokerProperties = "message.max.bytes=100000")
            class SendProbeTest {
                @Autowired
                KafkaTemplate<String, String> template;

                @Test
                void tooLargeForTheBroker() {
                    String value = "x".repeat(200_000);
                    AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
                    observe("send-call", () -> { future.set(template.send("big", value)); return "returned"; });
                    observe("send-future", () -> future.get().get(10, TimeUnit.SECONDS));
                }
            }
        """.trimIndent() + "\n",
        "OffsetProbeTest" to offsetProbe("OffsetProbeTest", brokers()),
        "OffsetEarliestProbeTest" to offsetProbe("OffsetEarliestProbeTest", brokers("spring.kafka.consumer.auto-offset-reset=earliest")),
        "ConcurrencyProbeTest" to probeImports + """
            @SpringBootTest(properties = ${brokers()})
            @EmbeddedKafka(partitions = 2, topics = "two")
            @Import(ConcurrencyProbeTest.Listener.class)
            class ConcurrencyProbeTest {
                static class Listener {
                    @KafkaListener(id = "many", topics = "two", groupId = "many", concurrency = "4")
                    void on(String value) {
                    }
                }

                @Autowired
                KafkaListenerEndpointRegistry registry;

                @Test
                void idle() throws Exception {
                    var container = registry.getListenerContainer("many");
                    ContainerTestUtils.waitForAssignment(container, 2);
                    Thread.sleep(2000);
                    observe("concurrency-assignments", () -> container.getAssignmentsByClientId().values().stream().map(p -> p == null ? 0 : p.size()).sorted().toList());
                }
            }
        """.trimIndent() + "\n",
        "SlowProbeTest" to probeImports + """
            @SpringBootTest(properties = ${brokers("spring.kafka.consumer.auto-offset-reset=earliest", "spring.kafka.consumer.properties.max.poll.interval.ms=2000")})
            @EmbeddedKafka(partitions = 1, topics = "slow")
            @Import(SlowProbeTest.Listener.class)
            class SlowProbeTest {
                static final List<String> deliveries = new CopyOnWriteArrayList<>();

                static class Listener {
                    @KafkaListener(topics = "slow", groupId = "slow")
                    void on(String value) throws InterruptedException {
                        deliveries.add(value);
                        if (deliveries.size() == 1) Thread.sleep(4000);
                    }
                }

                @Autowired
                KafkaTemplate<String, String> template;

                @Test
                void slow() throws Exception {
                    template.send("slow", "s-1").get();
                    waitFor(() -> deliveries.size() >= 2, 20_000);
                    observe("slow-deliveries", () -> deliveries);
                }
            }
        """.trimIndent() + "\n",
    )
}

fun offsetProbe(name: String, properties: String) = probeImports + """
    @SpringBootTest(properties = $properties)
    @EmbeddedKafka(partitions = 1, topics = "late")
    @Import($name.Listener.class)
    class $name {
        static final List<String> received = new CopyOnWriteArrayList<>();

        static class Listener {
            @KafkaListener(id = "late", topics = "late", groupId = "new-group", autoStartup = "false")
            void on(String value) {
                received.add(value);
            }
        }

        @Autowired
        KafkaTemplate<String, String> template;

        @Autowired
        KafkaListenerEndpointRegistry registry;

        @Test
        void newGroup() throws Exception {
            template.send("late", "before").get();
            var container = registry.getListenerContainer("late");
            container.start();
            ContainerTestUtils.waitForAssignment(container, 1);
            template.send("late", "after").get();
            waitFor(() -> received.contains("after"), 20_000);
            observe("$name", () -> received);
        }
    }
""".trimIndent() + "\n"

// ---------------------------------------------------------------- pitfalls

fun pitfalls() {
    val markdown = flat(read(pitfallsFile))
    for (boot in listOf(boot35, boot42)) {
        val (output, seen) = probe("pitfalls-$boot", boot, kafkaDependencies(boot), kafkaProbes(boot))
        val value = { key: String -> seen[key] ?: "not observed" }

        // A poison pill: nothing after it is read, and the log fills.
        val logged = value("PoisonProbeTest-logged").substringBefore(' ').toIntOrNull() ?: -1
        check(value("PoisonProbeTest-received") == "[]", "On Spring Boot $boot, the record after the poison pill should not be read, reads ${value("PoisonProbeTest-received")}")
        check(logged >= 5_000, "On Spring Boot $boot, the poison pill should be logged thousands of times a second, is logged $logged times in 5 seconds")
        check(quote(markdown, "never reaches the next one, and logs ") in value("PoisonProbeTest-logged"), "On Spring Boot $boot, the log should say ${quote(markdown, "never reaches the next one, and logs ")}, says ${value("PoisonProbeTest-logged")}")
        check(value("PoisonFixProbeTest-received") == "[Order[id=o-2]]", "On Spring Boot $boot, ErrorHandlingDeserializer should let the next record through, gives ${value("PoisonFixProbeTest-received")}")
        testedOn(pitfallsFile, "A record that the deserializer cannot read", "3.5", "4.2")

        // Untrusted types.
        val trusted = quote(markdown, "The same endless loop: ")
        check(value("TrustedProbeTest-received") == "[]" && trusted in value("TrustedProbeTest-logged"), "On Spring Boot $boot, the untrusted type should fail with $trusted, gives ${value("TrustedProbeTest-logged")}")
        check((value("TrustedProbeTest-logged").substringBefore(' ').toIntOrNull() ?: -1) >= 5_000, "On Spring Boot $boot, the untrusted type should loop, is logged ${value("TrustedProbeTest-logged").substringBefore(' ')} times")
        testedOn(pitfallsFile, "JSON with a type header", "3.5", "4.2")

        // The default error handler: 10 attempts, then the record is gone.
        check(value("error-attempts") == "10" && value("error-processed") == "[good]", "On Spring Boot $boot, the default error handler should try 10 times and go on, gives ${value("error-attempts")} and ${value("error-processed")}")
        check(quote(markdown, "then the error handler logs ") in output, "On Spring Boot $boot, the error handler should log ${quote(markdown, "then the error handler logs ")}")
        check(value("error-topics") == "[orders]", "On Spring Boot $boot, the default error handler should publish nowhere, topics ${value("error-topics")}")
        check(value("dlt-topics") == "[payments, payments-dlt]" && value("dlt-attempts") == "3", "On Spring Boot $boot, the DeadLetterPublishingRecoverer should publish to payments-dlt after 3 attempts, gives ${value("dlt-topics")} after ${value("dlt-attempts")}")
        check("the record goes to the topic `<topic>-dlt`" in markdown, "pitfalls.md should name the dead-letter topic")
        testedOn(pitfallsFile, "A listener that keeps throwing", "3.5", "4.2")

        // A failed send.
        val rejected = quote(markdown, "only the future fails, with ")
        check(value("send-call") == "returned" && value("send-future").startsWith("EXCEPTION java.util.concurrent.ExecutionException") && rejected in value("send-future"), "On Spring Boot $boot, only the future should fail with $rejected, gives ${value("send-call")} and ${value("send-future")}")
        testedOn(pitfallsFile, "`send()` without looking at the result", "3.5", "4.2")

        // auto-offset-reset.
        check(value("OffsetProbeTest") == "[after]" && value("OffsetEarliestProbeTest") == "[before, after]", "On Spring Boot $boot, latest should skip the earlier record and earliest read it, gives ${value("OffsetProbeTest")} and ${value("OffsetEarliestProbeTest")}")
        testedOn(pitfallsFile, "A new consumer group", "3.5", "4.2")

        // concurrency.
        val assignments = value("concurrency-assignments").removeSurrounding("[", "]").split(", ").mapNotNull { it.toIntOrNull() }
        check(assignments.size == 4 && assignments.count { it == 0 } >= 2 && assignments.sum() == 2, "On Spring Boot $boot, 4 consumers on 2 partitions should leave at least 2 idle, give $assignments")
        testedOn(pitfallsFile, "`concurrency` higher than", "3.5", "4.2")

        // A slow listener.
        check(value("slow-deliveries") == "[s-1, s-1]", "On Spring Boot $boot, the slow listener should get the record twice, gets ${value("slow-deliveries")}")
        testedOn(pitfallsFile, "A listener slower than", "3.5", "4.2")
    }
}

// ---------------------------------------------------------------- upgrades

fun upgrades() {
    val toFour = flat(read(toFourFile))

    // The search of the upgrade skill finds the files to change and leaves the others.
    val grep = block(read(upgradeFile), "grep ", "bash").trim()
    val samples = work.resolve("grep-samples")
    for ((file, content) in mapOf(
        "src/main/java/a/Serializers.java" to "class Serializers { Object s = new JsonSerializer<>(); }",
        "src/main/resources/application.properties" to "spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.JsonDeserializer",
        "src/main/java/a/Retry.java" to "@RetryableTopic(backoff = @Backoff(delay = 1000)) class Retry { }",
        "src/test/java/a/EmbeddedTest.java" to "@EmbeddedKafka(kraft = true) class EmbeddedTest { }",
        "src/main/java/a/Config.java" to "import org.springframework.boot.autoconfigure.kafka.KafkaProperties;",
        "src/main/resources/retry.properties" to "spring.kafka.retry.topic.delay=1s",
        "src/main/java/a/Headers.java" to "class Headers { Object m = new DefaultKafkaHeaderMapper(); }",
        "src/main/java/a/Modern.java" to "class Modern { Object s = new JacksonJsonSerializer<>(); Object c = new JacksonJsonMessageConverter(); }",
        "src/main/java/a/NewRetry.java" to "@RetryableTopic(backOff = @BackOff(delay = 1000)) class NewRetry { }",
        "src/main/resources/new-retry.properties" to "spring.kafka.retry.topic.backoff.delay=1s",
    )) {
        val target = samples.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(content + "\n")
    }
    val found = exec(samples, listOf("sh", "-c", grep)).output.lines().map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet()
    check(found == setOf("Serializers.java", "application.properties", "Retry.java", "EmbeddedTest.java", "Config.java", "retry.properties", "Headers.java"), "The search of kafka-upgrade should find the files to change, finds $found")

    // spring-kafka without the starter: no KafkaTemplate, and the listener receives nothing on Spring Boot 4.
    val alone = probeImports + """
        @SpringBootTest(properties = ${brokers()})
        @EmbeddedKafka(partitions = 1, topics = "alone")
        @Import(AloneProbeTest.Listener.class)
        class AloneProbeTest {
            static final List<String> received = new CopyOnWriteArrayList<>();

            static class Listener {
                @KafkaListener(topics = "alone", groupId = "alone", properties = "auto.offset.reset=earliest")
                void on(String value) {
                    received.add(value);
                }
            }

            @Autowired
            org.springframework.context.ApplicationContext context;

            @Autowired
            org.springframework.kafka.test.EmbeddedKafkaBroker broker;

            @Test
            void listener() throws Exception {
                var props = org.springframework.kafka.test.utils.KafkaTestUtils.producerProps(broker);
                props.put("key.serializer", org.apache.kafka.common.serialization.StringSerializer.class);
                props.put("value.serializer", org.apache.kafka.common.serialization.StringSerializer.class);
                var producer = new org.springframework.kafka.core.DefaultKafkaProducerFactory<String, String>(props);
                new KafkaTemplate<>(producer).send("alone", "a-1").get();
                waitFor(() -> !received.isEmpty(), 10_000);
                observe("alone-templates", () -> context.getBeanNamesForType(KafkaTemplate.class).length);
                observe("alone-received", () -> received);
                producer.destroy();
            }
        }
    """.trimIndent() + "\n"
    for (boot in listOf(boot35, boot42)) {
        val dependencies = boot("spring-boot-starter") + dependency("org.springframework.kafka", "spring-kafka") +
            dependency("org.springframework.kafka", "spring-kafka-test", "test") + boot("spring-boot-starter-test", "test")
        val (_, seen) = probe("alone-$boot", boot, dependencies, mapOf("AloneProbeTest" to alone))
        val expected = if (boot.startsWith("4.")) "0" to "[]" else "1" to "[a-1]"
        check(seen["alone-templates"] == expected.first && seen["alone-received"] == expected.second, "On Spring Boot $boot with spring-kafka alone, there should be ${expected.first} KafkaTemplate and the listener should receive ${expected.second}, gives ${seen["alone-templates"]} and ${seen["alone-received"]}")
    }
    testedOn(toFourFile, "`spring-kafka` without `spring-boot-starter-kafka` on Spring Boot 4", "3.5", "4.2")

    // Does not compile: the old @Backoff, the kraft attribute and Spring Retry.
    val oldRetry = quote(toFour, "| Spring for Apache Kafka 3.3 | Spring for Apache Kafka 4 | |---|---| | ")
    val newRetry = quote(toFour, "with `org.springframework.retry.annotation.Backoff` | ")
    val old = mapOf(
        "src/main/java/probe/OldRetry.java" to "package probe;\n\nimport org.springframework.kafka.annotation.KafkaListener;\nimport org.springframework.kafka.annotation.RetryableTopic;\nimport org.springframework.retry.annotation.Backoff;\n\nclass OldRetry {\n    $oldRetry\n    @KafkaListener(topics = \"t\")\n    void on(String value) {\n    }\n}\n",
        "src/test/java/probe/OldEmbedded.java" to "package probe;\n\nimport org.springframework.kafka.test.context.EmbeddedKafka;\n\n@EmbeddedKafka(kraft = true)\nclass OldEmbedded {\n}\n",
        "src/main/java/probe/OldTemplate.java" to "package probe;\n\nimport org.springframework.retry.support.RetryTemplate;\n\nclass OldTemplate {\n    RetryTemplate template = new RetryTemplate();\n}\n",
    )
    val new = mapOf(
        "src/main/java/probe/NewRetry.java" to "package probe;\n\nimport org.springframework.kafka.annotation.BackOff;\nimport org.springframework.kafka.annotation.KafkaListener;\nimport org.springframework.kafka.annotation.RetryableTopic;\n\nclass NewRetry {\n    $newRetry\n    @KafkaListener(topics = \"t\")\n    void on(String value) {\n    }\n}\n",
        "src/test/java/probe/NewEmbedded.java" to "package probe;\n\nimport org.springframework.kafka.test.context.EmbeddedKafka;\n\n@EmbeddedKafka\nclass NewEmbedded {\n}\n",
        "src/main/java/probe/NewTemplate.java" to "package probe;\n\nimport org.springframework.core.retry.RetryTemplate;\n\nclass NewTemplate {\n    RetryTemplate template = new RetryTemplate();\n}\n",
    )
    for (boot in listOf(boot35, boot42)) {
        val oldResult = exec(project("old-code-$boot", boot, kafkaDependencies(boot), false, old + ("src/main/java/probe/ProbeApp.java" to probeApp)), mvn("test-compile"))
        if (boot.startsWith("4.")) {
            // Maven stops at the main code, so the test code is compiled on its own.
            val failing = oldResult.output.lines().filter { "ERROR" in it && ".java:" in it }.map { it.substringBefore(".java:").substringAfterLast('/') }.toSet()
            check(failing == setOf("OldRetry", "OldTemplate"), "On Spring Boot $boot, the old @Backoff and RetryTemplate should not compile, fail: $failing\n${oldResult.tail()}")
            val testResult = exec(project("old-test-$boot", boot, kafkaDependencies(boot), false, mapOf("src/test/java/probe/OldEmbedded.java" to old.getValue("src/test/java/probe/OldEmbedded.java"), "src/main/java/probe/ProbeApp.java" to probeApp)), mvn("test-compile"))
            check(testResult.exit != 0 && testResult.output.lines().any { "OldEmbedded.java" in it && "ERROR" in it }, "On Spring Boot $boot, @EmbeddedKafka(kraft = true) should not compile:\n${testResult.tail()}")
            val newResult = exec(project("new-code-$boot", boot, kafkaDependencies(boot), false, new + ("src/main/java/probe/ProbeApp.java" to probeApp)), mvn("test-compile"))
            check(newResult.exit == 0, "On Spring Boot $boot, the new code of to-4.0.md should compile:\n${newResult.tail()}")
        } else {
            check(oldResult.exit == 0, "On Spring Boot $boot, the old code should compile:\n${oldResult.tail()}")
        }
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/kafka")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    // The examples call hosts of the reserved .example domain, which do not exist.
    for (url in urls.filterNot { it.removePrefix("https://").substringBefore('/').endsWith(".example") }) {
        val status = try {
            send(url.substringBefore('#')).statusCode()
        } catch (e: IOException) {
            -1
        }
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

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

fun javap(jars: List<Path>, vararg args: String): String {
    val out = StringWriter()
    val writer = PrintWriter(out)
    ToolProvider.findFirst("javap").orElseThrow().run(writer, writer, "-cp", jars.joinToString(File.pathSeparator), *args)
    writer.flush()
    return out.toString()
}

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

fun entriesText(jar: Path, prefix: String): String = ZipFile(jar.toFile()).use { zip ->
    zip.entries().asSequence().filter { it.name.startsWith(prefix) && it.name.endsWith(".class") }
        .joinToString("\n") { entry -> zip.getInputStream(entry).use { String(it.readAllBytes(), Charsets.ISO_8859_1) } }
}

fun spans(cell: String): List<String> = Regex("`([^`]+)`").findAll(cell).map { it.groupValues[1] }.toList()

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

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-kafka")
versions()
jars()
checkExamples()
pitfalls()
upgrades()
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
