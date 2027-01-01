#!/usr/bin/env kotlin
/*
 * Checks the kafka-dry-run skill. Run from the repository root with JDK 21 or newer and docker or podman:
 * kotlin tests/kafka/VerifyKafkaDryRun.main.kts
 *
 * It reads the Confluent and Spring Boot JARs: the defaults of the registry client and the properties that
 * application.yaml sets. Then it starts Apache Kafka with SASL/PLAIN logins and ACLs, and Confluent Schema Registry in the
 * network of the Kafka container, creates topics, ACLs and schemas, and builds the startup check of startup-check.md in
 * Kotlin and Java, on Spring Boot 4.2 with Confluent 8 and on Spring Boot 3.5 with Confluent 7.9. A test runs the
 * application once for each row of the table in SKILL.md, with a login, a topic, a group or a registry that is missing,
 * and the check compares the log with the skill. It also checks every link. Downloads are cached in
 * $TMPDIR/verify-kafka-dry-run, with its own local Maven repository, so ~/.m2 stays as it is.
 */
@file:DependsOn("org.apache.kafka:kafka-clients:4.4.0")

import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.DescribeClassicGroupsOptions
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.common.acl.AccessControlEntry
import org.apache.kafka.common.acl.AclBinding
import org.apache.kafka.common.acl.AclOperation
import org.apache.kafka.common.acl.AclPermissionType
import org.apache.kafka.common.errors.GroupIdNotFoundException
import org.apache.kafka.common.resource.PatternType
import org.apache.kafka.common.resource.ResourcePattern
import org.apache.kafka.common.resource.ResourceType
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.net.ServerSocket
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
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

// The Kafka client of this script logs through slf4j-simple, which stays silent.
System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "off")

val skill: Path = Path.of("plugins/kafka/skills/kafka-dry-run")
val skillFile: Path = skill.resolve("SKILL.md")
val referenceFile: Path = skill.resolve("references/startup-check.md")
val central = "https://repo1.maven.org/maven2/"
val confluentRepository = "https://packages.confluent.io/maven/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-kafka-dry-run")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skill names. For a new version, change them here and in the skill.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val confluent7 = "7.9.12"
val confluent8 = "8.4.2"
val kafkaImage = "docker.io/apache/kafka:4.4.0"
val registryImage = "docker.io/confluentinc/cp-schema-registry:8.4.2"
val kotlinVersion = "2.4.21"
val mavenVersion = "3.9.16"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions and JARs

fun versions() {
    val all = Regex("<version>([^<]+)</version>").findAll(read(download(confluentRepository, "io/confluent/kafka-schema-registry-client/maven-metadata.xml")))
        .map { it.groupValues[1] }.filter { Regex("\\d+\\.\\d+\\.\\d+").matches(it) }.toList()
    for (line in listOf(confluent7, confluent8)) {
        val newest = newest(all, line.substringBeforeLast('.') + ".")
        if (compare(newest, line) > 0) notes += "Confluent $newest is out; the skill names $line"
    }
    val newestConfluent = all.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestConfluent, confluent8) > 0) notes += "Confluent $newestConfluent is out; the skill goes up to $confluent8"

    val reference = flat(read(referenceFile))
    check("Tested with Spring Boot $boot42 and Confluent $confluent8, and with Spring Boot $boot35 and Confluent $confluent7, against Apache Kafka ${kafkaImage.substringAfterLast(':')} with ACLs and Confluent Schema Registry ${registryImage.substringAfterLast(':')}." in reference, "startup-check.md should name the tested versions")
    check("<version>$confluent8</version> <!-- $confluent7 on Spring Boot 3.5 -->" in read(referenceFile), "startup-check.md should add kafka-schema-registry-client $confluent8, and $confluent7 on Spring Boot 3.5")
    check("on Apache Kafka ${kafkaImage.substringAfterLast(':')} and Confluent Schema Registry ${registryImage.substringAfterLast(':')}." in flat(read(skillFile)), "SKILL.md should name the tested broker and registry")

    // The defaults of the registry client, and the settings the check overrides, in both Confluent versions.
    for (version in listOf(confluent7, confluent8)) {
        val jar = download(confluentRepository, "io/confluent/kafka-schema-registry-client/$version/kafka-schema-registry-client-$version.jar")
        val config = javap(listOf(jar), "-constants", "io.confluent.kafka.schemaregistry.client.SchemaRegistryClientConfig")
        for (constant in listOf(
            "HTTP_CONNECT_TIMEOUT_MS = \"http.connect.timeout.ms\"", "HTTP_READ_TIMEOUT_MS = \"http.read.timeout.ms\"", "MAX_RETRIES_CONFIG = \"max.retries\"",
            "HTTP_READ_TIMEOUT_MS_DEFAULT = 60000", "HTTP_CONNECT_TIMEOUT_MS_DEFAULT = 60000", "MAX_RETRIES_DEFAULT = 3",
        )) {
            check(constant in config, "Confluent $version SchemaRegistryClientConfig should have $constant")
        }
    }
    check("The registry client waits 60 seconds a call by default, and tries 3 more times." in flat(read(skillFile)), "SKILL.md should name the defaults of the registry client")

    // The properties of application.yaml exist in both Spring Boot versions.
    val yaml = block(read(referenceFile), "spring:", "yaml")
    val metadata = mapOf(
        boot35 to metadata(download(central, "org/springframework/boot/spring-boot-autoconfigure/$boot35/spring-boot-autoconfigure-$boot35.jar")),
        boot42 to metadata(download(central, "org/springframework/boot/spring-boot-kafka/$boot42/spring-boot-kafka-$boot42.jar")),
    )
    for (property in listOf("spring.kafka.consumer.group-id", "spring.kafka.properties", "spring.kafka.listener.auth-exception-retry-interval", "spring.kafka.producer.properties")) {
        check(property.substringAfterLast('.') + ":" in yaml, "application.yaml should set $property")
        for ((boot, json) in metadata) {
            check(Regex("\"name\":\\s*\"${Regex.escape(property)}\"").containsMatchIn(json), "$property should exist in Spring Boot $boot")
        }
    }
}

