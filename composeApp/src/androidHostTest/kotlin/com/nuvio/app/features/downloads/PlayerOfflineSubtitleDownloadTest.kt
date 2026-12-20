package com.nuvio.app.features.downloads

import android.app.Application
import android.content.Context
import androidx.compose.ui.Modifier
import androidx.media3.common.C
import com.nuvio.app.features.player.AudioTrack
import com.nuvio.app.features.player.OFFLINE_DEFAULT_SUBTITLE_TRACK_ID
import com.nuvio.app.features.player.PersistedPlayerTrackPreference
import com.nuvio.app.features.player.PersistedSubtitleSelectionType
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerScreenArgs
import com.nuvio.app.features.player.PlayerScreenRuntime
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.PlayerSettingsUiState
import com.nuvio.app.features.player.PlayerTrackPreferenceStorage
import com.nuvio.app.features.player.SubtitleLanguageOption
import com.nuvio.app.features.player.SubtitleStyleState
import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.refreshTracks
import com.nuvio.app.features.player.resetIdentityStateIfNeeded
import com.nuvio.app.features.player.startupSubtitleConfigurations
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import java.io.File
import java.net.URI
import java.nio.charset.Charset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerOfflineSubtitleDownloadTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var context: Context

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        listOf(
            "nuvio_downloads",
            "nuvio_player_track_preferences",
            "nuvio_watch_progress",
            "nuvio_player_settings",
        ).forEach { prefs ->
            context.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().clear().commit()
        }
        DownloadsStorage.initialize(context)
        DownloadsPlatformDownloader.initialize(context)
        DownloadsRepository.clearLocalState()
        PlayerTrackPreferenceStorage.initialize(context)
        PlayerSettingsStorage.initialize(context)
        WatchProgressStorage.initialize(context)
        WatchProgressRepository.clearLocalState()
        File(context.filesDir, "downloads").deleteRecursively()
        File(context.filesDir, "download-transfers").deleteRecursively()
    }

    @After
    fun teardown() {
        scope.cancel()
        DownloadsRepository.clearLocalState()
        WatchProgressRepository.clearLocalState()
        File(context.filesDir, "downloads").deleteRecursively()
        File(context.filesDir, "download-transfers").deleteRecursively()
    }

    @Test
    fun companionSrtSavedAlongsideVideoWithUtf8HebrewAndCleanedUpOnDelete(): Unit = runBlocking {
        MockWebServer().use { server ->
            val hebrewSrt = "1\n00:00:01,000 --> 00:00:03,000\nשלום עולם\n"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/sub.srt" -> MockResponse().setBody(hebrewSrt)
                    "/video.mkv" -> MockResponse().setBody("video-payload")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val scheduler = DownloadsPlatformDownloader.scheduler(context)
            val subtitleUrl = server.url("/sub.srt").toString()
            val item = downloadItem(server.url("/video.mkv").toString(), id = "dl-utf8").copy(
                fileName = "Movie_1.mkv",
                localSubtitleLanguage = "he",
                localSubtitleName = "Hebrew • Wizdom",
                selectedSubtitleSourceUrl = subtitleUrl,
            )

            val transfer = scheduler.store.begin(item)
            assertFalse(scheduler.execute(transfer) { })

            val restored = scheduler.restore(item)
            assertEquals(DownloadStatus.Completed, restored.status)

            val expectedSrt = File(File(context.filesDir, "downloads"), "Movie_1.srt")
            assertTrue(expectedSrt.isFile)
            assertEquals(hebrewSrt, expectedSrt.readText(Charsets.UTF_8))
            assertEquals(expectedSrt.toURI().toString(), restored.localSubtitlePath)
            assertEquals(expectedSrt.parentFile, File(URI(restored.localFileUri!!)).parentFile)

            val encoded = Json.encodeToString(restored)
            val decoded = Json.decodeFromString<DownloadItem>(encoded)
            assertEquals(restored.localSubtitlePath, decoded.localSubtitlePath)
            assertEquals("he", decoded.localSubtitleLanguage)

            scheduler.remove(item.fileName)
            DownloadsPlatformDownloader.removeFile(restored.localFileUri)
            assertFalse(expectedSrt.exists())
        }
    }

    @Test
    fun legacyWindows1255HebrewAndVttConvertCleanlyToUtf8Srt(): Unit = runBlocking {
        MockWebServer().use { server ->
            val win1255Bytes = "1\r\n00:00:01,000 --> 00:00:03,000\r\nכתוביות בעברית\r\n"
                .toByteArray(Charset.forName("windows-1255"))
            val vttBody = "WEBVTT\n\n00:00:01.250 --> 00:00:03.500\nשלום\n"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/win1255.srt" -> MockResponse().setBody(Buffer().write(win1255Bytes))
                    "/web.vtt" -> MockResponse().setBody(vttBody)
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val winUri = DownloadSelectedSubtitle.downloadAndSaveAsSrt(
                destinationFileName = "Legacy_Movie.mp4",
                subtitle = SelectedPlayerSubtitle(
                    url = server.url("/win1255.srt").toString(),
                    language = "he",
                    name = "Hebrew",
                ),
            )
            assertNotNull(winUri)
            val winText = File(URI(winUri)).readText(Charsets.UTF_8)
            assertTrue(winText.contains("כתוביות בעברית"))
            assertFalse(winText.contains('\uFFFD'))

            val vttUri = DownloadSelectedSubtitle.downloadAndSaveAsSrt(
                destinationFileName = "Converted_Movie.mp4",
                subtitle = SelectedPlayerSubtitle(
                    url = server.url("/web.vtt").toString(),
                    language = "he",
                    name = "Hebrew VTT",
                ),
            )
            assertNotNull(vttUri)
            assertEquals(
                "1\n00:00:01,250 --> 00:00:03,500\nשלום\n",
                File(URI(vttUri)).readText(Charsets.UTF_8),
            )
        }
    }

    @Test
    fun offlinePlaybackLoadsAndAutoSelectsLocalSubtitleOverDisabledPreference() {
        val downloadsDir = File(context.filesDir, "downloads").apply { mkdirs() }
        val videoFile = File(downloadsDir, "Offline_Film.mkv").apply { writeText("video") }
        val srtFile = File(downloadsDir, "Offline_Film.srt").apply {
            writeText("1\n00:00:01,000 --> 00:00:03,000\nשלום אופליין\n", Charsets.UTF_8)
        }
        val item = downloadItem(id = "offline-item").copy(
            parentMetaId = "tt9999",
            videoId = "tt9999",
            fileName = videoFile.name,
            status = DownloadStatus.Completed,
            localFileUri = videoFile.toURI().toString(),
            localSubtitlePath = srtFile.toURI().toString(),
            localSubtitleLanguage = "he",
            localSubtitleName = "Hebrew • Wizdom",
        )

        val offlineSubs = DownloadsRepository.offlineSubtitlesForItem(item, item.localFileUri!!)
        assertEquals(1, offlineSubs.size)
        val primary = offlineSubs.first()
        assertEquals(srtFile.toURI().toString(), primary.url)
        assertEquals("he", primary.language)
        assertEquals("Hebrew • Wizdom", primary.name)
        assertTrue(primary.isDefault)

        val configs = startupSubtitleConfigurations(offlineSubs)
        assertEquals(1, configs.size)
        assertEquals(OFFLINE_DEFAULT_SUBTITLE_TRACK_ID, configs[0].id)
        assertTrue((configs[0].selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0)

        PlayerTrackPreferenceStorage.save(
            "tt9999",
            PersistedPlayerTrackPreference(subtitleType = PersistedSubtitleSelectionType.DISABLED),
        )
        val controller = RecordingController(
            tracks = listOf(
                SubtitleTrack(
                    index = 0,
                    id = "1:$OFFLINE_DEFAULT_SUBTITLE_TRACK_ID",
                    label = "Hebrew • Wizdom",
                    language = "he",
                    isSelected = false,
                ),
            ),
        )
        val runtime = PlayerScreenRuntime(
            PlayerScreenArgs(
                profileId = 1,
                title = "Offline Film",
                sourceUrl = item.localFileUri!!,
                sourceAudioUrl = null,
                sourceHeaders = emptyMap(),
                sourceResponseHeaders = emptyMap(),
                streamType = null,
                providerName = "Downloaded",
                streamTitle = "Offline Film",
                streamSubtitle = null,
                initialBingeGroup = null,
                pauseDescription = null,
                onBack = {},
                onOpenInExternalPlayer = null,
                onOpenExternalUrl = null,
                modifier = Modifier,
                logo = null,
                poster = null,
                background = null,
                seasonNumber = null,
                episodeNumber = null,
                episodeTitle = null,
                episodeThumbnail = null,
                contentType = "movie",
                videoId = "tt9999",
                parentMetaId = "tt9999",
                parentMetaType = "movie",
                providerAddonId = null,
                externalSubtitles = offlineSubs,
                torrentInfoHash = null,
                torrentFileIdx = null,
                torrentFilename = null,
                torrentTrackers = emptyList(),
                initialPositionMs = 0L,
                initialProgressFraction = null,
            ),
        ).apply {
            scope = this@PlayerOfflineSubtitleDownloadTest.scope
            playerSettingsUiState = PlayerSettingsUiState(
                preferredSubtitleLanguage = SubtitleLanguageOption.NONE,
                subtitleStyle = SubtitleStyleState(useForcedSubtitles = false),
            )
            playerController = controller
            resetIdentityStateIfNeeded()
        }

        runtime.refreshTracks()

        assertEquals(listOf(0), controller.selectedTracks)
        assertEquals(0, runtime.selectedSubtitleIndex)
        assertNull(runtime.selectedAddonSubtitleId)
        assertTrue(runtime.defaultOfflineSubtitleApplied)
    }

    private class RecordingController(
        private val tracks: List<SubtitleTrack>,
    ) : PlayerEngineController {
        val selectedTracks = mutableListOf<Int>()

        override fun selectSubtitleTrack(index: Int) {
            selectedTracks += index
        }

        override fun getSubtitleTracks(): List<SubtitleTrack> = tracks
        override fun getAudioTracks(): List<AudioTrack> = emptyList()
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) = Unit
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectAudioTrack(index: Int) = Unit
        override fun setSubtitleUri(url: String) = Unit
        override fun clearExternalSubtitle() = Unit
        override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
            selectedTracks += trackIndex
        }
    }
}
