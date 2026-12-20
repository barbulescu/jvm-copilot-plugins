// From github.com/barbulescu/archtests, rule group "baseline". Copied into your project: edit freely.
package ch.barbulescu.archtests;

import com.tngtech.archunit.ArchConfiguration;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.freeze.FreezingArchRule;

/**
 * Adopting a rule on an existing code base: the violations that exist today are recorded once and tolerated, new
 * ones fail, and fixed ones leave the record. The record is {@code archunit_store/} in the working directory (the
 * project directory under Maven and Gradle): commit it.
 *
 * <p>Plain {@link FreezingArchRule#freeze(ArchRule)} refuses to create the store unless {@code archunit.properties}
 * allows it. {@link #frozen(ArchRule)} allows it, so no properties file is needed. Settings in
 * {@code archunit.properties} or {@code -Darchunit.freeze...} system properties still win.
 *
 * <p>The record is keyed by the rule's text: changing the text starts a new record. To record again on purpose, run
 * the tests with {@code -Darchunit.freeze.refreeze=true} (Gradle passes it to the tests only when the build forwards
 * it, see the catalog).
 */
public final class BaselineRules {

    private static final String STORE_PATH = "freeze.store.default.path";
    private static final String ALLOW_STORE_CREATION = "freeze.store.default.allowStoreCreation";

    private BaselineRules() {
    }

    /** {@code rule}, with today's violations recorded in {@code archunit_store/} and tolerated. */
    public static ArchRule frozen(ArchRule rule) {
        ArchConfiguration configuration = ArchConfiguration.get();
        setIfAbsent(configuration, STORE_PATH, "archunit_store");
        setIfAbsent(configuration, ALLOW_STORE_CREATION, "true");
        return FreezingArchRule.freeze(rule);
    }

    private static void setIfAbsent(ArchConfiguration configuration, String property, String value) {
        if (!configuration.containsProperty(property) && System.getProperty("archunit." + property) == null) {
            configuration.setProperty(property, value);
        }
    }
}
