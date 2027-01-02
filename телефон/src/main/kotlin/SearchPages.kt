package work.maister.polka

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.protobuf.ProtoBuf

// Temporary result pages. Only a screenful of rows is composed and only the selected page stays in RAM.
internal class SearchPages(context: Context) {
    private val cache = context.cacheDir
    private val folder = File(cache,"scan-"+java.util.UUID.randomUUID())
    private fun page(n: Int) = File(folder,"$n.pb")
    @Synchronized fun clear() { folder.deleteRecursively() }

    data class Update(val pages: Int, val first: List<Entry>?, val progress: String?)

    fun query(root: String, q: String) = flow {
        var pages = 0
        val chunk = arrayListOf<Entry>()
        var last = 0L
        scanFolder(root,q,false).collect { row ->
            if (row.has("name")) chunk += row.entry()
            val end = row.optBoolean("end")
            val now = android.os.SystemClock.elapsedRealtime()
            val flush = chunk.size>=500 || end && chunk.isNotEmpty()
            val progress = if (row.has("visited")) {
                val lead = if (end) "Совпадений: ${row.getLong("hits")}" else "Идёт обход"
                "$lead · просмотрено ${row.getLong("visited")} · пропущено ${row.getLong("skipped")}"
            } else null
            val first = if (pages==0 && (flush || now-last>=200)) chunk.toList() else null
            if (flush) {
                synchronized(this@SearchPages) {
                    check(cache.usableSpace>64_000_000) { "Мало места для следующих страниц" }
                    folder.mkdirs()
                    page(pages).writeBytes(ProtoBuf.encodeToByteArray(Listing.serializer(), Listing(chunk)))
                }
                chunk.clear()
                pages++
            }
            if (progress!=null || first!=null || flush) {
                emit(Update(pages,first,progress))
                last=now
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun read(n: Int) = withContext(Dispatchers.IO) {
        ProtoBuf.decodeFromByteArray(Listing.serializer(),page(n).readBytes()).entries
    }
}
