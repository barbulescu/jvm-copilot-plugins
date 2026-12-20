---
name: jspecify-annotate
description: Add jspecify null-safety annotations (@NullMarked, @Nullable) to a Java package or module and wire up NullAway-based verification. Also migrates from other null annotations (JSR-305 javax.annotation, Spring @NonNullApi, Jakarta, JetBrains, SpotBugs, Checker Framework). Use when asked to introduce or migrate to jspecify, add null-safety annotations, replace old @Nullable/@Nonnull imports, continue an existing jspecify rollout, or fix NullAway/ErrorProne nullness errors, in any JVM/Maven/Gradle project.
---

# jspecify annotation rollout

Generic playbook for adopting [jspecify](https://jspecify.dev) null-safety annotations in a
Java codebase and verifying them with NullAway. Works package-by-package / module-by-module
so each change stays small and reviewable. This skill is not tied to any specific project —
read the target project's own conventions (CLAUDE.md/CONTRIBUTING.md, build files, existing
code style) before applying the build-tool-specific steps below.

## 0. Orient yourself first

- Check whether the project already has jspecify wired in (search for `org.jspecify`,
  `@NullMarked`, `NullAway` across build files and source).
  - Not wired yet → do the one-time bootstrap (§1).
  - Already wired → skip straight to the per-package workflow (§2).
- Check whether the project uses other null annotations (search for imports of `Nullable`, `Nonnull`,
  `NonNull`, `NotNull`, `CheckForNull`, `ParametersAreNonnullByDefault`, `NonNullApi`). If it does,
  read [references/migrate.md](references/migrate.md) **before** changing anything: arrays change
  their meaning, and Spring before version 7 does not see jspecify annotations at runtime.
- Note the project's own formatting/lint/commit conventions (license header tool, code
  formatter, test naming, commit message style) and follow those instead of improvising.

## 1. One-time bootstrap (only if the project has no jspecify wiring yet)

Add:

1. **The jspecify dependency**, scoped so it doesn't leak to consumers (the annotations are
   compile-time only):
   - Maven: `<scope>provided</scope>` + `<optional>true</optional>`
   - Gradle: `compileOnly`
2. **Static verification** via ErrorProne + NullAway, so violations fail the build instead
   of silently rotting:
   - Maven: either the `am.ik.maven:nullability-maven-plugin` (wraps the ErrorProne +
     NullAway compiler setup and can auto-generate `@NullMarked` `package-info.java` files
     via its `generate-package-info` goal, so you never hand-write them), or configure
     `com.google.errorprone:error_prone_core` + `com.uber.nullaway:nullaway` directly via
     `maven-compiler-plugin` annotation-processor paths and compiler args
     (`-Xplugin:ErrorProne -XepOpt:NullAway:...`).
   - Gradle: the `net.ltgt.errorprone` and `net.ltgt.nullaway` plugins, with
     `nullaway { onlyNullMarked = true }` (or an explicit annotated-packages list) plus the
     ErrorProne/NullAway dependencies.
3. If the module uses the Java Platform Module System, add
   `requires static org.jspecify;` to `module-info.java`.
4. Turn on null-marking for the module. Either:
   - let the tooling auto-generate `@NullMarked` `package-info.java` files (preferred — no
     hand-maintained boilerplate to drift out of sync), or
   - hand-write a single `@NullMarked` at the module root if the toolchain supports
     module-level marking and per-package `package-info.java` files aren't already used for
     javadoc elsewhere.
5. Never keep a hand-written `package-info.java` whose only content is `@NullMarked` once
   tooling can generate it — delete it; two sources of truth for the same fact will drift.

## 2. Per-package/module workflow

1. Pick one package (or a small related cluster) that still has nullness errors.
2. Compile (or run the relevant lint/check task), scoped to that module if the build
   supports partial builds, to see what ErrorProne/NullAway reports.
3. Fix each error at its source using the annotation conventions in §3 — don't suppress
   unless the flagged code is genuinely safe and the checker simply can't prove it.
4. Re-run the check until that package/module is clean.
5. Run the project's own formatter/license-header tooling, if any.
6. Commit — one commit per package/cluster, small and reviewable, message describing which
   package/module was annotated (match the project's existing commit style).
7. Once the whole codebase is clean, run the project's full verification build
   (e.g. `mvn clean verify` / `./gradlew check`) before calling the rollout done.

## 3. Annotation conventions (jspecify semantics — always apply these)

- **Default is non-null.** Inside a `@NullMarked` scope, an unannotated type is implicitly
  `@NonNull`. Don't add `org.jspecify.annotations.NonNull` explicitly inside such a scope —
  it's redundant noise; remove it if you find leftovers from an earlier pass.
- **Only annotate what can actually be null**, with `org.jspecify.annotations.Nullable`, on:
  - parameters that legitimately accept `null`
  - return types that can return `null`
  - fields that can hold `null`
  ```java
  private @Nullable Cache cache;

  public Widget withName(@Nullable String name) { ... }

  public @Nullable Widget findById(String id) { ... }
  ```
- **Local variables** don't need root annotations — nullness is inferred from what's
  assigned to them.
- **Generic type parameters** that must accept a nullable type argument need an explicit
  nullable bound; a plain `<T>` bound rejects `@Nullable` arguments:
  ```java
  // T may itself be substituted with a nullable type
  public class Box<T extends @Nullable Object> {
    T value;             // "parametric nullness": nullable iff the substituted T is
    @Nullable T maybeValue; // always nullable, regardless of what T is
  }
  ```
- **Type-use placement** for nested types / arrays:
  - `Map.@Nullable Entry` — the `Entry` reference can be null
  - `@Nullable String[]` — elements can be null
  - `String @Nullable []` — the array reference can be null
  - `@Nullable String @Nullable []` — both
- **Suppressing the checker**: only when you've verified by hand that the flagged path is
  genuinely safe and the checker just can't see the invariant (an algorithmic guarantee, a
  JDK API whose generics don't propagate nullness, etc.). Always:
  1. Put the suppression (`@SuppressWarnings("NullAway")` or the tool's equivalent) on the
     *smallest* enclosing element — a single statement/local where possible, otherwise the
     method.
  2. Precede it with a short comment explaining *why* it's actually safe. Never suppress
     silently.
  ```java
  // the cache is populated for every key returned by keys() before this loop runs,
  // so get() cannot actually return null here; the checker can't see that invariant.
  @SuppressWarnings("NullAway")
  Widget widget = cache.get(key);
  ```
- **Tests that deliberately pass `null`** to a non-null-annotated API (to assert it throws
  `NullPointerException`/`IllegalArgumentException`) get the suppression on the test method
  itself — don't weaken the production API's signature just to satisfy a defensive test.

## What NOT to do

- Don't hand-write `package-info.java` files purely for null-marking if the tooling can
  generate them.
- Don't add `@NonNull` inside a `@NullMarked` scope.
- Don't suppress the nullness checker without a comment explaining why the flagged code is
  safe.
- Don't change runtime behavior while annotating — this is a types-only pass. If the
  checker reveals a genuine bug (a real path that can NPE), stop and flag it to the user
  rather than silently "fixing" it inside the annotation commit.
- Don't invent project conventions (commit style, formatter, build commands) — read and
  follow what the target project already does.
