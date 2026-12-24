---
name: spring-security-upgrade
description: Upgrade Spring Security from 5.x to 6.x and from 6.x to 7.x in Maven and Gradle projects, Java and Kotlin, with OpenRewrite for the routine work and tests that prove each rule still refuses. Covers the steps through 5.8 and 6.5, the behavior that changes without a compile error (deny by default, error pages, the saved security context, CSRF tokens, OAuth2 authorities, path matching, token checks, password hashes), the move from Spring Security OAuth 2.x and the Keycloak adapters, and Spring Authorization Server. Use when asked to upgrade, migrate or raise Spring Security, to remove WebSecurityConfigurerAdapter, antMatchers, authorizeRequests, @EnableResourceServer or the Keycloak adapter, or when requests get 401 or 403 after an upgrade. To write security code without changing the version, use spring-security-code.
---

# Spring Security upgrade

The compiler finds the removed classes. The dangerous changes compile: a rule that no longer matches, a check that no
longer runs, a token that is no longer checked. **So the most important result of every step is the status code of each
request that must be refused.**

## Rules

- **In a Spring Boot project, upgrade Spring Boot,** and let it bring Spring Security (the spring-boot-upgrade skill, if
  installed). The one exception: Spring Security 5.8 on Spring Boot 2.7, the planned step before Spring Boot 3.
- **One step at a time:** 5.x → 5.8 → 6.0 → 6.5 → 7.0 → 7.2. On 5.8 and on 6.5, remove all deprecations and turn on the
  behavior of the next major version. Then the major step changes only the libraries.
- Change the build first, the code second, in different commits. The build passes after each commit.
- **Never open a path, turn off CSRF or weaken a rule to make a test pass.** Find the reason for the 401 or 403 first.
- Do not change the expected status code of a test without a reason that you can name.

## 1. Inspect

1. Find the versions: Spring Security, Spring Boot, Java, Kotlin, Spring Authorization Server, Spring Session, and the
   old libraries `spring-security-oauth2`, `spring-security-oauth2-autoconfigure` and `keycloak-*-adapter`.
2. List what needs a decision, with the number of uses:

   ```bash
   grep -rhoE 'WebSecurityConfigurerAdapter|antMatchers|mvcMatchers|regexMatchers|authorizeRequests|\.and\(\)|@EnableGlobalMethodSecurity|AccessDecision(Manager|Voter)|AntPathRequestMatcher|MvcRequestMatcher|@Enable(ResourceServer|AuthorizationServer|OAuth2Sso|OAuth2Client)|OAuth2RestTemplate|Keycloak[A-Za-z]+|SecurityContextHolder\.setContext|config\.web\.servlet\.invoke' \
     --include='*.java' --include='*.kt' --include='*.xml' . | sort | uniq -c | sort -rn
   ```

3. Find every filter chain, request rule, secured method, own filter and own login code, and the clients: browsers,
   single-page applications, other services with tokens.
4. Run all tests. **If they fail now, tell the user and stop.**
5. **Write the missing tests before the upgrade.** The changes in the guides show up only as status codes. With the real
   filter chain, for each chain:

   | Request | Catches |
   |---|---|
   | Each rule: allowed, without a login, with the wrong authority | Rules that no longer match |
   | A path that no rule names | Deny by default in 6.0 |
   | A missing page and an exception below a public path | Error pages in 6.0 |
   | Login, then a second request with the session | Saved security context in 6.0 |
   | A POST from the browser client, with the token as the client sends it | CSRF tokens in 6.0 |
   | A token with another issuer, another audience, another `typ` | Token checks |
   | Each secured method, called by a user without the right | Method security |
   | With a servlet path or a context path: one rule below it | Path matching in 7.0 |

   Save the results. They are the reference for every step.

Show the plan with the numbers, then start.

## 2. Versions

"Last patch" is the newest patch on Maven Central. Spring Boot is the line that brings this Spring Security version.
Authorization Server is the Spring Authorization Server line for it; from 7.0 it is part of Spring Security.

