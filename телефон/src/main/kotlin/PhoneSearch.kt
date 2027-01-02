package work.maister.polka

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.ByteBuffer

data class PhoneHit(val uri: Uri, val name: String, val path: String, val mime: String, val bytes: Long) {
    fun open(c: Context) {
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal fun parseSearch(raw: String): String {
    return raw.trim().split(Regex("\\s+")).joinToString(" ") { term ->
        val key = term.substringBefore(':')
        val value = term.substringAfter(':',"")
        if (key in setOf("after","before") && value.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
            val date = java.time.LocalDate.parse(value)
            "$key:"+date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        } else term
    }
}

internal fun phoneSearch(c: Context, scopes: Set<String>, raw: String) = flow {
    val resolver = c.contentResolver
    val fields = arrayOf(Doc.COLUMN_DOCUMENT_ID,Doc.COLUMN_DISPLAY_NAME,Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE,Doc.COLUMN_LAST_MODIFIED)
    fun fold(v: String) = v.lowercase().replace('ё','е')
    val terms = fold(raw).split(Regex("\\s+"))
    val contents = terms.filter { it.startsWith("text:") }.map { it.substringAfter(':') }
    var count = 0
    var missed = 0
    val found = mutableListOf<PhoneHit>()
    val seen = hashSetOf<Pair<String?,String>>()
    for (scope in scopes) {
        val tree = Uri.parse(scope)
        val top = Docs.getTreeDocumentId(tree)
        val todo = ArrayDeque<Pair<String,String>>()
        todo.add(top to top.substringAfterLast('/'))
        while (todo.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (parent,folder) = todo.removeLast()
            if (!seen.add(tree.authority to parent)) continue
            try {
                val children = Docs.buildChildDocumentsUriUsingTree(tree,parent)
                val cursor = resolver.query(children,fields,null,null,null)
                if (cursor==null) { missed++; continue }
                cursor.use {
                    while (it.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val id = it.getString(0) ?: continue
                        val name = it.getString(1) ?: continue
                        val mime = it.getString(2) ?: "application/octet-stream"
                        val path = "$folder/$name"
                        if (mime == Doc.MIME_TYPE_DIR) { todo.add(id to path); continue }
                        val bytes = if (it.isNull(3)) -1L else it.getLong(3)
                        val time = it.getLong(4)
                        val lower = fold(path)
                        if (!terms.all { word ->
                            val value = word.substringAfter(':',"")
                            when (word.substringBefore(':',"")) {
                                "ext" -> fold(name.substringAfterLast('.',""))==value
                                "type" -> mime.substringBefore('/')==value || value=="pdf" && mime=="application/pdf"
                                "mime" -> mime.contains(value)
                                "min" -> bytes >= (value.toLongOrNull() ?: Long.MAX_VALUE)
                                "max" -> bytes in 0L..(value.toLongOrNull() ?: -1L)
                                "after" -> time >= (value.toLongOrNull() ?: Long.MAX_VALUE)
                                "before" -> time in 1L until (value.toLongOrNull() ?: 0L)
                                "text" -> true
                                "uid","id","unused" -> false
                                else -> word=="*" || lower.contains(word)
                            }
                        }) continue
                        val uri = Docs.buildDocumentUriUsingTree(tree,id)
                        if (contents.isNotEmpty()) {
                            if (bytes !in 0L..8388608L) { missed++; continue }
                            try {
                                val input = resolver.openInputStream(uri) ?: throw java.io.IOException()
                                val buf = input.use { src -> src.readNBytes(8388609) }
                                if (buf.size>8388608) { missed++; continue }
                                val text = fold(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buf)).toString())
                                if (!contents.all { token -> text.contains(token) }) continue
                            } catch (ex: java.io.IOException) { missed++; continue }
                        }
                        count++
                        if (found.size < 500) found += PhoneHit(uri,name,path,mime,bytes)
                        if (count%100==0) emit(found.toList() to "Телефон · $count…")
                    }
                }
            } catch (ex: CancellationException) { throw ex }
              catch (_: SecurityException) { missed++ }
              catch (_: java.io.IOException) { missed++ }
        }
    }
    emit(found.toList() to "Телефон · $count · пропущено $missed"+if(count>500) " · первые 500" else "")
}.flowOn(Dispatchers.IO)
