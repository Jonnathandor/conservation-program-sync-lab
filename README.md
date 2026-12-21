# Conservation Program Sync Lab

A bounded Spring Boot/PostgreSQL lab for importing synthetic conservation program records from CSV. It demonstrates source-ID idempotency, timestamp precedence, and rejection quarantine. It is a hypothetical portfolio project, not a production integration.

## Run the disposable demo with Docker

Start Docker Desktop (or another Docker engine with Compose), then run from the repository root:

```sh
./bin/demo-up
```

Choose a temporary password at the hidden prompt. The first run downloads images and build dependencies. Docker builds React and bundles it inside the Spring Boot JAR, starts a fresh PostgreSQL 17 database, and waits for PostgreSQL before starting the app. No local Node or JDK is needed. Keep the Terminal open for logs.

Open `http://127.0.0.1:8080/`, select **Sign in**, and use `demo` with your temporary password. Use the browser checks below. If port 8080 is occupied, run `MEADOWLINE_PORT=8081 ./bin/demo-up` and open port 8081 instead.

Press Ctrl-C to stop, then run `docker compose down` to remove the stack's containers and network. The database is disposable: it survives a browser refresh, but stopping the database container clears its in-memory storage. The app is published only on your machine's loopback interface, and the database is not published at all. Use synthetic data and a throwaway password, never real credentials or records.

## Run the disposable demo with local Node and Java

Prerequisites: Node.js 24/npm for the UI, JDK 17 for the configured Java toolchain, a compatible Gradle runtime JDK (JDK 21 works), and a running Docker-compatible engine. Initial builds download from npm's registry and Maven Central; no global frontend tooling is required.

From the repository root:

```sh
npm ci --prefix frontend
npm run build --prefix frontend
read -s 'MEADOWLINE_DEMO_PASSWORD?Choose a temporary local demo password: '
export MEADOWLINE_DEMO_PASSWORD
./gradlew bootTestRun --console=plain
```

The password prompt above uses zsh (macOS default). On another shell, set `MEADOWLINE_DEMO_PASSWORD` securely in the environment without saving it in repository files. Startup fails if it is blank. The single in-memory account is `demo`, with a Spring-encoded password. This is a local shared synthetic workspace, not user provisioning or an approved steward/manager permission model.

Open `http://127.0.0.1:8080/`, choose **Sign in**, and use `demo` plus your temporary password. Spring Security renders/processes the login form and establishes the server session. For either startup method, upload `examples/demo-import.csv`:

- First upload on fresh data: received 2, created 1, updated 0, unchanged 0, rejected 1.
- Repeat upload: received 2, created 0, updated 0, unchanged 1, rejected 1.
- The rejected row is quarantined. Each completed upload creates a separate receipt; one canonical record remains.
- Open **Rejected rows** on the receipt: the bad timestamp is on CSV row 3. Refresh and use **View receipt** under **Completed history** to reopen its details.
- Make a copy of the sample and change the bad timestamp on row 3 to `2026-08-05T14:00:00Z`. On the receipt with the rejected row, choose **Upload corrected CSV**, then select and upload the copy. Expect 1 created, 1 unchanged, 0 rejected. Use **View prior receipt** to return to the rejection; **Correction history** on that receipt opens the corrected upload.
- History has 20 receipts per page, newest first. **Sign out** invalidates the session.

The existing launcher starts disposable PostgreSQL 17 Alpine, supplies its connection through Testcontainers, and applies Flyway migrations. Keep its terminal open. Data survives browser refresh but disappears when that disposable database is removed. No external datasource or real data should be used for this demo.

Build the UI again after frontend edits; there is no separate cross-origin development server. `processResources` copies `frontend/dist` into the application's static resources. For a packaged local artifact, run the UI build first and then `./gradlew bootJar`; normal application startup still needs a PostgreSQL datasource and the demo password.

## Session and API protection

