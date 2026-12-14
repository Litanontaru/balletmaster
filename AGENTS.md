# Balletmaster — Project Engineering & Agent Policy

## 1. Git & Commit Policy

- **Radically small atomic commits:** one logical change = one commit. Never mix contract refactoring, new public API methods, bugfixes in adjacent components, or documentation into the same commit.
- **No squash commits:** preserve a granular, step-by-step commit history where every commit compiles cleanly (zero Kotlin warnings) and passes tests.
- **Plan the split first:** before starting any task that spans more than one logical step, propose the exact sequence of small atomic commits and get agreement before editing code.
- **Review before commit:** never run `git commit` without explicit user review and approval.

## 2. Architecture & Kotlin Design

- **Respect ISP and package boundaries:** keep interfaces narrow and role-specific. Do not leak implementation-layer types (e.g., `context.*`) into root public API contracts (`org.dmg.balletmaster`), and do not add test-only methods to production interfaces.
- **Non-nullability discipline:** treat changing `T` to `T?` in Kotlin as a serious contract change. Do not relax a non-null parameter to nullable just to merge two distinct scenarios into one signature — use separate overloads or explicit types.
- **No magic strings for contracts:** use enums or centralized constants for storage key segments, log operation identifiers (`storeOp`), and structured field names.
- **Keep components cohesive:** avoid anemic utility classes, unnecessary object proliferation, and bloated telescoping constructors.
- **Observability discipline:** log absolute observed timestamps/values (e.g., `leaseUntil`, `deadlineNanos`, `checkedAtNanos`) rather than precomputed deltas; never log user payloads or sensitive exception details.

## 3. Testing Policy

- **Direct unit tests per component:** every newly extracted or non-trivial class (e.g., codecs, storage adapters, lock managers, policies) must have dedicated unit tests covering normal, boundary, and negative/corrupt-input cases — do not rely solely on high-level `BalletMaster` workflow tests.
- **Contract suites for pluggable backends:** backend abstractions must be verified by reusable conformance tests covering semantics, edge cases, and concurrency races.
- **Clean verification on renames/deletes:** run `mvn clean test` after deleting or renaming classes so stale `.class` files cannot mask breakages.
