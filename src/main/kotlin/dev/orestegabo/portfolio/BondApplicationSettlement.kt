package dev.orestegabo.portfolio

import java.math.BigDecimal
import java.math.RoundingMode

/** Optional public unit quotations; absent values remain unknown, rather than a zero payment. */
internal fun applicationSettlementTerms(text: String): Record {
    fun quotation(expression: String, maximum: String, positive: Boolean = false): BigDecimal? {
        val tokens=Regex(expression,RegexOption.IGNORE_CASE).findAll(text).map { if(positive)it.groupValues[1].removeSuffix("%") else it.groupValues[1] }.toList()
        if(tokens.isEmpty())return null
        val values=tokens.map { token ->
            if(!Regex("(?:\\d+|\\d{1,3}(?:,\\d{3})+)(?:\\.\\d{1,6})?").matches(token))null
            else token.replace(",", "").toBigDecimalOrNull()?.takeIf { it>=BigDecimal.ZERO && it<=BigDecimal(maximum) && (!positive || it>BigDecimal.ZERO) }
        }
        if(values.any { it==null })return null
        val distinct=values.filterNotNull().map { it.stripTrailingZeros() }.distinct()
        require(distinct.size==1) { "Conflicting application settlement quotations." }
        return distinct.single()
    }
    val accrued=quotation("""(?:\bAI\b|Accrued\s+Interest(?:\s*\(AI\))?)\s*(?:=|:)\s*(?:FRW|RWF)\s*([^\s()]+)\s+per\s+(?:FRW|RWF)\s*100(?![\w.,])""", "100")
    val clean=quotation("""Clean\s+price(?:\s*\(\s*(?:%|per\s+(?:FRW|RWF)\s*100)\s*\))?\s*(?:=|:)\s*(?:(?:FRW|RWF)\s*)?([^\s()]+)""", "1000", positive=true)
    return buildMap {
        accrued?.let { put("accruedInterestPer100",it) }
        clean?.let { put("cleanPricePercent",it) }
    }
}

/** An acquisition estimate from one verified public form, never a rewrite of paid amounts or principal. */
internal fun applicationSettlementEstimate(p: Record, form: Record, publishedPrice: BigDecimal? = null): Record? {
    if(p.text("status")!="submitted" || p.text("issuer")!="Government of Rwanda" || p.text("currency")!="RWF" || p.text("market")!="primary")return null
    val terms=form["bidTerms"].record()
    if(form.text("category")!="Bond application" || !Regex("[A-Za-z0-9_-]{1,160}").matches(form.text("id")) || terms.isEmpty() ||
        date(p.text("settlementDate"))==null || date(p.text("maturityDate"))==null || p.number("tenorYears")<=0 ||
        p.text("applicationFormDocumentId").let { it.isNotBlank() && it!=form.text("id") } ||
        terms.text("settlementDate")!=p.text("settlementDate") || terms.text("maturityDate")!=p.text("maturityDate") ||
        terms.number("tenorYears")!=p.number("tenorYears"))return null
    fun security(name: String)=Regex("FXD\\s*\\d+\\s*/\\s*\\d{4}\\s*/\\s*\\d{1,2}",RegexOption.IGNORE_CASE).find(name)?.value?.replace(Regex("\\s"),"")?.uppercase()
    val identity=security(p.text("bondName"))
    if(identity!=null && identity!=security(terms.text("bondName")))return null
    fun decimal(record: Record,key: String)= (record[key] as? Number)?.toString()?.toBigDecimalOrNull()
    val quote=decimal(terms,"accruedInterestPer100")?.takeIf { it>=BigDecimal.ZERO && it<=BigDecimal(100) && it.stripTrailingZeros().scale()<=6 }
    val explicitPrice=decimal(terms,"cleanPricePercent")?.takeIf { it>BigDecimal.ZERO && it<=BigDecimal(1000) && it.stripTrailingZeros().scale()<=6 }
    if(terms.text("currency").let { it.isNotBlank() && it!="RWF" } ||
        terms.containsKey("accruedInterestPer100") && quote==null || terms.containsKey("cleanPricePercent") && explicitPrice==null)return null
    val principal=decimal(p,"faceValue")?.takeIf { it>BigDecimal.ZERO && it<=BigDecimal("10000000000000") && it.remainder(BigDecimal("100000")).signum()==0 } ?: return null
    val price=(publishedPrice ?: explicitPrice ?: decimal(p,"pricePercent"))?.takeIf { it>BigDecimal.ZERO && it<=BigDecimal(1000) && it.stripTrailingZeros().scale()<=6 } ?: return null
    val fees=decimal(p,"feesPaid")?.takeIf { it>=BigDecimal.ZERO && it<=BigDecimal("90071992547409") }?.setScale(2,RoundingMode.HALF_UP) ?: return null
    val paid=decimal(p,"accruedInterestPaid")?.takeIf { it>=BigDecimal.ZERO && it<=BigDecimal("90071992547409") } ?: return null
    if(quote==null && explicitPrice==null && paid.signum()==0)return null
    val accrued=(paid.takeIf { it.signum()>0 } ?: quote?.let { principal*it/BigDecimal(100) })?.setScale(2,RoundingMode.HALF_UP)
    val consideration=(principal*price/BigDecimal(100)).setScale(2,RoundingMode.HALF_UP)
    val maximumWireMoney=BigDecimal("90071992547409")
    if(consideration>maximumWireMoney || (accrued!=null && consideration+accrued+fees>maximumWireMoney))return null
    return buildMap {
        put("documentId",form.text("id"));put("currency","RWF");put("settlementDate",terms.text("settlementDate"));put("faceValue",principal)
        quote?.let { put("accruedInterestPer100",it) }
        put("cleanPricePercent",price);put("cleanPriceEstimated",publishedPrice==null && explicitPrice==null)
        put("cleanConsideration",consideration);put("fees",fees)
        accrued?.let { put("accruedInterest",it);put("cashCost",(consideration+it+fees).setScale(2,RoundingMode.HALF_UP)) }
    }
}

