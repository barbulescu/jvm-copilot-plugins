---
name: spring-jdbc-code
description: Write, review and fix data access with Spring JDBC and Spring Data JDBC in Java and Kotlin - JdbcClient, JdbcTemplate, repositories and JdbcAggregateTemplate - with the features of the project's Spring Boot version (3.2 to 4.2). Chooses JdbcClient or an aggregate, models aggregates with references by id, tests against the real database. Knows the pitfalls that lose data silently or fail only in production, tested on PostgreSQL with Spring Boot 3.5 and 4.2 - save() with an id set by the application writes nothing, the id that only the returned copy has, child rows deleted and inserted on each save, quoted upper-case table names, single() on a SQL NULL, lists on positional parameters, over 65,535 parameters, batch counts of -2, a caught failure that still rolls the transaction back, @Transactional on a suspend function without a transaction, a second DataSource that replaces the first. Use for JDBC code, repositories or SQL in Spring. For database tests use testcontainers-code, to upgrade spring-jdbc-upgrade.
---

# Spring JDBC and Spring Data JDBC

**Spring Data JDBC writes nothing when it thinks a row exists.** `save()` of an entity whose id the application set, such
as a product code or a UUID, runs an `UPDATE`, which changes no row, and returns as if it had saved. Look for entities
with ids that the database does not generate first, with `references/pitfalls.md`.

## Rules

- **Write SQL with `JdbcClient`** (Spring Boot 3.2+) and named parameters. Never build SQL from values.
- **Use a Spring Data JDBC repository for an aggregate:** a root with the children that are saved and deleted with it.
  Reference other aggregates by id, with `AggregateReference` or a plain id.
- **Let the database generate the ids,** or insert explicitly: `JdbcAggregateTemplate.insert`, `Persistable`, or
  `upsert` (Spring Boot 4.1+).
- **Use the value that `save()` returns:** records and Kotlin data classes get the id and the version only in the copy.
- **Keep the schema in migrations** (Flyway or Liquibase), not in `spring.sql.init` outside tests.
- **Test against the database of production** with Testcontainers: the `testcontainers-code` skill. H2 does not show the
  quoting, the parameter limit or the batch counts of PostgreSQL.

## 1. Find the setup

| What | Where |
|---|---|
| Spring Boot version | The parent POM, the Spring Boot plugin, or the BOM |
| Spring Framework and Spring Data JDBC version | Managed by Spring Boot: the table below |
| The database and its driver | `spring.datasource.url`, the driver dependency |
| Schema | `src/main/resources/db/migration` (Flyway), `db/changelog` (Liquibase), or `schema.sql` |
| Data access | Classes that use `JdbcClient`, `JdbcTemplate`, `NamedParameterJdbcTemplate`; interfaces that extend `CrudRepository` or `ListCrudRepository` |

| Spring Boot | Spring Framework | Spring Data JDBC |
|---|---|---|
| 3.5 | 6.2 | 3.5 |
| 4.0 | 7.0 | 4.0 |
| 4.1 | 7.0 | 4.1 |
| 4.2 | 7.1 | 4.2 |

Features by version:

| Feature | Spring Boot | Spring Framework or Spring Data JDBC | Before that |
|---|---|---|---|
| `JdbcClient` | 3.2 | Spring Framework 6.1 | `JdbcTemplate`, `NamedParameterJdbcTemplate` |
| `withFetchSize`, `withMaxRows`, `withQueryTimeout` on `JdbcClient` | 4.0 | Spring Framework 7.0 | The setters of a `JdbcTemplate` |
| `JdbcClient.sql(...).batch()` | 4.2 | Spring Framework 7.1 | `JdbcTemplate.batchUpdate` |
| `@Sequence` on an id | 3.5 | Spring Data JDBC 3.5 | A `BeforeConvertCallback` |
| `Stream` results of `JdbcAggregateTemplate` | 3.5 | Spring Data JDBC 3.5 | Lists |
| Composite ids: `@Id` on a record of the columns | 4.0 | Spring Data JDBC 4.0 | `@Embedded` and a plain id |
| `JdbcAggregateTemplate.upsert` | 4.1 | Spring Data JDBC 4.1 | `insert` or `update` |

## 2. Choose the API

| Need | Use |
|---|---|
| A query or a change in SQL | `JdbcClient` with named parameters, mapped into a record |
| An aggregate: a root and its children, loaded and saved together | A Spring Data JDBC repository |
| An insert with an id from the application | `JdbcAggregateTemplate.insert`, or `Persistable.isNew()`, or `upsert` |
| Many rows at once | `JdbcClient.sql(...).batch()` (Spring Boot 4.2+), else `JdbcTemplate.batchUpdate` |
| Many rows out | `query(...).stream()` in try-with-resources, in a transaction, with `withFetchSize` (Spring Boot 4.0+) |
| `IN` with many values | `id = any(:ids)` with an array on PostgreSQL: one parameter |
| Data from several aggregates for one screen | One SQL query with `JdbcClient` into a record, not several repositories |

`references/patterns.md` has complete examples in Java and Kotlin, with their tests.

## 3. Model aggregates

- The root has a generated id, or the application inserts it explicitly.
- Children live in collections of the root, with `@MappedCollection`. Each `save()` deletes all children and inserts them
  again, so keep the collections small. A child that changes on its own is an aggregate of its own.
- A reference to another aggregate is its id: `AggregateReference<Customer, Long> customerId`. An entity as a field makes
  the other table part of this aggregate.
- `@Version` gives optimistic locking: a stale save fails with `OptimisticLockingFailureException`.
- Spring Data JDBC loads the whole aggregate, without lazy loading and without a session. What it loads is what it saves.

## 4. Check the pitfalls

Read `references/pitfalls.md`. Search the code for each one and report which apply. Each one was tested on the versions
in the last column.

Read `references/coroutines.md` before you use a transaction from Kotlin coroutines, call other services in a transaction,
or add a second `DataSource`.

## 5. Verify

- Run the tests against the database of production, with Testcontainers.
- Log the SQL: `logging.level.org.springframework.jdbc.core.JdbcTemplate=debug` shows each statement, also those of the
  repositories.
- Break a query on purpose, for example a column name, and check that a test fails.

## Report

List the classes you changed, the pitfalls you found, and what you could not check.

## Sources

- [Spring Framework: Data access with JDBC](https://docs.spring.io/spring-framework/reference/data-access/jdbc.html),
  [JdbcClient](https://docs.spring.io/spring-framework/reference/data-access/jdbc/core.html#jdbc-JdbcClient)
- [Spring Data JDBC](https://docs.spring.io/spring-data/relational/reference/jdbc.html),
  [Persisting entities](https://docs.spring.io/spring-data/relational/reference/jdbc/entity-persistence.html)
- [PostgreSQL JDBC driver: connection parameters](https://jdbc.postgresql.org/documentation/use/),
  [results based on a cursor](https://jdbc.postgresql.org/documentation/query/)