fun metadata(jar: Path): String = ZipFile(jar.toFile()).use { zip ->
    zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).use { String(it.readAllBytes()) }
}

// ---------------------------------------------------------------- Kafka and the registry

lateinit var engine: String
var kafkaContainer = ""
var registryContainer = ""
var kafkaPort = 0
var registryPort = 0

fun freePort(): Int = ServerSocket(0).use { it.localPort }

fun startServers() {
    engine = listOf("docker", "podman").firstOrNull { name -> System.getenv("PATH").split(':').any { Path.of(it, name).exists() } }
        ?: throw IllegalStateException("Neither docker nor podman is on the PATH")
    kafkaPort = freePort()
    registryPort = freePort()
    val name = "verify-kafka-dry-run-${ProcessHandle.current().pid()}"
    // Clients on the host log in on EXTERNAL; the registry, in the same network, uses INTERNAL as the super user ANONYMOUS.
    val jaas = "org.apache.kafka.common.security.plain.PlainLoginModule required user_admin=\"admin-secret\" user_app=\"app-secret\";"
    val kafka = exec(work, listOf(
        engine, "run", "--rm", "-d", "--name", name, "-p", "127.0.0.1:$kafkaPort:9092", "-p", "127.0.0.1:$registryPort:8081",
        "-e", "KAFKA_NODE_ID=1", "-e", "KAFKA_PROCESS_ROLES=broker,controller",
        "-e", "KAFKA_LISTENERS=EXTERNAL://:9092,INTERNAL://:19092,CONTROLLER://:9093",
        "-e", "KAFKA_ADVERTISED_LISTENERS=EXTERNAL://localhost:$kafkaPort,INTERNAL://localhost:19092",
        "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=EXTERNAL:SASL_PLAINTEXT,INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT",
        "-e", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER", "-e", "KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL",
        "-e", "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093",
        "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "-e", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1", "-e", "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1",
        "-e", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0",
        "-e", "KAFKA_SASL_ENABLED_MECHANISMS=PLAIN", "-e", "KAFKA_LISTENER_NAME_EXTERNAL_PLAIN_SASL_JAAS_CONFIG=$jaas",
        "-e", "KAFKA_AUTHORIZER_CLASS_NAME=org.apache.kafka.metadata.authorizer.StandardAuthorizer",
        "-e", "KAFKA_SUPER_USERS=User:admin;User:ANONYMOUS",
        kafkaImage,
    ))
    kafkaContainer = javaLines(kafka.output).lastOrNull()?.trim().orEmpty()
    if (kafka.exit != 0) throw IllegalStateException("Kafka should start: ${kafka.tail()}")
    val registry = exec(work, listOf(
        engine, "run", "--rm", "-d", "--name", "$name-registry", "--network", "container:$name",
        "-e", "SCHEMA_REGISTRY_HOST_NAME=localhost", "-e", "SCHEMA_REGISTRY_LISTENERS=http://0.0.0.0:8081",
        "-e", "SCHEMA_REGISTRY_KAFKASTORE_BOOTSTRAP_SERVERS=PLAINTEXT://localhost:19092",
        registryImage,
    ))
    registryContainer = javaLines(registry.output).lastOrNull()?.trim().orEmpty()
    if (registry.exit != 0) throw IllegalStateException("The schema registry should start: ${registry.tail()}")
    repeat(120) {
        val status = try {
            http.send(HttpRequest.newBuilder(URI.create("${registryUrl()}/subjects")).build(), HttpResponse.BodyHandlers.ofString()).statusCode()
        } catch (e: IOException) {
            -1
        }
        if (status == 200) return
        Thread.sleep(1000)
    }
    throw IllegalStateException("The schema registry did not start: ${exec(work, listOf(engine, "logs", "--tail", "20", registryContainer)).tail()}")
}

