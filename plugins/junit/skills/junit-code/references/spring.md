# JUnit with Spring

`@SpringBootTest` and the slice annotations, such as `@WebMvcTest`, register the `SpringExtension` themselves. Add
`@ExtendWith(SpringExtension.class)` only with plain `@ContextConfiguration`.

## Constructor injection

In an application, one constructor needs no `@Autowired`. **In a test, it does,** because JUnit creates the object and asks
Spring for the parameters. Tested with Spring Boot 2.7, 3.5 and 4.2:

| Code | Result |
|---|---|
| `OrderTest(Orders orders)` | Fails: "No ParameterResolver registered" |
| `@Autowired OrderTest(Orders orders)` | Works. Spring is now responsible for **all** parameters |
| `@Autowired OrderTest(Orders orders, TestInfo info)`, the same with `@TempDir` | Fails: "multiple competing ParameterResolvers" |
| `OrderTest(@Autowired Orders orders, TestInfo info)` | Works. Use this to combine Spring with others |
| `OrderTest(@Value("${limit}") int limit)` | Works |
| `@TestConstructor(autowireMode = ALL)` on the class | Like `@Autowired` on the constructor, with the same limit |
| `spring.test.constructor.autowire.mode=all` in `junit-platform.properties` | The same for all Spring tests. Other tests are not affected. Tested from 3.5 |
| `record OrderTest(@Autowired Orders orders)` | Works on 3.5 and 4.2, fails on 2.7 |
| `OrderTest(@MockitoBean Orders orders)` | Works on 4.2. Before that, use a field |
| `@BeforeAll static void load(@Autowired Orders orders)` | Works |

```java
@SpringBootTest
class PlaceOrderTest {
    private final PlaceOrder placeOrder;
    private final Path folder;

    PlaceOrderTest(@Autowired PlaceOrder placeOrder, @TempDir Path folder) {
        this.placeOrder = placeOrder;
        this.folder = folder;
    }
}
```

`@TempDir` in the constructor needs JUnit 5.12, so Spring Boot 3.5.

**Which one?** Follow the project. For a new one, set the property for all tests: then tests look like the application code.
Use `@Autowired` on each parameter where another extension is involved, and not together with the property.

**Limit:** `@Autowired` on fields is fine in tests. Do not rewrite existing tests only for this.

## Parameterized tests with beans

The values come first, then the beans, each with `@Autowired`:

| Code | Result |
|---|---|
| `@ParameterizedTest void ships(String country, @Autowired Shipping shipping)` | Works |
| `@ParameterizedTest void ships(@Autowired Shipping shipping, String country)` | Fails: "multiple competing ParameterResolvers" |
| `@ParameterizedClass` with `ShippingTest(String country, @Autowired Shipping shipping)` | Works, from JUnit 5.13 |
| `@ParameterizedClass` with `@Autowired` on the constructor, or with the mode `ALL` | Fails. Use `@Autowired` on the parameter, or `@Parameter` and `@Autowired` on fields |

## Transactions

`@Transactional` on a test rolls back its changes. This works only in the thread of the test:

- **`assertTimeoutPreemptively` runs the code in another thread. The changes are committed,** and other tests see them. The same
  applies to `@Timeout(threadMode = SEPARATE_THREAD)` and to your own threads. `assertTimeout` and the normal `@Timeout` are
  safe.
- With `@SpringBootTest(webEnvironment = RANDOM_PORT)`, the server has its own threads and transactions. Nothing is rolled back.
- A rollback hides errors that only appear at commit, such as violated constraints. Call `flush()` before you check, or test
  without the rollback.

## Old tests

`@RunWith(SpringRunner.class)` next to a Jupiter `@Test` is ignored. With `@SpringBootTest`, the test still works, so the
leftover is easy to miss. With plain `@ContextConfiguration`, all injected fields are `null`. Remove it, see `junit-upgrade`.
