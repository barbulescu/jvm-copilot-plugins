# A golden master, step by step

Each step ran with ApprovalTests 32.2.0, JUnit 6.1.3, pitest-maven 1.31.1 and pitest-junit5-plugin 1.2.3 on Java 25,
and the endpoint on Spring Boot 3.5.16 and 4.2.1.

## The legacy code

```java
// golden: shipping cost
package com.acme.legacy;

public class ShippingCost {
    public static String price(String country, int grams, boolean express) {
        double cost;
        if (country.equals("CH")) {
            cost = grams <= 500 ? 7.0 : grams <= 2000 ? 9.7 : 20.5;
        } else if (country.equals("DE") || country.equals("AT")) {
            cost = grams < 1000 ? 14.0 : 24.0;
        } else {
            if (grams > 30000) {
                throw new IllegalArgumentException("Too heavy: " + grams);
            }
            cost = 32.0 + grams / 1000 * 4.5;
        }
        if (express) {
            cost = cost * 1.5 + (country.equals("CH") ? 2 : 10);
        }
        return String.format("%.2f", cost);
    }
}
```

## A first golden master

Two weights that look typical:

```java
// golden: first test
package com.acme.legacy;

import org.approvaltests.Approvals;
import org.approvaltests.combinations.CombinationApprovals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShippingCostTest {
    @BeforeEach
    void allowRepeatedRuns() {
        Approvals.settings().allowMultipleVerifyCallsForThisClass();
    }

    @Test
    void prices() {
        CombinationApprovals.verifyAllCombinations(
            ShippingCost::price,
            new String[] {"CH", "DE", "US"},
            new Integer[] {100, 1500},
            new Boolean[] {false, true});
    }
}
```

The approved file has one line per combination, 12 in all; the first ones:

```text
[CH, 100, false] => 7.00
[CH, 100, true] => 12.50
[CH, 1500, false] => 9.70
[CH, 1500, true] => 16.55
```

PIT on `ShippingCost` with this test: `Generated 19 mutations Killed 15 (79%)`. The four survivors are
`ConditionalsBoundaryMutator` on `grams <= 500`, `grams <= 2000`, `grams < 1000` and `grams > 30000`: the golden master
would not notice if a boundary moved by one gram.

Without `allowMultipleVerifyCallsForThisClass`, the same test gets `Generated 19 mutations Killed 19 (100%)`: PIT runs the
test once per mutant in the same JVM, and from the second run on, ApprovalTests fails with
`ApprovalsDuplicateVerifyException` before it compares anything.

## The boundaries

Both sides of each condition:

```java
// golden: boundaries
            new Integer[] {0, 500, 501, 999, 1000, 1999, 2000, 2001, 30000, 30001},
```

The approved file now has 60 lines, among them:

```text
[CH, 500, false] => 7.00
[CH, 501, false] => 9.70
[DE, 999, false] => 14.00
[DE, 1000, false] => 24.00
[US, 30000, false] => 167.00
[US, 30001, false] => java.lang.IllegalArgumentException: Too heavy: 30001
```

PIT: `Generated 19 mutations Killed 19 (100%)`. The code can now be refactored.

## A Spring Boot endpoint

The controller returns a new id and the current time:

```java
// golden: controller
package com.acme.legacy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {
    record Line(String product, int quantity, String price) {}

    record Order(long id, String reference, Instant created, String customer, List<Line> lines) {}

    @GetMapping("/orders/{id}")
    Order order(@PathVariable long id) {
        List<Line> lines = List.of(new Line("Coffee", 2, "7.00"), new Line("Cake", 1, "6.25"));
        return new Order(id, UUID.randomUUID().toString(), Instant.now(), "Ada", lines);
    }
}
```

The test approves the body, with Gson as a test dependency. This is Spring Boot 4; on 3.5 import `WebMvcTest` from
`org.springframework.boot.test.autoconfigure.web.servlet`:

```java
// golden: endpoint
package com.acme.legacy;

import org.approvaltests.JsonApprovals;
import org.approvaltests.core.Options;
import org.approvaltests.scrubbers.DateScrubber;
import org.approvaltests.scrubbers.GuidScrubber;
import org.approvaltests.scrubbers.Scrubbers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@WebMvcTest(OrderController.class)
class OrderControllerApprovalTest {
    @Autowired
    MockMvcTester mvc;

    @Test
    void order() throws Exception {
        String body = mvc.get().uri("/orders/42").exchange().getResponse().getContentAsString();
        Options options = new Options().withScrubber(Scrubbers.scrubAll(
            new GuidScrubber(), DateScrubber.getScrubberFor("2026-12-24T10:15:30.123456Z")));
        JsonApprovals.verifyJson(body, options);
    }
}
```

`OrderControllerApprovalTest.order.approved.json`:

```json
{
  "id": 42,
  "reference": "guid_1",
  "created": "[Date1]",
  "customer": "Ada",
  "lines": [
    {
      "product": "Coffee",
      "quantity": 2,
      "price": "7.00"
    },
    {
      "product": "Cake",
      "quantity": 1,
      "price": "6.25"
    }
  ]
}
```
