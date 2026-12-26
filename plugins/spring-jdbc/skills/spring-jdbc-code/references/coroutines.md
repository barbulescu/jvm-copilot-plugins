# Transactions with Kotlin coroutines, and a second DataSource

Each row was tested against PostgreSQL 17 on Spring Boot 3.5.16 (Boot 3.5: Kotlin 1.9.25, kotlinx.coroutines 1.8.1) and
4.2.1 (Boot 4.2: Kotlin 2.4.21, kotlinx.coroutines 1.11.0), with a Hikari pool of 2 connections.

**A JDBC transaction belongs to a thread.** `DataSourceTransactionManager` binds the connection to the thread that began
the transaction. Code on another thread, in `withContext`, `async` or after a suspension, does not see it.

## Rules

- **Keep `@Transactional` on functions without `suspend`,** and call them from a coroutine in
  `withContext(Dispatchers.IO) { ... }`. Inside, no `launch`, `async` or `withContext`.
- **Call other services before the transaction, not in it:** in parallel with `coroutineScope` and `async`, then write
  the result in a short transaction.
- **Limit parallel JDBC calls to the pool:** `Dispatchers.IO.limitedParallelism(n)` with `n` the
  `maximum-pool-size`, see the coroutine page of kotlin-code.
- **A second database gets `@Bean(defaultCandidate = false)` and a `@Qualifier`** (Spring Framework 6.2, Spring Boot 3.4
  and later). Spring Boot's own `DataSource` stays the one that everything else uses.

```kotlin
// coroutines: outside
suspend fun placeOrder(order: Order): Long {
    val (price, stock) = coroutineScope {
        val price = async(Dispatchers.IO) { pricing.price(order.sku) }
        val stock = async(Dispatchers.IO) { warehouse.reserve(order.sku) }
        price.await() to stock.await()
    }
    return withContext(Dispatchers.IO) {
        transactions.execute { orders.insert(order, price, stock) }!!
    }
}
```

```kotlin
// coroutines: second datasource
@Configuration(proxyBeanMethods = false)
class ReportingDataSourceConfiguration {
    @Qualifier("reporting")
    @Bean(defaultCandidate = false)
    @ConfigurationProperties("app.reporting.datasource")
    fun reportingDataSource(): HikariDataSource = DataSourceBuilder.create().type(HikariDataSource::class.java).build()
}
```

The properties of this pool are those of Hikari: `app.reporting.datasource.jdbc-url`, `username`, `password`,
`maximum-pool-size`.

## Traps

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `@Transactional` on a `suspend` function, with JDBC | No transaction: `isActualTransactionActive()` is `false` in the function, each statement commits on its own, and nothing is rolled back when it fails | A `@Transactional` function without `suspend`, called in `withContext(Dispatchers.IO)`, or `TransactionTemplate` there. `@Transactional` on `suspend` works only with a `ReactiveTransactionManager`, such as R2DBC | Boot 3.5, Boot 4.2 |
| A statement in `withContext(Dispatchers.IO)` or `async` inside a `@Transactional` function | It runs on another connection, outside the transaction: the rollback does not undo it | Run each statement of the transaction on its thread | Boot 3.5, Boot 4.2 |
| Such a statement on a row that the transaction has changed | It waits for the lock of its own transaction: forever, or until `lock_timeout` ends it with `canceling statement due to lock timeout` | Run each statement of the transaction on its thread | Boot 3.5, Boot 4.2 |
| Calls to other services inside a transaction, also in parallel | The transaction holds its connection during the calls: with 2 connections and two calls of one second, 2 of 4 requests at the same time fail with `Could not open JDBC Connection for transaction`. With the calls before a short transaction, all 4 pass | The calls first, then `TransactionTemplate` | Boot 3.5, Boot 4.2 |
| A second `DataSource` bean | Spring Boot's `DataSource` backs off without an error: `spring.datasource.*` is ignored, and `JdbcClient` and the transaction manager use the second database | `@Bean(defaultCandidate = false)` and a `@Qualifier` | Boot 3.5, Boot 4.2 |
| `app.datasource.url` for a second `HikariDataSource`, as in the Spring Boot how-to | The application starts. The first connection fails: `dataSource or dataSourceClassName or jdbcUrl is required.` | `app.datasource.jdbc-url` | Boot 3.5, Boot 4.2 |

## Sources

- [Spring Boot: configure two DataSources](https://docs.spring.io/spring-boot/how-to/data-access.html#howto.data-access.configure-two-datasources)
