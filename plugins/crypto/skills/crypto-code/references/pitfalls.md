# Pitfalls of cryptography on the JVM

Each row was tested with the providers of the JDK in its last cell, on Kotlin, and with Spring Security Crypto 6.5.11
and 7.2.1 on JDK 25. None of them fails at compile time, and most do not fail at all.

## Ciphers

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `Cipher.getInstance("AES")` | It is `AES/ECB/PKCS5Padding`: no IV, `getIV()` is `null`, and two equal 16-byte blocks give two equal ciphertext blocks | `AES/GCM/NoPadding` | JDK 8, JDK 25 |
| AES-CBC without a MAC | One byte of the IV changed turns `amount=100;to=42` into `amount=900;to=42`, which decrypts without an error | AES-GCM: the same change throws `AEADBadTagException: Tag mismatch` | JDK 8, JDK 25 |
| A fixed IV, such as `new IvParameterSpec(new byte[16])` | The same plaintext gives the same ciphertext: equal values are visible in the database | A fresh random IV per message, stored before the ciphertext | JDK 8, JDK 25 |
| Decrypting CBC without the IV | `InvalidKeyException: Parameters missing`, which is where the fixed IV usually comes from | Store the IV with the ciphertext | JDK 25 |
| One key and one IV for two GCM messages, in two `Cipher` objects | No error. The two ciphertexts and one known plaintext give the other plaintext | 12 random bytes per message, or `init` without an IV and `getIV()` | JDK 25 |
| One key and one IV again in the same GCM `Cipher` | `init` throws `InvalidAlgorithmParameterException: Cannot reuse iv for GCM encryption`, and a second `doFinal` without `init` an `IllegalStateException` | A new IV and `init` for each message | JDK 8, JDK 25 |
| `new GCMParameterSpec(16, iv)`: the tag length in bytes | `InvalidAlgorithmParameterException: Unsupported TLen value.  Must be one of {128, 120, 112, 104, 96}` | `new GCMParameterSpec(128, iv)`: bits | JDK 25 |
| GCM decryption of a large file with `update` | `update` returns nothing: the whole ciphertext waits in memory for `doFinal`, which checks the tag first | Encrypt large files in chunks, each with its own IV and tag, and the chunk number in the associated data | JDK 25 |
| `new SecretKeySpec("secret".getBytes(), "AES")` | `InvalidKeyException: Invalid AES key length: 6 bytes`; padding or hashing the string makes a key that can be guessed | `KeyGenerator`, a keystore, or PBKDF2 for a password | JDK 25 |
| `KeyStore.getInstance("JKS")` for an AES key | `KeyStoreException: Cannot store non-PrivateKeys` | PKCS12 | JDK 8, JDK 25 |
| `KeyGenerator` and `KeyPairGenerator` without `init` or `initialize` | JDK 17 makes AES 128, RSA 2048 and EC P-256; JDK 21 makes AES 256, RSA 3072 and EC P-384, without a warning | Set the size or the curve | JDK 17, JDK 21 |

## RSA and signatures

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `Cipher.getInstance("RSA")` | It is `RSA/ECB/PKCS1Padding`, open to padding oracle attacks | OAEP with an explicit `OAEPParameterSpec` | JDK 8, JDK 25 |
| `RSA/ECB/OAEPWithSHA-256AndMGF1Padding` without `OAEPParameterSpec` | The JDK uses SHA-1 in MGF1. Libraries that use SHA-256 for both fail with `BadPaddingException: Padding error in decryption` | `RSA/ECB/OAEPPadding` with `new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)` on both sides | JDK 8, JDK 25 |
| RSA for the data itself | A 2048-bit key with OAEP and SHA-256 takes at most 190 bytes: `IllegalBlockSizeException: Data must not be longer than 190 bytes` | Encrypt the data with AES-GCM and only the AES key with RSA, or use a KEM | JDK 25 |
| `SHA256withECDSA` for an ES256 JWT | A DER signature of up to 72 bytes, mostly 70 to 72; JOSE expects 64 bytes, `r` and `s` | `SHA256withECDSAinP1363Format`, or a JOSE library | JDK 25 |
| A PEM body read with `Base64.getDecoder()` | `IllegalArgumentException: Illegal base64 character a`: the line breaks | `Base64.getMimeDecoder()` | JDK 25 |

