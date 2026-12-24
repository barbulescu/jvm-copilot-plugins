---
name: openrewrite-recipes
description: Write and test your own OpenRewrite recipes for a migration or clean-up that no existing recipe does - declarative recipes in YAML that combine existing ones, Refaster templates for one expression or statement, and Java recipes with a visitor and JavaTemplate - with tests in RewriteTest, a recipe module on the last public releases, and a run on the project from its coordinates. Knows the mistakes that surprise, each tested with rewrite 8.89 and RewriteTest on Java 25 - a JavaIsoVisitor that returns another type, a recipe that changes code again in the next cycle, types missing in the test sources, a parser module that does not fit the JDK of the tests, and the javax.annotation dependency that Refaster recipes need. Use when asked to write, test or fix an OpenRewrite recipe, or to automate a change across many files or projects. To run existing recipes, use openrewrite-run.
---

# Write OpenRewrite recipes

**Choose the simplest kind that can do the change, and test it with code from the project.** A test shows the code
before and after, and one that must stay as it is. Read `references/pitfalls.md` before you write a Java recipe.

## Rules

- **Declarative first.** Most migrations combine existing recipes: change a type, a method name, a dependency, a
  property. Write Java only for what they cannot do.
- **Refaster for one expression or statement** that becomes another, with the same types.
- **A Java recipe changes nothing it does not understand:** check the types with a `MethodMatcher` or `TypeUtils`, not
  the names in the source, and return the tree unchanged otherwise.
- **Each test has types.** A test source that uses a library needs it on the parser's classpath, or a stub.
- **A recipe is done in one cycle.** Running it again on its result changes nothing.

## 1. Set up the recipe module

Its own Maven module, or a project of its own when several projects use it. Take the `pom.xml` of
`references/examples.md`: the recipe BOM, `rewrite-java`, a parser module for each JDK that runs the tests
(`rewrite-java-17`, `-21`, `-25`), `rewrite-templating` for Refaster, and `rewrite-test` with JUnit.

Without an account of the Code Genome Project, use `rewrite-recipe-bom` 3.37.0, the last that resolves from Maven
Central, see the openrewrite-run skill. The modules are under the Apache license; the recipe modules that you combine
may have their own.

## 2. Write the recipe

| Change | Kind | Example in `references/examples.md` |
|---|---|---|
| Rename a type, a method or a package, change a dependency or a property, or several such steps together | Declarative, in `src/main/resources/META-INF/rewrite/*.yml` | `com.example.recipes.Cleanup` |
| One expression or statement into another | Refaster template: a class with `@BeforeTemplate` and `@AfterTemplate`; `rewrite-templating` generates the recipe `<Name>Recipe` | `StringIsEmpty` |
| Anything else | Java: a `Recipe` with a visitor, and `JavaTemplate` for the new code | `SizeZeroToIsEmpty` |

For a Java recipe:

- `JavaIsoVisitor` when each method returns the same kind of tree it got; `JavaVisitor` when a tree becomes another
  kind, such as a comparison that becomes a method call.
- Call `super.visit...` first, then work on its result.
- Limit the files with `Preconditions.check(new UsesMethod<>(...), visitor)` or `UsesType`, so the visitor runs only
  where it can change something.
- Keep no state in the recipe or the visitor's fields between files. For changes that need to see all files first,
  extend `ScanningRecipe`.

## 3. Test it

One test class that implements `RewriteTest`, as in `references/examples.md`:

1. Each case: `rewriteRun(spec -> spec.recipe(...), java(before, after))`.
2. A case with only `before`: the recipe must change nothing there.
3. For a declarative recipe: `spec.recipeFromResources("com.example.recipes.Cleanup")`.
4. Types from a library: `spec.parser(JavaParser.fromJavaVersion().classpath("library"))`, or a stub with `dependsOn`.

`RewriteTest` also checks that each source has all its types, and that a second cycle changes nothing.

## 4. Run it on a project

Install or publish the module, then run it with its coordinates as in the openrewrite-run skill:

```bash
./mvnw -B org.openrewrite.maven:rewrite-maven-plugin:6.46.1:dryRun \
  -Drewrite.recipeArtifactCoordinates=com.example:recipes:1.0 \
  -Drewrite.activeRecipes=com.example.recipes.Cleanup
```

A declarative recipe for one project only can also live in `rewrite.yml` in the root of that project, without a module.

## 5. Verify

1. Run the recipe module's tests with `./mvnw verify`.
2. Run the recipe as a dry run on a real project, read the patch, then compile and test that project.
3. Report the recipe, its tests, the project it ran on, and what it did not change.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. A recipe that matches names instead of types
2. Tests without a case that must stay unchanged, or with sources that lack types
3. A Java recipe for a change that existing recipes or a Refaster template can do
4. State in fields of the recipe or the visitor

## Sources

- [Authoring recipes](https://docs.openrewrite.org/authoring-recipes/recipe-development-environment),
  [writing a Java refactoring recipe](https://docs.openrewrite.org/authoring-recipes/writing-a-java-refactoring-recipe)
- [Refaster templates](https://docs.openrewrite.org/authoring-recipes/refaster-recipes),
  [declarative recipes](https://docs.openrewrite.org/reference/yaml-format-reference)
- [Recipe testing](https://docs.openrewrite.org/authoring-recipes/recipe-testing)
