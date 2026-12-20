// From github.com/barbulescu/archtests, rule group "kotlin-framework-free". Copied into your project: edit freely.
package ch.barbulescu.archtests

import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.assertFalse

/** Code that is meant to outlive frameworks (typically the domain) must not import them. */
object FrameworkFreeRules {

    /**
     * Names the rule in failure messages, and in suppressions: `@Suppress("konsist.kotlin-framework-free")` on an existing
     * offender. It does not change when a test is renamed. Pass another `testName` to tell several uses apart.
     */
    const val RULE_ID = "kotlin-framework-free"

    val COMMON_FRAMEWORKS = listOf("org.springframework.", "jakarta.", "javax.persistence.", "io.micronaut.", "io.quarkus.")

    /**
     * No import in files of `<rootPackage>.<subPackage>` and its sub-packages, e.g. `("com.acme.shop", "domain")`,
     * starts with any of [forbiddenPrefixes]. Leave [subPackage] empty for the whole root package.
     * Reported per import, with file and line.
     */
    fun assertNoImports(
        scope: KoScope,
        rootPackage: String,
        subPackage: String = "",
        forbiddenPrefixes: List<String> = COMMON_FRAMEWORKS,
        testName: String = RULE_ID,
    ) {
        scope.files.withPackage(inside(rootPackage, subPackage)).flatMap { it.imports }
            .assertFalse(testName = testName) { import -> forbiddenPrefixes.any { import.name.startsWith(it) } }
    }

    private fun inside(rootPackage: String, subPackage: String) =
        if (subPackage.isEmpty()) "$rootPackage.." else "$rootPackage.$subPackage.."
}
