# Cryptography patterns

Each example compiled and ran on JDK 25; the ones marked Java 8 also compiled with `--release 8` and ran on JDK 8. The
tests ran with JUnit 5.14. Spring Security Crypto examples ran with 6.5.11 and 7.2.1 and Bouncy Castle 1.87.

## Encrypt data at rest (Java 8)

AES-256-GCM. Each message is the key id (1 byte), the IV (12 bytes) and the ciphertext with its 16-byte tag. The key id
lets old messages be read after a new key comes; the context, such as `"customer 42 iban"`, is associated data: a
message copied to another row fails to decrypt.

```java
// crypto: aead
package com.acme.crypto;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** AES-256-GCM with a key id. Thread-safe: a new Cipher for each call. */
public final class Aead {
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int HEADER = 1 + IV_BYTES;

    private final SecureRandom random = new SecureRandom();
    private final Map<Byte, SecretKey> keys;
    private final byte currentKeyId;

    /** All keys that old messages may use, and the id of the one for new messages. */
    public Aead(Map<Byte, SecretKey> keys, byte currentKeyId) {
        if (!keys.containsKey(currentKeyId)) {
            throw new IllegalArgumentException("No key " + currentKeyId);
        }
        this.keys = new HashMap<>(keys);
        this.currentKeyId = currentKeyId;
    }

    public byte[] encrypt(byte[] plaintext, byte[] context) throws GeneralSecurityException {
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        Cipher cipher = cipher(Cipher.ENCRYPT_MODE, currentKeyId, iv, context);
        ByteBuffer out = ByteBuffer.allocate(HEADER + cipher.getOutputSize(plaintext.length));
        out.put(currentKeyId).put(iv);
        cipher.doFinal(ByteBuffer.wrap(plaintext), out);
        return out.array();
    }

    public byte[] decrypt(byte[] message, byte[] context) throws GeneralSecurityException {
        if (message.length < HEADER + TAG_BITS / 8) {
            throw new AEADBadTagException("Message too short");
        }
        byte[] iv = new byte[IV_BYTES];
        System.arraycopy(message, 1, iv, 0, IV_BYTES);
        return cipher(Cipher.DECRYPT_MODE, message[0], iv, context).doFinal(message, HEADER, message.length - HEADER);
    }

    /** True for a message under an older key: decrypt it and encrypt it again. */
    public boolean needsNewKey(byte[] message) {
        return message[0] != currentKeyId;
    }

    private Cipher cipher(int mode, byte keyId, byte[] iv, byte[] context) throws GeneralSecurityException {
        SecretKey key = keys.get(keyId);
        if (key == null) {
            throw new AEADBadTagException("Unknown key id " + keyId);
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(new byte[] {keyId});
        cipher.updateAAD(context);
        return cipher;
    }
}
```

The same in Kotlin, with the same format, so that each can read what the other wrote:

```kotlin
// crypto: kotlin aead
package com.acme.crypto

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM with a key id. Thread-safe: a new Cipher for each call. */
class Aead(keys: Map<Byte, SecretKey>, private val currentKeyId: Byte) {
    private val keys = keys.toMap()
    private val random = SecureRandom()

    init {
        require(currentKeyId in keys) { "No key $currentKeyId" }
    }

    fun encrypt(plaintext: ByteArray, context: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = cipher(Cipher.ENCRYPT_MODE, currentKeyId, iv, context)
        val out = ByteBuffer.allocate(HEADER + cipher.getOutputSize(plaintext.size)).put(currentKeyId).put(iv)
        cipher.doFinal(ByteBuffer.wrap(plaintext), out)
        return out.array()
    }

    fun decrypt(message: ByteArray, context: ByteArray): ByteArray {
        if (message.size < HEADER + TAG_BITS / 8) throw AEADBadTagException("Message too short")
        val iv = message.copyOfRange(1, HEADER)
        return cipher(Cipher.DECRYPT_MODE, message[0], iv, context).doFinal(message, HEADER, message.size - HEADER)
    }

    /** True for a message under an older key: decrypt it and encrypt it again. */
    fun needsNewKey(message: ByteArray): Boolean = message[0] != currentKeyId

    private fun cipher(mode: Int, keyId: Byte, iv: ByteArray, context: ByteArray): Cipher {
        val key = keys[keyId] ?: throw AEADBadTagException("Unknown key id $keyId")
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, iv))
            updateAAD(byteArrayOf(keyId))
            updateAAD(context)
        }
    }

    private companion object {
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val HEADER = 1 + IV_BYTES
    }
}
```

