# Caching

A cache in a secured application has two dangers. It gives one user's data to another, and it keeps old security
decisions after the rules or the user changed. Spring Security already caches keys and tokens, under keys that you need
to know.

| What | Who caches it | Key | Trap |
|---|---|---|---|
| Results of methods | The application, `@Cacheable` | Only the parameters | Data of another user, see "Results of methods" |
| `UserDetails` | The application | User name | The second login fails, see "Users" |
| Keys of the identity provider (JWK Set) | `NimbusJwtDecoder`, 5 minutes in memory | URL of the JWK Set | Shared cache cleared, slow or no timeout |
| Tokens for calls to other services | `OAuth2AuthorizedClientService`, in memory without a limit | Registration and principal name | Stale tokens, tokens of another user with the same name |
| Results of the token introspection | Nobody | | Each request calls the identity provider |

## Results of methods

Tested on 5.8.16, 6.5.11 and 7.2.1:

| Code | What really happens |
|---|---|
| `@Cacheable` method that reads the user from the `SecurityContext` | The second user gets the result of the first: the key has no user |
| `@EnableMethodSecurity`, then `@PreAuthorize` with `@Cacheable` | The check runs first, as it should. A refused user gets `AccessDeniedException` |
| `@EnableGlobalMethodSecurity(prePostEnabled = true)`, then `@PreAuthorize` with `@Cacheable` | **The cache answers first.** After an admin called the method, every user gets the result |
| The same with `@EnableGlobalMethodSecurity(prePostEnabled = true, order = 0)` | The check runs first |
| `@PostFilter` on a `@Cacheable` method that returns a list | **The filter removes the elements from the cached list.** After a user's call, the admin gets the shortened list too |

Rules:

- **A cached method gets everything it depends on as a parameter,** also the user or the tenant. It never reads the
  `SecurityContext`, the session or a thread-local. Then the key is complete.
- Check the access before the cache: use `@EnableMethodSecurity`, or set `order = 0` on `@EnableGlobalMethodSecurity`.
- Do not cache what `@PostFilter` or `@PostAuthorize` change or check. Cache a method that the secured method calls.
- Return immutable values from cached methods. A cache in memory returns the same object to every caller.
- Write a test with two users: the first fills the cache, the second must be refused or get their own data.

```java
// security: 5.6
import java.util.Collections;
import java.util.List;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
class Orders {
    private final OrderRepository repository;

    Orders(OrderRepository repository) {
        this.repository = repository;
    }

    /** The user is a parameter, so it is part of the key. Needs @EnableMethodSecurity. */
    @PreAuthorize("#customerId == authentication.name or hasRole('SUPPORT')")
    @Cacheable("orders")
    public List<String> of(String customerId) {
        return Collections.unmodifiableList(repository.findByCustomer(customerId));
    }
}

interface OrderRepository {
    List<String> findByCustomer(String customerId);
}
```

## Users

A login with a password loads the user from the `UserDetailsService`. Spring Security then erases the password from the
returned object. If that object came from a cache, the cached user has no password any more. Tested with a `@Cacheable`
`loadUserByUsername`: the first login works, the second fails. 5.8.16 and 6.5.11 throw `IllegalArgumentException` (500),
7.2.1 answers 401. `CachingUserDetailsService` returns the cached object in the same way.

- Usually, do not cache users for a password login: the password hash costs more than the query.
- If you cache them, turn off the erasure, as the reference documentation (from 6.3) shows. Tested on all three versions:
  both logins work.

  ```java
  // security: 5.0
  import org.springframework.beans.factory.annotation.Autowired;
  import org.springframework.context.annotation.Configuration;
  import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;

  @Configuration
  class KeepCredentialsForCachedUsers {

      @Autowired
      void configure(AuthenticationManagerBuilder builder) {
          builder.eraseCredentials(false);
      }
  }
  ```

- Evict the user when the password, the roles or the account status change, or a locked user can still log in until the
  entry expires.

## Keys of the identity provider

`NimbusJwtDecoder` loads the JWK Set when it first needs it, keeps it for 5 minutes in memory, and loads it again for an
unknown key id. Change it only for a reason:

- **Timeouts.** Up to 6.5, the decoder uses a `RestTemplate` without timeouts: a slow identity provider blocks the request
  threads. 7.0 and 7.1 wait 500 ms, which may be too short across networks. From 7.2, it waits 30 seconds. Set your own.
