# What still runs in the engine

Run these queries on a copy of production before a process is replaced, and again before the engine is removed. They
are plain SQL on the engine's tables. Tested on H2 with the tables of Flowable 7.2.0 and 8.0.0.

```sql
-- The definitions with running instances, by version
select d.KEY_, d.VERSION_, count(*) as INSTANCES
from ACT_RU_EXECUTION e
join ACT_RE_PROCDEF d on d.ID_ = e.PROC_DEF_ID_
where e.PARENT_ID_ is null
group by d.KEY_, d.VERSION_
order by d.KEY_, d.VERSION_
```

Where the instances wait. A boundary event has an execution of its own, so a user task with a timer shows twice: once
with the id of the task, once with the id of the timer.

```sql
-- Where the instances wait
select d.KEY_, e.ACT_ID_, count(*) as INSTANCES
from ACT_RU_EXECUTION e
join ACT_RE_PROCDEF d on d.ID_ = e.PROC_DEF_ID_
where e.ACT_ID_ is not null
group by d.KEY_, e.ACT_ID_
order by d.KEY_, e.ACT_ID_
```

```sql
-- The open user tasks, by candidate group and assignee
select t.TASK_DEF_KEY_, i.GROUP_ID_, t.ASSIGNEE_, count(*) as TASKS
from ACT_RU_TASK t
left join ACT_RU_IDENTITYLINK i on i.TASK_ID_ = t.ID_ and i.TYPE_ = 'candidate'
group by t.TASK_DEF_KEY_, i.GROUP_ID_, t.ASSIGNEE_
order by t.TASK_DEF_KEY_, i.GROUP_ID_
```

```sql
-- The timers, with their first and last due date
select j.ELEMENT_ID_, count(*) as TIMERS, min(j.DUEDATE_) as FIRST_DUE, max(j.DUEDATE_) as LAST_DUE
from ACT_RU_TIMER_JOB j
group by j.ELEMENT_ID_
order by j.ELEMENT_ID_
```

```sql
-- The jobs that failed for good
select j.ELEMENT_ID_, j.EXCEPTION_MSG_, count(*) as JOBS
from ACT_RU_DEADLETTER_JOB j
group by j.ELEMENT_ID_, j.EXCEPTION_MSG_
order by j.ELEMENT_ID_
```

```sql
-- The variables of the running instances, by type
select d.KEY_, v.NAME_, v.TYPE_, count(*) as VARIABLES
from ACT_RU_VARIABLE v
join ACT_RU_EXECUTION e on e.ID_ = v.PROC_INST_ID_
join ACT_RE_PROCDEF d on d.ID_ = e.PROC_DEF_ID_
group by d.KEY_, v.NAME_, v.TYPE_
order by d.KEY_, v.NAME_
```

The type says where the value is, for the SQL that moves the instances:

| Type | Column of `ACT_RU_VARIABLE` |
|---|---|
| `string`, `json` | `TEXT_` |
| `integer`, `long` | `LONG_` |
| `boolean` | `LONG_`: 1 or 0 |
| `double` | `DOUBLE_` |
| `localdate` | `LONG_`: days since 1970-01-01 |
| `serializable`, `longString` | `BYTEARRAY_ID_`: bytes in `ACT_GE_BYTEARRAY`, which SQL cannot read. Move these instances with Java, through `RuntimeService.getVariables` |
