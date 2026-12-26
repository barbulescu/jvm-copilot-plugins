#!/usr/bin/env kotlin
/*
 * Checks the crypto plugin. Run from the repository root with JDK 25:
 * kotlin tests/crypto/VerifyCrypto.main.kts
 *
 * It needs JDK 8, 11, 17 and 21 as well, from JAVA_HOME_<n>_X64 or ~/.sdkman. It reads the providers of each JDK for the
 * table of versions, runs a probe for each pitfall on the JDKs that its row names, in Kotlin with the kotlin command, and
 * with Spring Security Crypto 6.5 and 7.2. It compiles the examples of patterns.md and migrations.md, runs their tests with
 * JUnit and a driver that uses each of them, on JDK 25 and, for the Java 8 ones, on JDK 8. It runs the grep commands of
 * migrations.md on code with each misuse and on the examples, and SpotBugs with find-sec-bugs in Maven as crypto-legacy
 * configures it. It compares the versions with Maven Central and the Spring Boot BOMs and checks every link. It needs no
 * Docker. Everything is cached in $TMPDIR/verify-crypto, with its own local Maven repository, so ~/.m2 stays as it is.
 */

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

val code: Path = Path.of("plugins/crypto/skills/crypto-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val legacyFile: Path = Path.of("plugins/crypto/skills/crypto-legacy/SKILL.md")
val migrationsFile: Path = Path.of("plugins/crypto/skills/crypto-legacy/references/migrations.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-crypto")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
var work: Path = Path.of(".")

// The versions that the skills name. For a new version, change them here and in the skills.
val springSecurity = mapOf("6.5" to "6.5.11", "7.2" to "7.2.1")
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val bouncyCastle = "1.87"
val commonsLogging = "1.3.5"
val junitConsole = "1.14.5"
val spotbugsPlugin = "4.10.5.0"
val findSecBugs = "1.14.0"
val mavenVersion = "3.9.16"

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

/** Compiles [sources] with the javac of [feature] into a new folder. */
fun javac(name: String, feature: Int, sources: Map<String, String>, classpath: List<Path> = emptyList()): Pair<Path, Result> {
    val dir = project(name, sources.mapKeys { "src/${it.key}" })
    val out = dir.resolve("classes")
    Files.createDirectories(out)
    val files = sources.keys.map { dir.resolve("src/$it").toString() }
    val cp = if (classpath.isEmpty()) emptyList() else listOf("-cp", classpath.joinToString(java.io.File.pathSeparator))
    return out to exec(dir, listOf(bin(feature, "javac"), "-nowarn", "-encoding", "UTF-8", "-d", out.toString()) + cp + files, feature)
}

fun java(dir: Path, feature: Int, classpath: List<Path>, main: String, vararg args: String, options: List<String> = emptyList()): Result =
    exec(dir, listOf(bin(feature, "java")) + options + listOf("-cp", classpath.joinToString(java.io.File.pathSeparator), main) + args, feature)

fun probes(result: Result): Map<String, String> =
    Regex("^PROBE ([^ ]+) (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2] }

// ---------------------------------------------------------------- versions

fun bootPom(version: String) = read(download("org/springframework/boot/spring-boot-dependencies/$version/spring-boot-dependencies-$version.pom"))

fun managed(boot: String, name: String): String = Regex("<$name\\.version>([^<]+)</$name\\.version>").find(bootPom(boot))?.groupValues?.get(1) ?: "none"

fun crypto(version: String): Path = download("org/springframework/security/spring-security-crypto/$version/spring-security-crypto-$version.jar")

fun javap(jar: Path, type: String, verbose: Boolean = false): String =
    exec(work, listOf(bin(25, "javap")) + (if (verbose) listOf("-v") else emptyList()) + listOf("-cp", jar.toString(), type), 25).output

fun hasClass(jar: Path, type: String): Boolean = ZipFile(jar.toFile()).use { it.getEntry(type.replace('.', '/') + ".class") != null }

fun versions() {
    for ((line, boot) in boots) {
        val expected = springSecurity.getValue(if (line == "3.5") "6.5" else "7.2")
        check(managed(boot, "spring-security") == expected, "Spring Boot $boot should have Spring Security $expected, not ${managed(boot, "spring-security")}")
    }
    check("Spring Boot 3.5 has 6.5, Spring Boot 4.2 has 7.2" in read(codeFile), "crypto-code should say which Spring Security Crypto Spring Boot 3.5 and 4.2 have")
    val all = versionsOf("org/springframework/security/spring-security-crypto")
    for ((line, version) in springSecurity) {
        val newest = newest(all.filter { it.startsWith("$line.") })
        if (compare(newest, version) > 0) notes += "Maven Central has Spring Security Crypto $newest, the skills name $version"
    }
    for ((artifact, version) in listOf(
        "org/bouncycastle/bcprov-jdk18on" to bouncyCastle,
        "com/h3xstream/findsecbugs/findsecbugs-plugin" to findSecBugs,
        "com/github/spotbugs/spotbugs-maven-plugin" to spotbugsPlugin,
    )) {
        val newest = newest(versionsOf(artifact).filter { it.matches(Regex("[0-9.]+")) })
        if (compare(newest, version) > 0) notes += "Maven Central has $artifact $newest, the skills name $version"
    }
    val legacy = read(legacyFile)
    check("<version>$spotbugsPlugin</version>" in legacy && "<version>$findSecBugs</version>" in legacy, "crypto-legacy should configure SpotBugs $spotbugsPlugin and find-sec-bugs $findSecBugs")
    check("Tested on SpotBugs ${spotbugsPlugin.substringBeforeLast('.')} with find-sec-bugs $findSecBugs and JDK 25." in flat(legacy), "crypto-legacy should say on which versions SpotBugs was tested")
    val patterns = flat(read(patternsFile))
    check("with ${springSecurity.values.joinToString(" and ")} and Bouncy Castle $bouncyCastle" in patterns, "patterns.md should name Spring Security Crypto ${springSecurity.values} and Bouncy Castle $bouncyCastle")
    check("The tests ran with JUnit ${junitConsole.replace("1.", "5.").substringBeforeLast('.')}." in patterns, "patterns.md should name JUnit 5.14")
    check("with ${springSecurity.values.joinToString(" and ")} and Bouncy Castle $bouncyCastle" in flat(read(migrationsFile)), "migrations.md should name the versions")

    // The table of Spring Security Crypto
    val encryptors = "org.springframework.security.crypto.encrypt.Encryptors"
    check("queryableText" in javap(crypto("5.8.16"), encryptors) && "queryableText" !in javap(crypto("6.0.0"), encryptors), "Encryptors.queryableText should be gone in 6.0")
    val password4j = "org.springframework.security.crypto.password4j.Password4jPasswordEncoder"
    check(!hasClass(crypto("6.5.11"), password4j) && hasClass(crypto("7.0.0"), password4j), "The Password4j encoders should come in 7.0")
    val gcm = "org.springframework.security.crypto.encrypt.AesGcmBytesEncryptor"
    val cbc = "org.springframework.security.crypto.encrypt.AesCbcBytesEncryptor"
    check(!hasClass(crypto("7.1.0"), gcm) && hasClass(crypto("7.2.0"), gcm) && !hasClass(crypto("7.1.0"), cbc) && hasClass(crypto("7.2.0"), cbc), "AesGcmBytesEncryptor and AesCbcBytesEncryptor should come in 7.2")
    fun deprecated(version: String, method: String) =
        javap(crypto(version), encryptors, verbose = true).substringAfter(" $method(java.lang.CharSequence, java.lang.CharSequence);").substringBefore("public static").contains("Deprecated: true")
    for (method in listOf("stronger", "standard", "delux", "text")) {
        check(!deprecated("7.1.0", method) && deprecated("7.2.0", method), "Encryptors.$method should be deprecated from 7.2")
    }
    val skill = read(codeFile)
    for (row in listOf(
        "| 6.0 | `Encryptors.queryableText` is gone: it encrypted the same text to the same ciphertext |",
        "| 7.0 | Password encoders on Password4j in `org.springframework.security.crypto.password4j` |",
        "| 7.2 | `AesGcmBytesEncryptor` and `AesCbcBytesEncryptor`; `Encryptors.stronger`, `standard`, `delux` and `text` deprecated |",
    )) check(row in skill, "crypto-code should have the row $row")
}

// ---------------------------------------------------------------- JDK versions

val algorithms = """
import java.security.*;
import java.security.interfaces.*;
import javax.crypto.*;

public class Algorithms {
    static boolean service(String type, String algorithm) {
        for (Provider provider : Security.getProviders()) {
            if (provider.getService(type, algorithm) != null) return true;
        }
        return false;
    }

    static boolean has(String name) throws Exception {
        String kind = name.substring(0, name.indexOf(':'));
        String algorithm = name.substring(name.indexOf(':') + 1);
        try {
            if (kind.equals("cipher")) return Cipher.getInstance(algorithm) != null;
            if (kind.equals("skf")) return SecretKeyFactory.getInstance(algorithm) != null;
            if (kind.equals("mac")) return Mac.getInstance(algorithm) != null;
            if (kind.equals("class")) return Class.forName(algorithm) != null;
        } catch (GeneralSecurityException | ClassNotFoundException e) {
            return false;
        }
        if (kind.equals("keystore")) return KeyStore.getDefaultType().equals(algorithm);
        if (kind.equals("defaults")) {
            int aes = KeyGenerator.getInstance("AES").generateKey().getEncoded().length * 8;
            int rsa = ((RSAPublicKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic()).getModulus().bitLength();
            int ec = ((ECPublicKey) KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic()).getParams().getCurve().getField().getFieldSize();
            if (aes == 256 && rsa == 3072 && ec == 384) return true;
            if (aes == 128 && rsa == 2048 && ec == 256) return false;
            throw new IllegalStateException("aes=" + aes + " rsa=" + rsa + " ec=" + ec);
        }
        return service(kind, algorithm);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("PROBE version " + System.getProperty("java.version"));
        for (String name : args) System.out.println("PROBE " + name + " " + has(name));
    }
}
""".trimStart()

/** [backports]: the first update of an older JDK that has the feature, such as 21 to 13 for 21.0.13. */
class Feature(val row: String, val since: Int, val names: List<String>, val backports: Map<Int, Int> = emptyMap())

val features = listOf(
    Feature("| `AES/GCM/NoPadding`, `PBKDF2WithHmacSHA256`, `HmacSHA256`, RSA-OAEP | 8 |", 8,
        listOf("cipher:AES/GCM/NoPadding", "skf:PBKDF2WithHmacSHA256", "mac:HmacSHA256", "cipher:RSA/ECB/OAEPPadding")),
    Feature("| `SecureRandom` `DRBG`; PKCS12 the default keystore type | 9 |", 9, listOf("SecureRandom:DRBG", "keystore:pkcs12")),
    Feature("| `ChaCha20-Poly1305`; `X25519` and `X448`; `SHA256withECDSAinP1363Format` | 11 |", 11,
        listOf("cipher:ChaCha20-Poly1305", "KeyAgreement:X25519", "KeyAgreement:X448", "Signature:SHA256withECDSAinP1363Format")),
    Feature("| `Ed25519` and `Ed448` | 15 |", 15, listOf("Signature:Ed25519", "Signature:Ed448")),
    Feature("| `HexFormat`; AES key wrap `AES/KW/NoPadding` | 17 |", 17, listOf("class:java.util.HexFormat", "cipher:AES/KW/NoPadding")),
    Feature("| Default sizes RSA 3072, EC P-384, AES 256 (before: 2048, P-256, 128) | 19 |", 19, listOf("defaults:new")),
    Feature("| `DHKEM` with the `KEM` API | 21 |", 21, listOf("KEM:DHKEM")),
    Feature("| `ML-KEM` and `ML-DSA`, resistant to quantum computers | 24; 17.0.21 and 21.0.13 |", 24, listOf("KEM:ML-KEM", "Signature:ML-DSA"), mapOf(17 to 21, 21 to 13)),
    Feature("| `KDF` API with `HKDF-SHA256` | 25 |", 25, listOf("KDF:HKDF-SHA256")),
)

/** The update of a java.version: 492 for 1.8.0_492, 21 for 17.0.21, 0 for 25. */
fun update(version: String): Int =
    if (version.startsWith("1.8.0_")) version.removePrefix("1.8.0_").substringBefore('-').toInt()
    else version.split('.', '-', '+').getOrNull(2)?.toIntOrNull() ?: 0

fun jdkTable() {
    val skill = read(codeFile)
    val (classes, compiled) = javac("algorithms", 8, mapOf("Algorithms.java" to algorithms))
    check(compiled.exit == 0, "Algorithms should compile on JDK 8: ${compiled.tail()}")
    val names = features.flatMap { it.names }.toTypedArray()
    val found = jdks.keys.associateWith { feature -> probes(java(work, feature, listOf(classes), "Algorithms", *names)) }
    for (feature in features) {
        check(feature.row in skill, "crypto-code should have the row ${feature.row}")
        for ((jdk, result) in found) {
            val has = jdk >= feature.since || feature.backports[jdk]?.let { update(result.getValue("version")) >= it } == true
            for (name in feature.names) check(result[name] == has.toString(), "JDK ${result["version"]} should ${if (has) "have" else "not have"} $name: ${result[name]}")
        }
    }
    val rows = skill.substringAfter("## 3. JDK versions").substringBefore("## 4.").lines().filter { it.startsWith("| ") && !it.startsWith("| Feature ") }
    check(rows.size == features.size, "The table of JDK versions should have ${features.size} rows, not ${rows.size}")
}

// ---------------------------------------------------------------- pitfalls

val probeSource = """
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.*;
import java.security.spec.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;

public class Probes {
    static final SecureRandom RANDOM = new SecureRandom();
    static final byte[] AMOUNT = "amount=100;to=42".getBytes(StandardCharsets.UTF_8);

    interface Probe {
        Object run() throws Exception;
    }

    static void probe(String name, Probe probe) {
        String result;
        try {
            result = String.valueOf(probe.run());
        } catch (Throwable e) {
            result = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        System.out.println("PROBE " + name + " " + result);
    }

    static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static Cipher gcm(int mode, SecretKey key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, iv));
        return cipher;
    }

    public static void main(String[] args) throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        final SecretKey key = generator.generateKey();
        final OAEPParameterSpec sha256 = new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
        KeyPairGenerator rsaGenerator = KeyPairGenerator.getInstance("RSA");
        rsaGenerator.initialize(2048);
        final KeyPair rsa = rsaGenerator.generateKeyPair();

        probe("ecb", () -> {
            byte[] twoBlocks = "same 16 B block!same 16 B block!".getBytes(StandardCharsets.UTF_8);
            Cipher aes = Cipher.getInstance("AES");
            aes.init(Cipher.ENCRYPT_MODE, key);
            byte[] out = aes.doFinal(twoBlocks);
            Cipher ecb = Cipher.getInstance("AES/ECB/PKCS5Padding");
            ecb.init(Cipher.ENCRYPT_MODE, key);
            return "equalBlocks=" + Arrays.equals(Arrays.copyOfRange(out, 0, 16), Arrays.copyOfRange(out, 16, 32))
                    + " iv=" + aes.getIV() + " sameAsEcb=" + Arrays.equals(out, ecb.doFinal(twoBlocks));
        });
        probe("cbcFlip", () -> {
            Cipher cbc = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cbc.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cbc.getIV();
            byte[] ciphertext = cbc.doFinal(AMOUNT);
            iv[7] ^= '1' ^ '9';
            Cipher decrypt = Cipher.getInstance("AES/CBC/PKCS5Padding");
            decrypt.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(iv));
            return utf8(decrypt.doFinal(ciphertext));
        });
        probe("gcmFlip", () -> {
            byte[] iv = random(12);
            byte[] ciphertext = gcm(Cipher.ENCRYPT_MODE, key, iv).doFinal(AMOUNT);
            ciphertext[7] ^= '1' ^ '9';
            return utf8(gcm(Cipher.DECRYPT_MODE, key, iv).doFinal(ciphertext));
        });
        probe("fixedIv", () -> {
            byte[][] out = new byte[2][];
            for (int i = 0; i < 2; i++) {
                Cipher cbc = Cipher.getInstance("AES/CBC/PKCS5Padding");
                cbc.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(new byte[16]));
                out[i] = cbc.doFinal("salary=90000".getBytes(StandardCharsets.UTF_8));
            }
            return "equal=" + Arrays.equals(out[0], out[1]);
        });
        probe("cbcWithoutIv", () -> {
            Cipher.getInstance("AES/CBC/PKCS5Padding").init(Cipher.DECRYPT_MODE, key);
            return "ok";
        });
        probe("gcmTwoCiphers", () -> {
            byte[] iv = random(12);
            byte[] known = "pay 100 to alice".getBytes(StandardCharsets.UTF_8);
            byte[] secret = "pin code is 4711".getBytes(StandardCharsets.UTF_8);
            byte[] first = gcm(Cipher.ENCRYPT_MODE, key, iv).doFinal(known);
            byte[] second = gcm(Cipher.ENCRYPT_MODE, key, iv).doFinal(secret);
            byte[] recovered = new byte[16];
            for (int i = 0; i < 16; i++) recovered[i] = (byte) (first[i] ^ second[i] ^ known[i]);
            return utf8(recovered);
        });
        probe("gcmSameCipherInit", () -> {
            byte[] iv = random(12);
            Cipher cipher = gcm(Cipher.ENCRYPT_MODE, key, iv);
            cipher.doFinal(AMOUNT);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return "ok";
        });
        probe("gcmSameCipherDoFinal", () -> {
            Cipher cipher = gcm(Cipher.ENCRYPT_MODE, key, random(12));
            cipher.doFinal(AMOUNT);
            cipher.doFinal(AMOUNT);
            return "ok";
        });
        probe("gcmTagInBytes", () -> {
            Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(16, random(12)));
            return "ok";
        });
        probe("gcmUpdate", () -> {
            byte[] iv = random(12);
            byte[] ciphertext = gcm(Cipher.ENCRYPT_MODE, key, iv).doFinal(new byte[1000]);
            Cipher decrypt = gcm(Cipher.DECRYPT_MODE, key, iv);
            byte[] part = decrypt.update(ciphertext, 0, 900);
            return "update=" + (part == null ? 0 : part.length) + " doFinal=" + decrypt.doFinal(ciphertext, 900, ciphertext.length - 900).length;
        });
        probe("keyFromString", () -> {
            gcm(Cipher.ENCRYPT_MODE, new SecretKeySpec("secret".getBytes(StandardCharsets.UTF_8), "AES"), random(12));
            return "ok";
        });
        probe("jks", () -> {
            KeyStore store = KeyStore.getInstance("JKS");
            store.load(null, null);
            store.setEntry("orders-1", new KeyStore.SecretKeyEntry(key), new KeyStore.PasswordProtection("changeit".toCharArray()));
            return "ok";
        });
        probe("pkcs12", () -> {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setEntry("orders-1", new KeyStore.SecretKeyEntry(key), new KeyStore.PasswordProtection("changeit".toCharArray()));
            return "ok";
        });
        probe("defaultSizes", () -> "aes=" + KeyGenerator.getInstance("AES").generateKey().getEncoded().length * 8
                + " rsa=" + ((RSAPublicKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic()).getModulus().bitLength()
                + " ec=" + ((ECPublicKey) KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic()).getParams().getCurve().getField().getFieldSize());
        probe("rsaDefault", () -> {
            Cipher encrypt = Cipher.getInstance("RSA");
            encrypt.init(Cipher.ENCRYPT_MODE, rsa.getPublic());
            byte[] ciphertext = encrypt.doFinal(AMOUNT);
            Cipher decrypt = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            decrypt.init(Cipher.DECRYPT_MODE, rsa.getPrivate());
            return utf8(decrypt.doFinal(ciphertext));
        });
        probe("oaepMgf1", () -> {
            Cipher encrypt = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            encrypt.init(Cipher.ENCRYPT_MODE, rsa.getPublic());
            byte[] ciphertext = encrypt.doFinal(AMOUNT);
            Cipher both = Cipher.getInstance("RSA/ECB/OAEPPadding");
            both.init(Cipher.DECRYPT_MODE, rsa.getPrivate(), sha256);
            String withSha256;
            try {
                withSha256 = utf8(both.doFinal(ciphertext));
            } catch (GeneralSecurityException e) {
                withSha256 = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            Cipher sha1Mgf = Cipher.getInstance("RSA/ECB/OAEPPadding");
            sha1Mgf.init(Cipher.DECRYPT_MODE, rsa.getPrivate(), new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT));
            return "sha256Mgf1=" + withSha256 + " | sha1Mgf1=" + utf8(sha1Mgf.doFinal(ciphertext));
        });
        probe("rsaTooLong", () -> {
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
            cipher.init(Cipher.ENCRYPT_MODE, rsa.getPublic(), sha256);
            cipher.doFinal(new byte[190]);
            cipher.init(Cipher.ENCRYPT_MODE, rsa.getPublic(), sha256);
            cipher.doFinal(new byte[191]);
            return "ok";
        });
        probe("ecdsaDer", () -> {
            KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
            ec.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = ec.generateKeyPair();
            Set<Integer> lengths = new TreeSet<>();
            for (int i = 0; i < 200; i++) {
                Signature signature = Signature.getInstance("SHA256withECDSA");
                signature.initSign(pair.getPrivate());
                signature.update(new byte[] {(byte) i});
                lengths.add(signature.sign().length);
            }
            return "min=" + Collections.min(lengths) + " max=" + Collections.max(lengths);
        });
        probe("pemDecoder", () -> {
            String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(rsa.getPublic().getEncoded());
            Base64.getDecoder().decode(body);
            return "ok";
        });
        probe("pemMimeDecoder", () -> {
            String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(rsa.getPublic().getEncoded());
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getMimeDecoder().decode(body))).equals(rsa.getPublic());
        });
        probe("fastHash", () -> {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < 200_000; i++) sha.digest(("warm" + i).getBytes(StandardCharsets.UTF_8));
            long start = System.nanoTime();
            for (int i = 0; i < 1_000_000; i++) sha.digest(("password" + i).getBytes(StandardCharsets.UTF_8));
            long million = (System.nanoTime() - start) / 1_000_000;
            SecretKeyFactory pbkdf2 = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            pbkdf2.generateSecret(new PBEKeySpec("warm".toCharArray(), new byte[16], 100_000, 256));
            start = System.nanoTime();
            pbkdf2.generateSecret(new PBEKeySpec("password".toCharArray(), new byte[16], 600_000, 256));
            return "millionSha256Ms=" + million + " pbkdf2Ms=" + (System.nanoTime() - start) / 1_000_000;
        });
        probe("bigIntegerHex", () -> {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest("v0".getBytes(StandardCharsets.UTF_8));
            return "first=" + (digest[0] & 0xff) + " length=" + new BigInteger(1, digest).toString(16).length()
                    + " format=" + String.format("%064x", new BigInteger(1, digest)).length();
        });
        probe("ciphertextAsString", () -> {
            int changed = 0;
            for (int i = 0; i < 100; i++) {
                byte[] ciphertext = random(32);
                if (!Arrays.equals(ciphertext, new String(ciphertext, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8))) changed++;
            }
            return changed + "/100";
        });
        probe("defaultCharset", () -> "\u00e9".getBytes().length);
        probe("sha1prng", () -> {
            SecureRandom first = SecureRandom.getInstance("SHA1PRNG");
            first.setSeed(42L);
            SecureRandom second = SecureRandom.getInstance("SHA1PRNG");
            second.setSeed(42L);
            return "same=" + (first.nextLong() == second.nextLong());
        });
        probe("javaUtilRandom", () -> {
            Random victim = new Random();
            int first = victim.nextInt();
            int second = victim.nextInt();
            int third = victim.nextInt();
            long multiplier = 0x5DEECE66DL;
            long mask = (1L << 48) - 1;
            for (long low = 0; low < (1 << 16); low++) {
                long seed = ((first & 0xffffffffL) << 16) | low;
                long next = (seed * multiplier + 0xBL) & mask;
                if ((int) (next >>> 16) == second) {
                    return "predicted=" + ((int) (((next * multiplier + 0xBL) & mask) >>> 16) == third);
                }
            }
            return "not found";
        });
    }
}
""".trimStart()

fun pitfalls() {
    val (classes, compiled) = javac("probes", 8, mapOf("Probes.java" to probeSource))
    check(compiled.exit == 0, "Probes should compile on JDK 8: ${compiled.tail()}")
    val on = jdks.keys.associateWith { probes(java(work, it, listOf(classes), "Probes")) }
    val windows = probes(java(work, 17, listOf(classes), "Probes", options = listOf("-Dfile.encoding=windows-1252")))
    val md = read(pitfallsFile)

    fun row(start: String, vararg where: Int, test: (Map<String, String>) -> Boolean) {
        for (jdk in where) check(test(on.getValue(jdk)), "Pitfall on JDK $jdk: $start ${on.getValue(jdk).entries.joinToString(" ")}".take(600))
        testedOn(start, *where.map { "JDK $it" }.toTypedArray())
    }
    fun says(vararg texts: String) {
        for (text in texts) check(text in md, "pitfalls.md should quote: $text")
    }

    row("| `Cipher.getInstance(\"AES\")` |", 8, 25) { it["ecb"] == "equalBlocks=true iv=null sameAsEcb=true" }
    row("| AES-CBC without a MAC |", 8, 25) { it["cbcFlip"] == "amount=900;to=42" && it["gcmFlip"]!!.startsWith("AEADBadTagException: Tag mismatch") }
    says("`amount=100;to=42` into `amount=900;to=42`", "`AEADBadTagException: Tag mismatch`")
    row("| A fixed IV, such as `new IvParameterSpec(new byte[16])` |", 8, 25) { it["fixedIv"] == "equal=true" }
    row("| Decrypting CBC without the IV |", 25) { it["cbcWithoutIv"] == "InvalidKeyException: Parameters missing" }
    says("`InvalidKeyException: Parameters missing`")
    row("| One key and one IV for two GCM messages, in two `Cipher` objects |", 25) { it["gcmTwoCiphers"] == "pin code is 4711" }
    row("| One key and one IV again in the same GCM `Cipher` |", 8, 25) {
        it["gcmSameCipherInit"] == "InvalidAlgorithmParameterException: Cannot reuse iv for GCM encryption" && it["gcmSameCipherDoFinal"]!!.startsWith("IllegalStateException: ")
    }
    says("`InvalidAlgorithmParameterException: Cannot reuse iv for GCM encryption`")
    row("| `new GCMParameterSpec(16, iv)`: the tag length in bytes |", 25) { it["gcmTagInBytes"] == "InvalidAlgorithmParameterException: Unsupported TLen value.  Must be one of {128, 120, 112, 104, 96}" }
    says("`InvalidAlgorithmParameterException: Unsupported TLen value.  Must be one of {128, 120, 112, 104, 96}`")
    row("| GCM decryption of a large file with `update` |", 25) { it["gcmUpdate"] == "update=0 doFinal=1000" }
    row("| `new SecretKeySpec(\"secret\".getBytes(), \"AES\")` |", 25) { it["keyFromString"] == "InvalidKeyException: Invalid AES key length: 6 bytes" }
    says("`InvalidKeyException: Invalid AES key length: 6 bytes`")
    row("| `KeyStore.getInstance(\"JKS\")` for an AES key |", 8, 25) { it["jks"] == "KeyStoreException: Cannot store non-PrivateKeys" && it["pkcs12"] == "ok" }
    says("`KeyStoreException: Cannot store non-PrivateKeys`")
    check(on.getValue(17)["defaultSizes"] == "aes=128 rsa=2048 ec=256" && on.getValue(21)["defaultSizes"] == "aes=256 rsa=3072 ec=384", "The default sizes should change between JDK 17 and 21: ${on.getValue(17)["defaultSizes"]} ${on.getValue(21)["defaultSizes"]}")
    testedOn("| `KeyGenerator` and `KeyPairGenerator` without `init` or `initialize` |", "JDK 17", "JDK 21")
    says("JDK 17 makes AES 128, RSA 2048 and EC P-256; JDK 21 makes AES 256, RSA 3072 and EC P-384")
    row("| `Cipher.getInstance(\"RSA\")` |", 8, 25) { it["rsaDefault"] == "amount=100;to=42" }
    row("| `RSA/ECB/OAEPWithSHA-256AndMGF1Padding` without `OAEPParameterSpec` |", 8, 25) { it["oaepMgf1"] == "sha256Mgf1=BadPaddingException: Padding error in decryption | sha1Mgf1=amount=100;to=42" }
    says("`BadPaddingException: Padding error in decryption`")
    row("| RSA for the data itself |", 25) { it["rsaTooLong"] == "IllegalBlockSizeException: Data must not be longer than 190 bytes" }
    says("`IllegalBlockSizeException: Data must not be longer than 190 bytes`")
    row("| `SHA256withECDSA` for an ES256 JWT |", 25) { Regex("min=(\\d+) max=72").find(it["ecdsaDer"]!!)?.groupValues?.get(1)?.toInt() in 64..70 }
    says("A DER signature of up to 72 bytes, mostly 70 to 72")
    row("| A PEM body read with `Base64.getDecoder()` |", 25) { it["pemDecoder"] == "IllegalArgumentException: Illegal base64 character a" && it["pemMimeDecoder"] == "true" }
    says("`IllegalArgumentException: Illegal base64 character a`")
    row("| A fast hash for passwords, also salted |", 25) {
        val (million, pbkdf2) = Regex("millionSha256Ms=(\\d+) pbkdf2Ms=(\\d+)").find(it["fastHash"]!!)!!.destructured.toList().map(String::toInt)
        million < 1000 && pbkdf2 * 4 > million && pbkdf2 < million * 4
    }
    row("| `new BigInteger(1, digest).toString(16)` |", 25) { it["bigIntegerHex"] == "first=2 length=63 format=64" }
    row("| `new String(ciphertext, UTF_8)` to store binary data |", 25) { it["ciphertextAsString"] == "100/100" }
    check(windows["defaultCharset"] == "1" && on.getValue(25)["defaultCharset"] == "2", "getBytes() should give 1 byte on JDK 17 with windows-1252 and 2 on JDK 25: ${windows["defaultCharset"]} ${on.getValue(25)["defaultCharset"]}")
    testedOn("| `getBytes()` and `new String(bytes)` without a charset |", "JDK 17", "JDK 25")
    row("| `SecureRandom.getInstance(\"SHA1PRNG\")` with `setSeed` before the first use |", 8, 25) { it["sha1prng"] == "same=true" }
    row("| `java.util.Random` for tokens |", 25) { it["javaUtilRandom"] == "predicted=true" }
}

// ---------------------------------------------------------------- Kotlin

fun kotlinPitfalls() {
    val script = work.resolve("kotlin-probes.main.kts")
    script.writeText(
        """
        import java.security.MessageDigest
        import javax.crypto.Mac
        import javax.crypto.spec.SecretKeySpec

        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32), "HmacSHA256")) }
        val a = mac.doFinal("order 42".toByteArray())
        val b = mac.doFinal("order 42".toByteArray())
        println("PROBE byteArrays equals=${'$'}{a == b} isEqual=${'$'}{MessageDigest.isEqual(a, b)}")
        println("PROBE toString16 ${'$'}{byteArrayOf(-1, 10).joinToString("") { it.toString(16) }}")
        println("PROBE format ${'$'}{byteArrayOf(-1, 10).joinToString("") { "%02x".format(it) }}")
        """.trimIndent() + "\n"
    )
    val result = probes(exec(work, listOf("kotlin", script.toString()), 25))
    check(result["byteArrays"] == "equals=false isEqual=true", "Kotlin == on ByteArrays should be false: ${result["byteArrays"]}")
    testedOn("| `==` on two `ByteArray`s |", "Kotlin")
    check(result["toString16"] == "-1a" && result["format"] == "ff0a", "Kotlin toString(16) of bytes should be -1a: ${result["toString16"]} ${result["format"]}")
    testedOn("| `bytes.joinToString(\"\") { it.toString(16) }` |", "Kotlin")
    check("Signed bytes: `-1a` for `ff0a`" in read(pitfallsFile), "pitfalls.md should show -1a for ff0a")
}

// ---------------------------------------------------------------- Spring Security Crypto

val springProbes = """
import java.nio.charset.StandardCharsets;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.encrypt.BytesEncryptor;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.keygen.KeyGenerators;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;

public class SpringProbes {
    interface Probe {
        Object run() throws Exception;
    }

    static void probe(String name, Probe probe) {
        String result;
        try {
            result = String.valueOf(probe.run());
        } catch (Throwable e) {
            result = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        System.out.println("PROBE " + name + " " + result);
    }

    static String flipped(BytesEncryptor encryptor) {
        byte[] message = encryptor.encrypt("amount=100;to=42".getBytes(StandardCharsets.UTF_8));
        message[7] ^= '1' ^ '9';
        return new String(encryptor.decrypt(message), StandardCharsets.UTF_8);
    }

    @SuppressWarnings("deprecation")
    public static void main(String[] args) throws Exception {
        String salt = KeyGenerators.string().generateKey();
        probe("standard", () -> flipped(Encryptors.standard("vault-secret", salt)));
        probe("textIsStandard", () -> {
            String hex = Encryptors.text("vault-secret", salt).encrypt("x");
            return new String(Encryptors.standard("vault-secret", salt).decrypt(org.springframework.security.crypto.codec.Hex.decode(hex)), StandardCharsets.UTF_8);
        });
        probe("stronger", () -> flipped(Encryptors.stronger("vault-secret", salt)));
        probe("argon2", () -> new Argon2PasswordEncoder(16, 32, 1, 19_456, 2).encode("secret"));
        probe("noPrefix", () -> PasswordEncoderFactories.createDelegatingPasswordEncoder().matches("secret", "5ebe2294ecd0e0f08eab7690d2a6ee69"));
        probe("pbkdf2Iterations", () -> {
            String stored = new Pbkdf2PasswordEncoder("", 16, 310_000, Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256).encode("secret");
            return new Pbkdf2PasswordEncoder("", 16, 600_000, Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256).matches("secret", stored);
        });
        if (args.length > 0) {
            probe("withPassword", () -> {
                byte[] old = Encryptors.stronger("vault-secret", salt).encrypt("iban".getBytes(StandardCharsets.UTF_8));
                Object builder = Class.forName("org.springframework.security.crypto.encrypt.AesGcmBytesEncryptor")
                        .getMethod("withPassword", String.class, CharSequence.class).invoke(null, "vault-secret", salt);
                BytesEncryptor gcm = (BytesEncryptor) builder.getClass().getMethod("build").invoke(builder);
                return new String(gcm.decrypt(old), StandardCharsets.UTF_8);
            });
        }
    }
}
""".trimStart()

fun jar(group: String, artifact: String, version: String): Path = download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")

val logging: Path get() = jar("commons-logging", "commons-logging", commonsLogging)
val bcprov: Path get() = jar("org.bouncycastle", "bcprov-jdk18on", bouncyCastle)

fun springPitfalls() {
    for ((line, version) in springSecurity) {
        val tag = "Spring Security $line"
        val (classes, compiled) = javac("spring-probes-$line", 25, mapOf("SpringProbes.java" to springProbes), listOf(crypto(version), logging))
        check(compiled.exit == 0, "SpringProbes should compile with $version: ${compiled.tail()}")
        val without = probes(java(work, 25, listOf(classes, crypto(version), logging), "SpringProbes", *(if (line == "7.2") arrayOf("7.2") else emptyArray())))
        val with = probes(java(work, 25, listOf(classes, crypto(version), logging, bcprov), "SpringProbes"))
        check(without["standard"] == "amount=900;to=42" && without["textIsStandard"] == "x" && without["stronger"]!!.startsWith("IllegalStateException"), "$tag: Encryptors.standard should let a flipped IV through, stronger not: $without")
        testedOn("| `Encryptors.text` and `Encryptors.standard` |", tag)
        check(without["argon2"] == "NoClassDefFoundError: org/bouncycastle/crypto/params/Argon2Parameters\$Builder", "$tag: Argon2 without Bouncy Castle: ${without["argon2"]}")
        check(with["argon2"]!!.startsWith("\$argon2id\$v=19\$m=19456,t=2,p=1\$"), "$tag: Argon2 with Bouncy Castle: ${with["argon2"]}")
        testedOn("| `Argon2PasswordEncoder` without Bouncy Castle |", tag)
        check(without["noPrefix"]!!.startsWith("IllegalArgumentException: Given that there is no default password encoder configured, each password must have a password encoding prefix."), "$tag: a hash without {id}: ${without["noPrefix"]}")
        testedOn("| `DelegatingPasswordEncoder` and old hashes without `{id}` |", tag)
        check(without["pbkdf2Iterations"] == "false", "$tag: PBKDF2 with other iterations should not match")
        testedOn("| More iterations for `Pbkdf2PasswordEncoder` |", tag)
        if (line == "7.2") {
            check(without["withPassword"] == "IllegalStateException: Unable to invoke Cipher due to bad padding", "AesGcmBytesEncryptor.withPassword should not read Encryptors.stronger: ${without["withPassword"]}")
            testedOn("| `AesGcmBytesEncryptor.withPassword` for data that `Encryptors.stronger` wrote |", tag)
        }
    }
    val md = read(pitfallsFile)
    check("`NoClassDefFoundError: org/bouncycastle/crypto/params/Argon2Parameters\$Builder`" in md && "`IllegalStateException: Unable to invoke Cipher due to bad padding`" in md, "pitfalls.md should quote the Spring errors")
    // What the skills say about the key derivation, from the sources of the release
    val gcmSource = get("https://raw.githubusercontent.com/spring-projects/spring-security/${springSecurity.getValue("7.2")}/crypto/src/main/java/org/springframework/security/crypto/encrypt/AesGcmBytesEncryptor.java")
    val oldSource = get("https://raw.githubusercontent.com/spring-projects/spring-security/${springSecurity.getValue("7.2")}/crypto/src/main/java/org/springframework/security/crypto/encrypt/AesBytesEncryptor.java")
    check("DEFAULT_PBKDF2_ITERATIONS = 600_000" in gcmSource && "\"PBKDF2WithHmacSHA256\"" in gcmSource, "AesGcmBytesEncryptor should derive with 600,000 iterations of PBKDF2WithHmacSHA256")
    check(Regex("\"PBKDF2WithHmacSHA1\",\\s*new PBEKeySpec\\(password.toCharArray\\(\\), Hex.decode\\(salt\\), 1024, 256\\)").containsMatchIn(oldSource), "AesBytesEncryptor should derive with 1,024 iterations of PBKDF2WithHmacSHA1")
    check("600,000 iterations of PBKDF2WithHmacSHA256, `stronger` with 1,024 of PBKDF2WithHmacSHA1" in flat(md) && "1,024 iterations of PBKDF2WithHmacSHA1" in flat(read(migrationsFile)), "The skills should name both key derivations")
}

// ---------------------------------------------------------------- patterns

/** Every block in [language] whose first line is "// crypto: <name>", by name. */
fun blocks(markdown: String, language: String): Map<String, String> =
    Regex("```$language\\n// crypto: ([^\\n]+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).associate { it.groupValues[1] to it.groupValues[2] }

fun className(source: String): String = Regex("(?:class|interface) (\\w+)").find(source)!!.groupValues[1]

fun sources(names: Collection<String>, all: Map<String, String>): Map<String, String> =
    names.associate { name -> "com/acme/crypto/${className(all.getValue(name))}.java" to all.getValue(name) }

val driver8 = """
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStoreException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

public class Driver8 {
    static int failures;

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) throws Exception {
        common(args[0]);
        System.out.println(failures == 0 ? "DRIVER OK" : "DRIVER FAILED " + failures);
    }

    static SecretKey key;
    static Aead aead;
    static KeyPair rsa;

    static void common(String keystore) throws Exception {
        key = Keys.load(Paths.get(keystore), "changeit-1".toCharArray(), "orders-1");
        check(key.getEncoded().length == 32 && key.getAlgorithm().equals("AES"), "the keystore should hold an AES-256 key: " + key.getAlgorithm());
        try {
            Keys.load(Paths.get(keystore), "changeit-1".toCharArray(), "missing");
            check(false, "a missing alias should fail");
        } catch (KeyStoreException expected) {
        }
        aead = new Aead(Collections.singletonMap((byte) 1, key), (byte) 1);
        byte[] iban = "CH93 0076 2011 6238 5295 7".getBytes(UTF_8);
        byte[] message = aead.encrypt(iban, "customer 42".getBytes(UTF_8));
        check(message.length == 1 + 12 + iban.length + 16 && Arrays.equals(iban, aead.decrypt(message, "customer 42".getBytes(UTF_8))), "Aead with the key of the keystore");

        String stored = Pbkdf2Passwords.hash("correct horse".toCharArray());
        check(stored.startsWith("pbkdf2-sha256" + '$' + "600000" + '$'), "PBKDF2 format: " + stored);
        check(Pbkdf2Passwords.matches("correct horse".toCharArray(), stored) && !Pbkdf2Passwords.matches("wrong".toCharArray(), stored), "PBKDF2 matches");
        check(!Pbkdf2Passwords.needsRehash(stored) && Pbkdf2Passwords.needsRehash(stored.replace("600000", "1000")), "PBKDF2 needsRehash");
        check(!Pbkdf2Passwords.matches("correct horse".toCharArray(), "md5" + '$' + "x"), "PBKDF2 other format");

        String token = Tokens.newToken();
        check(token.length() == 43 && token.matches("[A-Za-z0-9_-]+") && !token.equals(Tokens.newToken()), "token: " + token);
        check(Tokens.matches(token, Tokens.storedForm(token)) && !Tokens.matches(Tokens.newToken(), Tokens.storedForm(token)), "token matches");

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        rsa = generator.generateKeyPair();
        byte[] aesKey = key.getEncoded();
        check(Arrays.equals(aesKey, RsaOaep.decrypt(rsa.getPrivate(), RsaOaep.encrypt(rsa.getPublic(), aesKey))), "RSA-OAEP round trip");
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(UTF_8)).encodeToString(rsa.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        check(Pem.publicKey(pem, "RSA").equals(rsa.getPublic()), "PEM");

        KeyPair ec = Signatures.p256();
        byte[] data = "order 42".getBytes(UTF_8);
        check(Signatures.verify("SHA256withECDSA", ec.getPublic(), data, Signatures.sign("SHA256withECDSA", ec.getPrivate(), data)), "ECDSA");

        SecretKey oldKey = new SecretKeySpec("0123456789abcdef".getBytes(UTF_8), "AES");
        Cipher legacy = Cipher.getInstance("AES");
        legacy.init(Cipher.ENCRYPT_MODE, oldKey);
        String old = Base64.getEncoder().encodeToString(legacy.doFinal("CH93".getBytes(UTF_8)));
        FieldCipher fields = new FieldCipher(aead, new LegacyEcb(oldKey));
        check("CH93".equals(fields.decrypt(old, "customer 42")) && fields.needsMigration(old), "FieldCipher reads the old ECB value");
        String v2 = fields.encrypt("CH93", "customer 42");
        check(v2.startsWith("v2:") && "CH93".equals(fields.decrypt(v2, "customer 42")) && !fields.needsMigration(v2), "FieldCipher writes v2: " + v2);
        KeyGenerator aes = KeyGenerator.getInstance("AES");
        aes.init(256);
        Map<Byte, SecretKey> keys = new HashMap<>();
        keys.put((byte) 1, key);
        keys.put((byte) 2, aes.generateKey());
        FieldCipher rotated = new FieldCipher(new Aead(keys, (byte) 2), new LegacyEcb(oldKey));
        check(rotated.needsMigration(v2) && "CH93".equals(rotated.decrypt(v2, "customer 42")) && !rotated.needsMigration(rotated.encrypt("CH93", "customer 42")), "FieldCipher after a new key");
        try {
            fields.decrypt(v2, "customer 43");
            check(false, "another context should fail");
        } catch (javax.crypto.AEADBadTagException expected) {
        }
    }
}
""".trimStart()

val driver25 = """
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.KEM;
import javax.crypto.SecretKey;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.keygen.KeyGenerators;
import org.springframework.security.crypto.password.PasswordEncoder;

public class Driver25 extends Driver8 {
    @SuppressWarnings("deprecation")
    public static void main(String[] args) throws Exception {
        common(args[0]);
        String dollar = "" + '$';

        SubKeys subKeys = new SubKeys(key, new byte[32]);
        check(Arrays.equals(subKeys.aesKey("orders/v1").getEncoded(), subKeys.aesKey("orders/v1").getEncoded())
                && !Arrays.equals(subKeys.aesKey("orders/v1").getEncoded(), subKeys.aesKey("invoices/v1").getEncoded())
                && subKeys.aesKey("orders/v1").getEncoded().length == 32 && subKeys.aesKey("orders/v1").getAlgorithm().equals("AES"), "HKDF");

        PasswordEncoder passwords = Passwords.encoder();
        String hash = passwords.encode("correct horse");
        check(hash.startsWith("{argon2id}" + dollar + "argon2id" + dollar + "v=19" + dollar + "m=19456,t=2,p=1" + dollar), "Argon2id: " + hash);
        check(passwords.matches("correct horse", hash) && !passwords.matches("wrong", hash) && !passwords.upgradeEncoding(hash), "Argon2id matches");
        String bcrypt = "{bcrypt}" + new BCryptPasswordEncoder(10).encode("x");
        check(passwords.matches("x", bcrypt) && passwords.upgradeEncoding(bcrypt), "bcrypt is read and upgraded");

        Webhooks webhooks = new Webhooks("s3cret".getBytes(UTF_8));
        byte[] body = "{\"order\":42}".getBytes(UTF_8);
        String signature = webhooks.sign(body);
        check(signature.length() == 7 + 64 && webhooks.verify(body, signature) && !webhooks.verify("{\"order\":43}".getBytes(UTF_8), signature), "webhook");
        check(!webhooks.verify(body, null) && !webhooks.verify(body, "sha256=zz") && !webhooks.verify(body, "md5=" + signature.substring(7)), "webhook with a bad header");

        byte[] v0 = "v0".getBytes(UTF_8);
        check(Digests.sha256Hex(v0).length() == 64 && Digests.sha256Hex(v0).startsWith("0") && Digests.sha256Hex(v0).equals(Digests.sha256HexOnJava8(v0)), "digests: " + Digests.sha256Hex(v0));

        byte[] data = "order 42".getBytes(UTF_8);
        KeyPair ed = Signatures.ed25519();
        byte[] edSignature = Signatures.sign("Ed25519", ed.getPrivate(), data);
        check(edSignature.length == 64 && Signatures.verify("Ed25519", ed.getPublic(), data, edSignature) && !Signatures.verify("Ed25519", ed.getPublic(), "order 43".getBytes(UTF_8), edSignature), "Ed25519");
        KeyPair ec = Signatures.p256();
        byte[] es256 = Signatures.sign("SHA256withECDSAinP1363Format", ec.getPrivate(), data);
        check(es256.length == 64 && Signatures.verify("SHA256withECDSAinP1363Format", ec.getPublic(), data, es256), "ES256");
        String edPem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(UTF_8)).encodeToString(ed.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----";
        check(Pem.publicKey(edPem, "Ed25519").equals(ed.getPublic()), "PEM Ed25519");

        KeyPair x25519 = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        KEM.Encapsulated sent = KeyExchange.send("DHKEM", x25519.getPublic());
        SecretKey received = KeyExchange.receive("DHKEM", x25519.getPrivate(), sent.encapsulation());
        check(Arrays.equals(sent.key().getEncoded(), received.getEncoded()) && received.getAlgorithm().equals("AES") && received.getEncoded().length == 32, "DHKEM");
        KeyPair mlKem = KeyPairGenerator.getInstance("ML-KEM").generateKeyPair();
        KEM.Encapsulated sentMl = KeyExchange.send("ML-KEM", mlKem.getPublic());
        SecretKey receivedMl = KeyExchange.receive("ML-KEM", mlKem.getPrivate(), sentMl.encapsulation());
        check(Arrays.equals(sentMl.key().getEncoded(), receivedMl.getEncoded()) && receivedMl.getAlgorithm().equals("AES"), "ML-KEM");
        check(KEM.getInstance("ML-KEM").newDecapsulator(mlKem.getPrivate()).decapsulate(sentMl.encapsulation()).getAlgorithm().equals("Generic"), "decapsulate without an algorithm should give a Generic key");

        LegacyPasswords legacy = new LegacyPasswords();
        String md5 = "5ebe2294ecd0e0f08eab7690d2a6ee69";
        String upgraded = legacy.login("secret", md5);
        check(upgraded != null && upgraded.startsWith("{argon2id}") && legacy.login("wrong", md5) == null && legacy.login("secret", md5.toUpperCase()) != null, "an old MD5 hash: " + upgraded);
        check(legacy.login("secret", upgraded).equals(upgraded), "an Argon2id hash stays");
        String wrapped = LegacyPasswords.wrap(md5);
        check(wrapped.startsWith("{bcrypt-md5}" + dollar + "2a" + dollar + "12" + dollar) && legacy.login("wrong", wrapped) == null, "the wrapped hash: " + wrapped);
        String fromWrapped = legacy.login("secret", wrapped);
        check(fromWrapped != null && fromWrapped.startsWith("{argon2id}"), "a wrapped hash is upgraded at the login");
        String fresh = legacy.hash("secret");
        check(fresh.startsWith("{argon2id}") && legacy.login("secret", fresh).equals(fresh), "a new hash");

        String salt = KeyGenerators.string().generateKey();
        String old = Encryptors.text("vault-secret", salt).encrypt("CH93");
        FieldCipher fields = new FieldCipher(aead, new LegacySpringText("vault-secret", salt));
        check("CH93".equals(fields.decrypt(old, "customer 42")) && fields.needsMigration(old) && !fields.needsMigration(fields.encrypt("CH93", "customer 42")), "FieldCipher reads Encryptors.text");
        System.out.println(failures == 0 ? "DRIVER OK" : "DRIVER FAILED " + failures);
    }
}
""".trimStart()

val java8 = listOf("aead", "keystore", "pbkdf2", "tokens", "rsa", "pem", "signatures", "legacy ciphertexts", "legacy ecb")

fun patterns() {
    val all = blocks(read(patternsFile), "java") + blocks(read(migrationsFile), "java")
    val expected = setOf("aead", "aead test", "keystore", "hkdf", "passwords", "pbkdf2", "tokens", "hmac", "digest", "signatures", "rsa", "kem", "pem",
        "legacy passwords", "legacy ciphertexts", "legacy ecb", "legacy spring")
    check(all.keys == expected, "The Java examples should be $expected, not ${all.keys}")
    val console = jar("org.junit.platform", "junit-platform-console-standalone", junitConsole)

    // A keystore made with the command of patterns.md
    val keytool = Regex("```bash\\n# crypto: keytool\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(read(patternsFile))!!.groupValues[1].replace("\\\n", " ").trim()
    val keys = work.resolve("keys")
    Files.createDirectories(keys)
    val made = exec(keys, listOf("sh", "-c", keytool), 25, mapOf("KEYSTORE_PASSWORD" to "changeit-1", "PATH" to "${jdks.getValue(25).resolve("bin")}:${System.getenv("PATH")}"))
    check(made.exit == 0 && keys.resolve("keys.p12").exists(), "keytool should make keys.p12: ${made.tail()}")
    val keystore = keys.resolve("keys.p12").toString()

    // Java 8
    val (classes8, compiled8) = javac("patterns-8", 8, sources(java8 + "aead test", all) + ("com/acme/crypto/Driver8.java" to driver8), listOf(console))
    check(compiled8.exit == 0, "The Java 8 examples should compile on JDK 8: ${compiled8.tail()}")
    val run8 = java(work, 8, listOf(classes8), "com.acme.crypto.Driver8", keystore)
    check("DRIVER OK" in run8.output, "The Java 8 examples should run on JDK 8: ${run8.tail()}")
    val tests8 = exec(work, listOf(bin(8, "java"), "-jar", console.toString(), "--disable-banner", "--class-path", classes8.toString(), "--select-class", "com.acme.crypto.AeadTest"), 8)
    check("[         5 tests successful      ]" in tests8.output && "[         0 tests failed          ]" in tests8.output, "AeadTest should pass on JDK 8: ${tests8.tail()}")

    // JDK 25, with each Spring Security Crypto
    for ((line, version) in springSecurity) {
        val classpath = listOf(console, crypto(version), logging, bcprov)
        val (classes, compiled) = javac("patterns-$line", 25, sources(expected, all) + mapOf("com/acme/crypto/Driver8.java" to driver8, "com/acme/crypto/Driver25.java" to driver25), classpath)
        check(compiled.exit == 0, "The examples should compile on JDK 25 with Spring Security Crypto $version: ${compiled.tail()}")
        val run = java(work, 25, listOf(classes) + classpath, "com.acme.crypto.Driver25", keystore)
        check("DRIVER OK" in run.output, "The examples should run on JDK 25 with Spring Security Crypto $version: ${run.tail()}")
        if (line == "7.2") {
            val tests = exec(work, listOf(bin(25, "java"), "-jar", console.toString(), "--disable-banner", "--class-path", classes.toString(), "--select-class", "com.acme.crypto.AeadTest"), 25)
            check("[         5 tests successful      ]" in tests.output && "[         0 tests failed          ]" in tests.output, "AeadTest should pass on JDK 25: ${tests.tail()}")
            kotlinAead(classes, keystore)
        }
    }
}

/** The Kotlin Aead reads what the Java one wrote, and the other way round. */
fun kotlinAead(javaClasses: Path, keystore: String) {
    val kotlin = blocks(read(patternsFile), "kotlin").getValue("kotlin aead").replace("package com.acme.crypto\n", "")
    val imports = kotlin.lines().filter { it.startsWith("import ") }
    val body = kotlin.lines().filter { !it.startsWith("import ") }.joinToString("\n")
    val exchange = work.resolve("exchange")
    Files.createDirectories(exchange)
    val writer = """
        package com.acme.crypto;

        import java.nio.file.Files;
        import java.nio.file.Paths;
        import java.util.Collections;
        import java.util.HexFormat;
        import javax.crypto.SecretKey;

        public class Exchange {
            public static void main(String[] args) throws Exception {
                SecretKey key = Keys.load(Paths.get(args[0]), "changeit-1".toCharArray(), "orders-1");
                Aead aead = new Aead(Collections.singletonMap((byte) 1, key), (byte) 1);
                if (args[1].equals("write")) {
                    Files.writeString(Paths.get(args[2]), HexFormat.of().formatHex(aead.encrypt("from Java".getBytes(), "ctx".getBytes())));
                } else {
                    System.out.println("PROBE java " + new String(aead.decrypt(HexFormat.of().parseHex(Files.readString(Paths.get(args[2])).trim()), "ctx".getBytes())));
                }
            }
        }
    """.trimIndent() + "\n"
    val (classes, compiled) = javac("exchange", 25, mapOf("com/acme/crypto/Exchange.java" to writer), listOf(javaClasses))
    check(compiled.exit == 0, "Exchange should compile: ${compiled.tail()}")
    val cp = listOf(classes, javaClasses)
    java(work, 25, cp, "com.acme.crypto.Exchange", keystore, "write", exchange.resolve("from-java.hex").toString())
    val script = work.resolve("kotlin-aead.main.kts")
    script.writeText(
        (imports + listOf("import java.nio.file.Files", "import java.nio.file.Path", "import java.security.KeyStore", "import java.util.HexFormat")).joinToString("\n") + "\n" + body + "\n" +
            """
            val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(Path.of(args[0])).use { load(it, "changeit-1".toCharArray()) } }
            val key = store.getKey("orders-1", "changeit-1".toCharArray()) as SecretKey
            val aead = Aead(mapOf(1.toByte() to key), 1)
            val fromJava = HexFormat.of().parseHex(Files.readString(Path.of(args[1])).trim())
            println("PROBE kotlin " + String(aead.decrypt(fromJava, "ctx".toByteArray())))
            Files.writeString(Path.of(args[2]), HexFormat.of().formatHex(aead.encrypt("from Kotlin".toByteArray(), "ctx".toByteArray())))
            val tampered = aead.encrypt("x".toByteArray(), "ctx".toByteArray()).also { it[20] = (it[20].toInt() xor 1).toByte() }
            println("PROBE kotlinTamper " + runCatching { aead.decrypt(tampered, "ctx".toByteArray()) }.exceptionOrNull()?.javaClass?.simpleName)
            println("PROBE kotlinContext " + runCatching { aead.decrypt(aead.encrypt("x".toByteArray(), "a".toByteArray()), "b".toByteArray()) }.exceptionOrNull()?.javaClass?.simpleName)
            """.trimIndent() + "\n"
    )
    val ran = exec(work, listOf("kotlin", script.toString(), keystore, exchange.resolve("from-java.hex").toString(), exchange.resolve("from-kotlin.hex").toString()), 25)
    val kotlinSide = probes(ran)
    check(kotlinSide["kotlin"] == "from Java" && kotlinSide["kotlinTamper"] == "AEADBadTagException" && kotlinSide["kotlinContext"] == "AEADBadTagException", "The Kotlin Aead should read the Java one and reject changes: $kotlinSide ${ran.tail()}")
    val javaSide = probes(java(work, 25, cp, "com.acme.crypto.Exchange", keystore, "read", exchange.resolve("from-kotlin.hex").toString()))
    check(javaSide["java"] == "from Kotlin", "The Java Aead should read the Kotlin one: $javaSide")
}

// ---------------------------------------------------------------- finding misuses

val legacyJava = """
package com.acme.legacy;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.Random;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class LegacyCrypto {
    private static final byte[] KEY = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    // spotbugs: ecb
    public byte[] encryptEcb(byte[] data) throws Exception {
        Cipher cipher = Cipher.getInstance("AES"); // finding
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY, "AES")); // finding
        return cipher.doFinal(data);
    }

    // spotbugs: cbc
    public byte[] encryptCbc(byte[] data) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding"); // finding
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec("0123456789abcdef".getBytes(), "AES"), new IvParameterSpec(new byte[16])); // finding
        return cipher.doFinal(data);
    }

    // spotbugs: utf8 key
    public byte[] encryptGcm(byte[] data, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec("0123456789abcdef".getBytes(StandardCharsets.UTF_8), "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv)); // finding
        return cipher.doFinal(data);
    }

    // spotbugs: md5
    public byte[] hashPassword(String password) throws Exception {
        return MessageDigest.getInstance("MD5").digest(password.getBytes(StandardCharsets.UTF_8)); // finding
    }

    // spotbugs: sha1
    public byte[] hashToken(String token) throws Exception {
        return MessageDigest.getInstance("SHA-1").digest(token.getBytes(StandardCharsets.UTF_8)); // finding
    }

    // spotbugs: random
    public long resetToken() {
        return new Random().nextLong(); // finding
    }

    // spotbugs: rsa
    public byte[] encryptRsa(PublicKey key, byte[] data) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA"); // finding
        cipher.init(Cipher.ENCRYPT_MODE, key);
        return cipher.doFinal(data);
    }

    // spotbugs: compare
    public boolean checkMac(byte[] expected, byte[] actual) {
        return Arrays.equals(expected, actual); // finding
    }

    // spotbugs: hex
    public String hex(byte[] digest) {
        return new BigInteger(1, digest).toString(16); // finding
    }

    // spotbugs: charset
    public byte[] bytes(String text) {
        return text.getBytes(); // finding
    }

    // spotbugs: end
}
""".trimStart()

/** Misuses that only grep sees; not compiled. */
val grepOnlyJava = """
package com.acme.legacy;

class GrepOnly {
    void misuses() throws Exception {
        javax.crypto.Cipher.getInstance("DESede/CBC/PKCS5Padding"); // finding
        javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding"); // finding
        javax.crypto.Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding"); // finding
        java.security.SecureRandom random = java.security.SecureRandom.getInstance("SHA1PRNG"); // finding
        random.setSeed(42L); // finding
        double d = Math.random(); // finding
        String text = new String(bytes); // finding
        org.springframework.security.crypto.encrypt.Encryptors.text("password", "salt"); // finding
        org.springframework.security.crypto.password.NoOpPasswordEncoder.getInstance(); // finding
        java.security.KeyStore.getInstance("JKS"); // finding
        String hash = org.apache.commons.codec.digest.DigestUtils.md5Hex(text); // finding
    }
}
""".trimStart()

val legacyKotlin = """
package com.acme.legacy

import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

object LegacyKt {
    fun token() = Random.nextLong() // finding
    fun hex(bytes: ByteArray) = bytes.joinToString("") { it.toString(16) } // finding
    fun same(a: ByteArray, b: ByteArray) = a.contentEquals(b) // finding
    fun key() = SecretKeySpec("0123456789abcdef".toByteArray(), "AES") // finding
    fun iv() = IvParameterSpec(ByteArray(16)) // finding
    fun gcm() = GCMParameterSpec(128, ByteArray(12)) // finding
}
""".trimStart()

class Search(val label: String, val command: String)

fun searches(): List<Search> {
    val block = Regex("```bash\\n# crypto: find\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(read(migrationsFile))!!.groupValues[1]
    val lines = javaLines(block)
    return lines.indices.filter { lines[it].startsWith("# ") }.map { Search(lines[it].removePrefix("# "), lines[it + 1]) }
}

/** The places "file:line" that a grep command finds below [dir]. */
fun found(dir: Path, search: Search): Set<String> {
    val result = exec(dir, listOf("sh", "-c", search.command), 25)
    return javaLines(result.output).filter { it.isNotBlank() }.map { it.removePrefix("./").split(':').take(2).joinToString(":") }.toSet()
}

fun findMisuses() {
    val sample = project("legacy", mapOf("src/main/java/com/acme/legacy/LegacyCrypto.java" to legacyJava, "src/grep/GrepOnly.java" to grepOnlyJava, "src/grep/LegacyKt.kt" to legacyKotlin))
    val all = searches()
    check(all.size == 12 && all.all { it.command.startsWith("grep -rnE --include='*.java' --include='*.kt' '") && it.command.endsWith("' .") }, "migrations.md should have 12 grep commands of the same form: ${all.map { it.label }}")
    val marked = mutableSetOf<String>()
    for ((file, text) in listOf("src/main/java/com/acme/legacy/LegacyCrypto.java" to legacyJava, "src/grep/GrepOnly.java" to grepOnlyJava, "src/grep/LegacyKt.kt" to legacyKotlin)) {
        javaLines(text).forEachIndexed { index, line -> if (line.endsWith("// finding")) marked += "$file:${index + 1}" }
    }
    val hits = all.associateWith { found(sample, it) }
    for ((search, places) in hits) check(places.isNotEmpty(), "The grep for \"${search.label}\" should find something in the legacy code")
    val missed = marked - hits.values.flatten().toSet()
    check(missed.isEmpty(), "The grep commands should find every misuse: missed $missed")

    // The examples of crypto-code are clean, but for the digests and comparisons that a reader must judge
    val clean = project("clean", (blocks(read(patternsFile), "java").map { (name, source) -> "${name.replace(' ', '-')}.java" to source } +
        blocks(read(patternsFile), "kotlin").map { (name, source) -> "${name.replace(' ', '-')}.kt" to source }).toMap())
    for (search in all.filter { !it.label.startsWith("Fast hashes") && !it.label.startsWith("Comparisons") }) {
        val places = found(clean, search)
        check(places.isEmpty(), "The grep for \"${search.label}\" should find nothing in patterns.md: $places")
    }
}

// ---------------------------------------------------------------- SpotBugs

fun spotbugs() {
    val legacy = read(legacyFile)
    val plugin = Regex("```xml\\n<!-- crypto: spotbugs -->\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(legacy)!!.groupValues[1]
    val filter = Regex("```xml\\n<!-- crypto: spotbugs filter -->\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(legacy)!!.groupValues[1]
    val pom = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.acme</groupId>
          <artifactId>legacy</artifactId>
          <version>1.0</version>
          <properties><maven.compiler.release>8</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
          <build><plugins>
        PLUGIN
          </plugins></build>
        </project>
    """.trimIndent().replace("PLUGIN", plugin) + "\n"
    val dir = project("spotbugs", mapOf("pom.xml" to pom, "spotbugs-security.xml" to filter, "src/main/java/com/acme/legacy/LegacyCrypto.java" to legacyJava))
    val command = Regex("`(mvn compile com\\.github\\.spotbugs:spotbugs-maven-plugin:check)`").find(legacy)!!.groupValues[1]
    val result = exec(dir, mvn(*command.split(' ').drop(1).toTypedArray()), 25)
    val bugs = Regex("At LegacyCrypto\\.java:\\[line (\\d+)] ([A-Z_0-9]+)").findAll(result.output).map { it.groupValues[2] to it.groupValues[1].toInt() }.toList()
    check(result.exit != 0 && bugs.isNotEmpty(), "SpotBugs should fail the build with findings: ${result.tail()}")
    val table = legacy.substringAfter("| Finding | Means |").substringBefore("\n\n")
    val listed = Regex("`([A-Z][A-Z_0-9]+)`").findAll(table).map { it.groupValues[1] }.toSet()
    val reported = bugs.map { it.first }.toSet()
    check(listed == reported, "The findings of crypto-legacy should be what SpotBugs reports: listed $listed, reported $reported")

    // Each method of the sample, by its marker; what SpotBugs did not see there
    val lines = javaLines(legacyJava)
    fun range(marker: String): IntRange {
        val start = lines.indexOfFirst { it.trim() == "// spotbugs: $marker" } + 1
        val end = (start until lines.size).first { lines[it].trim().startsWith("// spotbugs: ") }
        return start..end
    }
    fun reportedIn(marker: String) = bugs.filter { it.second in range(marker) }.map { it.first }.toSet()
    check(reportedIn("ecb").let { "ECB_MODE" in it && "HARD_CODE_KEY" !in it }, "SpotBugs should report ECB but not the key of the static final field: ${reportedIn("ecb")}")
    check("HARD_CODE_KEY" in reportedIn("cbc") && "STATIC_IV" in reportedIn("cbc"), "SpotBugs should report the literal key and the IV: ${reportedIn("cbc")}")
    for (marker in listOf("utf8 key", "rsa", "compare", "hex", "charset")) check(reportedIn(marker).isEmpty(), "SpotBugs should not report the $marker method: ${reportedIn(marker)}")
    check("It did **not** report a key from a string literal with `getBytes(StandardCharsets.UTF_8)` or in a `static final` field, `Cipher.getInstance(\"RSA\")`, `Arrays.equals` on a MAC, `BigInteger.toString(16)` of a digest, and `getBytes()` without a charset" in flat(legacy), "crypto-legacy should list what SpotBugs missed")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/crypto")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
    }
    val owasp = send("https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html").body().replace(Regex("<[^>]+>"), "")
    check("minimum configuration of 19 MiB of memory, an iteration count of 2, and 1 degree of parallelism" in owasp, "OWASP should still say 19 MiB, 2 iterations, parallelism 1 for Argon2id")
    check("PBKDF2-HMAC-SHA256: 600,000 iterations" in owasp, "OWASP should still say 600,000 iterations for PBKDF2-HMAC-SHA256")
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

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(pitfallsFile).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "pitfalls.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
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
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS")) builder.environment().remove(name)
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
work = Files.createTempDirectory("verify-crypto")
versions()
jdkTable()
pitfalls()
kotlinPitfalls()
springPitfalls()
patterns()
findMisuses()
spotbugs()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
