---
name: flowable-code
description: Write, review and upgrade Flowable BPMN processes on Spring Boot for the project's Flowable and Spring Boot versions - service tasks that call Spring beans, async tasks, timers, user tasks, gateways, process variables, deployment and versions, history, and tests with the engine's services. Knows the behavior that surprises, each tested on Flowable 7.2 with Spring Boot 3.5 and Flowable 8.0 with Spring Boot 4.2 - a failing service task that undoes the start, the engine joining the caller's transaction, async jobs tried three times ten seconds apart and then parked as dead letter jobs, async branches that run one after another, maps and objects stored with Java serialization, a changed BPMN file that leaves running instances on the old version, history that grows without end, and the 45 or 62 tables that the engine creates itself. Use when writing, reviewing or upgrading Flowable processes. To replace Flowable with plain Spring Boot, use flowable-to-spring-boot.
---

# Flowable processes on Spring Boot

**A process is state in the engine's tables, and code that runs in the caller's transaction.** A failing service task
undoes the start of the process. An async task that fails three times waits as a dead letter job, and nobody is told.
Read `references/pitfalls.md` before you write or review a process.

## Rules

- **Service tasks call Spring beans:** `flowable:expression="${warehouse.reserve(orderId)}"`, or
  `flowable:delegateExpression="${reserveStock}"` for a `JavaDelegate`. The bean holds the logic and is tested without
  the engine.
- **Mark a task async** (`flowable:async="true"`) where a failure must not undo what came before, or a slow call must
  not hold the caller. Then someone watches the dead letter jobs.
- **Variables are simple values:** strings, numbers, booleans, dates, and JSON. No maps, lists or other objects: the
  engine stores them with Java serialization.
- **Business data stays in your own tables.** The process holds its key, the business key of the instance.
- **A changed BPMN file is a new version,** and the instances that run stay on theirs. Decide for each change whether
  they finish on the old version or move to the new one.
- **Turn on history cleaning:** `flowable.enable-history-cleaning=true`, and `flowable.history-cleaning-after`.
- **Test each path** of the process, timers included.

## 1. Find the versions

| What | Where |
|---|---|
| Flowable | the version of `flowable-spring-boot-starter` or `flowable-spring-boot-starter-process`, often the property `flowable.version` |
| Spring Boot | the `spring-boot-starter-parent` or the `org.springframework.boot` plugin |
| Engines | `flowable-spring-boot-starter-process` runs the process engine; `flowable-spring-boot-starter` adds CMMN, DMN and the app engine |

Each Flowable release is built on one Spring Boot line:

| Flowable | Spring Boot | Java |
|---|---|---|
| 7.0 | 3.1 | 17 |
| 7.1 | 3.3 | 17 |
| 7.2 | 3.5 | 17 |
| 8.0 | 4.0 | 17 |

Flowable 8.0 also runs on Spring Boot 4.2; the pitfalls were tested there. State the result in one line, for example
"Flowable 7.2 with the process engine only, on Spring Boot 3.5 and Java 21, from `pom.xml`".

## 2. Write the process

- Give each element an id: the ids are in the engine's tables, in the tests, and in the SQL of a migration.
- Put the conditions of an exclusive gateway in `conditionExpression`, and give the gateway a `default` flow.
- Write timers as ISO 8601 durations or dates: `P2D`, `PT4H`.
- Start an instance with its business key: `runtimeService.startProcessInstanceByKey("orderApproval", orderId, variables)`.
- Keep the BPMN files in `src/main/resources/processes/`, where Spring Boot deploys them from.

The "before" example of the flowable-to-spring-boot skill is a process of this kind, with its tests.

## 3. Test the process

- `@SpringBootTest` with `flowable.async-executor-activate=false`, so jobs only run when the test runs them.
- Start with `RuntimeService`, find tasks with `TaskService.createTaskQuery()`, and complete them with variables.
- Fire a timer: `ManagementService.createTimerJobQuery()`, `moveTimerToExecutableJob(id)`, then `executeJob(id)`.
- One test for each path through the process.

## 4. Upgrade

Upgrade Flowable and Spring Boot together, to the next row of the table. The engine updates its tables at the first
start, because `flowable.database-schema-update` is `true`: back up the database first, and start one node before the
others. Flowable 8.0 needs Spring Boot 4 and uses Jackson 3 for JSON variables.

## 5. Verify

1. Run the tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. For each process that you changed, say what happens to the instances that run.
3. Report what you ran and the result. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. Async tasks without a way to see their dead letter jobs, and service tasks that call other systems without being
   async
2. Variables that the engine serializes: maps, lists, objects
3. Changes to a BPMN file without a decision for the instances that run
4. History without cleaning
5. Logic in expressions instead of beans

## Sources

- [Spring Boot](https://www.flowable.com/open-source/docs/bpmn/ch05a-Spring-Boot),
  [configuration](https://www.flowable.com/open-source/docs/bpmn/ch03-Configuration)
- [Deployment and versions](https://www.flowable.com/open-source/docs/bpmn/ch06-Deployment),
  [process instance migration](https://www.flowable.com/open-source/docs/bpmn/ch08-ProcessInstanceMigration)
- [BPMN constructs](https://www.flowable.com/open-source/docs/bpmn/ch07b-BPMN-Constructs),
  [async executor](https://www.flowable.com/open-source/docs/bpmn/ch18-Advanced)
- [Releases](https://github.com/flowable/flowable-engine/releases)
