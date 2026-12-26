# Migrations of legacy cryptography

Each example compiled and ran on JDK 25, the Java ones also with `--release 8` on JDK 8; the Spring Security Crypto
ones with 6.5.11 and 7.2.1 and Bouncy Castle 1.87. `Aead` is the class of crypto-code's `references/patterns.md`.

## Find what SpotBugs misses

Run each command from the root of the project. A hit is a place to read, not a finding yet: rank it in the table of
the skill by what it protects.

```bash
# crypto: find
# ECB: the default of "AES", or named; and broken ciphers
grep -rnE --include='*.java' --include='*.kt' 'Cipher\.getInstance\("(AES|AES/ECB/[A-Za-z0-9]+)"\)|Cipher\.getInstance\("(DES|DESede|RC4|ARCFOUR|Blowfish)[/"]' .
# CBC or CTR: is there a MAC over the IV and the ciphertext?
grep -rnE --include='*.java' --include='*.kt' '/(CBC|CTR)/' .
# A fixed IV
grep -rnE --include='*.java' --include='*.kt' 'IvParameterSpec\((new byte|ByteArray\(|[A-Z_]{3,}\))|GCMParameterSpec\([^,]+, *(new byte|ByteArray\()' .
# A key from a string or a constant
grep -rnE --include='*.java' --include='*.kt' 'SecretKeySpec\(("|[A-Z_]{3,}[,)])' .
# RSA with PKCS#1 v1.5, or OAEP with the JDK's SHA-1 in MGF1
grep -rnE --include='*.java' --include='*.kt' 'Cipher\.getInstance\("RSA"\)|PKCS1Padding|OAEPWith' .
# Fast hashes: what do they hash?
grep -rnE --include='*.java' --include='*.kt' 'getInstance\("(MD5|MD2|SHA-?1|SHA-?256|SHA-?512)"\)|DigestUtils\.(md5|sha)' .
# Predictable or seeded randomness: what does it make?
grep -rnE --include='*.java' --include='*.kt' '(^|[^A-Za-z])Random(\(|\.)|Math\.random\(|ThreadLocalRandom|"SHA1PRNG"|\.setSeed\(' .
# Comparisons that stop at the first difference: of a MAC, a hash, a token?
grep -rnE --include='*.java' --include='*.kt' 'Arrays\.equals\(|contentEquals\(' .
# Bytes and text without a charset, ciphertext as a String
grep -rnE --include='*.java' --include='*.kt' '\.getBytes\(\)|new String\([a-zA-Z]+\)' .
# Hex that drops leading zeros
grep -rnE --include='*.java' --include='*.kt' 'toString\(16\)' .
# Spring Security Crypto without integrity, or without a hash
grep -rnE --include='*.java' --include='*.kt' 'Encryptors\.(text|standard|queryableText|noOpText)|NoOpPasswordEncoder|\{noop\}' .
# Keystores that cannot hold secret keys
grep -rnE --include='*.java' --include='*.kt' 'KeyStore\.getInstance\("JKS"\)' .
```

Also search the configuration and the history for keys and passwords:
`git log -p -S 'SecretKeySpec' -- '*.java' '*.kt'` and the properties that end in `key`, `secret` or `password`.

## Password hashes

The old table holds unsalted MD5 hex without a prefix. The new encoder accepts three formats and writes only one:

| Stored | How it gets there | Read with |
|---|---|---|
| `5ebe2294ecd0e0f08eab7690d2a6ee69` | The old code | MD5 of the password, compared in constant time |
| `{bcrypt-md5}$2a$12$...` | The batch below wraps the old hash, without the password | bcrypt over the MD5 hex |
| `{argon2id}$argon2id$v=19$m=19456,t=2,p=1$...` | Each login of a user with an older format, and every new password | Argon2id |

```java
// crypto: legacy passwords
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

public final class LegacyPasswords {
    private static final BCryptPasswordEncoder BCRYPT = new BCryptPasswordEncoder(12);
    private final DelegatingPasswordEncoder encoder;

    public LegacyPasswords() {
        Map<String, PasswordEncoder> encoders = new HashMap<>();
        encoders.put("argon2id", new Argon2PasswordEncoder(16, 32, 1, 19_456, 2));
        encoders.put("bcrypt-md5", new BcryptOverMd5());
        encoder = new DelegatingPasswordEncoder("argon2id", encoders);
        // The hashes without {id}: without this, the login fails with IllegalArgumentException
        encoder.setDefaultPasswordEncoderForMatches(new UnsaltedMd5());
    }

    /** The hash to store for a new or changed password. */
    public String hash(String password) {
        return encoder.encode(password);
    }

    /** At the login: null for a wrong password, else the hash to store, which is new when the old one was weaker. */
    public String login(String password, String stored) {
        if (!encoder.matches(password, stored)) {
            return null;
        }
        return encoder.upgradeEncoding(stored) ? encoder.encode(password) : stored;
    }

    /** For the batch: an old MD5 hex becomes {bcrypt-md5}, so that no fast hash stays in the table. */
    public static String wrap(String md5Hex) {
        return "{bcrypt-md5}" + BCRYPT.encode(md5Hex.toLowerCase(Locale.ROOT));
    }

    static String md5Hex(CharSequence password) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(password.toString().getBytes(UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reads the old hashes; never writes one. */
    static final class UnsaltedMd5 implements PasswordEncoder {
        @Override
        public String encode(CharSequence password) {
            throw new UnsupportedOperationException("MD5 is only read");
        }

        @Override
        public boolean matches(CharSequence password, String stored) {
            byte[] expected = stored.toLowerCase(Locale.ROOT).getBytes(UTF_8);
            return MessageDigest.isEqual(expected, md5Hex(password).getBytes(UTF_8));
        }
    }

    static final class BcryptOverMd5 implements PasswordEncoder {
        @Override
        public String encode(CharSequence password) {
            return BCRYPT.encode(md5Hex(password));
        }

        @Override
        public boolean matches(CharSequence password, String stored) {
            return BCRYPT.matches(md5Hex(password), stored);
        }
    }
}
```