fun stopServers() {
    for (container in listOf(registryContainer, kafkaContainer).filter { it.isNotEmpty() }) exec(work, listOf(engine, "stop", container))
}

fun registryUrl() = "http://localhost:$registryPort"

fun admin(): Admin = Admin.create(mapOf<String, Any>(
    "bootstrap.servers" to "localhost:$kafkaPort",
    "security.protocol" to "SASL_PLAINTEXT",
    "sasl.mechanism" to "PLAIN",
    "sasl.jaas.config" to "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"admin\" password=\"admin-secret\";",
))

fun allow(type: ResourceType, name: String, operation: AclOperation, pattern: PatternType = PatternType.LITERAL) =
    AclBinding(ResourcePattern(type, name, pattern), AccessControlEntry("User:app", "*", operation, AclPermissionType.ALLOW))

val orderRequestedV1 = """{"type":"record","name":"OrderRequested","namespace":"shop","fields":[{"name":"id","type":"string"}]}"""
/** The schema the application reads with: version 2 of orders-in-value. */
val orderRequested = """{"type":"record","name":"OrderRequested","namespace":"shop","fields":[{"name":"id","type":"string"},{"name":"amount","type":"double","default":0.0}]}"""
/** The schema the application writes with. */
val orderCreated = """{"type":"record","name":"OrderCreated","namespace":"shop","fields":[{"name":"id","type":"string"}]}"""
val orderCreatedWithNote = """{"type":"record","name":"OrderCreated","namespace":"shop","fields":[{"name":"id","type":"string"},{"name":"note","type":["null","string"],"default":null}]}"""

fun setUp() {
    admin().use { admin ->
        var ready = false
        for (attempt in 1..60) {
            ready = runCatching { admin.describeCluster().clusterId().get(5, TimeUnit.SECONDS) }.isSuccess
            if (ready) break
            Thread.sleep(1000)
        }
        if (!ready) throw IllegalStateException("Kafka did not start")
        val topics = listOf("orders-in", "orders-out", "orders-readonly", "orders-all", "orders-hidden", "legacy-in", "priced-in", "orders-changed")
        admin.createTopics(topics.map { NewTopic(it, 1, 1.toShort()) }).all().get(30, TimeUnit.SECONDS)
        admin.createAcls(listOf(
            allow(ResourceType.TOPIC, "orders-in", AclOperation.READ),
            allow(ResourceType.TOPIC, "orders-out", AclOperation.WRITE),
            allow(ResourceType.TOPIC, "orders-readonly", AclOperation.READ),
            allow(ResourceType.TOPIC, "orders-all", AclOperation.ALL),
            allow(ResourceType.TOPIC, "orders-gone", AclOperation.READ),
            allow(ResourceType.TOPIC, "legacy-in", AclOperation.READ),
            allow(ResourceType.TOPIC, "priced-in", AclOperation.READ),
            allow(ResourceType.TOPIC, "orders-changed", AclOperation.WRITE),
            // Each project has its own group, so that each one starts with a group without members.
            allow(ResourceType.GROUP, "orders-app", AclOperation.READ, PatternType.PREFIXED),
            allow(ResourceType.GROUP, "described", AclOperation.DESCRIBE),
        )).all().get(30, TimeUnit.SECONDS)
    }
    register("orders-in-value", orderRequestedV1)
    register("orders-in-value", orderRequested)
    register("orders-out-value", orderCreated)
    register("orders-changed-value", orderCreatedWithNote)
    compatibility("legacy-in-value", "NONE")
    register("legacy-in-value", """{"type":"record","name":"OrderRequested","namespace":"shop","fields":[{"name":"id","type":"int"}]}""")
    register("legacy-in-value", orderRequestedV1)
    register("legacy-in-value", """{"type":"record","name":"Renamed","namespace":"shop","fields":[{"name":"id","type":"string"}]}""")
    register("money", """{"type":"record","name":"Money","namespace":"shop","fields":[{"name":"cents","type":"long"}]}""")
    register("priced-in-value", """{"type":"record","name":"OrderRequested","namespace":"shop","fields":[{"name":"id","type":"string"},{"name":"price","type":"shop.Money"}]}""",
        """[{"name":"shop.Money","subject":"money","version":1}]""")
}

