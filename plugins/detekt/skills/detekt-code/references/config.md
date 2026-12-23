# Configuration

Tested with detekt 2.0.0-alpha.8. `tests/detekt/VerifyConfig.main.kts` in the repository of this plugin runs the YAML examples: each
active rule must report something for broken code, and nothing for clean code.

## Contents

- [Gradle](#gradle)
- [Maven](#maven)
- [detekt.yml](#detektyml)
- [Imports and calls](#imports-and-calls)
- [Suppressions and baselines](#suppressions-and-baselines)
- [Severity](#severity)
- [Reports](#reports)
- [Traps](#traps)

## Gradle

Needs Gradle 8.14, Java 17, and for Android the Gradle plugin 8.8.2.

```kotlin
plugins {
    kotlin("jvm")
    id("dev.detekt") version "2.0.0-alpha.8"
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    basePath = rootDir
}

// The task "detekt" skips all rules that need types. Run the others in its place.
tasks.named("detekt") { enabled = false }
tasks.named("check") { dependsOn("detektMain", "detektTest") }
```

| Task | Types | Runs with `check` |
|---|---|---|
| `detekt` | No | Yes |
| `detektMain`, `detektTest`, and one for each other source set | Yes | **No** |
| `detektMainSourceSet`, `detektTestSourceSet` | No | No |
| `detektBaseline` | No, for `detekt` | No |
| `detektBaselineMain`, `detektBaselineTest` | Yes, for `detektMain` and `detektTest` | No |

- With several modules, put this into a convention plugin. Do not copy it into each module.
- detekt brings its own Kotlin compiler. 2.x works in builds where another version is forced, such as with Spring's dependency
  management plugin. 1.23 does not.
- If the analysis runs out of memory: `org.gradle.jvmargs=-Xmx4g` in `gradle.properties`.

## Maven

There is no official Maven plugin. Run the command line version:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-antrun-plugin</artifactId>
  <version>3.1.0</version>
  <executions>
    <execution>
      <id>detekt</id>
      <phase>verify</phase>
      <goals><goal>run</goal></goals>
      <configuration>
        <target>
          <java classname="dev.detekt.cli.Main" classpathref="maven.plugin.classpath" fork="true" failonerror="true">
            <arg value="--input"/><arg value="${project.basedir}/src/main/kotlin"/>
            <arg value="--config"/><arg value="${project.basedir}/config/detekt/detekt.yml"/>
            <arg value="--build-upon-default-config"/>
            <arg value="--analysis-mode"/><arg value="full"/>
            <arg value="--classpath"/><arg pathref="maven.compile.classpath"/>
            <arg value="--jvm-target"/><arg value="17"/>
            <arg value="--report"/><arg value="checkstyle:${project.build.directory}/detekt.xml"/>
          </java>
        </target>
      </configuration>
    </execution>
  </executions>
  <dependencies>
    <dependency>
      <groupId>dev.detekt</groupId>
      <artifactId>detekt-cli</artifactId>
      <version>2.0.0-alpha.8</version>
    </dependency>
  </dependencies>
</plugin>
```

The findings are normal output. `mvn -q` fails without showing them, so look into the report.

On the command line, several paths are separated with `:` (`;` on Windows), not with a comma. Exit codes: 0 no findings, 1 error,
2 findings, 3 wrong configuration.

## detekt.yml

Use `buildUponDefaultConfig`, and write only what is different. A copy of all 238 rules hides the decisions of the team, and an
update brings no new defaults.

```yaml
# detekt: 2
complexity:
  CognitiveComplexMethod:
    active: true
    allowedComplexity: 15
  LongParameterList:
    active: true
    allowedConstructorParameters: 5
    allowedFunctionParameters: 4
potential-bugs:
  UnsafeCallOnNullableType:
    active: true
style:
  DataClassShouldBeImmutable:
    active: true
  UnusedPrivateProperty:
    active: true
```

- `allowedX` is the largest value that is still fine.
- `includes` and `excludes` are patterns for paths. **Start with `**/` and end with a file or `**`:** `'**/domain/**'`. `'**/domain'` and
  `'src/main/kotlin/**'` match nothing.
- Many complexity rules exclude tests by default. If you set `excludes`, you replace this list.
- `ignoreAnnotated: ['Entity']` and `ignoreFunction` work for each rule, for example for a framework.

Which rules are worth it? Start with the defaults. Then add rules for problems that really come up in reviews. A long parameter list
often shows a missing type, or a class with more than one reason to change. `CognitiveComplexMethod` describes hard code better than
the number of lines.

## Imports and calls

One rule can run several times with different options. Write a name after a slash:

```yaml
# detekt: 2
style:
  ForbiddenImport/domain:
    active: true
    includes: ['**/domain/**']
    forbiddenImports: ['*']
    allowedImports: ['com.acme.shop.domain.*', 'java.*', 'kotlin.*']
  ForbiddenImport/web:
    active: true
    includes: ['**/web/**']
    forbiddenImports:
      - value: 'com.acme.shop.infrastructure.*'
        reason: 'Call a use case in the application package instead.'
  UnnecessaryFullyQualifiedName:
    active: true
  ForbiddenMethodCall:
    active: true
    excludes: ['**/src/test/**']
    methods:
      - value: 'java.time.Instant.now()'
        reason: 'Use Instant.now(clock) with an injected Clock.'
      - value: 'kotlin.io.println'
        reason: 'Use the logger.'
```

- The patterns are for the whole name, and `*` also matches dots. They are not regular expressions.
- `ForbiddenImport` sees only imports. `UnnecessaryFullyQualifiedName` closes this hole: it reports classes that are used with their
  full name.
- Without parentheses, all functions with this name are forbidden. With them, only the one with these parameters.
- `ForbiddenMethodCall` and `UnnecessaryFullyQualifiedName` need types. `ForbiddenImport` does not.
- For more than two or three layers, use ArchUnit or Konsist. They describe the whole structure in one place.

## Suppressions and baselines

- `@Suppress("LongParameterList")` on the smallest declaration, with a comment that says why. For an import:
  `@file:Suppress("ForbiddenImport")`.
- **For a rule with a name after a slash, write all of it:** `@file:Suppress("ForbiddenImport/domain")`. `ForbiddenImport` alone has
  no effect.

A baseline accepts the findings of today in an old project:

1. Create it with the task that belongs to the one that runs: `./gradlew detektBaselineMain detektBaselineTest`. They write
   `detekt-baseline-main.xml` and `detekt-baseline-test.xml`. `detektMain` and `detektTest` prefer these files.
   `detektBaseline` writes `detekt-baseline.xml` **without the findings of the rules that need types.**
2. Commit the files. Create them again only to make them smaller, and compare the number of entries: `grep -c '<ID>'`.
3. The entries contain the name of the file and the signature. If you rename or move code, they are new findings.

## Severity

The build fails for findings with the severity `Error`, which is the default. To introduce a rule without a red build:

```yaml
# detekt: 2
style:
  DataClassShouldBeImmutable:
    active: true
    severity: Warning
```

`failOnSeverity = dev.detekt.gradle.extensions.FailOnSeverity.Warning` fails for these too, and `Never` for nothing.

## Reports

The names are `checkstyle`, `html`, `markdown` and `sarif`:

```kotlin
tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    reports {
        checkstyle.required = true // for Jenkins and Sonar
        sarif.required = true // for GitHub
        html.required = true
        markdown.required = false
    }
}
```

## Traps

| What you see | What really happens |
|---|---|
| `./gradlew check` is green | Only light analysis. All rules that need types were skipped, also your own ones |
| `--analysis-mode full` without the whole class path | "There were N compiler errors found during analysis", and findings are missing. The build does not fail because of it |
| `includes` with a pattern that matches no file | No findings, no message |
| `config.validation: false` | Wrong names, and all names from 1.x, are ignored. Never set it. For own rule sets: `config.excludes: ['shop']` |
| `--report xml:detekt.xml`, `md:`, `txt:` | No file and no message. Use `checkstyle:` and `markdown:` |
| Names of 1.x in `console-reports: exclude:`, such as `LiteFindingsReport` | No effect: each finding is printed several times |
| A baseline of 1.x | No entry matches, and all findings are back |
| `@Suppress("UnusedPrivateMember")` | No effect, the rule is now `UnusedPrivateFunction`. `@Suppress("unused")` works |
| `active: "true"` or `severity: Warn` | detekt stops with an error, exit code 1 |
| `autoCorrect = true` in the build | Changes the sources while CI runs. Use it only on your own machine |
