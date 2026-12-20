// From github.com/barbulescu/archtests, rule group "hexagonal". Copied into your project: edit freely.
package ch.barbulescu.archtests;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.Architectures.OnionArchitecture;

import java.util.Map;
import java.util.TreeMap;

import static com.tngtech.archunit.library.Architectures.onionArchitecture;

/**
 * Hexagonal (ports and adapters, a.k.a. onion) architecture: the domain depends on nothing, application services
 * depend on the domain, and adapters depend inwards but never on each other.
 *
 * <p>Packages are given relative to {@code rootPackage}: {@code "domain.model"} means {@code <rootPackage>.domain.model}
 * and its sub-packages. Only classes below {@code rootPackage} are checked.
 */
public final class HexagonalArchitectureRules {

    private HexagonalArchitectureRules() {
    }

    /**
     * The domain in {@code domain.model} and {@code domain.service}, application services in {@code application}
     * below {@code rootPackage}. Same rule, and same rule text, as passing those names.
     *
     * @param adapters adapter name to package, e.g. {@code Map.of("persistence", "adapter.persistence")}
     */
    public static ArchRule hexagonal(String rootPackage, Map<String, String> adapters) {
        return hexagonal(rootPackage, "domain.model", "domain.service", "application", adapters);
    }

    /**
     * @param adapters adapter name to package, e.g. {@code Map.of("persistence", "adapter.persistence")}
     */
    public static ArchRule hexagonal(
            String rootPackage, String domainModelPackage, String domainServicePackage, String applicationPackage,
            Map<String, String> adapters) {
        OnionArchitecture rule = onionArchitecture()
                .domainModels(inside(rootPackage, domainModelPackage))
                .domainServices(inside(rootPackage, domainServicePackage))
                .applicationServices(inside(rootPackage, applicationPackage));
        // In name order: Map.of() iterates in a different order on every JVM start, and frozen baselines are keyed
        // by the rule text, which lists the adapters.
        new TreeMap<>(adapters).forEach((name, subPackage) -> rule.adapter(name, inside(rootPackage, subPackage)));
        // Empty layers (e.g. no domain services yet) are not a violation.
        return rule.withOptionalLayers(true)
                .because("the domain must not depend on technology, and adapters must not depend on each other; "
                        + "let the adapter implement or call a port (an interface) in the domain or application instead");
    }

    private static String inside(String rootPackage, String subPackage) {
        return subPackage.isEmpty() ? rootPackage + ".." : rootPackage + "." + subPackage + "..";
    }
}
