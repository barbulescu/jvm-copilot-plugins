---
name: flowable-to-spring-boot
description: Migrate Flowable BPMN processes to plain Spring Boot process by process, without changing what the application does - the state of each instance in a table of your own, service tasks to methods in one transaction, gateways to if and switch, user tasks to a status and an endpoint, timers to a due date and a @Scheduled method, async tasks to a job table, retries to @Retryable, and history to an audit table. Writes a test for each path through the process against the engine first, and runs the same scenarios against the replacement. Finds the instances that still run with SQL on the engine's tables, moves them into the new table or lets them finish, and removes the engine and its 45 or 62 tables. Tested on Flowable 7.2 with Spring Boot 3.5 and Flowable 8.0 with Spring Boot 4.2. Use when asked to remove Flowable, replace a BPMN process with code, or plan such a migration. To write or review Flowable processes, use flowable-code.
---

# Replace Flowable processes with plain Spring Boot

Four rules decide everything here:

1. **The behavior stays the same, or the difference is written down.** Each row of `references/mapping.md` says what
   behaves differently.
2. **Tests first.** Before a process changes, one test for each path through it runs against the engine. The same
   scenarios then run against the replacement.
3. **The instances that run are data.** Never remove the engine while an instance of a process runs: let it finish,
   or move it into the new table.
4. **One process at a time.** The engine and the replacement run in the same application until the last process is
   gone.

## 1. Find the versions

As in step 1 of the flowable-code skill: Flowable, its engines, Spring Boot and Java. The replacement keeps the Spring
Boot version.

## 2. List the processes

The elements of each process, counted:

```bash
grep -rhoE '<(startEvent|endEvent|serviceTask|scriptTask|userTask|sendTask|receiveTask|businessRuleTask|callActivity|subProcess|exclusiveGateway|parallelGateway|inclusiveGateway|eventBasedGateway|intermediateCatchEvent|intermediateThrowEvent|boundaryEvent|timerEventDefinition|messageEventDefinition|signalEventDefinition|errorEventDefinition)\b' --include='*.bpmn20.xml' --include='*.bpmn' src | sort | uniq -c
```

The code that uses the engine:

```bash
grep -rnE 'RuntimeService|TaskService|HistoryService|ManagementService|RepositoryService|JavaDelegate|ExecutionListener|TaskListener' --include='*.java' --include='*.kt' src
```

In the database, the queries of `references/inventory.md` show the definitions with running instances, where they
wait, the open user tasks, the timers, the jobs that failed for good, and the types of the variables. Run them on a copy
of production. Show the result as a table and propose an order: first processes without running instances, last the
ones with many instances that wait for a long time.

## 3. Model the state

For each process, one table with one row for each instance: the business key, a status for each place where the
process waits (a user task, a timer, a message) and for each end, a due date for each timer, and one typed column for
each variable the process reads. Each path through the process becomes a method that changes the status with a
conditional update (`... where status = 'WAITING_FOR_APPROVAL'`): when no row changes, the instance was not waiting
there, and the method fails.

## 4. Replace one process

1. **Test each path** against the engine. Run the tests: they pass.
2. **Write the table and the service**, with the rows of `references/mapping.md`.
3. **Run the same scenarios** against the service. They pass.
4. **Start new instances in the service:** the code that called `startProcessInstanceByKey` calls the service.
5. **Decide for the instances that run:** let them finish on the engine, or move them with SQL from the engine's
   tables into the new table, and delete them from the engine in the same transaction.
6. **Delete the BPMN file,** its beans that only the process used, and its tests, once no instance of it runs.

`references/examples.md` shows a process with an approval and a timer, its replacement, the tests of both, and the SQL
that moves the instances that wait.

## 5. Remove Flowable

When the queries of `references/inventory.md` find no running instance, and the history is exported if anyone needs
it:

1. Remove the Flowable starter, the `flowable.*` properties and the BPMN files.
2. Drop the tables in a migration of the project's database tool (Flyway, Liquibase). List them from the catalog: the
   names that start with `ACT_` or `FLW_`, 45 tables for `flowable-spring-boot-starter-process` and 62 for
   `flowable-spring-boot-starter`. `drop table ... cascade` dropped them all. Flowable's own drop scripts, in its jars
   under `db/drop`, stopped on H2 at an index that belongs to a constraint, and the engine's `schemaDrop()` left 33
   tables. Test the migration on a copy of the database.

## 6. Verify

1. Run all tests with the project's wrapper, `./mvnw verify` or `./gradlew build`.
2. For each process that you replaced, the scenarios that ran against the engine pass against the service.
3. Run the queries of `references/inventory.md` again: no instance of a replaced process is left.
4. Report the differences that remain, by process. If you could not run something, say so.

## Reviews

Report in this order, each with the file, the line and the consequence:

1. A process removed while instances of it run
2. A status change without a condition on the old status: two decisions, or a decision and a timer, both win
3. A timer replaced by a scheduled method that runs on each node without a conditional update
4. A difference in behavior that is not written down

## Sources

- [Process instance migration](https://www.flowable.com/open-source/docs/bpmn/ch08-ProcessInstanceMigration),
  [BPMN constructs](https://www.flowable.com/open-source/docs/bpmn/ch07b-BPMN-Constructs)
- [Async executor and jobs](https://www.flowable.com/open-source/docs/bpmn/ch18-Advanced)
- [Task execution and scheduling](https://docs.spring.io/spring-boot/reference/features/task-execution-and-scheduling.html),
  [resilience features of Spring Framework 7](https://docs.spring.io/spring-framework/reference/core/resilience.html)
