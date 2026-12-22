# Which rules are worth it

Each rule costs time when it fails. It must find something that a reviewer would otherwise have to find again and again.

## Start with coupling

1. **No cycles between the top-level packages.** The cheapest rule with the largest effect. Packages in a cycle can only be
   understood, tested and changed together.
2. **The direction of the dependencies:** layers, or the domain that depends only on itself.
3. **Features use each other only through a small API package.** This keeps the rest of a feature free to change.
4. Everything else, such as names or logging, only if the team has a real problem with it.

**Check for a rule about dependencies:** which change becomes cheaper because of it? If nobody can answer, leave it out.

## High cohesion

ArchUnit cannot measure whether a class does one thing. It can find signs:

- A use case with more than one public method.
- A package that everybody uses and that uses everybody, such as `common` or `util`. Do not let it grow: give it a rule with the list
  of what it may depend on.
- Two features that need an exception for each other. They are probably one feature.

**Limit:** do not write rules with numbers, such as "at most 10 methods". Use detekt or Sonar for metrics.

## One rule, one reason

- One `@ArchTest` for each decision. A name that says the decision: `domain_depends_only_on_itself`, not `rule3`.
- `because(...)` says why, and what to do instead. The person who reads it has just broken the build.
- Define the root package and the layers once, as constants. A rule with a wrong package name is a rule that passes.
- **Rules about names are weak.** `classes().that().haveSimpleNameEndingWith("Repository")` does not see the class that has another
  name. Prefer an annotation, a type or a package.

## Exceptions

In this order:

1. Change the code.
2. Change the rule, if it does not describe what the team really wants.
3. Exclude one class by its type, with a comment that says why: `.and().doNotBelongToAnyOf(LegacyExport.class)`.
4. Freeze the rule, if there are many old violations, and plan how the number goes down.

Do not use `archunit_ignore_patterns.txt` for single cases. It applies to all rules, and nobody looks at it.

## If a better boundary is possible

If a rule must never be broken, and the packages are stable, make them separate Maven or Gradle modules. Then the compiler checks
it, earlier and without a test. A rule is right when the structure still changes, or when a module would be too small.
