# The startup check

One `ApplicationRunner` with the checks of the table in `SKILL.md`, in Kotlin and in Java. `OrderRequested` is the Avro
class that the application reads from `orders-in`, and `OrderCreated` the one it writes to `orders-out`: replace them, the
topics and the group with those of the application. Tested with Spring Boot 4.2.1 and Confluent 8.4.2, and with Spring
Boot 3.5.16 and Confluent 7.9.12, against Apache Kafka 4.4.0 with ACLs and Confluent Schema Registry 8.4.2.

## Dependencies

The schema registry client comes with `kafka-avro-serializer`. Without it, add the client, from the Confluent repository:

```xml
<repositories>
  <repository>
    <id>confluent</id>
    <url>https://packages.confluent.io/maven/</url>
  </repository>
</repositories>

<dependency>
  <groupId>io.confluent</groupId>
  <artifactId>kafka-schema-registry-client</artifactId>
  <version>8.4.2</version> <!-- 7.9.12 on Spring Boot 3.5 -->
</dependency>
```

## application.yaml

```yaml
spring:
  kafka:
    consumer:
      group-id: orders-app
    properties:
      # The registry client reads only these common properties, not those under producer or consumer.
      schema.registry.url: https://schema-registry.example
      basic.auth.credentials.source: USER_INFO
      basic.auth.user.info: ${SCHEMA_REGISTRY_USER}:${SCHEMA_REGISTRY_PASSWORD}
    listener:
      auth-exception-retry-interval: 30s # a listener without a permission retries, instead of stopping for good
    producer:
      properties:
        auto.register.schemas: false # the serializer only uses a schema that is registered

app:
  topics:
    orders-in: orders-in
    orders-out: orders-out
```

Leave out the two `basic.auth` lines when the registry has no login.

## Kotlin

