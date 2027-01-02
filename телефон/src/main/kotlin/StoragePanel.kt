package work.maister.polka

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.json.JSONObject

private val labels = mapOf(
    "identity" to "ID", "version" to "Версия", "size" to "Размер", "mtime" to "Изменён",
    "mode" to "Права", "links" to "Ссылок", "allocated" to "Занято на диске",
    "atime" to "Последнее чтение (atime)", "encoding" to "Кодировка",
    "pixels" to "Разрешение", "media" to "Дорожки", "xattrs" to "Атрибуты",
    "mime" to "MIME по имени", "sha256" to "SHA-256"
)
private fun report(row: JSONObject) = row.keys().asSequence().joinToString("\n") { key ->
    val value = when(key) {
        "mtime" -> moment(row.getLong(key))
        "atime" -> moment(row.getLong(key)*1000)
        "size","allocated" -> size(row.getLong(key))
        "media" -> row.optJSONObject(key)?.toString(2) ?: "нет данных"
        else -> row.get(key).toString()
    }
    "${labels[key] ?: key}   $value"
}

@Composable
fun StoragePanel(b: Browser, initial: String) {
    val lib = remember(Link.laptopId) { b.library }
    val selected = remember { b.chosen.toMap() }
    val single = selected.entries.singleOrNull()
    val root = b.here?.addr.orEmpty()
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(initial) }
    var q by remember { mutableStateOf(b.query.orEmpty()) }
    var tag by remember { mutableStateOf("Избранное") }
    var message by remember { mutableStateOf("") }
    val choose = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri!=null) runCatching { b.phoneRoot(uri,true) }.onFailure { message=it.message.orEmpty() }
    }
    var revision by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf<Job?>(null) }
    val busy = running?.isActive == true
    val tabs = linkedMapOf("find" to "Поиск","marks" to "Полки","offline" to "Офлайн",
        "history" to "История","audit" to "Место","queue" to "Передачи")
    if (single != null) tabs["info"] = "Свойства"
    fun execute(block: suspend () -> String) {
        if (running?.isActive == true) return
        message = "Выполняется…"
        running = scope.launch {
            try { message = block() }
            catch (e: CancellationException) { message = "Остановлено"; throw e }
            catch (e: Exception) { message = e.message ?: "Не получилось" }
            finally { revision++; running = null }
        }
    }
    fun search(where: String, query: String) {
        val normalized = try { parseSearch(query) } catch (_: java.time.DateTimeException) {
            message="Проверьте дату"; return
        }
        b.chosen.clear()
        b.panel = null
        b.thorough(where,normalized.ifBlank { "*" })
    }
    fun close() { b.panel = null }
    Dialog(onDismissRequest = { close() }) {
        Surface(shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).padding(16.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(tabs[page].orEmpty(),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick={ close() }) { Text("Закрыть") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    tabs.forEach { (key,label) ->
                        FilterChip(page==key,{ page=key; message="" },{ Text(label) },enabled=!busy)
                    }
                }
                HorizontalDivider()
                key(page) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top=10.dp),
                        verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        val rows = remember(page,revision) { lib.rows(page) }
                        when(page) {
                            "find" -> {
                                Text(root.ifBlank { "Все открытые папки ноутбука" })
                                OutlinedTextField(q,{ q=it },label={ Text("Имя, путь или фильтры") },singleLine=true)
                                Text("Например, abyss ext:png min:50000 или type:text text:замысел. Размер в байтах. Содержимое — UTF-8 до 8 МиБ.")
                                Row {
                                    Button(onClick={ search(root,q) }) { Text("Полный поиск") }
                                    TextButton(onClick={ lib.saveQuery(root,q); revision++ },enabled=q.isNotBlank()) { Text("Сохранить") }
                                }
                                Text("Даты · after:2026-12-01 before:2027-01-01")
                                if (root.isEmpty()) {
                                    Text("Поиск на телефоне идёт локально. Выбранные здесь папки доступны Полке до удаления из списка.")
                                    OutlinedButton(onClick={ choose.launch(null) }) { Text("Добавить папку телефона") }
                                    b.phoneRoots.forEach { raw ->
                                        val uri = android.net.Uri.parse(raw)
                                        TextButton(onClick={ b.phoneRoot(uri,false) }) {
                                            Text("Убрать · "+android.provider.DocumentsContract.getTreeDocumentId(uri))
                                        }
                                    }
                                }
                                Text("Сохранённые запросы")
                                val queries = remember(revision) { lib.rows("queries") }
                                queries.forEach { row ->
                                    Row {
                                        TextButton(onClick={ search(row.getString("root"),row.getString("q")) },modifier=Modifier.weight(1f)) {
                                            Text(row.getString("q")+" · "+row.getString("root").ifBlank { "везде" })
                                        }
                                        TextButton(onClick={ lib.remove("queries",row); revision++ }) { Text("Убрать") }
                                    }
                                }
                            }
                            "info" -> if (single != null) {
                                Text(single.key)
                                Button(onClick={ execute { report(details(single.key)) } },enabled=!busy) { Text("Метаданные и права") }
                                if (!single.value.isFolder) {
                                    OutlinedButton(onClick={ execute { report(details(single.key,true)) } },enabled=!busy) { Text("Вычислить SHA-256") }
                                    OutlinedButton(onClick={ execute { lib.pin(single.key,single.value); "Копия проверена и сохранена" } },enabled=!busy) { Text("Сохранить офлайн") }
                                }
                            }
                            "marks" -> {
                                if (selected.isNotEmpty()) {
                                    OutlinedTextField(tag,{ tag=it },label={Text("Название полки")},singleLine=true)
                                    Button(onClick={ lib.mark(tag.trim(),selected); revision++ },enabled=tag.isNotBlank()) {
                                        Text("Добавить выбранное · ${selected.size}")
                                    }
                                } else if (rows.isEmpty()) Text("Выберите файл долгим нажатием, чтобы добавить его на полку.")
                                rows.groupBy { it.getString("tag") }.forEach { (name,items) ->
                                    Text(name,style=MaterialTheme.typography.titleMedium)
                                    items.forEach { row ->
                                        val p = row.getString("path")
                                        Text(p)
                                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                                            TextButton(onClick={ b.chosen.clear(); b.closeSearch(); b.jump(p.substringBeforeLast('/')); close() }) { Text("В папку") }
                                            if (row.optString("identity").isNotEmpty())
                                                TextButton(onClick={ search("","id:"+row.getString("identity")) }) { Text("Найти по ID") }
                                            TextButton(onClick={ lib.remove("marks",row); revision++ }) { Text("Убрать") }
                                        }
                                    }
                                }
                            }
                            "offline" -> {
                                Text("На телефоне · "+size(rows.sumOf { it.getLong("size") }))
                                if (rows.isEmpty()) Text("Выберите файл → Свойства → Сохранить офлайн.")
                                rows.forEach { row ->
                                    Text(row.getString("path"))
                                    Text(moment(row.getLong("time"))+" · "+size(row.getLong("size")))
                                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                                        TextButton(onClick={ execute { lib.open(row); "" } }) { Text("Открыть") }
                                        TextButton(onClick={ execute { lib.verifyCopy(row); "Копия цела" } }) { Text("Проверить") }
                                        TextButton(onClick={ execute {
                                            lib.verifyCopy(row)
                                            if (details(row.getString("path"),true).getString("sha256")==row.getString("sha256"))
                                                "Совпадает с оригиналом" else "Версии различаются"
                                        } }) { Text("Сверить") }
                                        TextButton(onClick={ execute { lib.restoreCopy(row) } }) { Text("Вернуть на ноутбук отдельной копией") }
                                        var confirm by remember(row) { mutableStateOf(false) }
                                        TextButton(onClick={ confirm=true },enabled=!busy) { Text("Убрать") }
                                        if (confirm) AlertDialog(onDismissRequest={ confirm=false },
                                            title={ Text("Удалить эту копию с телефона?") },
                                            text={ Text(row.getString("path")+" · "+moment(row.getLong("time"))) },
                                            confirmButton={ TextButton(onClick={ confirm=false; lib.remove("offline",row); revision++ }) { Text("Удалить") } },
                                            dismissButton={ TextButton(onClick={ confirm=false }) { Text("Оставить") } })
                                    }
                                }
                            }
                            "history" -> {
                                if (rows.isEmpty()) Text("Здесь появятся операции этого телефона.")
                                rows.forEach { row ->
                                    val op = row.getString("op")
                                    val label = mapOf("rename" to "Имя","copy" to "Копия","move" to "Перенос","trash" to "Корзина")[op]
                                    Text("$label · "+moment(row.getLong("time")))
                                    Text(row.getString("src") + if (op!="trash") " → "+row.getString("result") else "")
                                    if (row.optBoolean("undone")) Text("Отменено · "+row.optString("actual"))
                                    else TextButton(onClick={ execute { lib.undo(row); "Готово" } },enabled=!busy) { Text("Вернуть") }
                                    HorizontalDivider()
                                }
                            }
                            "audit" -> {
                                Text(root.ifBlank { "Все открытые папки ноутбука" })
                                Text("Проверка читает файлы одинакового размера. Подсчёт учитывает жёсткие ссылки. Ничего не удаляется.")
                                Button(onClick={ execute {
                                    val examples = StringBuilder()
                                    var summary = ""
                                    scanFolder(root,"*",true).collect { row ->
                                        when {
                                            row.optBoolean("end") -> {
                                                val categories = row.getJSONObject("types")
                                                val breakdown = categories.keys().asSequence().joinToString("\n") { "$it · "+size(categories.getLong(it)) }
                                                summary = "Всего · "+size(row.getLong("bytes"))+"\n"+breakdown+
                                                    "\nГрупп дублей · "+row.getLong("groups")+"\nПовторяющихся байт · "+size(row.getLong("extra"))+
                                                    "\nБез найденной пары · "+row.getLong("unique")+"\nПропущено · "+row.getLong("skipped")
                                                val unique = row.optJSONArray("examples")
                                                if (unique!=null && unique.length()>0) {
                                                    summary+="\n\nПримеры без найденной пары"
                                                    for (i in 0 until unique.length()) summary+="\n"+unique.getString(i)
                                                }
                                            }
                                            row.has("copies") -> if (examples.length < 12000) {
                                                val paths = row.getJSONArray("copies")
                                                examples.append("\n\n"+size(row.getLong("size"))+" × "+row.optInt("copies_total",paths.length()))
                                                for (i in 0 until minOf(10,paths.length())) examples.append("\n"+paths.getString(i))
                                            }
                                            else -> message = if (row.has("checked")) "Проверено хешей · "+row.getLong("checked") else "Просмотрено · "+row.getLong("visited")
                                        }
                                    }
                                    summary+examples.toString()
                                } }, enabled=!busy) { Text("Найти дубли") }
                                TextButton(onClick={ search(root,"after:"+(System.currentTimeMillis()-604800000L)) }) { Text("Изменены за неделю") }
                                TextButton(onClick={ search(root,"unused:"+(System.currentTimeMillis()/1000-90L*86400)) }) { Text("Доступ старше 90 дней по atime") }
                                TextButton(onClick={ search(root,"min:1000000000") }) { Text("От 1 ГБ") }
                            }
                            "queue" -> {
                                val batches by Transfers.list.collectAsStateWithLifecycle()
                                if (batches.isEmpty()) Text("Нет активных передач")
                                batches.forEach { x ->
                                    Text(x.title+" · "+size(x.done)+" / "+size(x.total))
                                    Text(x.error ?: if (x.finished) "Готово" else if (x.paused) "Пауза"
                                        else size(x.speed)+"/с"+if (x.speed>0 && x.total>x.done) " · ≈ ${(x.total-x.done)/x.speed} с" else "")
                                    if (!x.finished && x.way!=Way.Within) {
                                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                                            TextButton(onClick={ Transfers.pause(x.id) }) { Text(if (x.paused) "Продолжить" else "Пауза") }
                                            TextButton(onClick={ Transfers.priority(x.id) }) { Text(if (x.priority) "Обычный" else "Вперёд") }
                                            TextButton(onClick={ Transfers.limit(x.id) }) { Text(if (x.limit==0L) "Без лимита" else size(x.limit)+"/с") }
                                            TextButton(onClick={ Transfers.cancel(x.id) }) { Text("Отмена") }
                                        }
                                    }
                                    HorizontalDivider()
                                }
                            }
                        }
                        if (message.isNotEmpty()) SelectionContainer { Text(message) }
                    }
                }
                if (busy && page=="audit") TextButton(onClick={ running?.cancel() }) { Text("Остановить обход") }
            }
        }
    }
}
