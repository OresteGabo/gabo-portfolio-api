package dev.orestegabo.portfolio

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

internal val syntheticApplicationText = """TREASURY BOND APPLICATION FORM
T-Bond no: FXD 6/2026/5YRS DATED 11/11/2026
Tenor: 5 years
Issuance date: 11/11/2026
Settlement date (T+2): 13/11/2026
Redemption date: 07/11/2031
Bidder: synthetic blank
Tender total amount: __________
"""
internal fun syntheticApplicationPdf(text: String = syntheticApplicationText): ByteArray = org.apache.pdfbox.pdmodel.PDDocument().use { document ->
    val page=org.apache.pdfbox.pdmodel.PDPage();document.addPage(page)
    org.apache.pdfbox.pdmodel.PDPageContentStream(document,page).use { content ->
        content.beginText();content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),10f)
        content.newLineAtOffset(40f,740f)
        text.lines().filter { it.isNotBlank() }.forEach { content.showText(it);content.newLineAtOffset(0f,-18f) }
        content.endText()
    }
    java.io.ByteArrayOutputStream().use { output -> document.save(output);output.toByteArray() }
}
class ApplicationBidTermsTests {
    private val expected=mapOf("tenorYears" to 5,"issuanceDate" to "2026-11-11","settlementDate" to "2026-11-13","maturityDate" to "2031-11-07")
    @Test fun extractsOnlyPublishedIdentityAndDatesNeverAnInvestorAmountOrCoupon() {
        val terms=applicationBidTerms(syntheticApplicationText,expected)!!
        assertEquals("FXD 6/2026/5YRS",terms.text("bondName"));assertEquals(5,terms["tenorYears"])
        assertEquals(setOf("bondName","tenorYears","issuanceDate","settlementDate","maturityDate"),terms.keys)
    }
    @Test fun reopenedApplicationUsesItsReopenDateWithTheSameCalendarChecks() {
        val reopened=syntheticApplicationText.replace("Issuance date","Reopen date")
        assertEquals("2026-11-11",applicationBidTerms(reopened,expected)!!.text("issuanceDate"))
        assertNull(applicationBidTerms(reopened.replace("11/11/2026","12/11/2026"),expected))
    }
    @Test fun optionalSettlementQuotesRetainUnitPrecisionAndNeverBecomePersonalAmounts() {
        val terms=applicationBidTerms(syntheticApplicationText+"\nSettlement Price: Clean price plus Accrued Interest (AI) (AI = FRW 4.865 per FRW 100)\nClean price (%): 99.375",expected)!!
        assertEquals(0,java.math.BigDecimal("4.865").compareTo(terms.decimal("accruedInterestPer100")))
        assertEquals(0,java.math.BigDecimal("99.375").compareTo(terms.decimal("cleanPricePercent")))
        assertFalse(terms.containsKey("faceValue"));assertFalse(terms.containsKey("accruedInterestPaid"))
        assertNull(applicationBidTerms(syntheticApplicationText+"\nAI = FRW 4.865 per FRW 100\nAI = RWF 4.866 per RWF 100",expected))
        for(token in listOf("-1","1e3","4.8650001","4.865.2","100.001","NaN")) {
            val malformed=applicationBidTerms(syntheticApplicationText+"\nAI = FRW $token per FRW 100",expected)!!
            assertFalse(malformed.containsKey("accruedInterestPer100"),token)
        }
        val zero=applicationBidTerms(syntheticApplicationText+"\nAI = RWF 0 per RWF 100",expected)!!
        assertEquals(0,zero.decimal("accruedInterestPer100").signum())
    }
    @Test fun quotationGrammarDoesNotPartiallyAcceptDenominatorsOrMixedInvalidTokens() {
        for(tail in listOf("AI = FRW 4.865 per FRW 100.5","AI = FRW 4.865 per FRW 100,000",
            "AI = FRW 4.865 per FRW 100\nAI = FRW -1 per FRW 100")) {
            assertFalse(applicationBidTerms(syntheticApplicationText+"\n"+tail,expected)!!.containsKey("accruedInterestPer100"),tail)
        }
        val terms=applicationBidTerms(syntheticApplicationText+"\nAccrued Interest (AI): RWF 4.865 per RWF 100\nClean price: FRW 99.375%",expected)!!
        assertEquals(4.865,terms.number("accruedInterestPer100"));assertEquals(99.375,terms.number("cleanPricePercent"))
    }
    @Test fun mismatchedMissingInvalidOrOversizedFormDetailsNeverBecomeBidTerms() {
        for(text in listOf(syntheticApplicationText.replace("13/11/2026","14/11/2026"),syntheticApplicationText.replace("5 years","7 years"),syntheticApplicationText.replace("11/11/2026","31/02/2026"),"Not an application", "x".repeat(200001))) assertNull(applicationBidTerms(text,expected))
    }
}
