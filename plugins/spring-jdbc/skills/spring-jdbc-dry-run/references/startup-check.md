# The startup check

One `ApplicationRunner` with the checks of the table in `SKILL.md`, in Kotlin and in Java. The application stores
orders with a Spring Data JDBC repository and writes an audit log with `JdbcClient`. Replace the statements with the
SQL of the application. It finds the statements of the Spring Data JDBC repositories itself. Without Spring Data JDBC,
delete `repositoryStatements`, the `RelationalMappingContext` and the `Dialect`. Tested with Spring Boot 4.2.1 and
3.5.16, against PostgreSQL 19 and 15.

## Dependencies

No new one: the check uses the `DataSource`, and Spring Data JDBC when the application has it
(`spring-boot-starter-data-jdbc`, or `spring-boot-starter-jdbc` without repositories), and the PostgreSQL driver.

## application.yaml

`loginTimeout` bounds the first connection, which Hikari's `connection-timeout` does not. `spring.data.jdbc.dialect`
lets the application start when the database does not answer, so that the check can report it.

```yaml
spring:
  datasource:
    url: jdbc:postgresql://db.example:5432/shop
    username: orders_app
    password: ${DB_PASSWORD}
    hikari:
      connection-timeout: 5000
      data-source-properties:
        loginTimeout: 5
  data:
    jdbc:
      dialect: postgresql
```

## Kotlin

```kotlin
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.ApplicationContext
import org.springframework.data.relational.core.dialect.Dialect
import org.springframework.data.relational.core.mapping.RelationalMappingContext
import org.springframework.data.repository.support.Repositories
import org.springframework.jdbc.core.namedparam.NamedParameterUtils
import org.springframework.stereotype.Component
import java.sql.Connection
import java.sql.Types
import javax.sql.DataSource

/**
 * Checks at startup that the database user can run the statements of the application, and writes nothing: EXPLAIN
 * checks the tables, the columns and the privileges of a statement without running it, in a read-only transaction.
 */
@Component
class DatabaseStartupCheck(
    private val dataSource: DataSource,
    private val context: ApplicationContext,
    private val mapping: RelationalMappingContext,
    private val dialect: Dialect,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The SQL that the application runs itself, with JdbcClient or JdbcTemplate. */
    private val statements = mapOf(
        "insert audit entry" to "insert into audit_log (message) values (:message)",
        "count orders of a customer" to "select count(*) from orders where customer = :customer",
    )

    override fun run(args: ApplicationArguments) {
        if (!check("connection", readOnly = false) { it.single("select 'as ' || current_user || ' on ' || current_database()") }) return
        val all = statements + repositoryStatements()
        if (all.values.any { !it.trimStart().startsWith("select", ignoreCase = true) }) {
            check("writable", readOnly = false) { connection ->
                if (connection.single("show transaction_read_only") != "off") error("transaction_read_only is on")
                ""
            }
        }
        for ((name, sql) in all) check(name) { it.explain(sql) }
        for ((table, columns) in all.values.mapNotNull(::inserted).toMap()) {
            val shown = table.replace("\"", "")
            check("sequences of $shown") { connection ->
                val denied = connection.list(
                    "select s from (select pg_get_serial_sequence(attrelid::regclass::text, attname) s from pg_attribute " +
                        "where attrelid = ?::regclass and attnum > 0 and not attisdropped and attidentity = '') x " +
                        "where s is not null and not has_sequence_privilege(s, 'USAGE')",
                    table,
                )
                if (denied.isNotEmpty()) error("no USAGE on $denied")
                ""
            }
            check("required columns of $shown") { connection ->
                val required = connection.list(
                    "select attname from pg_attribute where attrelid = ?::regclass and attnum > 0 and not attisdropped " +
                        "and attnotnull and not atthasdef and attidentity = '' and attgenerated = ''",
                    table,
                )
                val missing = required - columns
                if (missing.isNotEmpty()) error("the insert leaves out $missing, which have no default")
                ""
            }
        }
    }

    /** The statements of the Spring Data JDBC repositories, as they write them. */
    private fun repositoryStatements(): Map<String, String> {
        val repositories = Repositories(context)
        val names = dialect.identifierProcessing
        return repositories.flatMap { type ->
            val entity = mapping.getRequiredPersistentEntity(type)
            val crud = repositories.getRequiredRepositoryInformation(type).crudMethods
            val table = entity.tableName.toSql(names)
            val id = entity.idColumn.toSql(names)
            val columns = entity.filter { !it.isEntity && !it.isEmbedded }.map { it.columnName.toSql(names) }
            val values = columns - id
            val name = type.simpleName
            buildList {
                add("select $name" to "select ${columns.joinToString()} from $table where $id = ?")
                if (crud.hasSaveMethod()) {
                    add("insert $name" to "insert into $table (${values.joinToString()}) values (${values.joinToString { "?" }})")
                    add("update $name" to "update $table set ${values.joinToString { "$it = ?" }} where $id = ?")
                }
                if (crud.hasDelete()) add("delete $name" to "delete from $table where $id = ?")
            }
        }.toMap()
    }

    /** The table and the columns of an insert with a column list. */
    private fun inserted(sql: String): Pair<String, Set<String>>? =
        Regex("""^\s*insert\s+into\s+([\w."]+)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE).find(sql)?.let { match ->
            match.groupValues[1] to match.groupValues[2].split(',').map { it.trim().removeSurrounding("\"") }.toSet()
        }

    /** EXPLAIN plans the statement and checks its privileges, but runs nothing. */
    private fun Connection.explain(sql: String): String =
        prepareStatement("explain " + NamedParameterUtils.parseSqlStatementIntoString(sql)).use { statement ->
            for (index in 1..statement.parameterMetaData.parameterCount) statement.setNull(index, Types.NULL)
            statement.executeQuery().close()
            ""
        }

    private fun Connection.single(sql: String): String = list(sql).first()

    private fun Connection.list(sql: String, vararg parameters: String): List<String> =
        prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    /** Runs one check in its own transaction, rolls it back, and logs the result; never throws. */
    private fun check(name: String, readOnly: Boolean = true, work: (Connection) -> String): Boolean =
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    connection.createStatement().use { statement ->
                        if (readOnly) statement.execute("set transaction read only")
                        statement.execute("set local lock_timeout = '2s'")
                        statement.execute("set local statement_timeout = '5s'")
                    }
                    log.info("Startup check OK: {}", "$name ${work(connection)}".trim())
                } finally {
                    connection.rollback()
                    connection.autoCommit = true
                }
            }
            true
        } catch (e: Exception) {
            log.warn("Startup check FAILED: {}: {}", name, e.message?.lineSequence()?.first())
            false
        }
}
```

