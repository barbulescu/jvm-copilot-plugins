#!/usr/bin/env kotlin
/*
 * Checks the testcontainers plugin. Run from the repository root with JDK 21 or newer and a Docker environment (Docker, or
 * Podman with DOCKER_HOST set): kotlin tests/testcontainers/VerifyTestcontainers.main.kts
 *
 * It reads Testcontainers and the Spring Boot BOMs from Maven Central and compares them with the skills. It reads the
 * Testcontainers JARs: the module classes, their type parameters, constructors and deprecations, JUnit 4, the Ryuk image and
 * the Docker API version. Then it builds Maven projects: the examples in patterns.md in Java and Kotlin on Spring Boot 4.2
 * and 3.5 with Testcontainers 2.0 and 1.21, a probe for each pitfall on Spring Boot 3.3, 3.5 and 4.2, and the build and
 * compile errors of the upgrade guide. It also checks every link. Everything is cached in $TMPDIR/verify-testcontainers,
 * with its own local Maven repository, so ~/.m2 stays as it is.
 */

import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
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
import java.util.spi.ToolProvider
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/testcontainers/skills/testcontainers-code")
val upgrade: Path = Path.of("plugins/testcontainers/skills/testcontainers-upgrade")
val skillFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = upgrade.resolve("SKILL.md")
val toTwoFile: Path = upgrade.resolve("references/to-2.0.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-testcontainers")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val tc1 = "1.21.4"
val tc2 = "2.0.5"
val tcBeforeDocker29 = "1.21.3"
val tc33 = "1.19.8"
val boot33 = "3.3.13"
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun versions() {
    val skill = flat(read(skillFile))
    val all = versionsOf("org/testcontainers/testcontainers").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    val newest1 = newest(all, "1.")
    val newest2 = newest(all, "2.")
    if (newest1 != tc1) notes += "Testcontainers $newest1 is out, the skills name $tc1"
    if (newest2 != tc2) notes += "Testcontainers $newest2 is out, the skills name $tc2"
    check("| $tc1 | 8 | 3.5 |" in skill, "testcontainers-code should list $tc1 with Java 8 and Spring Boot 3.5")
    check("| $tc2 | 8 | 4.0, 4.1, 4.2 |" in skill, "testcontainers-code should list $tc2 with Java 8 and Spring Boot 4.0 to 4.2")
    check(javaOf(jar("testcontainers", tc1)) == 8, "Testcontainers $tc1 should run on Java 8, needs ${javaOf(jar("testcontainers", tc1))}")
    check(javaOf(jar("testcontainers", tc2)) == 8, "Testcontainers $tc2 should run on Java 8, needs ${javaOf(jar("testcontainers", tc2))}")

    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    for ((line, expected) in listOf("3.5" to tc1, "4.0" to tc2, "4.1" to tc2, "4.2" to tc2)) {
        val boot = newest(boots, "$line.")
        check(managed(boot) == expected, "Spring Boot $boot should manage Testcontainers $expected, manages ${managed(boot)}")
    }
    check(managed(boot33) == tc33 && "Spring Boot 3.3 manages $tc33." in skill, "Spring Boot $boot33 should manage $tc33, as testcontainers-code says")
    check(managed(boot35) == tc1 && managed(boot42) == tc2, "The tested Spring Boot versions should manage $tc1 and $tc2")
    if (newest(boots, "3.5.") != boot35) notes += "Spring Boot ${newest(boots, "3.5.")} is out, the test uses $boot35"
    if (newest(boots, "4.2.") != boot42) notes += "Spring Boot ${newest(boots, "4.2.")} is out, the test uses $boot42"

    // The artifacts of 2.0 have the prefix testcontainers-.
    for (name in listOf("postgresql", "junit-jupiter")) {
        check(exists("org/testcontainers/$name/$tc1/$name-$tc1.pom") && !exists("org/testcontainers/$name/$tc2/$name-$tc2.pom"), "org.testcontainers:$name should exist for $tc1 only")
        check(
            exists("org/testcontainers/testcontainers-$name/$tc2/testcontainers-$name-$tc2.pom") && !exists("org/testcontainers/testcontainers-$name/$tc1/testcontainers-$name-$tc1.pom"),
            "org.testcontainers:testcontainers-$name should exist for $tc2 only",
        )
    }
    val toTwo = flat(read(toTwoFile))
    check("`postgresql` is `testcontainers-postgresql`, `junit-jupiter` is `testcontainers-junit-jupiter`" in toTwo, "to-2.0.md should name the renamed artifacts")

    // Docker Engine 29 needs API 1.44: 1.21.4 and 2.0 ask for it, 1.21.3 does not.
    val strategy = "org/testcontainers/dockerclient/DockerClientProviderStrategy.class"
    check("1.44" in classText(jar("testcontainers", tc1), strategy) && "1.44" in classText(jar("testcontainers", tc2), strategy), "$tc1 and $tc2 should ask for Docker API 1.44")
    check("1.44" !in classText(jar("testcontainers", tcBeforeDocker29), strategy), "$tcBeforeDocker29 should not know Docker API 1.44")
    check("1.32" in classText(jar("testcontainers", tc2), strategy), "$tc2 should fall back to Docker API 1.32")
    val noDockerMessage = "Could not find a valid Docker environment"
    check(noDockerMessage in classText(jar("testcontainers", tc2), strategy) && noDockerMessage in classText(jar("testcontainers", tc1), strategy), "Testcontainers should report: $noDockerMessage")
    check("`$noDockerMessage`" in skill && "`$noDockerMessage`" in flat(read(pitfallsFile)) && "`$noDockerMessage`" in flat(read(upgradeFile)), "The skills should quote: $noDockerMessage")
    check("Older 1.x versions do not work with Docker Engine 29" in skill, "testcontainers-code should warn about Docker Engine 29")

    // The Ryuk image.
    check(ryuk(tc1) == "0.12.0" && ryuk(tc2) == "0.14.0", "Ryuk should be 0.12.0 in $tc1 and 0.14.0 in $tc2, is ${ryuk(tc1)} and ${ryuk(tc2)}")
    check("Ryuk is `testcontainers/ryuk:${ryuk(tc2)}`; $tc1 uses `${ryuk(tc1)}`" in toTwo, "to-2.0.md should name the Ryuk images")
}

