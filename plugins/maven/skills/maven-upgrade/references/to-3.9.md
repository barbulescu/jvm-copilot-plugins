# Maven 3.6.3 or 3.8 to 3.9

Maven 3.9 needs Java 8 to run; 3.8 needed Java 7. From 3.6.3, the step also passes 3.8.1, which blocks HTTP repositories.

## Behaves differently

| Change | What to check |
|---|---|
| Plugins without a version jump: compiler 3.1 → 3.15.0, surefire 2.12.4 → 3.5.4, jar 2.4 → 3.5.0 (3.8.9 → 3.9.16) | Pin the plugins before the upgrade. If you did not: count the tests. Surefire 3 finds JUnit 5 and 6 tests that 2.12.4 never ran |
| Without a Java version, the code is compiled for Java 8 instead of Java 5 | Set `maven.compiler.release` |
| HTTP repositories are blocked (from 3.8.1) | `Blocked mirror for repositories`: change the URL to HTTPS |
| The transport for downloads changed from Wagon to the native HTTP client | Proxies, client certificates and unusual repository managers. `-Dmaven.resolver.transport=wagon` switches back while you find the cause |
| System and user properties are handled separately | A `-D` option that a plugin no longer sees, or the other way around |

## Does not build

| Change | What to do |
|---|---|
| Maven no longer adds `plexus-utils` to the classpath of plugins | `NoClassDefFoundError: org/codehaus/plexus/util/...` from an old plugin. Upgrade the plugin, or add `plexus-utils` to the plugin's `<dependencies>` until a fixed version exists |
| Each line of `.mvn/maven.config` is one argument | Put each option on its own line |
| Plugins that create their own `RepositorySystem` fail | Upgrade the plugin |

## New warnings

Maven 3.9 warns about deprecated plugins, goals and parameters, and about plugins that use old Maven APIs. Run once with
`-Dmaven.plugin.validation=VERBOSE` and upgrade the plugins it names.

## Sources

- [Maven 3.9.0 release notes](https://maven.apache.org/docs/3.9.0/release-notes.html)
- [Maven 3.8.1 release notes](https://maven.apache.org/docs/3.8.1/release-notes.html), for the blocked HTTP repositories

Tested: the plugin versions, the Java 8 default and the blocked HTTP repositories, on 3.6.3, 3.8.9 and 3.9.16.
