# Spring test pitfalls

Each pitfall was tested on the versions in the last column. Boot 3.5 is Spring Boot 3.5.16 with Spring Framework 6.2.19,
Boot 4.2 is Spring Boot 4.2.1 with Spring Framework 7.1.1.

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| Test classes with different `@MockitoBean` fields, properties, profiles or imports | Each setup starts another application context, with its own pools, containers and caches. Classes with the same setup share one | One composed annotation for the shared setup, with the mocks on it as `@MockitoBean(types = ...)` | Boot 3.5, 4.2 |
| A `@Bean` method that returns `Mockito.mock(...)` | The mock lives as long as the context, and keeps its calls and stubs from test to test. The second test fails with `Wanted 1 time:` and `But was 2 times:`, or passes because of a stub from another test | `@MockitoBean`, which resets the mock after each test | Boot 3.5, 4.2 |
| `@MockitoBean` on a field of a `@TestConfiguration` or `@Configuration` class | Ignored without a warning: the tests get the real bean. `@MockBean` worked there | Put the field in the test class, or `@MockitoBean(types = ...)` on the test class or a composed annotation | Boot 3.5, 4.2 |
| `@MockitoSpyBean` for a type that has no bean | The context does not start: `Unable to select a bean to wrap: there are no beans of type`. `@SpyBean` created the bean | Spy on a bean that exists, or create the object in the test | Boot 3.5, 4.2 |
| Error responses tested with MockMvc | MockMvc does not forward errors to `/error`: the test sees the status with an empty body, where the application sends a JSON error with `status`, `error` and `path` | Test error bodies on a server, with `webEnvironment = RANDOM_PORT`. Or let the controller write the body, with `ProblemDetail` | Boot 3.5, 4.2 |
| `@AutoConfigureMockMvc(addFilters = false)` | The security filters do not run: an endpoint that answers 401 answers 200, and the tests do not see a broken security rule | Keep the filters, and authenticate in the test with `@WithMockUser` or `with(user(...))`, see `spring-security-code` | Boot 3.5, 4.2 |
| A context that does not start, used by several test classes | Only the first class shows the cause. The other classes fail with `ApplicationContext failure threshold (1) exceeded: skipping repeated attempt to load context for` | Read the first failure. `spring.test.context.failure.threshold` sets the number of attempts | Boot 3.5, 4.2 |
| `@Autowired MockMvc` in a `@SpringBootTest` without `@AutoConfigureMockMvc` | `No qualifying bean of type 'org.springframework.test.web.servlet.MockMvc'` | Add `@AutoConfigureMockMvc` | Boot 3.5, 4.2 |
| Message listeners and schedulers in contexts that the cache keeps | Before Spring Boot 4.0, the `SmartLifecycle` beans of a cached context keep running while other test classes run, so a listener of one context takes the messages that a test of another context waits for. From Spring Boot 4.0, unused contexts pause and start again when a test needs them | Keep the contexts few, and give each context its own queues or topics | Boot 3.5, 4.2 |
| `@DirtiesContext` to make a test pass | Each use starts a new context, and hides the state that leaks | Clean the data after the test, reset the state | Rule |
| `Thread.sleep` for asynchronous work | Slow, and fails on a slow machine | Awaitility: `await().atMost(Duration.ofSeconds(5)).untilAsserted(...)` | Rule |
