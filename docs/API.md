# Existing client contract

All paths below are prefixed with `/api/bonds`. JSON errors expose a short `error` message and an appropriate status, never SQL, stack traces or extracted document content.

| Method | Path | Access / response |
|---|---|---|
| POST | `/auth/login` | Public; `{email,password}` → `{authenticated,user}` + cookie |
| GET | `/auth/session` | Public; `{authenticated,user}` |
| POST | `/auth/logout` | Signed in; revokes session and clears cookie |
| POST | `/auth/register` | Public, valid single-use invite; `{email,password,invite}` |
| GET | `/auth/registration` | Owner; current invitation status |
| POST | `/auth/registration` | Owner; `{email}` (or blank) → 48-hour invitation |
| DELETE | `/auth/registration` | Owner; closes invitations |
| GET | `/auth/accounts` | Owner; account activity summaries |
| DELETE | `/auth/accounts/{id}` | Owner; email confirmation; invited accounts only |
| DELETE | `/auth/account` | Signed in; password confirmation; own invited account only |
| GET | `/purchases` | Signed in; complete `{purchases}` |
| POST | `/purchases` | Signed in; validated purchase → 201 `{purchase}` |
| GET | `/purchases/{id}` | Signed in; own `{purchase}` |
| PUT | `/purchases/{id}` | Signed in; update/confirm own purchase without a second transaction |
| DELETE | `/purchases/{id}` | Signed in; own purchase |
| GET | `/equities` | Signed in; complete `{holdings}` |
| POST | `/equities` | Signed in; validated contract fields → 201 `{holding}` |
| GET | `/mobile-overview` | Signed in; recent previews plus full active bond basis, older share aggregates and monthly contributions |
| GET | `/documents` | Signed in; own metadata/download URLs |
| POST | `/documents` | Signed in; chunked private PDF upload |
| GET | `/documents/{id}` | Signed in; own PDF bytes; preserved legacy owner IDs also accepted |
| GET | `/statement-items` | Signed in; unresolved `{items}` |
| POST | `/statement-items` | Signed in; `{items}` → reconciliation `{rows}` with recorded/missing states |
| POST | `/import-diagnostics` | Signed in; allowlisted codes only; 204 |
| GET | `/rse/market?refresh=1` | Public cached bond market/scores; authenticated callers may force refresh |
| GET | `/rse/quotes?kind=equities` | Public cached `bonds` or `equities`; authenticated callers may force `refresh=1` |
| GET | `/rse/equity-history?tickers=IMR,BOK&period=year` | Public official observations; authenticated callers additionally receive only their own account’s contract-price evidence; up to ten symbols and month/year/all |
| GET | `/rse/daily` | Scheduler bearer secret; expired shared blank-form cleanup, fresh collection and bounded run status |
| GET | `/rse/snapshot` | Snapshot bearer secret; refresh bond data and return counts |

The complete history routes retain their existing unpaginated contract because exports and See all depend on it. The mobile overview limits previews to twelve per asset class from the previous year without dropping older holdings from totals or schedules.

## Purchase validation

Treasury principal must be positive and in multiples of RWF 100,000. Treasury withholding defaults to 5% when absent; validated supplied rates are retained. Dates must be real calendar dates; maturity follows purchase. Confirmed schedules require coupon dates. Cash cost is recalculated from principal × price / 100 + accrued interest + fees; a caller-supplied total is not authoritative. Pending status is `submitted` and is never silently upgraded from catalog terms.

Equity imports require RSE/RWF, an ISIN/ticker, positive integer shares, consistent trade/settlement dates and agreement among consideration, fee components, total charges and cash payable within RWF 0.02 (matching the existing contract). Duplicate financial identities, broker contract numbers and trade-report IDs are rejected per account with 409. Internal decimals preserve imported precision; rounding for display remains a client concern.

## Documents

