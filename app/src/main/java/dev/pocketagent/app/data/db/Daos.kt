package dev.pocketagent.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC, createdAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE id = :id")
    fun observe(id: String): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun get(id: String): SessionEntity?

    // ABORT on purpose: REPLACE would delete the row and cascade-wipe messages.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: SessionEntity)

    @Query("UPDATE sessions SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, updatedAt: Long)

    @Query("UPDATE sessions SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MessageDao {
    @Transaction
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY seq ASC, createdAt ASC")
    fun observeForSession(sessionId: String): Flow<List<MessageWithParts>>

    @Transaction
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY seq ASC, createdAt ASC")
    suspend fun getForSession(sessionId: String): List<MessageWithParts>

    @Query("SELECT COALESCE(MAX(seq), 0) FROM messages WHERE sessionId = :sessionId")
    suspend fun maxSeq(sessionId: String): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: MessageEntity)

    @Query("UPDATE messages SET error = :error WHERE id = :id")
    suspend fun updateError(id: String, error: String?)

    @Query("SELECT * FROM parts WHERE id = :id")
    suspend fun getPart(id: String): PartEntity?

    @Query("SELECT COUNT(*) FROM parts WHERE messageId = :messageId AND type = 'tool'")
    suspend fun countToolParts(messageId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPart(part: PartEntity)
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY name COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY name COLLATE NOCASE ASC")
    suspend fun getAll(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE name = :name")
    suspend fun get(name: String): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MemoryEntity)

    @Query("DELETE FROM memories WHERE name = :name")
    suspend fun delete(name: String)
}

@Dao
interface PermissionDao {
    @Query("SELECT toolName FROM always_permissions")
    fun observeAll(): Flow<List<String>>

    @Query("SELECT toolName FROM always_permissions")
    suspend fun getAll(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun grant(entity: AlwaysPermissionEntity)

    @Query("DELETE FROM always_permissions WHERE toolName = :toolName")
    suspend fun revoke(toolName: String)
}