- **Several instances** may share the keys with `.cache(cache)`, from 5.4. **Give the decoder a cache of its own.** From
  6.5, the decoder calls `cache.invalidate()` for an unknown key id, which clears the whole cache, not only its entry.

```java
// security: 6.2
import java.time.Duration;
import org.springframework.cache.Cache;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestTemplate;

class Decoders {

    /** @param keys a cache used only for these keys, with entries that expire after some minutes */
    static JwtDecoder withTimeouts(String issuer, String jwkSetUri, Cache keys) {
        SimpleClientHttpRequestFactory requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(2));
        requests.setReadTimeout(Duration.ofSeconds(5));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
                .restOperations(new RestTemplate(requests))
                .cache(keys)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer)); // add the audience, see oauth2.md
        return decoder;
    }
}
```

## Tokens for calls to other services

`OAuth2AuthorizedClientManager` keeps each token of an authenticated principal in the `OAuth2AuthorizedClientService`
until 60 seconds before it expires. Spring Boot uses `InMemoryOAuth2AuthorizedClientService`: a map without a limit,
keyed by the client registration and the principal name. The token of a principal that is not authenticated goes into the
HTTP session instead. The traps of each, tested with a real authorization server, are in `oauth2-calls.md`.

- **The principal name is the key.** Tested on 6.5.11 and 7.2.1: a token exchange is done once for each name, not for each
  incoming token. Two users with the same name, such as the same `sub` from two issuers, get the same exchanged token.
  Make principal names unique, see "Principal name" in `oauth2.md`.
- **Client credentials are stored once for each user,** unless you set a fixed principal, and that principal must be
  authenticated: a fixed name alone gets a new token and a new session on every request of a resource server. See
  `oauth2-calls.md`.
- **Memory grows with the number of users** for token exchange and the login. With many users, use
  `JdbcOAuth2AuthorizedClientService` (5.3), or an own service on a cache with a size limit. The database then holds
  tokens: protect it like a password store.
- A token stays valid until it expires, also after the user logged out or lost a role. Keep the lifetime of exchanged
  tokens short at the identity provider.

## Results of the token introspection

With opaque tokens, every request calls the introspection endpoint. A cache saves that time, but a revoked token stays
valid until its entry expires. Add one only if the team accepts that delay, and keep the lifetime short.

```java
// security: 5.2
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import org.springframework.cache.Cache;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;

/** Caches active tokens only, under a hash of the token, and never longer than the token lives. */
final class CachingIntrospector implements OpaqueTokenIntrospector {
    private final OpaqueTokenIntrospector delegate;
    private final Cache cache; // entries expire after at most one minute

    CachingIntrospector(OpaqueTokenIntrospector delegate, Cache cache) {
        this.delegate = delegate;
        this.cache = cache;
    }

    @Override
    public OAuth2AuthenticatedPrincipal introspect(String token) {
        String key = sha256(token);
        OAuth2AuthenticatedPrincipal cached = cache.get(key, OAuth2AuthenticatedPrincipal.class);
        if (cached != null && isActive(cached)) {
            return cached;
        }
        OAuth2AuthenticatedPrincipal principal = delegate.introspect(token); // throws for inactive tokens
        cache.put(key, principal);
        return principal;
    }

    private static boolean isActive(OAuth2AuthenticatedPrincipal principal) {
        Object expiresAt = principal.getAttribute("exp");
        return expiresAt instanceof Instant && Instant.now().isBefore((Instant) expiresAt);
    }

    private static String sha256(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
```

The key is a hash: a cache in Redis then holds no usable tokens.

## HTTP responses

Spring Security sets `Cache-Control: no-cache, no-store, max-age=0, must-revalidate` on every response, unless the
response already has `Cache-Control`, `Expires` or `Pragma`. So when a controller sets its own `Cache-Control` for a
response with user data, Spring Security does not correct it.

- For user data, never use `CacheControl.maxAge(...)` alone, or `cachePublic()`: a proxy or a CDN may give the response
  to other users. Add `cachePrivate()`, or keep the default.
- Static files may be cached: Spring MVC sets `Cache-Control` for them with `spring.web.resources.cache.period`.
