# Balletmaster Core — Technical Debt Backlog

Tracked items discovered during the Store Contract v0.2 code review (`b913d8a`).
Items are resolved via small, atomic commits and removed from this file as they are completed.

---

## Local Cleanups & Unit Testing

### TD-01 — Direct unit tests for extracted `core` components
- **Scope:** `JacksonPayloadCodec`, `StepStorage`, `StepLock`, `ExecutionState`, `LeasePolicy`.
- **Issue:** Newly extracted classes are mostly exercised indirectly via end-to-end `BalletMaster` workflow tests. Non-trivial logic (e.g., `JacksonPayloadCodec.toJavaType` for nested generics, star projections, `Unit`, primitives, malformed JSON; `StepStorage` handling missing/corrupt fields and unknown `status`) lacks direct unit tests.
- **Goal:** Add focused unit test suites per component covering normal, boundary, and negative/corrupt-input cases.

### TD-02 — Replace `storeOp` magic strings with an enum
- **Scope:** `StepLock`, `StepStorage`, `ProcessSupervisor`, `StoreStateConfigRepository`, `BalletEvents`.
- **Issue:** 13 `storeOp` log identifiers (`"lock_acquire"`, `"set_output"`, `"is_done"`, `"supervisor_step_check"`, `"state_versions_save"`, etc.) are passed as raw string literals, despite being part of the observability/investigation contract.
- **Goal:** Centralize them in an internal `StoreOp` enum for compile-time safety.

### TD-03 — Centralize storage key segment constants
- **Scope:** `StepStorage`, `StoreStateConfigRepository`.
- **Issue:** Key suffixes and prefixes (`"timeout"`, `"input"`, `"output"`, `"config:data:"`, `"config:versions:"`) are duplicated as raw string literals across methods instead of reusing centralized constants/helpers.
- **Goal:** Define key segment constants/enum and eliminate duplicated string concatenation.

### TD-04 — Cache escaped key segments / step prefix in `StepStorage`
- **Scope:** `StepStorage`.
- **Issue:** `stepPrefix(...)` runs `escapeKeySegment(...)` 5 times and rebuilds `"{op:opId:attempt}:suffix:step:"` on every Store call (4–6 times per step), even though `operationName`, `operationId`, and `attempt` are constant across a chain and `stepId`/`suffix` change only at step/milestone boundaries.
- **Goal:** Precompute/cache escaped segments and the active step prefix per step while preserving `attempt - 1` (Replay) and arbitrary `stepId` (`isDone`) lookups.

### TD-05 — Restore non-null `stepId` in `logStoreError`
- **Scope:** `BalletEvents`, `ProcessSupervisor`.
- **Issue:** Switching `ProcessSupervisor` to batch reads caused `logStoreError(..., stepId: StepId?, ...)` to weaken a non-null `StepId` parameter to nullable and pass `steps.singleOrNull()`, creating inconsistent log output between 1-step and multi-step configs.
- **Goal:** Keep single-step `logStoreError` strictly non-null (`stepId: StepId`) and add a dedicated operation/batch-scoped overload without nullable `stepId`.

### TD-06 — Decouple `Try` from `context.TechStatus`
- **Scope:** `Try`, `TechStatus`, `BalletLog`.
- **Issue:** Root public API type `org.dmg.balletmaster.Try` directly depends downward on `org.dmg.balletmaster.context.TechStatus` (leaky abstraction / inverted package dependency).
- **Goal:** Introduce a clean root-package status interface (e.g., `ExecutionStatus` in `org.dmg.balletmaster`, mirroring `StepId`) implemented by `TechStatus`, and type `Try.State` against that interface.

---

## Architectural Refactors

### TD-07 — Remove test-only `Store.getLong` from production contract
- **Scope:** `Store`, `InMemoryStore`, `StoreContractTest`, lease tests.
- **Issue:** `Store.getLong` is never called in production code (`StepLock` uses only conditional write primitives); it exists solely for test assertions.
- **Goal:** Remove `getLong` from `Store` and verify lease behavior via conditional operation outcomes (or an `internal` test inspection helper on `InMemoryStore`).

### TD-08 — Segregate `Store` interfaces (ISP)
- **Scope:** `Store`, `InMemoryStore`, `StepLock`, `StepStorage`, `ProcessSupervisor`, `StoreStateConfigRepository`, `StoreContractTest`.
- **Issue:** The 11-method `Store` bundles three distinct roles: `Long` lease primitives (`StepLock`), step execution records (`StepStorage` + read-only `ProcessSupervisor`), and document KV (`StoreStateConfigRepository`). This bloats test doubles, gives read-only `ProcessSupervisor` write access, and forces heterogeneous backends into a single EAV model.
- **Goal:** Split into narrow, role-specific interfaces (e.g., lease store, step record/status store, config KV store) that single backends like `InMemoryStore` / `RedisStore` can still implement together while relational backends can back each role with dedicated tables.

### TD-09 — Remove low-level storage plumbing from `ProcessSupervisor`
- **Scope:** `ProcessSupervisor`, `StepStorage` / new read-only status reader (depends on TD-08).
- **Issue:** `ProcessSupervisor.resolveWithConfig` constructs raw keys (`StepStorage.outputKey`), passes `"status"`, and compares against `"SUCCESS"` directly.
- **Goal:** Delegate step status lookup to a dedicated high-level status-reading collaborator so `ProcessSupervisor` operates strictly on `(operationName, operationId, attempt, suffix, steps)`.

### TD-10 — PostgreSQL & large/binary payload compatibility in storage contract
- **Scope:** `Store` (segregated interfaces from TD-08), `PayloadCodec`, `StepStorage`.
- **Issue:** Representing `:output` as `Map<String, String>` with plain JSON `String` payloads does not fit large/binary/compressed payloads well and conflicts with relational PostgreSQL schemas (separate `status` column + `BYTEA`/`JSONB` payload column).
- **Goal:** Separate flat `status` metadata from `payload` representation (`ByteArray` or pluggable typed representation) cleanly across Redis and PostgreSQL backends.

### TD-11 — Eliminate `KType` / `typeOf<R>()` threading across execution layers
- **Scope:** `Step`, `InternalContext`, `ContextImpl`, `StepStorage`, `PayloadCodec`.
- **Issue:** `resultType: KType` is threaded through 5 layers (`Step.map` → `replayOrExecute` → `InternalContext.originalOutput` → `ContextImpl` → `StepStorage` → `PayloadCodec`) and forces `Step.map` to be `inline` with `reified R`.
- **Goal:** Re-evaluate serialization strategy (e.g., self-describing codec vs step-level type metadata) to remove `KType` plumbing from core execution interfaces.

### TD-12 — Simplify constructors and dependency wiring (DI)
- **Scope:** `BalletMaster`, `ContextImpl`.
- **Issue:** `BalletMaster` has grown to 6 constructor parameters and `ContextImpl` has 4 telescoping constructors duplicating internal graph wiring (`ExecutionState`, `ExecutionLog`, `StepStorage`, `StepLock`).
- **Goal:** Introduce a concise configuration/factory structure inside framework-free `core` (leaving Spring Boot auto-configuration for a dedicated starter module later).
