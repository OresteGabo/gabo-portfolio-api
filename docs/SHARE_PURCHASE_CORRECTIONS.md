# Reviewed share purchase corrections

`PUT /api/bonds/equities/{id}` updates one explicitly selected, authenticated account's existing purchase. It never creates a purchase or places a broker order. No database migration is needed.

Request:

```json
{
  "confirmed": true,
  "expected": { "...": "complete previously reviewed holding snapshot" },
  "purchase": { "...": "replacement equity fields and contractDocumentId" }
}
```

The `expected` snapshot includes the existing `id`, `status`, contract terms and `contractDocumentId`. Computed remaining quantities/cost and other unrelated metadata are ignored by the financial comparison. All fields admitted by `PurchaseValidation.equity`, including references, settlement date and fee components, participate. Numeric values compare numerically rather than by JSON spelling.

The replacement must retain the same ISIN, ticker, exchange and RWF currency. The sole identifier exception is the documented BK `RW000A1JCYA` / `RW000A1JCYA5` alias pair when the ticker is BOK; the selected replacement PDF's source ISIN is preserved rather than rewriting the original document. Its PDF must be owned share-contract evidence. Success returns `{ "holding": <updated holding> }`. Holding ID, creation time, notes, status, unrelated metadata and executed order links stay unchanged. The old PDF remains available in Library; the holding points at the selected replacement PDF.

Account locking serializes corrections with other account writes. The server rejects stale terms/evidence, ambiguous public aliases, collisions with another purchase's financial/contract/report identity, and any holding with linked ledger transactions. Sales persist allocated acquisition costs; those histories must be reviewed independently before a purchase can be corrected. An identical completed correction can be retried after response loss without mutating again, even if a later ledger transaction now exists.

Historical public holding aliases are resolved only within the authenticated owner, separately from database UUIDs. The route does not accept a replacement owner or ID.

Verification uses synthetic accounts and PDF envelopes in a fenced disposable loopback PostgreSQL database. No user PDFs, application credentials or live services are required. `SharePurchaseCorrectionsIntegrationTests` covers reviewed replacement, preserved identity/notes/order links/original PDF, retries, stale snapshots, owner isolation, owned evidence, financial/security validation, linked transactions, uniqueness collisions, competing concurrent corrections, missing prior evidence and legacy public aliases.
