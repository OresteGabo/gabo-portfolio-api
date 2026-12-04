package dev.orestegabo.portfolio

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Explicit replacement of reviewed contract terms; importing a second PDF never implies a correction. */
@Service
class SharePurchaseCorrections(
    private val db: JdbcTemplate,
    private val json: JsonCodec,
    private val validation: PurchaseValidation,
    private val documents: DocumentService,
    private val portfolio: PortfolioService,
) {
    @Transactional
    fun update(owner: String, id: String, raw: Record): Record {
        checkApi(raw["confirmed"] == true, "Confirm the corrected purchase details.")
        checkApi(Regex("[a-zA-Z0-9_-]{1,160}").matches(id), "Invalid purchase id.")
        lockAccount(db, owner)
        // Imported legacy holdings can expose a public alias distinct from the database UUID.
        val rows = db.query(
            "SELECT id::text,holding FROM equity_purchases WHERE owner_id=? AND (id::text=? OR holding->>'id'=?) FOR UPDATE",
            { row, _ -> row.getString(1) to json.read(row.getString(2)) },
            owner, id, id,
        )
        checkApi(rows.size <= 1, "Multiple matching purchases require review.", 409)
        val (databaseId, existing) = rows.singleOrNull() ?: throw ApiError(404, "Share purchase not found.")
        val expected = raw["expected"].record()
        val replacement = raw["purchase"].record()
        val currentTerms = validation.equity(existing)
        val expectedTerms = validation.equity(expected)
        val newTerms = validation.equity(replacement)
        checkApi(
            sameSecurity(currentTerms, newTerms),
            "A correction must use the same security and currency.", 409,
        )
        val newProof = replacement.text("contractDocumentId")
        val canonicalNewProof = documents.ownedEvidenceId(owner, newProof, "Share contract")
            ?: throw ApiError(400, "Share contract PDF not found.")
        val currentProof = existing.text("contractDocumentId")
        val canonicalCurrentProof = evidenceId(owner, currentProof)
        // A lost response can be retried after later transactions. No mutation occurs in this branch.
        if (sameFinancialRecord(currentTerms, newTerms) && canonicalCurrentProof == canonicalNewProof) {
            return currentHolding(owner, databaseId, existing)
        }
        checkApi(
            expected.text("id") == existing.text("id").ifBlank { databaseId } &&
                sameFinancialRecord(currentTerms, expectedTerms) &&
                existing.text("status") == expected.text("status") &&
                canonicalCurrentProof == evidenceId(owner, expected.text("contractDocumentId")),
            "This purchase changed. Review its latest contract before updating.", 409,
        )
        // Sales persist allocated acquisition cost. Even a dividend ties a financial date to this lot;
        // do not rewrite history until linked transactions have been reviewed independently.
        checkApi(
            db.queryForObject(
                "SELECT count(*) FROM investment_cash_ledger WHERE owner_id=? AND payload->>'holdingId' IN (?,?)",
                Long::class.java, owner, databaseId, existing.text("id"),
            ) == 0L,
            "Remove linked transactions before correcting this purchase.", 409,
        )
        val key = validation.equityKey(newTerms)
        val contract = newTerms.text("contractNote").takeIf(String::isNotBlank)?.let {
            "${normalized(newTerms.text("broker"))}|${normalized(it)}"
        }
        val report = newTerms.text("tradeReportId").ifBlank { null }
        checkApi(
            db.queryForObject(
                "SELECT count(*) FROM equity_purchases WHERE owner_id=? AND id<>?::uuid AND (dedup_key=? OR contract_key=? OR report_key=?)",
                Long::class.java, owner, databaseId, key, contract, report,
            ) == 0L,
            "Another purchase already uses these contract details. Review the duplicates before updating.", 409,
        )
        // Preserve the holding identity, creation time, notes, status and any unrelated metadata/order links.
        // Old evidence remains in Library; only this holding's selected contract reference changes.
        val revised = existing + newTerms + mapOf(
            "id" to existing.text("id").ifBlank { databaseId },
            "notes" to existing.text("notes"),
            "status" to existing.text("status"),
            "contractDocumentId" to if (canonicalCurrentProof == canonicalNewProof) currentProof else newProof,
        )
        db.update(
            "UPDATE equity_purchases SET dedup_key=?,contract_key=?,report_key=?,holding=?::jsonb WHERE owner_id=? AND id=?::uuid",
            key, contract, report, json.write(revised), owner, databaseId,
        )
        return currentHolding(owner, databaseId, revised)
    }

    private fun sameSecurity(current: Record, replacement: Record): Boolean {
        if (!listOf("ticker", "currency", "exchange").all { current[it] == replacement[it] }) return false
        if (current.text("isin") == replacement.text("isin")) return true
        // Older BK contract imports retained an 11-character identifier. This documented alias
        // alone denotes the same security; keep the incoming PDF's exact source identifier.
        val bkIdentifiers = setOf("RW000A1JCYA", "RW000A1JCYA5")
        return current.text("ticker") == "BOK" && current.text("isin") in bkIdentifiers && replacement.text("isin") in bkIdentifiers
    }

    private fun evidenceId(owner: String, reference: String): String? =
        if (reference.isBlank()) null else documents.ownedEvidenceId(owner, reference, "Share contract")
            ?: throw ApiError(409, "The saved contract PDF is unavailable. Refresh before updating.")

    private fun currentHolding(owner: String, databaseId: String, holding: Record): Record =
        portfolio.shares(owner).single { it.text("id") == holding.text("id").ifBlank { databaseId } }
}

@RestController
@RequestMapping("/api/bonds/equities")
class SharePurchaseCorrectionsController(private val corrections: SharePurchaseCorrections) {
    @PutMapping("/{id}")
    fun update(@PathVariable id: String, @RequestBody body: Record): Record =
        mapOf("holding" to corrections.update(currentAccount().id, id, body))
}
