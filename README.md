# JVM plugins for GitHub Copilot

A plugin marketplace for GitHub Copilot CLI with skills for Java and Kotlin projects: the languages, Spring Boot, Spring
Security, JUnit, ArchUnit, Konsist, detekt and JSpecify.

| Plugin | What it does |
|---|---|
| [`java`](plugins/java) | Writes and reviews Java with the features its version supports, and upgrades Java step by step from 8 to 25 |
| [`kotlin`](plugins/kotlin) | Writes and reviews Kotlin with the features its version supports, and upgrades Kotlin step by step from 1.4 to 2.5 |
| [`spring-boot`](plugins/spring-boot) | Writes and reviews Spring Boot code with the features its version supports, and upgrades Spring Boot step by step from 2.0 to 4.2 |
| [`spring-security`](plugins/spring-security) | Writes and reviews Spring Security configuration in Java and Kotlin with the features its version supports, including OAuth2, token exchange and caching, and upgrades Spring Security step by step from 5.x to 7.2 |
| [`junit`](plugins/junit) | Writes and reviews JUnit tests in Java and Kotlin with the features the project's version supports, and migrates from JUnit 4 to 5 and from 5 to 6 |
| [`archunit`](plugins/archunit) | Writes and reviews ArchUnit rules for Java and Kotlin that can really fail, and upgrades ArchUnit from 0.x to 1.5 |
| [`konsist`](plugins/konsist) | Writes and reviews Konsist tests for Kotlin that can really fail, and upgrades Konsist from 0.13 to 1.0 |
| [`detekt`](plugins/detekt) | Configures detekt 2.x so that its rules really run, writes custom rules, and upgrades from detekt 1.23 to 2.x |
| [`jspecify`](plugins/jspecify) | Adds JSpecify null-safety annotations package by package, or migrates to them from JSR-305, Spring and others, and verifies them with NullAway |
| [`spring-boot-devcontainer-ci`](plugins/spring-boot-devcontainer-ci) | Sets up a Podman/devpod devcontainer and a GitLab CI pipeline without Docker-in-Docker |
| [`architecture-tests`](plugins/architecture-tests) | Recommends and adds ArchUnit, Konsist and detekt rules |

## Install

Add the marketplace once, then install the plugins you want:

```bash
copilot plugin marketplace add barbulescu/jvm-copilot-plugins
copilot plugin install jspecify@jvm-copilot-plugins
```

Then ask Copilot for the task, for example "add jspecify annotations to this module".

To update later:

```bash
copilot plugin marketplace update jvm-copilot-plugins
copilot plugin update --all
```

## Add a plugin

1. Create `plugins/<plugin>/plugin.json` and `plugins/<plugin>/skills/<skill>/SKILL.md`. The `name` in `SKILL.md`
   must match its folder.
2. List the plugin in `.github/plugin/marketplace.json` with the same name, version and description.
3. Run `python3 scripts/validate.py`.
4. Try it locally: `copilot plugin marketplace add "$PWD"`, then install the plugin from it.

When you change a plugin, raise its version in both files.

## Update `java`

After a change to the feature table or an example, run the check with JDK 25 or newer:

```bash
java tests/java/VerifyFeatures.java
```

It compiles each feature against every Java version from 8 up to the JDK you run it with, and compares the result with
`features.md`. To make it compile an example, start the Java block with `// release: <version>`.

## Update `kotlin`

After a change to the feature table or an example, run the check with JDK 17 to 24:

```bash
java tests/kotlin/VerifyFeatures.java
```

It downloads three Kotlin compilers from Maven Central, compiles each feature with every language version from 1.4 to 2.5,
and compares the result with `features.md`. To make it compile an example, start the Kotlin block with
`// kotlin: <version>`.

## Update `spring-boot`

After a change to the version table, the feature table or an example, run the check with JDK 21 or newer:

```bash
java tests/spring-boot/VerifyVersions.java
```

It reads the published Spring artifacts from Maven Central and compares them with the tables in the skills. It does not check the
behavior described in the guides. To make it compile an example, start the Java block with `// boot: <version>`.

## Update `spring-security`

After a change to the version table, the feature table or an example, run the check with JDK 21 or newer:

```bash
java tests/spring-security/VerifyFeatures.java
```

It reads the published Spring Security, Spring Authorization Server and Spring Boot artifacts from Maven Central, and compares
them with the tables in the skills and with what the upgrade guides call removed, new or changed in a patch. It compiles the Java
and Kotlin examples. It does not check the behavior described in the guides; the guides say which versions that was tested on.
To make it compile an example, start the block with `// security: <version>`, or `// security: <version> to <version>` for
code that only works up to a version.

## Update `junit`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
java tests/junit/VerifyFeatures.java
```

It downloads JUnit 5.3 to 6.1 and a Kotlin compiler from Maven Central, compares the published classes with `features.md`, and
runs the tests in the examples. It does not check the behavior described in the guides. To make it run an example, start the Java
or Kotlin block with `// junit: <version>`.

## Update `archunit`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
java tests/archunit/VerifyFeatures.java
```

It downloads ArchUnit 0.22 to 1.5 from Maven Central, compares the published classes with `features.md`, and checks which Java
versions each one can read. It runs the rules in the examples twice: they must pass for clean code, and each one must fail for
broken code. It does not check the behavior described in the guides. To make it run an example, start the Java block with
`// archunit: <version>`.

## Update `konsist`

After a change to the feature tables or an example, run the check with JDK 21 or newer:

```bash
java tests/konsist/VerifyFeatures.java
```

It downloads Konsist 0.15 to 1.0 from Maven Central and compares the published classes with `features.md`. It compiles the examples
with each Konsist version from the marked one on, and runs the tests twice: they must pass for clean code, and each one must fail for
broken code. To make it run an example, start the Kotlin block with `// konsist: <version>`.

## Update `detekt`

After a change to a table for `detekt.yml` or an example, run the check with JDK 21 or newer:

```bash
java tests/detekt/VerifyConfig.java
```

It compares the tables in `to-2.0.md` with the default configurations of detekt 1.23.8 and 2.0.0-alpha.8. It runs the YAML examples
and the custom rules: each active rule must report something for broken code, and nothing for clean code. To make it run an example,
start the block with `# detekt: 2` or `// detekt: 2`. For a new version of detekt, change the versions and checksums in the file.

## Update `architecture-tests`

Its skill is a copy from [archtests](https://github.com/barbulescu/archtests), taken at commit
[`1bb3719`](https://github.com/barbulescu/archtests/tree/1bb371989ffafba84b341900945d4f850fc07722/skills/architecture-tests). Change it there, then
copy `skills/architecture-tests` here again, update this commit and raise the plugin version.

## License

[Apache-2.0](LICENSE)
