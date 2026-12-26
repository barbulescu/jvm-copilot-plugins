#!/usr/bin/env kotlin
/*
 * Checks the flowable plugin. Run from the repository root with JDK 21:
 * kotlin tests/flowable/VerifyFlowable.main.kts
 *
 * It reads the Flowable releases and the Spring Boot and Java versions they are built on from Maven Central, and compares
 * them with the version table. Then it builds Maven projects for Flowable 7.2 on Spring Boot 3.5 and Flowable 8.0 on
 * Spring Boot 4.2, on H2: a probe for each pitfall, with the queries of inventory.md on running instances; the full
 * starter, to count its tables and drop them; the process of examples.md with its tests, its replacement and the SQL that
 * moves the instances that wait; and the replacement alone, without Flowable. It runs the searches of
 * flowable-to-spring-boot on that project and checks every link. Everything is cached in $TMPDIR/verify-flowable, with its
 * own local Maven repository, so ~/.m2 stays as it is. It needs no Docker.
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
import java.time.LocalDate
import java.util.HexFormat
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

val code: Path = Path.of("plugins/flowable/skills/flowable-code")
val migrate: Path = Path.of("plugins/flowable/skills/flowable-to-spring-boot")
val codeFile: Path = code.resolve("SKILL.md")
val pitfallsFile: Path = code.resolve("references/pitfalls.md")
val migrateFile: Path = migrate.resolve("SKILL.md")
val mappingFile: Path = migrate.resolve("references/mapping.md")
val inventoryFile: Path = migrate.resolve("references/inventory.md")
val examplesFile: Path = migrate.resolve("references/examples.md")
val central = "https://repo1.maven.org/maven2/"
val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
val cache: Path = Path.of(System.getProperty("java.io.tmpdir"), "verify-flowable")
val repository: Path = cache.resolve("repository")
val problems = mutableListOf<String>()
val notes = mutableListOf<String>()
var checks = 0
lateinit var work: Path

// The versions that the skills name. For a new version, change them here and in the skills.
val boot35 = "3.5.16"
val boot42 = "4.2.1"
val flowable72 = "7.2.0"
val flowable80 = "8.0.0"
val mavenVersion = "3.9.16"
val pairs = listOf(boot35 to flowable72, boot42 to flowable80)

fun javaLines(text: String): List<String> = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }

// ---------------------------------------------------------------- versions

fun flowablePom(artifact: String, version: String): String? = try {
    read(download("org/flowable/$artifact/$version/$artifact-$version.pom"))
} catch (e: IOException) {
    null
}

fun versions() {
    val skill = read(codeFile)
    val releases = versionsOf("org/flowable/flowable-spring-boot-starter-process").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    val rows = Regex("(?m)^\\| (\\d+\\.\\d+) \\| (\\d\\.\\d) \\| (\\d+) \\|$").findAll(skill).toList()
    check(rows.map { it.groupValues[1] } == listOf("7.0", "7.1", "7.2", "8.0"), "flowable-code should list Flowable 7.0, 7.1, 7.2 and 8.0: ${rows.map { it.groupValues[1] }}")
    for (row in rows) {
        val (line, boot, java) = row.destructured
        val newest = newest(releases, "$line.")
        val root = flowablePom("flowable-root", newest) ?: ""
        val dependencies = flowablePom("flowable-dependencies", newest)
        val springBoot = dependencies?.let { property(it, "spring.boot.version") }?.takeIf { it != "missing" } ?: property(root, "spring.boot.version")
        check(springBoot.startsWith("$boot."), "Flowable $newest is built on Spring Boot $springBoot, flowable-code says $boot")
        check(property(root, "jdk.version") == java, "Flowable $newest is built for Java ${property(root, "jdk.version")}, flowable-code says $java")
    }
    val newestRelease = releases.maxWithOrNull { a, b -> compare(a, b) }!!
    if (compare(newestRelease, flowable80) > 0) notes += "Flowable $newestRelease is out, the skills name $flowable80"
    if (newest(releases, "7.2.") != flowable72) notes += "Flowable ${newest(releases, "7.2.")} is out, the skills name $flowable72"
    val boots = versionsOf("org/springframework/boot/spring-boot-dependencies").filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+")) }
    if (newest(boots, "3.5.") != boot35) notes += "Spring Boot ${newest(boots, "3.5.")} is out, the skills name $boot35"
    if (newest(boots, "4.2.") != boot42) notes += "Spring Boot ${newest(boots, "4.2.")} is out, the skills name $boot42"
    val header = "Tested on Flowable $flowable72 with Spring Boot $boot35 and Flowable $flowable80 with Spring Boot $boot42"
    for (file in listOf(pitfallsFile, mappingFile)) check(header in flat(read(file)), "${file.fileName} should name the tested versions: $header")
    check("Tested on H2 with the tables of Flowable $flowable72 and $flowable80." in flat(read(inventoryFile)), "inventory.md should name the tested versions")
    // Flowable 8.0 uses Jackson 3, Flowable 7.2 Jackson 2
    check("<groupId>tools.jackson.core</groupId>" in (flowablePom("flowable-engine-common", flowable80) ?: ""), "flowable-engine-common $flowable80 should depend on Jackson 3")
    check("<groupId>com.fasterxml.jackson.core</groupId>" in (flowablePom("flowable-engine-common", flowable72) ?: ""), "flowable-engine-common $flowable72 should depend on Jackson 2")
    check("Flowable 8.0 uses Jackson 3 (`tools.jackson`)" in flat(read(pitfallsFile)), "pitfalls.md should say that Flowable 8.0 uses Jackson 3")
    // The properties that the skills name
    for (version in listOf(flowable72, flowable80)) {
        val metadata = ZipFile(download("org/flowable/flowable-spring-boot-autoconfigure/$version/flowable-spring-boot-autoconfigure-$version.jar").toFile()).use { zip ->
            zip.getInputStream(zip.getEntry("META-INF/spring-configuration-metadata.json")).readAllBytes().decodeToString()
        }
        for (name in listOf("flowable.enable-history-cleaning", "flowable.history-cleaning-after", "flowable.database-schema-update", "flowable.async-executor-activate")) {
            check("\"name\": \"$name\"" in metadata, "Flowable $version should have the property $name")
        }
        val cleaning = Regex("\"name\": \"flowable.history-cleaning-after\"[^}]*\"defaultValue\": \"([^\"]+)\"").find(metadata)?.groupValues?.get(1)
        check(cleaning == quote(flat(read(pitfallsFile)), "`flowable.history-cleaning-after` (by default "), "Flowable $version cleans history after $cleaning by default")
    }
}

fun property(pom: String, name: String): String = Regex("<${Regex.escape(name)}>([^<]+)</").find(pom)?.groupValues?.get(1) ?: "missing"

// ---------------------------------------------------------------- Maven projects

fun pom(name: String, boot: String, dependencies: String): String = """
    <project xmlns="http://maven.apache.org/POM/4.0.0">
      <modelVersion>4.0.0</modelVersion>
      <parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId><version>$boot</version><relativePath/></parent>
      <groupId>demo</groupId><artifactId>$name</artifactId><version>1.0</version>
      <properties><java.version>21</java.version></properties>
      <dependencies>
        $dependencies
        <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-jdbc</artifactId></dependency>
        <dependency><groupId>com.h2database</groupId><artifactId>h2</artifactId><scope>runtime</scope></dependency>
        <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>
      </dependencies>
    </project>
""".trimIndent() + "\n"

fun flowableStarter(artifact: String, version: String) = "<dependency><groupId>org.flowable</groupId><artifactId>$artifact</artifactId><version>$version</version></dependency>\n"

fun project(name: String, pom: String, files: Map<String, String>): Path {
    val dir = work.resolve(name)
    Files.createDirectories(dir)
    dir.resolve("pom.xml").writeText(pom)
    for ((file, source) in files) {
        val target = dir.resolve(file)
        Files.createDirectories(target.parent)
        target.writeText(source)
    }
    return dir
}

fun application(packageName: String) = """
    package $packageName;

    import org.springframework.boot.autoconfigure.SpringBootApplication;

    @SpringBootApplication
    public class ExampleApplication {
    }
""".trimIndent() + "\n"

fun process(id: String, body: String) = """
    <?xml version="1.0" encoding="UTF-8"?>
    <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:flowable="http://flowable.org/bpmn" targetNamespace="probe">
      <process id="$id" name="$id" isExecutable="true">
    $body
      </process>
    </definitions>
""".trimIndent() + "\n"

fun javaClass(packageName: String, source: String) = "package $packageName;\n\n$source"

// ---------------------------------------------------------------- examples

data class Example(val source: String, val marker: String) {
    val type: String = Regex("(?m)^(?:public )?(?:final )?class (\\w+)").findAll(source).map { it.groupValues[1] }.firstOrNull { it.endsWith("Test") }
        ?: Regex("(?m)^(?:public )?(?:final )?class (\\w+)").find(source)?.groupValues?.get(1) ?: "missing"
}

fun examples(): Map<String, Example> =
    Regex("```java\\n// flowable: ([^\\n]+)\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(examplesFile))
        .associate { it.groupValues[1].trim() to Example(it.groupValues[2], it.groupValues[1].trim()) }

// ---------------------------------------------------------------- probes

val probeProcesses = mapOf(
    "syncFail" to """
        <startEvent id="start"/>
        <sequenceFlow id="f1" sourceRef="start" targetRef="work"/>
        <serviceTask id="work" flowable:delegateExpression="${'$'}{failing}"/>
        <sequenceFlow id="f2" sourceRef="work" targetRef="end"/>
        <endEvent id="end"/>
    """,
    "asyncFail" to """
        <startEvent id="start"/>
        <sequenceFlow id="f1" sourceRef="start" targetRef="work"/>
        <serviceTask id="work" flowable:async="true" flowable:delegateExpression="${'$'}{failing}"/>
        <sequenceFlow id="f2" sourceRef="work" targetRef="end"/>
        <endEvent id="end"/>
    """,
    "vars" to """
        <startEvent id="start"/>
        <sequenceFlow id="f1" sourceRef="start" targetRef="wait"/>
        <userTask id="wait" name="Wait"/>
        <sequenceFlow id="f2" sourceRef="wait" targetRef="end"/>
        <endEvent id="end"/>
    """,
    "parallel" to parallel("true"),
    "parallelFree" to parallel("false"),
)

fun parallel(exclusive: String) = """
    <startEvent id="start"/>
    <sequenceFlow id="f1" sourceRef="start" targetRef="fork"/>
    <parallelGateway id="fork"/>
    <sequenceFlow id="f2" sourceRef="fork" targetRef="a"/>
    <sequenceFlow id="f3" sourceRef="fork" targetRef="b"/>
    <serviceTask id="a" flowable:async="true" flowable:exclusive="$exclusive" flowable:delegateExpression="${'$'}{sleeper}"/>
    <serviceTask id="b" flowable:async="true" flowable:exclusive="$exclusive" flowable:delegateExpression="${'$'}{sleeper}"/>
    <sequenceFlow id="f4" sourceRef="a" targetRef="join"/>
    <sequenceFlow id="f5" sourceRef="b" targetRef="join"/>
    <parallelGateway id="join"/>
    <sequenceFlow id="f6" sourceRef="join" targetRef="end"/>
    <endEvent id="end"/>
"""

fun versionProcess(task: String) = process("flow", """
    <startEvent id="start"/>
    <sequenceFlow id="f1" sourceRef="start" targetRef="$task"/>
    <userTask id="$task" name="$task"/>
    <sequenceFlow id="f2" sourceRef="$task" targetRef="end"/>
    <endEvent id="end"/>
""")

val probeApp = """
    package probe;

    import java.io.Serializable;
    import java.util.List;
    import java.util.Map;
    import java.util.concurrent.ConcurrentHashMap;
    import java.util.concurrent.CopyOnWriteArrayList;
    import java.util.concurrent.atomic.AtomicInteger;
    import org.flowable.engine.delegate.DelegateExecution;
    import org.flowable.engine.delegate.JavaDelegate;
    import org.flowable.spring.SpringProcessEngineConfiguration;
    import org.flowable.spring.boot.EngineConfigurationConfigurer;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.context.annotation.Bean;
    import org.springframework.stereotype.Component;

    @SpringBootApplication
    public class ProbeApp {
        public static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
        public static final Map<String, List<Run>> RUNS = new ConcurrentHashMap<>();

        public record Run(String activity, long start, long end) {}
        public static final Map<String, Object> DEFAULTS = new ConcurrentHashMap<>();

        @Bean
        EngineConfigurationConfigurer<SpringProcessEngineConfiguration> fastRetries() {
            return configuration -> {
                DEFAULTS.put("asyncFailedJobWaitTime", configuration.getAsyncFailedJobWaitTime());
                DEFAULTS.put("defaultFailedJobWaitTime", configuration.getDefaultFailedJobWaitTime());
                DEFAULTS.put("retries", configuration.getAsyncExecutorNumberOfRetries());
                configuration.setAsyncFailedJobWaitTime(1);
                configuration.setDefaultFailedJobWaitTime(1);
            };
        }
    }

    record Pojo(String name) implements Serializable {}

    record Plain(String name) {}

    @Component("failing")
    class Failing implements JavaDelegate {
        @Override
        public void execute(DelegateExecution execution) {
            ProbeApp.COUNTS.computeIfAbsent(execution.getProcessInstanceId(), k -> new AtomicInteger()).incrementAndGet();
            throw new IllegalStateException("service down");
        }
    }

    @Component("sleeper")
    class Sleeper implements JavaDelegate {
        @Override
        public void execute(DelegateExecution execution) {
            long start = System.currentTimeMillis();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ProbeApp.RUNS.computeIfAbsent(execution.getProcessInstanceId(), k -> new CopyOnWriteArrayList<>()).add(new ProbeApp.Run(execution.getCurrentActivityId(), start, System.currentTimeMillis()));
        }
    }
""".trimIndent() + "\n"

fun probeTest(boot: String) = """
    package probe;

    import java.time.LocalDate;
    import java.util.HashMap;
    import java.util.List;
    import java.util.Map;
    import java.util.TreeMap;
    import java.util.concurrent.Callable;
    import org.flowable.engine.HistoryService;
    import org.flowable.engine.ManagementService;
    import org.flowable.engine.ProcessEngineConfiguration;
    import org.flowable.engine.RuntimeService;
    import org.flowable.engine.impl.cfg.ProcessEngineConfigurationImpl;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.jdbc.core.JdbcTemplate;
    import org.springframework.transaction.support.TransactionTemplate;

    @SpringBootTest
    class FlowableProbeTest {
        @Autowired RuntimeService runtime;
        @Autowired HistoryService history;
        @Autowired ManagementService management;
        @Autowired ProcessEngineConfiguration configuration;
        @Autowired JdbcTemplate jdbc;
        @Autowired TransactionTemplate tx;

        static String t(Callable<Object> body) {
            try {
                return String.valueOf(body.call());
            } catch (Exception e) {
                return e.getClass().getName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
            }
        }

        static void observe(String key, Object value) {
            System.out.println("OBSERVE " + key + "=" + value);
        }

        /** Which tasks ran, whether two different tasks ran at the same time, and the errors of the jobs while it ran. */
        String parallelRuns(String instanceId) throws InterruptedException {
            java.util.Set<String> errors = new java.util.TreeSet<>();
            long deadline = System.currentTimeMillis() + 30000;
            while (runtime.createProcessInstanceQuery().processInstanceId(instanceId).count() > 0 && System.currentTimeMillis() < deadline) {
                management.createTimerJobQuery().processInstanceId(instanceId).list().forEach(job -> { if (job.getExceptionMessage() != null) errors.add(job.getExceptionMessage()); });
                management.createJobQuery().processInstanceId(instanceId).list().forEach(job -> { if (job.getExceptionMessage() != null) errors.add(job.getExceptionMessage()); });
                Thread.sleep(50);
            }
            List<ProbeApp.Run> runs = ProbeApp.RUNS.getOrDefault(instanceId, List.of());
            boolean overlap = false;
            for (ProbeApp.Run x : runs) for (ProbeApp.Run y : runs) overlap |= !x.activity().equals(y.activity()) && x.start() < y.end() && y.start() < x.end();
            return "ran=" + runs.stream().map(ProbeApp.Run::activity).sorted().toList() + " overlap=" + overlap + " errors=" + errors;
        }

        @Test
        void probes() throws Exception {
            ProcessEngineConfigurationImpl impl = (ProcessEngineConfigurationImpl) configuration;
            observe("defaults", new TreeMap<>(ProbeApp.DEFAULTS));
            observe("engine", "history=" + impl.getHistoryLevel() + " cleaning=" + impl.isEnableHistoryCleaning() + " asyncExecutor=" + impl.isAsyncExecutorActivate()
                + " schemaUpdate=" + impl.getDatabaseSchemaUpdate());
            observe("sync-fail", t(() -> runtime.startProcessInstanceByKey("syncFail").getId()) + " instances=" + runtime.createProcessInstanceQuery().processDefinitionKey("syncFail").count()
                + " history=" + history.createHistoricProcessInstanceQuery().processDefinitionKey("syncFail").count());

            jdbc.execute("create table business (id int primary key)");
            observe("shared-tx", t(() -> tx.execute(status -> {
                jdbc.update("insert into business values (1)");
                runtime.startProcessInstanceByKey("vars");
                throw new IllegalStateException("rollback");
            })) + " rows=" + jdbc.queryForObject("select count(*) from business", Integer.class) + " instances=" + runtime.createProcessInstanceQuery().processDefinitionKey("vars").count());

            String asyncId = runtime.startProcessInstanceByKey("asyncFail").getId();
            long deadline = System.currentTimeMillis() + 30000;
            while (management.createDeadLetterJobQuery().processInstanceId(asyncId).count() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(200);
            var dead = management.createDeadLetterJobQuery().processInstanceId(asyncId).singleResult();
            observe("async-fail", "attempts=" + ProbeApp.COUNTS.get(asyncId) + " dead=" + (dead != null) + " message=" + (dead == null ? null : dead.getExceptionMessage())
                + " instanceActive=" + (runtime.createProcessInstanceQuery().processInstanceId(asyncId).count() == 1));

            Map<String, Object> vars = new HashMap<>();
            vars.put("s", "short");
            vars.put("long", "x".repeat(4001));
            vars.put("n", 42);
            vars.put("big", 42L);
            vars.put("flag", true);
            vars.put("amount", 12.5);
            vars.put("day", LocalDate.of(2026, 12, 24));
            vars.put("pojo", new Pojo("a"));
            vars.put("map", new HashMap<>(Map.of("k", "v")));
            vars.put("list", new java.util.ArrayList<>(List.of("a")));
            vars.put("json2", new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("k", "v"));
            ${if (boot.startsWith("3.")) "" else "vars.put(\"json3\", new tools.jackson.databind.json.JsonMapper().createObjectNode().put(\"k\", \"v\"));"}
            String varsId = runtime.startProcessInstanceByKey("vars", vars).getId();
            Map<String, String> types = new TreeMap<>();
            runtime.getVariableInstances(varsId).forEach((name, v) -> types.put(name, v.getTypeName()));
            observe("variable-types", types);
            observe("variable-plain", t(() -> runtime.startProcessInstanceByKey("vars", Map.of("plain", new Plain("a"))).getId()));
            observe("variable-columns", jdbc.queryForList("select NAME_, TYPE_, TEXT_, LONG_, DOUBLE_, BYTEARRAY_ID_ is not null as BYTES from ACT_RU_VARIABLE where PROC_INST_ID_ = ? order by NAME_", varsId)
                .stream().map(r -> r.get("NAME_") + ":" + r.get("TYPE_") + ":" + (r.get("TEXT_") == null ? null : String.valueOf(r.get("TEXT_")).length() > 20 ? "long" : r.get("TEXT_")) + ":" + r.get("LONG_") + ":" + r.get("DOUBLE_") + ":" + r.get("BYTES")).toList());

            String parallelId = runtime.startProcessInstanceByKey("parallel").getId();
            String freeId = runtime.startProcessInstanceByKey("parallelFree").getId();
            observe("parallel-free", parallelRuns(freeId));
            observe("parallel", parallelRuns(parallelId));

            var tables = jdbc.queryForList("select TABLE_NAME from INFORMATION_SCHEMA.TABLES where TABLE_SCHEMA = 'PUBLIC' order by TABLE_NAME", String.class);
            observe("tables", tables.stream().filter(n -> n.startsWith("ACT_") || n.startsWith("FLW_")).count());
        }
    }
