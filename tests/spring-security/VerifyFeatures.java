import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.tools.ToolProvider;

/**
 * Checks the spring-security plugin against the published artifacts. Run from the repository root with JDK 21 or newer:
 * {@code java tests/spring-security/VerifyFeatures.java}
 *
 * <p>It downloads POMs and JARs from Maven Central and keeps them in the temp directory. It only reads them and never runs
 * their code, except the Kotlin compiler, whose SHA-256 it checks.
 *
 * <ul>
 *   <li>The version table in the upgrade skill: the last patch exists, and Java, Spring Framework, Spring Boot and Spring
 *       Authorization Server match the published POMs and class files. A newer patch is reported, not counted as an error.
 *   <li>Every row in features.md has a probe. What the probe looks for exists in the "since" version and not in the one
 *       before.
 *   <li>What the upgrade guides call removed, moved, new or still there really is, also for the patch releases they name.
 *   <li>The Spring Boot properties that the skills name exist from the Spring Boot version they give.
 *   <li>Every Java or Kotlin block in the skills that starts with {@code // security: N} compiles with that version and the
 *       newest one, or with both versions of {@code // security: N to M}.
 * </ul>
 */
class VerifyFeatures {
    static final Path SKILLS = Path.of("plugins/spring-security/skills");
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    static final Path CACHE = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-security");
    static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();
    static final AtomicInteger CHECKS = new AtomicInteger();
    static final List<String> NOTES = Collections.synchronizedList(new ArrayList<>());

    /** Spring Security line, such as 6.5, to its last patch. Read from the version table in the upgrade skill. */
    static final Map<String, String> LINES = new LinkedHashMap<>();

    /** Spring Security line to its Spring Authorization Server line, or "Included". Read from the same table. */
    static final Map<String, String> AUTHORIZATION_SERVER = new LinkedHashMap<>();

    /**
     * {@code artifact} is the part after {@code spring-security-}, or {@code sas} for the authorization server. {@code what} is
     * {@code artifact} (the JAR exists), a class, {@code class#member} (a method of that name), {@code class#member(descriptor}
     * (a method whose descriptor starts like that), or {@code class~text} (the class file contains the text).
     */
    record Probe(String row, String artifact, String what) {}

    static final String CONFIG = "org.springframework.security.config.annotation.web.";
    static final String JWT = "org.springframework.security.oauth2.jwt.";
    static final String RS = "org.springframework.security.oauth2.server.resource.";
    static final String CLIENT = "org.springframework.security.oauth2.client.";
    static final String SAS = "org.springframework.security.oauth2.server.authorization.";

