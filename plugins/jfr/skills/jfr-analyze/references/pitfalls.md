# Pitfalls of analysing JFR recordings

Each row was tested on the JDKs of its last cell: 8u492, 11, 17, 21 and 25, on macOS and Linux.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `jfr print` of an event with a deep stack | 5 frames and `...`: the caller is missing, also in `--json` | `--stack-depth 64`, or the depth of the recording | JDK 8, JDK 11, JDK 17, JDK 21, JDK 25 |
| The repository of a killed JVM, after `jfr assemble`, read with the `jfr` of JDK 21 or 25 | `Recording file is stuck in locked stream state`, also from `RecordingFile`; the `jfr` and `RecordingFile` of JDK 17 read the same file | Read it with the `jfr` or `RecordingFile` of JDK 17, which has no `jfr view`: `jfr print --events`, `jfr summary` | JDK 17, JDK 21, JDK 25 |
| `exception-by-type` for an application that throws 1000 `IllegalStateException`s | JDK 21 with `default` lists none of them, only errors; JDK 25 lists about 40, the throttle of 100 a second | `exception-count` for the total; `exceptions=all` when recording | JDK 21, JDK 25 |
| `pinned-threads` on JDK 24 or later | Empty for a virtual thread that sleeps in `synchronized`, which JDK 21 lists | Not a missing event: `synchronized` no longer pins; look for native frames | JDK 21, JDK 25 |
| `contention-by-site` for lock waits of 10 ms | Empty with `default`: the threshold is 20 ms | `jfr view active-settings`, then record with `locking-threshold=1ms` | JDK 25 |
| `cpu-time-hot-methods` on macOS | Empty, after the warning `CPU time method sampling not supported in JFR on your platform` | Linux, or `hot-methods` | JDK 25 |
| `allocation-by-site` on a recording of JDK 11 | `Can't find event type named 'ObjectAllocationSample'`: the view reads an event that JDK 11 does not have | `jfr print --events ObjectAllocationInNewTLAB` of a `profile` recording | JDK 11 |
| A `@Timespan` field shown as a tiny number | The event wrote milliseconds into a nanosecond field: the recording is wrong, not the tool | Fix the event, see jfr-events | JDK 25 |
