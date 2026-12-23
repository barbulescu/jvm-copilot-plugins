---
name: simplify-dependencies
description: Find and remove unused, undeclared and misplaced dependencies in Maven projects with maven-dependency-plugin, and simplify the POM (versions that a parent or BOM already manages, duplicate declarations, unused properties, exclusions that exclude nothing). Knows which plugin version reads which Java class files, and which reported dependencies the application still needs when it runs (Spring Boot starters, JDBC drivers, logging backends, classes named in configuration files). Use when asked to clean up or slim down a pom.xml, to find unused or undeclared Maven dependencies, to explain the output of dependency:analyze, or to make the build fail on new unused dependencies. For unused code and simpler code, use simplify-code.
---

# Simplify Maven dependencies

`dependency:analyze` reads the compiled classes and nothing else. **A dependency that it calls unused can still be needed
when the application runs.** The build stays green, and the application fails at the start or at the first request that
needs it.

## Rules

- Remove one dependency per change. After each one, build, run all tests and start the application.
- Classify each reported dependency with the tables in `references/analyze.md` before you change anything.
- Keep every version as it is. A version change is an upgrade and gets its own commit.
- In a multi-module build, change the module that declares the dependency. A module also gets the dependencies of the
  modules it depends on.

## 1. Find the setup

| What | Where |
|---|---|
| Maven version | `.mvn/wrapper/maven-wrapper.properties`, else `mvn -v` |
| Java version of the classes | `maven.compiler.release`, `<release>`, or `java.version` with the Spring Boot parent |
| Version of maven-dependency-plugin | The line `--- dependency:<version>:analyze-only` in the output of the first run. The Spring Boot parent sets it |
| Modules | `<modules>` in the root POM, and in the POMs it lists |

Check in the version table of `references/analyze.md` that the plugin reads the project's class files. An older plugin
stops the build with `Unsupported class file major version` or `Byte code of '...' is corrupt`.

## 2. Run the analysis

Name the plugin version on the command line. Then the POM stays as it is, and the version reads Java up to 27:

```bash
./mvnw -B test-compile org.apache.maven.plugins:maven-dependency-plugin:3.11.0:analyze-only
```

Version 3.11.0 needs Maven 3.6.3 or newer. With an older Maven, use 3.6.1, which reads Java up to 21.

| The report lists | Meaning | Usual decision |
|---|---|---|
| `Used undeclared dependencies found` | The code uses classes from a dependency that only comes through another one | Declare it |
| `Unused declared dependencies found` | No class file uses it | Classify it, then remove it or keep it |
| `Non-test scoped test only dependencies found` | Only test classes use it. Reported from 3.2.0 | Move it to `test` scope |

## 3. Decide for each dependency

Read `references/analyze.md`. In short:

| Finding | Decision |
|---|---|
| Unused, and nothing loads it by name | Remove it |
| Unused, but loaded when the application runs: starter, JDBC driver, logging backend, class named in a configuration file | Keep it. Move it to `runtime` scope if no code uses it. Ignore it in the analysis, with a comment |
| Used undeclared | Declare it. In a Spring Boot application, the modules of declared starters may stay undeclared |
| Test only | Move it to `test` scope |

Before you remove a dependency, search the whole module for its package and artifact name, also outside the Java and Kotlin
code:

```bash
grep -rnF 'org.h2' src --include='*.xml' --include='*.yml' --include='*.yaml' --include='*.properties' \
  --include='*.json' --include='*.imports' --include='*.factories' --include='*.conf'
ls src/main/resources/META-INF/services 2>/dev/null
```

## 4. Prove it

1. `./mvnw -B verify` for the whole build, not only the changed module.
2. Start the application. In Spring Boot, a `@SpringBootTest` that loads the context is enough for most starters. A JDBC
   driver needs a real connection.
3. Run the analysis again. Each removal can make other dependencies unused or undeclared.

## 5. Keep it simple

Make the build fail on new findings: bind `analyze-only` with `failOnWarning`, and list each dependency you keep on
purpose with a reason. See "Make the build fail" in `references/analyze.md`.

## 6. Simplify the POM

Read `references/pom.md`: versions that a parent or BOM already manages, duplicate declarations, unused properties and
exclusions that no longer exclude anything.

## Report

For each module: what you removed, moved to another scope, declared or ignored, with the reason for each dependency you
kept. Then the commands you ran and their results. If you could not start the application, say so.
