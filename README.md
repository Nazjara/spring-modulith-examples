# Spring Modulith Examples — Brewery

A brewery (beer catalog, inventory, orders) built as a **modular monolith** with [Spring Modulith](https://spring.io/projects/spring-modulith). The domain comes from a microservices version of the same app (Spring Boot 2.3, JMS, gateway, discovery, config server); this project shows what each of those mechanisms becomes inside one process.

## Requirements

- JDK 25
- PostgreSQL 18 (see [Configuration](#configuration))
- Docker for tests (Testcontainers)

## Build and run

```bash
./mvnw clean verify
./mvnw spring-boot:run
```

`./mvnw verify -Pchanged-modules` runs only the tests affected by your git changes (B4).

## Configuration

The database connection is set the same way in every environment: `spring.datasource.*` in `application.properties`, filled from environment variables. Only the values differ.

| Variable | Default |
|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/brewery` |
| `DB_USERNAME` | `brewery` |
| `DB_PASSWORD` | `brewery` |

Tests set the same three properties from the Testcontainers database (`TestcontainersConfiguration`).

## Stack

Java 25 · Spring Boot 4.2.0 · Spring Modulith 2.2.0 · jMolecules · Spring Data JDBC · Flyway · PostgreSQL 18 · OpenTelemetry · Testcontainers

## Phases

### Phase 0 — Scaffolding

Spring Boot app with the Modulith BOM, Spring Data JDBC, Flyway and PostgreSQL; tests run against Testcontainers. No modules yet.

### Phase 1 — Modules and their boundaries

Three modules, each a direct sub-package of `com.nazjara.brewery`:

```
catalog    ← no dependencies           allowedDependencies = {}
inventory  ← no dependencies           allowedDependencies = {}
order      → catalog                   allowedDependencies = "catalog"
```

- **Module = package.** The module's root package is its API (`CatalogService`, `BeerInfo`, …); `internal` (aggregates, repositories) and `web` (controllers) are private to the module, although the Java classes are `public`. Other modules get records, never aggregates.
- **`ApplicationModules.verify()`** (`ModularityTests`) reads the bytecode and fails on use of another module's internal types, on cycles, and on dependencies not listed in `allowedDependencies`. It runs as a plain unit test with no Spring context. `spring.modulith.runtime.verification-enabled=true` runs the same check at startup, so a violating build does not start (`APPLICATION FAILED TO START … Spring Modulith application module verification was enabled and failed!`).
- **`allowedDependencies` only restricts.** Without it, a module may use the API of any module. With it, only the listed targets. A bare name (`"catalog"`) covers the module's root package only; a named interface needs `"catalog::events"`; `"catalog::*"` covers all named interfaces but **not** the root package. Listing a module never opens its internals. `ModularityTests` enforces the declarations on every build and pins the resulting graph.
- **`order → catalog` is a method call.** `OrderService.place` validates UPCs through `CatalogService` in the same thread and transaction before storing anything; an unknown UPC is a 400 and no order exists. This removes the old `VALIDATE_ORDER_QUEUE` / `VALIDATE_ORDER_RESPONSE_QUEUE` round trip and the `VALIDATION_PENDING` state.
- **Data:** one Flyway migration per module (`V1__catalog.sql`, `V2__inventory.sql`, `V3__order.sql`), schema and initial rows together. Modules reference each other's rows by UPC.
- **`spring-modulith-runtime`** provides the startup verification.

Requests: `brewery.http`.

### Phase 2 — Events between modules

Order allocation is an asynchronous conversation between `order` and `inventory`:

```
order ──OrderPlaced────────────────────▶ inventory   reserve stock (all or nothing)
order ◀──OrderAllocated / OrderAllocationFailed──── inventory
order ──OrderCancelled─────────────────▶ inventory   release stock
```

```
catalog    ← no dependencies           allowedDependencies = {}
inventory  → order                     allowedDependencies = "order"
order      → catalog                   allowedDependencies = "catalog"
```

- **Events can go both ways; type dependencies can't.** `verify()` finds cycles from type references (a listener's parameter, a call, a field), not from the direction events travel. `order` declares all four event types, including the replies. `inventory` listens to `order`'s events and publishes `order`'s reply types, so it depends on `order`; `order` listens only to its own types and does not depend on `inventory`. If `inventory` owned the reply type instead (say `StockAllocated`), `order`'s listener would reference it and `verify()` would report the cycle `order → inventory → order`. The microservices never showed this coupling because each service kept its own copy of `AllocateOrderRequest` / `AllocateOrderResult` and only JSON crossed the wire.
- **`@ApplicationModuleListener`** = `@Async` + `@Transactional(REQUIRES_NEW)` + `@TransactionalEventListener` (after commit). The listener sees an event only if the publishing transaction commits, runs on a task-executor thread (`task-N` in the logs), and has its own transaction. `POST /orders` therefore returns `NEW`; the order becomes `ALLOCATED` or `ALLOCATION_FAILED` a moment later.
- **Publish inside a transaction.** If no transaction is active when an event is published, Spring skips every `@ApplicationModuleListener` for it and logs that only at debug level. `ModularityTests` passes an extra ArchUnit rule to `verify()` (`VerificationOptions.andAdditionalVerifications`): every method that calls `ApplicationEventPublisher.publishEvent` must be `@Transactional`, on the method or its class, so a forgotten annotation fails the build. It cannot see self-invocation, where the annotation is present but bypassed.
- **Async needs `@EnableAsync`.** Since Phase 4, `spring-modulith-events-core` (part of the registry starter) enables it unless the app declares its own; without a registry it can't be used, so Phase 2 declared `@EnableAsync` itself.
- **Failure behaviour (no registry until Phase 4):** an exception in a listener rolls back only that listener's transaction and is logged; nothing retries it. If the app stops between the order commit and the listener, the event is lost. The order stays `NEW`.
- **Statuses:** `NEW → ALLOCATED | ALLOCATION_FAILED → CANCELLED`. Cancelling a `NEW` order is a 409: the async allocation could otherwise run after the cancellation and reserve stock for a cancelled order.
- **Inventory side:** `Allocation` aggregate (`V4__inventory_allocation.sql`) records what was reserved per order, referencing the order by id with no foreign key. Stock rows are read with `SELECT … FOR UPDATE` (`@Lock(PESSIMISTIC_WRITE)`) in UPC order, so concurrent allocations of the same beer can't oversell. A repeated `OrderPlaced` for an already allocated order is ignored.
- **Tests:** `BreweryIntegrationTests` waits for the asynchronous outcome with Awaitility.

### Phase 3 — Module integration tests

`@ApplicationModuleTest` is a `@SpringBootTest` cut down to one module: component scanning, auto-configuration packages and Spring Data repositories are limited to the included modules (plus the root package), beans of other modules are removed from the context, and `ApplicationModules.verify()` runs first. Everything inside the module stays real: database, Flyway schema, transactions, after-commit async listener dispatch. A module test checks the module against its infrastructure; `BreweryIntegrationTests` (full app) checks the modules against each other.

| Bootstrap mode | Loads |
|---|---|
| `STANDALONE` (default) | the module only |
| `DIRECT_DEPENDENCIES` | plus the modules it depends on |
| `ALL_DEPENDENCIES` | plus their dependencies, transitively |

- **Only injected beans count as dependencies, event types don't.** `order` injects `CatalogService`, so `DIRECT_DEPENDENCIES` brings `catalog` in. `inventory` uses only `order`'s event types, so `order` is absent from `inventory`'s test in every mode. Modules connected by events can be tested completely alone; a synchronous call pulls the other module in or forces a mock.
- **Mock another module only for a reason:** it is expensive or non-deterministic, its failures are hard to trigger, or another team owns it. `catalog` is none of these, so `OrderModuleTests` uses `DIRECT_DEPENDENCIES` and the real `catalog`. Removed beans are not replaced automatically: `order` in `STANDALONE` would not start without a `@MockitoBean CatalogService`.
- **The test plays the absent module.** `InventoryModuleTests` publishes `OrderPlaced` and expects `OrderAllocated` / `OrderAllocationFailed`; `OrderModuleTests` checks that placing an order publishes `OrderPlaced`, then publishes the replies itself and waits for the status to change.
- **`Scenario`** (test method parameter): `publish(event)` or `stimulate(...)`, then `andWaitForEventOfType(T.class).matching…(…).toArrive()` or `andWaitForStateChange(supplier, condition)`. `publish` runs in its own transaction, which `@ApplicationModuleListener`s need. Waiting is Awaitility on the app's task executor. An event expectation does nothing until `toArrive…` is called: without it the stimulus never runs and the test passes having tested nothing.
- **`AssertablePublishedEvents`** records every event published in the context during a test method, at `publishEvent` time, before the publisher's transaction commits. A recorded event is therefore not proof of delivery, and a reply may be visible before the listener's changes are committed: `InventoryModuleTests` waits for the stock change first, then expects the event. Leftover async work from an earlier test can publish into the current test's recording, so tests match on the order id.
- **Cost:** each module/mode combination is its own cached Spring context, and with `TestcontainersConfiguration` its own PostgreSQL container. Flyway runs all migrations in each.

### Phase 4 — Event Publication Registry

`spring-modulith-starter-jdbc` makes events durable. Every `publishEvent` writes one row per after-commit listener into `event_publication`, **in the publishing transaction**: the order and the record that `inventory` still has to handle it commit or roll back together (a transactional outbox). After commit, the listener runs as before, and the registry records the outcome:

```
place() tx:   INSERT beer_order + INSERT event_publication (PUBLISHED)      ── commit
task-N:       mark PROCESSING (own tx) → listener tx: listener + mark COMPLETED ── commit
                                                         └ exception → rollback, mark FAILED (own tx)
```

| Status | Meaning |
|---|---|
| `PUBLISHED` | Stored with the business data, listener not started |
| `PROCESSING` | Listener running |
| `COMPLETED` | Listener's transaction committed |
| `FAILED` | Listener threw, or the row was stuck too long (staleness) |
| `RESUBMITTED` | Claimed for another attempt (`completion_attempts` + 1) |
| `ABANDONED` | Failed as often as allowed, never retried again (B5) |

- **Schema through Flyway.** `V5__event_publication.sql` holds Modulith's v2 PostgreSQL schema; `spring.modulith.events.jdbc.schema-initialization.enabled=false`. Without that property the starter creates the table itself at startup, although its metadata documents `false` as the default. The table belongs to no module. **Upgrade obligation:** the table is now ours to evolve. On every Spring Modulith upgrade, diff `schemas/v2/schema-postgresql.sql` in the new `spring-modulith-events-jdbc` jar against V5 and add a migration for any change. The starter's own initializer would not do it either: it only runs `CREATE TABLE IF NOT EXISTS` and never alters an existing table (Modulith's v1 → v2 change needed a manual migration). `EventPublicationRows` queries the same columns.
- **At-least-once delivery.** `COMPLETED` is written inside the listener's transaction, just before it commits (`spring.modulith.events.completion=in-listener`, the default since Modulith 2.2), so the listener's work and its completion commit together and a crash can't separate them. Duplicates still happen: a slow listener that outlives its staleness threshold is resubmitted while the first run may still commit. Every listener is idempotent: `inventory` ignores `OrderPlaced` for an order that already has an allocation, and `order` ignores a reply for an order that is no longer `NEW`. The check alone only covers duplicates that arrive one after another. Concurrent ones are possible too (a slow listener outliving its staleness threshold is resubmitted while still running): `inventory` is protected by the `UNIQUE` `allocation.order_id`, so the second insert fails and its stock change rolls back; `order` reads the order with `SELECT … FOR UPDATE` (`BeerOrderRepository.findLockedById`), so the duplicate waits, then sees the new status. Without the lock both would read `NEW`, and the later save could overwrite a cancellation committed in between.
- **Nothing retries on its own.** The registry stores and tracks; retrying is the app's job. `EventPublicationMaintenance` (root package) schedules `FailedEventPublications.resubmit(ResubmissionOptions)` every 30 s for `FAILED` rows at least 30 s old, at most 20 waiting to start per instance (`brewery.events.resubmission.*`). Each row is claimed with a conditional update before the listener runs again, so with several instances exactly one re-runs it. The job is not transactional: an enclosing transaction would hold the claimed rows locked while the listener tries to mark them `PROCESSING`.
- **Staleness monitor** (`spring.modulith.events.staleness.*`, 1 min): a row stuck in `PUBLISHED`, `PROCESSING` or `RESUBMITTED` (the instance died mid-listener) is marked `FAILED`, so the resubmission picks it up. Thresholds must exceed the slowest listener plus executor queueing, otherwise a slow but alive listener is re-run in parallel. It needs `@EnableScheduling`; `spring-modulith-moments` (in `starter-core`, active by default) already enables it, `EventPublicationMaintenance` declares it again so nothing depends on Moments.
- **No republish on restart.** `spring.modulith.events.republish-outstanding-events-on-restart` resubmits every incomplete row at startup, including rows other instances are processing right now, so each restart or rolling deploy duplicates in-flight work. Staleness plus scheduled resubmission recovers the same events by age instead.
- **Completion mode `update`:** completed rows stay for inspection; `EventPublicationMaintenance` deletes those completed more than 7 days ago, hourly (`brewery.events.purge.*`). `delete` would keep no history, `archive` moves rows to `event_publication_archive`.
- **Events are a persisted contract.** Rows hold the event as JSON plus its class name. Renaming or moving an event record, or changing its fields, breaks the retry of rows written before the change.
- **Poison events need a retry limit.** Without one, an event whose listener can never succeed stays `FAILED` and is resubmitted on every run, forever. Resubmission reads the oldest `FAILED` rows first, limited by `max-in-flight`, so once there are that many poison events, every run is spent on them and newer failures are never retried. `ResubmissionOptions.withFilter` can't exclude them: it is applied in memory after that limited query. B5 adds the limit.
- **Tests:** `OrderModuleTests` runs the real schedule shortened to 0.2 s: a repository spy throws once, the reply's row goes `FAILED`, is resubmitted and ends `COMPLETED` with 2 attempts; a repeated reply completes without changing the order. `InventoryModuleTests` publishes `OrderPlaced` twice and, once both rows are `COMPLETED`, checks that stock was taken once. `EventPublicationRows` reads the table, because the registry API lists completed and abandoned publications only.

See the lifecycle while the app runs:

```sql
SELECT event_type, listener_id, status, completion_attempts, publication_date, completion_date
FROM event_publication
ORDER BY publication_date DESC;
```

### Phase 7 — Documentation

`DocumentationTests` draws the module model that `ModularityTests` verifies, so the documentation is regenerated on every build and always matches the code. It is a plain unit test with no Spring context. `Documenter` comes with `spring-modulith-starter-test`. Output goes to `target/spring-modulith-docs` and is not committed:

| File | Content |
|---|---|
| `components.puml` | All modules and their dependencies (C4 component diagram): `Order` uses `Catalog`, `Inventory` listens to `Order` |
| `module-<name>.puml` | One module and its direct neighbours |
| `module-<name>.adoc` | Module canvas: description, base package, API services, bean references to other modules, events listened to |
| `all-docs.adoc` | One page including all diagrams and canvases |

- **Javadoc in the canvases.** The `spring-modulith-apt` annotation processor (next to Lombok in `maven-compiler-plugin`) extracts the Javadoc of main classes and `package-info.java` into `target/generated-spring-modulith/javadoc.json` at compile time. `Documenter` reads it for the module descriptions and the component and bean-reference entries.
- **Not Modulith-specific.** `ApplicationModules.of(...)` accepts any `@SpringBootApplication` class and treats its direct sub-packages as modules. An app without `package-info`/`@ApplicationModule` can still be documented, and the diagrams then show the dependencies it actually has.
- **Viewing.** The diagrams are PlantUML (GitHub renders only Mermaid, so nothing is committed): open the `.puml` files with IntelliJ's PlantUML Integration plugin, or `all-docs.adoc` with the AsciiDoc plugin.
- **Side effect.** `Documenter` also writes `target/classes/META-INF/spring-modulith/application-modules.json`, so a jar packaged after the tests contains the module model and the runtime reads it instead of scanning the packages at startup.
- **Only C4 level 3.** Internally `Documenter` builds a C4 model with one system, one container and one component per module, all without descriptions. It knows nothing about users or the database, and its model can't be extended. The full C4 description is hand-written (Phase 7b).

### Phase 7b — C4 model

`docs/architecture/workspace.dsl` describes the brewery with the [C4 model](https://c4model.com) in Structurizr DSL: the model (people, the system, its containers and components) is written once, and each diagram is a view of it.

| View | C4 level | Shows |
|---|---|---|
| `Context` | 1 | The API client and the Brewery system; no other systems |
| `Containers` | 2 | The application and PostgreSQL: a modular monolith is one container plus its database |
| `Components` | 3 | `catalog`, `inventory`, `order`, the Event Publication Registry and `EventPublicationMaintenance` inside the application |
| `PlaceOrder` | dynamic | Placing an order step by step: the call to `catalog`, then events through the registry |

- **Level 4 (code) is left out**, as C4 recommends: it changes with every commit, and the IDE draws class diagrams on demand.
- **Hand-written, so it can drift.** Levels 1–2 change rarely. Level 3 duplicates what `ModularityTests` checks and `Documenter` generates; when modules change, update `workspace.dsl` too.
- **View locally** (Docker; Structurizr Lite and the hosted service are retired, `local` replaces Lite):

  ```bash
  docker run -it --rm -p 8090:8080 -u "$(id -u):$(id -g)" -v "$PWD/docs/architecture:/usr/local/structurizr" structurizr/structurizr local
  ```

  Then open http://localhost:8090. Edits to `workspace.dsl` show after a page reload. The generated `workspace.json` and `.structurizr/` are ignored (all views use automatic layout).
- **Validate:** replace `local` with `validate -w /usr/local/structurizr/workspace.dsl`.

### Phase 8 — Observability and actuator

`spring-modulith-starter-insight` adds the module view at runtime; `spring-boot-starter-opentelemetry` sends traces and metrics over OTLP. One order is now a single trace across modules and threads:

```
http post /api/v1/orders
└─ Order > OrderController.place
   ├─ Catalog > CatalogService.findByUpc
   └─ Inventory > OrderAllocationListener.on(OrderPlaced)
      └─ Order > AllocationResultListener.on(OrderAllocated)
```

- **`/actuator/modulith`** returns the module structure as JSON: display name, base package, allowed and actual dependencies. It has no authentication here, like the rest of the app; a real deployment would restrict the actuator endpoints.
- **Module spans.** Modulith wraps controllers, beans exposed by a module and listeners for another module's events. Calls inside a module create no span. The async hop keeps the trace because Modulith's auto-configuration adds context propagation to the task executor.
- **One manual span.** `AllocationResultListener` is internal and listens to `order`'s own reply events (Phase 2), so Modulith does not see it as a module entry. It creates an observation with Modulith's name and tags, so it appears in traces and in the `module.invocations` timer. The module tags are explicit because Modulith otherwise copies them from the parent span, which belongs to `inventory`.
- **Metrics.** `module.invocations` (timer per module, invocation type and error) and `module.events.published` (counter per event type).
- **Event counters are approximate.** They increment at `publishEvent`, so a transaction that later rolls back is still counted, and they use the module that owns the event type: `OrderAllocated` counts under `order`, although `inventory` publishes it. `event_publication` remains the source of truth.
- **A retry is a new trace.** The registry stores no trace context, so a resubmitted listener starts its own trace, not linked to the failed attempt.
- **Logs** carry the trace and span ids in the console pattern, so a log line can be matched to its trace. They are not exported.

| Variable | Default |
|---|---|
| `OTLP_EXPORT_ENABLED` | `false` |
| `OTLP_TRACES_URL` | `http://localhost:4318/v1/traces` |
| `OTLP_METRICS_URL` | `http://localhost:4318/v1/metrics` |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` (keeps every trace; lower it under production traffic) |

See it in Grafana (traces, metrics and logs backend in one container):

```bash
docker run --rm --name brewery-lgtm -p 127.0.0.1:3000:3000 -p 127.0.0.1:4318:4318 grafana/otel-lgtm:0.34.0
```

```bash
OTLP_EXPORT_ENABLED=true ./mvnw spring-boot:run
```

Place an order from `brewery.http`, open http://localhost:3000, go to **Explore → Tempo**, and run the TraceQL query `{ name =~ ".*AllocationResultListener.*" }`. Metrics arrive once a minute in **Explore → Prometheus**, for example `module_invocations_milliseconds_count`.

### B3 — Architecture rules (jMolecules)

The domain types carry [jMolecules](https://github.com/xmolecules/jmolecules) DDD annotations: `@AggregateRoot` on `Beer`, `StockItem`, `Allocation` and `BeerOrder`, `@ValueObject` on `OrderLine` and `AllocationLine`, `@Identity` on the id fields. With `jmolecules-archunit` on the test classpath, `ApplicationModules.verify()` adds jMolecules' DDD rules by itself (`VerificationOptions.defaults()`); `ModularityTests` is unchanged.

- **Aggregates reference other aggregates by id only.** A field whose type is an aggregate root fails the build: `Field c.n.b.i.i.Allocation.stockItem refers to an aggregate root (c.n.b.i.i.StockItem). Rather use an identifier reference or Association!` Two more rules come with it: an aggregate must declare an `@Identity`, and a value object must not hold an aggregate.
- **What it adds to module boundaries.** Across modules, `verify()` already rejects such a field, because aggregates live in `internal` packages. The jMolecules rule also covers aggregates of the same module, and it keeps holding if an aggregate ever becomes part of a module's API.
- **Only annotated types are checked.** A new aggregate without `@AggregateRoot` is invisible to the rule, and so is a field referencing it.
- **`@Identity` replaces Spring Data's `@Id`.** Spring Data recognises jMolecules' annotation as the identifier, so one annotation serves both.
- **Versions.** `jmolecules-bom` 2025.0.2, the jMolecules versions Spring Modulith 2.2.0 is built against. Neither Spring Boot nor the Modulith BOM manages them.
- **Architecture styles.** With `jmolecules-layered-architecture`, `-hexagonal-` or `-onion-` on the classpath, `verify()` also checks the layers or ports declared by annotations. The brewery's `internal` packages mix domain types, repositories and listeners, so they map onto no single layer.
- **Custom rules.** Any ArchUnit rule can be added with `VerificationOptions.andAdditionalVerifications` (Phase 2's "publishers are `@Transactional`"). `withAdditionalVerifications` would replace the jMolecules rules instead of adding to them.

### B4 — Change-aware test execution

`spring-modulith-junit` skips test classes that the current git changes cannot affect. It is opt-in, in the Maven profile `changed-modules`, so `./mvnw clean verify` still runs everything:

```bash
./mvnw verify -Pchanged-modules
```

The profile adds the dependency and turns on JUnit's extension auto-detection, limited to `org.springframework.modulith.junit.*`. Each decision is logged:

```
▶️  Always executing tests in root modules.
▶️  Changes detected in module inventory, executing test.
⏸️  Test residing in module order not affected by changes!
```

- **Which changes.** Uncommitted and untracked files plus commits not yet pushed to the tracking branch. In CI, `-Dspring.modulith.test.reference-commit=<sha>` compares against a given commit instead.
- **Which tests run.** A module's tests run when a changed class is in that module or in any module it depends on, directly or not, events included. Tests in the root package always run. Any change to `pom.xml` or under `src/main/resources` or `src/test/resources` runs everything, and so does a change with no `.java` file in it.
- **What it misses.** Changed classes are matched against modules, so a change in the root package selects no module test. Editing `EventPublicationMaintenance` skips `OrderModuleTests`, which holds that class's abandoned-event tests. The same applies to changed test helpers such as `EventPublicationRows` or `TestcontainersConfiguration`. Run the full build before committing.
- **Per class, Maven only.** Whole test classes are skipped, never single methods. The condition switches itself off when tests are started from IntelliJ or Eclipse.
- **In this app the gain is small.** Four of the seven test classes are in the root package, including the slowest (`BreweryIntegrationTests`), and `inventory` depends on `order`, which depends on `catalog`. Only a change confined to `inventory` skips anything (`OrderModuleTests`, `BeerOrderTests`). It pays off in larger codebases with many modules.
- **`on-no-changes`.** Use `spring.modulith.test.on-no-changes=skip-all` to skip everything when no class changed; the `execute-none` listed in its configuration metadata fails.

### B5 — Abandoned event publications

Modulith 2.2 can give up on an event. A publication whose listener failed `spring.modulith.events.resubmission.abandon-after-attempts` times (5 here) becomes `ABANDONED`: it is never resubmitted, and Modulith has no API to revive it. This closes the poison-event problem from Phase 4: abandoned rows leave the `FAILED` queue, so they no longer block newer failures.

- **Exact limit.** Modulith checks the limit when a listener fails, but it compares the attempt count read *before* the resubmission incremented it, so the listener runs once more than configured. Rows the staleness monitor marks `FAILED` (a listener that hangs instead of throwing) are not checked at all. `EventPublicationMaintenance` therefore calls `FailedEventPublications.applyAbandonPolicy()` before each `resubmit`. That checks every `FAILED` row against its stored count, so both cases stop at exactly 5 attempts. The update only applies to rows that are still `FAILED`, so several instances can run it at the same time.
- **Custom rules.** `AbandonPolicy` beans can decide per publication (`ABANDON`, `RETAIN`, or `DEFAULT` for the attempt limit), for example to never give up on one event type. Not used here.
- **Where the rows stay.** In completion mode `update` an abandoned row stays in `event_publication` with `completion_date` set to when it was abandoned. The Phase 4 purge deletes `COMPLETED` rows only, so it never touches abandoned ones. In mode `delete` abandoning a row deletes it, and the event is gone without a trace; in mode `archive` it moves to `event_publication_archive`.
- **Someone has to act.** An abandoned event is a business step that never happened. If the allocation is abandoned, the order stays `NEW`, and cancelling a `NEW` order is a 409 (Phase 2), so nothing in the app can unblock it. Abandoned rows are never deleted automatically, because a scheduled purge would quietly drop cases nobody has looked at.
- **`/actuator/abandonedevents`** (`AbandonedEventsEndpoint`) is the operator's view. `GET` lists the abandoned publications with the event itself (it contains the order id) and the attempt count. Once the case is handled by hand, `DELETE /actuator/abandonedevents/{id}` removes the row: 204, or 404 if no abandoned publication has that id. Each deletion is logged. `FAILED` rows are not listed: they are still being retried, and the registry API has no query for them. The API doesn't expose the listener either; here each event type has a single listener, so the type identifies it.
- **Not secured**, like the rest of the app. In production, the actuator endpoints would need authentication (with `DELETE` limited to operators) and usually a separate management port (`management.server.port`), so that only the internal network can reach them. Alerting would watch the number of abandoned rows: Modulith logs an abandonment only at `DEBUG` (failed listener) or `INFO` (`applyAbandonPolicy`).
- **Tests:** in `OrderModuleTests` a repository spy throws on every save, so the reply's listener runs exactly 5 times and its row ends `ABANDONED` with 5 attempts. Without the `applyAbandonPolicy()` call it runs 6 times. Further tests check that the endpoint lists the row and deletes it, and that deleting an unknown id is a 404.

Requests: `brewery.http`.

## Microservices → Modulith

| Microservices | Modulith | Phase |
|---|---|---|
| Separate Spring Boot processes per service | Packages (application modules) inside one app | 0 |
| Gateway, discovery and config servers | Not needed: one process, one configuration | 0 |
| Service boundary = network + separate codebase | Module boundary = package, checked by `ApplicationModules.verify()` (test and startup) and `allowedDependencies` | 1 |
| Order validation over JMS (`ValidateOrderRequest` → `ValidateOrderResult`, `VALIDATION_PENDING`) | Direct call `OrderService` → `CatalogService` before the order is stored | 1 |
| `DataLoader` / `BeerInventoryBootstrap` `CommandLineRunner`s inserting data on every start | Flyway migrations per module, applied once | 1 |
| Allocation over JMS (`ALLOCATE_ORDER_QUEUE` → `AllocateOrderListener`, reply on `ALLOCATE_ORDER_RESPONSE_QUEUE` → `AllocationResultListener`) | `OrderPlaced` → `@ApplicationModuleListener` in `inventory` → `OrderAllocated` / `OrderAllocationFailed` → listener in `order`; after commit, on executor threads | 2 |
| Deallocation over JMS (`DEALLOCATE_ORDER_QUEUE` → `DeallocateOrderListener`) | `OrderCancelled` → `@ApplicationModuleListener` in `inventory` | 2 |
| Event classes copied into each service, JSON on the wire | One set of event records owned by `order`; the owner decides the dependency direction | 2 |
| Spring State Machine driving order status | Status transitions on the `BeerOrder` aggregate | 2 |
| Per-service test suite with stubbed neighbours (mocked Feign client, JMS test harness on the queues) | `@ApplicationModuleTest` per module (bootstrap mode decides which modules load) + `Scenario` / `AssertablePublishedEvents` | 3 |
| Message held by the JMS broker between send and receive; DB commit and send are two separate writes | Event Publication Registry: one `event_publication` row per event and listener, written in the publishing transaction | 4 |
| Broker redelivery of unacknowledged messages | Staleness monitor + scheduled `FailedEventPublications.resubmit` (`EventPublicationMaintenance`) | 4 |
| Dead-letter queue after a maximum number of delivery attempts, browsed and cleared in the broker console | `ABANDONED` after `abandon-after-attempts`, listed and deleted at `/actuator/abandonedevents` | B5 |
| Architecture diagrams drawn by hand, or Zipkin's dependency view built from runtime traffic | `Documenter`: diagrams and module canvases generated from the bytecode on every build | 7 |
| Sleuth spans per service and JMS hop, sent to Zipkin | Module spans and metrics from `spring-modulith-starter-insight`, sent over OTLP | 8 |
| Separate databases made sharing another service's objects impossible | Aggregates reference other aggregates by id, checked by jMolecules rules in `verify()` | B3 |
| Each service's pipeline ran only that service's tests | `spring-modulith-junit` runs the tests of changed modules and their dependents (`-Pchanged-modules`) | B4 |

## What a modular monolith gives up

The modules have the boundaries of services, checked at build time, without the network. That trade costs:

- **Independent deployment.** One artifact: a change to `catalog` redeploys `order` and `inventory`, and all modules share one release schedule.
- **Independent scaling.** More instances scale every module together. A module that needs more capacity than the others can only get more threads (`spring.task.execution.*`) or more instances of the whole app.
- **Fault isolation.** One JVM and one connection pool: a memory leak or a runaway listener in one module affects all of them, and a database outage stops the whole app. The registry still keeps events across a crash (Phase 4).
- **Technology choice.** One language, one Spring Boot version, one database. `verify()` checks Java types, not SQL: nothing but convention keeps a module's queries away from another module's tables.
- **Ownership by separation.** One repository and one build. Boundaries hold because `ModularityTests` fails, not because another team's code is out of reach.

In return: in-process calls, a business step and its events in one transaction (the registry is a transactional outbox), one deployment to operate, refactoring across modules in one commit, and no gateway, discovery or config server.

### When to split a module out

Split a module into its own service when it needs something the monolith can't give: its own scaling, its own release schedule, a separate team that keeps colliding with the others, isolation from the others' failures, or a different technology. Not for size alone: a large module is still cheaper to run inside the app.

The cost of a split depends on how the module is coupled:

- **`inventory` is the cheapest.** It depends on `order` only through event types, nothing calls it synchronously, and its tables reference orders by id with no foreign key. Splitting it means externalizing `OrderPlaced` and `OrderCancelled` to a broker (`@Externalized`; the registry delivers them at least once), sending the replies back the same way, and moving its tables to its own database.
- **`catalog` is the most expensive.** `order` calls it inside the order's transaction to validate UPCs. As a separate service that becomes a remote call that can fail or time out, or the asynchronous validation round trip of the old microservices.