## Hashes, encodings and randomness

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| A fast hash for passwords, also salted | One core computes a million SHA-256 hashes in less than a second; one PBKDF2 hash with 600,000 iterations takes about as long as those million | Argon2id, bcrypt, or PBKDF2 with 600,000 iterations | JDK 25 |
| `new BigInteger(1, digest).toString(16)` | Drops leading zeros: 63 characters for the SHA-256 of `v0` | `HexFormat.of().formatHex(digest)`, or `String.format("%064x", new BigInteger(1, digest))` | JDK 25 |
| `new String(ciphertext, UTF_8)` to store binary data | All of 100 random 32-byte ciphertexts come back changed from `getBytes(UTF_8)` | Base64 | JDK 25 |
| `getBytes()` and `new String(bytes)` without a charset | Up to JDK 17 the platform's charset: `"é"` is 1 byte with windows-1252, the default of Western Windows, and 2 bytes from JDK 18 on, so the hash and the MAC change with the JDK | `StandardCharsets.UTF_8` | JDK 17, JDK 25 |
| `SecureRandom.getInstance("SHA1PRNG")` with `setSeed` before the first use | Two instances with the same seed give the same numbers: the keys can be computed | `new SecureRandom()`, without a seed | JDK 8, JDK 25 |
| `java.util.Random` for tokens | Two outputs of `nextInt` give the third after at most 65,536 tries | `SecureRandom` | JDK 25 |

## Kotlin

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `==` on two `ByteArray`s | Compares the references: `false` for two equal MACs, so every check fails, or someone replaces it with a check that does not compare at all | `MessageDigest.isEqual(a, b)` | Kotlin |
| `bytes.joinToString("") { it.toString(16) }` | Signed bytes: `-1a` for `ff0a` | `"%02x".format(it)`, or `HexFormat.of().formatHex(bytes)` | Kotlin |

## Spring Security Crypto

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `Encryptors.text` and `Encryptors.standard` | AES-CBC without a MAC: a changed IV decrypts to `amount=900;to=42` without an error | `Encryptors.delux` or `stronger` up to 7.1, `AesGcmBytesEncryptor.withSecretKey` from 7.2 | Spring Security 6.5, Spring Security 7.2 |
| `AesGcmBytesEncryptor.withPassword` for data that `Encryptors.stronger` wrote | `IllegalStateException: Unable to invoke Cipher due to bad padding`: it derives the key with 600,000 iterations of PBKDF2WithHmacSHA256, `stronger` with 1,024 of PBKDF2WithHmacSHA1 | Read the old data with the old key, see crypto-legacy | Spring Security 7.2 |
| `Argon2PasswordEncoder` without Bouncy Castle | Compiles and starts; the first `encode` throws `NoClassDefFoundError: org/bouncycastle/crypto/params/Argon2Parameters$Builder` | `org.bouncycastle:bcprov-jdk18on` | Spring Security 6.5, Spring Security 7.2 |
| `DelegatingPasswordEncoder` and old hashes without `{id}` | `IllegalArgumentException: Given that there is no default password encoder configured, each password must have a password encoding prefix.` at the login | `setDefaultPasswordEncoderForMatches` with the old encoder, see crypto-legacy | Spring Security 6.5, Spring Security 7.2 |
| More iterations for `Pbkdf2PasswordEncoder` | The hash does not store the iterations: `matches` is `false` for every existing password | A new id in the `DelegatingPasswordEncoder` for the new iterations | Spring Security 6.5, Spring Security 7.2 |
