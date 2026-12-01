package dev.orestegabo.portfolio

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.util.Base64

@Service
class BondApplicationForms(private val db: JdbcTemplate, private val json: JsonCodec) {
    private val calendar = javaClass.getResourceAsStream("/issuance-calendar.json")!!
        .bufferedReader().use { json.list(it.readText()) }

    /** Bind uploads to the server's published auction, ignoring client-supplied dates and roles. */
    fun metadata(calendarId: String): Record {
        val issue = calendar.singleOrNull { it.text("id") == calendarId }
            ?: throw ApiError(400, "Choose a published calendar issuance for this application form.")
        val application = issue.filterKeys { it in setOf("title", "tenorYears", "settlementDate", "maturityDate") } +
            mapOf("calendarId" to calendarId, "issuanceDate" to issue.text("closingBookDate"))
        return mapOf("category" to "Bond application", "visibility" to "shared",
            "label" to "Bond application form", "instrumentName" to issue.text("title"), "issuer" to "BNR",
            "documentDate" to issue.text("closingBookDate"), "description" to "Blank public application form",
            "originalFileName" to "bond-application-${issue.text("closingBookDate")}.pdf",
            "applicationForm" to application)
    }

    private fun key(metadata: Record): String = metadata["applicationForm"].record().let {
        "${it.text("settlementDate")}|${it.number("tenorYears").toInt()}|${it.text("maturityDate")}"
    }

    fun calendarIssue(id: String): Record = calendar.singleOrNull { it.text("id")==id } ?: throw ApiError(400,"Choose a published calendar issuance for this application form.")

    private fun extractMetadata(metadata: Record, bytes: ByteArray): Record {
        val terms=runCatching {
            org.apache.pdfbox.Loader.loadPDF(bytes).use { pdf ->
                require(!pdf.isEncrypted && pdf.numberOfPages in 1..3)
                val output=object: java.io.Writer() {
                    val text=StringBuilder()
                    override fun write(buffer: CharArray, offset: Int, length: Int) { require(text.length+length<=200_000);text.append(buffer,offset,length) }
                    override fun flush()=Unit
                    override fun close()=Unit
                }
                org.apache.pdfbox.text.PDFTextStripper().apply { startPage=1;endPage=3;sortByPosition=true }.writeText(pdf,output)
                applicationBidTerms(output.text.toString(),metadata["applicationForm"].record())
            }
        }.getOrNull()
        return (metadata - "bidTerms")+mapOf("_bidParseVersion" to 3)+ (terms?.let { mapOf("bidTerms" to it) } ?: emptyMap())
    }
    /** Reinterpret retained bytes only: IDs, content, hashes and investment records remain unchanged. */
    private fun refreshStored(id: String, force: Boolean): Record {
        val row=db.queryForList("SELECT metadata,content FROM bond_application_forms WHERE id::text=?",id).singleOrNull()
            ?: throw ApiError(404,"Application form not found.")
        val original=json.read(row["metadata"].toString())
        if(force || original.number("_bidParseVersion")<3) {
            val enriched=extractMetadata(original,Base64.getDecoder().decode(row.text("content")))
            // Avoid overwriting a concurrent refresh with an older snapshot.
            db.update("UPDATE bond_application_forms SET metadata=?::jsonb WHERE id::text=? AND metadata=?::jsonb",json.write(enriched),id,json.write(original))
        }
        return db.query("SELECT metadata FROM bond_application_forms WHERE id::text=?",{r,_->json.read(r.getString(1))},id).single()
    }
    @Synchronized private fun prepareLegacyForms() {
        db.queryForList("SELECT id::text FROM bond_application_forms WHERE NOT jsonb_exists(metadata,'_bidParseVersion') OR metadata->>'_bidParseVersion' IN ('1','2')").forEach {
            refreshStored(it.text("id"),force=false)
        }
    }
    private fun publicDocument(id: String,metadata: Record): Record = metadata.filterKeys { !it.startsWith("_") }+
        mapOf("id" to id,"downloadUrl" to "/api/bonds/documents/$id")

    fun refresh(id: String): Record {
        checkApi(uuid(id),"Application form not found.",404)
        return publicDocument(id,refreshStored(id,force=true))
    }
    fun bidForm(id: String): Record? { prepareLegacyForms();return db.query("SELECT metadata FROM bond_application_forms WHERE id::text=?",{r,_->json.read(r.getString(1))},id).singleOrNull() }
    fun documents(): List<Record> { prepareLegacyForms();return db.query("SELECT id::text,metadata FROM bond_application_forms ORDER BY created_at DESC", { r, _ ->
        publicDocument(r.getString(1),json.read(r.getString(2)))
    }) }

    fun download(id: String): Pair<ByteArray, String>? = db.query("SELECT content,metadata FROM bond_application_forms WHERE id::text=?", { r, _ ->
        Base64.getDecoder().decode(r.getString(1)) to json.read(r.getString(2)).text("originalFileName")
    }, id).firstOrNull()

    /** The database arbitrates retries/concurrent uploads; no per-user or duplicate PDF is created. */
    fun store(metadata: Record, hash: String, bytes: ByteArray): Record {
        val key = key(metadata)
        val prior=db.queryForList("SELECT id::text,sha256 FROM bond_application_forms WHERE issue_key=?",key).singleOrNull()
        if(prior!=null) {
            checkApi(prior.text("sha256")==hash,"A different application form is already saved for this issuance, or this PDF belongs to another issuance.",409)
            refreshStored(prior.text("id"),force=true)
            return mapOf("documentId" to prior.text("id"),"duplicate" to true)
        }
        val inserted = db.queryForList("""INSERT INTO bond_application_forms(issue_key,sha256,content,metadata)
            VALUES (?,?,?,?::jsonb) ON CONFLICT DO NOTHING RETURNING id::text""",
            key, hash, Base64.getEncoder().encodeToString(bytes), json.write(extractMetadata(metadata,bytes))).singleOrNull()
        if (inserted != null) return mapOf("documentId" to inserted.text("id"), "duplicate" to false)
        val existing = db.queryForList("SELECT id::text,sha256 FROM bond_application_forms WHERE issue_key=?", key).singleOrNull()
        checkApi(existing != null && existing.text("sha256") == hash,
            "A different application form is already saved for this issuance, or this PDF belongs to another issuance.", 409)
        refreshStored(existing!!.text("id"),force=true)
        return mapOf("documentId" to existing.text("id"), "duplicate" to true)
    }
}
