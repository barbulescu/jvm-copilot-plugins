# Migrate other null annotations to jspecify

Use this when the project already has `@Nullable` or `@NonNull` from JSR-305 (`javax.annotation`), Spring, Jakarta,
JetBrains, SpotBugs or the Checker Framework. Changing the imports is the easy part. Three things go wrong silently:

1. **Arrays and varargs change their meaning** (§3).
2. **Spring before 7 does not see jspecify annotations** and treats optional values as required (§1).
3. **`@NullMarked` promises more than the old package defaults** (§4).

## 1. Check first whether you can migrate

| Situation | What to do |
|---|---|
| **Spring Framework 5 or 6** (Spring Boot 2 or 3) | Spring reads `@Nullable` at runtime to decide whether an injected dependency or a request parameter is optional. It does not see the one from jspecify: the bean then fails to start, or the request gets status 400. Keep `org.springframework.lang.Nullable` on those parameters and fields, and on actuator endpoints, until Spring 7. The rest of the code can migrate |
| Other code that reads the annotation by reflection | `getAnnotations()` does not return jspecify annotations. They are in `getAnnotatedType().getAnnotations()` |
| **Kotlin code calls this Java code** | Mismatches become compile errors from Kotlin 2.1 on (§5). Plan the fixes in the callers |
| Annotation processors that read nullness from class files, such as Dagger | Build with JDK 22 or newer. Older versions of `javac` do not read type-use annotations from class files correctly |
| Lombok | 1.18.38 or newer. If `lombok.config` sets `lombok.addNullAnnotations`, change it to `jspecify` |
| SpotBugs | 4.10.0 or newer, with partial support. NullAway does the main check |

## 2. What becomes what

| Old | New |
|---|---|
| `@Nullable` from `javax.annotation`, `jakarta.annotation`, `org.springframework.lang`, `org.jetbrains.annotations`, `edu.umd.cs.findbugs.annotations`, `org.checkerframework.checker.nullness.qual` | `org.jspecify.annotations.Nullable` |
| `@CheckForNull` | `org.jspecify.annotations.Nullable` |
| `@Nonnull`, `@NonNull`, JetBrains `@NotNull` | Delete, once the package is `@NullMarked` |
| `@ParametersAreNonnullByDefault`, `@NonNullApi`, `@NonNullFields` | One `@NullMarked`, after §4 |

**Do not migrate these.** They look similar, but do something at runtime:

- `lombok.NonNull` creates a null check. Deleting it removes the check.
- `jakarta.validation.constraints.NotNull` and `javax.validation...` are validation rules for input.
- `javax.annotation.PostConstruct`, `@Generated` and `javax.annotation.concurrent.*` share the package, but have nothing to
  do with null.

## 3. Positions that change

jspecify annotations belong to the type, not to the declaration:

| Old | New | If you forget it |
|---|---|---|
| `@Nullable String[] a` | `String @Nullable [] a` | **Compiles.** Now means: the elements can be null, the array cannot |
| `@Nullable String... a` | `String @Nullable ... a` | **Compiles**, with the same wrong meaning |
| `@Nullable Map.Entry<K, V> e` | `Map.@Nullable Entry<K, V> e` | Compile error |
| `@Nullable java.util.List<T> l` | `java.util.@Nullable List<T> l` | Compile error |
| `@Nullable void run()` | `void run()` | Compile error |
| `@Nullable private String s` | `private @Nullable String s` | Nothing, only style |

After a wrong array migration, NullAway no longer reports a missing null check. **So list all arrays before you change any
import.** Afterwards nobody can see which meaning was intended:

```bash
grep -rnE '@(Nullable|CheckForNull|Nonnull|NonNull|NotNull)[[:space:]]+([a-z]+[[:space:]]+)*[A-Za-z_][A-Za-z0-9_.<>?, ]*[[:space:]]*(\[\]|\.\.\.)' --include='*.java' .
```

It does not find an annotation that stands on its own line above the declaration. Look for those separately.

JetBrains annotations are already type-use in current versions, so `@Nullable String[]` can mean either. Read the code to
find out what was intended.

## 4. Package defaults

| Old default | Covers | `@NullMarked` adds |
|---|---|---|
| `@ParametersAreNonnullByDefault` | Parameters | Return types, fields, type arguments |
| `@NonNullApi` | Parameters, return types | Fields, type arguments |
| `@NonNullFields` | Fields | Everything else |

