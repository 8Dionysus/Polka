package work.maister.polka

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/** Одна просьба человека: «скачать это» или «отправить туда». Внутри может быть много файлов. */
enum class Way { Down, Up, Within }
data class Batch(val id: Long, val way: Way, val title: String, val done: Long = 0, val total: Long = 0, val speed: Long = 0,
                 val paused: Boolean = false, val priority: Boolean = false, val limit: Long = 0,
                 val files: Int = 0, val finished: Boolean = false, val error: String? = null)

object Transfers {
    val list = MutableStateFlow<List<Batch>>(emptyList())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    private val ids = AtomicLong()
    private const val PIECE = 256 * 1024

    private fun change(id: Long, f: (Batch) -> Batch) = list.update { l -> l.map { if (it.id == id) f(it) else it } }
    private val nextWrite = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    fun pause(id: Long) = change(id) { it.copy(paused = !it.paused) }
    fun priority(id: Long) = change(id) { it.copy(priority = !it.priority) }
    fun limit(id: Long) = change(id) {
        it.copy(limit = when (it.limit) { 0L -> 1_000_000L; 1_000_000L -> 5_000_000L; else -> 0L })
    }
    // Admit batches in order, with three concurrent files inside a batch.
    private suspend fun <T> process(id: Long, items: List<T>, action: suspend (T) -> Unit) = coroutineScope {
        val index = java.util.concurrent.atomic.AtomicInteger()
        List(minOf(3,items.size)) {
            async {
                while (true) {
                    val n = index.getAndIncrement()
                    if (n>=items.size) break
                    awaitTurn(id)
                    action(items[n])
                }
            }
        }.awaitAll()
    }
    private suspend fun awaitTurn(id: Long) {
        while (true) {
            val ready = list.value.filter { !it.finished && !it.paused && it.way != Way.Within }
            if ((ready.firstOrNull { it.priority } ?: ready.firstOrNull())?.id == id) return
            delay(100)
        }
    }
    // Called on IO or the OkHttp request writer, never on the UI thread.
    private fun pace(id: Long, bytes: Int) {
        while (true) {
            val batch = list.value.firstOrNull { it.id==id } ?: throw IOException("Отменено")
            if (jobs[id]?.isActive != true) throw IOException("Отменено")
            if (batch.paused) { Thread.sleep(80); continue }
            if (batch.limit>0) {
                val now = SystemClock.elapsedRealtime()
                val until = nextWrite.compute(id) { _,prev ->
                    maxOf(now,prev ?: now) + bytes * 1000L / batch.limit
                } ?: now
                if (until>now) Thread.sleep(until-now)
            }
            return
        }
    }
    fun cancel(id: Long) { jobs.remove(id)?.cancel(); list.update { l -> l.filterNot { it.id == id } } }
    fun dismiss(id: Long) = list.update { l -> l.filterNot { it.id == id && it.finished } }

    private fun begin(c: Context, way: Way, title: String, work: suspend CoroutineScope.(Long, AtomicLong) -> Unit) {
        val id = ids.incrementAndGet()
        list.update { it + Batch(id, way, title) }
        c.startForegroundService(Intent(c, TransferService::class.java))
        val task = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            awaitTurn(id)
            val moved = AtomicLong()
            val clock = launch {
                var was = 0L; var at = SystemClock.elapsedRealtime(); var smooth = 0.0
                while (isActive) {
                    delay(250)
                    val now = SystemClock.elapsedRealtime(); val n = moved.get()
                    val v = (n - was) * 1000.0 / (now - at).coerceAtLeast(1)
                    smooth = if (smooth == 0.0) v else smooth * .7 + v * .3
                    was = n; at = now
                    change(id) { it.copy(done = n, speed = smooth.toLong()) }
                }
            }
            val error = try { coroutineScope { work(id, moved) }; null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { e.message ?: "Не получилось" }
            clock.cancel()
            change(id) { it.copy(done = moved.get(), finished = true, error = error) }
            jobs.remove(id); nextWrite.remove(id)
            if (error == null) { delay(4000); dismiss(id) }
        }
        jobs[id] = task
        task.invokeOnCompletion { jobs.remove(id); nextWrite.remove(id) }
        task.start()
    }