The app binds to loopback (`127.0.0.1`). API reads, uploads, session details and CSRF-token retrieval require the server-enforced `DEMO_USER` role. Anonymous API reads return HTTP 401; authenticated users without that role receive 403. Unsafe requests without CSRF tokens can receive 403 before authentication is evaluated. The React page is public but cannot read API data before sign-in. Existing POST success bodies, Location headers, and import semantics are unchanged; authentication and CSRF are now required for API clients.

Spring Security's session-backed CSRF protection remains enabled, including login/logout. The browser fetches `/api/csrf` after sign-in and sends its token in the provided header for upload/logout; it lets the browser generate multipart boundaries. Session cookies are HttpOnly with SameSite=Strict; local HTTP is for synthetic testing only. TLS, real account lifecycle, per-user receipt ownership, rate limiting and production operations are not provided. Do not publish this demo or reuse real credentials. All demo-account receipts share one synthetic workspace.

New authenticated endpoints:

- `GET /api/session`: current username; 401 after logout/expiry.
- `GET /api/csrf`: `headerName` and current masked `token`; never persist or log tokens.
- `GET /api/imports?offset=0`: `{receipts: [...], hasMore: boolean}`, at most 20 receipt DTOs, sorted by completion time then ID descending. Nonnegative integer offsets; use 20, 40, etc. for later pages. Concurrent uploads can shift offset pages; this slice does not promise snapshot pagination.

No raw CSV, filename or source identifiers are added to history. Missing/expired-session and failed-request messages are visible in the UI; retry/history refresh controls remain available.

## CSV and API contract

`POST /api/imports` consumes `multipart/form-data` with a required `file` part. The parser reads UTF-8 RFC 4180 CSV, uses the first row as headers, and trims values. Required case-sensitive header names (accepted in any order; surrounding whitespace is trimmed as before):

```csv
source_id,region_code,status,area_hectares,source_updated_at
```

- `source_id`: unique canonical identifier, up to 100 characters.
- `region_code`: required canonical value, up to 10 characters; no region allowlist is implemented.
- `status`: one of `PLANNED`, `ACTIVE`, `COMPLETED` (case-sensitive).
- `area_hectares`: decimal number stored as PostgreSQL `NUMERIC(12,2)`.
- `source_updated_at`: offset date-time, for example `2026-08-05T14:00:00Z`.

Before reading data rows, the parser checks that every required header appears exactly once and there are no blank or extra names. Missing, duplicate, blank or extra names reject the whole file with HTTP 400, before the import service runs: neither canonical nor quarantine data is written. An empty file has no required headers and is also rejected. A valid header-only file retains HTTP 201 with all counters zero.

Header errors use a minimal JSON response chosen for this milestone (no prior custom error format existed):

```json
{"code":"INVALID_CSV_HEADERS","message":"CSV headers must contain source_id, region_code, status, area_hectares, and source_updated_at exactly once, in any order, with no blank or extra names."}
```

This is a file-structure error, distinct from a malformed row value under valid headers: malformed areas/timestamps still use the existing quarantine behavior and successful response counters. The header check does not change numeric/status/version rules or define a general error contract for broken CSV syntax.

A new source ID is created. An existing ID updates only when the incoming timestamp is strictly newer. Equal or older timestamps count as unchanged, even when other fields differ. Counters describe received rows, created records, updated records, unchanged records, and rejected rows.

Unsupported statuses, malformed decimals, and malformed timestamps are quarantined with a reason while valid rows continue. One upload is a single transaction: an unexpected database/runtime error rolls back its canonical and quarantine writes. Parsing happens before this transaction. This is row rejection for the explicitly handled cases, not a guarantee that every invalid input can be imported partially.

## Failed header attempts

When the database is available, an authenticated, application-handled invalid-header upload returns the documented HTTP 400 response and records a separate FAILED attempt with a generated ID, failure time, INVALID_CSV_HEADERS and fixed correction guidance. It writes no canonical or quarantine rows and creates no completed receipt. The failed ID is not a completed retryOf target. The attempt stores no CSV content, raw values or filename.

