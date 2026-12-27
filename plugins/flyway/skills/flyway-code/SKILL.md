---
name: flyway-code
description: Set up Flyway and write database migrations for Java and Kotlin applications - in Spring Boot 3.5 and 4.x, with the Maven or the Gradle plugin, on PostgreSQL - that deploy without downtime, run once, and are tested on the real database. Knows the traps, each tested on PostgreSQL 17 with Flyway 11, 12 and 13 - the database module that Flyway 10 split out, the Flyway starter that Spring Boot 4 needs, CREATE INDEX CONCURRENTLY that waits forever on Flyway's own lock, transactional and non-transactional statements in one file, an edited migration that fails validation, a migration added below the current version, clean that is switched off, and undo that the open-source edition does not have. Use when adding Flyway, writing or reviewing a migration, or when Flyway fails at startup. To bring an existing database under Flyway or to upgrade Flyway or Spring Boot, use flyway-legacy.
---

# Write Flyway migrations

**A migration runs once, in order, on every database, and stays as it is forever.** Flyway records each applied
migration with a checksum in `flyway_schema_history`; it fails when a file changes after it ran. Read
`references/pitfalls.md` before the first migration, and `references/patterns.md` for the setup.

## Rules

- **Never change a migration that ran anywhere but on your machine.** Write a new one.
- **One purpose per migration,** named after it: `V7__add_customer_email.sql`.
- **Deploy without downtime:** the old and the new version of the application run against the same schema during a
  deployment. Expand first, contract in a later release: add a column, write both, backfill, read the new one, drop the
  old one.
- **Test on the database of production,** in a container: H2 or another engine accepts other SQL.
- **Let Flyway own the schema:** no other tool, script or framework creates or changes tables.

## 1. Find the versions

| Flyway | Java | Spring Boot that manages it |
|---|---|---|
| 13.15.0 | 17 | Newest; set `flyway.version` to use it |
| 12.11.0 | 17 | 4.2 |
| 11.7.2 | 17 | 3.5 |
| 9.22.3 | 8 | The last for Java 8 and 11 |
| 8.5.13 | 8 | 2.7 |

| What | Where |
|---|---|
| Flyway already there | `flyway-core` in the build, `db/migration` in `src/main/resources`, `flyway_schema_history` in the database |
| The database module | Since Flyway 10, each database but a few needs its own module: `org.flywaydb:flyway-database-postgresql`, `flyway-mysql`, `flyway-sqlserver`; without it Spring Boot fails with `Unsupported Database` |
| Spring Boot 4 | `spring-boot-starter-flyway`; `flyway-core` alone does nothing there |

State the result in one line, for example "Spring Boot 4.2 with Flyway 12.11 on PostgreSQL 17, 14 migrations".

## 2. Set it up

Add the dependencies of `references/patterns.md`. Spring Boot runs the migrations from `classpath:db/migration` before
the application starts. With the Maven or the Gradle plugin, the JDBC driver and the database module go into the
plugin's own dependencies, not the project's.

## 3. Write the migration

| Change | How |
|---|---|
| A table, a column, a constraint | `V<n>__<what>.sql`, in a transaction: on PostgreSQL a failing statement rolls back the whole file |
| A view, a function, a procedure | `R__<name>.sql` with `create or replace`: runs again each time its checksum changes, after the versioned ones |
| An index on a large table | `create index concurrently` alone in its file, with `spring.flyway.postgresql.transactional-lock=false` |
| Data that needs code | A Java migration `V<n>__<What>` extending `BaseJavaMigration`; Spring Boot picks up Spring beans of type `JavaMigration` |
| A column rename or a type change | Expand and contract over two releases, never in one migration |

Versions sort as numbers: `V1_1` (1.1) runs after `V1` and before `V2`. Use whole numbers or dates such as
`V20261224_1`; teams that merge branches avoid clashes with dates.

## 4. Test the migration

1. Run all migrations on an empty database in a container, as the tests do with `@ServiceConnection`; see the
   spring-test or testcontainers skills.
2. Run the data access tests (repositories, `JdbcClient` queries) against that database: a missing or misnamed
   column fails there, not in production; see the spring-jdbc skills.
3. In CI, run `flyway validate` against a copy of production, or let the deployment fail on a checksum change.

## 5. Review

| Look for | Why |
|---|---|
| A changed file under `db/migration` that is in a release | Validation fails with `Migration checksum mismatch` |
| `drop`, `rename`, `alter ... type` | Breaks the running old version during the deployment |
| `set not null` on a large table | Scans the whole table under an exclusive lock; first add `check (... is not null) not valid`, then `validate constraint`, then `set not null`, which skips the scan |
| `create index` without `concurrently` on a large table | Blocks writes, not reads, until it is built |
| `create index concurrently` with other statements | Flyway refuses the mix |
| A new migration with a version below the newest applied | Validation fails unless `outOfOrder` |

## Verify

1. `./mvnw flyway:info` or the tests show every migration as `Success` and none `Pending`.
2. The data access tests pass on a database migrated from empty.
3. The migration ran on a copy of production data, if it changes data.

## Sources

- [Flyway documentation](https://documentation.red-gate.com/flyway)
- [Spring Boot: database initialization with Flyway](https://docs.spring.io/spring-boot/how-to/data-initialization.html#howto.data-initialization.migration-tool.flyway)
- [PostgreSQL: CREATE INDEX CONCURRENTLY](https://www.postgresql.org/docs/current/sql-createindex.html#SQL-CREATEINDEX-CONCURRENTLY)
- [PostgreSQL: ALTER TABLE, SET NOT NULL](https://www.postgresql.org/docs/current/sql-altertable.html)
