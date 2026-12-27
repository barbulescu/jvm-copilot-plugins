#!/usr/bin/env kotlin
/*
 * Checks the jfr plugin. Run from the repository root with JDK 25:
 * kotlin tests/jfr/VerifyJfr.main.kts
 *
 * It needs JDK 8, 11, 17 and 21 as well, from JAVA_HOME_<n>_X64 or ~/.sdkman, and the kotlin and kotlinc commands. It
 * fills the table of JDK versions of jfr-record from probes on each JDK, reads the settings of default.jfc and
 * profile.jfc and the options of jfr configure, and runs a probe for each pitfall on the JDKs that its row names: what
 * a JVM writes at exit, after SIGTERM, SIGKILL and ExitOnOutOfMemoryError, typos in options, thresholds, stack depth,
 * the secrets in a recording, a jlink image without jdk.jfr and the tools of the Temurin 25 JRE. It runs the commands of
 * the skills with jcmd on running JVMs, compiles and runs the custom events of patterns.md with their JUnit tests on
 * JDK 8 and 25 and in Kotlin, records the startup of Spring Boot 3.5 and 4.2 in Java and Kotlin, and runs every recipe of
 * jfr-analyze on recordings of a workload with a known hot method, allocation site, lock, exceptions and pinned virtual
 * thread. It checks every link. It needs no Docker. Everything is cached in $TMPDIR/verify-jfr, with its own local
 * Maven repository, so ~/.m2 stays as it is.
 */

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val recordFile: Path = Path.of("plugins/jfr/skills/jfr-record/SKILL.md")
val settingsFile: Path = Path.of("plugins/jfr/skills/jfr-record/references/settings.md")
val recordPitfalls: Path = Path.of("plugins/jfr/skills/jfr-record/references/pitfalls.md")
val eventsFile: Path = Path.of("plugins/jfr/skills/jfr-events/SKILL.md")
val patternsFile: Path = Path.of("plugins/jfr/skills/jfr-events/references/patterns.md")
val eventsPitfalls: Path = Path.of("plugins/jfr/skills/jfr-events/references/pitfalls.md")
val analyzeFile: Path = Path.of("plugins/jfr/skills/jfr-analyze/SKILL.md")
val recipesFile: Path = Path.of("plugins/jfr/skills/jfr-analyze/references/recipes.md")
val analyzePitfalls: Path = Path.of("plugins/jfr/skills/jfr-analyze/references/pitfalls.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-jfr")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
var work: Path = Path.of(".")
val linux = System.getProperty("os.name").lowercase().contains("linux")

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val junitConsole = "1.14.5"
val mavenVersion = "3.9.16"
val kotlinLine = "2.5"

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- JDKs

fun jdk(feature: Int): Path? {
    if (feature == Runtime.version().feature()) return Path.of(System.getProperty("java.home"))
    System.getenv("JAVA_HOME_${feature}_X64")?.let { return Path.of(it) }
    val sdkman = Path.of(System.getProperty("user.home"), ".sdkman/candidates/java")
    if (!Files.isDirectory(sdkman)) return null
    return Files.list(sdkman).use { list -> list.filter { it.fileName.toString().startsWith("$feature.") }.sorted().toList().lastOrNull() }
}

val jdkFeatures = listOf(8, 11, 17, 21, 25)
val jdks: Map<Int, Path> = jdkFeatures.mapNotNull { feature -> jdk(feature)?.let { feature to it } }.toMap()

fun bin(feature: Int, tool: String): String = jdks.getValue(feature).resolve("bin/$tool").toString()

fun label(feature: Int) = "JDK $feature"

/** Compiles [sources] with the javac of [feature] into a new folder. */
fun javac(name: String, feature: Int, sources: Map<String, String>, classpath: List<Path> = emptyList()): Pair<Path, Result> {
    val dir = project(name, sources.mapKeys { "src/${it.key}" })
    val out = dir.resolve("classes")
    Files.createDirectories(out)
    val files = sources.keys.map { dir.resolve("src/$it").toString() }
    val cp = if (classpath.isEmpty()) emptyList() else listOf("-cp", classpath.joinToString(File.pathSeparator))
    return out to exec(dir, listOf(bin(feature, "javac"), "-nowarn", "-encoding", "UTF-8", "-d", out.toString()) + cp + files, feature)
}

