package work.maister.polka

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal fun ByteArray.hexDigest() = joinToString("") { "%02x".format(it) }
private val reader by lazy { Link.quick.newBuilder().readTimeout(5, TimeUnit.MINUTES).build() }

internal suspend fun details(path: String, hash: Boolean = false) = withContext(Dispatchers.IO) {
    val url = Link.url("inspect", "p" to path, "s" to if (hash) "1" else "0")
    Link.ask(reader, Request(url)).use { JSONObject(it.body.string()) }
}

internal fun scanFolder(root: String, q: String, audit: Boolean) = flow {
    val url = Link.url("scan","p" to root,"q" to q,"s" to if (audit) "1" else "0")
    Link.ask(reader, Request(url)).use {
        val src = it.body.source()
        while (true) {
            currentCoroutineContext().ensureActive()
            val line = runInterruptible { src.readUtf8Line() } ?: throw IOException("Обход прерван")
            val row = JSONObject(line)
            emit(row)
            if (row.optBoolean("end")) break
        }
    }
}.flowOn(Dispatchers.IO).buffer(64)

internal fun JSONObject.entry() = Entry(
    name=getString("name"), parent=getString("parent"), kind=getInt("kind"), size=getLong("size"),
    mtime=getLong("mtime"), identity=optString("identity"), version=optString("version")
)

// Private per-host references. A saved query is evaluated anew on every invocation.
internal class Library(private val c: Context, private val owner: String = Link.laptopId) {
    private val prefs = c.getSharedPreferences("library-$owner", Context.MODE_PRIVATE)
    private val directory get() = File(c.filesDir,"offline/$owner")
    fun rows(key: String): List<JSONObject> {
        val all = JSONArray(prefs.getString(key,"[]") ?: "[]")
        return List(all.length()) { all.getJSONObject(it) }
    }
    private fun write(key: String, rows: List<JSONObject>) {
        prefs.edit().putString(key, JSONArray(rows).toString()).apply()
    }
    fun remove(key: String, row: JSONObject) {
        write(key, rows(key).filterNot { it.toString() == row.toString() })
        if (key == "offline") local(row).delete()
    }
    fun saveQuery(root: String, q: String) {
        write("queries", listOf(JSONObject().put("root",root).put("q",q)) +
            rows("queries").filterNot { it.getString("root")==root && it.getString("q")==q })
    }
    fun mark(tag: String, selected: Map<String, Entry>) {
        val fresh = selected.map { (p,e) ->
            JSONObject().put("tag",tag).put("path",p).put("identity",e.identity).put("version",e.version)
        }
        write("marks",fresh + rows("marks").filterNot { it.getString("tag")==tag && it.getString("path") in selected })
    }
    private fun moved(before: String, after: String) {
        write("queries", rows("queries").onEach {
            val p = it.getString("root")
            if (p == before || p.startsWith("$before/")) it.put("root",after+p.removePrefix(before))
        })
        write("marks", rows("marks").onEach {
            val p = it.getString("path")
            if (p == before || p.startsWith("$before/")) it.put("path",after+p.removePrefix(before))
        })
    }
    suspend fun record(op: String, src: String, result: String): JSONObject {
        val event = JSONObject().put("op",op).put("src",src).put("result",result)
            .put("time",System.currentTimeMillis())
        if (op == "move" || op == "rename") moved(src,result)
        write("history", listOf(event) + rows("history").take(299))
        if (op != "trash" && owner == Link.laptopId) {
            val version = try { details(result).getString("version") }
                catch (e: CancellationException) { throw e } catch (_: Exception) { return event }
            val updated = rows("history").map {
                if (it.toString() == event.toString()) it.put("version",version) else it
            }
            write("history",updated)
            event.put("version",version)
        }
        return event
    }
    suspend fun undo(event: JSONObject) {
        check(owner == Link.laptopId && !event.optBoolean("undone"))
        val src = event.getString("src")
        val path = event.getString("result")
        val op = event.getString("op")
        val token = event.optString("version")
        if (op != "trash") {
            val current = details(path)
            if (op=="copy" && current.getString("mime")=="inode/directory")
                throw IOException("Проверьте содержимое папки перед удалением копии")
            if (token.isEmpty() || current.getString("version") != token)
                throw IOException("Объект изменён или недоступен. Отмена остановлена")
        }
        val parent = src.substringBeforeLast('/')
        val name = src.substringAfterLast('/')
        val actual = when (op) {
            "trash" -> "$parent/" + Link.haul("restore",src,path) { _,_ -> }
            "rename" -> "$parent/" + Link.op("rename",path,name,token)
            "move" -> "$parent/" + Link.haul("return",path,src,token) { _,_ -> }
            "copy" -> {
                val slot = Link.haul("trash",path,"",token) { _,_ -> }
                record("trash",path,slot)
                ""
            }
            else -> throw IOException("Неизвестная операция")
        }
        if (op=="move" || op=="rename") moved(path,actual)
        if (op=="trash" && src!=actual) moved(src,actual)
        write("history",rows("history").onEach {
            if (it.toString()==event.toString()) it.put("undone",true).put("actual",actual)
        })
        event.put("undone",true)
    }

    private fun local(row: JSONObject) = File(directory, row.getString("file"))
    suspend fun verifyCopy(row: JSONObject) = withContext(Dispatchers.IO) {
        val file = local(row)
        check(file.isFile) { "Нет локальной копии" }
        val h = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256*1024)
            while (true) {
                ensureActive()
                val n = input.read(buf)
                if (n<0) break
                h.update(buf,0,n)
            }
        }
        check(h.digest().hexDigest()==row.getString("sha256")) { "Локальная копия повреждена" }
        file
    }

    suspend fun restoreCopy(row: JSONObject): String {
        val f = verifyCopy(row)
        check(owner.isNotEmpty() && owner == Link.laptopId)
        val path = row.getString("path")
        val parent = path.substringBeforeLast('/')
        val saved = Link.put(parent,path.substringAfterLast('/'),row.getLong("mtime"),
            f.length(),row.getString("sha256"),f.asRequestBody())
        record("copy",path,"$parent/$saved")
        return "На ноутбуке · $saved"
    }

    fun open(row: JSONObject) {
        val f = local(row)
        check(f.isFile)
        val uri = FileProvider.getUriForFile(c,"work.maister.polka.offline",f)
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,c.contentResolver.getType(uri) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    suspend fun pin(path: String, e: Entry) {
        val row = withContext(Dispatchers.IO) {
            check(owner.isNotEmpty() && owner==Link.laptopId)
            directory.mkdirs()
            val part = File.createTempFile("pin", ".part", directory)
            val ext = e.ext.takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) } ?: "bin"
            val dest = File(directory, "${part.nameWithoutExtension}.$ext")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                Link.ask(Link.bulk, Request(Link.url("file","p" to path))).use { resp ->
                    part.outputStream().use { out ->
                        val input = resp.body.byteStream()
                        val buf = ByteArray(256*1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf,0,n)
                            out.write(buf,0,n)
                        }
                        out.fd.sync()
                    }
                }
                val meta = details(path,true)
                check(owner==Link.laptopId && part.length()==e.size &&
                    meta.getString("version")==e.version && meta.getString("sha256")==digest.digest().hexDigest()) {
                    "Файл изменился. Откройте папку заново"
                }
                check(part.renameTo(dest))
                meta.put("path",path).put("file",dest.name).put("time",System.currentTimeMillis())
            } finally { part.delete() }
        }
        write("offline",listOf(row) + rows("offline"))
    }
}