POST JSON: `{uploadId,index,count,content,metadata}`. `uploadId` is 32 lowercase hexadecimal characters, content is canonical base64, count is 1–20, chunks are 512 KiB except the last, maximum complete PDF is 10 MiB. Metadata has category `Bond confirmation`, `Share contract`, `Statement` or `Bond issuance` (explicit public contribution during beta), a real `documentDate`, and string `label`, `instrumentName`, `issuer` (up to 240 characters each).

Unfinished uploads are private, hidden from the library and limited to eight per account. Uploads older than one day are cleaned on a later upload by the same account; there is no independently scheduled purge. Completion validates a supported PDF header and end marker, in addition to the size/chunk limits. This is envelope validation, not malware or signature verification. Completed content is deduplicated by account and SHA-256. Responses contain `{}` while incomplete, then `{documentId}`. Resending a conflicting chunk or metadata is rejected.

Statement imports create missing-document reminders, not invented holdings or principal values. A later confirmed contract resolves the reminder when its financial fields match.

## Intentional differences from the Next implementation

- PostgreSQL is mandatory; no read-only serverless JSON owner fallback.
- Login is rate-limited as well as registration and account deletion.
- Dates are strictly validated (impossible dates such as February 30 are rejected).
- Multiple exact origins are configurable to support the independent API; mutations with absent/unapproved Origin are rejected.
- Scheduler endpoints require configured secrets even in development.
- Imported bundled PDFs move into the same authenticated document store; no web-directory access is required after migration.


## Security boundaries updated 30 October 2026

**Superseded 1 November 2026 by the founder-selected beta policy:** authenticated users may contribute a new public `Bond issuance` with `metadata.visibility="shared"`. The existing owner identity is retained for older owner-client compatibility; the new app requires explicit sharing consent for new public uploads. Personal confirmation/contracts/statements remain account private regardless of a supplied visibility flag. Public field validation is not independent PDF-content/issuer authenticity verification; wider registration requires a future approval/source-verification gate. Existing shared sources still need provenance review.

`/rse/equity-history` keeps its response shape. Anonymous callers receive official observations with no private contract rows and `tradeHistoryAvailable=false`; authenticated users may receive their own derived contract prices. No user-supplied owner query/body parameter selects another account.

Scheduled per-account receipt/reminder work now has an explicit transaction boundary, including calls from the daily job. No database migration was introduced. Full audit, dependency results, remaining operations and Rwanda legal-verification questions are in the companion mobile checkout's `docs/security/`. Backend deployment must precede or accompany the updated app/privacy notices.

## Reviewed statement bond purchases (31 October 2026)

Flyway V9 adds public `bond_instruments` (existing catalog/shared issuance terms, unique security + settlement) and optional purchase references `instrument_id` / private `statement_document_id`. Existing purchase fields, IDs, amounts and API contracts remain; old columns are retained as historical/compatibility snapshots. Publishing a beta-contributed public issuance registers its terms without silently replacing conflicting schedules. Purchase responses add `instrumentId` and `statementDocumentId`.

Statement rows add `bondOptions` only for unmatched, privately sourced bond entries with compatible saved terms. Authenticated `POST /api/bonds/statement-items/{id}/bond` accepts `instrumentId`, explicit numeric `faceValue`, `pricePercent`, `accruedInterestPaid`, `feesPaid`, `withholdingTaxRate`, `confirmed: true`, `reason` and `expectedDecisionAt`. It uses the same owner scope, lock, transaction, purchase validation/uniqueness and append-only statement decisions. It returns `{rows:[updatedStatementRecord]}`. Public terms are server-selected; acquisition date is the selected primary settlement date and original posting date is preserved in statement evidence.

No automatic creation from a month/amount. Require a saved owner-authorized original statement, compatible identity/date and execution cost, explicit personal figures and no existing/pending candidate. Missing/invalid inputs yield 400, inaccessible rows 404, inconsistent/duplicate/stale state 409. Equivalent retries return the existing purchase; changed figures do not mutate it. Cash/fee/coupon/dividend movements remain evidence only. The original statement is linked as a statement, not mislabeled a personal allocation confirmation.