    /** Дело, которое идёт на самом ноутбуке: здесь только показываем его ход. */
    fun within(id: Long?, title: String, done: Long, total: Long): Long {
        val i = id ?: ids.incrementAndGet().also { n -> list.update { it + Batch(n, Way.Within, title) } }
        change(i) { it.copy(done = done, total = total) }
        return i
    }
    fun gone(id: Long) = list.update { l -> l.filterNot { it.id == id } }

    private class Item(val addr: String, val name: String, val folder: String, val size: Long, val version: String)

    fun download(c: Context, what: List<Pair<String, Entry>>) {
        val title = what.singleOrNull()?.second?.name ?: plural(what.size, "файл", "файла", "файлов")
        begin(c, Way.Down, title) { id, moved ->
            val items = ArrayList<Item>()
            val active = hashSetOf<String>()
            suspend fun gather(addr: String, e: Entry, folder: String) {
                if (e.isFolder) {
                    awaitTurn(id)
                    if (e.identity.isNotEmpty() && !active.add(e.identity)) throw IOException("Циклическая ссылка · ${e.name}")
                    if (folder.count { it=='/' }>256) throw IOException("Слишком глубокая вложенность")
                    Link.list(addr).entries.forEach { gather("$addr/${it.name}", it, "$folder/${e.name}") }
                    active.remove(e.identity)
                }
                else items += Item(addr, e.name, folder, e.size,e.version)
            }
            what.forEach { (a, e) -> gather(a, e, "") }
            change(id) { it.copy(total = items.sumOf { i -> i.size }, files = items.size) }
            process(id,items) { fetch(c,it,moved,id) }
        }
    }

