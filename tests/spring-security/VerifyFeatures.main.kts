#!/usr/bin/env kotlin
/*
 * Checks the spring-security plugin against the published artifacts. Run from the repository root with JDK 21 or newer:
 * kotlin tests/spring-security/VerifyFeatures.main.kts
 *
 * It downloads POMs and JARs from Maven Central and keeps them in the temp directory. It only reads them and never runs
 * their code, except the Kotlin compiler, whose SHA-256 it checks.
 *
 * - The version table in the upgrade skill: the last patch exists, and Java, Spring Framework, Spring Boot and Spring
 *   Authorization Server match the published POMs and class files. A newer patch is reported, not counted as an error.
 * - Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one before.
 * - What the upgrade guides call removed, moved, new or still there really is, also for the patch releases they name.
 * - The Spring Boot properties that the skills name exist from the Spring Boot version they give.
 * - Every Java or Kotlin block in the skills that starts with "// security: N" compiles with that version and the newest
 *   one, or with both versions of "// security: N to M".
 */

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val skills: Path = Path.of("plugins/spring-security/skills")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-security")
val locks = ConcurrentHashMap<String, Any>()
val checks = AtomicInteger()
val notes: MutableList<String> = Collections.synchronizedList(mutableListOf())

/** Spring Security line, such as 6.5, to its last patch. Read from the version table in the upgrade skill. */
val lines = LinkedHashMap<String, String>()

/** Spring Security line to its Spring Authorization Server line, or "Included". Read from the same table. */
val authorizationServer = LinkedHashMap<String, String>()

/**
 * [artifact] is the part after spring-security-, or sas for the authorization server. [what] is "artifact" (the JAR
 * exists), a class, class#member (a method of that name), class#member(descriptor (a method whose descriptor starts like
 * that), or class~text (the class file contains the text).
 */
data class Probe(val row: String, val artifact: String, val what: String)

val config = "org.springframework.security.config.annotation.web."
val jwt = "org.springframework.security.oauth2.jwt."
val rs = "org.springframework.security.oauth2.server.resource."
val client = "org.springframework.security.oauth2.client."
val sas = "org.springframework.security.oauth2.server.authorization."

