package xyz.mpv.rex.ui.browser.downloader

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import xyz.mpv.rex.domain.ytdl.YtDlClient
import xyz.mpv.rex.domain.ytdl.model.ResolvedStream
import xyz.mpv.rex.domain.ytdl.model.VideoQuality
import xyz.mpv.rex.preferences.YtdlPreferences
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class DownloaderUiState(
    val url: String = "",
    val isResolving: Boolean = false,
    val resolved: ResolvedStream? = null,
    val selectedQualityId: String? = null,
    val needsAddon: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadProgress: Float? = null,
    val downloadMessage: String? = null,
    val errorMessage: String? = null,
    val completedTitle: String? = null,
    val completedLocation: String? = null,
) {
    val selectedQuality: VideoQuality?
        get() = resolved?.availableQualities?.firstOrNull { it.id == selectedQualityId }
}

class DownloaderViewModel(
    application: Application,
) : AndroidViewModel(application), KoinComponent {
    private val ytDlClient: YtDlClient by inject()
    private val ytdlPreferences: YtdlPreferences by inject()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _uiState = MutableStateFlow(DownloaderUiState())
    val uiState: StateFlow<DownloaderUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeCall: Call? = null
    private var downloadJob: Job? = null
    private var resolveJob: Job? = null

    fun onUrlChanged(value: String) {
        if (_uiState.value.isDownloading) return
        resolveJob?.cancel()
        resolveJob = null
        _uiState.update {
            it.copy(
                url = value,
                isResolving = false,
                resolved = null,
                selectedQualityId = null,
                needsAddon = false,
                errorMessage = null,
                completedTitle = null,
                completedLocation = null,
            )
        }
    }

    fun selectQuality(qualityId: String) {
        if (_uiState.value.isDownloading) return
        _uiState.update { it.copy(selectedQualityId = qualityId, errorMessage = null) }
    }

    fun resolveUrl() {
        val url = _uiState.value.url.trim()
        if (!isYoutubeUrl(url)) {
            _uiState.update {
                it.copy(errorMessage = "Paste a valid YouTube video link (youtube.com or youtu.be).")
            }
            return
        }
        if (_uiState.value.isResolving || _uiState.value.isDownloading) return

        _uiState.update {
            it.copy(
                isResolving = true,
                resolved = null,
                selectedQualityId = null,
                needsAddon = false,
                errorMessage = null,
                completedTitle = null,
                completedLocation = null,
            )
        }

        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            try {
                if (!ytDlClient.isAddonInstalled() || !ytDlClient.isAddonAuthentic()) {
                    _uiState.update {
                        it.copy(
                            isResolving = false,
                            needsAddon = true,
                            errorMessage = "The built-in yt-dlp engine is unavailable. Restart REX Player and try again."
                        )
                    }
                    return@launch
                }

                val result = ytDlClient.resolveStream(
                    url = url,
                    options = ytdlPreferences.buildExtractionOptions().copy(format = null),
                )
                if (!result.isSuccess) {
                    throw IOException(result.errorMessage ?: "Could not read video information.")
                }

                val qualities = result.availableQualities
                    .filter { !it.videoUrl.isNullOrBlank() }
                    .sortedWith(
                        compareByDescending<VideoQuality> { it.height }
                            .thenByDescending { it.fps }
                            .thenByDescending { it.bitrate }
                    )

                if (qualities.isEmpty()) {
                    throw IOException("No downloadable formats were returned for this video.")
                }

                _uiState.update {
                    it.copy(
                        isResolving = false,
                        resolved = result.copy(availableQualities = qualities),
                        selectedQualityId = qualities.first().id,
                        errorMessage = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isResolving = false,
                        errorMessage = error.message ?: "Unable to inspect this video."
                    )
                }
            }
        }
    }

    fun downloadSelected() {
        val snapshot = _uiState.value
        val quality = snapshot.selectedQuality ?: return
        if (snapshot.isDownloading || snapshot.isResolving) return

        downloadJob?.cancel()
        downloadJob = viewModelScope.launch {
            val tempFiles = mutableListOf<File>()
            _uiState.update {
                it.copy(
                    isDownloading = true,
                    downloadProgress = null,
                    downloadMessage = "Preparing download…",
                    errorMessage = null,
                    completedTitle = null,
                    completedLocation = null,
                )
            }

            try {
                val original = snapshot.resolved ?: throw IOException("Video information has expired. Fetch it again.")
                val title = original.title?.takeIf(String::isNotBlank) ?: "YouTube video"
                val headers = original.httpHeaders

                val videoUrl: String
                val audioUrl: String?
                var effectiveHeaders = headers

                if (quality.isDASH && !quality.isAudioOnly) {
                    _uiState.update {
                        it.copy(downloadMessage = "Preparing selected video and matching audio…")
                    }
                    val audioExtension = if (quality.codec.equals("AVC", ignoreCase = true)) "m4a" else "webm"
                    val selectedFormat = "${quality.id}+bestaudio[ext=$audioExtension]/${quality.id}+bestaudio"
                    val pair = runCatching {
                        ytDlClient.resolveStream(
                            snapshot.url,
                            ytdlPreferences.buildExtractionOptions().copy(format = selectedFormat),
                        )
                    }.getOrNull()

                    videoUrl = pair?.videoUrl?.takeIf(String::isNotBlank)
                        ?: quality.videoUrl
                        ?: throw IOException("The selected video format is no longer available.")
                    audioUrl = pair?.audioUrl?.takeIf(String::isNotBlank)
                        ?: quality.audioUrl?.takeIf(String::isNotBlank)
                    if (audioUrl.isNullOrBlank()) {
                        throw IOException("The selected format has no matching audio stream. Choose another quality.")
                    }
                    if (pair?.httpHeaders?.isNotEmpty() == true) effectiveHeaders = pair.httpHeaders
                } else {
                    videoUrl = quality.videoUrl
                        ?: throw IOException("This quality does not have a downloadable stream.")
                    audioUrl = null
                }

                val isAudioOnly = quality.isAudioOnly
                val videoMime = mimeFromUrl(
                    videoUrl,
                    quality.codec,
                    audioOnly = isAudioOnly,
                )
                if (isManifest(videoUrl) || (!audioUrl.isNullOrBlank() && isManifest(audioUrl))) {
                    throw IOException("This format uses a segmented streaming manifest. Choose another listed quality.")
                }

                val videoTemp = File(getApplication<Application>().cacheDir, "rex-dl-${UUID.randomUUID()}.part")
                tempFiles += videoTemp
                _uiState.update {
                    it.copy(
                        downloadMessage = if (audioUrl == null) "Downloading media…" else "Downloading video stream…",
                        downloadProgress = 0f,
                    )
                }
                downloadToFile(videoUrl, effectiveHeaders, videoTemp) { bytes, total ->
                    _uiState.update {
                        it.copy(
                            downloadProgress = if (total > 0L) (bytes.toFloat() / total).coerceIn(0f, 1f) * if (audioUrl == null) 0.92f else 0.46f else null
                        )
                    }
                }

                val outputTemp = File(getApplication<Application>().cacheDir, "rex-out-${UUID.randomUUID()}")
                tempFiles += outputTemp
                var outputMime = videoMime

                if (!audioUrl.isNullOrBlank()) {
                    val audioTemp = File(getApplication<Application>().cacheDir, "rex-audio-${UUID.randomUUID()}.part")
                    tempFiles += audioTemp
                    _uiState.update {
                        it.copy(downloadMessage = "Downloading matching audio stream…", downloadProgress = 0.46f)
                    }
                    downloadToFile(audioUrl, effectiveHeaders, audioTemp) { bytes, total ->
                        _uiState.update {
                            it.copy(
                                downloadProgress = if (total > 0L) 0.46f + (bytes.toFloat() / total).coerceIn(0f, 1f) * 0.46f else null
                            )
                        }
                    }

                    _uiState.update {
                        it.copy(downloadMessage = "Combining audio and video…", downloadProgress = 0.94f)
                    }
                    muxStreams(videoTemp, audioTemp, outputTemp, videoMime)
                    outputMime = videoMime
                } else {
                    videoTemp.copyTo(outputTemp, overwrite = true)
                }

                val savedUri = publishFile(
                    context = getApplication(),
                    source = outputTemp,
                    title = title,
                    mimeType = if (isAudioOnly) audioMimeFromUrl(videoUrl) else outputMime,
                    audioOnly = isAudioOnly,
                )

                val location = if (isAudioOnly) "Music/REX Player" else "Movies/REX Player"
                _uiState.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgress = 1f,
                        downloadMessage = "Download complete",
                        completedTitle = title,
                        completedLocation = location,
                    )
                }
                android.util.Log.i(TAG, "Saved downloaded media to $savedUri")
            } catch (cancelled: CancellationException) {
                _uiState.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgress = null,
                        downloadMessage = "Download cancelled",
                    )
                }
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgress = null,
                        downloadMessage = null,
                        errorMessage = error.message ?: "Download failed.",
                    )
                }
            } finally {
                activeCall = null
                tempFiles.forEach { runCatching { it.delete() } }
            }
        }
    }

    fun cancelDownload() {
        activeCall?.cancel()
        downloadJob?.cancel()
        _uiState.update {
            it.copy(
                isDownloading = false,
                downloadProgress = null,
                downloadMessage = "Download cancelled",
            )
        }
    }

    private suspend fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        destination: File,
        onProgress: (Long, Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (!isAllowedMediaUrl(url)) {
            throw IOException("The extractor returned an unexpected media host. Download was stopped for safety.")
        }

        val request = Request.Builder()
            .url(url)
            .get()
            .apply {
                headers.forEach { (name, value) ->
                    if (name.equals("User-Agent", true) ||
                        name.equals("Referer", true) ||
                        name.equals("Cookie", true) ||
                        name.equals("Origin", true)
                    ) {
                        header(name, value)
                    }
                }
            }
            .build()

        val call = httpClient.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Media server returned HTTP ${response.code}.")
                }
                val body = response.body ?: throw IOException("The media server returned an empty response.")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    FileOutputStream(destination).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            coroutineContext.ensureActive()
                            output.write(buffer, 0, count)
                            copied += count
                            onProgress(copied, total)
                        }
                        output.flush()
                    }
                }
                if (!destination.isFile || destination.length() == 0L) {
                    throw IOException("The media download was empty.")
                }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private suspend fun muxStreams(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        videoMime: String,
    ) = withContext(Dispatchers.IO) {
        val outputFormat = when {
            videoMime == "video/mp4" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            videoMime == "video/webm" && Build.VERSION.SDK_INT >= 29 ->
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            videoMime == "video/webm" ->
                throw IOException("WebM audio/video combining requires Android 10 or later.")
            else -> throw IOException("This video container is not supported for audio/video combining.")
        }

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrack = findTrack(videoExtractor, "video/")
                ?: throw IOException("The selected video stream could not be read.")
            val audioTrack = findTrack(audioExtractor, "audio/")
                ?: throw IOException("The selected audio stream could not be read.")

            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)
            val outputVideoTrack: Int
            val outputAudioTrack: Int

            val createdMuxer = MediaMuxer(outputFile.absolutePath, outputFormat)
            muxer = createdMuxer
            outputVideoTrack = createdMuxer.addTrack(videoFormat)
            outputAudioTrack = createdMuxer.addTrack(audioFormat)
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)
            createdMuxer.start()
            muxerStarted = true

            val videoBuffer = ByteBuffer.allocateDirect(bufferCapacity(videoFormat))
            val audioBuffer = ByteBuffer.allocateDirect(bufferCapacity(audioFormat))
            var nextVideo = readNextSample(videoExtractor, videoBuffer)
            var nextAudio = readNextSample(audioExtractor, audioBuffer)
            val info = MediaCodec.BufferInfo()

            while (nextVideo != null || nextAudio != null) {
                coroutineContext.ensureActive()
                val writeVideo = nextAudio == null ||
                    (nextVideo != null && nextVideo.presentationTimeUs <= nextAudio.presentationTimeUs)

                if (writeVideo) {
                    val sample = nextVideo ?: break
                    info.set(0, sample.size, sample.presentationTimeUs, sample.flags)
                    createdMuxer.writeSampleData(outputVideoTrack, videoBuffer, info)
                    videoExtractor.advance()
                    nextVideo = readNextSample(videoExtractor, videoBuffer)
                } else {
                    val sample = nextAudio ?: break
                    info.set(0, sample.size, sample.presentationTimeUs, sample.flags)
                    createdMuxer.writeSampleData(outputAudioTrack, audioBuffer, info)
                    audioExtractor.advance()
                    nextAudio = readNextSample(audioExtractor, audioBuffer)
                }
            }

            createdMuxer.stop()
            muxerStarted = false
            if (!outputFile.isFile || outputFile.length() == 0L) {
                throw IOException("The combined media file is empty.")
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw IOException("Could not combine this quality's video and audio streams: ${error.message}", error)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private data class Sample(
        val size: Int,
        val presentationTimeUs: Long,
        val flags: Int,
    )

    private fun readNextSample(extractor: MediaExtractor, buffer: ByteBuffer): Sample? {
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) return null
        buffer.position(0)
        buffer.limit(size)
        return Sample(
            size = size,
            presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L),
            flags = extractor.sampleFlags,
        )
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return index
        }
        return null
    }

    private fun bufferCapacity(format: MediaFormat): Int {
        val configured = runCatching {
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
        }.getOrDefault(0)
        return configured.coerceIn(1 * 1024 * 1024, 64 * 1024 * 1024)
    }

    private fun isYoutubeUrl(value: String): Boolean {
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return (scheme == "https" || scheme == "http") && (
            host == "youtu.be" ||
                host == "youtube.com" ||
                host.endsWith(".youtube.com") ||
                host == "youtube-nocookie.com" ||
                host.endsWith(".youtube-nocookie.com")
            )
    }

    private fun isAllowedMediaUrl(value: String): Boolean {
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host == "googlevideo.com" ||
            host.endsWith(".googlevideo.com") ||
            host == "youtube.com" ||
            host.endsWith(".youtube.com")
    }

    private fun isManifest(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return true
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        val mime = uri.getQueryParameter("mime").orEmpty().lowercase(Locale.ROOT)
        return path.endsWith(".m3u8") ||
            path.endsWith(".mpd") ||
            mime.contains("mpegurl") ||
            mime.contains("dash+xml")
    }

    private fun mimeFromUrl(url: String, codec: String?, audioOnly: Boolean): String {
        val queried = runCatching {
            Uri.parse(url).getQueryParameter("mime")?.substringBefore(';')?.lowercase(Locale.ROOT)
        }.getOrNull()
        if (queried == "video/mp4" || queried == "video/webm") return queried
        if (audioOnly) return audioMimeFromUrl(url)
        return if (codec.equals("AVC", ignoreCase = true)) "video/mp4" else "video/webm"
    }

    private fun audioMimeFromUrl(url: String): String {
        val queried = runCatching {
            Uri.parse(url).getQueryParameter("mime")?.substringBefore(';')?.lowercase(Locale.ROOT)
        }.getOrNull()
        return if (queried == "audio/webm") "audio/webm" else "audio/mp4"
    }

    private fun publishFile(
        context: Context,
        source: File,
        title: String,
        mimeType: String,
        audioOnly: Boolean,
    ): Uri {
        val extension = when (mimeType) {
            "video/webm", "audio/webm" -> "webm"
            "audio/mp4" -> "m4a"
            else -> "mp4"
        }
        val safeTitle = title
            .replace(Regex("""[\\/:*?"<>|\p{Cc}]"""), " ")
            .trim()
            .take(100)
            .ifBlank { "YouTube video" }
        val displayName = "$safeTitle.$extension"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (audioOnly) {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val relativePath = if (audioOnly) {
                "${Environment.DIRECTORY_MUSIC}/REX Player"
            } else {
                "${Environment.DIRECTORY_MOVIES}/REX Player"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IOException("Could not create a media-library entry.")
            try {
                context.contentResolver.openOutputStream(uri, "w")?.use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                } ?: throw IOException("Could not open the destination file.")
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
                return uri
            } catch (error: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw error
            }
        }

        val directoryType = if (audioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val directory = File(
            context.getExternalFilesDir(directoryType) ?: context.filesDir,
            "REX Player",
        ).apply { mkdirs() }
        val output = File(directory, displayName)
        source.copyTo(output, overwrite = true)
        MediaScannerConnection.scanFile(
            context,
            arrayOf(output.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return Uri.fromFile(output)
    }

    private fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return ""
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val remaining = seconds % 60
        return if (hours > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, remaining)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, remaining)
        }
    }

    override fun onCleared() {
        activeCall?.cancel()
        downloadJob?.cancel()
        resolveJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val TAG = "DownloaderViewModel"

        fun factory(application: Application): ViewModelProvider.Factory =
            viewModelFactory {
                initializer { DownloaderViewModel(application) }
            }
    }
}
