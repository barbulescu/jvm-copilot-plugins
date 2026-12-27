---
name: jfr-record
description: Record Java Flight Recorder data from JVMs on JDK 8 to 25 - continuous recordings in production with maxage and a repository on a volume, one-off profiling with jcmd, startup recordings, recordings in containers and Kubernetes, the default and profile settings and the options that change them per JDK, custom .jfc files, and the programmatic Recording API. Knows the traps, each tested on JDK 8, 11, 17, 21 and 25 - no file at exit without filename, an empty file after SIGKILL or ExitOnOutOfMemoryError, a typo in an option that JDK 17+ only warns about, short lock waits and reads under the 20 ms threshold, stacks cut at 64 frames, environment variables, system properties and arguments with passwords in every recording, a jlink image without jdk.jfr, JRE images without jcmd, %p in filename only from JDK 21. Use when starting, configuring or retrieving a recording, or when a recording is missing, empty or misses events. For custom events, use jfr-events; for reading a recording, use jfr-analyze.
---

# Record with Java Flight Recorder

**A recording fails when it is needed.** The JVM was killed and the file is empty, the recording ran without a file and
was deleted at exit, the lock wait of 15 ms is under the threshold, or the file cannot be shared because it holds the
database password. Decide where the file goes, how the JVM stops and what must be in it before the incident. The traps
are in `references/pitfalls.md`, the settings per JDK in `references/settings.md`.

## Rules

- **Always give a `filename`:** without it the recording lives in the repository and is deleted at exit. A directory
  as `filename` makes a new name per JVM, `hotspot-pid-<pid>-id-<n>-<time>.jfr`, on every JDK.
- **Put the file and the repository on a volume that outlives the process:** after a SIGKILL only the repository has
  data, on JDK 17 and later.
- **Run `default` continuously, `profile` while hunting:** the JDK describes them as "typically less than 1 %" and
  "typically around 2 %" overhead.
- **Bound continuous recordings with `maxage`:** without `maxage` or `maxsize` JFR keeps up to 250 MB.
- **Raise the stack depth to 256** for Spring, Kotlin coroutines and reactive stacks: the
  default 64 frames cut off the entry point.
- **Check the log line after a change of options:** JDK 17 and later start with a warning for an unknown option.
- **Treat a recording as secret:** it holds the environment, the system properties and the command line. Scrub it
  before it leaves the team, see the last section.

## 1. Find the state

| What | Where |
|---|---|
| JDK | `java -version`; JDK 8 needs OpenJDK 8u262 or later, the release with the JFR backport |
| Flags already set | `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`, the `ENTRYPOINT`, the Helm values, `jcmd <pid> VM.command_line` |
| Running recordings | `jcmd <pid> JFR.check` |
| Tools in the image | `ls $JAVA_HOME/bin`: `eclipse-temurin:25-jre` has `jfr`, not `jcmd` |
| Modules of a jlink image | `java --list-modules`: `jdk.jfr` must be there, and `jdk.management.jfr` for JMX |
| How the JVM stops | SIGTERM writes the file; SIGKILL, the OOM killer and `-XX:+ExitOnOutOfMemoryError` do not |

## 2. Choose

| Need | Use |
|---|---|
| Always know what happened in the last hours | Continuous recording with `maxage`, file and repository on a volume, dumped on exit and with `jcmd` on demand |
| Profile a slow endpoint now | `jcmd <pid> JFR.start settings=profile duration=2m filename=...` |
| See why startup is slow | `-XX:StartFlightRecording` with a `duration`; with Spring, the startup events of jfr-events |
| A summary without a file to download | `report-on-exit=hot-methods` on JDK 25, `jcmd <pid> JFR.view hot-methods` on JDK 21 |
| Time one method in production | `method-timing=com.acme.Orders::place` on JDK 25 |
| Assert events in a test | `RecordingStream` or `Recording`, see jfr-events |

## 3. Record

Continuous, on every JDK from 8u262:

```bash
# jfr: continuous
java -XX:StartFlightRecording=name=continuous,maxage=6h,filename=/recordings/ \
     -XX:FlightRecorderOptions=repository=/recordings/repository,stackdepth=256 \
     -jar app.jar
```

Settings as options, JDK 17 and later: lock waits from 5 ms, every exception, stack traces for old objects:

```bash
# jfr: options
java -XX:StartFlightRecording=name=continuous,maxage=6h,filename=/recordings/,locking-threshold=5ms,exceptions=all,memory-leaks=stack-traces \
     -XX:FlightRecorderOptions=repository=/recordings/repository,stackdepth=256 \
     -jar app.jar
```

On JDK 8 and 11 the same needs a `.jfc` file, see `references/settings.md`.

On a running JVM, as the user that runs it:

```bash
# jfr: jcmd
jcmd <pid> JFR.start name=hunt settings=profile duration=2m filename=/recordings/hunt.jfr
jcmd <pid> JFR.check
jcmd <pid> JFR.dump name=continuous begin=-10m filename=/recordings/last-10m.jfr
jcmd <pid> JFR.stop name=hunt
```

`begin` and `end` take `-10m` or a time, on every JDK. `duration` stops the recording and writes the file; `JFR.dump`
copies a running one.

In Kubernetes, with an image that has `jcmd`:

