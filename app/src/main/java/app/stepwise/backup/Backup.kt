package app.stepwise.backup

import app.stepwise.data.readBounded
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import app.stepwise.data.AppClock
import app.stepwise.data.Codec
import app.stepwise.data.StepRepository
import app.stepwise.data.db.BackupMetadata
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.google.GoogleAuthorizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class StoredBackup(val id: String, val name: String, val size: Long, val modified: Long)

/** Where backups live. The service below is storage-agnostic so that it can be tested with an in-memory store. */
interface BackupStore {
    val label: String

    /** Writes [bytes] under a temporary name that is never listed as a backup, and returns its id. */
    fun createTemp(name: String, bytes: ByteArray): String
    fun read(id: String): ByteArray

    /** Renames the temporary file to its final name and returns the new id. */
    fun finalize(id: String, finalName: String): String
    fun delete(id: String)
    fun list(): List<StoredBackup>
}

object BackupNames {
    const val PREFIX = "stepwise-"
    const val SUFFIX = ".json"
    const val TEMP_SUFFIX = ".tmp"
    private val fmt = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    fun finalName(now: Long, zone: ZoneId) = PREFIX + fmt.format(Instant.ofEpochMilli(now).atZone(zone)) + SUFFIX
    fun isBackup(name: String) = name.startsWith(PREFIX) && name.endsWith(SUFFIX)
    fun isTemp(name: String) = name.startsWith(PREFIX) && name.endsWith(TEMP_SUFFIX)
}

/** Folder chosen by the user with the Storage Access Framework. */
class SafBackupStore(private val context: Context, treeUri: Uri) : BackupStore {
    private val root: DocumentFile = DocumentFile.fromTreeUri(context, treeUri)
        ?: throw IOException("The backup folder is not available any more. Choose it again.")
    override val label = "Folder"

    override fun createTemp(name: String, bytes: ByteArray): String {
        if (!root.canWrite()) throw IOException("The backup folder is not writable. Choose it again.")
        root.findFile(name)?.delete()
        val file = root.createFile("application/octet-stream", name) ?: throw IOException("Could not create the backup file.")
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(bytes) } ?: throw IOException("Could not write the backup file.")
        return file.uri.toString()
    }

    override fun read(id: String): ByteArray =
        context.contentResolver.openInputStream(id.toUri())?.use { it.readBounded() } ?: throw IOException("Could not read the backup file.")

    override fun finalize(id: String, finalName: String): String {
        val file = DocumentFile.fromSingleUri(context, id.toUri()) ?: throw IOException("Backup file vanished.")
        root.findFile(finalName)?.delete()
        if (!file.renameTo(finalName)) throw IOException("Could not rename the backup file.")
        return file.uri.toString()
    }

    override fun delete(id: String) {
        DocumentFile.fromSingleUri(context, id.toUri())?.delete()
    }

    override fun list(): List<StoredBackup> = root.listFiles().mapNotNull {
        val n = it.name ?: return@mapNotNull null
        if (BackupNames.isBackup(n) || BackupNames.isTemp(n)) StoredBackup(it.uri.toString(), n, it.length(), it.lastModified()) else null
    }
}

