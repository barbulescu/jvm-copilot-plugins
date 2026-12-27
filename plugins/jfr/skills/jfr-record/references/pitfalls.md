# Pitfalls of recording with JFR

Each row was tested on the JDKs of its last cell: 8u492, 11, 17, 21 and 25, and the Temurin 25 JRE image. Most of them
show no error: the recording is missing, empty or incomplete.

## The file

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `-XX:StartFlightRecording` without `filename` | The recording runs in the repository, and the JVM deletes it at exit: no file anywhere | `filename=/recordings/`, or `jcmd <pid> JFR.dump` before the JVM stops | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| The JVM gets SIGKILL: `kill -9`, the OOM killer, the end of the grace period | The file of `filename` has 0 bytes. From JDK 17 on the repository has the events up to the last second, which JFR flushes once a second; JDK 8 and 11 leave an empty chunk | `repository=` on a volume, then `jfr assemble`, and read it with the `jfr` of JDK 17, see jfr-analyze | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| `-XX:+ExitOnOutOfMemoryError` | The JVM stops without the dump on exit: a file of 0 bytes, also on JDK 25; the repository is left as after a SIGKILL | `repository=` on a volume; or let the OOM end the JVM normally, which writes the file | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| `%p` and `%t` in `filename` on JDK 17 or older | A file named `rec-%p-%t.jfr`, which the next JVM overwrites | A directory as `filename`, which makes `hotspot-pid-<pid>-id-<n>-<time>.jfr` on every JDK | JDK 17, JDK 21 |

## The settings

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A typo or an option of a newer JDK, such as `locking-treshold=1ms` or `report-on-exit` on JDK 21 | JDK 17 and later log `[warning][jfr,start] The .jfc option/setting 'locking-treshold' doesn't exist.` and record without it; JDK 8 and 11 do not start | Look for `[jfr,start]` warnings after each change; `jcmd <pid> JFR.check verbose=true` | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| `file-threshold=5ms` or `socket-threshold=5ms` after an upgrade to JDK 25 | Only the warning: JDK 25 has no such options any more | `jdk.FileRead#threshold=5ms`, `jdk.SocketRead#threshold=5ms` | JDK 25 |
| Lock waits of 10 ms with `default` | No `jdk.JavaMonitorEnter` event: the threshold is 20 ms, 10 ms in `profile` | `locking-threshold=1ms` on JDK 17 and later; `settings=default,settings=locks.jfc` on JDK 8 and 11 | JDK 11, JDK 25 |
| A stack deeper than 64 frames | JFR keeps the 64 frames at the top and marks the stack `truncated`: the controller or the listener that started it is missing | `-XX:FlightRecorderOptions=stackdepth=256` | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |

## The environment

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A recording sent to a vendor or attached to a ticket | `DB_PASSWORD` from the environment, `-Dspring.datasource.password=` and the program arguments are in `jdk.InitialEnvironmentVariable`, `jdk.InitialSystemProperty` and `jdk.JVMInformation`; on Linux the command lines of all processes of the host, with their secrets, in `jdk.SystemProcess`; on JDK 25 also the messages of exceptions in `jdk.JavaExceptionThrow` | `jfr scrub` with JDK 21 or later, or switch the events off when recording | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| A jlink image without `jdk.jfr`, as `jdeps --print-module-deps` makes it for an application that does not use the API | `-XX:StartFlightRecording` stops the JVM: `java.lang.module.FindException: Module jdk.jfr not found`, and `jcmd <pid> JFR.start` answers `Module jdk.jfr not found.` | `--add-modules jdk.jfr,jdk.management.jfr` in `jlink` | JDK 25 |
| A JRE image such as `eclipse-temurin:25-jre` | It has `java` and `jfr`, but no `jcmd`: `kubectl exec` cannot start or dump a recording | A continuous recording with a dump on exit, the Recording API behind an admin endpoint, or a JDK image | Temurin 25 JRE |