## Java

```java
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.data.relational.core.dialect.Dialect;
import org.springframework.data.relational.core.mapping.RelationalMappingContext;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.sql.IdentifierProcessing;
import org.springframework.data.repository.core.CrudMethods;
import org.springframework.data.repository.support.Repositories;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;
import org.springframework.stereotype.Component;

/**
 * Checks at startup that the database user can run the statements of the application, and writes nothing: EXPLAIN
 * checks the tables, the columns and the privileges of a statement without running it, in a read-only transaction.
 */
@Component
public class DatabaseStartupCheck implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DatabaseStartupCheck.class);
    private static final Pattern INSERT = Pattern.compile("^\\s*insert\\s+into\\s+([\\w.\"]+)\\s*\\(([^)]*)\\)", Pattern.CASE_INSENSITIVE);

    /** The SQL that the application runs itself, with JdbcClient or JdbcTemplate. */
    private static final List<Sql> STATEMENTS = List.of(
        new Sql("insert audit entry", "insert into audit_log (message) values (:message)"),
        new Sql("count orders of a customer", "select count(*) from orders where customer = :customer"));

    private final DataSource dataSource;
    private final ApplicationContext context;
    private final RelationalMappingContext mapping;
    private final Dialect dialect;

    public DatabaseStartupCheck(DataSource dataSource, ApplicationContext context, RelationalMappingContext mapping, Dialect dialect) {
        this.dataSource = dataSource;
        this.context = context;
        this.mapping = mapping;
        this.dialect = dialect;
    }

    private record Sql(String name, String sql) {
    }

    private interface Work {
        String run(Connection connection) throws SQLException;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!check("connection", false, connection -> single(connection, "select 'as ' || current_user || ' on ' || current_database()"))) {
            return;
        }
        List<Sql> all = new ArrayList<>(STATEMENTS);
        all.addAll(repositoryStatements());
        if (all.stream().anyMatch(statement -> !statement.sql().stripLeading().toLowerCase().startsWith("select"))) {
            check("writable", false, connection -> {
                if (!single(connection, "show transaction_read_only").equals("off")) {
                    throw new IllegalStateException("transaction_read_only is on");
                }
                return "";
            });
        }
        for (Sql statement : all) {
            check(statement.name(), true, connection -> explain(connection, statement.sql()));
        }
        Map<String, Set<String>> inserts = new LinkedHashMap<>();
        for (Sql statement : all) {
            Matcher match = INSERT.matcher(statement.sql());
            if (match.find()) {
                inserts.put(match.group(1), Arrays.stream(match.group(2).split(","))
                    .map(column -> column.strip().replace("\"", "")).collect(Collectors.toSet()));
            }
        }
        inserts.forEach((table, columns) -> {
            String shown = table.replace("\"", "");
            check("sequences of " + shown, true, connection -> {
                List<String> denied = list(connection,
                    "select s from (select pg_get_serial_sequence(attrelid::regclass::text, attname) s from pg_attribute "
                        + "where attrelid = ?::regclass and attnum > 0 and not attisdropped and attidentity = '') x "
                        + "where s is not null and not has_sequence_privilege(s, 'USAGE')", table);
                if (!denied.isEmpty()) {
                    throw new IllegalStateException("no USAGE on " + denied);
                }
                return "";
            });
            check("required columns of " + shown, true, connection -> {
                Set<String> missing = new TreeSet<>(list(connection,
                    "select attname from pg_attribute where attrelid = ?::regclass and attnum > 0 and not attisdropped "
                        + "and attnotnull and not atthasdef and attidentity = '' and attgenerated = ''", table));
                missing.removeAll(columns);
                if (!missing.isEmpty()) {
                    throw new IllegalStateException("the insert leaves out " + missing + ", which have no default");
                }
                return "";
            });
        });
    }

    /** The statements of the Spring Data JDBC repositories, as they write them. */
    private List<Sql> repositoryStatements() {
        Repositories repositories = new Repositories(context);
        IdentifierProcessing names = dialect.getIdentifierProcessing();
        List<Sql> statements = new ArrayList<>();
        for (Class<?> type : repositories) {
            RelationalPersistentEntity<?> entity = mapping.getRequiredPersistentEntity(type);
            CrudMethods crud = repositories.getRequiredRepositoryInformation(type).getCrudMethods();
            String table = entity.getTableName().toSql(names);
            String id = entity.getIdColumn().toSql(names);
            List<String> columns = new ArrayList<>();
            for (RelationalPersistentProperty property : entity) {
                if (!property.isEntity() && !property.isEmbedded()) {
                    columns.add(property.getColumnName().toSql(names));
                }
            }
            List<String> values = columns.stream().filter(column -> !column.equals(id)).toList();
            String name = type.getSimpleName();
            statements.add(new Sql("select " + name, "select " + String.join(", ", columns) + " from " + table + " where " + id + " = ?"));
            if (crud.hasSaveMethod()) {
                statements.add(new Sql("insert " + name, "insert into " + table + " (" + String.join(", ", values) + ") values ("
                    + values.stream().map(column -> "?").collect(Collectors.joining(", ")) + ")"));
                statements.add(new Sql("update " + name, "update " + table + " set "
                    + values.stream().map(column -> column + " = ?").collect(Collectors.joining(", ")) + " where " + id + " = ?"));
            }
            if (crud.hasDelete()) {
                statements.add(new Sql("delete " + name, "delete from " + table + " where " + id + " = ?"));
            }
        }
        return statements;
    }

    /** EXPLAIN plans the statement and checks its privileges, but runs nothing. */
    private static String explain(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("explain " + NamedParameterUtils.parseSqlStatementIntoString(sql))) {
            for (int index = 1; index <= statement.getParameterMetaData().getParameterCount(); index++) {
                statement.setNull(index, Types.NULL);
            }
            statement.executeQuery().close();
            return "";
        }
    }

    private static String single(Connection connection, String sql) throws SQLException {
        return list(connection, sql).get(0);
    }

    private static List<String> list(Connection connection, String sql, String... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setString(index + 1, parameters[index]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                List<String> values = new ArrayList<>();
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
                return values;
            }
        }
    }

    /** Runs one check in its own transaction, rolls it back, and logs the result; never throws. */
    private boolean check(String name, boolean readOnly, Work work) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    if (readOnly) {
                        statement.execute("set transaction read only");
                    }
                    statement.execute("set local lock_timeout = '2s'");
                    statement.execute("set local statement_timeout = '5s'");
                }
                log.info("Startup check OK: {}", (name + " " + work.run(connection)).strip());
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
            return true;
        } catch (Exception e) {
            String message = String.valueOf(e.getMessage());
            log.warn("Startup check FAILED: {}: {}", name, message.lines().findFirst().orElse(message));
            return false;
        }
    }
}
```
