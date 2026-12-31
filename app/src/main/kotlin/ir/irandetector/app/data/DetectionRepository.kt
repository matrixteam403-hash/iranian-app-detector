package ir.irandetector.app.data

import ir.irandetector.app.core.Json
import ir.irandetector.app.core.Json.arrayOrEmpty
import ir.irandetector.app.core.Json.intOrNull
import ir.irandetector.app.core.Json.longOrNull
import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import ir.irandetector.app.database.AppDatabase
import ir.irandetector.app.database.KnownAppDao
import ir.irandetector.app.database.KnownAppEntity
import ir.irandetector.app.database.MetadataEntity
import ir.irandetector.app.database.MetadataDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the detection database: seeding from the bundled asset, in-memory caching
 * for the detection engine, and replacement by a remotely fetched payload.
 *
 * The cache is a plain immutable List that is rebuilt only when the database
 * changes, so scanning never re-reads SQLite per package.
 */
@Singleton
class DetectionRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val knownAppDao: KnownAppDao,
    private val metadataDao: MetadataDao,
) {
    private val mutex = Mutex()

    /** Parsed bundled asset, cached so ensureSeeded() does not re-read it per scan. */
    private var bundledPayloadCache: Payload? = null

    private val _records = MutableStateFlow<List<KnownApp>>(emptyList())
    val records: StateFlow<List<KnownApp>> = _records.asStateFlow()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _updatedAt = MutableStateFlow(0L)
    val updatedAt: StateFlow<Long> = _updatedAt.asStateFlow()

    private val _index = MutableStateFlow<ir.irandetector.app.detection.DetectionIndex?>(null)
    val index: StateFlow<ir.irandetector.app.detection.DetectionIndex?> = _index.asStateFlow()

    /**
     * Seeds from the bundled asset on first run, and re-seeds when an APK
     * update ships a newer bundled database than the one stored (compared by
     * version, then updatedAt). Without this, records added in an update
     * never reached existing installs. A user-applied remote database is
     * never clobbered by the bundled asset, and user-created rows are
     * preserved by [replaceShippedPreservingUserRows].
     */
    suspend fun ensureSeeded(): Int = mutex.withLock {
        val bundled = bundledPayloadCache
            ?: withContext(Dispatchers.IO) { readBundledPayload() }
                .also { bundledPayloadCache = it }
        val storedVersion = metadataDao.get(AppDatabase.META_DB_VERSION)?.toIntOrNull() ?: 0
        val storedUpdatedAt = metadataDao.get(AppDatabase.META_DB_UPDATED_AT)?.toLongOrNull() ?: 0L
        val storedSource = metadataDao.get(AppDatabase.META_DB_SOURCE)
        val replace = bundled != null && bundled.apps.isNotEmpty() &&
            shouldReplaceShippedWithBundled(
                shippedCount = knownAppDao.countShipped(),
                bundledVersion = bundled.version,
                bundledUpdatedAt = bundled.updatedAt,
                storedVersion = storedVersion,
                storedUpdatedAt = storedUpdatedAt,
                storedSource = storedSource,
            )
        if (replace && bundled != null) {
            replaceShippedPreservingUserRows(bundled.apps)
            persistMetadata(bundled.version, bundled.updatedAt, "bundled")
            Log.i(TAG, "Seeded detection database with ${bundled.apps.size} records")
        }
        refreshCache()
        knownAppDao.count()
    }

    private fun readBundledPayload(): Payload? {
        val payload = runCatching {
            context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
        }.getOrElse {
            Log.e(TAG, "Bundled detection database missing", it)
            return null
        }
        // A corrupt asset must not break an already-seeded database.
        return runCatching { parsePayload(payload) }
            .onFailure { Log.e(TAG, "Bundled detection database is malformed", it) }
            .getOrNull()
    }

    /**
     * Replaces shipped rows, but never a user-created row: a shipped/remote
     * record whose package id collides with a user row is skipped instead of
     * REPLACE-ing the user's record away via the unique package index.
     */
    private suspend fun replaceShippedPreservingUserRows(apps: List<KnownApp>) {
        val userPackages = knownAppDao.userPackageNames()
            .map { it.lowercase() }
            .toSet()
        val rows = apps
            .filter { it.packageName.lowercase() !in userPackages }
            .map { it.copy(id = 0, fromDatabase = true).toEntity() }
        knownAppDao.replaceShipped(rows)
    }

    /**
     * Parses either `{ "apps": [...] }` or a bare `[...]` payload.
     * [remote] payloads are hardened in [KnownApp.fromJson] (id/fromDatabase
     * forced, verification capped, fields validated).
     */
    fun parsePayload(json: String, remote: Boolean = false): Payload {
        val root = Json.parse(json)
        val version = root.intOrNull("version") ?: 0
        val updatedAt = root.longOrNull("updatedAt") ?: 0L
        val appsArray = when (root) {
            is Json.Value.Arr -> root.items
            else -> root.arrayOrEmpty("apps")
        }
        val apps = appsArray.mapNotNull { KnownApp.fromJson(it, remote = remote) }
            .distinctBy { it.packageName.lowercase() }
        return Payload(version, updatedAt, apps)
    }

    /**
     * Replaces the shipped records with a downloaded payload.
     * User-visible behaviour is transactional: either all rows are swapped or
     * nothing changes.
     */
    suspend fun applyRemotePayload(json: String): Result<Int> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = parsePayload(json, remote = true)
                require(payload.apps.isNotEmpty()) { "Remote database contained no valid records" }
                replaceShippedPreservingUserRows(payload.apps)
                persistMetadata(payload.version, payload.updatedAt, "remote")
                refreshCache()
                payload.apps.size
            }
        }
    }

    suspend fun recordFromUser(app: KnownApp) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                // Force a fresh row: a caller-supplied id must not overwrite
                // an existing (possibly shipped) record.
                knownAppDao.insertAll(
                    listOf(app.copy(id = 0, fromDatabase = false).toEntity()),
                )
                refreshCache()
            }
        }
    }

    private suspend fun persistMetadata(version: Int, updatedAt: Long, source: String) {
        metadataDao.put(MetadataEntity(AppDatabase.META_DB_VERSION, version.toString()))
        metadataDao.put(MetadataEntity(AppDatabase.META_DB_UPDATED_AT, updatedAt.toString()))
        metadataDao.put(MetadataEntity(AppDatabase.META_DB_SOURCE, source))
        _version.value = version
        _updatedAt.value = updatedAt
    }

    private suspend fun refreshCache() {
        val entities = knownAppDao.getAll()
        val apps = entities.map { it.toDomain() }
        _records.value = apps
        _index.value = ir.irandetector.app.detection.DetectionIndex.build(apps)
        if (_version.value == 0) {
            _version.value = metadataDao.get(AppDatabase.META_DB_VERSION)?.toIntOrNull() ?: 0
        }
        if (_updatedAt.value == 0L) {
            _updatedAt.value = metadataDao.get(AppDatabase.META_DB_UPDATED_AT)?.toLongOrNull() ?: 0L
        }
    }

    suspend fun databaseMeta(): Triple<Int, Long, String> = Triple(
        metadataDao.get(AppDatabase.META_DB_VERSION)?.toIntOrNull() ?: 0,
        metadataDao.get(AppDatabase.META_DB_UPDATED_AT)?.toLongOrNull() ?: 0L,
        metadataDao.get(AppDatabase.META_DB_SOURCE) ?: "bundled",
    )

    data class Payload(val version: Int, val updatedAt: Long, val apps: List<KnownApp>)

    companion object {
        private const val TAG = "DetectionRepository"
        const val ASSET_NAME = "detection_db.json"

        /**
         * Pure decision behind [ensureSeeded], unit-tested directly: seed when
         * no shipped rows exist (fresh install, or only user rows), otherwise
         * only when the bundled asset is strictly newer than the stored
         * metadata and the stored database did not come from a remote update
         * the user explicitly applied.
         */
        internal fun shouldReplaceShippedWithBundled(
            shippedCount: Int,
            bundledVersion: Int,
            bundledUpdatedAt: Long,
            storedVersion: Int,
            storedUpdatedAt: Long,
            storedSource: String?,
        ): Boolean {
            if (shippedCount == 0) return true
            if (storedSource == "remote") return false
            return bundledVersion > storedVersion ||
                (bundledVersion == storedVersion && bundledUpdatedAt > storedUpdatedAt)
        }
    }
}