fun jsonString(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

fun register(subject: String, schema: String, references: String = "[]") =
    registryCall("POST", "/subjects/$subject/versions", """{"schema":${jsonString(schema)},"references":$references}""")

fun compatibility(subject: String, level: String) = registryCall("PUT", "/config/$subject", """{"compatibility":"$level"}""")

fun registryCall(method: String, path: String, body: String) {
    val request = HttpRequest.newBuilder(URI.create(registryUrl() + path)).header("Content-Type", "application/vnd.schemaregistry.v1+json")
        .method(method, HttpRequest.BodyPublishers.ofString(body)).build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) throw IllegalStateException("$method $path: ${response.statusCode()} ${response.body()}")
}

// ---------------------------------------------------------------- the projects

data class Variant(val name: String, val boot: String, val confluent: String, val kotlin: Boolean) {
    val group = "orders-app-$name"
}

val variants = listOf(
    Variant("kotlin42", boot42, confluent8, true),
    Variant("java42", boot42, confluent8, false),
    Variant("kotlin35", boot35, confluent7, true),
    Variant("java35", boot35, confluent7, false),
)

fun pom(variant: Variant): String {
    val kafka = if (variant.boot.startsWith("4.")) {
        dependency("org.springframework.boot", "spring-boot-starter-kafka")
    } else {
        dependency("org.springframework.kafka", "spring-kafka") + dependency("org.springframework.boot", "spring-boot-starter")
    }
    val dependencies = kafka +
        dependency("io.confluent", "kafka-schema-registry-client", version = variant.confluent) +
        dependency("io.confluent", "kafka-avro-serializer", "test", variant.confluent) +
        dependency("org.springframework.boot", "spring-boot-starter-test", "test") +
        dependency("org.jetbrains.kotlin", "kotlin-stdlib") + dependency("org.jetbrains.kotlin", "kotlin-reflect")
    return $$"""
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>@BOOT@</version><relativePath/></parent>
          <groupId>probe</groupId><artifactId>@NAME@</artifactId><version>1.0</version>
          <properties><java.version>21</java.version><kotlin.version>@KOTLIN@</kotlin.version></properties>
          <repositories><repository><id>confluent</id><url>https://packages.confluent.io/maven/</url></repository></repositories>
          <dependencies>
            @DEPENDENCIES@
          </dependencies>
          <build>
            <sourceDirectory>src/main/@LANGUAGE@</sourceDirectory>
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
        </project>
    """.trimIndent().plus("\n")
        .replace("@BOOT@", variant.boot).replace("@NAME@", variant.name).replace("@KOTLIN@", kotlinVersion)
        .replace("@DEPENDENCIES@", dependencies).replace("@LANGUAGE@", if (variant.kotlin) "kotlin" else "java")
}

fun dependency(group: String, artifact: String, scope: String = "compile", version: String? = null) =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${version?.let { "<version>$it</version>" }.orEmpty()}<scope>$scope</scope></dependency>\n"

/** The Avro classes of the examples: generated classes have a static getClassSchema(). */
fun schemaClasses(variant: Variant): Map<String, String> =
    if (variant.kotlin) {
        mapOf("src/main/kotlin/probe/Schemas.kt" to """
            package probe

            import org.apache.avro.Schema

            class OrderRequested {
                companion object {
                    @JvmStatic fun getClassSchema(): Schema = Schema.Parser().parse(${jsonString(orderRequested)})
                }
            }

            class OrderCreated {
                companion object {
                    @JvmStatic fun getClassSchema(): Schema = Schema.Parser().parse(${jsonString(orderCreated)})
                }
            }
        """.trimIndent() + "\n")
    } else {
        listOf("OrderRequested" to orderRequested, "OrderCreated" to orderCreated).associate { (name, schema) ->
            "src/main/java/probe/$name.java" to """
                package probe;

                import org.apache.avro.Schema;

                public class $name {
                    public static Schema getClassSchema() {
                        return new Schema.Parser().parse(${jsonString(schema)});
                    }
                }
            """.trimIndent() + "\n"
        }
    }

