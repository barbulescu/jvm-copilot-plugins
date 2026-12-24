# A process and its replacement

An order approval: the stock is reserved, a small order ships at once, and a large one waits for a manager. When no
manager decides within two days, the order is cancelled. The process runs on the engine first, then as a service with a
table, and the instances that wait move from the engine into the table.

`// flowable: before` marks the tests of the process, `// flowable: after` the replacement with its tests, and
`// flowable: migration` the test of the SQL that moves the instances. All three live in one package, as they do while
the migration runs, and work on Flowable 7.2 with Spring Boot 3.5 and Flowable 8.0 with Spring Boot 4.2. The
replacement needs no Flowable: only `spring-boot-starter-jdbc`.

`Warehouse` stands for the system that holds the stock. Both versions call it, and the tests read what it was asked to
do:

```java
// flowable: helper
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.stereotype.Component;

@Component
public class Warehouse {
    private final List<String> calls = new CopyOnWriteArrayList<>();

    public void reserve(String orderId) {
        calls.add("reserve " + orderId);
    }

    public void ship(String orderId) {
        calls.add("ship " + orderId);
    }

    public void cancel(String orderId) {
        calls.add("cancel " + orderId);
    }

    public List<String> callsFor(String orderId) {
        return calls.stream().filter(call -> call.endsWith(" " + orderId)).map(call -> call.substring(0, call.indexOf(' '))).toList();
    }
}
```

## The process

`src/main/resources/processes/orderApproval.bpmn20.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
             xmlns:flowable="http://flowable.org/bpmn" targetNamespace="orders">
  <process id="orderApproval" name="Order approval" isExecutable="true">
    <startEvent id="start"/>
    <sequenceFlow id="toReserve" sourceRef="start" targetRef="reserve"/>
    <serviceTask id="reserve" name="Reserve stock" flowable:expression="${warehouse.reserve(orderId)}"/>
    <sequenceFlow id="toCheck" sourceRef="reserve" targetRef="checkAmount"/>
    <exclusiveGateway id="checkAmount" default="small"/>
    <sequenceFlow id="large" sourceRef="checkAmount" targetRef="approve">
      <conditionExpression xsi:type="tFormalExpression">${amount > 1000}</conditionExpression>
    </sequenceFlow>
    <sequenceFlow id="small" sourceRef="checkAmount" targetRef="ship"/>
    <userTask id="approve" name="Approve order" flowable:candidateGroups="managers"/>
    <boundaryEvent id="approvalTimeout" attachedToRef="approve" cancelActivity="true">
      <timerEventDefinition>
        <timeDuration>P2D</timeDuration>
      </timerEventDefinition>
    </boundaryEvent>
    <sequenceFlow id="timedOut" sourceRef="approvalTimeout" targetRef="cancel"/>
    <sequenceFlow id="decided" sourceRef="approve" targetRef="decision"/>
    <exclusiveGateway id="decision" default="rejected"/>
    <sequenceFlow id="approved" sourceRef="decision" targetRef="ship">
      <conditionExpression xsi:type="tFormalExpression">${approved}</conditionExpression>
    </sequenceFlow>
    <sequenceFlow id="rejected" sourceRef="decision" targetRef="cancel"/>
    <serviceTask id="ship" name="Ship" flowable:expression="${warehouse.ship(orderId)}"/>
    <sequenceFlow id="toShipped" sourceRef="ship" targetRef="shipped"/>
    <endEvent id="shipped"/>
    <serviceTask id="cancel" name="Cancel" flowable:expression="${warehouse.cancel(orderId)}"/>
    <sequenceFlow id="toCancelled" sourceRef="cancel" targetRef="cancelled"/>
    <endEvent id="cancelled"/>
  </process>
</definitions>
```

One test for each path. The async executor is off, so the timer runs only when the test runs it.

