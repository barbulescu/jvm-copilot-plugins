# Pitfalls of KSP processors

Each row was probed on Java 25 with KSP 2.3.16, Kotlin 2.5.0 and Gradle 9.9.4 (Gradle), with Maven 3.9.16 and KSP2's
command line (Maven), or with kctfork 0.16.0 (kctfork), unless the last cell names KSP versions. The tests of these
traps are in ksp-test.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `getSymbolsWithAnnotation` with the simple name | `"Dto"` finds no symbol, `"com.acme.probe.Dto"` finds one; no warning | `Dto::class.qualifiedName!!` | Gradle |
| A type that another processor generates, read without `validate` | In the first round `isError` is true, and `toTypeName()` throws `IllegalArgumentException: Error type '<ERROR TYPE: OrderDto>' is not resolvable in the current round of processing.` | Return the symbols that are not valid: in the second round the type is `com.acme.shop.OrderDto` | Gradle |
| A symbol that stays deferred until the end | KSP2 drops it without a message, though the documentation says it logs an error: `kspKotlin` passes, and only the compiler fails, at the user's code | `logger.error` for what cannot appear later, such as a type that is not generated | Gradle |
| A file with a fixed name written in every round | `kotlin.io.FileAlreadyExistsException: .../Registry.kt` as soon as another processor generated a file and a second round runs | Collect over the rounds, write once in `finish()` | Gradle |
| A `KSClassDeclaration` of an earlier round, used in `finish()` | After a round that generated files: `KaInvalidLifetimeOwnerAccessException: ... PSI has changed since creation`. kctfork shows it only without its incremental mode | Keep names and `KSFile`s | Gradle, kctfork |
| A list of all annotated classes written with `aggregating = false` | After adding `Gamma.kt`, the incremental build writes `listOf("Gamma")`: the classes of the unchanged files are gone | `aggregating = true` | Gradle |
| An output without originating files | After a change of another file, KSP deletes `OrderDto.kt` and does not write it again | `addOriginatingKSFile(type.containingFile!!)`, or `Dependencies(false, file)` with `createNewFile` | Gradle |
| Types written from `declaration.qualifiedName` | `List<String?>?` becomes `kotlin.collections.List` and `String?` becomes `kotlin.String` | `toTypeName()`: `kotlin.collections.List<kotlin.String?>?` | Gradle |
| A property whose type is a type alias | `resolve().declaration` is a `KSTypeAlias`, `com.acme.shop.Money`, not a `KSClassDeclaration` | `findActualType()`; `toTypeName()` keeps `Money` | Gradle |
| A `KClass` argument read with `getAnnotationsByType` | `handler` throws `KSTypeNotPresentException: java.lang.ClassNotFoundException: com.acme.shop.OrderHandler`; strings and enums work | `annotation.arguments`, where the value is a `KSType` | Gradle |
| An enum entry as an argument | The value is a `KSClassDeclaration`, `Kind.POST`, not a `KSType` as in KSP1 | Compare its `simpleName` | Gradle |
| An argument that the user left out | `arguments` holds it with its default value, `path=/`; `defaultArguments` lists `kind, path` | Do not take a value in `arguments` as written by the user | Gradle |
| A Java class with the annotation | KSP processes it, with `origin=JAVA` and `primaryConstructor` `null` | `logger.error` for it, or read `getConstructors()` | Gradle |
| A class with the annotation in a library | `getSymbolsWithAnnotation` returns only the module's `Order`; `getDeclarationsFromPackage("com.acme.lib")` finds `Customer` | Run the processor in the library's build, or read its packages | Gradle |
| State in an `object` or a companion | KSP 2.3.16 keeps the processor's class loader for the whole build: the second module sees `[Alpha, Beta]`. With `ksp.classloader.cache.processors=false`, and on KSP 2.3.15, it sees `[Beta]` | State in the processor instance | KSP 2.3.15, KSP 2.3.16 |
| An exception in the processor | `e: [ksp] java.lang.IllegalStateException: Cannot handle Order`, without file and line | `logger.error(message, symbol)`: `e: [ksp] .../Order.kt:5: @Probe needs a data class`; then `onError()` runs instead of `finish()` | Gradle |
| `allWarningsAsErrors = true` in `ksp { }` | A `logger.warn` fails `kspKotlin` | Warn only about what may fail the build | Gradle |
| No `META-INF/services` file, or a wrong name in it | `e: [ksp] No providers found in processor classpath.` when it is the only processor; next to another processor it is skipped without a message | The file, and a test with `ServiceLoader`, see ksp-test | Gradle |
| A processor built on the API of KSP 2.3.14 or later | `apiFeatures` and `validate(apiFeatures = ...)` fail a build with KSP 2.3.12 or 2.3.13: `NoSuchMethodError: 'boolean com.google.devtools.ksp.UtilsKt.validate$default(...)'`. KSP 2.3.14 runs it | Name the lowest KSP version of the processor | KSP 2.3.12, KSP 2.3.13, KSP 2.3.14 |
| `validate()` without arguments | Deprecated since KSP 2.3.12, which asked for `enableNewFeatures`; KSP 2.3.14 replaced that with `apiFeatures`. KSP 2.3.11 has no deprecation | `override val apiFeatures = buildApiFeatures { }` and `validate(apiFeatures = apiFeatures)` | KSP 2.3.11, KSP 2.3.12, KSP 2.3.14 |
| Test sources and only `ksp(...)` | Not processed: `Unresolved reference 'FixtureDto'` in `compileTestKotlin` | `kspTest(...)` | Gradle |
| Maven: a source deleted without `clean` | `OrderBuilder.kt` stays in `target/generated-sources/ksp` and is compiled, against the `Order.class` that stays in `target/classes` | The `maven-clean-plugin` execution before KSP | Maven |
| Maven: `com.dyescape:kotlin-maven-symbol-processing` 1.6 | It runs KSP1 1.9.0-1.0.11 and fails with Kotlin 2.5.0: `NoSuchMethodError: 'void org.jetbrains.kotlin.cli.common.CLICompiler.parseArguments(...)'` | KSP2's command line with `exec:exec` | Maven |
