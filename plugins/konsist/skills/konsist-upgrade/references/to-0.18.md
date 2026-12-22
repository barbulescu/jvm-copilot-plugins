# Konsist up to 0.18

## Before

- **0.18 needs Java 17 for the tests and Kotlin 2.0.** 0.17.3 needs only Java 8 and Kotlin 1.8.
- From 0.16 or older, go to 0.17.3 first. It still has many old names, marked as deprecated, so the compiler shows what to do.
  0.18 removes the first part of them, and 1.0 the rest.

## Does not compile

| Old | New | Removed in |
|---|---|---|
| `Layer(definedBy = ...)` | `Layer(rootPackage = ...)` | 0.17 |
| `parent.hasModifier(...)`: a parent is now the use of a type | `parent.sourceDeclaration...hasModifier(...)` | 0.17 |
| `withNullableType()`, `withoutNullableType()` | `withNullable()`, `withoutNullable()` | 0.18 |
| `KoNullableProvider`, `KoTopLevelProvider`, `KoReadOnlyProvider`, `KoWildcardProvider` | `KoIsNullableProvider`, `KoIsTopLevelProvider`, `KoIsReadOnlyProvider`, `KoIsWildcardProvider` | 0.18 |
| `KoInitializerProvider`, `KoConstructorDefinedProvider`, `KoGenericTypeProvider` | `KoIsInitializedProvider`, `KoIsConstructorDefinedProvider`, `KoIsGenericProvider` | 0.18 |

Only code with the provider **types**, such as your own extension functions, needs the last two rows.

Do these now, although 0.18 still accepts the old names. 1.0 removes them:

- `hasValModifier`, `hasVarModifier`, `withVarModifier()` → `isVal`, `isVar`, `withVar()`
- `isGenericType` → `isGeneric`, and `isAlias` → `isImportAlias`
- `resideInPackage(...)` in filters → `withPackage(...)`

## Behaves differently

| Change | Version | What to check |
|---|---|---|
| **`dependsOn(...)` does not report other declared layers any more** | 0.17, until 1.0 | Nothing fails. Add `doesNotDependOn(...)` for each forbidden layer |
| `dependsOn(...)` means "must depend on" | Only 0.17.0 | Use 0.17.3 |
| Names from `import a.b.*` and the default imports of Kotlin are found | 0.18.0 | `hasParentOf(...)`, `hasAnnotationOf(...)` find more. New violations are real |
| An annotation with an import alias has its real full name | 0.18.0 | Rules that compare `fullyQualifiedName` |
| `hasParentOf(...)` fails with "Kotlin type has incorrect fullyQualified name" | Only 0.18.0 | Use 0.18.1 |
| Hidden folders, such as `.claude/worktrees`, and `node_modules` are not read | 0.18.1 | Smaller scopes, as intended |
| Packages with the name `build` or `target` inside `src` are read | 0.18.1 | **Before, they were never checked.** New violations are real |
