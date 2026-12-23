# Spring JDBC patterns

The examples use the imports of Spring Boot 4 and run against PostgreSQL with the `TestcontainersConfiguration` of the
`testcontainers-code` skill. The test of this skill runs each block that starts with `// spring-jdbc: 3.5` on Spring Boot
4.2 as it is and on Spring Boot 3.5 with the imports of 3.5, and the blocks with `// spring-jdbc: 4.0` or
`// spring-jdbc: 4.2` on Spring Boot 4.2 only. The tests share this schema, in `src/test/resources/schema.sql` with
`spring.sql.init.mode=always`:

```sql
create table if not exists book (id bigserial primary key, title varchar(200) not null, published int not null);
create table if not exists customer (id bigserial primary key, name varchar(100) not null);
create table if not exists purchase_order (id bigserial primary key, customer_id bigint not null references customer (id), version bigint);
create table if not exists order_line (purchase_order bigint not null references purchase_order (id), product varchar(100) not null, quantity int not null);
create table if not exists product (code varchar(20) primary key, name varchar(100) not null);
create table if not exists author (id bigserial primary key, name varchar(100) not null);
```

## SQL with JdbcClient

Named parameters, records for the rows, `optional()` for a row that may be missing, and an array for `IN`.

```java
// spring-jdbc: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@JdbcTest
@Import({BookQueries.class, TestcontainersConfiguration.class})
class BookQueriesTest {

    @Autowired
    BookQueries books;

    @Test
    void addsAndFindsBooks() {
        long dune = books.add("Dune", 1965);
        long emma = books.add("Emma", 1815);

        assertThat(books.find(dune)).contains(new Book(dune, "Dune", 1965));
        assertThat(books.find(-1)).isEmpty();
        assertThat(books.findAll(List.of(emma, dune))).extracting(Book::title).containsExactly("Dune", "Emma");
        assertThat(books.oldest()).isEqualTo(1815);
    }

    @Test
    void oldestOfNoBooksIsZero() {
        assertThat(books.oldest()).isZero();
    }
}

record Book(long id, String title, int published) {
}

@Repository
class BookQueries {
    private final JdbcClient jdbc;

    BookQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Book> find(long id) {
        return jdbc.sql("select id, title, published from book where id = :id")
                .param("id", id)
                .query(Book.class)
                .optional();
    }

    List<Book> findAll(Collection<Long> ids) {
        return jdbc.sql("select id, title, published from book where id = any(:ids) order by id")
                .param("ids", ids.toArray(Long[]::new))
                .query(Book.class)
                .list();
    }

    long add(String title, int published) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into book (title, published) values (:title, :published)")
                .param("title", title)
                .param("published", published)
                .update(keys, "id");
        return keys.getKeyAs(Long.class);
    }

    int oldest() {
        return jdbc.sql("select coalesce(min(published), 0) from book").query(Integer.class).single();
    }
}
```

`coalesce` keeps `single()` from failing on the `NULL` that `min` returns for no rows. `id = any(:ids)` with an array is one
parameter for any number of ids, on PostgreSQL.

## An aggregate with Spring Data JDBC

The order is the root, the lines are its children, and the customer is another aggregate, referenced by its id.
`@Version` gives optimistic locking.

```java
// spring-jdbc: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.jdbc.core.mapping.AggregateReference;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.relational.core.mapping.MappedCollection;
import org.springframework.data.relational.core.mapping.Table;
import org.springframework.data.repository.ListCrudRepository;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJdbcTest
@Import(TestcontainersConfiguration.class)
class PurchaseOrderRepositoryTest {

    @Autowired
    PurchaseOrderRepository orders;

    @Autowired
    CustomerRepository customers;

    @Test
    void savesAndLoadsTheWholeOrder() {
        Customer ada = customers.save(new Customer(null, "Ada"));
        PurchaseOrder saved = orders.save(new PurchaseOrder(null, AggregateReference.to(ada.id()),
                Set.of(new OrderLine("pen", 2), new OrderLine("ink", 1)), null));

        assertThat(orders.findById(saved.id()).orElseThrow().lines()).hasSize(2);
        assertThat(orders.findByCustomer(ada.id())).extracting(PurchaseOrder::id).containsExactly(saved.id());
    }

    @Test
    void rejectsAStaleOrder() {
        Customer bob = customers.save(new Customer(null, "Bob"));
        PurchaseOrder saved = orders.save(new PurchaseOrder(null, AggregateReference.to(bob.id()), Set.of(new OrderLine("pen", 1)), null));
        orders.save(saved.withLine(new OrderLine("ink", 1)));

        assertThatThrownBy(() -> orders.save(saved.withLine(new OrderLine("paper", 1))))
                .isInstanceOf(OptimisticLockingFailureException.class);
    }
}

record Customer(@Id Long id, String name) {
}

interface CustomerRepository extends ListCrudRepository<Customer, Long> {
}

record OrderLine(String product, int quantity) {
}

@Table("purchase_order")
record PurchaseOrder(@Id Long id, AggregateReference<Customer, Long> customerId,
                     @MappedCollection(idColumn = "purchase_order") Set<OrderLine> lines, @Version Long version) {

    PurchaseOrder withLine(OrderLine line) {
        Set<OrderLine> more = new java.util.HashSet<>(lines);
        more.add(line);
        return new PurchaseOrder(id, customerId, more, version);
    }
}

interface PurchaseOrderRepository extends ListCrudRepository<PurchaseOrder, Long> {

    @Query("select * from purchase_order where customer_id = :customer")
    List<PurchaseOrder> findByCustomer(long customer);
}
```

