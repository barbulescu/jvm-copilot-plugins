---
name: spring-jdbc-upgrade
description: Upgrade data access with Spring JDBC and Spring Data JDBC in Java and Kotlin - from JdbcTemplate and NamedParameterJdbcTemplate to JdbcClient (Spring Boot 3.2+), and Spring Data JDBC from 3.5 to 4.x with Spring Boot 4, where the JDBC auto-configuration moved to new packages, Flyway and Liquibase need their own starters, and exceptions are no longer wrapped. Covers the changes that compile but behave differently, each tested on PostgreSQL with Spring Boot 3.5 and 4.2 - migrations that no longer run with flyway-core alone, a catch of DbActionExecutionException that never runs, single() that fails on a SQL NULL where queryForObject returned null. Use when upgrading Spring Boot in a project with JDBC or Spring Data JDBC, when moving to JdbcClient, or when data access breaks after an upgrade. For the application code use spring-boot-upgrade, for the tests spring-test-upgrade, to write data access spring-jdbc-code.
---

# Upgrade Spring JDBC and Spring Data JDBC

**Check the migrations first after the upgrade to Spring Boot 4.** With `flyway-core` alone, Spring Boot 4 no longer runs
Flyway: the application starts against an old schema, and fails later, or not at all in tests that create the schema
another way. Flyway needs `spring-boot-starter-flyway`, and Liquibase `spring-boot-starter-liquibase`.

## Rules

- **Upgrade in steps,** each with a green build against the database of production: Spring Boot first, then
  `JdbcClient` class by class.
- **Run the tests against the real database** with Testcontainers, not H2: the changes in behavior show there.
- **Do not change SQL and API in one step.** Moving to `JdbcClient` keeps the SQL as it is.
- The application code has its own skill, `spring-boot-upgrade`, and the test slices `spring-test-upgrade`.

## 1. Inspect

1. Find the Spring Boot version, the database, and the migration tool with its dependencies.
2. Find what the steps change:

```bash
grep -rlE "JdbcTemplate|NamedParameterJdbcTemplate|DbActionExecutionException|org\.springframework\.boot\.autoconfigure\.(jdbc|data\.jdbc|flyway|liquibase|sql)" src
```

3. Run the tests, and write down their number.

## 2. Upgrade in steps

| From | To | Guide |
|---|---|---|
| `JdbcTemplate`, `NamedParameterJdbcTemplate` on Spring Boot 3.2+ | `JdbcClient` | `references/to-jdbc-client.md` |
| Spring Boot 3.5 with Spring Data JDBC 3.5 | Spring Boot 4.0, 4.1 or 4.2 with Spring Data JDBC 4.x | `references/to-4.0.md` |

Before Spring Boot 3.2, upgrade Spring Boot first: the `spring-boot-upgrade` skill.

## 3. Verify

- Check that the migrations ran: the history table of Flyway or Liquibase has the newest version after a start.
- Run the whole suite against the database of production. The number of tests must stay the same.
- Search for the patterns of step 1 again: what is left should be on purpose, such as `JdbcTemplate.batchUpdate` before
  Spring Boot 4.2.

## Report

List the steps, the classes you changed, the tests before and after, and the changes you could not make.

## Sources

- [Spring Boot 4.0 Migration Guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide)
- [Spring Data 2025.1 Release Notes](https://github.com/spring-projects/spring-data-commons/wiki/Spring-Data-2025.1-Release-Notes)
- [Spring Framework 7.0 Release Notes](https://github.com/spring-projects/spring-framework/wiki/Spring-Framework-7.0-Release-Notes),
  [Spring Framework 7.1 Release Notes](https://github.com/spring-projects/spring-framework/wiki/Spring-Framework-7.1-Release-Notes)
- [Spring Framework: JdbcClient](https://docs.spring.io/spring-framework/reference/data-access/jdbc/core.html#jdbc-JdbcClient)
