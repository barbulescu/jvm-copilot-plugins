# Pitfalls of the upgrade to KSP 2.3

Each row was probed on Java 25 with Gradle 9.9.4 and KSP 2.3.16, with Kotlin 2.5.0 unless the last cell names another
Kotlin version.

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| `ksp.useKSP2=false` | The build stops: `KSP1 is no longer available. Please use KSP2 instead and do not explicitly set ksp.useKsp2 to false via the DSL or the Gradle property.` | Remove the property | Kotlin 2.5.0 |
| A Kotlin Gradle plugin below 2.2.10 | `The minimum supported Kotlin Gradle Plugin version is 2.2.10 (found 2.2.0).`; with 2.2.10 KSP runs | Kotlin 2.2.10 or later | Kotlin 2.2.0, Kotlin 2.2.10 |
| Moshi 1.15.2 or Dagger 2.61 in `kapt` on Kotlin 2.5 | Moshi: `IllegalStateException: Could not parse metadata!`; Dagger: `IllegalArgumentException: Provided Metadata instance has version 2.5.0, while maximum supported version is 2.4.0.` Dagger's kapt works on Kotlin 2.4.21; both work in `ksp` on 2.5.0 | Move them to KSP before Kotlin 2.5 | Kotlin 2.4.21, Kotlin 2.5.0 |
| One processor in `kapt` and in `ksp` | `error: duplicate class: com.acme.shop.DaggerShopComponent` | Only `ksp` | Kotlin 2.4.21 |
| A Java annotation processor in `ksp(...)` | `spring-boot-configuration-processor`: `e: [ksp] No providers found in processor classpath.` In `kapt` it writes `META-INF/spring-configuration-metadata.json` | Keep it in `kapt` | Kotlin 2.5.0 |
| `ksp(...)` in Kotlin Multiplatform | `The 'ksp' configuration is deprecated in Kotlin Multiplatform projects. Please use target-specific configurations like 'kspJvm' instead.`, and the build stops | `kspJvm(...)`: the output goes to `build/generated/ksp/jvm/jvmMain` | Kotlin 2.5.0 |
| A processor that reads enum entries in annotation arguments as `KSType` | KSP2 gives a `KSClassDeclaration` | Handle `KSClassDeclaration` | Kotlin 2.5.0 |
| A processor that expects type aliases expanded | KSP2 keeps the alias: `resolve().declaration` is a `KSTypeAlias` | `findActualType()` | Kotlin 2.5.0 |
| A processor that lists the functions of a data class | KSP2 returns `component1` to `component3` and `copy` for a data class of the sources too | Filter them | Kotlin 2.5.0 |
| A processor that reads the super types of an enum class | KSP2 returns `kotlin.Enum`, not `kotlin.Any` | Skip `kotlin.Enum` | Kotlin 2.5.0 |
| A processor that reads the bounds of a type parameter | An unbounded `T` has the bound `Any?` in KSP2, no bound in KSP1 | Treat `Any?` as no bound | Kotlin 2.5.0 |