Deploy V9/backend before using this action. Existing clients continue operating; old servers omit options so new clients retain their existing confirmation-upload path. Production migration/deployment is not claimed by source tests. Shared instrument terms contain no customer identities and survive deletion of an individual account; customer purchases, statement sources and decisions follow existing account deletion.

## Security notification destinations (31 October 2026)

Authenticated GET `/api/bonds/notifications/sign-in-activity` reads existing `account_devices` registrations for the current account only. Optional `notificationId` must identify an owned security notification; the server resolves its existing `device:<uuid>` event key, so historical notifications need no payload migration. Returns `{devices:[{deviceId,platform,firstSeen}],highlightDeviceId}` with at most 100 entries, putting the selected device first even after newer registrations. These records describe first-observed sign-ins/installations, not currently active sessions, hardware attestation or last-seen state.

Invalid notification IDs return 400, inaccessible/non-security alerts 404 and unauthenticated access 401. No caller-supplied owner, session token, IP, password or new device metadata is exposed. This is read-only; no schema change, new retention scheme, remote revocation or financial mutation. Integration regressions check exact older-alert targeting, allowlisted fields and cross-account denial. The mobile inbox now directs security events here, target events to the existing target editor and report events to existing report options; old `action=settings` payloads remain supported by category.

## Shared publication, reuse and linkage — 1 November 2026

Document list entries add server-selected `visibility: private|shared`. Shared publication stores internal `_publishedBy` attribution; document responses omit it. No new migration is required. Existing shared rows without attribution remain unchanged.

A matching public security/settlement and identical normalized terms returns `{documentId,duplicate:true,updatedPendingPurchases}` even before the remaining chunks; clients should stop uploading when a document ID is returned. Different figures return 409. Incomplete new reports never publish. Private deduplication remains owner/hash scoped.

Publication transactionally links compatible confirmed holdings' public evidence/instrument references without rewriting their financial values, enriches matching submitted applications across accounts while preserving submitted status/amounts, creates deduplicated own-account alerts and queues the existing push delivery system. Pending alert: `kind=pending,stage=issuance,purchaseId,documentId`. Historical evidence alert: `kind=documents,stage=issuance,documentId,purchaseId`. Neither contains another investor's amount or publisher identity. Device refresh/push delivery remains subject to the existing setup; no realtime guarantees.

Public sources never confirm personal allocation. Full policy, explicit beta trust limitations and future staff-review gate: companion KMP `docs/SHARED_DOCUMENTS.md`.

## Security coupon projection — 1 November 2026

`GET /coupon-terms` is authenticated and returns the public security-only allowlist described in [PRIVATE_COUPON_TERMS.md](PRIVATE_COUPON_TERMS.md). A saved private confirmation may contribute rates/explicit coupon dates, but no private file or investor/source/amount/acquisition metadata becomes shared. Source priority/conflict handling is explicit; no automatic personal allocation confirmation or historical financial rewrite. Deploy additive migration V10 before the corresponding mobile build.


## Pending share orders

Authenticated, owner-scoped order requests are separate from executed equities. GET `/api/bonds/share-orders` lists pending requests only. PUT `/api/bonds/share-orders/{clientUuid}` creates/edits a request with `version` (0 on creation), ticker/securityName, positive whole shares, pricePerShare (up to two decimals), requestDate, optional expectedExecutionDate, broker, brokerConfirmed and notes. The server recomputes gross consideration, the fixed 1.71% estimated commission and estimated payable using decimal HALF_UP arithmetic; client totals/rates are ignored. A stale version returns 409. Maximum 200 open requests per owner.

