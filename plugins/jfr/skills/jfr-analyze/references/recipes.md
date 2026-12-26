# Recipes per question

Each command ran on recordings of a workload with a known hot method, allocation site, lock, exceptions and pinned
virtual thread, made on JDK 21 and 25, and found it; the `jfr print` ones also on JDK 8 and 11. `recording.jfr` is the
file, `<pid>` a running JVM.

## CPU

```bash
# jfr: cpu
jfr view --width 200 hot-methods recording.jfr
jfr print --events jdk.ExecutionSample --stack-depth 64 recording.jfr
jfr view thread-cpu-load recording.jfr
jfr view cpu-load recording.jfr
```

`hot-methods` counts the top frame of `jdk.ExecutionSample`, which samples only threads that run Java code: a thread
in native code shows up in `jdk.NativeMethodSample`, one that waits in neither. `cpu-load` separates the JVM from the
rest of the machine.

On JDK 25 on Linux, CPU-time sampling also counts native code and is more exact; it is experimental and off by default:

```bash
# jfr: cpu time
java '-XX:StartFlightRecording=filename=recording.jfr,jdk.CPUTimeSample#enabled=true' -jar app.jar
jfr view cpu-time-hot-methods recording.jfr
```

On macOS and Windows the JVM prints `CPU time method sampling not supported in JFR on your platform` and the view stays
empty.

## Allocation

```bash
# jfr: allocation
jfr view allocation-by-site recording.jfr
jfr view allocation-by-class recording.jfr
jfr print --events jdk.ObjectAllocationSample --stack-depth 64 recording.jfr
```

`jdk.ObjectAllocationSample` is not in JDK 8 and 11. For their recordings made with `profile`, read
`jdk.ObjectAllocationInNewTLAB` instead: `jfr print --events ObjectAllocationInNewTLAB recording.jfr`.

## GC

```bash
# jfr: gc
jfr view gc-pauses recording.jfr
jfr view gc recording.jfr
jfr view heap-configuration recording.jfr
jfr print --events jdk.GarbageCollection recording.jfr
```

## Locks

```bash
# jfr: locks
jfr view contention-by-site recording.jfr
jfr view contention-by-class recording.jfr
jfr print --events jdk.JavaMonitorEnter,jdk.ThreadPark --stack-depth 64 recording.jfr
```

`jdk.JavaMonitorEnter` is `synchronized`; `jdk.ThreadPark` is `ReentrantLock`, queues and pools. Both only from the
threshold of the recording, 20 ms in `default`.

## File and network

```bash
# jfr: io
jfr view latencies-by-type recording.jfr
jfr view file-reads-by-path recording.jfr
jfr view socket-reads-by-host recording.jfr
```

## Exceptions

```bash
# jfr: exceptions
jfr view exception-count recording.jfr
jfr view exception-by-type recording.jfr
jfr view exception-by-site recording.jfr
```

`exception-count` reads `jdk.ExceptionStatistics` and counts every throwable. The others read `jdk.JavaExceptionThrow`,
which is off before JDK 25 and limited to 100 a second on JDK 25: record with `exceptions=all` to see every one.

## Virtual threads

```bash
# jfr: pinning
jfr view pinned-threads recording.jfr
jfr print --events jdk.VirtualThreadPinned --stack-depth 64 recording.jfr
```

From JDK 24 a virtual thread that blocks in `synchronized` no longer pins its carrier (JEP 491), so the view lists only
what still pins, such as native frames.

## Memory leaks

```bash
# jfr: leaks
jcmd <pid> JFR.dump name=continuous path-to-gc-roots=true filename=/recordings/leak.jfr
jfr view memory-leaks-by-class leak.jfr
jfr view memory-leaks-by-site leak.jfr
jfr print --events jdk.OldObjectSample --stack-depth 64 leak.jfr
```

`jdk.OldObjectSample` samples objects that stay alive. The allocation stacks need `memory-leaks=stack-traces` or
`profile`, the path to the GC roots `path-to-gc-roots=true` at the dump or `memory-leaks=gc-roots`.

## One method, JDK 25

```bash
# jfr: method timing
java '-XX:StartFlightRecording=filename=recording.jfr,method-timing=com.acme.orders.Orders::place' -jar app.jar
jfr view method-timing recording.jfr
```

`method-trace=com.acme.orders.Orders::place` records each call as `jdk.MethodTrace` with its stack: use it for a short
time only. A filter can also be a whole class: `com.acme.orders.Orders`.

## A running JVM, JDK 21 and later

```bash
# jfr: live
jcmd <pid> JFR.view hot-methods
jcmd <pid> JFR.view gc-pauses
```

`JFR.view` reads the running recordings, by default of the last 10 minutes.

## Startup

```bash
# jfr: startup
jfr print --events FlightRecorderStartupEvent startup.jfr
jfr view --width 200 org.springframework.core.metrics.jfr.FlightRecorderStartupEvent startup.jfr
```

Each step has `name`, `eventId`, `parentId` and a duration; see jfr-events for the Spring setup.

## Your own aggregation

`RecordingFile` reads one event at a time; `RecordingFile.readAllEvents` loads the whole file into a list, which a
recording of hours does not fit. A Kotlin script that counts the top frames of one event type, also for a thread name:

```kotlin
// jfr: top frames
import jdk.jfr.consumer.RecordingFile
import java.nio.file.Path

// kotlin top-frames.main.kts recording.jfr jdk.ExecutionSample [thread-name-prefix]
val (file, type) = args
val threadPrefix = args.getOrNull(2).orEmpty()
val counts = HashMap<String, Int>()
RecordingFile(Path.of(file)).use { recording ->
    while (recording.hasMoreEvents()) {
        val event = recording.readEvent()
        if (event.eventType.name != type) continue
        val thread = event.thread?.javaName ?: (if (event.hasField("sampledThread")) event.getThread("sampledThread")?.javaName else null)
        if (!thread.orEmpty().startsWith(threadPrefix)) continue
        val frame = event.stackTrace?.frames?.firstOrNull() ?: continue
        val name = "${frame.method.type.name}.${frame.method.name}"
        counts.merge(name, 1, Int::plus)
    }
}
counts.entries.sortedByDescending { it.value }.take(20).forEach { (frame, count) -> println("%6d  %s".format(count, frame)) }
```

`jdk.ExecutionSample` has the thread in `sampledThread`, most other events in `eventThread`.
