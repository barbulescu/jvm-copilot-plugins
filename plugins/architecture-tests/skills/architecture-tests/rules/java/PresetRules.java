// From github.com/barbulescu/archtests, rule group "presets". Copied into your project: edit freely.
package ch.barbulescu.archtests;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;

import java.util.Map;

/**
 * The rules most projects of a kind start with, as one rule each: one test method checks them all, and
 * {@code FreezingArchRule.freeze(...)} records a single baseline. Split a preset into its rules when one of them
 * needs other parameters or its own baseline; every preset lists the calls it combines.
 *
 * <p>Uses the {@code layers}, {@code hexagonal}, {@code cycles}, {@code coding} and {@code spring} rule groups:
 * copy those files along with this one.
 */
public final class PresetRules {

    private PresetRules() {
    }

    /**
     * {@code LayeredArchitectureRules.webApplicationDomainInfrastructure(rootPackage)},
     * {@code CycleRules.noCyclesBetweenTopLevelPackages(rootPackage)}, {@code CodingRules.noStandardStreams(rootPackage)}
     * and {@code CodingRules.noJavaUtilLogging(rootPackage)}.
     */
    public static ArchRule layeredApplication(String rootPackage) {
        return CompositeArchRule.of(LayeredArchitectureRules.webApplicationDomainInfrastructure(rootPackage))
                .and(basics(rootPackage));
    }

    /**
     * {@link #layeredApplication(String)}, plus {@code CodingRules.noFieldInjection(rootPackage)},
     * {@code SpringRules.controllersDoNotAccessRepositories(rootPackage)} and
     * {@code SpringRules.transactionalOnlyIn(rootPackage, "application")}: the use cases are the services.
     */
    public static ArchRule springLayeredApplication(String rootPackage) {
        return CompositeArchRule.of(layeredApplication(rootPackage)).and(spring(rootPackage, "application"));
    }

    /**
     * {@code HexagonalArchitectureRules.hexagonal(rootPackage, adapters)},
     * {@code CycleRules.noCyclesBetweenTopLevelPackages(rootPackage)}, {@code CodingRules.noStandardStreams(rootPackage)}
     * and {@code CodingRules.noJavaUtilLogging(rootPackage)}.
     *
     * @param adapters adapter name to package, e.g. {@code Map.of("persistence", "adapter.persistence")}
     */
    public static ArchRule hexagonalApplication(String rootPackage, Map<String, String> adapters) {
        return CompositeArchRule.of(HexagonalArchitectureRules.hexagonal(rootPackage, adapters))
                .and(basics(rootPackage));
    }

    /**
     * {@link #hexagonalApplication(String, Map)}, plus {@code CodingRules.noFieldInjection(rootPackage)},
     * {@code SpringRules.controllersDoNotAccessRepositories(rootPackage)} and
     * {@code SpringRules.transactionalOnlyIn(rootPackage, "application")}.
     */
    public static ArchRule springHexagonalApplication(String rootPackage, Map<String, String> adapters) {
        return CompositeArchRule.of(hexagonalApplication(rootPackage, adapters)).and(spring(rootPackage, "application"));
    }

    private static ArchRule basics(String rootPackage) {
        return CompositeArchRule.of(CycleRules.noCyclesBetweenTopLevelPackages(rootPackage))
                .and(CodingRules.noStandardStreams(rootPackage))
                .and(CodingRules.noJavaUtilLogging(rootPackage));
    }

    private static ArchRule spring(String rootPackage, String servicePackage) {
        return CompositeArchRule.of(CodingRules.noFieldInjection(rootPackage))
                .and(SpringRules.controllersDoNotAccessRepositories(rootPackage))
                .and(SpringRules.transactionalOnlyIn(rootPackage, servicePackage));
    }
}
