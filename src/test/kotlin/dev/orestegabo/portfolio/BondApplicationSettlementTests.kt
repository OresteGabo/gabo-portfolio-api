package dev.orestegabo.portfolio

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import java.math.BigDecimal
import java.time.LocalDate

class BondApplicationSettlementTests {
    private val source=newId()
    private val purchase: Record=mapOf("status" to "submitted","issuer" to "Government of Rwanda","currency" to "RWF","market" to "primary",
        "bondName" to "FXD 2/2026/7YRS","tenorYears" to 7,"settlementDate" to "2026-12-18","maturityDate" to "2033-07-08",
        "faceValue" to 1000000,"pricePercent" to 100,"accruedInterestPaid" to 0,"feesPaid" to 11000,"purchaseDate" to "2026-12-01")
    private fun form(extra: Record=mapOf("accruedInterestPer100" to BigDecimal("4.865"))): Record=mapOf("id" to source,"category" to "Bond application",
        "bidTerms" to (mapOf("bondName" to "FXD 2/2026/7YRS","tenorYears" to 7,"settlementDate" to "2026-12-18","maturityDate" to "2033-07-08")+extra))
    private fun equal(expected: String,actual: BigDecimal)=assertEquals(0,BigDecimal(expected).compareTo(actual),actual.toPlainString())

    @Test fun estimateSeparatesCostsFromPrincipalAndPrefersKnownPriceAndPaidInterest() {
        val estimate=applicationSettlementEstimate(purchase,form())!!
        equal("48650",estimate.decimal("accruedInterest"));equal("1059650",estimate.decimal("cashCost"))
        assertEquals(true,estimate["cleanPriceEstimated"]);equal("1000000",purchase.decimal("faceValue"));equal("0",purchase.decimal("accruedInterestPaid"))
        val published=applicationSettlementEstimate(purchase+mapOf("accruedInterestPaid" to 10000),form(mapOf("accruedInterestPer100" to BigDecimal("4.865"),"cleanPricePercent" to BigDecimal("99.375"))),BigDecimal("98.5"))!!
        equal("985000",published.decimal("cleanConsideration"));equal("10000",published.decimal("accruedInterest"));equal("1006000",published.decimal("cashCost"))
        assertEquals(false,published["cleanPriceEstimated"])
    }
    @Test fun missingAccruedInterestIsUnknownAndExplicitZeroIsKnown() {
        val partial=applicationSettlementEstimate(purchase,form(mapOf("cleanPricePercent" to BigDecimal("99.375"))))!!
        assertFalse(partial.containsKey("cashCost"));assertFalse(partial.containsKey("accruedInterest"));equal("993750",partial.decimal("cleanConsideration"))
        assertNull(applicationSettlementEstimate(purchase,form(emptyMap())))
        val zero=applicationSettlementEstimate(purchase,form(mapOf("accruedInterestPer100" to BigDecimal.ZERO)))!!
        equal("0",zero.decimal("accruedInterest"));equal("1011000",zero.decimal("cashCost"))
    }
    @Test fun mismatchedOrConfirmedPurchasesNeverAcquirePublicEstimates() {
        for(change in listOf(mapOf("status" to "active"),mapOf("settlementDate" to "2026-12-19"),mapOf("maturityDate" to "2033-07-09"),
            mapOf("tenorYears" to 5),mapOf("bondName" to "FXD 3/2026/7YRS"),mapOf("applicationFormDocumentId" to newId())))
            assertNull(applicationSettlementEstimate(purchase+change,form()),change.toString())
    }
    @Test fun invalidPresentQuotesNeverProducePartialEstimatesAndFeesRoundLikeTheMobileSnapshot() {
        assertNull(applicationSettlementEstimate(purchase,form(mapOf("accruedInterestPer100" to -1,"cleanPricePercent" to 99))))
        assertNull(applicationSettlementEstimate(purchase,form(mapOf("accruedInterestPer100" to 4.865,"currency" to "USD"))))
        val p=purchase+mapOf("feesPaid" to BigDecimal("0.005"))
        val estimate=applicationSettlementEstimate(p,form())!!
        equal("0.01",estimate.decimal("fees"));equal("1048650.01",estimate.decimal("cashCost"))
        equal("1048650.01",bondAcquisitionCashCost(p+mapOf("settlementEstimate" to estimate)))
    }
    @Test fun projectedSnapshotsRespectTheSharedExactNumericWireLimits() {
        assertNull(applicationSettlementEstimate(purchase+mapOf("faceValue" to BigDecimal("10000000000000"),"pricePercent" to 1000),form()))
        assertNull(applicationSettlementEstimate(purchase+mapOf("pricePercent" to BigDecimal("99.1234567")),form()))
        assertNull(applicationSettlementEstimate(purchase+mapOf("faceValue" to 123456),form()))
    }
    @Test fun monetaryRoundingIsExplicitAndIncompleteOrTamperedSnapshotsCannotChangeStatistics() {
        val p=purchase+mapOf("faceValue" to 100000,"feesPaid" to 0)
        val small=applicationSettlementEstimate(p,form(mapOf("accruedInterestPer100" to BigDecimal("0.000005"))))!!
        equal("0.01",small.decimal("accruedInterest"));equal("100000.01",bondAcquisitionCashCost(p+mapOf("settlementEstimate" to small)))
        equal("100000",bondAcquisitionCashCost(p+mapOf("settlementEstimate" to (small+mapOf("cashCost" to 999999)))))
        val complete=purchase+mapOf("settlementEstimate" to applicationSettlementEstimate(purchase,form()))
        val totals=MobileOverview.totals(listOf(complete),emptyList(),LocalDate.parse("2026-12-01")).single()
        equal("1059650",totals.decimal("pending"));equal("1011000",bondAcquisitionCashCost(complete+mapOf("status" to "active")))
    }
}
