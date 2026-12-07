package com.universaldownloader.core.download

import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.RoomDatabase
import com.universaldownloader.core.model.DownloadItem
import com.universaldownloader.core.model.DownloadStatus
import com.universaldownloader.core.model.DownloadType

/**
 * Entidade Room espelhando [DownloadItem], com os campos extras que o
 * worker precisa para retomar/executar o download sem re-extrair o link:
 * as URLs dos streams escolhidos, a pasta de saída e a duração.
 *
 * - [type] e [status] são guardados como `enum.name` (ex.: "VIDEO", "PAUSED").
 * - [filePath] guarda a URI de saída (MediaStore ou SAF) quando concluído.
 * - [videoStreamUrl]/[audioStreamUrl] são as URLs reais dos streams
 *   escolhidos na extração (nunca inventadas).
 * - [audioBitrateKbps] é o bitrate MP3 pedido (128/192/320) para downloads
 *   de áudio; null para vídeo.
 */
@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val title: String,
    val sourceUrl: String,
    val type: String,
    val qualityLabel: String,
    val progress: Int,
    val status: String,
    val filePath: String?,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val thumbnailUrl: String?,
    val errorMessage: String?,
    val createdAt: Long,
    val videoStreamUrl: String?,
    val audioStreamUrl: String?,
    val outputDirUri: String?,
    val videoOnly: Boolean,
    val audioBitrateKbps: Int?,
    val durationSeconds: Long,
    /**
     * v1.0.8: IDs de formato do yt-dlp para `-f` (ex.: "137+140"), só
     * quando o usuário ESCOLHEU a qualidade na tela e a análise veio do
     * yt-dlp. Null = caminho rápido (só o sorter `-S`, nenhum `-f`).
     */
    val ytdlpFormat: String? = null
)

@Database(entities = [DownloadEntity::class], version = 2, exportSchema = false)
abstract class DownloadDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao

    companion object {
        /** v1.0.8: nova coluna `ytdlpFormat` (histórico existente preservado). */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN ytdlpFormat TEXT")
            }
        }
    }
}

/** Entidade -> modelo usado pela UI. */
fun DownloadEntity.toDownloadItem(): DownloadItem = DownloadItem(
    id = id,
    title = title,
    sourceUrl = sourceUrl,
    type = runCatching { DownloadType.valueOf(type) }.getOrDefault(DownloadType.VIDEO),
    qualityLabel = qualityLabel,
    progress = progress,
    status = runCatching { DownloadStatus.valueOf(status) }.getOrDefault(DownloadStatus.QUEUED),
    filePath = filePath,
    totalBytes = totalBytes,
    downloadedBytes = downloadedBytes,
    thumbnailUrl = thumbnailUrl,
    errorMessage = errorMessage,
    createdAt = createdAt
)

/** Modelo -> entidade, preservando os campos extras do worker. */
fun DownloadItem.toEntity(
    videoStreamUrl: String?,
    audioStreamUrl: String?,
    outputDirUri: String?,
    videoOnly: Boolean,
    audioBitrateKbps: Int?,
    durationSeconds: Long,
    ytdlpFormat: String? = null
): DownloadEntity = DownloadEntity(
    id = id,
    title = title,
    sourceUrl = sourceUrl,
    type = type.name,
    qualityLabel = qualityLabel,
    progress = progress,
    status = status.name,
    filePath = filePath,
    totalBytes = totalBytes,
    downloadedBytes = downloadedBytes,
    thumbnailUrl = thumbnailUrl,
    errorMessage = errorMessage,
    createdAt = createdAt,
    videoStreamUrl = videoStreamUrl,
    audioStreamUrl = audioStreamUrl,
    outputDirUri = outputDirUri,
    videoOnly = videoOnly,
    audioBitrateKbps = audioBitrateKbps,
    durationSeconds = durationSeconds,
    ytdlpFormat = ytdlpFormat
)