A method that can return `null`, but never said so, is a wrong promise under `@NullMarked`. Find these before you switch:
`return null`, results of `Map.get`, and fields that are set late. NullAway reports most of them.

- `@NullMarked` on a package does not include its subpackages.
- Overriding methods do not inherit `@Nullable`. Repeat it.
- A type parameter that must accept nullable types needs `<T extends @Nullable Object>`.

## 5. Steps

Old and new annotations can exist side by side. NullAway accepts every `@Nullable` in the table above, so migrate one package
at a time, with a commit for each.

1. **Inventory.** List the old annotations per package, the arrays from §3, and the exceptions from §1. Show the result to the
   user before you start.
2. **Set up jspecify and NullAway** as described in §1 of `SKILL.md`. If NullAway already runs with `AnnotatedPackages`, keep
   that option until the last package is done. With `OnlyNullMarked`, it ignores every package without `@NullMarked`.
3. **For each package:**
   1. Fix arrays, varargs, nested types and `void` methods.
   2. Replace the imports.
   3. Replace the package default with `@NullMarked`. Add `@Nullable` where NullAway shows that `null` is possible.
   4. Delete the explicit `@NonNull`.
   5. Compile, run NullAway and the tests, and compile the Kotlin callers. Commit.
4. **Remove the old dependency** when nothing uses it. `jsr305` may still be needed for `javax.annotation.concurrent`.
5. **Prevent a return:** forbid the old imports with the project's lint tool or an architecture test, if it has one.

**Kotlin callers.** With Kotlin 2.5, each of these compiles when the Java code has no annotations, gives at most a warning with
Spring's annotations, and is an error with jspecify:

- using a `@Nullable` result as non-null, or passing a nullable value to a `@NullMarked` method
- overriding `find(id: String)` as `find(id: String?)`, or returning a nullable type where the interface does not
- `Box<String?>` when the Java class declares `Box<T>`

For a published library this is a breaking change. Say so in the release notes.

## 6. OpenRewrite

OpenRewrite does most of the mechanical work. **Ask the user first:** the recipes have their own license (Moderne Source
Available License). Run it without changing the build:

```bash
./mvnw org.openrewrite.maven:rewrite-maven-plugin:run \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-migrate-java:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.jspecify.MigrateToJSpecify
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

It changes the whole module at once, so finish the list from §3 first. Choose the recipe by what the project uses:

| Recipe | Covers |
|---|---|
| `org.openrewrite.java.jspecify.MigrateToJSpecify` | `javax.annotation`, `jakarta.annotation`, JetBrains, Micrometer, Micronaut. **Not Spring** |
| `org.openrewrite.java.jspecify.MigrateFromSpringFrameworkAnnotations` | `org.springframework.lang`. **Only on Spring 7.** On Spring Boot 3.5 a request without an optional parameter changed from 200 to 400 |
| `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0`, from `rewrite-spring` | Includes the Spring recipe. After this upgrade, do not run it again |
| `org.openrewrite.java.jspecify.JSpecifyBestPractices` | `MigrateToJSpecify`, and also adds `@Nullable` to methods that return `null` and to parameters that are compared with `null` |

`JSpecifyBestPractices` describes what the code does, not what was intended: a method that returns `null` by mistake becomes
`@Nullable` as well. Review each one. `org.openrewrite.java.migrate.JavaBestPractices` includes it, so do not run that one by
accident.

No recipe in these modules sets up NullAway. Tested with version 3.42.1, this is left for you:

| Left over | What to do |
|---|---|
| Varargs are not changed: `@Nullable String...`. This also applies to the Spring recipe | Move the annotation, see §3 |
| Arrays with `jakarta.annotation` or JetBrains annotations are not changed | Same. Jakarta's annotation is **not** type-use, so the meaning changes |
| `@NonNullApi` and `@NonNullFields` stay, also with the Spring recipe | Replace them with `@NullMarked` by hand, see §4 |
| SpotBugs' `@Nullable` stays in 3.42.1. Later versions may include it | Check the diff, and replace by hand what is left |
| `@ParametersAreNonnullByDefault` becomes `@NullMarked` without a check of the return types | Run NullAway, see §4 |
| `@Nonnull` becomes an explicit `@NonNull` | Delete it |

## 7. Report

Which packages are done, which old annotations stay and why, wrong promises and real bugs that NullAway found, changes that
callers will notice, and what was not checked.
