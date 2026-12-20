# Spring Boot 2.0 to 2.7

Go through all minor versions, but these steps are small. 2.7 is the version to prepare for 3.0.

## Does not compile or start

| Change | Version | What to do |
|---|---|---|
| Two beans with the same name stop the start | 2.1 | Rename one. `spring.main.allow-bean-definition-overriding=true` hides the problem |
| `javax.validation` is missing | 2.3 | Add `spring-boot-starter-validation`. The web starter no longer brings it |
| JUnit 4 tests do not compile | 2.4 | Migrate to JUnit 5, or add `org.junit.vintage:junit-vintage-engine` for now |
| The version has no `.RELEASE` any more | 2.4 | Write `2.4.13` |
| A file in `spring.config.location` or `spring.config.import` does not exist | 2.4 | Write `optional:` before it, if it may be missing |
| `spring.profiles.active` in a profile-specific document | 2.4 | Use profile groups: `spring.profiles.group.<name>` |
| `data.sql` fails because the tables do not exist | 2.5 | It runs before Hibernate now. Use Flyway or Liquibase, or set `spring.jpa.defer-datasource-initialization=true` |
| Circular references between beans | 2.6 | **Break the cycle.** It shows two classes that are really one, or a missing third one. `spring.main.allow-circular-references=true` only for a short time |
| Springfox fails with a `NullPointerException` | 2.6 | Replace it with springdoc 1.x |
| Flyway does not support MySQL, MariaDB or SQL Server | 2.7 | Add `flyway-mysql` or `flyway-sqlserver` |
| H2 2.x: reserved words, old database files | 2.7 | Fix the SQL. Export and import old files |
| SQL Server connections need encryption | 2.7 | Install a trusted certificate. `encrypt=false` only if the user decides so |
| `mysql:mysql-connector-java` has no version | 2.7.8 | `com.mysql:mysql-connector-j` |

## Behaves differently

Nothing tells you about these:

| Change | Version | What to check |
|---|---|---|
| JMX is off | 2.2 | Monitoring by JMX: `spring.jmx.enabled=true` |
| Freemarker templates end in `.ftlh` | 2.2 | Rename `.ftl` files |
| `_method` form parameter is ignored | 2.2 | Forms that send PUT or DELETE: `spring.mvc.hiddenmethod.filter.enabled=true` |
| `/actuator/health` uses `components`, not `details` | 2.2 | Scripts and dashboards that read the JSON |
| Error responses contain no message | 2.3 | Clients that show `message`. Better return your own error type than set `server.error.include-message` |
| `@ActiveProfiles("a,b")` is one profile | 2.3 | Write `{"a", "b"}` |
| **Order of configuration files** | 2.4 | Files outside the JAR always win, also over profile-specific files inside. In YAML with `---`, the lower document wins |
| `spring.profiles` in YAML | 2.4 | Write `spring.config.activate.on-profile` |
| File-based H2, HSQL and Derby are not "embedded" | 2.4 | Set the user `sa` and the initialization mode yourself |
| **`spring.datasource.initialization-mode`, `schema` and `data` are ignored,** so `schema.sql` does not run | 2.7, deprecated in 2.5 | `spring.sql.init.mode`, `schema-locations`, `data-locations` |
| `/actuator/info` is not exposed | 2.5 | Add it to `management.endpoints.web.exposure.include` |
| `getById` in JPA repositories returns a lazy proxy | 2.5 | Rename your own method with this name |
| Two JARs are built, one with `-plain` | 2.5, Gradle | Dockerfiles and scripts that copy `*.jar` |
| Paths are matched by `PathPatternParser` | 2.6 | Write patterns with a leading `/`, above all in **Security rules** |
| Properties starting with `info.` are not in `/actuator/info` | 2.6 | `management.info.env.enabled=true` |
| Kafka producers are idempotent | 2.6.5 | Brokers may need a permission for it |
| Metric tags renamed, such as `cacheManager` to `cache.manager` | 2.7 | Dashboards and alerts |

`spring.config.use-legacy-processing=true` restores the old order of files on 2.4 to 2.7. It is gone in 3.0.
