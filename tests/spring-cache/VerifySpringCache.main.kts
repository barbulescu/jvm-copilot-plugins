#!/usr/bin/env kotlin
/*
 * Checks the spring-cache plugin. Run from the repository root with JDK 25:
 * kotlin tests/spring-cache/VerifySpringCache.main.kts
 *
 * It builds Spring Boot projects with Maven, for Spring Boot 3.5 and 4.2, whose tests count how often each cached method
 * really runs: one probe for each row of pitfalls.md, with Caffeine, the simple cache manager, transactions on H2 and
 * Micrometer. The blocks of patterns.md (the ones that start with "// cache:") are built into these projects and run as
 * they are: the Caffeine customizer, the transaction-aware cache manager, the async mode of Spring Boot 3.5, the catalog
 * with its test and the Kotlin service. A Kotlin project runs on Spring Boot 4.2 only: the Kotlin 1.9 of Spring Boot 3.5
 * does not run on JDK 25. It reads with javap and from the JARs what spring-cache-upgrade says moved or went, and checks
 * the versions and every link. Each row of pitfalls.md must have been probed, and its last cell must list where. It needs
 * no Docker. Everything is cached in $TMPDIR/verify-spring-cache, with its own local Maven repository.
 */

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/spring-cache/skills/spring-cache-code")
val codeFile: Path = code.resolve("SKILL.md")
val patternsFile: Path = code.resolve("references/patterns.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val upgradeFile: Path = Path.of("plugins/spring-cache/skills/spring-cache-upgrade/SKILL.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-spring-cache")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
var work: Path = Path.of("")

// The versions that the skills name. For a new version, change them here and in the skills.
val boots = mapOf("3.5" to "3.5.16", "4.2" to "4.2.1")
val caffeines = mapOf("3.5" to "3.2.4", "4.2" to "3.3.1")
val guava = "33.8.0-jre"
val mavenVersion = "3.9.16"

// ---------------------------------------------------------------- the probe projects

/** The probes: a service with one method for each trap, which counts its real calls, and the application contexts. */
val commonMain: Map<String, String> = mapOf(
    "Apps.java" to $$"""
package com.acme.cache;

import java.math.BigDecimal;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The application contexts of the probes. Each test starts the ones it needs. */
public final class Apps {
    private Apps() {
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableCaching
    @Import({Probes.class, SamePackageCaller.class})
    public static class Caching {
    }

    /** The same without @EnableCaching. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({Probes.class, SamePackageCaller.class})
    public static class NoEnableCaching {
    }

    /** A Caffeine cache manager that refuses null values. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableCaching
    @Import({Probes.class, SamePackageCaller.class})
    public static class NoNulls {
        @Bean
        CacheManager cacheManager() {
            CaffeineCacheManager manager = new CaffeineCacheManager();
            manager.setAllowNullValues(false);
            return manager;
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableCaching
    @Import(Prices.class)
    public static class Transactions {
        @Bean
        ApplicationRunner schema(JdbcClient jdbc) {
            return args -> {
                jdbc.sql("create table prices (id bigint primary key, price decimal(10, 2))").update();
                jdbc.sql("insert into prices values (1, ?)").param(new BigDecimal("10.00")).update();
            };
        }
    }

    /** The same with a cache manager that evicts and puts after the commit. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableCaching
    @Import({Prices.class, TransactionAwareCaches.class})
    public static class TransactionAware extends Transactions {
    }
}
""",
    "Calls.java" to $$"""
package com.acme.cache;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** How often each method body really ran. */
public final class Calls {
    private static final Map<String, AtomicInteger> CALLS = new ConcurrentHashMap<>();

    private Calls() {
    }

    public static void count(String name) {
        CALLS.computeIfAbsent(name, key -> new AtomicInteger()).incrementAndGet();
    }

    public static int of(String name) {
        AtomicInteger calls = CALLS.get(name);
        return calls == null ? 0 : calls.get();
    }

    public static void reset() {
        CALLS.clear();
    }
}
""",
    "Model.java" to $$"""
package com.acme.cache;

import java.io.Serializable;
import java.math.BigDecimal;

/** The values and keys of the probes. */
public final class Model {
    private Model() {
    }

    /** Not Serializable, as most records. */
    public record Order(long id, BigDecimal total) {
    }

    public record SerializableOrder(long id, BigDecimal total) implements Serializable {
    }

    /** A key without equals, hashCode and toString. */
    public static final class Criteria {
        private final String text;

        public Criteria(String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    /** The same as a record. */
    public record CriteriaRecord(String text) {
    }
}
""",
    "Prices.java" to $$"""
package com.acme.cache;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Prices in a table, cached, and an update that evicts in its transaction. */
@Service
public class Prices {
    private final JdbcClient jdbc;

    /** The price that another request read while the update was committing. */
    private final AtomicReference<BigDecimal> readDuringCommit = new AtomicReference<>();

    public BigDecimal readDuringCommit() {
        return readDuringCommit.get();
    }

    Prices(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Cacheable("txprices")
    public BigDecimal price(long id) {
        Calls.count("txprice");
        return jdbc.sql("select price from prices where id = ?").param(id).query(BigDecimal.class).single();
    }

    /** Before the commit, another request reads the price, as one would while the commit takes time. */
    @Transactional
    @CacheEvict(value = "txprices", key = "#id")
    public void update(long id, BigDecimal price, Prices self) {
        change(id, price, self);
    }

    /** The same without its own transaction: it joins the transaction of its caller. */
    @CacheEvict(value = "txprices", key = "#id")
    public void updateInCallerTransaction(long id, BigDecimal price, Prices self) {
        change(id, price, self);
    }

    private void change(long id, BigDecimal price, Prices self) {
        jdbc.sql("update prices set price = ? where id = ?").param(price).param(id).update();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                readDuringCommit.set(CompletableFuture.supplyAsync(() -> self.price(id)).join());
            }
        });
    }
}
""",
    "Probes.java" to $$"""
package com.acme.cache;

import com.acme.cache.Model.Criteria;
import com.acme.cache.Model.CriteriaRecord;
import com.acme.cache.Model.Order;
import com.acme.cache.Model.SerializableOrder;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** One method for each trap. Each counts its real calls. */
@Service
public class Probes {

    @Cacheable("orders")
    public Order order(long id) {
        Calls.count("order");
        return new Order(id, BigDecimal.TEN);
    }

    /** Saves an order: the default key is made of both parameters, not of the id. */
    @CacheEvict("orders")
    public void save(long id, Order order) {
        Calls.count("save");
    }

    @CacheEvict(value = "orders", key = "#id")
    public void saveById(long id, Order order) {
        Calls.count("saveById");
    }

    @Cacheable("serializable")
    public SerializableOrder serializableOrder(long id) {
        Calls.count("serializableOrder");
        return new SerializableOrder(id, BigDecimal.TEN);
    }

    /** Calls a cached method of the same class. */
    public String selfCall(long id) {
        return plain(id) + plain(id);
    }

    @Cacheable("plain")
    public String plain(long id) {
        Calls.count("plain");
        return "plain " + id;
    }

    @Cacheable("final")
    public final String finalMethod(long id) {
        Calls.count("finalMethod");
        return "final " + id;
    }

    @Cacheable("package")
    String packageMethod(long id) {
        Calls.count("packageMethod");
        return "package " + id;
    }

    // Two methods, one cache, the same parameters
    @Cacheable("collide")
    public Order collideOrder(long id) {
        Calls.count("collideOrder");
        return new Order(id, BigDecimal.ONE);
    }

    @Cacheable("collide")
    public String collideName(long id) {
        Calls.count("collideName");
        return "name " + id;
    }

    @Cacheable("noargs")
    public String first() {
        Calls.count("first");
        return "first";
    }

    @Cacheable("noargs")
    public String second() {
        Calls.count("second");
        return "second";
    }

    @Cacheable("nulls")
    public String missing(long id) {
        Calls.count("missing");
        return null;
    }

    @Cacheable(value = "nulls", unless = "#result == null")
    public String missingUnless(long id) {
        Calls.count("missingUnless");
        return null;
    }

    @Cacheable(value = "optional", unless = "#result == null")
    public Optional<String> maybe(long id) {
        Calls.count("maybe");
        return Optional.empty();
    }

    @Cacheable("lists")
    public List<String> tags(long id) {
        Calls.count("tags");
        return new ArrayList<>(List.of("a", "b"));
    }

    @Cacheable("slow")
    public String slow(long id) {
        Calls.count("slow");
        sleep(300);
        return "slow " + id;
    }

    @Cacheable(value = "slow", sync = true)
    public String slowSync(long id) {
        Calls.count("slowSync");
        sleep(300);
        return "slow " + id;
    }

    @Cacheable(value = "plain", sync = true, unless = "#result == null")
    public String syncUnless(long id) {
        Calls.count("syncUnless");
        return "x";
    }

    @Cacheable("prices")
    public BigDecimal price(long id) {
        Calls.count("price");
        return BigDecimal.TEN;
    }

    /** Returns whether it changed, and puts that into the cache of the prices. */
    @CachePut(value = "prices", key = "#id")
    public boolean updatePrice(long id, BigDecimal price) {
        Calls.count("updatePrice");
        return true;
    }

    @Cacheable("search")
    public List<String> search(Criteria criteria) {
        Calls.count("search");
        return List.of(criteria.text());
    }

    @Cacheable("search")
    public List<String> searchRecord(CriteriaRecord criteria) {
        Calls.count("searchRecord");
        return List.of(criteria.text());
    }

    @Cacheable("unlisted")
    public String unlisted(long id) {
        Calls.count("unlisted");
        return "unlisted";
    }

    @Cacheable("future")
    public CompletableFuture<String> future(long id) {
        Calls.count("future");
        return CompletableFuture.completedFuture("future " + id);
    }

    @Cacheable("mono")
    public Mono<String> mono(long id) {
        Calls.count("mono");
        return Mono.just("mono " + id);
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
""",
    "SamePackageCaller.java" to $$"""
package com.acme.cache;

import org.springframework.stereotype.Component;

/** Calls the package-private cached method from another bean. */
@Component
public class SamePackageCaller {
    private final Probes probes;

    SamePackageCaller(Probes probes) {
        this.probes = probes;
    }

    public String call(long id) {
        return probes.packageMethod(id);
    }
}
""",
)

/** Spring Boot 4.2 sets the async mode with a property; Spring Boot 3.5 gets the block of patterns.md. */
val boot42Main: Map<String, String> = mapOf(
    "AsyncCaffeine.java" to $$"""
package com.acme.cache;

import org.springframework.context.annotation.Configuration;

/** Spring Boot 4.2 sets the async mode with spring.cache.caffeine.cache-mode=async. */
@Configuration(proxyBeanMethods = false)
public class AsyncCaffeine {
}
""",
)

/** The tests that print "PROBE name: result". */
val commonTest: Map<String, String> = mapOf(
    "CacheProbesTest.java" to $$"""
package com.acme.cache;

import com.acme.cache.Model.Criteria;
import com.acme.cache.Model.CriteriaRecord;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Prints PROBE name: result for each trap. */
class CacheProbesTest {
    static final String CAFFEINE_NAMES = "orders,serializable,plain,final,package,collide,noargs,nulls,optional,lists,slow,prices,search,future,mono";

    static void probe(String name, Callable<Object> probe) {
        String result;
        try {
            result = String.valueOf(probe.call());
        } catch (Throwable e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            result = "exception " + e.getClass().getSimpleName() + " / " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        System.out.println("PROBE " + name + ": " + result.replace('\n', ' '));
    }

    static ConfigurableApplicationContext start(Map<String, Object> properties, Class<?>... sources) {
        Map<String, Object> all = new HashMap<>(properties);
        all.put("spring.config.name", "none");
        all.put("spring.main.banner-mode", "off");
        all.put("logging.level.root", "WARN");
        all.putIfAbsent("spring.cache.type", "simple");
        return new SpringApplicationBuilder(sources).web(WebApplicationType.NONE).properties(all).run();
    }

    /** Calls twice and gives the number of real calls, or the exception. */
    static Object twice(String counter, Callable<Object> call) throws Exception {
        call.call();
        call.call();
        return "calls=" + Calls.of(counter);
    }

    /** Calls from n threads at once. */
    static int parallel(int threads, Callable<Object> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Object>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return call.call();
            }));
        }
        go.countDown();
        for (Future<Object> result : results) {
            result.get();
        }
        pool.shutdown();
        return threads;
    }

    static double hits(ConfigurableApplicationContext context, String cache) {
        FunctionCounter counter = context.getBean(MeterRegistry.class).find("cache.gets").tags("cache", cache, "result", "hit").functionCounter();
        return counter == null ? -1 : counter.count();
    }

    /** The traps that every cache has, with the name of the context as a prefix. */
    static void common(String prefix, ConfigurableApplicationContext context) throws Exception {
        Probes probes = context.getBean(Probes.class);
        Calls.reset();
        probe(prefix + "-twice", () -> twice("order", () -> probes.order(1)));
        probe(prefix + "-nulls", () -> twice("missing", () -> probes.missing(1)));
        probe(prefix + "-nulls-unless", () -> twice("missingUnless", () -> probes.missingUnless(2)));
        probe(prefix + "-optional-unless", () -> twice("maybe", () -> probes.maybe(1)));
        probe(prefix + "-mutable", () -> {
            probes.tags(1).add("c");
            return "size=" + probes.tags(1).size();
        });
        probe(prefix + "-key-without-equals", () -> twice("search", () -> probes.search(new Criteria("x"))));
        probe(prefix + "-key-record", () -> twice("searchRecord", () -> probes.searchRecord(new CriteriaRecord("x"))));
        probe(prefix + "-stampede", () -> parallel(8, () -> probes.slow(1)) + " threads, calls=" + Calls.of("slow"));
        probe(prefix + "-stampede-sync", () -> parallel(8, () -> probes.slowSync(2)) + " threads, calls=" + Calls.of("slowSync"));
        probe(prefix + "-future", () -> twice("future", () -> probes.future(1).join()));
        probe(prefix + "-mono", () -> twice("mono", () -> probes.mono(1).block()));
    }

    @Test
    void local() throws Exception {
        try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine",
                "spring.cache.cache-names", CAFFEINE_NAMES, "spring.cache.caffeine.spec", "maximumSize=1000"), Apps.Caching.class)) {
            Probes probes = context.getBean(Probes.class);
            common("caffeine", context);
            probe("caffeine-metrics-without-record-stats", () -> "hits=" + hits(context, "orders"));
            probe("self-call", () -> {
                probes.selfCall(1);
                return "calls=" + Calls.of("plain");
            });
            probe("final-method", () -> twice("finalMethod", () -> probes.finalMethod(1)));
            probe("package-method", () -> twice("packageMethod", () -> context.getBean(SamePackageCaller.class).call(1)));
            probe("collide", () -> {
                probes.collideOrder(1);
                return probes.collideName(1);
            });
            probe("no-args", () -> probes.first() + "," + probes.second());
            probe("sync-unless", () -> probes.syncUnless(1));
            probe("cache-put-other-type", () -> {
                probes.price(1);
                probes.updatePrice(1, BigDecimal.ONE);
                BigDecimal price = probes.price(1);
                return "price=" + price;
            });
            probe("caffeine-unlisted-cache", () -> probes.unlisted(1));
            probe("evict-default-key", () -> {
                Calls.reset();
                probes.order(3);
                probes.save(3, probes.order(3));
                probes.order(3);
                return "calls=" + Calls.of("order");
            });
            probe("evict-key-id", () -> {
                Calls.reset();
                probes.order(4);
                probes.saveById(4, probes.order(4));
                probes.order(4);
                return "calls=" + Calls.of("order");
            });
        }
        try (ConfigurableApplicationContext first = start(Map.of("spring.cache.type", "caffeine"), Apps.Caching.class);
                ConfigurableApplicationContext second = start(Map.of("spring.cache.type", "caffeine"), Apps.Caching.class)) {
            probe("two-instances-evict", () -> {
                Calls.reset();
                Probes a = first.getBean(Probes.class);
                Probes b = second.getBean(Probes.class);
                a.order(5);
                b.order(5);
                a.saveById(5, a.order(5));
                a.order(5);
                b.order(5);
                return "calls=" + Calls.of("order");
            });
        }
        for (String spec : List.of("maximumSize=100,weakKeys", "maximumSize=100")) {
            try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine", "spring.cache.caffeine.spec", spec), Apps.Caching.class)) {
                Probes probes = context.getBean(Probes.class);
                String name = spec.contains("weakKeys") ? "caffeine-weak-keys" : "caffeine-strong-keys";
                probe(name + "-small-id", () -> {
                    Calls.reset();
                    return twice("order", () -> probes.order(7));
                });
                probe(name + "-large-id", () -> {
                    Calls.reset();
                    return twice("order", () -> probes.order(70_000));
                });
            }
        }
        probe("caffeine-refresh-without-loader", () -> {
            try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine",
                    "spring.cache.caffeine.spec", "maximumSize=100,refreshAfterWrite=1m"), Apps.Caching.class)) {
                return context.getBean(Probes.class).order(1);
            }
        });
        try (ConfigurableApplicationContext context = start(Map.of(), Apps.NoNulls.class)) {
            Probes probes = context.getBean(Probes.class);
            probe("caffeine-no-nulls", () -> probes.missing(1));
            probe("caffeine-no-nulls-unless", () -> {
                Calls.reset();
                return twice("missingUnless", () -> probes.missingUnless(1));
            });
        }
        try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine",
                "spring.cache.caffeine.spec", "maximumSize=1000,expireAfterWrite=5m,recordStats"), Apps.Caching.class, CaffeineCaches.class)) {
            Probes probes = context.getBean(Probes.class);
            probes.price(1);
            probes.price(1);
            probe("caffeine-metrics-record-stats", () -> "hits=" + hits(context, "prices"));
            probe("caffeine-metrics-cache-created-on-demand", () -> {
                probes.plain(1);
                probes.plain(1);
                return "hits=" + hits(context, "plain");
            });
            probe("caffeine-metrics-registrar", () -> {
                boolean bound = Line.bind(context, "plain");
                probes.plain(1);
                return "bound=" + bound + " hits=" + hits(context, "plain");
            });
            probe("caffeine-custom-cache-ttl", () -> ((CaffeineCache) context.getBean(CacheManager.class).getCache("prices"))
                    .getNativeCache().policy().expireAfterWrite().map(e -> e.getExpiresAfter().toString()).orElse("none"));
            probe("caffeine-spec-ttl-of-others", () -> ((CaffeineCache) context.getBean(CacheManager.class).getCache("plain"))
                    .getNativeCache().policy().expireAfterWrite().map(e -> e.getExpiresAfter().toString()).orElse("none"));
        }
        Map<String, Object> async = new HashMap<>(Line.ASYNC);
        async.put("spring.cache.type", "caffeine");
        try (ConfigurableApplicationContext context = start(async, Apps.Caching.class, AsyncCaffeine.class)) {
            Probes probes = context.getBean(Probes.class);
            Calls.reset();
            probe("caffeine-async-future", () -> twice("future", () -> probes.future(1).join()));
            probe("caffeine-async-mono", () -> twice("mono", () -> probes.mono(1).block()));
            probe("caffeine-async-plain-method", () -> twice("order", () -> probes.order(1)));
        }
        try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine", "spring.cache.caffeine.cache-mode", "async"), Apps.Caching.class)) {
            Calls.reset();
            probe("caffeine-cache-mode-property", () -> twice("future", () -> context.getBean(Probes.class).future(1).join()));
        }
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(Apps.Caching.class).web(WebApplicationType.NONE)
                .properties(Map.of("spring.main.banner-mode", "off", "logging.level.root", "WARN")).run()) {
            probe("auto-detected", () -> context.getBean(CacheManager.class).getClass().getSimpleName());
        }
        try (ConfigurableApplicationContext context = start(Map.of(), Apps.Caching.class)) {
            common("simple", context);
            probe("simple-cache-manager", () -> context.getBean(CacheManager.class).getClass().getSimpleName());
        }
        try (ConfigurableApplicationContext context = start(Map.of("spring.cache.cache-names", "orders"), Apps.Caching.class)) {
            probe("simple-unlisted-cache", () -> context.getBean(Probes.class).unlisted(1));
        }
        try (ConfigurableApplicationContext context = start(Map.of(), Apps.NoEnableCaching.class)) {
            Calls.reset();
            probe("no-enable-caching", () -> twice("order", () -> context.getBean(Probes.class).order(1)));
        }
        try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "none"), Apps.Caching.class)) {
            Calls.reset();
            probe("type-none", () -> twice("order", () -> context.getBean(Probes.class).order(1)));
        }
    }

    @Test
    void transactions() throws Exception {
        for (Class<?> app : List.of(Apps.Transactions.class, Apps.TransactionAware.class)) {
            try (ConfigurableApplicationContext context = start(Map.of("spring.cache.type", "caffeine"), app)) {
                Prices prices = context.getBean(Prices.class);
                String suffix = app == Apps.Transactions.class ? "" : "-transaction-aware";
                prices.price(1);
                prices.update(1, new BigDecimal("20.00"), prices);
                probe("tx-evict-same-method" + suffix, () -> "during-commit=" + prices.readDuringCommit() + " after=" + prices.price(1));
                TransactionTemplate transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
                transaction.executeWithoutResult(status -> prices.updateInCallerTransaction(1, new BigDecimal("30.00"), prices));
                probe("tx-evict-outer" + suffix, () -> "during-commit=" + prices.readDuringCommit() + " after=" + prices.price(1));
                probe("tx-metrics" + suffix, () -> context.getBean(MeterRegistry.class).find("cache.gets").tags("cache", "prices").functionCounters().size());
            }
        }
    }
}
""",
    "SharedContextTest.java" to $$"""
package com.acme.cache;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** The application context, and so the caches, are shared by the test methods and the test classes with the same setup. */
@SpringBootTest(classes = Apps.Caching.class, properties = "spring.cache.type=caffeine")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SharedContextTest {
    @Autowired
    Probes probes;

    @Test
    @Order(1)
    void first() {
        Calls.reset();
        probes.order(42);
    }

    @Test
    @Order(2)
    void second() {
        Calls.reset();
        probes.order(42);
        System.out.println("PROBE shared-context-second-test: calls=" + Calls.of("order"));
    }
}
""",
)

/** What differs in the tests on Spring Boot 3.5. */
val boot35Test: Map<String, String> = mapOf(
    "Line.java" to $$"""
package com.acme.cache;

import java.util.Map;
import org.springframework.boot.actuate.metrics.cache.CacheMetricsRegistrar;
import org.springframework.cache.CacheManager;
import org.springframework.context.ConfigurableApplicationContext;

/** What differs on Spring Boot 3.5. */
final class Line {
    static final Map<String, Object> ASYNC = Map.of();

    private Line() {
    }

    /** Metrics for a cache that was created after the start. */
    static boolean bind(ConfigurableApplicationContext context, String cache) {
        return context.getBean(CacheMetricsRegistrar.class).bindCacheToRegistry(context.getBean(CacheManager.class).getCache(cache));
    }
}
""",
    "NoCacheTest.java" to $$"""
package com.acme.cache;

import org.springframework.boot.test.autoconfigure.core.AutoConfigureCache;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;

/** @AutoConfigureCache turns caching off for the test, even with spring.cache.type=caffeine. */
@SpringBootTest(classes = Apps.Caching.class, properties = "spring.cache.type=caffeine")
@AutoConfigureCache
class NoCacheTest {
    @Autowired
    Probes probes;

    @Autowired
    CacheManager cacheManager;

    @Test
    void noCache() {
        Calls.reset();
        probes.order(43);
        probes.order(43);
        System.out.println("PROBE auto-configure-cache: " + cacheManager.getClass().getSimpleName() + " calls=" + Calls.of("order"));
    }
}
""",
)

/** What differs in the tests on Spring Boot 4.2. */
val boot42Test: Map<String, String> = mapOf(
    "Line.java" to $$"""
package com.acme.cache;

import java.util.Map;
import org.springframework.boot.cache.metrics.CacheMetricsRegistrar;
import org.springframework.cache.CacheManager;
import org.springframework.context.ConfigurableApplicationContext;

/** What differs on Spring Boot 4.2. */
final class Line {
    static final Map<String, Object> ASYNC = Map.of("spring.cache.caffeine.cache-mode", "async");

    private Line() {
    }

    /** Metrics for a cache that was created after the start. */
    static boolean bind(ConfigurableApplicationContext context, String cache) {
        return context.getBean(CacheMetricsRegistrar.class).bindCacheToRegistry(context.getBean(CacheManager.class).getCache(cache));
    }
}
""",
    "NoCacheTest.java" to $$"""
package com.acme.cache;

import org.springframework.boot.cache.test.autoconfigure.AutoConfigureCache;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;

/** @AutoConfigureCache turns caching off for the test, even with spring.cache.type=caffeine. */
@SpringBootTest(classes = Apps.Caching.class, properties = "spring.cache.type=caffeine")
@AutoConfigureCache
class NoCacheTest {
    @Autowired
    Probes probes;

    @Autowired
    CacheManager cacheManager;

    @Test
    void noCache() {
        Calls.reset();
        probes.order(43);
        probes.order(43);
        System.out.println("PROBE auto-configure-cache: " + cacheManager.getClass().getSimpleName() + " calls=" + Calls.of("order"));
    }
}
""",
)

/** What the catalog of patterns.md needs: the application, the product and the client of the other service. */
val shopMain: Map<String, String> = mapOf(
    "Product.java" to $$"""
public record Product(long id, String name) {
}
""",
    "ProductClient.java" to $$"""
import java.math.BigDecimal;

/** The other service. */
public interface ProductClient {
    Product find(long id);

    Product save(Product product);

    void delete(long id);

    BigDecimal price(long id);
}
""",
    "ShopApplication.java" to $$"""
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;

@SpringBootApplication
@EnableCaching
public class ShopApplication {
}
""",
)

/** Kotlin probes: a suspend function and a plain one, and the application. */
val kotlinMain = $$"""
package com.acme.cache

import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.cache.annotation.Cacheable
import org.springframework.cache.annotation.EnableCaching
import org.springframework.context.annotation.Import
import org.springframework.stereotype.Service

object Calls {
    val rate = AtomicInteger()
    val plain = AtomicInteger()
    val client = AtomicInteger()
}

@Service
class Rates {
    @Cacheable("rates")
    suspend fun rate(currency: String): BigDecimal {
        Calls.rate.incrementAndGet()
        delay(10)
        return BigDecimal.ONE
    }

    @Cacheable("plain")
    fun plain(currency: String): BigDecimal {
        Calls.plain.incrementAndGet()
        return BigDecimal.TEN
    }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableCaching
@Import(Rates::class, ExchangeRates::class)
class RatesApp {
    @org.springframework.context.annotation.Bean
    fun rateClient() = object : RateClient {
        override suspend fun rate(currency: String): BigDecimal {
            Calls.client.incrementAndGet()
            return BigDecimal("0.95")
        }
    }
}
"""

/** The Kotlin test that prints the probes. */
val kotlinTest = $$"""
package com.acme.cache

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder

class RatesTest {
    private fun probe(name: String, properties: Map<String, Any>, block: suspend (Rates) -> Any) {
        val result = try {
            SpringApplicationBuilder(RatesApp::class.java).web(WebApplicationType.NONE)
                .properties(properties + mapOf("spring.main.banner-mode" to "off", "logging.level.root" to "WARN")).run().use { context ->
                    Calls.rate.set(0)
                    Calls.plain.set(0)
                    SpringContext.manager = context.getBean(org.springframework.cache.CacheManager::class.java)
                    SpringContext.context = context
                    runBlocking { block(context.getBean(Rates::class.java)) }
                }
        } catch (e: Throwable) {
            var cause: Throwable = e
            while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
            "exception ${e.javaClass.simpleName} / ${cause.javaClass.simpleName}: ${cause.message}"
        }
        println("PROBE $name: ${result.toString().replace('\n', ' ')}")
    }

    @Test
    fun probes() {
        val twice: suspend (Rates) -> Any = { rates ->
            rates.rate("CHF")
            rates.rate("CHF")
            "calls=${Calls.rate.get()}"
        }
        probe("kotlin-suspend-stored", mapOf("spring.cache.type" to "caffeine")) { rates ->
            rates.rate("CHF")
            val cache = SpringContext.manager!!.getCache("rates") as org.springframework.cache.caffeine.CaffeineCache
            cache.nativeCache.asMap().entries.joinToString { "${it.key}=${it.value.javaClass.name}" }
        }
        probe("kotlin-suspend-caffeine", mapOf("spring.cache.type" to "caffeine"), twice)
        probe("kotlin-suspend-caffeine-async", mapOf("spring.cache.type" to "caffeine", "spring.cache.caffeine.cache-mode" to "async"), twice)
        probe("kotlin-suspend-simple", mapOf("spring.cache.type" to "simple"), twice)
        probe("kotlin-doc", mapOf("spring.cache.type" to "caffeine")) { _ ->
            val rates = SpringContext.context!!.getBean(ExchangeRates::class.java)
            Calls.client.set(0)
            rates.rate("EUR")
            rates.rate("EUR")
            rates.rate("USD")
            "calls=${Calls.client.get()}"
        }
        probe("kotlin-plain", mapOf("spring.cache.type" to "caffeine")) { rates ->
            rates.plain("CHF")
            rates.plain("CHF")
            "calls=${Calls.plain.get()}"
        }
    }
}

object SpringContext {
    var manager: org.springframework.cache.CacheManager? = null
    var context: org.springframework.context.ApplicationContext? = null
}
"""

/** A service with key = "#id" and "#p0", compiled without -parameters. */
val noParamsMain: Map<String, String> = mapOf(
    "Orders.java" to $$"""
package com.acme.cache;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

@Service
public class Orders {
    public static final AtomicInteger CALLS = new AtomicInteger();

    @Cacheable(value = "orders", key = "#id")
    public String byName(long id) {
        CALLS.incrementAndGet();
        return "order " + id;
    }

    @Cacheable(value = "orders2", key = "#p0")
    public String byIndex(long id) {
        CALLS.incrementAndGet();
        return "order " + id;
    }
}
""",
    "OrdersApp.java" to $$"""
package com.acme.cache;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Import;

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableCaching
@Import(Orders.class)
public class OrdersApp {
}
""",
)

/** Its test. */
val noParamsTest: Map<String, String> = mapOf(
    "OrdersTest.java" to $$"""
package com.acme.cache;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class OrdersTest {
    @Test
    void probes() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(OrdersApp.class).web(WebApplicationType.NONE)
                .properties(Map.of("logging.level.root", "WARN")).run()) {
            System.out.println("PROBE no-caffeine: " + context.getBean(org.springframework.cache.CacheManager.class).getClass().getSimpleName());
            Orders orders = context.getBean(Orders.class);
            String byName;
            try {
                byName = orders.byName(1) + "," + orders.byName(2);
            } catch (RuntimeException e) {
                byName = "exception " + e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            System.out.println("PROBE parameter-name-key: " + byName.replace('\n', ' '));
            Orders.CALLS.set(0);
            orders.byIndex(1);
            orders.byIndex(1);
            System.out.println("PROBE parameter-index-key: " + orders.byIndex(2) + " calls=" + Orders.CALLS.get());
        }
    }
}
""",
)

fun dependency(artifact: String, scope: String = "", group: String = "org.springframework.boot") =
    "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>${if (scope.isEmpty()) "" else "<scope>$scope</scope>"}</dependency>"

fun pom(line: String, dependencies: List<String>, build: String = "") = """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>${boots.getValue(line)}</version><relativePath/></parent>
  <groupId>com.acme</groupId>
  <artifactId>cache</artifactId>
  <version>1.0</version>
  <properties><java.version>25</java.version></properties>
  <dependencies>
${dependencies.joinToString("\n") { "    $it" }}
  </dependencies>
  <build>$build</build>
</project>
""".trimStart()

val caffeineDependency = dependency("caffeine", group = "com.github.ben-manes.caffeine")

fun testStarter(line: String) = dependency(if (line == "4.2") "spring-boot-starter-cache-test" else "spring-boot-starter-test", "test")

/** The doc's spec, for every cache that has no settings of its own. */
fun docSpec(): String = Regex("^spring\\.cache\\.caffeine\\.spec=(.+)$", RegexOption.MULTILINE).find(read(patternsFile))?.groupValues?.get(1)?.trim() ?: "none"

fun javaFiles(base: String, packageName: String, sources: Map<String, String>): Map<String, String> =
    sources.mapKeys { "$base/${packageName.replace('.', '/')}/${it.key}" }.mapValues { (_, raw) -> raw.trimStart().let { if (it.startsWith("package ")) it else "package $packageName;\n\n$it" } }

fun probeProject(line: String): Result {
    val patterns = read(patternsFile)
    val caffeineCaches = code(patterns, "// cache: caffeine", "java").let {
        if (line == "3.5") it.replace("org.springframework.boot.cache.autoconfigure.CacheManagerCustomizer", "org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer") else it
    }
    val main = commonMain + (if (line == "4.2") boot42Main else mapOf("AsyncCaffeine.java" to code(patterns, "// cache: async on Spring Boot 3.5", "java"))) +
        mapOf("CaffeineCaches.java" to caffeineCaches, "TransactionAwareCaches.java" to code(patterns, "// cache: transaction-aware", "java"))
    val test = commonTest.mapValues { (name, text) -> if (name == "CacheProbesTest.java") text.replace("maximumSize=1000,expireAfterWrite=5m,recordStats", docSpec()) else text } +
        (if (line == "4.2") boot42Test else boot35Test)
    val files = LinkedHashMap<String, String>()
    files["pom.xml"] = pom(line, listOf(
        dependency("spring-boot-starter-cache"), dependency("spring-boot-starter-jdbc"), dependency("spring-boot-starter-actuator"), caffeineDependency,
        dependency("reactor-core", group = "io.projectreactor"), dependency("h2", group = "com.h2database"), testStarter(line)))
    files += javaFiles("src/main/java", "com.acme.cache", main)
    files += javaFiles("src/test/java", "com.acme.cache", test)
    files += javaFiles("src/main/java", "com.acme.shop", shopMain + mapOf("ProductCatalog.java" to code(patterns, "// cache: catalog", "java")))
    files += javaFiles("src/test/java", "com.acme.shop", mapOf("ProductCatalogTest.java" to code(patterns, "// cache: catalog test", "java")))
    return exec(project("probes-$line", files), mvn("test"))
}

// ---------------------------------------------------------------- the rows

fun probes(result: Result): Map<String, String> =
    Regex("^PROBE ([^:]+): (.*)$", RegexOption.MULTILINE).findAll(result.output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

fun probe(line: String) {
    val boot = "Boot $line"
    val run = probeProject(line)
    check(run.exit == 0, "$boot: the probe project failed:\n${run.tail()}")
    val p = probes(run)
    check(p.size >= 63, "$boot: only ${p.size} probes ran:\n${run.tail()}")
    if (p.isEmpty()) return
    fun row(row: String, ok: Boolean, problem: String) {
        check(ok, "$boot: $problem")
        if (ok) testedOn(row, boot)
    }
    fun has(name: String, text: String) = p[name]?.contains(text) == true

    check(Regex("Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: [^\\n]* in com\\.acme\\.shop\\.ProductCatalogTest").containsMatchIn(run.output),
        "$boot: the test of patterns.md should pass its 4 tests:\n${run.tail()}")
    check(p["auto-detected"] == "CaffeineCacheManager", "$boot: with Caffeine on the class path Spring Boot should create a CaffeineCacheManager: ${p["auto-detected"]}")

    row("| `@Cacheable` without `@EnableCaching` |", p["no-enable-caching"] == "calls=2", "without @EnableCaching the method should run every time: ${p["no-enable-caching"]}")
    row("| A call from a method of the same class |", p["self-call"] == "calls=2", "a call from the same class should not be cached: ${p["self-call"]}")
    row("| A `final` method |", p["final-method"] == "calls=2" && p["package-method"] == "calls=1",
        "a final method should not be cached, a package-private one should: ${p["final-method"]}, ${p["package-method"]}")
    row("| Two methods on one cache with the same parameters and no `key` |", p["collide"]?.startsWith("exception ClassCastException") == true,
        "the second method should get the first one's value: ${p["collide"]}")
    row("| Two methods without parameters on one cache |", p["no-args"] == "first,first", "two methods without parameters should share an entry: ${p["no-args"]}")
    row("| `@CacheEvict` on a method with more parameters than the `@Cacheable`, without `key` |", p["evict-default-key"] == "calls=1" && p["evict-key-id"] == "calls=2",
        "the default key should evict nothing, key = \"#id\" should: ${p["evict-default-key"]}, ${p["evict-key-id"]}")
    row("| `@CachePut` on a method that returns another type than the `@Cacheable` of the same cache |", p["cache-put-other-type"]?.startsWith("exception ClassCastException") == true,
        "the read after the put should throw ClassCastException: ${p["cache-put-other-type"]}")
    row("| A key class without `equals` and `hashCode` |", listOf("caffeine", "simple").all { p["$it-key-without-equals"] == "calls=2" && p["$it-key-record"] == "calls=1" },
        "a key without equals should never hit, a record should: ${p["caffeine-key-without-equals"]}, ${p["caffeine-key-record"]}")
    row("| A method that returns `null` |", listOf("caffeine", "simple").all { p["$it-nulls"] == "calls=1" && p["$it-nulls-unless"] == "calls=2" },
        "null should be cached, and not with unless: ${p["caffeine-nulls"]}, ${p["caffeine-nulls-unless"]}")
    row("| `unless = \"#result == null\"` on a method that returns `Optional` |", listOf("caffeine", "simple").all { p["$it-optional-unless"] == "calls=2" },
        "an empty Optional should not be cached: ${p["caffeine-optional-unless"]}")
    row("| A cached value that the caller changes |", listOf("caffeine", "simple").all { p["$it-mutable"] == "size=3" }, "the caller should change the cached list: ${p["caffeine-mutable"]}")
    check(p["simple-cache-manager"] == "ConcurrentMapCacheManager", "$boot: spring.cache.type=simple should give a ConcurrentMapCacheManager: ${p["simple-cache-manager"]}")
    row("| `spring.cache.cache-names` |", listOf("caffeine", "simple").all { has("$it-unlisted-cache", "IllegalArgumentException: Cannot find cache named 'unlisted'") },
        "a cache outside cache-names should fail: ${p["caffeine-unlisted-cache"]}")
    val docTtl = Regex("expireAfterWrite=(\\d+)m").find(docSpec())?.groupValues?.get(1)
    row("| `spring.cache.caffeine.spec` |", docTtl != null && p["caffeine-spec-ttl-of-others"] == "PT${docTtl}M" && p["caffeine-custom-cache-ttl"] == "PT30S",
        "the doc's spec should apply to the caches created by name, not to the registered ones: ${p["caffeine-spec-ttl-of-others"]}, ${p["caffeine-custom-cache-ttl"]}")
    row("| `weakKeys` in the spec |", p["caffeine-weak-keys-small-id"] == "calls=1" && p["caffeine-weak-keys-large-id"] == "calls=2" &&
        p["caffeine-strong-keys-small-id"] == "calls=1" && p["caffeine-strong-keys-large-id"] == "calls=1",
        "weakKeys should hit for 7 and miss for 70000: ${p["caffeine-weak-keys-small-id"]}, ${p["caffeine-weak-keys-large-id"]}")
    row("| `refreshAfterWrite` in the spec |", has("caffeine-refresh-without-loader", "IllegalStateException: refreshAfterWrite requires a LoadingCache"),
        "refreshAfterWrite should fail: ${p["caffeine-refresh-without-loader"]}")
    row("| `setAllowNullValues(false)` |", has("caffeine-no-nulls", "IllegalArgumentException: Cache 'nulls' is configured to not allow null values but null was provided") &&
        p["caffeine-no-nulls-unless"] == "calls=2", "a null should fail without nulls: ${p["caffeine-no-nulls"]}")
    row("| Many requests for the same missing key at once |", listOf("caffeine", "simple").all { p["$it-stampede"] == "8 threads, calls=8" && p["$it-stampede-sync"] == "8 threads, calls=1" },
        "8 threads should make 8 calls, and 1 with sync: ${p["caffeine-stampede"]}, ${p["caffeine-stampede-sync"]}")
    row("| `sync = true` with `unless` |", has("sync-unless", "IllegalStateException: A sync=true operation does not support the unless attribute"), "sync with unless should fail: ${p["sync-unless"]}")
    val noAsync = "IllegalStateException: No Caffeine AsyncCache available: set CaffeineCacheManager.setAsyncCacheMode(true)"
    row("| A method that returns `CompletableFuture` or `Mono` |", has("caffeine-future", noAsync) && has("caffeine-mono", noAsync) &&
        listOf("future", "mono", "plain-method").all { p["caffeine-async-$it"] == "calls=1" } && p["simple-future"] == "calls=1" && p["simple-mono"] == "calls=1",
        "CompletableFuture and Mono should need the async mode, and work in it: ${p["caffeine-future"]}, ${p["caffeine-async-future"]}, ${p["caffeine-async-plain-method"]}")
    if (line == "3.5") {
        row("| `spring.cache.caffeine.cache-mode=async` on Spring Boot 3.5 |", has("caffeine-cache-mode-property", noAsync), "the property should be ignored: ${p["caffeine-cache-mode-property"]}")
    } else {
        check(p["caffeine-cache-mode-property"] == "calls=1", "$boot: spring.cache.caffeine.cache-mode=async should give the async mode: ${p["caffeine-cache-mode-property"]}")
    }
    row("| `@CacheEvict` on a method called inside a transaction |", p["tx-evict-outer"] == "during-commit=20.00 after=20.00" &&
        p["tx-evict-outer-transaction-aware"] == "during-commit=20.00 after=30.00" && p["tx-evict-same-method"]?.endsWith("after=20.00") == true &&
        (p["tx-metrics-transaction-aware"]?.toIntOrNull() ?: 0) >= 1,
        "the eviction should leave the old value only without the transaction-aware cache manager, whose metrics should work: ${p["tx-evict-outer"]}, ${p["tx-evict-outer-transaction-aware"]}, ${p["tx-evict-same-method"]}, ${p["tx-metrics-transaction-aware"]}")
    row("| Several instances of the service |", p["two-instances-evict"] == "calls=3", "the other instance should keep the old value: ${p["two-instances-evict"]}")
    row("| A Caffeine cache without `recordStats` |", p["caffeine-metrics-without-record-stats"] == "hits=-1.0" && p["caffeine-metrics-record-stats"] == "hits=1.0" &&
        "is not recording statistics. No meters except 'cache.size' will be registered." in run.output,
        "without recordStats there should be no hit counter: ${p["caffeine-metrics-without-record-stats"]}, ${p["caffeine-metrics-record-stats"]}")
    row("| A cache created by name at the first call |", p["caffeine-metrics-cache-created-on-demand"] == "hits=-1.0" && p["caffeine-metrics-registrar"] == "bound=true hits=2.0",
        "a cache created later should have no metrics until bound: ${p["caffeine-metrics-cache-created-on-demand"]}, ${p["caffeine-metrics-registrar"]}")
    row("| Test classes that share the test context |", p["shared-context-second-test"] == "calls=0", "the second test should hit the entry of the first: ${p["shared-context-second-test"]}")
    row("| `spring.cache.type=none` or `@AutoConfigureCache` |", p["type-none"] == "calls=2" && p["auto-configure-cache"] == "NoOpCacheManager calls=2",
        "none and @AutoConfigureCache should cache nothing: ${p["type-none"]}, ${p["auto-configure-cache"]}")
}

/** A project compiled without -parameters, and without Caffeine. */
fun noParameters(line: String) {
    val boot = "Boot $line"
    val build = "<plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><configuration><parameters>false</parameters></configuration></plugin></plugins>"
    val files = mapOf("pom.xml" to pom(line, listOf(dependency("spring-boot-starter-cache"), dependency("spring-boot-starter-test", "test")), build)) +
        javaFiles("src/main/java", "com.acme.cache", noParamsMain) + javaFiles("src/test/java", "com.acme.cache", noParamsTest)
    val run = exec(project("no-parameters-$line", files), mvn("test"))
    val p = probes(run)
    val named = p["parameter-name-key"] ?: "missing"
    val ok = "IllegalArgumentException: Null key returned for cache operation" in named && p["parameter-index-key"] == "order 2 calls=2"
    check(ok, "$boot: without -parameters #id should be null and #p0 should work: $named, ${p["parameter-index-key"]}\n${run.tail()}")
    if (ok) testedOn("| `key = \"#id\"` in classes compiled without `-parameters` |", boot)
    val simple = p["no-caffeine"] == "ConcurrentMapCacheManager"
    check(simple, "$boot: without Caffeine Spring Boot should use ConcurrentMapCacheManager: ${p["no-caffeine"]}")
    if (simple) testedOn("| No Caffeine on the class path |", boot)
}

fun kotlinPom(spring: Boolean) = pom("4.2", listOf(
    dependency("spring-boot-starter-cache"), caffeineDependency,
    dependency("kotlin-stdlib", group = "org.jetbrains.kotlin"), dependency("kotlin-reflect", group = "org.jetbrains.kotlin"),
    dependency("kotlinx-coroutines-core", group = "org.jetbrains.kotlinx"), dependency("kotlinx-coroutines-reactor", group = "org.jetbrains.kotlinx"),
    dependency("spring-boot-starter-test", "test")), """
    <sourceDirectory>src/main/kotlin</sourceDirectory>
    <testSourceDirectory>src/test/kotlin</testSourceDirectory>
    <plugins><plugin>
      <groupId>org.jetbrains.kotlin</groupId>
      <artifactId>kotlin-maven-plugin</artifactId>
      <configuration>${if (spring) "<compilerPlugins><plugin>spring</plugin></compilerPlugins>" else ""}<jvmTarget>25</jvmTarget></configuration>
      <executions>
        <execution><id>compile</id><goals><goal>compile</goal></goals></execution>
        <execution><id>test-compile</id><goals><goal>test-compile</goal></goals></execution>
      </executions>
      <dependencies><dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-allopen</artifactId><version>${'$'}{kotlin.version}</version></dependency></dependencies>
    </plugin></plugins>
""")

fun kotlin() {
    val files = mapOf(
        "src/main/kotlin/com/acme/cache/Rates.kt" to kotlinMain.trimStart(),
        "src/main/kotlin/com/acme/cache/ExchangeRates.kt" to "package com.acme.cache\n\n" + code(read(patternsFile), "// cache: kotlin", "kotlin"),
        "src/test/kotlin/com/acme/cache/RatesTest.kt" to kotlinTest.trimStart(),
    )
    val run = exec(project("kotlin", files + ("pom.xml" to kotlinPom(true))), mvn("test"))
    val p = probes(run)
    val ok = run.exit == 0 && p["kotlin-suspend-caffeine"] == "calls=1" && p["kotlin-suspend-caffeine-async"] == "calls=1" && p["kotlin-suspend-simple"] == "calls=1" &&
        p["kotlin-suspend-stored"] == "CHF=java.math.BigDecimal" && p["kotlin-doc"] == "calls=2" && p["kotlin-plain"] == "calls=1"
    check(ok, "Boot 4.2: a suspend function should be cached in both modes, under its parameters, with its result: $p\n${run.tail()}")
    if (ok) testedOn("| A Kotlin `suspend` function |", "Boot 4.2")
    val final = exec(project("kotlin-final", files + ("pom.xml" to kotlinPom(false))), mvn("test"))
    val closed = "Cannot subclass final class com.acme.cache.Rates" in final.output
    check(closed, "Boot 4.2: without kotlin-spring the context should not start: ${final.tail()}")
    if (closed) testedOn("| A Kotlin class without the `kotlin-spring` plugin |", "Boot 4.2")
}

// ---------------------------------------------------------------- versions, moves and removals

fun bootPom(version: String) = read(download("org/springframework/boot/spring-boot-dependencies/$version/spring-boot-dependencies-$version.pom"))

fun managed(boot: String, name: String): String = Regex("<$name\\.version>([^<]+)</$name\\.version>").find(bootPom(boot))?.groupValues?.get(1) ?: "none"

fun jar(group: String, artifact: String, version: String) = download("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")

fun bootJar(artifact: String, version: String) = jar("org.springframework.boot", artifact, version)

fun has(jar: Path, entry: String): Boolean = ZipFile(jar.toFile()).use { it.getEntry(entry) != null }

fun entry(jar: Path, entry: String): String = ZipFile(jar.toFile()).use { zip -> zip.getEntry(entry)?.let { e -> zip.getInputStream(e).use { String(it.readAllBytes()) } } ?: "" }

fun javap(jar: Path, type: String): String =
    exec(work, listOf(Path.of(System.getProperty("java.home"), "bin", "javap").toString(), "-cp", jar.toString(), type)).output

fun versions() {
    for ((line, boot) in boots) {
        check(managed(boot, "caffeine") == caffeines.getValue(line), "Spring Boot $boot should manage Caffeine ${caffeines.getValue(line)}, not ${managed(boot, "caffeine")}")
    }
    val intro = "Spring Boot 3.5.16 (Boot 3.5) or 4.2.1 (Boot 4.2), Caffeine 3.2.4 and 3.3.1"
    check(intro in flat(read(pitfallsFile)), "pitfalls.md should name the versions: $intro")
    check("Spring Boot 3.5.16 and 4.2.1, Caffeine 3.2.4 and 3.3.1" in flat(read(patternsFile)), "patterns.md should name the versions")
    val newest = newest(versionsOf("org/springframework/boot/spring-boot-dependencies"))
    if (compare(newest, boots.getValue("4.2")) > 0) notes += "Maven Central has Spring Boot $newest, the skills name ${boots.getValue("4.2")}"
}

fun upgrade() {
    val upgrade = flat(read(upgradeFile))
    val old = boots.getValue("3.5")
    val new = boots.getValue("4.2")
    data class Move(val oldJar: String, val oldClass: String, val newJar: String, val newClass: String)
    val moves = listOf(
        Move("spring-boot-autoconfigure", "org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer", "spring-boot-cache", "org.springframework.boot.cache.autoconfigure.CacheManagerCustomizer"),
        Move("spring-boot-actuator", "org.springframework.boot.actuate.metrics.cache.CacheMetricsRegistrar", "spring-boot-cache", "org.springframework.boot.cache.metrics.CacheMetricsRegistrar"),
        Move("spring-boot-test-autoconfigure", "org.springframework.boot.test.autoconfigure.core.AutoConfigureCache", "spring-boot-cache-test", "org.springframework.boot.cache.test.autoconfigure.AutoConfigureCache"),
    )
    for (move in moves) {
        val oldEntry = move.oldClass.replace('.', '/') + ".class"
        val newEntry = move.newClass.replace('.', '/') + ".class"
        check(has(bootJar(move.oldJar, old), oldEntry) && !has(bootJar(move.oldJar, new), oldEntry), "${move.oldClass} should be in ${move.oldJar} $old and not in $new")
        check(has(bootJar(move.newJar, new), newEntry), "${move.newClass} should be in ${move.newJar} $new")
        check("`${move.oldClass}`" in upgrade && "`${move.newClass}`" in upgrade, "spring-cache-upgrade should map ${move.oldClass} to ${move.newClass}")
    }
    check(Regex("<artifactId>spring-boot-cache-test</artifactId>").containsMatchIn(read(download("org/springframework/boot/spring-boot-starter-cache-test/$new/spring-boot-starter-cache-test-$new.pom"))),
        "spring-boot-starter-cache-test should bring spring-boot-cache-test")
    // spring.cache.caffeine.cache-mode came with Spring Boot 4.2
    val metadata = "META-INF/spring-configuration-metadata.json"
    val property = "\"spring.cache.caffeine.cache-mode\""
    check(property !in entry(bootJar("spring-boot-autoconfigure", old), metadata) && property !in entry(bootJar("spring-boot-cache", "4.1.4"), metadata) &&
        property in entry(bootJar("spring-boot-cache", "4.2.0"), metadata) && property in entry(bootJar("spring-boot-cache", new), metadata),
        "spring.cache.caffeine.cache-mode should be new in Spring Boot 4.2.0")
    check("since Spring Boot 4.2" in upgrade, "spring-cache-upgrade should say that cache-mode came with Spring Boot 4.2")

    // The old imports on Spring Boot 4.2
    val customizer = "import org.springframework.boot.autoconfigure.cache.CacheManagerCustomizer;\n\npublic class Old {\n    CacheManagerCustomizer<?> customizer;\n}\n"
    val mainRun = exec(project("old-imports-main", mapOf("pom.xml" to pom("4.2", listOf(dependency("spring-boot-starter-cache"))),
        "src/main/java/com/acme/cache/Old.java" to "package com.acme.cache;\n\n$customizer")), mvn("compile"))
    val message = "location: package org.springframework.boot.autoconfigure.cache"
    check("symbol: class CacheManagerCustomizer" in flat(mainRun.output) && message in mainRun.output && "`cannot find symbol`" in upgrade && "`$message`" in upgrade, "Boot 4.2: the old CacheManagerCustomizer should fail with: $message\n${mainRun.tail()}")
    val test = "import org.springframework.boot.cache.test.autoconfigure.AutoConfigureCache;\n\n@AutoConfigureCache\nclass NoCacheTest {\n}\n"
    val testRun = exec(project("old-imports-test", mapOf("pom.xml" to pom("4.2", listOf(dependency("spring-boot-starter-cache"), dependency("spring-boot-starter-test", "test"))),
        "src/test/java/com/acme/cache/NoCacheTest.java" to "package com.acme.cache;\n\n$test")), mvn("test-compile"))
    val testMessage = "package org.springframework.boot.cache.test.autoconfigure does not exist"
    check(testMessage in testRun.output && "`$testMessage`" in upgrade, "Boot 4.2: @AutoConfigureCache without spring-boot-starter-cache-test should fail with: $testMessage\n${testRun.tail()}")
}

/** Guava and Ehcache 2: when Spring removed them, and the methods of the table in Guava and Caffeine. */
fun legacy() {
    val upgrade = flat(read(upgradeFile))
    fun support(version: String) = jar("org.springframework", "spring-context-support", version)
    val guavaManager = "org/springframework/cache/guava/GuavaCacheManager.class"
    check(has(support("4.3.30.RELEASE"), guavaManager) && !has(support("5.0.0.RELEASE"), guavaManager), "GuavaCacheManager should be in Spring Framework 4.3 and not in 5.0")
    check("Spring Framework 5.0 removed `GuavaCacheManager`" in upgrade, "spring-cache-upgrade should say that 5.0 removed GuavaCacheManager")
    val ehcacheManager = "org/springframework/cache/ehcache/EhCacheCacheManager.class"
    check(has(support("5.3.39"), ehcacheManager) && !has(support("6.0.0"), ehcacheManager), "EhCacheCacheManager should be in Spring Framework 5.3 and not in 6.0")
    check("Spring Framework 6.0 removed `org.springframework.cache.ehcache.EhCacheCacheManager`" in upgrade, "spring-cache-upgrade should say that 6.0 removed EhCacheCacheManager")
    for (line in boots.keys) {
        val support = support(managed(boots.getValue(line), "spring-framework"))
        check(!has(support, guavaManager) && !has(support, ehcacheManager), "Spring Boot ${boots.getValue(line)} should have no Guava or Ehcache 2 cache manager")
    }

    val guavaJar = jar("com.google.guava", "guava", guava)
    val caffeineJar = jar("com.github.ben-manes.caffeine", "caffeine", caffeines.getValue("4.2"))
    val builder = javap(guavaJar, "com.google.common.cache.CacheBuilder")
    val guavaLoading = javap(guavaJar, "com.google.common.cache.LoadingCache")
    val guavaCache = javap(guavaJar, "com.google.common.cache.Cache")
    val caffeine = javap(caffeineJar, "com.github.benmanes.caffeine.cache.Caffeine")
    val caffeineLoading = javap(caffeineJar, "com.github.benmanes.caffeine.cache.LoadingCache")
    val caffeineCache = javap(caffeineJar, "com.github.benmanes.caffeine.cache.Cache")
    for (method in listOf("newBuilder()", "maximumSize(long)", "expireAfterWrite(java.time.Duration)", "expireAfterAccess(java.time.Duration)", "recordStats()")) {
        check(" $method" in builder, "Guava's CacheBuilder should have $method")
        check(" $method" in caffeine, "Caffeine should have $method")
    }
    check(Regex("build\\(com\\.google\\.common\\.cache\\.CacheLoader").containsMatchIn(builder) && Regex("build\\(com\\.github\\.benmanes\\.caffeine\\.cache\\.CacheLoader").containsMatchIn(caffeine),
        "both builders should have build(CacheLoader)")
    check("getUnchecked(K)" in guavaLoading && Regex("public abstract V get\\(K\\) throws java\\.util\\.concurrent\\.ExecutionException").containsMatchIn(guavaLoading),
        "Guava's LoadingCache should have getUnchecked and a get that throws ExecutionException")
    check(Regex("public abstract V get\\(K\\);").containsMatchIn(caffeineLoading), "Caffeine's LoadingCache.get should throw no checked exception: $caffeineLoading")
    check(Regex("get\\(K, java\\.util\\.concurrent\\.Callable").containsMatchIn(guavaCache) && Regex("get\\(K, java\\.util\\.function\\.Function").containsMatchIn(caffeineCache),
        "Guava's Cache.get should take a Callable and Caffeine's a Function")
    for (method in listOf("invalidate", "invalidateAll", "getIfPresent", "asMap")) {
        check(" $method(" in guavaCache && " $method(" in caffeineCache, "Guava's and Caffeine's Cache should have $method")
    }
}

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/spring-cache")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) Regex("https://[^\\s)`>\\]\"<]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    for (url in urls) {
        val status = send(url.substringBefore('#')).statusCode()
        check(status == 200, "The link does not answer ($status): $url")
    }
}