    static final List<Probe> FEATURES = List.of(
            new Probe("`SecurityFilterChain` bean", "config", CONFIG + "configuration.HttpSecurityConfiguration"),
            new Probe("Lambda DSL, `Customizer.withDefaults()`", "config", "org.springframework.security.config.Customizer"),
            new Probe("`authorizeHttpRequests`", "config", CONFIG + "builders.HttpSecurity#authorizeHttpRequests"),
            new Probe("`dispatcherTypeMatchers`", "config", CONFIG + "AbstractRequestMatcherRegistry#dispatcherTypeMatchers"),
            new Probe("`requestMatchers(\"/path\")`", "config",
                    CONFIG + "AbstractRequestMatcherRegistry#requestMatchers([Ljava/lang/String;"),
            new Probe("`securityMatcher`", "config", CONFIG + "builders.HttpSecurity#securityMatcher"),
            new Probe("`with(configurer, customizer)`", "config",
                    "org.springframework.security.config.annotation.AbstractConfiguredSecurityBuilder#with"),
            new Probe("`PathPatternRequestMatcher`", "web",
                    "org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher"),
            new Probe("`redirectToHttps`", "config", CONFIG + "builders.HttpSecurity#redirectToHttps"),
            new Probe("Explicit save of the security context, `requireExplicitSave`", "config",
                    CONFIG + "configurers.SecurityContextConfigurer#requireExplicitSave"),
            new Probe("Micrometer context propagation, `SecurityContextHolderThreadLocalAccessor`", "core",
                    "org.springframework.security.core.context.SecurityContextHolderThreadLocalAccessor"),
            new Probe("`XorCsrfTokenRequestAttributeHandler`", "web",
                    "org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler"),
            new Probe("`csrf.spa()`", "config", CONFIG + "configurers.CsrfConfigurer#spa"),
            new Probe("`AuthorizationManager`, `access(...)` with a lambda", "core",
                    "org.springframework.security.authorization.AuthorizationManager"),
            new Probe("`@EnableMethodSecurity`", "config",
                    "org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity"),
            new Probe("`@AuthorizeReturnObject`, `@HandleAuthorizationDenied`", "core",
                    "org.springframework.security.authorization.method.HandleAuthorizationDenied"),
            new Probe("`RoleHierarchyImpl.withDefaultRolePrefix()`", "core",
                    "org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl#withDefaultRolePrefix"),
            new Probe("Templates in security annotations, `AnnotationTemplateExpressionDefaults`", "core",
                    "org.springframework.security.core.annotation.AnnotationTemplateExpressionDefaults"),
            new Probe("`hasAllAuthorities`", "config",
                    CONFIG + "configurers.AuthorizeHttpRequestsConfigurer$AuthorizedUrl#hasAllAuthorities"),
            new Probe("Multi-factor authentication, `@EnableMultiFactorAuthentication`", "config",
                    "org.springframework.security.config.annotation.authorization.EnableMultiFactorAuthentication"),
            new Probe("`CompromisedPasswordChecker`", "core",
                    "org.springframework.security.authentication.password.CompromisedPasswordChecker"),
            new Probe("One-time token login", "config", CONFIG + "builders.HttpSecurity#oneTimeTokenLogin"),
            new Probe("Account status check for one-time tokens, `setUserDetailsChecker`", "core",
                    "org.springframework.security.authentication.ott.OneTimeTokenAuthenticationProvider#setUserDetailsChecker"),
            new Probe("Passkeys, `webAuthn`", "config", CONFIG + "builders.HttpSecurity#webAuthn"),
            new Probe("JWT resource server, `oauth2ResourceServer`", "config", CONFIG + "builders.HttpSecurity#oauth2ResourceServer"),
            new Probe("Opaque tokens", "oauth2-resource-server", RS + "introspection.OpaqueTokenIntrospector"),
            new Probe("`JwtGrantedAuthoritiesConverter` with claim name and prefix", "oauth2-resource-server",
                    RS + "authentication.JwtGrantedAuthoritiesConverter#setAuthoritiesClaimName"),
            new Probe("`JwtClaimValidator`", "oauth2-jose", JWT + "JwtClaimValidator"),
            new Probe("Several issuers, `JwtIssuerAuthenticationManagerResolver`", "oauth2-resource-server",
                    RS + "authentication.JwtIssuerAuthenticationManagerResolver"),
            new Probe("`JwtAuthenticationConverter.setPrincipalClaimName`", "oauth2-resource-server",
                    RS + "authentication.JwtAuthenticationConverter#setPrincipalClaimName"),
            new Probe("`NimbusJwtDecoder.withIssuerLocation`", "oauth2-jose", JWT + "NimbusJwtDecoder#withIssuerLocation"),
            new Probe("`JwtValidators.createDefaultWithValidators`", "oauth2-jose", JWT + "JwtValidators#createDefaultWithValidators"),
            new Probe("`ExpressionJwtGrantedAuthoritiesConverter`", "oauth2-resource-server",
                    RS + "authentication.ExpressionJwtGrantedAuthoritiesConverter"),
            new Probe("`JwtAudienceValidator`, `JwtTypeValidator`", "oauth2-jose", JWT + "JwtAudienceValidator"),
            new Probe("DPoP-bound access tokens", "oauth2-resource-server", RS + "authentication.DPoPAuthenticationProvider"),
            new Probe("Protected resource metadata", "oauth2-resource-server", RS + "web.OAuth2ProtectedResourceMetadataFilter"),
            new Probe("`RestClientOpaqueTokenIntrospector`", "oauth2-resource-server",
                    RS + "introspection.RestClientOpaqueTokenIntrospector"),
            new Probe("`oauth2Client`, `@RegisteredOAuth2AuthorizedClient`", "oauth2-client",
                    CLIENT + "annotation.RegisteredOAuth2AuthorizedClient"),
            new Probe("`OAuth2AuthorizedClientManager`, client credentials", "oauth2-client", CLIENT + "OAuth2AuthorizedClientManager"),
            new Probe("`JdbcOAuth2AuthorizedClientService`", "oauth2-client", CLIENT + "JdbcOAuth2AuthorizedClientService"),
            new Probe("JWT bearer grant", "oauth2-client", CLIENT + "JwtBearerOAuth2AuthorizedClientProvider"),
            new Probe("`OAuth2AuthorizedClientProvider` beans are used automatically", "config",
                    "org.springframework.security.config.http.OAuth2AuthorizedClientManagerRegistrar"),
            new Probe("OIDC back-channel logout", "config", CONFIG + "builders.HttpSecurity#oidcLogout"),
            new Probe("Token exchange", "oauth2-client", CLIENT + "TokenExchangeOAuth2AuthorizedClientProvider"),
            new Probe("`OAuth2ClientHttpRequestInterceptor` for `RestClient`", "oauth2-client",
                    CLIENT + "web.client.OAuth2ClientHttpRequestInterceptor"),
            new Probe("`RequestAttributePrincipalResolver`", "oauth2-client", CLIENT + "web.client.RequestAttributePrincipalResolver"),
            new Probe("`RestClient...TokenResponseClient`", "oauth2-client",
                    CLIENT + "endpoint.RestClientClientCredentialsTokenResponseClient"),
            new Probe("PKCE for confidential clients, `OAuth2AuthorizationRequestCustomizers.withPkce()`", "oauth2-client",
                    CLIENT + "web.OAuth2AuthorizationRequestCustomizers#withPkce"),
            new Probe("PKCE for confidential clients in the registration, `ClientSettings.requireProofKey`", "oauth2-client",
                    CLIENT + "registration.ClientRegistration$ClientSettings"),
            new Probe("`@ClientRegistrationId` on HTTP service interfaces", "oauth2-client", CLIENT + "annotation.ClientRegistrationId"),
            new Probe("Device authorization grant", "sas", SAS + "authentication.OAuth2DeviceCodeAuthenticationProvider"),
            new Probe("Token exchange grant in the authorization server", "sas",
                    SAS + "authentication.OAuth2TokenExchangeAuthenticationProvider"),
            new Probe("`oauth2AuthorizationServer(...)` in `HttpSecurity`", "config", CONFIG + "builders.HttpSecurity#oauth2AuthorizationServer"),
            new Probe("`NimbusJwtDecoder` with a Spring `Cache` for the JWK Set", "oauth2-jose",
                    JWT + "NimbusJwtDecoder$JwkSetUriJwtDecoderBuilder#cache"),
            new Probe("`CachingUserDetailsService` in `spring-security-core`", "core",
                    "org.springframework.security.authentication.CachingUserDetailsService"),
            new Probe("Kotlin DSL, `http { }`", "config", "org.springframework.security.config.web.servlet.HttpSecurityDsl"),
            new Probe("Kotlin DSL for WebFlux", "config", "org.springframework.security.config.web.server.ServerHttpSecurityDsl"),
            new Probe("`authorizeHttpRequests { }` in Kotlin", "config",
                    "org.springframework.security.config.web.servlet.AuthorizeHttpRequestsDsl"),
            new Probe("Kotlin DSL in the package `config.annotation.web`", "config", CONFIG + "HttpSecurityDsl"),
            new Probe("`with(...)` in Kotlin", "config", CONFIG + "HttpSecurityDsl#with"),
            new Probe("`oidcLogout { }` in Kotlin", "config", CONFIG + "HttpSecurityDsl#oidcLogout"),
            new Probe("`oneTimeTokenLogin { }`, `webAuthn { }` in Kotlin", "config", CONFIG + "HttpSecurityDsl#oneTimeTokenLogin"),
            new Probe("`jwt()`", "test",
                    "org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors#jwt"),
            new Probe("`opaqueToken()`, `oidcLogin()`, `oauth2Login()`, `oauth2Client()`", "test",
                    "org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors#opaqueToken"));

