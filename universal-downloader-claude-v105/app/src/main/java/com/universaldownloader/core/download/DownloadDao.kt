package com.universaldownloader.core.download

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

    /** Todos os downloads, mais recentes primeiro (a UI separa vídeo/áudio por tipo). */
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DownloadEntity?

    /** Busca por URL + tipo + qualidade — usada para detectar duplicados. */
    @Query(
        "SELECT * FROM downloads " +
            "WHERE sourceUrl = :url AND type = :type AND qualityLabel = :qualityLabel " +
            // v1.0.5: download que FALHOU ou foi CANCELADO não bloqueia
            // uma nova tentativa ("Esse download já existe" travava tudo).
            "AND status NOT IN ('FAILED', 'CANCELLED') " +
            "LIMIT 1"
    )
    suspend fun findDuplicate(url: String, type: String, qualityLabel: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: DownloadEntity)

    @Update
    suspend fun update(item: DownloadEntity)

    @Delete
    suspend fun delete(item: DownloadEntity)

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteById(id: String)
}
