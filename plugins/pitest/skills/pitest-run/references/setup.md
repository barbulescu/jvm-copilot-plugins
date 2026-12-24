# Set up PIT

The check builds each block below on a sample project with Java 21 sources on JDK 25, and runs PIT with it.

## Maven

Add the plugin with the JUnit plugin. A command line `-DtargetClasses=...` overrides `targetClasses`.

```xml
<!-- pitest: maven -->
<plugin>
  <groupId>org.pitest</groupId>
  <artifactId>pitest-maven</artifactId>
  <version>1.31.1</version>
  <dependencies>
    <dependency>
      <groupId>org.pitest</groupId>
      <artifactId>pitest-junit5-plugin</artifactId>
      <version>1.2.3</version>
    </dependency>
  </dependencies>
  <configuration>
    <targetClasses>
      <param>com.acme.pricing.*</param>
    </targetClasses>
    <excludedGroups>
      <excludedGroup>integration</excludedGroup>
    </excludedGroups>
    <outputFormats>
      <format>XML</format>
      <format>HTML</format>
    </outputFormats>
    <threads>4</threads>
  </configuration>
</plugin>
```

Run it after the tests compile:

```bash
./mvnw -B test-compile org.pitest:pitest-maven:mutationCoverage
```

## Maven in CI

Bind the goal to `verify` in a profile, with the threshold at today's score, so a normal build stays as fast as before:

```xml
<!-- pitest: maven ci -->
<profile>
  <id>mutation</id>
  <build>
    <plugins>
      <plugin>
        <groupId>org.pitest</groupId>
        <artifactId>pitest-maven</artifactId>
        <version>1.31.1</version>
        <dependencies>
          <dependency>
            <groupId>org.pitest</groupId>
            <artifactId>pitest-junit5-plugin</artifactId>
            <version>1.2.3</version>
          </dependency>
        </dependencies>
        <configuration>
          <targetClasses>
            <param>com.acme.pricing.*</param>
          </targetClasses>
          <mutationThreshold>50</mutationThreshold>
          <outputFormats>
            <format>XML</format>
            <format>HTML</format>
          </outputFormats>
        </configuration>
        <executions>
          <execution>
            <goals>
              <goal>mutationCoverage</goal>
            </goals>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</profile>
```

```bash
./mvnw -B verify -Pmutation
```

## Gradle

The plugin adds the `pitest` task and the dependencies of PIT and its JUnit plugin; keep `junit-platform-launcher` in
`testRuntimeOnly` as Gradle asks for JUnit 5 and 6.

```kotlin
// pitest: gradle
plugins {
    java
    id("info.solidsoft.pitest") version "1.19.0"
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

pitest {
    pitestVersion = "1.31.1"
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.acme.pricing.*")
    excludedGroups = setOf("integration")
    outputFormats = setOf("XML", "HTML")
    threads = 4
    mutationThreshold = 50
}
```

```bash
./gradlew pitest
```

## Kotlin

PIT mutates Kotlin bytecode like Java bytecode: the setup is the same. With Maven, put `kotlin-maven-plugin` before
`pitest-maven` so the classes exist; with Gradle, apply `kotlin("jvm")` instead of `java`.