    /** {@code version} is the first Spring Security line without it ({@code gone}) or with it. */
    record Change(boolean gone, String version, String artifact, String what) {}

    static final List<Change> CHANGES = List.of(
            gone("6.0", "config", CONFIG + "configuration.WebSecurityConfigurerAdapter"),
            gone("6.0", "config", CONFIG + "AbstractRequestMatcherRegistry#antMatchers"),
            gone("6.0", "config", CONFIG + "configuration.EnableWebSecurity~Lorg/springframework/context/annotation/Configuration;"),
            gone("6.0", "config", "org.springframework.security.config.web.servlet.HttpSecurityDsl"),
            gone("6.0", "crypto", "org.springframework.security.crypto.password.Pbkdf2PasswordEncoder#<init>()"),
            gone("6.0", "crypto", "org.springframework.security.crypto.scrypt.SCryptPasswordEncoder#<init>()"),
            gone("6.0", "crypto", "org.springframework.security.crypto.argon2.Argon2PasswordEncoder#<init>()"),
            added("5.8", "crypto", "org.springframework.security.crypto.password.Pbkdf2PasswordEncoder#defaultsForSpringSecurity_v5_5"),
            added("5.8", "web", "org.springframework.security.web.access.expression.WebExpressionAuthorizationManager"),
            added("5.8", "web", "org.springframework.security.web.servlet.util.matcher.MvcRequestMatcher$Builder"),
            added("5.8", "web", "org.springframework.security.web.authentication.rememberme.TokenBasedRememberMeServices#setMatchingAlgorithm"),
            added("5.8", "web", "org.springframework.security.web.savedrequest.HttpSessionRequestCache#setMatchingRequestParameterName"),
            added("5.8", "web",
                    "org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler#setRethrowAuthenticationServiceException"),
            added("5.7", "config", CONFIG + "configurers.AuthorizeHttpRequestsConfigurer$AuthorizationManagerRequestMatcherRegistry"
                    + "#shouldFilterAllDispatcherTypes"),
            added("6.5", "oauth2-jose", JWT + "NimbusJwtDecoder$JwkSetUriJwtDecoderBuilder#validateType"),
            gone("7.0", "config", CONFIG + "builders.HttpSecurity#authorizeRequests"),
            gone("7.0", "config", "org.springframework.security.config.annotation.SecurityConfigurerAdapter#and"),
            gone("7.0", "config", CONFIG + "AuthorizeRequestsDsl"),
            gone("7.0", "config", CONFIG + "configurers.AuthorizeHttpRequestsConfigurer$AuthorizationManagerRequestMatcherRegistry"
                    + "#shouldFilterAllDispatcherTypes"),
            gone("7.0", "web", "org.springframework.security.web.util.matcher.AntPathRequestMatcher"),
            gone("7.0", "web", "org.springframework.security.web.servlet.util.matcher.MvcRequestMatcher"),
            gone("7.0", "web", "org.springframework.security.web.PortResolver"),
            gone("7.0", "core", "org.springframework.security.authorization.AuthorizationManager#check"),
            gone("7.0", "core", "org.springframework.security.authorization.method.PrePostTemplateDefaults"),
            gone("7.0", "core", "org.springframework.security.access.AccessDecisionManager"),
            added("7.0", "access", "org.springframework.security.access.AccessDecisionManager"),
            gone("7.0", "oauth2-client", CLIENT + "PasswordOAuth2AuthorizedClientProvider"),
            gone("7.0", "oauth2-client", CLIENT + "endpoint.DefaultClientCredentialsTokenResponseClient"),
            added("7.0", "core", "org.springframework.security.jackson.SecurityJacksonModules"),
            added("7.0", "config", "org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization"
                    + ".OAuth2AuthorizationServerConfigurer"),
            added("7.0", "oauth2-authorization-server", "artifact"));

