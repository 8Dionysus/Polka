package work.maister.polka

import android.content.Context
import android.net.Network
import android.os.StatFs
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.disk.DiskCache
import coil3.imageLoader
import java.io.IOException
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.coroutines.executeAsync

const val PREVIEW_PX = 320
private const val LIMIT = 64_000_000L
private const val RESERVE = 512_000_000L
fun previewKey(addr: String, e: Entry) = "p$PREVIEW_PX:${Link.laptopId}:$addr:${e.mtime}:${e.size}"

private data class Count(val ready: Int = 0, val bytes: Long = 0, val disk: Long = 0,
                         val skipped: Int = 0, val note: String = "", val failed: Boolean = false) {
    fun add(n: Long, block: Long) = copy(ready = ready + 1, bytes = bytes + n,
        disk = disk + ((n + block - 1) / block) * block)

    // 50 пробных файлов: в среднем 9,1 КБ данных, 11,4 КБ с округлением до блоков.
    // С каждым сохранённым файлом вес начальной оценки уменьшается.
    fun remaining(total: Int) = (total - ready - skipped).coerceAtLeast(0) * ((disk + 4 * 11400L) / (ready + 4))
}

/** Один проход по локальным ключам, затем только недостающее. Декодировать картинки не нужно. */
private suspend fun prepare(
    context: Context, dir: String, files: List<Entry>, wifi: Network?, clear: Boolean, update: (Count) -> Unit,
) = withContext(Dispatchers.IO) {
    val cache = context.imageLoader.diskCache ?: return@withContext
    val block = StatFs(context.cacheDir.path).blockSizeLong
    val missing = ArrayList<Entry>()
    var count = Count()
    for (e in files) {
        ensureActive()
        val key = previewKey("$dir/${e.name}", e)
        if (clear) { cache.remove(key); continue }
        val bytes = cache.openSnapshot(key)?.use { it.data.toFile().length() } ?: 0
        AppMetrics.cache(bytes > 0)
        if (bytes > 0) count = count.add(bytes, block)
        else missing.add(e)
    }
    update(count)
    if (wifi == null || missing.isEmpty()) return@withContext
    // Сокеты привязаны к выбранной сети. При её потере загрузка не продолжится через LTE.
    val client = Link.quick.newBuilder().socketFactory(wifi.socketFactory).build()
    for ((i, e) in missing.withIndex()) {
        ensureActive()
        if (Link.wifi.value != wifi) break
        if (i % 16 == 0 && context.cacheDir.usableSpace < RESERVE) {
            update(count.copy(note = "На телефоне мало места")); break
        }
        val addr = "$dir/${e.name}"
        val request = Request.Builder().url(Link.thumb(e, addr, PREVIEW_PX)).build()
        val bytes = client.newCall(request).executeAsync().use { r ->
            when {
                r.code == 404 -> null
                !r.isSuccessful -> throw IOException()
                else -> r.body.bytes()
            }
        }
        if (bytes == null || bytes.isEmpty()) {
            count = count.copy(skipped = count.skipped + 1)
        } else {
            val next = count.add(bytes.size.toLong(), block)
            if (next.disk > LIMIT) {
                update(count.copy(note = "Достигнут лимит папки")); break
            }
            ensureActive()
            cache.save(previewKey(addr, e), bytes)
            count = next
        }
        if (i % 8 == 0 || i == missing.lastIndex) update(count)
    }
}

// Тот же ключ, который читает Coil в сетке и просмотрщике. Пустые метаданные
// обозначают локальный файл: не храним по отдельной копии HTTP-заголовков.
private fun DiskCache.save(key: String, bytes: ByteArray) {
    val editor = openEditor(key) ?: throw IOException()
    try {
        editor.metadata.toFile().writeBytes(byteArrayOf())
        editor.data.toFile().writeBytes(bytes)
        editor.commit()
    } catch (e: IOException) {
        runCatching { editor.abort() }
        throw e
    }
}

@Composable
fun FolderPreviews(s: Shelf, hidden: Boolean, show: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { context.getSharedPreferences("previews", Context.MODE_PRIVATE) }
    val key = "${Link.laptopId}:${s.addr}"
    var enabled by remember { mutableStateOf(settings.getBoolean(key, false)) }
    var clear by remember { mutableStateOf(false) }
    if (!enabled && !show && !clear) return
    val life = LocalLifecycleOwner.current
    val wifi by Link.wifi.collectAsStateWithLifecycle()
    val files = remember(s.entries, hidden, clear) { s.entries.orEmpty().filter { it.pictured && (clear || hidden || !it.hidden) } }
    var count by remember(files) { mutableStateOf(Count()) }
    var retry by remember { mutableIntStateOf(0) }
    fun enable(value: Boolean) { enabled = value; settings.edit { putBoolean(key, value) } }
    LaunchedEffect(files, wifi, enabled, clear, retry) {
        life.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                prepare(context, s.addr, files, if (enabled) wifi else null, clear) { count = it }
            } catch (e: IOException) {
                ensureActive()
                count = count.copy(note = "Не удалось обновить кэш", failed = true)
            } finally {
                if (isActive) clear = false
            }
        }
    }
    if (!show) return
    val left = count.remaining(files.size)
    val tones = LocalTones.current
    AlertDialog(close, title = { Text("Миниатюры", fontSize = 21.sp) }, containerColor = tones.raised,
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.name, fontSize = 16.sp, maxLines = 2)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Сохранять по Wi-Fi", Modifier.weight(1f), fontSize = 16.sp)
                Switch(enabled, { enable(it) }, enabled = !clear)
            }
            Text("Пока папка открыта, «Полка» сохраняет миниатюры её файлов. Подпапки пропускает.", color = tones.soft)
            if (files.isEmpty()) Text(if (s.entries == null) "Открываю папку…" else "Здесь нет файлов с миниатюрами")
            else {
                LinearProgressIndicator(progress = { count.ready.toFloat() / files.size }, modifier = Modifier.fillMaxWidth(), color = tones.accent)
                Text("Сохранено ${count.ready} из ${files.size}  ·  ${size(count.bytes)}")
                if (count.ready > 0) Text("На диске около ${size(count.disk)}", color = tones.soft)
                if (left > 0) Text(if (count.ready == 0) "Понадобится около ${size(left)}" else "Ещё потребуется около ${size(left)}", color = tones.soft)
                if (count.skipped > 0) Text("Без миниатюры — ${count.skipped}", color = tones.soft)
                if (count.disk + left > LIMIT) Text("Лимит папки — ${size(LIMIT)}. Поместится часть миниатюр.", color = tones.soft)
                when {
                    clear -> Text("Очищаю…")
                    count.note.isNotBlank() -> Text(count.note, color = tones.bad)
                    enabled && left > 0 && wifi == null -> Text("Жду безлимитный Wi-Fi", color = tones.accent)
                }
            }
        } },
        dismissButton = {
            if (count.ready > 0) TextButton({ enable(false); clear = true }, enabled = !clear) { Text("Очистить", color = tones.bad) }
        },
        confirmButton = {
            if (count.failed) TextButton({ retry++ }) { Text("Повторить") }
            TextButton(close) { Text("Готово") }
        })
}
