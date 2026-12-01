package dev.orestegabo.portfolio

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.time.Instant

@Import(TestcontainersConfiguration::class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class GaboPortfolioApiApplicationTests {
    @LocalServerPort var port: Int=0
    @Autowired lateinit var db: JdbcTemplate
    @Autowired lateinit var json: JsonCodec
    @Autowired lateinit var bidPortfolio: PortfolioService
    @Autowired lateinit var formBids: BondApplicationBidService
    @Autowired lateinit var applicationForms: BondApplicationForms
    @Autowired lateinit var formCleanup: BondApplicationFormCleanup
    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager
    @Autowired lateinit var auth: AuthService
    @Autowired lateinit var lifecycle: LifecycleNotifications
    @Autowired lateinit var notifications: PriceNotifications
    @Autowired lateinit var marketService: MarketService
    @Autowired lateinit var marketTestPages: CountingMarketTestPages
    @Autowired lateinit var history: MarketHistory
    @Autowired lateinit var importer: WebSeedImporter
    private val http=HttpClient.newHttpClient()
    companion object {
        private const val password="synthetic-test-password-123"
        @JvmStatic @DynamicPropertySource fun properties(p: DynamicPropertyRegistry) {
            p.add("gabo.admin-email") { "owner@example.test" }
            p.add("gabo.admin-password-hash") { Passwords.hash(password) }
            p.add("gabo.allowed-origins") { "https://web.example.test" }
            p.add("gabo.cookie-secure") { false }
            for (key in listOf("gabo.friend-email","gabo.friend-password-hash","gabo.push.firebase-project","gabo.push.apple-team","gabo.push.apple-key-id","gabo.push.apple-key","gabo.import-web-directory")) p.add(key) { "" }
            p.add("gabo.cron-secret") { "synthetic-cron-secret" }
            p.add("gabo.snapshot-secret") { "synthetic-snapshot-secret" }
        }
    }
    @BeforeEach fun clean() {
        marketTestPages.fail = false
        // The test configuration supplies an isolated container or explicitly fenced disposable local PostgreSQL datasource.
        db.execute("TRUNCATE bond_live_activities,bond_month_reminders,investment_cash_ledger,bond_application_forms,guest_migration_items,bond_security_coupon_terms,bond_statement_decisions,bond_statement_sources,account_devices,coupon_receipts,notification_preferences,price_push_deliveries,push_devices,notifications,bond_issuance_documents,bond_purchases,equity_purchases,bond_users,bond_sessions,bond_registration,bond_auth_attempts,bond_uploaded_documents,bond_document_uploads,bond_statement_items,equity_market_observations,equity_market_collection,bond_market_observations,bond_data_migrations")
        db.update("DELETE FROM bond_instruments WHERE id LIKE 'issuance-%'")
    }
    private fun call(path: String,method: String="GET",body: Any?=null,cookie: String?=null,origin: String?="https://web.example.test",type: String="application/json"): HttpResponse<String> {
        val builder=HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds$path"))
        if(origin!=null)builder.header("Origin",origin)
        if(cookie!=null)builder.header("Cookie",cookie)
        if(body!=null)builder.header("Content-Type",type)
        return http.send(builder.method(method,if(body==null)HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(if(body is String)body else json.write(body))).build(),HttpResponse.BodyHandlers.ofString())
    }
    private fun data(response: HttpResponse<String>)=json.read(response.body())
    private fun login(email: String="owner@example.test"): String {
        val response=call("/auth/login","POST",mapOf("email" to email,"password" to password))
        assertEquals(200,response.statusCode(),response.body())
        val cookie=response.headers().firstValue("set-cookie").orElseThrow()
        assertTrue(cookie.contains("HttpOnly"));assertTrue(cookie.contains("SameSite=Strict"))
        return cookie.substringBefore(';')
    }
    private fun user(): Pair<String,String> {
        val id=newId();val email="$id@example.test"
        db.update("INSERT INTO bond_users(id,email,password_hash) VALUES (?,?,?)",id,email,Passwords.hash(password))
        return id to login(email)
    }
    private fun bond(status: String="submitted"): Record=mapOf("instrumentType" to "treasury","issuer" to "Government of Rwanda","currency" to "RWF","market" to "primary","purchaseDate" to "2026-10-01","settlementDate" to "2026-10-23","bondName" to "SYNTHETIC/2026/5YR","isin" to "RWTEST123456","tenorYears" to 5,"faceValue" to 1200000,"pricePercent" to 100,"accruedInterestPaid" to 0,"feesPaid" to 11000,"couponRate" to .12,"maturityDate" to "2031-10-23","couponFrequency" to 2,"scheduleConfidence" to "estimated","status" to status)
    private fun equity(): Record=mapOf("instrumentType" to "equity","exchange" to "RSE","currency" to "RWF","securityName" to "Synthetic I&M","ticker" to "IMR","isin" to "RWTEST123456","tradeDate" to "2026-09-24","settlementDate" to "2026-09-28","shares" to 1000,"pricePerShare" to 90,"grossConsideration" to 90000,"brokerageCommission" to 1000,"rseTransactionFee" to 50,"csdTransactionLevy" to 25,"cmaTransactionFee" to 25,"totalCharges" to 1100,"netAmountPayable" to 91100,"broker" to "BK Capital","contractNote" to "20260004454#01")
    private fun upload(cookie: String,bytes: ByteArray="%PDF-1.7\nsynthetic fixture\n%%EOF".toByteArray(),uploadId: String="a".repeat(32),index: Int=0,count: Int=1): HttpResponse<String> = call("/documents","POST",mapOf("uploadId" to uploadId,"index" to index,"count" to count,"content" to Base64.getEncoder().encodeToString(bytes),"metadata" to mapOf("category" to "Bond confirmation","documentDate" to "2026-10-23","label" to "Synthetic result","instrumentName" to "SYNTHETIC/2026/5YR","issuer" to "BNR")),cookie)

    @Test fun `sessions are opaque revocable and invalidated by credential changes`() {
        assertEquals(false,data(call("/auth/session"))["authenticated"])
        val cookie=login()
        assertEquals(true,data(call("/auth/session",cookie=cookie))["authenticated"])
        val row=db.queryForList("SELECT token_hash FROM bond_sessions").single()
        assertNotEquals(cookie.substringAfter('='),row["token_hash"])
        assertEquals(200,call("/auth/logout","POST",cookie=cookie).statusCode())
        assertEquals(401,call("/purchases",cookie=cookie).statusCode())
        val (id,other)=user()
        db.update("UPDATE bond_users SET password_hash=? WHERE id=?",Passwords.hash("a-different-long-password"),id)
        assertEquals(false,data(call("/auth/session",cookie=other))["authenticated"])
    }
    @Test fun `mutation origin content type and bounded bodies are enforced`() {
        assertEquals(403,call("/auth/login","POST",emptyMap<String,String>(),origin=null).statusCode())
        assertEquals(403,call("/auth/login","POST",emptyMap<String,String>(),origin="https://evil.example").statusCode())
        assertEquals(415,call("/auth/login","POST","{}",type="text/plain").statusCode())
        assertEquals(413,call("/auth/login","POST"," ".repeat(4100)).statusCode())
        assertEquals(400,call("/auth/login","POST","{bad json").statusCode())
        assertEquals(400,call("/auth/login","POST","{} {}").statusCode())
        val preflight=HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds/purchases")).header("Origin","https://web.example.test").header("Access-Control-Request-Method","POST").method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build()
        val response=http.send(preflight,HttpResponse.BodyHandlers.ofString())
        assertEquals(200,response.statusCode());assertEquals("https://web.example.test",response.headers().firstValue("Access-Control-Allow-Origin").orElseThrow())
    }
    @Test fun `login attempts are limited without exposing account existence`() {
        repeat(5) { assertEquals(401,call("/auth/login","POST",mapOf("email" to "unknown@example.test","password" to "wrong")).statusCode()) }
        assertEquals(429,call("/auth/login","POST",mapOf("email" to "unknown@example.test","password" to "wrong")).statusCode())
    }
    @Test fun `pending confirmation updates the same purchase and rejects duplicates`() {
        val cookie=login()
        val created=call("/purchases","POST",bond(),cookie)
        assertEquals(201,created.statusCode(),created.body())
        val purchase=data(created)["purchase"].record();val id=purchase.text("id")
        assertEquals(1211000.0,purchase.number("amountInvested"))
        assertEquals(409,call("/purchases","POST",bond(),cookie).statusCode())
        val confirmed=call("/purchases/$id","PUT",bond("active")+mapOf("couponDates" to listOf("2027-04-23"),"firstCouponDate" to "2027-04-23"),cookie)
        assertEquals(200,confirmed.statusCode(),confirmed.body())
        assertEquals(id,data(confirmed)["purchase"].record()["id"])
        assertEquals(1,data(call("/purchases",cookie=cookie)).records("purchases").size)
        assertEquals(200,upload(cookie).statusCode())
        assertEquals(1,data(call("/documents",cookie=cookie)).records("documents").size)
    }
    @Test fun `only the owner receives isolated account portfolio value summaries`() {
        val owner=login(); val (_,other)=user()
        assertEquals(201,call("/purchases","POST",bond(),owner).statusCode())
        assertEquals(201,call("/equities","POST",equity(),owner).statusCode())
        assertEquals(201,call("/purchases","POST",bond()+mapOf("faceValue" to 500000),other).statusCode())
        assertEquals(401,call("/auth/accounts").statusCode())
        assertEquals(403,call("/auth/accounts",cookie=other).statusCode())
        val response=call("/auth/accounts",cookie=owner)
        assertEquals(200,response.statusCode(),response.body())
        val accounts=data(response).records("accounts")
        val mine=accounts.single { it.text("kind")=="owner" }["portfolio"].record()
        val valuation=mine["valuation"].record().records("currencies").single()
        assertEquals(1200000.0,valuation.number("bondValue"))
        assertEquals(91100.0,valuation.number("shareValue"))
        assertEquals(1291100.0,valuation.number("estimatedNetWorth"))
        assertFalse(mine.containsKey("holdings")); assertFalse(mine.containsKey("purchases"))
        val theirs=accounts.single { it.text("kind")=="database" }["portfolio"].record()["valuation"].record().records("currencies").single()
        assertEquals(500000.0,theirs.number("estimatedNetWorth"))
    }
    @Test fun `accounts cannot access or mutate each others purchases and PDFs`() {
        val (_,a)=user();val (_,b)=user()
        val id=data(call("/purchases","POST",bond(),a))["purchase"].record().text("id")
        assertEquals(404,call("/purchases/$id",cookie=b).statusCode())
        assertEquals(404,call("/purchases/$id","PUT",bond(),b).statusCode())
        assertEquals(404,call("/purchases/$id","DELETE",cookie=b).statusCode())
        val pdf=data(upload(a)).text("documentId")
        assertEquals(404,call("/documents/$pdf",cookie=b).statusCode())
        assertTrue(data(call("/documents",cookie=b)).records("documents").isEmpty())
        assertEquals(403,call("/auth/accounts",cookie=b).statusCode())
        assertEquals(403,call("/auth/registration","POST",mapOf("email" to "x@example.test"),b).statusCode())
    }
    @Test fun `PDF chunks are private ordered idempotent bounded and retryable`() {
        val cookie=login()
        val first=ByteArray(512*1024) { 32 }.also { "%PDF-1.7".toByteArray().copyInto(it) }
        val tail="last bytes\n%%EOF".toByteArray();val id="b".repeat(32)
        assertEquals(emptyMap<String,Any>(),data(upload(cookie,tail,id,1,2)))
        assertTrue(data(call("/documents",cookie=cookie)).records("documents").isEmpty())
        val result=upload(cookie,first,id,0,2);assertEquals(200,result.statusCode(),result.body())
        val documentId=data(result).text("documentId")
        val downloaded=http.send(HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds/documents/$documentId")).header("Cookie",cookie).GET().build(),HttpResponse.BodyHandlers.ofByteArray())
        assertArrayEquals(first+tail,downloaded.body())
        val again=upload(cookie,first+tail,"c".repeat(32))
        assertEquals(400,again.statusCode()) // Single chunks are limited to 512 KiB.
        assertEquals(400,upload(cookie,"not a PDF".toByteArray()).statusCode())
        val small=upload(cookie);val duplicate=upload(cookie,uploadId="d".repeat(32))
        assertEquals(data(small)["documentId"],data(duplicate)["documentId"])
        assertFalse(call("/documents",cookie=cookie).body().contains("content\""))
    }
    @Test fun `anonymous refresh parameters cannot repeatedly bypass the market cache`() {
        val cookie=login()
        marketService.quotes("equities",true)
        val first=marketTestPages.reads.get()
        assertEquals(200,call("/rse/quotes?kind=equities&refresh=1").statusCode())
        assertEquals(first,marketTestPages.reads.get())
        assertEquals(200,call("/rse/quotes?kind=equities&refresh=1",cookie=cookie).statusCode())
        assertTrue(marketTestPages.reads.get()>first)
        marketService.market(true)
        val second=marketTestPages.reads.get()
        assertEquals(200,call("/rse/market?refresh=1").statusCode())
        assertEquals(second,marketTestPages.reads.get())
    }

    @Test fun `private contract prices remain account scoped and absent from public history`() {
        val (_,cookie)=user();val (_,other)=user()
        assertEquals(400,call("/equities","POST",equity()+mapOf("totalCharges" to 10),cookie).statusCode())
        assertEquals(201,call("/equities","POST",equity(),cookie).statusCode())
        assertEquals(409,call("/equities","POST",equity(),cookie).statusCode())
        val otherTrade=equity()+mapOf("pricePerShare" to 134,"grossConsideration" to 134000,"netAmountPayable" to 135100)
        assertEquals(201,call("/equities","POST",otherTrade,other).statusCode())
        val path="/rse/equity-history?tickers=IMR&period=all"
        val public=data(call(path))
        assertTrue(public.records("tradeObservations").isEmpty())
        assertEquals(false,public["tradeHistoryAvailable"])
        val own=data(call(path,cookie=cookie)).records("tradeObservations").single()
        assertEquals(90.0,own.number("price"));assertEquals(90.0,own.number("high"))
        val theirs=data(call(path,cookie=other)).records("tradeObservations").single()
        assertEquals(134.0,theirs.number("price"));assertEquals(134.0,theirs.number("low"))
        assertEquals(setOf("ticker","date","price","low","high","source"),own.keys)
        assertEquals(400,call("/rse/equity-history?tickers=IMR&period=invalid").statusCode())
        assertEquals(400,call("/rse/equity-history?tickers=bad").statusCode())
    }

    @Test fun `contributions without explicit public intent cannot change other accounts pending terms`() {
        val owner=login();val (_,other)=user()
        val issue=json.read(javaClass.getResourceAsStream("/bnr-issuance.json")!!.bufferedReader().use { it.readText() })
        val pending=bond()+mapOf("isin" to "","tenorYears" to 20,"maturityDate" to issue["maturityDate"],"couponRate" to 0,"firstCouponDate" to "","couponDates" to emptyList<String>())
        val purchase=data(call("/purchases","POST",pending,owner))["purchase"].record()
        val result=call("/documents","POST",mapOf("uploadId" to "e".repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic untrusted publication\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Bond issuance","label" to "Untrusted publication","instrumentName" to issue["bondName"],"issuer" to issue["issuer"],"documentDate" to issue["issuanceDate"],"issuance" to issue)),other)
        assertEquals(400,result.statusCode(),result.body())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        assertEquals(0.0,data(call("/purchases/${purchase.text("id")}",cookie=owner))["purchase"].record().number("couponRate"))
    }

    @Test fun `daily lifecycle sync rolls back coupon acknowledgements when notification work fails`() {
        val cookie=login();val day=java.time.LocalDate.parse("2026-10-23")
        assertEquals(201,call("/purchases","POST",bond("active")+mapOf("couponDates" to listOf(day.toString()),"firstCouponDate" to day.toString(),"scheduleConfidence" to "confirmed"),cookie).statusCode())
        lifecycle.update("owner",mapOf("autoCoupon" to true))
        db.update("UPDATE notification_preferences SET auto_coupon_from=?::date WHERE owner_id='owner'",day.minusDays(1).toString())
        db.execute("CREATE FUNCTION struct_test_notification_failure() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''synthetic failure''; END'")
        db.execute("CREATE TRIGGER struct_test_notification_failure BEFORE INSERT ON notifications FOR EACH ROW EXECUTE FUNCTION struct_test_notification_failure()")
        try {
            lifecycle.daily(day)
            assertEquals(0,db.queryForObject("SELECT count(*) FROM coupon_receipts",Int::class.java))
        } finally {
            db.execute("DROP TRIGGER struct_test_notification_failure ON notifications")
            db.execute("DROP FUNCTION struct_test_notification_failure()")
        }
        lifecycle.daily(day);lifecycle.daily(day)
        assertEquals(1,db.queryForObject("SELECT count(*) FROM coupon_receipts",Int::class.java))
    }

    @Test fun `incomplete PDF uploads never create a visible document or retained single chunk`() {
        val cookie=login()
        val result=upload(cookie,"%PDF-1.7\ntruncated evidence".toByteArray())
        assertEquals(400,result.statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        assertFalse(result.body().contains("truncated evidence"))
    }

    @Test fun `statement PDFs use the existing private duplicate safe document workflow`() {
        val (_,owner)=user();val (_,other)=user()
        val bytes="%PDF-1.7\nsynthetic statement fixture\n%%EOF".toByteArray()
        fun statementUpload(id: String,category: String="Statement")=call("/documents","POST",mapOf(
            "uploadId" to id.repeat(32),"index" to 0,"count" to 1,"content" to Base64.getEncoder().encodeToString(bytes),
            "metadata" to mapOf("category" to category,"documentDate" to "2026-09-30","label" to "BK Capital statement",
                "instrumentName" to "Investment account statement","issuer" to "BK Capital")),owner)
        val first=statementUpload("b")
        assertEquals(200,first.statusCode(),first.body())
        val id=data(first).text("documentId")
        val duplicate=statementUpload("c")
        assertEquals(200,duplicate.statusCode(),duplicate.body())
        assertEquals(id,data(duplicate).text("documentId"))
        val document=data(call("/documents",cookie=owner)).records("documents").single()
        assertEquals("Statement",document["category"])
        assertEquals("broker-statement.pdf",document["originalFileName"])
        assertEquals(String(bytes),call("/documents/$id",cookie=owner).body())
        assertEquals(404,call("/documents/$id",cookie=other).statusCode())
        assertTrue(data(call("/documents",cookie=other)).records("documents").isEmpty())
        val item=mapOf("kind" to "bond","date" to "2026-09-24","amount" to 1000000,"title" to "Synthetic bond debit","currency" to "RWF","broker" to "BK Capital")
        val checked=call("/statement-items","POST",mapOf("items" to listOf(item)),owner)
        assertEquals(200,checked.statusCode(),checked.body())
        assertEquals("missing",data(checked).records("rows").single()["state"])
        assertTrue(data(call("/purchases",cookie=owner)).records("purchases").isEmpty())
        assertTrue(data(call("/equities",cookie=owner)).records("holdings").isEmpty())
        assertEquals(400,statementUpload("d","Unsupported statement").statusCode())
    }

    @Test fun `statement debits create reminders without inventing investment principal`() {
        val cookie=login()
        val item=mapOf("kind" to "bond","date" to "2026-10-24","amount" to 1200000,"title" to "Synthetic bond debit","currency" to "RWF","broker" to "BK Capital")
        val result=call("/statement-items","POST",mapOf("items" to listOf(item)),cookie)
        assertEquals(200,result.statusCode(),result.body());assertEquals("missing",data(result).records("rows").single()["state"])
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
        assertEquals(1,data(call("/statement-items",cookie=cookie)).records("items").size)
        lifecycle.sync("owner",notificationToday())
        assertEquals(1,notifications.list("owner",null).records("notifications").count { it["kind"]=="documents" })
        val saved=data(call("/purchases","POST",bond("active"),cookie))["purchase"].record()
        // A similar bond debit requires the investor's explicit decision, not an amount/date-only match.
        val unresolved=data(call("/statement-items",cookie=cookie)).records("items").single()
        assertEquals("review-required",unresolved["reconciliationStatus"])
        assertEquals(200,call("/statement-items/${unresolved.text("id")}/resolve","POST",mapOf("action" to "link","purchaseId" to saved.text("id"),"reason" to "Checked the original allocation against this statement"),cookie).statusCode())
        assertTrue(data(call("/statement-items",cookie=cookie)).records("items").isEmpty())
        lifecycle.sync("owner",notificationToday())
        assertEquals(true,notifications.list("owner",null).records("notifications").first { it["kind"]=="documents" }["resolved"])
        call("/purchases/${saved.text("id")}","DELETE",cookie=cookie)
        lifecycle.sync("owner",notificationToday())
        assertFalse(notifications.list("owner",null).records("notifications").first { it["kind"]=="documents" }["resolved"]==true)
    }
    @Test fun `invitations are single use and self deletion removes private data and revokes every session`() {
        val owner=login()
        val token=data(call("/auth/registration","POST",mapOf("email" to "invitee@example.test"),owner)).text("invite")
        val input=mapOf("email" to "invitee@example.test","password" to password,"invite" to token)
        val registered=call("/auth/register","POST",input);assertEquals(201,registered.statusCode(),registered.body())
        val id=data(registered)["user"].record().text("id");val cookie=registered.headers().firstValue("set-cookie").orElseThrow().substringBefore(';')
        assertEquals(403,call("/auth/register","POST",input).statusCode())
        call("/purchases","POST",bond(),cookie);call("/equities","POST",equity(),cookie);upload(cookie)
        val second=login("invitee@example.test")
        assertEquals(403,call("/auth/account","DELETE",mapOf("password" to "wrong"),cookie).statusCode())
        val deleted=call("/auth/account","DELETE",mapOf("password" to password),cookie);assertEquals(200,deleted.statusCode(),deleted.body())
        for(table in listOf("bond_purchases","equity_purchases","bond_uploaded_documents","bond_document_uploads","bond_statement_items")) assertEquals(0,db.queryForObject("SELECT count(*) FROM $table WHERE owner_id=?",Int::class.java,id))
        assertEquals(401,call("/purchases",cookie=second).statusCode())
        assertTrue(data(call("/rse/equity-history?tickers=IMR")).records("tradeObservations").isEmpty())
        assertEquals(403,call("/auth/account","DELETE",mapOf("password" to password),owner).statusCode())
    }
    @Test fun `market observations never create fake days or accept older overwrites`() {
        val source=mapOf("status" to "available","stale" to false,"publishedAt" to "2026-10-21T12:27:00Z","checkedAt" to "2026-10-21T14:00:00Z")
        val input=mapOf("source" to source,"quotes" to listOf(mapOf("ticker" to "IMR","closing" to 115)))
        assertEquals(1,history.record(input)["written"]);assertEquals(0,history.record(input)["written"])
        assertEquals(0,history.record(input+mapOf("source" to source+mapOf("checkedAt" to "2026-10-21T13:00:00Z")))["written"])
        assertEquals("missing-market-date",history.record(input+mapOf("source" to source+mapOf("publishedAt" to null)))["status"])
        assertEquals("unusable-source",history.record(input+mapOf("source" to source+mapOf("stale" to true)))["status"])
        assertEquals(1,history.history(listOf("IMR"),"all").records("observations").size)
        assertEquals(401,call("/rse/daily").statusCode());assertEquals(401,call("/rse/snapshot").statusCode())
    }
    @Test fun `mark all read covers older pages without touching another account or resetting read timestamps`() {
        val owner=login();val (otherId,otherCookie)=user()
        db.update("INSERT INTO notifications(owner_id,kind,event_key,market_date,payload) SELECT ?, 'security','bulk-'||n,CURRENT_DATE-n,'{}'::jsonb FROM generate_series(1,250) n","owner")
        db.update("INSERT INTO notifications(owner_id,kind,event_key,market_date,payload) VALUES(?,'security','other',CURRENT_DATE,'{}'::jsonb)",otherId)
        db.update("UPDATE notifications SET read_at='2026-01-01T00:00:00Z' WHERE owner_id='owner' AND event_key='bulk-1'")
        assertEquals(401,call("/notifications/read-all","POST",emptyMap<String,Any>()).statusCode())
        val response=call("/notifications/read-all","POST",emptyMap<String,Any>(),owner)
        assertEquals(200,response.statusCode(),response.body())
        assertEquals(true,data(response)["saved"]);assertEquals(249.0,data(response).number("markedRead"))
        assertEquals(0.0,data(response).number("unreadCount"))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM notifications WHERE owner_id='owner' AND read_at IS NULL",Int::class.java))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM notifications WHERE owner_id=? AND read_at IS NULL",Int::class.java,otherId))
        assertEquals(java.time.Instant.parse("2026-01-01T00:00:00Z"),db.queryForObject("SELECT read_at FROM notifications WHERE owner_id='owner' AND event_key='bulk-1'",java.sql.Timestamp::class.java)!!.toInstant())
        assertEquals(0.0,data(call("/notifications/read-all","POST",emptyMap<String,Any>(),owner)).number("markedRead"))
        assertEquals(1.0,data(call("/notifications/read-all","POST",emptyMap<String,Any>(),otherCookie)).number("markedRead"))
        db.update("INSERT INTO notifications(owner_id,kind,event_key,market_date,payload) VALUES('owner','security','new-after-bulk',CURRENT_DATE,'{}'::jsonb)")
        assertEquals(1,db.queryForObject("SELECT count(*) FROM notifications WHERE owner_id='owner' AND read_at IS NULL",Int::class.java))
    }

    @Test fun `scheduled prices record new closes reuse cache and respect disabled price alerts`() {
        val cookie=login();val (muted,mutedCookie)=user()
        for(session in listOf(cookie,mutedCookie)) assertEquals(201,call("/equities","POST",equity(),session).statusCode())
        lifecycle.update("owner",mapOf("categories" to notificationCategories.associateWith { it=="prices" }))
        lifecycle.update(muted,mapOf("categories" to notificationCategories.associateWith { false }))
        val today=notificationToday();val yesterday=today.minusDays(1)
        history.record(mapOf("source" to mapOf("status" to "available","stale" to false,
            "publishedAt" to "${yesterday}T00:00:00Z","checkedAt" to "${yesterday}T01:00:00Z"),
            "quotes" to listOf(mapOf("ticker" to "IMR","closing" to 90))))
        var reads=0
        val pages=object : MarketPages {
            override fun get(path: String): String {
                assertEquals("/equities-market",path);reads++
                return "<html>Last updated - ${today.dayOfMonth} ${today.month.name.lowercase()} ${today.year} 00:00 GMT+2<table><tbody><tr><td>Synthetic IMR</td><td>89</td><td>90</td><td>1</td><td>1</td><td>89</td></tr></tbody></table></html>"
            }
        }
        val scheduled=ScheduledPriceNotifications(MarketService(pages,history),history,notifications)
        assertEquals(1,scheduled.sync()["created"])
        assertEquals(0,scheduled.sync()["created"])
        assertEquals(1,reads)
        val alert=notifications.list("owner",null).records("notifications").single()
        assertEquals(today.toString(),alert["date"])
        assertEquals(90.0,alert.number("previousPrice"));assertEquals(89.0,alert.number("closingPrice"))
        assertTrue(notifications.list(muted,null).records("notifications").isEmpty())
    }

    @Test fun `scheduled dispatch recovers missed rises and falls even when the upstream is unavailable`() {
        val cookie=login()
        lifecycle.update("owner",mapOf("categories" to notificationCategories.associateWith { it=="prices" }))
        assertEquals(201,call("/equities","POST",equity(),cookie).statusCode())
        val today=notificationToday()
        fun close(daysAgo: Long,price: Int) {
            val day=today.minusDays(daysAgo)
            history.record(mapOf("source" to mapOf("status" to "available","stale" to false,
                "publishedAt" to "${day}T00:00:00Z","checkedAt" to "${day}T01:00:00Z"),
                "quotes" to listOf(mapOf("ticker" to "IMR","closing" to price))))
        }
        close(3,720);close(2,720);close(1,721);close(0,720)
        val device=newId()
        notifications.register("owner",mapOf("deviceId" to device,"platform" to "android","token" to "synthetic-price-token-$device"))
        assertEquals(401,call("/notifications/bond-reminders/dispatch").statusCode())
        assertTrue(notifications.list("owner",null).records("notifications").isEmpty())
        marketTestPages.fail=true
        try {
            repeat(2) {
                val request=HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds/notifications/bond-reminders/dispatch"))
                    .header("Authorization","Bearer synthetic-cron-secret").GET().build()
                val response=http.send(request,HttpResponse.BodyHandlers.ofString())
                assertEquals(200,response.statusCode(),response.body())
            }
            val alerts=notifications.list("owner",null).records("notifications")
            assertEquals(2,alerts.size)
            assertEquals(2,db.queryForObject("SELECT count(*) FROM price_push_deliveries WHERE device_id=?::uuid",Int::class.java,device))
            val rise=alerts.single { it.text("date")==today.minusDays(1).toString() }
            val fall=alerts.single { it.text("date")==today.toString() }
            assertEquals(720.0,rise.number("previousPrice"));assertEquals(721.0,rise.number("closingPrice"))
            assertEquals(721.0,fall.number("previousPrice"));assertEquals(720.0,fall.number("closingPrice"))
            assertTrue(rise.number("impact")>0);assertTrue(fall.number("impact")<0)
        } finally { marketTestPages.fail=false }
    }

    @Test fun `price changes alert only eligible holders once and unread data is isolated`() {
        val owner=login();val (uid,other)=user()
        for(account in listOf("owner",uid)) lifecycle.update(account,mapOf("categories" to notificationCategories.associateWith { it=="prices" }))
        assertEquals(201,call("/equities","POST",equity(),owner).statusCode())
        assertEquals(201,call("/equities","POST",equity(),other).statusCode())
        fun close(day: String,price: Int)=history.record(mapOf("source" to mapOf("status" to "available","stale" to false,
            "publishedAt" to "${day}T12:00:00Z","checkedAt" to "${day}T13:00:00Z"),"quotes" to listOf(mapOf("ticker" to "IMR","closing" to price))))
        close("2026-10-21",110);assertEquals(0,notifications.collect("2026-10-21"))
        close("2026-10-22",110);assertEquals(0,notifications.collect("2026-10-22"))
        close("2026-10-23",115);assertEquals(2,notifications.collect("2026-10-23"));assertEquals(0,notifications.collect("2026-10-23"))
        val data=data(call("/notifications",cookie=owner));assertEquals(1,data["unreadCount"])
        val alert=data.records("notifications").single();assertEquals("IMR",alert["ticker"])
        assertEquals(5000.0,alert.number("impact"));assertEquals(23900.0,alert.number("totalGain"),.01)
        assertEquals(200,call("/notifications/read","POST",mapOf("ids" to listOf(alert["id"])),other).statusCode())
        assertEquals(1,data(call("/notifications",cookie=owner))["unreadCount"])
        assertEquals(200,call("/notifications/read","POST",mapOf("ids" to listOf(alert["id"])),owner).statusCode())
        assertEquals(0,data(call("/notifications",cookie=owner))["unreadCount"])
        val device=newId();val token="synthetic-push-token-for-test"
        val payload=mapOf("deviceId" to device,"platform" to "android","token" to token,"language" to "en","environment" to "production")
        assertEquals(200,call("/notifications/devices","POST",payload,owner).statusCode())
        notifications.collect("2026-10-23")
        assertEquals(0,db.queryForObject("SELECT count(*) FROM price_push_deliveries",Int::class.java)) // Already-read alerts are not pushed.
        assertEquals(200,call("/notifications/devices","POST",payload,other).statusCode())
        assertEquals(uid,db.queryForObject("SELECT owner_id FROM push_devices WHERE id=?::uuid",String::class.java,device))
        assertEquals(200,call("/auth/logout","POST",mapOf("deviceId" to device),other).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM push_devices",Int::class.java))
        close("2026-10-26",90);assertEquals(2,notifications.collect("2026-10-26"))
        assertTrue(data(call("/notifications",cookie=owner)).records("notifications").first().number("impact")<0)
        assertEquals(401,call("/notifications").statusCode())
    }

    @Test fun `coupon confirmation is private idempotent reversible and automatic mode starts today`() {
        val cookie=login();val (_,other)=user();val today=notificationToday()
        val dates=listOf(today.minusDays(1),today,today.plusDays(1)).map { it.toString() }
        val saved=data(call("/purchases","POST",bond("active")+mapOf("couponDates" to dates,"firstCouponDate" to dates.first(),"scheduleConfidence" to "confirmed"),cookie))["purchase"].record()
        val id=saved.text("id");assertTrue(uuid(id))
        assertEquals(false,lifecycle.preferences("owner")["autoCoupon"])
        lifecycle.sync("owner",today)
        assertTrue(lifecycle.receipts("owner").isEmpty())
        lifecycle.receive("owner",id,today.toString(),true,today);lifecycle.receive("owner",id,today.toString(),true,today)
        assertEquals(1,lifecycle.receipts("owner").size)
        val bad=call("/notifications/coupons","POST",mapOf("purchaseId" to id,"dueDate" to today.toString(),"received" to true),other)
        assertEquals(404,bad.statusCode())
        assertThrows(ApiError::class.java) { lifecycle.receive("owner",id,today.plusDays(1).toString(),true,today) }
        lifecycle.receive("owner",id,today.toString(),false,today)
        lifecycle.update("owner",mapOf("autoCoupon" to true));lifecycle.sync("owner",today)
        assertFalse(lifecycle.receipts("owner").single()["received"] as Boolean) // Manual undo wins over automatic marking.
        lifecycle.sync("owner",today.plusDays(1));lifecycle.sync("owner",today.plusDays(1))
        val receipts=lifecycle.receipts("owner");assertEquals(2,receipts.size)
        assertFalse(receipts.any { it["dueDate"]==today.minusDays(1).toString() })
        assertEquals("automatic",receipts.first { it["dueDate"]==today.plusDays(1).toString() }["method"])
        val categories=notificationCategories.associateWith { it!="coupons" }
        lifecycle.update("owner",mapOf("categories" to categories))
        assertTrue(notifications.list("owner",null).records("notifications").none { it["kind"]=="coupons" })
    }
    @Test fun `yearly goals preserve monthly preferences and deduplicate calendar year achievements including pending`() {
        val today=notificationToday(); val cookie=login()
        lifecycle.update("owner",mapOf("monthlyTarget" to 10000000,"yearlyTarget" to 1000000,"goalPeriod" to "yearly"))
        val saved=lifecycle.update("owner",mapOf("monthlyTarget" to 9000000))
        assertEquals("yearly",saved["goalPeriod"]);assertEquals(1000000.0,saved.number("yearlyTarget"))
        assertEquals(201,call("/purchases","POST",bond()+mapOf("purchaseDate" to today.withDayOfYear(1).toString()),cookie).statusCode())
        lifecycle.sync("owner",today); lifecycle.sync("owner",today.plusDays(1))
        val goal=notifications.list("owner",null).records("notifications").single { it["kind"]=="targets" }
        assertEquals("yearly",goal["goalPeriod"]);assertTrue(goal.number("pending")>0)
        assertThrows(ApiError::class.java) { lifecycle.update("owner",mapOf("goalPeriod" to "weekly")) }
        assertThrows(ApiError::class.java) { lifecycle.update("owner",mapOf("yearlyTarget" to 0)) }
        assertEquals("yearly",lifecycle.preferences("owner")["goalPeriod"])
    }
    @Test fun `V21 preserves old preferences and backfills a bounded annual suggestion`() {
        org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult { tx ->
            val schema="goal_upgrade_"+newId().replace("-", "")
            db.execute("CREATE SCHEMA $schema")
            db.execute("SET LOCAL search_path TO $schema,public")
            db.execute("CREATE TABLE $schema.notification_preferences (LIKE public.notification_preferences INCLUDING ALL)")
            db.execute("ALTER TABLE $schema.notification_preferences DROP COLUMN goal_period CASCADE")
            db.execute("ALTER TABLE $schema.notification_preferences DROP COLUMN yearly_target CASCADE")
            db.update("INSERT INTO $schema.notification_preferences(owner_id,monthly_target,auto_coupon,categories) VALUES ('synthetic',300000,true,'{\"targets\":false}'),('max',1000000000000,false,'{}')")
            val before=db.queryForList("SELECT to_jsonb(p)::text FROM $schema.notification_preferences p ORDER BY owner_id",String::class.java)
            db.execute(javaClass.getResource("/db/migration/V21__monthly_and_yearly_investment_goals.sql")!!.readText())
            assertEquals(before,db.queryForList("SELECT (to_jsonb(p)-'goal_period'-'yearly_target')::text FROM $schema.notification_preferences p ORDER BY owner_id",String::class.java))
            assertEquals(3600000L,db.queryForObject("SELECT yearly_target FROM $schema.notification_preferences WHERE owner_id='synthetic'",Long::class.java))
            assertEquals(1000000000000L,db.queryForObject("SELECT yearly_target FROM $schema.notification_preferences WHERE owner_id='max'",Long::class.java))
            assertEquals(2L,db.queryForObject("SELECT count(*) FROM $schema.notification_preferences WHERE goal_period='monthly'",Long::class.java))
            tx.setRollbackOnly()
        }
    }
    @Test fun `general reminders reports targets and new devices are deduplicated`() {
        val cookie=login();val today=notificationToday()
        assertEquals(201,call("/purchases","POST",bond(),cookie).statusCode())
        lifecycle.update("owner",mapOf("monthlyTarget" to 100))
        assertEquals(201,call("/equities","POST",equity()+mapOf("tradeDate" to today.toString(),"settlementDate" to today.toString()),cookie).statusCode())
        lifecycle.sync("owner",today);lifecycle.sync("owner",today)
        val items=notifications.list("owner",null).records("notifications")
        assertEquals(1,items.count { it["kind"]=="targets" })
        assertEquals(1,items.count { it["kind"]=="pending" })
        val first=newId();val second=newId()
        lifecycle.signIn("owner",first,"ios");lifecycle.signIn("owner",second,"android");lifecycle.signIn("owner",second,"android")
        val report=mapOf("exportId" to "a".repeat(32),"date" to today.toString())
        lifecycle.report("owner",report);lifecycle.report("owner",report)
        val all=notifications.list("owner",null).records("notifications")
        assertEquals(1,all.count { it["kind"]=="security" });assertEquals(1,all.count { it["kind"]=="reports" })
        assertTrue(notifications.list(user().first,null).records("notifications").none { it["kind"] in listOf("security","reports","targets") })
    }

    @Test fun `subscription closing and maturity reminders use real dates and do not repeat`() {
        val cookie=login()
        val saved=data(call("/purchases","POST",bond("active")+mapOf("maturityDate" to "2026-11-15"),cookie))
        assertTrue(uuid(saved["purchase"].record().text("id")))
        val day=java.time.LocalDate.parse("2026-10-20")
        lifecycle.sync("owner",day);lifecycle.sync("owner",day)
        val items=notifications.list("owner",null).records("notifications")
        assertEquals(1,items.count { it["kind"]=="subscriptions" && it["stage"]=="closing" })
        assertEquals(1,items.count { it["kind"]=="maturities" && it["dueDate"]=="2026-11-15" })
    }

    @Test fun `invalid dates and raw internal errors never leak into API responses`() {
        val cookie=login()
        val invalid=call("/purchases","POST",bond()+mapOf("purchaseDate" to "2026-02-30"),cookie)
        assertEquals(400,invalid.statusCode());assertFalse(invalid.body().contains("Exception"))
        val extra=call("/purchases","POST",bond()+mapOf("owner_id" to "victim"),cookie)
        assertEquals(201,extra.statusCode());assertEquals("owner",db.queryForObject("SELECT owner_id FROM bond_purchases",String::class.java))
    }
    @Test fun `importer preserves IDs dates PDF URLs and is one time without restoring deletions`(@org.junit.jupiter.api.io.TempDir root: java.nio.file.Path) {
        val raw=bond("active")+mapOf("id" to newId(),"createdAt" to "2026-10-01T10:00:00Z")
        java.nio.file.Files.createDirectories(root.resolve(".data"));java.nio.file.Files.createDirectories(root.resolve("private/bonds/documents"))
        java.nio.file.Files.writeString(root.resolve(".data/bonds-portfolio.json"),json.write(mapOf("purchases" to listOf(raw))))
        java.nio.file.Files.writeString(root.resolve(".data/equity-portfolio.json"),json.write(mapOf("holdings" to listOf(equity()+mapOf("id" to "legacy-share-lot","createdAt" to "2026-09-24T10:00:00Z")))))
        java.nio.file.Files.writeString(root.resolve("private/bonds/documents/result.pdf"),"%PDF-1.7 synthetic")
        java.nio.file.Files.writeString(root.resolve("private/bonds/bond-documents.json"),json.write(listOf(mapOf("id" to "legacy-result","fileName" to "result.pdf","originalFileName" to "result.pdf","label" to "Synthetic","category" to "Bond confirmation","documentDate" to "2026-10-23","instrumentName" to "SYNTHETIC","issuer" to "BNR"))))
        importer.importDirectory(root);importer.importDirectory(root)
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
        assertEquals(raw["id"],db.queryForObject("SELECT id::text FROM bond_purchases",String::class.java))
        val cookie=login();assertEquals(200,call("/documents/legacy-result",cookie=cookie).statusCode())
        assertEquals("legacy-share-lot",data(call("/equities",cookie=cookie)).records("holdings").single().text("id"))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM equity_purchases",Int::class.java))
        call("/purchases/${raw["id"]}","DELETE",cookie=cookie);importer.importDirectory(root)
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
    }
    @Test fun `issuance results enrich every matching pending application and manual confirmation creates no personal PDF`() {
        val owner=login();val (_,other)=user()
        val issue=json.read(javaClass.getResourceAsStream("/bnr-issuance.json")!!.bufferedReader().use { it.readText() })
        val pending=bond()+mapOf("notes" to "Pending application. Allocation, executed price and coupon are unconfirmed; stored price is provisional.","bondName" to "New 20-year bond","isin" to "","tenorYears" to 20,"maturityDate" to issue["maturityDate"],"couponRate" to 0,"couponDates" to emptyList<String>(),"firstCouponDate" to "","scheduleConfidence" to "estimated")
        val a=data(call("/purchases","POST",pending,owner))["purchase"].record()
        val b=data(call("/purchases","POST",pending+mapOf("faceValue" to 2000000),other))["purchase"].record()
        val wrong=data(call("/purchases","POST",pending+mapOf("isin" to "RW000WRONGCODE","faceValue" to 3000000),owner))["purchase"].record()
        val bytes=Base64.getEncoder().encodeToString("%PDF-1.7 synthetic public report\n%%EOF".toByteArray())
        val uploaded=call("/documents","POST",mapOf("uploadId" to "e".repeat(32),"count" to 1,"index" to 0,"content" to bytes,"metadata" to mapOf("label" to "Bond issuance results","category" to "Bond issuance","documentDate" to issue["issuanceDate"],"instrumentName" to issue["bondName"],"issuer" to issue["issuer"],"issuance" to issue)),owner)
        assertEquals(200,uploaded.statusCode(),uploaded.body());assertEquals(2,data(uploaded)["updatedPendingPurchases"])
        fun purchase(id: String,cookie: String)=data(call("/purchases/$id",cookie=cookie))["purchase"].record()
        val enriched=purchase(a.text("id"),owner)
        assertEquals("submitted",enriched["status"]);assertEquals(1200000.0,enriched.number("faceValue"));assertEquals(a.number("amountInvested"),enriched.number("amountInvested"))
        assertEquals(issue.number("couponRate"),enriched.number("couponRate"));assertEquals(issue.strings("couponDates"),enriched.strings("couponDates"))
        assertEquals(2000000.0,purchase(b.text("id"),other).number("faceValue"));assertFalse(purchase(wrong.text("id"),owner)["publishedTermsAvailable"] as Boolean)
        val proof=mapOf("confirmed" to true,"issuanceDocumentId" to enriched["issuanceDocumentId"])
        assertEquals(404,call("/purchases/${a.text("id")}/confirm","POST",proof,other).statusCode())
        val confirmed=call("/purchases/${a.text("id")}/confirm","POST",proof,owner)
        assertEquals(200,confirmed.statusCode(),confirmed.body());assertEquals("manual",data(confirmed)["purchase"].record()["confirmationMethod"])
        assertEquals("active",purchase(a.text("id"),owner)["status"]);assertEquals("",purchase(a.text("id"),owner)["notes"]);assertEquals("submitted",purchase(b.text("id"),other)["status"])
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(200,call("/purchases/${a.text("id")}/confirm","POST",proof,owner).statusCode())
        val personal=data(call("/documents","POST",mapOf("uploadId" to "f".repeat(32),"count" to 1,"index" to 0,"content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic personal confirmation\n%%EOF".toByteArray()),"metadata" to mapOf("label" to "Bond confirmation","category" to "Bond confirmation","documentDate" to "2026-10-23","instrumentName" to issue["bondName"],"issuer" to issue["issuer"])),owner)).text("documentId")
        val attached=call("/purchases/${a.text("id")}","PUT",purchase(a.text("id"),owner)+mapOf("confirmationDocumentId" to personal),owner)
        assertEquals(200,attached.statusCode(),attached.body());assertEquals("document",data(attached)["purchase"].record()["confirmationMethod"])
        assertEquals(personal,purchase(a.text("id"),owner)["confirmationDocumentId"])
        assertEquals(3,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
        val later=data(call("/purchases","POST",pending+mapOf("faceValue" to 4000000),owner))["purchase"].record()
        assertTrue(later["publishedTermsAvailable"] as Boolean);assertEquals(issue.number("couponRate"),later.number("couponRate"))
        val conflict=data(call("/purchases","POST",pending+mapOf("faceValue" to 5000000,"pricePercent" to 90),owner))["purchase"].record()
        assertFalse(conflict["canConfirmWithoutPdf"] as Boolean)
        assertEquals(409,call("/purchases/${conflict.text("id")}/confirm","POST",proof,owner).statusCode())
    }

    @Test fun `two part public report saves its PDF and enriches all accounts only after completion`() {
        val owner=login();val (_,other)=user();val (_,contributor)=user()
        val issue=json.read(javaClass.getResourceAsStream("/bnr-issuance.json")!!.bufferedReader().use { it.readText() })
        val pending=bond()+mapOf("bondName" to "October 20-year bond","isin" to "","tenorYears" to 20,"maturityDate" to issue["maturityDate"],"couponRate" to 0,"firstCouponDate" to "","couponDates" to emptyList<String>())
        val a=data(call("/purchases","POST",pending,owner))["purchase"].record()
        val b=data(call("/purchases","POST",pending,other))["purchase"].record()
        // Match the supplied public report's size; optionally exercise the original bytes locally.
        val bytes=System.getenv("GABO_TEST_ISSUANCE_PDF")?.let { java.nio.file.Files.readAllBytes(java.nio.file.Path.of(it)) }
            ?: ByteArray(538039) { 32 }.also { "%PDF-1.7\n".toByteArray().copyInto(it);"\n%%EOF".toByteArray().copyInto(it,it.size-6) }
        assertTrue(bytes.size>512*1024 && bytes.size<=1024*1024)
        val metadata=mapOf("visibility" to "shared","label" to "Bond issuance results","category" to "Bond issuance","documentDate" to issue["issuanceDate"],"instrumentName" to issue["bondName"],"issuer" to issue["issuer"],"issuance" to issue)
        fun part(index: Int,uploadId: String="b".repeat(32),cookie: String=contributor,details: Record=metadata)=call("/documents","POST",mapOf("uploadId" to uploadId,"index" to index,"count" to 2,
            "content" to Base64.getEncoder().encodeToString(bytes.copyOfRange(index*512*1024,minOf(bytes.size,(index+1)*512*1024))),"metadata" to details),cookie)
        val first=part(0);assertEquals(200,first.statusCode(),first.body());assertFalse(data(first).containsKey("documentId"))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(409,part(1,details=metadata+mapOf("label" to "Changed during upload")).statusCode())
        val complete=part(1);assertEquals(200,complete.statusCode(),complete.body());assertEquals(2,data(complete)["updatedPendingPurchases"])
        for((purchase,cookie) in listOf(a to owner,b to other)) {
            val notice=data(call("/notifications",cookie=cookie)).records("notifications").single { it.text("stage")=="issuance" }
            assertEquals(purchase["id"],notice["purchaseId"]);assertEquals("pending",notice["kind"])
            assertEquals(data(complete)["documentId"],notice["documentId"])
        }
        for((purchase,cookie) in listOf(a to owner,b to other)) {
            val saved=data(call("/purchases/${purchase.text("id")}",cookie=cookie))["purchase"].record()
            assertEquals("submitted",saved["status"]);assertEquals(.1315,saved.number("couponRate"));assertEquals(40,saved.strings("couponDates").size)
            assertEquals(purchase.number("faceValue"),saved.number("faceValue"));assertEquals(11000.0,saved.number("feesPaid"))
            val document=data(call("/documents",cookie=cookie)).records("documents").single()
            assertEquals(data(complete)["documentId"],document["id"])
        }
        val download=http.send(HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds/documents/${data(complete).text("documentId")}"))
            .header("Cookie",other).GET().build(),HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200,download.statusCode());assertArrayEquals(bytes,download.body())
        assertEquals(200,part(0,"c".repeat(32),owner).statusCode())
        val duplicate=part(1,"c".repeat(32),owner);assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(true,data(duplicate)["duplicate"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        for(cookie in listOf(owner,other)) assertEquals(1,data(call("/notifications",cookie=cookie)).records("notifications").count { it.text("stage")=="issuance" })
    }

    @Test fun `public contributions are globally reused while identical personal PDFs remain owner private`() {
        val (_,a)=user();val (contributor,b)=user()
        val one=data(upload(a)).text("documentId");val two=data(upload(b)).text("documentId")
        assertNotEquals(one,two)
        assertEquals(404,call("/documents/$one",cookie=b).statusCode())
        assertEquals(404,call("/documents/$two",cookie=a).statusCode())
        assertEquals("private",data(call("/documents",cookie=a)).records("documents").single()["visibility"])
        val issue=json.read(javaClass.getResourceAsStream("/bnr-issuance.json")!!.bufferedReader().use { it.readText() })
        val active=bond("active")+mapOf("bondName" to issue["bondName"],"isin" to issue["isin"],"tenorYears" to 20,
            "maturityDate" to issue["maturityDate"],"couponRate" to .1315)
        val original=data(call("/purchases","POST",active,a))["purchase"].record()
        fun publish(cookie: String,terms: Record=issue)=call("/documents","POST",mapOf("uploadId" to "f".repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic public report\n%%EOF".toByteArray()),
            "metadata" to mapOf("visibility" to "shared","category" to "Bond issuance","documentDate" to issue["issuanceDate"],"label" to "Public BNR report",
                "instrumentName" to issue["bondName"],"issuer" to "Government of Rwanda","issuance" to terms)),cookie)
        val published=publish(b);assertEquals(200,published.statusCode(),published.body())
        val id=data(published).text("documentId")
        val repeated=publish(a);assertEquals(200,repeated.statusCode(),repeated.body())
        assertEquals(true,data(repeated)["duplicate"]);assertEquals(id,data(repeated)["documentId"])
        val saved=data(call("/purchases",cookie=a)).records("purchases").single()
        assertEquals(id,saved["issuanceDocumentId"]);assertEquals("active",saved["status"])
        assertEquals(original["faceValue"],saved["faceValue"]);assertEquals(original["couponRate"],saved["couponRate"])
        assertTrue(saved.text("confirmationDocumentId").isBlank())
        val notice=data(call("/notifications",cookie=a)).records("notifications").single { it.text("stage")=="issuance" }
        assertEquals("documents",notice["kind"]);assertEquals(id,notice["documentId"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(2,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(400,publish(b,issue+mapOf("faceValue" to 1200000)).statusCode())
        assertEquals(409,publish(b,issue+mapOf("couponRate" to .15)).statusCode())
        assertEquals(1,data(call("/notifications",cookie=a)).records("notifications").count { it.text("stage")=="issuance" })
        val shared=data(call("/documents",cookie=b)).records("documents").single { it.text("id")==id }
        assertEquals("shared",shared["visibility"]);assertFalse(shared.containsKey("_publishedBy"))
        assertEquals(contributor,db.queryForObject("SELECT metadata->>'_publishedBy' FROM bond_issuance_documents WHERE id=?::uuid",String::class.java,id))
    }

    @Test fun `issuance uploads are shared idempotent and guarded against conflicting terms`() {
        val cookie=login()
        val issue=json.read(javaClass.getResourceAsStream("/bnr-issuance.json")!!.bufferedReader().use { it.readText() })
        fun send(id: Char, terms: Record=issue, token: String=cookie)=call("/documents","POST",mapOf(
            "uploadId" to id.toString().repeat(32),"count" to 1,"index" to 0,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic $id\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Bond issuance","label" to "Bond issuance results","instrumentName" to issue["bondName"],"issuer" to "Government of Rwanda","documentDate" to "2026-10-21","issuance" to terms)),token)
        // Different bytes and concurrent owner sessions still leave a single canonical report.
        val concurrentUser=login()
        val gate=java.util.concurrent.CountDownLatch(1)
        val first=java.util.concurrent.CompletableFuture.supplyAsync { gate.await();send('a') }
        val second=java.util.concurrent.CompletableFuture.supplyAsync { gate.await();send('b',token=concurrentUser) }
        gate.countDown()
        val a=first.get();val b=second.get()
        assertEquals(200,a.statusCode(),a.body());assertEquals(200,b.statusCode(),b.body())
        assertEquals(data(a)["documentId"],data(b)["documentId"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
        val docs=data(call("/documents",cookie=cookie)).records("documents")
        val saved=docs.single()["issuance"].record()
        assertEquals("RWBO20Y000686/MN",saved["isin"])
        assertEquals(40,saved.strings("couponDates").size)
        assertEquals(409,send('c',issue+mapOf("couponRate" to .15)).statusCode())
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(200,send('d',issue+mapOf("settlementDate" to "2026-11-23")).statusCode()) // reopening
        val (_,other)=user()
        assertEquals(2,data(call("/documents",cookie=other)).records("documents").size)
        val otherUpload=send('e',token=other)
        assertEquals(400,otherUpload.statusCode(),otherUpload.body()) // Explicit sharing consent is required for contributors.
        assertEquals(200,call("/documents/${data(a)["documentId"]}",cookie=other).statusCode())
        assertEquals(401,call("/documents/${data(a)["documentId"]}").statusCode())
        assertEquals(2,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(400,send('f',issue+mapOf("couponDates" to listOf("2047-01-01"))).statusCode())
        assertEquals(400,send('f',issue+mapOf("amountSold" to -1)).statusCode())
    }
    @Test fun `statement evidence retries manual corrections and account isolation preserve one financial event`() {
        val (owner,cookie)=user();val (_,other)=user()
        val bytes="%PDF-1.7\nsynthetic reconciliation source\n%%EOF".toByteArray()
        val source=call("/documents","POST",mapOf("uploadId" to "f".repeat(32),"index" to 0,"count" to 1,"content" to Base64.getEncoder().encodeToString(bytes),
            "metadata" to mapOf("category" to "Statement","documentDate" to "2026-10-31","label" to "Synthetic statement","instrumentName" to "Investment account statement","issuer" to "BK Capital")),cookie)
        assertEquals(200,source.statusCode(),source.body());val documentId=data(source).text("documentId")
        assertEquals(201,call("/equities","POST",equity(),cookie).statusCode())
        val share=mapOf("kind" to "equity","date" to "2026-09-24","amount" to 91100,"title" to "IMR","currency" to "RWF","broker" to "BK Capital","ticker" to "IMR","contractNote" to "20260004454#01","shares" to 1000,"pricePerShare" to 90,"rowNumber" to 1)
        val movement=mapOf("kind" to "fee","date" to "2026-09-24","amount" to 50,"title" to "Statement fee","currency" to "RWF","broker" to "BK Capital","direction" to "debit","rowNumber" to 2)
        val payload=mapOf("documentId" to documentId,"items" to listOf(share),"movements" to listOf(movement))
        assertEquals(400,call("/statement-items","POST",payload+mapOf("movements" to "not a list"),cookie).statusCode())
        assertEquals(400,call("/statement-items","POST",payload+mapOf("documentId" to 123),cookie).statusCode())
        repeat(2) {
            val response=call("/statement-items","POST",payload,cookie);assertEquals(200,response.statusCode(),response.body())
            assertEquals("matched",data(response).records("rows").first()["reconciliationStatus"])
            assertEquals("evidence-only",data(response).records("rows").last()["reconciliationStatus"])
        }
        assertEquals(2,db.queryForObject("SELECT count(*) FROM bond_statement_items WHERE owner_id=?",Int::class.java,owner))
        assertEquals(2,db.queryForObject("SELECT count(*) FROM bond_statement_sources WHERE owner_id=?",Int::class.java,owner))
        assertEquals(1,data(call("/equities",cookie=cookie)).records("holdings").size)
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
        assertEquals(404,call("/statement-items?documentId=$documentId",cookie=other).statusCode())
        val owned=data(call("/statement-items?documentId=$documentId",cookie=cookie)).records("items")
        assertEquals(documentId,owned.first().records("sources").single()["documentId"])
        assertEquals(String(bytes),call("/documents/$documentId",cookie=cookie).body())

        val purchase=data(call("/purchases","POST",bond("active"),cookie))["purchase"].record()
        val debit=mapOf("kind" to "bond","date" to "2026-10-26","amount" to 1200000,"title" to "Bond Cost","currency" to "RWF","broker" to "BK Capital","rowNumber" to 3)
        val pending=call("/statement-items","POST",mapOf("documentId" to documentId,"items" to listOf(debit)),cookie)
        val row=data(pending).records("rows").single();val id=row.text("id")
        assertEquals("review-required",row["reconciliationStatus"])
        val decision=mapOf("action" to "link","purchaseId" to purchase.text("id"),"reason" to "Verified original allocation and statement","expectedDecisionAt" to "")
        repeat(2) { val response=call("/statement-items/$id/resolve","POST",decision,cookie);assertEquals(200,response.statusCode(),response.body()) }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_statement_decisions WHERE owner_id=?",Int::class.java,owner))
        assertEquals(404,call("/statement-items/$id/resolve","POST",decision,other).statusCode())
        val matched=data(call("/statement-items?documentId=$documentId",cookie=cookie)).records("items").single { it.text("id")==id }
        assertEquals("manual",matched["matchMethod"])
        assertEquals(200,call("/purchases/${purchase.text("id")}","PUT",bond("active")+mapOf("faceValue" to 1300000),cookie).statusCode())
        val changed=data(call("/statement-items?documentId=$documentId",cookie=cookie)).records("items").single { it.text("id")==id }
        assertEquals("review-required",changed["reconciliationStatus"])
        assertEquals(200,call("/purchases/${purchase.text("id")}","PUT",bond("active"),cookie).statusCode())
        val at=matched.records("decisions").last().text("at")
        assertEquals(200,call("/statement-items/$id/resolve","POST",mapOf("action" to "clear","reason" to "Correcting this earlier association","expectedDecisionAt" to at),cookie).statusCode())
        assertEquals(409,call("/statement-items/$id/resolve","POST",decision+mapOf("reason" to "A stale different decision"),cookie).statusCode())
        val corrected=data(call("/statement-items?documentId=$documentId",cookie=cookie)).records("items").single { it.text("id")==id }
        assertEquals(2,corrected.records("decisions").size)
        assertEquals("review-required",corrected["reconciliationStatus"])
        assertEquals(1,data(call("/purchases",cookie=cookie)).records("purchases").size)
    }


    @Test fun `a retained legacy bond result can confirm restore and deduplicate without another upload`() {
        val (_,a)=user();val (_,b)=user()
        val canonical=data(upload(a)).text("documentId")
        val alias="legacy-bond-result"
        db.update("UPDATE bond_uploaded_documents SET legacy_id=?,metadata=jsonb_set(metadata,'{category}','\"Bond result\"') WHERE id=?::uuid",alias,canonical)
        assertEquals(alias,data(call("/documents",cookie=a)).records("documents").single()["id"])
        assertEquals(200,call("/documents/$alias",cookie=a).statusCode())
        val input=bond("active")+mapOf("confirmationDocumentId" to alias)
        val first=call("/purchases","POST",input,a)
        assertEquals(201,first.statusCode(),first.body())
        val firstPurchase=data(first)["purchase"].record()
        assertEquals(alias,firstPurchase["confirmationDocumentId"])
        val repeated=call("/purchases","POST",input,a);assertEquals(201,repeated.statusCode(),repeated.body())
        assertEquals(firstPurchase["id"],data(repeated)["purchase"].record()["id"])
        assertEquals(200,call("/purchases/${firstPurchase.text("id")}","DELETE",cookie=a).statusCode())
        val restored=call("/purchases","POST",input,a);assertEquals(201,restored.statusCode(),restored.body())
        assertNotEquals(firstPurchase["id"],data(restored)["purchase"].record()["id"])
        assertEquals(1,data(call("/purchases",cookie=a)).records("purchases").size)
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(400,call("/purchases","POST",input,b).statusCode())
        assertTrue(data(call("/purchases",cookie=b)).records("purchases").isEmpty())
        val byCanonical=call("/purchases","POST",input+mapOf("confirmationDocumentId" to canonical),a)
        assertEquals(201,byCanonical.statusCode(),byCanonical.body())
        assertEquals(data(restored)["purchase"].record()["id"],data(byCanonical)["purchase"].record()["id"])
        db.update("UPDATE bond_uploaded_documents SET legacy_id=NULL WHERE id=?::uuid",canonical)
        assertEquals(400,call("/purchases","POST",input+mapOf("confirmationDocumentId" to canonical),a).statusCode()) // Old category requires a migrated legacy row.
        db.update("UPDATE bond_uploaded_documents SET legacy_id=?,metadata=jsonb_set(metadata,'{category}',?::jsonb) WHERE id=?::uuid",alias,json.write("Portfolio statement"),canonical)
        assertEquals(400,call("/purchases","POST",input,a).statusCode()) // An owned statement is not personal allocation proof.
        assertEquals(1,data(call("/purchases",cookie=a)).records("purchases").size)
    }

    @Test fun `a deleted bond can be recreated from its retained owned PDF without storing another file`() {
        val (_,cookie)=user();val proof=data(upload(cookie)).text("documentId")
        val input=bond("active")+mapOf("confirmationDocumentId" to proof)
        val first=call("/purchases","POST",input,cookie);assertEquals(201,first.statusCode(),first.body())
        val old=data(first)["purchase"].record().text("id")
        assertEquals(200,call("/purchases/$old","DELETE",cookie=cookie).statusCode())
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
        assertEquals(200,call("/documents/$proof",cookie=cookie).statusCode())
        val restored=call("/purchases","POST",input,cookie);assertEquals(201,restored.statusCode(),restored.body())
        val id=data(restored)["purchase"].record().text("id");assertNotEquals(old,id)
        val repeated=call("/purchases","POST",input,cookie);assertEquals(201,repeated.statusCode(),repeated.body())
        assertEquals(id,data(repeated)["purchase"].record()["id"])
        assertEquals(1,data(call("/purchases",cookie=cookie)).records("purchases").size)
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
    }

    @Test fun `private confirmations share only security coupons and conflicting contributors never choose a rate`() {
        val (_,a)=user();val (_,b)=user()
        val proof=data(upload(a)).text("documentId")
        val dates=listOf("2027-04-23","2031-10-23")
        val input=bond("active")+mapOf("confirmationDocumentId" to proof,"couponDates" to dates,"firstCouponDate" to dates.first(),
            "scheduleConfidence" to "confirmed","accountReference" to "SECRET-ACCOUNT","notes" to "SECRET-NOTES","broker" to "SECRET-BROKER")
        val saved=call("/purchases","POST",input,a);assertEquals(201,saved.statusCode(),saved.body())
        db.update("UPDATE bond_security_coupon_terms SET terms=terms||?::jsonb WHERE isin='RWTEST123456'",json.write(mapOf("privateMarker" to "SECRET-EXTRA","ownerId" to "SECRET-OWNER")))
        val response=call("/coupon-terms",cookie=b);assertEquals(200,response.statusCode(),response.body())
        val public=data(response).records("terms").single { it.text("isin")=="RWTEST123456" }
        assertEquals(.12,public.number("couponRate"));assertEquals(dates,public.strings("couponDates"))
        assertEquals("document-extracted",public["source"])
        assertEquals(setOf("isin","issuer","currency","instrumentType","maturityDate","couponRate","couponFrequency","tenorYears","couponDates","source"),public.keys)
        assertFalse(response.body().contains("SECRET"));assertFalse(response.body().contains(proof))
        assertEquals(401,call("/coupon-terms").statusCode())
        assertEquals(404,call("/documents/$proof",cookie=b).statusCode())
        assertTrue(data(call("/documents",cookie=b)).records("documents").isEmpty())
        val proofB=data(upload(b)).text("documentId")
        val conflict=call("/purchases","POST",input+mapOf("confirmationDocumentId" to proofB,"couponRate" to .13),b)
        assertEquals(201,conflict.statusCode(),conflict.body())
        assertTrue(data(call("/coupon-terms",cookie=b)).records("terms").none { it.text("isin")=="RWTEST123456" })
        assertEquals(.12,data(call("/purchases",cookie=a)).records("purchases").single().number("couponRate"))
        assertEquals(.13,data(call("/purchases",cookie=b)).records("purchases").single().number("couponRate"))
        // An established public instrument can resolve the display source without exposing the private records.
        val official=input+mapOf("isin" to "RWTEST123456","couponRate" to .12)
        db.update("INSERT INTO bond_instruments(id,isin,settlement_date,terms) VALUES ('issuance-synthetic-authority','RWTEST123456','2026-10-23',?::jsonb)",json.write(official))
        val resolved=data(call("/coupon-terms",cookie=b)).records("terms").single { it.text("isin")=="RWTEST123456" }
        assertEquals(.12,resolved.number("couponRate"));assertEquals("published",resolved["source"])
        assertFalse(json.write(resolved).contains("SECRET"))
    }

    @Test fun `scanned duplicate proof preserves confirmed schedule and existing financial record`() {
        val (_,cookie)=user()
        val dates=listOf("2027-04-23","2027-10-23","2031-10-23")
        val input=bond("active")+mapOf("couponDates" to dates,"firstCouponDate" to dates.first(),"scheduleConfidence" to "confirmed")
        val original=data(call("/purchases","POST",input,cookie))["purchase"].record()
        val proof=data(upload(cookie)).text("documentId")
        repeat(2) {
            val response=call("/purchases","POST",input+mapOf("scheduleConfidence" to "estimated","confirmationDocumentId" to proof),cookie)
            assertEquals(201,response.statusCode(),response.body())
            val saved=data(response)["purchase"].record()
            assertEquals(original["id"],saved["id"])
            assertEquals("confirmed",saved["scheduleConfidence"])
            assertEquals(original["faceValue"],saved["faceValue"])
            assertEquals(original["couponDates"],saved["couponDates"])
            assertEquals(proof,saved["confirmationDocumentId"])
        }
        assertEquals(1,data(call("/purchases",cookie=cookie)).records("purchases").size)
        assertEquals(409,call("/purchases","POST",input+mapOf("scheduleConfidence" to "estimated","confirmationDocumentId" to proof,"feesPaid" to 12000),cookie).statusCode())
    }

    @Test fun `legacy investments gain owned evidence without duplicates or financial changes`() {
        val (_,a)=user(); val (_,b)=user()
        val original=data(call("/purchases","POST",bond("active"),a))["purchase"].record()
        val publicId=db.queryForObject("INSERT INTO bond_issuance_documents(issue_key,sha256,content,metadata) VALUES ('synthetic-legacy-auction',repeat('a',64),'JVBERi0=',?::jsonb) RETURNING id::text",String::class.java,
            json.write(mapOf("issuance" to mapOf("isin" to "RWTEST123456","settlementDate" to "2026-10-23","maturityDate" to "2031-10-23","couponRate" to .12))))
        val withPublicEvidence=data(call("/purchases",cookie=a)).records("purchases").single()
        assertEquals(publicId,withPublicEvidence["issuanceDocumentId"])
        assertTrue(withPublicEvidence.text("confirmationDocumentId").isBlank())
        assertEquals(original["faceValue"],withPublicEvidence["faceValue"])
        val proof=data(upload(a)).text("documentId")
        repeat(2) {
            val linked=call("/purchases","POST",bond("active")+mapOf("confirmationDocumentId" to proof),a)
            assertEquals(201,linked.statusCode(),linked.body())
            assertEquals(original["id"],data(linked)["purchase"].record()["id"])
        }
        assertEquals(1,data(call("/purchases",cookie=a)).records("purchases").size)
        assertEquals(409,call("/purchases","POST",bond("active")+mapOf("confirmationDocumentId" to proof,"feesPaid" to 12000),a).statusCode())
        assertEquals(400,call("/purchases","POST",bond("active")+mapOf("confirmationDocumentId" to proof),b).statusCode())
        val oldShare=data(call("/equities","POST",equity(),a))["holding"].record()
        val source=call("/documents","POST",mapOf("uploadId" to "c".repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic legacy contract\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Share contract","documentDate" to "2026-09-24","label" to "Legacy contract","instrumentName" to "Synthetic security","issuer" to "BK Capital")),a)
        assertEquals(200,source.statusCode(),source.body())
        val contract=data(source).text("documentId")
        repeat(2) {
            val linked=call("/equities","POST",equity()+mapOf("contractDocumentId" to contract),a)
            assertEquals(201,linked.statusCode(),linked.body())
            val saved=data(linked)["holding"].record()
            assertEquals(oldShare["id"],saved["id"]); assertEquals(contract,saved["contractDocumentId"])
            assertEquals(oldShare["createdAt"],saved["createdAt"])
        }
        assertEquals(1,data(call("/equities",cookie=a)).records("holdings").size)
        assertEquals(409,call("/equities","POST",equity()+mapOf("contractDocumentId" to contract,"broker" to "Other broker"),a).statusCode())
        assertEquals(400,call("/equities","POST",equity()+mapOf("contractDocumentId" to contract),b).statusCode())
    }

    @Test fun `equity imports preserve their private contract PDF and reject another account source`() {
        val (_,a)=user();val (_,b)=user()
        val source=call("/documents","POST",mapOf("uploadId" to "a".repeat(32),"index" to 0,"count" to 1,"content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic share contract\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Share contract","documentDate" to "2026-09-24","label" to "Synthetic share contract","instrumentName" to "Synthetic security","issuer" to "BK Capital")),a)
        assertEquals(200,source.statusCode(),source.body())
        val id=data(source).text("documentId")
        val created=call("/equities","POST",equity()+mapOf("contractDocumentId" to id),a)
        assertEquals(201,created.statusCode(),created.body())
        assertEquals(id,data(created)["holding"].record()["contractDocumentId"])
        assertEquals(400,call("/equities","POST",equity()+mapOf("contractDocumentId" to id),b).statusCode())
        assertTrue(data(call("/equities",cookie=b)).records("holdings").isEmpty())
    }

    @Test fun `reimporting a legacy reminder attaches its source once without duplicating it`() {
        val (owner,cookie)=user()
        val item=mapOf("kind" to "bond","date" to "2026-10-26","amount" to 1200000,"title" to "Bond Cost","currency" to "RWF","broker" to "BK Capital")
        val legacy=data(call("/statement-items","POST",mapOf("items" to listOf(item)),cookie)).records("rows").single().text("id")
        val source=call("/documents","POST",mapOf("uploadId" to "a".repeat(32),"index" to 0,"count" to 1,"content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic legacy statement\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Statement","documentDate" to "2026-10-31","label" to "Statement","instrumentName" to "Investment statement","issuer" to "BK Capital")),cookie)
        val id=data(source).text("documentId")
        repeat(2) {
            val response=call("/statement-items","POST",mapOf("documentId" to id,"items" to listOf(item+mapOf("rowNumber" to 1))),cookie)
            assertEquals(200,response.statusCode(),response.body())
            assertEquals(legacy,data(response).records("rows").single()["id"])
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_statement_items WHERE owner_id=?",Int::class.java,owner))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_statement_sources WHERE owner_id=?",Int::class.java,owner))
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
    }

    @Test fun `statement bond creation reuses independent terms is atomic and refuses duplicate or uncertain purchases`() {
        val (owner,cookie)=user();val (_,other)=user()
        fun source(uploadId: Char,extra: String="") = data(call("/documents","POST",mapOf("uploadId" to uploadId.toString().repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString(("%PDF-1.7 synthetic bond statement $extra\n%%EOF").toByteArray()),
            "metadata" to mapOf("category" to "Statement","documentDate" to "2026-09-30","label" to "Synthetic statement","instrumentName" to "Investment statement","issuer" to "BK Capital")),cookie)).text("documentId")
        val document=source('a')
        val item=mapOf("kind" to "bond","date" to "2026-07-17","amount" to 1500000,"title" to "July Bond Cost","currency" to "RWF","broker" to "BK Capital","rowNumber" to 1)
        fun reconcile(doc: String)=call("/statement-items","POST",mapOf("documentId" to doc,"items" to listOf(item)),cookie)
        val row=data(reconcile(document)).records("rows").single();val id=row.text("id")
        assertEquals("unmatched",row["reconciliationStatus"])
        val instrument=row.records("bondOptions").single()
        assertEquals("fxd2-2026-7yr",instrument["id"])
        val body=mapOf("instrumentId" to instrument["id"],"faceValue" to 1500000,"pricePercent" to 100,"accruedInterestPaid" to 0,
            "feesPaid" to 10900,"withholdingTaxRate" to .05,"confirmed" to true,"reason" to "Verified bond and allocation in source statement","expectedDecisionAt" to "")
        assertEquals(404,call("/statement-items/$id/bond","POST",body,other).statusCode())
        assertEquals(400,call("/statement-items/$id/bond","POST",body+mapOf("confirmed" to false),cookie).statusCode())
        assertEquals(400,call("/statement-items/$id/bond","POST",body+mapOf("instrumentId" to "fxd3-2026-10yr"),cookie).statusCode())
        assertEquals(400,call("/statement-items/$id/bond","POST",body-"feesPaid",cookie).statusCode())
        assertEquals(409,call("/statement-items/$id/bond","POST",body+mapOf("faceValue" to 1600000),cookie).statusCode())
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
        repeat(2) { val result=call("/statement-items/$id/bond","POST",body,cookie);assertEquals(200,result.statusCode(),result.body());assertEquals("matched",data(result).records("rows").single()["reconciliationStatus"]) }
        val purchase=data(call("/purchases",cookie=cookie)).records("purchases").single()
        assertEquals(instrument["id"],purchase["instrumentId"])
        assertEquals(document,purchase["statementDocumentId"])
        assertEquals(1500000.0,purchase.number("faceValue"));assertEquals(1510900.0,purchase.number("amountInvested"))
        assertEquals(.115,purchase.number("couponRate"));assertEquals(instrument["couponDates"],purchase["couponDates"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_statement_decisions WHERE owner_id=?",Int::class.java,owner))
        assertEquals(409,call("/statement-items/$id/bond","POST",body+mapOf("feesPaid" to 11000),cookie).statusCode())
        val repeated=data(reconcile(document)).records("rows").single();assertEquals("matched",repeated["reconciliationStatus"])
        val overlapping=data(reconcile(source('b',"overlapping period"))).records("rows").single()
        assertEquals("review-required",overlapping["reconciliationStatus"])
        assertEquals(409,call("/statement-items/${overlapping.text("id")}/bond","POST",body,cookie).statusCode())
        assertEquals(1,data(call("/purchases",cookie=cookie)).records("purchases").size)
        assertEquals(2,db.queryForObject("SELECT count(*) FROM bond_instruments WHERE id LIKE 'fxd%'",Int::class.java))
    }

    @Test fun `statement without original source cannot create a financial holding`() {
        val (_,cookie)=user()
        val item=mapOf("kind" to "bond","date" to "2026-07-17","amount" to 1500000,"title" to "July Bond Cost","currency" to "RWF","broker" to "BK Capital")
        val row=data(call("/statement-items","POST",mapOf("items" to listOf(item)),cookie)).records("rows").single()
        assertTrue(row.records("bondOptions").isEmpty())
        assertEquals(400,call("/statement-items/${row.text("id")}/bond","POST",mapOf("confirmed" to true),cookie).statusCode())
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
    }

    @Test fun `shared wrapped statement parser output is accepted without creating or duplicating holdings`() {
        val (owner,cookie)=user()
        val parsed=javaClass.getResourceAsStream("/bk-statement-wrapped.json")!!.bufferedReader().use { json.read(it.readText()) }
        val uploaded=call("/documents","POST",mapOf("uploadId" to "c".repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic parser output source\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Statement","documentDate" to parsed["toDate"],"label" to "Synthetic wrapped statement","instrumentName" to "Investment statement","issuer" to "BK Capital")),cookie)
        assertEquals(200,uploaded.statusCode(),uploaded.body())
        val document=data(uploaded).text("documentId")
        fun rows(key: String)=parsed.records(key).map { it+mapOf("currency" to parsed["currency"],"broker" to parsed["broker"]) }
        val input=mapOf("documentId" to document,"items" to rows("rows"),"movements" to rows("movements"))
        repeat(2) {
            val result=call("/statement-items","POST",input,cookie)
            assertEquals(200,result.statusCode(),result.body())
            assertEquals(7,data(result).records("rows").size)
            assertEquals(3,data(result).records("rows").count { it.text("reconciliationStatus")=="evidence-only" })
        }
        assertEquals(7,db.queryForObject("SELECT count(*) FROM bond_statement_items WHERE owner_id=?",Int::class.java,owner))
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
        assertTrue(data(call("/equities",cookie=cookie)).records("holdings").isEmpty())
    }

    @Test fun `a different applied amount and optional ISIN suffix cannot bypass pending purchase duplicate protection`() {
        val (_,cookie)=user()
        val document=data(call("/documents","POST",mapOf("uploadId" to "d".repeat(32),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic pending duplicate source\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Statement","documentDate" to "2026-09-30","label" to "Synthetic","instrumentName" to "Investment statement","issuer" to "BK Capital")),cookie)).text("documentId")
        val item=mapOf("kind" to "bond","date" to "2026-07-17","amount" to 1500000,"title" to "July Bond Cost","currency" to "RWF","broker" to "BK Capital","rowNumber" to 1)
        val row=data(call("/statement-items","POST",mapOf("documentId" to document,"items" to listOf(item)),cookie)).records("rows").single()
        val instrument=row.records("bondOptions").single()
        val pending=instrument+mapOf("purchaseDate" to instrument.text("settlementDate"),"status" to "submitted","broker" to "BK Capital",
            "isin" to instrument.text("isin").removeSuffix("/MN"),"faceValue" to 1600000,"accruedInterestPaid" to 0,"feesPaid" to 0,"withholdingTaxRate" to .05)
        val saved=call("/purchases","POST",pending,cookie);assertEquals(201,saved.statusCode(),saved.body())
        val body=mapOf("instrumentId" to instrument["id"],"faceValue" to 1500000,"pricePercent" to 100,"accruedInterestPaid" to 0,"feesPaid" to 10900,
            "withholdingTaxRate" to .05,"confirmed" to true,"reason" to "Verified allocation differs from application","expectedDecisionAt" to "")
        assertEquals(409,call("/statement-items/${row.text("id")}/bond","POST",body,cookie).statusCode())
        val purchaseId=data(saved)["purchase"].record().text("id")
        assertEquals(200,call("/purchases/$purchaseId","PUT",pending+mapOf("isin" to ""),cookie).statusCode())
        assertEquals(409,call("/statement-items/${row.text("id")}/bond","POST",body,cookie).statusCode())
        val purchases=data(call("/purchases",cookie=cookie)).records("purchases")
        assertEquals(1,purchases.size);assertEquals("submitted",purchases.single()["status"])
    }

    @Test fun `security activity links the exact notification device and is isolated per account`() {
        val (owner,a)=user();val (_,b)=user()
        val first=newId();val second=newId()
        lifecycle.signIn(owner,first,"ios");lifecycle.signIn(owner,second,"android")
        val notification=data(call("/notifications",cookie=a)).records("notifications").single { it.text("kind")=="security" }
        val id=notification.text("id")
        val third=newId();lifecycle.signIn(owner,third,"ios")
        val response=call("/notifications/sign-in-activity?notificationId=$id",cookie=a)
        assertEquals(200,response.statusCode(),response.body())
        val activity=data(response);assertEquals(second,activity["highlightDeviceId"])
        assertEquals(setOf(first,second,third),activity.records("devices").map { it.text("deviceId") }.toSet())
        assertEquals(second,activity.records("devices").first().text("deviceId"))
        assertTrue(activity.records("devices").all { it.keys==setOf("deviceId","platform","firstSeen","lastSeen") })
        assertEquals(404,call("/notifications/sign-in-activity?notificationId=$id",cookie=b).statusCode())
        assertTrue(data(call("/notifications/sign-in-activity",cookie=b)).records("devices").isEmpty())
        assertEquals(400,call("/notifications/sign-in-activity?notificationId=invalid",cookie=a).statusCode())
        assertEquals(401,call("/notifications/sign-in-activity").statusCode())
    }

    private fun guestItem(source: String="guest:bond:synthetic-one",kind: String="bond",record: Record=bond("active"),account: String="owner",docs: List<String> = emptyList()): Record =
        mapOf("accountId" to account,"confirmed" to true,"sourceId" to source,"kind" to kind,"record" to record,"documentIds" to docs)

    @Test fun `guest migration requires authentication explicit confirmation and the current account`() {
        val body=guestItem()
        assertEquals(401,call("/guest-migration/items","POST",body).statusCode())
        val cookie=login()
        assertEquals(400,call("/guest-migration/items","POST",body+mapOf("confirmed" to false),cookie).statusCode())
        assertEquals(403,call("/guest-migration/items","POST",body+mapOf("accountId" to "another-account"),cookie).statusCode())
        assertEquals(400,call("/guest-migration/items","POST",body+mapOf("sourceId" to "sample:bond"),cookie).statusCode())
        assertEquals(400,call("/guest-migration/items","POST",body+mapOf("record" to (bond("active")+mapOf("ownerId" to "another-account"))),cookie).statusCode())
        assertEquals(400,call("/guest-migration/items","POST",body+mapOf("record" to (bond("active")+mapOf("confirmationDocumentId" to newId()))),cookie).statusCode())
        assertEquals(403,call("/guest-migration/status?accountId=another-account",cookie=cookie).statusCode())
        assertTrue(data(call("/guest-migration/status?accountId=owner",cookie=cookie)).records("items").isEmpty())
        assertTrue(data(call("/purchases",cookie=cookie)).records("purchases").isEmpty())
    }
    @Test fun `guest migration retries are atomic and exact existing investments are matched without replacing notes`() {
        val cookie=login();val body=guestItem(record=bond("active")+mapOf("notes" to "original private note"))
        val first=call("/guest-migration/items","POST",body,cookie);assertEquals(200,first.statusCode(),first.body())
        val again=call("/guest-migration/items","POST",body,cookie);assertEquals(200,again.statusCode(),again.body())
        assertEquals(data(first)["targetId"],data(again)["targetId"]);assertEquals("already-transferred",data(again)["status"])
        val matched=call("/guest-migration/items","POST",guestItem(source="guest:bond:second-source",record=bond("active")+mapOf("notes" to "do not overwrite")),cookie)
        assertEquals(200,matched.statusCode(),matched.body());assertEquals("matched",data(matched)["status"])
        val rows=data(call("/purchases",cookie=cookie)).records("purchases");assertEquals(1,rows.size);assertEquals("original private note",rows.single()["notes"])
        assertEquals(409,call("/guest-migration/items","POST",body+mapOf("record" to (bond("active")+mapOf("feesPaid" to 999))),cookie).statusCode())
        assertEquals(409,call("/guest-migration/items","POST",guestItem(source="guest:bond:collision",record=bond("active")+mapOf("isin" to "RWOTHER12345")),cookie).statusCode())
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
        call("/purchases/${data(first).text("targetId")}","DELETE",cookie=cookie)
        assertEquals(409,call("/guest-migration/items","POST",body,cookie).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
    }
    @Test fun `guest migration equity retries and concurrent submissions cannot duplicate lots`() {
        val cookie=login();val body=guestItem("guest:share:synthetic-equity","equity",equity()+mapOf("notes" to "keep local note"))
        val executor=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val jobs=(1..2).map { executor.submit<HttpResponse<String>> { call("/guest-migration/items","POST",body,cookie) } }
            val responses=jobs.map { it.get(20,java.util.concurrent.TimeUnit.SECONDS) }
            responses.forEach { assertEquals(200,it.statusCode(),it.body()) }
            assertEquals(data(responses[0])["targetId"],data(responses[1])["targetId"])
        } finally { executor.shutdownNow() }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM equity_purchases",Int::class.java))
        assertEquals("keep local note",data(call("/equities",cookie=cookie)).records("holdings").single()["notes"])
    }
    @Test fun `guest migration only uploads private selected originals with account bound chunk retries`() {
        val cookie=login();val bytes="%PDF-1.7\nprivate synthetic migration\n%%EOF".toByteArray()
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val metadata=mapOf("category" to "Bond confirmation","label" to "Bond confirmation","instrumentName" to "","issuer" to "","documentDate" to "2026-10-23")
        val body=mapOf("accountId" to "owner","confirmed" to true,"sourceId" to "guest:document:synthetic-doc","sha256" to digest,"metadata" to metadata,
            "uploadId" to "b".repeat(32),"index" to 0,"count" to 1,"content" to Base64.getEncoder().encodeToString(bytes))
        val first=call("/guest-migration/documents","POST",body,cookie);assertEquals(200,first.statusCode(),first.body())
        val again=call("/guest-migration/documents","POST",body,cookie);assertEquals(data(first)["documentId"],data(again)["documentId"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals("2026-10-23", data(call("/guest-migration/status?accountId=owner",cookie=cookie)).records("items").single()["documentDate"])
        assertEquals(400,call("/guest-migration/documents","POST",body+mapOf("sourceId" to "guest:document:public-attempt","metadata" to (metadata+mapOf("category" to "Bond issuance","label" to "Bond issuance"))),cookie).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        val (otherId,other)=user()
        assertEquals(403,call("/guest-migration/documents","POST",body,other).statusCode())
        assertEquals(400,call("/guest-migration/items","POST",guestItem(account=otherId,docs=listOf(data(first).text("documentId"))),other).statusCode())
        val saved=call("/guest-migration/items","POST",guestItem(docs=listOf(data(first).text("documentId"))),cookie)
        assertEquals(200,saved.statusCode(),saved.body())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_security_coupon_terms",Int::class.java))
    }
    @Test fun `guest migration preserves receipt method and never overwrites a conflicting account receipt`() {
        val cookie=login();val terms=bond("active")+mapOf("purchaseDate" to "2025-01-01","settlementDate" to "2025-01-02","maturityDate" to "2030-01-01","couponDates" to listOf("2025-07-01","2026-01-01","2030-01-01"))
        val parent=call("/guest-migration/items","POST",guestItem(record=terms),cookie);assertEquals(200,parent.statusCode(),parent.body())
        val raw=mapOf("parentSourceId" to "guest:bond:synthetic-one","dueDate" to "2026-01-01","amount" to 68400,"received" to true,"method" to "automatic","currency" to "RWF","recordedAt" to "2026-01-01T12:00:00Z")
        val body=guestItem("guest:receipt:synthetic-receipt","receipt",raw)
        val first=call("/guest-migration/items","POST",body,cookie);assertEquals(200,first.statusCode(),first.body())
        assertEquals(200,call("/guest-migration/items","POST",body,cookie).statusCode())
        assertEquals("automatic",data(call("/notifications/coupons",cookie=cookie)).records("receipts").single()["method"])
        assertEquals(200,call("/notifications/coupons","POST",mapOf("purchaseId" to data(parent)["targetId"],"dueDate" to "2026-01-01","received" to false),cookie).statusCode())
        assertEquals(409,call("/guest-migration/items","POST",body,cookie).statusCode())
        assertEquals(false,data(call("/notifications/coupons",cookie=cookie)).records("receipts").single()["received"])
        val (id,other)=user()
        assertEquals(409,call("/guest-migration/items","POST",body+mapOf("accountId" to id),other).statusCode())
    }
    @Test fun `guest migration acknowledgments are isolated and removed by account deletion`() {
        val (id,cookie)=user()
        val response=call("/guest-migration/items","POST",guestItem(account=id),cookie);assertEquals(200,response.statusCode(),response.body())
        assertEquals(1,data(call("/guest-migration/status?accountId=$id",cookie=cookie)).records("items").size)
        assertTrue(data(call("/guest-migration/status?accountId=owner",cookie=login())).records("items").isEmpty())
        assertEquals(200,call("/auth/account","DELETE",mapOf("password" to password),cookie).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM guest_migration_items WHERE owner_id=?",Int::class.java,id))
    }

    @Test fun `guest migration document chunks resume after an interruption and metadata conflicts fail closed`() {
        val cookie=login()
        val bytes=("%PDF-1.7\n"+"synthetic ".repeat(70000)+"\n%%EOF").toByteArray()
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val metadata=mapOf("category" to "Share contract","label" to "Share contract","instrumentName" to "","issuer" to "","documentDate" to "2026-09-24")
        val base=mapOf("accountId" to "owner","confirmed" to true,"sourceId" to "guest:document:chunked","sha256" to hash,"metadata" to metadata,"uploadId" to "c".repeat(32),"count" to 2)
        val first=base+mapOf("index" to 0,"content" to Base64.getEncoder().encodeToString(bytes.copyOfRange(0,512*1024)))
        assertEquals(200,call("/guest-migration/documents","POST",first,cookie).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(200,call("/guest-migration/documents","POST",first,cookie).statusCode())
        val last=base+mapOf("index" to 1,"content" to Base64.getEncoder().encodeToString(bytes.copyOfRange(512*1024,bytes.size)))
        val saved=call("/guest-migration/documents","POST",last,cookie);assertEquals(200,saved.statusCode(),saved.body())
        assertEquals(data(saved)["documentId"],data(call("/guest-migration/documents","POST",last,cookie))["documentId"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(409,call("/guest-migration/documents","POST",last+mapOf("metadata" to (metadata+mapOf("documentDate" to "2026-09-25"))),cookie).statusCode())
    }


    private fun applicationFormBody(uploadId: Char='a', pdf: String="%PDF-1.7\nsynthetic blank application\n%%EOF", calendar: String="2026-11-5y-new"): Record = mapOf(
        "uploadId" to uploadId.toString().repeat(32), "index" to 0, "count" to 1,
        "content" to Base64.getEncoder().encodeToString(pdf.toByteArray()),
        "metadata" to mapOf("category" to "Bond application", "calendarId" to calendar,
            "label" to "Blank application", "documentDate" to "2026-11-11", "instrumentName" to "Five-year bond", "issuer" to "BNR"))

    @Test fun `application form uploads require the actual owner on every chunk`() {
        val (_, invited)=user()
        val body=applicationFormBody()
        assertEquals(401,call("/documents","POST",body).statusCode())
        assertEquals(403,call("/documents","POST",body+mapOf("isOwner" to true,"ownerId" to "owner","canPublishPublicData" to true),invited).statusCode())
        assertEquals(403,call("/documents","POST",body+mapOf("index" to 1,"count" to 2),invited).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        assertEquals(401,call("/application-forms").statusCode())
    }

    @Test fun `application form is one global PDF shared across accounts and retries`() {
        val owner=login()
        val body=applicationFormBody()
        val first=call("/documents","POST",body,owner)
        assertEquals(200,first.statusCode(),first.body())
        val id=data(first).text("documentId")
        val pool=java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val retries=listOf('b','c','d').map { part -> pool.submit<HttpResponse<String>> { call("/documents","POST",applicationFormBody(part),owner) } }
            retries.forEach { task ->
                val retry=task.get(30,java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(200,retry.statusCode(),retry.body())
                assertEquals(id,data(retry).text("documentId"))
                assertEquals(true,data(retry)["duplicate"])
            }
        } finally { pool.shutdownNow() }
        val (_, invited)=user()
        val rows=data(call("/application-forms",cookie=invited)).records("forms")
        assertEquals(listOf(id),rows.map { it.text("id") })
        assertEquals("shared",rows.single().text("visibility"))
        assertEquals("2026-11-13",rows.single()["applicationForm"].record().text("settlementDate"))
        val downloaded=call("/documents/$id",cookie=invited)
        assertEquals(200,downloaded.statusCode())
        assertEquals("%PDF-1.7\nsynthetic blank application\n%%EOF",downloaded.body())
        assertEquals(401,call("/documents/$id").statusCode())
        assertTrue(data(call("/documents",cookie=invited)).records("documents").any { it.text("id")==id })
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_uploaded_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
    }

    @Test fun `application form conflicts never overwrite a published source or duplicate its bytes`() {
        val cookie=login()
        val first=call("/documents","POST",applicationFormBody(),cookie)
        assertEquals(200,first.statusCode(),first.body())
        val id=data(first).text("documentId")
        assertEquals(409,call("/documents","POST",applicationFormBody('b',"%PDF-1.7\ndifferent form\n%%EOF"),cookie).statusCode())
        assertEquals(409,call("/documents","POST",applicationFormBody('c',calendar="2026-12-7y-reopen"),cookie).statusCode())
        assertEquals("%PDF-1.7\nsynthetic blank application\n%%EOF",call("/documents/$id",cookie=cookie).body())
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
    }

    @Test fun `application form binds to server calendar and validates PDF before publication`() {
        val cookie=login()
        assertEquals(400,call("/documents","POST",applicationFormBody(calendar="invented-issuance"),cookie).statusCode())
        assertEquals(400,call("/documents","POST",applicationFormBody(pdf="%PDF-1.7\nmissing end marker"),cookie).statusCode())
        val body=applicationFormBody()
        val spoofed=body+mapOf("metadata" to (body["metadata"].record()+mapOf("applicationForm" to mapOf("settlementDate" to "2099-01-01"),"visibility" to "private")))
        val result=call("/documents","POST",spoofed,cookie)
        assertEquals(200,result.statusCode(),result.body())
        val stored=data(call("/application-forms",cookie=cookie)).records("forms").single()
        assertEquals("2026-11-13",stored["applicationForm"].record().text("settlementDate"))
        assertEquals("shared",stored.text("visibility"))
    }

    @Test fun `application form stays hidden until the owner completes every chunk`() {
        val owner=login()
        val (_, invited)=user()
        val first=ByteArray(512*1024) { 32 }.apply { "%PDF-1.7\n".toByteArray().copyInto(this) }
        val last="\n%%EOF".toByteArray()
        val body=applicationFormBody()+mapOf("count" to 2,"content" to Base64.getEncoder().encodeToString(first))
        assertEquals(200,call("/documents","POST",body,owner).statusCode())
        assertTrue(data(call("/application-forms",cookie=invited)).records("forms").isEmpty())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
        val tail=body+mapOf("index" to 1,"content" to Base64.getEncoder().encodeToString(last))
        assertEquals(403,call("/documents","POST",tail,invited).statusCode())
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        val completed=call("/documents","POST",tail,owner)
        assertEquals(200,completed.statusCode(),completed.body())
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_document_uploads",Int::class.java))
        assertEquals(1,data(call("/application-forms",cookie=invited)).records("forms").size)
    }
    @Test fun `security device context is bounded private and snapshots the new device alert`() {
        val (owner,cookie)=user()
        lifecycle.signIn(owner,newId(),"ios")
        val device=newId()
        val context=mapOf("deviceModel" to "Google Pixel 8", "osVersion" to "Android 16", "appVersion" to "1.0 (42)", "ownerId" to "spoofed", "firstSeen" to "2099-01-01")
        assertEquals(200,call("/notifications/session-device","POST",context+mapOf("deviceId" to device,"platform" to "android"),cookie).statusCode())
        val alert=data(call("/notifications",cookie=cookie)).records("notifications").single { it.text("kind")=="security" }
        assertEquals("Google Pixel 8",alert.text("deviceModel"))
        assertEquals("Android 16",alert.text("osVersion"))
        assertTrue(java.time.Instant.parse(alert.text("signedInAt"))<=java.time.Instant.now())
        val before=data(call("/notifications/sign-in-activity",cookie=cookie)).records("devices").single { it.text("deviceId")==device }
        assertEquals("1.0 (42)",before.text("appVersion"))
        assertFalse(before.containsKey("ownerId"))
        assertFalse(before.text("firstSeen").startsWith("2099"))
        lifecycle.signIn(owner,device,"android",mapOf("deviceModel" to "x".repeat(121),"osVersion" to "bad\nvalue","appVersion" to "1.1 (43)"))
        val after=data(call("/notifications/sign-in-activity",cookie=cookie)).records("devices").single { it.text("deviceId")==device }
        assertEquals("Google Pixel 8",after.text("deviceModel"))
        assertEquals("Android 16",after.text("osVersion"))
        assertEquals("1.1 (43)",after.text("appVersion"))
        assertEquals(before.text("firstSeen"),after.text("firstSeen"))
        assertTrue(java.time.Instant.parse(after.text("lastSeen"))>=java.time.Instant.parse(before.text("lastSeen")))
        val alerts=data(call("/notifications",cookie=cookie)).records("notifications").filter { it.text("kind")=="security" }
        assertEquals(1,alerts.size)
        assertEquals("1.0 (42)",alerts.single().text("appVersion"))
        val (_,other)=user()
        assertTrue(data(call("/notifications/sign-in-activity",cookie=other)).records("devices").isEmpty())
    }

    private fun ledgerEntry(kind: String="deposit",id: String=newId()) = mapOf("id" to id,"kind" to kind,"date" to "2026-01-01","currency" to "RWF","amount" to 40000)
    @Test fun `cash ledger records are account scoped retry safe and validated`() {
        val (_,a)=user();val (_,b)=user();val body=ledgerEntry()
        assertEquals(401,call("/cash-ledger","POST",body).statusCode())
        assertEquals(200,call("/cash-ledger","POST",body,a).statusCode())
        assertEquals(200,call("/cash-ledger","POST",body,a).statusCode())
        assertEquals(409,call("/cash-ledger","POST",body+mapOf("amount" to 50000),a).statusCode())
        assertEquals(1,data(call("/cash-ledger",cookie=a)).records("entries").size)
        assertTrue(data(call("/cash-ledger",cookie=b)).records("entries").isEmpty())
        assertEquals(404,call("/cash-ledger/${body["id"]}","DELETE",cookie=b).statusCode())
        assertEquals(400,call("/cash-ledger","POST",ledgerEntry()+mapOf("date" to "2099-01-01"),a).statusCode())
        assertEquals(400,call("/cash-ledger","POST",ledgerEntry()+mapOf("amount" to -1),a).statusCode())
        assertEquals(200,call("/cash-ledger/${body["id"]}","DELETE",cookie=a).statusCode())
    }
    @Test fun `partial share sales preserve purchases and derive net proceeds cost and remaining balances`() {
        val cookie=login();val holding=data(call("/equities","POST",equity(),cookie))["holding"].record()
        val body=mapOf("id" to newId(),"kind" to "sale","holdingId" to holding["id"],"date" to "2026-10-01","currency" to "RWF","shares" to 250,"price" to 110,"fees" to 100,"tax" to 0,"realizedGain" to 999999)
        val sale=call("/cash-ledger","POST",body,cookie)
        assertEquals(200,sale.statusCode(),sale.body())
        val entry=data(sale)["entry"].record()
        assertEquals(0,entry.decimal("allocatedCost").compareTo(java.math.BigDecimal("22775")))
        assertEquals(0,entry.decimal("realizedGain").compareTo(java.math.BigDecimal("4625")))
        val saved=data(call("/equities",cookie=cookie)).records("holdings").single()
        assertEquals(1000.0,saved.number("shares"));assertEquals(750.0,saved.number("remainingShares"));assertEquals(68325.0,saved.number("remainingCost"))
        assertEquals(409,call("/cash-ledger","POST",body+mapOf("id" to newId(),"shares" to 751),cookie).statusCode())
        assertEquals(200,call("/cash-ledger","POST",body,cookie).statusCode())
        val (_,other)=user()
        assertEquals(404,call("/cash-ledger","POST",body+mapOf("id" to newId()),other).statusCode())
        assertEquals(200,call("/cash-ledger/${body["id"]}","DELETE",cookie=cookie).statusCode())
        assertEquals(1000.0,data(call("/equities",cookie=cookie)).records("holdings").single().number("remainingShares"))
    }
    @Test fun `concurrent sales cannot oversell a purchase`() {
        val cookie=login();val holding=data(call("/equities","POST",equity(),cookie))["holding"].record()
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val tasks=(1..2).map { pool.submit<Int> { call("/cash-ledger","POST",mapOf("id" to newId(),"kind" to "sale","holdingId" to holding["id"],"date" to "2026-10-01","currency" to "RWF","shares" to 600,"price" to 100),cookie).statusCode() } }
            assertEquals(listOf(200,409),tasks.map { it.get(30,java.util.concurrent.TimeUnit.SECONDS) }.sorted())
            assertEquals(400.0,data(call("/equities",cookie=cookie)).records("holdings").single().number("remainingShares"))
        } finally { pool.shutdownNow() }
    }

    @Test fun `guest sale transfers after its purchase and retries retain one transaction`() {
        val cookie=login();val source="guest:share:ledger-parent"
        val purchase=call("/guest-migration/items","POST",guestItem(source,"equity",equity()),cookie)
        assertEquals(200,purchase.statusCode(),purchase.body())
        val target=data(purchase).text("targetId")
        val sale=mapOf("kind" to "sale","parentSourceId" to source,"date" to "2026-10-01","currency" to "RWF","shares" to 250,"price" to 110,"fees" to 100)
        val body=guestItem("guest:cash:ledger-sale","cash",sale)
        val first=call("/guest-migration/items","POST",body,cookie)
        assertEquals(200,first.statusCode(),first.body())
        val retry=call("/guest-migration/items","POST",body,cookie)
        assertEquals(200,retry.statusCode(),retry.body());assertEquals(data(first).text("targetId"),data(retry).text("targetId"))
        assertEquals(1,data(call("/cash-ledger",cookie=cookie)).records("entries").size)
        assertEquals(750.0,data(call("/equities",cookie=cookie)).records("holdings").single { it.text("id")==target }.number("remainingShares"))
        assertEquals(409,call("/guest-migration/items","POST",guestItem("guest:cash:missing","cash",sale+mapOf("parentSourceId" to "guest:share:missing")),cookie).statusCode())
    }
    @Test fun `fully sold shares do not generate later price impact alerts`() {
        val cookie=login();val holding=data(call("/equities","POST",equity(),cookie))["holding"].record()
        assertEquals(200,call("/cash-ledger","POST",mapOf("id" to newId(),"kind" to "sale","holdingId" to holding["id"],"date" to "2026-10-01","currency" to "RWF","shares" to 1000,"price" to 100),cookie).statusCode())
        for((day,price) in listOf("2026-10-01" to 100,"2026-10-02" to 110)) history.record(mapOf("source" to mapOf("status" to "available","stale" to false,"publishedAt" to "${day}T12:00:00Z","checkedAt" to "${day}T13:00:00Z"),"quotes" to listOf(mapOf("ticker" to "IMR","closing" to price))))
        assertEquals(0,notifications.collect("2026-10-02"))
    }

    private fun verifiedBidForm(): String {
        val bytes=syntheticApplicationPdf()
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return applicationForms.store(applicationForms.metadata("2026-11-5y-new"),hash,bytes).text("documentId")
    }
    @Test fun `form bids use extracted canonical fields and remain pending outside active totals`() {
        val id=verifiedBidForm();val (owner,_)=user();val bidId=newId()
        val saved=formBids.create(owner,id,mapOf("amount" to 1000000,"bidId" to bidId),java.time.LocalDate.parse("2026-11-01"))
        assertEquals("FXD 6/2026/5YRS",saved.text("bondName"));assertEquals("2026-11-13",saved.text("settlementDate"));assertEquals("2031-11-07",saved.text("maturityDate"))
        assertEquals("submitted",saved.text("status"));assertEquals(0.0,saved.number("couponRate"));assertEquals(0.0,saved.number("feesPaid"))
        assertEquals(id,saved.text("applicationFormDocumentId"));assertEquals(1000000.0,saved.number("bidAmount"))
        val overview=MobileOverview.create(listOf(saved),emptyList(),java.time.LocalDate.parse("2026-11-01"))
        assertTrue(overview.records("purchases").any { it["id"]==saved["id"] })
        val retry=formBids.create(owner,id,mapOf("amount" to 1000000,"bidId" to bidId),java.time.LocalDate.parse("2026-11-20"))
        assertEquals(saved["id"],retry["id"])
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_purchases WHERE owner_id=?",Int::class.java,owner))
        assertThrows(ApiError::class.java) { formBids.create(owner,id,mapOf("amount" to 2000000,"bidId" to bidId),java.time.LocalDate.parse("2026-11-02")) }
    }
    @Test fun `form bids are allowed before opening and on closing day but never after closing or before issuance month`() {
        val id=verifiedBidForm();val (owner,_)=user()
        for(day in listOf("2026-11-01","2026-11-08","2026-11-09","2026-11-11")) {
            val amount=(day.takeLast(2).toInt()+1)*100000
            assertEquals("submitted",formBids.create(owner,id,mapOf("amount" to amount,"bidId" to newId()),java.time.LocalDate.parse(day)).text("status"))
        }
        for(day in listOf("2026-10-31","2026-11-12","2027-11-01")) assertThrows(ApiError::class.java) {
            formBids.create(owner,id,mapOf("amount" to 100000,"bidId" to newId()),java.time.LocalDate.parse(day))
        }
        assertEquals(4,db.queryForObject("SELECT count(*) FROM bond_purchases WHERE owner_id=?",Int::class.java,owner))
    }
    @Test fun `form bids reject spoofed fields bad increments and unverified PDF metadata`() {
        val id=verifiedBidForm();val (owner,_)=user();val day=java.time.LocalDate.parse("2026-11-01")
        for(amount in listOf(-1,0,99999,150000)) assertThrows(ApiError::class.java) { formBids.create(owner,id,mapOf("amount" to amount,"bidId" to newId()),day) }
        assertThrows(ApiError::class.java) { formBids.create(owner,id,mapOf("amount" to 100000,"bidId" to newId(),"status" to "active","settlementDate" to "2099-01-01"),day) }
        assertThrows(ApiError::class.java) { formBids.create(owner,newId(),mapOf("amount" to 100000,"bidId" to newId()),day) }
        assertEquals(401,call("/application-forms/$id/bids","POST",mapOf("amount" to 100000,"bidId" to newId())).statusCode())
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
    }
    @Test fun `legacy stored forms extract terms once without duplicating the shared document`() {
        val bytes=syntheticApplicationPdf();val id=newId()
        db.update("INSERT INTO bond_application_forms(id,issue_key,sha256,content,metadata) VALUES(?::uuid,?,?,?,?::jsonb)",id,"legacy-key","synthetic-hash",Base64.getEncoder().encodeToString(bytes),json.write(applicationForms.metadata("2026-11-5y-new")))
        val first=applicationForms.documents().single();assertEquals("FXD 6/2026/5YRS",first["bidTerms"].record().text("bondName"))
        assertEquals(first,applicationForms.documents().single());assertFalse(first.containsKey("_bidParseVersion"))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
    }

    @Test fun `version one reopened forms gain verified terms without replacing the PDF`() {
        val text=syntheticApplicationText.replace("FXD 6/2026/5YRS","FXD 2/2026/7YRS").replace("5 years","7 years")
            .replace("11/11/2026","16/12/2026").replace("13/11/2026","18/12/2026").replace("07/11/2031","08/07/2033")
            .replace("Issuance date","Reopen date")
        val bytes=syntheticApplicationPdf(text);val id=newId();val encoded=Base64.getEncoder().encodeToString(bytes)
        val metadata=applicationForms.metadata("2026-12-7y-reopen")+mapOf("_bidParseVersion" to 1)
        db.update("INSERT INTO bond_application_forms(id,issue_key,sha256,content,metadata) VALUES(?::uuid,?,?,?,?::jsonb)",id,"legacy-reopen","synthetic-hash",encoded,json.write(metadata))
        val first=applicationForms.documents().single()
        assertEquals(id,first["id"]);assertEquals("2026-12-16",first["bidTerms"].record().text("issuanceDate"))
        assertEquals("2033-07-08",first["bidTerms"].record().text("maturityDate"))
        assertEquals(first,applicationForms.documents().single())
        assertEquals(encoded,db.queryForObject("SELECT content FROM bond_application_forms WHERE id=?::uuid",String::class.java,id))
        assertEquals("3",db.queryForObject("SELECT metadata->>'_bidParseVersion' FROM bond_application_forms WHERE id=?::uuid",String::class.java,id))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
    }

    @Test fun `old forms refresh settlement data without replacing bytes or recording paid interest`() {
        val bytes=syntheticApplicationPdf(syntheticApplicationText+"\nAI = FRW 4.865 per FRW 100")
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val stored=applicationForms.store(applicationForms.metadata("2026-11-5y-new"),hash,bytes)
        val id=stored.text("documentId");val encoded=Base64.getEncoder().encodeToString(bytes)
        db.update("UPDATE bond_application_forms SET metadata=(metadata-'bidTerms')||'{\"_bidParseVersion\":2}'::jsonb WHERE id=?::uuid",id)
        val restored=applicationForms.documents().single()
        assertEquals(id,restored["id"]);assertEquals(4.865,restored["bidTerms"].record().number("accruedInterestPer100"))
        val (account,_)=user()
        val bid=formBids.create(account,id,mapOf("amount" to 1000000,"bidId" to newId()),java.time.LocalDate.parse("2026-11-01"))
        assertEquals(48650.0,bid["settlementEstimate"].record().number("accruedInterest"))
        assertEquals(1048650.0,bid["settlementEstimate"].record().number("cashCost"))
        assertEquals(1000000.0,bid.number("faceValue"));assertEquals(0.0,bid.number("accruedInterestPaid"));assertEquals(1000000.0,bid.number("amountInvested"))
        val before=db.queryForList("SELECT face_value,accrued_interest_paid,amount_invested,updated_at FROM bond_purchases WHERE id=?::uuid",bid["id"]).single()
        val (_,invited)=user();val owner=login()
        assertEquals(401,call("/application-forms/$id/refresh","POST").statusCode())
        assertEquals(403,call("/application-forms/$id/refresh","POST",cookie=invited).statusCode())
        val refreshed=call("/application-forms/$id/refresh","POST",cookie=owner)
        assertEquals(200,refreshed.statusCode(),refreshed.body());assertEquals(id,data(refreshed)["form"].record()["id"])
        assertEquals(404,call("/application-forms/${newId()}/refresh","POST",cookie=owner).statusCode())
        assertEquals(before,db.queryForList("SELECT face_value,accrued_interest_paid,amount_invested,updated_at FROM bond_purchases WHERE id=?::uuid",bid["id"]).single())
        assertEquals(encoded,db.queryForObject("SELECT content FROM bond_application_forms WHERE id=?::uuid",String::class.java,id))
        assertEquals(hash,db.queryForObject("SELECT sha256 FROM bond_application_forms WHERE id=?::uuid",String::class.java,id))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
    }
    @Test fun `generic temporary purchases use one exact form and never double count recorded accrued interest`() {
        val bytes=syntheticApplicationPdf(syntheticApplicationText+"\nAI = FRW 4.865 per FRW 100")
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val form=applicationForms.store(applicationForms.metadata("2026-11-5y-new"),hash,bytes).text("documentId")
        val (owner,_)=user()
        val input=bond()+mapOf("bondName" to "New 5-year bond","isin" to "","settlementDate" to "2026-11-13","maturityDate" to "2031-11-07", "faceValue" to 1000000,"accruedInterestPaid" to 7000)
        val saved=bidPortfolio.saveBond(owner,input)
        assertEquals(form,saved["settlementEstimate"].record().text("documentId"))
        assertEquals(7000.0,saved["settlementEstimate"].record().number("accruedInterest"))
        assertEquals(1018000.0,saved["settlementEstimate"].record().number("cashCost"))
        val metadata=db.queryForObject("SELECT metadata::text FROM bond_application_forms WHERE id=?::uuid",String::class.java,form)!!
        db.update("INSERT INTO bond_application_forms(id,issue_key,sha256,content,metadata) VALUES(?::uuid,?,?,?,?::jsonb)",newId(),"ambiguous-form","different-synthetic-hash",Base64.getEncoder().encodeToString(bytes),metadata)
        assertFalse(bidPortfolio.bond(owner,saved.text("id"))!!.containsKey("settlementEstimate"))
        assertEquals(7000.0,db.queryForObject("SELECT accrued_interest_paid FROM bond_purchases WHERE id=?::uuid",java.math.BigDecimal::class.java,saved["id"])!!.toDouble())
    }

    @Test fun `same file reupload repairs missing metadata without saving another PDF`() {
        val bytes=syntheticApplicationPdf(syntheticApplicationText+"\nAI = FRW 4.865 per FRW 100")
        val body=applicationFormBody()+mapOf("content" to Base64.getEncoder().encodeToString(bytes))
        val owner=login();val first=data(call("/documents","POST",body,owner));val id=first.text("documentId")
        db.update("UPDATE bond_application_forms SET metadata=(metadata-'bidTerms')||'{\"_bidParseVersion\":3}'::jsonb WHERE id=?::uuid",id)
        val again=call("/documents","POST",body+mapOf("uploadId" to "e".repeat(32)),owner)
        assertEquals(200,again.statusCode(),again.body());assertEquals(id,data(again)["documentId"]);assertEquals(true,data(again)["duplicate"])
        assertEquals(4.865,applicationForms.documents().single()["bidTerms"].record().number("accruedInterestPer100"))
        assertEquals(Base64.getEncoder().encodeToString(bytes),db.queryForObject("SELECT content FROM bond_application_forms WHERE id=?::uuid",String::class.java,id))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM bond_application_forms",Int::class.java))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
    }

    @Test fun `BNR results enrich a form bid and explicit confirmation retains its form and original amount`() {
        val form=verifiedBidForm();val (owner,_)=user();val retry=newId()
        val saved=formBids.create(owner,form,mapOf("amount" to 1000000,"bidId" to retry),java.time.LocalDate.parse("2026-11-01"))
        val resultId=newId()
        val terms=mapOf("issuanceDate" to "2026-11-11","bondName" to "FXD 6/2026/5YRS","isin" to "RW-SYNTHETIC-5Y","tenorYears" to 5,"settlementDate" to "2026-11-13","maturityDate" to "2031-11-07",
            "couponRate" to .12,"pricePercent" to 100,"firstCouponDate" to "2027-05-07","couponDates" to listOf("2027-05-07","2031-11-07"),"couponFrequency" to 2,"scheduleConfidence" to "confirmed")
        db.update("INSERT INTO bond_issuance_documents(id,issue_key,sha256,content,metadata) VALUES(?::uuid,?,?,?,?::jsonb)",resultId,"synthetic-5y-result","synthetic-result-hash",Base64.getEncoder().encodeToString("%PDF-1.7 synthetic public result\n%%EOF".toByteArray()),json.write(mapOf("issuance" to terms)))
        val enriched=bidPortfolio.bond(owner,saved.text("id"))!!
        assertEquals("submitted",enriched.text("status"));assertEquals(.12,enriched.number("couponRate"));assertEquals(1000000.0,enriched.number("faceValue"))
        assertEquals(form,enriched.text("applicationFormDocumentId"));assertEquals(resultId,enriched.text("issuanceDocumentId"))
        val confirmed=bidPortfolio.confirmPending(owner,saved.text("id"),mapOf("confirmed" to true,"issuanceDocumentId" to resultId))
        assertEquals("active",confirmed.text("status"));assertEquals("2026-11-11",confirmed.text("purchaseDate"));assertEquals(saved["id"],confirmed["id"]);assertEquals(form,confirmed.text("applicationFormDocumentId"))
        db.update("UPDATE bond_purchases SET face_value=900000,amount_invested=900000 WHERE id=?::uuid",saved["id"])
        val retried=formBids.create(owner,form,mapOf("amount" to 1000000,"bidId" to retry),java.time.LocalDate.parse("2026-11-20"))
        assertEquals(saved["id"],retried["id"]);assertEquals(900000.0,retried.number("faceValue"));assertEquals(1000000.0,retried.number("bidAmount"))
    }


    private val retentionNow = Instant.parse("2026-12-11T12:00:00Z")
    private fun retentionResults(form: String, published: Instant, changes: Record = emptyMap()): String {
        val metadata = json.read(db.queryForObject("SELECT metadata::text FROM bond_application_forms WHERE id=?::uuid",String::class.java,form)!!)
        val terms = metadata["applicationForm"].record().filterKeys { it in setOf("settlementDate","maturityDate","tenorYears","issuanceDate") } +
            mapOf("bondName" to "FXD 6/2026/5YRS","isin" to "RW-SYNTHETIC-RETENTION","couponRate" to .12,"pricePercent" to 100,
                "firstCouponDate" to "2027-05-07","couponDates" to listOf("2027-05-07","2031-11-07"),"couponFrequency" to 2,"scheduleConfidence" to "estimated") + changes
        val id = newId()
        db.update("INSERT INTO bond_issuance_documents(id,issue_key,sha256,content,metadata,created_at) VALUES(?::uuid,?,?,?,?::jsonb,?::timestamptz)",
            id,id,id,Base64.getEncoder().encodeToString("%PDF-1.7 synthetic public results\n%%EOF".toByteArray()),
            json.write(mapOf("category" to "Bond issuance","visibility" to "shared","issuance" to terms)),published.toString())
        return id
    }
    private fun retentionPending(owner: String="owner",settlement: String="2026-11-13"): Record = bidPortfolio.saveBond(owner,
        bond()+mapOf("settlementDate" to settlement,"maturityDate" to "2031-11-07","tenorYears" to 5))

    @Test fun `retention migration backfills existing bid identities without cascading purchases`() {
        val schema="retention_upgrade_"+newId().replace("-","")
        db.dataSource!!.connection.use { connection ->
            val previous=connection.schema
            val isolated=JdbcTemplate(org.springframework.jdbc.datasource.SingleConnectionDataSource(connection,true))
            try {
                isolated.execute("CREATE SCHEMA $schema")
                connection.schema=schema
                isolated.execute("CREATE TABLE bond_application_forms(id uuid PRIMARY KEY)")
                isolated.execute("CREATE TABLE bond_purchases(id uuid PRIMARY KEY,application_form_id uuid REFERENCES bond_application_forms(id),amount numeric)")
                val form=newId();val purchase=newId()
                isolated.update("INSERT INTO bond_application_forms VALUES(?::uuid)",form)
                isolated.update("INSERT INTO bond_purchases VALUES(?::uuid,?::uuid,123456.78)",purchase,form)
                org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    org.springframework.core.io.ClassPathResource("db/migration/V19__application_form_retention.sql")
                ).execute(isolated.dataSource!!)
                isolated.update("DELETE FROM bond_application_forms WHERE id=?::uuid",form)
                val saved=isolated.queryForList("SELECT * FROM bond_purchases").single()
                assertEquals(purchase,saved["id"].toString())
                assertEquals(form,saved["application_form_origin_id"].toString())
                org.junit.jupiter.api.Assertions.assertNull(saved["application_form_id"])
                assertEquals(java.math.BigDecimal("123456.78"),saved["amount"])
            } finally {
                connection.schema=previous
                isolated.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
            }
        }
    }

    @Test fun `blank form cleanup waits for matching published results and thirty full days`() {
        val form=verifiedBidForm()
        db.update("UPDATE bond_application_forms SET created_at='2000-01-01' WHERE id=?::uuid",form)
        assertEquals(0,formCleanup.deleteExpired(retentionNow))
        retentionResults(form,retentionNow.minusSeconds(40*86400),mapOf("settlementDate" to "2026-10-23"))
        retentionResults(form,retentionNow.minusSeconds(40*86400),mapOf("maturityDate" to "2030-11-07"))
        retentionResults(form,retentionNow.minusSeconds(40*86400),mapOf("tenorYears" to 10))
        assertEquals(0,formCleanup.deleteExpired(retentionNow))
        val publication=retentionNow.minusSeconds(30*86400-1)
        retentionResults(form,publication,mapOf("tenorYears" to 5.0))
        assertEquals(0,formCleanup.deleteExpired(retentionNow))
        org.junit.jupiter.api.Assertions.assertNotNull(applicationForms.download(form))
        assertEquals(1,formCleanup.deleteExpired(retentionNow.plusSeconds(1)))
        org.junit.jupiter.api.Assertions.assertNull(applicationForms.download(form))
        assertTrue(applicationForms.documents().isEmpty())
        assertEquals(0,formCleanup.deleteExpired(retentionNow.plusSeconds(86400)))
        assertEquals(4,db.queryForObject("SELECT count(*) FROM bond_issuance_documents",Int::class.java))
    }

    @Test fun `blank form cleanup never removes a form while its subscription day is still open`() {
        val form=verifiedBidForm()
        retentionResults(form,Instant.parse("2026-10-01T00:00:00Z"))
        assertEquals(0,formCleanup.deleteExpired(Instant.parse("2026-11-11T21:59:59Z")))
        org.junit.jupiter.api.Assertions.assertNotNull(applicationForms.download(form))
        assertEquals(1,formCleanup.deleteExpired(Instant.parse("2026-11-11T22:00:00Z")))
    }

    @Test fun `blank form cleanup retains linked and unlinked unresolved applications across accounts`() {
        val form=verifiedBidForm();retentionResults(form,retentionNow.minusSeconds(31*86400))
        val (first,_)=user();val (second,_)=user()
        val linked=formBids.create(first,form,mapOf("amount" to 1000000,"bidId" to newId()),java.time.LocalDate.parse("2026-11-01"))
        val unlinked=retentionPending(second)
        val unrelated=retentionPending(second,"2026-12-13")
        assertEquals(0,formCleanup.deleteExpired(retentionNow))
        db.update("UPDATE bond_purchases SET status='active' WHERE id=?::uuid",linked["id"])
        assertEquals(0,formCleanup.deleteExpired(retentionNow.plusSeconds(86400)))
        db.update("UPDATE bond_purchases SET status='active' WHERE id=?::uuid",unlinked["id"])
        assertEquals(1,formCleanup.deleteExpired(retentionNow.plusSeconds(2*86400)))
        assertEquals(3,db.queryForObject("SELECT count(*) FROM bond_purchases",Int::class.java))
        assertEquals("submitted",db.queryForObject("SELECT status FROM bond_purchases WHERE id=?::uuid",String::class.java,unrelated["id"]))
    }

    @Test fun `blank form cleanup preserves all resolved purchase data confirmations and bid retries`() {
        val form=verifiedBidForm();val report=retentionResults(form,retentionNow.minusSeconds(30*86400))
        val cookie=login();val confirmation=data(upload(cookie)).text("documentId")
        notifications.event("owner","subscriptions","synthetic-retired-form",java.time.LocalDate.parse("2026-11-11"),
            mapOf("calendarId" to "2026-11-5y-new","documentId" to form,"action" to "calendar"))
        val bids=listOf("active","sold","matured").mapIndexed { index,status ->
            val amount=(index+1)*1000000
            val bid=newId()
            val purchase=formBids.create("owner",form,mapOf("amount" to amount,"bidId" to bid),java.time.LocalDate.parse("2026-11-01"))
            db.update("UPDATE bond_purchases SET status=?,confirmation_document_id=?::uuid,confirmation_method='document' WHERE id=?::uuid",status,confirmation,purchase["id"])
            Triple(purchase.text("id"),bid,amount)
        }
        fun snapshots()=db.queryForList("SELECT (to_jsonb(p)-'application_form_id')::text AS data FROM bond_purchases p ORDER BY id")
        val purchasesBefore=snapshots()
        val filesBefore=db.queryForList("SELECT to_jsonb(d)::text AS data FROM bond_uploaded_documents d ORDER BY id")
        val resultsBefore=db.queryForList("SELECT to_jsonb(d)::text AS data FROM bond_issuance_documents d ORDER BY id")
        assertEquals(1,formCleanup.deleteExpired(retentionNow))
        val alert=json.read(db.queryForObject("SELECT payload::text FROM notifications WHERE event_key='synthetic-retired-form'",String::class.java)!!)
        assertFalse(alert.containsKey("documentId"));assertEquals("2026-11-5y-new",alert["calendarId"])
        assertEquals(purchasesBefore,snapshots());assertEquals(filesBefore,db.queryForList("SELECT to_jsonb(d)::text AS data FROM bond_uploaded_documents d ORDER BY id"))
        assertEquals(resultsBefore,db.queryForList("SELECT to_jsonb(d)::text AS data FROM bond_issuance_documents d ORDER BY id"))
        assertEquals(0,db.queryForObject("SELECT count(*) FROM bond_purchases WHERE application_form_id IS NOT NULL",Int::class.java))
        assertEquals(404,call("/documents/$form",cookie=cookie).statusCode())
        assertEquals(200,call("/documents/$confirmation",cookie=cookie).statusCode())
        assertEquals(200,call("/documents/$report",cookie=cookie).statusCode())
        for((id,bid,amount) in bids) {
            val retried=formBids.create("owner",form,mapOf("amount" to amount,"bidId" to bid),java.time.LocalDate.parse("2026-12-11"))
            assertEquals(id,retried.text("id"));assertTrue(retried.text("applicationFormDocumentId").isBlank())
            assertEquals(form,db.queryForObject("SELECT application_form_origin_id::text FROM bond_purchases WHERE id=?::uuid",String::class.java,id))
            assertThrows(ApiError::class.java) { formBids.create("owner",newId(),mapOf("amount" to amount,"bidId" to bid)) }
            assertThrows(ApiError::class.java) { formBids.create("owner",form,mapOf("amount" to amount+100000,"bidId" to bid)) }
        }
    }

    @Test fun `blank form cleanup waits for concurrent pending writes before checking eligibility`() {
        val form=verifiedBidForm();retentionResults(form,retentionNow.minusSeconds(31*86400))
        val inserted=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val started=java.util.concurrent.CountDownLatch(1)
        val executor=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val writer=executor.submit {
                org.springframework.transaction.support.TransactionTemplate(transactionManager).execute {
                    retentionPending()
                    inserted.countDown()
                    check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            assertTrue(inserted.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val cleanup=executor.submit<Int> { started.countDown();formCleanup.deleteExpired(retentionNow) }
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { cleanup.get(200,java.util.concurrent.TimeUnit.MILLISECONDS) }
            release.countDown();writer.get(5,java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(0,cleanup.get(5,java.util.concurrent.TimeUnit.SECONDS))
            org.junit.jupiter.api.Assertions.assertNotNull(applicationForms.download(form))
        } finally { release.countDown();executor.shutdownNow() }
    }

    @Test fun `authenticated daily job cleans blank forms even when market collection fails`() {
        val form=verifiedBidForm();retentionResults(form,Instant.now().minusSeconds(31*86400))
        assertEquals(401,call("/rse/daily").statusCode())
        org.junit.jupiter.api.Assertions.assertNotNull(applicationForms.download(form))
        marketTestPages.fail=true
        try {
            val request=HttpRequest.newBuilder(URI("http://localhost:$port/api/bonds/rse/daily"))
                .header("Authorization","Bearer synthetic-cron-secret").GET().build()
            val response=http.send(request,HttpResponse.BodyHandlers.ofString())
            assertEquals(503,response.statusCode())
            val cleanup=data(response)["applicationFormCleanup"].record()
            assertEquals("completed",cleanup["status"]);assertEquals(1.0,cleanup.number("deleted"))
            org.junit.jupiter.api.Assertions.assertNull(applicationForms.download(form))
        } finally { marketTestPages.fail=false }
    }


    private fun shareEvidence(cookie: String, name: String): String {
        val response=call("/documents","POST",mapOf("uploadId" to newId().replace("-",""),"index" to 0,"count" to 1,
            "content" to Base64.getEncoder().encodeToString("%PDF-1.7 synthetic $name contract\n%%EOF".toByteArray()),
            "metadata" to mapOf("category" to "Share contract","documentDate" to "2026-09-24","label" to "Synthetic share contract","instrumentName" to "Synthetic security","issuer" to "BK Capital")),cookie)
        assertEquals(200,response.statusCode(),response.body())
        return data(response).text("documentId")
    }

    @Test fun `share evidence attaches to a legacy public lot id without changing the purchase or sale balances`() {
        val (owner,cookie)=user()
        val created=data(call("/equities","POST",equity(),cookie))["holding"].record()
        val databaseId=created.text("id")
        val legacyId="legacy-share-lot-synthetic"
        val original=created+mapOf("id" to legacyId,"notes" to "Retain original imported note","legacyTag" to "synthetic provenance")
        db.update("UPDATE equity_purchases SET holding=?::jsonb WHERE id=?::uuid AND owner_id=?",json.write(original),databaseId,owner)
        db.update("INSERT INTO investment_cash_ledger(id,owner_id,payload) VALUES(?::uuid,?,?::jsonb)",newId(),owner,
            json.write(mapOf("kind" to "sale","holdingId" to databaseId,"shares" to 100,"allocatedCost" to 9110)))
        val document=shareEvidence(cookie,"legacy lot")
        val sourceBefore=db.queryForObject("SELECT content FROM bond_uploaded_documents WHERE id=?::uuid",String::class.java,document)
        repeat(2) {
            val response=call("/equities","POST",equity()+mapOf("contractDocumentId" to document),cookie)
            assertEquals(201,response.statusCode(),response.body())
            val linked=data(response)["holding"].record()
            assertEquals(legacyId,linked["id"]);assertEquals(created["createdAt"],linked["createdAt"])
            assertEquals(document,linked["contractDocumentId"])
            assertEquals(900.0,linked.number("remainingShares"));assertEquals(81990.0,linked.number("remainingCost"))
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM equity_purchases WHERE owner_id=?",Int::class.java,owner))
        assertEquals(true,db.queryForObject("SELECT holding-'contractDocumentId'=?::jsonb FROM equity_purchases WHERE id=?::uuid",Boolean::class.java,json.write(original),databaseId))
        assertEquals(sourceBefore,db.queryForObject("SELECT content FROM bond_uploaded_documents WHERE id=?::uuid",String::class.java,document))
        assertEquals(1,db.queryForObject("SELECT count(*) FROM investment_cash_ledger WHERE owner_id=?",Int::class.java,owner))
    }

    @Test fun `share evidence resolves owner scoped legacy PDF references and preserves the library alias`() {
        val (owner,cookie)=user();val (_,other)=user()
        val created=data(call("/equities","POST",equity(),cookie))["holding"].record()
        val databaseDocument=shareEvidence(cookie,"legacy PDF")
        val reference="legacy-share-contract-synthetic"
        db.update("UPDATE bond_uploaded_documents SET legacy_id=?,metadata=jsonb_set(metadata,'{category}','\"Equity contract\"'::jsonb) WHERE id=?::uuid AND owner_id=?",reference,databaseDocument,owner)
        assertTrue(data(call("/documents",cookie=cookie)).records("documents").any { it.text("id")==reference })
        for (incoming in listOf(reference,databaseDocument,reference)) {
            val response=call("/equities","POST",equity()+mapOf("contractDocumentId" to incoming),cookie)
            assertEquals(201,response.statusCode(),response.body())
            val linked=data(response)["holding"].record()
            assertEquals(created["id"],linked["id"]);assertEquals(created["createdAt"],linked["createdAt"])
            assertEquals(reference,linked["contractDocumentId"])
        }
        assertEquals(200,call("/documents/$reference",cookie=cookie).statusCode())
        assertEquals(400,call("/equities","POST",equity()+mapOf("contractDocumentId" to reference),other).statusCode())
        assertTrue(data(call("/equities",cookie=other)).records("holdings").isEmpty())
        val unrelated=shareEvidence(cookie,"different PDF")
        assertEquals(409,call("/equities","POST",equity()+mapOf("contractDocumentId" to unrelated),cookie).statusCode())
        val bondProof=data(upload(cookie)).text("documentId")
        assertEquals(400,call("/equities","POST",equity()+mapOf("contractDocumentId" to bondProof),cookie).statusCode())
        assertEquals(409,call("/equities","POST",equity()+mapOf("contractDocumentId" to reference,"broker" to "Different broker"),cookie).statusCode())
        assertEquals(1,data(call("/equities",cookie=cookie)).records("holdings").size)
        assertEquals(reference,data(call("/equities",cookie=cookie)).records("holdings").single()["contractDocumentId"])
    }

}
