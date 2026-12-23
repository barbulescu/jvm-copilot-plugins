# Spring JDBC and Spring Data JDBC from Spring Boot 3.5 to 4.x

Spring Boot 4.0 brings Spring Framework 7.0 and Spring Data JDBC 4.0, 4.1 brings Spring Data JDBC 4.1, and 4.2 brings Spring
Framework 7.1 and Spring Data JDBC 4.2. `spring-boot-starter-jdbc` and `spring-boot-starter-data-jdbc` keep their names. The
test slices moved too: the `spring-test-upgrade` skill.

## Dependencies

| Spring Boot 3.5 | Spring Boot 4 |
|---|---|
| `org.flywaydb:flyway-core` | `spring-boot-starter-flyway`, which brings `flyway-core`. Keep the database module, such as `flyway-database-postgresql` |
| `org.liquibase:liquibase-core` | `spring-boot-starter-liquibase`, which brings `liquibase-core` |

Without the starter, the migrations do not run: see below.

## New packages

The JDBC auto-configuration is in `org.springframework.boot.jdbc.autoconfigure`, in the module `spring-boot-jdbc`. The
classes that applications use:

| Spring Boot 3.5 | Spring Boot 4 | Module |
|---|---|---|
| `org.springframework.boot.autoconfigure.jdbc.DataSourceProperties` | `org.springframework.boot.jdbc.autoconfigure.DataSourceProperties` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails` | `org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.jdbc.JdbcProperties` | `org.springframework.boot.jdbc.autoconfigure.JdbcProperties` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration` | `org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration` | `org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration` | `org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration` | `spring-boot-jdbc` |
| `org.springframework.boot.autoconfigure.data.jdbc.JdbcRepositoriesAutoConfiguration` | `org.springframework.boot.data.jdbc.autoconfigure.DataJdbcRepositoriesAutoConfiguration` | `spring-boot-data-jdbc` |
| `org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties` | `org.springframework.boot.sql.autoconfigure.init.SqlInitializationProperties` | `spring-boot-sql` |
| `org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy` | `org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy` | `spring-boot-flyway` |
| `org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer` | `org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer` | `spring-boot-flyway` |
| `org.springframework.boot.autoconfigure.liquibase.LiquibaseProperties` | `org.springframework.boot.liquibase.autoconfigure.LiquibaseProperties` | `spring-boot-liquibase` |

`DataSourceBuilder` and `DatabaseDriver` keep the package `org.springframework.boot.jdbc`, now in `spring-boot-jdbc`. Look
for the old names also in `@SpringBootApplication(exclude = ...)` and `@ImportAutoConfiguration`.

## Behaves differently

| Change | What happens | Fix | Tested on |
|---|---|---|---|
| Flyway with `flyway-core` and without `spring-boot-starter-flyway` | Spring Boot 3.5 runs the migrations. Spring Boot 4 does not, and logs nothing about it: the application starts with the schema as it was | `spring-boot-starter-flyway` | Boot 3.5, 4.2 |
| Liquibase with `liquibase-core` and without `spring-boot-starter-liquibase` | The same as Flyway: Spring Boot 4 does not run the change log | `spring-boot-starter-liquibase` | Boot 3.5, 4.2 |
| Exceptions from Spring Data JDBC | Spring Data JDBC 3.5 wraps them: `DbActionExecutionException` with `Failed to execute InsertRoot`. Spring Data JDBC 4 throws the exception of Spring directly, such as `DuplicateKeyException`. `DbActionExecutionException` still exists, so a `catch` of it compiles and never runs | Catch `DuplicateKeyException` or `DataAccessException`, without `getCause()` | Boot 3.5, 4.2 |
| `JdbcClient` in Kotlin | Spring Framework 7 marks its types with JSpecify, and Kotlin sees the rows of `list()` as nullable: `query(Author::class.java).list().map { it.name }` fails with `Only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'Author?'` | `list().filterNotNull()`, which works on both versions. `single()` and `optional()` are not nullable | Boot 3.5, 4.2 |
