package work.maister.polka

import android.content.Context
import android.content.Intent
import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.MessageDigest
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
private class PhoneTree(private val c:Context, private val tree:Uri,private val writable:Boolean) {
    private val root=D.getTreeDocumentId(tree)
    private data class Node(val doc:String,val folder:Boolean,val length:Long,val parent:String="")
    private val nodes=HashMap<String,Node>().apply { put("root",Node(root,true,0)) }
    private val ids=HashMap<String,String>()
    private val share=MessageDigest.getInstance("SHA-256").digest((Link.laptopId+tree.toString()).toByteArray()).joinToString(""){"%02x".format(it)}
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
                nodes[id]=Node(doc,folder,length,key)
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
    private val cr get()=c.contentResolver
    private fun valid(name:String):String {
        if(name.isBlank()||name=="."||name==".."||name.contains('/')||name.contains('\u0000')||name.startsWith(".polka-part-")) throw IOException("Invalid filename")
        return name
    }
    private fun folder(key:String):Node=nodes[key]?.takeIf{it.folder}?:throw IOException("Unknown folder")
    private fun children(key:String):List<JSONObject>{
        val a=JSONArray(String(list(key),Charsets.UTF_8))
        return (0 until a.length()).map{a.getJSONObject(it)}
    }
    private fun find(key:String,name:String):JSONObject? {
        val matches=children(key).filter{it.getString("name")==name}
        if(matches.size>1)throw IOException("Duplicate name")
        return matches.firstOrNull()
    }
    private fun digest(key:String):String {
        val n=nodes[key]?.takeIf{!it.folder}?:throw IOException("Unknown file")
        return digestUri(uri(n.doc))
    }
    private fun digestUri(u:Uri):String {
        val md=MessageDigest.getInstance("SHA-256")
        (cr.openInputStream(u)?:throw IOException("File unavailable")).use { input ->
            val buf=ByteArray(256*1024)
            while(true){val r=input.read(buf);if(r<0)break;md.update(buf,0,r)}
        }
        return md.digest().joinToString(""){"%02x".format(it)}
    }
    private fun actual(u:Uri):String=cr.query(u,arrayOf(D.Document.COLUMN_DISPLAY_NAME),null,null,null)?.use{if(it.moveToFirst())it.getString(0) else null}?:throw IOException("Provider did not return filename")
    private fun renameDoc(u:Uri,name:String):Uri {
        val renamed=D.renameDocument(cr,u,name)?:throw IOException("Provider cannot rename")
        if(actual(renamed)!=name)throw IOException("Provider renamed to a different name; file preserved")
        return renamed
    }
    private fun mkdir(key:String,name:String):ByteArray {
        if(!writable)throw IOException("Read-only share")
        valid(name)
        val existing=find(key,name)
        if(existing!=null){if(!existing.getBoolean("dir"))throw IOException("Name already exists");return existing.toString().toByteArray()}
        val u=D.createDocument(cr,uri(folder(key).doc),D.Document.MIME_TYPE_DIR,name)?:throw IOException("Cannot create folder")
        if(actual(u)!=name)throw IOException("Provider assigned a different name")
        return find(key,name)?.toString()?.toByteArray()?:throw IOException("Folder unavailable")
    }
    private fun rename(key:String,name:String,expected:String):ByteArray {
        if(!writable)throw IOException("Read-only share")
        valid(name)
        val n=nodes[key]?.takeIf{!it.folder}?:throw IOException("Unknown file")
        if(expected.isEmpty()||digest(key)!=expected)throw IOException("File changed; retry after refresh")
        val parent=n.parent.takeIf{it.isNotEmpty()}?:throw IOException("Parent not available")
        if(find(parent,name)!=null)throw IOException("Name already exists")
        renameDoc(uri(n.doc),name)
        return JSONObject().put("name",name).toString().toByteArray()
    }
    private suspend fun upload(job:JSONObject):ByteArray {
        if(!writable)throw IOException("Read-only share")
        val key=job.getString("node")
        val name=valid(job.getString("name"))
        val size=job.getLong("size")
        val expected=job.optString("expected")
        val wanted=job.getString("hash")
        if(size<0||size>4L*1024*1024*1024||!wanted.matches(Regex("[0-9a-f]{64}")))throw IOException("Invalid upload")
        val existing=find(key,name)
        if(existing!=null && (expected.isEmpty()||existing.getBoolean("dir")||digest(existing.getString("id"))!=expected))throw IOException("Destination changed or already exists")
        if(existing==null&&expected.isNotEmpty())throw IOException("Destination disappeared")
        val partName=".polka-part-"+UUID.randomUUID()
        val part=D.createDocument(cr,uri(folder(key).doc),"application/octet-stream",partName)?:throw IOException("Cannot stage file")
        var staged:Uri?=part
        try {
            val response=Link.ask(Link.bulk,Request(Link.url("reverse/payload","id" to job.getString("id"))))
            response.use { r ->
                val md=MessageDigest.getInstance("SHA-256")
                var got=0L
                (cr.openOutputStream(part,"w")?:throw IOException("Cannot write staging file")).use { out ->
                    r.body.byteStream().use { input ->
                        val buf=ByteArray(256*1024)
                        while(true){
                            currentCoroutineContext().ensureActive()
                            val n=input.read(buf);if(n<0)break
                            got+=n;if(got>size)throw IOException("Upload exceeds declared size")
                            md.update(buf,0,n);out.write(buf,0,n)
                        }
                        out.flush()
                    }
                }
                if(got!=size||md.digest().joinToString(""){"%02x".format(it)}!=wanted)throw IOException("Incomplete or corrupted upload")
            }
            val current=find(key,name)
            var backupUri:Uri?=null
            if(current!=null){
                if(expected.isEmpty()||current.getBoolean("dir")||digest(current.getString("id"))!=expected)throw IOException("Destination changed during upload")
                val backup="$name.polka-previous-"+UUID.randomUUID().toString().take(8)
                if(find(key,backup)!=null)throw IOException("Backup collision")
                backupUri=renameDoc(uri(nodes[current.getString("id")]!!.doc),backup)
                if(digestUri(backupUri)!=expected){
                    // Restore only while the original name remains vacant. Provider
                    // collisions may leave both copies, but no version is discarded.
                    if(find(key,name)==null)runCatching{renameDoc(backupUri,name)}
                    throw IOException("Destination changed; previous version preserved")
                }
            }else if(expected.isNotEmpty())throw IOException("Destination disappeared")
            if(find(key,name)!=null)throw IOException("Destination reappeared")
            // Once rename starts, never delete the staged URI: provider may have changed its identity.
            staged=null
            try{renameDoc(part,name)}
            catch(e:Exception){
                if(backupUri!=null&&find(key,name)==null)runCatching{renameDoc(backupUri,name)}
                throw e
            }
            return JSONObject().put("name",name).put("hash",wanted).toString().toByteArray()
        }finally { staged?.let{runCatching{D.deleteDocument(cr,it)}} }
    }
    suspend fun serve(status:(String)->Unit) {
        while(currentCoroutineContext().isActive && Link.paired.value){
            try{
                val job=Link.ask(Link.quick,Request(Link.url("reverse/poll","label" to label,"share" to share,"writable" to writable.toString()))).use { if(it.code==204)null else JSONObject(withContext(Dispatchers.IO){it.body.string()})}
                status("Подключено · "+label)
                if(job==null)continue
                val id=job.getString("id");val key=job.getString("node")
                val result=try {
                    val body=withContext(Dispatchers.IO){when(job.getString("op")){
                        "list"->list(key).toRequestBody()
                        "file"->file(key)
                        "hash"->JSONObject().put("hash",digest(key)).toString().toRequestBody()
                        "mkdir"->mkdir(key,job.getString("name")).toRequestBody()
                        "rename"->rename(key,job.getString("name"),job.optString("expected")).toRequestBody()
                        "upload"->upload(job).toRequestBody()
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
private suspend fun stopReverse(){
    withContext(NonCancellable){withTimeoutOrNull(2500){runCatching{
        Link.ask(Link.quick,Request.Builder().url(Link.url("reverse/stop")).post(ByteArray(0).toRequestBody()).build()).close()
    }}}
}

class ReverseShareService:Service(){
    companion object{
        val active=MutableStateFlow(false)
        val status=MutableStateFlow("")
        private const val notificationId=927
        private const val channel="polka-reverse-share"
        private const val grantPrefs="reverse-grant"
        fun cleanup(c:Context){
            val pref=c.getSharedPreferences(grantPrefs,Context.MODE_PRIVATE)
            val uri=pref.getString("uri",null)
            val bits=pref.getInt("flags",0)
            if(uri!=null&&bits!=0)runCatching{c.contentResolver.releasePersistableUriPermission(Uri.parse(uri),bits)}
            pref.edit().clear().commit()
        }
    }
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var granted:Uri?=null
    private var grantFlags=0
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action=="stop"){stopSelf();return START_NOT_STICKY}
        if(active.value)return START_NOT_STICKY
        val selected=intent?.data?:run{stopSelf();return START_NOT_STICKY}
        val writable=intent.getBooleanExtra("write",false)
        val requested=Intent.FLAG_GRANT_READ_URI_PERMISSION or (if(writable)Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        val held=contentResolver.persistedUriPermissions.firstOrNull{it.uri==selected}
        val preexisting=(if(held?.isReadPermission==true)Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or (if(held?.isWritePermission==true)Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        grantFlags=requested and preexisting.inv()
        getSharedPreferences(grantPrefs,MODE_PRIVATE).edit().putString("uri",selected.toString()).putInt("flags",grantFlags).commit()
        try{contentResolver.takePersistableUriPermission(selected,requested);granted=selected}catch(e:Exception){stopSelf();return START_NOT_STICKY}
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(channel,"Обмен папкой",NotificationManager.IMPORTANCE_LOW))
        val stop=PendingIntent.getService(this,0,Intent(this,ReverseShareService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(notificationId,Notification.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Полка · папка доступна ноутбуку")
            .setContentText(if(writable)"Чтение и запись" else "Только чтение").setOngoing(true).addAction(Notification.Action.Builder(null,"Остановить",stop).build()).build(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        active.value=true
        scope.launch{
            try{PhoneTree(this@ReverseShareService,selected,writable).serve{status.value=it}}
            finally{stopReverse();stopSelf()}
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId:Int,fgsType:Int){stopSelf()}
    override fun onDestroy(){
        scope.cancel()
        cleanup(this)
        active.value=false;status.value=""
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
@Composable
fun PhoneSharing(){
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current
    var tree by remember { mutableStateOf<Uri?>(null) }
    var status by remember { mutableStateOf("Ожидание ноутбука…") }
    var configure by remember {mutableStateOf(false)}
    var writable by remember {mutableStateOf(false)}
    var background by remember {mutableStateOf(false)}
    val active by ReverseShareService.active.collectAsState()
    val backgroundStatus by ReverseShareService.status.collectAsState()
    val chooser=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){selected->
        if(selected!=null){
            if(background){
                val service=Intent(context,ReverseShareService::class.java).setData(selected).putExtra("write",writable)
                ContextCompat.startForegroundService(context,service)
            }else{tree=selected;status="Подключение…"}
        }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){allowed->
        if(!allowed)background=false
        chooser.launch(null)
    }
    OutlinedButton(onClick={if(active){context.stopService(Intent(context,ReverseShareService::class.java))}else configure=true},modifier=Modifier.fillMaxWidth()) {
        Text(if(active)"Остановить обмен · $backgroundStatus" else "Папка телефона → ноутбук")
    }
    if(configure)AlertDialog(onDismissRequest={configure=false},title={Text("Доступ к папке телефона")},text={
        Column{
            Text("Только одна выбранная папка, только с сопряжённого ноутбука.")
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text("Разрешить запись");Switch(writable,{writable=it})}
            if(writable)Text("Ноутбук сможет создавать и изменять файлы. Старые версии сохраняются.")
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text("Работать в фоне");Switch(background,{background=it})}
            if(background)Text("До остановки службы или системного лимита; уведомление с кнопкой остановки.")
        }
    },confirmButton={TextButton(onClick={configure=false
        if(background&&ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        else chooser.launch(null)}){Text("Выбрать папку")}},dismissButton={TextButton(onClick={configure=false}){Text("Отмена")}})
    val opened=tree
    if(opened!=null){
        LaunchedEffect(opened){
            lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
                try { PhoneTree(context,opened,writable).serve { status=it } }
                finally { stopReverse() }
            }
        }
        AlertDialog(onDismissRequest={tree=null},title={Text("Телефон → ноутбук")},text={Text("$status\n\nДоступна только выбранная папка, "+(if(writable)"чтение и запись." else "только чтение.")+" Откройте Polka на Fedora. Обмен работает, пока открыт этот экран.")},confirmButton={TextButton(onClick={tree=null}){Text("Остановить")}})
    }
}
