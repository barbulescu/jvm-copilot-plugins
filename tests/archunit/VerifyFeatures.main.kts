#!/usr/bin/env kotlin
/*
 * Checks the archunit plugin against ArchUnit itself. Run from the repository root with JDK 21 or newer:
 * kotlin tests/archunit/VerifyFeatures.main.kts
 *
 * It downloads the last patch of each ArchUnit minor version from Maven Central (about 60 MB, kept in the temp directory) and
 * checks the SHA-256.
 *
 * - Every feature in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 * - Every ArchUnit version in the Java table imports a class file of that Java version, and not of the next one.
 * - Every Java block in the skills that starts with "// archunit: N" compiles with that version and with the newest one.
 *   All its rules pass for the clean example code, and ALL OF THEM FAIL for the broken example code.
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/archunit/skills")
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-archunit")
val central = "https://repo1.maven.org/maven2/"
val java = System.getProperty("java.home") + "/bin/java"
val checks = AtomicInteger()

/** Minor version to its last patch. */
val versions: Map<String, String> = listOf("0.22.0", "0.23.1", "1.0.1", "1.1.1", "1.2.2", "1.3.2", "1.4.2", "1.5.1").associateBy { it.substringBeforeLast('.') }

/** File name without .jar to the SHA-256. An ArchUnit artifact that is not here must not exist. */
val sha256: Map<String, String> = """
    43211622eddf9f917c456b663725d403aa51145f1a57f70991dffce77a74f921 archunit-0.22.0
    0372a005be20ea3023ca4eb0c134b39699d8fed4792c6d5ac4df0c23da9b1d8c archunit-0.23.1
    be4f5adc09b564d058bb6f458f73624b80b46446c8c1cde84157db2a9e1ffdd2 archunit-1.0.1
    b64fb7d266eb22f3e9f305b6db3069860e75d57e7a96797e6e8ccf3bf78ded25 archunit-1.1.1
    9f701d2f57c78ac3ca05c1968ec415c19cbb1270b4ed3cae86964bc542bc0ab9 archunit-1.2.2
    5362404cb595b31bd92a4d0faef40adcc4bd273da0c8811abef7fcc879e7cb26 archunit-1.3.0
    541980239f010d4c3a56d36d677332d28c41c59b32ad5b072410024650cbd723 archunit-1.3.1
    e170d48f34e7167659fc58f53eb89b7c714ca6108e9a11164e60012ecf8119da archunit-1.3.2
    f4a4b420288d310c6380a1028d01138590d8b0b442ea52e4afafc61be837a482 archunit-1.4.0
    6a92458c544308e42ca534cfcbdb6f1947ea4a9ca8717e087cd671d31f2d9b0c archunit-1.4.1
    6d8adf69a3f109ebe1b395764feb07f919e9e0e2ab5e2ea141d2e6251ba7d17f archunit-1.4.2
    a4dbfc51c90005ad6ac9967672a7efb43aa6928287a57238b28e60e0a75c5c6f archunit-1.5.1
    b32e2372172ddbb39826e39a2464421677d87ab27f411f57c07e8594603dbd0a archunit-junit5-api-0.23.1
    8703f94286f664d6dee1147154bf18be2e782d5e84af7eb32b53ed3048aa16dd archunit-junit5-api-1.0.1
    6dd17024268470833a5ad0e5473ede0bdfd7224d318be15d4b2b0dcabacd6ebe archunit-junit5-api-1.2.2
    d51544cc48e1c9c805670da3876e28bb2b07e90984f5e493d15b061d11dbb71e archunit-junit5-api-1.4.2
    dc93df23e0113a82ab913a63135febe8b563a38d7e26aae12c3c7475893eeb26 archunit-junit5-api-1.5.1
    89268d7984ae364cad9cd659fadef5c3933ab75f2fbac3eedcb0a713a0e4aaf6 archunit-junit5-engine-0.23.1
    1fcd39f171d46b905466abaa613e1310818b6e14b1731b752a177fdaa360c7c3 archunit-junit5-engine-1.0.1
    c58889b7af79df3c4023199e5114830d65e8b869355bf32248bb99cb6684ede3 archunit-junit5-engine-1.2.2
    96852c6527b1b7d290f26e5e3b9d1df9df2e89375bf96279ecc5a076ab41d088 archunit-junit5-engine-1.3.2
    a3a9db142ea31a7bfd124580839dd7ffc83b292f6b09e32d2025ac24be7bc04d archunit-junit5-engine-1.5.1
    5f0106e3bfeef20c82dd20d8af13109842164a7f5935562ee2ab6aaee15ced0d archunit-junit5-engine-api-0.23.1
    d9c722c3eaf3813b537824750bd2aafc68e6e595e139eb4ac9ff82c1372467fb archunit-junit5-engine-api-1.0.1
    5dfecaa51dd3c19e654a7785aa6e443ae5767577bed53c105eacb342501e0eff archunit-junit5-engine-api-1.2.2
    d8a4c1e51fecf593abcf1a52925a48525c9fa0e0d93d9018e588b1211341fdf3 archunit-junit5-engine-api-1.5.1
    24e6d89927c7d7f36a87b083ac087df3a2c76440bea579addf3e6f8d3b052506 archunit-junit6-api-1.5.1
    beab16fb1a3e7d474e5831a9d6411f31c2e6f58b3b3330e4fd6dd84a296211fb junit-platform-console-standalone-1.14.5
    7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832 slf4j-api-2.0.17
    3716f83649ec66161a2edefd4f49df34d1dd1c51cdcf941996c6987260f0a829 slf4j-nop-2.0.17
""".trimIndent().lines().associate { it.split(" ").let { parts -> parts[1] to parts[0] } }

