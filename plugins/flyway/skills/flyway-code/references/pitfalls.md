# Pitfalls of Flyway

Each row was tested on PostgreSQL 17 with the Flyway or Spring Boot versions in the last cell, on Java 25: Flyway 8 is
8.5.13, Flyway 9 is 9.22.3, Flyway 10 is 10.0.0, Flyway 11 is 11.7.2, Flyway 12 is 12.11.0, Flyway 13 is 13.15.0,
Boot 3.5 is Spring Boot 3.5.16 and Boot 4.2 is 4.2.1, Maven and Gradle are the Flyway 13.15.0 plugins on Maven 3.9 and
Gradle 9.9.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| Flyway 10 or newer without the database module, with a URL as in the Maven and Gradle plugins | `No Flyway database plugin found to handle jdbc:postgresql:...`; Flyway 10.0 says `No database found to handle` | Add `org.flywaydb:flyway-database-postgresql` | Flyway 10, Flyway 11, Flyway 12, Flyway 13 |
| Spring Boot with `flyway-core` or `spring-boot-starter-flyway` but without the database module | The start fails with `Unsupported Database: PostgreSQL 17.12`: Spring Boot hands Flyway a `DataSource`, not a URL | Add `flyway-database-postgresql` | Boot 3.5, Boot 4.2 |
| Spring Boot 4 with `flyway-core` but without `spring-boot-starter-flyway` | The application starts and no migration runs; Flyway logs nothing | Use `spring-boot-starter-flyway` | Boot 4.2 |
| `create index concurrently` with the default settings | Waits forever: Flyway's own connection stays `idle in transaction` with its lock, and the index waits for every open transaction. With a `lock_timeout` it fails with `canceling statement due to lock timeout` | `spring.flyway.postgresql.transactional-lock=false`; `flyway.postgresql.transactional.lock=false` for the plugins | Flyway 11, Flyway 12, Flyway 13, Boot 3.5, Boot 4.2, Maven, Gradle |
| `create index concurrently` with other statements in one file | `Detected both transactional and non-transactional statements within the same migration (even though mixed is false).` | One file for the index alone | Flyway 11, Flyway 12, Flyway 13 |
| `postgresql.transactional.lock` through `configuration(Map)` of the Java API | `Configuring 'transactional' via this API requires 'jackson-databind' on the classpath.` | `getPluginRegister().getPlugin(PostgreSQLConfigurationExtension.class).setTransactionalLock(false)` | Flyway 13 |
| The Flyway Gradle plugin 13.15 on Gradle 9.9 | Warns `The Project.getProperties method has been deprecated. This will fail with an error in Gradle 10.` | Run migrations through Spring Boot or the Maven plugin, or wait for a fixed plugin before Gradle 10 | Gradle |
| A migration changed after it ran | `migrate` and `validate` fail with `Migration checksum mismatch for migration version 1` | Undo the change and write a new migration; `repair` only if the change does not matter, such as a comment | Flyway 11, Flyway 12, Flyway 13 |
| A new migration with a version below the newest applied one | `Detected resolved migration not applied to database: 2` | Give it the next version; `outOfOrder=true` only for hotfix branches | Flyway 11, Flyway 12, Flyway 13 |
| Two migrations with the same version | `Found more than one migration with version 1` | Versions from dates, or renumber before the merge | Flyway 11, Flyway 12, Flyway 13 |
| A failing statement in a migration on PostgreSQL | The whole file rolls back and `flyway_schema_history` has no row for it: fix the file and run again | On MySQL, each DDL statement commits on its own: split such migrations into one statement each | Flyway 11, Flyway 12, Flyway 13 |
| `clean` | Switched off since Flyway 9: `Unable to execute clean as it has been disabled with the 'flyway.cleanDisabled' property.` Flyway 8 drops everything | `cleanDisabled=false` only for a test database | Flyway 8, Flyway 9, Flyway 11, Flyway 12, Flyway 13 |
| `undo` | `Flyway Redgate Edition Required: undo is not supported by OSS Edition` | Write a migration that reverts | Flyway 11, Flyway 12, Flyway 13 |
| A repeatable migration that changes | Runs again after the versioned ones; the history has one row per run | Keep it idempotent: `create or replace` | Flyway 13 |
| Versions with an underscore | `V1_1` is 1.1 and runs between `V1` and `V2` | Use whole numbers or dates | Flyway 13 |
| An existing schema without `flyway_schema_history` | `Found non-empty schema(s) "public" but no schema history table.` | A baseline: see flyway-legacy | Flyway 11, Flyway 12, Flyway 13 |
| `baselineOnMigrate` with a first migration `V1` | `V1` never runs on that database: the baseline takes version 1 | Start the new migrations at `V2`, or set `baselineVersion` | Flyway 11, Flyway 12, Flyway 13 |