/** The check of startup-check.md, in the package probe, with the KafkaProperties of Spring Boot 3 where it needs them. */
fun startupCheck(variant: Variant): Pair<String, String> {
    val language = if (variant.kotlin) "kotlin" else "java"
    var source = block(read(referenceFile), "import io.confluent", language)
    val boot4 = "org.springframework.boot.kafka.autoconfigure.KafkaProperties"
    val boot3 = "org.springframework.boot.autoconfigure.kafka.KafkaProperties"
    check("import $boot4${if (variant.kotlin) "" else ";"} // Spring Boot 3: $boot3" in source, "The $language example should name the KafkaProperties of Spring Boot 4 and 3")
    if (variant.boot.startsWith("3.")) source = source.replace("import $boot4", "import $boot3")
    val file = "src/main/$language/probe/KafkaStartupCheck.${if (variant.kotlin) "kt" else "java"}"
    return file to (if (variant.kotlin) "package probe\n\n" else "package probe;\n\n") + source
}

/** Runs the application once for each scenario, and writes what the log says to target/observations.txt. */
val harness = $$"""
    package probe

    import com.sun.net.httpserver.HttpServer
    import io.confluent.kafka.serializers.KafkaAvroSerializer
    import org.apache.avro.Schema
    import org.apache.avro.generic.GenericData
    import org.apache.kafka.clients.admin.Admin
    import org.apache.kafka.clients.consumer.KafkaConsumer
    import org.apache.kafka.common.serialization.StringDeserializer
    import org.junit.jupiter.api.Test
    import org.junit.jupiter.api.extension.ExtendWith
    import org.springframework.boot.WebApplicationType
    import org.springframework.boot.autoconfigure.SpringBootApplication
    import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
    import org.springframework.boot.builder.SpringApplicationBuilder
    import org.springframework.boot.test.system.CapturedOutput
    import org.springframework.boot.test.system.OutputCaptureExtension
    import org.springframework.context.ConfigurableApplicationContext
    import org.springframework.kafka.annotation.KafkaListener
    import org.springframework.kafka.config.KafkaListenerEndpointRegistry
    import org.springframework.stereotype.Component
    import java.io.File
    import java.net.InetSocketAddress
    import java.net.ServerSocket
    import java.net.URI
    import java.net.http.HttpClient
    import java.net.http.HttpRequest
    import java.net.http.HttpResponse
    import java.time.Duration
    import java.util.Base64

    @SpringBootApplication
    class ProbeApp

    /** A listener with an id, for the scenarios that set probe.listener. */
    @Component
    @ConditionalOnProperty("probe.listener")
    class Listener {
        @KafkaListener(id = "probe", topics = ["\${app.topics.orders-in}"])
        fun listen(value: String) {
        }
    }

    @ExtendWith(OutputCaptureExtension::class)
    class ProbeTest {
        val kafka = "localhost:@KAFKA_PORT@"
        val registry = "http://localhost:@REGISTRY_PORT@"
        val group = "@GROUP@"
        val login = "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"app\" password=\"app-secret\";"
        val base = listOf(
            "spring.kafka.bootstrap-servers=$kafka",
            "spring.kafka.properties.security.protocol=SASL_PLAINTEXT",
            "spring.kafka.properties.sasl.mechanism=PLAIN",
            "spring.kafka.properties.sasl.jaas.config=$login",
            "spring.kafka.properties.schema.registry.url=$registry",
            "spring.kafka.properties.basic.auth.user.info=app:app-secret",
            "spring.kafka.consumer.group-id=$group",
            "app.topics.orders-in=orders-in",
            "app.topics.orders-out=orders-out",
            "logging.level.org.apache.kafka=WARN",
            "logging.pattern.console=%-5level %logger{0} %msg | %ex{short}%n",
        )
        val observations = mutableListOf<String>()
        lateinit var output: CapturedOutput

        fun observe(name: String, value: Any?) {
            observations += "$name=$value"
        }

        /** One argument for each property: a scenario replaces a property of base, as the same argument twice would join both values. */
        fun arguments(properties: Array<out String>): List<String> =
            (base + properties).associate { it.substringBefore('=') to it.substringAfter('=') }.map { (key, value) -> "--$key=$value" }

        /** Starts the application with these properties as arguments, which win over application.yaml. */
        fun run(name: String, vararg properties: String, during: (ConfigurableApplicationContext) -> Unit = {}) {
            val before = output.all.length
            val start = System.nanoTime()
            try {
                SpringApplicationBuilder(ProbeApp::class.java).web(WebApplicationType.NONE)
                    .run(*arguments(properties).toTypedArray()).use(during)
            } catch (e: Exception) {
                observe("$name-startup", e)
            }
            observe("$name-ms", (System.nanoTime() - start) / 1_000_000)
            output.all.substring(before).lines()
                .filter { "KafkaStartupCheck " in it || "KafkaMessageListenerContainer " in it }
                .forEach { observe(name, it.take(400)) }
        }

        @Test
        fun scenarios(output: CapturedOutput) {
            this.output = output
            try {
                all()
            } finally {
                File("target/observations.txt").writeText(observations.joinToString("\n", postfix = "\n"))
            }
        }

        fun all() {
            run("good")
            run("readonly", "app.topics.orders-out=orders-readonly")
            run("all", "app.topics.orders-in=orders-all", "app.topics.orders-out=orders-all")
            run("hidden", "app.topics.orders-in=orders-hidden")
            run("gone", "app.topics.orders-in=orders-gone")
            run("legacy", "app.topics.orders-in=legacy-in")
            run("changed", "app.topics.orders-out=orders-changed")
            run("described", "spring.kafka.consumer.group-id=described")
            run("nogroup", "spring.kafka.consumer.group-id=other")
            KafkaConsumer<String, String>(mapOf<String, Any>(
                "bootstrap.servers" to kafka, "security.protocol" to "SASL_PLAINTEXT", "sasl.mechanism" to "PLAIN", "sasl.jaas.config" to login,
                "group.id" to group, "key.deserializer" to StringDeserializer::class.java, "value.deserializer" to StringDeserializer::class.java,
            )).use { consumer ->
                consumer.subscribe(listOf("orders-in"))
                repeat(40) { if (consumer.assignment().isEmpty()) consumer.poll(Duration.ofMillis(500)) }
                observe("member-assignment", consumer.assignment())
                run("member")
            }
            run("password", "spring.kafka.properties.sasl.jaas.config=" + login.replace("app-secret", "wrong"))
            run("down", "spring.kafka.bootstrap-servers=localhost:1", "spring.kafka.properties.schema.registry.url=http://localhost:1")
            run("nohost", "spring.kafka.bootstrap-servers=kafka.invalid:9092")
            observe("admin-create-nohost", runCatching { Admin.create(mapOf<String, Any>("bootstrap.servers" to "kafka.invalid:9092")).close() }.exceptionOrNull()?.javaClass?.name)
            run("priced", "app.topics.orders-in=priced-in")
            // Without the client, the text of a schema with a reference does not parse.
            val priced = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("$registry/subjects/priced-in-value/versions/1/schema")).build(), HttpResponse.BodyHandlers.ofString()).body()
            observe("parser-priced", runCatching { Schema.Parser().parse(priced) }.exceptionOrNull()?.message)
            // A registry that accepts connections and never answers.
            ServerSocket(0).use { hole ->
                Thread { runCatching { while (true) hole.accept() } }.apply { isDaemon = true }.start()
                run("silent", "spring.kafka.properties.schema.registry.url=http://localhost:${hole.localPort}")
            }
            loginScenarios()
            // A listener of a group without an ACL: without application.yaml it has no retry interval.
            run("listener-stops", "probe.listener=true", "spring.config.location=optional:classpath:/none.yaml") { context ->
                Thread.sleep(6000)
                observe("listener-stops-running", context.getBean(KafkaListenerEndpointRegistry::class.java).getListenerContainer("probe")!!.isRunning)
            }
            run("listener-retries", "probe.listener=true") { context ->
                Thread.sleep(6000)
                observe("listener-retries-running", context.getBean(KafkaListenerEndpointRegistry::class.java).getListenerContainer("probe")!!.isRunning)
            }
            // The serializer with auto.register.schemas=false.
            val serializer = KafkaAvroSerializer()
            serializer.configure(mapOf("schema.registry.url" to registry, "auto.register.schemas" to false), false)
            val record = GenericData.Record(OrderCreated.getClassSchema()).apply { put("id", "1") }
            observe("serialize-registered", runCatching { serializer.serialize("orders-out", record) }.exceptionOrNull())
            observe("serialize-unregistered", runCatching { serializer.serialize("orders-readonly", record) }.exceptionOrNull()?.javaClass?.name)
        }

        /** The registry behind a proxy that asks for a basic login. */
        fun loginScenarios() {
            val client = HttpClient.newHttpClient()
            val proxy = HttpServer.create(InetSocketAddress("localhost", 0), 0)
            val expected = "Basic " + Base64.getEncoder().encodeToString("app:app-secret".toByteArray())
            proxy.createContext("/") { exchange ->
                val (status, body) = if (exchange.requestHeaders.getFirst("Authorization") != expected) {
                    401 to "{\"error_code\":401,\"message\":\"Unauthorized\"}".toByteArray()
                } else {
                    val request = HttpRequest.newBuilder(URI.create(registry + exchange.requestURI))
                        .method(exchange.requestMethod, HttpRequest.BodyPublishers.ofByteArray(exchange.requestBody.readAllBytes()))
                        .header("Content-Type", exchange.requestHeaders.getFirst("Content-Type") ?: "application/json").build()
                    val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                    response.statusCode() to response.body()
                }
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            proxy.start()
            try {
                val url = "spring.kafka.properties.schema.registry.url=http://localhost:${proxy.address.port}"
                run("login-common", url)
                run("login-producer", url, "spring.kafka.properties.basic.auth.credentials.source=URL",
                    "spring.kafka.producer.properties.basic.auth.credentials.source=USER_INFO", "spring.kafka.producer.properties.basic.auth.user.info=app:app-secret")
            } finally {
                proxy.stop(0)
            }
        }
    }
""".trimIndent() + "\n"

