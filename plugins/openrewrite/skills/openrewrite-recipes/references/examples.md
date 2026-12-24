# A recipe module

One module with the three kinds of recipe and their tests. It builds with Maven on Java 17 or newer, from Maven Central
only, and its tests ran on Java 25.

## The module

```xml
<!-- openrewrite: recipe pom -->
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.example</groupId>
  <artifactId>recipes</artifactId>
  <version>1.0</version>

  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>

  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.openrewrite.recipe</groupId>
        <artifactId>rewrite-recipe-bom</artifactId>
        <version>3.37.0</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
      <dependency>
        <groupId>org.junit</groupId>
        <artifactId>junit-bom</artifactId>
        <version>5.13.4</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>

  <dependencies>
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-java</artifactId>
    </dependency>
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-templating</artifactId>
    </dependency>
    <!-- The annotations of Refaster templates -->
    <dependency>
      <groupId>com.google.errorprone</groupId>
      <artifactId>error_prone_core</artifactId>
      <version>2.54.0</version>
      <scope>provided</scope>
      <exclusions>
        <exclusion>
          <groupId>*</groupId>
          <artifactId>*</artifactId>
        </exclusion>
      </exclusions>
    </dependency>
    <!-- The recipes that rewrite-templating generates use javax.annotation.Generated -->
    <dependency>
      <groupId>javax.annotation</groupId>
      <artifactId>javax.annotation-api</artifactId>
      <version>1.3.2</version>
      <scope>provided</scope>
    </dependency>
    <!-- A parser for each JDK that runs the tests or the recipes -->
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-java-17</artifactId>
      <scope>runtime</scope>
    </dependency>
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-java-21</artifactId>
      <scope>runtime</scope>
    </dependency>
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-java-25</artifactId>
      <scope>runtime</scope>
    </dependency>
    <dependency>
      <groupId>org.openrewrite</groupId>
      <artifactId>rewrite-test</artifactId>
      <scope>test</scope>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.14.1</version>
        <configuration>
          <annotationProcessorPaths>
            <path>
              <groupId>org.openrewrite</groupId>
              <artifactId>rewrite-templating</artifactId>
              <version>1.44.0</version>
            </path>
          </annotationProcessorPaths>
        </configuration>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.4</version>
      </plugin>
    </plugins>
  </build>
</project>
```

`rewrite-templating` 1.44.0 is the version that `rewrite-recipe-bom` 3.37.0 names; the annotation processor path needs it
spelled out.

## A Java recipe

`src/main/java/com/example/recipes/SizeZeroToIsEmpty.java`. The comparison becomes a method call, another kind of tree,
so the visitor is a `JavaVisitor`:

```java
// openrewrite: recipe
package com.example.recipes;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.J;

public class SizeZeroToIsEmpty extends Recipe {
    private static final MethodMatcher SIZE = new MethodMatcher("java.util.Collection size()", true);

    @Override
    public String getDisplayName() {
        return "Use `isEmpty()` instead of `size() == 0`";
    }

    @Override
    public String getDescription() {
        return "Replaces `collection.size() == 0` with `collection.isEmpty()`.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesMethod<>(SIZE), new JavaVisitor<>() {
            private final JavaTemplate isEmpty = JavaTemplate.builder("#{any(java.util.Collection)}.isEmpty()").build();

            @Override
            public J visitBinary(J.Binary binary, ExecutionContext ctx) {
                J visited = super.visitBinary(binary, ctx);
                if (visited instanceof J.Binary b
                        && b.getOperator() == J.Binary.Type.Equal
                        && b.getLeft() instanceof J.MethodInvocation size && SIZE.matches(size)
                        && b.getRight() instanceof J.Literal zero && Integer.valueOf(0).equals(zero.getValue())) {
                    return isEmpty.apply(updateCursor(b), b.getCoordinates().replace(), size.getSelect());
                }
                return visited;
            }
        });
    }
}
```

## A Refaster template

`src/main/java/com/example/recipes/StringIsEmpty.java`. The build generates the recipe `StringIsEmptyRecipe`:

```java
// openrewrite: recipe
package com.example.recipes;

import com.google.errorprone.refaster.annotation.AfterTemplate;
import com.google.errorprone.refaster.annotation.BeforeTemplate;
import org.openrewrite.java.template.RecipeDescriptor;

@RecipeDescriptor(name = "Use `String.isEmpty()`", description = "Replaces `s.length() == 0` with `s.isEmpty()`.")
public class StringIsEmpty {
    @BeforeTemplate
    boolean before(String s) {
        return s.length() == 0;
    }

    @AfterTemplate
    boolean after(String s) {
        return s.isEmpty();
    }
}
```

## A declarative recipe

`src/main/resources/META-INF/rewrite/cleanup.yml`. It combines both recipes with one of OpenRewrite:

```yaml
# openrewrite: declarative
---
type: specs.openrewrite.org/v1beta/recipe
name: com.example.recipes.Cleanup
displayName: Clean up checks for emptiness
description: Uses `isEmpty()` for collections and strings, and removes unused imports.
recipeList:
  - com.example.recipes.SizeZeroToIsEmpty
  - com.example.recipes.StringIsEmptyRecipe
  - org.openrewrite.java.RemoveUnusedImports
```

## The tests

`src/test/java/com/example/recipes/RecipesTest.java`:

```java
// openrewrite: test
package com.example.recipes;

import static org.openrewrite.java.Assertions.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RewriteTest;

class RecipesTest implements RewriteTest {
    @Test
    void sizeZeroBecomesIsEmpty() {
        rewriteRun(spec -> spec.recipe(new SizeZeroToIsEmpty()),
            java("""
                import java.util.List;
                class A {
                    boolean none(List<String> names) {
                        return names.size() == 0;
                    }
                }
                """, """
                import java.util.List;
                class A {
                    boolean none(List<String> names) {
                        return names.isEmpty();
                    }
                }
                """));
    }

    @Test
    void otherSizesStay() {
        rewriteRun(spec -> spec.recipe(new SizeZeroToIsEmpty()),
            java("""
                import java.util.List;
                class A {
                    boolean one(List<String> names) {
                        return names.size() == 1;
                    }
                }
                """));
    }

    @Test
    void lengthZeroBecomesIsEmpty() {
        rewriteRun(spec -> spec.recipe(new StringIsEmptyRecipe()),
            java("""
                class A {
                    boolean blank(String s) {
                        return s.length() == 0;
                    }
                }
                """, """
                class A {
                    boolean blank(String s) {
                        return s.isEmpty();
                    }
                }
                """));
    }

    @Test
    void cleanupDoesAll() {
        rewriteRun(spec -> spec.recipeFromResources("com.example.recipes.Cleanup"),
            java("""
                import java.util.List;
                import java.util.Map;
                class A {
                    boolean none(List<String> names, String s) {
                        return names.size() == 0 && s.length() == 0;
                    }
                }
                """, """
                import java.util.List;
                class A {
                    boolean none(List<String> names, String s) {
                        return names.isEmpty() && s.isEmpty();
                    }
                }
                """));
    }

    @Test
    void typesFromAStub() {
        rewriteRun(spec -> spec.recipe(new SizeZeroToIsEmpty())
                .parser(JavaParser.fromJavaVersion().dependsOn("""
                    package com.example.orders;
                    public interface Orders {
                        java.util.List<String> all();
                    }
                    """)),
            java("""
                import com.example.orders.Orders;
                class A {
                    boolean none(Orders orders) {
                        return orders.all().size() == 0;
                    }
                }
                """, """
                import com.example.orders.Orders;
                class A {
                    boolean none(Orders orders) {
                        return orders.all().isEmpty();
                    }
                }
                """));
    }

    @Test
    void typesFromALibrary() {
        rewriteRun(spec -> spec.recipe(new SizeZeroToIsEmpty())
                .parser(JavaParser.fromJavaVersion().classpath("jspecify")),
            java("""
                import java.util.List;
                import org.jspecify.annotations.Nullable;
                class A {
                    boolean none(List<@Nullable String> names) {
                        return names.size() == 0;
                    }
                }
                """, """
                import java.util.List;
                import org.jspecify.annotations.Nullable;
                class A {
                    boolean none(List<@Nullable String> names) {
                        return names.isEmpty();
                    }
                }
                """));
    }
}
```

`classpath("jspecify")` takes the jar from the test's own classpath: here it comes with `rewrite-templating`. For a
library that the module does not use, add it with scope `test`.