val featureProbes = listOf(
    Probe("`SecurityFilterChain` bean", "config", config + "configuration.HttpSecurityConfiguration"),
    Probe("Lambda DSL, `Customizer.withDefaults()`", "config", "org.springframework.security.config.Customizer"),
    Probe("`authorizeHttpRequests`", "config", config + "builders.HttpSecurity#authorizeHttpRequests"),
    Probe("`dispatcherTypeMatchers`", "config", config + "AbstractRequestMatcherRegistry#dispatcherTypeMatchers"),
    Probe("`requestMatchers(\"/path\")`", "config", config + "AbstractRequestMatcherRegistry#requestMatchers([Ljava/lang/String;"),
    Probe("`securityMatcher`", "config", config + "builders.HttpSecurity#securityMatcher"),
    Probe("`with(configurer, customizer)`", "config", "org.springframework.security.config.annotation.AbstractConfiguredSecurityBuilder#with"),
    Probe("`PathPatternRequestMatcher`", "web", "org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher"),
    Probe("`redirectToHttps`", "config", config + "builders.HttpSecurity#redirectToHttps"),
    Probe("Explicit save of the security context, `requireExplicitSave`", "config", config + "configurers.SecurityContextConfigurer#requireExplicitSave"),
    Probe(
        "Micrometer context propagation, `SecurityContextHolderThreadLocalAccessor`", "core",
        "org.springframework.security.core.context.SecurityContextHolderThreadLocalAccessor",
    ),
    Probe("`XorCsrfTokenRequestAttributeHandler`", "web", "org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler"),
    Probe("`csrf.spa()`", "config", config + "configurers.CsrfConfigurer#spa"),
    Probe("`AuthorizationManager`, `access(...)` with a lambda", "core", "org.springframework.security.authorization.AuthorizationManager"),
    Probe("`@EnableMethodSecurity`", "config", "org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity"),
    Probe("`@AuthorizeReturnObject`, `@HandleAuthorizationDenied`", "core", "org.springframework.security.authorization.method.HandleAuthorizationDenied"),
    Probe("`RoleHierarchyImpl.withDefaultRolePrefix()`", "core", "org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl#withDefaultRolePrefix"),
    Probe(
        "Templates in security annotations, `AnnotationTemplateExpressionDefaults`", "core",
        "org.springframework.security.core.annotation.AnnotationTemplateExpressionDefaults",
    ),
    Probe("`hasAllAuthorities`", "config", config + "configurers.AuthorizeHttpRequestsConfigurer\$AuthorizedUrl#hasAllAuthorities"),
    Probe(
        "Multi-factor authentication, `@EnableMultiFactorAuthentication`", "config",
        "org.springframework.security.config.annotation.authorization.EnableMultiFactorAuthentication",
    ),
    Probe("`CompromisedPasswordChecker`", "core", "org.springframework.security.authentication.password.CompromisedPasswordChecker"),
    Probe("One-time token login", "config", config + "builders.HttpSecurity#oneTimeTokenLogin"),
    Probe(
        "Account status check for one-time tokens, `setUserDetailsChecker`", "core",
        "org.springframework.security.authentication.ott.OneTimeTokenAuthenticationProvider#setUserDetailsChecker",
    ),
    Probe("Passkeys, `webAuthn`", "config", config + "builders.HttpSecurity#webAuthn"),
    Probe("JWT resource server, `oauth2ResourceServer`", "config", config + "builders.HttpSecurity#oauth2ResourceServer"),
    Probe("Opaque tokens", "oauth2-resource-server", rs + "introspection.OpaqueTokenIntrospector"),
    Probe(
        "`JwtGrantedAuthoritiesConverter` with claim name and prefix", "oauth2-resource-server",
        rs + "authentication.JwtGrantedAuthoritiesConverter#setAuthoritiesClaimName",
    ),
    Probe("`JwtClaimValidator`", "oauth2-jose", jwt + "JwtClaimValidator"),
    Probe("Several issuers, `JwtIssuerAuthenticationManagerResolver`", "oauth2-resource-server", rs + "authentication.JwtIssuerAuthenticationManagerResolver"),
    Probe("`JwtAuthenticationConverter.setPrincipalClaimName`", "oauth2-resource-server", rs + "authentication.JwtAuthenticationConverter#setPrincipalClaimName"),
    Probe("`NimbusJwtDecoder.withIssuerLocation`", "oauth2-jose", jwt + "NimbusJwtDecoder#withIssuerLocation"),
    Probe("`JwtValidators.createDefaultWithValidators`", "oauth2-jose", jwt + "JwtValidators#createDefaultWithValidators"),
    Probe("`ExpressionJwtGrantedAuthoritiesConverter`", "oauth2-resource-server", rs + "authentication.ExpressionJwtGrantedAuthoritiesConverter"),
    Probe("`JwtAudienceValidator`, `JwtTypeValidator`", "oauth2-jose", jwt + "JwtAudienceValidator"),
    Probe("DPoP-bound access tokens", "oauth2-resource-server", rs + "authentication.DPoPAuthenticationProvider"),
    Probe("Protected resource metadata", "oauth2-resource-server", rs + "web.OAuth2ProtectedResourceMetadataFilter"),
    Probe("`RestClientOpaqueTokenIntrospector`", "oauth2-resource-server", rs + "introspection.RestClientOpaqueTokenIntrospector"),
    Probe("`oauth2Client`, `@RegisteredOAuth2AuthorizedClient`", "oauth2-client", client + "annotation.RegisteredOAuth2AuthorizedClient"),
    Probe("`OAuth2AuthorizedClientManager`, client credentials", "oauth2-client", client + "OAuth2AuthorizedClientManager"),
    Probe("`JdbcOAuth2AuthorizedClientService`", "oauth2-client", client + "JdbcOAuth2AuthorizedClientService"),
    Probe("JWT bearer grant", "oauth2-client", client + "JwtBearerOAuth2AuthorizedClientProvider"),
    Probe(
        "`OAuth2AuthorizedClientProvider` beans are used automatically", "config",
        "org.springframework.security.config.http.OAuth2AuthorizedClientManagerRegistrar",
    ),
    Probe("OIDC back-channel logout", "config", config + "builders.HttpSecurity#oidcLogout"),
    Probe("Token exchange", "oauth2-client", client + "TokenExchangeOAuth2AuthorizedClientProvider"),
    Probe("`OAuth2ClientHttpRequestInterceptor` for `RestClient`", "oauth2-client", client + "web.client.OAuth2ClientHttpRequestInterceptor"),
    Probe("`RequestAttributePrincipalResolver`", "oauth2-client", client + "web.client.RequestAttributePrincipalResolver"),
    Probe("`RestClient...TokenResponseClient`", "oauth2-client", client + "endpoint.RestClientClientCredentialsTokenResponseClient"),
    Probe(
        "PKCE for confidential clients, `OAuth2AuthorizationRequestCustomizers.withPkce()`", "oauth2-client",
        client + "web.OAuth2AuthorizationRequestCustomizers#withPkce",
    ),
    Probe(
        "PKCE for confidential clients in the registration, `ClientSettings.requireProofKey`", "oauth2-client",
        client + "registration.ClientRegistration\$ClientSettings",
    ),
    Probe("`@ClientRegistrationId` on HTTP service interfaces", "oauth2-client", client + "annotation.ClientRegistrationId"),
    Probe(
        "`OAuth2RestClientHttpServiceGroupConfigurer`, `OAuth2WebClientHttpServiceGroupConfigurer` for `@ImportHttpServices` groups", "oauth2-client",
        client + "web.client.support.OAuth2RestClientHttpServiceGroupConfigurer",
    ),
    Probe("Token exchange in WebFlux, `TokenExchangeReactiveOAuth2AuthorizedClientProvider`", "oauth2-client", client + "TokenExchangeReactiveOAuth2AuthorizedClientProvider"),
    Probe(
        "`setPrincipalResolver` on the `WebClient` filter functions", "oauth2-client",
        client + "web.reactive.function.client.ServerOAuth2AuthorizedClientExchangeFilterFunction#setPrincipalResolver",
    ),
    Probe("Device authorization grant", "sas", sas + "authentication.OAuth2DeviceCodeAuthenticationProvider"),
    Probe("Token exchange grant in the authorization server", "sas", sas + "authentication.OAuth2TokenExchangeAuthenticationProvider"),
    Probe("`oauth2AuthorizationServer(...)` in `HttpSecurity`", "config", config + "builders.HttpSecurity#oauth2AuthorizationServer"),
    Probe("`NimbusJwtDecoder` with a Spring `Cache` for the JWK Set", "oauth2-jose", jwt + "NimbusJwtDecoder\$JwkSetUriJwtDecoderBuilder#cache"),
    Probe("`CachingUserDetailsService` in `spring-security-core`", "core", "org.springframework.security.authentication.CachingUserDetailsService"),
    Probe("Kotlin DSL, `http { }`", "config", "org.springframework.security.config.web.servlet.HttpSecurityDsl"),
    Probe("Kotlin DSL for WebFlux", "config", "org.springframework.security.config.web.server.ServerHttpSecurityDsl"),
    Probe("`authorizeHttpRequests { }` in Kotlin", "config", "org.springframework.security.config.web.servlet.AuthorizeHttpRequestsDsl"),
    Probe("Kotlin DSL in the package `config.annotation.web`", "config", config + "HttpSecurityDsl"),
    Probe("`with(...)` in Kotlin", "config", config + "HttpSecurityDsl#with"),
    Probe("`oidcLogout { }` in Kotlin", "config", config + "HttpSecurityDsl#oidcLogout"),
    Probe("`oneTimeTokenLogin { }`, `webAuthn { }` in Kotlin", "config", config + "HttpSecurityDsl#oneTimeTokenLogin"),
    Probe("`jwt()`", "test", "org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors#jwt"),
    Probe(
        "`opaqueToken()`, `oidcLogin()`, `oauth2Login()`, `oauth2Client()`", "test",
        "org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors#opaqueToken",
    ),
    Probe("`NimbusJwtEncoder`, to sign tokens with a key pair of the test", "oauth2-jose", jwt + "NimbusJwtEncoder"),
    Probe("`NimbusJwtEncoder.withKeyPair(...)`", "oauth2-jose", jwt + "NimbusJwtEncoder#withKeyPair"),
)

