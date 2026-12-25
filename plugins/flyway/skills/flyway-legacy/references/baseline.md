# A baseline, step by step

Each step ran on PostgreSQL 17 with the Flyway Maven plugin 13.15.0 and the Maven plugin setup of the flyway-code skill,
on Java 25. The database `shop` stands for production; its schema was made by Hibernate's `ddl-auto=update`:

```sql
-- legacy: schema
create table customers (id bigserial primary key, name varchar(255) not null);
create table orders (id bigserial primary key, customer_id bigint not null references customers (id), total numeric(12, 2));
create index orders_customer on orders (customer_id);
create view big_orders as select * from orders where total > 1000;
```

## Dump the schema

```bash
# legacy: dump
pg_dump --schema-only --no-owner --no-privileges --dbname=postgresql://shop:secret@localhost:5432/shop \
  | grep -v -E '^\\(un)?restrict ' > src/main/resources/db/migration/V1__baseline.sql
```

The `grep` removes the two lines `\restrict` and `\unrestrict` with a random key, after the header and at the end. Left
in, Flyway stops at the first of them with `syntax error at or near "\"`.

The first real change:

```sql
-- legacy: V2__add_customer_email.sql
alter table customers add column email varchar(320);
```

## Migrate

On the existing database, with the baseline settings:

```bash
# legacy: migrate existing
./mvnw flyway:migrate -Dflyway.url=jdbc:postgresql://localhost:5432/shop -Dflyway.user=shop -Dflyway.password=secret \
  -Dflyway.baselineOnMigrate=true -Dflyway.baselineVersion=1
```

`flyway_schema_history` then has two rows: `1 << Flyway Baseline >>` of type `BASELINE`, and `2 add customer email`.
Running the same command again adds nothing.

On an empty database, such as a new environment, the same command runs both migrations: `1 baseline` and
`2 add customer email`.

## Compare

Dump both the same way, without the history table, and compare:

```bash
# legacy: compare
for db in shop fresh; do
  pg_dump --schema-only --no-owner --no-privileges --exclude-table=flyway_schema_history \
    --dbname=postgresql://shop:secret@localhost:5432/$db | grep -v -E '^\\(un)?restrict ' > $db.sql
done
diff shop.sql fresh.sql
```

`diff` prints nothing: the database built from the migrations has the schema of production.
