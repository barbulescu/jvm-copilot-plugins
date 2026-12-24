# From BPMN to plain Spring Boot

Tested on Flowable 7.2.0 with Spring Boot 3.5.16 and Flowable 8.0.0 with Spring Boot 4.2.1, on H2 and Java 21, through
the example in `examples.md`. "Rule" means no test: the replacement does the same thing by construction, or the
difference depends on the code you write.

| BPMN | Spring Boot | What behaves differently | Tested on |
|---|---|---|---|
| Start event, `startProcessInstanceByKey(key, businessKey, variables)` | A `@Transactional` method that inserts the row | Nothing: both run in the caller's transaction | Flowable 7.2, Flowable 8.0 |
| Service task | A method call in the same transaction | Nothing: a failure undoes the start in both | Rule |
| Exclusive gateway with conditions and a default flow | `if` or `switch`, with an `else` | Nothing | Flowable 7.2, Flowable 8.0 |
| User task with candidate groups | A status, a query for the rows that wait, and a method that decides with a conditional update | A second decision fails with an exception; on the engine the task is gone, and the code finds no task | Flowable 7.2, Flowable 8.0 |
| Boundary timer on a user task | A due date column, and a `@Scheduled` method that changes the rows that are due with a conditional update | The scheduled method runs on each node: the conditional update lets one of them win. A timer that was due while the application was down runs at the next poll | Flowable 7.2, Flowable 8.0 |
| Timer start event | `@Scheduled(cron = "...")` | It runs on each node: guard it with a conditional update or a lock | Rule |
| Async service task (`flowable:async="true"`) | A row in a job table, and a `@Scheduled` method that claims due rows with a conditional update | The engine tried 3 times, 10 seconds apart, and kept the job that failed; the replacement retries as the code says | Rule |
| Retries of a job (`failedJobRetryTimeCycle`) | Spring Boot 4: `@Retryable` around the call; Spring Boot 3.5: Spring Retry; or a count of attempts in the job table | `@Retryable` retries in memory: after a restart the count starts again | Rule |
| Parallel gateway | Calls one after another, or `CompletableFuture` for calls that may run at the same time; a counter in the row when the branches wait | Nothing, if the join waits for all branches | Rule |
| Message, signal, receive task | A method that checks the status, called by the listener or the endpoint that received the message | Nothing | Rule |
| Error boundary event | `try` and `catch` | Nothing | Rule |
| Call activity, embedded subprocess | A method, or a service of its own with its own table | Nothing | Rule |
| Process variables | Typed columns in the row | SQL can read and index them | Rule |
| History (`ACT_HI_*`) | An audit table written in the same transaction, or domain events | Only what the code writes is kept | Rule |
| DMN decision table | A method with `switch` or a list of rules in code, and a parameterized test | Business users no longer edit the table | Rule |
