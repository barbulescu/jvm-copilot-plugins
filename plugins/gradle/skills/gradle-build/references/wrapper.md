# Gradle Wrapper

The wrapper downloads the Gradle version that the project names. It is four files: `gradlew`, `gradlew.bat`,
`gradle/wrapper/gradle-wrapper.jar` and `gradle/wrapper/gradle-wrapper.properties`. Commit all four.

## Add or change it

```bash
curl -sL https://services.gradle.org/distributions/gradle-9.9.4-bin.zip.sha256
./gradlew wrapper --gradle-version 9.9.4 --distribution-type bin --gradle-distribution-sha256-sum <sha-256>
./gradlew wrapper
```

- **Run the task twice.** The first run only changes `gradle-wrapper.properties`; the JAR and the scripts still come from
  the old version. The second run, with the new version, writes its own JAR and scripts. Tested from 7.6.6 and 8.14.9 to 9.9.4.
- **Always set the checksum.** With a wrong one, `gradlew` stops with `Verification of Gradle distribution failed!`. When
  the file has a checksum, Gradle 9.9 does not change the version without a new one: `--gradle-version` without
  `--gradle-distribution-sha256-sum` fails.
- Use the `-bin` distribution. `-all` adds the sources and documentation of Gradle, which builds do not need.
- **A mirror URL is lost.** Without `--gradle-distribution-url`, the task writes the URL on services.gradle.org, also when
  the file had another one. If the project downloads Gradle from a mirror, pass its URL to both runs. Tested on 8.14.9 and
  9.9.4.
- Gradle 9.9 keeps `networkTimeout` and the distribution type of the existing file. 8.14.9 resets them to the defaults.

The result with 9.9.4:

```properties
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionSha256Sum=b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b
distributionUrl=https\://services.gradle.org/distributions/gradle-9.9.4-bin.zip
networkTimeout=10000
retries=0
retryBackOffMs=500
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
```

Older versions write fewer keys: 7.6.6 has no `validateDistributionUrl`, and 8.14.9 has neither `retries` nor
`retryBackOffMs`.

## Check the JAR

`gradle-wrapper.jar` is a binary in the repository. A changed JAR can run any code on every machine that builds the
project.

- In GitHub Actions, run `gradle/actions/wrapper-validation@v6` on every change, or use `gradle/actions/setup-gradle@v6`,
  which validates it too.
- Elsewhere, compare its checksum with the list on `https://gradle.org/release-checksums/`.
- Never accept a pull request that changes the JAR without changing the Gradle version.

## Repository and CI

- **The executable bit:** if `./gradlew` fails with `Permission denied`, run `git update-index --chmod=+x gradlew` and
  commit.
- In CI, use `gradle/actions/setup-gradle` for caching, or cache `~/.gradle/caches` and `~/.gradle/wrapper` yourself.