fun managed(boot: String): String =
    Regex("<testcontainers.version>([^<]+)</testcontainers.version>").find(read(download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")))!!.groupValues[1]

fun ryuk(version: String): String =
    Regex("testcontainers/ryuk:([0-9.]+)").find(entriesText(jar("testcontainers", version), "org/testcontainers/utility/"))?.groupValues?.get(1) ?: "missing"

// ---------------------------------------------------------------- JARs

fun jars() {
    val toTwo = flat(read(toTwoFile))
    val classPath = listOf(jar("testcontainers", tc2), jar("testcontainers-jdbc", tc2), jar("testcontainers-postgresql", tc2))
    val newClass = javap(classPath, "org.testcontainers.postgresql.PostgreSQLContainer")
    check(
        "extends org.testcontainers.containers.JdbcDatabaseContainer<org.testcontainers.postgresql.PostgreSQLContainer>" in newClass && "<SELF" !in newClass,
        "The new PostgreSQLContainer should have no type parameter:\n$newClass",
    )
    check(
        "public org.testcontainers.postgresql.PostgreSQLContainer();" !in newClass && "public org.testcontainers.postgresql.PostgreSQLContainer(java.lang.String);" in newClass,
        "The new PostgreSQLContainer should have no constructor without an image",
    )
    val oldClass = javap(classPath, "-v", "org.testcontainers.containers.PostgreSQLContainer")
    check(
        "Deprecated: true" in oldClass && "<SELF extends" in oldClass && "public org.testcontainers.containers.PostgreSQLContainer();" in oldClass,
        "The old PostgreSQLContainer should be in $tc2, deprecated, generic, with a constructor without an image",
    )
    check("still exist in $tc2, deprecated, with their type parameter and their constructor without an image" in toTwo, "to-2.0.md should say that the old classes remain")

    // JUnit 4: a rule and a dependency in 1.21, neither in 2.0.
    val rule = "org/testcontainers/containers/FailureDetectingExternalResource.class"
    check(
        rule in entries(jar("testcontainers", tc1)) && "implements org.junit.rules.TestRule" in javap(listOf(jar("testcontainers", tc1)), "org.testcontainers.containers.FailureDetectingExternalResource") &&
            "extends org.testcontainers.containers.FailureDetectingExternalResource" in javap(listOf(jar("testcontainers", tc1)), "org.testcontainers.containers.GenericContainer"),
        "GenericContainer should be a JUnit 4 rule in $tc1",
    )
    check(rule !in entries(jar("testcontainers", tc2)), "GenericContainer should not be a JUnit 4 rule in $tc2")
    check(
        Regex("<artifactId>junit</artifactId>\\s*<version>4\\.13\\.2</version>\\s*<scope>compile</scope>").containsMatchIn(read(download(pom("testcontainers", tc1)))) &&
            "<artifactId>junit</artifactId>" !in read(download(pom("testcontainers", tc2))),
        "testcontainers $tc1 should bring junit:junit, and $tc2 not",
    )

    // The table of new packages.
    val table = read(toTwoFile).substringAfter("## New packages").substringBefore("\n## ")
    val rows = table.lines().filter { it.startsWith("| `") }
    check(rows.size == 8, "to-2.0.md should list 8 module classes, lists ${rows.size}")
    for (row in rows) {
        val cells = row.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        val old = spans(cells[0]).first()
        val news = spans(cells[1]).filter { it.startsWith("org.testcontainers.") }
        val artifact = spans(cells[2]).first()
        val module = jar(artifact, tc2)
        val names = entries(module)
        for (new in news) check(new.replace('.', '/') + ".class" in names, "$artifact $tc2 should contain $new")
        check(old.replace('.', '/') + ".class" in names, "$artifact $tc2 should still contain $old")
        check("Deprecated: true" in javap(listOf(jar("testcontainers", tc2), module), "-v", old), "$old should be deprecated in $tc2")
    }
    check(hasClass("kafka", "1.19.8", "org.testcontainers.kafka.KafkaContainer") && !hasClass("kafka", "1.19.7", "org.testcontainers.kafka.KafkaContainer"), "org.testcontainers.kafka.KafkaContainer should come with 1.19.8")
    check(hasClass("kafka", "1.20.2", "org.testcontainers.kafka.ConfluentKafkaContainer") && !hasClass("kafka", "1.20.1", "org.testcontainers.kafka.ConfluentKafkaContainer"), "ConfluentKafkaContainer should come with 1.20.2")
    check("`org.testcontainers.kafka.KafkaContainer` exists since 1.19.8 and `ConfluentKafkaContainer` since 1.20.2" in toTwo, "to-2.0.md should name when the Kafka classes came")

    // DynamicPropertyRegistrar came with Spring Framework 6.2, so Spring Boot 3.4.
    val registrar = "org/springframework/test/context/DynamicPropertyRegistrar.class"
    check(registrar !in entries(springTest(boot33)) && registrar in entries(springTest("3.4.0")), "DynamicPropertyRegistrar should come with Spring Boot 3.4")
    check("a `DynamicPropertyRegistrar` bean (Spring Boot 3.4+)" in flat(read(patternsFile)) && "a `DynamicPropertyRegistrar` bean (Spring Boot 3.4+)" in flat(read(skillFile)), "The skill should say that DynamicPropertyRegistrar needs Spring Boot 3.4")
}

fun springTest(boot: String): Path {
    val framework = Regex("<spring-framework.version>([^<]+)</spring-framework.version>")
        .find(read(download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")))!!.groupValues[1]
    return download("org/springframework/spring-test/$framework/spring-test-$framework.jar")
}

fun hasClass(artifact: String, version: String, name: String): Boolean = name.replace('.', '/') + ".class" in entries(jar(artifact, version))

// ---------------------------------------------------------------- Maven projects

val application = """
    package demo;

    import org.springframework.boot.SpringApplication;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.context.ConfigurableApplicationContext;

    @SpringBootApplication
    public class Application {
        static ConfigurableApplicationContext context;

        public static void main(String[] args) {
            context = SpringApplication.run(Application.class, args);
        }
    }
""".trimIndent() + "\n"

/** Starts the application as the TestApplication of patterns.md does, and reads the URL of the database. */
val devTimeProbe = """
    package demo;

    import org.junit.jupiter.api.Test;

    import javax.sql.DataSource;

    class DevTimeProbeTest {
        @Test
        void startsTheApplicationWithContainers() throws Exception {
            TestApplication.main(new String[0]);
            try (var context = Application.context; var connection = context.getBean(DataSource.class).getConnection()) {
                System.out.println("OBSERVE dev-time url=" + connection.getMetaData().getURL());
            }
        }
    }
""".trimIndent() + "\n"

/** A wrong URL in the properties: @ServiceConnection must win. */
val precedenceProbe = """
    package demo;

    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.jdbc.core.simple.JdbcClient;

    @SpringBootTest(properties = "spring.datasource.url=jdbc:postgresql://localhost:1/wrong")
    @Import(TestcontainersConfiguration.class)
    class PrecedenceProbeTest {
        @Autowired
        JdbcClient jdbc;

        @Test
        void connectsToTheContainer() {
            System.out.println("OBSERVE precedence result=" + jdbc.sql("select 1").query(Integer.class).single());
        }
    }
""".trimIndent() + "\n"

val testProperties = "spring.datasource.hikari.connection-timeout=3000\n"

fun pom(name: String, boot: String, properties: String, dependencies: String, kotlin: Boolean): String {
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
        .replace("BOOT", boot).replace("NAME", name)
        .replace("PROPERTIES", properties + if (kotlin) "<kotlin.version>$kotlinVersion</kotlin.version>" else "")
        .replace("DEPENDENCIES", dependencies + if (kotlin) kotlinDependencies else "")
        .replace("BUILD", if (kotlin) kotlinBuild else "")
}

fun dependency(group: String, artifact: String, scope: String = "test", version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>" + (version?.let { "<version>$it</version>" } ?: "") + "<scope>$scope</scope></dependency>\n"

/** The dependencies of a Spring Boot test project: the block of patterns.md, JDBC with PostgreSQL and H2, Redis. */
fun springDependencies(boot: String, one: Boolean): String {
    val block = block(read(patternsFile), "<dependency>", "xml")
    val testcontainers = if (one) toOneDependencies(block) else block
    return testcontainers +
        dependency("org.springframework.boot", "spring-boot-starter-data-jdbc", "compile") +
        dependency("org.springframework.boot", "spring-boot-starter-data-redis", "compile") +
        dependency("org.postgresql", "postgresql", "runtime") +
        dependency("com.h2database", "h2") +
        dependency("org.springframework.boot", "spring-boot-starter-test") +
        (if (boot.startsWith("4.")) dependency("org.springframework.boot", "spring-boot-starter-data-jdbc-test") else "")
}

fun project(name: String, boot: String, properties: String, dependencies: String, kotlin: Boolean, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom(name, boot, properties, dependencies, kotlin))
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

/** The notes of patterns.md for Testcontainers 1.x, applied to Java code. */
fun toOne(source: String): String = source
    .replace("import org.testcontainers.postgresql.PostgreSQLContainer", "import org.testcontainers.containers.PostgreSQLContainer")
    .replace(Regex("\\bPostgreSQLContainer (?=\\w)"), "PostgreSQLContainer<?> ")
    .replace("new PostgreSQLContainer(", "new PostgreSQLContainer<>(")

fun toOneKotlin(source: String): String =
    source.replace("import org.testcontainers.postgresql.PostgreSQLContainer", "import org.testcontainers.containers.PostgreSQLContainer")

fun toOneDependencies(xml: String): String = xml
    .replace("<artifactId>testcontainers-postgresql</artifactId>", "<artifactId>postgresql</artifactId>")
    .replace("<artifactId>testcontainers-junit-jupiter</artifactId>", "<artifactId>junit-jupiter</artifactId>")

/** Spring Boot 3 has the test slices in spring-boot-test-autoconfigure. */
fun toBoot3(source: String): String = source
    .replace("org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest", "org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest")
    .replace("org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase", "org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase")

// ---------------------------------------------------------------- examples

data class Example(val source: String, val kotlin: Boolean) {
    val name: String = (Regex("public (?:class|interface) (\\w+)").find(source) ?: Regex("(?:class|interface) (\\w+)").find(source))!!.groupValues[1]
    val tests: List<String> = Regex("class (\\w+Test)\\b").findAll(source).map { it.groupValues[1] }.toList()
}

fun examples(): List<Example> {
    val markdown = read(patternsFile)
    return Regex("```(java|kotlin)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown)
        .filter { it.groupValues[2].startsWith("// testcontainers: 2") }
        .map { Example(it.groupValues[2], it.groupValues[1] == "kotlin") }
        .toList()
}

fun javaFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> =
    examples.filter { !it.kotlin }.associate { "src/test/java/demo/${it.name}.java" to "package demo;\n\n" + convert(it.source) } +
        mapOf(
            "src/main/java/demo/Application.java" to application,
            "src/test/java/demo/DevTimeProbeTest.java" to convert(devTimeProbe),
            "src/test/java/demo/PrecedenceProbeTest.java" to convert(precedenceProbe),
            "src/test/resources/application.properties" to testProperties,
        )

fun kotlinFiles(examples: List<Example>, convert: (String) -> String): Map<String, String> =
    examples.filter { it.kotlin }.associate { "src/test/kotlin/demo/${it.name}.kt" to "package demo\n\n" + convert(it.source) } +
        mapOf("src/main/java/demo/Application.java" to application, "src/test/resources/application.properties" to testProperties)

fun checkExamples() {
    val all = examples()
    check(all.count { !it.kotlin } == 5 && all.count { it.kotlin } == 2, "patterns.md should have 5 Java and 2 Kotlin examples, has ${all.size}")
    val patterns = flat(read(patternsFile))
    check(
        "import `org.testcontainers.containers.PostgreSQLContainer`, and write `PostgreSQLContainer<?>` and `new PostgreSQLContainer<>(...)` in Java. Kotlin needs no type argument." in patterns &&
            "The artifacts are `org.testcontainers:postgresql` and `org.testcontainers:junit-jupiter`." in patterns,
        "patterns.md should explain the 1.x names that the test uses",
    )
    check("`@JvmStatic` is not needed" in patterns && "`@JvmStatic` is not needed" in flat(read(skillFile)), "The skill should say that @JvmStatic is not needed")
    for (example in all) check("@JvmStatic" !in example.source, "The Kotlin examples should run without @JvmStatic")

    val javaTests = all.filter { !it.kotlin }.flatMap { it.tests } + listOf("DevTimeProbeTest", "PrecedenceProbeTest")
    val kotlinTests = all.filter { it.kotlin }.flatMap { it.tests }
    val runs = listOf(
        Triple("examples-$boot42", boot42, false),
        Triple("examples-$boot35-tc2", boot35, false),
        Triple("examples-$boot35-tc1", boot35, true),
    )
    for ((name, boot, one) in runs) {
        val properties = if (name.endsWith("-tc2")) "<testcontainers.version>$tc2</testcontainers.version>" else ""
        val dir = project(name, boot, properties, springDependencies(boot, one), false, javaFiles(all) { if (one) toOne(it) else it })
        val result = mvnTest(dir)
        val label = "$name (Testcontainers ${if (one) tc1 else tc2})"
        for (test in javaTests) check(passed(report(dir, test)), "$test should pass on $label:\n${failure(dir, test, result)}")
        check("OBSERVE dev-time url=jdbc:postgresql://" in result.output, "The TestApplication should start PostgreSQL on $label")
        check("OBSERVE precedence result=1" in result.output, "@ServiceConnection should win over spring.datasource.url on $label")
    }
    for ((boot, one) in listOf(boot42 to false, boot35 to true)) {
        val name = "kotlin-$boot"
        val dir = project(name, boot, "", springDependencies(boot, one), true, kotlinFiles(all) { if (one) toOneKotlin(it) else it })
        val result = mvnTest(dir)
        for (test in kotlinTests) check(passed(report(dir, test)), "$test should pass on Spring Boot $boot with Kotlin $kotlinVersion:\n${failure(dir, test, result)}")
    }
}

// ---------------------------------------------------------------- pitfalls

val probeApp = """
    package probe;

    import org.springframework.boot.SpringBootConfiguration;
    import org.springframework.boot.autoconfigure.EnableAutoConfiguration;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    class ProbeApp {
    }
""".trimIndent() + "\n"


fun staticTest(name: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.jdbc.core.JdbcTemplate;

    @SpringBootTest
    class $name extends PostgresBase {
        @Autowired
        JdbcTemplate jdbc;

        @Test
        void query() {
            System.out.println("OBSERVE $name container-port=" + postgres.getMappedPort(5432));
            String url = ((com.zaxxer.hikari.HikariDataSource) jdbc.getDataSource()).getJdbcUrl();
            System.out.println("OBSERVE $name context-port=" + java.net.URI.create(url.substring("jdbc:".length())).getPort());
            System.out.println("OBSERVE $name result=" + jdbc.queryForObject("select 1", Integer.class));
        }
    }
"""

fun contextTest(name: String, key: String, import: String, id: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.boot.testcontainers.context.ImportTestcontainers;
    import org.springframework.context.annotation.Import;
    import org.springframework.jdbc.core.JdbcTemplate;
    import org.testcontainers.postgresql.PostgreSQLContainer;

    @SpringBootTest(properties = "context=$key")
    $import
    class $name {
        @Autowired
        JdbcTemplate jdbc;

        @Autowired(required = false)
        PostgreSQLContainer postgres;

        @Test
        void container() {
            jdbc.queryForObject("select 1", Integer.class);
            System.out.println("OBSERVE $key container=" + $id);
        }
    }
"""

fun redisConfig(name: String, annotation: String) = """
    import org.springframework.boot.test.context.TestConfiguration;
    import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
    import org.springframework.context.annotation.Bean;
    import org.testcontainers.containers.GenericContainer;

    @TestConfiguration(proxyBeanMethods = false)
    class $name {
        @Bean
        $annotation
        GenericContainer<?> redis() {
            return new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        }
    }
"""

fun redisTest(name: String, config: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.context.annotation.Import;
    import org.springframework.data.redis.core.StringRedisTemplate;

    @SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:$name")
    @Import($config.class)
    class $name {
        @Autowired
        StringRedisTemplate redis;

        @Test
        void setsAndGets() {
            redis.opsForValue().set("key", "value");
            System.out.println("OBSERVE $name value=" + redis.opsForValue().get("key"));
        }
    }
"""

fun dataJdbcTest(name: String, annotation: String) = """
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
    import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
    import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
    import org.testcontainers.junit.jupiter.Container;
    import org.testcontainers.junit.jupiter.Testcontainers;
    import org.testcontainers.postgresql.PostgreSQLContainer;

    import javax.sql.DataSource;

    @Testcontainers
    @DataJdbcTest
    $annotation
    class $name {
        @Container
        @ServiceConnection
        static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

        @Autowired
        DataSource dataSource;

        @Test
        void database() throws Exception {
            try (var connection = dataSource.getConnection()) {
                System.out.println("OBSERVE $name database=" + connection.getMetaData().getDatabaseProductName());
            }
        }
    }
"""

val probes: Map<String, String> = mapOf(
    "PostgresBase" to """
        import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
        import org.testcontainers.junit.jupiter.Container;
        import org.testcontainers.junit.jupiter.Testcontainers;
        import org.testcontainers.postgresql.PostgreSQLContainer;

        @Testcontainers
        abstract class PostgresBase {
            @Container
            @ServiceConnection
            static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
        }
    """,
    "StaticFirstTest" to staticTest("StaticFirstTest"),
    "StaticSecondTest" to staticTest("StaticSecondTest"),
    "InstanceFieldTest" to """
        import org.junit.jupiter.api.Test;
        import org.testcontainers.junit.jupiter.Container;
        import org.testcontainers.junit.jupiter.Testcontainers;
        import org.testcontainers.postgresql.PostgreSQLContainer;

        @Testcontainers
        class InstanceFieldTest {
            @Container
            PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

            @Test
            void first() {
                System.out.println("OBSERVE instance first=" + postgres.getContainerId());
            }

            @Test
            void second() {
                System.out.println("OBSERVE instance second=" + postgres.getContainerId());
            }
        }
    """,
    "ContainersConfig" to """
        import org.springframework.boot.test.context.TestConfiguration;
        import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
        import org.springframework.context.annotation.Bean;
        import org.testcontainers.postgresql.PostgreSQLContainer;

        @TestConfiguration(proxyBeanMethods = false)
        class ContainersConfig {
            @Bean
            @ServiceConnection
            PostgreSQLContainer postgres() {
                return new PostgreSQLContainer("postgres:17-alpine");
            }
        }
    """,
    "BeanContextATest" to contextTest("BeanContextATest", "bean-context-a", "@Import(ContainersConfig.class)", "postgres.getContainerId()"),
    "BeanContextBTest" to contextTest("BeanContextBTest", "bean-context-b", "@Import(ContainersConfig.class)", "postgres.getContainerId()"),
    "SharedContainers" to """
        import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
        import org.testcontainers.postgresql.PostgreSQLContainer;

        interface SharedContainers {
            @ServiceConnection
            PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
        }
    """,
    "ImportContextATest" to contextTest("ImportContextATest", "import-context-a", "@ImportTestcontainers(SharedContainers.class)", "SharedContainers.postgres.getContainerId()"),
    "ImportContextBTest" to contextTest("ImportContextBTest", "import-context-b", "@ImportTestcontainers(SharedContainers.class)", "SharedContainers.postgres.getContainerId()"),
    "RedisUnnamedConfig" to redisConfig("RedisUnnamedConfig", "@ServiceConnection"),
    "RedisNamedConfig" to redisConfig("RedisNamedConfig", "@ServiceConnection(name = \"redis\")"),
    "RedisUnnamedTest" to redisTest("RedisUnnamedTest", "RedisUnnamedConfig"),
    "RedisNamedTest" to redisTest("RedisNamedTest", "RedisNamedConfig"),
    "DataJdbcContainerTest" to dataJdbcTest("DataJdbcContainerTest", ""),
    "DataJdbcReplaceNoneTest" to dataJdbcTest("DataJdbcReplaceNoneTest", "@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)"),
    "ReuseTest" to """
        import org.junit.jupiter.api.Test;
        import org.testcontainers.postgresql.PostgreSQLContainer;

        class ReuseTest {
            @Test
            void reuse() {
                try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine").withReuse(true)) {
                    postgres.start();
                    System.out.println("OBSERVE reuse running=" + postgres.isRunning());
                }
            }
        }
    """,
)
/** Makes Testcontainers behave as after a failed search for Docker: the same state as on a machine without Docker. */
val noDocker = """
    import org.junit.jupiter.api.extension.ConditionEvaluationResult;
    import org.junit.jupiter.api.extension.ExecutionCondition;
    import org.junit.jupiter.api.extension.ExtensionContext;
    import org.testcontainers.dockerclient.DockerClientProviderStrategy;

    import java.lang.reflect.Field;
    import java.util.concurrent.atomic.AtomicBoolean;

    class NoDocker implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            try {
                Field field = DockerClientProviderStrategy.class.getDeclaredField("FAIL_FAST_ALWAYS");
                field.setAccessible(true);
                ((AtomicBoolean) field.get(null)).set(true);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            return ConditionEvaluationResult.enabled("Docker is unavailable now");
        }
    }
"""

fun withoutDocker(name: String, annotation: String) = """
    import org.junit.jupiter.api.Test;
    import org.junit.jupiter.api.extension.ExtendWith;
    import org.testcontainers.junit.jupiter.Container;
    import org.testcontainers.junit.jupiter.Testcontainers;
    import org.testcontainers.postgresql.PostgreSQLContainer;

    @ExtendWith(NoDocker.class)
    $annotation
    class $name {
        @Container
        static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

        @Test
        void query() {
            System.out.println("OBSERVE $name ran=true");
        }
    }
"""

fun probeFiles(sources: Map<String, String>, convert: (String) -> String): Map<String, String> =
    sources.entries.associate { (name, source) -> "src/test/java/probe/$name.java" to "package probe;\n\n" + convert(source.trimIndent() + "\n") } +
        mapOf("src/test/java/probe/ProbeApp.java" to probeApp, "src/test/resources/application.properties" to testProperties)

fun pitfalls() {
    val pitfalls = flat(read(pitfallsFile))
    check(
        "1.21 is $tc1, 2.0 is $tc2, Boot 3.3 is Spring Boot $boot33 with Testcontainers $tc33, Boot 3.5 is $boot35 with $tc1, Boot 4.2 is $boot42 with $tc2." in pitfalls,
        "pitfalls.md should name the tested versions",
    )
    val observed = mutableMapOf<String, Map<String, String>>()
    val runs = listOf(Triple("3.3", boot33, true), Triple("3.5", boot35, true), Triple("4.2", boot42, false))
    for ((line, boot, one) in runs) {
        val convert: (String) -> String = { source -> (if (one) toOne(source) else source).let { if (boot.startsWith("3.")) toBoot3(it) else it } }
        val sources = if (line == "3.3") probes.filterKeys { it.startsWith("Static") || it == "PostgresBase" || it.startsWith("DataJdbc") } else probes
        val dir = project("pitfalls-$boot", boot, "", springDependencies(boot, one), false, probeFiles(sources, convert))
        // Testcontainers $tc33 asks for Docker API 1.32, which Docker Engine 29 rejects: ask for 1.44, as $tc1 does.
        val result = if (line == "3.3") exec(dir, mvn("-DargLine=-Dapi.version=1.44", "test")) else mvnTest(dir)
        val seen = observations(result.output)
        observed[line] = seen

        // A static @Container under the context cache: one class passes, the other connects to the old port.
        val first = report(dir, "StaticFirstTest", "probe")
        val second = report(dir, "StaticSecondTest", "probe")
        val (passing, failing) = if (passed(first)) "StaticFirstTest" to "StaticSecondTest" else "StaticSecondTest" to "StaticFirstTest"
        val failed = if (passed(first)) second else first
        check(
            passed(first) != passed(second) && "Failed to obtain JDBC Connection" in failed,
            "On Spring Boot $boot, the second class with a static @Container should fail with 'Failed to obtain JDBC Connection':\n${result.tail()}",
        )
        val ports = seen.filterKeys { it.startsWith("Static") && it.endsWith("-port") }
        check(
            seen["$failing context-port"] != null && seen["$failing context-port"] == seen["$passing container-port"] &&
                seen["$failing context-port"] != seen["$failing container-port"],
            "On Spring Boot $boot, the second class should still use the port of the first container: $ports",
        )
        // The cause depends on the Docker host: Podman refuses the old port.
        val refused = Regex("Connection to localhost:\\d+ refused")
        if (!refused.containsMatchIn(failed)) {
            val causes = Regex("Caused by: ([^\\n]+)").findAll(failed).map { it.groupValues[1].take(240) }.distinct().toList()
            notes += "On Spring Boot $boot, the second class failed without '$refused', ports $ports, causes: $causes"
        }

        // @DataJdbcTest and a container with H2 on the class path.
        val replaced = if (line == "3.3") "H2" else "PostgreSQL"
        check(seen["DataJdbcContainerTest database"] == replaced, "On Spring Boot $boot, @DataJdbcTest with a container should use $replaced, uses ${seen["DataJdbcContainerTest database"]}")
        check(seen["DataJdbcReplaceNoneTest database"] == "PostgreSQL", "On Spring Boot $boot, replace = NONE should keep the container")
        if (line == "3.3") continue

        check(seen["instance first"] != null && seen["instance first"] != seen["instance second"], "On Spring Boot $boot, a @Container without static should be a new container for each test")
        check(seen["bean-context-a container"] != null && seen["bean-context-a container"] != seen["bean-context-b container"], "On Spring Boot $boot, container beans should start one container per context")
        check(seen["import-context-a container"] != null && seen["import-context-a container"] == seen["import-context-b container"], "On Spring Boot $boot, @ImportTestcontainers should share one container")

        val unnamed = report(dir, "RedisUnnamedTest", "probe")
        val message = quote(pitfalls, "to read the image name: ")
        for (part in message.split(" ...")) check(part in unnamed, "On Spring Boot $boot, a GenericContainer bean without a name should fail with: $part\n${unnamed.take(2000)}")
        check(seen["RedisNamedTest value"] == "value", "On Spring Boot $boot, @ServiceConnection(name = \"redis\") should work")

        val reuse = quote(pitfalls, "Testcontainers logs ")
        check(reuse in result.output && seen["reuse running"] == "true", "On Spring Boot $boot, withReuse(true) should log: $reuse")
    }
    check("old port: `Failed to obtain JDBC Connection`" in pitfalls, "pitfalls.md should quote: Failed to obtain JDBC Connection")
    testedOn(pitfallsFile, "A static `@Container` with `@ServiceConnection`", "3.3", "3.5", "4.2")
    testedOn(pitfallsFile, "`@DataJdbcTest`, `@DataJpaTest` or `@JdbcTest`", "3.3", "3.5", "4.2")
    testedOn(pitfallsFile, "`@Container` on a field without `static`", "1.21", "2.0")
    testedOn(pitfallsFile, "Container beans and test classes with different setups", "3.5", "4.2")
    testedOn(pitfallsFile, "A `@Bean` method that returns `GenericContainer`", "3.5", "4.2")
    testedOn(pitfallsFile, "`withReuse(true)`", "1.21", "2.0")
    check("Spring Boot 3.4+, which keeps a database from a container" in pitfalls, "pitfalls.md should name Spring Boot 3.4 for @AutoConfigureTestDatabase")

    // Without Docker, each in its own JVM, because Testcontainers keeps the Docker client once it has one.
    for ((boot, one) in listOf(boot35 to true, boot42 to false)) {
        val sources = mapOf(
            "NoDocker" to noDocker,
            "SkipWithoutDockerTest" to withoutDocker("SkipWithoutDockerTest", "@Testcontainers(disabledWithoutDocker = true)"),
            "FailWithoutDockerTest" to withoutDocker("FailWithoutDockerTest", "@Testcontainers"),
        )
        val dir = project("no-docker-$boot", boot, "", springDependencies(boot, one), false, probeFiles(sources) { if (one) toOne(it) else it })
        val result = mvnTest(dir)
        val skipped = report(dir, "SkipWithoutDockerTest", "probe")
        check(Regex("<testsuite [^>]*skipped=\"1\"").containsMatchIn(skipped) && "OBSERVE SkipWithoutDockerTest ran=true" !in result.output, "On Spring Boot $boot, disabledWithoutDocker should skip the test:\n${result.tail()}")
        check(!passed(report(dir, "FailWithoutDockerTest", "probe")) && "Docker environment" in report(dir, "FailWithoutDockerTest", "probe"), "On Spring Boot $boot, the test should fail without Docker")
    }
    testedOn(pitfallsFile, "`@Testcontainers(disabledWithoutDocker = true)`", "1.21", "2.0")
}

fun observations(output: String): Map<String, String> =
    Regex("OBSERVE (\\S+ \\S+?)=(\\S*)").findAll(output).associate { it.groupValues[1] to it.groupValues[2] }

// ---------------------------------------------------------------- upgrade

fun upgrades() {
    val toTwo = flat(read(toTwoFile))
    val old = "<dependency><groupId>org.testcontainers</groupId><artifactId>postgresql</artifactId><scope>test</scope></dependency>"
    val missing = "'dependencies.dependency.version' for org.testcontainers:postgresql:jar is missing"
    val noVersion = exec(project("old-artifact", boot42, "", old, false, emptyMap()), mvn("validate"))
    check(missing in noVersion.output && "`$missing`" in toTwo, "The old artifact under Spring Boot $boot42 should fail with: $missing\n${noVersion.tail()}")

    val notFound = "Could not find artifact org.testcontainers:postgresql:jar:$tc2"
    val withVersion = exec(project("old-artifact-version", boot42, "", old.replace("<scope>", "<version>$tc2</version><scope>"), false, emptyMap()), mvn("-U", "test-compile"))
    check(notFound in withVersion.output && "`$notFound`" in toTwo, "The old artifact with version $tc2 should fail with: $notFound\n${withVersion.tail()}")

    // Compile errors with Testcontainers 2.
    val typeParameter = """
        import org.testcontainers.postgresql.PostgreSQLContainer;

        class TypeParameter {
            PostgreSQLContainer<?> postgres = null;
        }
    """
    val noImage = """
        import org.testcontainers.postgresql.PostgreSQLContainer;

        class NoImage {
            PostgreSQLContainer postgres = new PostgreSQLContainer();
        }
    """
    val junitFour = """
        import org.junit.Rule;
        import org.testcontainers.containers.GenericContainer;

        class JUnitFour {
            @Rule
            public GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine");
        }
    """
    val errors = mapOf("TypeParameter" to typeParameter, "NoImage" to noImage, "JUnitFour" to junitFour)
    val twoDir = project("compile-$tc2", boot42, "", springDependencies(boot42, false), false, probeFiles(errors) { it })
    val two = exec(twoDir, mvn("test-compile"))
    for (message in listOf("type org.testcontainers.postgresql.PostgreSQLContainer does not take parameters", "no suitable constructor found for PostgreSQLContainer(no arguments)", "package org.junit does not exist")) {
        check(message in two.output && "`$message`" in toTwo, "Testcontainers $tc2 should fail to compile with: $message\n${two.tail()}")
    }
    val oneDir = project("compile-$tc1", boot35, "", springDependencies(boot35, true), false, probeFiles(mapOf("JUnitFour" to junitFour)) { it })
    val one = exec(oneDir, mvn("test-compile"))
    check(one.exit == 0, "With Testcontainers $tc1, JUnit 4 should come with Testcontainers:\n${one.tail()}")

    val kotlinTypeArgument = """
        package probe

        import org.testcontainers.postgresql.PostgreSQLContainer

        val postgres = PostgreSQLContainer<Nothing>("postgres:17-alpine")
    """.trimIndent() + "\n"
    val kotlinDir = project("compile-kotlin-$tc2", boot42, "", springDependencies(boot42, false), true, mapOf("src/test/kotlin/probe/TypeArgument.kt" to kotlinTypeArgument))
    val kotlin = exec(kotlinDir, mvn("test-compile"))
    check("No type arguments expected" in kotlin.output && "Kotlin: `No type arguments expected`" in toTwo, "Kotlin should fail with: No type arguments expected\n${kotlin.tail()}")

    // Testcontainers 2 on Spring Boot 3.5 is checked by the examples.
    check("On Spring Boot 3.5, set `testcontainers.version` to $tc2: the tests and `@ServiceConnection` work." in flat(read(upgradeFile)), "testcontainers-upgrade should say that 2.0 works on Spring Boot 3.5")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/testcontainers")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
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
    builder.environment()["TESTCONTAINERS_REUSE_ENABLE"] = "false"
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().remove("JAVA_OPTS")
    val log = dir.resolve("log-${System.nanoTime()}.txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String, packageName: String = "demo"): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun failure(dir: Path, test: String, result: Result): String = report(dir, test).ifEmpty { result.tail() }.take(3000)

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

fun jar(artifact: String, version: String): Path = download("org/testcontainers/$artifact/$version/$artifact-$version.jar")

fun pom(artifact: String, version: String): String = "org/testcontainers/$artifact/$version/$artifact-$version.pom"

fun exists(path: String): Boolean =
    http.send(HttpRequest.newBuilder(URI.create(central + path)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200

fun entries(jar: Path): List<String> = ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }

/** The bytes of one class as Latin-1 text, so that its string constants can be searched. */
fun classText(jar: Path, entry: String): String = ZipFile(jar.toFile()).use { zip ->
    zip.getInputStream(zip.getEntry(entry) ?: return "").use { String(it.readAllBytes(), Charsets.ISO_8859_1) }
}

fun entriesText(jar: Path, prefix: String): String = ZipFile(jar.toFile()).use { zip ->
    zip.entries().asSequence().filter { it.name.startsWith(prefix) && it.name.endsWith(".class") }
        .joinToString("\n") { entry -> zip.getInputStream(entry).use { String(it.readAllBytes(), Charsets.ISO_8859_1) } }
}

/** The Java version of GenericContainer: the JAR also holds shaded libraries for older Java versions. */
fun javaOf(jar: Path): Int = ZipFile(jar.toFile()).use { zip ->
    val entry = zip.getEntry("org/testcontainers/containers/GenericContainer.class")
    val bytes = zip.getInputStream(entry).use { it.readNBytes(8) }
    ((bytes[6].toInt() and 0xff) shl 8 or (bytes[7].toInt() and 0xff)) - 44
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

if (Runtime.version().feature() < 21) {
    System.err.println("Run this with JDK 21 or newer.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-testcontainers")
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