POST `/{id}/cancel` accepts the current version and closes the app record only; it never contacts a broker. POST `/{id}/confirm` accepts `{confirmed:true,version,purchase}` with the existing executed-equity payload. It requires the same ticker and full requested quantity, validates actual contract-note data, creates the purchase and closes the order atomically under the existing account lock. A retry returns the originally linked purchase. Cancelled/executed requests cannot be edited back into pending requests. Partial fills require explicit review/adjustment first.

V18 adds only the separate share_orders table/index. No holding, valuation, market-history or contribution query reads order requests. Account deletion removes their records. Tests use synthetic owner IDs and a disposable loopback PostgreSQL cluster; no production order is created during verification.

## Shared application form retention

The existing authenticated daily job deletes only shared blank forms 30 elapsed days after matching results were first published in this service. Any linked or matching primary application still marked `submitted`, across any account, postpones deletion. Purchases and confirmations remain; expired document links are cleared while original bid identities remain retryable. The daily response adds `applicationFormCleanup` status/count and returns 503 on cleanup failure. See [retention policy and rollout](APPLICATION_FORM_RETENTION.md).

## Reattaching saved share contracts

Reuploading a previously stored contract can link it to the matching existing share purchase without creating another purchase or PDF. Evidence references are resolved within the current account through both canonical document UUIDs and preserved Library aliases; migrated `Equity contract` documents are accepted only when they retain a legacy ID. Other accounts' documents and non-contract categories remain rejected.

Matching still requires the full saved trade identity and financial record. The actual database row UUID is used for updates; a migrated public holding ID is not cast to UUID. Attachment changes only `contractDocumentId` in the stored holding JSON, retaining the original public ID, creation time, notes, metadata and financial fields. Current sale/remaining balances are calculated for the response rather than copied into the stored purchase. Repeated attachment of the same PDF, including through its canonical ID or public alias, is idempotent. A different existing contract or financial discrepancy still requires review.

## Reopened application-form parsing — 1 December 2026

BNR blank-form verification now recognizes both “Issuance date” and “Reopen date”, retaining the existing calendar date/tenor checks. Public form metadata parse version is 2. Existing missing/version-1 metadata is re-evaluated from the retained PDF; version-2 metadata is reused. Document IDs/content and purchase records are unchanged. No schema migration or API route change is required.

`ApplicationBidTermsTests` covers reopening labels and calendar mismatch. An integration regression verifies a stored version-1 reopened form gains verified terms once without replacing its PDF or creating purchases. JDK21 `STRUCT_TEST_LOCAL_POSTGRES=true STRUCT_TEST_DATABASE_URL=jdbc:postgresql://127.0.0.1:55469/struct_test_application_import ./gradlew build --console=plain` passed: 127 tests, zero failures/errors/skips (`/tmp/inzira-application-import-backend-final.log`). A fresh disposable PostgreSQL 18 cluster was created after the previous task's removed temporary cluster caused the initial setup failure; no configured production database was used for testing.

The tested JAR was packaged with the existing runtime configuration as `europe-west1-docker.pkg.dev/gabo-portfolio-api/portfolio/api@sha256:4614a6df4a9127a5b365ef98240e611324931ac8f08337878da4fd6b29ed8aa0` and activated as revision `gabo-portfolio-api-application-import-1201`. Candidate/public health passed; runtime identity, environment/secret references, resources, concurrency and timeout were preserved. The real user PDF was not published by this verification. Activation and verification preceded the source commit.


## Application-form settlement estimates and metadata refresh — 1 December 2026

Public application-form parse version 3 adds optional `bidTerms.accruedInterestPer100` (e.g. decimal `4.865`, retaining up to six decimal places) and `bidTerms.cleanPricePercent` only when explicitly quoted. A phrase such as “Clean price plus Accrued Interest” does not establish a numeric clean price. Missing/malformed optional quotations remain unknown; conflicting readable quotations are rejected. Only the canonical auction's identity/dates/tenor and these public unit quotations are extracted; bidder/account fields and issue-wide offer amounts never establish personal allocations.