    static Change gone(String version, String artifact, String what) {
        return new Change(true, version, artifact, what);
    }

    static Change added(String version, String artifact, String what) {
        return new Change(false, version, artifact, what);
    }

    /** What the guides say is still there in the newest version. */
    static final List<Probe> STILL_THERE = List.of(
            new Probe("`apply(...)`", "config", "org.springframework.security.config.annotation.AbstractConfiguredSecurityBuilder#apply"),
            new Probe("`requiresChannel`", "config", CONFIG + "builders.HttpSecurity#requiresChannel"),
            new Probe("`@EnableGlobalMethodSecurity`", "config",
                    "org.springframework.security.config.annotation.method.configuration.EnableGlobalMethodSecurity"),
            new Probe("`SecurityJackson2Modules`", "core", "org.springframework.security.jackson2.SecurityJackson2Modules"),
            new Probe("`PathPatternRequestMatcherBuilderFactoryBean`", "config",
                    "org.springframework.security.config.web.PathPatternRequestMatcherBuilderFactoryBean"));

    /**
     * A behavior that a patch release changed: {@code text} is in a file of {@code version} whose name starts with
     * {@code classes}, and not in {@code before}.
     */
    record Patch(String version, String before, String artifact, String classes, String text) {}

    static final String MATCHERS = "org/springframework/security/config/annotation/web/AbstractRequestMatcherRegistry";
    static final String AMBIGUOUS = "cannot decide whether these patterns are Spring MVC patterns";
    static final String BCRYPT = "org/springframework/security/crypto/bcrypt/BCrypt";
    static final String LONG = "password cannot be more than 72 bytes";

    static final List<Patch> PATCHES = List.of(
            new Patch("5.8.5", "5.8.4", "config", MATCHERS, AMBIGUOUS),
            new Patch("6.0.5", "6.0.4", "config", MATCHERS, AMBIGUOUS),
            new Patch("6.1.2", "6.1.1", "config", MATCHERS, AMBIGUOUS),
            new Patch("6.3.8", "6.3.7", "crypto", BCRYPT, LONG),
            new Patch("6.4.4", "6.4.3", "crypto", BCRYPT, LONG));

    /** A Spring Boot property, or a starter, and the first Spring Boot line that has it. */
    record BootProperty(String line, String name) {}

    static final String JWT_PROPERTY = "spring.security.oauth2.resourceserver.jwt.";

    static final List<BootProperty> BOOT_PROPERTIES = List.of(
            new BootProperty("2.7", JWT_PROPERTY + "audiences"),
            new BootProperty("3.3", JWT_PROPERTY + "authority-prefix"),
            new BootProperty("3.3", JWT_PROPERTY + "authorities-claim-name"),
            new BootProperty("3.3", JWT_PROPERTY + "authorities-claim-delimiter"),
            new BootProperty("3.3", JWT_PROPERTY + "principal-claim-name"),
            new BootProperty("4.1", JWT_PROPERTY + "authorities-claim-expressions"),
            new BootProperty("3.1", "starter:spring-boot-starter-oauth2-authorization-server"),
            new BootProperty("4.0", "starter:spring-boot-starter-security-oauth2-resource-server"),
            new BootProperty("4.0", "starter:spring-boot-starter-security-test"));

    /** The Spring Boot line before each line in {@link #BOOT_PROPERTIES}. */
    static final Map<String, String> BOOT_BEFORE = Map.of("2.7", "2.6", "3.1", "3.0", "3.3", "3.2", "4.0", "3.5", "4.1", "4.0");

    /** Dependencies of the Spring Security POMs that examples need on the class path. */
    static final List<String> EXAMPLE_GROUPS = List.of("org.springframework", "io.micrometer", "com.nimbusds", "jakarta.servlet",
            "javax.servlet", "org.jspecify");

    static final List<String> EXAMPLE_ARTIFACTS = List.of("core", "config", "web", "crypto", "oauth2-core", "oauth2-jose",
            "oauth2-client", "oauth2-resource-server");

