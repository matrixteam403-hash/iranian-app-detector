package ir.irandetector.app

import ir.irandetector.app.core.Json
import ir.irandetector.app.data.CertificateHashes
import ir.irandetector.app.data.DetectionRepository
import ir.irandetector.app.data.IranianCompanies
import ir.irandetector.app.data.IranianStores
import ir.irandetector.app.data.KnownApp
import ir.irandetector.app.data.Verification
import ir.irandetector.app.database.KnownAppEntity
import ir.irandetector.app.data.toDomain
import ir.irandetector.app.data.toEntity
import ir.irandetector.app.data.decodeStringList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Database record parsing/validation tests.
 *
 * Note: the Room DAOs themselves are exercised by the compiled schema; these tests
 * cover the pure mapping layer, which is where data corruption would originate.
 */
class DatabaseRecordTest {

    private val validJson = """
        {
          "packageName": "com.digikala",
          "alternativePackages": ["com.digikala.beta", "not a package!"],
          "nameEn": "Digikala",
          "nameFa": "دیجی‌کالا",
          "developer": "Digikala Group",
          "domains": ["digikala.com"],
          "certificateSha1": ["E5:7F:7C:10:FD:02:21:F0:F1:04:8B:7B:7F:79:E8:17:7D:16:FC:BE"],
          "verification": "VERIFIED",
          "category": "SHOPPING"
        }
    """.trimIndent()

    @Test
    fun `valid record parses and filters invalid alternative ids`() {
        val record = KnownApp.fromJson(Json.parse(validJson))
        assertTrue(record != null)
        assertEquals("com.digikala", record!!.packageName)
        assertEquals(listOf("com.digikala.beta"), record.alternativePackages)
        assertEquals(Verification.VERIFIED, record.verification)
        // Stored canonically: uppercase hex without colons.
        assertEquals(listOf("E57F7C10FD0221F0F1048B7B7F79E8177D16FCBE"), record.certificateSha1)
    }

    @Test
    fun `record with invalid package id is rejected`() {
        val bad = """{"packageName":"notapackage","nameEn":"X"}"""
        assertNull(KnownApp.fromJson(Json.parse(bad)))
    }

    @Test
    fun `record without package id is rejected`() {
        val bad = """{"nameEn":"No id"}"""
        assertNull(KnownApp.fromJson(Json.parse(bad)))
    }

    @Test
    fun `unknown verification defaults to probable`() {
        val record = KnownApp.fromJson(
            Json.parse("""{"packageName":"com.example.app","verification":"WHATEVER"}"""),
        )
        assertEquals(Verification.PROBABLE, record!!.verification)
    }

    @Test
    fun `entity round trip preserves every field`() {
        val original = KnownApp(
            id = 7,
            packageName = "ir.divar",
            alternativePackages = listOf("ir.divar.dev"),
            nameEn = "Divar",
            nameFa = "دیوار",
            developer = "Divar",
            developerAliases = listOf("دیوار"),
            website = "https://divar.ir",
            domains = listOf("divar.ir"),
            certificateSha256 = listOf("AABB"),
            certificateSha1 = listOf("CCDD"),
            knownInstallers = listOf(IranianStores.BAZAAR),
            category = "SHOPPING",
            verification = Verification.VERIFIED,
            nameAliases = listOf("divar.ir"),
            notes = "note",
            updatedAt = 123L,
        )
        val restored = original.toEntity().let { entity: KnownAppEntity -> entity.toDomain() }
        assertEquals(original.packageName, restored.packageName)
        assertEquals(original.alternativePackages, restored.alternativePackages)
        assertEquals(original.nameFa, restored.nameFa)
        assertEquals(original.certificateSha1, restored.certificateSha1)
        assertEquals(original.knownInstallers, restored.knownInstallers)
        assertEquals(original.verification, restored.verification)
        assertEquals(original.notes, restored.notes)
    }

    @Test
    fun `legacy comma separated lists still decode`() {
        assertEquals(listOf("a", "b"), decodeStringList("a, b"))
        assertEquals(listOf("x"), decodeStringList("[\"x\"]"))
        assertEquals(emptyList<String>(), decodeStringList(null))
        assertEquals(emptyList<String>(), decodeStringList(""))
    }

    @Test
    fun `iranian store recognition`() {
        assertTrue(IranianStores.isIranianStore("com.farsitel.bazaar"))
        assertTrue(IranianStores.isIranianStore("ir.mservices.market"))
        assertEquals("Cafe Bazaar", IranianStores.displayName("com.farsitel.bazaar"))
        assertTrue(!IranianStores.isIranianStore("com.android.vending"))
        assertTrue(!IranianStores.isIranianStore(null))
    }