| Security | Last patch | Java | Framework | Spring Boot | Authorization Server |
|---|---|---|---|---|---|
| 5.0 | 5.0.19.RELEASE | 8 | 5.0 | 2.0 | |
| 5.1 | 5.1.13.RELEASE | 8 | 5.1 | 2.1 | |
| 5.2 | 5.2.15.RELEASE | 8 | 5.2 | 2.2 | |
| 5.3 | 5.3.13.RELEASE | 8 | 5.2 | 2.3 | |
| 5.4 | 5.4.11 | 8 | 5.2 | 2.4 | |
| 5.5 | 5.5.8 | 8 | 5.3 | 2.5 | |
| 5.6 | 5.6.12 | 8 | 5.3 | 2.6 | |
| 5.7 | 5.7.14 | 8 | 5.3 | 2.7 | 0.3 |
| 5.8 | 5.8.16 | 8 | 5.3 | | 0.4 |
| 6.0 | 6.0.8 | 17 | 6.0 | 3.0 | 1.0 |
| 6.1 | 6.1.9 | 17 | 6.0 | 3.1 | 1.1 |
| 6.2 | 6.2.8 | 17 | 6.1 | 3.2 | 1.2 |
| 6.3 | 6.3.10 | 17 | 6.1 | 3.3 | 1.3 |
| 6.4 | 6.4.13 | 17 | 6.2 | 3.4 | 1.4 |
| 6.5 | 6.5.11 | 17 | 6.2 | 3.5 | 1.5 |
| 7.0 | 7.0.10 | 17 | 7.0 | 4.0 | Included |
| 7.1 | 7.1.4 | 17 | 7.0 | 4.1 | Included |
| 7.2 | 7.2.1 | 17 | 7.1 | 4.2 | Included |

Framework is the version that Spring Security declares. Spring Boot often brings a newer one: Spring Boot 2.4 uses
Spring Security 5.4 with Framework 5.3. Use the last patch of the target line. Patches fix security problems, and
sometimes change behavior, see the guides.

## 3. Steps

| From | To | Guide |
|---|---|---|
| Spring Security OAuth 2.x, Keycloak adapters | Spring Security on the current version, first | [from-legacy-oauth.md](references/from-legacy-oauth.md) |
| 5.0 to 5.7 | 5.8 | [to-5.8.md](references/to-5.8.md) |
| 5.8 | 6.0 | [to-6.0.md](references/to-6.0.md) |
| 6.0 to 6.4 | 6.5 | [to-6.5.md](references/to-6.5.md) |
| 6.5 | 7.0 | [to-7.0.md](references/to-7.0.md) |
| 7.0, 7.1 | 7.2 | [to-7.2.md](references/to-7.2.md) |

For each step:

1. Read the guide. Start with the table "Behaves differently".
2. Raise the version: the Spring Boot version, the `spring-security.version` property (Spring Boot 2.7), or the
   `spring-security-bom`.
3. Run OpenRewrite, if the user agrees, see below.
4. Fix the compile errors with the guide.
5. Run the tests and compare each status code with the saved results. Explain every difference.
6. Fix the deprecation warnings. Commit.

### OpenRewrite

OpenRewrite does much of the routine work. **Ask the user first:** newer recipes have their own license (Moderne Source
Available License). Run it without changing the build, and review the whole diff:

```bash
./mvnw org.openrewrite.maven:rewrite-maven-plugin:run \
  -Drewrite.recipeArtifactCoordinates=org.openrewrite.recipe:rewrite-spring:RELEASE \
  -Drewrite.activeRecipes=org.openrewrite.java.spring.security6.UpgradeSpringSecurity_6_5
```

`RELEASE` takes the last release on Maven Central; newer ones need an account and a Moderne subscription, see the
openrewrite-run skill.

rewrite-spring 6.37.1 has `org.openrewrite.java.spring.security5.UpgradeSpringSecurity_5_7` and `_5_8`,
`org.openrewrite.java.spring.security6.UpgradeSpringSecurity_6_0` to `_6_5`, and
`org.openrewrite.java.spring.security7.UpgradeSpringSecurity_7_0`. With Spring Boot, run the Spring Boot recipe instead,
which includes them.

- The recipes change Java code. Check Kotlin, XML configuration and SpEL strings by hand.
- The spring-boot plugin tested the Spring Boot 3 recipe: it left `extends WebSecurityConfigurerAdapter`. Convert that
  by hand first, see `to-5.8.md`.
- **They do not change behavior:** deny by default, error pages, the security context, CSRF. Use the guides for these.

## 4. Finish the step

Report: the old and new version, what you changed, every status code that is different now and why, temporary settings
and when they can go, remaining deprecation warnings, and what was not checked. Continue with the next step only when
the user agrees.
