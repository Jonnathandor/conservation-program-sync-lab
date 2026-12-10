# Meadowline Program Sync: bounded delivery plan

## Purpose and status

Build a fictional conservation data-quality application in this existing repository. The lab is the backend foundation, not a separate codebase to combine or the completed full-stack product. No real organization integration or real data is in scope.

Implemented evidence:

- `src/main/java/com/jonnathangarcia/conservationsync/ProgramImportController.java`: multipart `POST /api/imports` and result counters.
- `ProgramCsvParser.java` and `ProgramImportService.java` in the same directory: CSV ingestion, source-ID uniqueness, updates only for strictly newer timestamps, unsupported-status/malformed-value quarantine, and atomic upload processing.
- `src/main/resources/db/migration/V1__create_program_record_table.sql` and `V2__create_program_record_quarantine_table.sql`: canonical and quarantine storage.
- `src/test/java/com/jonnathangarcia/conservationsync/`: integration coverage for rollback of canonical/quarantine writes on unexpected database failure and file-level header rejection without database writes.
- `README.md` and `examples/demo-import.csv`: reproducible disposable demo and documented boundaries.

Completed upload receipts now persist an ID, processing-completion timestamp and counters, retrievable through the POST Location header. A local React/TypeScript upload/history UI and Spring Security session sign-in are now implemented for one synthetic shared demo account. Failed-attempt lifecycle/audit, business roles/per-user ownership, reporting, and outbound delivery remain unimplemented.

## Accepted technical direction

Use a modular monolith with Java/Spring, JDBC, Flyway and PostgreSQL, plus a React/TypeScript operational UI. Serve UI and API from the same origin in one application with PostgreSQL. Plan Docker Compose for local development and CI/container demo proof later; none is added by this document. Retain the current toolchain until compatibility or security evidence warrants a change. See [architecture decision](decisions/001-architecture.md).

## Intended user journeys

- Signed-in users upload files and see outcomes and import history.
- Stewards inspect records/exceptions, correct source data, and resubmit with traceable outcomes.
- Managers inspect summaries and data freshness using explicitly agreed definitions.
- Support follows traceable failures and recovery, including mock delivery outcomes.

These journeys guide slices; they do not approve every underlying business rule or every possible feature in the broader vision.

## Milestones and observable acceptance

| Milestone | Observable completion |
| --- | --- |
| 1. Contract validation | Agreed file/row error contract; missing, duplicate, blank or extra column names produce HTTP 400 file-level rejection with no database writes; existing valid CSV behavior stays compatible. |
| 2. Durable lifecycle and audit | Each accepted upload has an ID, durable outcome/counts, and traceable failure; rollback leaves no partial canonical/quarantine writes. Crash/retry state transitions are explicitly designed and tested. |
| 3. First browser vertical slice | A user signs in, uploads the synthetic CSV, reads counters/errors, and finds that upload in history. Server authorization and session/CSRF controls are tested. |
| 4. Record and exception review | Steward can inspect records and reasons and follow correction/resubmission lineage; manager summary/freshness values reconcile with fixtures under agreed definitions. |
| 5. Mock delivery and recovery | Durable mock outbound work demonstrates retries, idempotency and a traceable final outcome without a real external system. |
| 6. Release proof | CI runs relevant checks; accessibility, security/access control and bounded load checks have recorded results; container deployment/demo, recovery and cleanup are reproducible. Public hosting requires suitable controls and explicit cost/deployment approval. |

Milestone 3's local-demo slice adds server-enforced demo-role access, session/CSRF protection, upload result/error UX and paged completed history. It does not resolve steward/manager permissions or multi-user data ownership. The password comes from the environment; no external identity service or public deployment is added. Real-browser file-upload verification remains pending the local testing tool's file-access permission.

Milestone 2's first bounded slice saves completed CSV import receipts atomically with data writes and retrieves them by ID. It does not record failed or interrupted attempts, add lifecycle states, or provide a history list. Those still require explicit failure/retry design before broader lifecycle work. The next user-facing direction remains the browser upload/history journey, rather than unrelated backend expansion.

Milestone 1's bounded **CSV header validation** slice is implemented locally under the contract below, with HTTP/database tests. Other field-validation rules remain separate decisions; this slice does not add UI or audit.

## Approved CSV header contract

- Require all five existing column names in any order: `source_id`, `region_code`, `status`, `area_hectares`, `source_updated_at`.
- Reject missing, duplicate, blank and extra column names with HTTP 400 and a clear error code.
- Reject the whole file before row processing, with no database writes, including no canonical or quarantine writes.
- Preserve successful uploads using the existing contract; accepting reordered valid headers must remain supported.

These semantics are implemented. With no existing custom error convention, this slice uses JSON fields `code` and `message`, with code `INVALID_CSV_HEADERS` and a fixed message listing the expected names/rules (see `README.md`). Names stay case-sensitive and retain existing surrounding-whitespace trimming. Empty files fail the required-name check; valid header-only files keep the existing zero-counter success response. Broken CSV syntax outside this header check remains a separate limitation.

## Rejected-row review slice

New completed CSV receipts show their own rejected rows, failed fields, and correction guidance. The reviewer corrects the source file and resubmits it through the existing upload flow. Older receipts still show their counts without row details; the app does not infer a historical link. The correction-history follow-up adds an explicit link from a completed retry to the selected prior receipt; users can navigate both ways. Linking records the user's intent to retry, not proof that a particular rejected row was fixed. Accepted Records now provides a read-only view of current canonical data, including exact source-ID search. Per-row resolution, historical snapshots, manager reporting, and production access policy remain out of scope.

## Contract decisions still required

Compatibility recommendation: retain `POST /api/imports`, existing counter names, and `PLANNED`/`ACTIVE`/`COMPLETED` unless an explicit contract decision authorizes change.

| Question | Current behavior / decision needed |
| --- | --- |
| Regions | Lab fixtures use `MB`/`SK`; design uses `NORTH`/`CENTRAL`/`SOUTH`. No catalogue validation exists. Choose a catalogue before enforcement. |
| Field rules | Agree required/nonblank semantics, lengths, numeric bounds/precision/rounding, case normalization, UTC/offset handling, and upload byte/row bounds. Database constraints alone are not the proposed product contract. |
| Freshness | Agree threshold, clock, and display/summary definition before reporting. |
| Older/tied versions | Lab counts older/equal timestamps unchanged. Design proposes stale quarantine and equal-time/different-payload conflicts; those changes are unimplemented and require a decision. |
| Same-file duplicate IDs | Rejecting all occurrences is a proposal, not confirmed policy or current behavior. Choose semantics before implementation. |

## Scope and design context

Keep discovery items such as case management, GIS, agreements and wider organizational integrations outside this release. Microservices and Kubernetes have separate evidence gates; do not add them for anticipated scale alone.

Meadowline's broader design envisions a fictional conservation data-quality workflow spanning upload, review, reconciliation, reporting and recovery. This document records the selected direction and bounded milestones; it does not include the complete original specification or approve every envisioned feature. The checked-in code is the source of truth for existing behavior; accepted architecture is separate from unresolved business proposals above.
