# Konsist features by version

"Since" is the first minor version that has the feature in its last patch. 1.0 means 1.0.0-beta.1, a pre-release.
`tests/konsist/VerifyFeatures.main.kts` in the repository of this plugin checks both tables against the published artifacts.

## What it needs

| Konsist | Java for the tests |
|---|---|
| 0.17.3 | 8 |
| 0.18.1 | 17 |
| 1.0.0-beta.1 | 11 |

Konsist uses `kotlin-compiler-embeddable`. If a BOM or a plugin raises it, an old Konsist cannot read any file: 0.17.3 with the
compiler 2.4 fails with "Extensions storage is not registered". 0.18.1 and 1.0.0-beta.1 worked with each version from 1.9.25 to
2.4.21.

## Features

| Feature | Since | Before that |
|---|---|---|
| `layer.doesNotDependOn(other)` | 0.16 | A test on the imports |
| `layer.include()` | 0.17 | Not available. Give the layer a rule |
| `dependsOn(other, strict = true)`: the dependency must exist | 0.17 | Not available |
| `isVal`, `isVar`, `withVal()`, `withVar()` | 0.17 | `hasValModifier`, `hasVarModifier`, `withVarModifier()` |
| `sourceDeclaration`, from a type or a parent to its declaration | 0.17 | Compare names |
| `typeArguments` | 0.17 | Compare `text` |
| `isExtension` | 0.17 | `hasReceiverType()` |
| `companionObjects()`, `hasCompanionObject()` | 0.18 | `objects()` and a filter |
| `withName("order", ignoreCase = true)` and the other name functions | 0.18 | Compare `name` yourself |
| `KoRule`, a reason and a fix in the failure message | 1.0 | `additionalMessage = "..."` |
| `addFailureReason("...")` for each declaration | 1.0 | Not available |
| `allowFilesOutsideLayers = true` | 1.0 | Files outside all layers are always ignored |
| `Layer(..., optional = true)` | 1.0 | Not available, an empty layer fails |
| `residesInPackage(...)` | 1.0 | `resideInPackage(...)`, which 1.0 removed |
| `hasContextParameter { }` | 1.0 | Not available |
| `hasExplicitBackingField` | 1.0 | Not available |
| `isImmutableType` | 1.0 | `isMutableType` from 0.17, which knows fewer types |
| `KoJUnitExtension`, `KoKotestExtension`: the right test name | 1.0 | `testName = "..."` |

For code that must work with 0.17 and with 1.0, use `withPackage(...)`, `isVal` and `isVar`.

The release notes of 1.0.0-beta.1 show `KoRule(title, rationale, ...)`. The published class has other parameters: `id`, `title` and
`reason` are required.

## Traps

All of these compile. Tested with 0.17.3, 0.18.1 and 1.0.0-beta.1 if no version is given:

| Code | What really happens |
|---|---|
| `assertTrue { }`, `assertFalse { }` on an empty list | **Passes.** A typo in a package or a name is enough. Use `assertTrue(strict = true) { }` |
| `scopeFromPackage("com.acme.shpo..")` | An empty scope, no error |
| `withPackage("domain")` | Only the package `domain`. Write `..domain..`, or better the full name `com.acme.shop.domain..` |
| A lambda that returns `null`: `{ it.type?.isNullable }` | **Counts as passed,** also with `strict = true`. Write `== true` or `== false` |
| `web.dependsOn(application)` in 0.17 and 0.18 | **Other declared layers are not forbidden.** Add `web.doesNotDependOn(infrastructure)`. 1.0 reports them |
| An import of a package that is in no layer | Ignored. Declare **each** layer, with `include()` if it has no rule |
| A file that is in no layer | Ignored in 0.17 and 0.18. In 1.0 the test fails, unless `allowFilesOutsideLayers = true` is set |
| `val x = com.acme.shop.web.OrderController()` | Not seen as a dependency. Only imports count |
| Java files | Not seen |
| `classes()` | Without interfaces and objects. Use `classesAndInterfacesAndObjects()` |
| `properties()` of a class | Also the ones of its companion object. Use `properties(includeNested = false)` |
| `scopeFromProject()`, `scopeFromPackage()` | With the test code. Use `scopeFromProduction()` |
| `hasTestClasses()` in 0.17 and 0.18 | Can be true because of the test of another class: `PlaceOrderTest` counted for `Order`. 1.0 is exact |
| Gradle test in a module of its own | `UP-TO-DATE`, although the code in another module has changed. See [patterns.md](patterns.md) |