    private suspend fun fetch(c: Context, item: Item, moved: AtomicLong,id: Long) {
        val r = c.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, item.name)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/Полка${item.folder}")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: throw IOException("Телефон не дал создать «${item.name}»")
        try {
            r.openFileDescriptor(uri, "w")!!.use { fd ->
                java.io.FileOutputStream(fd.fileDescriptor).use { out ->
                    val hash = java.security.MessageDigest.getInstance("SHA-256")
                    var at = 0L; var tag: String? = null; var tries = 0
                    while (true) try {
                        val q = Request.Builder().url(Link.url("file", "p" to item.addr))
                        // После обрыва продолжаем с того же места, если файл на ноутбуке не сменился.
                        if (at > 0) { q.header("Range", "bytes=$at-"); tag?.let { q.header("If-Range", it) } }
                        val resp = Link.ask(Link.bulk, q.build())
                        resp.use {
                            if (at > 0 && it.code != 206) { hash.reset(); out.channel.truncate(0); out.channel.position(0); moved.addAndGet(-at); at = 0 }
                            tag = it.header("ETag")
                            val src = it.body.byteStream(); val buf = ByteArray(PIECE)
                            runInterruptible {
                                while (true) {
                                    if (Thread.interrupted()) throw InterruptedException()
                                    val n = src.read(buf); if (n < 0) break
                                    pace(id,n); hash.update(buf,0,n)
                                    out.write(buf, 0, n); at += n; moved.addAndGet(n.toLong()); tries = 0
                                }
                            }
                        }
                        break
                    } catch (e: Refused) { throw e } catch (e: IOException) { if (++tries > 6) throw e; delay(500L shl tries.coerceAtMost(4)) }
                    if (at != item.size) throw IOException("Изменился размер файла")
                    out.fd.sync()
                    if (item.version.isNotEmpty()) {
                        val meta = details(item.addr,true)
                        if (meta.getString("version")!=item.version || meta.getString("sha256")!=hash.digest().hexDigest())
                            throw IOException("Файл изменился или SHA-256 не совпадает")
                    }
                }
            }
            if (r.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)!=1)
                throw IOException("Не удалось завершить загрузку")
        } catch (e: Throwable) { r.delete(uri, null, null); throw e }
    }

    fun upload(c: Context, uris: List<Uri>, dir: String) {
        begin(c, Way.Up, if (uris.size == 1) describe(c, uris[0]).first else plural(uris.size, "файл", "файла", "файлов")) { id, moved ->
            val all = uris.map { it to describe(c, it) }
            change(id) { it.copy(total = all.sumOf { a -> a.second.second ?: 0 }, files = all.size) }
            process(id,all) { (uri,d) ->
                var sent = 0L
                val hash = java.security.MessageDigest.getInstance("SHA-256")
                runInterruptible {
                    val buf = ByteArray(PIECE)
                    (c.contentResolver.openInputStream(uri) ?: throw IOException("Не удалось прочитать файл")).use { src ->
                        while (true) {
                            if (Thread.interrupted()) throw InterruptedException()
                            val n = src.read(buf)
                            if (n<0) break
                            hash.update(buf,0,n)
                        }
                    }
                }
                Link.put(dir, clean(d.first), d.third, d.second, hash.digest().hexDigest(), object : RequestBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength() = d.second ?: -1
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) {
                        moved.addAndGet(-sent); sent = 0
                        val buf = ByteArray(PIECE)
                        (c.contentResolver.openInputStream(uri) ?: throw IOException("Файл на телефоне не открылся")).use { src ->
                            while (true) { val n = src.read(buf); if (n < 0) break; pace(id,n); sink.write(buf, 0, n); sent += n; moved.addAndGet(n.toLong()) }
                        }
                    }
                })
            }
        }
    }

    private fun clean(n: String) = n.replace(Regex("[/\\p{Cntrl}]"), "_").trim().trimStart('.').ifEmpty { "Без имени" }

    /** Имя, размер (если известен) и время изменения. */
    private fun describe(c: Context, u: Uri): Triple<String, Long?, Long> {
        runCatching { c.contentResolver.query(u, null, null, null, null) }.getOrNull()?.use { q ->
            if (q.moveToFirst()) {
                fun col(n: String) = q.getColumnIndex(n).takeIf { it >= 0 && !q.isNull(it) }
                val name = col(OpenableColumns.DISPLAY_NAME)?.let(q::getString) ?: u.lastPathSegment ?: "Без имени"
                val time = col(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let(q::getLong) ?: col(MediaStore.MediaColumns.DATE_MODIFIED)?.let { q.getLong(it) * 1000 } ?: 0
                return Triple(name, col(OpenableColumns.SIZE)?.let(q::getLong)?.takeIf { it > 0 }, time)
            }
        }
        return Triple(u.lastPathSegment ?: "Без имени", null, 0)
    }
}

/** Держит передачу живой, когда приложение свёрнуто, и показывает её ход в шторке. */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop") Transfers.list.value.filter { it.way != Way.Within }.forEach { Transfers.cancel(it.id) }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Передача файлов", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note(Transfers.list.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        scope.coroutineContext[Job]!!.children.forEach { it.cancel() }
        scope.launch {
            while (true) {
                val l = Transfers.list.value
                if (l.none { !it.finished && it.way != Way.Within }) break
                nm.notify(1, note(l)); delay(700)
            }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.coroutineContext[Job]!!.cancel() }

    private fun note(all: List<Batch>): Notification {
        val l = all.filter { !it.finished && it.way != Way.Within }
        val done = l.sumOf { it.done }; val total = l.sumOf { it.total }
        return Notification.Builder(this, "t").setSmallIcon(R.drawable.notify)
            .setContentTitle(l.singleOrNull()?.title ?: plural(l.size, "передача", "передачи", "передач"))
            .setContentText(if (total > 0) "${size(done)} из ${size(total)} · ${size(l.sumOf { it.speed })}/с" else "Готовлю список")
            .setProgress(1000, if (total > 0) (done * 1000 / total).toInt() else 0, total == 0L)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Остановить", PendingIntent.getService(this, 1, Intent(this, TransferService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
    }
}