""".trimIndent() + "\n"

val versionTest = """
    package probe;

    import org.flowable.engine.RepositoryService;
    import org.flowable.engine.RuntimeService;
    import org.junit.jupiter.api.Test;
    import org.springframework.boot.builder.SpringApplicationBuilder;
    import org.springframework.context.ConfigurableApplicationContext;

    class VersionTest {
        static ConfigurableApplicationContext start(String folder) {
            return new SpringApplicationBuilder(ProbeApp.class).properties(
                "spring.datasource.url=jdbc:h2:file:./target/versions/db;DB_CLOSE_ON_EXIT=FALSE",
                "flowable.process-definition-location-prefix=classpath*:/" + folder + "/",
                "spring.main.banner-mode=off").run();
        }

        @Test
        void versions() {
            String first;
            try (var context = start("v1")) {
                first = context.getBean(RuntimeService.class).startProcessInstanceByKey("flow").getId();
            }
            try (var context = start("v1")) {
                FlowableProbeTest.observe("restart-same", "versions=" + context.getBean(RepositoryService.class).createProcessDefinitionQuery().processDefinitionKey("flow").count());
            }
            try (var context = start("v2")) {
                RuntimeService runtime = context.getBean(RuntimeService.class);
                RepositoryService repository = context.getBean(RepositoryService.class);
                String second = runtime.startProcessInstanceByKey("flow").getId();
                FlowableProbeTest.observe("restart-changed", "versions=" + repository.createProcessDefinitionQuery().processDefinitionKey("flow").count()
                    + " old=" + runtime.createProcessInstanceQuery().processInstanceId(first).singleResult().getProcessDefinitionVersion()
                    + " new=" + runtime.createProcessInstanceQuery().processInstanceId(second).singleResult().getProcessDefinitionVersion()
                    + " oldWaitsAt=" + runtime.createExecutionQuery().processInstanceId(first).onlyChildExecutions().singleResult().getActivityId()
                    + " newVersionHasIt=" + (repository.getBpmnModel(runtime.createProcessInstanceQuery().processInstanceId(second).singleResult().getProcessDefinitionId()).getFlowElement("wait") != null));
            }
        }
    }
