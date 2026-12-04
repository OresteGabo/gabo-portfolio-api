package dev.orestegabo.portfolio

import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@Import(TestcontainersConfiguration::class)
@SpringBootTest
class SharePurchaseCorrectionsIntegrationTests {
    @Autowired lateinit var db: JdbcTemplate
    @Autowired lateinit var json: JsonCodec
    @Autowired lateinit var portfolio: PortfolioService
    @Autowired lateinit var documents: DocumentService
    @Autowired lateinit var corrections: SharePurchaseCorrections
    @Autowired lateinit var orders: ShareOrders

    companion object {
        @JvmStatic @DynamicPropertySource fun properties(p: DynamicPropertyRegistry) {
            p.add("gabo.admin-email") { "owner@example.test" }
            p.add("gabo.admin-password-hash") { Passwords.hash("synthetic-share-correction-password") }
            for (key in listOf("gabo.friend-email", "gabo.friend-password-hash", "gabo.push.firebase-project", "gabo.push.apple-team", "gabo.push.apple-key-id", "gabo.push.apple-key", "gabo.import-web-directory")) p.add(key) { "" }
        }
    }

    private fun purchase(reference: String = "SYNTHETIC-CONTRACT"): Record = mapOf(
        "instrumentType" to "equity", "exchange" to "RSE", "currency" to "RWF", "status" to "active",
        "securityName" to "Synthetic Bralirwa", "ticker" to "BLR", "isin" to "RW000A1H63N6",
        "broker" to "BK Capital", "contractNote" to reference, "cdsAccountNo" to "ACCOUNT-123",
        "cdsReference" to "REF/456", "tradeReportId" to "REPORT-123", "tradeDate" to "2026-12-02",
        "settlementDate" to "2026-12-04", "shares" to 200, "pricePerShare" to 573,
        "grossConsideration" to 114600, "brokerageCommission" to 1719, "rseTransactionFee" to 160.45,
        "csdTransactionLevy" to 57.30, "cmaTransactionFee" to 22.90, "totalCharges" to 1959.65,
        "netAmountPayable" to 116559.65,
    )