// ---------------------------------------------------------------- helpers

/** Asks again after a 429, a 5xx or a dropped connection: hosts answer CI runners so now and then, and the next request passes. */
fun send(url: String): HttpResponse<String> {
    for (attempt in 1..3) {
        try {
            val response = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString())
            if (attempt == 3 || (response.statusCode() != 429 && response.statusCode() < 500)) return response
        } catch (e: IOException) {
            if (attempt == 3) throw e
        }
        Thread.sleep(10_000L * attempt)
    }
    throw IllegalStateException("Unreachable")
}

val tested = mutableMapOf<String, MutableSet<String>>()

fun testedOn(text: String, vararg where: String) {
    tested.getOrPut(text) { mutableSetOf() } += where
}

/** Each row of pitfalls.md must have been probed, and its last cell must list where. */
fun compareTestedOn() {
    val rows = read(pitfallsFile).lines().filter { it.startsWith("| ") && !it.startsWith("| Trap ") }
    for (row in rows) {
        val keys = tested.keys.filter { row.startsWith(it) }
        check(keys.size == 1, "No probe, or more than one, for the pitfall: ${row.take(80)}")
        if (keys.size != 1) continue
        val last = row.split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isBlank() }.last().trim()
        check(last.split(Regex(",\\s*")).toSet() == tested.getValue(keys[0]), "pitfalls.md, ${keys[0]}: the last cell should be ${tested.getValue(keys[0]).sorted().joinToString(", ")}, not $last")
    }
    for (key in tested.keys) check(rows.any { it.startsWith(key) }, "A probe for a row that pitfalls.md does not have: $key")
}

