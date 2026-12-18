package io.github.tvk.fossslack

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun decodeImage(bytes: ByteArray, maxSide: Int): Bitmap? {
    require(maxSide > 0)
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    if (opts.outHeight !in 1..32768 || opts.outWidth !in 1..32768) return null
    while ((maxOf(opts.outHeight, opts.outWidth) + opts.inSampleSize - 1) / opts.inSampleSize > maxSide) opts.inSampleSize *= 2
    opts.inJustDecodeBounds = false
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

internal fun interface Pictures {
    suspend fun load(url: String, maxSide: Int): Bitmap?
}

internal class WorkspaceMedia(private val media: SlackMedia, private val rpc: Rpc) : Pictures {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val slots = Semaphore(3)
    var emoji by mutableStateOf<Map<String, EmojiValue>>(emptyMap())
        private set

    suspend fun loadEmoji() {
        emoji = try {
            withContext(Dispatchers.IO) { emojiDirectory(rpc.call("emoji.list", emptyMap())) }
        } catch (_: SlackError) { emptyMap() }
    }

    override suspend fun load(url: String, maxSide: Int): Bitmap? = withContext(Dispatchers.IO) {
        val key = "$maxSide:$url"
        cache[key] ?: slots.withPermit {
            val limit = if (maxSide <= 128) 1_048_576L else 8_388_608L
            cache[key] ?: media.download(url, limit)?.let {
                ensureActive()
                decodeImage(it, maxSide)?.also { bitmap -> cache.put(key, bitmap) }
            }
        }
    }
}

internal val LocalPictures = staticCompositionLocalOf<Pictures?> { null }
internal val LocalCustomEmoji = compositionLocalOf<Set<String>> { emptySet() }
internal val LocalEmojiData = compositionLocalOf<Map<String, EmojiValue>> { emptyMap() }

@Composable
internal fun ProvideMedia(media: WorkspaceMedia?, content: @Composable () -> Unit) {
    LaunchedEffect(media) { media?.loadEmoji() }
    val entries = media?.emoji.orEmpty()
    CompositionLocalProvider(
        LocalPictures provides media,
        LocalCustomEmoji provides entries.keys,
        LocalEmojiData provides entries,
        content = content,
    )
}

@Composable
internal fun CustomEmoji(name: String) {
    when (val value = LocalEmojiData.current[name]) {
        is EmojiValue.Picture -> {
            val pictures = LocalPictures.current
            var bitmap by remember(pictures, value.url) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(pictures, value.url) { bitmap = pictures?.load(value.url, 128) }
            bitmap?.let { Image(it.asImageBitmap(), ":$name:", Modifier.fillMaxSize()) }
                ?: Text("◌", maxLines = 1)
        }
        is EmojiValue.Glyph -> Text(value.text, maxLines = 1)
        null -> Text(":$name:", maxLines = 1)
    }
}

@Composable
internal fun MessageImages(message: Message) {
    val pictures = LocalPictures.current ?: return
    for (image in message.images) key(image) {
        val description = image.description.ifBlank { stringResource(R.string.chat_shared_image) }
        var expanded by remember { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(true) }
        var bitmap by remember(pictures) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(pictures, attempt) {
            loading = true
            bitmap = pictures.load(image.preview, 1024)
                ?: if (image.preview != image.original) pictures.load(image.original, 1024) else null
            loading = false
        }
        val preview = bitmap
        when {
            preview != null -> {
                Image(
                    preview.asImageBitmap(), description,
                    Modifier.padding(top = 6.dp).widthIn(max = 400.dp).heightIn(max = 300.dp)
                        .clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = stringResource(R.string.chat_enlarge)) { expanded = true },
                    contentScale = ContentScale.Fit,
                )
                if (expanded) ImageViewer(pictures, image, description, preview) { expanded = false }
            }
            loading -> LinearProgressIndicator(Modifier.padding(vertical = 12.dp).width(128.dp))
            else -> TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.chat_retry_image, description)) }
        }
    }
}

@Composable
private fun ImageViewer(pictures: Pictures, image: SlackImage, description: String, preview: Bitmap, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var full by remember(pictures, image) { mutableStateOf(preview) }
        LaunchedEffect(pictures, image) {
            full = pictures.load(image.original, 2048) ?: preview
        }
        var scale by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val transform = rememberTransformableState { zoom, delta, _ ->
            scale = (scale * zoom).coerceIn(1f, 6f)
            pan = if (scale == 1f) Offset.Zero else pan + delta
        }
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            Image(full.asImageBitmap(), description, Modifier.fillMaxSize().transformable(transform)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    val dx = size.width * (scale - 1f) / 2
                    val dy = size.height * (scale - 1f) / 2
                    translationX = pan.x.coerceIn(-dx, dx)
                    translationY = pan.y.coerceIn(-dy, dy)
                })
            FilledTonalButton(onClick = close, Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                Text(stringResource(R.string.chat_close))
            }
        }
    }
}