/** [version] is the first Spring Security line without it ([gone]) or with it. */
data class Change(val gone: Boolean, val version: String, val artifact: String, val what: String)

fun gone(version: String, artifact: String, what: String) = Change(true, version, artifact, what)

fun added(version: String, artifact: String, what: String) = Change(false, version, artifact, what)

val changes = listOf(
    gone("6.0", "config", config + "configuration.WebSecurityConfigurerAdapter"),
    gone("6.0", "config", config + "AbstractRequestMatcherRegistry#antMatchers"),
    gone("6.0", "config", config + "configuration.EnableWebSecurity~Lorg/springframework/context/annotation/Configuration;"),
    gone("6.0", "config", "org.springframework.security.config.web.servlet.HttpSecurityDsl"),
    gone("6.0", "crypto", "org.springframework.security.crypto.password.Pbkdf2PasswordEncoder#<init>()"),
    gone("6.0", "crypto", "org.springframework.security.crypto.scrypt.SCryptPasswordEncoder#<init>()"),
    gone("6.0", "crypto", "org.springframework.security.crypto.argon2.Argon2PasswordEncoder#<init>()"),
    added("5.8", "crypto", "org.springframework.security.crypto.password.Pbkdf2PasswordEncoder#defaultsForSpringSecurity_v5_5"),
    added("5.8", "web", "org.springframework.security.web.access.expression.WebExpressionAuthorizationManager"),
    added("5.8", "web", "org.springframework.security.web.servlet.util.matcher.MvcRequestMatcher\$Builder"),
    added("5.8", "web", "org.springframework.security.web.authentication.rememberme.TokenBasedRememberMeServices#setMatchingAlgorithm"),
    added("5.8", "web", "org.springframework.security.web.savedrequest.HttpSessionRequestCache#setMatchingRequestParameterName"),
    added("5.8", "web", "org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler#setRethrowAuthenticationServiceException"),
    added("5.7", "config", config + "configurers.AuthorizeHttpRequestsConfigurer\$AuthorizationManagerRequestMatcherRegistry#shouldFilterAllDispatcherTypes"),
    added("6.5", "oauth2-jose", jwt + "NimbusJwtDecoder\$JwkSetUriJwtDecoderBuilder#validateType"),
    gone("7.0", "config", config + "builders.HttpSecurity#authorizeRequests"),
    gone("7.0", "config", "org.springframework.security.config.annotation.SecurityConfigurerAdapter#and"),
    gone("7.0", "config", config + "AuthorizeRequestsDsl"),
    gone("7.0", "config", config + "configurers.AuthorizeHttpRequestsConfigurer\$AuthorizationManagerRequestMatcherRegistry#shouldFilterAllDispatcherTypes"),
    gone("7.0", "web", "org.springframework.security.web.util.matcher.AntPathRequestMatcher"),
    gone("7.0", "web", "org.springframework.security.web.servlet.util.matcher.MvcRequestMatcher"),
    gone("7.0", "web", "org.springframework.security.web.PortResolver"),
    gone("7.0", "core", "org.springframework.security.authorization.AuthorizationManager#check"),
    gone("7.0", "core", "org.springframework.security.authorization.method.PrePostTemplateDefaults"),
    gone("7.0", "core", "org.springframework.security.access.AccessDecisionManager"),
    added("7.0", "access", "org.springframework.security.access.AccessDecisionManager"),
    gone("7.0", "oauth2-client", client + "PasswordOAuth2AuthorizedClientProvider"),
    gone("7.0", "oauth2-client", client + "endpoint.DefaultClientCredentialsTokenResponseClient"),
    added("7.0", "core", "org.springframework.security.jackson.SecurityJacksonModules"),
    added("7.0", "config", "org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer"),
    added("7.0", "oauth2-authorization-server", "artifact"),
)

