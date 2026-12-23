# A POM for Maven 3.9 and newer

## A complete POM

A module with Java 21 and JUnit, for Maven 3.9.0 or newer. It pins every plugin that the build uses, runs integration
tests with failsafe, and lets the enforcer check the setup. The test of this skill builds it with Maven 3.9, 3.10 and 4.0.

```xml
<!-- maven: 3.9.0 -->
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <groupId>com.example</groupId>
  <artifactId>orders</artifactId>
  <version>1.0.0-SNAPSHOT</version>

  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>
    <project.build.outputTimestamp>2026-01-01T00:00:00Z</project.build.outputTimestamp>
  </properties>

  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.junit</groupId>
        <artifactId>junit-bom</artifactId>
        <version>6.1.3</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>

  <dependencies>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <pluginManagement>
      <plugins>
        <plugin><artifactId>maven-clean-plugin</artifactId><version>3.5.0</version></plugin>
        <plugin><artifactId>maven-resources-plugin</artifactId><version>3.5.0</version></plugin>
        <plugin><artifactId>maven-compiler-plugin</artifactId><version>3.16.0</version></plugin>
        <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.7.0</version></plugin>
        <plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.7.0</version></plugin>
        <plugin><artifactId>maven-jar-plugin</artifactId><version>3.5.1</version></plugin>
        <plugin><artifactId>maven-install-plugin</artifactId><version>3.2.0</version></plugin>
        <plugin><artifactId>maven-deploy-plugin</artifactId><version>3.2.0</version></plugin>
        <plugin><artifactId>maven-site-plugin</artifactId><version>3.22.0</version></plugin>
        <plugin><artifactId>maven-enforcer-plugin</artifactId><version>3.7.0</version></plugin>
      </plugins>
    </pluginManagement>

    <plugins>
      <plugin>
        <artifactId>maven-failsafe-plugin</artifactId>
        <executions>
          <execution>
            <goals>
              <goal>integration-test</goal>
              <goal>verify</goal>
            </goals>
          </execution>
        </executions>
      </plugin>
      <plugin>
        <artifactId>maven-enforcer-plugin</artifactId>
        <executions>
          <execution>
            <id>enforce</id>
            <goals>
              <goal>enforce</goal>
            </goals>
            <configuration>
              <rules>
                <requireMavenVersion><version>[3.9.0,)</version></requireMavenVersion>
                <requireJavaVersion><version>[21,)</version></requireJavaVersion>
                <requirePluginVersions/>
                <requireUpperBoundDeps/>
                <banDuplicatePomDependencyVersions/>
              </rules>
            </configuration>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

- `groupId` can be left out for the plugins of `org.apache.maven.plugins`.
- In a multi-module build, the root POM holds `properties`, `dependencyManagement` and `pluginManagement`. Modules only
  declare what they use, without versions.
- **With the Spring Boot parent,** keep the plugin versions that it manages, and set `java.version` instead of
  `maven.compiler.release`. Pin only the plugins that it does not manage.
- For Maven 3.6.3 or 3.8, surefire and failsafe 3.7.0 are too new: they need Maven 3.9.0. The last versions for Maven 3.6.3
  are surefire and failsafe 3.6.1. Better: upgrade Maven.

The enforcer rules:

| Rule | Fails when |
|---|---|
| `requireMavenVersion`, `requireJavaVersion` | The build runs with an older Maven or Java |
| `requirePluginVersions` | A plugin of the build has no version |
| `requireUpperBoundDeps` | Maven picked an older version of a dependency than another dependency needs. See "nearest wins" in `pitfalls.md` |
| `banDuplicatePomDependencyVersions` | The POM declares a dependency twice. Maven 3.9 only warns; 3.10 fails by itself |

## Instead of the old form

| Instead of | Write | Why |
|---|---|---|
| `maven.compiler.source` and `maven.compiler.target` | `maven.compiler.release` | `release` compiles against the API of that Java version. With `source` and `target`, code compiled by a newer JDK can fail on the older Java with `NoSuchMethodError` |
| A version on a dependency in each module | `dependencyManagement` in the root POM, or an imported BOM | One place to upgrade; no module stays on an old version |
| A version range such as `[2.0,)` | A fixed version | A range resolves to the newest version when the build runs, so the same commit builds differently. The enforcer rule `banDynamicVersions` finds them |
| `-Dmaven.test.skip=true` | `-DskipTests` | `maven.test.skip` does not even compile the tests, so no test JAR is built and modules that use it fail |
| `mvn clean install` in CI | `./mvnw -B -ntp verify` | `verify` runs every check, including the integration tests. Use `install` only when a later build on the same machine needs the artifacts |
| Options repeated on every command line | `.mvn/maven.config`, one option per line | Everyone uses the same options. JVM options of Maven itself go into `.mvn/jvm.config` |
| `install` of other modules before you build one | `./mvnw -pl orders-api -am verify` | Builds the module and the modules it needs, from the sources |
| An external parent, such as the Spring Boot parent, without `relativePath` | `<relativePath/>` | Without it, Maven first reads `../pom.xml`, and warns when that is another project |
| A different version on one dependency of a family that the Spring Boot parent manages | The parent's property, such as `<jackson-bom.version>` | The property changes the whole family, and every module |
| `http://` repository URLs | `https://` | Maven 3.8.1 and newer block HTTP repositories |

## Versions from BOMs

Several sources can manage the same dependency. Tested on Maven 3.9.16 and 4.0.0-rc-7:

1. A version in `dependencyManagement` itself, in the POM or in a parent, wins over every imported BOM.
2. Between imported BOMs, **the first one wins**. Import the BOM that should decide first.
3. The Spring Boot parent imports most of its BOMs too, so a BOM that a child POM imports wins over them. To change a
   version that Spring Boot manages, prefer its property, which the Spring Boot documentation describes.

Check the result with `./mvnw dependency:tree -Dverbose`, not by reading the POM.

## Profiles

- `activeByDefault` turns the profile off as soon as another profile of the same POM is activated, for example with
  `-Pci`. To have a profile everywhere, put its content in the POM itself.
- Activate profiles with a property (`-Dci`) or the JDK version, and keep their number small. Each profile is a build that
  CI does not test.

## Reproducible builds

With `project.build.outputTimestamp`, two builds of the same commit give identical JARs. Without it, the entries carry the
time of the build. Maven 3.10 sets the property in its super POM, to 1980-02-01. For Maven 3.9, set it yourself.

The fixed date also ends up in what reads the property:

- Spring Boot's `build-info` goal writes `build.time=1980-02-01T00:00:00Z` with Maven 3.10, unless you set its `time`.
  For the real build time, configure the goal with `<time>${maven.build.timestamp}</time>`.
- The dates of the entries in the JAR are 1980-02-01.

`./mvnw artifact:check-buildplan` lists plugins that are too old to build reproducibly.