A random 12-byte IV is safe for up to 2^32 messages per key (NIST SP 800-38D); count them, or take a new key id every
year. For more, derive a key per tenant or per table with HKDF, below.

Test that tampering fails, not only that the round trip works:

```java
// crypto: aead test
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.AEADBadTagException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

class AeadTest {
    static final byte[] IBAN = "CH93 0076 2011 6238 5295 7".getBytes(UTF_8);
    static final byte[] CONTEXT = "customer 42 iban".getBytes(UTF_8);

    static SecretKey newKey() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        return generator.generateKey();
    }

    final SecretKey key1 = newKey();
    final Aead aead = new Aead(Collections.singletonMap((byte) 1, key1), (byte) 1);

    AeadTest() throws Exception {
    }

    @Test
    void roundTrip() throws Exception {
        assertArrayEquals(IBAN, aead.decrypt(aead.encrypt(IBAN, CONTEXT), CONTEXT));
    }

    @Test
    void sameTextTwiceGivesDifferentMessages() throws Exception {
        assertFalse(Arrays.equals(aead.encrypt(IBAN, CONTEXT), aead.encrypt(IBAN, CONTEXT)));
    }

    @Test
    void changedByteFails() throws Exception {
        byte[] message = aead.encrypt(IBAN, CONTEXT);
        message[20] ^= 1;
        assertThrows(AEADBadTagException.class, () -> aead.decrypt(message, CONTEXT));
    }

    @Test
    void otherContextFails() throws Exception {
        byte[] message = aead.encrypt(IBAN, CONTEXT);
        assertThrows(AEADBadTagException.class, () -> aead.decrypt(message, "customer 43 iban".getBytes(UTF_8)));
    }

    @Test
    void oldKeyStillDecrypts() throws Exception {
        byte[] old = aead.encrypt(IBAN, CONTEXT);
        Map<Byte, SecretKey> keys = new HashMap<>();
        keys.put((byte) 1, key1);
        keys.put((byte) 2, newKey());
        Aead rotated = new Aead(keys, (byte) 2);
        assertArrayEquals(IBAN, rotated.decrypt(old, CONTEXT));
        assertTrue(rotated.needsNewKey(old));
        assertFalse(rotated.needsNewKey(rotated.encrypt(IBAN, CONTEXT)));
    }
}
```

## Keep the key in a keystore (Java 8)

Create the key once, outside the application; the password comes from the environment:

```bash
# crypto: keytool
keytool -genseckey -alias orders-1 -keyalg AES -keysize 256 \
  -keystore keys.p12 -storetype PKCS12 -storepass:env KEYSTORE_PASSWORD
```

```java
// crypto: keystore
package com.acme.crypto;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreException;
import javax.crypto.SecretKey;

public final class Keys {
    private Keys() {
    }

    public static SecretKey load(Path file, char[] password, String alias) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, password);
        }
        Key key = store.getKey(alias, password);
        if (!(key instanceof SecretKey)) {
            throw new KeyStoreException("No secret key " + alias + " in " + file);
        }
        return (SecretKey) key;
    }
}
```

A secret manager or a KMS is better than a file: the key never reaches the disk of the application. Then the
application gets a data key from it and uses it as above.

## Derive keys from one master key (JDK 25)

HKDF gives one key per purpose; a leaked orders key does not open the invoices:

