# A Gradle build for Gradle 8.14 and 9

## A complete build

Two Java projects with shared build logic in a convention plugin. The test of this skill builds it with Gradle 8.14 and
9.9, with `--warning-mode=fail` and the configuration cache, and runs it twice.

```kotlin
// file: settings.gradle.kts
pluginManagement {
    includeBuild("build-logic")
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "orders"
include("orders-core", "orders-api")
```

```toml
# file: gradle/libs.versions.toml
[versions]
junit = "6.1.3"

[libraries]
junit-bom = { module = "org.junit:junit-bom", version.ref = "junit" }
commons-lang3 = { module = "org.apache.commons:commons-lang3", version = "3.22.0" }
```

```properties
# file: gradle.properties
org.gradle.caching=true
org.gradle.parallel=true
org.gradle.configuration-cache=true
org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=512m -XX:+HeapDumpOnOutOfMemoryError -Dfile.encoding=UTF-8
```

```kotlin
// file: build-logic/settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        gradlePluginPortal()
    }
}

rootProject.name = "build-logic"
```

```kotlin
// file: build-logic/build.gradle.kts
plugins {
    `kotlin-dsl`
}
```

```kotlin
// file: build-logic/src/main/kotlin/java-conventions.gradle.kts
plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

val libs = the<VersionCatalogsExtension>().named("libs")

dependencies {
    testImplementation(platform(libs.findLibrary("junit-bom").get()))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
```

```kotlin
// file: orders-core/build.gradle.kts
plugins {
    id("java-conventions")
}

dependencies {
    implementation(libs.commons.lang3)
}
```

```kotlin
// file: orders-api/build.gradle.kts
plugins {
    id("java-conventions")
}

dependencies {
    implementation(project(":orders-core"))
}
```

- The convention plugin `java-conventions` is the file name without `.gradle.kts`. Add one plugin per kind of project, for
  example `spring-boot-conventions`, which applies `java-conventions` and the Spring Boot plugin.
- Precompiled script plugins get no `libs` accessor, so the convention plugin looks the catalog up by name.
- The foojay plugin lets Gradle download a JDK for the toolchain when none is installed. Since Gradle 8.0, downloading
  without such a plugin is an error.
- The root project has no `build.gradle.kts` and no source files.

## Instead of the old form

| Instead of | Write | Why |
|---|---|---|
| `allprojects { }`, `subprojects { }` | Convention plugins in `build-logic` | Each project says what it applies; Gradle's best practices recommend it |
| `buildSrc` | An included build, `build-logic` | The same mechanism as other plugins; recommended by Gradle's best practices |
| `apply plugin:` and `buildscript { dependencies { classpath } }` | `plugins { id("...") version "..." }` | The plugin is applied before the script compiles, so the Kotlin DSL has accessors for it |
| Versions in build files, `ext` or `extra` properties | `gradle/libs.versions.toml` | One place for versions. Stable since Gradle 7.4 |
| `repositories { }` in each project | `dependencyResolutionManagement` in settings, with `FAIL_ON_PROJECT_REPOS` | One place for repositories; a project that declares its own fails the build |
| `sourceCompatibility`, `targetCompatibility` | `java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }` | Compiles and tests with that JDK, whatever JDK runs Gradle |
| `tasks.create(...)`, `task x { }` | `tasks.register(...)` | `create` configures the task in every build, even when it does not run. The Kotlin DSL marks it as deprecated |
| `val x by tasks.registering`, `val x: String by project` | `tasks.register("x")`, `providers.gradleProperty("x")` | The delegates are deprecated since 9.6 and removed in Gradle 10 |
| `findProperty("x")`, `property("x")` or `extra` of a parent project | `providers.gradleProperty("x")`, or a value in the convention plugin | Looking up properties in parent projects is deprecated since 9.6 and fails in Gradle 10 |
| `project.version` or other `project` access in `doLast` | Read the value at configuration time into a `val`, or use a task input | The configuration cache does not allow `Task.project` at execution time |
| `buildDir` | `layout.buildDirectory` | `buildDir` is deprecated; the Kotlin DSL warns |
| `archivesBaseName = "x"` | `base { archivesName = "x" }` | Removed in Gradle 9 |
| `exec { }` in a build script | `providers.exec { }` at configuration time, or an `Exec` task | `Project.exec` is removed in Gradle 9 |
| `.set(value)` on a lazy property in the Kotlin DSL | `= value` | Simpler. Works by default since Gradle 8.2 |

## gradle.properties

| Property | Effect |
|---|---|
| `org.gradle.caching=true` | Reuses task outputs from earlier builds, also across branches |
| `org.gradle.parallel=true` | Builds independent projects at the same time |
| `org.gradle.configuration-cache=true` | Skips the configuration phase when nothing changed. Stable since 8.1, on by default in Gradle 10 |
| `org.gradle.jvmargs=...` | **Replaces all default JVM arguments of the daemon.** Repeat `-XX:MaxMetaspaceSize` and `-XX:+HeapDumpOnOutOfMemoryError`; see `pitfalls.md` |

Put these flags in the project's `gradle.properties`, not in CI scripts, so that every build uses them.

## Versions from BOMs

| Write | Result when a library needs a newer version than the BOM |
|---|---|
| `implementation(platform("...:bom:1.0"))` | The newer version wins. Gradle takes the highest version |
| `implementation(enforcedPlatform("...:bom:1.0"))` | The BOM wins, **even over versions you declared yourself** |
| The plugin `io.spring.dependency-management` with `mavenBom` | The BOM wins over versions that come with other libraries, as in Maven. Versions you declare yourself stay |

Tested on 9.9.4 with `jackson-bom` 2.17.0 and `jackson-module-parameter-names` 2.19.0. With the Spring plugin, the module
stays at 2.19.0 but `jackson-databind` goes down to 2.17.0: two versions of one library that do not fit together. Prefer
`platform()`, and check the result with `./gradlew dependencyInsight --dependency jackson-databind`.
