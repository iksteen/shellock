package org.thegraveyard.shellock.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
abstract class ConnectionDao {
    @Query("SELECT * FROM connection ORDER BY CASE WHEN name = '' THEN host ELSE name END COLLATE NOCASE")
    abstract fun all(): Flow<List<Connection>>

    @Query("SELECT * FROM connection WHERE id = :id")
    abstract suspend fun get(id: Long): Connection?

    @Upsert
    protected abstract suspend fun upsert(connection: Connection): Long

    @Query("DELETE FROM startup_snippet WHERE connectionId = :connectionId")
    protected abstract suspend fun clearSnippets(connectionId: Long)

    @Insert
    protected abstract suspend fun insertSnippets(snippets: List<StartupSnippet>)

    @Query(
        "SELECT snippet.* FROM snippet JOIN startup_snippet ON snippetId = snippet.id " +
            "WHERE connectionId = :connectionId ORDER BY position",
    )
    abstract suspend fun startupSnippets(connectionId: Long): List<Snippet>

    /** Adds what was entered while connecting. Null leaves a field as it is. */
    @Query(
        "UPDATE connection SET username = COALESCE(:username, username), " +
            "password = COALESCE(:password, password), keyId = COALESCE(:keyId, keyId) WHERE id = :id",
    )
    abstract suspend fun keepLogin(id: Long, username: String?, password: ByteArray?, keyId: Long?)

    /** Returns the connection's ID. */
    @Transaction
    open suspend fun save(connection: Connection, snippetIds: List<Long>): Long {
        val id = upsert(connection).takeIf { it != -1L } ?: connection.id
        clearSnippets(id)
        insertSnippets(snippetIds.mapIndexed { index, snippet -> StartupSnippet(id, index, snippet) })
        return id
    }

    @Query("DELETE FROM connection WHERE id = :id")
    abstract suspend fun delete(id: Long)
}

@Dao
interface IdentityDao {
    @Query("SELECT * FROM identity ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<Identity>>

    @Query("SELECT * FROM identity WHERE id = :id")
    suspend fun get(id: Long): Identity?

    /** An identity that asks every time and uses this key. */
    @Query("SELECT * FROM identity WHERE keyId = :keyId AND alwaysAsk ORDER BY name COLLATE NOCASE LIMIT 1")
    suspend fun askingForKey(keyId: Long): Identity?

    @Upsert
    suspend fun save(identity: Identity)

    @Query("DELETE FROM identity WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface KeyDao {
    @Query("SELECT * FROM ssh_key ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<SshKey>>

    @Query("SELECT * FROM ssh_key WHERE id = :id")
    suspend fun get(id: Long): SshKey?

    @Insert
    suspend fun insert(key: SshKey): Long

    @Query("UPDATE ssh_key SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("UPDATE ssh_key SET privateKey = :sealed, alwaysAsk = :alwaysAsk WHERE id = :id")
    suspend fun reseal(id: Long, sealed: ByteArray, alwaysAsk: Boolean)

    @Query("DELETE FROM ssh_key WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface SnippetDao {
    @Query("SELECT * FROM snippet ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<Snippet>>

    /** Returns the ID of a new snippet, and -1 for one that existed. */
    @Upsert
    suspend fun save(snippet: Snippet): Long

    @Query("DELETE FROM snippet WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
abstract class KnownHostDao {
    @Query("SELECT * FROM known_host ORDER BY host, port, algorithm")
    abstract fun all(): Flow<List<KnownHost>>

    @Query("SELECT * FROM known_host WHERE host = :host AND port = :port")
    abstract suspend fun forHost(host: String, port: Int): List<KnownHost>

    /** Never replaces a key: a changed key has to be removed first. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insert(host: KnownHost)

    /** Adds the first key of a host. Returns the keys that it already had; then nothing is added. */
    @Transaction
    open suspend fun insertFirst(host: KnownHost): List<KnownHost> {
        val known = forHost(host.host, host.port)
        if (known.isEmpty()) insert(host)
        return known
    }

    @Delete
    abstract suspend fun delete(host: KnownHost)
}

@Dao
abstract class VaultDao {
    @Query("SELECT * FROM vault_key")
    abstract fun keys(): Flow<List<VaultKey>>

    @Query("SELECT * FROM vault_key WHERE name = :name")
    abstract suspend fun get(name: String): VaultKey?

    @Insert
    abstract suspend fun insert(keys: List<VaultKey>)

    @Query("DELETE FROM vault_key")
    protected abstract suspend fun deleteKeys()

    @Query("DELETE FROM ssh_key")
    protected abstract suspend fun deleteSshKeys()

    @Query("UPDATE identity SET password = NULL")
    protected abstract suspend fun clearIdentityPasswords()

    @Query("UPDATE connection SET password = NULL")
    protected abstract suspend fun clearConnectionPasswords()

    /** Removes the vault with everything that only it could decrypt. */
    @Transaction
    open suspend fun reset() {
        deleteKeys()
        deleteSshKeys()
        clearIdentityPasswords()
        clearConnectionPasswords()
    }
}

@Database(
    entities = [
        SshKey::class, Identity::class, Connection::class, Snippet::class,
        StartupSnippet::class, KnownHost::class, VaultKey::class,
    ],
    version = 3,
)
abstract class ShellockDatabase : RoomDatabase() {
    abstract fun connections(): ConnectionDao
    abstract fun identities(): IdentityDao
    abstract fun keys(): KeyDao
    abstract fun snippets(): SnippetDao
    abstract fun knownHosts(): KnownHostDao
    abstract fun vault(): VaultDao
}

/** Public keys were stored as a whole line: algorithm, key and the name at the time. */
private val BarePublicKeys = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE ssh_key SET publicKey = substr(publicKey, instr(publicKey, ' ') + 1) || ' '")
        db.execSQL("UPDATE ssh_key SET publicKey = substr(publicKey, 1, instr(publicKey, ' ') - 1)")
    }
}

private val RemoteCopy = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) = db.execSQL("ALTER TABLE connection ADD COLUMN remoteCopy INTEGER")
}

val Migrations = arrayOf(BarePublicKeys, RemoteCopy)
