# Flowable behavior that surprises

Tested on Flowable 7.2.0 with Spring Boot 3.5.16 and Flowable 8.0.0 with Spring Boot 4.2.1, with
`flowable-spring-boot-starter-process` on H2 and Java 21. Both versions behave the same in each row, except where the
last cell names one.

| Pitfall | What happens | Instead | Tested on |
|---|---|---|---|
| A service task that throws | The exception reaches the caller of `startProcessInstanceByKey`, and the start is undone: no instance and no history | Make the task async where the start must stay, or let the caller handle the exception | Flowable 7.2, Flowable 8.0 |
| The caller's transaction | The engine joins it: a rollback of the caller removes the new instance together with the business data | Start the process in the same transaction as the business data it belongs to | Flowable 7.2, Flowable 8.0 |
| An async task that throws | The start succeeds. The job is tried 3 times, 10 seconds apart (`asyncFailedJobWaitTime` and `defaultFailedJobWaitTime` are `10`), then moved to the dead letter jobs with the exception message. The instance waits there for good | Watch `ACT_RU_DEADLETTER_JOB`, and after the fix move the jobs back with `managementService.moveDeadLetterJobToExecutableJob(id, retries)` | Flowable 7.2, Flowable 8.0 |
| Async tasks on parallel branches | They run one after another, not at the same time: the jobs of one instance are exclusive. With `flowable:exclusive="false"` they run at the same time, but at the join one job fails with `was updated by another transaction concurrently`, and its task runs a second time | Keep them exclusive, or make the tasks that are not exclusive safe to run twice | Flowable 7.2, Flowable 8.0 |
| A `Map`, a `List` or a `Serializable` object as a variable | Stored with Java serialization: type `serializable`, bytes in `ACT_GE_BYTEARRAY`. A change to the class can break the instances that run, and SQL cannot read the value | Simple values, or JSON: an `ObjectNode` is stored as type `json`, as text in `TEXT_` | Flowable 7.2, Flowable 8.0 |
| An object that is not `Serializable`, such as a record | The start fails: `couldn't find a variable type that is able to serialize` | Simple values or JSON | Flowable 7.2, Flowable 8.0 |
| A string of more than 4000 characters | Stored as type `longString` in `ACT_GE_BYTEARRAY`, not in `TEXT_` | Keep long text in your own tables | Flowable 7.2, Flowable 8.0 |
| A `LocalDate` | Stored as type `localdate`, as days since 1970 in `LONG_` | Mind it in SQL on the engine's tables | Flowable 7.2, Flowable 8.0 |
| A changed BPMN file | At the next start it becomes a new version of the definition; an unchanged file does not. The instances that run stay on their version, even at a task that the new version no longer has | Decide for each change: let them finish, or move them with the process instance migration API | Flowable 7.2, Flowable 8.0 |
| History | Level `AUDIT`, and no cleaning: the `ACT_HI_*` tables grow without end | `flowable.enable-history-cleaning=true`, and `flowable.history-cleaning-after` (by default `365d`) | Flowable 7.2, Flowable 8.0 |
| The tables | `flowable.database-schema-update` is `true`: the engine creates and updates its own tables at the start, outside Flyway or Liquibase. `flowable-spring-boot-starter-process` creates 45 tables, `flowable-spring-boot-starter` 62 | Back up before an upgrade; list them before a migration | Flowable 7.2, Flowable 8.0 |
| JSON variables on Flowable 8 | Flowable 8.0 uses Jackson 3 (`tools.jackson`). A Jackson 2 `ObjectNode` is still stored as type `json` | Jackson 3 nodes for new code | Flowable 8.0 |
