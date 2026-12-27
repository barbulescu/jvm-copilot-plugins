#!/usr/bin/env kotlin
/*
 * Checks the Kotlin parts of the simplify-code skill. Run from the repository root with JDK 21 to 24:
 * kotlin tests/simplify/VerifyKotlin.main.kts
 *
 * No single compiler supports all language versions, so this downloads three, and Guava, Commons Lang and Commons IO for the
 * claims. It checks the SHA-256 of each, because it runs them. Kotlin 1.9 does not run on JDK 25, and the check of
 * removeFirst() needs JDK 21.
 *
 * - Every row of the pattern tables in kotlin.md and of "In Kotlin" in libraries.md has a probe that compiles from its "since"
 *   version on, and not with the version before. The functions that became errors are errors from 2.1.
 * - Every entry in "Behaves differently" that is not "Nothing" and has no link is run with a Turkish default locale.
 * - The compiler warnings for unused code that unused.md describes, and the detekt rules and their defaults.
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
import java.util.TreeMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skill: Path = Path.of("plugins/simplify/skills/simplify-code")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-simplify")
val versions = listOf("1.4", "1.5", "1.6", "1.7", "1.8", "1.9", "2.0", "2.1", "2.2", "2.3", "2.4", "2.5")
val forever = Int.MAX_VALUE
val problems = mutableListOf<String>()
var checks = 0

data class Jar(val path: String, val sha256: String)

/** [jars] starts with the compiler and the standard library. */
data class Compiler(val languageVersions: List<String>, val jars: List<Jar>)

fun kotlinJar(artifact: String, version: String, sha256: String): Jar {
    val name = "kotlin-$artifact"
    return Jar("org/jetbrains/kotlin/$name/$version/$name-$version.jar", sha256)
}

