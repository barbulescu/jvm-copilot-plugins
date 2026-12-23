# Spring JDBC pitfalls

Each pitfall was tested on the versions in the last column, against PostgreSQL 17. Boot 3.5 is Spring Boot 3.5.16 with
Spring Framework 6.2.19 and Spring Data JDBC 3.5.13, Boot 4.2 is Spring Boot 4.2.1 with Spring Framework 7.1.1 and Spring
Data JDBC 4.2.1.

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| `save()` of an entity whose id the application sets, without `@Version` | Spring Data JDBC sees an id, runs an `UPDATE`, which changes no row, and returns the entity: nothing is written, and there is no error | `JdbcAggregateTemplate.insert` for new rows, or `Persistable` with `isNew()`, or `upsert` (Spring Boot 4.1+) | Boot 3.5, 4.2 |
| Records or Kotlin data classes, and the value of `save()` not used | The id and the version are only in the copy that `save()` returns. The original keeps `null`, and saving it again inserts a second row | `entity = repository.save(entity)` | Boot 3.5, 4.2 |
| A collection of children in an aggregate | Each `save()` of the root deletes all child rows and inserts them again, also when only the root changed: new ids, and the work grows with the collection | Keep collections small. A child that changes on its own is an aggregate of its own | Boot 3.5, 4.2 |
| An entity of another aggregate as a field, such as `Customer customer` in an order | Spring Data JDBC makes it part of this aggregate: it inserts it with a back reference, `column "purchase_order" of relation "customer" does not exist`, or deletes it with the order when the column exists | `AggregateReference<Customer, Long> customerId`, or `Long customerId` | Boot 3.5, 4.2 |
| Upper-case names in `@Table` or `@Column`, such as `@Table("INVOICE")`, on PostgreSQL | Spring Data JDBC quotes the names, and PostgreSQL stores unquoted names in lower case: `relation "INVOICE" does not exist` | Write the names in lower case, as the database stores them | Boot 3.5, 4.2 |
| `@Query` that changes rows, without `@Modifying` | `No results were returned by the query.` | Add `@Modifying` | Boot 3.5, 4.2 |
| `single()` on a SQL `NULL`, such as `min()` or `max()` over no rows | `JdbcClient` fails with `Result value is null but no null value expected`. `JdbcTemplate.queryForObject` returns `null`. `optional()` is empty for no row and for `NULL` alike | `coalesce(..., 0)` in the SQL, or `optional()` | Boot 3.5, 4.2 |
| `single()` or `queryForObject` with no row | `Incorrect result size: expected 1, actual 0` | `optional()` | Boot 3.5, 4.2 |
| A list for a positional `?`, such as `in (?)` | `JdbcTemplate`: `Can't infer the SQL type to use for an instance of`. `JdbcClient`: `Parameter expansion is only supported with named parameters` | A named parameter: `in (:ids)` | Boot 3.5, 4.2 |
| `in (:ids)` with more than 65,535 values on PostgreSQL | Spring expands the list into one parameter per value: `PreparedStatement can have at most 65,535 parameters` | `id = any(:ids)` with an array, one parameter: `.param("ids", ids.toArray(Long[]::new))` | Boot 3.5, 4.2 |
| `reWriteBatchedInserts=true` in the PostgreSQL URL | Batch updates return `-2` (`Statement.SUCCESS_NO_INFO`) for the rows the driver rewrote, such as `[-2, -2, 1]`, and code that checks for 1 fails | Do not check the counts of a batch for 1, or count the rows with a query | Boot 3.5, 4.2 |
| Rows mapped into a record, and a column missing in the `select` | `query(Record.class)` fails with `The column name name was not found in this ResultSet.` A class with setters gets `null` for the missing column, without an error | Select each column, with the name of the property (`customer_name` maps to `customerName`) | Boot 3.5, 4.2 |
| `fetchSize` outside a transaction on PostgreSQL | The driver reads all rows into memory anyway | Stream in a transaction | PostgreSQL JDBC documentation |
