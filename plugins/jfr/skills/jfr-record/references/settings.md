# JFR settings per JDK

Each row was read from `default.jfc` and `profile.jfc` of the JDKs in its third cell: 8u492, 11, 17, 21 and 25. An empty
row for a JDK means the event does not exist there.

## What the two settings record

| Event | Setting | JDK | `default` | `profile` |
|---|---|---|---|---|
| `jdk.ExecutionSample` | period | 8, 11, 17, 21, 25 | 20 ms | 10 ms |
| `jdk.JavaMonitorEnter` | threshold | 8, 11, 17, 21, 25 | 20 ms | 10 ms |
| `jdk.ThreadPark` | threshold | 8, 11, 17, 21, 25 | 20 ms | 10 ms |
| `jdk.FileRead` | threshold | 8, 11, 17, 21 | 20 ms | 10 ms |
| `jdk.FileRead` | threshold | 25 | 1 ms | 1 ms |
| `jdk.FileRead` | throttle | 25 | 100/s | 300/s |
| `jdk.SocketRead` | threshold | 8, 11, 17, 21 | 20 ms | 10 ms |
| `jdk.SocketRead` | threshold | 25 | 1 ms | 1 ms |
| `jdk.JavaExceptionThrow` | enabled | 8, 11, 17, 21 | false | false |
| `jdk.JavaExceptionThrow` | enabled | 25 | true | true |
| `jdk.JavaExceptionThrow` | throttle | 25 | 100/s | 300/s |
| `jdk.JavaErrorThrow` | enabled | 8, 11, 17, 21, 25 | true | true |
| `jdk.ObjectAllocationSample` | throttle | 17, 21, 25 | 150/s | 300/s |
| `jdk.ObjectAllocationInNewTLAB` | enabled | 8, 11 | false | true |
| `jdk.ObjectAllocationInNewTLAB` | enabled | 17, 21, 25 | false | false |
| `jdk.OldObjectSample` | stackTrace | 8, 11, 17, 21, 25 | false | true |
| `jdk.VirtualThreadPinned` | threshold | 21, 25 | 20 ms | 20 ms |
| `jdk.ClassLoad` | enabled | 8, 11, 17, 21, 25 | false | false |
| `jdk.InitialEnvironmentVariable` | enabled | 8, 11, 17, 21, 25 | true | true |
| `jdk.InitialSystemProperty` | enabled | 8, 11, 17, 21, 25 | true | true |
| `jdk.CPUTimeSample` | enabled | 25 | false | false |
| `jdk.MethodTiming` | enabled | 25 | true | true |

`jdk.MethodTiming` is on, but with an empty filter it times no method: give one with `method-timing`.

## Change the settings, JDK 17 and later

Options of the `.jfc` files and single event settings go into `-XX:StartFlightRecording` and `jcmd JFR.start`:

Each row was read from `jfr help configure` and `default.jfc` of the JDKs in its second cell.

| Option | JDK | Values | Default | What it changes |
|---|---|---|---|---|
| `locking-threshold` | 17, 21, 25 | a time | 20 ms | `jdk.JavaMonitorEnter` and `jdk.ThreadPark` |
| `file-threshold`, `socket-threshold` | 17, 21 | a time | 20 ms | the file and socket events |
| `exceptions` | 17, 21 | `off`, `errors`, `all` | `errors` | `jdk.JavaExceptionThrow` |
| `exceptions` | 25 | `off`, `throttled`, `all` | `throttled` | `jdk.JavaExceptionThrow` |
| `allocation-profiling` | 17, 21, 25 | `off`, `low`, `medium`, `high`, `maximum` | `low` | the throttle of `jdk.ObjectAllocationSample` |
| `method-profiling` | 17, 21, 25 | `off`, `normal`, `high`, `max` | `normal` | the period of `jdk.ExecutionSample` |
| `memory-leaks` | 17, 21, 25 | `off`, `types`, `stack-traces`, `gc-roots` | `types` | `jdk.OldObjectSample` |
| `gc` | 17, 21, 25 | `off`, `normal`, `detailed`, `high`, `all` | `normal` | the GC events |
| `class-loading` | 17, 21, 25 | `true`, `false` | `false` | `jdk.ClassLoad` and the like |
| `method-timing`, `method-trace` | 25 | a method filter | none | `jdk.MethodTiming`, `jdk.MethodTrace` |

JDK 25 has no `file-threshold` and `socket-threshold` any more, and only warns about them: use
`jdk.FileRead#threshold=5ms` and the like. `jfr help configure` lists the options for the JDK at hand. A single setting is `<event>#<setting>=<value>`; quote the
whole option in a shell:

```bash
# jfr: event setting
java '-XX:StartFlightRecording=filename=/recordings/,jdk.SocketRead#threshold=5ms,jdk.ThreadSleep#enabled=false' -jar app.jar
```

`jfr configure` writes a `.jfc` file with the changes, to keep them in the repository:

```bash
# jfr: configure
jfr configure locking-threshold=5ms exceptions=all jdk.SocketRead#threshold=5ms --output app.jfc
java -XX:StartFlightRecording=settings=app.jfc,filename=/recordings/ -jar app.jar
```

## Change the settings, JDK 8 and 11

The options above stop the JVM with `IllegalArgumentException: Unknown argument`. Give `default` and a small `.jfc` with
only the changes; the later file wins:

```xml
<!-- jfr: locks.jfc -->
<?xml version="1.0" encoding="UTF-8"?>
<configuration version="2.0" label="Locks" description="Lock waits from 5 ms and all exceptions">
  <event name="jdk.JavaMonitorEnter">
    <setting name="enabled">true</setting>
    <setting name="stackTrace">true</setting>
    <setting name="threshold">5 ms</setting>
  </event>
  <event name="jdk.JavaExceptionThrow">
    <setting name="enabled">true</setting>
    <setting name="stackTrace">true</setting>
  </event>
</configuration>
```

```bash
# jfr: two settings
java -XX:StartFlightRecording=settings=default,settings=/config/locks.jfc,filename=/recordings/ -jar app.jar
jcmd <pid> JFR.start settings=default settings=/config/locks.jfc
```

This works on JDK 17 and later too.
