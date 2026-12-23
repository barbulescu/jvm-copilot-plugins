# From JdbcTemplate to JdbcClient

`JdbcClient` comes with Spring Framework 6.1, in Spring Boot 3.2, which auto-configures one bean. It wraps a
`NamedParameterJdbcTemplate`, so it takes named and positional parameters, and it shares the `DataSource`, the
transactions and the exception translation. Move one class at a time, and keep the SQL as it is.

## Replace

| `JdbcTemplate` or `NamedParameterJdbcTemplate` | `JdbcClient` |
|---|---|
| `jdbcTemplate.queryForObject(sql, Integer.class, id)` | `jdbc.sql(sql).param(id).query(Integer.class).single()` |
| `named.queryForObject(sql, Map.of("id", id), String.class)` | `jdbc.sql(sql).param("id", id).query(String.class).single()` |
| `jdbcTemplate.query(sql, rowMapper, a, b)` | `jdbc.sql(sql).params(a, b).query(rowMapper).list()` |
| `jdbcTemplate.query(sql, new DataClassRowMapper<>(Book.class))` | `jdbc.sql(sql).query(Book.class).list()` |
| `jdbcTemplate.queryForList(sql, Long.class)` | `jdbc.sql(sql).query(Long.class).list()` |
| `jdbcTemplate.queryForStream(sql, rowMapper)` | `jdbc.sql(sql).query(rowMapper).stream()` |
| `jdbcTemplate.update(sql, a, b)` | `jdbc.sql(sql).params(a, b).update()` |
| `jdbcTemplate.update(creator, keyHolder)` | `jdbc.sql(sql).params(...).update(keyHolder, "id")` |
| `jdbcTemplate.batchUpdate(sql, rows)` | `jdbc.sql(sql).batch()...update()` from Spring Boot 4.2. Before, keep `JdbcTemplate` |
| `jdbcTemplate.setFetchSize(100)`, `setMaxRows`, `setQueryTimeout` | `withFetchSize(100)`, `withMaxRows`, `withQueryTimeout` on the statement, from Spring Boot 4.0 |
| An `EmptyResultDataAccessException` caught to return `null` | `optional()` |

## Behaves differently

| Before | With `JdbcClient` | Fix | Tested on |
|---|---|---|---|
| `queryForObject` returned `null` for a SQL `NULL`, such as `max()` over no rows | `single()` fails with `Result value is null but no null value expected` | `optional()`, or `coalesce(..., 0)` in the SQL | Boot 3.5, 4.2 |
| A list for a positional `?` failed in the driver | Fails at once: `Parameter expansion is only supported with named parameters` | Use a named parameter for lists | Boot 3.5, 4.2 |

## Example

The same queries before and after, with a test that both pass:

```java
// spring-jdbc: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@JdbcTest
@Import({TemplateBooks.class, ClientBooks.class, TestcontainersConfiguration.class})
class BooksMigrationTest {

    @Autowired
    TemplateBooks before;

    @Autowired
    ClientBooks after;

    @Test
    void bothGiveTheSameResults() {
        before.add("Dune", 1965);
        after.add("Emma", 1815);

        assertThat(after.titlesSince(1800)).isEqualTo(before.titlesSince(1800)).containsExactly("Emma", "Dune");
        assertThat(after.newest()).isEqualTo(Optional.ofNullable(before.newest())).contains(1965);
    }
}

record Title(String title) {
}

@Repository
class TemplateBooks {
    private final JdbcTemplate jdbcTemplate;

    TemplateBooks(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    void add(String title, int published) {
        jdbcTemplate.update("insert into book (title, published) values (?, ?)", title, published);
    }

    List<String> titlesSince(int year) {
        return jdbcTemplate.query("select title from book where published >= ? order by published", new DataClassRowMapper<>(Title.class), year)
                .stream().map(Title::title).toList();
    }

    Integer newest() {
        return jdbcTemplate.queryForObject("select max(published) from book", Integer.class);
    }
}

@Repository
class ClientBooks {
    private final JdbcClient jdbc;

    ClientBooks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void add(String title, int published) {
        jdbc.sql("insert into book (title, published) values (:title, :published)").param("title", title).param("published", published).update();
    }

    List<String> titlesSince(int year) {
        return jdbc.sql("select title from book where published >= :year order by published").param("year", year).query(String.class).list();
    }

    Optional<Integer> newest() {
        return jdbc.sql("select max(published) from book").query(Integer.class).optional();
    }
}
```