val libraryPaths = listOf("org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17", "org/slf4j/slf4j-nop/2.0.17/slf4j-nop-2.0.17")
val junit = "org/junit/platform/junit-platform-console-standalone/1.14.5/junit-platform-console-standalone-1.14.5"

/** Row in features.md to `artifact:class#member`, relative to com.tngtech.archunit. */
val declaredProbes = mapOf(
    "A rule without any class to check fails, `allowEmptyShould(true)`" to "archunit:lang.ArchRule#allowEmptyShould",
    "`consideringOnlyDependenciesInLayers()` and the other choices" to
        "archunit:library.Architectures\$LayeredArchitecture\$DependencySettings#consideringOnlyDependenciesInLayers",
    "`ensureAllClassesAreContainedInArchitecture()`" to "archunit:library.Architectures\$LayeredArchitecture#ensureAllClassesAreContainedInArchitecture",
    "`ArchCondition.from(predicate)`" to "archunit:lang.ArchCondition#from",
    "`testClassesShouldResideInTheSamePackageAsImplementation()`" to "archunit:library.GeneralCodingRules#testClassesShouldResideInTheSamePackageAsImplementation",
    "`DoNotIncludeGradleTestFixtures`" to "archunit:core.importer.ImportOption\$DoNotIncludeGradleTestFixtures",
    "`DEPRECATED_API_SHOULD_NOT_BE_USED`" to "archunit:library.GeneralCodingRules#DEPRECATED_API_SHOULD_NOT_BE_USED",
    "`modules()`, rules for modules and their allowed dependencies" to "archunit:library.modules.syntax.ModuleRuleDefinition",
    "`fields().should().notBeAccessedByMethodsThat(...)`" to "archunit:lang.syntax.elements.FieldsShould#notBeAccessedByMethodsThat",
    "`archunit.junit.testFilter`, run a single rule" to "archunit-junit5-engine:junit.internal.ArchUnitSystemPropertyTestFilterJUnit5",
    "`OLD_DATE_AND_TIME_CLASSES_SHOULD_NOT_BE_USED`" to "archunit:library.GeneralCodingRules#OLD_DATE_AND_TIME_CLASSES_SHOULD_NOT_BE_USED",
    "`anyParameterThat(...)`, `allParameters(...)`" to "archunit:core.domain.JavaCodeUnit\$Predicates#anyParameterThat",
    "`JavaClass.isSealed()`, `getPermittedSubclasses()`" to "archunit:core.domain.JavaClass#getPermittedSubclasses",
    "`haveAnyDependenciesThat(...)`" to "archunit:lang.conditions.ArchConditions#haveAnyDependenciesThat",
    "`@AnalyzeClasses(classes = ...)`" to "archunit-junit5-api:junit.AnalyzeClasses#classes",
    "`archunit-junit6`" to "archunit-junit6-api:junit.ArchTest",
)