""".trimIndent() + "\n"

val dropTest = """
    package probe;

    import java.util.List;
    import javax.sql.DataSource;
    import org.flowable.engine.ManagementService;
    import org.flowable.engine.ProcessEngineConfiguration;
    import org.flowable.engine.RuntimeService;
    import org.flowable.engine.impl.cfg.ProcessEngineConfigurationImpl;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.core.io.ClassPathResource;
    import org.springframework.jdbc.core.JdbcTemplate;
    import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
    import org.springframework.test.annotation.DirtiesContext;

    class DropTest {
        static List<String> tables(DataSource dataSource) {
            return new JdbcTemplate(dataSource).queryForList("select TABLE_NAME from INFORMATION_SCHEMA.TABLES where TABLE_SCHEMA = 'PUBLIC' order by TABLE_NAME", String.class);
        }

        @SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:scripts")
        @DirtiesContext
        @org.junit.jupiter.api.Nested
        class Scripts {
            @Autowired DataSource dataSource;
            @Autowired RuntimeService runtime;

            @Test
            void drop() {
                runtime.startProcessInstanceByKey("vars");
                String result;
                try {
                    new ResourceDatabasePopulator(
                        new ClassPathResource("org/flowable/db/drop/flowable.h2.drop.engine.sql"),
                        new ClassPathResource("org/flowable/db/drop/flowable.h2.drop.history.sql"),
                        new ClassPathResource("org/flowable/idm/db/drop/flowable.h2.drop.identity.sql"),
                        new ClassPathResource("org/flowable/eventregistry/db/drop/flowable.h2.drop.eventregistry.sql"),
                        new ClassPathResource("org/flowable/common/db/drop/flowable.h2.drop.common.sql")).execute(dataSource);
                    result = "ok";
                } catch (Exception e) {
                    Throwable root = e;
                    while (root.getCause() != null) root = root.getCause();
                    result = "failed: " + root.getMessage().replace('\n', ' ');
                }
                FlowableProbeTest.observe("drop-scripts", result + " left=" + tables(dataSource).size());
            }
        }

        @SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:api")
        @DirtiesContext
        @org.junit.jupiter.api.Nested
        class Api {
            @Autowired DataSource dataSource;
            @Autowired RuntimeService runtime;
            @Autowired ManagementService management;
            @Autowired ProcessEngineConfiguration configuration;

            @Test
            void drop() {
                runtime.startProcessInstanceByKey("vars");
                String result = FlowableProbeTest.t(() -> management.executeCommand(context -> {
                    ((ProcessEngineConfigurationImpl) configuration).getSchemaManager().schemaDrop();
                    return "ok";
                }));
                FlowableProbeTest.observe("drop-api", result + " left=" + tables(dataSource).size());
            }
        }
    }