Existing missing/version-1/version-2 metadata is re-extracted from the retained PDF on application-form/bid/portfolio reads. IDs, hashes and PDF bytes are unchanged. Reuploading the same PDF also refreshes metadata from the already-saved bytes and returns the original `documentId` with `duplicate: true`; a different PDF for the same issuance still returns 409. No schema migration is required.

Owner-only `POST /api/bonds/application-forms/{id}/refresh` rereads the retained PDF and returns `{form: <public document record>}`. It accepts no document upload, does not create another file, and never rewrites investment records. Anonymous requests return 401, non-owner accounts return 403, unknown IDs return 404. The existing per-chunk owner-only publication guard is unchanged.

Submitted RWF primary Government of Rwanda purchases may include an additive read-only `settlementEstimate` after one exact canonical form match (settlement, maturity, tenor, linked form ID when present and explicit security identity when available). It contains `documentId`, `currency`, `settlementDate`, `faceValue`, `cleanPricePercent`, `cleanPriceEstimated`, `cleanConsideration` and `fees`; optional `accruedInterestPer100` retains the source quote. `accruedInterest` and `cashCost` appear only when interest is known through an explicit quote (including zero) or a positive recorded paid amount. A known clean price with unknown interest produces a partial snapshot without a fabricated total. Existing positive paid interest takes precedence; it is never added a second time.

Verified matching auction price takes precedence over an explicit form price, which takes precedence over the purchase's provisional price. The provisional case sets `cleanPriceEstimated: true`. Monetary components round separately to two decimal places using HALF_UP, then sum; source unit quotations keep their precision. Derived snapshots obey the shared numeric wire limits. Stored `faceValue`, `accruedInterestPaid`, `amountInvested`, fees, coupons, principal statistics and confirmed purchase calculations remain unchanged. Complete validated snapshots affect pending acquisition cash totals; mobile-overview and existing monthly/yearly goal-reminder aggregation share that helper. Incomplete/stale/inconsistent snapshots retain the existing recorded-cost fallback. The existing cleanup policy already retains form PDFs and metadata while linked or matching unconfirmed purchases remain pending.

Tests use synthetic documents/accounts and the fenced disposable loopback PostgreSQL cluster. Final verification: `JAVA_HOME=<JDK21> STRUCT_TEST_LOCAL_POSTGRES=true STRUCT_TEST_DATABASE_URL=jdbc:postgresql://127.0.0.1:55469/struct_test_application_import ./gradlew build --console=plain` passed in 35s: 138 tests, zero failures/errors/skips (`/tmp/inzira-settlement-backend-verified.log`). Earlier focused settlement/parser tests and the intermediate full build also passed; cross-platform review tightened denominator-token admission, mixed-invalid quotations, monetary component rounding and exact numeric wire bounds before the final run. `git diff --check` passed. No live account or user PDF was imported, and no deployment was performed during implementation. Verification preceded the source commits.


After explicit user approval, the exact tested JAR (SHA-256 `d8fb0e2eaf7690ea9abe3c81b5931293087683362c7f29f59901f244c5127eeb`) was activated using immutable image `europe-west1-docker.pkg.dev/gabo-portfolio-api/portfolio/api@sha256:f2256ceca10e4f4d3ccf5811f07368e0733c145c6e49e37033d18661fbe94444`, revision `gabo-portfolio-api-form-terms-1201`. The zero-traffic candidate and promoted public service both returned health `UP`; the verified revision now receives 100% production traffic. Full runtime specs excluding only the image, plus runtime annotations, were unchanged. Environment/secret references, service identity, resource configuration, concurrency and timeout were preserved. The existing Firebase tag was retained; only the temporary candidate tag was removed. No migration or actual-account purchase/form upload was performed. Deployment evidence is retained locally in `/tmp/inzira-settlement-service-before.json`, `...-candidate.json`, `...-after.json` and the deploy/promotion logs; these private configuration snapshots must not be checked in. Activation and verification preceded the source commits.