/** Google Drive app-data folder (hidden from the user's Drive; only this app can read it). Uses the Drive REST API. */
class DriveBackupStore(
    private val client: OkHttpClient,
    private val token: () -> String,
    private val baseUrl: String = "https://www.googleapis.com",
) : BackupStore {
    override val label = "Google Drive"
    private val json = Json { ignoreUnknownKeys = true }

    private fun execute(req: Request): String = client.newCall(req.newBuilder().header("Authorization", "Bearer ${token()}").build()).execute().use { r ->
        val text = r.body?.string().orEmpty()
        if (!r.isSuccessful) throw IOException("Google Drive error ${r.code}")
        text
    }

    override fun createTemp(name: String, bytes: ByteArray): String {
        val meta = """{"name":"$name","parents":["appDataFolder"]}""".toRequestBody("application/json; charset=utf-8".toMediaType())
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(meta)
            .addPart(bytes.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        val text = execute(Request.Builder().url("$baseUrl/upload/drive/v3/files?uploadType=multipart&fields=id").post(body).build())
        return json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: throw IOException("Drive returned no id")
    }

    override fun read(id: String): ByteArray {
        val req = Request.Builder().url("$baseUrl/drive/v3/files/${android.net.Uri.encode(id)}?alt=media").build()
        return client.newCall(req.newBuilder().header("Authorization", "Bearer ${token()}").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Google Drive error ${r.code}")
            r.body?.byteStream()?.use { it.readBounded() } ?: ByteArray(0)
        }
    }

    override fun finalize(id: String, finalName: String): String {
        val body = """{"name":"$finalName"}""".toRequestBody("application/json; charset=utf-8".toMediaType())
        execute(Request.Builder().url("$baseUrl/drive/v3/files/${android.net.Uri.encode(id)}?fields=id").patch(body).build())
        return id
    }

    override fun delete(id: String) {
        execute(Request.Builder().url("$baseUrl/drive/v3/files/${android.net.Uri.encode(id)}").delete().build())
    }

    override fun list(): List<StoredBackup> {
        val text = execute(Request.Builder().url("$baseUrl/drive/v3/files?spaces=appDataFolder&pageSize=100&fields=files(id,name,size,modifiedTime)").build())
        val files = json.parseToJsonElement(text).jsonObject["files"]?.jsonArray.orEmpty()
        return files.mapNotNull {
            val o: JsonObject = it.jsonObject
            val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!BackupNames.isBackup(name) && !BackupNames.isTemp(name)) return@mapNotNull null
            StoredBackup(
                o["id"]!!.jsonPrimitive.content, name, o["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0,
                o["modifiedTime"]?.jsonPrimitive?.contentOrNull?.let { t -> runCatching { Instant.parse(t).toEpochMilli() }.getOrNull() } ?: 0,
            )
        }
    }
}

class BackupResult(val name: String, val sizeBytes: Long, val sha256: String)

/**
 * Creates, verifies, prunes and restores backups.
 *
 * A backup is never written under its final name directly: it is written as "*.tmp", read back and validated
 * (checksum and parse), and only then renamed. A crash or full disk therefore leaves at most a ".tmp" file, which
 * is ignored by restore and cleaned up on the next run.
 */
class BackupService(
    private val repository: StepRepository,
    private val db: StepwiseDatabase,
    private val clock: AppClock,
    private val appVersion: String,
) {
    suspend fun create(store: BackupStore, keep: Int): BackupResult {
        val now = clock.nowMs()
        val finalName = BackupNames.finalName(now, clock.zone())
        var tempId: String? = null
        try {
            val text = Codec.encode(repository.exportPayload(), now, appVersion)
            val bytes = text.toByteArray(Charsets.UTF_8)
            val tmpName = finalName.removeSuffix(BackupNames.SUFFIX) + BackupNames.TEMP_SUFFIX
            tempId = store.createTemp(tmpName, bytes)
            val back = store.read(tempId)
            if (!back.contentEquals(bytes)) throw IOException("The written backup does not match what was sent.")
            Codec.decode(String(back, Charsets.UTF_8)) // validates checksum and structure
            val id = store.finalize(tempId, finalName)
            tempId = null
            prune(store, keep, justCreated = id)
            val sha = Codec.sha256(text)
            db.backups().insert(BackupMetadata(createdAt = now, destination = store.label, name = finalName,
                sizeBytes = bytes.size.toLong(), sha256 = sha, status = "OK", schemaVersion = app.stepwise.data.StepwiseDocument.SCHEMA_VERSION))
            repository.updateSettings { it.copy(lastBackupAt = now) }
            return BackupResult(finalName, bytes.size.toLong(), sha)
        } catch (e: Exception) {
            tempId?.let { runCatching { store.delete(it) } }
            db.backups().insert(BackupMetadata(createdAt = now, destination = store.label, name = finalName, status = "FAILED",
                schemaVersion = app.stepwise.data.StepwiseDocument.SCHEMA_VERSION, error = e.message ?: e.javaClass.simpleName))
            throw e
        }
    }

    /** Keeps the newest [keep] valid backups and removes leftovers of interrupted runs. */
    private fun prune(store: BackupStore, keep: Int, justCreated: String) {
        val all = store.list()
        all.filter { BackupNames.isTemp(it.name) && it.id != justCreated }.forEach { runCatching { store.delete(it.id) } }
        val backups = all.filter { BackupNames.isBackup(it.name) }.sortedByDescending { it.name }
        backups.drop(keep.coerceAtLeast(1)).forEach { runCatching { store.delete(it.id) } }
    }

    fun listBackups(store: BackupStore): List<StoredBackup> =
        store.list().filter { BackupNames.isBackup(it.name) }.sortedByDescending { it.name }

    /** Reads and validates a backup without changing anything. Throws on a corrupt file. */
    fun inspect(store: BackupStore, backup: StoredBackup): app.stepwise.data.StepwisePayload =
        Codec.decode(String(store.read(backup.id), Charsets.UTF_8))

    suspend fun restore(store: BackupStore, backup: StoredBackup, replace: Boolean = true): Int =
        repository.restore(inspect(store, backup), replace)
}

/** Builds the stores that the user has switched on: the chosen folder and/or Google Drive. */
class BackupStoreFactory(
    private val context: Context,
    private val client: OkHttpClient,
    private val google: GoogleAuthorizer,
) {
    fun folderStore(uri: String): BackupStore = SafBackupStore(context, uri.toUri())

    suspend fun driveStore(): BackupStore {
        val token = google.driveToken() ?: throw IOException("Google Drive access was not granted.")
        return DriveBackupStore(client, { token })
    }

    suspend fun storesFor(s: app.stepwise.data.db.AppSettings): List<BackupStore> = buildList {
        if (s.backupTreeUri.isNotEmpty()) add(folderStore(s.backupTreeUri))
        if (s.backupToDrive) add(driveStore())
    }
}
