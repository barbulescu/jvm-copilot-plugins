# PMD in the build

The build fails on a new god class and on new copied code, while today's findings are frozen. The check runs both setups
on the generated module of the `clean-design-assess` skill: they pass with the known findings, and fail on a new god
class and on a third copy of a known one.

## Maven

A ruleset file next to `pom.xml`:

```xml
<!-- pmd-ruleset.xml -->
<ruleset name="design" xmlns="http://pmd.sourceforge.net/ruleset/2.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://pmd.sourceforge.net/ruleset/2.0.0 https://pmd.sourceforge.io/ruleset_2_0_0.xsd">
    <description>God classes</description>
    <rule ref="category/java/design.xml/GodClass"/>
</ruleset>
```

**Not `<ruleset>category/java/design.xml/GodClass</ruleset>`:** maven-pmd-plugin 3.28.0 then runs all 45 rules of the
design category, such as `TooManyMethods`.

```xml
<!-- pmd-guard: maven -->
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-pmd-plugin</artifactId>
    <version>3.28.0</version>
    <configuration>
        <rulesets>
            <ruleset>${project.basedir}/pmd-ruleset.xml</ruleset>
        </rulesets>
        <minimumTokens>50</minimumTokens>
        <printFailingErrors>true</printFailingErrors>
        <linkXRef>false</linkXRef>
    </configuration>
    <executions>
        <execution>
            <id>god-classes</id>
            <goals>
                <goal>check</goal>
            </goals>
            <configuration>
                <excludeFromFailureFile>${project.basedir}/pmd-known.properties</excludeFromFailureFile>
            </configuration>
        </execution>
        <execution>
            <id>copies</id>
            <goals>
                <goal>cpd-check</goal>
            </goals>
            <configuration>
                <excludeFromFailureFile>${project.basedir}/cpd-known.properties</excludeFromFailureFile>
            </configuration>
        </execution>
    </executions>
    <dependencies>
        <dependency>
            <groupId>net.sourceforge.pmd</groupId>
            <artifactId>pmd-core</artifactId>
            <version>7.30.0</version>
        </dependency>
        <dependency>
            <groupId>net.sourceforge.pmd</groupId>
            <artifactId>pmd-java</artifactId>
            <version>7.30.0</version>
        </dependency>
    </dependencies>
</plugin>
```

- maven-pmd-plugin 3.28.0 comes with PMD 7.17.0; the two dependencies make it run 7.30.0.
- Both goals run in `verify`: `mvn verify`.
- `minimumTokens` is 100 by default, which misses a copied method of 14 lines; 50 finds it.

The freeze files list today's findings: a class and its rules for `check`, and the classes of one copy on one line for
`cpd-check`.

```properties
# pmd-known.properties
com.acme.legacy.OrderManager=GodClass
```

```properties
# cpd-known.properties
com.acme.legacy.Checkout,com.acme.legacy.Invoicing
```

A new god class fails with `PMD Failure: com.acme.legacy.StockManager:3 Rule:GodClass Priority:3 Possible God Class
(WMC=64, ATFD=64, TCC=0.000%).` A third copy of `Checkout` fails with `CPD 7.30.0 has found 2 duplications`. Remove a
line when its class is split or its copy is gone; never add one for new code.

## Gradle

The `pmd` plugin of Gradle, and `de.aaschmid.cpd` 4.0, which needs Gradle 9.7 or newer and Java 17. On Gradle 8, use
`de.aaschmid.cpd` 3.5.

```kotlin
// pmd-guard: gradle
plugins {
    java
    pmd
    id("de.aaschmid.cpd") version "4.0"
}

pmd {
    toolVersion = "7.30.0"
    sourceSets = listOf(project.sourceSets.main.get())
    ruleSets = listOf("category/java/design.xml/GodClass")
    isConsoleOutput = true
    // Today's god classes; lower it after each split.
    maxFailures = 1
}

cpd {
    toolVersion = "7.30.0"
    minimumTokenCount = 50
}

tasks.cpdCheck {
    // The main sources only, without one file of each known copy.
    source = sourceSets.main.get().allJava.matching {
        exclude("**/com/acme/legacy/Invoicing.java")
    }
}
```

- `gradle check` runs `pmdMain` and `cpdCheck`. Here a single rule in `ruleSets` runs only that rule.
- Gradle has no list of known copies: leave one file of each known copy out of `cpdCheck`, and take it off the list
  when the copy is gone. Without `source`, `cpdCheck` also reads the tests.
- A new god class fails with `2 PMD rule violations were found`, a new copy with `CPD found duplicate code`. The copies
  are listed in `build/reports/cpd/cpdCheck.xml`.

## Sources

- [maven-pmd-plugin: upgrading PMD at runtime](https://maven.apache.org/plugins/maven-pmd-plugin/examples/upgrading-PMD-at-runtime.html)
- [gradle-cpd-plugin](https://github.com/aaschmid/gradle-cpd-plugin)
