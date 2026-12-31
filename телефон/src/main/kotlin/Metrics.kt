package work.maister.polka

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.roundToInt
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
private data class MetricCard(val icon:ImageVector,val label:String,val value:String,val detail:String="")
@Composable
private fun MetricTile(card:MetricCard,modifier:Modifier=Modifier){
    val t=LocalTones.current
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(t.card).padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Icon(card.icon,null,Modifier.size(17.dp),t.accent)
            Text(card.label,color=t.soft,fontSize=12.sp,maxLines=2,lineHeight=14.sp)
        }
        Text(card.value,color=t.ink,fontSize=18.sp,fontWeight=FontWeight.Medium,lineHeight=21.sp)
        if(card.detail.isNotBlank())Text(card.detail,color=t.soft,fontSize=10.sp,lineHeight=12.sp)
    }
}
@Composable
private fun MetricCards(data:JSONObject,phone:Boolean){
    val s=data.optJSONObject("system")?:return
    val t=LocalTones.current
    val h=data.optLong("cache_hits");val m=data.optLong("cache_misses")
    val cacheRate=if(h+m==0L)"Нет проб" else "${h*100/(h+m)}%"
    val cacheDetail=if(h+m==0L)"" else "$h из ${h+m} попаданий"
    val cards=buildList{
        add(MetricCard(Icons.cpu,"CPU",s.pct(if(phone)"cpu_core_pct" else "cpu_pct"),if(phone)"Процесс · ядро = 100%" else "Система · ${freq(s)}"))
        if(!phone)add(MetricCard(Icons.temperature,"Температура","${temp(s,"temperature_avg_c")} / ${temp(s,"temperature_max_c")}","Средняя / макс."))
        add(MetricCard(Icons.memory,"RAM",used(s),"Занято · из ${s.bytes("ram_total")}"))
        if(!phone)add(MetricCard(Icons.swap,"Swap",s.bytes("swap_used"),"Занято"))
        add(MetricCard(Icons.disk,"Диск",s.bytes("disk_available"),"Свободно · из ${s.bytes("disk_total")}"))
        add(MetricCard(Icons.cpu,"Полка",s.bytes(if(phone)"process_pss" else "process_rss"),if(phone)"Память · PSS" else "Память · RSS"))
        add(MetricCard(Icons.down,"Приём",s.rate("rx_bps"),if(phone)"Полка" else "Интерфейсы"))
        add(MetricCard(Icons.up,"Отправка",s.rate("tx_bps"),if(phone)"Полка" else "Интерфейсы"))
        if(phone)add(MetricCard(Icons.cache,"Кэш миниатюр",s.bytes("preview_cache_bytes")))
        add(MetricCard(Icons.cache,if(phone)"Предзагрузка" else "Кэш миниатюр",cacheRate,cacheDetail))
    }
    cards.chunked(2).forEach{row->
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            row.forEach{MetricTile(it,Modifier.weight(1f))}
            if(row.size==1)Spacer(Modifier.weight(1f))
        }
    }
    val latency=data.optJSONObject("latency")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(t.card).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Icon(Icons.clock,null,Modifier.size(19.dp),t.accent)
            Text("Задержки · мс",fontSize=15.sp,fontWeight=FontWeight.Medium)
            Spacer(Modifier.weight(1f));Text(if(phone)"Клиент" else "Сервер",fontSize=11.sp,color=t.soft)
        }
        Row(Modifier.fillMaxWidth()){
            Text("Операция",Modifier.weight(1.3f),fontSize=10.sp,color=t.soft)
            for(v in listOf("p50","p95","p99"))Text(v,Modifier.weight(1f),fontSize=10.sp,color=t.soft)
        }
        if(latency==null || latency.length()==0){Text("Нет измерений",fontSize=12.sp,color=t.soft)}
        else latency.keys().asSequence().sorted().forEach{key->
            val row=latency.optJSONObject(key)?:return@forEach
            val label=when(key){"roots"->"Обзор";"list"->"Папка";"find"->"Поиск";"thumb"->"Миниатюра";else->key}
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1.3f)){Text(label,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis);Text("n=${row.optInt("n")}",fontSize=9.sp,color=t.soft)}
                for(k in listOf("p50_us","p95_us","p99_us"))Text(String.format(Locale.getDefault(),"%.1f",row.optLong(k)/1000.0),Modifier.weight(1f),fontSize=12.sp,maxLines=1)
            }
        }
    }
}
private fun temp(s:JSONObject?,key:String)=s?.valOrNull(key)?.let{"${it.roundToInt()}°"}?:"—"
private fun freq(s:JSONObject?)=s?.valOrNull("cpu_max_current_mhz")?.let{String.format(Locale.getDefault(),"%.1f ГГц",it/1000)}?:"—"
private fun cpu(s:JSONObject?)=s?.valOrNull("cpu_pct")?.let{"${it.roundToInt()}%"}?:"—"
private fun used(s:JSONObject?):String {
    val total=s?.valOrNull("ram_total")?:return "—"
    val free=s.valOrNull("ram_available")?:return "—"
    return size((total-free).coerceAtLeast(0.0).toLong())
}
private fun swap(s:JSONObject?)=s?.bytes("swap_used")?:"—"