/** Follows all rules in the examples. */
val clean = """
    package com.acme.shop;
    public class Shop {
        public static void main(String[] args) {
            new com.acme.shop.web.OrderController(
                    new com.acme.shop.application.PlaceOrder(new com.acme.shop.infrastructure.InMemoryOrders())).post(1);
        }
    }
    ---
    package com.acme.shop.web;
    import com.acme.shop.application.PlaceOrder;
    public class OrderController {
        private final PlaceOrder placeOrder;
        public OrderController(PlaceOrder placeOrder) { this.placeOrder = placeOrder; }
        public void post(int id) { placeOrder.place(id); }
    }
    ---
    package com.acme.shop.application;
    import com.acme.shop.domain.Order;
    import com.acme.shop.domain.Orders;
    public class PlaceOrder {
        private final Orders orders;
        public PlaceOrder(Orders orders) { this.orders = orders; }
        public void place(int id) { orders.save(new Order(id)); }
    }
    ---
    package com.acme.shop.domain;
    public record Order(int id) {}
    ---
    package com.acme.shop.domain;
    public interface Orders { void save(Order order); }
    ---
    package com.acme.shop.infrastructure;
    import com.acme.shop.domain.Order;
    import com.acme.shop.domain.Orders;
    public class InMemoryOrders implements Orders {
        private final java.util.List<Order> saved = new java.util.ArrayList<>();
        @Override public void save(Order order) { saved.add(order); }
    }
    ---
    package com.acme.store.order.api;
    public interface OrderApi {}
    ---
    package com.acme.store.order.internal;
    public class OrderTable implements com.acme.store.order.api.OrderApi {}
    ---
    package com.acme.store.billing;
    public class Invoice { com.acme.store.order.api.OrderApi order; }
""".trimIndent() + "\n"

/** Breaks every rule in the examples. */
val broken = """
    package com.acme.shop;
    public class Shop {}
    ---
    package com.acme.shop.web;
    public class OrderController {
        com.acme.shop.infrastructure.InMemoryOrders orders;
        void print() { System.out.println(orders); }
    }
    ---
    package com.acme.shop.application;
    public class PlaceOrder {
        public void place(int id) { throw new RuntimeException("not yet"); }
        public void cancel(int id) {}
    }
    ---
    package com.acme.shop.domain;
    public class Order { com.acme.shop.infrastructure.InMemoryOrders orders; }
    ---
    package com.acme.shop.infrastructure;
    public class InMemoryOrders { com.acme.shop.domain.Order order; }
    ---
    package com.acme.store.order.internal;
    public class OrderTable { com.acme.store.billing.Invoice invoice; }
    ---
    package com.acme.store.billing;
    public class Invoice {}
""".trimIndent() + "\n"

// Features

/** Table cells, like Java's String.split, which drops trailing empty cells. */
fun rows(): List<List<String>> = skills.resolve("archunit-code/references/features.md").readLines().map { line -> line.split("|").dropLastWhile { it.isEmpty() } }

fun features(): List<Callable<String>> {
    val probes = declaredProbes.toMutableMap()
    val tasks = mutableListOf<Callable<String>>()
    for (cells in rows()) {
        if (cells.size != 4 || cells[2].trim() !in versions) continue
        val row = cells[1].trim()
        val since = cells[2].trim()
        val probe = probes.remove(row)
        tasks += Callable { if (probe == null) "No probe for the row in features.md: $row" else check(row, since, probe) }
    }
    probes.keys.forEach { row -> tasks += Callable { "features.md has no row for the probe $row" } }
    return tasks
}

fun check(row: String, since: String, probe: String): String {
    checks.incrementAndGet()
    val minors = versions.keys.toList()
    val before = minors[minors.indexOf(since) - 1]
    val now = contains(since, probe)
    val earlier = contains(before, probe)
    return if (now && !earlier) "" else "$row: expected new in $since, but $before: $earlier, $since: $now"
}

