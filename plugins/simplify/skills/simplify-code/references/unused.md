# Unused code

## Tools for Java

| Tool | Finds | How to run it |
|---|---|---|
| `javac` | Nothing: it has no warning for unused code. Checked with `javac --help-lint` on JDK 21 and 25 | |
| OpenRewrite | Unused local variables, private fields, private methods and imports, and removes them | From the command line, without a change to the build. See below |
| PMD | `UnusedPrivateField`, `UnusedPrivateMethod`, `UnusedLocalVariable`, `UnusedFormalParameter`, `UnusedAssignment` in `category/java/bestpractices.xml`, `UnnecessaryImport` in `category/java/codestyle.xml` | Only with a ruleset in the POM: maven-pmd-plugin has no command-line property for rulesets |
| Error Prone | `UnusedVariable`, `UnusedMethod`, `UnusedNestedClass`, `UnusedAnonymousClass`, `UnusedLabel` | As a compiler plugin, if the build has it. Error Prone 2.32 to 2.42 runs on JDK 17 or newer, 2.43 and later on JDK 21 or newer. The `--release` of the code can be lower |
| IntelliJ IDEA | The inspection "Unused declaration", also for public classes and members, across all modules of the project | In the IDE |

All except IntelliJ IDEA look at one class or one file. **No tool on the command line finds an unused public method.**

```bash
./mvnw -B org.openrewrite.maven:rewrite-maven-plugin:dryRun \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-static-analysis:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

Then read `target/rewrite/rewrite.patch`. Recipes for unused code: `org.openrewrite.staticanalysis.RemoveUnusedLocalVariables`,
`org.openrewrite.staticanalysis.RemoveUnusedPrivateFields`, `org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods` and
`org.openrewrite.java.RemoveUnusedImports`. A removed variable can take a method call with it: check each removed
initializer for side effects.

## Tools for Kotlin

| Tool | Finds |
|---|---|
| Kotlin compiler, language version 1.9 or older | Warnings for unused variables and parameters, and for values that are assigned and never read |
| Kotlin compiler, language version 2.0 or newer | No such warnings. **They are gone with the K2 compiler.** From Kotlin 2.1, `-Wextra` brings back the warnings for unused variables and values never read, and adds one for unused lambda parameters. Unused function parameters and private members get no warning |
| detekt 1.23 | `UnusedPrivateMember`, `UnusedPrivateClass`, `UnusedPrivateProperty`, `UnusedParameter`; `UnusedImports`, which is off by default |
| detekt 2.0 | `UnusedPrivateFunction`, `UnusedPrivateClass`, `UnusedPrivateProperty`, `UnusedParameter`, `UnusedVariable`, `UnusedImport` |
| IntelliJ IDEA | The inspection "Unused symbol", also for public declarations |

The compiler warnings were checked with Kotlin 1.9.25 and 2.2.21. The list of checks behind `-Wextra` is in
<https://kotlinlang.org/docs/whatsnew21.html#extra-compiler-checks>. Turn it on in Gradle with
`compilerOptions { extraWarnings.set(true) }`, in Maven with `<arg>-Wextra</arg>` in kotlin-maven-plugin.

## Called without a reference in the code

A search for callers misses all of these. Check them before you remove anything:

| Code | Called by |
|---|---|
| `public` and `protected` members of a library | Other repositories. Deprecate first, remove in the next major version |
| `@Bean` methods, `@Component` classes, `@EventListener`, `@Scheduled`, handler methods with `@GetMapping` and others | Spring |
| Beans named in SpEL, such as `@PreAuthorize("@access.canRead(#id)")` | Spring, by the bean name in a string |
| Setters and constructors of `@ConfigurationProperties`, fields with `@Value` | Spring Boot, by property names |
| No-argument constructors, setters and fields of JPA entities; fields named in JPQL | Hibernate and other JPA providers |
| Getters, setters, `@JsonCreator` constructors | Jackson and other mappers, by property names |
| `serialVersionUID`, `readObject`, `writeObject`, `readResolve`, `writeReplace` | Java serialization, even when private |
| Classes listed in `META-INF/services/*`, `META-INF/spring/*.imports`, `spring.factories` | `ServiceLoader`, Spring Boot |
| Names in strings: `Class.forName`, `getMethod`, `@MethodSource("name")`, `@EnabledIf("name")` | Reflection, JUnit |
| Getters used in templates | Thymeleaf, FreeMarker, JSP |
| `@JvmStatic`, `@JvmOverloads`, `@JvmName` members; companion objects | Java code |
| `main` methods, servlets in `web.xml`, `Premain-Class` of agents, `native` methods | The JVM, the server, JNI |

Code that only tests call is a candidate too, but ask first: it can be a test fixture or a planned API.

## Order of work

1. Collect candidates with a tool.
2. Search the whole repository for each simple name, also in strings, resources and other modules:
   `grep -rnw 'canRead' .`
3. Remove local and private code first: only its own file can use it. Then package-private, then public.
4. Compile and run the tests after each step. Then look for what became unused: a field that only the removed method read.
5. Remove commented-out code too. The history keeps it.

For a library: mark public code with `@Deprecated(forRemoval = true)` in Java 9 or newer, or `@Deprecated` with
`ReplaceWith` in Kotlin, and remove it in the next major version.
