package work.maister.polka

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as D
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.IOException

/** Only this session's SAF tree and IDs issued by its own listings are readable. */
private class PhoneTree(private val c:Context, private val tree:Uri) {
    private val root=D.getTreeDocumentId(tree)
    private data class Node(val doc:String,val folder:Boolean,val length:Long)
    private val nodes=HashMap<String,Node>().apply { put("root",Node(root,true,0)) }
    private val ids=HashMap<String,String>()
    val label=root.substringAfterLast('/').substringAfter(':').ifBlank { "Android" }
    private fun uri(doc:String)=D.buildDocumentUriUsingTree(tree,doc)
    fun list(key:String):ByteArray {
        val n=nodes[key] ?: throw IOException("Unknown entry")
        if(!n.folder) throw IOException("Not a folder")
        val rows=JSONArray()
        val fields=arrayOf(D.Document.COLUMN_DOCUMENT_ID,D.Document.COLUMN_DISPLAY_NAME,D.Document.COLUMN_MIME_TYPE,D.Document.COLUMN_SIZE,D.Document.COLUMN_LAST_MODIFIED)
        c.contentResolver.query(D.buildChildDocumentsUriUsingTree(tree,n.doc),fields,null,null,null)?.use { q ->
            while(q.moveToNext()){
                if(rows.length()>=10000 || nodes.size>=100000) throw IOException("Too many entries; choose a smaller folder")
                val doc=q.getString(0); val name=q.getString(1) ?: "Unnamed"; val folder=q.getString(2)==D.Document.MIME_TYPE_DIR
                val length=if(q.isNull(3)) -1L else q.getLong(3)
                val id=ids.getOrPut(doc){UUID.randomUUID().toString()}
                nodes[id]=Node(doc,folder,length)
                rows.put(JSONObject().put("id",id).put("name",name).put("dir",folder).put("size",length).put("mtime",if(q.isNull(4))0L else q.getLong(4)))
            }
        } ?: throw IOException("Folder unavailable")
        return rows.toString().toByteArray(Charsets.UTF_8)
    }
    fun file(key:String):RequestBody {
        val n=nodes[key] ?: throw IOException("Unknown entry")
        if(n.folder || n.length<0) throw IOException("File size unavailable")
        return object:RequestBody(){
            override fun contentType():MediaType?=null
            override fun contentLength()=n.length
            override fun isOneShot()=true
            override fun writeTo(sink:BufferedSink) {
                var total=0L
                (c.contentResolver.openInputStream(uri(n.doc))?:throw IOException("File unavailable")).use { src ->
                    val buf=ByteArray(256*1024)
                    while(true){val got=src.read(buf);if(got<0)break;total+=got;if(total>n.length)throw IOException("File changed");sink.write(buf,0,got)}
                }
                if(total!=n.length)throw IOException("File changed")
            }
        }
    }
    suspend fun serve(status:(String)->Unit) {
        while(currentCoroutineContext().isActive && Link.paired.value){
            try{
                val job=Link.ask(Link.quick,Request(Link.url("reverse/poll","label" to label))).use { if(it.code==204)null else JSONObject(withContext(Dispatchers.IO){it.body.string()})}
                status("Подключено · "+label)
                if(job==null)continue
                val id=job.getString("id");val key=job.getString("node")
                val result=try {
                    val body=withContext(Dispatchers.IO){when(job.getString("op")){
                        "list"->list(key).toRequestBody()
                        "file"->file(key)
                        else->throw IOException("Unknown operation")
                    }}
                    true to body
                }catch(e:CancellationException){throw e}catch(e:Exception){false to (e.message?:"Read failed").toRequestBody()}
                Link.ask(Link.bulk,Request.Builder().url(Link.url("reverse/answer","id" to id,"ok" to result.first.toString())).post(result.second).build()).close()
            }catch(e:CancellationException){throw e}catch(e:Exception){
                status("Ожидание ноутбука…");delay(1500)
            }
        }
    }
}
@Composable
fun PhoneSharing(){
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current
    var tree by remember { mutableStateOf<Uri?>(null) }
    var status by remember { mutableStateOf("Ожидание ноутбука…") }
    val chooser=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){selected->if(selected!=null){tree=selected;status="Подключение…"}}
    OutlinedButton(onClick={chooser.launch(null)},modifier=Modifier.fillMaxWidth()) { Text("Папка телефона → ноутбук") }
    val opened=tree
    if(opened!=null){
        LaunchedEffect(opened){
            lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
                val t=PhoneTree(context,opened)
                try { t.serve { status=it } }
                finally { withContext(NonCancellable) { withTimeoutOrNull(2500) { runCatching { Link.ask(Link.quick,Request.Builder().url(Link.url("reverse/stop")).post(ByteArray(0).toRequestBody()).build()).close() } } } }
            }
        }
        AlertDialog(onDismissRequest={tree=null},title={Text("Телефон → ноутбук")},text={Text("$status\n\nДоступна только выбранная папка, только чтение. Откройте Polka на Fedora. Обмен работает, пока открыт этот экран.")},confirmButton={TextButton(onClick={tree=null}){Text("Остановить")}})
    }
}
