# Testcontainers pitfalls

Each entry was tested on the versions in the last column. The test of this skill repeats them. 1.21 is 1.21.4, 2.0 is
2.0.5, Boot 3.3 is Spring Boot 3.3.13 with Testcontainers 1.19.8, Boot 3.5 is 3.5.16 with 1.21.4, Boot 4.2 is 4.2.1 with 2.0.5.

## Tests that do not run, or do not test what they should

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| `@Testcontainers(disabledWithoutDocker = true)` | Without Docker, JUnit skips the tests, and the build passes | Remove it from tests that the CI must run. Without it, the tests fail when Docker is missing | 1.21, 2.0 |
| `@DataJdbcTest`, `@DataJpaTest` or `@JdbcTest` with a container and H2 on the class path, Spring Boot before 3.4 | `@AutoConfigureTestDatabase` replaces the container with H2: the queries run on H2 | `@AutoConfigureTestDatabase(replace = Replace.NONE)`, or Spring Boot 3.4+, which keeps a database from a container | Boot 3.3, Boot 3.5, Boot 4.2 |
| `withReuse(true)` without `testcontainers.reuse.enable=true` in `~/.testcontainers.properties` | Testcontainers logs `Reuse was requested but the environment does not support the reuse of containers` and starts a new container | Enable reuse on developer machines only, never in CI. Reused containers keep their data | 1.21, 2.0 |

## Failures that show only in the whole suite

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A static `@Container` with `@ServiceConnection` in a base class of several `@SpringBootTest` classes | The extension stops the container after the first class and starts it again on a new port. Spring reuses the cached context, which still points to the old port: `Failed to obtain JDBC Connection` | Container beans in a `@TestConfiguration`, or `@ImportTestcontainers`: they live as long as the context | Boot 3.3, Boot 3.5, Boot 4.2 |
| `@Container` on a field without `static` | A new container for each test method: slow, and the data of one test is gone in the next | `static` | 1.21, 2.0 |
| Container beans and test classes with different setups | Each context starts its own containers. 20 setups are 20 databases | The same setup for the test classes, or `@ImportTestcontainers` with static fields | Boot 3.5, Boot 4.2 |

## Setup

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| A `@Bean` method that returns `GenericContainer` with `@ServiceConnection` | Spring Boot does not call the method to read the image name: `No ConnectionDetails found for source '@ServiceConnection source for Bean 'redis' ...'. You may need to add a 'name' to your @ServiceConnection annotation` | `@ServiceConnection(name = "redis")`, or the module class, such as `RedisContainer` | Boot 3.5, Boot 4.2 |
| Testcontainers before 1.21.4, or 2.0.0 and 2.0.1, with Docker Engine 29 | Docker 29 rejects the old API version that Testcontainers asks for: `Could not find a valid Docker environment` | 1.21.4, or 2.0.2 and newer | Release notes |
| `latest`, or an image without a tag | Another version of the database on each machine, and after each release | A fixed tag, the one production runs | Rule |
| A fixed host port, such as `5432` in the properties | Fails when the port is taken, and when two builds run on one agent | `getMappedPort`, `getJdbcUrl`, `@ServiceConnection` | Rule |

The cause is often `Connection to localhost:41469 refused`, with the old port of the container; the number changes with each run.