```bash
# jfr: kubernetes
kubectl exec <pod> -- jcmd 1 JFR.dump name=continuous filename=/recordings/incident.jfr
kubectl cp <pod>:/recordings/incident.jfr ./incident.jfr
```

The volume of `/recordings` is an `emptyDir` at least, so that a restarted container keeps it; the JVM must be PID 1 or
get SIGTERM forwarded, see containers. Without `jcmd` in the image, use the continuous recording and its dump on exit,
or start and dump from Java with the API below.

From Java, for an admin endpoint or a test, on every JDK:

```java
// jfr: recording api
Configuration profile = Configuration.getConfiguration("profile");
try (Recording recording = new Recording(profile)) {
    recording.setName("hunt");
    recording.setMaxAge(Duration.ofMinutes(10));
    recording.setToDisk(true);
    recording.start();
    // ... the workload
    recording.dump(Path.of("/recordings/hunt.jfr"));
}
```

## 4. JDK versions

Each cell was tested on JDK 8u492 (Zulu locally, Temurin in CI), 11, 17, 21 and 25.

| Feature | 8 | 11 | 17 | 21 | 25 |
|---|---|---|---|---|---|
| `-XX:StartFlightRecording`, `jcmd` `JFR.start`, `JFR.dump` with `begin`, `jfr print`, `summary`, `assemble` | yes | yes | yes | yes | yes |
| A directory as `filename` | yes | yes | yes | yes | yes |
| `.jfc` options and `event#setting=value` in `-XX:StartFlightRecording` and `JFR.start` | no | no | yes | yes | yes |
| `jfr configure` | no | no | yes | yes | yes |
| `RecordingStream` | no | no | yes | yes | yes |
| Events of the last second in the repository after a SIGKILL | no | no | yes | yes | yes |
| `jdk.ObjectAllocationSample` | no | no | yes | yes | yes |
| `%p` and `%t` in `filename` | no | no | no | yes | yes |
| `jfr view`, `jcmd` `JFR.view`, `jfr scrub` | no | no | no | yes | yes |
| `jdk.VirtualThreadPinned` | no | no | no | yes | yes |
| `jdk.JavaExceptionThrow` on in `default`, 100 per second | no | no | no | no | yes |
| `report-on-exit`, `method-timing`, `method-trace` | no | no | no | no | yes |
| CPU-time sampling `jdk.CPUTimeSample`, Linux only | no | no | no | no | yes |

## 5. Settings

`default` and `profile` are files in `$JAVA_HOME/lib/jfr` (`jre/lib/jfr` on JDK 8). What each records per JDK, and
how to change it, is in `references/settings.md`. The values that most often hide the problem:

| Event | `default` | `profile` |
|---|---|---|
| Lock waits `jdk.JavaMonitorEnter`, parking `jdk.ThreadPark` | from 20 ms | from 10 ms |
| File and socket reads and writes | from 20 ms; JDK 25: from 1 ms, 100 per second | from 10 ms; JDK 25: from 1 ms, 300 per second |
| Exceptions `jdk.JavaExceptionThrow` | off; JDK 25: 100 per second | off; JDK 25: 300 per second |
| CPU samples `jdk.ExecutionSample` | every 20 ms | every 10 ms |

## 6. Share a recording

A recording holds `jdk.InitialEnvironmentVariable`, `jdk.InitialSystemProperty` and `jdk.JVMInformation` with the JVM
and program arguments, on Linux `jdk.SystemProcess` with the command line of every process on the host, and on JDK 25
the messages of exceptions. Remove them before it leaves the team, JDK 21 and later
(the `jfr` of a newer JDK reads the files of older ones):

```bash
# jfr: scrub
jfr scrub --exclude-events InitialEnvironmentVariable,InitialSystemProperty,JVMInformation,SystemProcess,JavaExceptionThrow,JavaErrorThrow incident.jfr incident-shared.jfr
```

Or do not record them, JDK 17 and later:

```bash
# jfr: no secrets
java '-XX:StartFlightRecording=filename=/recordings/,jdk.InitialEnvironmentVariable#enabled=false,jdk.InitialSystemProperty#enabled=false,jdk.SystemProcess#enabled=false' -jar app.jar
```

## Verify

1. Stop the JVM the way production does (SIGTERM, then the end of the grace period) and open the file with `jfr summary`.
2. `jcmd <pid> JFR.check verbose=true` shows the settings that the recording really uses.
3. The log has no `[warning][jfr,start]` line.
4. `jfr print --events InitialEnvironmentVariable` on the shared file prints nothing.

## Sources

- [The java command: -XX:StartFlightRecording and -XX:FlightRecorderOptions](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html)
- [The jcmd command](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jcmd.html)
- [The jfr command](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jfr.html)
- [jdk.jfr: settings syntax](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/package-summary.html)
- [JDK-8223147: JFR backport to OpenJDK 8u262](https://bugs.openjdk.org/browse/JDK-8223147)
- JEPs: [328 Flight Recorder](https://openjdk.org/jeps/328), [349 JFR Event Streaming](https://openjdk.org/jeps/349),
  [509 CPU-Time Profiling](https://openjdk.org/jeps/509), [520 Method Timing and Tracing](https://openjdk.org/jeps/520)