/** Only server-derived complete pending snapshots can override the existing recorded acquisition cost. */
internal fun bondAcquisitionCashCost(p: Record): BigDecimal {
    val recorded=p.decimal("faceValue")*p.decimal("pricePercent")/BigDecimal(100)+p.decimal("accruedInterestPaid")+p.decimal("feesPaid")
    if(p.text("status")!="submitted" || p.text("issuer")!="Government of Rwanda" || p.text("market")!="primary" || p.text("currency")!="RWF")return recorded
    val estimate=p["settlementEstimate"].record()
    if(!Regex("[A-Za-z0-9_-]{1,160}").matches(estimate.text("documentId")) || estimate["cleanPriceEstimated"] !is Boolean || estimate.text("currency")!=p.text("currency") ||
        estimate.text("settlementDate")!=p.text("settlementDate") || estimate.decimal("faceValue").compareTo(p.decimal("faceValue"))!=0 ||
        estimate.decimal("fees").compareTo(p.decimal("feesPaid").setScale(2,RoundingMode.HALF_UP))!=0 ||
        p.text("applicationFormDocumentId").let { it.isNotBlank() && it!=estimate.text("documentId") } ||
        listOf("faceValue","fees","cashCost","accruedInterest","cleanConsideration","cleanPricePercent").any { estimate[it] !is Number || estimate.decimal(it)<BigDecimal.ZERO })return recorded
    val price=estimate.decimal("cleanPricePercent")
    if(price<=BigDecimal.ZERO || price>BigDecimal(1000) || price.stripTrailingZeros().scale()>6 ||
        estimate["cleanPriceEstimated"]==true && price.compareTo(p.decimal("pricePercent"))!=0)return recorded
    val consideration=(p.decimal("faceValue")*price/BigDecimal(100)).setScale(2,RoundingMode.HALF_UP)
    if(estimate.decimal("cleanConsideration").compareTo(consideration)!=0)return recorded
    val accrued=if(p.decimal("accruedInterestPaid")>BigDecimal.ZERO)p.decimal("accruedInterestPaid") else {
        if(estimate["accruedInterestPer100"] !is Number)return recorded
        val quote=estimate.decimal("accruedInterestPer100")
        if(quote<BigDecimal.ZERO || quote>BigDecimal(100) || quote.stripTrailingZeros().scale()>6)return recorded
        p.decimal("faceValue")*quote/BigDecimal(100)
    }.setScale(2,RoundingMode.HALF_UP)
    val total=(consideration+accrued+p.decimal("feesPaid").setScale(2,RoundingMode.HALF_UP)).setScale(2,RoundingMode.HALF_UP)
    if(total>BigDecimal("90071992547409"))return recorded
    return if(estimate.decimal("accruedInterest").compareTo(accrued)==0 && estimate.decimal("cashCost").compareTo(total)==0)total else recorded
}