/** What the guides say is still there in the newest version. */
val stillThere = listOf(
    Probe("`apply(...)`", "config", "org.springframework.security.config.annotation.AbstractConfiguredSecurityBuilder#apply"),
    Probe("`requiresChannel`", "config", config + "builders.HttpSecurity#requiresChannel"),
    Probe("`@EnableGlobalMethodSecurity`", "config", "org.springframework.security.config.annotation.method.configuration.EnableGlobalMethodSecurity"),
    Probe("`SecurityJackson2Modules`", "core", "org.springframework.security.jackson2.SecurityJackson2Modules"),
    Probe("`PathPatternRequestMatcherBuilderFactoryBean`", "config", "org.springframework.security.config.web.PathPatternRequestMatcherBuilderFactoryBean"),
)

/** A behavior that a patch release changed: [text] is in a file of [version] whose name starts with [classes], and not in [before]. */
data class Patch(val version: String, val before: String, val artifact: String, val classes: String, val text: String)

val matchers = "org/springframework/security/config/annotation/web/AbstractRequestMatcherRegistry"
val ambiguous = "cannot decide whether these patterns are Spring MVC patterns"
val bcrypt = "org/springframework/security/crypto/bcrypt/BCrypt"
val tooLong = "password cannot be more than 72 bytes"

val patches = listOf(
    Patch("5.8.5", "5.8.4", "config", matchers, ambiguous),
    Patch("6.0.5", "6.0.4", "config", matchers, ambiguous),
    Patch("6.1.2", "6.1.1", "config", matchers, ambiguous),
    Patch("6.3.8", "6.3.7", "crypto", bcrypt, tooLong),
    Patch("6.4.4", "6.4.3", "crypto", bcrypt, tooLong),
)

/** A Spring Boot property, or a starter, and the first Spring Boot line that has it. */
data class BootProperty(val line: String, val name: String)

val jwtProperty = "spring.security.oauth2.resourceserver.jwt."

val bootProperties = listOf(
    BootProperty("2.7", jwtProperty + "audiences"),
    BootProperty("3.3", jwtProperty + "authority-prefix"),
    BootProperty("3.3", jwtProperty + "authorities-claim-name"),
    BootProperty("3.3", jwtProperty + "authorities-claim-delimiter"),
    BootProperty("3.3", jwtProperty + "principal-claim-name"),
    BootProperty("4.1", jwtProperty + "authorities-claim-expressions"),
    BootProperty("3.1", "starter:spring-boot-starter-oauth2-authorization-server"),
    BootProperty("4.0", "starter:spring-boot-starter-security-oauth2-resource-server"),
    BootProperty("4.0", "starter:spring-boot-starter-security-test"),
)