```java
// flowable: before
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.flowable.engine.ManagementService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.job.api.Job;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "flowable.async-executor-activate=false")
class OrderApprovalProcessTest {
    @Autowired
    RuntimeService runtime;

    @Autowired
    TaskService tasks;

    @Autowired
    ManagementService management;

    @Autowired
    Warehouse warehouse;

    String start(long amount) {
        String orderId = UUID.randomUUID().toString();
        runtime.startProcessInstanceByKey("orderApproval", orderId, Map.of("orderId", orderId, "amount", amount));
        return orderId;
    }

    Task approval(String orderId) {
        return tasks.createTaskQuery().processInstanceBusinessKey(orderId).taskCandidateGroup("managers").singleResult();
    }

    @Test
    void smallOrderShipsAtOnce() {
        String orderId = start(500);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "ship");
        assertThat(approval(orderId)).isNull();
    }

    @Test
    void largeOrderWaitsForApprovalThenShips() {
        String orderId = start(2000);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve");
        tasks.complete(approval(orderId).getId(), Map.of("approved", true));
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "ship");
    }

    @Test
    void rejectedOrderIsCancelled() {
        String orderId = start(2000);
        tasks.complete(approval(orderId).getId(), Map.of("approved", false));
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "cancel");
    }

    @Test
    void undecidedOrderIsCancelledAfterTwoDays() {
        String orderId = start(2000);
        String instanceId = runtime.createProcessInstanceQuery().processInstanceBusinessKey(orderId).singleResult().getId();
        Job timer = management.createTimerJobQuery().processInstanceId(instanceId).singleResult();
        assertThat(timer.getDuedate().toInstant()).isBetween(Instant.now().plus(Duration.ofDays(2)).minusSeconds(60), Instant.now().plus(Duration.ofDays(2)));
        Job due = management.moveTimerToExecutableJob(timer.getId());
        management.executeJob(due.getId());
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "cancel");
        assertThat(approval(orderId)).isNull();
    }

    @Test
    void decidedOrderWaitsNoLonger() {
        String orderId = start(2000);
        tasks.complete(approval(orderId).getId(), Map.of("approved", true));
        assertThat(approval(orderId)).isNull();
    }
}
```

## The replacement

The table, in a migration of the project's database tool, and here in `src/test/resources/schema.sql`:

```sql
create table order_approval (order_id varchar(36) primary key, amount bigint not null, status varchar(30) not null, approval_due_at timestamp)
```

Each path is a method. A decision and the timer change the status only where it is still `WAITING_FOR_APPROVAL`: when
no row changes, the order did not wait, and the decision fails. So two decisions, or a decision and the timer, never
both win, also with the scheduled method running on several nodes.

```java
// flowable: after
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Configuration
@EnableScheduling
class SchedulingConfiguration {
}

@Service
class OrderApproval {
    static final long LIMIT = 1000;
    static final Duration DECISION_TIME = Duration.ofDays(2);

    private final JdbcClient jdbc;
    private final Warehouse warehouse;
    private final TransactionTemplate transaction;

    OrderApproval(JdbcClient jdbc, Warehouse warehouse, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.warehouse = warehouse;
        this.transaction = transaction;
    }

    @Transactional
    public void start(String orderId, long amount) {
        warehouse.reserve(orderId);
        if (amount > LIMIT) {
            jdbc.sql("insert into order_approval (order_id, amount, status, approval_due_at) values (?, ?, 'WAITING_FOR_APPROVAL', ?)")
                .params(orderId, amount, Timestamp.from(Instant.now().plus(DECISION_TIME))).update();
        } else {
            jdbc.sql("insert into order_approval (order_id, amount, status) values (?, ?, 'SHIPPED')").params(orderId, amount).update();
            warehouse.ship(orderId);
        }
    }

    @Transactional
    public void decide(String orderId, boolean approved) {
        int changed = jdbc.sql("update order_approval set status = ?, approval_due_at = null where order_id = ? and status = 'WAITING_FOR_APPROVAL'")
            .params(approved ? "SHIPPED" : "CANCELLED", orderId).update();
        if (changed == 0) {
            throw new IllegalStateException("Order " + orderId + " does not wait for approval");
        }
        if (approved) {
            warehouse.ship(orderId);
        } else {
            warehouse.cancel(orderId);
        }
    }

    public List<String> waitingForApproval() {
        return jdbc.sql("select order_id from order_approval where status = 'WAITING_FOR_APPROVAL' order by approval_due_at").query(String.class).list();
    }

    @Scheduled(fixedDelayString = "${orders.timeout-check:60000}")
    public void cancelOverdue() {
        cancelOverdue(Instant.now());
    }

    public void cancelOverdue(Instant now) {
        List<String> overdue = jdbc.sql("select order_id from order_approval where status = 'WAITING_FOR_APPROVAL' and approval_due_at <= ?")
            .params(Timestamp.from(now)).query(String.class).list();
        for (String orderId : overdue) {
            transaction.executeWithoutResult(status -> {
                int changed = jdbc.sql("update order_approval set status = 'CANCELLED', approval_due_at = null where order_id = ? and status = 'WAITING_FOR_APPROVAL'")
                    .params(orderId).update();
                if (changed == 1) {
                    warehouse.cancel(orderId);
                }
            });
        }
    }
}

@SpringBootTest
class OrderApprovalTest {
    @Autowired
    OrderApproval orders;

    @Autowired
    Warehouse warehouse;

    String start(long amount) {
        String orderId = UUID.randomUUID().toString();
        orders.start(orderId, amount);
        return orderId;
    }

    @Test
    void smallOrderShipsAtOnce() {
        String orderId = start(500);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "ship");
        assertThat(orders.waitingForApproval()).doesNotContain(orderId);
    }

    @Test
    void largeOrderWaitsForApprovalThenShips() {
        String orderId = start(2000);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve");
        orders.decide(orderId, true);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "ship");
    }

    @Test
    void rejectedOrderIsCancelled() {
        String orderId = start(2000);
        orders.decide(orderId, false);
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "cancel");
    }

    @Test
    void undecidedOrderIsCancelledAfterTwoDays() {
        String orderId = start(2000);
        orders.cancelOverdue(Instant.now().plus(Duration.ofDays(1)));
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve");
        orders.cancelOverdue(Instant.now().plus(Duration.ofDays(2)).plusSeconds(60));
        assertThat(warehouse.callsFor(orderId)).containsExactly("reserve", "cancel");
        assertThat(orders.waitingForApproval()).doesNotContain(orderId);
    }

    @Test
    void decidedOrderWaitsNoLonger() {
        String orderId = start(2000);
        orders.decide(orderId, true);
        assertThat(orders.waitingForApproval()).doesNotContain(orderId);
        assertThatThrownBy(() -> orders.decide(orderId, false)).isInstanceOf(IllegalStateException.class);
    }
}
```

