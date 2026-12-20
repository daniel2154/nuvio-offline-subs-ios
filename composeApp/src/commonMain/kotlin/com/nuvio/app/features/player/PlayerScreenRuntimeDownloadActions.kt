package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.DownloadEnqueueResult
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.SelectedPlayerSubtitle
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders
import com.nuvio.app.features.watchprogress.buildPlaybackVideoId

internal val PlayerScreenRuntime.canDownloadActivePlayback: Boolean
    get() {
        if (activeSourceUrl.isLocalSubtitleUri()) return false
        if (activeStream?.behaviorHints?.clearKeys != null) return false
        if (activeTorrentInfoHash != null) {
            return P2pSettingsRepository.isVisible
        }
        val directUrl = activeStream?.playableDirectUrl?.trim()?.takeIf { it.isNotBlank() }
            ?: activeSourceUrl.trim()
        return directUrl.isDownloadablePlaybackUrl()
    }

internal fun PlayerScreenRuntime.resolveSelectedSubtitleForDownload(): SelectedPlayerSubtitle? {
    selectedAddonSubtitle?.let { addon ->
        val matchingHeaders = externalSubtitles.firstOrNull { it.url == addon.url }?.headers.orEmpty()
        val label = buildString {
            append(addon.display.ifBlank { addon.language })
            val provider = addon.addonName
                ?.trim()
                ?.takeIf { it.isNotBlank() && !addon.display.contains(it, ignoreCase = true) }
            if (provider != null) {
                append(" • ")
                append(provider)
            }
        }
        return SelectedPlayerSubtitle(
            url = addon.url,
            language = addon.language,
            name = label,
            headers = matchingHeaders,
        )
    }

    if (selectedSubtitleIndex >= 0) {
        val selectedTrack = subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex }
        val matchedExternal = if (selectedTrack != null) {
            externalSubtitles.firstOrNull { it.url == selectedTrack.id }
                ?: externalSubtitles.firstOrNull { sub ->
                    !sub.name.isNullOrBlank() && selectedTrack.label.contains(sub.name, ignoreCase = true)
                }
                ?: externalSubtitles.singleOrNull { sub ->
                    SubtitleLanguageMatching.matchesLanguageCode(selectedTrack.language, sub.language)
                }
        } else {
            null
        }
        if (matchedExternal != null) {
            return SelectedPlayerSubtitle(
                url = matchedExternal.url,
                language = matchedExternal.language,
                name = matchedExternal.name ?: selectedTrack?.label,
                headers = matchedExternal.headers.orEmpty(),
            )
        }
    }

    return null
}

internal fun PlayerScreenRuntime.buildActiveDownloadStreamItem(): StreamItem? {
    val torrentHash = activeTorrentInfoHash?.trim()?.takeIf { it.isNotBlank() }
    val baseStream = activeStream ?: StreamItem(
        name = activeStreamTitle.takeIf { it.isNotBlank() },
        description = activeStreamSubtitle,
        addonName = activeProviderName.ifBlank { if (torrentHash != null) "Torrent" else "Stream" },
        addonId = activeProviderAddonId ?: if (torrentHash != null) "p2p" else "player",
    )

    if (torrentHash != null) {
        val trackerSources = activeTorrentTrackers
            .map { tracker -> if (tracker.startsWith("tracker:")) tracker else "tracker:$tracker" }
        return baseStream.copy(
            url = null,
            infoHash = torrentHash,
            fileIdx = activeTorrentFileIdx ?: baseStream.fileIdx,
            sources = (baseStream.sources + trackerSources).distinct(),
            externalSubtitles = externalSubtitles,
            behaviorHints = baseStream.behaviorHints.copy(
                filename = activeTorrentFilename ?: activeSourceFilename ?: baseStream.behaviorHints.filename,
            ),
        )
    }

    val directUrl = baseStream.playableDirectUrl?.trim()?.takeIf { it.isDownloadablePlaybackUrl() }
        ?: activeSourceUrl.trim().takeIf { it.isDownloadablePlaybackUrl() }
        ?: return null
    val mergedRequestHeaders = baseStream.behaviorHints.proxyHeaders?.request.orEmpty() + activeSourceHeaders
    val mergedResponseHeaders = baseStream.behaviorHints.proxyHeaders?.response.orEmpty() + activeSourceResponseHeaders
    val mergedProxyHeaders = if (mergedRequestHeaders.isEmpty() && mergedResponseHeaders.isEmpty()) {
        baseStream.behaviorHints.proxyHeaders
    } else {
        StreamProxyHeaders(
            request = mergedRequestHeaders.takeIf { it.isNotEmpty() },
            response = mergedResponseHeaders.takeIf { it.isNotEmpty() },
        )
    }
    return baseStream.copy(
        url = directUrl,
        infoHash = null,
        externalSubtitles = externalSubtitles,
        behaviorHints = baseStream.behaviorHints.copy(
            filename = activeSourceFilename ?: baseStream.behaviorHints.filename ?: activeStreamFilename,
            proxyHeaders = mergedProxyHeaders,
        ),
    )
}

internal fun PlayerScreenRuntime.downloadActivePlayback() {
    val stream = buildActiveDownloadStreamItem()
    if (stream == null) {
        NuvioToastController.show(DownloadEnqueueResult.MissingUrl.toastMessage())
        return
    }
    val resolvedVideoId = activeVideoId?.takeIf { it.isNotBlank() } ?: buildPlaybackVideoId(
        parentMetaId = parentMetaId,
        seasonNumber = activeSeasonNumber,
        episodeNumber = activeEpisodeNumber,
        fallbackVideoId = activeVideoId,
    )
    val result = DownloadsRepository.enqueueFromStream(
        contentType = contentType ?: parentMetaType,
        videoId = resolvedVideoId,
        parentMetaId = parentMetaId,
        parentMetaType = parentMetaType,
        title = title,
        logo = logo,
        poster = poster,
        background = background,
        seasonNumber = activeSeasonNumber,
        episodeNumber = activeEpisodeNumber,
        episodeTitle = activeEpisodeTitle,
        episodeThumbnail = activeEpisodeThumbnail,
        stream = stream,
        selectedSubtitle = resolveSelectedSubtitleForDownload(),
    )
    NuvioToastController.show(result.toastMessage())
}

private fun String.isDownloadablePlaybackUrl(): Boolean {
    val normalized = trim().lowercase()
    if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) return false
    val host = normalized.substringAfter("://").substringBefore('/').substringBefore(':')
    if (host == "127.0.0.1" || host == "localhost" || host == "[::1]") return false
    if (normalized.endsWith(".m3u8") || normalized.contains(".m3u8?")) return false
    if (normalized.endsWith(".mpd") || normalized.contains(".mpd?")) return false
    if (normalized.endsWith(".torrent") || normalized.contains(".torrent?")) return false
    return true
}