```java
// crypto: hkdf
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import javax.crypto.KDF;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;

public final class SubKeys {
    private final SecretKey master;
    private final byte[] salt;

    /** salt: 32 random bytes, stored next to the master key; not secret. */
    public SubKeys(SecretKey master, byte[] salt) {
        this.master = master;
        this.salt = salt.clone();
    }

    /** An AES-256 key for one purpose, such as "orders/v1". */
    public SecretKey aesKey(String purpose) throws GeneralSecurityException {
        KDF hkdf = KDF.getInstance("HKDF-SHA256");
        return hkdf.deriveKey("AES", HKDFParameterSpec.ofExtract()
                .addIKM(master)
                .addSalt(salt)
                .thenExpand(purpose.getBytes(UTF_8), 32));
    }
}
```

On JDK 24 the `KDF` API is a preview; before, derive with a library or keep a key per purpose in the keystore.

## Hash passwords

With Spring Security Crypto, also without Spring Security. Argon2id needs `org.bouncycastle:bcprov-jdk18on`; the
parameters are the minimum of OWASP: 19 MiB, 2 iterations and a parallelism of 1. The encoded hash keeps the
parameters, so they can change later, and `upgradeEncoding` says which hashes to compute again at the next login:

```java
// crypto: passwords
package com.acme.crypto;

import java.util.HashMap;
import java.util.Map;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

public final class Passwords {
    private Passwords() {
    }

    public static PasswordEncoder encoder() {
        Map<String, PasswordEncoder> encoders = new HashMap<>();
        // salt 16 bytes, hash 32 bytes, parallelism 1, memory 19,456 KiB, 2 iterations
        encoders.put("argon2id", new Argon2PasswordEncoder(16, 32, 1, 19_456, 2));
        encoders.put("bcrypt", new BCryptPasswordEncoder(12));
        return new DelegatingPasswordEncoder("argon2id", encoders);
    }
}
```

With the JDK only (Java 8), PBKDF2 with the iterations in the stored value, so that they can rise:

```java
// crypto: pbkdf2
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Stores "pbkdf2-sha256$iterations$salt$hash", salt and hash in Base64. */
public final class Pbkdf2Passwords {
    public static final int ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Pbkdf2Passwords() {
    }

    public static String hash(char[] password) throws GeneralSecurityException {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return format(ITERATIONS, salt, pbkdf2(password, salt, ITERATIONS));
    }

    public static boolean matches(char[] password, String stored) throws GeneralSecurityException {
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !parts[0].equals("pbkdf2-sha256")) {
            return false;
        }
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        return MessageDigest.isEqual(expected, pbkdf2(password, salt, Integer.parseInt(parts[1])));
    }

    /** True when the stored hash has fewer iterations than now: hash the password again after the login. */
    public static boolean needsRehash(String stored) {
        String[] parts = stored.split("\\$");
        return parts.length != 4 || Integer.parseInt(parts[1]) < ITERATIONS;
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String format(int iterations, byte[] salt, byte[] hash) {
        return "pbkdf2-sha256$" + iterations + "$" + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(hash);
    }
}
```

## Tokens, HMACs and digests

A token for a reset link, an invitation or an API key: 256 random bits. Give it to the user once; store only its
SHA-256, so that a copy of the database opens nothing (Java 8):

```java
// crypto: tokens
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

public final class Tokens {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Tokens() {
    }

    /** 43 URL-safe characters. */
    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** What the database keeps. */
    public static byte[] storedForm(String token) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII));
    }

    public static boolean matches(String token, byte[] stored) throws GeneralSecurityException {
        return MessageDigest.isEqual(storedForm(token), stored);
    }
}
```

A webhook signed with a shared secret, as `X-Signature: sha256=<hex>` (JDK 17, for `HexFormat`):

```java
// crypto: hmac
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class Webhooks {
    private final SecretKeySpec secret;

    public Webhooks(byte[] secret) {
        this.secret = new SecretKeySpec(secret, "HmacSHA256");
    }

    public String sign(byte[] body) throws GeneralSecurityException {
        return "sha256=" + HexFormat.of().formatHex(mac(body));
    }

    public boolean verify(byte[] body, String header) throws GeneralSecurityException {
        if (header == null || !header.startsWith("sha256=")) {
            return false;
        }
        byte[] received;
        try {
            received = HexFormat.of().parseHex(header.substring("sha256=".length()));
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(mac(body), received);
    }

    private byte[] mac(byte[] body) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(secret);
        return mac.doFinal(body);
    }
}
```

