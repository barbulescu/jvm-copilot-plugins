# Simplify the POM

Each change here keeps the resolved dependencies the same. Prove it: run this before and after, and compare the
`deps.txt` file of each module:

```bash
./mvnw -B org.apache.maven.plugins:maven-dependency-plugin:3.11.0:list -Dsort=true -DoutputFile=deps.txt
```

| What | Change | Check first |
|---|---|---|
| A version that the parent or an imported BOM manages | Remove `<version>` | That it equals the managed version. A different version is an override: keep it, or remove it as an upgrade of its own |
| `<scope>compile</scope>`, `<type>jar</type>` | Remove, they are the defaults | That no `dependencyManagement` entry sets another scope. Maven uses the managed scope only when the dependency has none |
| The same dependency declared twice | Keep one | Maven 3.9 warns `must be unique` and uses the **last** declaration. Keep that version |
| A property that nothing uses | Remove it | That no child module, plugin configuration or filtered resource uses it, and that it does not override a property of the parent |
| An exclusion of an artifact that no longer comes | Remove it | That `dependency:list` stays the same |
| `dependencyManagement` entries in an application that no module uses | Remove them | In a BOM or a parent that other projects use, they are the purpose |
| A plugin version that the parent's `pluginManagement` already sets | Remove `<version>`, keep the plugin | That it equals the managed version. Removing the whole plugin can also remove what it does, such as the repackaging of `spring-boot-maven-plugin` |

**Properties that override the parent are not unused.** In a Spring Boot project, `<jackson-bom.version>` appears nowhere
else in the POM. It changes the version of Jackson that the parent manages.

## OpenRewrite

These recipes change only the POM. Run `dryRun` first and read `target/rewrite/rewrite.patch`:

```bash
./mvnw -B org.openrewrite.maven:rewrite-maven-plugin:dryRun \
  -Drewrite.activeRecipes=org.openrewrite.maven.RemoveRedundantDependencyVersions,org.openrewrite.maven.RemoveUnusedProperties
```

Tested with rewrite-maven-plugin 6.46.1 on a Spring Boot 3.5.16 project:

- `org.openrewrite.maven.RemoveRedundantDependencyVersions` removed the versions that equal the managed ones, also one set
  through a property. It kept a version older than the managed one.
- `org.openrewrite.maven.RemoveUnusedProperties` removed an unused property, and one that the first recipe had just made
  unused. It kept `jackson-bom.version`, which overrides the parent.

Also there: `org.openrewrite.maven.RemoveDuplicateDependencies` and `org.openrewrite.maven.RemoveRedundantProperties`
(properties with the same value as in the parent).