`GET /api/imports/failed-attempts?offset=0` requires the demo role and returns `{"attempts":[...],"hasMore":boolean}`. Each attempt has `id`, `status`, `failedAt`, `errorCode` and `guidance`. It returns up to 20 entries, newest by failure time then ID descending. Use nonnegative offsets (20, 40, ...); concurrent uploads can shift pages.

The UI shows failed attempts separately from completed history, with refresh and pagination. Attempts survive refresh and a new sign-in while the database persists. This scope does not promise capture for unauthenticated requests, requests rejected before the controller, or failures while the database is unavailable.

## Completed import receipts

A newly completed CSV upload saves a receipt in the same transaction as its canonical and quarantine writes. A completion may include rejected rows: the receipt records the returned counters, not a claim that all rows were valid. Without `attemptId`, reuploading creates a new receipt while canonical record idempotency stays unchanged. Invalid headers or a failure before commit leave no completed receipt. Authenticated, application-handled invalid-header failures are recorded separately from completed receipts and cannot be used as completed retry targets. Recovery for interrupted uploads or lost responses uses the optional `attemptId` described below.

The multipart upload accepts an optional UUID `attemptId` request parameter. Generate a new ID for each logical upload and retain it with the exact CSV bytes and `retryOf` value (or absence) until the outcome is known. A matching replay of a completed attempt returns HTTP 201 with the original `Location` and five-counter body without re-importing. Reusing the ID with different bytes or `retryOf` returns HTTP 409 `ATTEMPT_CONFLICT`; a live claim may return HTTP 409 `ATTEMPT_IN_PROGRESS`. Retry the same ID and input later.

If an upload no longer owns a live claim when the import transaction begins, it returns HTTP 409 `ATTEMPT_CLAIM_LOST`. Retry with the same `attemptId`, exact CSV bytes, and the same `retryOf` value (or absence). A matching newer claim may still return `ATTEMPT_IN_PROGRESS`; if it has completed, the retry replays its receipt.

The durable attempt states are `RUNNING`, `STALLED`, and `SUCCEEDED`. A new reservation starts `RUNNING`; a successful fenced release after a caught failure changes it to `STALLED`. A matching retry can reclaim `STALLED` or an expired `RUNNING` attempt as `RUNNING` with a new claim token and incremented generation. A crash or unsuccessful release can leave an attempt `RUNNING` until its lease expires and a matching retry reclaims it. A claim that completes commits `SUCCEEDED` with its receipt. Once reclaimed, the older claimant cannot complete or release the newer claim.

Authenticated `GET /api/imports/attempts/{id}` returns HTTP 200 with `state`, `reclaimable`, and `receiptUri` (null unless the attempt has succeeded); an unknown ID returns 404. `reclaimable` is true for `STALLED` or expired `RUNNING` attempts, using the database clock. The response is a read-only snapshot that can change; it does not reclaim the attempt or expose the claim token or fingerprint. A matching POST with the same `attemptId`, exact CSV bytes, and same `retryOf` remains responsible for reclaim or replay.
The React UI stores the signed-in username, `attemptId`, `retryOf`, and a SHA-256 digest in this tab's `sessionStorage` before posting; it does not store CSV bytes. After an uncertain response or reload as the same user, it checks status and displays a completed receipt. If the attempt is unknown or reclaimable, reselect the same CSV to retry with the original identity. A live attempt blocks a new upload; use **Check upload status** to check again.

Changed bytes are rejected locally. An attempt conflict keeps recovery blocked; **Forget recovery** removes only the local metadata, not an import, so check history before starting a new upload. A different signed-in user cannot recover or overwrite the pending identity in this tab. Closing the tab or clearing session storage can discard the local recovery identity.