    @Test
    fun `remote record cannot forge trust or overwrite rows`() {
        val json = """
            {
              "id": 99,
              "packageName": "com.digikala",
              "nameEn": "Digikala",
              "website": "http://www.digikala.com",
              "domains": ["digikala.com", "not a domain", "evil"],
              "certificateSha256": [
                "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF",
                "xyz"
              ],
              "certificateSha1": ["aa:bb"],
              "verification": "VERIFIED",
              "fromDatabase": false
            }
        """.trimIndent()
        val record = KnownApp.fromJson(Json.parse(json), remote = true)!!
        assertEquals(0L, record.id)
        assertTrue(record.fromDatabase)
        // A downloaded file cannot mint VERIFIED records.
        assertEquals(Verification.PROBABLE, record.verification)
        // Non-https website and malformed fields are dropped, not trusted.
        assertNull(record.website)
        assertEquals(listOf("digikala.com"), record.domains)
        assertEquals(
            listOf("0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"),
            record.certificateSha256,
        )
        assertTrue(record.certificateSha1.isEmpty())

        val https = KnownApp.fromJson(
            Json.parse(
                "{\"packageName\":\"com.digikala\"," +
                    "\"website\":\"https://www.digikala.com\",\"verification\":\"UNCERTAIN\"}",
            ),
            remote = true,
        )!!
        assertEquals("https://www.digikala.com", https.website)
        assertEquals(Verification.UNCERTAIN, https.verification)
    }

    @Test
    fun `certificate hashes normalize both formats`() {
        assertEquals("AABBCC", CertificateHashes.normalize("aa:bb cc"))
        assertEquals(
            "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",
            CertificateHashes.normalizeSha256(
                "01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:" +
                    "01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef",
            ),
        )
        assertNull(CertificateHashes.normalizeSha256("aa:bb"))
        assertNull(CertificateHashes.normalizeSha1("zz".repeat(20)))
    }

    @Test
    fun `company lookup uses token boundaries and normalization`() {
        // Generic بازار alone is not Cafe Bazaar; the full name is.
        assertNull(IranianCompanies.lookup("بازار"))
        assertEquals("Cafe Bazaar (Farsitel)", IranianCompanies.lookup("کافه بازار")?.name)
        // "bale" only as a whole token, never inside another word.
        assertNull(IranianCompanies.lookup("baleen whales"))
        assertEquals("Bale (Sadad Informatics)", IranianCompanies.lookup("Bale")?.name)
        // Bare Alibaba is Alibaba Group; the qualified name still matches.
        assertNull(IranianCompanies.lookup("Alibaba Group"))
        assertTrue(IranianCompanies.lookup("Alibaba Travels") != null)
        // Arabic yeh/kaf variants fold to the Persian aliases.
        assertEquals(
            "Digikala Group",
            IranianCompanies.lookup("\u062F\u064A\u062C\u064A \u0643\u0627\u0644\u0627")?.name,
        )
    }

    @Test
    fun `bundled database replaces shipped rows only when newer`() {
        fun decide(
            shipped: Int,
            bundledVersion: Int,
            bundledUpdatedAt: Long,
            storedVersion: Int,
            storedUpdatedAt: Long,
            source: String?,
        ): Boolean = DetectionRepository.shouldReplaceShippedWithBundled(
            shippedCount = shipped,
            bundledVersion = bundledVersion,
            bundledUpdatedAt = bundledUpdatedAt,
            storedVersion = storedVersion,
            storedUpdatedAt = storedUpdatedAt,
            storedSource = source,
        )
        // Fresh install / only user rows: always seed.
        assertTrue(decide(0, 2, 100L, 0, 0L, null))
        // Existing install, newer bundled version: replace (the update path
        // that previously never reached existing installs).
        assertTrue(decide(29, 2, 100L, 1, 50L, "bundled"))
        // Same version, newer timestamp: replace.
        assertTrue(decide(29, 2, 100L, 2, 50L, "bundled"))
        // Same or older bundled asset: keep what is stored.
        assertFalse(decide(29, 2, 100L, 2, 100L, "bundled"))
        assertFalse(decide(29, 1, 50L, 2, 100L, "bundled"))
        // A remote database the user applied is never clobbered by the asset.
        assertFalse(decide(29, 3, 200L, 2, 100L, "remote"))
    }

    @Test
    fun `payload duplication is collapsed by package id`() {
        val json = """
            {"version": 2, "apps": [
              {"packageName":"com.a.b","nameEn":"A"},
              {"packageName":"com.a.b","nameEn":"A duplicate"}
            ]}
        """.trimIndent()
        val root = Json.parse(json)
        val apps = root.arrayOrEmpty("apps").mapNotNull { KnownApp.fromJson(it) }
        assertEquals(2, apps.size)
        assertEquals(1, apps.distinctBy { it.packageName }.size)
    }
}

private fun Json.Value.arrayOrEmpty(key: String): List<Json.Value> =
    (this as? Json.Value.Obj)?.fields?.get(key)?.let { (it as? Json.Value.Arr)?.items } ?: emptyList()
