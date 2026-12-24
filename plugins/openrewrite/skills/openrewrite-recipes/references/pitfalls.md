# Mistakes in recipes that surprise

Tested with the module of `examples.md`: `rewrite-recipe-bom` 3.37.0, rewrite 8.89, `rewrite-templating` 1.44.0 and
JUnit 5.13, on Java 25. "Rule" means no test: the row follows from the documentation.

| Mistake | What happens | Instead | Tested on |
|---|---|---|---|
| A `JavaIsoVisitor` that returns another kind of tree, such as a method call for a comparison | The recipe fails with `ClassCastException`: the method call `cannot be cast to class org.openrewrite.java.tree.J$Binary` | `JavaVisitor`, whose methods return `J` | rewrite 8.89 |
| A recipe that changes its own result again | `RewriteTest` fails: `Expected recipe to complete in 1 cycle, but took at least one more cycle` | Check whether the change is already there before you make it | rewrite 8.89 |
| A test source that uses a type the parser does not know | `RewriteTest` fails: `LST contains missing or invalid type information`, and marks each tree without a type | A stub with `dependsOn`, or the library with `classpath`, as in `examples.md` | rewrite 8.89 |
| Only `rewrite-java-17` when the tests run on Java 25 | Each test fails to parse: `NoSuchMethodError` in javac's `DocCommentTable` | A parser module for each JDK that runs the tests: `rewrite-java-21`, `rewrite-java-25` | rewrite 8.89 |
| A Refaster template without `javax.annotation-api` | The generated recipe does not compile: `package javax.annotation does not exist` | `javax.annotation:javax.annotation-api` with scope `provided` | rewrite 8.89 |
| A test with only a `before` source | It passes when the recipe changes nothing, and fails when it does | Write one for each case that must stay | rewrite 8.89 |
| A recipe that matches method or type names as text | It also changes code with the same names from other libraries | `MethodMatcher` and `TypeUtils`, which compare types | Rule |
| State in fields of the recipe or the visitor | The recipe runs on many files, and in more than one cycle: the state leaks from one to the next | Keep state in the `ExecutionContext`, or use `ScanningRecipe` | Rule |