fun project(name: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    for ((path, text) in files) {
        val file = dir.resolve(path)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }
    return dir
}

data class Result(val exit: Int, val output: String) {
    fun tail(): String = output.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n").take(4000)
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository") + goals

fun exec(dir: Path, command: List<String>): Result {
    Files.createDirectories(dir)
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    for (name in listOf("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS")) builder.environment().remove(name)
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 10 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

/** The code of the block whose first line is [marker], without that line. */
fun code(md: String, marker: String, language: String): String = block(md, "$marker\n", language).removePrefix("$marker\n")

/** The first block in [language] that starts with [start]. */
fun block(markdown: String, start: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(start) }
        ?: throw IllegalStateException("No $language block that starts with $start")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }.toList()

fun newest(versions: List<String>): String = versions.maxWithOrNull { a, b -> compare(a, b) }!!

fun compare(a: String, b: String): Int {
    val x = a.split(".")
    val y = b.split(".")
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = if (i < x.size) x[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        val q = if (i < y.size) y[i].replace(Regex("\\D.*"), "").ifEmpty { "0" }.toInt() else 0
        if (p != q) return p.compareTo(q)
    }
    return 0
}

fun unzip(file: Path, into: Path, top: String): Path {
    val home = into.resolve(top)
    if (Files.isDirectory(home)) return home
    val part = Files.createTempDirectory(into, "unpack")
    ZipFile(file.toFile()).use { zip ->
        for (entry in zip.entries().asSequence().toList()) {
            val target = part.resolve(entry.name).normalize()
            if (!target.startsWith(part)) throw IOException("Bad entry ${entry.name}")
            if (entry.isDirectory) {
                Files.createDirectories(target)
            } else {
                Files.createDirectories(target.parent)
                zip.getInputStream(entry).use { Files.copy(it, target) }
            }
        }
    }
    Files.move(part.resolve(top), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

fun sha(algorithm: String, file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(Files.readAllBytes(file)))

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!sha("SHA-512", file).equals(expected, ignoreCase = true)) throw IOException("Wrong SHA-512 for $file")
    return unzip(file, cache, "apache-maven-$mavenVersion")
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val metadata = name == "maven-metadata.xml"
    val target = cache.resolve(if (metadata) path.replace('/', '_') else name)
    if (Files.exists(target) && (!metadata || Files.getLastModifiedTime(target).toMillis() > System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))) {
        return target
    }
    Files.createDirectories(target.parent)
    val part = Files.createTempFile(target.parent, "download", ".part")
    try {
        val response = http.send(HttpRequest.newBuilder(URI.create(central + path)).build(), HttpResponse.BodyHandlers.ofFile(part))
        if (response.statusCode() != 200) throw IOException("HTTP ${response.statusCode()} for $path")
        return Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(part)
    }
}

if (Runtime.version().feature() != 25) {
    System.err.println("Run this with JDK 25, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-spring-cache")
versions()
upgrade()
legacy()
for (line in boots.keys) {
    probe(line)
    noParameters(line)
}
kotlin()
links()
compareTestedOn()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
