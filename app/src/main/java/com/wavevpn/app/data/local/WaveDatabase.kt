package com.wavevpn.app.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.Subscription
import com.wavevpn.app.domain.model.VpnProtocol
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val lastUpdated: Long,
    val uploadBytes: Long,
    val downloadBytes: Long,
    val totalBytes: Long,
    val expireTimestamp: Long,
    val serverCount: Int,
    val autoUpdateEnabled: Boolean,
    val lastError: String?
)

@Entity(
    tableName = "servers",
    foreignKeys = [
        ForeignKey(
            entity = SubscriptionEntity::class,
            parentColumns = ["id"],
            childColumns = ["subscriptionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("subscriptionId"), Index("countryCode")]
)
data class ServerEntity(
    @PrimaryKey val id: String,
    val subscriptionId: String,
    val name: String,
    val protocol: String,
    val address: String,
    val port: Int,
    val countryCode: String,
    val flagEmoji: String,
    val rawUri: String,
    val uuidOrPassword: String,
    val security: String,
    val network: String,
    val sni: String,
    val publicKey: String,
    val shortId: String,
    val flow: String,
    val fingerprint: String,
    val path: String,
    val host: String,
    val alpn: String,
    val cipher: String,
    val obfs: String,
    val obfsPassword: String,
    val allowInsecure: Boolean,
    val extraConfig: String = "",
    val latencyMs: Long?,
    val lastTestedAt: Long,
    val isFavorite: Boolean = false
)

fun SubscriptionEntity.toDomain(): Subscription = Subscription(
    id = id,
    name = name,
    url = url,
    lastUpdated = lastUpdated,
    uploadBytes = uploadBytes,
    downloadBytes = downloadBytes,
    totalBytes = totalBytes,
    expireTimestamp = expireTimestamp,
    serverCount = serverCount,
    autoUpdateEnabled = autoUpdateEnabled,
    lastError = lastError
)

fun Subscription.toEntity(): SubscriptionEntity = SubscriptionEntity(
    id = id,
    name = name,
    url = url,
    lastUpdated = lastUpdated,
    uploadBytes = uploadBytes,
    downloadBytes = downloadBytes,
    totalBytes = totalBytes,
    expireTimestamp = expireTimestamp,
    serverCount = serverCount,
    autoUpdateEnabled = autoUpdateEnabled,
    lastError = lastError
)

fun ServerEntity.toDomain(): ServerNode = ServerNode(
    id = id,
    subscriptionId = subscriptionId,
    name = name,
    protocol = VpnProtocol.fromString(protocol),
    address = address,
    port = port,
    countryCode = countryCode,
    flagEmoji = flagEmoji,
    rawUri = rawUri,
    uuidOrPassword = uuidOrPassword,
    security = security,
    network = network,
    sni = sni,
    publicKey = publicKey,
    shortId = shortId,
    flow = flow,
    fingerprint = fingerprint,
    path = path,
    host = host,
    alpn = alpn,
    cipher = cipher,
    obfs = obfs,
    obfsPassword = obfsPassword,
    allowInsecure = allowInsecure,
    extraConfig = extraConfig,
    latencyMs = latencyMs,
    lastTestedAt = lastTestedAt,
    isFavorite = isFavorite
)

fun ServerNode.toEntity(): ServerEntity = ServerEntity(
    id = id,
    subscriptionId = subscriptionId,
    name = name,
    protocol = protocol.name,
    address = address,
    port = port,
    countryCode = countryCode,
    flagEmoji = flagEmoji,
    rawUri = rawUri,
    uuidOrPassword = uuidOrPassword,
    security = security,
    network = network,
    sni = sni,
    publicKey = publicKey,
    shortId = shortId,
    flow = flow,
    fingerprint = fingerprint,
    path = path,
    host = host,
    alpn = alpn,
    cipher = cipher,
    obfs = obfs,
    obfsPassword = obfsPassword,
    allowInsecure = allowInsecure,
    extraConfig = extraConfig,
    latencyMs = latencyMs,
    lastTestedAt = lastTestedAt,
    isFavorite = isFavorite
)

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions ORDER BY lastUpdated DESC")
    fun observeAll(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM subscriptions")
    suspend fun getAll(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): SubscriptionEntity?

    /**
     * In-place upsert that NEVER triggers SQLite's DELETE+INSERT cascade on child `servers` rows.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(subscription: SubscriptionEntity): Long

    @Update
    suspend fun update(subscription: SubscriptionEntity)

    @Transaction
    suspend fun upsert(subscription: SubscriptionEntity) {
        if (insertIgnore(subscription) == -1L) {
            update(subscription)
        }
    }

    @Query("DELETE FROM subscriptions WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ServerDao {
    @Query(
        """
        SELECT * FROM servers
        ORDER BY isFavorite DESC,
                 CASE WHEN countryCode = 'FR' THEN 0 ELSE 1 END,
                 CASE WHEN latencyMs IS NOT NULL AND latencyMs > 0 THEN latencyMs ELSE 999999 END ASC,
                 name ASC
        """
    )
    fun observeAll(): Flow<List<ServerEntity>>

    @Query("SELECT * FROM servers")
    suspend fun getAll(): List<ServerEntity>

    @Query("SELECT * FROM servers WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ServerEntity?

    @Query("SELECT * FROM servers WHERE subscriptionId = :subscriptionId")
    suspend fun getBySubscription(subscriptionId: String): List<ServerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(servers: List<ServerEntity>)

    @Query("DELETE FROM servers WHERE subscriptionId = :subscriptionId")
    suspend fun deleteBySubscription(subscriptionId: String)

    @Query("DELETE FROM servers WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    /**
     * Atomically updates a subscription's servers in place inside ONE SQLite transaction
     * so `observeAll()` NEVER emits an empty/disappearing list while refreshing.
     */
    @Transaction
    suspend fun replaceSubscriptionServersInPlace(
        subscriptionId: String,
        newServers: List<ServerEntity>
    ) {
        if (newServers.isEmpty()) {
            deleteBySubscription(subscriptionId)
            return
        }
        upsertAll(newServers)
        val keepIds = newServers.mapTo(HashSet(newServers.size)) { it.id }
        val staleIds = getBySubscription(subscriptionId)
            .asSequence()
            .map { it.id }
            .filter { it !in keepIds }
            .toList()
        if (staleIds.isNotEmpty()) {
            staleIds.chunked(500).forEach { chunk ->
                deleteByIds(chunk)
            }
        }
    }

    @Query("UPDATE servers SET latencyMs = :latencyMs, lastTestedAt = :testedAt WHERE id = :serverId")
    suspend fun updateLatency(serverId: String, latencyMs: Long, testedAt: Long)

    /**
     * Updates multiple server latencies inside ONE SQLite transaction so Room Flow observers
     * emit once per batch rather than firing 50+ times during auto-select or ping-all sweeps.
     */
    @Transaction
    suspend fun updateLatenciesBatch(updates: Map<String, Long>, testedAt: Long) {
        if (updates.isEmpty()) return
        for ((serverId, latencyMs) in updates) {
            updateLatency(serverId, latencyMs, testedAt)
        }
    }

    @Query("UPDATE servers SET isFavorite = :isFavorite WHERE id = :serverId")
    suspend fun updateFavorite(serverId: String, isFavorite: Boolean)

    @Query("DELETE FROM servers WHERE id = :serverId")
    suspend fun deleteById(serverId: String)
}

@Database(
    entities = [SubscriptionEntity::class, ServerEntity::class],
    version = 3,
    exportSchema = false
)
abstract class WaveDatabase : RoomDatabase() {
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun serverDao(): ServerDao

    companion object {
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE servers ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE servers ADD COLUMN extraConfig TEXT NOT NULL DEFAULT ''")
            }
        }
    }
}
