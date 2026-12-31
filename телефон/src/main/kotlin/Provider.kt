package work.maister.polka

import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as D
import android.provider.DocumentsContract.Root as R
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.Response

const val AUTHORITY = "work.maister.polka.files"
fun uriOf(addr: String): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, addr)
fun mimeOf(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
    ?: when (name.substringAfterLast('.').lowercase()) { "md", "log", "toml", "yaml", "yml" -> "text/plain"; else -> "application/octet-stream" }

/** Ноутбук как диск в самом Android: виден в выборе файлов у любого приложения. */
class LaptopProvider : DocumentsProvider() {
    private val rootCols = arrayOf(R.COLUMN_ROOT_ID, R.COLUMN_DOCUMENT_ID, R.COLUMN_TITLE, R.COLUMN_SUMMARY, R.COLUMN_FLAGS, R.COLUMN_ICON)
    private val docCols = arrayOf(D.COLUMN_DOCUMENT_ID, D.COLUMN_DISPLAY_NAME, D.COLUMN_MIME_TYPE, D.COLUMN_SIZE, D.COLUMN_LAST_MODIFIED, D.COLUMN_FLAGS)
    private val hand by lazy { Handler(HandlerThread("proxy").apply { start() }.looper) }
    override fun onCreate(): Boolean { Link.start(context!!); return true }

    private fun <T> net(f: suspend () -> T): T = try { runBlocking { f() } } catch (e: IOException) { throw FileNotFoundException(e.message) }

    override fun queryRoots(p: Array<String>?): Cursor = MatrixCursor(p ?: rootCols).apply {
        if (!Link.paired.value) return@apply
        // Список дисков система спрашивает часто; сеть ради него не будим.
        val r = Link.Memory.roots() ?: return@apply
        newRow().add(R.COLUMN_ROOT_ID, HOME).add(R.COLUMN_DOCUMENT_ID, HOME).add(R.COLUMN_TITLE, "Ноутбук").add(R.COLUMN_SUMMARY, r.host)
            .add(R.COLUMN_FLAGS, R.FLAG_SUPPORTS_SEARCH or R.FLAG_SUPPORTS_IS_CHILD).add(R.COLUMN_ICON, R_ICON)
    }
    override fun isChildDocument(parent: String, doc: String) = parent == HOME || doc.startsWith("$parent/")

    /** Под замком системный выбор файлов видит только имя диска и кнопку входа. Кому файл уже отдан, тот дочитает. */
    private fun guard(id: String? = null) {
        val c = context!!
        if (id == HOME || Lock.check(touch = true)) return
        if (id != null && c.checkCallingPermission(android.Manifest.permission.MANAGE_DOCUMENTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        throw android.app.AuthenticationRequiredException(SecurityException("Полка закрыта"), UnlockActivity.pending(c))
    }

    private fun MatrixCursor.put(addr: String, e: Entry) {
        newRow().add(D.COLUMN_DOCUMENT_ID, addr).add(D.COLUMN_DISPLAY_NAME, e.name)
            .add(D.COLUMN_MIME_TYPE, if (e.isFolder) D.MIME_TYPE_DIR else mimeOf(e.name))
            .add(D.COLUMN_SIZE, if (e.isFolder) null else e.size).add(D.COLUMN_LAST_MODIFIED, e.mtime)
            .add(D.COLUMN_FLAGS, if (e.pictured) D.FLAG_SUPPORTS_THUMBNAIL else 0)
    }
    private fun places() = Link.Memory.roots()?.places.orEmpty().distinctBy { it.addr }
    private fun entry(addr: String): Entry {
        if (addr == HOME) return Entry("Ноутбук", Kind.FOLDER)
        places().find { it.addr == addr }?.let { return Entry(it.name, Kind.FOLDER) }
        val up = addr.substringBeforeLast('/', "")
        if (up.isEmpty()) throw FileNotFoundException(addr)
        val name = addr.substringAfterLast('/')
        Link.Memory.load(up)?.entries?.find { it.name == name }?.let { return it }
        return net { Link.list(up) }.also { Link.Memory.save(up, it) }.entries.find { it.name == name } ?: throw FileNotFoundException(name)
    }
    override fun queryDocument(id: String, p: Array<String>?): Cursor = MatrixCursor(p ?: docCols).apply { guard(id); put(id, entry(id)) }
    override fun getDocumentType(id: String) = entry(id).let { if (it.isFolder) D.MIME_TYPE_DIR else mimeOf(it.name) }
    override fun queryChildDocuments(id: String, p: Array<String>?, sort: String?): Cursor = MatrixCursor(p ?: docCols).apply {
        guard()
        if (id == HOME) places().forEach { put(it.addr, Entry(it.name, Kind.FOLDER)) }
        else net { Link.list(id) }.also { Link.Memory.save(id, it) }.entries.filter { !it.hidden }.arranged(Sort.Time).forEach { put("$id/${it.name}", it) }
    }
    override fun querySearchDocuments(root: String, q: String, p: Array<String>?): Cursor = MatrixCursor(p ?: docCols).apply {
        guard()
        net { Link.find("", q) }.entries.forEach { put("${it.parent}/${it.name}", it) }
    }
    override fun openDocumentThumbnail(id: String, hint: Point, s: CancellationSignal?): AssetFileDescriptor {
        guard(id)
        val b = net { Link.ask(Link.quick, Request(Link.url("thumb", "p" to id, "s" to "384"))) }.use { it.body.bytes() }
        val (r, w) = ParcelFileDescriptor.createPipe()
        Thread { ParcelFileDescriptor.AutoCloseOutputStream(w).use { runCatching { it.write(b) } } }.start()
        return AssetFileDescriptor(r, 0, b.size.toLong())
    }
    override fun openDocument(id: String, mode: String, s: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Только чтение")
        guard(id)
        val e = entry(id)
        return context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, Remote(id, e.size), hand)
    }

    /** Файл читается прямо с ноутбука, без полной загрузки. Подряд идущие чтения берут из одного открытого потока. */
    private class Remote(val addr: String, val size: Long) : ProxyFileDescriptorCallback() {
        private var resp: Response? = null
        private var src: InputStream? = null
        private var at = 0L
        override fun onGetSize() = size
        override fun onRead(offset: Long, want: Int, data: ByteArray): Int {
            if (offset >= size) return 0
            val need = minOf(want.toLong(), size - offset).toInt()
            repeat(3) { attempt ->
                try {
                    val gap = offset - at
                    if (src != null && gap in 1..262_144) { src!!.skipNBytes(gap); at = offset }
                    if (src == null || at != offset) {
                        onRelease()
                        resp = runBlocking { Link.ask(Link.bulk, Request.Builder().url(Link.url("file", "p" to addr)).header("Range", "bytes=$offset-").build()) }
                        src = resp!!.body.byteStream(); at = offset
                    }
                    val n = src!!.readNBytes(data, 0, need)
                    at += n
                    if (n == need) return n
                    onRelease()
                } catch (e: Refused) { throw ErrnoException("read", OsConstants.ENOENT) } catch (e: IOException) { onRelease() }
            }
            throw ErrnoException("read", OsConstants.EIO)
        }
        override fun onRelease() { runCatching { resp?.close() }; resp = null; src = null }
    }
    private companion object { const val HOME = "home"; val R_ICON = work.maister.polka.R.mipmap.icon }
}

fun openElsewhere(c: Context, addr: String, name: String) {
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uriOf(addr), mimeOf(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    c.startActivity(Intent.createChooser(i, null))
}
fun shareOut(c: Context, what: List<Pair<String, Entry>>) {
    val uris = ArrayList(what.map { uriOf(it.first) })
    val types = what.map { mimeOf(it.second.name) }.distinct()
    val i = (if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris))
        .setType(types.singleOrNull() ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    i.clipData = android.content.ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
    c.startActivity(Intent.createChooser(i, null))
}
