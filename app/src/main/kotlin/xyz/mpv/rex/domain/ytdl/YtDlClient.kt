package xyz.mpv.rex.domain.ytdl

import android.content.Context
import android.net.Uri
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import xyz.mpv.rex.domain.ytdl.model.AudioTrack
import xyz.mpv.rex.domain.ytdl.model.ResolvedPlaylist
import xyz.mpv.rex.domain.ytdl.model.ResolvedPlaylistEntry
import xyz.mpv.rex.domain.ytdl.model.ResolvedStream
import xyz.mpv.rex.domain.ytdl.model.StreamExtractionOptions
import xyz.mpv.rex.domain.ytdl.model.VideoQuality
import xyz.mpv.rex.domain.ytdl.model.YtdlpStatus
import xyz.mpv.rex.preferences.YtdlPreferences
import xyz.mpv.rex.utils.media.HttpUtils
import java.io.File
import java.util.Locale

/**
 * In-process yt-dlp client. Python, yt-dlp and its EJS challenge scripts are
 * packaged in this APK. QuickJS-NG is shipped as a private native executable.
 * No companion application, exported service, or AIDL connection is required.
 */
class YtDlClient(
    private val context: Context,
    private val preferences: YtdlPreferences? = null,
) {
    private val engineMutex = Mutex()

    private suspend fun pythonCall(method: String, vararg args: Any?): String =
        withContext(Dispatchers.IO) {
            engineMutex.withLock {
                try {
                    if (!Python.isStarted()) {
                        Python.start(AndroidPlatform(context.applicationContext))
                    }
                    Python.getInstance()
                        .getModule(PYTHON_MODULE)
                        .callAttr(method, *args)
                        ?.toString()
                        ?: throw IllegalStateException("The built-in yt-dlp engine returned no data.")
                } catch (error: Exception) {
                    Log.e(TAG, "Built-in yt-dlp call failed: " + method, error)
                    throw error
                }
            }
        }

    private fun quickJsPath(): String {
        val executable = File(context.applicationInfo.nativeLibraryDir, QUICKJS_LIBRARY)
        if (executable.isFile) {
            runCatching { executable.setExecutable(true, true) }
        }
        return executable.takeIf { it.isFile }?.absolutePath.orEmpty()
    }

    private fun optionsJson(options: StreamExtractionOptions): String =
        JSONObject().apply {
            options.format?.let { put("format", it) }
            options.userAgent?.let { put("user_agent", it) }
            options.referer?.let { put("referer", it) }
            options.proxy?.let { put("proxy", it) }
            options.cookiesFilePath?.let { put("cookies_file", it) }
            options.extractorArgs?.let { put("extractor_args", it) }
            put("geo_bypass", options.geoBypass)
        }.toString()

    // Compatibility with existing playback and settings code. The engine now
    // ships inside this app rather than being discovered as a second package.
    fun isAddonInstalled(): Boolean = true

    fun isAddonAuthentic(): Boolean = true

    fun isKnownWebPlatform(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase(Locale.ROOT) }.getOrNull()
            ?: return false
        val custom = preferences?.getParsedCustomDomains().orEmpty()
        return KNOWN_WEB_PLATFORMS.any { host == it || host.endsWith("." + it) } ||
            custom.any { host == it || host.endsWith("." + it) }
    }

    fun requiresYtdl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host == "localhost" || host == "127.0.0.1" ||
            host.startsWith("192.168.") || host.startsWith("10.")
        ) return false
        if (HttpUtils.isDirectMediaUrl(uri)) return false
        return isKnownWebPlatform(url)
    }

    suspend fun isEngineReady(): Boolean = runCatching {
        val version = JSONObject(pythonCall("version_info"))
        version.optString("version").isNotBlank()
    }.getOrDefault(false)

    suspend fun getStatus(): YtdlpStatus = runCatching {
        val info = JSONObject(pythonCall("version_info"))
        YtdlpStatus(
            isInstalled = info.optString("version").isNotBlank(),
            version = info.optString("version").takeIf(String::isNotBlank),
            channel = "BUILT-IN",
            commitHash = info.optString("commit").takeIf(String::isNotBlank),
            origin = info.optString("origin").takeIf(String::isNotBlank),
            variant = "Embedded Python engine",
        )
    }.getOrElse { error ->
        Log.e(TAG, "Unable to read built-in yt-dlp version", error)
        YtdlpStatus(isInstalled = false, channel = "BUILT-IN")
    }

    suspend fun resolveStream(
        url: String,
        options: StreamExtractionOptions = StreamExtractionOptions(),
    ): ResolvedStream = withContext(Dispatchers.IO) {
        try {
            val payload = pythonCall("extract_media", url, optionsJson(options), quickJsPath())
            parseResolvedStream(JSONObject(payload))
        } catch (error: Exception) {
            Log.e(TAG, "Failed to extract stream from " + url, error)
            ResolvedStream.failure(error.message ?: "The built-in extractor could not read this video.")
        }
    }

    suspend fun extractPlaylist(
        url: String,
        options: StreamExtractionOptions = StreamExtractionOptions(),
    ): ResolvedPlaylist = withContext(Dispatchers.IO) {
        try {
            val payload = pythonCall("extract_playlist", url, optionsJson(options), quickJsPath())
            parseResolvedPlaylist(url, JSONObject(payload))
        } catch (error: Exception) {
            Log.e(TAG, "Failed to extract playlist from " + url, error)
            ResolvedPlaylist.failure(url, error.message ?: "The built-in extractor could not read this playlist.")
        }
    }

    suspend fun runInstall(onLog: (String) -> Unit): Boolean {
        onLog("yt-dlp is bundled with REX Player. No separate app or installation is required.\n")
        return isEngineReady()
    }

    suspend fun runUpdate(nightly: Boolean, onLog: (String) -> Unit): Boolean {
        onLog("The extractor is updated together with REX Player. Install the latest app release to update yt-dlp.\n")
        return false
    }

    fun unbind() = Unit

    private fun parseResolvedStream(root: JSONObject): ResolvedStream {
        val formats = root.optJSONArray("formats") ?: JSONArray()
        val headers = readHeaders(root.optJSONObject("http_headers")).toMutableMap()
        val requested = root.optJSONArray("requested_formats")
        var selectedVideoUrl: String? = null
        var selectedAudioUrl: String? = null
        var selectedVideoNeedsAudio = false

        if (requested != null) {
            var videoFormat: JSONObject? = null
            var audioFormat: JSONObject? = null
            for (index in 0 until requested.length()) {
                val format = requested.optJSONObject(index) ?: continue
                val videoCodec = format.optString("vcodec")
                val audioCodec = format.optString("acodec")
                when {
                    videoCodec.isNotBlank() && videoCodec != "none" -> videoFormat = format
                    audioCodec.isNotBlank() && audioCodec != "none" -> audioFormat = format
                }
            }

            if (videoFormat != null) {
                selectedVideoUrl = videoFormat.optString("url").takeIf(String::isNotBlank)
                val audioCodec = videoFormat.optString("acodec")
                selectedVideoNeedsAudio = audioCodec.isBlank() || audioCodec == "none"
                selectedAudioUrl = audioFormat?.optString("url")?.takeIf(String::isNotBlank)
                if (headers.isEmpty()) {
                    videoFormat.optJSONObject("http_headers")?.let { headers.putAll(readHeaders(it)) }
                }
            } else if (audioFormat != null) {
                // Keep audio-only streams in the legacy videoUrl slot; the selected
                // quality metadata carries isAudioOnly so the downloader saves audio.
                selectedVideoUrl = audioFormat.optString("url").takeIf(String::isNotBlank)
                if (headers.isEmpty()) {
                    audioFormat.optJSONObject("http_headers")?.let { headers.putAll(readHeaders(it)) }
                }
            }
        } else {
            selectedVideoUrl = root.optString("url").takeIf(String::isNotBlank)
            val videoCodec = root.optString("vcodec")
            val audioCodec = root.optString("acodec")
            selectedVideoNeedsAudio = videoCodec != "none" &&
                (audioCodec.isBlank() || audioCodec == "none")
        }

        val bestAudio = bestAudioFormat(formats)
        if (selectedVideoNeedsAudio && selectedAudioUrl.isNullOrBlank()) {
            selectedAudioUrl = bestAudio?.optString("url")?.takeIf(String::isNotBlank)
        }
        val available = buildQualities(formats, bestAudio)

        val subtitles = mutableMapOf<String, String>()
        root.optJSONObject("subtitles")?.let { all ->
            val keys = all.keys()
            while (keys.hasNext()) {
                val language = keys.next()
                val tracks = all.optJSONArray(language) ?: continue
                for (index in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(index) ?: continue
                    val ext = track.optString("ext")
                    if (ext == "vtt" || ext == "srt") {
                        track.optString("url").takeIf(String::isNotBlank)?.let {
                            subtitles[language] = it
                        }
                        break
                    }
                }
            }
        }

        val audioTracks = mutableListOf<AudioTrack>()
        for (index in 0 until formats.length()) {
            val item = formats.optJSONObject(index) ?: continue
            if (item.optString("vcodec") != "none") continue
            val audioCodec = item.optString("acodec")
            if (audioCodec.isBlank() || audioCodec == "none") continue
            val url = item.optString("url").takeIf(String::isNotBlank) ?: continue
            audioTracks += AudioTrack(
                url = url,
                lang = item.optString("language").takeIf(String::isNotBlank),
                codec = audioCodec,
                bitrate = (item.optDouble("abr", item.optDouble("tbr", 0.0)) * 1000).toLong(),
                label = item.optString("format").takeIf(String::isNotBlank),
            )
        }

        return ResolvedStream(
            isSuccess = !selectedVideoUrl.isNullOrBlank(),
            videoUrl = selectedVideoUrl,
            audioUrl = selectedAudioUrl,
            audioTracks = audioTracks.distinctBy { it.url },
            title = root.optString("title").takeIf(String::isNotBlank),
            durationSeconds = root.optDouble("duration", 0.0).toInt(),
            thumbnailUrl = root.optString("thumbnail").takeIf(String::isNotBlank),
            uploader = root.optString("uploader").takeIf(String::isNotBlank)
                ?: root.optString("channel").takeIf(String::isNotBlank),
            httpHeaders = headers,
            subtitles = subtitles,
            availableQualities = available,
            errorMessage = if (available.isEmpty()) "No downloadable video formats were returned." else null,
        )
    }

    private fun buildQualities(formats: JSONArray, bestAudio: JSONObject?): List<VideoQuality> {
        data class Candidate(val quality: VideoQuality, val score: Long)
        val candidates = mutableListOf<Candidate>()

        for (index in 0 until formats.length()) {
            val item = formats.optJSONObject(index) ?: continue
            val videoCodec = item.optString("vcodec")
            if (videoCodec.isBlank() || videoCodec == "none") continue
            val url = item.optString("url").takeIf {
                it.startsWith("http://") || it.startsWith("https://")
            } ?: continue
            val height = item.optInt("height", 0)
            if (height <= 0) continue
            val fps = item.optDouble("fps", 0.0).toInt()
            val audioCodec = item.optString("acodec")
            val videoOnly = audioCodec.isBlank() || audioCodec == "none"
            val codecLabel = when {
                videoCodec.startsWith("avc", true) -> "AVC"
                videoCodec.startsWith("hev", true) || videoCodec.startsWith("hvc", true) -> "HEVC"
                videoCodec.startsWith("vp9", true) || videoCodec.startsWith("vp09", true) -> "VP9"
                videoCodec.startsWith("av01", true) -> "AV1"
                else -> videoCodec.substringBefore('.').uppercase(Locale.ROOT)
            }
            val bitrate = (item.optDouble("tbr", item.optDouble("vbr", 0.0)) * 1000).toLong()
            val label = height.toString() + "p" +
                (if (fps > 0) " · " + fps + " fps" else "") +
                " · " + codecLabel +
                (if (bitrate > 0L) " · " + String.format(Locale.ROOT, "%.1f Mbps", bitrate / 1_000_000.0) else "")
            candidates += Candidate(
                quality = VideoQuality(
                    id = item.optString("format_id").ifBlank { index.toString() },
                    label = label,
                    height = height,
                    width = item.optInt("width", 0),
                    fps = fps,
                    codec = codecLabel,
                    bitrate = bitrate,
                    videoUrl = url,
                    audioUrl = if (videoOnly) bestAudio?.optString("url")?.takeIf(String::isNotBlank) else null,
                    isDASH = videoOnly,
                ),
                score = bitrate,
            )
        }

        val qualities = candidates
            .distinctBy { it.quality.id }
            .sortedWith(
                compareByDescending<Candidate> { it.quality.height }
                    .thenByDescending { it.quality.fps }
                    .thenByDescending { it.quality.bitrate }
            )
            .map { it.quality }
            .toMutableList()

        bestAudio?.let { audio ->
            val url = audio.optString("url").takeIf(String::isNotBlank)
            if (url != null) {
                qualities += VideoQuality(
                    id = "audio_only",
                    label = "Audio only",
                    codec = audio.optString("acodec").takeIf(String::isNotBlank),
                    bitrate = (audio.optDouble("abr", audio.optDouble("tbr", 0.0)) * 1000).toLong(),
                    videoUrl = url,
                    isAudioOnly = true,
                )
            }
        }
        return qualities
    }

    private fun bestAudioFormat(formats: JSONArray): JSONObject? {
        var best: JSONObject? = null
        var bestBitrate = -1.0
        for (index in 0 until formats.length()) {
            val item = formats.optJSONObject(index) ?: continue
            val videoCodec = item.optString("vcodec")
            val audioCodec = item.optString("acodec")
            if (videoCodec.isNotBlank() && videoCodec != "none") continue
            if (audioCodec.isBlank() || audioCodec == "none") continue
            if (item.optString("url").isBlank()) continue
            val bitrate = item.optDouble("abr", item.optDouble("tbr", 0.0))
            if (bitrate > bestBitrate) {
                bestBitrate = bitrate
                best = item
            }
        }
        return best
    }

    private fun readHeaders(source: JSONObject?): Map<String, String> {
        val output = mutableMapOf<String, String>()
        source ?: return output
        val allowed = setOf("user-agent", "referer", "cookie", "origin")
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.lowercase(Locale.ROOT) in allowed) {
                source.optString(key).takeIf(String::isNotBlank)?.let { output[key] = it }
            }
        }
        return output
    }

    private fun parseResolvedPlaylist(url: String, root: JSONObject): ResolvedPlaylist {
        val entriesJson = root.optJSONArray("entries") ?: JSONArray()
        val entries = mutableListOf<ResolvedPlaylistEntry>()
        val seen = mutableSetOf<String>()
        for (index in 0 until minOf(entriesJson.length(), MAX_PLAYLIST_ENTRIES)) {
            val entry = entriesJson.optJSONObject(index) ?: continue
            val id = entry.optString("id").takeIf(String::isNotBlank)
            val entryUrl = sequenceOf("webpage_url", "original_url", "url")
                .mapNotNull { entry.optString(it).takeIf(String::isNotBlank) }
                .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
                ?: id?.let { "https://www.youtube.com/watch?v=" + it }
                ?: continue
            if (!seen.add(entryUrl)) continue
            entries += ResolvedPlaylistEntry(
                id = id,
                url = entryUrl,
                title = entry.optString("title").ifBlank { "Video " + (entries.size + 1) },
                artist = entry.optString("uploader").takeIf(String::isNotBlank)
                    ?: entry.optString("channel").takeIf(String::isNotBlank),
                thumbnailUrl = entry.optString("thumbnail").takeIf(String::isNotBlank),
                durationSeconds = entry.optDouble("duration", 0.0).toInt(),
            )
        }
        return ResolvedPlaylist(
            isSuccess = entries.isNotEmpty(),
            sourceUrl = url,
            title = root.optString("title").takeIf(String::isNotBlank),
            entries = entries,
            errorMessage = if (entries.isEmpty()) "No playlist entries were found." else null,
        )
    }

    companion object {
        private const val TAG = "YtDlClient"
        private const val PYTHON_MODULE = "rex_ytdl"
        private const val QUICKJS_LIBRARY = "libqjs.so"
        private const val MAX_PLAYLIST_ENTRIES = 5_000

        val KNOWN_WEB_PLATFORMS = setOf(
            "youtube.com", "youtu.be", "yt.be", "youtube-nocookie.com",
            "vimeo.com", "twitch.tv", "dailymotion.com", "dai.ly", "tiktok.com",
            "twitter.com", "x.com", "facebook.com", "fb.watch", "instagram.com",
            "bilibili.com", "b23.tv", "soundcloud.com", "odysee.com", "rumble.com",
            "streamable.com", "reddit.com", "v.redd.it", "nicovideo.jp", "kick.com",
        )
    }
}