```kotlin
import io.confluent.kafka.schemaregistry.avro.AvroSchema
import io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient
import org.apache.avro.Schema
import org.apache.avro.SchemaCompatibility
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.DescribeClusterOptions
import org.apache.kafka.clients.admin.DescribeConsumerGroupsOptions
import org.apache.kafka.clients.admin.DescribeTopicsOptions
import org.apache.kafka.common.acl.AclOperation
import org.apache.kafka.common.errors.GroupIdNotFoundException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.kafka.autoconfigure.KafkaProperties // Spring Boot 3: org.springframework.boot.autoconfigure.kafka.KafkaProperties
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.stereotype.Component
import java.util.concurrent.ExecutionException

/** Checks what the application needs from Kafka and the schema registry, without sending or reading a record. */
@Component
class KafkaStartupCheck(
    private val kafkaAdmin: KafkaAdmin,
    private val kafkaProperties: KafkaProperties,
    @Value("\${app.topics.orders-in}") private val ordersIn: String,
    @Value("\${app.topics.orders-out}") private val ordersOut: String,
    @Value("\${spring.kafka.consumer.group-id}") private val groupId: String,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        try {
            Admin.create(kafkaAdmin.configurationProperties).use(::checkKafka)
        } catch (e: Exception) { // such as a bootstrap host that does not resolve
            log.error("Startup check FAILED: Kafka client", e)
        }
        try {
            registryClient().use(::checkSchemas)
        } catch (e: Exception) {
            log.error("Startup check FAILED: schema registry client", e)
        }
    }

    private fun checkKafka(admin: Admin) {
        val connected = check("connection to Kafka") {
            admin.describeCluster(DescribeClusterOptions().timeoutMs(10_000)).clusterId().get()
        }
        if (!connected) return
        checkTopic(admin, ordersIn, AclOperation.READ)
        checkTopic(admin, ordersOut, AclOperation.WRITE)
        checkGroup(admin, groupId)
    }

    private fun checkSchemas(registry: SchemaRegistryClient) {
        checkReadSchema(registry, ordersIn, OrderRequested.getClassSchema())
        checkWriteSchema(registry, ordersOut, OrderCreated.getClassSchema())
    }

    /** The settings of the serializers, with short timeouts and no retries: the defaults wait minutes. */
    private fun registryClient(): SchemaRegistryClient {
        val config = kafkaProperties.properties + mapOf(
            "http.connect.timeout.ms" to "5000",
            "http.read.timeout.ms" to "5000",
            "max.retries" to "0",
        )
        return CachedSchemaRegistryClient(config["schema.registry.url"], 100, config)
    }

    /** The topic exists and the login has the permission. */
    private fun checkTopic(admin: Admin, topic: String, operation: AclOperation) =
        check("$operation on topic $topic") {
            val options = DescribeTopicsOptions().includeAuthorizedOperations(true).timeoutMs(10_000)
            val description = admin.describeTopics(listOf(topic), options).topicNameValues().getValue(topic).get()
            requirePermission(description.authorizedOperations(), operation)
        }

    /** On kafka-clients 4, a group without members yet is not found: that proves DESCRIBE, READ shows with the first member. */
    private fun checkGroup(admin: Admin, group: String) =
        check("READ on consumer group $group") {
            val options = DescribeConsumerGroupsOptions().includeAuthorizedOperations(true).timeoutMs(10_000)
            try {
                val description = admin.describeConsumerGroups(listOf(group), options).describedGroups().getValue(group).get()
                requirePermission(description.authorizedOperations(), AclOperation.READ)
            } catch (e: ExecutionException) {
                if (e.cause !is GroupIdNotFoundException) throw e
                log.warn("Consumer group {} has no members yet: DESCRIBE is granted, READ is not known", group)
            }
        }

    private fun requirePermission(allowed: Set<AclOperation>?, operation: AclOperation) {
        if (allowed == null || operation !in allowed) error("missing permission $operation, has ${allowed.orEmpty().sorted()}")
    }

    /** The exact schema the application writes must be registered. */
    private fun checkWriteSchema(registry: SchemaRegistryClient, topic: String, mySchema: Schema) =
        check("write schema for $topic") {
            registry.getId("$topic-value", AvroSchema(mySchema))
        }

    /** The schema the application reads with must read every registered version. */
    private fun checkReadSchema(registry: SchemaRegistryClient, topic: String, mySchema: Schema) {
        val subject = "$topic-value"
        val versions = mutableListOf<Int>()
        if (!check("versions of $subject") { versions += registry.getAllVersions(subject) }) return
        for (version in versions) {
            check("read schema for $topic against version $version") {
                val id = registry.getSchemaMetadata(subject, version).id
                // Through the client, so that references to other subjects resolve.
                val registered = (registry.getSchemaBySubjectAndId(subject, id) as AvroSchema).rawSchema()
                val result = SchemaCompatibility.checkReaderWriterCompatibility(mySchema, registered) // reader, writer
                if (result.type != SchemaCompatibilityType.COMPATIBLE) {
                    error(result.result.incompatibilities.joinToString { "${it.location}: ${it.message}" })
                }
            }
        }
    }

    private fun check(name: String, block: () -> Unit): Boolean =
        try {
            block()
            log.info("Startup check OK: {}", name)
            true
        } catch (e: Exception) {
            log.error("Startup check FAILED: {}", name, e)
            false
        }
}
```

## Java

