# Spring Modulith Examples (brewery)

Learning project for Spring Modulith: one modular-monolith app that grows phase by phase. The plan and current status live in `PLAN.md`.

## Build / run

- JDK 25 is required; the shell default may be older: prefix commands with `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64`.
- Build + tests: `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw clean verify` (Testcontainers needs Docker).
- Changed modules only: `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw verify -Pchanged-modules` (`spring-modulith-junit`; skips module tests that a root-package or test-helper change affects, so run the full build before committing).
- Run: `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw spring-boot:run` (database connection: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`; see README).
- Requests: `brewery.http` (IntelliJ HTTP Client).

## Stack

Java 25, Spring Boot 4.2.0, Spring Modulith 2.2.0 (BOM), jMolecules (`jmolecules-bom` matching Modulith's), Spring Data JDBC, Flyway, PostgreSQL 18, Testcontainers 2.x, Maven Wrapper.

## Conventions

- One app, one Maven project. Root package `com.nazjara.brewery`; every direct sub-package is an application module.
- Module root package = its API (service facade, event and DTO records). Entities, repositories and controllers go in sub-packages (`internal`, `web`), which other modules must not use.
- Cross-module references go through the API or events, never internal types. `ModularityTests` (`ApplicationModules.verify()`) must stay green.
- Aggregates reference other aggregates by id only. Annotate every aggregate `@AggregateRoot` with an `@Identity` id (instead of Spring Data's `@Id`) and every value type inside one `@ValueObject`: `verify()` enforces the jMolecules DDD rules on annotated types only.
- Schema changes go through Flyway migrations in `src/main/resources/db/migration`.
- On a Spring Modulith version bump, diff `org/springframework/modulith/events/jdbc/schemas/v2/schema-postgresql.sql` in the new `spring-modulith-events-jdbc` sources against `V5__event_publication.sql`; any difference needs a new migration (the registry table is ours to evolve).
- Records for DTOs and events. Lombok only for `@Slf4j` / `@RequiredArgsConstructor`.
- Javadoc on every class and public method in API, service, config and bootstrap code: explain what Modulith does under the hood and name the microservices mechanism it replaces.
- Keep the domain thin; each phase shows a Modulith feature, not business logic. Design the idiomatic Modulith way; do not mirror the old microservices' shape.
- No deprecated APIs: the compiler is configured with `showDeprecation`/`showWarnings`; a build must produce no deprecation warnings.
- Test containers use `postgres:18`.
- Config is mirrored across environments: the same property keys everywhere, only values change (env vars with defaults in `application.properties`; tests set the same keys via `DynamicPropertyRegistrar`).
