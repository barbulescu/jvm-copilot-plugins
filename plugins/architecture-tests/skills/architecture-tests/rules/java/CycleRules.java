// From github.com/barbulescu/archtests, rule group "cycles". Copied into your project: edit freely.
package ch.barbulescu.archtests;

import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

/** Cycles between packages make them impossible to understand, test or extract on their own. */
public final class CycleRules {

    private CycleRules() {
    }

    /** Each direct sub-package of {@code rootPackage} (with everything below it) is one slice. */
    public static ArchRule noCyclesBetweenTopLevelPackages(String rootPackage) {
        return slices().matching(rootPackage + ".(*)..").should().beFreeOfCycles()
                .because("packages in a cycle can only be understood and changed together; move the class that closes "
                        + "the cycle, or let one side depend on an interface it owns instead of the other side's class");
    }
}
