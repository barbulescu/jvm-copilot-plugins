# OpenRewrite in Maven and Gradle builds

Tested with the Maven plugin 6.46.1 and the Gradle plugin 7.39.0 on Maven 3.9 and Gradle 9.9, without an account. The
versions are the last that resolve from Maven Central, see step 1 of the skill. The last section is not tested: the check
has no account.

## Gradle without changing the build

An init script that applies the plugin and names the recipe module. Keep it outside the project, or do not commit it:

```groovy
// openrewrite: init script
initscript {
    repositories {
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.openrewrite:plugin:7.39.0")
    }
}

rootProject {
    plugins.apply(org.openrewrite.gradle.RewritePlugin)
    dependencies {
        rewrite("org.openrewrite.recipe:rewrite-static-analysis:2.41.1")
    }
    afterEvaluate {
        if (repositories.isEmpty()) {
            repositories {
                mavenCentral()
            }
        }
    }
}
```

`dependencies` must come after `plugins.apply`: the plugin creates the `rewrite` configuration.

## In the Maven build

```xml
<!-- openrewrite: maven plugin -->
<plugin>
  <groupId>org.openrewrite.maven</groupId>
  <artifactId>rewrite-maven-plugin</artifactId>
  <version>6.46.1</version>
  <configuration>
    <activeRecipes>
      <recipe>org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods</recipe>
    </activeRecipes>
    <exclusions>
      <exclusion>**/Generated*.java</exclusion>
    </exclusions>
    <failOnDryRunResults>true</failOnDryRunResults>
  </configuration>
  <dependencies>
    <dependency>
      <groupId>org.openrewrite.recipe</groupId>
      <artifactId>rewrite-static-analysis</artifactId>
      <version>2.41.1</version>
    </dependency>
  </dependencies>
</plugin>
```

Then `./mvnw rewrite:dryRun` fails when a recipe would change something, and `./mvnw rewrite:run` applies them. Both
compile the project first. Bind no goal to a phase: a build that changes its own sources is hard to follow.

## In the Gradle build

```kotlin
// openrewrite: gradle plugin
plugins {
    id("org.openrewrite.rewrite") version "7.39.0"
}

rewrite {
    activeRecipe("org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods")
    exclusion("**/Generated*.java")
    failOnDryRunResults = true
}

dependencies {
    rewrite("org.openrewrite.recipe:rewrite-static-analysis:2.41.1")
}
```

Then `./gradlew rewriteDryRun` fails when a recipe would change something, and `./gradlew rewriteRun` applies them.

## With an account of the Code Genome Project

Newer releases need the repository `https://artifacts.codegenomeproject.org/maven`. Without credentials it answers 401.

**Maven:** in `~/.m2/settings.xml`, never in the project. The plugin needs it as a plugin repository, the recipe modules
as a repository:

```xml
<settings>
  <servers>
    <server>
      <id>codegenome</id>
      <username>${env.CODEGENOME_USERNAME}</username>
      <password>${env.CODEGENOME_TOKEN}</password>
    </server>
  </servers>
  <profiles>
    <profile>
      <id>codegenome</id>
      <repositories>
        <repository>
          <id>codegenome</id>
          <url>https://artifacts.codegenomeproject.org/maven</url>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>codegenome</id>
          <url>https://artifacts.codegenomeproject.org/maven</url>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>codegenome</activeProfile>
  </activeProfiles>
</settings>
```

**Gradle:** `codegenomeUsername` and `codegenomePassword` in `~/.gradle/gradle.properties`, or the environment
variables `ORG_GRADLE_PROJECT_codegenomeUsername` and `ORG_GRADLE_PROJECT_codegenomePassword` in CI. Add the repository
with these credentials to `pluginManagement` in `settings.gradle(.kts)`, and to the project's repositories, next to
`mavenCentral()`: the Code Genome Project has only OpenRewrite and Moderne artifacts. An init script cannot read
`gradle.properties`, so it reads the environment variables.

A Moderne subscription is needed for newer releases of the modules under the Moderne Source Available License, see the
table in step 1 of the skill.
