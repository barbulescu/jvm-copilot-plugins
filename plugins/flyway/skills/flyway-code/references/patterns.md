# Flyway setup and migrations

Each example ran on PostgreSQL 17 with Spring Boot 3.5.16 (Flyway 11.7.2) and 4.2.1 (Flyway 12.11.0), and with the Maven
and Gradle plugins of Flyway 13.15.0, on Java 25.

## Spring Boot 4

```xml
<!-- flyway: boot 4 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-flyway</artifactId>
</dependency>
<dependency>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-database-postgresql</artifactId>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
  <scope>runtime</scope>
</dependency>
```

## Spring Boot 3

```xml
<!-- flyway: boot 3 -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-core</artifactId>
</dependency>
<dependency>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-database-postgresql</artifactId>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
  <scope>runtime</scope>
</dependency>
```

With Gradle, the same as `implementation("org.springframework.boot:spring-boot-starter-flyway")`,
`implementation("org.flywaydb:flyway-database-postgresql")` and `runtimeOnly("org.postgresql:postgresql")`.

The settings that matter, in `application.properties`:

```properties
# flyway: properties
spring.jpa.hibernate.ddl-auto=validate
spring.flyway.postgresql.transactional-lock=false
```

`transactional-lock=false` makes Flyway hold a session lock instead of a transaction, so that
`create index concurrently` can run; see the pitfalls.

## Migrations

`src/main/resources/db/migration`:

```sql
-- flyway: V1__create_orders.sql
create table orders (
    id bigint generated always as identity primary key,
    customer_id bigint not null,
    total numeric(12, 2) not null
);
```

```sql
-- flyway: V2__index_orders_customer.sql
create index concurrently orders_customer on orders (customer_id);
```

```sql
-- flyway: R__order_totals.sql
create or replace view order_totals as
select customer_id, count(*) as orders, sum(total) as total
from orders
group by customer_id;
```

A Java migration as a Spring bean; Spring Boot hands it to Flyway:

```java
// flyway: java migration
package com.acme.shop.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

@Component
public class V3__Seed_orders extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().prepareStatement("insert into orders (customer_id, total) values (?, ?)")) {
            statement.setLong(1, 1);
            statement.setBigDecimal(2, new java.math.BigDecimal("9.20"));
            statement.executeUpdate();
        }
    }
}
```

After the start, `flyway_schema_history` has, in this order: `1 create orders`, `2 index orders customer`,
`3 Seed orders` and the repeatable `order totals`.

## The Maven plugin

```xml
<!-- flyway: maven plugin -->
<plugin>
  <groupId>org.flywaydb</groupId>
  <artifactId>flyway-maven-plugin</artifactId>
  <version>13.15.0</version>
  <configuration>
    <locations>
      <location>filesystem:src/main/resources/db/migration</location>
    </locations>
  </configuration>
  <dependencies>
    <dependency>
      <groupId>org.flywaydb</groupId>
      <artifactId>flyway-database-postgresql</artifactId>
      <version>13.15.0</version>
    </dependency>
    <dependency>
      <groupId>org.postgresql</groupId>
      <artifactId>postgresql</artifactId>
      <version>42.7.15</version>
    </dependency>
  </dependencies>
</plugin>
```

For `create index concurrently`, in the `<properties>` of the project:

```xml
<!-- flyway: maven lock -->
<flyway.postgresql.transactional.lock>false</flyway.postgresql.transactional.lock>
```

```bash
./mvnw flyway:migrate -Dflyway.url=jdbc:postgresql://localhost:5432/shop -Dflyway.user=shop -Dflyway.password=secret
```

## The Gradle plugin

The JDBC driver and the database module go on the class path of the build script:

```kotlin
// flyway: gradle plugin
buildscript {
    dependencies {
        classpath("org.flywaydb:flyway-database-postgresql:13.15.0")
        classpath("org.postgresql:postgresql:42.7.15")
    }
}

plugins {
    id("org.flywaydb.flyway") version "13.15.0"
}

flyway {
    locations = arrayOf("filesystem:src/main/resources/db/migration")
}
```

For `create index concurrently`, in `gradle.properties`:

```properties
# flyway: gradle lock
flyway.postgresql.transactional.lock=false
```

```bash
./gradlew flywayMigrate -Pflyway.url=jdbc:postgresql://localhost:5432/shop -Pflyway.user=shop -Pflyway.password=secret
```

On Gradle 9.9 the plugin warns `The Project.getProperties method has been deprecated. This will fail with an error in
Gradle 10.`
