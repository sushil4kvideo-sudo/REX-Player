package xyz.mpv.rex.ui.browser.downloader

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.serialization.Serializable
import xyz.mpv.rex.R
import xyz.mpv.rex.domain.ytdl.model.ResolvedStream
import xyz.mpv.rex.domain.ytdl.model.VideoQuality
import xyz.mpv.rex.presentation.Screen
import xyz.mpv.rex.ui.browser.LocalNavigationBarHeight
import xyz.mpv.rex.ui.browser.components.BrowserTopBar
import xyz.mpv.rex.ui.preferences.YtdlSettingsScreen
import xyz.mpv.rex.ui.utils.LocalBackStack

@Serializable
object DownloaderScreen : Screen {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val backstack = LocalBackStack.current
        val viewModel: DownloaderViewModel = viewModel(
            factory = DownloaderViewModel.factory(context.applicationContext as android.app.Application),
        )
        val state by viewModel.uiState.collectAsState()
        // Capture the delegated state value once so Kotlin can smart-cast it safely.
        val resolvedStream = state.resolved
        val navigationBarHeight = LocalNavigationBarHeight.current

        Scaffold(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            topBar = {
                BrowserTopBar(
                    title = stringResource(R.string.downloader),
                    isInSelectionMode = false,
                    selectedCount = 0,
                    totalCount = 0,
                    onCancelSelection = {},
                    onSettingsClick = { backstack.add(YtdlSettingsScreen) },
                )
            },
            floatingActionButton = {
                if (state.selectedQuality != null && !state.isDownloading && !state.isResolving) {
                    ExtendedFloatingActionButton(
                        onClick = viewModel::downloadSelected,
                        icon = { Icon(Icons.Filled.Download, contentDescription = null) },
                        text = { Text("Download") },
                        modifier = Modifier.padding(bottom = navigationBarHeight),
                    )
                }
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (MaterialTheme.colorScheme.background == Color.Black) {
                            Color.Black
                        } else {
                            MaterialTheme.colorScheme.surface
                        }
                    )
                    .padding(padding),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = navigationBarHeight + 112.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "link_section") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "YouTube link",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = state.url,
                                onValueChange = viewModel::onUrlChanged,
                                modifier = Modifier.weight(1f),
                                enabled = !state.isDownloading,
                                singleLine = true,
                                shape = RoundedCornerShape(22.dp),
                                placeholder = { Text("Paste a YouTube video URL") },
                                leadingIcon = {
                                    Icon(
                                        Icons.Filled.Link,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                            )
                            FilledTonalButton(
                                onClick = {
                                    if (state.url.isBlank()) {
                                        pasteClipboard(context)?.let(viewModel::onUrlChanged)
                                    } else {
                                        viewModel.resolveUrl()
                                    }
                                },
                                modifier = Modifier.height(56.dp),
                                enabled = !state.isResolving && !state.isDownloading,
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                            ) {
                                if (state.url.isBlank()) {
                                    Icon(Icons.Filled.ContentPaste, contentDescription = "Paste link")
                                } else if (state.isResolving) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(Icons.Filled.Search, contentDescription = "Get qualities")
                                }
                            }
                        }
                        Text(
                            text = "Paste a link, fetch every available format, then choose the quality to save.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (state.isResolving) {
                    item(key = "resolving") {
                        StatusCard(
                            title = "Checking available qualities…",
                            detail = "Connecting to the video extractor.",
                            progress = true,
                        )
                    }
                }

                if (state.needsAddon) {
                    item(key = "addon_required") {
                        StatusCard(
                            title = "Built-in extractor is unavailable",
                            detail = "The bundled yt-dlp engine could not start. Open extractor settings to inspect its status.",
                            actionLabel = "Open extractor settings",
                            onAction = { backstack.add(YtdlSettingsScreen) },
                        )
                    }
                }

                state.errorMessage?.let { error ->
                    item(key = "error") {
                        StatusCard(
                            title = "Something went wrong",
                            detail = error,
                            isError = true,
                        )
                    }
                }

                state.resolved?.let { resolved ->
                    item(key = "video_info") {
                        VideoInfoCard(resolved)
                    }
                    item(key = "quality_header") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Available qualities",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${resolved.availableQualities.size} formats returned by yt-dlp",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    itemsIndexed(
                        items = resolved.availableQualities,
                        key = { index, quality -> "${quality.id}-$index" },
                    ) { _, quality ->
                        QualityRow(
                            quality = quality,
                            selected = quality.id == state.selectedQualityId,
                            enabled = !state.isDownloading,
                            onClick = { viewModel.selectQuality(quality.id) },
                        )
                    }
                }

                if (state.isDownloading) {
                    item(key = "download_progress") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerHigh,
                                    RoundedCornerShape(20.dp),
                                )
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = state.downloadMessage ?: "Downloading…",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = viewModel::cancelDownload) {
                                    Text("Cancel")
                                }
                            }
                            if (state.downloadProgress == null) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            } else {
                                LinearProgressIndicator(
                                    progress = { (state.downloadProgress ?: 0f).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            state.downloadProgress?.let {
                                Text(
                                    text = "${(it * 100).toInt().coerceIn(0, 100)}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                state.completedTitle?.let { title ->
                    item(key = "download_complete") {
                        StatusCard(
                            title = "Download complete",
                            detail = "$title\nSaved to ${state.completedLocation ?: "Movies/REX Player"}",
                            isSuccess = true,
                        )
                    }
                }

                if (state.resolved == null && !state.isResolving && !state.needsAddon && state.errorMessage == null) {
                    item(key = "empty_state") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.padding(22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.size(58.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Filled.Download,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.size(28.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "Choose a video to download",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Paste a YouTube URL above to view all qualities, frame rates and available audio options.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "Only save videos you own or have permission to download.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                    }
                }

                if (resolvedStream != null && resolvedStream.availableQualities.isEmpty()) {
                    item(key = "no_qualities") {
                        StatusCard(
                            title = "No formats found",
                            detail = "This video did not return any downloadable quality options.",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoInfoCard(stream: ResolvedStream) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = stream.title?.takeIf(String::isNotBlank) ?: "YouTube video",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val metadata = buildList {
                stream.uploader?.takeIf(String::isNotBlank)?.let(::add)
                if (stream.durationSeconds > 0) add(formatDuration(stream.durationSeconds))
            }.joinToString(" • ")
            if (metadata.isNotBlank()) {
                Text(
                    text = metadata,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun QualityRow(
    quality: VideoQuality,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val detail = buildList {
        quality.codec?.takeIf(String::isNotBlank)?.let(::add)
        if (quality.fps > 0) add("${quality.fps} fps")
        if (quality.bitrate > 0L) add("${(quality.bitrate / 1000L).toInt()} kbps")
        if (quality.isDASH) add("Separate audio")
        if (quality.isAudioOnly) add("Audio only")
    }.joinToString(" • ").ifBlank { "Available format" }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = quality.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            RadioButton(
                selected = selected,
                onClick = onClick,
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun StatusCard(
    title: String,
    detail: String,
    isError: Boolean = false,
    isSuccess: Boolean = false,
    progress: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    isError -> MaterialTheme.colorScheme.error
                    isSuccess -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (progress) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

private fun pasteClipboard(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()?.trim()?.takeIf(String::isNotBlank)
}

private fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return ""
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remaining = seconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, remaining)
    } else {
        "%d:%02d".format(minutes, remaining)
    }
}
