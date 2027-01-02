package work.maister.polka

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Папка на экране. Живёт, пока открыта выше или ниже по пути, и помнит, где вы остановились. */
class Shelf(val addr: String, val name: String) {
    var entries by mutableStateOf<List<Entry>?>(null)
    var cachedAt by mutableStateOf(0L)
    var free by mutableStateOf(0L)
    var error by mutableStateOf<String?>(null)
    /** Что появилось, пока папка была на экране: такие строки на миг подсвечиваются. */
    val fresh = mutableStateMapOf<String, Unit>()
    val scroll = LazyGridState()
    /** Высота, на которой палец открыл папку: оттуда она и раскрывается. */
    var origin = .5f
}

class Note(val text: String, val action: String? = null, val act: (() -> Unit)? = null)

class Browser(app: Application) : AndroidViewModel(app) {
    var viewing by mutableStateOf<Viewing?>(null)
    var reading by mutableStateOf<Item?>(null)
    private val prefs = app.getSharedPreferences("view", Context.MODE_PRIVATE)
    var homeTime by mutableStateOf(0L); private set
    var host by mutableStateOf("Ноутбук"); private set
    val path = mutableStateListOf<Shelf>()
    val here get() = path.lastOrNull()
    var home by mutableStateOf<List<Place>>(emptyList()); private set
    /** Поиск с главного экрана идёт по всему ноутбуку. */
    val everywhere = Shelf("", "Весь ноутбук")
    private var hiddenThere by mutableStateOf(false)
    private var hiddenHere by mutableStateOf(if (prefs.contains("hidden")) prefs.getBoolean("hidden", false) else null)
    /** Пока на телефоне не решили иначе, скрытое показано так же, как в «Файлах» на ноутбуке. */
    val hidden get() = hiddenHere ?: hiddenThere
    fun toggleHidden() { hiddenHere = !hidden; prefs.edit { putBoolean("hidden", hiddenHere!!) } }
    var sort by mutableStateOf(Sort.entries[prefs.getInt("sort", 0)]); private set
    val chosen = mutableStateMapOf<String, Entry>()
    var note by mutableStateOf<Note?>(null)
    /** Файлы, которые ждут, в какую папку их положить: с телефона (uri) или на ноутбуке (адреса). */
    var incoming by mutableStateOf<List<Uri>>(emptyList())
    var carrying by mutableStateOf<Map<String, Entry>>(emptyMap())
    var query by mutableStateOf<String?>(null); private set
    var hits by mutableStateOf<List<Entry>?>(null); private set
    private var searchJob: Job? = null
    private var pages: SearchPages? = null
    private var readingPage: Job? = null
    var pageCount by mutableStateOf(0); private set
    var pageNumber by mutableStateOf(0); private set
    private fun discardPages() {
        val old = pages
        val pending = searchJob
        pending?.cancel()
        readingPage?.cancel()
        pages = null; pageNumber = 0; pageCount = 0
        if (old != null) viewModelScope.launch(Dispatchers.IO) {
            pending?.join()
            old.clear()
        }
    }
    fun turnPage(n: Int) {
        val current=pages ?: return
        if (n !in 0 until pageCount) return
        readingPage?.cancel()
        readingPage=viewModelScope.launch {
            try {
                val next=current.read(n)
                hits=next; pageNumber=n
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { tell("Страница недоступна. Повторите поиск") }
        }
    }
    internal val library get() = Library(getApplication<Application>())
    var panel by mutableStateOf<String?>(null)
    var status by mutableStateOf("")
    private var owner = Link.laptopId
    var phoneRoots by mutableStateOf(prefs.getStringSet("phoneRoots",emptySet()).orEmpty().toSet())
        private set
    var phoneHits by mutableStateOf<List<PhoneHit>>(emptyList())
        private set
    var phoneStatus by mutableStateOf("")
        private set
    private var phoneJob: Job? = null
    fun phoneRoot(uri: Uri, add: Boolean) {
        val resolver = getApplication<Application>().contentResolver
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (add) {
            require(uri.authority!=AUTHORITY) { "Выберите локальную папку телефона" }
            resolver.takePersistableUriPermission(uri,flags)
            phoneRoots = phoneRoots + uri.toString()
        } else {
            phoneRoots = phoneRoots - uri.toString()
            runCatching { resolver.releasePersistableUriPermission(uri,flags) }
            resetPhone()
        }
        prefs.edit { putStringSet("phoneRoots",phoneRoots) }
    }
    private fun resetPhone() {
        phoneJob?.cancel(); phoneHits=emptyList(); phoneStatus=""
    }
    private var semanticJob: Job? = null
    var semantic by mutableStateOf<SemanticListing?>(null); private set
    var semanticLoading by mutableStateOf(false); private set
    private fun clearSemantic() { semanticJob?.cancel(); semantic = null; semanticLoading = false }

    private val ahead = object : LinkedHashMap<String, Listing>(64, .75f, true) { override fun removeEldestEntry(e: Map.Entry<String, Listing>) = size > 200 }

    fun tell(text: String, action: String? = null, act: (() -> Unit)? = null) { note = Note(text, action, act) }
    private fun attempt(f: suspend () -> Unit) = viewModelScope.launch {
        try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { tell(human(e)) }
    }
    private fun human(e: Throwable) = if (e is Refused) e.message!! else "Ноутбук не отвечает"

    suspend fun begin() {
        if (owner != Link.laptopId) {
            owner = Link.laptopId
            ahead.clear(); home = emptyList(); chosen.clear(); carrying = emptyMap()
            closeSearch(); path.clear(); panel = null
        }
        if (home.isEmpty()) Link.Memory.roots()?.let { accept(it); homeTime=Link.Memory.time("//") }
        while (true) try { val r = Link.roots(); accept(r); homeTime=0L; withContext(Dispatchers.IO) { Link.Memory.roots(r) }; delay(30000) }
        catch (e: CancellationException) { throw e } catch (e: Exception) { homeTime=Link.Memory.time("//"); delay(5000) }
    }
    private fun accept(r: Roots) {
        host = r.host; hiddenThere = r.hidden
        home = r.places.ifEmpty { r.roots.map { Place(it.name, it.id) } }
    }

    fun open(addr: String, name: String, origin: Float = .5f) {
        if (here?.addr == addr) return
        path += Shelf(addr, name).also { s -> s.origin = origin; (ahead[addr] ?: Link.Memory.load(addr))?.let { show(s, it); s.cachedAt = Link.Memory.time(addr) } }
        closeSearch()
    }
    /** Открыть место целиком, со всеми папками над ним: например, найденное поиском. */
    fun jump(addr: String) {
        val from = home.filter { addr == it.addr || addr.startsWith(it.addr + "/") }.maxByOrNull { it.addr.length } ?: return
        path.clear(); open(from.addr, from.name)
        var at = from.addr
        addr.removePrefix(from.addr).split('/').filter { it.isNotEmpty() }.forEach { at += "/$it"; open(at, it) }
    }
    val canUp get() = path.isNotEmpty()
    fun up() { if (canUp) path.removeAt(path.lastIndex) }
    fun upTo(s: Shelf) { while (path.last() !== s) path.removeAt(path.lastIndex) }

    private fun show(s: Shelf, l: Listing) {
        val old = s.entries
        s.entries = l.entries.arranged(sort); s.free = l.free; s.error = null
        if (old != null) {
            val had = old.mapTo(HashSet()) { it.name }
            l.entries.filter { it.name !in had }.takeIf { it.size <= 12 }?.forEach { e ->
                s.fresh[e.name] = Unit
                viewModelScope.launch { delay(2200); s.fresh.remove(e.name) }
            }
            val now = l.entries.mapTo(HashSet()) { s.addr + "/" + it.name }
            chosen.keys.filter { it.startsWith(s.addr + "/") && it !in now }.forEach(chosen::remove)
        }
    }

    /** Пока папка на экране, ноутбук сам говорит об изменениях; опросов по таймеру нет. */
    suspend fun live(s: Shelf) {
        var pause = 300L
        while (true) try {
            Link.watch(s.addr).collectLatest {
                val l = Link.list(s.addr)
                show(s, l); s.cachedAt = 0; pause = 300
                withContext(Dispatchers.IO) { Link.Memory.save(s.addr, l) }
                ahead[s.addr] = l
                // Соседние папки подгружаем заранее: вход в них тогда без ожидания.
                if (!Link.metered && !Link.viaVpn.value)
                    l.entries.asSequence().filter { it.isFolder && "${s.addr}/${it.name}" !in ahead }.take(16).toList().forEach { peek("${s.addr}/${it.name}") }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            s.cachedAt = Link.Memory.time(s.addr)
            if (e is Refused) { s.error = e.message; s.entries = null; if (e.code == 404 && canUp && here === s) { up(); tell("Этой папки больше нет"); return } }
            else if (s.entries == null && !Link.online.value) s.error = "Ноутбук не отвечает"
            delay(pause); pause = (pause * 2).coerceAtMost(5000)
        }
    }
    /** Палец только коснулся папки, а список уже едет. */
    fun peek(addr: String) { if (addr !in ahead) viewModelScope.launch { runCatching { ahead[addr] = Link.list(addr) } } }

    fun arrange(s: Sort) { sort = s; prefs.edit { putInt("sort", s.ordinal) }; path.forEach { p -> p.entries = p.entries?.arranged(s) } }
    var tiled = mutableStateMapOf<String, Boolean>()
    fun tiles(s: Shelf): Boolean = tiled[s.addr] ?: run {
        if (prefs.contains("g:${s.addr}")) prefs.getBoolean("g:${s.addr}", false)
        else s.entries?.let { l -> l.size > 3 && l.count { it.kind == Kind.IMAGE || it.kind == Kind.VIDEO } * 10 >= l.size * 6 } ?: false
    }
    fun toggleTiles(s: Shelf) { val v = !tiles(s); tiled[s.addr] = v; prefs.edit { putBoolean("g:${s.addr}", v) } }

    fun startSearch() { clearSemantic(); status = ""; query = ""; hits = null }
    fun closeSearch() { resetPhone(); discardPages(); clearSemantic(); query = null; hits = null; status = "" }
    fun search(q: String) {
        resetPhone(); query = q; discardPages(); clearSemantic(); status = ""; hits = null
        if (q.isBlank()) { hits = null; return }
        val root = here?.addr ?: ""
        searchJob = viewModelScope.launch {
            delay(60)
            try { hits = Link.find(root, q).entries; status = "Быстрый поиск · проверить все папки →" } catch (e: CancellationException) { throw e } catch (e: IOException) { tell(human(e)) }
        }
    }

    fun thorough(root: String, q: String) {
        closeSearch()
        query = q
        hits = emptyList()
        status = "Идёт обход…"
        if (root.isEmpty() && phoneRoots.isNotEmpty()) {
            phoneStatus = "Поиск на телефоне…"
            phoneJob = viewModelScope.launch {
                try {
                    phoneSearch(getApplication<Application>(),phoneRoots,q).collect { (found,label) ->
                        phoneHits=found; phoneStatus=label
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { phoneStatus="Телефон · ${e.message}" }
            }
        }
        val active = SearchPages(getApplication<Application>())
        pages = active
        searchJob = viewModelScope.launch {
            try {
                active.query(root,q).collect { update ->
                    pageCount=update.pages
                    if (update.first!=null && pageNumber==0) hits=update.first
                    if (update.progress!=null) status=update.progress
                }
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { status = "Обход не завершён · ${e.message}" }
        }
    }

    /** Explicit opt-in per query; never slows or replaces the name search. */
    fun searchSemantic() {
        val q = query?.takeIf { it.isNotBlank() } ?: return
        if (semanticLoading) return
        val root = here?.addr ?: ""
        semanticJob?.cancel(); semantic = null; semanticLoading = true
        semanticJob = viewModelScope.launch {
            try {
                val response = Link.semanticFind(root, q)
                if (query == q && (here?.addr ?: "") == root) semantic = response
            } catch (e: CancellationException) { throw e }
            catch (e: IOException) {
                if (query == q && (here?.addr ?: "") == root)
                    semantic = SemanticListing(status = "unavailable", message = if (e is Refused && e.code == 404) "На ноутбуке нужна Полка 2.12." else "Смысловой поиск недоступен на ноутбуке.")
            } finally {
                if (query == q && (here?.addr ?: "") == root) semanticLoading = false
            }
        }
    }

    fun undo(row: org.json.JSONObject) = viewModelScope.launch {
        try { library.undo(row); tell("Операция отменена") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { tell(e.message ?: "Не удалось вернуть файл") }
    }

    fun toggle(addr: String, e: Entry) { if (chosen.remove(addr) == null) chosen[addr] = e }
    fun mkdir(name: String) { val s = here ?: return; attempt { Link.op("mkdir", s.addr, name.trim()) } }
    fun rename(addr: String, e: Entry, name: String) = attempt {
        Link.op("rename", addr, name.trim(), e.version.takeIf { it.isNotBlank() }); chosen.clear()
        val up = addr.substringBeforeLast('/')
        val row = library.record("rename",addr,"$up/${name.trim()}")
        tell("Переименовано", "Вернуть") { undo(row) }
    }
    private suspend fun haul(op: String, addr: String, to: String, title: String): String {
        var id: Long? = null
        try { return Link.haul(op, addr, to) { d, t -> id = Transfers.within(id, title, d, t) } } finally { id?.let(Transfers::gone) }
    }
    fun trash(what: Map<String, Entry>) = attempt {
        val gone = ArrayList<Pair<String, org.json.JSONObject>>()
        try { for (a in what.keys.toList()) gone += a to library.record("trash",a,haul("trash", a, "", "В корзину: ${what[a]!!.name}")) } finally {
            chosen.clear()
            hits = hits?.filterNot { h -> gone.any { it.first == "${h.parent}/${h.name}" } }
            if (gone.isNotEmpty()) {
                val text = if (gone.size == 1) "«${what[gone[0].first]!!.name}» в корзине" else "${plural(gone.size, "вещь", "вещи", "вещей")} в корзине"
                tell(text, "Вернуть") { attempt { gone.forEach { (_, row) -> library.undo(row) } } }
            }
        }
    }
    fun carry() { carrying = chosen.toMap(); chosen.clear() }
    /** `keep` — оставить исходник на месте, то есть скопировать. */
    fun dropHere(keep: Boolean = false) {
        val s = here ?: return
        if (incoming.isNotEmpty()) { Transfers.upload(getApplication(), incoming, s.addr); incoming = emptyList(); return }
        val load = carrying; carrying = emptyMap()
        attempt {
            val moved = ArrayList<org.json.JSONObject>()
            try {
                load.forEach { (a,e) ->
                    if (!keep && a.substringBeforeLast('/') == s.addr) return@forEach
                    val op = if (keep) "copy" else "move"
                    val n = haul(op,a,s.addr,e.name)
                    moved += library.record(op,a,"${s.addr}/$n")
                }
            } finally {
                if (moved.isNotEmpty()) {
                    val label = if (keep) "Скопировано" else "Перенесено"
                    tell("$label: ${moved.size}", "Вернуть") { attempt { moved.forEach { library.undo(it) } } }
                }
            }
        }
    }
}
