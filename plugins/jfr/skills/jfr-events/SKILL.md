---
name: jfr-events
description: Write custom Java Flight Recorder events in Java and Kotlin on JDK 8 to 25 - a stable @Name, labels, categories, units with @Timespan, @DataAmount and @Timestamp, begin, end, shouldCommit and commit, thresholds, stack traces, periodic events, @Throttle and @Contextual of JDK 25, Spring's FlightRecorderApplicationStartup for startup steps, and tests that assert events with RecordingStream or Recording and that every field is recorded. Knows the traps, each tested - fields of type Long, Integer, Instant, UUID, enum or List left out without an error, Kotlin Long? and kotlin.time.Duration, a field named duration that stops the event from being recorded at all, commit without begin, @Timespan without a unit that shows 5 ms as 5 ns, no @Name, RecordingStream.close() that drops the last events before JDK 20. Use when adding, reviewing or testing custom JFR events or Spring startup recording. For starting recordings, use jfr-record; for reading them, use jfr-analyze.
---

# Write custom JFR events

**JFR drops what it cannot record without telling you.** A field of type `Long`, `Instant` or `UUID` is not in the
recording, a field named `duration` stops the whole event, and an event without `begin()` has no duration. Every
event gets a test that it is recorded with all its fields. The code is in `references/patterns.md`, the traps in
`references/pitfalls.md`.

## Rules

- **Fields are primitives, `String`, `Thread` or `Class`:** convert the rest: `Instant` to `long` with
  `@Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)`, `Duration` to `long` nanoseconds with `@Timespan`, `UUID` and enums
  to `String`, `Long` to `long`.
- **Give every event a `@Name` in your own namespace,** `com.acme.OrderPlacement`: without it the name is the class
  name, and a refactoring breaks every setting, view and query that names it.
- **Give every number its unit:** `@Timespan(Timespan.MILLISECONDS)`, `@DataAmount`, `@Percentage`. `@Timespan`
  alone means nanoseconds.
- **`begin()` before the work, `end()` after, then `shouldCommit()` before computing the fields, then `commit()`.**
  `shouldCommit()` is `false` when no recording wants the event or the duration is under the threshold.
- **Never name a field `duration`, `startTime`, `eventThread` or `stackTrace`:** JFR has them already. The event is
  never recorded, and on JDK 8 and 11 the whole recording is empty.
- **One event per operation, not per row:** each committed event takes time and space in the recording. Use
  `@Threshold` for duration events, `@StackTrace(false)` for frequent ones, `@Throttle` on JDK 25.
- **Test that the event is recorded with every field,** see the test in `references/patterns.md`.

## 1. Find the state

| What | Where |
|---|---|
| JDK | `release` of the build: `jdk.jfr` exists from JDK 11 and in JDK 8 from 8u262; `@Throttle`, `@Contextual` from JDK 25 |
| Existing events | `extends Event`, `extends jdk.jfr.Event`, `FlightRecorder.addPeriodicEvent` |
| Spring | `setApplicationStartup`, `applicationStartup =` in `runApplication` |
| How they are read | settings, `jfr view` or JMC pages, dashboards that use the event names |

## 2. Choose

| Need | Use | JDK |
|---|---|---|
| Time a business operation | A duration event: `begin()`, `end()`, `commit()`, with `@Threshold` | 8u262 |
| Count or describe something that happened | An event with only `commit()` | 8u262 |
| A value every few seconds, such as a queue depth | `@Period` and `FlightRecorder.addPeriodicEvent`, removed again at shutdown | 8u262 |
| Many events a second | `@StackTrace(false)`, a threshold, `@Throttle("100/s")` | 25 for `@Throttle` |
| See the request or trace id on the JDK's own events | A duration event with a `@Contextual` field around the request | 25 |
| Why Spring starts slowly | `FlightRecorderApplicationStartup` | Spring Framework 5.3 |
| Assert an event in a test | `RecordingStream` with `stop()`; `Recording` and `RecordingFile` before JDK 20 | 20; 8u262 |

## 3. Annotations

| Annotation | On | What it does |
|---|---|---|
| `@Name("com.acme.OrderPlacement")` | class | The name in settings, views and queries |
| `@Label`, `@Description` | class, field | The text in `jfr print`, `jfr view` and JMC |
| `@Category({"Acme", "Orders"})` | class | The tree in JMC and `jfr print --categories` |
| `@Threshold("10 ms")` | class | Only events at least this long; changeable per recording |
| `@StackTrace(false)` | class | No stack trace: cheaper |
| `@Enabled(false)` | class | Off until a setting enables it |
| `@Period("10 s")` | class | How often a periodic event runs |
| `@Throttle("100/s")` | class | At most this many per time unit, JDK 25 |
| `@Contextual` | field | Shown on the events that happen inside this one, on the same thread, JDK 25 |
| `@Timespan(Timespan.MILLISECONDS)` | `long` field | A duration; without a unit nanoseconds |
| `@Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)` | `long` field | A point in time |
| `@DataAmount`, `@Percentage`, `@Frequency`, `@Unsigned`, `@MemoryAddress` | number field | The unit for display |

## 4. Spring startup

`FlightRecorderApplicationStartup` of Spring Framework records each startup step as
`org.springframework.core.metrics.jfr.FlightRecorderStartupEvent`, with `name` such as `spring.beans.instantiate`,
`eventId`, `parentId` and `tags`. Set it before `run`, and record with a `duration` long enough for the startup, see
`references/patterns.md`. Tested on Spring Boot 3.5.16 and 4.2.1.

## Review

| Look for | Why |
|---|---|
| Fields of type `Long`, `Integer`, `Instant`, `Duration`, `UUID`, `BigDecimal`, an enum, a collection, Kotlin `Long?`, `kotlin.time.Duration` | Left out, or raw numbers without a unit |
| A field or Kotlin property `duration`, `startTime`, `eventThread`, `stackTrace` | The event is never recorded; on JDK 8 and 11 the recording is empty |
| `commit()` without `begin()` for something that takes time | Duration 0: the threshold drops it, and views show nothing |
| `long` fields with a time or a size and no unit annotation | Shown as plain numbers, or as nanoseconds |
| No `@Name`, or a name without a namespace | Changes with a refactoring |
| Expensive `toString()` or JSON before `commit()` without `shouldCommit()` | Paid also when nobody records |
| `addPeriodicEvent` without `removePeriodicEvent` | The hook and what it holds stay after a context restart or a test |
| A `RecordingStream` closed right after the code under test | The events of the last second are lost before JDK 20 |

## Verify

1. The test of `references/patterns.md` that every field is recorded passes for each event.
2. `jfr metadata --events com.acme.OrderPlacement recording.jfr` (JDK 17 and later) lists the fields with their units.
3. `jfr print --events com.acme.OrderPlacement` shows values with units, such as `12.5 ms` and `2.0 kB`.

## Sources

- [jdk.jfr.Event: supported field types](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/Event.html)
- [jdk.jfr package: annotations and settings](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/package-summary.html)
- [jdk.jfr.consumer.RecordingStream](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/consumer/RecordingStream.html)
- [Spring Boot: application startup tracking](https://docs.spring.io/spring-boot/reference/features/spring-application.html#features.spring-application.startup-tracking)
- [Spring Framework: FlightRecorderApplicationStartup](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/core/metrics/jfr/FlightRecorderApplicationStartup.html)
