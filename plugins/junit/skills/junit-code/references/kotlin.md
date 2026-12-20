# JUnit in Kotlin

The features by version are in [features.md](features.md). The comment `// junit: 5.12` at the start of an example is the first
version that it works with. JUnit 6 needs Kotlin 2.2.

## Traps

All of these compile. Tested with JUnit 5.4 to 6.1, if no other version is given:

| Code | What really happens |
|---|---|
| `@Test fun rejects() = assertThrows<X> { ... }` | **Never runs,** because the function returns the exception |
| `@Test fun saves() = runBlocking { ... }`, when the last line has a value | **Never runs.** The same with `assertDoesNotThrow { ... }`, `apply { ... }`, and `assertNotNull` or `assertFailsWith` from `kotlin.test` |
| `@Test suspend fun saves()` before JUnit 6.0 | **Never runs** |
| `@Nested class WhenEmpty` without `inner` | **Never runs** as part of the outer class. A nested class in Kotlin is `static` |
| `@BeforeAll fun start()` in a `companion object` without `@JvmStatic` | **Never called** |
| `@MethodSource` with a function in a `companion object` without `@JvmStatic` | Fails: "Could not find factory method" |
| `@RegisterExtension val server = ...` before JUnit 5.8 | Fails, and on 5.4 it is ignored. Add `@JvmField` |
| `class ReportTest(@TempDir val folder: Path)` | Works up to Kotlin 2.3. **From Kotlin 2.4 it fails,** because the annotation also goes to the `final` field. Write `@param:TempDir` |
| Default value for a parameter of a `@ParameterizedTest` | Not used. JUnit needs an argument for each parameter |
| `value class` as a parameter, with objects from `@MethodSource` | Fails. Pass the inner value, and create the object in the test |
| `import org.junit.jupiter.api.Assertions.assertNotNull` | Works, but without a smart cast. Import `org.junit.jupiter.api.assertNotNull`, from 5.12 |
| `internal fun` as a test | Runs, but reports show a name such as `saves$main` |

**The simple rule: give every test a body in braces.** Use `=` only with `runTest { ... }` or `runBlocking<Unit> { ... }`. To find
the others, look at each result:

```bash
grep -rnE -A3 '@(Test|ParameterizedTest|RepeatedTest)' --include='*.kt' . | grep -E 'fun .*\) *=' | grep -vE 'runTest|<Unit>'
```

## Assertions and names

```kotlin
// junit: 5.12
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertNotNull
import org.junit.jupiter.api.assertThrows

data class Line(val product: String, val quantity: Int)

class Cart {
    private val lines = mutableMapOf<String, Line>()

    fun add(product: String, quantity: Int) {
        require(quantity > 0) { "quantity must be positive: $quantity" }
        val before = lines[product]?.quantity ?: 0
        lines[product] = Line(product, before + quantity)
    }

    fun find(product: String): Line? = lines[product]
}

// Simple removes the "()" after each name.
@DisplayNameGeneration(DisplayNameGenerator.Simple::class)
class CartTest {
    private val cart = Cart()

    @Test
    fun `rejects quantity zero`() {
        val problem = assertThrows<IllegalArgumentException> { cart.add("pen", 0) }

        assertEquals("quantity must be positive: 0", problem.message)
    }

    @Nested
    inner class `with one pen` {
        init {
            cart.add("pen", 1)
        }

        @Test
        fun `adds the same product to one line`() {
            cart.add("pen", 2)

            val line = cart.find("pen")
            assertNotNull(line)
            // No "!!" needed after assertNotNull.
            assertAll(
                { assertEquals("pen", line.product) },
                { assertEquals(3, line.quantity) },
            )
        }
    }
}
```

- Use one assertion library. `kotlin.test` has the message last too, and works on all platforms. Follow the project.
- Compare data classes as a whole: `assertEquals(Line("pen", 3), line)`. The message then shows all properties.

## Test data

Parameters with default values replace builders. A test names only what matters to it:

```kotlin
// junit: 5.8
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.api.io.TempDir

data class Order(val id: String, val quantity: Int, val express: Boolean)

fun anOrder(id: String = "order-1", quantity: Int = 1, express: Boolean = false) = Order(id, quantity, express)

fun shippingCost(order: Order): Int = if (order.express) 10 else order.quantity

class RecordingServer : BeforeEachCallback {
    val requests = mutableListOf<String>()

    override fun beforeEach(context: ExtensionContext) = requests.clear()
}

class ShippingTest {
    // Before 5.8, this needs @JvmField.
    @RegisterExtension
    val server = RecordingServer()

    @TempDir
    lateinit var folder: Path

    @Test
    fun `express has a fixed price`() {
        assertEquals(10, shippingCost(anOrder(express = true)))
    }

    @Test
    fun `starts clean`() {
        assertTrue(started)
        assertTrue(server.requests.isEmpty())
        assertTrue(Files.isDirectory(folder))
    }

    companion object {
        private var started = false

        @BeforeAll
        @JvmStatic
        fun start() {
            started = true
        }
    }
}
```