fun contains(minor: String, probe: String): Boolean {
    val parts = probe.split(Regex("[:#]"))
    val version = versions.getValue(minor)
    if ("${parts[0]}-$version" !in sha256) {
        if (exists(parts[0], version)) throw IllegalStateException("No SHA-256 for ${parts[0]} $version")
        return false
    }
    ZipFile(archunit(parts[0], version).toFile()).use { zip ->
        val entry = zip.getEntry("com/tngtech/archunit/" + parts[1].replace('.', '/') + ".class")
        if (entry == null || parts.size == 2) return entry != null
        // The name as it is stored in the constant pool of a class file.
        val name = parts[2]
        val constant = "\u0001" + (name.length shr 8).toChar() + (name.length and 0xff).toChar() + name
        return String(zip.getInputStream(entry).readAllBytes(), Charsets.ISO_8859_1).contains(constant)
    }
}

// Java versions

fun javaVersions(clean: Path): List<Callable<String>> {
    val order = Files.readAllBytes(clean.resolve("com/acme/shop/domain/Order.class"))
    val source = Files.createTempDirectory(cache, "import").resolve("Import.java")
    source.writeText(
        """
        import com.tngtech.archunit.core.importer.ClassFileImporter;
        class Import {
            public static void main(String[] directories) {
                for (String directory : directories) {
                    System.out.print(new ClassFileImporter().importPath(java.nio.file.Path.of(directory)).size());
                }
            }
        }
        """.trimIndent() + "\n",
    )
    val tasks = mutableListOf<Callable<String>>()
    for (cells in rows()) {
        if (cells.size == 3 && cells[1].trim().matches(Regex("\\d+\\.\\d+\\.\\d+"))) {
            val version = cells[1].trim()
            val newest = cells[2].trim().toInt()
            tasks += Callable {
                checks.incrementAndGet()
                val result = execute(
                    listOf(
                        java, "-cp", classPath(archunit("archunit", version), libraries()), source.toString(),
                        withJavaVersion(order, newest), withJavaVersion(order, newest + 1),
                    ),
                )
                if (result.output.endsWith("10")) "" else "ArchUnit $version: expected Java $newest as the newest, but imported ${result.output}"
            }
        }
    }
    if (tasks.isEmpty()) throw IllegalStateException("No table with Java versions found")
    return tasks
}

/** A directory with a class file that looks as if it was compiled for another Java version. */
fun withJavaVersion(classFile: ByteArray, version: Int): String {
    val copy = classFile.clone()
    copy[7] = (version + 44).toByte()
    val directory = Files.createTempDirectory(cache, "java$version")
    Files.write(directory.resolve("Order.class"), copy)
    return directory.toString()
}

// Examples

fun examples(clean: Path, broken: Path): List<Callable<String>> {
    val block = Regex("```java\\R(// archunit: (\\d\\.\\d+)\\R.*?)```", RegexOption.DOT_MATCHES_ALL)
    val newest = versions.keys.last()
    val tasks = mutableListOf<Callable<String>>()
    Files.walk(skills).use { files ->
        for (file in files.filter { it.toString().endsWith(".md") }.toList()) {
            for (match in block.findAll(file.readText())) {
                val code = match.groupValues[1]
                for (version in listOf(match.groupValues[2], newest)) tasks += Callable { run(file, code, version, clean, broken) }
            }
        }
    }
    if (tasks.isEmpty()) throw IllegalStateException("No examples found")
    return tasks
}

fun run(file: Path, code: String, minor: String, clean: Path, broken: Path): String {
    checks.incrementAndGet()
    val work = Files.createTempDirectory(cache, "example")
    val source = work.resolve("Example.java").also { it.writeText(code) }
    val classes = Files.createDirectory(work.resolve("classes"))
    val version = versions.getValue(minor)
    val libraries = classPath(
        archunit("archunit", version), archunit("archunit-junit5-api", version),
        archunit("archunit-junit5-engine", version), archunit("archunit-junit5-engine-api", version), libraries(), download(junit),
    )
    val problems = compile(listOf(source), libraries, classes)
    if (problems.isNotEmpty()) return "$file does not compile with ArchUnit $minor:\n$problems"
    val passed = rules(libraries, classes, clean)
    if (!passed.matches(Regex("(?s).*\\[ +[1-9]\\d* tests successful.*")) || !passed.matches(Regex("(?s).*\\[ +0 tests failed.*"))) {
        return "$file fails for clean code with ArchUnit $minor:\n$passed"
    }
    val failed = rules(libraries, classes, broken)
    if (!failed.matches(Regex("(?s).*\\[ +0 tests successful.*")) || !failed.matches(Regex("(?s).*\\[ +[1-9]\\d* tests failed.*"))) {
        return "$file has a rule that passes for broken code with ArchUnit $minor:\n$failed"
    }
    return ""
}

