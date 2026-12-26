---
name: crypto-code
description: Write and review cryptography in Java and Kotlin with the JCA/JCE of JDK 8 to 25 and Spring Security Crypto - AES-GCM with a fresh IV, a key id and associated data, keys from a PKCS12 keystore or derived with HKDF, password hashes with Argon2id, bcrypt or PBKDF2, tokens from SecureRandom, HMACs and digests compared in constant time, Ed25519 and ECDSA signatures, RSA-OAEP and KEM. Knows which JDK has which algorithm, and the misuses that run without an error, tested on JDK 8 to 25 - Cipher.getInstance("AES") that is ECB, CBC that lets a flipped bit through, a fixed or reused IV, OAEP whose MGF1 is SHA-1, default key sizes that changed in JDK 19, SHA1PRNG with a seed, java.util.Random tokens, BigInteger hex that drops a zero, getBytes() without a charset, Kotlin == on a ByteArray, Spring encryptors without integrity. Use when code encrypts, hashes, signs, stores a password or a key, or makes a token, or when reviewing such code. For misuses in existing code and the data they already wrote, use crypto-legacy.
---

# Write cryptography with the JCA

**Wrong cryptography runs without an error.** ECB, a fixed IV, a fast password hash and a predictable token all encrypt,
hash and compare as expected in every test, and leak in production. Take the algorithm, the mode and the parameters
from the tables here, write a test that tampers with the output, and read `references/pitfalls.md` before the first
`getInstance`. The code is in `references/patterns.md`.

## Rules

- **Name the whole transformation:** `AES/GCM/NoPadding`, never `AES`, which is ECB.
- **Authenticated encryption only:** AES-GCM or ChaCha20-Poly1305. A tampered message must fail with
  `AEADBadTagException`; CBC and CTR decrypt it without an error.
- **A fresh random IV for every message,** stored before the ciphertext. One IV twice with the same key reveals both
  plaintexts.
- **Keys come from a `KeyGenerator`, a keystore, a secret manager or a KDF,** never from the bytes of a string, and
  never from the code or the repository.
- **Passwords get a slow, salted hash:** Argon2id, bcrypt, or PBKDF2 with 600,000 iterations; never SHA-256 or MD5, also
  not salted.
- **Every secret value comes from `SecureRandom`:** keys, IVs, salts, tokens, reset links, session ids. `Random`,
  `Math.random()`, `ThreadLocalRandom` and `kotlin.random.Random` are predictable.
- **Compare MACs, hashes and tokens with `MessageDigest.isEqual`:** `Arrays.equals` and `String.equals` stop at the first
  difference.
- **Bytes and text are converted explicitly:** `StandardCharsets.UTF_8` for text, Base64 or hex for binary.
- **Set every size explicitly:** the defaults of `KeyGenerator` and `KeyPairGenerator` changed in JDK 19.
- **Prefer a high-level API to your own protocol:** TLS for data in transit, a JOSE library for JWTs, the patterns here
  for data at rest.

## 1. Find the state

| What | Where |
|---|---|
| JDK | `java -version`, the `release` of the build: it decides the algorithms, see the table below |
| Spring Security Crypto | `org.springframework.security:spring-security-crypto`; Spring Boot 3.5 has 6.5, Spring Boot 4.2 has 7.2 |
| Bouncy Castle | `org.bouncycastle:bcprov-jdk18on`: needed for `Argon2PasswordEncoder` and `SCryptPasswordEncoder` |
| Providers | `Security.addProvider` or `insertProviderAt` in the code, `security.provider.N` in `java.security` |
| Existing ciphertexts and hashes | The columns, files and caches that hold them, and their format; see crypto-legacy |

## 2. Choose

| Need | Use | JDK |
|---|---|---|
| Encrypt data at rest | `AES/GCM/NoPadding`, 256-bit key, 12-byte random IV, 128-bit tag, key id and context as associated data | 8 |
| Encrypt without AES hardware | `ChaCha20-Poly1305`, 12-byte random nonce | 11 |
| Store a password | Argon2id or bcrypt with Spring Security Crypto; `PBKDF2WithHmacSHA256` with 600,000 iterations with the JDK only | 8 |
| A key from a password | `PBKDF2WithHmacSHA256`, 600,000 iterations, 16-byte random salt | 8 |
| Several keys from one master key | `KDF.getInstance("HKDF-SHA256")` | 25 |
| A token, a reset link, an API key | 32 bytes from `SecureRandom`, Base64url; store only its SHA-256 | 8 |
| Protect a message with a shared secret | `HmacSHA256`, check with `MessageDigest.isEqual` | 8 |
| A fingerprint, a cache key, a content hash | `SHA-256`, hex with `HexFormat` (JDK 17) or `String.format("%064x", ...)` | 8 |
| Sign | `Ed25519`; `SHA256withECDSA` on P-256 where Ed25519 is not accepted | 15; 8 |
| An ES256 signature for JOSE | `SHA256withECDSAinP1363Format`, or a JOSE library | 11 |
| Encrypt for a public key | KEM (`DHKEM` with X25519, `ML-KEM`) and AES-GCM with the shared key; RSA-OAEP with `OAEPParameterSpec` for a few bytes | 21, 24 and 21.0.13; 8 |
| Keep a key on disk | PKCS12 keystore, password from the environment or a secret manager | 8 |

