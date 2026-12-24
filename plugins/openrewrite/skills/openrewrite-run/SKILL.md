---
name: openrewrite-run
description: Run OpenRewrite recipes on Maven and Gradle projects, once without changing the build or permanently with a check in CI, and review what they change. Knows where releases come from - the last public ones on Maven Central from August 2026, newer ones only from the Code Genome Project repository with an account, and a Moderne subscription for the source-available recipe modules - which licenses apply, and which recipe BOM and Gradle plugin versions no longer resolve from Maven Central. Knows the behavior that surprises, each tested with the Maven plugin 6.46.1 and the Gradle plugin 7.39.0 - dryRun writes a patch, the CI property without its prefix, recipes that need code that compiles, and Java recipes that change nothing in Kotlin files on Maven, so a renamed method breaks the Kotlin callers. Use when asked to run a recipe, migrate or clean up code with OpenRewrite, check recipes in CI, or choose a recipe version. To write your own recipes, use openrewrite-recipes.
---

# Run OpenRewrite recipes

**A recipe is a code change that you review like any other.** Run it as a dry run first, read the patch, then apply it,
compile, test and commit it on its own. Read `references/pitfalls.md` before you run one.

## Rules

- **Ask the user before you add OpenRewrite to the build** or download a recipe module with its own license.
- **Pin every version:** the plugin and each recipe module. A command without versions takes whatever its repository
  has today.
- **One recipe, one commit.** A large recipe such as a Spring Boot upgrade is one commit, and its own clean-up another.
- **Dry run first.** Then read the whole patch, not only the summary.
- **Compile and run all tests** after each recipe. A recipe can leave code that does not compile.

## 1. Find the versions and where they come from

| What | Where |
|---|---|
| Build tool | `mvnw` or `pom.xml` for Maven, `gradlew` or `build.gradle(.kts)` for Gradle |
| OpenRewrite already in the build | `rewrite-maven-plugin` in `pom.xml`, `org.openrewrite.rewrite` in the Gradle plugins |
| An account | A Code Genome Project server in `~/.m2/settings.xml`, or `codegenomeUsername` in `~/.gradle/gradle.properties` |

**Since August 2026, OpenRewrite publishes its releases to the Code Genome Project repository,** which needs an
account and a download token. The releases before that stay on Maven Central. What an account can download:

| Modules | License | Last release on Maven Central | Newer releases |
|---|---|---|---|
| `rewrite-core`, `rewrite-java`, `rewrite-maven`, `rewrite-gradle`, `rewrite-kotlin`, `rewrite-templating` | Apache 2.0 | rewrite 8.90.4 | Any account |
| `rewrite-maven-plugin` | Apache 2.0 | 6.46.1 | Any account |
| `org.openrewrite.rewrite` Gradle plugin | Apache 2.0 | 7.39.0, the last that resolves without an account | Any account |
| `rewrite-static-analysis`, `rewrite-migrate-java`, `rewrite-testing-frameworks`, `rewrite-spring` | Moderne Source Available License | 2.41.1, 3.42.1, 3.44.0, 6.37.1 | A Moderne subscription |

Without an account, use the versions of this table. Two newer artifacts are public but do not resolve without one:
`rewrite-recipe-bom` 3.38.0 and the Gradle plugins 7.40.0 and 7.41.0 need `rewrite-bom` 8.91.0, which is only in the
Code Genome Project repository. `rewrite-recipe-bom` 3.37.0 is the last that resolves. With an account, configure the
repository as in `references/builds.md`.

State the result in one line, for example "Maven 3.9 with Java 21, no OpenRewrite in the build, no account: Maven
plugin 6.46.1 with `rewrite-spring` 6.37.1 from Maven Central".

## 2. Choose the recipe

- Find it in the [recipe catalog](https://docs.openrewrite.org/recipes), and check that it exists in the version you
  run: the catalog shows the newest one. `rewrite-spring` 6.37.1, the last on Maven Central, has Spring Boot upgrades up
  to `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0`.
- Read what it includes. A recipe named after a version upgrade also changes code that you may not want changed now.
- Prefer a small recipe over a large one when only part of it is needed.

## 3. Run it without changing the build

Maven, with the plugin and the module pinned:

```bash
./mvnw -B org.openrewrite.maven:rewrite-maven-plugin:6.46.1:dryRun \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-static-analysis:2.41.1 \
  -Drewrite.activeRecipes=org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods
```

Gradle, with the init script of `references/builds.md` that names the module:

```bash
./gradlew rewriteDryRun --init-script init.gradle -Drewrite.activeRecipe=org.openrewrite.staticanalysis.RemoveUnusedPrivateMethods
```

1. Read the patch: `target/rewrite/rewrite.patch` with Maven, `build/reports/rewrite/rewrite.patch` with Gradle.
2. Leave out what must not change: `-Drewrite.exclusions=**/generated/**` with Maven, `exclusion(...)` with Gradle.
3. Apply it with `run` instead of `dryRun`, or `rewriteRun` instead of `rewriteDryRun`.
4. Compile and run all tests. Fix what is left by hand, then commit.

Several recipes at once: separate them with commas. Your own composition of recipes: a `rewrite.yml` in the root of the
project, see the openrewrite-recipes skill.

## 4. Kotlin and other languages

**On Maven, Java recipes did not change Kotlin files.** The Maven plugin parsed them without types: a recipe that
renamed a Java method left the Kotlin callers, and the project no longer compiled. On Gradle, the same recipe renamed
the Kotlin call too. In a project with Kotlin, search the Kotlin files for what the recipe changed, and compile.

## 5. Keep it in the build

To run recipes again and again, or to check in CI that nobody brings back what a recipe removed: add the plugin to the
build as in `references/builds.md`, with its recipes and `failOnDryRunResults`. Then `rewrite:dryRun` or
`rewriteDryRun` in CI fails when a recipe would change something. **The Maven property is `failOnDryRunResults`, without
`rewrite.`:** `-Drewrite.failOnDryRunResults=true` is ignored, and the build passes.

## 6. Verify

1. Compile and run all tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. Search for what the recipe changed in the files it cannot handle: Kotlin, XML, SpEL strings, scripts.
3. Report the recipe, its module and version, the files changed, what you fixed by hand, and what you could not check.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. A recipe applied without a dry run or without a compile and test run afterwards
2. Versions that are not pinned, or a recipe BOM or Gradle plugin that does not resolve without an account
3. A Java recipe in a project with Kotlin, without a check of the Kotlin files
4. `-Drewrite.failOnDryRunResults` in CI: it checks nothing
5. A recipe module with its own license, downloaded without asking

## Sources

- [Running Rewrite on a Maven project without modifying the build](https://docs.openrewrite.org/running-recipes/running-rewrite-on-a-maven-project-without-modifying-the-build),
  [the same for Gradle](https://docs.openrewrite.org/running-recipes/running-rewrite-on-a-gradle-project-without-modifying-the-build)
- [Getting started](https://docs.openrewrite.org/running-recipes/getting-started), with the Code Genome Project repository
- [Licensing](https://docs.openrewrite.org/licensing/openrewrite-licensing), [recipe catalog](https://docs.openrewrite.org/recipes)
- [Maven plugin configuration](https://docs.openrewrite.org/reference/rewrite-maven-plugin),
  [Gradle plugin configuration](https://docs.openrewrite.org/reference/gradle-plugin-configuration)