// ---------------------------------------------------------------- mappers

fun KnownAppEntity.toDomain(): KnownApp = KnownApp(
    id = id,
    packageName = packageName,
    alternativePackages = decodeStringList(alternativePackageList),
    nameEn = nameEn,
    nameFa = nameFa,
    developer = developer,
    developerAliases = decodeStringList(developerAliases),
    website = website,
    domains = decodeStringList(domains),
    certificateSha256 = decodeStringList(certificateSha256)
        .map(CertificateHashes::normalize).filter { it.isNotEmpty() }.distinct(),
    certificateSha1 = decodeStringList(certificateSha1)
        .map(CertificateHashes::normalize).filter { it.isNotEmpty() }.distinct(),
    knownInstallers = decodeStringList(knownInstallers),
    category = category,
    verification = Verification.fromWire(verification),
    iconHash = iconHash,
    iconReference = iconReference,
    nameAliases = decodeStringList(nameAliases),
    notes = notes,
    updatedAt = updatedAt,
    fromDatabase = fromDatabase,
)

fun KnownApp.toEntity(): KnownAppEntity = KnownAppEntity(
    id = id,
    packageName = packageName,
    alternativePackageList = Json.stringArray(alternativePackages),
    nameEn = nameEn,
    nameFa = nameFa,
    developer = developer,
    developerAliases = Json.stringArray(developerAliases),
    website = website,
    domains = Json.stringArray(domains),
    certificateSha256 = Json.stringArray(certificateSha256),
    certificateSha1 = Json.stringArray(certificateSha1),
    knownInstallers = Json.stringArray(knownInstallers),
    category = category,
    verification = verification.name,
    iconHash = iconHash,
    iconReference = iconReference,
    nameAliases = Json.stringArray(nameAliases),
    notes = notes,
    updatedAt = updatedAt,
    fromDatabase = fromDatabase,
)

/** Tolerant decoder: legacy rows may contain a plain comma separated value. */
internal fun decodeStringList(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    val trimmed = raw.trim()
    if (!trimmed.startsWith("[")) {
        return trimmed.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
    return runCatching {
        (Json.parse(trimmed) as? Json.Value.Arr)?.items
            ?.mapNotNull { (it as? Json.Value.Str)?.value }
            ?.filter { it.isNotBlank() }
            ?: emptyList()
    }.getOrDefault(emptyList())
}