## 3. JDK versions

Each row was read from the providers of JDK 8, 11, 17, 21 and 25, and the backports from Temurin 17.0.20, 17.0.21,
21.0.12 and 21.0.13.

| Feature | Since |
|---|---|
| `AES/GCM/NoPadding`, `PBKDF2WithHmacSHA256`, `HmacSHA256`, RSA-OAEP | 8 |
| `SecureRandom` `DRBG`; PKCS12 the default keystore type | 9 |
| `ChaCha20-Poly1305`; `X25519` and `X448`; `SHA256withECDSAinP1363Format` | 11 |
| `Ed25519` and `Ed448` | 15 |
| `HexFormat`; AES key wrap `AES/KW/NoPadding` | 17 |
| Default sizes RSA 3072, EC P-384, AES 256 (before: 2048, P-256, 128) | 19 |
| `DHKEM` with the `KEM` API | 21 |
| `ML-KEM` and `ML-DSA`, resistant to quantum computers | 24; 17.0.21 and 21.0.13 |
| `KDF` API with `HKDF-SHA256` | 25 |

## 4. Spring Security Crypto

| Version | What changes |
|---|---|
| 6.0 | `Encryptors.queryableText` is gone: it encrypted the same text to the same ciphertext |
| 7.0 | Password encoders on Password4j in `org.springframework.security.crypto.password4j` |
| 7.2 | `AesGcmBytesEncryptor` and `AesCbcBytesEncryptor`; `Encryptors.stronger`, `standard`, `delux` and `text` deprecated |

`Encryptors.text` and `standard` are AES-CBC without integrity; use `delux` or `stronger` (GCM) up to 7.1, and
`AesGcmBytesEncryptor.withSecretKey` from 7.2. Their key derivation differs: see crypto-legacy before changing one
that already encrypted data. For the `PasswordEncoder` of Spring Security, BCrypt's 72 bytes and the upgrade of the
encoders, see spring-security.

## 5. Review

| Look for | Why |
|---|---|
| `Cipher.getInstance("AES")`, `"DES"`, `"DESede"`, `"RC4"`, `"Blowfish"`, `/ECB/` | ECB or a broken cipher |
| `/CBC/` or `/CTR/` without a MAC over IV and ciphertext | A changed message decrypts without an error |
| `new IvParameterSpec(new byte[16])`, an IV from a constant or a counter | The same plaintext gives the same ciphertext |
| `new SecretKeySpec("...".getBytes(), ...)`, a key in a field or in `application.yml` | The key is in the repository |
| `MessageDigest.getInstance("MD5"/"SHA-1"/"SHA-256")` on a password | Millions of guesses per second |
| `new Random()`, `Math.random()`, `ThreadLocalRandom`, `UUID.nameUUIDFromBytes` for a secret | Predictable |
| `Arrays.equals`, `String.equals`, Kotlin `==` on a MAC, hash or token | Timing, or always false in Kotlin |
| `getBytes()` or `new String(bytes)` without a charset; `new String(ciphertext)` | Different bytes per JDK and platform; broken ciphertext |
| `Cipher.getInstance("RSA")`, `OAEPWith...` without `OAEPParameterSpec` | PKCS#1 v1.5; OAEP that other libraries cannot decrypt |
| `KeyPairGenerator` or `KeyGenerator` without `initialize` or `init` | The size depends on the JDK |
| `catch (GeneralSecurityException e) { return null; }`, different errors for padding and MAC | Hides tampering, or answers as an oracle |

## Verify

1. A test decrypts what it encrypted, gets two different ciphertexts for the same plaintext, and gets
   `AEADBadTagException` for a changed byte, a changed context and a wrong key.
2. A test reads a message, hash or token that the previous version of the code wrote, so that a format change breaks
   the build and not production.
3. No key, password or salt is in the code, the configuration in the repository, or the logs.
4. SpotBugs with find-sec-bugs runs in CI; see crypto-legacy.

## Sources

- [Java Security Standard Algorithm Names](https://docs.oracle.com/en/java/javase/25/docs/specs/security/standard-names.html)
- [JDK 25 Security Developer's Guide: JCA](https://docs.oracle.com/en/java/javase/25/security/java-cryptography-architecture-jca-reference-guide.html)
- [NIST SP 800-38D: GCM](https://csrc.nist.gov/pubs/sp/800/38/d/final)
- [OWASP Password Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)
- [OWASP Cryptographic Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)
- [Spring Security: Spring Security Crypto Module](https://docs.spring.io/spring-security/reference/features/integrations/cryptography.html)
- JEPs: [229 PKCS12](https://openjdk.org/jeps/229), [273 DRBG](https://openjdk.org/jeps/273),
  [324 X25519](https://openjdk.org/jeps/324), [329 ChaCha20](https://openjdk.org/jeps/329),
  [339 EdDSA](https://openjdk.org/jeps/339), [452 KEM](https://openjdk.org/jeps/452),
  [496 ML-KEM](https://openjdk.org/jeps/496), [497 ML-DSA](https://openjdk.org/jeps/497),
  [510 KDF](https://openjdk.org/jeps/510)
- [JDK 19 release notes: larger default key sizes](https://www.oracle.com/java/technologies/javase/19-relnote-issues.html#JDK-8267319)
