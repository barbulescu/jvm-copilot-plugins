# Design rules for Spring Boot

Each rule has a check you can apply to real code, and a limit that says when to leave the code alone.

## Single responsibility

| Class | Its one job | Signs that it does more |
|---|---|---|
| Controller | Translate HTTP to a call and back | `if` with a business rule, a repository, `@Transactional`, a loop with calculations |
| Service | Carry out one use case: load, decide, save, announce | `HttpServletRequest`, `ResponseEntity`, SQL, HTML, more than about five dependencies |
| Domain class | Business rules and their data | Spring annotations, injected services |
| Repository | Load and store | Business decisions, calls to other systems |
| `@Configuration` class | Create the beans of one topic | Beans for security, JSON and messaging together |

**Check:** finish the sentence "this class changes when ...". `OrderService` with `create`, `cancel`, `export`,
`sendReminder` and `importFromCsv` has five answers. Split it by use case: `PlaceOrder`, `CancelOrder`, `ExportOrders`.

```java
// boot: 3.0
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.time.Clock;
import java.time.Instant;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

record PlaceOrderRequest(@NotBlank String product, @Positive int quantity) {}

record OrderResponse(String id, String product) {}

// Changes when the HTTP interface changes.
@RestController
class OrderController {
    private final PlaceOrder placeOrder;

    OrderController(PlaceOrder placeOrder) {
        this.placeOrder = placeOrder;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    OrderResponse place(@Valid @RequestBody PlaceOrderRequest request) {
        Order order = placeOrder.place(request.product(), request.quantity());
        return new OrderResponse(order.id(), order.product());
    }
}

// Changes when the steps of placing an order change.
@Service
class PlaceOrder {
    private final Orders orders;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    PlaceOrder(Orders orders, ApplicationEventPublisher events, Clock clock) {
        this.orders = orders;
        this.events = events;
        this.clock = clock;
    }

    @Transactional
    public Order place(String product, int quantity) {
        Order order = orders.save(Order.create(product, quantity, clock.instant()));
        events.publishEvent(new OrderPlaced(order.id()));
        return order;
    }
}

// Changes when the rules for an order change. It needs no Spring, so its tests need none either.
record Order(String id, String product, int quantity, Instant placedAt) {
    static Order create(String product, int quantity, Instant now) {
        if (quantity > 100) {
            throw new OrderTooLarge(quantity);
        }
        return new Order(java.util.UUID.randomUUID().toString(), product, quantity, now);
    }
}

class OrderTooLarge extends RuntimeException {
    OrderTooLarge(int quantity) {
        super("At most 100 pieces per order, not " + quantity);
    }
}

interface Orders {
    Order save(Order order);
}

record OrderPlaced(String orderId) {}

// Runs after the commit. Placing an order does not know that mails exist.
@Component
class OrderMails {
    @TransactionalEventListener
    void confirm(OrderPlaced event) {
        // send the mail
    }
}

@RestControllerAdvice
class OrderErrors {
    @ExceptionHandler
    ProblemDetail tooLarge(OrderTooLarge problem) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, problem.getMessage());
    }
}
```

**Limit:** for plain reading and saving without rules, a controller with a repository can be enough. A service that only
passes calls on adds nothing. Add it with the first rule.

## High cohesion

- **Package by feature:** `order` contains its controller, service, entity and repository. Classes stay package-private,
  so the compiler stops other features from using them. Before 3.0, methods with `@Transactional` must still be public.
- **One `@ConfigurationProperties` record for each feature,** next to the code that uses it. No global `AppProperties`,
  and no `@Value` for related values in several classes. Add `@Validated`, so that a wrong value stops the start.
- **No `common`, `util` or `base` package that everything needs.** Such a package changes for every reason.

**Limit:** an existing project has a layout already. Follow it, and suggest a change separately.

## Low coupling

- **Constructor injection only.** The constructor shows the dependencies, the fields can be `final`, and tests need no
  Spring. `@Autowired` is not needed on a single constructor.
- **More than about five dependencies** mean too many responsibilities. Splitting the class is the fix. A facade that
  bundles them only hides it.
- **Do not break a cycle with `@Lazy` or a setter.** Two beans that need each other are one responsibility, or miss a
  third bean.
- **Never use another feature's repository or tables.** Call its service, or listen to its events.
- **One home for each piece of knowledge.** A rule such as `previousOrders >= 3`, what a status value means, a format:
  one method or type owns it, and every other place calls it. Two copies are coupled without an import: no tool sees
  it, and the next change updates one of them.
- **Strong coupling inside a feature, a contract between features.** The classes of one feature may share their model.
  Another feature gets a small type with only what it needs, so that the model can change. The `clean-design` plugin
  has the moves for code that already leaks.
- **Do not return or accept JPA entities in controllers.** The API would change with every column, and clients could set
  fields such as `role`. Use records for requests and responses.
- **Events** remove a dependency when the sender does not care about the result. They are lost when the application
  stops at the wrong moment. If that is not acceptable, save them in the same transaction (outbox, or Spring Modulith).
- **No `ApplicationContext.getBean()`** and no static access to beans.
- **Wrap external systems** in one class with your own types. Their JSON must not spread through the code.

Rules like these can be tested: use the `architecture-tests` plugin, if it is installed.

**Limit:** do not add an interface for every service. `OrderService` with a single `OrderServiceImpl` is noise. An
interface helps at a boundary, such as a payment provider, or when there are two implementations.

## Transactions

- Put `@Transactional` on the use case, not on the controller and not on each repository call. What must succeed
  together belongs together.
- **No HTTP calls, mails or messages inside a transaction.** They hold the database connection, and they cannot be
  rolled back.
- Use `readOnly = true` for use cases that only read.
- Keep the transaction small for large imports: one for each block, and make a restart possible.

## Configuration and secrets

- Choose beans by property or by condition, not with `if` on profile names in the code.
- Do not use profiles for features. `application-prod.yml` contains addresses and sizes, not behavior.
- **No secrets in the repository,** also not for test systems. Read them from the environment or a secret store.
- Expose only the actuator endpoints that are needed, and protect them. Never `include: "*"` on a public port.

## Errors

- Translate exceptions to HTTP in one `@RestControllerAdvice` for each feature, or one for the application. Services
  throw their own exceptions and know no status codes.
- Do not send internal messages, class names or SQL to the client. Log them with an id instead.

## Tests

Use the first one that can show the problem:

| Test | For | Cost |
|---|---|---|
| Plain JUnit, objects created with `new` | Rules and services | Milliseconds |
| Slice: `@WebMvcTest`, `@DataJpaTest`, `@JsonTest`, `@RestClientTest` | Mapping, validation, security rules, queries, JSON | One small context |
| `@SpringBootTest` with Testcontainers | Wiring, transactions, migrations | One large context |

- **Test queries against the real database type** with Testcontainers, not against H2.
- Spring keeps a context and reuses it for tests with the same setup. Each different set of `@MockitoBean`, profiles or
  properties starts a new one. Share one base setup, and avoid `@DirtiesContext`.
- If a service needs six mocks, the problem is the service.

## Refactor safely

1. Have tests for the current behavior first, on the level of the HTTP interface or the use case. They survive the change.
2. Make one kind of change at a time, with a passing build in between.
3. Keep refactoring apart from behavior changes and from version upgrades.
4. Ask before you change the API, the database schema, a message format or a property name.
