package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.vault.Vault
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The readable part of a stored snapshot. The server is that of the session, which may differ
 * from where the connection leads since it was edited. Null in files of older versions.
 */
@Serializable
data class SnapshotInfo(
    val id: String,
    val connectionId: Long,
    val title: String,
    val host: String? = null,
    val port: Int? = null,
)

/**
 * Encrypted snapshots of paused mosh sessions.
 *
 * Each may be used only once: continuing twice from the same state would encrypt different
 * data with the same nonce, which breaks mosh's encryption. So [take] and [delete] return only
 * after the file is gone from the disk itself, not just from the cache.
 */
class SnapshotStore(private val directory: File, private val vault: Vault) {
    /** Returns false if it could not be saved, which costs the session only if the app is killed. */
    suspend fun write(info: SnapshotInfo, snapshot: ByteArray): Boolean {
        val header = Json.encodeToString(info)
        val sealed = vault.sealForLater(header, snapshot) ?: return false
        return withContext(Dispatchers.IO) {
            try {
                directory.mkdirs()
                val temporary = File(directory, info.id + TEMPORARY)
                FileOutputStream(temporary).use {
                    it.write(header.toByteArray() + SEPARATOR + sealed)
                    it.fd.sync()
                }
                if (!temporary.renameTo(file(info.id))) throw IOException("cannot rename")
                syncDirectory()
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    suspend fun list(): List<SnapshotInfo> = withContext(Dispatchers.IO) {
        val (complete, partial) = directory.listFiles().orEmpty().partition { it.name.endsWith(COMPLETE) }
        partial.forEach(File::delete)
        complete.sortedBy(File::lastModified).mapNotNull { read(it)?.first }
    }

    /** Decrypts a snapshot and removes it. Throws, and keeps it, if the vault stays locked. */
    suspend fun take(id: String): ByteArray? {
        val (info, sealed) = withContext(Dispatchers.IO) { read(file(id)) } ?: return null
        val snapshot = vault.openForLater(Json.encodeToString(info), sealed)
        delete(id)
        return snapshot
    }

    /** @throws IOException if the file may still exist. */
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        val file = file(id)
        if (file.exists()) {
            if (!file.delete()) throw IOException("cannot delete the saved session")
            syncDirectory()
        }
    }

    private fun file(id: String) = File(directory, id + COMPLETE)

    private fun read(file: File): Pair<SnapshotInfo, ByteArray>? = try {
        val content = file.readBytes()
        val end = content.indexOf(SEPARATOR)
        val info = Json.decodeFromString<SnapshotInfo>(String(content, 0, end.coerceAtLeast(0)))
        info to content.copyOfRange(end + 1, content.size)
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    private fun syncDirectory() = FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }

    private companion object {
        const val COMPLETE = ".mosh"
        const val TEMPORARY = ".part"
        const val SEPARATOR = '\n'.code.toByte()
    }
}