## Ids from the application

`save()` would run an `UPDATE` for a product with a code. `JdbcAggregateTemplate.insert` inserts, and `save()` then updates.

```java
// spring-jdbc: 3.5
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.annotation.Id;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.repository.ListCrudRepository;
import org.springframework.stereotype.Service;

import static org.assertj.core.api.Assertions.assertThat;

@DataJdbcTest
@Import({ProductCatalog.class, TestcontainersConfiguration.class})
class ProductCatalogTest {

    @Autowired
    ProductCatalog catalog;

    @Autowired
    ProductRepository products;

    @Test
    void addsAndRenamesAProduct() {
        catalog.add(new Product("PEN-1", "Pen"));
        catalog.rename("PEN-1", "Fountain pen");

        assertThat(products.findById("PEN-1")).contains(new Product("PEN-1", "Fountain pen"));
    }
}

record Product(@Id String code, String name) {
}

interface ProductRepository extends ListCrudRepository<Product, String> {
}

@Service
class ProductCatalog {
    private final JdbcAggregateTemplate aggregates;
    private final ProductRepository products;

    ProductCatalog(JdbcAggregateTemplate aggregates, ProductRepository products) {
        this.aggregates = aggregates;
        this.products = products;
    }

    void add(Product product) {
        aggregates.insert(product);
    }

    void rename(String code, String name) {
        products.save(new Product(code, name));
    }
}
```

On Spring Boot 4.1+, `aggregates.upsert(product)` inserts or updates in one statement, without `@Version`.

## Kotlin

```kotlin
// spring-jdbc: 3.5
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest
import org.springframework.context.annotation.Import
import org.springframework.data.annotation.Id
import org.springframework.data.repository.ListCrudRepository
import org.springframework.jdbc.core.simple.JdbcClient

@DataJdbcTest
@Import(TestcontainersConfiguration::class)
class AuthorRepositoryTest(@Autowired val authors: AuthorRepository, @Autowired val jdbc: JdbcClient) {

    @Test
    fun `save returns the copy with the id`() {
        val author = Author(name = "Ada")
        val saved = authors.save(author)

        assertThat(author.id).isNull()
        assertThat(authors.findById(saved.id!!)).contains(saved)
    }

    @Test
    fun `rows map to data classes`() {
        authors.save(Author(name = "Bob"))

        val bob = jdbc.sql("select id, name from author").query(Author::class.java).single()
        val names = jdbc.sql("select id, name from author").query(Author::class.java).list().filterNotNull().map { it.name }

        assertThat(bob.name).isEqualTo("Bob")
        assertThat(names).containsExactly("Bob")
    }
}

data class Author(@Id val id: Long? = null, val name: String)

interface AuthorRepository : ListCrudRepository<Author, Long>
```

From Spring Framework 7 (Spring Boot 4), Kotlin sees the rows of `list()` as nullable: `List<Author?>`. `filterNotNull()`
works on every version. `single()` and `optional()` are not nullable.

## Batches with JdbcClient

Spring Boot 4.2+. Before, use `JdbcTemplate.batchUpdate`.

```java
// spring-jdbc: 4.2
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@JdbcTest
@Import(TestcontainersConfiguration.class)
class BookBatchTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void insertsAllBooks() {
        record NewBook(String title, int published) {
        }
        List<NewBook> books = List.of(new NewBook("Dune", 1965), new NewBook("Emma", 1815));

        var batch = jdbc.sql("insert into book (title, published) values (:title, :published)").batch();
        books.forEach(book -> batch.entry(entry -> entry.param("title", book.title()).param("published", book.published())));
        batch.update();

        assertThat(jdbc.sql("select count(*) from book").query(Long.class).single()).isEqualTo(2);
    }
}
```

## Many rows out

Spring Boot 4.0+ for `withFetchSize`. The PostgreSQL driver uses the fetch size only in a transaction; tests with
`@JdbcTest` run in one.

```java
// spring-jdbc: 4.0
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@JdbcTest
@Import(TestcontainersConfiguration.class)
class BookStreamTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void streamsTheTitles() {
        jdbc.sql("insert into book (title, published) select 'Book ' || n, 2000 from generate_series(1, 1000) n").update();

        try (Stream<String> titles = jdbc.sql("select title from book").withFetchSize(100).query(String.class).stream()) {
            assertThat(titles.filter(title -> title.endsWith("0")).count()).isEqualTo(100);
        }
    }
}
```