    record Jar(String group, String artifact, String version, String sha256) {
        String path() {
            return "%s/%s/%s/%s-%s.jar".formatted(group.replace('.', '/'), artifact, version, artifact, version);
        }
    }

    /** The same Kotlin compiler as the junit check. */
    static final List<Jar> KOTLIN_LIBRARIES = List.of(
            kotlin("stdlib", "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"));

    static final List<Jar> KOTLIN_COMPILER = List.of(
            kotlin("compiler-embeddable", "9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295"),
            kotlin("script-runtime", "2b1519b427b514d1536c1b425674b03fe914af637924028e9959c6625442df51"),
            kotlin("reflect", "44380abf37d245ce5c0f294f43512d1c39a59642bfa463922c74e96877cf49f8"),
            new Jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0",
                    "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5"),
            new Jar("org.jetbrains", "annotations", "13.0", "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"));

    static Jar kotlin(String artifact, String sha256) {
        return new Jar("org.jetbrains.kotlin", "kotlin-" + artifact, "2.2.21", sha256);
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        List<Callable<String>> tasks = new ArrayList<>(versionTable());
        tasks.addAll(features());
        for (Change change : CHANGES) {
            tasks.add(() -> check(change.what + " in " + change.artifact, change.version, !change.gone, change.artifact, change.what));
        }
        String newest = newest();
        for (Probe probe : STILL_THERE) {
            tasks.add(() -> {
                CHECKS.incrementAndGet();
                return exists(probe.artifact, newest, probe.what) ? "" : "%s is gone in %s: %s".formatted(probe.row, newest, probe.what);
            });
        }
        for (Patch patch : PATCHES) {
            tasks.add(() -> patch(patch));
        }
        for (BootProperty property : BOOT_PROPERTIES) {
            tasks.add(() -> bootProperty(property));
        }
        tasks.addAll(examples());
        List<String> errors = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var result : pool.invokeAll(tasks)) {
                String error = result.get();
                if (!error.isEmpty()) {
                    errors.add(error);
                }
            }
        }
        NOTES.forEach(System.out::println);
        errors.forEach(System.err::println);
        System.out.printf("%d Spring Security versions, %d checks, %d errors%n", LINES.size(), CHECKS.get(), errors.size());
        System.exit(errors.isEmpty() ? 0 : 1);
    }

    /** Columns: Security, Last patch, Java, Framework, Spring Boot, Authorization Server. */
    static List<Callable<String>> versionTable() throws IOException {
        List<Callable<String>> tasks = new ArrayList<>();
        for (List<String> row : rows(SKILLS.resolve("spring-security-upgrade/SKILL.md"))) {
            if (row.size() != 6 || !row.get(0).matches("\\d\\.\\d")) {
                continue;
            }
            LINES.put(row.get(0), row.get(1));
            AUTHORIZATION_SERVER.put(row.get(0), row.get(5));
            tasks.add(() -> versionRow(row));
        }
        if (LINES.size() < 18) {
            throw new IllegalStateException("Version table not found or incomplete: " + LINES);
        }
        return tasks;
    }

    static String versionRow(List<String> row) throws Exception {
        String line = row.get(0);
        String patch = row.get(1);
        List<String> errors = new ArrayList<>();
        CHECKS.incrementAndGet();
        Path jar = download(securityPath("core", patch, ".jar"));
        if (jar == null) {
            return "Spring Security %s is not on Maven Central".formatted(patch);
        }
        String latest = latest("org/springframework/security/spring-security-core", line);
        if (!latest.equals(patch)) {
            NOTES.add("Note: Spring Security %s has a newer patch than %s: %s".formatted(line, patch, latest));
        }

        CHECKS.incrementAndGet();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            byte[] bytes = zip.getInputStream(zip.getEntry("org/springframework/security/core/Authentication.class")).readAllBytes();
            int java = ((bytes[6] & 0xff) << 8 | (bytes[7] & 0xff)) - 44;
            if (!row.get(2).equals(String.valueOf(java))) {
                errors.add("Spring Security %s: the table says Java %s, but it is compiled for Java %d".formatted(patch, row.get(2), java));
            }
        }

        CHECKS.incrementAndGet();
        String framework = dependency(Files.readString(download(securityPath("core", patch, ".pom"))), "spring-core");
        if (!framework.startsWith(row.get(3) + ".")) {
            errors.add("Spring Security %s: the table says Framework %s, but it declares %s".formatted(patch, row.get(3), framework));
        }

        if (!row.get(4).isEmpty()) {
            CHECKS.incrementAndGet();
            String boot = latest("org/springframework/boot/spring-boot-dependencies", row.get(4));
            Path bom = download("org/springframework/boot/spring-boot-dependencies/%s/spring-boot-dependencies-%s.pom".formatted(boot, boot));
            String managed = property(Files.readString(bom), "spring-security.version");
            if (!managed.startsWith(line + ".")) {
                errors.add("Spring Boot %s: the table says Spring Security %s, but it manages %s".formatted(boot, line, managed));
            }
        }

        String server = row.get(5);
        if (!server.isEmpty()) {
            CHECKS.incrementAndGet();
            if (server.equals("Included")) {
                if (download(securityPath("oauth2-authorization-server", patch, ".pom")) == null) {
                    errors.add("Spring Security %s has no spring-security-oauth2-authorization-server".formatted(patch));
                }
            } else {
                String version = latest("org/springframework/security/spring-security-oauth2-authorization-server", server);
                String security = dependency(Files.readString(download(securityPath("oauth2-authorization-server", version, ".pom"))),
                        "spring-security-config");
                if (!security.startsWith(line + ".")) {
                    errors.add("Spring Authorization Server %s needs Spring Security %s, not %s".formatted(version, security, line));
                }
            }
        }
        return String.join("\n", errors);
    }

    static List<Callable<String>> features() throws IOException {
        Map<String, String> since = new LinkedHashMap<>();
        for (List<String> row : rows(SKILLS.resolve("spring-security-code/references/features.md"))) {
            if (row.size() == 3 && LINES.containsKey(row.get(1))) {
                if (since.put(row.get(0), row.get(1)) != null) {
                    throw new IllegalStateException("Two rows in features.md: " + row.get(0));
                }
            }
        }
        List<Callable<String>> tasks = new ArrayList<>();
        for (Probe probe : FEATURES) {
            String version = since.remove(probe.row);
            tasks.add(() -> version == null
                    ? "features.md has no row for the probe " + probe.row
                    : check(probe.row, version, true, probe.artifact, probe.what));
        }
        since.keySet().forEach(row -> tasks.add(() -> "No probe for the row in features.md: " + row));
        return tasks;
    }

    /** Compares the version with the line before it: there and not before, or before and no longer there. */
    static String check(String name, String version, boolean added, String artifact, String what) throws Exception {
        CHECKS.incrementAndGet();
        List<String> lines = new ArrayList<>(LINES.keySet());
        int index = lines.indexOf(version);
        if (index < 0) {
            return "%s: %s is not in the version table".formatted(name, version);
        }
        boolean now = exists(artifact, version, what);
        boolean earlier = index > 0 && exists(artifact, lines.get(index - 1), what);
        if (now == added && (index == 0 || earlier != added)) {
            return "";
        }
        return "%s: expected %s in %s, but %s: %s, %s: %s".formatted(name, added ? "new" : "gone", version,
                index > 0 ? lines.get(index - 1) : "-", earlier, version, now);
    }

    static String patch(Patch patch) throws Exception {
        CHECKS.incrementAndGet();
        boolean now = contains(download(securityPath(patch.artifact, patch.version, ".jar")), patch.classes, patch.text);
        boolean before = contains(download(securityPath(patch.artifact, patch.before, ".jar")), patch.classes, patch.text);
        return now && !before ? "" : "Expected \"%s\" from %s on, but %s: %s, %s: %s"
                .formatted(patch.text, patch.version, patch.before, before, patch.version, now);
    }

    static boolean contains(Path jar, String classes, String text) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.getName().startsWith(classes)
                        && new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1).contains(text)) {
                    return true;
                }
            }
        }
        return false;
    }

    static String bootProperty(BootProperty property) throws Exception {
        CHECKS.incrementAndGet();
        boolean now = bootHas(property.line, property.name);
        boolean before = bootHas(BOOT_BEFORE.get(property.line), property.name);
        return now && !before ? "" : "Spring Boot: expected %s from %s on, but %s: %s, %s: %s"
                .formatted(property.name, property.line, BOOT_BEFORE.get(property.line), before, property.line, now);
    }

    static boolean bootHas(String line, String name) throws Exception {
        String boot = latest("org/springframework/boot/spring-boot-dependencies", line);
        if (name.startsWith("starter:")) {
            String starter = name.substring("starter:".length());
            return download("org/springframework/boot/%s/%s/%s-%s.pom".formatted(starter, boot, starter, boot)) != null;
        }
        for (String artifact : List.of("spring-boot-autoconfigure", "spring-boot-security-oauth2-resource-server")) {
            Path jar = download("org/springframework/boot/%s/%s/%s-%s.jar".formatted(artifact, boot, artifact, boot));
            if (jar != null && contains(jar, "META-INF/spring-configuration-metadata.json", "\"" + name + "\"")) {
                return true;
            }
        }
        return false;
    }

    static boolean exists(String artifact, String line, String what) throws Exception {
        String jarPath = jarPath(artifact, line);
        if (jarPath == null) {
            return false;
        }
        Path jar = download(jarPath);
        if (jar == null) {
            return false;
        }
        if (what.equals("artifact")) {
            return true;
        }
        String[] text = what.split("~", 2);
        String[] member = text[0].split("#", 2);
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(member[0].replace('.', '/') + ".class");
            if (entry == null) {
                return false;
            }
            byte[] bytes = zip.getInputStream(entry).readAllBytes();
            if (text.length == 2) {
                return new String(bytes, StandardCharsets.ISO_8859_1).contains(text[1]);
            }
            if (member.length == 1) {
                return true;
            }
            String prefix = member[1].contains("(") ? member[1] : member[1] + "(";
            return methods(bytes).stream().anyMatch(method -> method.startsWith(prefix));
        }
    }

    /** The JAR of an artifact for a Spring Security line, or null if there is none. */
    static String jarPath(String artifact, String line) throws Exception {
        if (!artifact.equals("sas") || line.compareTo("7.0") >= 0) {
            String name = artifact.equals("sas") ? "oauth2-authorization-server" : artifact;
            return securityPath(name, LINES.get(line), ".jar");
        }
        String server = AUTHORIZATION_SERVER.get(line);
        if (server.isEmpty()) {
            return null;
        }
        return securityPath("oauth2-authorization-server",
                latest("org/springframework/security/spring-security-oauth2-authorization-server", server), ".jar");
    }

    static String securityPath(String artifact, String version, String extension) {
        String name = "spring-security-" + artifact;
        return "org/springframework/security/%s/%s/%s-%s%s".formatted(name, version, name, version, extension);
    }

    /** Name and descriptor of each method in a class file, such as {@code with(Lorg/...;)Lorg/...;}. */
    static Set<String> methods(byte[] bytes) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        in.skipBytes(8);
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 5, 6 -> {
                    in.skipBytes(8);
                    i++;
                }
                default -> throw new IOException("Unknown constant pool tag " + tag);
            }
        }
        in.skipBytes(6);
        in.skipBytes(2 * in.readUnsignedShort());
        Set<String> methods = new HashSet<>();
        for (int kind = 0; kind < 2; kind++) {
            int members = in.readUnsignedShort();
            for (int m = 0; m < members; m++) {
                in.skipBytes(2);
                String name = utf8[in.readUnsignedShort()];
                String descriptor = utf8[in.readUnsignedShort()];
                if (kind == 1) {
                    methods.add(name + descriptor);
                }
                int attributes = in.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    in.skipBytes(2);
                    in.skipBytes(in.readInt());
                }
            }
        }
        return methods;
    }

    static List<Callable<String>> examples() throws IOException {
        Pattern block = Pattern.compile("```(java|kotlin)\\R([ \\t]*// security: (\\d\\.\\d)(?: to (\\d\\.\\d))?\\R.*?)```", Pattern.DOTALL);
        List<Callable<String>> tasks = new ArrayList<>();
        try (var files = Files.walk(SKILLS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".md")).toList()) {
                Matcher matcher = block.matcher(Files.readString(file));
                while (matcher.find()) {
                    boolean kotlin = matcher.group(1).equals("kotlin");
                    String code = matcher.group(2);
                    String last = matcher.group(4) == null ? newest() : matcher.group(4);
                    for (String line : new LinkedHashSet<>(List.of(matcher.group(3), last))) {
                        tasks.add(() -> compile(file, code, kotlin, line));
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No examples found");
        }
        return tasks;
    }

    static String compile(Path file, String code, boolean kotlin, String line) throws Exception {
        CHECKS.incrementAndGet();
        if (!LINES.containsKey(line)) {
            return "%s: an example names Spring Security %s, which is not in the version table".formatted(file, line);
        }
        List<String> classPath = classPath(line);
        Path work = Files.createTempDirectory(CACHE, "example");
        Path source = Files.writeString(work.resolve(kotlin ? "Example.kt" : "Example.java"), code);
        Path classes = Files.createDirectory(work.resolve("classes"));
        String problems;
        if (kotlin) {
            for (Jar jar : KOTLIN_LIBRARIES) {
                classPath.add(verified(jar).toString());
            }
            problems = compileKotlin(source, String.join(File.pathSeparator, classPath), classes);
        } else {
            var output = new ByteArrayOutputStream();
            int result = ToolProvider.getSystemJavaCompiler().run(null, output, output, "--release", line.startsWith("5.") ? "8" : "17",
                    "-Xlint:-options", "-proc:none", "-parameters", "-cp", String.join(File.pathSeparator, classPath),
                    "-d", classes.toString(), source.toString());
            problems = result == 0 ? "" : output.toString();
        }
        return problems.isEmpty() ? "" : "%s does not compile with Spring Security %s:%n%s".formatted(file, line, problems);
    }

    /** The Spring Security JARs of a line and the dependencies of their POMs that examples need. */
    static List<String> classPath(String line) throws Exception {
        String patch = LINES.get(line);
        List<String> artifacts = new ArrayList<>(EXAMPLE_ARTIFACTS);
        if (line.compareTo("7.0") >= 0) {
            artifacts.add("oauth2-authorization-server");
        }
        // Spring Security declares the Servlet API as compileOnly, so its POMs do not list it.
        Set<String> jars = new LinkedHashSet<>(List.of(line.startsWith("5.") ? "javax/servlet/javax.servlet-api/4.0.1/javax.servlet-api-4.0.1.jar"
                : line.startsWith("6.") ? "jakarta/servlet/jakarta.servlet-api/6.0.0/jakarta.servlet-api-6.0.0.jar"
                : "jakarta/servlet/jakarta.servlet-api/6.1.0/jakarta.servlet-api-6.1.0.jar"));
        for (String artifact : artifacts) {
            Path pom = download(securityPath(artifact, patch, ".pom"));
            if (pom == null) {
                continue; // Not yet in this version, such as the resource server in 5.0
            }
            jars.add(securityPath(artifact, patch, ".jar"));
            Matcher dependency = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL).matcher(Files.readString(pom));
            while (dependency.find()) {
                String group = tag(dependency.group(1), "groupId");
                String version = tag(dependency.group(1), "version");
                if (EXAMPLE_GROUPS.contains(group) && !version.isEmpty() && !tag(dependency.group(1), "scope").equals("test")) {
                    String name = tag(dependency.group(1), "artifactId");
                    jars.add("%s/%s/%s/%s-%s.jar".formatted(group.replace('.', '/'), name, version, name, version));
                }
            }
        }
        List<String> classPath = new ArrayList<>();
        for (String jar : jars) {
            Path file = download(jar);
            if (file == null) {
                throw new IllegalStateException("Not on Maven Central: " + jar);
            }
            classPath.add(file.toString());
        }
        return classPath;
    }

    /** Returns the errors, or an empty string. */
    static String compileKotlin(Path source, String classPath, Path classes) throws Exception {
        List<String> compiler = new ArrayList<>();
        for (Jar jar : KOTLIN_COMPILER) {
            compiler.add(verified(jar).toString());
        }
        compiler.add(verified(KOTLIN_LIBRARIES.getFirst()).toString());
        Path log = source.resolveSibling("compiler.txt");
        Process process = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx1g", "-cp",
                String.join(File.pathSeparator, compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                "-java-parameters", "-jvm-target", "17", "-cp", classPath, "-d", classes.toString(), source.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(3, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return "No result after 3 minutes";
        }
        return process.exitValue() == 0 ? "" : Files.readString(log);
    }

    static Path verified(Jar jar) throws Exception {
        Path file = download(jar.path());
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        if (!HexFormat.of().formatHex(digest).equals(jar.sha256())) {
            Files.delete(file);
            throw new IllegalStateException("Wrong SHA-256 for " + file);
        }
        return file;
    }

    static String newest() {
        return List.copyOf(LINES.keySet()).getLast();
    }

    /** The newest release of a line, such as 6.5 or 3.5, from the Maven metadata. Milestones do not count. */
    static String latest(String artifactPath, String line) throws Exception {
        Path metadata = download(artifactPath + "/maven-metadata.xml", artifactPath.replace('/', '_') + ".xml");
        Matcher version = Pattern.compile("<version>(" + Pattern.quote(line) + "\\.\\d+(?:\\.RELEASE)?)</version>")
                .matcher(Files.readString(metadata));
        List<String> versions = new ArrayList<>();
        while (version.find()) {
            versions.add(version.group(1));
        }
        return versions.stream().max(Comparator.comparingInt(v -> Integer.parseInt(v.split("\\.")[2])))
                .orElseThrow(() -> new IllegalStateException("No release of " + line + " in " + artifactPath));
    }

    static String dependency(String pom, String artifact) {
        Matcher dependency = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL).matcher(pom);
        while (dependency.find()) {
            if (tag(dependency.group(1), "artifactId").equals(artifact)) {
                return tag(dependency.group(1), "version");
            }
        }
        throw new IllegalStateException("No dependency on " + artifact);
    }

    static String property(String pom, String name) {
        Matcher matcher = Pattern.compile("<" + Pattern.quote(name) + ">([^<]+)<").matcher(pom);
        if (!matcher.find()) {
            throw new IllegalStateException("No property " + name);
        }
        return matcher.group(1);
    }

    static String tag(String xml, String name) {
        Matcher matcher = Pattern.compile("<" + name + ">\\s*([^<]*?)\\s*</" + name + ">").matcher(xml);
        return matcher.find() ? matcher.group(1) : "";
    }

    static Path download(String path) throws Exception {
        return download(path, path.substring(path.lastIndexOf('/') + 1));
    }

    /** Returns null when Maven Central does not have the file. Metadata is loaded again once a day. */
    static Path download(String path, String name) throws Exception {
        Path target = CACHE.resolve(name);
        synchronized (LOCKS.computeIfAbsent(path, key -> new Object())) {
            boolean metadata = path.endsWith("maven-metadata.xml");
            if (Files.exists(target) && (!metadata
                    || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
                return target;
            }
            Path part = Files.createTempFile(CACHE, "download", ".part");
            try {
                var response = HTTP.send(HttpRequest.newBuilder(URI.create(CENTRAL + path)).build(), HttpResponse.BodyHandlers.ofFile(part));
                if (response.statusCode() == 404) {
                    return null;
                }
                if (response.statusCode() != 200) {
                    throw new IOException("HTTP " + response.statusCode() + " for " + path);
                }
                return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(part);
            }
        }
    }

    static List<List<String>> rows(Path file) throws IOException {
        try (var lines = Files.lines(file)) {
            return lines.map(String::strip)
                    .filter(line -> line.startsWith("|") && !line.startsWith("|---"))
                    .map(line -> List.of(line.substring(1, line.length() - 1).split("\\|", -1)).stream().map(String::strip).toList())
                    .toList();
        }
    }
}
