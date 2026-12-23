# Testcontainers patterns

The test of this skill runs each block that starts with `// testcontainers: 2` with Testcontainers 2.0.5 on Spring Boot
4.2 and 3.5, and with Testcontainers 1.21.4 on Spring Boot 3.5. The Kotlin blocks run with Kotlin 2.4.

**On Testcontainers 1.x,** the module classes are in `org.testcontainers.containers` and take a type parameter: import
`org.testcontainers.containers.PostgreSQLContainer`, and write `PostgreSQLContainer<?>` and `new PostgreSQLContainer<>(...)`
in Java. Kotlin needs no type argument. The artifacts are `org.testcontainers:postgresql` and `org.testcontainers:junit-jupiter`.

## Dependencies

Maven, under the Spring Boot parent, which manages the versions:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-testcontainers</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-postgresql</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
```

Without Spring Boot, import `org.testcontainers:testcontainers-bom` in `dependencyManagement`. Gradle:
`testImplementation("org.testcontainers:testcontainers-postgresql")` and the same for the others.

## Spring Boot: containers as beans

Spring starts the container once for each application context, and stops it when it closes the context. All test classes
with the same setup share the context, so they share the container. `@ServiceConnection` sets the URL, user and password,
and they take precedence over the `spring.datasource` properties.

```java
// testcontainers: 2
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:17-alpine");
    }
}

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DatabaseVersionTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void runsOnPostgres17() {
        String version = jdbc.sql("show server_version").query(String.class).single();

        assertEquals("17", version.substring(0, 2));
    }
}
```

The test checks the version of the database, so it fails when someone changes the image to another major version.

## Spring Boot: one container for many contexts

Each test class with another setup, such as other `@MockitoBean` fields, other properties or other profiles, gets its own
context. With container beans, each context starts its own containers. Static fields in an interface, imported with
`@ImportTestcontainers`, are one container for all of them:

```java
// testcontainers: 2
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;

interface PostgresContainers {

    @ServiceConnection
    PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
}

@SpringBootTest(properties = "billing.enabled=false")
@ImportTestcontainers(PostgresContainers.class)
class BillingDisabledTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void usesTheSharedDatabase() {
        assertEquals(1, jdbc.sql("select 1").query(Integer.class).single());
    }
}
```

Spring starts the container; `@Container` is not needed. Better still, keep the setup of the test classes the same, so that
they share one context, see the `spring-test-code` skill.

## Spring Boot: a service without a module

`@ServiceConnection` needs a service that Spring Boot knows. For others, such as an HTTP service of your own, register the
properties with a `DynamicPropertyRegistrar` bean (Spring Boot 3.4+). It gets the container as a parameter, so the container
has started when Spring reads the properties.

```java
// testcontainers: 2
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

@TestConfiguration(proxyBeanMethods = false)
class CatalogContainers {

    @Bean
    GenericContainer<?> catalog() {
        return new GenericContainer<>("nginx:1.29-alpine")
                .withExposedPorts(80)
                .waitingFor(Wait.forHttp("/").forStatusCode(200));
    }

    @Bean
    DynamicPropertyRegistrar catalogProperties(GenericContainer<?> catalog) {
        return registry -> registry.add("catalog.base-url", () -> "http://" + catalog.getHost() + ":" + catalog.getMappedPort(80));
    }
}

@SpringBootTest
@Import({TestcontainersConfiguration.class, CatalogContainers.class})
class CatalogClientTest {

    @Value("${catalog.base-url}")
    String catalogUrl;

    @Test
    void reachesTheCatalog() throws Exception {
        HttpResponse<Void> response = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(URI.create(catalogUrl)).build(), HttpResponse.BodyHandlers.discarding());

        assertEquals(200, response.statusCode());
    }
}
```

`waitingFor` matters for `GenericContainer`: without it, Testcontainers waits only for the port, and the first request
can come before the service answers. Before Spring Boot 3.4, use a static `@DynamicPropertySource` method and a static
`@Container` field.

## Run the application with containers

A `TestApplication` in `src/test` starts the application with the containers of the tests. Run it from the IDE, with
`./mvnw spring-boot:test-run`, or with `./gradlew bootTestRun`.

```java
// testcontainers: 2
import org.springframework.boot.SpringApplication;

public class TestApplication {

    public static void main(String[] args) {
        SpringApplication.from(Application::main).with(TestcontainersConfiguration.class).run(args);
    }
}
```

## Without Spring

The JUnit extension starts a static `@Container` field before the first test of the class, and stops it after the last.

```java
// testcontainers: 2
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Testcontainers
class CustomerStoreTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void findsStoredCustomer() throws SQLException {
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            CustomerStore store = new CustomerStore(connection);
            store.createTable();
            store.save(1, "Ada");

            assertEquals(Optional.of("Ada"), store.findName(1));
            assertEquals(Optional.empty(), store.findName(2));
        }
    }
}

class CustomerStore {
    private final Connection connection;

    CustomerStore(Connection connection) {
        this.connection = connection;
    }

    void createTable() throws SQLException {
        connection.createStatement().execute("create table if not exists customer (id int primary key, name text not null)");
    }

    void save(int id, String name) throws SQLException {
        try (var insert = connection.prepareStatement("insert into customer (id, name) values (?, ?)")) {
            insert.setInt(1, id);
            insert.setString(2, name);
            insert.executeUpdate();
        }
    }

    Optional<String> findName(int id) throws SQLException {
        try (var select = connection.prepareStatement("select name from customer where id = ?")) {
            select.setInt(1, id);
            try (ResultSet result = select.executeQuery()) {
                return result.next() ? Optional.of(result.getString(1)) : Optional.empty();
            }
        }
    }
}
```

To share one container between test classes without Spring, start it in a static initializer of a base class, without
`@Container`. It then runs until the JVM ends.

## Kotlin

A property in the `companion object` is a static field for JUnit and Spring. `@JvmStatic` is not needed.

```kotlin
// testcontainers: 2
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager

@Testcontainers
class PostgresVersionTest {

    companion object {
        @Container
        val postgres = PostgreSQLContainer("postgres:17-alpine")
    }

    @Test
    fun runsOnPostgres17() {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            val version = connection.createStatement().executeQuery("show server_version").use { it.next(); it.getString(1) }
            assertEquals("17", version.substring(0, 2))
        }
    }
}
```

```kotlin
// testcontainers: 2
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.postgresql.PostgreSQLContainer

@TestConfiguration(proxyBeanMethods = false)
class KotlinContainers {

    @Bean
    @ServiceConnection
    fun postgres() = PostgreSQLContainer("postgres:17-alpine")
}

@SpringBootTest
@Import(KotlinContainers::class)
class KotlinDatabaseTest(@Autowired val jdbc: JdbcClient) {

    @Test
    fun runsOnPostgres17() {
        val version = jdbc.sql("show server_version").query(String::class.java).single()
        assertEquals("17", version.substring(0, 2))
    }
}
```

## Data between tests

Tests that share a container share its data. Choose one:

- `@Transactional` on the test class rolls back each test, see the `junit-code` skill for where that does not work.
- `@Sql(scripts = "/clean.sql", executionPhase = AFTER_TEST_METHOD)` or a `TRUNCATE` in `@AfterEach`.
- Each test creates its own data with unique keys, and checks only that data.
