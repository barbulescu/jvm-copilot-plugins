---
name: spring-jdbc-dry-run
description: Check at startup, without writing a row, that a Spring application in Java or Kotlin can run its SQL on PostgreSQL (Spring Boot 3.5 to 4.2) - the login, a writable server, tables, columns and privileges of each JdbcClient statement and Spring Data JDBC repository through EXPLAIN, the sequences, and NOT NULL columns an insert leaves out. Use when a deployment should show a missing grant, a renamed column or a read-only user at once, not at the first write. For data access code, use spring-jdbc-code.
---

# Database dry run

**A rolled-back insert is no dry run:** it uses up a value of the sequence, and a deferred foreign key is checked only at
the commit, so the rollback passes an insert that the commit refuses. **And `has_table_privilege(user, 'orders',
'SELECT,INSERT')` is true when the user has either one.** Check each statement with `EXPLAIN`: it checks the tables,
the columns and the privileges, and runs nothing.

## Rules

- **Write nothing:** run each check in a read-only transaction, and roll it back. `EXPLAIN` without `ANALYZE` plans an
  `insert`, `update` or `delete` without running it, even in a read-only transaction.
- **Log each check as `OK` or `FAILED`, and never stop the startup:** an `ApplicationRunner` that throws stops the
  application.
- **Bound the wait:** `loginTimeout` of the driver, and `lock_timeout` and `statement_timeout` in each transaction.
  Without `loginTimeout`, a server that accepts the connection and does not answer holds the startup for ever: Hikari's
  `connection-timeout` does not bound the first connection. Without `lock_timeout`, `EXPLAIN` waits as long as a
  migration holds a lock on the table.
- **Set `spring.data.jdbc.dialect`:** without it, Spring Data JDBC asks the database for its dialect while the context
  starts, so a database that does not answer stops the startup with `Connection refused`, before any check.
- **Check the connection first,** and skip the rest when it fails.
- **Use the connection pool of the application:** the same URL, user and settings as its statements.

## 1. Find what the application runs

| What | Where |
|---|---|
| The database and the user | `spring.datasource.url`, `spring.datasource.username` |
| SQL written in the code | `JdbcClient.sql(...)`, `JdbcTemplate`, `NamedParameterJdbcTemplate` calls, `@Query` |
| Repositories | Interfaces that extend `CrudRepository`, `ListCrudRepository`, `Repository` of Spring Data JDBC |
| Who changes the schema | Flyway or Liquibase at startup, or a pipeline before the deployment |

## 2. What it checks

| What | How | When it fails |
|---|---|---|
| The database answers, the login works | One connection from the pool, first | `password authentication failed for user "app"`; `Connection to localhost:1 refused`; `Connection attempt timed out.` after `loginTimeout`; the other checks are skipped |
| The server accepts writes | `show transaction_read_only`, when a statement writes | `transaction_read_only is on`: a standby, or `default_transaction_read_only` on the user or the database |
| Each statement: tables, columns, privileges | `EXPLAIN` of the SQL in the code, and of the SQL of each repository: `select`, and `insert`, `update`, `delete` when the repository can save or delete | `permission denied for table orders`; `column "quantity" does not exist`; `canceling statement due to lock timeout` |
| The sequence of a `serial` id | `has_sequence_privilege(..., 'USAGE')` for each table the application inserts into | `no USAGE on [public.orders_id_seq]`: `EXPLAIN` passes, the insert fails. An identity column needs no grant |
| The insert sets each required column | `NOT NULL` columns without a default in `pg_attribute`, against the columns of the insert | `the insert leaves out [channel], which have no default`: a migration added the column before this version of the application |

**Privileges through a group role count:** `EXPLAIN` and `has_sequence_privilege` see them. `getTablePrivileges` of
JDBC, and `information_schema.table_privileges`, list the role that has the grant, not its members.

## 3. Add the check

`references/startup-check.md` has the `ApplicationRunner` in Kotlin and Java, and `application.yaml`.

1. Put the SQL that the code runs in `statements`, with its named or `?` parameters: `EXPLAIN` gets `null` for each.
   The repositories of Spring Data JDBC are found by themselves.
2. Set `loginTimeout` under `spring.datasource.hikari.data-source-properties`, and `spring.data.jdbc.dialect`, as in
   `application.yaml`. Hikari's `connection-timeout` is in milliseconds: `5s` does not bind, and the application does
   not start.
3. Without Spring Data JDBC, delete `repositoryStatements`, the `RelationalMappingContext` and the `Dialect`.

## 4. Read the log

Search the log for `Startup check FAILED`. The checks run before the application is ready: a lock costs up to 2 seconds
a statement, a database that does not answer the `loginTimeout`.

## Limits

- **PostgreSQL only:** `EXPLAIN` of a write, `transaction_read_only`, `pg_attribute` and the sequence functions. On
  another database, keep the pattern and replace those queries.
- **Row-level security, triggers, constraints and the values:** `EXPLAIN` runs none of them. A `CHECK`, a unique key, a
  foreign key or a policy fails only at the write.
- **The statements:** only those listed and those of the repositories. For a repository, the columns of the entity and
  its id, not its child entities, embedded values or derived queries.
- **Flyway or Liquibase at startup** connect before the check: a database that does not answer stops the startup
  before it.
- **Tested with** Spring Data JDBC repositories and `JdbcClient`, on Spring Boot 4.2.1 and 3.5.16, on PostgreSQL 19
  and 15.

## Verify

1. Start the application against each environment, and search the log for `Startup check FAILED`.
2. Start it once with a user that has only `SELECT`: the log should have `FAILED: insert` with `permission denied`,
   and the application should keep running.
3. Compare the rows and `is_called` of the sequences before and after the start: the checks write nothing.

## Report

List the statements and the repositories that the check covers, the checks that failed in each environment, and what
only a real write shows, such as constraints and row-level security.

## Sources

- [PostgreSQL: EXPLAIN](https://www.postgresql.org/docs/current/sql-explain.html)
- [PostgreSQL: access privilege inquiry functions](https://www.postgresql.org/docs/current/functions-info.html)
- [PostgreSQL: sequence functions](https://www.postgresql.org/docs/current/functions-sequence.html)
- [PostgreSQL: lock_timeout, statement_timeout and default_transaction_read_only](https://www.postgresql.org/docs/current/runtime-config-client.html)
- [PostgreSQL: deferrable constraints](https://www.postgresql.org/docs/current/sql-set-constraints.html)
- [PostgreSQL: pg_attribute](https://www.postgresql.org/docs/current/catalog-pg-attribute.html)
- [HikariCP: connectionTimeout](https://github.com/brettwooldridge/HikariCP#frequently-used)
- [Spring Data JDBC: mapping](https://docs.spring.io/spring-data/relational/reference/jdbc/mapping.html)
