---
name: jfr-analyze
description: Analyse Java Flight Recorder recordings from JDK 8 to 25 - from the question to the answer with jfr summary, jfr view and jcmd JFR.view of JDK 21 and later, jfr print with filters and stack depth, jfr scrub, JMC and RecordingFile. Recipes for CPU hot spots, CPU-time sampling of JDK 25 on Linux, allocation, GC pauses, lock contention, file and socket latency, exceptions, pinned virtual threads, memory leaks, method timing of JDK 25, Spring startup and containers. Knows the traps, each tested - jfr print shows 5 frames, a recording of a killed JVM that the jfr of JDK 21 and 25 refuses and that of JDK 17 reads, exception-by-type that misses every exception before JDK 25 and counts about 40 of 1000 on JDK 25, pinned-threads empty from JDK 24 for synchronized, views empty because the settings did not record the event. Use when reading a .jfr file or explaining a slowdown, memory or contention from one. For making recordings, use jfr-record; for custom events, use jfr-events.
---

# Analyse JFR recordings

**An empty view does not mean no problem.** It may mean that the settings did not record the event, that it was
under the threshold, or that the JDK did not have it. Start from the question, check that the recording can answer
it, then go from a view to the events to the stack. The commands per question are in `references/recipes.md`, the
traps in `references/pitfalls.md`.

## Rules

- **Use the newest `jfr` you have:** the `jfr` of JDK 25 reads recordings of JDK 8 to 25, and `jfr view` needs JDK 21.
  The one exception is the repository of a killed JVM, see the pitfalls.
- **`jfr summary` first:** the time range, the JDK, and which events are there and how many.
- **Check the settings before concluding:** `jfr view active-settings` shows each event's threshold and whether it was
  on; a lock wait of 15 ms is not in a recording with a threshold of 20 ms.
- **One question, one view:** `hot-methods` for CPU, `allocation-by-site` for allocation, `contention-by-site` for
  locks, then `jfr print --events <type> --stack-depth 64` for the stacks behind a row.
- **Compare like with like:** two recordings of the same length, with the same settings and load, before and after.
- **Scrub before sharing:** see jfr-record.

## 1. Find the state

```bash
# jfr: state
jfr summary recording.jfr
jfr view jvm-information recording.jfr
jfr view active-settings recording.jfr
jfr view events-by-count recording.jfr
```

| What | Where |
|---|---|
| Time range and length | `Start` and `Duration` in `jfr summary` |
| JDK that recorded | `jvm-information`; it decides which events can be there, see jfr-record |
| Settings | `active-settings`: `default` or `profile`, thresholds, events switched on or off |
| Events and their counts | `jfr summary`, `events-by-count` |
| Truncated stacks | `"truncated": true` in `jfr print --json`; record with a higher `stackdepth` |

## 2. Choose

| Question | Start with | Then |
|---|---|---|
| Where does the CPU time go? | `jfr view hot-methods` | `jdk.ExecutionSample` stacks; `cpu-time-hot-methods` on JDK 25 on Linux |
| What allocates? | `jfr view allocation-by-site` | `allocation-by-class`, `jdk.ObjectAllocationSample` stacks |
| Are GC pauses long? | `jfr view gc-pauses` | `gc`, `heap-configuration`, `jdk.GarbageCollection` |
| Who waits for a lock? | `jfr view contention-by-site` | `jdk.JavaMonitorEnter` and `jdk.ThreadPark` stacks |
| Are file or network calls slow? | `jfr view latencies-by-type` | `file-reads-by-path`, `socket-reads-by-host` |
| How many exceptions, from where? | `jfr view exception-count` | `exception-by-type`, `exception-by-site` |
| Do virtual threads pin their carrier? | `jfr view pinned-threads` | `jdk.VirtualThreadPinned` stacks |
| What keeps memory alive? | `jfr view memory-leaks-by-class` | `jdk.OldObjectSample` with the path to the GC roots |
| How long does one method take? | `jfr view method-timing`, JDK 25 | `jdk.MethodTrace` |
| Why does Spring start slowly? | `jfr print --events FlightRecorderStartupEvent` | `class-loaders`, `longest-class-loading` |
| Is the container throttled? | `jfr view container-cpu-throttling` | `container-memory-usage`, `container-configuration` |

The `jdk.*` events are in `jfr print --events <name>`; the views are in `jfr help view` for the JDK at hand.

## 3. Tools

| Tool | JDK | Use it for |
|---|---|---|
| `jfr summary`, `jfr print`, `jfr metadata` | 8u262 | Counts, events as text, XML or JSON, the fields of each event |
| `jfr view`, `jcmd <pid> JFR.view` | 21 | Tables per question, on a file or on a running JVM |
| `jfr scrub` | 21 | A copy without some events, threads or categories |
| `jfr print --exact` | 25 | Timestamps and numbers with full precision |
| JDK Mission Control | any | Flame graphs, the automated analysis, browsing by thread and time |
| `RecordingFile` in Kotlin or Java | 8u262 | Your own aggregation, filters by thread, time or field; see `references/recipes.md` |

## 4. From a view to the cause

1. `jfr view --width 200 hot-methods recording.jfr`: the top frames, such as `com.acme.Prices.recalculate(Order)`.
2. `jfr print --events jdk.ExecutionSample --stack-depth 64 recording.jfr`: the stacks around that frame, to find the
   caller that runs it too often.
3. `jfr view --verbose hot-methods recording.jfr` shows the query behind the view, to change the grouping.
4. Change the code, record again with the same settings and load, and compare the same view.

## Verify

1. The answer names the view or event and the rows that show it, with the settings of the recording.
2. A view without rows is explained: event off, under the threshold, not in that JDK, or really nothing there.
3. A second recording after the change shows the difference in the same view.

## Sources

- [The jfr command: print, view, summary, metadata, scrub](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jfr.html)
- [The jcmd command: JFR.view](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jcmd.html)
- [jdk.jfr.consumer: RecordingFile and RecordedEvent](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/consumer/package-summary.html)
- [JDK Mission Control](https://adoptium.net/jmc)
- JEPs: [491 Synchronize Virtual Threads without Pinning](https://openjdk.org/jeps/491),
  [509 CPU-Time Profiling](https://openjdk.org/jeps/509), [518 Cooperative Sampling](https://openjdk.org/jeps/518),
  [520 Method Timing and Tracing](https://openjdk.org/jeps/520)
