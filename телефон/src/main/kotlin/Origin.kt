package work.maister.polka

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

@Composable
fun OriginDialog(addr:String,name:String,close:()->Unit) {
    var record by remember(addr){mutableStateOf<JSONObject?>(null)}
    var notice by remember(addr){mutableStateOf("Загрузка паспорта…")}
    LaunchedEffect(addr) {
        try {
            val answer=Link.ask(Link.quick, Request.Builder().url(Link.url("provenance","p" to addr)).build())
            record=withContext(Dispatchers.IO){ JSONObject(answer.use{it.body.string()}) }
        } catch(e:CancellationException){throw e}
        catch(e:Refused){notice=if(e.code==404)"Нет актуального паспорта или каталог не подключён" else "Каталог происхождения недоступен"}
        catch(e:Exception){notice="Ноутбук не отвечает"}
    }
    val data=record
    val t=LocalTones.current
    AlertDialog(onDismissRequest=close, title={ Text("Происхождение") },
        text={
            Column(Modifier.heightIn(max=450.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(name,color=t.accent,fontSize=16.sp)
                if(data==null)Text(notice)
                else SelectionContainer {
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                        Text("SHA-256",color=t.accent);Text(data.optString("content_hash").removePrefix("sha256:"),fontSize=13.sp)
                        Text("Модель: "+data.optString("model").takeUnless{it=="null"||it.isBlank()}.orEmpty().ifBlank{"не установлена"})
                        Text("Наблюдение: "+data.optString("observed_at").take(19).replace('T',' '))
                        Text("Связанных компонентов: "+data.optInt("parents_count"))
                        Text("Локальная целостность; авторство не подтверждено провайдером",fontSize=12.sp,color=t.soft)
                        val evidence=data.optJSONArray("evidence")
                        if(evidence!=null && evidence.length()>0){
                            Text("Свидетельства",color=t.accent)
                            for(i in 0 until evidence.length()){
                                val e=evidence.optJSONObject(i)?:continue
                                val kind=when(e.optString("kind")){
                                    "studio_composition"->"Состав Студии"
                                    "git_release_document"->"Документация релиза"
                                    "process_document"->"Документ процесса"
                                    else->"Локальное свидетельство"
                                }
                                val status=when(e.optString("status")){
                                    "matches"->"SHA-256 совпал"
                                    "mismatch"->"SHA-256 не совпал"
                                    "missing"->"SHA-256 не указан"
                                    else->"Заявлено, не подтверждено"
                                }
                                Text("$kind · $status",fontSize=14.sp)
                            }
                        }
                        val parents=data.optJSONArray("parents")
                        if(parents!=null && parents.length()>0){
                            Text("Компоненты (заявлены)",color=t.accent)
                            for(i in 0 until parents.length())Text(parents.optJSONObject(i)?.optString("content_hash").orEmpty().removePrefix("sha256:"),fontSize=12.sp)
                        }
                    }
                }
            }
        },confirmButton={TextButton(close){Text("Закрыть")}})
}