val reflect = kotlinJar("reflect", "1.6.10", "3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203")
val coroutines = Jar(
    "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar",
    "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5",
)
val trove = Jar("org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar", "c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d")
val annotations = Jar("org/jetbrains/annotations/13.0/annotations-13.0.jar", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478")

val kotlin19 = Compiler(
    listOf("1.4", "1.5", "1.6", "1.7", "1.8", "1.9"),
    listOf(
        kotlinJar("compiler-embeddable", "1.9.25", "e39ee0b62f0ad79fd45e84334f34aaee99c7291f591ddf68e2cdcdd09b73a472"),
        kotlinJar("stdlib", "1.9.25", "f9cdcdbff1f5de85380ae526977e683726c2aa42db1ed6e6e50ae89e496e95fd"),
        kotlinJar("script-runtime", "1.9.25", "9933edd6677b6aac46d1b5effda1adee9063fbb04c746e78b403398158abaf47"),
        reflect, coroutines, annotations, trove,
    ),
)
val kotlin22 = Compiler(
    listOf("2.0", "2.1", "2.2"),
    listOf(
        kotlinJar("compiler-embeddable", "2.2.21", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
        kotlinJar("stdlib", "2.2.21", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"),
        kotlinJar("script-runtime", "2.2.21", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
        reflect, coroutines, annotations,
    ),
)
val kotlin25 = Compiler(
    listOf("2.3", "2.4", "2.5"),
    listOf(
        kotlinJar("compiler-embeddable", "2.5.0", "16f389272d6bfd2a02dde9b2f5b99048de8a55ffa03877accb45ec46fba15b81"),
        kotlinJar("stdlib", "2.5.0", "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7"),
        kotlinJar("script-runtime", "2.5.0", "a990932c6a7e24c06da8138f1641366f3ccf6b767c79a703c893e4d198789e21"),
        reflect, coroutines, annotations,
    ),
)
val compilerList = listOf(kotlin19, kotlin22, kotlin25)

val libraryJars = listOf(
    Jar("com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.jar", "97b79ec3f2c0a6313a0c2df51ce1abdf8907e6531803467b81efcaaf99b35161"),
    Jar("org/apache/commons/commons-lang3/3.22.0/commons-lang3-3.22.0.jar", "2ea88052c8662bf51874f4159467ba24b040b22dfd54d2596e11936896c76192"),
    Jar("commons-io/commons-io/2.22.0/commons-io-2.22.0.jar", "2b9a7b1f726fb86216dbd2c8321eabe0221dbd5b1be81c18e1cb53811b104758"),
)

/** Compiles from version index [since] up to, not including, [until]. */
data class Probe(val file: String, val row: String?, val since: Int, val until: Int, val source: String)

fun index(version: String): Int {
    val index = versions.indexOf(version)
    require(index >= 0) { "Unknown Kotlin version $version" }
    return index
}

fun pattern(since: String, row: String, source: String) = Probe("kotlin.md", row, index(since), forever, source)

fun library(since: String, row: String, source: String) = Probe("libraries.md", row, index(since), forever, source)

val declaredProbes = listOf(
    // kotlin.md: null handling and checks
    pattern("1.4", "`x?.name`", "fun f(x: String?) = x?.length"),
    pattern("1.4", "`x ?: fallback`", "fun f(x: String?) = x ?: \"d\""),
    pattern("1.4", "`require(valid) { \"...\" }`", "fun f(valid: Boolean) = require(valid) { \"x\" }"),
    pattern("1.4", "`check(ready) { \"...\" }`, `error(\"...\")`", "fun f(ready: Boolean) { check(ready) { \"x\" }; if (!ready) error(\"x\") }"),
    pattern("1.4", "`x.isNullOrEmpty()`", "fun f(x: String?) = x.isNullOrEmpty()"),
    pattern("1.4", "`x.orEmpty()`", "fun f(x: String?) = x.orEmpty()"),
    pattern("1.4", "`map[key] ?: fallback`", "fun f(m: Map<String, String?>) = m[\"k\"] ?: \"d\""),
    pattern("1.8", "`optional.getOrNull()`", "import kotlin.jvm.optionals.getOrNull\nfun f(o: java.util.Optional<String>) = o.getOrNull()"),
    // kotlin.md: collections
    pattern("1.4", "`filterNotNull()`", "fun f(l: List<String?>) = l.filterNotNull()"),
    pattern("1.4", "`mapNotNull { f(it) }`", "fun f(l: List<String>) = l.mapNotNull { it.toIntOrNull() }"),
    pattern("1.4", "`first { p(it) }`", "fun f(l: List<Int>) = l.first { it > 0 } + (l.firstOrNull { it > 0 } ?: 0)"),
    pattern("1.4", "`any { p(it) }`", "fun f(l: List<Int>) = l.any { it > 0 }"),
    pattern("1.4", "`flatMap { ... }`", "fun f(l: List<List<Int>>) = l.flatMap { it }"),
    pattern("1.4", "`sortedByDescending { it.rank }`", "fun f(l: List<Pair<String, Int>>) = l.sortedByDescending { it.second }"),
    pattern("1.4", "`associateBy { it.id }`", "fun f(l: List<Pair<String, Int>>) = l.associateBy { it.first }"),
    pattern("1.4", "`groupingBy { it.type }.eachCount()`", "fun f(l: List<Pair<String, Int>>) = l.groupingBy { it.first }.eachCount()"),
    pattern("1.4", "`listOfNotNull(a, b)`", "fun f(a: String?, b: String?) = listOfNotNull(a, b)"),
    pattern("1.5", "`firstNotNullOf { f(it) }`", "fun f(l: List<String>) = l.firstNotNullOf { it.toIntOrNull() }"),
    pattern("1.6", "`buildList { add(a) }`", "fun f(a: Int) = buildList { add(a) }"),
    pattern("1.9", "`Status.entries`", "enum class Status { A }\nval x = Status.entries"),
    pattern("1.9", "`0..<n`", "fun f(n: Int) = 0..<n"),
    pattern("1.4", "`list.removeFirst()`", "fun f(l: MutableList<Int>) = l.removeFirst() + l.removeLast()"),
    // kotlin.md: text
    pattern("1.5", "`lowercase()`, `uppercase()`", "fun f(s: String) = s.lowercase() + s.uppercase()"),
    pattern("1.5", "`c.code`", "fun f(c: Char) = c.code"),
    pattern("1.4", "`\"\$a-\$b\"`", "fun f(a: Int, b: Int) = \"\$a-\$b\""),
    pattern("2.2", "`\$\$\"\$price\"`", "val x = \$\$\"\$price\""),
    // kotlin.md: control flow and declarations
    pattern("1.4", "`fun total(): Long = lines.sumOf { it.price }`", "class Line(val price: Long)\nclass Order(val lines: List<Line>) { fun total(): Long = lines.sumOf { it.price } }"),
    pattern("1.4", "`r.use { it.read() }`", "fun f(r: java.io.Reader) = r.use { it.read() }"),
    pattern("1.9", "`data object Done : State()`", "sealed class State\ndata object Done : State()"),
    pattern("2.2", "`is Order if order.paid -> ship()`", "fun f(o: Any) = when (o) { is String if o.isEmpty() -> 1\n is String -> 2\n else -> 3 }"),
    pattern("2.3", "Remove the `else`", "enum class E { A, B }\nfun f(e: E): Int { if (e == E.A) return 1\n return when (e) { E.B -> 2 } }"),
    pattern("2.4", "`field = mutableListOf()`", "class C { val items: List<Int>\n field = mutableListOf() }"),
    pattern("1.4", "`compareBy<User>({ it.name }, { it.id })`", "class User(val name: String, val id: Int)\nval c = compareBy<User>({ it.name }, { it.id })"),
    // libraries.md: in Kotlin
    library("1.4", "`s.isNullOrBlank()`", "fun f(s: String?) = s.isNullOrBlank()"),
    library("1.4", "`s.isNullOrEmpty()`", "fun f(s: String?) = s.isNullOrEmpty()"),
    library("1.4", "`listOf(a, b)`", "fun f(a: Int, b: Int) = listOf(a, b)"),
    library("1.4", "`mutableListOf(a, b)`", "fun f(a: Int, b: Int) = mutableListOf(a, b)"),
    library("1.4", "`file.readText()`", "fun f(file: java.io.File) = file.readText()"),
    library("1.5", "`path.readText()`", "import kotlin.io.path.readText\nfun f(path: java.nio.file.Path) = path.readText()"),
    library("1.4", "`file.writeText(s)`", "fun f(file: java.io.File) = file.writeText(\"a\")"),
    library("1.4", "`dir.deleteRecursively()`", "fun f(dir: java.io.File) = dir.deleteRecursively()"),
)

/** Functions that became errors. The sentence in kotlin.md names the version. */
val removedProbes = listOf(
    Probe("kotlin.md", null, index("1.4"), index("2.1"), "fun f(s: String) = s.toLowerCase() + s.toUpperCase()"),
    Probe("kotlin.md", null, index("1.4"), forever, "fun f(s: String) = s.capitalize()"),
)

/** [code] is the body of a function that returns the result. */
data class Claim(val file: String, val row: String, val code: String, val expected: String)

val declarations = """
    import java.io.File
    import kotlin.io.path.readText

    fun t(f: () -> Any?): String = try { f().toString() } catch (e: Throwable) { e.javaClass.simpleName }

    fun badFile(): File = File.createTempFile("bad", ".txt").apply { writeBytes(byteArrayOf('a'.code.toByte(), 0xC3.toByte())) }

    sealed class State
    object OldDone : State()
    data object Done : State()

    fun nested(o: Any) = when (o) { is String -> if (o.isEmpty()) "ship" else "remind"; is CharSequence -> "other"; else -> "else" }
    fun guarded(o: Any) = when (o) { is String if o.isEmpty() -> "ship"; is CharSequence -> "other"; else -> "else" }

    class Closing : AutoCloseable { override fun close() { throw IllegalStateException() } }
""".trimIndent() + "\n"

val claimList = listOf(
    Claim(
        "kotlin.md", "`require(valid) { \"...\" }`",
        "return t { require(false) } + \" \" + t { check(false) } + \" \" + t { error(\"x\") }",
        "IllegalArgumentException IllegalStateException IllegalStateException",
    ),
    Claim(
        "kotlin.md", "`map[key] ?: fallback`",
        "val m: Map<String, String?> = mapOf(\"k\" to null)\nreturn \"\${m.getOrDefault(\"k\", \"d\")} \${m[\"k\"] ?: \"d\"}\"", "null d",
    ),
    Claim(
        "kotlin.md", "`first { p(it) }`",
        "var n = 0\nlistOf(1, 2, 3).filter { n++; it > 0 }.first()\nval before = n\nn = 0\nlistOf(1, 2, 3).first { n++; it > 0 }\nreturn \"\$before \$n\"", "3 1",
    ),
    Claim(
        "kotlin.md", "`any { p(it) }`",
        "var n = 0\nval c = listOf(1, 2, 3).count { n++; it > 0 } > 0\nval before = n\nn = 0\nlistOf(1, 2, 3).any { n++; it > 0 }\nreturn \"\$before \$n\"", "3 1",
    ),
    Claim(
        "kotlin.md", "`sortedByDescending { it.rank }`",
        "val l = listOf(\"a\" to 1, \"b\" to 1, \"c\" to 2)\nreturn \"\${l.sortedBy { it.second }.reversed().map { it.first }} \${l.sortedByDescending { it.second }.map { it.first }}\"",
        "[c, b, a] [c, a, b]",
    ),
    Claim(
        "kotlin.md", "`firstNotNullOf { f(it) }`",
        "var n = 0\nlistOf(1, 2, 3).mapNotNull { n++; it }.first()\nval before = n\nn = 0\nlistOf(1, 2, 3).firstNotNullOf { n++; it }\nreturn \"\$before \$n\"", "3 1",
    ),
    Claim(
        "kotlin.md", "`buildList { add(a) }`",
        "return t { (buildList { add(1) } as MutableList<Int>).add(2) } + \" \" + t { (mutableListOf(1) as MutableList<Int>).add(2) }",
        "UnsupportedOperationException true",
    ),
    Claim(
        "kotlin.md", "`lowercase()`, `uppercase()`",
        "@Suppress(\"DEPRECATION_ERROR\") val old = \"TITLE\".toLowerCase()\nreturn old + \" \" + \"TITLE\".lowercase()", "tıtle title",
    ),
    Claim("kotlin.md", "`\"\$a-\$b\"`", "return \"%.2f\".format(1.5) + \" \" + \"%s\".format(1.5) + \" \" + \"\${1.5}\"", "1,50 1.5 1.5"),
    Claim(
        "kotlin.md", "`r.use { it.read() }`",
        "val old = t { val r = Closing(); try { throw IllegalArgumentException() } finally { r.close() } }\n" +
            "val now = try { Closing().use { throw IllegalArgumentException() } } catch (e: IllegalArgumentException) { \"IllegalArgumentException+\" + e.suppressed.map { it.javaClass.simpleName } }\n" +
            "return \"\$old \$now\"",
        "IllegalStateException IllegalArgumentException+[IllegalStateException]",
    ),
    Claim("kotlin.md", "`data object Done : State()`", "return \"\${OldDone.toString().startsWith(\"OldDone@\")} \$Done\"", "true Done"),
    Claim("kotlin.md", "`is Order if order.paid -> ship()`", "return \"\${nested(\"x\")} \${guarded(\"x\")}\"", "remind other"),
    Claim("kotlin.md", "`compareBy<User>({ it.name }, { it.id })`", "return listOf(\"b\", null, \"a\").sortedWith(compareBy { it }).toString()", "[null, a, b]"),
    Claim(
        "libraries.md", "`s.isNullOrBlank()`",
        "val javaBlank = String::class.java.getMethod(\"isBlank\").invoke(\"\\u00A0\")\n" +
            "return \"\${\"\\u00A0\".isNullOrBlank()} \${org.apache.commons.lang3.StringUtils.isBlank(\"\\u00A0\")} \$javaBlank\"",
        "true false false",
    ),
    Claim(
        "libraries.md", "`listOf(a, b)`",
        "val l = listOf(1, 2) as MutableList<Int>\nl[0] = 5\n" +
            "return \"\$l \" + t { (com.google.common.collect.ImmutableList.of(1, 2) as MutableList<Int>).set(0, 5) }",
        "[5, 2] UnsupportedOperationException",
    ),
    Claim(
        "libraries.md", "`file.readText()`",
        "val bad = badFile()\nreturn (bad.readText() == org.apache.commons.io.FileUtils.readFileToString(bad, Charsets.UTF_8)).toString()", "true",
    ),
    Claim(
        "libraries.md", "`path.readText()`",
        "val bad = badFile().toPath()\nreturn \"\${bad.readText() == \"a\\uFFFD\"} \" + t { java.nio.file.Files.readString(bad) }", "true MalformedInputException",
    ),
    Claim(
        "libraries.md", "`file.writeText(s)`",
        "val d = java.nio.file.Files.createTempDirectory(\"write\").toFile()\n" +
            "return t { org.apache.commons.io.FileUtils.writeStringToFile(File(d, \"x/y.txt\"), \"a\", Charsets.UTF_8); \"ok\" } + \" \" + t { File(d, \"z/y.txt\").writeText(\"a\") }",
        "ok FileNotFoundException",
    ),
)

val removeFirstRow = "`list.removeFirst()`"

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

/** Compiles the claims with Kotlin 2.2 and runs them with a Turkish default locale. Returns claim index to result. */
fun claims(jars: List<Path>, libraries: List<Path>, dir: Path): Map<Int, String> {
    val code = StringBuilder(declarations)
    for (id in claimList.indices) code.append("\nfun c").append(id).append("(): Any? {\n").append(claimList[id].code).append("\n}\n")
    code.append("\nfun main() {\n")
    for (id in claimList.indices) code.append("    println(\"").append(id).append("\\t\" + t { c").append(id).append("() }.replace(\"\\n\", \" \"))\n")
    code.append("}\n")
    val file = Files.createDirectories(dir).resolve("Claims.kt").also { it.writeText(code.toString()) }
    val classPath = mutableListOf(jars[1])
    classPath.addAll(libraries)
    val out = dir.resolve("out")
    val result = exec(kotlinc(jars, "2.2", classPath, out, listOf(), listOf(file)))
    if (result.exit != 0) throw IllegalStateException("The claims do not compile:\n${result.output}")
    classPath.add(0, out)
    val run = exec(listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.language=tr", "-Duser.country=TR", "-cp", join(classPath), "ClaimsKt"))
    val results = TreeMap<Int, String>()
    for (line in run.output.split("\n")) {
        val parts = line.split("\t", limit = 2)
        if (parts.size == 2 && parts[0].matches(Regex("\\d+"))) results[parts[0].toInt()] = parts[1]
    }
    return results
}

/** True when the compiled class calls the Kotlin function, false when it calls the Java method. */
fun callsKotlin(jars: List<Path>, source: Path, flags: List<String>, out: Path): Boolean {
    val result = exec(kotlinc(jars, "2.2", listOf(jars[1]), out, flags, listOf(source)))
    if (result.exit != 0) throw IllegalStateException("Remove.kt does not compile:\n${result.output}")
    return String(Files.readAllBytes(out.resolve("RemoveKt.class")), Charsets.ISO_8859_1).contains("kotlin/collections/CollectionsKt")
}

/** The warnings for unused code in unused.md. */
fun warnings(compilers: Map<Compiler, List<Path>>, work: Path) {
    val source = work.resolve("Unused.kt")
    source.writeText(
        """
        class Unused {
            fun f(unusedParam: Int): Int {
                val unusedLocal = 3
                var assignedTwice = 1
                assignedTwice = 2
                return 0
            }
        }
        """.trimIndent() + "\n",
    )
    val jars19 = compilers.getValue(kotlin19)
    val jars22 = compilers.getValue(kotlin22)
    val jars25 = compilers.getValue(kotlin25)
    val k1 = exec(kotlinc(jars19, "1.9", listOf(jars19[1]), work.resolve("w19"), listOf(), listOf(source))).output
    check(
        "parameter 'unusedParam' is never used" in k1 && "variable 'unusedLocal' is never used" in k1 && "is assigned but never accessed" in k1,
        "Kotlin 1.9 should warn about the unused parameter and variables:\n$k1",
    )
    for (version in listOf("2.0", "2.2")) {
        val k2 = exec(kotlinc(jars22, version, listOf(jars22[1]), work.resolve("w$version"), listOf(), listOf(source))).output
        check("unused" !in k2 && "never" !in k2, "Kotlin $version should not warn about unused code:\n$k2")
    }
    val k25 = exec(kotlinc(jars25, "2.5", listOf(jars25[1]), work.resolve("w25"), listOf(), listOf(source))).output
    check("unused" !in k25 && "never" !in k25, "Kotlin 2.5 should not warn about unused code:\n$k25")
    val extra = exec(kotlinc(jars22, "2.2", listOf(jars22[1]), work.resolve("wextra"), listOf("-Wextra"), listOf(source))).output
    check(
        "variable is unused" in extra && "assigned value is never read" in extra && "unusedParam" !in extra,
        "-Wextra should warn about the variables and not the parameter:\n$extra",
    )
}

/** The detekt rules that unused.md and kotlin.md name, and whether they are on by default. */
fun detekt() {
    val old = config("io/gitlab/arturbosch/detekt/detekt-core/1.23.8/detekt-core-1.23.8.jar")
    val two = config("dev/detekt/detekt-core/2.0.0-alpha.8/detekt-core-2.0.0-alpha.8.jar")
    val unused = skill.resolve("references/unused.md").readText()
    val row23 = cell(unused, "detekt 1.23")
    for (rule in names(row23)) check(rule in old, "detekt 1.23 has no rule $rule")
    check("`UnusedImports`, which is off by default" in row23 && old["UnusedImports"] == "false", "UnusedImports should be off by default in detekt 1.23")
    for (rule in names(cell(unused, "detekt 2.0"))) check(rule in two, "detekt 2.0 has no rule $rule")
    check("UnusedPrivateMember" !in two, "detekt 2.0 should no longer have UnusedPrivateMember")

    val kotlinText = skill.resolve("references/kotlin.md").readText()
    val off = Regex("off by default in detekt 1.23 and 2.0: ([^\\n]*(?:\\n  [^\\n]*)*)").find(kotlinText)
    val on = Regex("On by default: ([^\\n]*(?:\\n  [^\\n]*)*)").find(kotlinText)
    check(off != null && on != null, "kotlin.md should list the detekt rules that are off and on by default")
    for (rule in names(off!!.groupValues[1])) check(old[rule] == "false" && two[rule] == "false", "detekt rule $rule should be off by default in 1.23 and 2.0")
    for (rule in names(on!!.groupValues[1])) check(old[rule] == "true" && two[rule] == "true", "detekt rule $rule should be on by default in 1.23 and 2.0")
}

fun cell(text: String, first: String): String =
    Regex("\\| " + Regex.escape(first) + " \\|([^\\n]*)\\|").find(text)?.groupValues?.get(1) ?: throw IllegalStateException("No row $first")

fun names(text: String): List<String> = Regex("`(\\w+)`").findAll(text).map { it.groupValues[1] }.toList()

/** Rule name to "true" or "false", from the default configuration of detekt. */
fun config(path: String): Map<String, String> {
    val yml = ZipFile(download(path).toFile()).use { zip ->
        String(zip.getInputStream(zip.getEntry("default-detekt-config.yml")).readAllBytes(), Charsets.UTF_8)
    }
    return Regex("\\n  (\\w+):\\n    active: (\\w+)").findAll(yml).associate { it.groupValues[1] to it.groupValues[2] }
}

val compilerError = Regex("""P(\d+)\.kt:\d+:\d+: error: (.*)""")

/** Returns the first error of each probe that does not compile. */
fun compile(jars: List<Path>, version: String, sources: Map<Int, Path>, out: Path): Map<Int, String> {
    val errors = TreeMap<Int, String>()
    // One broken file can hide errors in others, so repeat with the remaining files until nothing fails.
    while (true) {
        val files = sources.filterKeys { it !in errors }.values.toList()
        val result = exec(kotlinc(jars, version, listOf(jars[1]), out, listOf(), files))
        if (result.exit == 0) return errors
        val before = errors.size
        compilerError.findAll(result.output).forEach { errors.putIfAbsent(it.groupValues[1].toInt(), it.groupValues[2]) }
        if (errors.size == before) throw IllegalStateException("Compiler failed for $version:\n" + result.output.take(2000))
    }
}

fun kotlinc(jars: List<Path>, version: String, classPath: List<Path>, out: Path, flags: List<String>, files: List<Path>): List<String> {
    val command = mutableListOf(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", join(jars), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-cp", join(classPath),
        "-language-version", version, "-api-version", version, "-jvm-target", "17", "-d", out.toString(),
    )
    command += flags
    files.forEach { command.add(it.toString()) }
    return command
}

data class Result(val exit: Int, val output: String)

fun exec(command: List<String>): Result {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = String(process.inputStream.readAllBytes(), Charsets.UTF_8)
    return Result(process.waitFor(), output)
}

fun join(paths: List<Path>): String = paths.joinToString(File.pathSeparator)

/** Rows of the tables whose header starts with Find, or of "In Kotlin" in libraries.md, as line, find, since, difference. */
fun patternRows(file: Path, onlyInKotlin: Boolean): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var section = !onlyInKotlin
    var inside = false
    for (line in file.readLines()) {
        if (line.startsWith("## ")) section = !onlyInKotlin || line == "## In Kotlin"
        if (section && (line.startsWith("| Find |") || line.startsWith("| Library call |"))) {
            inside = true
        } else if (inside && line.startsWith("|---")) {
            continue
        } else if (inside && line.startsWith("|")) {
            val cells = line.substring(1, line.length - 1).split(Regex("""(?<!\\)\|""")).map { it.trim() }
            rows += listOf(line, cells[0], cells[2], cells[3])
        } else {
            inside = false
        }
    }
    return rows
}

fun row(rows: Map<String, List<List<String>>>, file: String, text: String): List<String>? {
    val found = rows.getValue(file).filter { text in it[0] }
    check(found.size == 1, "${found.size} rows of $file contain $text")
    return if (found.size == 1) found[0] else null
}

fun verified(jar: Jar): Path {
    val file = download(jar.path)
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    if (digest != jar.sha256) throw IOException("Wrong SHA-256 for $file: $digest")
    return file
}

fun download(path: String): Path {
    val target = cache.resolve(path.replace('/', '_'))
    if (Files.exists(target)) return target
    val part = Files.createTempFile(cache, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

val jdk = Runtime.version().feature()
if (jdk < 21 || jdk > 24) {
    System.err.println("Run this with JDK 21 to 24, not $jdk. Kotlin 1.9 fails on 25, and the removeFirst check needs 21.")
    exitProcess(2)
}
Files.createDirectories(cache)
val work: Path = Files.createTempDirectory("simplify-kotlin")
val compilers = compilerList.associateWith { compiler -> compiler.jars.map { verified(it) } }
val libraries = libraryJars.map { verified(it) }

val rows = mapOf(
    "kotlin.md" to patternRows(skill.resolve("references/kotlin.md"), false),
    "libraries.md" to patternRows(skill.resolve("references/libraries.md"), true),
)
val probed = HashSet<List<String>>()
val claimed = HashSet<List<String>>()

// Probes with every language version.
val probes = declaredProbes + removedProbes
val sources = TreeMap<Int, Path>()
for (id in probes.indices) sources[id] = work.resolve("P$id.kt").also { it.writeText("package p$id\n${probes[id].source}\n") }
val pool = Executors.newFixedThreadPool(maxOf(1, minOf(4, Runtime.getRuntime().availableProcessors() / 2)))
val results = try {
    val tasks = compilerList.flatMap { compiler ->
        compiler.languageVersions.map { version -> Callable { compile(compilers.getValue(compiler), version, sources, work.resolve("out-$version")) } }
    }
    pool.invokeAll(tasks).map { it.get() }
} finally {
    pool.shutdownNow()
}
for (id in probes.indices) {
    val probe = probes[id]
    val name = probe.row ?: probe.source
    for (v in versions.indices) {
        val error = results[v][id]
        val expected = v >= probe.since && v < probe.until
        check(!expected || error == null, "Kotlin ${versions[v]} should compile: $name\n    $error")
        check(expected || error != null, "Kotlin ${versions[v]} should not compile: $name")
    }
    if (probe.row == null) continue
    val row = row(rows, probe.file, probe.row) ?: continue
    probed += row
    check(row[2] == versions[probe.since], "${probe.file} says ${row[2]}, the probe ${versions[probe.since]}: ${probe.row}")
}
val kotlinMd = skill.resolve("references/kotlin.md").readText()
check(
    "`toLowerCase()` and `toUpperCase()` are compile errors from API version 2.1" in kotlinMd && "`capitalize()` is still only deprecated in 2.5" in kotlinMd,
    "kotlin.md should say from which version toLowerCase() is an error",
)

// Claims, with a Turkish default locale.
val claimResults = claims(compilers.getValue(kotlin22), libraries, work.resolve("claims"))
for (id in claimList.indices) {
    val claim = claimList[id]
    row(rows, claim.file, claim.row)?.let { claimed += it }
    val actual = claimResults.getOrDefault(id, "no result")
    check(actual == claim.expected, "${claim.file}, ${claim.row}: expected ${claim.expected}, got $actual")
}

// removeFirst() goes to the Java 21 method unless -Xjdk-release is set.
row(rows, "kotlin.md", removeFirstRow)?.let { claimed += it }
val removeSource = work.resolve("Remove.kt").also { it.writeText("fun f(l: MutableList<Int>) = l.removeFirst()\n") }
check(!callsKotlin(compilers.getValue(kotlin22), removeSource, listOf(), work.resolve("remove-jdk")), "removeFirst() should call the Java method when built with JDK $jdk")
check(callsKotlin(compilers.getValue(kotlin22), removeSource, listOf("-Xjdk-release=17"), work.resolve("remove-17")), "removeFirst() should call the Kotlin function with -Xjdk-release=17")

// Every row has a probe; every difference has a claim or a link.
rows.forEach { (file, list) ->
    list.forEach { row ->
        check(row in probed, "No probe for this row of $file: ${row[1]}")
        val difference = row[3]
        check(difference.startsWith("Nothing") || row in claimed || "](http" in difference, "No claim and no source for the difference in $file: ${row[1]}")
    }
}

warnings(compilers, work)
detekt()

problems.forEach(::println)
println("${probes.size} probes, ${claimList.size} claims, ${versions.size} language versions, $checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
