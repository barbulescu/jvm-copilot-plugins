# Coverage setup

Each block ran with Maven 3.9.16 and Gradle 9.9.4 on Java 25, JUnit 6.1, Kotlin 2.5.0, JaCoCo 0.8.16 and Kover 0.9.11.

## JaCoCo in Maven

```xml
<!-- coverage: jacoco maven -->
<plugin>
  <groupId>org.jacoco</groupId>
  <artifactId>jacoco-maven-plugin</artifactId>
  <version>0.8.16</version>
  <executions>
    <execution>
      <id>prepare-agent</id>
      <goals>
        <goal>prepare-agent</goal>
      </goals>
    </execution>
    <execution>
      <id>report</id>
      <goals>
        <goal>report</goal>
      </goals>
    </execution>
    <execution>
      <id>check</id>
      <goals>
        <goal>check</goal>
      </goals>
      <configuration>
        <rules>
          <rule>
            <element>BUNDLE</element>
            <limits>
              <limit>
                <counter>LINE</counter>
                <value>COVEREDRATIO</value>
                <minimum>0.80</minimum>
              </limit>
            </limits>
          </rule>
        </rules>
      </configuration>
    </execution>
  </executions>
</plugin>
```

`prepare-agent` puts the agent into the property `argLine`, which surefire and failsafe both read. `report` and `check`
run in the `verify` phase, after the integration tests, so `./mvnw verify` measures both kinds of tests and writes
`target/site/jacoco/` with `index.html`, `jacoco.xml` and `jacoco.csv`. Below the minimum, `verify` fails with
`Rule violated for bundle shop: lines covered ratio is 0.25, but expected minimum is 0.80`.

When the build sets its own `argLine`, keep JaCoCo's with `@{argLine}`, and define the property empty for the runs
without JaCoCo:

```xml
<!-- coverage: surefire argLine -->
<properties>
  <argLine></argLine>
</properties>
<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-surefire-plugin</artifactId>
      <configuration>
        <argLine>@{argLine} -Xmx512m</argLine>
      </configuration>
    </plugin>
  </plugins>
</build>
```

## Several Maven modules

The parent has the `jacoco maven` block; a module `report` collects the coverage of all modules, so that a test in
`app` covers code in `core`:

```xml
<!-- coverage: jacoco aggregate -->
<artifactId>report</artifactId>
<packaging>pom</packaging>
<dependencies>
  <dependency>
    <groupId>com.acme</groupId>
    <artifactId>core</artifactId>
    <version>${project.version}</version>
  </dependency>
  <dependency>
    <groupId>com.acme</groupId>
    <artifactId>app</artifactId>
    <version>${project.version}</version>
  </dependency>
</dependencies>
<build>
  <plugins>
    <plugin>
      <groupId>org.jacoco</groupId>
      <artifactId>jacoco-maven-plugin</artifactId>
      <executions>
        <execution>
          <id>report-aggregate</id>
          <phase>verify</phase>
          <goals>
            <goal>report-aggregate</goal>
          </goals>
        </execution>
      </executions>
    </plugin>
  </plugins>
</build>
```

The report is in `report/target/site/jacoco-aggregate/`.

## JaCoCo in Gradle

```kotlin
// coverage: gradle jacoco
plugins {
    java
    jacoco
}

jacoco {
    toolVersion = "0.8.16"
}

tasks.test {
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    reports {
        xml.required = true
    }
}

tasks.jacocoTestCoverageVerification {
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}
```

`./gradlew build` then writes `build/reports/jacoco/test/` and fails with
`Rule violated for bundle shop: lines covered ratio is 0.25, but expected minimum is 0.80`.

## Kover in Gradle

```kotlin
// coverage: gradle kover
plugins {
    kotlin("jvm") version "2.5.0"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

kover {
    reports {
        filters {
            excludes {
                classes("com.acme.shop.generated.*")
            }
        }
        verify {
            rule {
                minBound(80)
            }
        }
    }
}
```

`koverVerify` runs with `check`: `./gradlew build` fails with
`Rule violated: lines covered percentage is 42.857100, but expected minimum is 80`. `./gradlew koverXmlReport` writes
`build/reports/kover/report.xml`, `./gradlew koverHtmlReport` the HTML report.

## Kover in Maven

```xml
<!-- coverage: kover maven -->
<plugin>
  <groupId>org.jetbrains.kotlinx</groupId>
  <artifactId>kover-maven-plugin</artifactId>
  <version>0.9.11</version>
  <executions>
    <execution>
      <id>instrumentation</id>
      <goals>
        <goal>instrumentation</goal>
      </goals>
    </execution>
    <execution>
      <id>report</id>
      <goals>
        <goal>report-xml</goal>
      </goals>
    </execution>
    <execution>
      <id>verify</id>
      <goals>
        <goal>verify</goal>
      </goals>
    </execution>
  </executions>
  <configuration>
    <rules>
      <rule>
        <bounds>
          <bound>
            <coverageUnits>LINE</coverageUnits>
            <minValue>80</minValue>
          </bound>
        </bounds>
      </rule>
    </rules>
  </configuration>
</plugin>
```

The report is `target/site/kover/report.xml`. It measures only the tests of surefire.
