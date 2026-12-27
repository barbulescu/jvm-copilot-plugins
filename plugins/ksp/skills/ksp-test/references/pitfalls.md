# Pitfalls of KSP processor tests

Each row was probed on Java 25 with KSP 2.3.16 and Kotlin 2.5.0: with kctfork 0.16.0 (kctfork), with Gradle 9.9.4 and
TestKit (Gradle), with `KotlinSymbolProcessing` of KSP2 called by a test (KSP2 API), or with Maven 3.9.16 and KSP2's
command line (Maven).

| Trap | What happens | What to do | Tested on |
|---|---|---|---|
| kctfork without `inheritClassPath` | `Unresolved reference 'probe'` at the annotation's import, nothing generated, `COMPILATION_ERROR` | `inheritClassPath = true` | kctfork |
| A compile test that creates the provider | It passes without `META-INF/services`; a build then fails with `No providers found in processor classpath.` | A `ServiceLoader` test: it fails without the file | kctfork |
| A compile test of an aggregating output | kctfork runs KSP from scratch: a registry with `aggregating = false` passes. Gradle's second build writes only `listOf("com.acme.shop.Refund")` | A Gradle TestKit test that builds twice | kctfork, Gradle |
| A compile test with only the processor under test | A processor without `validate` and the deferral passes; with a second provider that generates `Money` it fails with `Error type '<ERROR TYPE: Money>' is not resolvable in the current round of processing.` | A test with a provider that generates a type the processor reads | kctfork |
| `kspIncremental` or `kspProcessorOptions` before `configureKsp` | `IllegalStateException: KSP not configured` | Set them after `configureKsp` | kctfork |
| kctfork 0.16.0 alone | The tests run KSP 2.3.14 and compile with Kotlin 2.5.0, whatever the builds use | `symbol-processing-aa-embeddable` with the builds' KSP version | kctfork |
| No `libraries` in KSP2's configuration | KSP finds no annotated class and says nothing: `OK`, no builder, an empty registry. Maven then fails with `Unresolved reference 'OrderBuilder'` | `libraries` from `java.class.path`; `-libraries=${ksp.libraries}` in Maven | KSP2 API, Maven |
| No `jdkHome` in KSP2's configuration | `java.math.BigDecimal` and `java.time.Instant` do not resolve: `validate` defers the class to the end, nothing generated, no message | `jdkHome = File(System.getProperty("java.home"))`; `-jdk-home` | KSP2 API |