    private inner class Fixture(initial: Record = purchase()) : AutoCloseable {
        val owner = "share-correction-" + newId()
        fun proof(marker: String): String = documents.upload(owner, mapOf(
            "uploadId" to newId().replace("-", ""), "index" to 0, "count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7\nSynthetic correction $marker\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Share contract", "documentDate" to "2026-12-02", "label" to "Synthetic $marker", "instrumentName" to "Synthetic shares", "issuer" to "Synthetic broker"),
        )).text("documentId")
        val originalDocument = proof("original")
        val original = portfolio.saveShare(owner, initial + mapOf("contractDocumentId" to originalDocument, "notes" to "User's retained note"), preserveNotes = true)
        val replacementDocument = proof("revised")
        fun replacement(): Record = purchase() + mapOf(
            "settlementDate" to "2026-12-07", "brokerageCommission" to 1718, "csdTransactionLevy" to 58.30,
            "contractDocumentId" to replacementDocument,
        )
        fun request(expected: Record = original, revised: Record = replacement()): Record = mapOf("confirmed" to true, "expected" to expected, "purchase" to revised)
        fun current(): Record = portfolio.shares(owner).single { it.text("id") == original.text("id") }
        override fun close() {
            db.update("DELETE FROM investment_cash_ledger WHERE owner_id=?", owner)
            db.update("DELETE FROM share_orders WHERE owner_id=?", owner)
            db.update("DELETE FROM equity_purchases WHERE owner_id=?", owner)
            db.update("DELETE FROM bond_document_uploads WHERE owner_id=?", owner)
            db.update("DELETE FROM bond_uploaded_documents WHERE owner_id=?", owner)
        }
    }

    @Test fun correctionsPreserveIdentityNotesOrderLinksAndOriginalEvidence() = Fixture().use { f ->
        val orderId = newId()
        orders.save(f.owner, orderId, mapOf("ticker" to "BLR", "securityName" to "Synthetic shares", "shares" to 200, "pricePerShare" to 573, "requestDate" to "2026-12-01", "version" to 0))
        orders.confirm(f.owner, orderId, mapOf("confirmed" to true, "version" to 1, "purchase" to f.original))
        val orderBefore = db.queryForObject("SELECT data::text FROM share_orders WHERE owner_id=? AND id=?::uuid", String::class.java, f.owner, orderId)
        val updated = corrections.update(f.owner, f.original.text("id"), f.request())
        assertEquals(f.original.text("id"), updated.text("id"))
        assertEquals(f.original.text("createdAt"), updated.text("createdAt"))
        assertEquals("User's retained note", updated.text("notes"))
        assertEquals("active", updated.text("status"))
        assertEquals("2026-12-07", updated.text("settlementDate"))
        assertEquals(1718.toBigDecimal(), updated.decimal("brokerageCommission").stripTrailingZeros())
        assertEquals(f.replacementDocument, updated.text("contractDocumentId"))
        assertEquals(1, portfolio.shares(f.owner).size)
        assertNotNull(documents.download(f.owner, f.originalDocument))
        assertNotNull(documents.download(f.owner, f.replacementDocument))
        assertEquals(orderBefore, db.queryForObject("SELECT data::text FROM share_orders WHERE owner_id=? AND id=?::uuid", String::class.java, f.owner, orderId))
    }

    @Test fun responseLossRetriesAreIdempotentButStaleCompetingChangesAreRejected() = Fixture().use { f ->
        val updated = corrections.update(f.owner, f.original.text("id"), f.request())
        assertEquals(updated, corrections.update(f.owner, f.original.text("id"), f.request()))
        val changedAgain = f.replacement() + mapOf("settlementDate" to "2026-12-08")
        val failure = assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(revised = changedAgain)) }
        assertEquals(409, failure.status)
        assertEquals(updated, f.current())
    }

    @Test fun everyAdmittedExpectedFieldAndEvidenceParticipatesInTheStaleGuard() = Fixture().use { f ->
        for (changes in listOf(
            mapOf("settlementDate" to "2026-12-05"), mapOf("cdsReference" to "REF/CHANGED"),
            mapOf("id" to newId()),
            mapOf("brokerageCommission" to 1718, "csdTransactionLevy" to 58.30),
            mapOf("contractDocumentId" to f.replacementDocument),
        )) {
            val failure = assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(expected = f.original + changes)) }
            assertEquals(409, failure.status)
        }
        assertEquals(f.originalDocument, f.current().text("contractDocumentId"))
    }

    @Test fun correctionIsOwnerScopedAndRequiresOwnedShareContractEvidence() = Fixture().use { f ->
        val other = "share-correction-other-" + newId()
        assertEquals(404, assertThrows(ApiError::class.java) { corrections.update(other, f.original.text("id"), f.request()) }.status)
        assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(revised = f.replacement() + mapOf("contractDocumentId" to newId()))) }
        assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(revised = f.replacement() - "contractDocumentId")) }
        assertEquals(f.originalDocument, f.current().text("contractDocumentId"))
    }

    @Test fun linkedTransactionsBlockCorrectionsWithoutChangingInvestmentRecords() = Fixture().use { f ->
        val ledgerId = newId()
        db.update("INSERT INTO investment_cash_ledger(id,owner_id,payload) VALUES(?::uuid,?,?::jsonb)", ledgerId, f.owner, json.write(mapOf("kind" to "dividend", "holdingId" to f.original.text("id"), "date" to "2026-12-03", "currency" to "RWF", "amount" to 100)))
        val failure = assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request()) }
        assertEquals(409, failure.status)
        assertEquals(f.originalDocument, f.current().text("contractDocumentId"))
        assertEquals(1L, db.queryForObject("SELECT count(*) FROM investment_cash_ledger WHERE owner_id=?", Long::class.java, f.owner))
    }

    @Test fun noCorrectionCanChangeSecurityOrBypassFinancialValidationOrConfirmation() = Fixture().use { f ->
        for (changes in listOf(
            mapOf("isin" to "RW000A1JCYA5", "ticker" to "BOK"), mapOf("ticker" to "BOK"),
            mapOf("currency" to "USD"), mapOf("netAmountPayable" to 1),
        )) assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(revised = f.replacement() + changes)) }
        assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request() + mapOf("confirmed" to false)) }
        assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request() - "expected") }
        assertEquals(f.originalDocument, f.current().text("contractDocumentId"))
    }

    @Test fun contractReportAndFinancialIdentitiesCannotCollideWithAnotherHolding() = Fixture().use { f ->
        val other = portfolio.saveShare(f.owner, purchase("SYNTHETIC-OTHER") + mapOf("tradeDate" to "2026-12-01", "settlementDate" to "2026-12-03", "tradeReportId" to "REPORT-OTHER"))
        for (replacement in listOf(
            f.replacement() + mapOf("contractNote" to other.text("contractNote")),
            f.replacement() + mapOf("tradeReportId" to other.text("tradeReportId")),
            other + mapOf("contractDocumentId" to f.replacementDocument, "contractNote" to "SYNTHETIC-FRESH", "tradeReportId" to "REPORT-FRESH"),
        )) {
            assertEquals(409, assertThrows(ApiError::class.java) { corrections.update(f.owner, f.original.text("id"), f.request(revised = replacement)) }.status)
        }
        assertEquals(2, portfolio.shares(f.owner).size)
        assertEquals(f.originalDocument, f.current().text("contractDocumentId"))
    }

    @Test fun simultaneousCorrectionsCannotOverwriteEachOtherOrCreateAnotherHolding() = Fixture().use { f ->
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val futures = listOf("2026-12-07", "2026-12-08").map { settlement ->
                executor.submit<Result<Record>> {
                    start.await()
                    runCatching { corrections.update(f.owner, f.original.text("id"), f.request(revised = f.replacement() + mapOf("settlementDate" to settlement))) }
                }
            }
            start.countDown()
            val results = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it.isSuccess })
            val failure = results.single { it.isFailure }.exceptionOrNull() as ApiError
            assertEquals(409, failure.status)
            assertEquals(results.single { it.isSuccess }.getOrThrow(), f.current())
            assertEquals(1, portfolio.shares(f.owner).size)
        } finally { executor.shutdownNow() }
    }

    @Test fun documentedLegacyBkIdentifierIsCompatibleWithoutRewritingSourceEvidence() {
        for ((savedIsin, replacementIsin) in listOf("RW000A1JCYA" to "RW000A1JCYA5", "RW000A1JCYA5" to "RW000A1JCYA")) {
            Fixture(purchase() + mapOf("ticker" to "BOK", "isin" to savedIsin, "securityName" to "Synthetic BK Group")).use { f ->
                val replacement = f.replacement() + mapOf("ticker" to "BOK", "isin" to replacementIsin, "securityName" to "Synthetic BK Group")
                val updated = corrections.update(f.owner, f.original.text("id"), f.request(revised = replacement))
                assertEquals(savedIsin, f.original.text("isin"))
                assertEquals(replacementIsin, updated.text("isin"))
                assertEquals(f.original.text("id"), updated.text("id"))
                assertNotNull(documents.download(f.owner, f.originalDocument))
            }
        }
    }

    @Test fun reviewedCorrectionCanAttachEvidenceToAnExistingUnbackedPurchase() = Fixture().use { f ->
        db.update("UPDATE equity_purchases SET holding=holding-'contractDocumentId' WHERE owner_id=? AND id=?::uuid", f.owner, f.original.text("id"))
        val expected = f.current()
        val updated = corrections.update(f.owner, f.original.text("id"), f.request(expected = expected))
        assertEquals(f.replacementDocument, updated.text("contractDocumentId"))
        assertEquals(1, portfolio.shares(f.owner).size)
    }

    @Test fun legacyPublicHoldingAliasesRemainStableAcrossCorrections() = Fixture().use { f ->
        val alias = "legacy-share-correction"
        db.update("UPDATE equity_purchases SET holding=jsonb_set(holding,'{id}',to_jsonb(?::text)) WHERE owner_id=? AND id=?::uuid", alias, f.owner, f.original.text("id"))
        val expected = portfolio.shares(f.owner).single()
        val updated = corrections.update(f.owner, alias, f.request(expected = expected))
        assertEquals(alias, updated.text("id"))
        assertEquals(f.replacementDocument, updated.text("contractDocumentId"))
        assertEquals(f.original.text("id"), db.queryForObject("SELECT id::text FROM equity_purchases WHERE owner_id=?", String::class.java, f.owner))
    }
}