## Moving the instances that wait

The instances that wait for a manager move into the table with their amount and the due date of their timer. The
business key is the order id. The amount is a `long` variable, so its value is in `LONG_`. Run it in the same
transaction as the deletion of the instances from the engine:

```sql
insert into order_approval (order_id, amount, status, approval_due_at)
select e.BUSINESS_KEY_, v.LONG_, 'WAITING_FOR_APPROVAL', j.DUEDATE_
from ACT_RU_EXECUTION e
join ACT_RE_PROCDEF d on d.ID_ = e.PROC_DEF_ID_
join ACT_RU_EXECUTION w on w.PROC_INST_ID_ = e.ID_ and w.ACT_ID_ = 'approve'
join ACT_RU_VARIABLE v on v.EXECUTION_ID_ = e.ID_ and v.NAME_ = 'amount'
left join ACT_RU_TIMER_JOB j on j.PROCESS_INSTANCE_ID_ = e.ID_ and j.ELEMENT_ID_ = 'approvalTimeout'
where d.KEY_ = 'orderApproval' and e.PARENT_ID_ is null
```

The test runs it from `src/test/resources/move-waiting-orders.sql`, and then decides the order with the new service:

```java
// flowable: migration
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flowable.engine.ManagementService;
import org.flowable.engine.RuntimeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "flowable.async-executor-activate=false")
class MoveWaitingOrdersTest {
    @Autowired
    RuntimeService runtime;

    @Autowired
    ManagementService management;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    OrderApproval orders;

    @Autowired
    Warehouse warehouse;

    @Test
    void ordersThatWaitMoveIntoTheTable() throws IOException {
        String waiting = UUID.randomUUID().toString();
        String instanceId = runtime.startProcessInstanceByKey("orderApproval", waiting, Map.of("orderId", waiting, "amount", 2000L)).getId();
        String shipped = UUID.randomUUID().toString();
        runtime.startProcessInstanceByKey("orderApproval", shipped, Map.of("orderId", shipped, "amount", 500L));
        Timestamp due = new Timestamp(management.createTimerJobQuery().processInstanceId(instanceId).singleResult().getDuedate().getTime());

        String move = new ClassPathResource("move-waiting-orders.sql").getContentAsString(StandardCharsets.UTF_8);
        transaction.executeWithoutResult(status -> {
            List<String> moved = jdbc.sql("select PROC_INST_ID_ from ACT_RU_EXECUTION where ACT_ID_ = 'approve'").query(String.class).list();
            jdbc.sql(move).update();
            moved.forEach(id -> runtime.deleteProcessInstance(id, "moved to order_approval"));
        });

        assertThat(orders.waitingForApproval()).contains(waiting).doesNotContain(shipped);
        assertThat(jdbc.sql("select approval_due_at from order_approval where order_id = ?").params(waiting).query(Timestamp.class).single()).isEqualTo(due);
        assertThat(runtime.createProcessInstanceQuery().processInstanceBusinessKey(waiting).count()).isZero();
        orders.decide(waiting, true);
        assertThat(warehouse.callsFor(waiting)).containsExactly("reserve", "ship");
    }
}
```
