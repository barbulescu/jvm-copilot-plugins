# Pitfalls of custom JFR events

Each row was tested on the JDKs of its last cell, 8u492, 11, 17, 21 and 25, or with Kotlin 2.5 on JDK 25. None of them
fails at compile time, and only one logs anything.

## Fields

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A field of type `Long`, `Integer`, `Instant`, `UUID`, an enum, a `List` or `Object` | The field is not in the recording: `jfr print` shows the event without it, `getValue` throws `IllegalArgumentException` | `long`, `int`, and `String` for the rest; `Instant` as `long` with `@Timestamp` | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| A field named `duration` or `startTime` | `commit()` returns without an error and the event is never recorded; the JFR log has `Duplicate field name "duration"`. On JDK 8 and 11 the whole recording file has 0 bytes | Another name, such as `took` or `requestedAt` | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| `@Timespan` without a unit on a field with milliseconds | 5 ms shows as `0.000005 ms` (JDK 25) or `0.005 us` (JDK 8) | `@Timespan(Timespan.MILLISECONDS)`, or store nanoseconds | JDK 8, JDK 25 |
| No `@Name` | The name is the binary class name, such as `com.acme.Probe$Unnamed`: settings and queries break with each rename | `@Name("com.acme.OrderPlacement")` | JDK 8, JDK 25 |

## Kotlin

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A property of type `Long?` or `Int?` | A `java.lang.Long` field: left out without an error | `var amount: Long = 0` | Kotlin |
| A property of type `kotlin.time.Duration` | A `long` field without a unit and with Kotlin's internal value: `500000000` for 250 ms | A `Long` with `inWholeNanoseconds` and `@Timespan(Timespan.NANOSECONDS)` | Kotlin |
| A property named `duration` | As in Java: the event is never recorded | Another name | Kotlin |

## Timing and committing

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `commit()` without `begin()` | The event has no duration, also when the work took 30 ms; with a `@Threshold` it is never recorded | `begin()` before the work | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| `shouldCommit()` before `end()` with a `@Threshold` | `false`, also after 80 ms with a threshold of 50 ms: the event is never recorded | `end()`, then `shouldCommit()` | JDK 8, JDK 25 |

## Tests

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A `RecordingStream` closed right after the code under test | `onEvent` got 0 of 10 events: they were still in the buffers | `stream.stop()` before `close()` on JDK 20 and later; `Recording`, `dump` and `RecordingFile` on JDK 17 and older | JDK 17, JDK 21, JDK 25 |
| An event with a `@Threshold` in a test | A fast run is under the threshold and the test fails now and then | `enable(...).withoutThreshold()` in the test | JDK 25 |
