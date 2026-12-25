# Approval and snapshot tests

Each example ran with ApprovalTests 32.2.0, Selfie 3.1.2 and JUnit 6.1.3 on Java 25, in Maven and Gradle.

## Dependencies

```xml
<!-- approval: maven -->
<dependency>
  <groupId>com.approvaltests</groupId>
  <artifactId>approvaltests</artifactId>
  <version>32.2.0</version>
  <scope>test</scope>
</dependency>
<!-- For JSON text; Spring Boot manages its version -->
<dependency>
  <groupId>com.google.code.gson</groupId>
  <artifactId>gson</artifactId>
  <version>2.15.0</version>
  <scope>test</scope>
</dependency>
<!-- Selfie, if you use it -->
<dependency>
  <groupId>com.diffplug.selfie</groupId>
  <artifactId>selfie-runner-junit5</artifactId>
  <version>3.1.2</version>
  <scope>test</scope>
</dependency>
```

Fix the locale of the test JVM, so that numbers and dates print the same on every machine:

```xml
<!-- approval: maven locale -->
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <argLine>-Duser.language=en -Duser.country=US</argLine>
  </configuration>
</plugin>
```

With Gradle:

```kotlin
// approval: gradle
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.approvaltests:approvaltests:32.2.0")
    testImplementation("com.google.code.gson:gson:2.15.0")
    testImplementation("com.diffplug.selfie:selfie-runner-junit5:3.1.2")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
}
```

## Text with times and ids

The code under test prints a new id and the current time:

```java
// approval: receipt printer
package com.acme.shop;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public class ReceiptPrinter {
    public String print(String customer, Map<String, Integer> items) {
        StringBuilder out = new StringBuilder();
        out.append("Receipt ").append(UUID.randomUUID()).append('\n');
        out.append("Printed ").append(Instant.now()).append('\n');
        out.append("Customer: ").append(customer).append('\n');
        items.forEach((name, cents) -> out.append(String.format("%-10s %8.2f%n", name, cents / 100.0)));
        return out.toString();
    }
}
```

The scrubbers replace each id with `guid_1`, `guid_2` and so on, and each time with `[Date1]`, `[Date2]`; the same value
gets the same name. `DateScrubber.getScrubberFor` takes an example of the format:

```java
// approval: receipt test
package com.acme.shop;

import java.util.LinkedHashMap;
import java.util.Map;
import org.approvaltests.Approvals;
import org.approvaltests.core.Options;
import org.approvaltests.scrubbers.DateScrubber;
import org.approvaltests.scrubbers.GuidScrubber;
import org.approvaltests.scrubbers.Scrubbers;
import org.junit.jupiter.api.Test;

class ReceiptPrinterTest {
    @Test
    void printsTheItems() {
        Map<String, Integer> items = new LinkedHashMap<>();
        items.put("Coffee", 450);
        items.put("Cake", 625);
        Options options = new Options().withScrubber(Scrubbers.scrubAll(
            new GuidScrubber(), DateScrubber.getScrubberFor("2026-12-24T10:15:30.123456Z")));
        Approvals.verify(new ReceiptPrinter().print("Ada", items), options);
    }
}
```

The first run writes `ReceiptPrinterTest.printsTheItems.received.txt` next to the test:

```text
Receipt guid_1
Printed [Date1]
Customer: Ada
Coffee         4.50
Cake           6.25
```

## One file per parameter

Without a name for each parameter, the second invocation fails with `ApprovalsDuplicateVerifyException`. With
`withAdditionalInformation`, the files are `CustomerLabelTest.label.Ada.approved.txt` and
`CustomerLabelTest.label.Grace.approved.txt`:

```java
// approval: parameterized
package com.acme.shop;

import org.approvaltests.Approvals;
import org.approvaltests.core.Options;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CustomerLabelTest {
    @ParameterizedTest
    @ValueSource(strings = {"Ada", "Grace"})
    void label(String customer) {
        Approvals.verify("Customer: " + customer, new Options().forFile().withAdditionalInformation(customer));
    }
}
```

## JSON

`verifyJson` pretty-prints the text, so that a change shows as a change of one line. It needs Gson:

```java
// approval: json
package com.acme.shop;

import org.approvaltests.JsonApprovals;
import org.junit.jupiter.api.Test;

class CustomerJsonTest {
    @Test
    void customer() {
        JsonApprovals.verifyJson("{\"name\":\"Ada\",\"orders\":3}");
    }
}
```

The received file is `CustomerJsonTest.customer.received.json`:

```json
{
  "name": "Ada",
  "orders": 3
}
```

## Inline

The expected text stays in the test. On a difference, ApprovalTests writes `InlineLabelTest.received.txt`: the whole
test class with the new text block. Approve by moving it over `InlineLabelTest.java`:

```java
// approval: inline
package com.acme.shop;

import org.approvaltests.Approvals;
import org.approvaltests.core.Options;
import org.junit.jupiter.api.Test;

class InlineLabelTest {
    @Test
    void label() {
        var expected = """
            """;
        Approvals.verify("Customer: Ada", new Options().inline(expected));
    }
}
```

After the move, the text block reads:

```java
        var expected = """
            Customer: Ada
            """;
```

## Kotlin

The same API works from Kotlin. The files go next to the Kotlin source, and a name in backticks keeps its spaces:
`ReceiptKotlinTest.prints the items.approved.txt`.

```kotlin
// approval: kotlin
package com.acme.shop

import org.approvaltests.Approvals
import org.approvaltests.core.Options
import org.approvaltests.scrubbers.DateScrubber
import org.approvaltests.scrubbers.GuidScrubber
import org.approvaltests.scrubbers.Scrubbers
import org.junit.jupiter.api.Test

class ReceiptKotlinTest {
    private val scrubbed = Options().withScrubber(
        Scrubbers.scrubAll(GuidScrubber(), DateScrubber.getScrubberFor("2026-12-24T10:15:30.123456Z")),
    )

    @Test
    fun `prints the items`() {
        Approvals.verify(ReceiptPrinter().print("Ada", linkedMapOf("Coffee" to 450, "Cake" to 625)), scrubbed)
    }
}
```

## Selfie

`toBe_TODO()` and `toMatchDisk_TODO()` write the value when the test runs locally, and remove the `_TODO`:

```java
// selfie: java
package com.acme.shop;

import static com.diffplug.selfie.Selfie.expectSelfie;

import org.junit.jupiter.api.Test;

class LabelSelfieTest {
    @Test
    void inline() {
        expectSelfie("Customer: Ada").toBe_TODO();
    }

    @Test
    void disk() {
        expectSelfie("Customer: Grace").toMatchDisk_TODO();
    }
}
```

After one local run, the test reads `toBe("Customer: Ada")` and `toMatchDisk()`, and `LabelSelfieTest.ss` holds:

```text
╔═ disk ═╗
Customer: Grace
╔═ [end of file] ═╗
```

```kotlin
// selfie: kotlin
package com.acme.shop

import com.diffplug.selfie.Selfie.expectSelfie
import org.junit.jupiter.api.Test

class LabelKotlinSelfieTest {
    @Test
    fun `grace on disk`() {
        expectSelfie("Customer: Grace").toMatchDisk_TODO()
    }
}
```
