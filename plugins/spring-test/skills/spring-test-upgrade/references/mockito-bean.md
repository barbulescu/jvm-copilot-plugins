# From @MockBean to @MockitoBean

`@MockitoBean` and `@MockitoSpyBean` come with Spring Framework 6.2, in Spring Boot 3.4. Spring Boot 3.4 deprecates
`@MockBean` and `@SpyBean`, and Spring Boot 4.0 removes them. Make this change on Spring Boot 3.4 or 3.5, and run the
tests, before the upgrade to Spring Boot 4.

## Replace

| Spring Boot up to 3.5 | Spring Boot 3.4+ |
|---|---|
| `org.springframework.boot.test.mock.mockito.MockBean` | `org.springframework.test.context.bean.override.mockito.MockitoBean` |
| `org.springframework.boot.test.mock.mockito.SpyBean` | `org.springframework.test.context.bean.override.mockito.MockitoSpyBean` |
| `org.springframework.boot.test.mock.mockito.MockReset` | `org.springframework.test.context.bean.override.mockito.MockReset` |
| `@MockBean(PaymentGateway.class)` or `@MockBean(classes = ...)` on the test class | `@MockitoBean(types = PaymentGateway.class)` on the test class or a composed annotation (Spring Boot 3.4.2+) |

`name`, `extraInterfaces`, `serializable` and `reset` keep their names. `answer` is `answers`, and `classes` is `types`.
Take care with `value`: in `@MockBean` it is the classes, in `@MockitoBean` the bean name. Both reset the mocks after each
test.

## Behaves differently

| Before | With `@MockitoBean` | Fix | Tested on |
|---|---|---|---|
| `@MockBean` on a field of a `@TestConfiguration` or `@Configuration` class replaced the bean | `@MockitoBean` there is ignored without a warning, and the tests get the real bean | Move the field to the test class, or declare `@MockitoBean(types = ...)` on the test class or a composed annotation that the test classes share | Boot 3.5, 4.2 |
| `@SpyBean` of a type without a bean created the bean and spied on it | The context does not start: `Unable to select a bean to wrap: there are no beans of type` | Spy on a bean that exists. If the test needs the object only, create it in the test | Boot 3.5, 4.2 |
| `@MockBean(Foo.class)` on the class | Does not compile before Spring Boot 3.4.2: `@MockitoBean` has no `types` attribute in Spring Framework 6.2.0 and 6.2.1 | Upgrade to Spring Boot 3.4.2 or newer, or declare a field | Spring Framework 6.2.0, 6.2.2 |

Search for the first row: a mock that is not used makes a test call the real system, or pass for the wrong reason.

```bash
grep -rlE "@(Test)?Configuration" src/test | xargs grep -l "@MockBean\|@SpyBean"
```
