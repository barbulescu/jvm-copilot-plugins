# Maven 3.9 or 3.10 to 4.0

**Maven 4 is a release candidate.** The newest is 4.0.0-rc-7, from 2026-09-24. Try it in a branch. Start from the newest
3.9 or 3.10; 3.10 already uses the same resolver as Maven 4.

## Before you start

- Maven 4 needs **Java 17** to run. On an older Java, it stops with `Apache Maven 4.x requires Java 17 or newer to run`.
  It can still compile for older versions with `maven.compiler.release`.
- Upgrade the plugins to their newest versions for Maven 3 first. Maven 4 aims to run every plugin that works with Maven
  3.9 and does not use the old Maven 2 APIs.
- Create a `.mvn` directory in the root of the project, if there is none. Without it, Maven 4 warns `Unable to find the
  root directory`.
- Maven 4 brings the upgrade tool `mvnup`. `mvnup check` lists what it would change, for example plugins known to fail with
  Maven 4 and duplicate declarations; `mvnup apply` changes the POMs. Review its diff like any other change.

## Does not build

| Change | What to do |
|---|---|
| A dependency declared twice is an error, as in 3.10 | Remove one of them |
| Plugins with Maven 2 or deprecated Maven 3 APIs | Upgrade them. `-Dmaven.plugin.validation=VERBOSE` on 3.9 or 3.10 lists them |

## Behaves differently

| Change | What to check |
|---|---|
| Maven installs and deploys a consumer POM with the real version instead of `${revision}`, and the original as `-build.pom` | Remove `flatten-maven-plugin` if it only resolved `${revision}` |
| Plugins without a version get new versions, and Maven warns `Version not locked for default bindings plugins` | Pin them, as `maven-build` says |

## The new POM model

Maven 4 reads POMs with `<modelVersion>4.0.0</modelVersion>` as before. The new model 4.1.0 brings, for example,
`<subprojects>` instead of `<modules>`, `root="true"` on the root project, and `<parent/>` without coordinates when the
parent is the directory above.

**Maven 3 cannot read a 4.1.0 POM:** it stops with `Unknown attribute 'root'`. Change the model only when every build of
the project runs on Maven 4: CI, every developer and the IDE. Projects that use your artifacts are not affected; they get the
consumer POM in model 4.0.0.

## Sources

- [What's new in Maven 4](https://maven.apache.org/whatsnewinmaven4.html)
- [Starting with Maven 4](https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html)
- [Release notes of 4.0.0-rc-7](https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html)

Tested on 4.0.0-rc-7: the Java 17 check, duplicate dependencies, the `.mvn` warning, the consumer POM for `${revision}`,
the plugin versions and their warning, and a 4.1.0 POM with `<subprojects>` on Maven 4 and on 3.9.16.
