package com.nuvio.app.features.downloads

import com.nuvio.app.features.autosync.AutoSyncSubtitleHttp
import com.nuvio.app.features.player.PlayerSubtitleCueParser
import com.nuvio.app.features.player.isLocalSubtitleUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val SUBTITLE_DOWNLOAD_TIMEOUT_MS = 15_000L
private const val MAX_SUBTITLE_BYTES = 4 * 1024 * 1024

internal object DownloadSelectedSubtitle {
    suspend fun ensureSavedForTransfer(item: DownloadItem): String? {
        DownloadsPlatformDownloader.resolveCompanionSrtUri(item.localSubtitlePath, item.fileName)
            ?.let { return it }
        val sourceUrl = item.selectedSubtitleSourceUrl?.takeIf { it.isNotBlank() } ?: return null
        return downloadAndSaveAsSrt(
            destinationFileName = item.fileName,
            subtitle = SelectedPlayerSubtitle(
                url = sourceUrl,
                language = item.localSubtitleLanguage ?: "und",
                name = item.localSubtitleName,
                headers = item.selectedSubtitleHeaders,
            ),
        )
    }

    suspend fun downloadAndSaveAsSrt(
        destinationFileName: String,
        subtitle: SelectedPlayerSubtitle,
    ): String? = withContext(Dispatchers.Default) {
        val url = subtitle.url.trim()
        if (url.isBlank()) return@withContext null

        val rawText = fetchRawSubtitleText(url = url, headers = subtitle.headers, language = subtitle.language)
            ?: return@withContext null
        val srtText = normalizeToSrt(rawText = rawText, sourceUrl = url) ?: return@withContext null
        DownloadsPlatformDownloader.writeCompanionSrtFile(destinationFileName, srtText)
    }

    internal fun normalizeToSrt(rawText: String, sourceUrl: String): String? {
        val cleaned = rawText
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (cleaned.isEmpty()) return null

        val cues = PlayerSubtitleCueParser.parse(cleaned, sourceUrl)
        if (cues.isEmpty()) return null

        return if (PlayerSubtitleCueParser.fileExtension(cleaned, sourceUrl) == "srt") {
            cleaned + "\n"
        } else {
            buildString {
                cues.forEachIndexed { index, cue ->
                    if (index > 0) append("\n\n")
                    append(index + 1)
                    append('\n')
                    append(formatSrtTimestamp(cue.startTimeMs))
                    append(" --> ")
                    append(formatSrtTimestamp(cue.endTimeMs))
                    append('\n')
                    append(cue.text.trim())
                }
                append('\n')
            }
        }
    }

    private suspend fun fetchRawSubtitleText(
        url: String,
        headers: Map<String, String>,
        language: String,
    ): String? {
        if (url.isLocalSubtitleUri()) {
            return DownloadsPlatformDownloader.readLocalTextFile(url)
        }
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return try {
            withTimeoutOrNull(SUBTITLE_DOWNLOAD_TIMEOUT_MS) {
                val response = AutoSyncSubtitleHttp.get(
                    url = url,
                    headers = headers,
                    maxResponseBodyBytes = MAX_SUBTITLE_BYTES,
                    languageHint = language,
                )
                response.body.takeIf { response.status in 200..299 && it.isNotBlank() }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
    }
}

private fun formatSrtTimestamp(timeMs: Long): String {
    val clamped = timeMs.coerceAtLeast(0L)
    val hours = clamped / 3_600_000L
    val minutes = (clamped % 3_600_000L) / 60_000L
    val seconds = (clamped % 60_000L) / 1_000L
    val millis = clamped % 1_000L
    return "${twoDigits(hours)}:${twoDigits(minutes)}:${twoDigits(seconds)},${threeDigits(millis)}"
}

private fun twoDigits(value: Long): String =
    if (value < 10L) "0$value" else value.toString()

private fun threeDigits(value: Long): String = when {
    value < 10L -> "00$value"
    value < 100L -> "0$value"
    else -> value.toString()
}
