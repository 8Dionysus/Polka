package work.maister.polka

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.imageLoader
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.coroutines.executeAsync
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil

/** Wire contract shared with abyss-metrics. Last 256 successful operations per fixed name. */
object AppMetrics {
    private data class Series(val values:ArrayDeque<Long> = ArrayDeque(),var total:Long=0)
    private val records=mutableMapOf<String,Series>()
    private var hits=0L
    private var misses=0L
    @Synchronized fun observe(op:String,started:Long){
        if(op != "roots" && op != "list" && op != "find")return
        val s=records.getOrPut(op){Series()}
        if(s.values.size==256)s.values.removeFirst()
        s.values.addLast(((SystemClock.elapsedRealtimeNanos()-started)/1000).coerceAtLeast(0));s.total++
    }
    @Synchronized fun cache(hit:Boolean){if(hit)hits++ else misses++}
    @Synchronized fun summary():JSONObject{
        val latency=JSONObject()
        for((op,s) in records){
            val a=s.values.sorted()
            fun p(n:Int)=a[ceil(a.size*n/100.0).toInt()-1]
            if(a.isNotEmpty())latency.put(op,JSONObject().put("n",a.size).put("total",s.total).put("p50_us",p(50)).put("p95_us",p(95)).put("p99_us",p(99)))
        }
        return JSONObject().put("schema",1).put("scope","android-app").put("latency",latency).put("cache_hits",hits).put("cache_misses",misses)
    }
}
private class PhoneSampler(private val c:Context){
    private var at:Long?=null
    private var cpu:Long=0
    private var rx:Long=-1
    private var tx:Long=-1
    fun sample():JSONObject{
        val now=SystemClock.elapsedRealtime();val elapsed=at?.let{now-it}?.takeIf{it in 250..15000}
        val nextCpu=Process.getElapsedCpuTime()
        val nextRx=TrafficStats.getUidRxBytes(Process.myUid());val nextTx=TrafficStats.getUidTxBytes(Process.myUid())
        fun rate(n:Long,old:Long)=elapsed?.takeIf{old>=0 && n>=old}?.let{(n-old)*1000/it}
        val mi=ActivityManager.MemoryInfo();c.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val disk=StatFs(c.filesDir.path);val cache=c.imageLoader.diskCache
        val sys=JSONObject()
            .put("cpu_core_pct",elapsed?.let{100.0*(nextCpu-cpu).coerceAtLeast(0)/it}?:JSONObject.NULL)
            .put("ram_total",mi.totalMem).put("ram_available",mi.availMem)
            .put("process_pss",Debug.getPss()*1024)
            .put("disk_total",disk.totalBytes).put("disk_available",disk.availableBytes)
            .put("rx_bps",rate(nextRx,rx)?:JSONObject.NULL).put("tx_bps",rate(nextTx,tx)?:JSONObject.NULL)
            .put("preview_cache_bytes",cache?.size?:0)
        at=now;cpu=nextCpu;rx=nextRx;tx=nextTx
        return AppMetrics.summary().put("system",sys)
    }
}
private fun JSONObject.valOrNull(key:String):Double?=if(has(key)&&!isNull(key))optDouble(key).takeIf{it.isFinite()}else null
private fun JSONObject.bytes(key:String)=valOrNull(key)?.let{size(it.toLong())}?:"—"
private fun JSONObject.pct(key:String)=valOrNull(key)?.let{String.format(Locale.getDefault(),"%.1f%%",it)}?:"—"
private fun JSONObject.rate(key:String)=valOrNull(key)?.let{size(it.toLong())+"/с"}?:"—"
private fun timings(obj:JSONObject):List<String>{
    val latency=obj.optJSONObject("latency")?:return emptyList()
    return latency.keys().asSequence().sorted().mapNotNull{key->
        val row=latency.optJSONObject(key)?:return@mapNotNull null
        val label=when(key){"roots"->"Обзор";"list"->"Папка";"find"->"Поиск";"thumb"->"Миниатюра";else->key}
        fun fmt(k:String)=String.format(Locale.getDefault(),"%.1f",row.optLong(k)/1000.0)
        "$label: ${fmt("p50_us")} / ${fmt("p95_us")} / ${fmt("p99_us")} мс · n=${row.optInt("n")}"
    }.toList()
}
@Composable
private fun Section(title:String,data:JSONObject,phone:Boolean){
    val s=data.optJSONObject("system")?:return
    val t=LocalTones.current
    Text(title,style=MaterialTheme.typography.titleMedium,color=t.accent)
    Text("CPU "+s.pct(if(phone)"cpu_core_pct" else "cpu_pct")+(if(phone)" · процесса (1 ядро = 100%)" else " · системы"),fontSize=13.sp)
    Text("RAM свободно ${s.bytes("ram_available")} / ${s.bytes("ram_total")}",fontSize=13.sp)
    Text("Память Полки ${s.bytes(if(phone)"process_pss" else "process_rss")} · "+if(phone)"PSS" else "RSS",fontSize=13.sp)
    Text("Диск свободно ${s.bytes("disk_available")} / ${s.bytes("disk_total")}",fontSize=13.sp)
    Text("Сеть ↓ ${s.rate("rx_bps")}  ↑ ${s.rate("tx_bps")}",fontSize=13.sp)
    if(phone)Text("Кэш миниатюр ${s.bytes("preview_cache_bytes")}",fontSize=13.sp)
    val h=data.optLong("cache_hits");val m=data.optLong("cache_misses")
    Text((if(phone) "Предзагрузка: " else "Кэш миниатюр: ")+if(h+m==0L)"нет проб" else "$h / ${h+m} попаданий · ${h*100/(h+m)}%",fontSize=13.sp)
    val lines=timings(data)
    Text("p50 / p95 / p99"+if(phone)" · клиент" else " · сервер",color=t.soft,fontSize=12.sp)
    if(lines.isEmpty())Text("Нет измерений",color=t.soft,fontSize=12.sp)
    lines.forEach{Text(it,fontSize=12.sp)}
}
@Composable
fun MetricsButton(){
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    var visible by remember{mutableStateOf(false)}
    TextButton(onClick={visible=true},modifier=Modifier.fillMaxWidth()){Text("Показатели системы")}
    if(visible){
        var phone by remember{mutableStateOf<JSONObject?>(null)}
        var host by remember{mutableStateOf<JSONObject?>(null)}
        LaunchedEffect(Unit){
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
                val sampler=PhoneSampler(context)
                while(isActive){
                    phone=withContext(Dispatchers.IO){sampler.sample()}
                    host=withTimeoutOrNull(2000){
                        try { Link.quick.newCall(Request(Link.url("metrics"))).executeAsync().use {r->if(r.isSuccessful)JSONObject(withContext(Dispatchers.IO){r.body.string()})else null} }
                        catch(e:CancellationException){throw e}catch(_:Exception){null}
                    }
                    delay(2000)
                }
            }
        }
        AlertDialog(onDismissRequest={visible=false},title={Text("Показатели")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(5.dp)){
                phone?.let{Section("Телефон",it,true)}?:Text("Сбор первого замера…")
                HorizontalDivider(Modifier.padding(vertical=8.dp))
                host?.let{Section("Ноутбук",it,false)}?:Text("Ноутбук: показатели недоступны")
                Text("Сеть: телефон — трафик Полки; ноутбук — счётчики интерфейсов без loopback. Клиент — время чтения ответа, сервер — обработка. Последние 256 операций, только текущий запуск.",fontSize=11.sp,color=LocalTones.current.soft)
            }
        },confirmButton={TextButton(onClick={visible=false}){Text("Закрыть")}})
    }
}
