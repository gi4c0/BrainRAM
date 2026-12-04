package app.brainram.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.brainram.data.SyncJson
import app.brainram.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Group dot + name on surface-3; the Inbox chip has no dot. */
@Composable
fun GroupChip(name: String?, color: Color?, modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(CircleShape)
            .background(Br.surface3)
            .padding(start = if (color != null) 8.dp else 10.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (color != null) Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(name ?: "Inbox", style = Br.label)
    }
}

/** Priority flag: colour plus a glyph, never colour alone. */
@Composable
fun PriorityTag(priority: Int) {
    val (text, color) = when (priority) {
        3 -> "!! High" to Br.prioHigh
        2 -> "! Med" to Br.prioMedium
        1 -> "Low" to Br.prioLow
        else -> return
    }
    Text(text, style = Br.meta.copy(color = color))
}

/** Link metadata the server fetched: title, site, type, reading time. */
data class LinkMeta(val title: String?, val site: String?, val type: String?, val readingMin: Int?, val image: String?) {
    /** "letterboxd.com · film · 12 min read" */
    fun line(): String? = listOfNotNull(site, type, readingMin?.let { "$it min read" })
        .joinToString(" · ").ifEmpty { null }

    companion object {
        fun parse(json: String?): LinkMeta? {
            if (json == null || json == "null") return null
            val o = runCatching { SyncJson.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return LinkMeta(s("title"), s("site"), s("type"), (o["reading_min"] as? JsonPrimitive)?.content?.toIntOrNull(), s("image"))
        }
    }
}

/** "4m", "2h", "Yesterday", "Mon", "Oct 28". */
fun relativeTime(ms: Long, now: Long = System.currentTimeMillis()): String {
    val diff = now - ms
    if (diff < 60_000) return "now"
    if (diff < 3_600_000) return "${diff / 60_000}m"
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days == 0L -> "${diff / 3_600_000}h"
        days == 1L -> "Yesterday"
        days < 7 -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(day)
        day.year == today.year -> DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()).format(day)
        else -> DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()).format(day)
    }
}

fun absoluteTime(ms: Long): String =
    DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.getDefault())
        .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

/** A blob image decoded near [maxPx], fetched from the server when not on this device yet. */
@Composable
fun BlobImage(hash: String, maxPx: Int, modifier: Modifier, contentScale: ContentScale = ContentScale.Crop) {
    val context = LocalContext.current
    val key = "$hash@$maxPx"
    val bitmap by produceState(bitmaps.get(key), key) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            val file = context.graph.sync.fetchBlob(hash) ?: return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?.also { bitmaps.put(key, it) }
        }
    }
    val b = bitmap
    if (b != null) {
        Image(b.asImageBitmap(), contentDescription = null, modifier = modifier, contentScale = contentScale)
    } else {
        Box(modifier.background(Br.surface3), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Image, null, tint = Br.inkFaint)
        }
    }
}

/** The 56–64dp square on the right of a card. */
@Composable
fun CardThumb(imageHash: String?, kind: String, size: Dp) {
    val shape = RoundedCornerShape(8.dp)
    val m = Modifier.size(size).clip(shape)
    if (imageHash != null) {
        BlobImage(imageHash, 192, m)
        return
    }
    val icon: ImageVector = when (kind) {
        "link" -> Icons.Outlined.Link
        "file" -> Icons.Outlined.Description
        else -> return
    }
    Box(m.background(Br.surface3), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Br.inkMuted)
    }
}

/** "1 item", "3 items". */
fun itemCount(n: Int): String = if (n == 1) "1 item" else "$n items"