The hex of a digest, with all its leading zeros:

```java
// crypto: digest
package com.acme.crypto;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class Digests {
    private Digests() {
    }

    /** JDK 17 and later. */
    public static String sha256Hex(byte[] data) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** JDK 8: 64 hex digits, zeros included. */
    public static String sha256HexOnJava8(byte[] data) throws GeneralSecurityException {
        return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(data)));
    }
}
```

## Signatures

Ed25519 (JDK 15) where both sides can; ECDSA P-256 in the format of JOSE (JDK 11) where ES256 is required:

```java
// crypto: signatures
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;

public final class Signatures {
    private Signatures() {
    }

    public static KeyPair ed25519() throws GeneralSecurityException {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    public static KeyPair p256() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    /** "Ed25519", or "SHA256withECDSAinP1363Format" for a 64-byte ES256 signature. */
    public static byte[] sign(String algorithm, PrivateKey key, byte[] data) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(algorithm);
        signature.initSign(key);
        signature.update(data);
        return signature.sign();
    }

    public static boolean verify(String algorithm, PublicKey key, byte[] data, byte[] signed) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(algorithm);
        signature.initVerify(key);
        signature.update(data);
        return signature.verify(signed);
    }
}
```

For JWTs, use a JOSE library such as Nimbus JOSE + JWT, or Spring Security's resource server: they check the
algorithm, the expiry and the audience as well.

## Encrypt for a public key

RSA-OAEP with every parameter named, so that other libraries can decrypt it (Java 8). It takes at most 190 bytes with
a 2048-bit key: use it for an AES key, not for the data.

```java
// crypto: rsa
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

public final class RsaOaep {
    private static final OAEPParameterSpec SHA256 =
            new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    private RsaOaep() {
    }

    public static byte[] encrypt(PublicKey key, byte[] data) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, SHA256);
        return cipher.doFinal(data);
    }

    public static byte[] decrypt(PrivateKey key, byte[] data) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, SHA256);
        return cipher.doFinal(data);
    }
}
```

From JDK 21, a KEM gives the sender a fresh AES key and the receiver the same one; `ML-KEM` (JDK 24, 21.0.13 and
17.0.21) works the same, with `KeyPairGenerator.getInstance("ML-KEM")`. Name the algorithm of the key in `decapsulate`, or the key is
`Generic`:

```java
// crypto: kem
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import javax.crypto.KEM;
import javax.crypto.SecretKey;

public final class KeyExchange {
    private KeyExchange() {
    }

    /** "DHKEM" with an X25519 key pair, or "ML-KEM". Send encapsulation() to the receiver, use key() with AES-GCM. */
    public static KEM.Encapsulated send(String algorithm, PublicKey receiver) throws GeneralSecurityException {
        return KEM.getInstance(algorithm).newEncapsulator(receiver).encapsulate(0, 32, "AES");
    }

    public static SecretKey receive(String algorithm, PrivateKey receiver, byte[] encapsulation) throws GeneralSecurityException {
        return KEM.getInstance(algorithm).newDecapsulator(receiver).decapsulate(encapsulation, 0, 32, "AES");
    }
}
```

A public key from PEM (Java 8); the PEM API of JDK 25 is a preview:

```java
// crypto: pem
package com.acme.crypto;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

public final class Pem {
    private Pem() {
    }

    /** "-----BEGIN PUBLIC KEY-----" (X.509 SubjectPublicKeyInfo); algorithm "RSA", "EC" or "Ed25519". */
    public static PublicKey publicKey(String pem, String algorithm) throws GeneralSecurityException {
        String body = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "");
        return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(Base64.getMimeDecoder().decode(body)));
    }
}
```