fun project(variant: Variant): Path {
    val dir = work.resolve(variant.name)
    val files = schemaClasses(variant) + startupCheck(variant) + mapOf(
        "pom.xml" to pom(variant),
        "src/main/resources/application.yaml" to block(read(referenceFile), "spring:", "yaml"),
        "src/test/kotlin/probe/ProbeTest.kt" to harness.replace("@KAFKA_PORT@", "$kafkaPort").replace("@REGISTRY_PORT@", "$registryPort").replace("@GROUP@", variant.group),
    )
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun probes() {
    for (variant in variants) {
        val dir = project(variant)
        val result = exec(dir, mvn("test"))
        val file = dir.resolve("target/observations.txt")
        if (!passed(report(dir, "ProbeTest", "probe")) || !file.exists()) {
            check(false, "The probe ${variant.name} should run:\n${report(dir, "ProbeTest", "probe").ifEmpty { result.tail() }.take(3000)}")
            continue
        }
        val observed = javaLines(read(file)).map { it.substringBefore('=') to it.substringAfter('=') }.groupBy({ it.first }, { it.second })
        expectations(variant, observed)
    }
}

fun expectations(variant: Variant, observed: Map<String, List<String>>) {
    val v = variant.name
    fun lines(scenario: String) = observed[scenario].orEmpty()
    fun has(scenario: String, vararg parts: String) =
        check(lines(scenario).any { line -> parts.all { it in line } }, "$v, $scenario: the log should have a line with ${parts.toList()}, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun hasNot(scenario: String, part: String) =
        check(lines(scenario).none { part in it }, "$v, $scenario: the log should have no $part, has:\n  ${lines(scenario).joinToString("\n  ")}")
    fun ms(scenario: String) = observed["$scenario-ms"]?.firstOrNull()?.toLong() ?: -1

    // The application starts in every scenario.
    check(observed.keys.none { it.endsWith("-startup") }, "$v: the application should start in every scenario: ${observed.filterKeys { it.endsWith("-startup") }}")

    for (ok in listOf("connection to Kafka", "READ on topic orders-in", "WRITE on topic orders-out", "READ on consumer group ${variant.group}",
        "versions of orders-in-value", "read schema for orders-in against version 1", "read schema for orders-in against version 2", "write schema for orders-out")) {
        has("good", "Startup check OK: $ok")
    }
    // kafka-clients 4 reports a group without members as not found; 3.9 shows its permissions.
    val clients4 = variant.boot.startsWith("4.")
    if (clients4) has("good", "WARN", "Consumer group ${variant.group} has no members yet") else hasNot("good", "no members yet")
    hasNot("good", "FAILED")

    has("readonly", "FAILED: WRITE on topic orders-readonly", "missing permission WRITE, has [READ, DESCRIBE]")
    has("readonly", "FAILED: write schema for orders-readonly", "40401")
    has("all", "OK: READ on topic orders-all")
    has("all", "OK: WRITE on topic orders-all")
    has("hidden", "FAILED: READ on topic orders-hidden", "TopicAuthorizationException")
    has("gone", "FAILED: READ on topic orders-gone", "UnknownTopicOrPartitionException")
    has("legacy", "FAILED: read schema for legacy-in against version 1", "reader type: STRING not compatible with writer type: INT")
    has("legacy", "OK: read schema for legacy-in against version 2")
    has("legacy", "FAILED: read schema for legacy-in against version 3", "/name: expected: shop.Renamed")
    has("changed", "FAILED: write schema for orders-changed", "40403", "Schema not found")
    if (clients4) has("described", "Consumer group described has no members yet") else has("described", "FAILED: READ on consumer group described", "missing permission READ, has [DESCRIBE]")
    has("nogroup", "FAILED: READ on consumer group other", "GroupAuthorizationException")
    check(observed["member-assignment"]?.firstOrNull() == "[orders-in-0]", "$v: the member should get orders-in-0, got ${observed["member-assignment"]}")
    has("member", "OK: READ on consumer group ${variant.group}")
    hasNot("member", "no members yet")
    has("password", "FAILED: connection to Kafka", "SaslAuthenticationException")
    hasNot("password", "on topic")
    has("down", "FAILED: connection to Kafka", "TimeoutException")
    has("down", "FAILED: versions of orders-in-value", "ConnectException")
    check(ms("down") in 10_000..17_000, "$v: a Kafka that does not answer should hold the startup about 10 s, took ${ms("down")} ms")
    has("nohost", "FAILED: Kafka client", "KafkaException")
    check(observed["admin-create-nohost"]?.firstOrNull() == "org.apache.kafka.common.KafkaException", "$v: Admin.create should throw for a host that does not resolve: ${observed["admin-create-nohost"]}")
    has("priced", "OK: read schema for priced-in against version 1")
    check(observed["parser-priced"]?.firstOrNull()?.contains("Money") == true, "$v: Schema.Parser should fail on the reference to Money: ${observed["parser-priced"]}")
    has("silent", "FAILED: versions of orders-in-value", "SocketTimeoutException")
    has("silent", "FAILED: write schema for orders-out", "SocketTimeoutException")
    check(ms("silent") in 10_000..17_000, "$v: a registry that does not answer should hold the startup about 10 s, took ${ms("silent")} ms")
    hasNot("login-common", "FAILED")
    has("login-common", "OK: write schema for orders-out")
    has("login-producer", "FAILED: versions of orders-in-value", "401")
    // The listener reads with its id as the group, not with spring.kafka.consumer.group-id.
    has("listener-stops", "Authentication/Authorization Exception and no authExceptionRetryInterval set", "Not authorized to access group: probe")
    check(observed["listener-stops-running"]?.firstOrNull() == "false", "$v: without a retry interval, the listener should stop: ${observed["listener-stops-running"]}")
    has("listener-retries", "Authentication/Authorization Exception, retrying in 30000 ms")
    check(observed["listener-retries-running"]?.firstOrNull() == "true", "$v: with the retry interval of application.yaml, the listener should keep running: ${observed["listener-retries-running"]}")
    check(observed["serialize-registered"]?.firstOrNull() == "null", "$v: the serializer should send with the registered schema: ${observed["serialize-registered"]}")
    check(observed["serialize-unregistered"]?.firstOrNull() == "org.apache.kafka.common.errors.SerializationException", "$v: with auto.register.schemas=false, the serializer should fail without a registered schema: ${observed["serialize-unregistered"]}")
}

/** kafka-clients 4 reports a group without members as not found, also through the DescribeGroups API of classic groups. */
fun classicGroups() {
    val app = Admin.create(mapOf<String, Any>(
        "bootstrap.servers" to "localhost:$kafkaPort", "security.protocol" to "SASL_PLAINTEXT", "sasl.mechanism" to "PLAIN",
        "sasl.jaas.config" to "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"app\" password=\"app-secret\";",
    ))
    app.use {
        val options = DescribeClassicGroupsOptions().includeAuthorizedOperations(true)
        val error = runCatching { it.describeClassicGroups(listOf("described"), options).describedGroups().getValue("described").get(30, TimeUnit.SECONDS) }.exceptionOrNull()
        check(error?.cause is GroupIdNotFoundException, "describeClassicGroups of kafka-clients 4 should not find a group without members: $error")
    }
}

// ---------------------------------------------------------------- the texts of the skill

fun texts() {
    val text = flat(read(skillFile))
    for (part in listOf(
        "`missing permission WRITE, has [READ, DESCRIBE]`", "`missing permission READ, has [DESCRIBE]`", "kafka-clients 4 reports it as not found, even with `describeClassicGroups`", "`reader type: STRING not compatible with writer type: INT`", "`/name: expected: shop.Renamed`",
        "`40403 Schema not found`", "`40401 Subject not found`", "`UnknownTopicOrPartitionException` when the login has an ACL on the topic, `TopicAuthorizationException` when it has none",
        "`TimeoutException` after 10 s; `SaslAuthenticationException`", "`ConnectException`, `SocketTimeoutException`, `401`",
        "Under `spring.kafka.producer.properties` only, the check gets a `401`.", "Even `Admin.create` throws, when a bootstrap host does not resolve.",
        "the container logs one error and stops, and the application runs on without reading.",
        "**A `@KafkaListener` with an `id` reads with the id as its group:**",
    )) {
        check(part in text, "SKILL.md should say $part")
    }
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(skill).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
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

fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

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

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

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

fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(central, path)
    val expected = read(download(central, "$path.sha512")).trim().split(Regex("\\s+"))[0]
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
    if (Files.exists(home)) home.toFile().deleteRecursively()
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(repositoryUrl: String, path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(repositoryUrl + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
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
work = Files.createTempDirectory("verify-kafka-dry-run")
versions()
texts()
try {
    startServers()
    setUp()
    probes()
    classicGroups()
} finally {
    stopServers()
}
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