Each claim has a five-minute lease. Canonical and quarantine writes, the receipt, and successful attempt state commit in one transaction. If the initial reservation cannot be committed, there is no durable attempt to recover. Recovery cannot proceed while the database is unavailable.

`attemptId` recovers the same upload; `retryOf` instead links a new upload to a completed receipt with rejected rows for correction. Use a new `attemptId` for that new upload and keep its `retryOf` unchanged on replays.

A successful POST response is HTTP 201 with exactly the existing five-counter JSON body. Its additive `Location` header identifies the saved receipt at `/api/imports/{id}`. The signed-in React UI follows that link automatically. API clients must supply an authenticated session cookie and valid CSRF header for writes; unauthenticated curl examples from earlier lab versions no longer work.

`GET /api/imports/{id}` returns HTTP 200 with this shape (values illustrative):

```json
{"id":"f2f3e5d8-f1ed-4f98-85bf-8b6305dd48f0","completedAt":"2026-10-30T04:00:00Z","result":{"received":2,"created":1,"updated":0,"unchanged":0,"rejected":1}}
```

`completedAt` is the database timestamp when the receipt is inserted after row processing, before transaction commit. It survives only if that transaction commits. The receipt stores no filename, raw CSV, source IDs, or personal data. An unknown well-formed UUID returns HTTP 404 with `{"code":"IMPORT_RECEIPT_NOT_FOUND","message":"No completed import receipt exists for this ID."}`. Malformed UUIDs return HTTP 400 through Spring's existing conversion handling; no custom body is promised for that case.

The lookup and paged history require the demo role, but receipts have no per-user ownership. Use only the local shared synthetic demo; business role/ownership policy and production controls remain future decisions. The default Testcontainers demo is disposable: receipts disappear with its database, while the application itself persists them in PostgreSQL.

## Review rejected rows

For new imports, the receipt shows a logical CSV row number (the header is record 1, and a quoted multiline record counts once), the field that failed, and how to correct it. Edit the original CSV or a copy and upload it normally. Choose **Upload corrected CSV** on a receipt with rejected rows to link the follow-up explicitly. A normal upload is never linked automatically. A linked upload does not prove that any specific old rejection was fixed (for example, someone could omit that row). Prior receipts remain unchanged; no in-app row edit or automatic retry is performed. The existing source-ID and timestamp rules still apply.

`GET /api/imports/{id}/rejections?afterRow=0` requires the same demo role as the receipt. It returns at most 20 entries sorted by row number, and a `hasMore` flag. Send the last returned `rowNumber` as `afterRow` for the next page. An unknown receipt returns 404. Older receipts are preserved, but their quarantine rows cannot reliably be linked retroactively; they show the original rejection count without row details. The endpoint returns only row number, field name, and fixed correction guidance, not uploaded values, source identifiers, or filenames.

The multipart upload accepts an optional `retryOf` field containing the UUID of an existing completed receipt with at least one rejection. Invalid UUID or a receipt without rejections returns 400; an unknown UUID returns 404. Validation failures write no receipt or retry link. The upload response and existing receipt/history shapes are unchanged. `GET /api/imports/{id}/retries?offset=0` returns a nullable `retryOf` receipt summary, direct follow-up `retries` (20 per page, newest first), and `hasMore`. The existing demo role protects both operations. Multiple follow-ups can link to one receipt, and a follow-up with rejections can itself be retried. Versions before V5 have no inferred links.

## Browse accepted records

Open **Accepted Records** after signing in. It shows the current accepted values from PostgreSQL, not the state of the data at the time of a receipt. Search by exact, case-sensitive source ID, or clear the search to browse. On a fresh demo, upload the original sample and search for `SYN-DEMO-BAD-TIME-001`: it should be absent. Correct and re-upload that row, then search again: it should appear with its timestamp. Replaying the corrected file still shows one record.

