---
name: flyway-legacy
description: Bring an existing database under Flyway and upgrade old Flyway setups, for Java and Kotlin applications on PostgreSQL - capture the schema with pg_dump as a baseline migration, mark existing databases with baselineOnMigrate so that only new migrations run there, prove that a database built from the migrations equals production, replace Hibernate ddl-auto=update, and upgrade from Flyway 8 to 13 and Spring Boot 2.7 to 4.x step by step. Knows the traps, each tested on PostgreSQL 17 - pg_dump 17.6 and newer writes \restrict lines that Flyway cannot run, a baseline at version 1 that skips a migration named V1 on existing databases, clean that Flyway 9 switched off, the database module of Flyway 10, and the Flyway starter of Spring Boot 4. Use when a database was created by hand, by scripts or by Hibernate and should get Flyway, or when Flyway or Spring Boot must be upgraded. For writing new migrations, use flyway-code.
---

# Bring a database under Flyway

**A baseline tells Flyway that a database already has the schema up to a version.** Existing databases get a baseline
row and only the migrations after it; new databases, such as in tests, run everything from the first migration.
Follow `references/baseline.md` for the commands.

## Rules

- **Production decides the baseline,** not the entities or old scripts: dump the schema of production or of a fresh
  copy of it.
- **Prove the baseline:** a database built from the migrations must have the same schema as production.
- **One switch at a time:** first the baseline with no schema change, then the first real migration in the next
  release.
- **Back up before the first migrate on production.**

## 1. Find the state

| Question | How |
|---|---|
| Who creates the schema today? | `spring.jpa.hibernate.ddl-auto=update`, scripts in the repository, Liquibase, a DBA by hand |
| Is there a history table? | `flyway_schema_history` or `databasechangelog` in the database |
| Are all environments the same? | Dump the schema of each and compare, as in `references/baseline.md` |
| Which versions? | Spring Boot, Flyway, PostgreSQL; see the upgrade table below |

If the environments differ, bring them to the same schema by hand first, and write down what you changed.

## 2. Write the baseline migration

1. Dump the schema: `pg_dump --schema-only --no-owner --no-privileges`.
2. Remove the lines `\restrict` and `\unrestrict` that pg_dump 17.6, 16.10, 15.14, 14.19 and 13.22 and newer write:
   they are psql commands, and Flyway fails on them with a syntax error.
3. Save it as `V1__baseline.sql`, and the first real change as `V2__...`.

## 3. Configure the baseline

```properties
spring.flyway.baseline-on-migrate=true
spring.flyway.baseline-version=1
```

| Database | What Flyway does |
|---|---|
| Existing, without `flyway_schema_history` | Writes a baseline row `1 << Flyway Baseline >>`, skips `V1__baseline.sql`, runs `V2` and later |
| Empty, such as a test container | Runs `V1__baseline.sql`, then `V2` and later |
| Already under Flyway | Ignores the baseline settings |

Keep `baseline-on-migrate` until every environment has the history table, then remove it: otherwise a wrong URL or
schema gets a baseline row instead of an error.

## 4. Prove it

Build a database from the migrations, dump both schemas the same way, and compare them, leaving out
`flyway_schema_history`. The only differences allowed are the ones you wrote down in step 1.

## 5. Switch off the old way

- Set `spring.jpa.hibernate.ddl-auto=validate`; remove `update`, `create` and `create-drop`.
- Remove `schema.sql`, `spring.sql.init.mode` and old scripts that Flyway now owns.
- From Liquibase: baseline at the state of the last changeset, then remove Liquibase and `databasechangelog` in a
  later release.

## Upgrade Flyway and Spring Boot

| From → to | What changes | What to do |
|---|---|---|
| Flyway 8 → 9 (Spring Boot 2.7 → 3.0) | `clean` is switched off by default | `cleanDisabled=false` where tests clean |
| Flyway 9 → 10 (Spring Boot 3.2 → 3.3) | Java 17; most databases moved to their own module | Add `flyway-database-postgresql` |
| Flyway 10 → 11, 12, 13 | The open-source edition is called OSS, the paid one Redgate; `undo` stays paid | Nothing for migrations |
| Spring Boot 3.5 → 4.0 | Flyway's auto-configuration moved to `spring-boot-flyway` | Replace `flyway-core` by `spring-boot-starter-flyway` |

Upgrade one row at a time, and run the migration tests after each.

## Verify

1. A new database built from the migrations has the schema of production.
2. An existing copy of production gets the baseline row, skips `V1`, and runs the later migrations.
3. The application starts with `ddl-auto=validate` on both.

## Sources

- [Flyway: baseline migrations](https://documentation.red-gate.com/flyway/flyway-concepts/migrations/baseline-migrations)
- [PostgreSQL: pg_dump](https://www.postgresql.org/docs/current/app-pgdump.html)
- [PostgreSQL 17.6 release notes: `\restrict`](https://www.postgresql.org/docs/release/17.6/)
- [Spring Boot 4.0 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
