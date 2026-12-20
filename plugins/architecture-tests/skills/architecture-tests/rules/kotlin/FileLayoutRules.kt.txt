// From github.com/barbulescu/archtests, rule group "kotlin-file-layout". Copied into your project: edit freely.
package ch.barbulescu.archtests

import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.assertTrue

/**
 * Kotlin coding conventions: a file that contains a single class, interface or object is named after it.
 * Only files in the root package and its sub-packages are checked.
 */
object FileLayoutRules {

    /**
     * Names the rule in failure messages, and in suppressions: `@Suppress("konsist.kotlin-file-layout")` on an existing
     * offender. It does not change when a test is renamed. Pass another `testName` to tell several uses apart.
     */
    const val RULE_ID = "kotlin-file-layout"

    fun assertSingleDeclarationFilesAreNamedAfterIt(scope: KoScope, rootPackage: String, testName: String = RULE_ID) {
        scope.files.withPackage("$rootPackage..")
            .filter { it.topLevelTypeNames().size == 1 }
            .assertTrue(testName = testName) { it.name == it.topLevelTypeNames().single() }
    }

    private fun com.lemonappdev.konsist.api.declaration.KoFileDeclaration.topLevelTypeNames(): List<String> =
        (classes(includeNested = false) + interfaces(includeNested = false) + objects(includeNested = false)).map { it.name }
}