```java
import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import org.apache.avro.Schema;
import org.apache.avro.SchemaCompatibility;
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.apache.kafka.clients.admin.DescribeConsumerGroupsOptions;
import org.apache.kafka.clients.admin.DescribeTopicsOptions;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties; // Spring Boot 3: org.springframework.boot.autoconfigure.kafka.KafkaProperties
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/** Checks what the application needs from Kafka and the schema registry, without sending or reading a record. */
@Component
public class KafkaStartupCheck implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(KafkaStartupCheck.class);

    private final KafkaAdmin kafkaAdmin;
    private final KafkaProperties kafkaProperties;
    private final String ordersIn;
    private final String ordersOut;
    private final String groupId;

    public KafkaStartupCheck(
            KafkaAdmin kafkaAdmin,
            KafkaProperties kafkaProperties,
            @Value("${app.topics.orders-in}") String ordersIn,
            @Value("${app.topics.orders-out}") String ordersOut,
            @Value("${spring.kafka.consumer.group-id}") String groupId) {
        this.kafkaAdmin = kafkaAdmin;
        this.kafkaProperties = kafkaProperties;
        this.ordersIn = ordersIn;
        this.ordersOut = ordersOut;
        this.groupId = groupId;
    }

    @Override
    public void run(ApplicationArguments args) {
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            checkKafka(admin);
        } catch (Exception e) { // such as a bootstrap host that does not resolve
            log.error("Startup check FAILED: Kafka client", e);
        }
        try (SchemaRegistryClient registry = registryClient()) {
            checkSchemas(registry);
        } catch (Exception e) {
            log.error("Startup check FAILED: schema registry client", e);
        }
    }

    private void checkKafka(Admin admin) {
        boolean connected = check("connection to Kafka",
                () -> admin.describeCluster(new DescribeClusterOptions().timeoutMs(10_000)).clusterId().get());
        if (!connected) {
            return;
        }
        checkTopic(admin, ordersIn, AclOperation.READ);
        checkTopic(admin, ordersOut, AclOperation.WRITE);
        checkGroup(admin, groupId);
    }

    private void checkSchemas(SchemaRegistryClient registry) {
        checkReadSchema(registry, ordersIn, OrderRequested.getClassSchema());
        checkWriteSchema(registry, ordersOut, OrderCreated.getClassSchema());
    }

    /** The settings of the serializers, with short timeouts and no retries: the defaults wait minutes. */
    private SchemaRegistryClient registryClient() {
        Map<String, Object> config = new HashMap<>(kafkaProperties.getProperties());
        config.put("http.connect.timeout.ms", "5000");
        config.put("http.read.timeout.ms", "5000");
        config.put("max.retries", "0");
        return new CachedSchemaRegistryClient((String) config.get("schema.registry.url"), 100, config);
    }

    /** The topic exists and the login has the permission. */
    private void checkTopic(Admin admin, String topic, AclOperation operation) {
        check(operation + " on topic " + topic, () -> {
            var options = new DescribeTopicsOptions().includeAuthorizedOperations(true).timeoutMs(10_000);
            var description = admin.describeTopics(List.of(topic), options).topicNameValues().get(topic).get();
            requirePermission(description.authorizedOperations(), operation);
        });
    }

    /** On kafka-clients 4, a group without members yet is not found: that proves DESCRIBE, READ shows with the first member. */
    private void checkGroup(Admin admin, String group) {
        check("READ on consumer group " + group, () -> {
            var options = new DescribeConsumerGroupsOptions().includeAuthorizedOperations(true).timeoutMs(10_000);
            try {
                var description = admin.describeConsumerGroups(List.of(group), options).describedGroups().get(group).get();
                requirePermission(description.authorizedOperations(), AclOperation.READ);
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof GroupIdNotFoundException)) {
                    throw e;
                }
                log.warn("Consumer group {} has no members yet: DESCRIBE is granted, READ is not known", group);
            }
        });
    }

    private static void requirePermission(Set<AclOperation> allowed, AclOperation operation) {
        if (allowed == null || !allowed.contains(operation)) {
            throw new IllegalStateException("missing permission " + operation + ", has " + (allowed == null ? Set.of() : new TreeSet<>(allowed)));
        }
    }

    /** The exact schema the application writes must be registered. */
    private void checkWriteSchema(SchemaRegistryClient registry, String topic, Schema mySchema) {
        check("write schema for " + topic, () -> registry.getId(topic + "-value", new AvroSchema(mySchema)));
    }

    /** The schema the application reads with must read every registered version. */
    private void checkReadSchema(SchemaRegistryClient registry, String topic, Schema mySchema) {
        String subject = topic + "-value";
        List<Integer> versions = new ArrayList<>();
        if (!check("versions of " + subject, () -> versions.addAll(registry.getAllVersions(subject)))) {
            return;
        }
        for (int version : versions) {
            check("read schema for " + topic + " against version " + version, () -> {
                int id = registry.getSchemaMetadata(subject, version).getId();
                // Through the client, so that references to other subjects resolve.
                Schema registered = ((AvroSchema) registry.getSchemaBySubjectAndId(subject, id)).rawSchema();
                var result = SchemaCompatibility.checkReaderWriterCompatibility(mySchema, registered); // reader, writer
                if (result.getType() != SchemaCompatibilityType.COMPATIBLE) {
                    throw new IllegalStateException(result.getResult().getIncompatibilities().stream()
                            .map(i -> i.getLocation() + ": " + i.getMessage())
                            .collect(Collectors.joining(", ")));
                }
            });
        }
    }

    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    private boolean check(String name, Check check) {
        try {
            check.run();
            log.info("Startup check OK: {}", name);
            return true;
        } catch (Exception e) {
            log.error("Startup check FAILED: {}", name, e);
            return false;
        }
    }
}
```