/** The Spring Boot line before each line in [bootProperties]. */
val bootBefore = mapOf("2.7" to "2.6", "3.1" to "3.0", "3.3" to "3.2", "4.0" to "3.5", "4.1" to "4.0")

/** Dependencies of the Spring Security POMs that examples need on the class path. */
val exampleGroups = listOf("org.springframework", "io.micrometer", "com.nimbusds", "jakarta.servlet", "javax.servlet", "org.jspecify")

val exampleArtifacts = listOf("core", "config", "web", "crypto", "oauth2-core", "oauth2-jose", "oauth2-client", "oauth2-resource-server")

data class Jar(val group: String, val artifact: String, val version: String, val sha256: String) {
    val path: String get() = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar"
}

fun kotlinJar(artifact: String, sha256: String) = Jar("org.jetbrains.kotlin", "kotlin-$artifact", "2.2.21", sha256)

/** The same Kotlin compiler as the junit check. */
val kotlinLibraries = listOf(kotlinJar("stdlib", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"))

val kotlinCompiler = listOf(
    kotlinJar("compiler-embeddable", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
    kotlinJar("script-runtime", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
    kotlinJar("reflect", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"),
    Jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0", "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"),
    Jar("org.jetbrains", "annotations", "13.0", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
)

/** Columns: Security, Last patch, Java, Framework, Spring Boot, Authorization Server. */
fun versionTable(): List<Callable<String>> {
    val tasks = mutableListOf<Callable<String>>()
    for (row in rows(skills.resolve("spring-security-upgrade/SKILL.md"))) {
        if (row.size != 6 || !row[0].matches(Regex("\\d\\.\\d"))) continue
        lines[row[0]] = row[1]
        authorizationServer[row[0]] = row[5]
        tasks += Callable { versionRow(row) }
    }
    if (lines.size < 18) throw IllegalStateException("Version table not found or incomplete: $lines")
    return tasks
}

fun versionRow(row: List<String>): String {
    val line = row[0]
    val patch = row[1]
    val errors = mutableListOf<String>()
    checks.incrementAndGet()
    val jar = download(securityPath("core", patch, ".jar")) ?: return "Spring Security $patch is not on Maven Central"
    val latest = latest("org/springframework/security/spring-security-core", line)
    if (latest != patch) notes += "Note: Spring Security $line has a newer patch than $patch: $latest"

    checks.incrementAndGet()
    ZipFile(jar.toFile()).use { zip ->
        val bytes = zip.getInputStream(zip.getEntry("org/springframework/security/core/Authentication.class")).readAllBytes()
        val java = (((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)) - 44
        if (row[2] != java.toString()) errors += "Spring Security $patch: the table says Java ${row[2]}, but it is compiled for Java $java"
    }

    checks.incrementAndGet()
    val framework = dependency(download(securityPath("core", patch, ".pom"))!!.readText(), "spring-core")
    if (!framework.startsWith(row[3] + ".")) errors += "Spring Security $patch: the table says Framework ${row[3]}, but it declares $framework"

    if (row[4].isNotEmpty()) {
        checks.incrementAndGet()
        val boot = latest("org/springframework/boot/spring-boot-dependencies", row[4])
        val bom = download("org/springframework/boot/spring-boot-dependencies/$boot/spring-boot-dependencies-$boot.pom")!!
        val managed = property(bom.readText(), "spring-security.version")
        if (!managed.startsWith("$line.")) errors += "Spring Boot $boot: the table says Spring Security $line, but it manages $managed"
    }

    val server = row[5]
    if (server.isNotEmpty()) {
        checks.incrementAndGet()
        if (server == "Included") {
            if (download(securityPath("oauth2-authorization-server", patch, ".pom")) == null) {
                errors += "Spring Security $patch has no spring-security-oauth2-authorization-server"
            }
        } else {
            val version = latest("org/springframework/security/spring-security-oauth2-authorization-server", server)
            val security = dependency(download(securityPath("oauth2-authorization-server", version, ".pom"))!!.readText(), "spring-security-config")
            if (!security.startsWith("$line.")) errors += "Spring Authorization Server $version needs Spring Security $security, not $line"
        }
    }
    return errors.joinToString("\n")
}

fun features(): List<Callable<String>> {
    val since = LinkedHashMap<String, String>()
    for (row in rows(skills.resolve("spring-security-code/references/features.md"))) {
        if (row.size == 3 && row[1] in lines) {
            if (since.put(row[0], row[1]) != null) throw IllegalStateException("Two rows in features.md: ${row[0]}")
        }
    }
    val tasks = mutableListOf<Callable<String>>()
    for (probe in featureProbes) {
        val version = since.remove(probe.row)
        tasks += Callable {
            if (version == null) "features.md has no row for the probe ${probe.row}" else compareLines(probe.row, version, true, probe.artifact, probe.what)
        }
    }
    since.keys.forEach { row -> tasks += Callable { "No probe for the row in features.md: $row" } }
    return tasks
}

/** Compares the version with the line before it: there and not before, or before and no longer there. */
fun compareLines(name: String, version: String, added: Boolean, artifact: String, what: String): String {
    checks.incrementAndGet()
    val all = lines.keys.toList()
    val index = all.indexOf(version)
    if (index < 0) return "$name: $version is not in the version table"
    val now = exists(artifact, version, what)
    val earlier = index > 0 && exists(artifact, all[index - 1], what)
    if (now == added && (index == 0 || earlier != added)) return ""
    return "$name: expected ${if (added) "new" else "gone"} in $version, but ${if (index > 0) all[index - 1] else "-"}: $earlier, $version: $now"
}

fun patch(patch: Patch): String {
    checks.incrementAndGet()
    val now = contains(download(securityPath(patch.artifact, patch.version, ".jar"))!!, patch.classes, patch.text)
    val before = contains(download(securityPath(patch.artifact, patch.before, ".jar"))!!, patch.classes, patch.text)
    return if (now && !before) "" else "Expected \"${patch.text}\" from ${patch.version} on, but ${patch.before}: $before, ${patch.version}: $now"
}

fun contains(jar: Path, classes: String, text: String): Boolean = ZipFile(jar.toFile()).use { zip ->
    zip.entries().asSequence().any { entry ->
        entry.name.startsWith(classes) && String(zip.getInputStream(entry).readAllBytes(), Charsets.ISO_8859_1).contains(text)
    }
}

fun bootProperty(property: BootProperty): String {
    checks.incrementAndGet()
    val before = bootBefore.getValue(property.line)
    val now = bootHas(property.line, property.name)
    val earlier = bootHas(before, property.name)
    return if (now && !earlier) "" else "Spring Boot: expected ${property.name} from ${property.line} on, but $before: $earlier, ${property.line}: $now"
}

fun bootHas(line: String, name: String): Boolean {
    val boot = latest("org/springframework/boot/spring-boot-dependencies", line)
    if (name.startsWith("starter:")) {
        val starter = name.removePrefix("starter:")
        return download("org/springframework/boot/$starter/$boot/$starter-$boot.pom") != null
    }
    for (artifact in listOf("spring-boot-autoconfigure", "spring-boot-security-oauth2-resource-server")) {
        val jar = download("org/springframework/boot/$artifact/$boot/$artifact-$boot.jar")
        if (jar != null && contains(jar, "META-INF/spring-configuration-metadata.json", "\"$name\"")) return true
    }
    return false
}

fun exists(artifact: String, line: String, what: String): Boolean {
    val jarPath = jarPath(artifact, line) ?: return false
    val jar = download(jarPath) ?: return false
    if (what == "artifact") return true
    val text = what.split("~", limit = 2)
    val member = text[0].split("#", limit = 2)
    return ZipFile(jar.toFile()).use { zip ->
        val entry = zip.getEntry(member[0].replace('.', '/') + ".class") ?: return false
        val bytes = zip.getInputStream(entry).readAllBytes()
        when {
            text.size == 2 -> String(bytes, Charsets.ISO_8859_1).contains(text[1])
            member.size == 1 -> true
            else -> {
                val prefix = if ("(" in member[1]) member[1] else member[1] + "("
                methods(bytes).any { it.startsWith(prefix) }
            }
        }
    }
}

/** The JAR of an artifact for a Spring Security line, or null if there is none. */
fun jarPath(artifact: String, line: String): String? {
    if (artifact != "sas" || line >= "7.0") {
        val name = if (artifact == "sas") "oauth2-authorization-server" else artifact
        return securityPath(name, lines.getValue(line), ".jar")
    }
    val server = authorizationServer.getValue(line)
    if (server.isEmpty()) return null
    return securityPath("oauth2-authorization-server", latest("org/springframework/security/spring-security-oauth2-authorization-server", server), ".jar")
}

fun securityPath(artifact: String, version: String, extension: String): String {
    val name = "spring-security-$artifact"
    return "org/springframework/security/$name/$version/$name-$version$extension"
}

/** Name and descriptor of each method in a class file, such as with(Lorg/...;)Lorg/...; */
fun methods(bytes: ByteArray): Set<String> {
    val input = DataInputStream(ByteArrayInputStream(bytes))
    input.skipBytes(8)
    val count = input.readUnsignedShort()
    val utf8 = arrayOfNulls<String>(count)
    var i = 1
    while (i < count) {
        when (val tag = input.readUnsignedByte()) {
            1 -> utf8[i] = input.readUTF()
            7, 8, 16, 19, 20 -> input.skipBytes(2)
            15 -> input.skipBytes(3)
            3, 4, 9, 10, 11, 12, 17, 18 -> input.skipBytes(4)
            5, 6 -> {
                input.skipBytes(8)
                i++
            }
            else -> throw IOException("Unknown constant pool tag $tag")
        }
        i++
    }
    input.skipBytes(6)
    input.skipBytes(2 * input.readUnsignedShort())
    val methods = HashSet<String>()
    for (kind in 0 until 2) {
        val members = input.readUnsignedShort()
        repeat(members) {
            input.skipBytes(2)
            val name = utf8[input.readUnsignedShort()]
            val descriptor = utf8[input.readUnsignedShort()]
            if (kind == 1) methods += name + descriptor
            val attributes = input.readUnsignedShort()
            repeat(attributes) {
                input.skipBytes(2)
                input.skipBytes(input.readInt())
            }
        }
    }
    return methods
}

fun examples(): List<Callable<String>> {
    val block = Regex("```(java|kotlin)\\R([ \\t]*// security: (\\d\\.\\d)(?: to (\\d\\.\\d))?\\R.*?)```", RegexOption.DOT_MATCHES_ALL)
    val tasks = mutableListOf<Callable<String>>()
    val files = Files.walk(skills).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        for (match in block.findAll(file.readText())) {
            val kotlin = match.groupValues[1] == "kotlin"
            val code = match.groupValues[2]
            val last = match.groups[4]?.value ?: newest()
            for (line in linkedSetOf(match.groupValues[3], last)) tasks += Callable { compile(file, code, kotlin, line) }
        }
    }
    if (tasks.isEmpty()) throw IllegalStateException("No examples found")
    return tasks
}

fun compile(file: Path, code: String, kotlin: Boolean, line: String): String {
    checks.incrementAndGet()
    if (line !in lines) return "$file: an example names Spring Security $line, which is not in the version table"
    val classPath = classPath(line)
    val work = Files.createTempDirectory(cache, "example")
    val source = work.resolve(if (kotlin) "Example.kt" else "Example.java").also { it.writeText(code) }
    val classes = Files.createDirectory(work.resolve("classes"))
    val problems = if (kotlin) {
        for (jar in kotlinLibraries) classPath += verified(jar).toString()
        compileKotlin(source, classPath.joinToString(File.pathSeparator), classes)
    } else {
        val output = ByteArrayOutputStream()
        val result = ToolProvider.getSystemJavaCompiler().run(
            null, output, output, "--release", if (line.startsWith("5.")) "8" else "17",
            "-Xlint:-options", "-proc:none", "-parameters", "-cp", classPath.joinToString(File.pathSeparator),
            "-d", classes.toString(), source.toString(),
        )
        if (result == 0) "" else output.toString()
    }
    return if (problems.isEmpty()) "" else "$file does not compile with Spring Security $line:\n$problems"
}

val dependencyBlock = Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL)

/** The Spring Security JARs of a line and the dependencies of their POMs that examples need. */
fun classPath(line: String): MutableList<String> {
    val patch = lines.getValue(line)
    val artifacts = exampleArtifacts.toMutableList()
    if (line >= "7.0") artifacts += "oauth2-authorization-server"
    // Spring Security declares the Servlet API as compileOnly, so its POMs do not list it.
    val jars = linkedSetOf(
        when {
            line.startsWith("5.") -> "javax/servlet/javax.servlet-api/4.0.1/javax.servlet-api-4.0.1.jar"
            line.startsWith("6.") -> "jakarta/servlet/jakarta.servlet-api/6.0.0/jakarta.servlet-api-6.0.0.jar"
            else -> "jakarta/servlet/jakarta.servlet-api/6.1.0/jakarta.servlet-api-6.1.0.jar"
        },
    )
    for (artifact in artifacts) {
        val pom = download(securityPath(artifact, patch, ".pom")) ?: continue // Not yet in this version, such as the resource server in 5.0
        jars += securityPath(artifact, patch, ".jar")
        for (dependency in dependencyBlock.findAll(pom.readText())) {
            val xml = dependency.groupValues[1]
            val group = tag(xml, "groupId")
            val version = tag(xml, "version")
            if (group in exampleGroups && version.isNotEmpty() && tag(xml, "scope") != "test") {
                val name = tag(xml, "artifactId")
                jars += "${group.replace('.', '/')}/$name/$version/$name-$version.jar"
            }
        }
    }
    // WebClient examples: spring-webflux of the same Framework version, and the Reactor it declares.
    val web = jars.firstOrNull { it.startsWith("org/springframework/spring-web/") }
    if (web != null) {
        val framework = web.split("/")[3]
        val webflux = "org/springframework/spring-webflux/$framework/spring-webflux-$framework"
        jars += "$webflux.jar"
        val reactor = dependency(download("$webflux.pom")!!.readText(), "reactor-core")
        val reactorPath = "io/projectreactor/reactor-core/$reactor/reactor-core-$reactor"
        jars += "$reactorPath.jar"
        val streams = dependency(download("$reactorPath.pom")!!.readText(), "reactive-streams")
        jars += "org/reactivestreams/reactive-streams/$streams/reactive-streams-$streams.jar"
    }
    return jars.mapTo(mutableListOf()) { jar -> (download(jar) ?: throw IllegalStateException("Not on Maven Central: $jar")).toString() }
}

/** Returns the errors, or an empty string. */
fun compileKotlin(source: Path, classPath: String, classes: Path): String {
    val compiler = kotlinCompiler.map { verified(it).toString() } + verified(kotlinLibraries.first()).toString()
    val log = source.resolveSibling("compiler.txt")
    val process = ProcessBuilder(
        System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-java-parameters", "-jvm-target", "17",
        "-cp", classPath, "-d", classes.toString(), source.toString(),
    ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    if (!process.waitFor(3, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return "No result after 3 minutes"
    }
    return if (process.exitValue() == 0) "" else log.readText()
}

fun verified(jar: Jar): Path {
    val file = download(jar.path)!!
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
    if (HexFormat.of().formatHex(digest) != jar.sha256) {
        Files.delete(file)
        throw IllegalStateException("Wrong SHA-256 for $file")
    }
    return file
}

fun newest(): String = lines.keys.last()

/** The newest release of a line, such as 6.5 or 3.5, from the Maven metadata. Milestones do not count. */
fun latest(artifactPath: String, line: String): String {
    val metadata = download("$artifactPath/maven-metadata.xml", artifactPath.replace('/', '_') + ".xml")!!
    val versions = Regex("<version>(" + Regex.escape(line) + "\\.\\d+(?:\\.RELEASE)?)</version>").findAll(metadata.readText()).map { it.groupValues[1] }
    return versions.maxByOrNull { it.split(".")[2].toInt() } ?: throw IllegalStateException("No release of $line in $artifactPath")
}

fun dependency(pom: String, artifact: String): String {
    for (dependency in dependencyBlock.findAll(pom)) {
        if (tag(dependency.groupValues[1], "artifactId") == artifact) return tag(dependency.groupValues[1], "version")
    }
    throw IllegalStateException("No dependency on $artifact")
}

fun property(pom: String, name: String): String =
    Regex("<" + Regex.escape(name) + ">([^<]+)<").find(pom)?.groupValues?.get(1) ?: throw IllegalStateException("No property $name")

fun tag(xml: String, name: String): String = Regex("<$name>\\s*([^<]*?)\\s*</$name>").find(xml)?.groupValues?.get(1) ?: ""

fun download(path: String): Path? = download(path, path.substringAfterLast('/'))

/** Returns null when Maven Central does not have the file. Metadata is loaded again once a day. */
fun download(path: String, name: String): Path? {
    val target = cache.resolve(name)
    synchronized(locks.computeIfAbsent(path) { Any() }) {
        val metadata = path.endsWith("maven-metadata.xml")
        if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
            return target
        }
        val part = Files.createTempFile(cache, "download", ".part")
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
            if (response.statusCode() == 404) return null
            if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
            return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(part)
        }
    }
}

fun rows(file: Path): List<List<String>> = file.readLines().map { it.trim() }
    .filter { it.startsWith("|") && !it.startsWith("|---") }
    .map { line -> line.substring(1, line.length - 1).split("|").map { it.trim() } }

Files.createDirectories(cache)
val tasks = mutableListOf<Callable<String>>()
tasks += versionTable()
tasks += features()
for (change in changes) tasks += Callable { compareLines("${change.what} in ${change.artifact}", change.version, !change.gone, change.artifact, change.what) }
val newestLine = newest()
for (probe in stillThere) {
    tasks += Callable {
        checks.incrementAndGet()
        if (exists(probe.artifact, newestLine, probe.what)) "" else "${probe.row} is gone in $newestLine: ${probe.what}"
    }
}
for (p in patches) tasks += Callable { patch(p) }
for (property in bootProperties) tasks += Callable { bootProperty(property) }
tasks += examples()
val errors = Executors.newFixedThreadPool(8).use { pool -> pool.invokeAll(tasks).map { it.get() }.filter { it.isNotEmpty() } }
notes.forEach(::println)
errors.forEach(System.err::println)
println("${lines.size} Spring Security versions, ${checks.get()} checks, ${errors.size} errors")
exitProcess(if (errors.isEmpty()) 0 else 1)
