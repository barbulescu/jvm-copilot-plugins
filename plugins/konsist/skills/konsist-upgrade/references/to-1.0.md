# Konsist 0.18 to 1.0

Written for 1.0.0-beta.1, the candidate for the final API. Read the release notes of the version that you use.
The tests need Java 11.

## Before, on 0.18.1

Remove all deprecation warnings, with two exceptions. These stay in 1.0, although 0.18 says they will be removed:

- The type checks and casts of a type: `isClass`, `asClassDeclaration()`, `hasClassDeclaration { }`
- The list functions for them: `classDeclarations()`, `withClassDeclaration { }`

## Does not compile

| Old | New |
|---|---|
| `resideInPackage`, `resideOutsidePackage`, `resideInPath`, `resideInModule`, `resideInSourceSet` | `residesInPackage`, `residesOutsidePackage`, `residesInPath`, `residesInModule`, `residesInSourceSet` |
| `hasValModifier`, `hasVarModifier`, `withValModifier()`, `withVarModifier()` | `isVal`, `isVar`, `withVal()`, `withVar()` |
| `isGenericType`, `withGenericType()` | `isGeneric`, `withGeneric()` |
| `isAlias` | `isImportAlias` |
| `isExternalType`, `asExternalTypeDeclaration()`, `hasExternalTypeDeclaration { }` | `isExternal`, `asExternalDeclaration()`, `hasExternalDeclaration { }` |
| `parameterTypes`, `hasParameterType { }` of a function type | `parameters`, `hasParameter { }` |
| `localClasses`, `localFunctions`, `variables` of an enum constant | `classes()`, `functions()`, `properties()` |
| `companionObjects` of a list | `companionObjects(includeNested = false)` for the same result |
| `typeArguments?.` | `typeArguments.`, it is never `null` |

`resideIn...` had no deprecation warning, so it breaks in many places at once. Only the name changed.

Own libraries with Konsist rules must be compiled again: code compiled with 0.18 fails with `NoSuchMethodError`.

## Layers

`assertArchitecture` is stricter. Most new failures show files and dependencies that were never checked.

| Failure | What to do |
|---|---|
| "All files are required to reside in a layer" | Declare the missing layers. Only as a first step: `assertArchitecture(allowFilesOutsideLayers = true)`, which keeps the old behavior |
| "Layers overlap" | `com.acme.shop..` contains `com.acme.shop.web..`. For the main class, write `Layer("App", "com.acme.shop")`, without dots at the end |
| "depends on ... layer, but this dependency is not declared" | **Show it to the user.** Add it to `dependsOn(...)` only if it is wanted |
| "Layer X doesn't contain any files" | Correct the package. If it may be empty: `Layer(..., optional = true)` |

Also with `allowFilesOutsideLayers = true`, an import of a package that is in no layer is ignored. So declare them all.

Afterwards, `doesNotDependOn(...)` next to `dependsOn(...)` is not needed any more. Removing it is a change of its own.

## Behaves differently

| Change | What to check |
|---|---|
| **Scopes of the project contain only files under a `src` folder** | Compare the sizes. Scripts and tools outside `src` need `scopeFromDirectory(...)` |
| `scopeFromDirectory(...)` skips `build`, hidden folders and `node_modules` | Rules about generated code |
| `gradlew` marks the root only next to `settings.gradle` or `settings.gradle.kts` | "Project directory not found" in a container, or a larger scope than before |
| The module of a file outside `src` is its folder | Filters with `moduleName` |
| Parents from libraries are found: `withParentClassOf(ComponentActivity::class)` was empty before | **Rules that were empty now work.** New violations are real |
| Checks with a class, such as `hasReturnTypeOf(...)`, compare full names, aliases and type arguments | `List<Int>` is not `List<String>` any more |
| `isGeneric`, `isNullable`, `isFunctionType`, `isMutableType` have other results for some types | Rules that use them |
| `hasTestClasses()` does not count the test of another class | New violations are real |
| `withName("MyClass.kt")` also matches the file name with its extension | Filters on files |

## Then, as separate changes

- `KoRule` and `addFailureReason(...)` for messages that explain the fix.
- `KoJUnitExtension` or `KoKotestExtension` in place of `testName`.
- Nested modules: `scopeFromModule(":feature..")` finds `:feature:payment` and `:feature:auth:data`.