`@TestInstance(PER_CLASS)` avoids the `companion object` and `@JvmStatic`: `@BeforeAll` and the functions for `@MethodSource` can
then be normal functions. **Limit:** all tests share the properties, so do not use it when a property can change.

## Parameterized and dynamic tests

A `data class` is a good `@ParameterizedClass`. From 5.13, a `Sequence` is enough for `@MethodSource` and `@TestFactory`:

```kotlin
// junit: 5.13
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.params.ParameterizedClass
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource

@ParameterizedClass
@CsvSource("1, 2", "2, 4")
data class DoublingTest(val input: Int, val expected: Int) {
    @Test
    fun doubles() {
        assertEquals(expected, input * 2)
    }
}

class PrimesTest {
    @ParameterizedTest
    @MethodSource("primes")
    fun `has no divisor`(prime: Int) {
        assertTrue((2 until prime).none { prime % it == 0 })
    }

    @TestFactory
    fun squares() = sequenceOf(1 to 1, 2 to 4).map { (input, expected) ->
        dynamicTest("$input squared") { assertEquals(expected, input * input) }
    }

    companion object {
        @JvmStatic
        fun primes() = sequenceOf(2, 3, 5)
    }
}
```

**Text blocks in `@CsvSource` start and end directly at the quotes.** Kotlin keeps the line break after the opening quotes and the
spaces before the closing ones. The spaces become an extra row with `null`. With headers, the line break works up to 5.14, and from
6.0 the test fails with "exceeds the number of supplied headers". `trimIndent()` does not compile in an annotation.

```kotlin
// junit: 5.8
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class AreaTest {
    @ParameterizedTest
    @CsvSource(useHeadersInDisplayName = true, textBlock = """WIDTH, HEIGHT, AREA
        1,     2,      2
        3,     4,      12""")
    fun `multiplies width and height`(width: Int, height: Int, area: Int) {
        assertEquals(area, width * height)
    }
}
```

## Coroutines

Use `runTest` from `kotlinx-coroutines-test`. It skips delays and finds coroutines that never finish. `runBlocking<Unit>` waits
for real. `assertThrows` accepts `suspend` calls from 5.7:

```kotlin
// junit: 5.7
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

suspend fun load(id: Int): String {
    delay(1)
    require(id > 0) { "unknown: $id" }
    return "user-$id"
}

class LoadTest {
    @Test
    fun `loads a user`() = runBlocking<Unit> {
        assertEquals("user-1", load(1))
    }

    @Test
    fun `rejects an unknown user`() = runBlocking<Unit> {
        val problem = assertThrows<IllegalArgumentException> { load(0) }

        assertEquals("unknown: 0", problem.message)
    }
}
```

From 6.0, test and lifecycle methods can be `suspend`. This needs `kotlin-reflect` **and** `kotlinx-coroutines-core` in the test class
path, otherwise the tests of the whole class do not run. It does not skip delays, so `runTest` is still better for code with delays.

```kotlin
// junit: 6.0
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SuspendTest {
    private var state = ""

    @BeforeEach
    suspend fun open() {
        delay(1)
        state = "open"
    }

    @Test
    suspend fun `is open`() {
        delay(1)
        assertEquals("open", state)
    }
}
```

## Mocks

- Use what the project has: MockK, or Mockito with `mockito-kotlin`.
- **`any()` from plain Mockito returns `null`.** For a Kotlin parameter that is not nullable, this fails with "any(...) must not be
  null", and the next test can fail too. Use the functions of `mockito-kotlin`, or pass a real value: data classes have `equals`.
- Mockito 5 can mock final classes, so no class needs `open` for that. Before, it needs `mockito-inline`.
- `when` is a keyword: write `` `when`(...) `` or `whenever(...)` from `mockito-kotlin`.

## With Spring

Tested with Spring Boot 3.5 and 4.2. See also [spring.md](spring.md).

| Code | Result |
|---|---|
| `class OrderTest(@Autowired private val orders: Orders)` | Works. The usual way |
| `class OrderTest(private val orders: Orders)` | Fails, unless the mode is `ALL` |
| `class OrderTest(@Autowired private val orders: Orders, @param:TempDir private val folder: Path)` | Works |
| `@MockitoBean lateinit var orders: Orders` | Works |
| `class OrderTest(@MockitoBean private val orders: Orders)` | Works on 4.2 |
| `@ParameterizedTest fun ships(country: String, @Autowired shipping: Shipping)` | Works. Values first, then beans |
