---
name: crypto-legacy
description: Find and fix the cryptography misuses in existing Java and Kotlin applications without losing the data they already wrote - find them with SpotBugs and find-sec-bugs in Maven and with grep for what find-sec-bugs misses, rank them by what they protect, then move password hashes from MD5 or SHA to Argon2id at the next login or all at once by wrapping, ciphertexts from ECB, CBC or a fixed IV to AES-GCM with a version prefix and a background job, Spring's Encryptors.text to AES-GCM, hard-coded keys to a keystore, and java.util.Random tokens to SecureRandom. Knows the traps, each tested - find-sec-bugs does not see a key from a literal with getBytes(UTF_8) or in a static final field, Cipher.getInstance("RSA") or Arrays.equals on a MAC, DelegatingPasswordEncoder rejects hashes without an {id}, AesGcmBytesEncryptor.withPassword cannot read what Encryptors.stronger wrote. Use when reviewing or modernizing legacy code that encrypts, hashes passwords, signs or makes tokens. For new code, use crypto-code.
---

# Fix cryptography in legacy code

**The data outlives the code.** Every misuse has already written ciphertexts, hashes or tokens to databases, files,
caches and other systems. A fix that only changes the code cannot read them any more. So each fix reads the old format
and writes the new one, then moves the old data, and removes the old format last. The code for each move is in
`references/migrations.md`; the new code follows crypto-code.

## Rules

- **Pin the old format first:** a test that reads a ciphertext, hash or token that the old code wrote, taken before the
  change. See approval-testing for golden masters.
- **Read old and new, write new:** a prefix or a version column tells which format a value has.
- **A key that was in the repository is public:** move it out, make a new one, and encrypt the data again.
- **Fix by what is protected,** not by the order of the findings: MD5 for an ETag is fine, MD5 for a password is not.
- **Keep the old path until a query shows no old value is left,** then remove it in its own release.

## 1. Find

Run SpotBugs with find-sec-bugs in Maven, then the grep commands of `references/migrations.md` for what it misses:

```xml
<!-- crypto: spotbugs -->
<plugin>
  <groupId>com.github.spotbugs</groupId>
  <artifactId>spotbugs-maven-plugin</artifactId>
  <version>4.10.5.0</version>
  <configuration>
    <effort>Max</effort>
    <threshold>Low</threshold>
    <includeFilterFile>spotbugs-security.xml</includeFilterFile>
    <plugins>
      <plugin>
        <groupId>com.h3xstream.findsecbugs</groupId>
        <artifactId>findsecbugs-plugin</artifactId>
        <version>1.14.0</version>
      </plugin>
    </plugins>
  </configuration>
</plugin>
```

```xml
<!-- crypto: spotbugs filter -->
<FindBugsFilter>
  <Match>
    <Bug category="SECURITY"/>
  </Match>
</FindBugsFilter>
```

`mvn compile com.github.spotbugs:spotbugs-maven-plugin:check` lists the findings and fails the build. On legacy code,
start with `spotbugs:spotbugs` and the report, and turn on `check` in CI when the list is empty or excluded with a
reason. For Gradle, see the find-sec-bugs wiki.

| Finding | Means |
|---|---|
| `ECB_MODE` | ECB, also from `Cipher.getInstance("AES")` |
| `CIPHER_INTEGRITY` | No integrity: ECB, CBC or CTR |
| `PADDING_ORACLE` | CBC with padding |
| `STATIC_IV` | An IV that is not random |
| `HARD_CODE_KEY` | A key from a string literal with `getBytes()` in the call |
| `WEAK_MESSAGE_DIGEST_MD5`, `WEAK_MESSAGE_DIGEST_SHA1` | MD5 or SHA-1: check what it hashes |
| `PREDICTABLE_RANDOM` | `java.util.Random`: check what it makes |

Tested on SpotBugs 4.10.5 with find-sec-bugs 1.14.0 and JDK 25. It did **not** report a key from a string literal with
`getBytes(StandardCharsets.UTF_8)` or in a `static final` field, `Cipher.getInstance("RSA")`, `Arrays.equals` on a
MAC, `BigInteger.toString(16)` of a digest, and `getBytes()` without a charset: the grep commands find them.

## 2. Rank

| What it protects | Misuse | Severity |
|---|---|---|
| Passwords | MD5, SHA-1, SHA-256, also salted; reversible encryption | Critical: a copy of the table gives most passwords |
| Session ids, reset links, API keys | `Random`, `Math.random()`, a timestamp, a counter | Critical: the next one can be computed |
| Encryption keys | In the code, in the repository, in `application.yml` | Critical: whoever has the repository reads the data |
| Data at rest | ECB, a fixed IV, CBC or CTR without a MAC | High: patterns show, data can be changed |
| Data for another system | `Cipher.getInstance("RSA")`, OAEP with SHA-1 in MGF1 | High, and the other side must change too |
| MACs, signatures, tokens | `Arrays.equals`, `String.equals` | Medium: timing |
| Anything | `getBytes()` without a charset, hex without zeros | Medium: breaks with a JDK upgrade or on some values |
| ETags, cache keys, file checksums, test data | MD5, SHA-1, `Random` | None, when nobody relies on it for security |

## 3. Fix, in this order

1. **Keys in the repository:** move them to a keystore or a secret manager, make new keys, encrypt the data again with
   step 4, and remove the old keys when no value uses them.
2. **Password hashes:** accept the old hash once more, store Argon2id at the next login; wrap the rest so that no
   fast hash stays in the table. See `references/migrations.md`.
3. **Tokens:** generate them with `SecureRandom`, store only their SHA-256, and end every token, session and reset link
   that the old code made.
4. **Ciphertexts:** read the old format, write AES-GCM with a `v2:` prefix, move the rest with a background job.
5. **RSA:** OAEP with `OAEPParameterSpec` on both sides; agree on the switch date with the other system.
6. **Comparisons, charsets and hex:** `MessageDigest.isEqual`, `StandardCharsets.UTF_8`, `HexFormat`. A stored hex
   without its zeros changes: compare both forms until they are migrated.
7. **Sizes:** set the key sizes of `KeyGenerator` and `KeyPairGenerator` before the upgrade from JDK 17 to 21, where the
   defaults change.

## Verify

1. The test with the old values passes before and after each step.
2. A query counts the old values: no hash without `{argon2id}`, no ciphertext without `v2:`.
3. SpotBugs reports no finding that is not excluded with a reason, and the grep commands find nothing new.
4. A new value cannot be read with the old key.

## Sources

- [find-sec-bugs bug patterns](https://find-sec-bugs.github.io/bugs.htm)
- [find-sec-bugs wiki: Gradle](https://github.com/find-sec-bugs/find-sec-bugs/wiki/Gradle-configuration)
- [SpotBugs Maven plugin](https://spotbugs.github.io/spotbugs-maven-plugin/)
- [OWASP Password Storage Cheat Sheet: upgrading legacy hashes](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#upgrading-legacy-hashes)
- [Spring Security: password storage](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html)