The batch reads the rows without `{`, writes `wrap(hash)`, and checks in the `where` clause that the hash did not
change meanwhile. With Spring Security, the `DaoAuthenticationProvider` calls `upgradeEncoding` itself and stores the
new hash through a `UserDetailsPasswordService` bean; see spring-security.

Old hashes that were salted, such as `sha256(salt + password)`, work the same way: the read-only encoder gets the salt
from the stored value, and the wrapping hashes the old hash with bcrypt.

## Ciphertexts

The old code encrypted with `Cipher.getInstance("AES")`, ECB, under a key in the code, and stored Base64. Base64 and
hex have no `:`, so a `v2:` prefix tells the formats apart. In a binary column, add a column for the format instead.

```java
// crypto: legacy ciphertexts
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.util.Base64;

/** Reads the old format and v2, writes v2. */
public final class FieldCipher {
    /** What the old code did, to read its values; nothing is written with it. */
    public interface LegacyDecryptor {
        String decrypt(String stored) throws GeneralSecurityException;
    }

    private static final String V2 = "v2:";
    private final Aead aead;
    private final LegacyDecryptor legacy;

    public FieldCipher(Aead aead, LegacyDecryptor legacy) {
        this.aead = aead;
        this.legacy = legacy;
    }

    public String encrypt(String plaintext, String context) throws GeneralSecurityException {
        return V2 + Base64.getEncoder().encodeToString(aead.encrypt(plaintext.getBytes(UTF_8), context.getBytes(UTF_8)));
    }

    public String decrypt(String stored, String context) throws GeneralSecurityException {
        if (!stored.startsWith(V2)) {
            return legacy.decrypt(stored);
        }
        byte[] message = Base64.getDecoder().decode(stored.substring(V2.length()));
        return new String(aead.decrypt(message, context.getBytes(UTF_8)), UTF_8);
    }

    /** True for the old format and for v2 under an older key: the job encrypts it again. */
    public boolean needsMigration(String stored) {
        return !stored.startsWith(V2) || aead.needsNewKey(Base64.getDecoder().decode(stored.substring(V2.length())));
    }
}
```

The reader of the old ECB values, with the transformation named, which is what `"AES"` meant:

```java
// crypto: legacy ecb
package com.acme.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;

public final class LegacyEcb implements FieldCipher.LegacyDecryptor {
    private final SecretKey oldKey;

    public LegacyEcb(SecretKey oldKey) {
        this.oldKey = oldKey;
    }

    @Override
    public String decrypt(String stored) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, oldKey);
        return new String(cipher.doFinal(Base64.getDecoder().decode(stored)), UTF_8);
    }
}
```

Spring's `Encryptors.text` stored hex of AES-CBC under a key derived with 1,024 iterations of PBKDF2WithHmacSHA1. Read it
with the same deprecated call, not with `AesCbcBytesEncryptor.withPassword` or `AesGcmBytesEncryptor.withPassword`,
which derive another key from the same password:

```java
// crypto: legacy spring
package com.acme.crypto;

import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;

public final class LegacySpringText implements FieldCipher.LegacyDecryptor {
    private final TextEncryptor old;

    /** The password and the hex salt that the old code gave to Encryptors.text. */
    @SuppressWarnings("deprecation")
    public LegacySpringText(String password, String salt) {
        this.old = Encryptors.text(password, salt);
    }

    @Override
    public String decrypt(String stored) {
        return old.decrypt(stored);
    }
}
```

Then:

1. Deploy `FieldCipher`: new and changed values are `v2:`, the old ones still read.
2. Run a job in small batches: read the rows where `needsMigration`, decrypt, encrypt, and update with the old value in
   the `where` clause, so that a concurrent change wins.
3. Count the values without `v2:`; at zero, remove `LegacyDecryptor` and the old key in a later release.
4. A key change works the same: a new key id in `Aead`, the job encrypts every value whose key id is older.

## Hard-coded keys

1. Load the key from a keystore or a secret manager instead, as in crypto-code, with the same value: nothing changes
   yet.
2. Make a new key under a new key id, and migrate the data as above.
3. Remove the old key from every keystore. It stays in the git history: that is why the data moved to a new key.

## Tokens from `java.util.Random`

Replace the generator with `Tokens` of crypto-code, store only the SHA-256 of each token, and end what the old code
made: sessions, reset links, invitation links and API keys. They can be computed, so they cannot stay valid.

## RSA with PKCS#1 v1.5

The receiver decrypts both for a while: first with OAEP and its parameters, and for a message that the sender marks as
old, with `RSA/ECB/PKCS1Padding`. Agree with the other side on the date from which only OAEP is sent; give both sides
the same `OAEPParameterSpec`, since the JDK's `OAEPWithSHA-256AndMGF1Padding` uses SHA-1 in MGF1.
