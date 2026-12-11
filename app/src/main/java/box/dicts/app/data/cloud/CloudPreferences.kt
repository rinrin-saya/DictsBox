package box.dicts.app.data.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Cloud profiles and credentials never enter the ordinary processing/session export. */
data class CloudProfile(
    val repository: String = "",
    val branch: String = "",
    val directory: String = "scheme",
    val sourceTree: String = "",
    val targetTree: String = "",
    val downloadUrl: String = "",
    val downloadTasks: List<DownloadTask> = emptyList(),
    val legacyDownload: String = "",
    val fileName: String = "",
    val lastTarget: String = "",
    val lastCommit: String = "",
    val uploadBlacklist: String = "",
    val commitName: String = CommitIdentity.DEFAULT_NAME,
    val commitEmail: String = CommitIdentity.DEFAULT_EMAIL,
    val selectedDownloadIds: Set<String> = emptySet(),
) {
    fun commitIdentity() = CommitIdentity(commitName, commitEmail).normalized()
    fun location() = GitHubLocation(repository.trim(), branch.trim(), directory.trim())
    fun targetKey() = listOf(repository.trim().lowercase(java.util.Locale.ROOT), branch.trim(), directory.trim(), sourceTree).joinToString("\n")
}

internal class CloudPreferences(context: Context) {
    // Both slots stay in noBackupFilesDir, with different keys and authenticated contexts.
    private val file = AtomicFile(File(context.noBackupFilesDir, "cloud-profile-v1.json"))
    private val uploadAlias = "kirakira.cloud.token.v1"
    private val downloadAlias = "kirakira.cloud.download.token.v1"

    data class Saved(val profile: CloudProfile, val token: String, val error: String? = null,
        val downloadToken: String = "", val downloadError: String? = null) {
        override fun toString(): String = "SavedCloudConfiguration(redacted)"
    }

    // AtomicFile.openRead may discard .new; every instance shares this read/write lock.
    fun load(): Saved = synchronized(storageLock) { loadLocked() }

    /** null preserves that exact encrypted slot; only an explicit empty edit clears its key. */
    fun save(profile: CloudProfile, token: String?, downloadToken: String? = null) = synchronized(storageLock) {
        saveLocked(profile, token, downloadToken)
    }

    private fun loadLocked(): Saved {
        if (!file.baseFile.exists()) return Saved(CloudProfile(downloadTasks = DownloadTasks.initialTasks()), "")
        val json = file.openRead().bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        val download = DownloadProfileMigration.read(json)
        val tasks = DownloadTasks.read(json, download.url, download.fileName)
        val profile = CloudProfile(
            repository = json.optString("repository"), branch = json.optString("branch"),
            directory = json.optString("directory", "scheme"), sourceTree = json.optString("sourceTree"),
            targetTree = json.optString("targetTree"), uploadBlacklist = json.optString("uploadBlacklist"),
            commitName = json.optString("commitName", CommitIdentity.DEFAULT_NAME),
            commitEmail = json.optString("commitEmail", CommitIdentity.DEFAULT_EMAIL),
            downloadUrl = download.url, legacyDownload = download.legacy, fileName = download.fileName,
            downloadTasks = tasks, selectedDownloadIds = DownloadTasks.readSelection(json, tasks),
            lastTarget = json.optString("lastTarget"), lastCommit = json.optString("lastCommit"),
        )
        fun credential(field: String, ivField: String, alias: String): Pair<String, String?> {
            val encrypted = json.optString(field)
            if (encrypted.isEmpty()) return "" to null
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(alias, false),
                    GCMParameterSpec(128, Base64.decode(json.getString(ivField), Base64.NO_WRAP)))
                cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
                String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8) to null
            } catch (_: Exception) {
                "" to "${if (field == "token") "上传" else "下载"}Token无法解密，请重新输入；该页原凭据已保留"
            }
        }
        // The original token/iv and alias remain upload-only. Never copy them to download.
        val upload = credential("token", "iv", uploadAlias)
        val incoming = credential("downloadToken", "downloadIv", downloadAlias)
        return Saved(profile, upload.first, upload.second, incoming.first, incoming.second)
    }

    private fun saveLocked(profile: CloudProfile, token: String?, downloadToken: String?) {
        val previous = if ((token == null || downloadToken == null) && file.baseFile.exists())
            file.openRead().bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) } else JSONObject()
        val json = JSONObject().apply {
            put("repository", profile.repository); put("branch", profile.branch); put("directory", profile.directory)
            put("sourceTree", profile.sourceTree); put("targetTree", profile.targetTree)
            put("uploadBlacklist", profile.uploadBlacklist)
            put("commitName", profile.commitName); put("commitEmail", profile.commitEmail)
            put("downloadUrl", profile.downloadUrl); put("fileName", profile.fileName)
            put("legacyDownload", profile.legacyDownload)
            put("downloadTasks", DownloadTasks.json(profile.downloadTasks))
            put("selectedDownloadIds", DownloadTasks.selectionJson(profile.downloadTasks, profile.selectedDownloadIds))
            put("lastTarget", profile.lastTarget); put("lastCommit", profile.lastCommit)
        }
        fun credential(value: String?, field: String, ivField: String, alias: String) {
            if (value == null) {
                // Preserve even malformed/undecryptable bytes until this slot is explicitly edited.
                for (name in listOf(field, ivField)) if (previous.has(name)) json.put(name, previous.get(name))
            } else if (value.isNotEmpty()) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key(alias, true))
                cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
                json.put(ivField, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                json.put(field, Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
            }
        }
        credential(token, "token", "iv", uploadAlias)
        credential(downloadToken, "downloadToken", "downloadIv", downloadAlias)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
            // AtomicFile logs some publication failures rather than throwing them.
            if (!file.baseFile.isFile || !file.baseFile.readBytes().contentEquals(bytes)) {
                throw CloudException("自动保存未完成，请检查应用存储后重试")
            }
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
        // Never delete another slot's key, or a preserved unreadable slot's key.
        if (token == "") clearTokenKey(uploadAlias)
        if (downloadToken == "") clearTokenKey(downloadAlias)
    }

    private fun clearTokenKey(alias: String) {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
    }

    private companion object { val storageLock = Any() }

    private fun key(alias: String, create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) throw CloudException("Token密钥不可用")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
}