`GET /api/records?offset=0&sourceId=...` requires the same demo role as import history. It returns `records` (up to 20 rows ordered by source ID) and `hasMore`. The source ID filter is optional; an empty or whitespace-only value browses all accepted records. A nonblank value is matched exactly after trimming; no match returns an empty list. The API rejects negative offsets and source IDs over 100 characters. Results exclude quarantine, expose no internal database ID, and provide no edit or deletion operations. Browsing by offset is not a frozen snapshot if records change concurrently.

## Inspect and clean up the demo

`V1__create_program_record_table.sql` creates `program_record` with a unique `source_id`; `V2__create_program_record_quarantine_table.sql` stores rejected raw values, rejection reasons, and quarantine timestamps. `V3__create_import_receipt_table.sql` adds UUID receipt identity, completion time and the five counters with consistency constraints. V4 adds the receipt-to-quarantine link and CSV record metadata. V5 adds the optional receipt-to-receipt retry link. All migrations live under `src/main/resources/db/migration/`.

For the Compose demo, inspect its disposable database with `docker compose exec db psql -U meadowline -d meadowline`. For the Testcontainers demo, find the PostgreSQL container started for this run from the startup log. Verify its ID against `docker ps` and use only that disposable container, never an unrelated database:

```sh
docker exec -it <demo-postgres-container-id> psql -U test -d test
```

The existing container configuration uses Testcontainers' default disposable database/user (`test`). In psql:

```sql
SELECT source_id, region_code, status, area_hectares, source_updated_at
FROM program_record WHERE source_id = 'SYN-DEMO-VALID-001';
SELECT source_id, source_updated_at, rejection_reason
FROM program_record_quarantine WHERE source_id = 'SYN-DEMO-BAD-TIME-001';
```

After the first two uploads (before the corrected upload), expect one canonical row, two quarantine rows and two receipts on fresh demo data. Inspect receipts with `SELECT * FROM import_receipt ORDER BY completed_at;`. Exit psql with `\q`. For the Testcontainers launcher, stop the demo with Ctrl-C in its startup terminal; Testcontainers/Ryuk normally removes its disposable containers. If an interrupted run leaves a container behind, verify the exact ID belongs to this demo before removing that container only. Do not prune containers or volumes globally. Restart with a fresh disposable instance to reset the demonstration; no persistent database cleanup is needed.

## Tests and boundaries

```sh
./gradlew test --console=plain
```

Frontend checks: `npm test --prefix frontend` and `npm run build --prefix frontend` (includes TypeScript checking). Backend checks: `./gradlew test`. Security tests use a synthetic password passed explicitly through test annotations, never as a runnable application default.

Tests use Docker-backed PostgreSQL 17 Alpine. The integration tests cover application startup, database source-ID uniqueness, identical/newer/older imports, unsupported statuses, HTTP repeat uploads, mixed uploads with malformed areas/timestamps, rollback of both canonical and quarantine writes after an unexpected database failure, header rejection with no database writes, and receipt persistence/retrieval, reimport, 404 behavior and rollback when the receipt insert itself fails. Header tests also cover reordered/trimmed names, wrong case, empty files, header-only files, and rejection before a broken data row is parsed. Source: `src/test/java/com/jonnathangarcia/conservationsync/`.

Known limits: local-demo authentication/UI only; no real identity provisioning, per-user ownership, deployment setup, quarantine management endpoint, or failed-attempt lifecycle audit. CSV is loaded into memory. Structurally broken CSV, oversized database values, and other unhandled constraint errors have no custom error contract. Blank identifiers/regions, nonnegative area rules, timestamp ties with differing content, and concurrent imports have no comprehensive validation/test coverage. Plain `bootRun` requires an externally configured PostgreSQL datasource; this guide deliberately uses the existing disposable launcher.

The lab is complete when a new reader can run this demo, explain its counters and quarantine behavior, and run the existing suite. New product features are outside this milestone. Historical test results are not a guarantee of the current checkout; use an actual test run for current evidence.
