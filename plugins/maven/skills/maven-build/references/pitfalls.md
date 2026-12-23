# Maven pitfalls

Each entry was tested with real Maven builds, on the versions in the last column. The test of this skill repeats them.

## The build passes, but something did not run

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| No plugin versions, on Maven 3.8 or older | Maven uses surefire 2.12.4, which does not find JUnit 5 or 6 tests. A failing test ends with `Tests run: 0` and `BUILD SUCCESS` | Pin surefire, and all other plugins | 3.6.3, 3.8.9 |
| Failsafe with only the `integration-test` goal | The goal runs the tests and records failures. Only the `verify` goal fails the build, so a failing integration test ends with `BUILD SUCCESS` | Bind both goals, `integration-test` and `verify` | 3.9.16 |
| A plugin only in `pluginManagement` | `pluginManagement` only sets versions and configuration. The plugin does not run | Also list the plugin in `<plugins>`, without a version | 3.9.16 |
| A profile with `activeByDefault` | `-Pci` turns it off, together with everything it adds, as soon as any other profile of the POM is activated | Put what must always apply in the POM itself | 3.9.16 |

## The wrong version is used

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| Two paths to the same dependency | **The nearest declaration wins, not the newest.** App → b → c → x 2.0 and App → a → x 1.0 gives x 1.0, although c needs 2.0. Gradle takes 2.0 for the same graph | Manage the version in `dependencyManagement`. The enforcer rule `requireUpperBoundDeps` finds these cases | 3.9.16 |
| A BOM imported after another BOM that manages the same dependency | The first import wins. An entry in `dependencyManagement` itself, also from a parent, wins over every import | Import the deciding BOM first; check with `dependency:tree -Dverbose` | 3.9.16, 4.0.0-rc-7 |
| The same dependency declared twice | Maven 3.9 warns `must be unique` and uses the **last** declaration. From Maven 3.10 it is an error | Remove one of them | 3.9.16, 3.10.0, 3.10.3, 4.0.0-rc-7 |
| No Java version set | Maven 3.8 and older use compiler plugin 3.1, which compiles for Java 5 and fails on new JDKs with `Source option 5 is no longer supported`. Maven 3.9.16 compiles for Java 8 | Set `maven.compiler.release` | 3.8.9, 3.9.16 |
| `source` and `target` 8, built with a newer JDK | The code compiles against the newer API. `ByteBuffer.flip()` compiled this way fails on Java 8 with `NoSuchMethodError` | `maven.compiler.release` 8 | 3.9.16 with JDK 21, run on Java 8 |

## A build or module fails for an unexpected reason

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| `-Dmaven.test.skip=true` with a test JAR | The tests are not even compiled, so the test JAR is missing and modules that use it fail with `Could not resolve dependencies` | `-DskipTests`, which compiles and packages the tests but does not run them | 3.9.16 |
| `${revision}` in the version, without the flatten plugin | Maven 3 installs and deploys the POM with `${revision}` in it. Other projects cannot resolve the dependency | On Maven 3, add `flatten-maven-plugin` with `flattenMode` `resolveCiFriendliesOnly`. Maven 4 writes the real version by itself | 3.9.16, 3.10.3, 4.0.0-rc-7 |
| A repository with an `http://` URL | Maven 3.8.1 and newer block it: `Blocked mirror for repositories` | Use HTTPS. Ask the owner of the repository instead of turning the block off | 3.8.9, 3.9.16, 3.10.3, 4.0.0-rc-7 |

## The build is not reproducible

| Pitfall | What happens | Fix | Tested on |
|---|---|---|---|
| No `project.build.outputTimestamp` on Maven 3.9 | Two builds of the same commit give JARs with different checksums | Set the property. Maven 3.10 sets it by itself | 3.9.16, 3.10.3 |
| Maven 3.10 and Spring Boot `build-info` | `build.time` is 1980-02-01, the default timestamp of Maven 3.10 | Configure `build-info` with `<time>${maven.build.timestamp}</time>` | 3.10.3 with Spring Boot 3.5.16 |

## The flatten plugin for `${revision}`

For Maven 3.9.0 and newer. It writes the POM with the real version to `target/.flattened-pom.xml` and installs that one:

```xml
<plugin>
  <groupId>org.codehaus.mojo</groupId>
  <artifactId>flatten-maven-plugin</artifactId>
  <version>1.10.1</version>
  <configuration>
    <updatePomFile>true</updatePomFile>
    <flattenMode>resolveCiFriendliesOnly</flattenMode>
  </configuration>
  <executions>
    <execution>
      <id>flatten</id>
      <phase>process-resources</phase>
      <goals>
        <goal>flatten</goal>
      </goals>
    </execution>
  </executions>
</plugin>
```

Put it in the root POM, which all modules inherit.