/** Shared on-demand snapshot, sampled only while the app is visible and enabled. */
@Composable
fun rememberHostMetrics(active:Boolean):State<JSONObject?>{
    val owner=LocalLifecycleOwner.current
    val state=remember{mutableStateOf<JSONObject?>(null)}
    LaunchedEffect(active,owner){
        if(!active){state.value=null;return@LaunchedEffect}
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            try{
                while(isActive){
                    val host=withTimeoutOrNull(2000){
                        try{Link.quick.newCall(Request(Link.url("metrics"))).executeAsync().use{r->if(r.isSuccessful)JSONObject(withContext(Dispatchers.IO){r.body.string()})else null}}
                        catch(e:CancellationException){throw e}catch(_:Exception){null}
                    }
                    state.value=host
                    delay(if(host==null)8000 else 3000)
                }
            }finally{state.value=null}
        }
    }
    return state
}

/** Same six categories as the host's Vitals panel. No sensor names or paths. */
@Composable
fun HostVitals(host:State<JSONObject?>,enabled:Boolean,modifier:Modifier=Modifier,open:()->Unit){
    val t=LocalTones.current
    val v=host.value?.optJSONObject("system")
    Column(modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick=open).padding(horizontal=5.dp,vertical=4.dp)
        .semantics{contentDescription="Показатели железа ноутбука"},horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(1.dp)){
        if(enabled){
            Text("T ${temp(v,"temperature_avg_c")} / ${temp(v,"temperature_max_c")}",color=t.accent,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text("CPU ${cpu(v)} · ${freq(v)}",color=t.soft,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text("RAM ${used(v)} · SW ${swap(v)}",color=t.soft,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
        }else Text("Показатели скрыты",color=t.soft,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
fun MetricsChip(host:State<JSONObject?>,enabled:Boolean,modifier:Modifier=Modifier,open:()->Unit){
    val t=LocalTones.current
    val s=host.value?.optJSONObject("system")
    Row(modifier.clip(RoundedCornerShape(18.dp)).clickable(onClick=open).height(48.dp).padding(horizontal=6.dp)
        .semantics{contentDescription="Показатели системы"},verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
        Icon(Icons.metrics,null,Modifier.size(21.dp),t.accent)
        if(enabled){
            Spacer(Modifier.width(6.dp))
            Column{
                Text("CPU ${cpu(s)}",color=t.ink,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text("RAM ${used(s)}",color=t.soft,fontSize=10.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun MetricsDialog(host:State<JSONObject?>,enabled:Boolean,floating:Boolean,change:(Boolean)->Unit,changeFloating:(Boolean)->Unit,close:()->Unit){
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val t=LocalTones.current
    var phone by remember{mutableStateOf<JSONObject?>(null)}
    var phoneTab by remember{mutableStateOf(false)}
    var settings by remember{mutableStateOf(false)}
    val remote=host.value
    LaunchedEffect(phoneTab,owner){
        if(phoneTab)owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            val sampler=PhoneSampler(context)
            while(isActive){phone=withContext(Dispatchers.IO){sampler.sample()};delay(3000)}
        }
    }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Column(Modifier.fillMaxWidth(.94f).fillMaxHeight(.90f).clip(RoundedCornerShape(26.dp)).background(t.ground)
            .padding(horizontal=16.dp,vertical=14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text("Показатели",Modifier.weight(1f),fontSize=23.sp,fontWeight=FontWeight.Medium)
                Press(Icons.settings,"Настройки показателей",if(settings)t.accent else t.soft){settings=!settings}
                Press(Icons.close,"Закрыть",t.soft,close)
            }
            AnimatedVisibility(settings,enter=fadeIn(),exit=fadeOut()){
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(t.card).padding(10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Text("Живые показатели",Modifier.weight(1f),fontSize=13.sp);Switch(checked=enabled,onCheckedChange=change)
                    }
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Column(Modifier.weight(1f)){Text("Нижние показатели",fontSize=13.sp);Text("Когда верхний блок вне экрана",fontSize=10.sp,color=t.soft)}
                        Switch(checked=floating,onCheckedChange=changeFloating)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(t.raised).padding(4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                listOf(false,true).forEach{tab->
                    val selected=phoneTab==tab
                    Row(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(if(selected)t.card else t.raised)
                        .clickable{phoneTab=tab}.padding(vertical=11.dp),horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically){
                        Icon(if(tab)Icons.phone else Icons.laptop,null,Modifier.size(18.dp),if(selected)t.accent else t.soft)
                        Spacer(Modifier.width(7.dp));Text(if(tab)"Телефон" else "Ноутбук",fontSize=14.sp,color=if(selected)t.ink else t.soft)
                    }
                }
            }
            key(phoneTab){
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    val data=if(phoneTab)phone else remote
                    if(data==null)Text(if(phoneTab)"Сбор первого замера…" else "Ноутбук: показатели недоступны",color=t.soft,fontSize=13.sp)
                    else MetricCards(data,phoneTab)
                    Text(if(phoneTab)"CPU и сеть относятся к приложению. PSS — пропорциональная память процесса." else "Температура: доступные датчики. Частота: максимум текущих частот. Сеть: без loopback.",fontSize=11.sp,color=t.soft,lineHeight=14.sp)
                }
            }
        }
    }
}
