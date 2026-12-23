# Maven Wrapper

The wrapper downloads the Maven version that the project names, so that every developer and CI use the same one. It is
three files: `mvnw`, `mvnw.cmd` and `.mvn/wrapper/maven-wrapper.properties`. Commit all three.

## Add or change it

```bash
mvn org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper -Dmaven=3.9.16 -DdistributionSha256Sum=<sha-256>
```

- **Always pass `-Dmaven`.** Without it, the wrapper gets the version of the Maven that runs the command.
- To change the version later, run the same command with `./mvnw` instead of `mvn`.
- The SHA-256 is the checksum of `apache-maven-<version>-bin.zip`. Maven Central publishes SHA-512 and SHA-1 files for it,
  not SHA-256, so download the ZIP and compute it:

  ```bash
  curl -sL https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.16/apache-maven-3.9.16-bin.zip | shasum -a 256
  ```

  Check the ZIP against the published `.sha512` file before you trust it. With a wrong checksum, `mvnw` stops with
  `Failed to validate Maven distribution SHA-256`.
- Plugin 3.3.0 and newer create the type `only-script`: the scripts download Maven themselves, without a JAR.

The result:

```properties
wrapperVersion=3.3.4
distributionType=only-script
distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.16/apache-maven-3.9.16-bin.zip
distributionSha256Sum=5af3b743dd8b876b5c45da33b676251e5f1687712644abb4ee519ca56e1d89ce
```

## Replace an old wrapper

Older wrappers have `.mvn/wrapper/maven-wrapper.jar`, and wrappers from Takari also
`.mvn/wrapper/MavenWrapperDownloader.java`. A JAR in the repository is a binary that nobody reviews.

1. Run the command above. Plugin 3.3.4 removes `maven-wrapper.jar` and writes `distributionType=only-script`. Tested with
   a wrapper that plugin 3.2.0 created.
2. Delete `MavenWrapperDownloader.java` if it is still there, and the lines for the JAR in `.gitignore`.
3. Run `./mvnw -v` on Linux or macOS, and `mvnw.cmd -v` on Windows if the team uses it.

## Repository and CI

- **The executable bit:** if `./mvnw` fails with `Permission denied`, run `git update-index --chmod=+x mvnw` and commit.
- **A company repository manager:** set `MVNW_REPOURL` to its Maven 2 repository URL, and `MVNW_USERNAME` and
  `MVNW_PASSWORD` if it needs a login. The scripts then download Maven from there.
- In CI, run `./mvnw -B -ntp verify` (`-B` without colors and prompts, `-ntp` without download progress). Cache
  `~/.m2/repository` and `~/.m2/wrapper`.
- Maven 4 release candidates also work through the wrapper: `-Dmaven=4.0.0-rc-7`. They need Java 17 to run.
