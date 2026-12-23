# dependency:analyze

`analyze-only` reads the class files of the module and compares the classes they use with the declared dependencies. It
needs compiled classes: run it after `test-compile` or in the `verify` phase. `analyze` starts its own build up to
`test-compile` first.

## Versions

The plugin reads class files with the ASM library. An older ASM does not know newer Java versions and stops the build.
The plugin POM can set a newer ASM than its analyzer library brings: 3.1.2 and 3.2.0 do.
`tests/simplify/VerifyDependencies.main.kts` in the repository of this plugin checks this table against Maven Central.

| maven-dependency-plugin | Reads classes up to Java | Spring Boot parent with this version |
|---|---|---|
| 3.0.2 | 8 | 2.0 |
| 3.1.2 | 15 | 2.1 to 2.5 |
| 3.2.0 | 17 | 2.6 |
| 3.3.0 | 18 | 2.7, 3.0 |
| 3.4.0 | 19 | |
| 3.5.0 | 19 | 3.1 |
| 3.6.1 | 21 | 3.2, 3.3 |
| 3.7.1 | 23 | |
| 3.8.1 | 23 | 3.4, 3.5 |
| 3.9.0 | 25 | 4.0 |
| 3.10.0 | 26 | 4.1 |
| 3.11.0 | 27 | 4.2 |

From 3.7.0 the plugin needs Maven 3.6.3 or newer.

**A project on Java 24 or 25 with the parent of Spring Boot 3.4 or 3.5 gets 3.8.1, which reads only up to Java 23.** Tested
with 3.8.1 on Java 25 classes: the build stops with `Byte code of 'demo.App' is corrupt`. With 3.1.2 and 3.3.0 on Java 21
classes, the message is `Unsupported class file major version 65`.

Three ways out:

1. Name a newer version on the command line, as in the skill. Nothing changes in the POM.
2. Set the version in the POM. With the Spring Boot parent, set the property `maven-dependency-plugin.version`.
3. Give the plugin a newer ASM. Tested: 3.8.1 with ASM 9.8 reads Java 25 classes.

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-dependency-plugin</artifactId>
  <dependencies>
    <dependency>
      <groupId>org.ow2.asm</groupId>
      <artifactId>asm</artifactId>
      <version>9.8</version>
    </dependency>
  </dependencies>
</plugin>
```

| ASM | Reads classes up to Java |
|---|---|
| 9.5 | 21 |
| 9.6 | 22 |
| 9.7 | 23 |
| 9.7.1 | 24 |
| 9.8 | 25 |
| 9.9 | 26 |
| 9.10 | 27 |

## Reported as unused, but still needed

Tested with maven-dependency-plugin 3.6.1, 3.8.1 and 3.11.0 on Java 21, and with Spring Boot 3.5.16:

| Dependency | Why the report lists it | Decision |
|---|---|---|
| Spring Boot starters, `spring-boot-starter-*` | A starter has no classes. The report lists its modules, such as `spring-web`, as used undeclared at the same time | Keep. Ignore the starters as a group |
| Aggregate artifacts such as `junit-jupiter` | The same: the classes are in `junit-jupiter-api` and other parts | Keep |
| JDBC drivers named only in a URL, `jdbc:h2:...` | `DriverManager` finds them at runtime | Keep, in `runtime` scope |
| Dependencies in `runtime` scope | The report lists them too: `ignoreUnusedRuntime` is `false` by default | Ignore them with `ignoreUnusedRuntime` (from 3.2.0) |
| Classes named in a configuration file, such as an encoder in `logback.xml` | No class file names them | Keep, in `runtime` scope |

The same reason, no class file that names them, applies to:

- Service providers in `META-INF/services` and Spring Boot auto-configurations, such as Micrometer registries or Flyway
  database modules
- Jackson modules found with `findAndRegisterModules()`
- Annotation processors on the compile classpath. Move them to `annotationProcessorPaths` of maven-compiler-plugin
- Java agents and anything else loaded with `Class.forName`

The report finds these, tested with the same versions:

- A dependency used only through a `static final` constant. The compiler copies the value, but keeps a reference to the
  class. Checked with the compilers of Java 8, 11 and 21.
- Annotations with `CLASS` or `RUNTIME` retention, such as `error_prone_annotations` and `jspecify`.
- Lombok in `provided` scope: Lombok 1.18.40 adds `@lombok.Generated` to the code it creates.

## Used undeclared

Declare each one. The version can change, or the dependency can go away, when the dependency that brings it changes. The
code then breaks without a change of its own. Declare it without a version when a parent or BOM manages it. Otherwise
use the version that the build uses now, from `./mvnw dependency:tree`.

In a Spring Boot application, the modules of the declared starters may stay undeclared: Spring Framework, Spring Boot and
the test libraries of `spring-boot-starter-test`. Ignore them as groups, as in the example below.

## Test only

Move them to `test` scope. In Spring Boot, a module such as `spring-beans` can show up here: a starter brings it in
`compile` scope and only a test names it. Ignore it, since it is not declared.

## Make the build fail

Tested with Spring Boot 3.5.16 and maven-dependency-plugin 3.8.1. `analyze-only` runs in the `verify` phase:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-dependency-plugin</artifactId>
  <executions>
    <execution>
      <id>analyze</id>
      <goals>
        <goal>analyze-only</goal>
      </goals>
      <configuration>
        <failOnWarning>true</failOnWarning>
        <ignoredUnusedDeclaredDependencies>
          <!-- Starters have no classes. Their modules are used. -->
          <dependency>org.springframework.boot:spring-boot-starter-*</dependency>
        </ignoredUnusedDeclaredDependencies>
        <ignoredUsedUndeclaredDependencies>
          <!-- Modules that the starters bring. -->
          <dependency>org.springframework:*</dependency>
          <dependency>org.springframework.boot:*</dependency>
          <dependency>org.junit.jupiter:junit-jupiter-api</dependency>
          <dependency>org.assertj:assertj-core</dependency>
        </ignoredUsedUndeclaredDependencies>
        <ignoredNonTestScopedDependencies>
          <dependency>org.springframework:*</dependency>
        </ignoredNonTestScopedDependencies>
      </configuration>
    </execution>
  </executions>
</plugin>
```

- A pattern is `groupId:artifactId:type:version`. Parts you leave out match everything, and `*` matches any text.
- `failOnWarning` fails on all three lists.
- Write the reason next to each dependency you ignore that is not part of a group.

| Parameter | Since |
|---|---|
| `failOnWarning`, `ignoredUnusedDeclaredDependencies`, `ignoredUsedUndeclaredDependencies`, `usedDependencies` | 3.0.0 |
| `ignoreUnusedRuntime` | 3.2.0 |
| `ignoredNonTestScopedDependencies` | 3.3.0 |
| `ignoreAllNonTestScoped` | 3.4.0 |
| `excludedClasses` | 3.7.0 |