""".trimIndent() + "\n"

val inventoryTest = """
    package probe;

    import java.nio.charset.StandardCharsets;
    import java.util.HashMap;
    import java.util.Map;
    import java.util.stream.Collectors;
    import org.flowable.engine.ManagementService;
    import org.flowable.engine.RuntimeService;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.core.io.ClassPathResource;
    import org.springframework.jdbc.core.JdbcTemplate;

    @SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:inventory", "flowable.async-executor-activate=true"})
    class InventoryTest {
        @Autowired RuntimeService runtime;
        @Autowired ManagementService management;
        @Autowired JdbcTemplate jdbc;

        @Test
        void queries() throws Exception {
            for (String orderId : new String[] {"o-1", "o-2"}) runtime.startProcessInstanceByKey("orderApproval", orderId, Map.of("orderId", orderId, "amount", 2000L));
            runtime.startProcessInstanceByKey("vars", Map.of("s", "a", "items", new HashMap<>(Map.of("k", "v"))));
            String failing = runtime.startProcessInstanceByKey("asyncFail").getId();
            long deadline = System.currentTimeMillis() + 30000;
            while (management.createDeadLetterJobQuery().processInstanceId(failing).count() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(200);
            for (int i = 1; i <= 6; i++) {
                String sql = new ClassPathResource("inventory/" + i + ".sql").getContentAsString(StandardCharsets.UTF_8);
                var rows = jdbc.queryForList(sql).stream().map(row -> row.values().stream().map(String::valueOf).collect(Collectors.joining("|"))).toList();
                FlowableProbeTest.observe("inventory-" + i, rows);
            }
        }
    }
""".trimIndent() + "\n"

val fullTest = """
    package full;

    import java.util.List;
    import org.junit.jupiter.api.Test;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.boot.autoconfigure.SpringBootApplication;
    import org.springframework.boot.test.context.SpringBootTest;
    import org.springframework.jdbc.core.JdbcTemplate;

    @SpringBootTest(classes = FullTest.App.class)
    class FullTest {
        @SpringBootApplication
        static class App {
        }

        @Autowired JdbcTemplate jdbc;

        @Test
        void tables() {
            List<String> tables = jdbc.queryForList("select TABLE_NAME from INFORMATION_SCHEMA.TABLES where TABLE_SCHEMA = 'PUBLIC' and (TABLE_NAME like 'ACT\\_%' or TABLE_NAME like 'FLW\\_%') order by TABLE_NAME", String.class);
            System.out.println("OBSERVE full-tables=" + tables.size());
            for (String table : tables) jdbc.execute("drop table " + table + " cascade");
            System.out.println("OBSERVE full-left=" + jdbc.queryForList("select TABLE_NAME from INFORMATION_SCHEMA.TABLES where TABLE_SCHEMA = 'PUBLIC'", String.class));
        }
    }
""".trimIndent() + "\n"

fun probes(all: Map<String, Example>) {
    val pitfalls = flat(read(pitfallsFile))
    val migrateText = flat(read(migrateFile))
    val examplesMarkdown = read(examplesFile)
    val bpmn = block(examplesMarkdown, "<?xml", "xml")
    val inventoryQueries = Regex("```sql\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(read(inventoryFile)).map { it.groupValues[1] }.toList()
    check(inventoryQueries.size == 6, "inventory.md should have six queries: ${inventoryQueries.size}")
    val helper = all["helper"]!!

    for ((boot, flowable) in pairs) {
        val label = "Flowable $flowable on Spring Boot $boot"
        val processes = probeProcesses.map { (id, body) -> "src/main/resources/processes/$id.bpmn20.xml" to process(id, body) }.toMap() +
            ("src/main/resources/processes/orderApproval.bpmn20.xml" to bpmn)
        val jackson2 = if (boot.startsWith("3.")) "" else "<dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId><scope>test</scope></dependency>"
        val dir = project("probes-$flowable", pom("probes-$flowable", boot, flowableStarter("flowable-spring-boot-starter-process", flowable) + jackson2), processes + mapOf(
            "src/main/java/probe/ProbeApp.java" to probeApp,
            "src/main/java/probe/Warehouse.java" to javaClass("probe", helper.source),
            "src/test/java/probe/FlowableProbeTest.java" to probeTest(boot),
            "src/test/java/probe/VersionTest.java" to versionTest,
            "src/test/java/probe/DropTest.java" to dropTest,
            "src/test/java/probe/InventoryTest.java" to inventoryTest,
            "src/test/resources/v1/flow.bpmn20.xml" to versionProcess("wait"),
            "src/test/resources/v2/flow.bpmn20.xml" to versionProcess("check"),
        ) + inventoryQueries.mapIndexed { index, sql -> "src/test/resources/inventory/${index + 1}.sql" to sql }.toMap())
        val result = mvnTest(dir)
        for (test in listOf("FlowableProbeTest", "VersionTest", "InventoryTest")) {
            check(passed(report(dir, test, "probe")), "$test should run on $label:\n${failure(dir, test, "probe", result)}")
        }
        val seen = observations(result.output)
        check(seen["defaults"] == "{asyncFailedJobWaitTime=10, defaultFailedJobWaitTime=10, retries=3}", "On $label, failed jobs should be tried 3 times, 10 seconds apart: $seen")
        check(quote(pitfalls, "(`asyncFailedJobWaitTime` and `defaultFailedJobWaitTime` are ") == "10" && "The job is tried 3 times, 10 seconds apart" in pitfalls, "pitfalls.md should name 3 tries 10 seconds apart")
        check(seen["engine"] == "history=AUDIT cleaning=false asyncExecutor=true schemaUpdate=true", "On $label, the engine should keep audit history without cleaning and update its schema: $seen")
        check("Level `AUDIT`, and no cleaning" in pitfalls && "`flowable.database-schema-update` is `true`" in pitfalls, "pitfalls.md should name the history level and the schema update")
        check(seen["sync-fail"] == "java.lang.IllegalStateException: service down instances=0 history=0", "On $label, a failing service task should undo the start: $seen")
        check(seen["shared-tx"] == "java.lang.IllegalStateException: rollback rows=0 instances=0", "On $label, the engine should join the caller's transaction: $seen")
        check(seen["async-fail"] == "attempts=3 dead=true message=service down instanceActive=true", "On $label, an async task should be tried 3 times, then wait as a dead letter job: $seen")
        val types = seen["variable-types"] ?: ""
        for (expected in listOf("map=serializable", "list=serializable", "pojo=serializable", "json2=json", "long=longString", "day=localdate", "n=integer", "big=long", "flag=boolean", "amount=double", "s=string")) {
            check(expected in types, "On $label, the variable should be $expected: $types")
        }
        if (!boot.startsWith("3.")) check("json3=json" in types, "On $label, a Jackson 3 node should be stored as json: $types")
        check(seen["variable-plain"]?.contains(quote(pitfalls, "The start fails: ")) == true, "On $label, a record that is not Serializable should fail with ${quote(pitfalls, "The start fails: ")}: $seen")
        val columns = seen["variable-columns"] ?: ""
        val epochDay = LocalDate.of(2026, 12, 24).toEpochDay()
        for (expected in listOf("s:string:short:", "json2:json:{\"k\":\"v\"}:", "n:integer:42:42:", "big:long:", "flag:boolean:null:1:", "amount:double:null:null:12.5:", "day:localdate:null:$epochDay:", "long:longString:null:null:null:true", "map:serializable:null:null:null:true")) {
            check(expected in columns, "On $label, the columns of the variable should be $expected: $columns")
        }
        check(Regex("big:long:[^:]*:42:").containsMatchIn(columns), "On $label, a long should be in LONG_: $columns")
        check(seen["parallel"] == "ran=[a, b] overlap=false errors=[]", "On $label, exclusive jobs should run one after another: ${seen["parallel"]}")
        val joinError = quote(pitfalls, "at the join one job fails with ")
        check(Regex("ran=\\[a, (a, b|b, b)] overlap=true errors=\\[.*${Regex.escape(joinError)}]").matches(seen["parallel-free"] ?: ""),
            "On $label, jobs that are not exclusive should run at the same time, and one of them again after `$joinError` at the join: ${seen["parallel-free"]}")
        check(seen["tables"] == "45", "On $label, the process starter should create 45 tables: $seen")
        check(seen["restart-same"] == "versions=1" && seen["restart-changed"] == "versions=2 old=1 new=2 oldWaitsAt=wait newVersionHasIt=false", "On $label, a changed file should become version 2 and the old instance stay at a task that version 2 lacks: $seen")
        check(seen["drop-scripts"]?.contains("belongs to constraint") == true, "On $label, the drop scripts should stop at an index of a constraint: $seen")
        check(seen["drop-api"] == "ok left=33", "On $label, schemaDrop() should leave 33 tables: $seen")

        // The queries of inventory.md
        check(seen["inventory-1"] == "[asyncFail|1|1, orderApproval|1|2, vars|1|1]", "On $label, the first query of inventory.md should count the instances by definition: $seen")
        check(seen["inventory-2"] == "[asyncFail|work|1, orderApproval|approvalTimeout|2, orderApproval|approve|2, vars|wait|1]", "On $label, the second query of inventory.md should show where the instances wait: $seen")
        check(seen["inventory-3"] == "[approve|managers|null|2, wait|null|null|1]", "On $label, the third query of inventory.md should show the open tasks: $seen")
        check(seen["inventory-4"]?.startsWith("[approvalTimeout|2|") == true, "On $label, the fourth query of inventory.md should show the timers: $seen")
        check(seen["inventory-5"] == "[work|service down|1]", "On $label, the fifth query of inventory.md should show the dead letter jobs: $seen")
        check(seen["inventory-6"] == "[orderApproval|amount|long|2, orderApproval|orderId|string|2, vars|items|serializable|1, vars|s|string|1]", "On $label, the sixth query of inventory.md should show the variables: $seen")

        // The full starter
        val full = project("full-$flowable", pom("full-$flowable", boot, flowableStarter("flowable-spring-boot-starter", flowable)), mapOf("src/test/java/full/FullTest.java" to fullTest))
        val fullResult = mvnTest(full)
        val fullSeen = observations(fullResult.output)
        check(fullSeen["full-tables"] == "62" && fullSeen["full-left"] == "[]", "On $label, the full starter should create 62 tables, and drop ... cascade should drop them: $fullSeen\n${fullResult.tail()}")

        // The example: the process, its replacement and the move, in one package
        val schema = block(examplesMarkdown, "create table order_approval", "sql")
        val move = block(examplesMarkdown, "insert into order_approval", "sql")
        val sources = listOf("before", "after", "migration").associateWith { all[it]!! }
        val exampleFiles = sources.values.associate { "src/test/java/order/${it.type}.java" to javaClass("order", it.source) } + mapOf(
            "src/test/java/order/Warehouse.java" to javaClass("order", helper.source),
            "src/main/java/order/ExampleApplication.java" to application("order"),
            "src/main/resources/processes/orderApproval.bpmn20.xml" to bpmn,
            "src/test/resources/schema.sql" to schema,
            "src/test/resources/move-waiting-orders.sql" to move,
        )
        val exampleDir = project("example-$flowable", pom("example-$flowable", boot, flowableStarter("flowable-spring-boot-starter-process", flowable)), exampleFiles)
        val exampleResult = mvnTest(exampleDir)
        for (example in sources.values) {
            check(passed(report(exampleDir, example.type, "order")), "${example.type} should pass on $label:\n${failure(exampleDir, example.type, "order", exampleResult)}")
        }
        val after = sources["after"]!!
        val alone = project("after-$boot", pom("after-$boot", boot, ""), mapOf(
            "src/test/java/order/${after.type}.java" to javaClass("order", after.source),
            "src/test/java/order/Warehouse.java" to javaClass("order", helper.source),
            "src/main/java/order/ExampleApplication.java" to application("order"),
            "src/test/resources/schema.sql" to schema,
        ))
        val aloneResult = mvnTest(alone)
        check(passed(report(alone, after.type, "order")), "${after.type} should pass without Flowable on Spring Boot $boot:\n${failure(alone, after.type, "order", aloneResult)}")
        if (flowable == flowable80) search(exampleDir)
    }

    check("45 tables for `flowable-spring-boot-starter-process` and 62 for `flowable-spring-boot-starter`" in migrateText && "`flowable-spring-boot-starter-process` creates 45 tables, `flowable-spring-boot-starter` 62" in pitfalls, "The skills should name 45 and 62 tables")
    check("stopped on H2 at an index that belongs to a constraint, and the engine's `schemaDrop()` left 33 tables" in migrateText, "flowable-to-spring-boot should say what the drop scripts and schemaDrop() leave")
    check("`flowable.async-executor-activate=false`" in flat(read(codeFile)), "flowable-code should turn the async executor off in tests")
    for (row in listOf(
        "A service task that throws", "The caller's transaction", "An async task that throws", "Async tasks on parallel branches", "`Serializable` object as a variable",
        "An object that is not `Serializable`", "A string of more than 4000 characters", "A `LocalDate`", "A changed BPMN file", "| History |", "| The tables |",
    )) testedOn(pitfallsFile, row, "7.2", "8.0")
    testedOn(pitfallsFile, "JSON variables on Flowable 8", "8.0")
    for (row in listOf("Start event", "Exclusive gateway", "User task with candidate groups", "Boundary timer on a user task")) testedOn(mappingFile, row, "7.2", "8.0")
}

// ---------------------------------------------------------------- the searches of flowable-to-spring-boot

fun search(dir: Path) {
    val markdown = read(migrateFile)
    val elements = exec(dir, listOf("sh", "-c", block(markdown, "grep -rhoE", "bash").trim()))
    val counts = javaLines(elements.output).map { it.trim().split(Regex("\\s+")) }.filter { it.size == 2 }.associate { it[1].removePrefix("<") to it[0] }
    val expected = mapOf("boundaryEvent" to "1", "endEvent" to "2", "exclusiveGateway" to "2", "serviceTask" to "3", "startEvent" to "1", "timerEventDefinition" to "1", "userTask" to "1")
    check(counts == expected, "The search for BPMN elements should count $expected:\n${elements.output}")
    val code = exec(dir, listOf("sh", "-c", block(markdown, "grep -rnE", "bash").trim()))
    val hits = javaLines(code.output).map { it.substringBefore(':').substringAfterLast('/') }.toSet()
    check("OrderApprovalProcessTest.java" in hits && "MoveWaitingOrdersTest.java" in hits && "OrderApprovalTest.java" !in hits, "The search for code that uses the engine should find the tests of the process, not the replacement:\n${code.output}")
}

// ---------------------------------------------------------------- links

fun links() {
    val urls = TreeSet<String>()
    val files = Files.walk(Path.of("plugins/flowable")).use { walk -> walk.filter { it.toString().endsWith(".md") }.toList() }
    for (file in files) {
        Regex("https://[^\\s)`>\\]\"]+").findAll(read(file)).forEach { urls += it.value.replace(Regex("[.,]\$"), "") }
    }
    for (url in urls) {
        if (url.startsWith("http://www.omg.org") || url.startsWith("http://flowable.org")) continue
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

data class Result(val exit: Int, val output: String) {
    fun tail(): String = javaLines(output).takeLast(25).joinToString("\n")
}

fun mvn(vararg goals: String): List<String> =
    listOf("sh", maven().resolve("bin/mvn").toString(), "-B", "-ntp", "-Dmaven.repo.local=$repository", "-Dmaven.test.failure.ignore=true") + goals

fun mvnTest(dir: Path): Result = exec(dir, mvn("test"))

fun exec(dir: Path, command: List<String>): Result {
    val builder = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
    builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
    builder.environment().remove("MAVEN_OPTS")
    builder.environment().remove("MAVEN_ARGS")
    builder.environment().remove("JAVA_OPTS")
    val log = Files.createTempFile(work, "log", ".txt")
    builder.redirectOutput(log.toFile())
    val process = builder.start()
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
        process.destroyForcibly()
        return Result(-1, "No result after 15 minutes: $command")
    }
    return Result(process.exitValue(), read(log))
}

fun observations(output: String): Map<String, String> =
    Regex("(?m)^OBSERVE ([\\w.-]+)=(.*)$").findAll(output).associate { it.groupValues[1] to it.groupValues[2].trimEnd() }

/** The Surefire report of a test class, or an empty string. */
fun report(dir: Path, test: String, packageName: String): String {
    val file = dir.resolve("target/surefire-reports/TEST-$packageName.$test.xml")
    return if (Files.exists(file)) {
        read(file).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
    } else {
        ""
    }
}

fun failure(dir: Path, test: String, packageName: String, result: Result): String = report(dir, test, packageName).ifEmpty { result.tail() }.take(3000)

fun passed(report: String): Boolean = Regex("(?s).*<testsuite [^>]*tests=\"[1-9]\\d*\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*errors=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*failures=\"0\"[^>]*>.*").matches(report) &&
    Regex("(?s).*<testsuite [^>]*skipped=\"0\"[^>]*>.*").matches(report)

/** The row of a table that contains [text] must list each version in its last cell. */
fun testedOn(file: Path, text: String, vararg versions: String) {
    val rows = file.readLines().filter { it.startsWith("|") && text in it }
    check(rows.size == 1, "${rows.size} rows of ${file.fileName} contain $text")
    if (rows.size != 1) return
    val cells = rows[0].split(Regex("""(?<!\\)\|""")).dropLastWhile { it.isEmpty() }
    val last = cells.last().trim()
    for (version in versions) check(version in last.split(Regex(",\\s*|\\s+")), "${file.fileName}, $text: the last cell should name $version")
}

/** The code span that follows [before]. */
fun quote(markdown: String, before: String): String {
    val at = markdown.indexOf(before)
    if (at < 0) return "missing: $before"
    return Regex("`([^`]+)`").find(markdown.substring(at + before.length))?.groupValues?.get(1) ?: "missing"
}

fun block(markdown: String, marker: String, language: String): String =
    Regex("```$language\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(markdown).map { it.groupValues[1] }.firstOrNull { it.startsWith(marker) }
        ?: throw IllegalStateException("No $language block with $marker")

fun check(ok: Boolean, problem: String) {
    checks++
    if (!ok) problems += problem
}

fun read(file: Path): String = file.readText()

fun flat(markdown: String): String = markdown.replace(Regex("\\s+"), " ")

fun versionsOf(artifact: String): List<String> =
    Regex("<version>([^<]+)</version>").findAll(read(download("$artifact/maven-metadata.xml"))).map { it.groupValues[1] }.toList()

fun newest(versions: List<String>, prefix: String): String = versions.filter { it.startsWith(prefix) }.maxWithOrNull { a, b -> compare(a, b) }!!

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

/** Downloads and unpacks Maven, after checking its SHA-512. */
fun maven(): Path {
    val home = cache.resolve("apache-maven-$mavenVersion")
    if (Files.exists(home.resolve("bin/mvn"))) return home
    val path = "org/apache/maven/apache-maven/$mavenVersion/apache-maven-$mavenVersion-bin.zip"
    val file = download(path)
    val expected = read(download("$path.sha512")).trim().split(Regex("\\s+"))[0]
    if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(file))).equals(expected, ignoreCase = true)) {
        throw IOException("Wrong SHA-512 for $file")
    }
    val part = Files.createTempDirectory(cache, "unpack")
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
    Files.move(part.resolve("apache-maven-$mavenVersion"), home, StandardCopyOption.ATOMIC_MOVE)
    return home
}

/** Metadata is loaded again once a day. */
fun download(path: String): Path {
    val name = path.substringAfterLast('/')
    val target = cache.resolve(if (name == "maven-metadata.xml") path.replace('/', '_') else name)
    val metadata = path.endsWith("maven-metadata.xml")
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

if (Runtime.version().feature() != 21) {
    System.err.println("Run this with JDK 21, the version the pitfalls were tested on.")
    exitProcess(2)
}
Files.createDirectories(repository)
work = Files.createTempDirectory("verify-flowable")
val allExamples = examples()
check(allExamples.keys == setOf("helper", "before", "after", "migration"), "examples.md should have a helper, a before, an after and a migration example: ${allExamples.keys}")
versions()
probes(allExamples)
links()
notes.forEach { println("NOTE: $it") }
problems.forEach(::println)
println("$checks checks, ${problems.size} errors")
exitProcess(if (problems.isEmpty()) 0 else 1)