fun rules(libraries: String, classes: Path, code: Path): String = execute(
    listOf(
        java, "-cp", listOf(libraries, classes.toString(), code.toString()).joinToString(File.pathSeparator),
        "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-class-path", classes.toString(), "--details", "tree",
        "--disable-ansi-colors",
    ),
).output

fun fixture(name: String, code: String): Path {
    val sources = Files.createTempDirectory(cache, name)
    val files = mutableListOf<Path>()
    for (unit in code.split(Regex("---\\R")).dropLastWhile { it.isEmpty() }) {
        val type = Regex("(?:class|record|interface) (\\w+)").find(unit) ?: throw IllegalStateException("No type in $unit")
        files.add(Files.createTempDirectory(sources, "unit").resolve(type.groupValues[1] + ".java").also { it.writeText(unit) })
    }
    val classes = Files.createDirectory(sources.resolve("classes"))
    val problems = compile(files, "", classes)
    if (problems.isNotEmpty()) throw IllegalStateException(problems)
    return classes
}

/** Returns the errors, or an empty string. Java 17, because ArchUnit 0.23 cannot read newer classes than 18. */
fun compile(sources: List<Path>, classPath: String, classes: Path): String {
    val output = ByteArrayOutputStream()
    val arguments = mutableListOf("--release", "17", "-proc:none", "-cp", classPath, "-d", classes.toString())
    sources.forEach { arguments.add(it.toString()) }
    val exitCode = ToolProvider.getSystemJavaCompiler().run(null, output, output, *arguments.toTypedArray())
    return if (exitCode == 0) "" else output.toString()
}

data class Result(val exitCode: Int, val output: String)

fun execute(command: List<String>): Result {
    val log = Files.createTempFile(cache, "log", ".txt")
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(2, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 2 minutes: $command")
    }
    return Result(process.exitValue(), log.readText())
}

// Artifacts

fun classPath(vararg entries: Any): String = entries.joinToString(File.pathSeparator)

fun libraries(): String = classPath(download(libraryPaths[0]), download(libraryPaths[1]))

fun path(artifact: String, version: String) = "com/tngtech/archunit/$artifact/$version/$artifact-$version"

fun archunit(artifact: String, version: String): Path = download(path(artifact, version))

fun exists(artifact: String, version: String): Boolean {
    val connection = URI.create(central + path(artifact, version) + ".jar").toURL().openConnection() as HttpURLConnection
    connection.requestMethod = "HEAD"
    return when (connection.responseCode) {
        200 -> true
        404 -> false
        else -> throw IOException("HTTP ${connection.responseCode} for ${connection.url}")
    }
}

val downloadLock = Any()

fun download(path: String): Path = synchronized(downloadLock) {
    val name = path.substringAfterLast('/')
    val target = cache.resolve("$name.jar")
    if (!Files.exists(target)) {
        val part = Files.createTempFile(cache, "download", ".part")
        URI.create("$central$path.jar").toURL().openStream().use { Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING) }
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(part)))
        if (digest != sha256[name]) throw IllegalStateException("Wrong SHA-256 for $name: $digest")
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE)
    }
    target
}

Files.createDirectories(cache)
val cleanClasses = fixture("clean", clean)
val brokenClasses = fixture("broken", broken)
val tasks = features() + javaVersions(cleanClasses) + examples(cleanClasses, brokenClasses)
val errors = mutableListOf<String>()
Executors.newFixedThreadPool(4).use { pool ->
    for (result in pool.invokeAll(tasks)) if (result.get().isNotEmpty()) errors += result.get()
}
errors.forEach(System.err::println)
println("${versions.size} ArchUnit versions, ${checks.get()} checks, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