fun probes(result: Result): Map<String, String> =
    Regex("^PROBE ([^ ]+) ?(.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2] }

fun jfr(feature: Int, vararg args: String): Result = exec(work, listOf(bin(feature, "jfr")) + args, feature)

fun jcmd(feature: Int, pid: Long, vararg args: String): Result = exec(work, listOf(bin(feature, "jcmd"), pid.toString()) + args, feature)

/** The count of [event] in the summary of [file], read with the jfr of [feature]. */
fun count(feature: Int, file: Path, event: String): Int =
    Regex("^\\s+${Regex.escape(event)}\\s+(\\d+)\\s", RegexOption.MULTILINE).find(jfr(feature, "summary", file.toString()).output)?.groupValues?.get(1)?.toInt() ?: -1

fun size(file: Path): Long = if (Files.exists(file)) Files.size(file) else -1

fun jfrFiles(dir: Path): List<Path> = if (!Files.isDirectory(dir)) emptyList() else
    Files.walk(dir).use { walk -> walk.filter { it.toString().endsWith(".jfr") }.sorted().toList() }

// ---------------------------------------------------------------- probe programs

val probeSource = """
package com.acme;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Threshold;
import jdk.jfr.Timespan;

public class Probe {
    enum Color { RED }

    @Name("probe.Types")
    static class Types extends Event {
        int i = 1; long l = 2; boolean b = true; char c = 'x'; byte by = 3; short s = 4; float f = 5f; double d = 6;
        String str = "s"; Thread t = Thread.currentThread(); Class<?> k = String.class;
        Long boxed = 7L; Integer boxedInt = 8; Instant instant = Instant.now(); UUID uuid = UUID.randomUUID();
        List<String> list = Collections.singletonList("a"); Color color = Color.RED; Object obj = "o";
    }

    @Name("probe.NoBegin") static class NoBegin extends Event { }
    @Name("probe.NoBeginThreshold") @Threshold("10 ms") static class NoBeginThreshold extends Event { }
    @Name("probe.Span") static class Span extends Event { @Timespan long nanosAsMillis = 5; }
    @Name("probe.Deep") static class Deep extends Event { }
    static class Unnamed extends Event { }

    static void deep(int n) { if (n == 0) { new Deep().commit(); } else { deep(n - 1); } }

    public static void main(String[] args) throws Exception {
        new Types().commit();
        NoBegin noBegin = new NoBegin(); Thread.sleep(30); noBegin.commit();
        NoBeginThreshold noBeginThreshold = new NoBeginThreshold(); Thread.sleep(30); noBeginThreshold.commit();
        new Span().commit();
        new Unnamed().commit();
        deep(200);
        if (args.length > 2) {
            try { Long.parseLong(args[2]); } catch (NumberFormatException e) { System.out.println("caught"); }
        }
        System.out.println("READY");
        long sum = 0;
        long until = System.currentTimeMillis() + Long.parseLong(args[0]);
        while (System.currentTimeMillis() < until) { sum += java.util.Arrays.hashCode(new int[1000]); }
        System.out.println("done " + sum);
        Thread.sleep(Long.parseLong(args[1]));
    }
}
"""

val readerSource = """
package com.acme;

import java.nio.file.Paths;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** Prints the fields, duration and stack of the first event named args[1], and how many there are. */
public class Reader {
    public static void main(String[] args) throws Exception {
        int count = 0;
        try (RecordingFile file = new RecordingFile(Paths.get(args[0]))) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                if (!event.getEventType().getName().equals(args[1])) continue;
                if (count++ > 0) continue;
                StringBuilder fields = new StringBuilder();
                for (ValueDescriptor field : event.getFields()) fields.append(field.getName()).append(',');
                System.out.println("PROBE fields " + fields);
                System.out.println("PROBE duration " + event.getDuration().toNanos());
                if (event.getStackTrace() != null) {
                    System.out.println("PROBE frames " + event.getStackTrace().getFrames().size() + " " + event.getStackTrace().isTruncated());
                }
                try {
                    event.getValue("boxed");
                    System.out.println("PROBE boxed present");
                } catch (IllegalArgumentException e) {
                    System.out.println("PROBE boxed " + e.getClass().getSimpleName());
                }
            }
        }
        System.out.println("PROBE count " + count);
    }
}
"""

val reservedSource = """
package com.acme;

import jdk.jfr.Event;
import jdk.jfr.Name;

public class Reserved {
    @Name("probe.DurationField") static class DurationField extends Event { long duration = 99; }
    @Name("probe.StartTimeField") static class StartTimeField extends Event { long startTime = 99; }

    public static void main(String[] args) {
        new DurationField().commit();
        new StartTimeField().commit();
        System.out.println("PROBE committed");
    }
}
"""

val shouldSource = """
package com.acme;

import java.time.Duration;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.Threshold;

public class Should {
    @Name("probe.Th") @Threshold("50 ms") static class Th extends Event { }

    public static void main(String[] args) throws Exception {
        System.out.println("PROBE noRecording " + new Th().shouldCommit());
        try (Recording recording = new Recording()) {
            recording.enable("probe.Th").withThreshold(Duration.ofMillis(50));
            recording.start();
            Th slow = new Th();
            slow.begin();
            Thread.sleep(80);
            System.out.println("PROBE slowBeforeEnd " + slow.shouldCommit());
            slow.end();
            System.out.println("PROBE slowAfterEnd " + slow.shouldCommit());
        }
    }
}
"""

val streamSource = """
package com.acme;

import java.util.concurrent.atomic.AtomicInteger;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.consumer.RecordingStream;

public class Stream {
    @Name("probe.S") static class S extends Event { }

    public static void main(String[] args) throws Exception {
        AtomicInteger closed = new AtomicInteger();
        try (RecordingStream stream = new RecordingStream()) {
            stream.enable("probe.S");
            stream.onEvent("probe.S", e -> closed.incrementAndGet());
            stream.startAsync();
            for (int i = 0; i < 10; i++) new S().commit();
        }
        Thread.sleep(500);
        System.out.println("PROBE close " + closed.get());
        AtomicInteger stopped = new AtomicInteger();
        try (RecordingStream stream = new RecordingStream()) {
            stream.enable("probe.S");
            stream.onEvent("probe.S", e -> stopped.incrementAndGet());
            stream.startAsync();
            for (int i = 0; i < 10; i++) new S().commit();
            try {
                RecordingStream.class.getMethod("stop").invoke(stream);
                System.out.println("PROBE stop " + stopped.get());
            } catch (NoSuchMethodException e) {
                System.out.println("PROBE stop none");
            }
        }
    }
}
"""

/** Ten lock waits of about 10 ms: under the 20 ms of default. */
val lockSource = """
package com.acme;

import java.util.concurrent.CountDownLatch;

public class Lock {
    static final Object LOCK = new Object();

    static void waitOnce() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (LOCK) {
                held.countDown();
                try { Thread.sleep(10); } catch (InterruptedException e) { }
            }
        });
        holder.start();
        held.await();
        synchronized (LOCK) { }
        holder.join();
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 10; i++) waitOnce();
    }
}
"""

val sleepSource = """
package com.acme;

public class Sleep {
    public static void main(String[] args) throws Exception {
        System.out.println("READY");
        Thread.sleep(Long.parseLong(args[0]));
    }
}
"""

val oomSource = """
package com.acme;

import java.util.ArrayList;
import java.util.List;

public class Oom {
    public static void main(String[] args) {
        List<long[]> all = new ArrayList<>();
        while (true) all.add(new long[1_000_000]);
    }
}
"""

/** A known hot method, allocation site, lock, socket read, file read, exceptions, leak and pinned virtual thread. */
val workloadSource = """
package com.acme;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Workload {
    static final Object LOCK = new Object();
    static final List<Object> LEAK = new ArrayList<>();
    static volatile long sink;

    static long hash(long n) { long h = 0; for (long i = 0; i < n; i++) h = h * 31 + i; return h; }
    static void allocate() { for (int i = 0; i < 200_000; i++) sink += new byte[256].length; }
    static void locked(long ms) { synchronized (LOCK) { try { Thread.sleep(ms); } catch (InterruptedException e) { } } }
    static class Retained { final byte[] data = new byte[4096]; }
    static void leak() { for (int i = 0; i < 50_000; i++) LEAK.add(new Retained()); }
    static void fail() { for (int i = 0; i < 1000; i++) try { throw new IllegalStateException("order " + i); } catch (IllegalStateException e) { sink++; } }

    static void socket() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread answer = new Thread(() -> {
                try (Socket client = server.accept(); OutputStream out = client.getOutputStream()) {
                    Thread.sleep(40);
                    out.write(42);
                } catch (Exception e) { }
            });
            answer.start();
            try (Socket socket = new Socket("localhost", server.getLocalPort()); InputStream in = socket.getInputStream()) {
                sink += in.read();
            }
            answer.join();
        }
    }

    static void file() throws Exception {
        Path file = Files.createTempFile("workload", ".bin");
        Files.write(file, new byte[8 * 1024 * 1024]);
        sink += Files.readAllBytes(file).length;
        Files.delete(file);
    }

    public static void main(String[] args) throws Exception {
        long end = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < end) sink += hash(1_000_000);
        for (int i = 0; i < 10; i++) allocate();
        leak();
        fail();
        socket();
        file();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (int i = 0; i < 16; i++) pool.submit(() -> locked(30));
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.MINUTES);
        Thread.ofVirtual().start(() -> locked(50)).join();
        System.gc();
        System.out.println("READY " + sink + " " + LEAK.size());
        Thread.sleep(Long.parseLong(args[0]));
    }
}
"""

val probeClasses = mutableMapOf<Int, Path>()

/** The probe programs, compiled once for each JDK: Workload and Stream need newer JDKs. */
fun classes(feature: Int): Path = probeClasses.getOrPut(feature) {
    val sources = mutableMapOf(
        "com/acme/Probe.java" to probeSource, "com/acme/Reader.java" to readerSource, "com/acme/Reserved.java" to reservedSource,
        "com/acme/Should.java" to shouldSource, "com/acme/Lock.java" to lockSource, "com/acme/Sleep.java" to sleepSource,
        "com/acme/Oom.java" to oomSource,
    )
    if (feature >= 17) sources["com/acme/Stream.java"] = streamSource
    if (feature >= 21) sources["com/acme/Workload.java"] = workloadSource
    val (out, result) = javac("probes-$feature", feature, sources)
    if (result.exit != 0) throw IllegalStateException("The probes do not compile on JDK $feature: ${result.tail()}")
    out
}

/** Runs a probe class with [options] in a new folder and waits for its end. */
fun runProbe(name: String, feature: Int, options: List<String>, main: String, vararg args: String, environment: Map<String, String> = emptyMap()): Pair<Path, Result> {
    val dir = Files.createDirectories(work.resolve(name))
    return dir to exec(dir, listOf(bin(feature, "java")) + options + listOf("-cp", classes(feature).toString(), "com.acme.$main") + args, feature, environment)
}

fun reader(feature: Int, file: Path, event: String): Map<String, String> =
    probes(exec(work, listOf(bin(feature, "java"), "-cp", classes(feature).toString(), "com.acme.Reader", file.toString(), event), feature))

class Jvm(val process: Process, val log: Path, val dir: Path) {
    val pid: Long get() = process.pid()
    fun output(): String = read(log)
    fun end(timeout: Long = 60): Boolean = process.waitFor(timeout, TimeUnit.SECONDS)
}

/** Starts a probe class and waits until it prints READY. */
fun startJvm(name: String, feature: Int, options: List<String>, main: String, vararg args: String, java: String = bin(feature, "java"), classpath: Path = classes(feature)): Jvm {
    val dir = Files.createDirectories(work.resolve(name))
    val log = dir.resolve("jvm.log")
    val builder = ProcessBuilder(listOf(java) + options + listOf("-cp", classpath.toString(), "com.acme.$main") + args).directory(dir.toFile()).redirectErrorStream(true)
    for (variable in listOf("JAVA_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS")) builder.environment().remove(variable)
    builder.redirectOutput(log.toFile())
    val jvm = Jvm(builder.start(), log, dir)
    val until = System.currentTimeMillis() + 60_000
    while (System.currentTimeMillis() < until && "READY" !in jvm.output() && jvm.process.isAlive) Thread.sleep(100)
    return jvm
}

// ---------------------------------------------------------------- versions

fun versions() {
    for ((line, boot) in boots) {
        download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")
        val newest = newest(versionsOf("org/springframework/boot/spring-boot-dependencies").filter { it.startsWith("$line.") })
        if (newest != boot) notes += "Spring Boot $newest is out; the skills name $boot"
    }
    check("Spring Boot 3.5.16 and 4.2.1" in flat(read(eventsFile)), "jfr-events should name Spring Boot 3.5.16 and 4.2.1")
    // FlightRecorderApplicationStartup came with Spring Framework 5.3
    val startup = "org.springframework.core.metrics.jfr.FlightRecorderApplicationStartup"
    val old = download("org/springframework/spring-core/5.2.25.RELEASE/spring-core-5.2.25.RELEASE.jar")
    val new = download("org/springframework/spring-core/5.3.0/spring-core-5.3.0.jar")
    check(!hasClass(old, startup) && hasClass(new, startup), "FlightRecorderApplicationStartup should be new in Spring Framework 5.3")
    check("| Why Spring starts slowly | `FlightRecorderApplicationStartup` | Spring Framework 5.3 |" in read(eventsFile), "jfr-events should say Spring Framework 5.3 for the startup events")
    // The JFR backport of OpenJDK 8
    // bugs.openjdk.org answers 403 to the Java HTTP client, not to curl
    val issue = curl("https://bugs.openjdk.org/rest/api/2/issue/JDK-8223147?fields=summary,fixVersions").output
    check("\"JFR Backport\"" in issue && "\"openjdk8u262\"" in issue, "JDK-8223147 should be the JFR backport, fixed in openjdk8u262: ${issue.take(300)}")
    check("8u262 or later, the release with the JFR backport" in read(recordFile), "jfr-record should name 8u262 for JDK 8")
    // Kotlin
    val kotlin = exec(work, listOf("kotlin", "-version"), 25)
    if (!kotlin.output.contains("Kotlin version $kotlinLine.")) notes += "The kotlin command is not Kotlin $kotlinLine: ${kotlin.output.trim().lines().last()}"
}

fun hasClass(jar: Path, type: String): Boolean = ZipFile(jar.toFile()).use { it.getEntry(type.replace('.', '/') + ".class") != null }

// ---------------------------------------------------------------- the table of JDK versions

/** The recordings and outputs that several checks read, made once per JDK. */
class Basics(val feature: Int) {
    val dir: Path
    val run: Result
    val file: Path
    val summary: String

    init {
        val (d, r) = runProbe("basics-$feature", feature, listOf("-XX:StartFlightRecording=filename=rec.jfr"), "Probe", "200", "0")
        dir = d
        run = r
        file = dir.resolve("rec.jfr")
        summary = jfr(feature, "summary", file.toString()).output
    }
}

val basics: Map<Int, Basics> by lazy { jdkFeatures.associateWith { Basics(it) } }

class Killed(val feature: Int) {
    val file: Long
    val chunk: Path?
    val assembled: Path

    init {
        val repo = work.resolve("killed-$feature/repo")
        val jvm = startJvm("killed-$feature", feature, listOf("-XX:StartFlightRecording=filename=rec.jfr", "-XX:FlightRecorderOptions=repository=$repo"), "Probe", "100", "60000")
        Thread.sleep(2500)
        jvm.process.destroyForcibly()
        jvm.end()
        file = size(jvm.dir.resolve("rec.jfr"))
        chunk = jfrFiles(repo).firstOrNull()
        assembled = jvm.dir.resolve("assembled.jfr")
        val chunks = chunk?.parent
        if (chunks != null) exec(jvm.dir, listOf(bin(feature, "jfr"), "assemble", chunks.toString(), assembled.toString()), feature)
    }

    /** Read with the jfr of JDK 17, the one that reads a chunk of a killed JVM. */
    val readable: Boolean get() = size(assembled) > 0 && count(17, assembled, "probe.Types") == 1
}

val killed: Map<Int, Killed> by lazy { jdkFeatures.associateWith { Killed(it) } }

fun options(feature: Int, vararg values: String): Result =
    runProbe("options-$feature-${values.joinToString("-").replace(Regex("[^a-zA-Z0-9]"), "")}", feature,
        listOf("-XX:StartFlightRecording=filename=o.jfr," + values.joinToString(",")), "Probe", "300", "0").second

fun accepted(result: Result): Boolean = result.exit == 0 && "[jfr,start]" !in result.output && "Unknown argument" !in result.output

fun jfrHelp(feature: Int): String = jfr(feature, "help").output

fun hasJcmdCommand(feature: Int, command: String): Boolean {
    val jvm = startJvm("jcmd-help-$feature-$command", feature, emptyList(), "Sleep", "30000")
    val help = jcmd(feature, jvm.pid, "help").output
    jvm.process.destroy()
    jvm.end()
    return Regex("^$command$", RegexOption.MULTILINE).containsMatchIn(help)
}

fun jfc(feature: Int, name: String): String {
    val home = jdks.getValue(feature)
    val file = listOf(home.resolve("lib/jfr/$name.jfc"), home.resolve("jre/lib/jfr/$name.jfc")).first { Files.exists(it) }
    return read(file)
}

/** The value of [setting] of [event] in default.jfc or profile.jfc, or null if the event is not there. */
fun setting(feature: Int, configuration: String, event: String, setting: String): String? {
    val block = Regex("<event name=\"${Regex.escape(event)}\">(.*?)</event>", RegexOption.DOT_MATCHES_ALL).find(jfc(feature, configuration))?.groupValues?.get(1)
        ?: return null
    return Regex("<setting name=\"$setting\"[^>]*>([^<]*)</setting>").find(block)?.groupValues?.get(1)?.trim()
}

fun feature(row: String, feature: Int): Boolean = when {
    row.startsWith("`-XX:StartFlightRecording`, `jcmd`") -> {
        val b = basics.getValue(feature)
        val jvm = startJvm("matrix-jcmd-$feature", feature, emptyList(), "Probe", "500", "30000")
        val started = jcmd(feature, jvm.pid, "JFR.start", "name=m").exit == 0
        Thread.sleep(1500)
        val dumped = jcmd(feature, jvm.pid, "JFR.dump", "name=m", "begin=-1m", "filename=${jvm.dir.resolve("m.jfr")}").exit == 0
        jvm.process.destroy()
        jvm.end()
        size(b.file) > 0 && started && dumped && size(jvm.dir.resolve("m.jfr")) > 0 && "probe.Types" in b.summary &&
            jfr(feature, "print", "--events", "probe.Types", b.file.toString()).output.contains("probe.Types {") && "jfr assemble" in jfrHelp(feature)
    }
    row.startsWith("A directory as `filename`") -> {
        val (dir, _) = runProbe("matrix-dir-$feature", feature, listOf("-XX:StartFlightRecording=filename=recordings/"), "Probe", "50", "0") { Files.createDirectories(work.resolve("matrix-dir-$feature/recordings")) }
        jfrFiles(dir.resolve("recordings")).any { it.fileName.toString().matches(Regex("hotspot-pid-\\d+-id-1-[0-9_]+\\.jfr")) }
    }
    row.startsWith("`.jfc` options") -> accepted(options(feature, "locking-threshold=1ms")) && accepted(options(feature, "jdk.JavaMonitorEnter#threshold=1ms"))
    row.startsWith("`jfr configure`") -> "jfr configure" in jfrHelp(feature)
    row.startsWith("`RecordingStream`") -> exec(work, listOf(bin(feature, "javap"), "jdk.jfr.consumer.RecordingStream"), feature).exit == 0
    row.startsWith("Events of the last second") -> killed.getValue(feature).readable
    row.startsWith("`jdk.ObjectAllocationSample`") -> Regex("^\\s+jdk\\.ObjectAllocationSample\\s", RegexOption.MULTILINE).containsMatchIn(basics.getValue(feature).summary)
    row.startsWith("`%p` and `%t`") -> {
        val (dir, _) = runProbe("matrix-p-$feature", feature, listOf("-XX:StartFlightRecording=filename=rec-%p-%t.jfr"), "Probe", "50", "0")
        jfrFiles(dir).any { it.fileName.toString().matches(Regex("rec-\\d+-[0-9_]+\\.jfr")) }
    }
    row.startsWith("`jfr view`, `jcmd` `JFR.view`, `jfr scrub`") -> "jfr view" in jfrHelp(feature) && "jfr scrub" in jfrHelp(feature) && hasJcmdCommand(feature, "JFR.view")
    row.startsWith("`jdk.VirtualThreadPinned`") -> Regex("^\\s+jdk\\.VirtualThreadPinned\\s", RegexOption.MULTILINE).containsMatchIn(basics.getValue(feature).summary)
    row.startsWith("`jdk.JavaExceptionThrow` on in `default`") ->
        setting(feature, "default", "jdk.JavaExceptionThrow", "enabled") == "true" && setting(feature, "default", "jdk.JavaExceptionThrow", "throttle") == "100/s"
    row.startsWith("`report-on-exit`, `method-timing`, `method-trace`") -> {
        val report = options(feature, "report-on-exit=hot-methods")
        val timing = options(feature, "method-timing=com.acme.Probe::deep")
        val trace = options(feature, "method-trace=com.acme.Probe::deep")
        accepted(report) && "Java Methods that Execute the Most" in report.output && accepted(timing) && accepted(trace)
    }
    row.startsWith("CPU-time sampling") -> {
        val present = Regex("^\\s+jdk\\.CPUTimeSample\\s", RegexOption.MULTILINE).containsMatchIn(basics.getValue(feature).summary)
        if (present && feature == 25) cpuTime()
        present
    }
    else -> throw IllegalStateException("No probe for the row: $row")
}

/** runProbe with a step before the run. */
fun runProbe(name: String, feature: Int, options: List<String>, main: String, vararg args: String, before: () -> Unit): Pair<Path, Result> {
    before()
    return runProbe(name, feature, options, main, *args)
}

/** Only Linux records CPU-time samples; the other systems warn. */
fun cpuTime() {
    val (dir, result) = runProbe("cpu-time", 25, listOf("-XX:StartFlightRecording=filename=cpu.jfr,jdk.CPUTimeSample#enabled=true"), "Probe", "1500", "0")
    val view = jfr(25, "view", "cpu-time-hot-methods", dir.resolve("cpu.jfr").toString()).output
    if (linux) {
        check(count(25, dir.resolve("cpu.jfr"), "jdk.CPUTimeSample") > 0 && "com.acme.Probe.main" in view, "JDK 25 on Linux should record CPU-time samples: $view")
    } else {
        check("CPU time method sampling not supported in JFR on your platform" in result.output && "No events found" in view, "JDK 25 should warn and record no CPU-time samples off Linux: ${result.tail()}")
    }
    check("`CPU time method sampling not supported in JFR on your platform`" in read(recipesFile), "recipes.md should quote the warning of CPU-time sampling")
    testedOn(analyzePitfalls, "| `cpu-time-hot-methods` on macOS |", label(25))
}

fun jdkTable() {
    val text = read(recordFile)
    val table = text.substringAfter("## 4. JDK versions").substringBefore("## 5.")
    val rows = table.lines().filter { it.startsWith("| ") && !it.startsWith("| Feature ") }
    check(rows.size == 13, "jfr-record should have 13 rows of JDK versions, not ${rows.size}")
    for (row in rows) {
        val cells = row.split(Regex("""(?<!\\)\|""")).map { it.trim() }.drop(1).dropLastWhile { it.isEmpty() }
        val name = cells[0]
        for ((index, feature) in jdkFeatures.withIndex()) {
            val expected = cells[index + 1]
            val actual = if (feature(name, feature)) "yes" else "no"
            check(expected == actual, "jfr-record, $name on JDK $feature: the table says $expected, the probe $actual")
        }
    }
    check("Started recording 1. No limit specified, using maxsize=250MB as default." in basics.getValue(8).run.output &&
        basics.values.all { "No limit specified, using maxsize=250MB as default." in it.run.output }, "Each JDK should keep 250 MB without maxage or maxsize")
    check("without `maxage` or `maxsize` JFR keeps up to 250 MB" in read(recordFile), "jfr-record should say 250 MB")
    for (feature in jdkFeatures) {
        check("description=\"Low overhead configuration safe for continuous use in production environments, typically less than 1 % overhead.\"" in jfc(feature, "default") &&
            "description=\"Low overhead configuration for profiling, typically around 2 % overhead.\"" in jfc(feature, "profile"), "JDK $feature should describe the overhead of default and profile as the skill quotes it")
    }
    check(Files.exists(jdks.getValue(8).resolve("jre/lib/jfr/default.jfc")) && Files.exists(jdks.getValue(25).resolve("lib/jfr/default.jfc")), "The .jfc files should be in jre/lib/jfr on JDK 8 and lib/jfr later")
    for (feature in listOf(11, 17, 21, 25)) {
        val modules = exec(work, listOf(bin(feature, "java"), "--list-modules"), feature).output
        check("jdk.jfr@" in modules && "jdk.management.jfr@" in modules, "JDK $feature should have jdk.jfr and jdk.management.jfr")
    }
}

// ---------------------------------------------------------------- settings

fun settingsTables() {
    val text = read(settingsFile)
    val events = text.substringAfter("## What the two settings record").substringBefore("## ")
    var rows = 0
    for (row in events.lines().filter { it.startsWith("| `") }) {
        val cells = row.split("|").map { it.trim() }.drop(1).dropLast(1)
        val event = cells[0].trim('`')
        val name = cells[1]
        for (feature in cells[2].split(", ").map { it.toInt() }) {
            for ((index, configuration) in listOf("default", "profile").withIndex()) {
                val actual = setting(feature, configuration, event, name)
                check(actual == cells[3 + index], "settings.md: $event $name on JDK $feature in $configuration is $actual, not ${cells[3 + index]}")
            }
        }
        rows++
    }
    check(rows == 22, "settings.md should have 22 rows of settings, not $rows")
    // jfr-record says "file and socket reads and writes": the writes and socket reads have the settings of jdk.FileRead
    for (feature in jdkFeatures) for (configuration in listOf("default", "profile")) for (name in listOf("threshold", "throttle")) {
        val read = setting(feature, configuration, "jdk.FileRead", name)
        for (event in listOf("jdk.FileWrite", "jdk.SocketRead", "jdk.SocketWrite")) {
            check(setting(feature, configuration, event, name) == read, "$event $name should be as jdk.FileRead on JDK $feature in $configuration")
        }
    }
    // An event that settings.md names for some JDKs only must be missing in the others
    for ((event, since) in mapOf("jdk.ObjectAllocationSample" to 17, "jdk.VirtualThreadPinned" to 21, "jdk.CPUTimeSample" to 25, "jdk.MethodTiming" to 25)) {
        for (feature in jdkFeatures) check((setting(feature, "default", event, "enabled") != null) == (feature >= since), "$event should be in default.jfc from JDK $since only, JDK $feature")
    }

    val options = text.substringAfter("Each row was read from `jfr help configure`").substringBefore("JDK 25 has no")
    var optionRows = 0
    val named = mutableMapOf<Int, MutableSet<String>>()
    for (row in options.lines().filter { it.startsWith("| `") }) {
        val cells = row.split("|").map { it.trim() }.drop(1).dropLast(1)
        val names = Regex("`([a-z-]+)`").findAll(cells[0]).map { it.groupValues[1] }.toList()
        for (feature in cells[1].split(", ").map { it.toInt() }) {
            val help = jfr(feature, "help", "configure").output
            for (name in names) {
                named.getOrPut(feature) { mutableSetOf() } += name
                val line = Regex("^\\s+$name=(<[^>]+>)(?:\\s+\\(([^)]*)\\))?", RegexOption.MULTILINE).find(help)
                check(line != null, "jfr help configure of JDK $feature should list $name")
                if (line == null) continue
                val values = line.groupValues[1]
                val expected = when (cells[2]) {
                    "a time" -> "<timespan>"
                    "a method filter" -> "<method-filter>"
                    else -> "<" + Regex("`([^`]+)`").findAll(cells[2]).joinToString("|") { it.groupValues[1] } + ">"
                }
                check(values == expected, "JDK $feature, $name: jfr help configure says $values, settings.md $expected")
                val default = cells[3].trim('`')
                val actualDefault = if (line.groupValues[2].isNotEmpty() || feature >= 21) line.groupValues[2].replace("\"", "").ifEmpty { "none" }
                    else Regex("<(?:selection|text|flag) name=\"$name\"[^>]*?(?:default=\"([^\"]*)\"[^>]*>|>([^<]*)</(?:text|flag)>)").find(jfc(feature, "default"))?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                val normalized = actualDefault?.replace(" ", "")
                check(normalized == default.replace(" ", ""), "JDK $feature, $name: the default is $actualDefault, settings.md says $default")
            }
        }
        optionRows++
    }
    check(optionRows == 10, "settings.md should have 10 rows of options, not $optionRows")
    for (feature in listOf(17, 21, 25)) {
        val help = jfr(feature, "help", "configure").output.substringAfter("Options for default.jfc:").substringBefore("To run")
        val listed = Regex("^\\s+([a-z-]+)=", RegexOption.MULTILINE).findAll(help).map { it.groupValues[1] }.toSet() - "thread-dump" - "compiler"
        check(listed == named[feature], "settings.md should name the options of JDK $feature but thread-dump and compiler: $listed, not ${named[feature]}")
    }
    val warning = options(25, "file-threshold=5ms")
    check("The .jfc option/setting 'file-threshold' doesn't exist." in warning.output && warning.exit == 0, "JDK 25 should only warn about file-threshold: ${warning.tail()}")
    testedOn(recordPitfalls, "| `file-threshold=5ms` or `socket-threshold=5ms`", label(25))

    // The commands of settings.md
    val bash = blocks(text, "bash", "#")
    val xml = blocks(text, "xml", "<!--")
    check(bash.keys == setOf("event setting", "configure", "two settings") && xml.keys == setOf("locks.jfc"), "settings.md should have the commands event setting, configure, two settings and locks.jfc: ${bash.keys} ${xml.keys}")
    for (feature in listOf(17, 21, 25)) {
        val dir = Files.createDirectories(work.resolve("event-setting-$feature"))
        val result = runLines(bash.getValue("event setting"), feature, dir)
        check(result.all { accepted(it) } && jfrFiles(dir.resolve("recordings")).isNotEmpty(), "The event setting command should run on JDK $feature: ${result.map { it.tail() }}")
        val configureDir = Files.createDirectories(work.resolve("configure-$feature"))
        val configured = runLines(bash.getValue("configure"), feature, configureDir)
        val made = configureDir.resolve("app.jfc")
        check(configured.all { accepted(it) } && Files.exists(made) && jfrFiles(configureDir.resolve("recordings")).isNotEmpty(), "jfr configure and the recording with app.jfc should run on JDK $feature: ${configured.map { it.tail() }}")
        if (Files.exists(made)) {
            val block = Regex("<event name=\"jdk.JavaMonitorEnter\">(.*?)</event>", RegexOption.DOT_MATCHES_ALL).find(read(made))?.groupValues?.get(1).orEmpty()
            check(Regex("<setting name=\"threshold\"[^>]*>5 ms</setting>").containsMatchIn(block), "jfr configure on JDK $feature should set 5 ms for jdk.JavaMonitorEnter")
        }
    }
    val locksJfc = xml.getValue("locks.jfc")
    for (feature in listOf(8, 11, 25)) {
        val dir = Files.createDirectories(work.resolve("two-settings-$feature"))
        Files.createDirectories(dir.resolve("config"))
        dir.resolve("config/locks.jfc").writeText(locksJfc)
        val results = runLines(bash.getValue("two settings"), feature, dir, jcmdTarget = true)
        check(results.all { it.exit == 0 && "[jfr,start]" !in it.output }, "The two settings commands should run on JDK $feature: ${results.map { it.tail() }}")
        check(jfrFiles(dir.resolve("recordings")).isNotEmpty(), "The two settings recording should write a file on JDK $feature")
        val failed = options(feature, "locking-threshold=1ms")
        if (feature < 17) check(failed.exit != 0 && "IllegalArgumentException: Unknown argument 'locking-threshold'" in failed.output, "JDK $feature should not start with locking-threshold: ${failed.tail()}")
    }
}

// ---------------------------------------------------------------- the commands of the skills

/** Every block in [language] whose first line is "<comment> jfr: <name>", by name. */
fun blocks(markdown: String, language: String, comment: String): Map<String, String> =
    Regex("```$language\\n${Regex.escape(comment)} jfr: ([^\\n]+?)(?: -->)?\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).associate { it.groupValues[1] to it.groupValues[2] }

/** The words of a shell line, without quotes. */
fun words(line: String): List<String> {
    val words = mutableListOf<String>()
    val word = StringBuilder()
    var quoted = false
    var any = false
    for (c in line) {
        when {
            c == '\'' -> { quoted = !quoted; any = true }
            c.isWhitespace() && !quoted -> { if (any) words += word.toString(); word.clear(); any = false }
            else -> { word.append(c); any = true }
        }
    }
    if (any) words += word.toString()
    return words
}

fun lines(block: String): List<String> = block.replace("\\\n", " ").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

/**
 * Runs each line of a block on [feature] in [dir]: /recordings and /config are folders in [dir], `-jar app.jar` is
 * [app], <pid> the JVM of [jcmdTarget], and recording.jfr is [file].
 */
fun runLines(block: String, feature: Int, dir: Path, app: List<String> = listOf("-cp", classes(feature).toString(), "com.acme.Probe", "300", "0"),
    file: Path? = null, pid: Long? = null, jcmdTarget: Boolean = false, jfrFeature: Int = feature, environment: Map<String, String> = emptyMap()): List<Result> {
    Files.createDirectories(dir.resolve("recordings"))
    var target: Jvm? = null
    val results = mutableListOf<Result>()
    for (line in lines(block)) {
        var tokens = words(line).map {
            it.replace(Regex("(?<=^|[=,])/recordings"), dir.resolve("recordings").toString()).replace(Regex("(?<=^|[=,])/config/"), dir.resolve("config").toString() + "/")
        }
        val jar = tokens.indexOf("-jar")
        if (jar >= 0) tokens = tokens.subList(0, jar) + app + tokens.subList(jar + 2, tokens.size)
        if (file != null) tokens = tokens.map { if (it == "recording.jfr") file.toString() else it }
        if ("<pid>" in tokens) {
            val id = pid ?: (target ?: startJvm("${dir.fileName}-target", feature, emptyList(), "Probe", "300", "60000").also { target = it }).pid
            tokens = tokens.map { if (it == "<pid>") id.toString() else it }
        }
        tokens = when (tokens[0]) {
            "java", "jcmd" -> listOf(bin(feature, tokens[0])) + tokens.drop(1)
            "jfr" -> listOf(bin(jfrFeature, "jfr")) + tokens.drop(1)
            else -> tokens
        }
        results += exec(dir, tokens, feature, environment)
    }
    target?.let { it.process.destroy(); it.end() }
    return results
}

fun recordCommands() {
    val text = read(recordFile)
    val bash = blocks(text, "bash", "#")
    check(bash.keys == setOf("continuous", "options", "jcmd", "kubernetes", "scrub", "no secrets"), "jfr-record should have the commands continuous, options, jcmd, kubernetes, scrub, no secrets: ${bash.keys}")
    for (feature in jdkFeatures) {
        // continuous: the file in /recordings, the repository in /recordings/repository
        val dir = Files.createDirectories(work.resolve("continuous-$feature"))
        val result = runLines(bash.getValue("continuous"), feature, dir).single()
        val files = Files.list(dir.resolve("recordings")).use { list -> list.filter { it.toString().endsWith(".jfr") }.toList() }
        check(result.exit == 0 && files.size == 1 && size(files[0]) > 0 && Files.isDirectory(dir.resolve("recordings/repository")),
            "The continuous recording should write a file and a repository on JDK $feature: ${result.tail()}")
        if (files.size == 1) check(reader(feature, files[0], "probe.Deep")["frames"] == "202 false", "stackdepth=256 should keep 202 frames on JDK $feature: ${reader(feature, files[0], "probe.Deep")}")

        // options: JDK 17 and later only
        val optionsDir = Files.createDirectories(work.resolve("options-block-$feature"))
        val options = runLines(bash.getValue("options"), feature, optionsDir).single()
        if (feature >= 17) {
            check(accepted(options) && jfrFiles(optionsDir.resolve("recordings")).any { !it.toString().contains("repository") }, "The options command should run on JDK $feature: ${options.tail()}")
        } else {
            check(options.exit != 0 && "Unknown argument" in options.output, "The options command should fail on JDK $feature: ${options.tail()}")
        }

        // jcmd, against a JVM with a recording named continuous
        val jcmdDir = Files.createDirectories(work.resolve("jcmd-block-$feature"))
        val jvm = startJvm("jcmd-target-$feature", feature, listOf("-XX:StartFlightRecording=name=continuous"), "Probe", "1000", "60000")
        Thread.sleep(1000)
        val results = runLines(bash.getValue("jcmd"), feature, jcmdDir, pid = jvm.pid)
        val verbose = jcmd(feature, jvm.pid, "JFR.check", "verbose=true").output
        jvm.process.destroy()
        jvm.end()
        check(results.all { it.exit == 0 && "Exception" !in it.output }, "The jcmd commands should run on JDK $feature: ${results.map { it.tail() }}")
        check(size(jcmdDir.resolve("recordings/hunt.jfr")) > 0 && size(jcmdDir.resolve("recordings/last-10m.jfr")) > 0, "JFR.stop and JFR.dump begin=-10m should write hunt.jfr and last-10m.jfr on JDK $feature")
        check("threshold=20 ms" in verbose, "JFR.check verbose should show the settings on JDK $feature")
    }

    // duration writes the file when it ends
    val (durationDir, _) = runProbe("duration", 25, listOf("-XX:StartFlightRecording=duration=1s,filename=d.jfr"), "Probe", "2000", "0")
    check(size(durationDir.resolve("d.jfr")) > 0, "A recording with duration should write its file")

    // The Recording API, on JDK 8 and 25
    val api = blocks(text, "java", "//").getValue("recording api")
    val source = """
        package com.acme;

        import java.nio.file.Path;
        import java.nio.file.Paths;
        import java.time.Duration;
        import jdk.jfr.Configuration;
        import jdk.jfr.Recording;

        public class Api {
            public static void main(String[] args) throws Exception {
        ${api.trimEnd().prependIndent("        ").replace("Path.of(", "Paths.get(")}
            }
        }
        """.trimIndent() + "\n"
    for (feature in listOf(8, 25)) {
        val dir = Files.createDirectories(work.resolve("api-$feature/recordings"))
        val text8 = if (feature == 8) source else source.replace("Paths.get(", "Path.of(")
        val (classes, compiled) = javac("api-$feature", feature, mapOf("com/acme/Api.java" to text8.replace("/recordings", dir.toString())))
        check(compiled.exit == 0, "The Recording API example should compile on JDK $feature: ${compiled.tail()}")
        val run = exec(work, listOf(bin(feature, "java"), "-cp", classes.toString(), "com.acme.Api"), feature)
        check(run.exit == 0 && size(dir.resolve("hunt.jfr")) > 0, "The Recording API example should write hunt.jfr on JDK $feature: ${run.tail()}")
    }
    check("Path.of(\"/recordings/hunt.jfr\")" in api, "The Recording API example should dump to /recordings/hunt.jfr")
    check(!text.contains("Hibernate"), "jfr-record should not mention Hibernate")
}

// ---------------------------------------------------------------- pitfalls of recording

fun recordingPitfalls() {
    for (feature in jdkFeatures) {
        // no filename
        val (dir, result) = runProbe("no-filename-$feature", feature, listOf("-XX:StartFlightRecording"), "Probe", "100", "0")
        check(result.exit == 0 && jfrFiles(dir).isEmpty(), "Without filename JDK $feature should write no file: ${jfrFiles(dir)}")

        // SIGKILL
        val k = killed.getValue(feature)
        check(k.file == 0L, "After SIGKILL the file should have 0 bytes on JDK $feature, not ${k.file}")
        if (feature >= 17) check(k.readable, "After SIGKILL the repository of JDK $feature should have the events") else check(k.chunk != null && size(k.chunk) == 0L, "After SIGKILL the chunk of JDK $feature should be empty")

        // SIGTERM writes the file
        val term = startJvm("term-$feature", feature, listOf("-XX:StartFlightRecording=filename=rec.jfr"), "Probe", "100", "60000")
        Thread.sleep(1500)
        term.process.destroy()
        term.end()
        check(size(term.dir.resolve("rec.jfr")) > 0, "SIGTERM should write the file on JDK $feature")

        // ExitOnOutOfMemoryError
        val repo = work.resolve("oom-exit-$feature/repo")
        val (exitDir, exit) = runProbe("oom-exit-$feature", feature, listOf("-Xmx64m", "-XX:+ExitOnOutOfMemoryError", "-XX:StartFlightRecording=filename=rec.jfr", "-XX:FlightRecorderOptions=repository=$repo"), "Oom")
        check("Terminating due to java.lang.OutOfMemoryError" in exit.output && size(exitDir.resolve("rec.jfr")) == 0L, "ExitOnOutOfMemoryError should leave 0 bytes on JDK $feature: ${size(exitDir.resolve("rec.jfr"))}")
        val chunk = jfrFiles(repo).firstOrNull()
        if (feature >= 17) check(chunk != null && size(chunk) > 0, "After ExitOnOutOfMemoryError the repository of JDK $feature should have data")
        val (plainDir, _) = runProbe("oom-plain-$feature", feature, listOf("-Xmx64m", "-XX:StartFlightRecording=filename=rec.jfr"), "Oom")
        check(size(plainDir.resolve("rec.jfr")) > 0, "An OutOfMemoryError that ends the JVM normally should write the file on JDK $feature")

        // typo
        val typo = options(feature, "locking-treshold=1ms")
        if (feature >= 17) {
            check(typo.exit == 0 && "[warning][jfr,start] The .jfc option/setting 'locking-treshold' doesn't exist." in typo.output.replace(Regex("\\[jfr,start\\s+]"), "[jfr,start]").replace(Regex("^\\[[0-9.]+s]"), ""),
                "JDK $feature should warn about a typo and start: ${typo.tail()}")
        } else {
            check(typo.exit != 0 && "Unknown argument 'locking-treshold'" in typo.output, "JDK $feature should not start with a typo: ${typo.tail()}")
        }
        if (feature == 21) check("The .jfc option/setting 'report-on-exit' doesn't exist." in options(21, "report-on-exit=hot-methods").output, "JDK 21 should warn about report-on-exit")

        // stack depth
        val deep = reader(feature, basics.getValue(feature).file, "probe.Deep")
        check(deep["frames"] == "64 true", "The default stack depth should keep 64 frames and mark them truncated on JDK $feature: $deep")

        // secrets
        val (secretDir, _) = runProbe("secrets-$feature", feature, listOf("-Dspring.datasource.password=prop-s3cret", "-XX:StartFlightRecording=filename=sec.jfr"), "Probe", "50", "0", "app-arg-s3cret",
            environment = mapOf("DB_PASSWORD" to "env-s3cret"))
        val printed = jfr(feature, "print", secretDir.resolve("sec.jfr").toString()).output
        val env = printed.substringAfter("jdk.InitialEnvironmentVariable", "")
        check("env-s3cret" in printed && "prop-s3cret" in printed && "app-arg-s3cret" in printed && env.isNotEmpty(), "The recording of JDK $feature should hold the environment, the properties and the arguments")
        val exceptions = jfr(feature, "print", "--events", "JavaExceptionThrow", secretDir.resolve("sec.jfr").toString()).output
        check(("app-arg-s3cret" in exceptions) == (feature == 25), "Only JDK 25 should record the message of a caught exception by default, JDK $feature")
        if (System.getProperty("os.name") == "Linux") {
            val processes = jfr(feature, "print", "--events", "SystemProcess", secretDir.resolve("sec.jfr").toString()).output
            check("prop-s3cret" in processes && "app-arg-s3cret" in processes, "On Linux, jdk.SystemProcess of JDK $feature should hold the command line with the secrets")
        }
        if (feature >= 21) {
            val scrub = blocks(read(recordFile), "bash", "#").getValue("scrub")
            Files.copy(secretDir.resolve("sec.jfr"), secretDir.resolve("incident.jfr"), StandardCopyOption.REPLACE_EXISTING)
            val scrubbed = runLines(scrub, feature, secretDir).single()
            val shared = jfr(feature, "print", secretDir.resolve("incident-shared.jfr").toString()).output
            check(scrubbed.exit == 0 && "s3cret" !in shared && "jdk.ActiveRecording" in shared, "jfr scrub should remove the secrets on JDK $feature: ${scrubbed.tail()}")
        }
        if (feature >= 17) {
            val noSecrets = blocks(read(recordFile), "bash", "#").getValue("no secrets")
            val noDir = Files.createDirectories(work.resolve("no-secrets-$feature"))
            val run = runLines(noSecrets, feature, noDir, app = listOf("-Dspring.datasource.password=prop-s3cret", "-cp", classes(feature).toString(), "com.acme.Probe", "50", "0"),
                environment = mapOf("DB_PASSWORD" to "env-s3cret")).single()
            val file = jfrFiles(noDir.resolve("recordings")).firstOrNull()
            val text = if (file == null) "" else jfr(feature, "print", "--events", "InitialEnvironmentVariable,InitialSystemProperty,SystemProcess", file.toString()).output
            check(accepted(run) && file != null && "s3cret" !in text, "Switching the events off should keep the environment, the properties and the process command lines out on JDK $feature: ${run.tail()}")
        }
    }
    testedOn(recordPitfalls, "| `-XX:StartFlightRecording` without `filename` |", *jdkFeatures.map(::label).toTypedArray())
    testedOn(recordPitfalls, "| The JVM gets SIGKILL", *jdkFeatures.map(::label).toTypedArray())
    testedOn(recordPitfalls, "| `-XX:+ExitOnOutOfMemoryError` |", *jdkFeatures.map(::label).toTypedArray())
    testedOn(recordPitfalls, "| A typo or an option of a newer JDK", *jdkFeatures.map(::label).toTypedArray())
    testedOn(recordPitfalls, "| A stack deeper than 64 frames |", *jdkFeatures.map(::label).toTypedArray())
    testedOn(recordPitfalls, "| A recording sent to a vendor", *jdkFeatures.map(::label).toTypedArray())
    check("`[warning][jfr,start] The .jfc option/setting 'locking-treshold' doesn't exist.`" in read(recordPitfalls), "pitfalls.md should quote the warning of JDK 17 and later")
    check("`jcmd <pid> JFR.check verbose=true`" in read(recordPitfalls) + read(recordFile), "The skills should use JFR.check verbose=true, which JDK 17 and later need")

    // %p on JDK 17 is a literal name
    val (p17, _) = runProbe("percent-17", 17, listOf("-XX:StartFlightRecording=filename=rec-%p-%t.jfr"), "Probe", "50", "0")
    check(Files.exists(p17.resolve("rec-%p-%t.jfr")), "JDK 17 should write a file named rec-%p-%t.jfr")
    testedOn(recordPitfalls, "| `%p` and `%t` in `filename` on JDK 17 or older |", label(17), label(21))

    // Lock waits of 10 ms: JDK 11 with default and with locks.jfc, JDK 25 with default and locking-threshold
    val locksJfc = work.resolve("locks.jfc")
    locksJfc.writeText(blocks(read(settingsFile), "xml", "<!--").getValue("locks.jfc"))
    fun lockEvents(feature: Int, option: String): Int {
        val (dir, _) = runProbe("locks-$feature-${option.hashCode()}", feature, listOf("-XX:StartFlightRecording=filename=l.jfr$option"), "Lock")
        val printed = jfr(feature, "print", "--events", "JavaMonitorEnter", dir.resolve("l.jfr").toString()).output
        return Regex("com\\.acme\\.Lock\\.waitOnce").findAll(printed).count()
    }
    check(lockEvents(11, "") == 0 && lockEvents(11, ",settings=default,settings=$locksJfc") > 0, "JDK 11 should record 10 ms lock waits only with locks.jfc")
    check(lockEvents(25, "") == 0 && lockEvents(25, ",locking-threshold=1ms") > 0, "JDK 25 should record 10 ms lock waits only with locking-threshold=1ms")
    testedOn(recordPitfalls, "| Lock waits of 10 ms with `default` |", label(11), label(25))
    testedOn(analyzePitfalls, "| `contention-by-site` for lock waits of 10 ms |", label(25))
    val (lockDir, _) = runProbe("locks-view", 25, listOf("-XX:StartFlightRecording=filename=l.jfr"), "Lock")
    check("No events found" in jfr(25, "view", "contention-by-site", lockDir.resolve("l.jfr").toString()).output, "contention-by-site should be empty for 10 ms waits with default")

    jlink()
    jre()
}

fun jlink() {
    val image = work.resolve("image-base")
    val full = work.resolve("image-jfr")
    val base = exec(work, listOf(bin(25, "jlink"), "--add-modules", "java.base", "--output", image.toString()), 25)
    val withJfr = exec(work, listOf(bin(25, "jlink"), "--add-modules", "java.base,jdk.jfr,jdk.management.jfr", "--output", full.toString()), 25)
    check(base.exit == 0 && withJfr.exit == 0, "jlink should make both images: ${base.tail()} ${withJfr.tail()}")
    val failed = exec(work, listOf(image.resolve("bin/java").toString(), "-XX:StartFlightRecording=filename=x.jfr", "-cp", classes(25).toString(), "com.acme.Sleep", "0"), 25)
    check("java.lang.module.FindException: Module jdk.jfr not found" in failed.output, "An image without jdk.jfr should not start with a recording: ${failed.tail()}")
    val jvm = startJvm("jlink-jcmd", 25, emptyList(), "Sleep", "30000", java = image.resolve("bin/java").toString())
    val start = jcmd(25, jvm.pid, "JFR.start").output
    jvm.process.destroy()
    jvm.end()
    check("Module jdk.jfr not found." in start, "JFR.start should fail for an image without jdk.jfr: $start")
    val (dir, ok) = runProbe("jlink-ok", 25, emptyList(), "Sleep", "0")
    val recorded = exec(dir, listOf(full.resolve("bin/java").toString(), "-XX:StartFlightRecording=filename=x.jfr", "-cp", classes(25).toString(), "com.acme.Sleep", "0"), 25)
    check(ok.exit == 0 && recorded.exit == 0 && size(dir.resolve("x.jfr")) > 0, "An image with jdk.jfr should record: ${recorded.tail()}")
    testedOn(recordPitfalls, "| A jlink image without `jdk.jfr`", label(25))
}

/** The tools of the Temurin 25 JRE for Linux, the content of eclipse-temurin:25-jre. */
fun jre() {
    testedOn(recordPitfalls, "| A JRE image such as `eclipse-temurin:25-jre` |", "Temurin 25 JRE")
    val archive = cache.resolve("temurin-25-jre-linux-x64.tar.gz")
    try {
        if (!Files.exists(archive) || Files.getLastModifiedTime(archive).toMillis() < System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)) {
            val part = Files.createTempFile(cache, "jre", ".part")
            val response = http.send(HttpRequest.newBuilder(URI.create("https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jre/hotspot/normal/eclipse")).build(), HttpResponse.BodyHandlers.ofFile(part))
            if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()}")
            Files.move(part, archive, StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (e: IOException) {
        notes += "Could not download the Temurin 25 JRE, the JRE row is not checked: $e"
        return
    }
    val entries = exec(work, listOf("tar", "tzf", archive.toString()), 25).output.lines()
    fun has(tool: String) = entries.any { it.endsWith("/bin/$tool") }
    check(has("java") && has("jfr") && !has("jcmd"), "The Temurin 25 JRE should have java and jfr but not jcmd")
}

// ---------------------------------------------------------------- pitfalls of custom events

fun eventPitfalls() {
    for (feature in jdkFeatures) {
        val file = basics.getValue(feature).file
        val types = reader(feature, file, "probe.Types")
        val fields = types["fields"].orEmpty().split(",").filter { it.isNotEmpty() }.toSet()
        val kept = setOf("i", "l", "b", "c", "by", "s", "f", "d", "str", "t", "k")
        val dropped = setOf("boxed", "boxedInt", "instant", "uuid", "list", "color", "obj")
        check(fields.containsAll(kept) && fields.intersect(dropped).isEmpty() && types["boxed"] == "IllegalArgumentException",
            "JDK $feature should keep the primitives, String, Thread and Class and drop the rest: $types")
        val noBegin = reader(feature, file, "probe.NoBegin")
        check(noBegin["duration"] == "0" && reader(feature, file, "probe.NoBeginThreshold")["count"] == "0", "commit without begin should have no duration on JDK $feature: $noBegin")
        check(reader(feature, file, "com.acme.Probe\$Unnamed")["count"] == "1", "An event without @Name should be named com.acme.Probe\$Unnamed on JDK $feature")
        val (dir, result) = runProbe("reserved-$feature", feature, listOf("-XX:StartFlightRecording=filename=r.jfr"), "Reserved")
        check("PROBE committed" in result.output && "Duplicate field name \"duration\"" in result.output && "Duplicate field name \"startTime\"" in result.output,
            "A field named duration or startTime should log an error and not throw on JDK $feature: ${result.tail()}")
        if (feature < 17) {
            check(size(dir.resolve("r.jfr")) == 0L, "A field named duration should empty the whole recording on JDK $feature: ${size(dir.resolve("r.jfr"))}")
        } else {
            check(size(dir.resolve("r.jfr")) > 0 && reader(feature, dir.resolve("r.jfr"), "probe.DurationField")["count"] == "0" && reader(feature, dir.resolve("r.jfr"), "probe.StartTimeField")["count"] == "0",
                "Events with a field named duration or startTime should not be recorded on JDK $feature")
        }
    }
    check("nanosAsMillis = 0.000005 ms" in jfr(25, "print", "--events", "probe.Span", basics.getValue(25).file.toString()).output &&
        "nanosAsMillis = 0.005 us" in jfr(8, "print", "--events", "probe.Span", basics.getValue(8).file.toString()).output, "@Timespan without a unit should show 5 as nanoseconds")
    for (feature in listOf(8, 25)) {
        val result = probes(runProbe("should-$feature", feature, emptyList(), "Should").second)
        check(result["noRecording"] == "false" && result["slowBeforeEnd"] == "false" && result["slowAfterEnd"] == "true", "shouldCommit before end should be false on JDK $feature: $result")
    }
    for (feature in listOf(17, 21, 25)) {
        val result = probes(runProbe("stream-$feature", feature, emptyList(), "Stream").second)
        val stop = if (feature >= 21) "10" else "none"
        check(result["close"] == "0" && result["stop"] == stop, "RecordingStream close should drop the events and stop deliver them on JDK $feature: $result")
    }
    testedOn(eventsPitfalls, "| A field of type `Long`", *jdkFeatures.map(::label).toTypedArray())
    testedOn(eventsPitfalls, "| A field named `duration` or `startTime` |", *jdkFeatures.map(::label).toTypedArray())
    testedOn(eventsPitfalls, "| `@Timespan` without a unit", label(8), label(25))
    testedOn(eventsPitfalls, "| No `@Name` |", label(8), label(25))
    testedOn(eventsPitfalls, "| `commit()` without `begin()` |", *jdkFeatures.map(::label).toTypedArray())
    testedOn(eventsPitfalls, "| `shouldCommit()` before `end()`", label(8), label(25))
    testedOn(eventsPitfalls, "| A `RecordingStream` closed right after", label(17), label(21), label(25))
    testedOn(analyzePitfalls, "| A `@Timespan` field shown as a tiny number |", label(25))
    check("`0.000005 ms` (JDK 25) or `0.005 us` (JDK 8)" in read(eventsPitfalls), "pitfalls.md should show 5 ns as on JDK 25 and 8")

    // Kotlin
    val script = work.resolve("kotlin-events.main.kts")
    script.writeText(
        $$"""
        import jdk.jfr.*
        import jdk.jfr.consumer.RecordingFile
        import java.nio.file.Path
        import kotlin.time.Duration
        import kotlin.time.Duration.Companion.milliseconds

        @Name("probe.KotlinOrder")
        class OrderPlaced(val orderId: String, val amount: Long?, val count: Int?, val items: Int, val took: Duration) : Event()

        @Name("probe.KotlinDuration")
        class Timed : Event() { var duration: Long = 5 }

        val recording = Recording().apply { enable("probe.*"); start() }
        OrderPlaced("o-1", 42L, 3, 3, 250.milliseconds).commit()
        Timed().commit()
        recording.stop()
        val file = Path.of("kotlin.jfr")
        recording.dump(file)
        val events = RecordingFile.readAllEvents(file)
        val order = events.single { it.eventType.name == "probe.KotlinOrder" }
        println("PROBE fields " + order.fields.map { it.name }.filter { it !in setOf("startTime", "duration", "eventThread", "stackTrace") }.joinToString(","))
        println("PROBE took " + order.getLong("took") + " " + order.eventType.getField("took").typeName + " " + order.eventType.getField("took").contentType)
        println("PROBE durationEvents " + events.count { it.eventType.name == "probe.KotlinDuration" })
        """.trimIndent() + "\n"
    )
    val result = probes(exec(work, listOf("kotlin", script.toString()), 25))
    check(result["fields"] == "orderId,items,took", "Kotlin Long? and Int? should be dropped: $result")
    check(result["took"] == "500000000 long null", "kotlin.time.Duration should be a long with the internal value 500000000 for 250 ms and no unit: $result")
    check(result["durationEvents"] == "0", "A Kotlin property named duration should stop the event: $result")
    testedOn(eventsPitfalls, "| A property of type `Long?` or `Int?` |", "Kotlin")
    testedOn(eventsPitfalls, "| A property of type `kotlin.time.Duration` |", "Kotlin")
    testedOn(eventsPitfalls, "| A property named `duration` |", "Kotlin")

    // A threshold in a test
    val thresholdSource = """
        package com.acme;

        import java.nio.file.Files;
        import java.nio.file.Path;
        import jdk.jfr.Event;
        import jdk.jfr.Name;
        import jdk.jfr.Recording;
        import jdk.jfr.Threshold;
        import jdk.jfr.consumer.RecordingFile;

        public class ThresholdTest {
            @Name("probe.Fast") @Threshold("10 ms") static class Fast extends Event { }

            static long run(boolean withoutThreshold) throws Exception {
                Path file = Files.createTempFile("t", ".jfr");
                try (Recording recording = new Recording()) {
                    if (withoutThreshold) recording.enable("probe.Fast").withoutThreshold(); else recording.enable("probe.Fast");
                    recording.start();
                    Fast fast = new Fast();
                    fast.begin();
                    fast.commit();
                    recording.stop();
                    recording.dump(file);
                }
                return RecordingFile.readAllEvents(file).stream().filter(e -> e.getEventType().getName().equals("probe.Fast")).count();
            }

            public static void main(String[] args) throws Exception {
                System.out.println("PROBE threshold " + run(false) + " " + run(true));
            }
        }
        """.trimIndent() + "\n"
    val (classes, compiled) = javac("threshold", 25, mapOf("com/acme/ThresholdTest.java" to thresholdSource))
    val threshold = probes(exec(work, listOf(bin(25, "java"), "-cp", classes.toString(), "com.acme.ThresholdTest"), 25))
    check(compiled.exit == 0 && threshold["threshold"] == "0 1", "A fast event should be recorded only without the threshold: $threshold")
    testedOn(eventsPitfalls, "| An event with a `@Threshold` in a test |", label(25))
}

// ---------------------------------------------------------------- patterns

fun className(source: String): String = Regex("(?:class|interface) (\\w+)").find(source)!!.groupValues[1]

fun sources(names: Collection<String>, all: Map<String, String>): Map<String, String> =
    names.associate { name -> "com/acme/orders/${className(all.getValue(name))}.java" to all.getValue(name) }

val driver = """
package com.acme.orders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

public class Driver {
    @Name("com.acme.BadInstant") static class BadInstant extends Event { Instant at = Instant.now(); }
    @Name("com.acme.BadDuration") static class BadDuration extends Event { long duration; }

    static List<RecordedEvent> named(Path file, String name) throws Exception {
        return RecordingFile.readAllEvents(file).stream().filter(e -> e.getEventType().getName().equals(name)).collect(Collectors.toList());
    }

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempFile("driver", ".jfr");
        ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        queue.add("a");
        queue.add("b");
        try (Recording recording = new Recording()) {
            recording.enable("com.acme.OrderPlacement");
            recording.enable("com.acme.QueueDepth");
            recording.start();
            Orders orders = new Orders();
            orders.place("RETAIL", 2, new byte[10], Instant.EPOCH);
            orders.place("BUSINESS", 25, new byte[2048], Instant.parse("2026-01-02T10:00:00Z"));
            AutoCloseable watch = QueueDepth.watch(queue);
            Thread.sleep(2500);
            watch.close();
            recording.stop();
            recording.dump(file);
        }
        List<RecordedEvent> placed = named(file, "com.acme.OrderPlacement");
        if (placed.size() != 1) throw new AssertionError("Only the order of 25 ms should pass the threshold: " + placed.size());
        RecordedEvent event = placed.get(0);
        if (!event.getString("orderId").equals("o-25") || event.getInt("items") != 25 || event.getLong("payloadBytes") != 2048
                || !event.getString("customerType").equals("BUSINESS") || event.getLong("requestedAt") != Instant.parse("2026-01-02T10:00:00Z").toEpochMilli()
                || event.getDuration().toMillis() < 25 || event.getStackTrace() != null) {
            throw new AssertionError("The order event is wrong: " + event);
        }
        if (!"Order Placement".equals(event.getEventType().getLabel()) || !event.getEventType().getCategoryNames().equals(java.util.Arrays.asList("Acme", "Orders"))) {
            throw new AssertionError("Label and category are wrong");
        }
        List<RecordedEvent> depths = named(file, "com.acme.QueueDepth");
        if (depths.isEmpty() || depths.stream().anyMatch(e -> e.getInt("depth") != 2)) throw new AssertionError("QueueDepth should record depth 2: " + depths);
        int failures = 0;
        try { EventFieldsTest.assertEveryFieldRecorded(BadInstant.class); } catch (AssertionError e) { failures++; }
        try { EventFieldsTest.assertEveryFieldRecorded(BadDuration.class); } catch (Throwable e) { failures++; }
        if (failures != 2) throw new AssertionError("The fields test should fail for an Instant and for a field named duration: " + failures);
        Files.delete(file);
        System.out.println("DRIVER OK");
    }
}
"""

val contextDriver = """
package com.acme.orders;

public class ContextDriver {
    static final Object LOCK = new Object();

    public static void main(String[] args) throws Exception {
        Thread holder = new Thread(() -> { synchronized (LOCK) { try { Thread.sleep(300); } catch (InterruptedException e) { } } });
        holder.start();
        Thread.sleep(50);
        RequestEvent.around("4bf92f35", () -> { synchronized (LOCK) { } });
        holder.join();
    }
}
"""

val junitClasses = listOf("com.acme.orders.EventFieldsTest", "com.acme.orders.OrderPlacementRecordingTest")

fun junit(feature: Int, classes: Path, console: Path, tests: List<String>): Result =
    exec(work, listOf(bin(feature, "java"), "-jar", console.toString(), "execute", "--disable-banner", "--class-path", classes.toString()) + tests.flatMap { listOf("--select-class", it) }, feature)

fun passed(result: Result, count: Int): Boolean =
    Regex("\\[\\s+$count tests successful\\s+]").containsMatchIn(result.output) && Regex("\\[\\s+0 tests failed\\s+]").containsMatchIn(result.output)

fun patterns() {
    val text = read(patternsFile)
    val java = blocks(text, "java", "//")
    val expected = setOf("order placement", "orders", "queue depth", "request context", "spring startup", "fields test", "stream test", "recording test")
    check(java.keys == expected, "The Java examples should be $expected, not ${java.keys}")
    val console = jar("org.junit.platform", "junit-platform-console-standalone", junitConsole)
    val java8 = listOf("order placement", "orders", "queue depth", "fields test", "recording test")

    // Java 8
    val (classes8, compiled8) = javac("patterns-8", 8, sources(java8, java) + ("com/acme/orders/Driver.java" to driver), listOf(console))
    check(compiled8.exit == 0, "The Java 8 examples should compile on JDK 8: ${compiled8.tail()}")
    val run8 = exec(work, listOf(bin(8, "java"), "-cp", "$classes8${File.pathSeparator}$console", "com.acme.orders.Driver"), 8)
    check("DRIVER OK" in run8.output, "The Java 8 examples should run on JDK 8: ${run8.tail()}")
    check(passed(junit(8, classes8, console, junitClasses), 2), "The Java 8 tests should pass on JDK 8: ${junit(8, classes8, console, junitClasses).tail()}")

    // JDK 25
    val names25 = expected - "spring startup"
    val (classes25, compiled25) = javac("patterns-25", 25, sources(names25, java) + mapOf("com/acme/orders/Driver.java" to driver, "com/acme/orders/ContextDriver.java" to contextDriver), listOf(console))
    check(compiled25.exit == 0, "The examples should compile on JDK 25: ${compiled25.tail()}")
    val run25 = exec(work, listOf(bin(25, "java"), "-cp", "$classes25${File.pathSeparator}$console", "com.acme.orders.Driver"), 25)
    check("DRIVER OK" in run25.output, "The examples should run on JDK 25: ${run25.tail()}")
    val tests25 = junit(25, classes25, console, junitClasses + "com.acme.orders.OrderPlacementStreamTest")
    check(passed(tests25, 3), "The tests should pass on JDK 25: ${tests25.tail()}")

    // @Contextual: the request's trace id on a jdk.JavaMonitorEnter
    val contextDir = Files.createDirectories(work.resolve("context"))
    exec(contextDir, listOf(bin(25, "java"), "-XX:StartFlightRecording=filename=c.jfr", "-cp", classes25.toString(), "com.acme.orders.ContextDriver"), 25)
    val monitor = jfr(25, "print", "--events", "JavaMonitorEnter", contextDir.resolve("c.jfr").toString()).output
    check("Context: Request.traceId = \"4bf92f35\"" in monitor, "@Contextual should show the trace id on the lock wait: ${monitor.take(500)}")
    check("`Context: Request.traceId = \"4bf92f35\"`" in text, "patterns.md should show the context line")

    // @Throttle
    val throttleSource = """
        package com.acme;

        import jdk.jfr.Event;
        import jdk.jfr.Name;
        import jdk.jfr.Throttle;

        public class Throttled {
            @Name("probe.Throttled") @Throttle("10/s") static class T extends Event { }

            public static void main(String[] args) {
                for (int i = 0; i < 1000; i++) new T().commit();
            }
        }
        """.trimIndent() + "\n"
    val (throttleClasses, _) = javac("throttle", 25, mapOf("com/acme/Throttled.java" to throttleSource))
    val throttleDir = Files.createDirectories(work.resolve("throttle-run"))
    exec(throttleDir, listOf(bin(25, "java"), "-XX:StartFlightRecording=filename=t.jfr", "-cp", throttleClasses.toString(), "com.acme.Throttled"), 25)
    val throttled = count(25, throttleDir.resolve("t.jfr"), "probe.Throttled")
    check(throttled in 1..10, "@Throttle(\"10/s\") should keep at most 10 of 1000 events: $throttled")

    // The annotations of the table exist, @Throttle and @Contextual only from JDK 25
    val annotations = Regex("`@([A-Z][A-Za-z]+)").findAll(read(eventsFile).substringAfter("## 3. Annotations").substringBefore("## 4.")).map { it.groupValues[1] }.toSet()
    for (annotation in annotations) {
        val newer = annotation in setOf("Throttle", "Contextual")
        for (feature in jdkFeatures) {
            val exists = exec(work, listOf(bin(feature, "javap"), "jdk.jfr.$annotation"), feature).exit == 0
            check(exists == (!newer || feature == 25), "jdk.jfr.$annotation on JDK $feature: exists=$exists")
        }
    }
    check(annotations.size == 17, "jfr-events should name 17 annotations, not ${annotations.size}: $annotations")
    val metadata = jfr(25, "metadata", "--events", "probe.Span", basics.getValue(25).file.toString())
    check(metadata.exit == 0 && "nanosAsMillis" in metadata.output, "jfr metadata --events with a file should work on JDK 25: ${metadata.tail()}")
    check("--events" !in jfr(11, "help", "metadata").output, "jfr metadata of JDK 11 should have no --events")
    check("--exact" in jfr(25, "help", "print").output && "--exact" !in jfr(21, "help", "print").output, "jfr print --exact should be new in JDK 25 among the LTS releases")

    kotlinPatterns()
    spring(java)
}

fun kotlinPatterns() {
    val kotlin = blocks(read(patternsFile), "kotlin", "//")
    check(kotlin.keys == setOf("kotlin order placement", "kotlin spring startup"), "The Kotlin examples should be kotlin order placement and kotlin spring startup: ${kotlin.keys}")
    val script = work.resolve("kotlin-patterns.main.kts")
    val example = kotlin.getValue("kotlin order placement").lines().filter { !it.startsWith("package ") }
    val imports = example.filter { it.startsWith("import ") }
    script.writeText(
        (imports + listOf("import jdk.jfr.Recording", "import jdk.jfr.consumer.RecordingFile", "import java.nio.file.Path") + example.filter { !it.startsWith("import ") } + $$"""

            val recording = Recording().apply { enable("com.acme.PaymentCall"); start() }
            val answer = pay("o-7")
            recording.stop()
            val file = Path.of("payment.jfr")
            recording.dump(file)
            val event = RecordingFile.readAllEvents(file).single { it.eventType.name == "com.acme.PaymentCall" }
            println("PROBE answer $answer")
            println("PROBE event ${event.getString("orderId")} ${event.getInt("attempts")} ${event.getLong("providerTime") >= 15_000_000} ${event.eventType.getField("providerTime").contentType}")
            """.trimIndent().lines()).joinToString("\n") + "\n"
    )
    val result = probes(exec(work, listOf("kotlin", script.toString()), 25))
    check(result["answer"] == "paid o-7" && result["event"] == "o-7 1 true jdk.jfr.Timespan", "The Kotlin event should record order id, attempts and the provider time in nanoseconds: $result")
}

/** The startup of Spring Boot 3.5 and 4.2 as JFR events, in Java and Kotlin. */
fun spring(javaBlocks: Map<String, String>) {
    val kotlinc = Path.of(exec(work, listOf("sh", "-c", "command -v kotlinc"), 25).output.trim()).toRealPath()
    val kotlinLib = kotlinc.parent.parent.resolve("lib")
    val bashBlocks = blocks(read(patternsFile), "bash", "#")
    for ((line, boot) in boots) {
        val dir = project("spring-$line", mapOf("pom.xml" to """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.acme</groupId>
              <artifactId>startup</artifactId>
              <version>1</version>
              <dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-dependencies</artifactId>
                    <version>$boot</version>
                    <type>pom</type>
                    <scope>import</scope>
                  </dependency>
                </dependencies>
              </dependencyManagement>
              <dependencies>
                <dependency>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter</artifactId>
                </dependency>
              </dependencies>
            </project>
            """.trimIndent() + "\n"))
        val resolved = exec(dir, mvn("-q", "dependency:build-classpath", "-Dmdep.outputFile=cp.txt"), 25)
        check(resolved.exit == 0, "Maven should resolve Spring Boot $boot: ${resolved.tail()}")
        if (resolved.exit != 0) continue
        val classpath = read(dir.resolve("cp.txt")).trim().split(File.pathSeparator).map { Path.of(it) }
        val (classes, compiled) = javac("spring-java-$line", 25, mapOf("com/acme/Application.java" to javaBlocks.getValue("spring startup")), classpath)
        check(compiled.exit == 0, "The Spring startup example should compile with Spring Boot $boot: ${compiled.tail()}")
        val app = listOf("-cp", (listOf(classes) + classpath).joinToString(File.pathSeparator), "com.acme.Application")
        val runDir = Files.createDirectories(work.resolve("spring-run-$line"))
        val ran = runLines(bashBlocks.getValue("spring startup recording"), 25, runDir, app = app, jfrFeature = 25)
        val printed = ran.getOrNull(1)?.output.orEmpty()
        check(ran.all { it.exit == 0 } && "name = \"spring.beans.instantiate\"" in printed && "org.springframework.core.metrics.jfr.FlightRecorderStartupEvent" in printed,
            "Spring Boot $boot should record its startup steps: ${ran.map { it.tail() }}")
        // The startup recipe of jfr-analyze, on JDK 21 and 25
        for (feature in listOf(21, 25)) {
            val recipe = runLines(blocks(read(recipesFile), "bash", "#").getValue("startup").replace("startup.jfr", runDir.resolve("startup.jfr").toString()), feature, runDir)
            check(recipe.all { it.exit == 0 && "spring.beans.instantiate" in it.output }, "The startup recipe should show the Spring steps with the jfr of JDK $feature: ${recipe.map { it.tail() }}")
        }

        // Kotlin, with the all-open plugin as kotlin("plugin.spring") sets it up
        val kotlinDir = Files.createDirectories(work.resolve("spring-kotlin-$line"))
        val source = kotlinDir.resolve("Application.kt")
        source.writeText(blocks(read(patternsFile), "kotlin", "//").getValue("kotlin spring startup"))
        val out = kotlinDir.resolve("classes")
        val kotlinCompiled = exec(kotlinDir, listOf(kotlinc.toString(), "-jvm-target", "17", "-Xplugin=${kotlinLib.resolve("allopen-compiler-plugin.jar")}", "-P", "plugin:org.jetbrains.kotlin.allopen:preset=spring",
            "-cp", classpath.joinToString(File.pathSeparator), "-d", out.toString(), source.toString()), 25)
        check(kotlinCompiled.exit == 0, "The Kotlin Spring startup example should compile with Spring Boot $boot: ${kotlinCompiled.tail()}")
        val kotlinRun = exec(kotlinDir, listOf(bin(25, "java"), "-XX:StartFlightRecording=duration=60s,filename=startup.jfr", "-cp",
            (listOf(out, kotlinLib.resolve("kotlin-stdlib.jar")) + classpath).joinToString(File.pathSeparator), "com.acme.ApplicationKt"), 25)
        val kotlinPrinted = jfr(25, "print", "--events", "FlightRecorderStartupEvent", kotlinDir.resolve("startup.jfr").toString()).output
        check(kotlinRun.exit == 0 && "name = \"spring.beans.instantiate\"" in kotlinPrinted, "The Kotlin application should record its startup steps with Spring Boot $boot: ${kotlinRun.tail()}")
    }
}

// ---------------------------------------------------------------- analysis

class Workloads(val feature: Int) {
    val default: Path
    val all: Path

    init {
        val options = "jdk.FileRead#threshold=0ms"
        default = run("workload-$feature", "-XX:StartFlightRecording=filename=w.jfr,$options").resolve("w.jfr")
        all = run("workload-all-$feature", "-XX:StartFlightRecording=filename=w.jfr,$options,exceptions=all").resolve("w.jfr")
    }

    fun run(name: String, option: String): Path {
        val (dir, result) = runProbe(name, feature, listOf(option), "Workload", "0")
        if ("READY" !in result.output) problems += "The workload should run on JDK $feature: ${result.tail()}"
        return dir
    }
}

val workloads: Map<Int, Workloads> by lazy { listOf(21, 25).associateWith { Workloads(it) } }

/** Runs a block of recipes.md on [file] with the jfr of [feature]; one output per line. */
fun recipe(name: String, feature: Int, file: Path): List<Result> =
    runLines(blocks(read(recipesFile), "bash", "#").getValue(name), feature, Files.createDirectories(work.resolve("recipe-$name-$feature")), file = file)

fun analysis() {
    val names = blocks(read(recipesFile), "bash", "#").keys
    check(names == setOf("cpu", "cpu time", "allocation", "gc", "locks", "io", "exceptions", "pinning", "leaks", "method timing", "live", "startup"),
        "recipes.md should have the recipes cpu, cpu time, allocation, gc, locks, io, exceptions, pinning, leaks, method timing, live, startup: $names")
    for (feature in listOf(21, 25)) {
        val w = workloads.getValue(feature)
        fun expect(name: String, vararg expected: String) {
            val results = recipe(name, feature, w.default)
            check(results.size == expected.size, "Recipe $name has ${results.size} commands, the check ${expected.size}")
            for ((result, text) in results.zip(expected)) check(result.exit == 0 && text in result.output, "Recipe $name on JDK $feature should show $text: ${result.tail()}")
        }
        expect("cpu", "com.acme.Workload.hash(long)", "com.acme.Workload.hash", "Thread CPU Load", "CPU Load")
        expect("allocation", "com.acme.Workload.allocate()", "byte[]", "com.acme.Workload.allocate")
        expect("gc", "Total Pause Time", "Garbage Collection", "Heap Configuration", "jdk.GarbageCollection")
        expect("locks", "com.acme.Workload.locked(long)", "java.lang.Object", "jdk.JavaMonitorEnter")
        expect("io", "Socket Read", "workload", "localhost")
        val exceptions = recipe("exceptions", feature, w.default)
        check(exceptions.all { it.exit == 0 } && "Exceptions Thrown: 1,0" in exceptions[0].output, "exception-count should count every exception on JDK $feature: ${exceptions[0].tail()}")
        val byType = Regex("java\\.lang\\.IllegalStateException\\s+(\\d+)").find(exceptions[1].output)?.groupValues?.get(1)?.toInt() ?: 0
        if (feature == 21) {
            check(byType == 0, "exception-by-type of JDK 21 with default should miss the IllegalStateExceptions: $byType")
            val all = recipe("exceptions", feature, w.all)
            check("java.lang.IllegalStateException" in all[1].output && "com.acme.Workload.fail" in all[2].output, "exceptions=all should show the IllegalStateExceptions on JDK 21")
        } else {
            check(byType in 20..200 && "com.acme.Workload.fail" in exceptions[2].output, "exception-by-type of JDK 25 should count some of the 1000 IllegalStateExceptions: $byType")
        }
        val pinning = recipe("pinning", feature, w.default)
        if (feature == 21) check("com.acme.Workload.locked(long)" in pinning[0].output && "jdk.VirtualThreadPinned" in pinning[1].output, "pinned-threads of JDK 21 should show the workload: ${pinning[0].tail()}")
        else check("No events found" in pinning[0].output, "pinned-threads of JDK 25 should be empty for synchronized: ${pinning[0].tail()}")

        // state: the commands of jfr-analyze
        val state = runLines(blocks(read(analyzeFile), "bash", "#").getValue("state"), feature, Files.createDirectories(work.resolve("state-$feature")), file = w.default)
        check(state.size == 4 && state.all { it.exit == 0 && "No events found" !in it.output }, "The state commands should run on JDK $feature: ${state.map { it.tail() }}")
        check("Java Methods that Execute" in exec(work, listOf(bin(feature, "jfr"), "view", "--verbose", "hot-methods", w.default.toString()), feature).output, "jfr view --verbose should run on JDK $feature")

        // live
        val jvm = startJvm("live-$feature", feature, listOf("-XX:StartFlightRecording"), "Workload", "60000")
        val live = runLines(blocks(read(recipesFile), "bash", "#").getValue("live"), feature, Files.createDirectories(work.resolve("live-run-$feature")), pid = jvm.pid)
        val help = jcmd(feature, jvm.pid, "help", "JFR.view").output
        jvm.process.destroy()
        jvm.end()
        check(live.size == 2 && "com.acme.Workload.hash" in live[0].output && "Total Pause Time" in live[1].output, "JFR.view should show the running workload on JDK $feature: ${live.map { it.tail() }}")
        check("maxage" in help && "10m" in help, "JFR.view should read the last 10 minutes by default on JDK $feature: $help")

        // leaks
        val leakJvm = startJvm("leak-$feature", feature, listOf("-XX:StartFlightRecording=name=continuous,settings=profile"), "Workload", "60000")
        val leakDir = Files.createDirectories(work.resolve("leak-run-$feature"))
        val leaks = runLines(blocks(read(recipesFile), "bash", "#").getValue("leaks").replace(" leak.jfr", " /recordings/leak.jfr"), feature, leakDir, pid = leakJvm.pid)
        leakJvm.process.destroy()
        leakJvm.end()
        check(leaks.all { it.exit == 0 } && "jdk.OldObjectSample" in leaks[3].output && "root = " in leaks[3].output, "The leak recipe should show old objects with their GC roots on JDK $feature: ${leaks.map { it.tail() }}")
        check("com.acme.Workload\$Retained" in leaks[3].output, "The old objects should show the leak of the workload on JDK $feature")
        if ("com.acme.Workload.leak" !in leaks[2].output) notes += "memory-leaks-by-site of JDK $feature did not show the leak of the workload this time"
    }

    // The analysis pitfalls
    for (feature in jdkFeatures) {
        val printed = jfr(feature, "print", "--json", "--events", "probe.Deep", basics.getValue(feature).file.toString()).output
        check(Regex("\"lineNumber\"").findAll(printed).count() == 5 && "\"truncated\": true" in printed, "jfr print should show 5 frames on JDK $feature")
        // JDK 21 and 25: the cpu recipe on the workload
        if (feature <= 17) {
            val (samplesDir, _) = runProbe("samples-$feature", feature, listOf("-XX:StartFlightRecording=filename=s.jfr"), "Probe", "2000", "0")
            val samples = jfr(feature, "print", "--events", "jdk.ExecutionSample", "--stack-depth", "64", samplesDir.resolve("s.jfr").toString()).output
            check("com.acme.Probe.main" in samples, "jfr print of execution samples should work on JDK $feature")
        }
    }
    testedOn(analyzePitfalls, "| `jfr print` of an event with a deep stack |", *jdkFeatures.map(::label).toTypedArray())
    val chunk = killed.getValue(25).assembled
    for (feature in listOf(17, 21, 25)) {
        val result = jfr(feature, "summary", chunk.toString())
        val read = probes(exec(work, listOf(bin(feature, "java"), "-cp", classes(feature).toString(), "com.acme.Reader", chunk.toString(), "probe.Types"), feature))
        if (feature == 17) check(result.exit == 0 && read["count"] == "1", "JDK 17 should read the repository of a killed JVM: ${result.tail()}")
        else check("Recording file is stuck in locked stream state" in result.output && read["count"] == null, "JDK $feature should refuse the repository of a killed JVM: ${result.tail()}")
    }
    testedOn(analyzePitfalls, "| The repository of a killed JVM", label(17), label(21), label(25))
    testedOn(analyzePitfalls, "| `exception-by-type` for an application", label(21), label(25))
    testedOn(analyzePitfalls, "| `pinned-threads` on JDK 24 or later |", label(21), label(25))
    val (profile11, _) = runProbe("profile-11", 11, listOf("-XX:StartFlightRecording=filename=p.jfr,settings=profile"), "Probe", "500", "0")
    check("Can't find event type named 'ObjectAllocationSample'" in jfr(25, "view", "allocation-by-site", profile11.resolve("p.jfr").toString()).output &&
        count(25, profile11.resolve("p.jfr"), "jdk.ObjectAllocationInNewTLAB") > 0, "A profile recording of JDK 11 should have TLAB events and no allocation samples")
    testedOn(analyzePitfalls, "| `allocation-by-site` on a recording of JDK 11 |", label(11))
    check("Java Methods that Execute the Most" in jfr(25, "view", "hot-methods", basics.getValue(8).file.toString()).output, "The jfr of JDK 25 should read a recording of JDK 8")

    // method timing, JDK 25, on the patterns
    val (classes, _) = javac("timing", 25, sources(listOf("order placement", "orders"), blocks(read(patternsFile), "java", "//")) + ("com/acme/orders/Main.java" to """
        package com.acme.orders;

        public class Main {
            public static void main(String[] args) throws Exception {
                for (int i = 1; i <= 5; i++) new Orders().place("RETAIL", i, new byte[1], java.time.Instant.EPOCH);
            }
        }
        """.trimIndent() + "\n"))
    val timingDir = Files.createDirectories(work.resolve("timing-run"))
    val timing = runLines(blocks(read(recipesFile), "bash", "#").getValue("method timing"), 25, timingDir,
        app = listOf("-cp", classes.toString(), "com.acme.orders.Main"), file = timingDir.resolve("recording.jfr"))
    check(timing.all { accepted(it) } && Regex("com\\.acme\\.orders\\.Orders\\.place\\([^)]*\\)\\s+5\\s").containsMatchIn(timing[1].output), "method-timing should time Orders.place 5 times: ${timing.map { it.tail() }}")
    for (filter in listOf("method-timing=com.acme.orders.Orders", "method-trace=com.acme.orders.Orders::place")) {
        val dir = Files.createDirectories(work.resolve("filter-${filter.hashCode()}"))
        val run = exec(dir, listOf(bin(25, "java"), "-XX:StartFlightRecording=filename=f.jfr,$filter", "-cp", classes.toString(), "com.acme.orders.Main"), 25)
        val event = if (filter.startsWith("method-trace")) "jdk.MethodTrace" else "jdk.MethodTiming"
        val printed = jfr(25, "print", "--events", event, dir.resolve("f.jfr").toString()).output
        check(accepted(run) && "com.acme.orders.Orders.place" in printed, "$filter should record $event: ${run.tail()}")
    }

    // The views that the skills name exist; those that JDK 21 does not have are marked JDK 25
    val text = read(analyzeFile) + read(recipesFile) + read(recordFile)
    val views = Regex("`(?:jfr view(?: --[a-z]+(?: \\d+)?)* |jcmd <pid> JFR\\.view )?([a-z]+(?:-[a-z]+)+)`").findAll(text).map { it.groupValues[1] }.toSet() +
        Regex("jfr view(?: --[a-z]+(?: \\d+)?)* ([a-z]+(?:-[a-z]+)+) ").findAll(text).map { it.groupValues[1] }.toSet()
    // jfr help view does not list every view, so each one runs on a recording of JDK 21 and 25
    val help25 = jfr(25, "help", "view").output
    val known = Regex("[a-z]+(?:-[a-z]+)+").findAll(help25.substringAfter("Java virtual machine views:").substringBefore("The <view>")).map { it.value }.toSet()
    val named = views.filter { it in known }.toSet()
    check(named.size >= 25, "The skills should name at least 25 views, found ${named.size}: $named")
    val missing21 = mutableSetOf<String>()
    for (view in named) {
        val on25 = jfr(25, "view", view, workloads.getValue(25).default.toString())
        check(on25.exit == 0, "The view $view should run on JDK 25: ${on25.tail()}")
        if ("Could not find a view" in jfr(21, "view", view, workloads.getValue(21).default.toString()).output) missing21 += view
    }
    check(missing21 == setOf("cpu-time-hot-methods", "method-timing"), "Only cpu-time-hot-methods and method-timing should be missing on JDK 21: $missing21")
    check("## One method, JDK 25" in read(recipesFile) && "On JDK 25 on Linux, CPU-time sampling" in read(recipesFile), "recipes.md should mark method timing and CPU-time sampling as JDK 25")
    check(exec(work, listOf(bin(25, "java"), "-version"), 25).exit == 0 && Regex("^\\s+jdk\\.NativeMethodSample\\s", RegexOption.MULTILINE).containsMatchIn(basics.getValue(25).summary), "jdk.NativeMethodSample should exist")

    // The Kotlin script of recipes.md
    val script = work.resolve("top-frames.main.kts")
    script.writeText(blocks(read(recipesFile), "kotlin", "//").getValue("top frames"))
    val w25 = workloads.getValue(25).default
    val top = exec(work, listOf("kotlin", script.toString(), w25.toString(), "jdk.ExecutionSample", "main"), 25)
    check(top.exit == 0 && Regex("^\\s+\\d+\\s+com\\.acme\\.Workload\\.hash$", RegexOption.MULTILINE).containsMatchIn(top.output), "The top frames script should find Workload.hash: ${top.tail()}")
    val monitors = exec(work, listOf("kotlin", script.toString(), w25.toString(), "jdk.JavaMonitorEnter"), 25)
    check(monitors.exit == 0 && "com.acme.Workload.locked" in monitors.output, "The top frames script should find the lock: ${monitors.tail()}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/jfr")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        val status = if (url.startsWith("https://bugs.openjdk.org/")) curl(url, "-o", "/dev/null", "-w", "%{http_code}").output.trim().toInt()
            else send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
    }
    val boot = send("https://docs.spring.io/spring-boot/reference/features/spring-application.html").body()
    check("id=\"features.spring-application.startup-tracking\"" in boot && "FlightRecorderApplicationStartup" in boot, "The Spring Boot page should have the startup-tracking section with FlightRecorderApplicationStartup")
    val event = send("https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/Event.html").body().replace(Regex("<[^>]+>"), "")
    check("Supported reference types are: String, Thread and Class." in event.replace(Regex("\\s+"), " "), "The Event page should still list String, Thread and Class")
    val jep349 = send("https://openjdk.org/jeps/349").body()
    check("once every second" in jep349, "JEP 349 should still say that JFR flushes once every second")
    val jep491 = send("https://openjdk.org/jeps/491").body()
    check("Synchronize Virtual Threads without Pinning" in jep491 && Regex("Release</[^>]+>\\s*<[^>]+>24<").containsMatchIn(jep491), "JEP 491 should be in JDK 24")
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

val tested = mutableMapOf<Path, MutableMap<String, MutableSet<String>>>()

fun testedOn(file: Path, text: String, vararg where: String) {
    tested.getOrPut(file) { mutableMapOf() }.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of each pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    for (file in listOf(recordPitfalls, eventsPitfalls, analyzePitfalls)) {
        val probed = tested[file].orEmpty()
        val rows = read(file).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
        for (row in rows) {
            val keys = probed.keys.filter { row.startsWith(it) }
            check(keys.size == 1, "${file.fileName}: no probe, or more than one, for the pitfall: ${row.take(80)}")
            if (keys.size != 1) continue
            val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
            check(last.split(Regex(",\\s*")).toSet() == probed.getValue(keys[0]), "${file.fileName}, ${keys[0]}: the last cell should be ${probed.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
        }
    }
}

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).filter { it.isNotBlank() }.takeLast(20).joinToString("\n").take(3000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>, feature: Int, environment: Map<String, String> = emptyMap()): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = jdks.getValue(feature).toString()
    // KOTLIN_RUNNER, which the kotlin command sets for this script, turns kotlinc into the script runner
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "KOTLIN_RUNNER")) builder.environment().remove(name)
    builder.environment().putAll(environment)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun get(url: String): String {
    val response = send(url)
    if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $url")
    return response.body()
}

fun curl(url: String, vararg options: String): Result = exec(work, listOf("curl", "-s", "-L", "--retry", "3") + options + url, 25)

fun jar(group: String, artifact: String, version: String): Path = download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+(\\.\\d+)+")) }.toList()

fun newest(versions: List<String>): String = versions.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val metadata = name == "maven-metadata.xml"
    val target = cache.resolve(if (metadata) path.replace('/', '_') else name)
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
val missing = jdkFeatures - jdks.keys
if (missing.isNotEmpty()) {
    System.err.println("Needs JDK $missing as well, in JAVA_HOME_<n>_X64 or ~/.sdkman/candidates/java.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-jfr")
val only = System.getenv("JFR_ONLY")?.split(",")?.toSet()
fun step(name: String, block: () -> Unit) {
    if (only != null && name !in only) return
    val start = System.currentTimeMillis()
    try {
        block()
    } catch (e: Exception) {
        problems += "$name failed: $e\n${e.stackTraceToString().lines().take(8).joinToString("\n")}"
    }
    System.err.println("$name: ${(System.currentTimeMillis() - start) / 1000} s")
}
step("versions") { versions() }
step("jdkTable") { jdkTable() }
step("settings") { settingsTables() }
step("recordCommands") { recordCommands() }
step("recordingPitfalls") { recordingPitfalls() }
step("eventPitfalls") { eventPitfalls() }
step("patterns") { patterns() }
step("analysis") { analysis() }
step("links") { links() }
if (only == null) compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
