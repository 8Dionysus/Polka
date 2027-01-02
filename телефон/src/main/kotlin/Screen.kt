package work.maister.polka

import android.net.Uri
import org.json.JSONObject
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.CachePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val Edge = 20.dp
class Item(val addr: String, val e: Entry)
/** Что открыто и на чём остановились: переживает замок. */
class Viewing(val items: List<Item>, var start: Int, var at: Long = 0)
/** Где на экране стоит миниатюра: из этого места раскрывается просмотр и туда же возвращается. */
class Places { val at = HashMap<String, LayoutCoordinates>(); var lifted by mutableStateOf<String?>(null) }
val LocalPlaces = staticCompositionLocalOf { Places() }

private data class Stage(val shelf: Shelf?, val depth: Int)

@Composable
fun thumbRequest(addr: String, e: Entry): ImageRequest {
    val c = LocalContext.current
    return remember(Link.laptopId, addr, e.mtime, e.size) {
        val key = previewKey(addr, e)
        ImageRequest.Builder(c).data(Link.thumb(e, addr, PREVIEW_PX)).memoryCacheKey(key)
            .diskCacheKey(key).diskCachePolicy(CachePolicy.READ_ONLY).build()
    }
}

@Composable
fun Screen(b: Browser) {
    val t = LocalTones.current
    val c = LocalContext.current
    var viewing by b::viewing
    var reading by b::reading
    var naming by remember { mutableStateOf<Item?>(null) }
    var making by remember { mutableStateOf(false) }
    var originItem by remember { mutableStateOf<Item?>(null) }
    val places = remember { Places() }
    b.panel?.let { StoragePanel(b,it) }

    val life = LocalLifecycleOwner.current
    val here = b.here
    var previews by remember(here) { mutableStateOf(false) }
    if (here != null) key(here.addr, Link.laptopId) {
        FolderPreviews(here, b.hidden, previews) { previews = false }
    }
    val network by Link.network.collectAsStateWithLifecycle()
    LaunchedEffect(here, network) { life.repeatOnLifecycle(Lifecycle.State.STARTED) { if (here != null) b.live(here) else b.begin() } }
    var scanning by remember { mutableStateOf(false) }
    val metricPrefs=remember{c.getSharedPreferences("metrics",android.content.Context.MODE_PRIVATE)}
    var liveMetrics by remember{mutableStateOf(metricPrefs.getBoolean("live",true))}
    var floatingMetrics by remember{mutableStateOf(metricPrefs.getBoolean("floating",true))}
    val homeGrid=rememberLazyGridState()
    val headerVisible by remember {
        derivedStateOf {
            val layout=homeGrid.layoutInfo
            if(layout.visibleItemsInfo.isEmpty()) true
            else layout.visibleItemsInfo.any { it.key=="head" &&
                it.offset.y + it.size.height > layout.viewportStartOffset &&
                it.offset.y < layout.viewportEndOffset }
        }
    }
    val homeShowing=here==null && b.hits==null
    val bottomVitals=floatingMetrics && (!homeShowing || !headerVisible)
    var metricsOpen by remember{mutableStateOf(false)}
    val hostMetrics=rememberHostMetrics((metricsOpen || (liveMetrics && ((homeShowing && headerVisible) || bottomVitals))) && viewing==null && reading==null && !scanning)

    fun open(i: Item, among: List<Item>, origin: Float) {
        fun show(kinds: Set<Int>) { val l = among.filter { it.e.kind in kinds }; viewing = Viewing(l, l.indexOfFirst { it.addr == i.addr }.coerceAtLeast(0)) }
        when (i.e.kind) {
            Kind.FOLDER -> if (b.query != null) b.jump(i.addr) else b.open(i.addr, i.e.name, origin)
            Kind.IMAGE, Kind.VIDEO -> show(setOf(Kind.IMAGE, Kind.VIDEO))
            Kind.AUDIO -> show(setOf(Kind.AUDIO))
            Kind.TEXT, Kind.WEB -> reading = i
            else -> runCatching { openElsewhere(c, i.addr, i.e.name) }.onFailure { b.tell("Открыть нечем") }
        }
    }

    CompositionLocalProvider(LocalPlaces provides places) {
        Box(Modifier.fillMaxSize().background(t.ground)) {
            val now = Stage(here, b.path.size)
            val seek = remember { SeekableTransitionState(now) }
            LaunchedEffect(now) { if (seek.targetState != now || seek.currentState != now) seek.animateTo(now) }
            // Жест «назад» ведёт папку за пальцем: видно, куда вернётесь, ещё до того, как отпустили.
            PredictiveBackHandler(b.canUp && b.query == null && b.chosen.isEmpty() && viewing == null && reading == null) { moves ->
                val back = Stage(b.path.getOrNull(b.path.size - 2), b.path.size - 1)
                try { moves.collect { seek.seekTo(it.progress * .6f, back) }; b.up() } catch (e: CancellationException) { seek.animateTo(now); throw e }
            }
            rememberTransition(seek).AnimatedContent(
                contentKey = { it.shelf?.addr ?: "" },
                transitionSpec = {
                    val deeper = targetState.depth > initialState.depth
                    val o = TransformOrigin(.5f, (if (deeper) targetState.shelf else initialState.shelf)?.origin ?: .5f)
                    val move = spring<Float>(dampingRatio = .9f, stiffness = 520f)
                    if (deeper) (fadeIn(tween(160)) + scaleIn(move, .88f, o)) togetherWith (fadeOut(tween(110)) + scaleOut(move, 1.06f, o))
                    else (fadeIn(tween(170)) + scaleIn(move, 1.06f, o)) togetherWith (fadeOut(tween(130)) + scaleOut(move, .88f, o))
                },
            ) { p -> if (p.shelf != null) Folder(b, p.shelf, ::open) else Crossfade(b.here == null && b.hits != null, label = "home") { if (it) Folder(b, b.everywhere, ::open) else Home(b,hostMetrics,liveMetrics,homeGrid) { metricsOpen=true } } }

            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .drawBehind { drawRect(Brush.verticalGradient(0f to Color.Transparent, .45f to t.ground.copy(.94f), 1f to t.ground)) }
                .padding(top = 22.dp).navigationBarsPadding().imePadding().padding(horizontal = 12.dp).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                Moving(b)
                NoteBar(b)
                Bottom(b, here, { making = true }, { naming = it }, { previews = true }, hostMetrics, liveMetrics, bottomVitals, { metricsOpen=true }, { scanning=true }, { originItem=it })
            }

            AnimatedVisibility(scanning, enter = fadeIn() + scaleIn(spring(.9f, 420f), .92f, TransformOrigin(.9f, .1f)), exit = fadeOut() + scaleOut(targetScale = .92f, transformOrigin = TransformOrigin(.9f, .1f))) { Scanner { scanning = false; b.path.clear() } }
            Reader(reading) { reading = null }
            viewing?.let { v -> key(v) { Viewer(v, places, b) { viewing = null; places.lifted = null } } }
        }
    }
    BackHandler((b.incoming.isNotEmpty() || b.carrying.isNotEmpty()) && !b.canUp) { b.incoming = emptyList(); b.carrying = emptyMap() }
    BackHandler(b.query != null) { b.closeSearch() }
    BackHandler(b.chosen.isNotEmpty()) { b.chosen.clear() }
    if(metricsOpen) MetricsDialog(hostMetrics,liveMetrics,floatingMetrics,
        {liveMetrics=it;metricPrefs.edit().putBoolean("live",it).apply()},
        {floatingMetrics=it;metricPrefs.edit().putBoolean("floating",it).apply()},
        {metricsOpen=false})
    originItem?.let { OriginDialog(it.addr,it.e.name) { originItem=null } }
    if (making) NameDialog("Новая папка", "", "Создать", { making = false }) { b.mkdir(it) }
    naming?.let { i -> NameDialog("Новое имя", i.e.name, "Переименовать", { naming = null }) { b.rename(i.addr, i.e, it) } }
}

private fun look(role: Int): Pair<ImageVector, Int> = when (role) {
    1 -> Icons.home to Kind.FOLDER; 2 -> Icons.doc to Kind.DOCUMENT; 3 -> Icons.music to Kind.AUDIO; 4 -> Icons.picture to Kind.IMAGE
    5 -> Icons.film to Kind.PDF; 6 -> Icons.down to Kind.SHEET; 7 -> Icons.disk to Kind.OTHER; else -> Icons.folder to Kind.FOLDER
}

/** Начало: главные папки, закладки и диски в том же порядке, что в «Файлах» на ноутбуке. */
@Composable
private fun Home(b: Browser, hostMetrics:State<JSONObject?>, liveMetrics:Boolean, grid:LazyGridState, metrics:()->Unit) {
    val t = LocalTones.current
    val online by Link.online.collectAsStateWithLifecycle()
    val vpn by Link.viaVpn.collectAsStateWithLifecycle()
    val main = b.home.filter { it.role != Role.BOOKMARK && it.role != Role.DISK }
    val marks = b.home.filter { it.role == Role.BOOKMARK }
    val disks = b.home.filter { it.role == Role.DISK }
    val tall = LocalWindowInfo.current.containerSize.height.toFloat()
    @Composable fun Modifier.opens(p: Place): Modifier {
        val y = remember { floatArrayOf(.5f) }
        return onPlaced { y[0] = ((it.positionInRoot().y + it.size.height / 2) / tall).coerceIn(0f, 1f) }
            .pointerInput(p.addr) { awaitEachGesture { awaitFirstDown(false); b.peek(p.addr) } }.clickable { b.open(p.addr, p.name, y[0]) }
    }
    LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize().statusBarsPadding(), grid,
        contentPadding = PaddingValues(Edge, 14.dp, Edge, 150.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val whole: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
        item("head", whole) { Row(Modifier.padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.host, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(if (b.homeTime>0) "Кэш · "+moment(b.homeTime) else if (!online) "Не отвечает" else if (vpn) "Через Tailscale" else "На связи", Modifier.padding(top = 3.dp), color = if (online) t.soft else t.bad, fontSize = 14.sp)
            }
            HostVitals(hostMetrics,liveMetrics,Modifier.weight(1.1f),metrics)
        } }
        item("phone-share", whole) { PhoneSharing() }
        items(main, { "m" + it.addr }) { p ->
            val (icon, kind) = look(p.role)
            Column(Modifier.animateItem().padding(bottom = 10.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(t.card).opens(p).padding(16.dp, 14.dp)) {
                Icon(icon, null, Modifier.size(26.dp), tint = if (kind == Kind.FOLDER) t.accent else tint(kind, t.dark))
                Text(p.name, Modifier.padding(top = 14.dp), fontSize = 16.sp)
            }
        }
        @Composable fun Title(x: String) = Text(x, Modifier.padding(top = 18.dp, bottom = 6.dp), color = t.soft, fontSize = 14.sp)
        item("library",whole) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("marks" to "Полки","offline" to "Офлайн","history" to "История","audit" to "Место","queue" to "Передачи").forEach { (key,label) ->
                    AssistChip({ b.panel=key },{ Text(label) })
                }
            }
        }
        if (marks.isNotEmpty()) item("marks", whole) { Title("Закладки") }
        items(marks, { "b" + it.addr }, { GridItemSpan(maxLineSpan) }) { p ->
            Row(Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(14.dp)).opens(p).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.folder, null, Modifier.size(24.dp), tint = t.accent)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(p.name, fontSize = 16.sp)
                    if (p.path.substringAfterLast('/') != p.name || p.path.count { it == '/' } > 1) Text(p.path, color = t.soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                }
            }
        }
        if (disks.isNotEmpty()) item("disks", whole) { Title("Диски") }
        items(disks, { "d" + it.addr }, { GridItemSpan(maxLineSpan) }) { p ->
            Row(Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(14.dp)).opens(p).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.disk, null, Modifier.size(24.dp), tint = t.soft)
                Column(Modifier.padding(start = 16.dp).weight(1f)) {
                    Row { Text(p.name, Modifier.weight(1f), fontSize = 16.sp); Text(if (p.total==0L) "нет данных" else "свободно ${size(p.free)} из ${size(p.total)}", color = t.soft, fontSize = 13.sp) }
                    if (p.status.isNotBlank()) Text(p.status,color=t.soft,fontSize=13.sp)
                    val used = if (p.total > 0) 1f - p.free.toFloat() / p.total else 0f
                    Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(4.dp).clip(CircleShape).background(t.raised).drawBehind { drawRect(if (used > .92f) t.bad else t.accent, size = Size(size.width * used, size.height)) })
                }
            }
        }
    }
}

@Composable
private fun Folder(b: Browser, s: Shelf, open: (Item, List<Item>, Float) -> Unit) {
    val t = LocalTones.current
    val found = if ((b.here === s || s === b.everywhere) && b.query != null) b.hits else null
    val hidden = b.hidden
    val items = remember(found, s.entries, hidden) { found?.map { Item("${it.parent}/${it.name}", it) } ?: s.entries?.filter { hidden || !it.hidden }?.map { Item("${s.addr}/${it.name}", it) } }
    val tiles = found == null && b.tiles(s)
    val haptic = LocalHapticFeedback.current
    val tall = LocalWindowInfo.current.containerSize.height.toFloat()
    val state = if (found != null) rememberLazyGridState() else s.scroll

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Trail(b, s)
        if (found != null && b.status.isNotBlank())
            Text(b.status,Modifier.clickable { b.panel="find" }.padding(horizontal=Edge,vertical=6.dp),color=t.accent,fontSize=14.sp)
        if (found != null && b.pageCount>1) {
            LaunchedEffect(b.pageNumber) { state.scrollToItem(0) }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick={ b.turnPage(b.pageNumber-1) },enabled=b.pageNumber>0) { Text("Назад") }
                Text("${b.pageNumber+1} / ${b.pageCount}")
                TextButton(onClick={ b.turnPage(b.pageNumber+1) },enabled=b.pageNumber+1<b.pageCount) { Text("Дальше") }
            }
        }
        if (found == null && s.cachedAt>0)
            Text("Сохранённый список · "+moment(s.cachedAt),Modifier.padding(horizontal=Edge),color=t.soft,fontSize=14.sp)
        LazyVerticalGrid(if (tiles) GridCells.Fixed(3) else GridCells.Fixed(1), Modifier.fillMaxSize(), state,
            contentPadding = PaddingValues(start = if (tiles) Edge else 0.dp, end = if (tiles) Edge else 0.dp, bottom = 190.dp),
            horizontalArrangement = Arrangement.spacedBy(if (tiles) 8.dp else 0.dp)) {
            item("head", { GridItemSpan(maxLineSpan) }, "head") { Head(s, items?.map { it.e }, found != null, if (tiles) 0.dp else Edge) }
            if (found != null && b.phoneStatus.isNotEmpty()) {
                item("phone-status",{GridItemSpan(maxLineSpan)}) {
                    Text(b.phoneStatus,Modifier.padding(horizontal=Edge,vertical=8.dp),color=t.accent)
                }
                if (b.pageNumber==0) items(b.phoneHits, contentType={ "phone" }) { hit ->
                    val context=LocalContext.current
                    Column(Modifier.fillMaxWidth().clickable {
                        runCatching { hit.open(context) }.onFailure { b.tell("Файл телефона недоступен") }
                    }.padding(horizontal=Edge,vertical=8.dp)) {
                        Text(hit.name,maxLines=2,overflow=TextOverflow.Ellipsis)
                        Text(hit.path,color=t.soft,fontSize=13.sp,maxLines=1,overflow=TextOverflow.StartEllipsis)
                    }
                }
            }
            if (found != null && !b.query.isNullOrBlank()) {
                val semantic = b.semantic
                item("semantic-control", { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.padding(horizontal = Edge).padding(bottom = 10.dp)) {
                        Text(if (b.semanticLoading) "Смысловой поиск…" else if (semantic == null) "Найти по смыслу" else "Повторить смысловой поиск",
                            Modifier.clip(RoundedCornerShape(12.dp)).background(t.card).clickable(enabled = !b.semanticLoading) { b.searchSemantic() }.padding(12.dp),
                            color = t.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        if (semantic != null) {
                            Text("Кандидаты по смыслу", Modifier.padding(top = 12.dp), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text(semantic.message, Modifier.padding(top = 3.dp), color = t.soft, fontSize = 13.sp)
                            if (semantic.scopeLabel.isNotEmpty()) {
                                val coverage = semantic.indexed?.let { count ->
                                    semantic.observations?.let { "индекс $count/$it наблюдений" } ?: "индекс $count записей"
                                } ?: "объём индекса не подтверждён"
                                Text("${semantic.scopeLabel} · $coverage", Modifier.padding(top = 3.dp), color = t.soft, fontSize = 13.sp)
                            }
                            if (semantic.status == "ok") {
                                Text("Показано ${semantic.entries.size} из ${semantic.returned} кандидатов по индексу (до ${semantic.indexLimit}) · здесь только доступные файлы. Устаревших записей: ${semantic.skippedNoncurrent}.",
                                    Modifier.padding(top = 3.dp), color = t.soft, fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (semantic != null && semantic.status == "ok") {
                    val candidates = semantic.entries.map { Item("${it.parent}/${it.name}", it) }
                    items(candidates, { "semantic:" + it.addr }) { i ->
                        // A semantic result never reads content just to display its
                        // row. Opening a file is a separate explicit user action.
                        Row(Modifier.fillMaxWidth().clickable { open(i, candidates, .5f) }.padding(horizontal = Edge, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.doc, null, Modifier.size(26.dp), tint = t.accent)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(i.e.name, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                                Text(i.e.parent.substringAfter('/', "Система").replace("/", " / "), color = t.soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                            }
                        }
                    }
                }
                item("lexical-heading", { GridItemSpan(maxLineSpan) }) {
                    Text("По имени и пути", Modifier.padding(horizontal = Edge).padding(top = 8.dp, bottom = 4.dp), color = t.soft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (items != null) items(items, { it.addr }, contentType = { if (tiles) 1 else 0 }) { i ->
                val picked = i.addr in b.chosen
                val glow by animateFloatAsState(if (picked) 1f else if (found == null && i.e.name in s.fresh) .8f else 0f, tween(420), label = "glow")
                val spot = remember { floatArrayOf(.5f) }
                val touch = Modifier.animateItem(fadeInSpec = tween(220), placementSpec = spring(.85f, 420f), fadeOutSpec = tween(140))
                    .onPlaced { spot[0] = ((it.positionInRoot().y + it.size.height / 2) / tall).coerceIn(0f, 1f) }
                    .then(if (tiles) Modifier.clip(RoundedCornerShape(14.dp)) else Modifier)
                    .drawBehind { if (glow > 0) drawRect(t.accent.copy(.16f * glow)) }
                    .then(if (i.e.isFolder) Modifier.pointerInput(i.addr) { awaitEachGesture { awaitFirstDown(false); b.peek(i.addr) } } else Modifier)
                    .combinedClickable(onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); b.toggle(i.addr, i.e) }) {
                        if (b.chosen.isNotEmpty()) { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); b.toggle(i.addr, i.e) } else open(i, items, spot[0])
                    }
                if (tiles) Tile(i, picked, touch) else Line(i, picked, found != null, b, touch)
            }
        }
    }
}

/** Путь сверху: любое слово в нём — дорога назад. */
@Composable
private fun Trail(b: Browser, s: Shelf) {
    val t = LocalTones.current
    val online by Link.online.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().height(48.dp).horizontalScroll(scroll).padding(horizontal = Edge - 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val above = b.path.takeWhile { it !== s }
        @Composable fun step(text: String, act: () -> Unit) = Text(text, Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = act).padding(6.dp, 8.dp), color = t.soft, fontSize = 14.sp, maxLines = 1)
        if (!online) Text("Ноутбук не отвечает, это последний известный список", Modifier.padding(horizontal = 6.dp), color = t.bad, fontSize = 14.sp, maxLines = 1)
        else {
            Box(Modifier.padding(horizontal = 6.dp).size(7.dp).background(Color(0xFF6CC08B), CircleShape).semantics { contentDescription = "На связи" })
            step(b.host) { b.closeSearch(); b.path.clear() }
            above.forEach { p -> Text("/", color = t.soft.copy(.5f), fontSize = 14.sp); step(p.name) { b.upTo(p) } }
        }
    }
}

@Composable
private fun Head(s: Shelf, l: List<Entry>?, found: Boolean, edge: androidx.compose.ui.unit.Dp) {
    val t = LocalTones.current
    Column(Modifier.padding(horizontal = edge).padding(top = 2.dp, bottom = 14.dp)) {
        Text(if (found) "Найдено" else s.name, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.SemiBold)
        val text = when {
            s.error != null && l == null -> s.error!!
            l == null -> "Открываю"
            l.isEmpty() -> if (found) "Ничего с таким именем" else "Здесь пусто"
            else -> {
                val d = l.count { it.isFolder }; val f = l.size - d
                listOfNotNull(if (d > 0) plural(d, "папка", "папки", "папок") else null, if (f > 0) plural(f, "файл", "файла", "файлов") else null,
                    if (!found && s.free > 0) "свободно ${size(s.free)}" else null).joinToString(" · ")
            }
        }
        Text(text, Modifier.padding(top = 3.dp), color = t.soft, fontSize = 14.sp)
    }
}

@Composable
private fun Line(i: Item, picked: Boolean, found: Boolean, b: Browser, touch: Modifier) {
    val t = LocalTones.current
    Row(touch.fillMaxWidth().padding(horizontal = Edge, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Box { Badge(i.e, i.addr, 48); Tick(picked, Modifier.align(Alignment.BottomEnd).offset(5.dp, 5.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(i.e.name, fontSize = 16.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
            val meta = if (found) i.e.parent.substringAfter('/', "Система").replace("/", " / ")
                else if (i.e.isFolder) (if (i.e.count < 0) "" else if (i.e.count == 0) "пусто · " else plural(i.e.count, "вещь", "вещи", "вещей") + " · ") + moment(i.e.mtime)
                else size(i.e.size) + " · " + moment(i.e.mtime)
            Text(meta, Modifier.padding(top = 2.dp), color = t.soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis)
        }
    }
}

@Composable
private fun Tile(i: Item, picked: Boolean, touch: Modifier) {
    val t = LocalTones.current
    Column(touch.padding(bottom = 10.dp)) {
        Box { Badge(i.e, i.addr, 0, Modifier.fillMaxWidth().aspectRatio(1f)); Tick(picked, Modifier.align(Alignment.BottomEnd).padding(6.dp)) }
        Text(remember(i.e.name) { i.e.name.breakable() }, Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp, bottom = 4.dp), fontSize = 12.sp, lineHeight = 15.sp, color = t.ink.copy(.82f))
    }
}

@Composable
private fun Tick(on: Boolean, m: Modifier) {
    val t = LocalTones.current
    AnimatedVisibility(on, m, scaleIn(spring(.55f, 600f)) + fadeIn(), scaleOut() + fadeOut()) {
        Box(Modifier.size(22.dp).background(t.accent, CircleShape), Alignment.Center) { Icon(Icons.check, "Выбрано", Modifier.size(15.dp), tint = t.onAccent) }
    }
}

/** Лицо файла: снимок, кадр или обложка, а если их нет — расширение в цвете рода. */
@Composable
fun Badge(e: Entry, addr: String, dp: Int, m: Modifier = Modifier.size(dp.dp)) {
    val t = LocalTones.current
    val c = tint(e.kind, t.dark)
    val places = LocalPlaces.current
    Box(m.onPlaced { places.at[addr] = it }.graphicsLayer { alpha = if (places.lifted == addr) 0f else 1f }
        .clip(RoundedCornerShape(12.dp)).background(if (e.isFolder) t.card else c.copy(if (t.dark) .13f else .11f)), Alignment.Center) {
        if (e.isFolder) Icon(Icons.folder, null, Modifier.fillMaxSize(.5f), tint = t.accent)
        else {
            var seen by remember(addr, e.mtime) { mutableStateOf(false) }
            if (!seen) Text(e.ext.take(4).uppercase().ifEmpty { "·" }, color = c, fontSize = if (dp == 0) 17.sp else if (e.ext.length > 3) 11.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (e.pictured) {
                AsyncImage(thumbRequest(addr, e), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, onSuccess = { seen = true })
                if (e.kind == Kind.VIDEO && seen) Icon(Icons.play, null, Modifier.size(if (dp == 0) 26.dp else 18.dp), tint = Color.White)
            }
        }
    }
}

private enum class Mode { Plain, Search, Chosen, Carry }

@Composable
private fun Bottom(b: Browser, s: Shelf?, make: () -> Unit, name: (Item) -> Unit, previews: () -> Unit, hostMetrics:State<JSONObject?>, liveMetrics:Boolean, bottomVitals:Boolean, metrics:()->Unit, scan:()->Unit, origin:(Item)->Unit) {
    val t = LocalTones.current
    val c = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { l: List<Uri> -> if (l.isNotEmpty() && s != null) Transfers.upload(c, l, s.addr) }
    val mode = when { b.chosen.isNotEmpty() -> Mode.Chosen; b.incoming.isNotEmpty() || b.carrying.isNotEmpty() -> Mode.Carry; b.query != null -> Mode.Search; else -> Mode.Plain }
    AnimatedContent(mode, Modifier.clip(RoundedCornerShape(26.dp)).background(t.raised).animateContentSize(), label = "bottom",
        transitionSpec = { (fadeIn(tween(150)) + slideInVertically(spring(.85f, 600f)) { it / 3 }) togetherWith fadeOut(tween(90)) using SizeTransform(false) }) { m ->
        when (m) {
            Mode.Plain -> Row(Modifier.height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Press(Icons.search, if(s==null) "Найти на ноутбуке" else "Найти здесь",t.soft){ b.startSearch() }
                val screenWidth=with(androidx.compose.ui.platform.LocalDensity.current){LocalWindowInfo.current.containerSize.width.toDp()}
                val chipWidth=(screenWidth - (if(s==null) 128.dp else 224.dp)).coerceIn(68.dp,136.dp)
                AnimatedVisibility(bottomVitals, enter=fadeIn(tween(140))+expandHorizontally(expandFrom=Alignment.CenterHorizontally),
                    exit=fadeOut(tween(110))+shrinkHorizontally(shrinkTowards=Alignment.CenterHorizontally)) {
                    MetricsChip(hostMetrics,liveMetrics,Modifier.width(chipWidth),metrics)
                }
                if (s == null) { Press(Icons.scan,"Сканировать код ноутбука",t.soft,scan); return@Row }
                Box {
                    var on by remember { mutableStateOf(false) }
                    Press(Icons.sort, "Порядок") { on = true }
                    DropdownMenu(on, { on = false }, shape = RoundedCornerShape(18.dp)) {
                        DropdownMenuItem({ Text("Полки и хранилище") },{ on=false; b.panel="marks" })
                        Sort.entries.forEach { o -> DropdownMenuItem({ Text(o.label, fontSize = 16.sp) }, { b.arrange(o); on = false }, trailingIcon = { if (b.sort == o) Icon(Icons.check, null, Modifier.size(20.dp), tint = t.accent) }) }
                        HorizontalDivider(color = t.soft.copy(.2f))
                        DropdownMenuItem({ Text("Скрытые файлы", fontSize = 16.sp) }, { b.toggleHidden(); on = false }, trailingIcon = { if (b.hidden) Icon(Icons.check, null, Modifier.size(20.dp), tint = t.accent) })
                        DropdownMenuItem({ Text("Миниатюры", fontSize = 16.sp) }, { on = false; previews() }, leadingIcon = { Icon(Icons.picture, null, Modifier.size(20.dp)) })
                    }
                }
                val tiles = b.tiles(s)
                Press(if (tiles) Icons.rows else Icons.grid, if (tiles) "Списком" else "Плиткой") { b.toggleTiles(s) }
                Box {
                    var on by remember { mutableStateOf(false) }
                    Box(Modifier.padding(4.dp).size(44.dp).clip(CircleShape).background(t.accent).clickable { on = true }, Alignment.Center) { Icon(Icons.plus, "Добавить", Modifier.size(24.dp), tint = t.onAccent) }
                    DropdownMenu(on, { on = false }, shape = RoundedCornerShape(18.dp)) {
                        DropdownMenuItem({ Text("Отправить с телефона", fontSize = 16.sp) }, { on = false; pick.launch(arrayOf("*/*")) }, leadingIcon = { Icon(Icons.up, null, Modifier.size(22.dp)) })
                        DropdownMenuItem({ Text("Новая папка", fontSize = 16.sp) }, { on = false; make() }, leadingIcon = { Icon(Icons.newFolder, null, Modifier.size(22.dp)) })
                    }
                }
            }
            Mode.Search -> Row(Modifier.height(56.dp).padding(start = 18.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                Icon(Icons.search, null, Modifier.size(22.dp), tint = t.accent); Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    if (b.query.isNullOrEmpty()) Text("Имя или его часть", color = t.soft, fontSize = 16.sp)
                    BasicTextField(b.query ?: "", b::search, Modifier.fillMaxWidth().focusRequester(focus), textStyle = TextStyle(t.ink, 16.sp), singleLine = true, cursorBrush = SolidColor(t.accent))
                }
                Press(Icons.sort,"Полный поиск и фильтры",t.accent){keyboard?.hide();b.panel="find"}
                if(bottomVitals) Press(Icons.metrics, "Показатели системы",t.accent){keyboard?.hide();metrics()}
                Press(Icons.close, "Закрыть поиск") { b.closeSearch() }
            }
            Mode.Carry -> Row(Modifier.height(56.dp).padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val n = b.incoming.size + b.carrying.size
                val fresh = b.incoming.isNotEmpty()
                Text(if (s == null) "Откройте нужную папку" else plural(n, "вещь", "вещи", "вещей"), Modifier.weight(1f), fontSize = 16.sp, maxLines = 1)
                Press(Icons.close, "Отменить") { b.incoming = emptyList(); b.carrying = emptyMap() }
                if (s != null) {
                    if (!fresh) Text("Копию", Modifier.clip(CircleShape).clickable { b.dropHere(true) }.padding(14.dp, 11.dp), color = t.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (fresh) "Положить сюда" else "Сюда", Modifier.clip(CircleShape).background(t.accent).clickable { b.dropHere() }.padding(16.dp, 11.dp), color = t.onAccent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Mode.Chosen -> Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                val held = b.chosen.toMap()
                val files = held.map { it.key to it.value }
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val sum = held.values.sumOf { it.size }
                    Text("Выбрано: ${held.size}" + if (sum > 0) " · ${size(sum)}" else "", Modifier.weight(1f), fontSize = 15.sp, color = t.soft)
                    Press(Icons.disk,"Свойства и полки") { b.panel=if (held.size==1) "info" else "marks" }
                    Press(Icons.all, "Выбрать всё") { (b.hits?.map { Item("${it.parent}/${it.name}", it) } ?: s?.entries.orEmpty().filter { b.hidden || !it.hidden }.map { Item("${s!!.addr}/${it.name}", it) }).forEach { b.chosen[it.addr] = it.e } }
                    if(held.size==1 && !files[0].second.isFolder) Press(Icons.doc,"Происхождение") { origin(Item(files[0].first,files[0].second)) }
                    Press(Icons.close, "Снять выбор") { b.chosen.clear() }
                }
                Row(Modifier.fillMaxWidth()) {
                    Deed(Icons.down, "Скачать") { Transfers.download(c, files); b.chosen.clear() }
                    if (held.values.none { it.isFolder }) Deed(Icons.share, "Послать") { shareOut(c, files); b.chosen.clear() }
                    Deed(Icons.move, "Перенести") { b.carry() }
                    if (held.size == 1) Deed(Icons.pencil, "Имя") { name(Item(files[0].first, files[0].second)) }
                    Deed(Icons.trash, "В корзину", t.bad) { b.trash(held) }
                }
            }
        }
    }
}

@Composable
fun Press(icon: ImageVector, what: String, tint: Color = LocalTones.current.ink, act: () -> Unit) =
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = act), Alignment.Center) { Icon(icon, what, Modifier.size(23.dp), tint = tint) }

@Composable
private fun RowScope.Deed(icon: ImageVector, what: String, tint: Color = LocalTones.current.ink, act: () -> Unit) =
    Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(onClick = act).padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(24.dp), tint = tint); Text(what, Modifier.padding(top = 4.dp), color = tint, fontSize = 12.sp, maxLines = 1)
    }

@Composable
private fun NoteBar(b: Browser) {
    val t = LocalTones.current
    val n = b.note
    LaunchedEffect(n) { if (n != null) { delay(if (n.act != null) 7000 else 3500); if (b.note === n) b.note = null } }
    AnimatedContent(n, label = "note", transitionSpec = { (slideInVertically(spring(.8f, 500f)) { it } + fadeIn()) togetherWith fadeOut(tween(120)) }) { x ->
        if (x != null) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(t.ink).padding(start = 18.dp, end = 6.dp).heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(x.text, Modifier.weight(1f).padding(vertical = 8.dp), color = t.ground, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
            if (x.action != null) Text(x.action, Modifier.clip(CircleShape).clickable { x.act?.invoke(); b.note = null }.padding(14.dp, 12.dp), color = if (t.dark) Color(0xFF8F5600) else Color(0xFFF0B45B), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Идущие передачи: сколько, как быстро, и крестик, который действительно останавливает. */
@Composable
private fun Moving(b: Browser) {
    val t = LocalTones.current
    val l by Transfers.list.collectAsStateWithLifecycle()
    l.takeLast(3).forEach { x -> key(x.id) {
        val part by animateFloatAsState(if (x.finished && x.error == null) 1f else if (x.total > 0) (x.done.toFloat() / x.total).coerceIn(0f, 1f) else 0f, tween(260, easing = LinearEasing), label = "part")
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(t.raised).clickable { b.panel="queue" }
            .drawBehind { drawRect((if (x.error != null) t.bad else t.accent).copy(.22f), Offset.Zero, Size(size.width * part, size.height)) }
            .padding(start = 18.dp).heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (x.finished && x.error == null) Icons.check else when (x.way) { Way.Down -> Icons.down; Way.Up -> Icons.up; else -> Icons.move }, null, Modifier.size(20.dp), tint = if (x.error != null) t.bad else t.accent)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(x.title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(x.error ?: if (x.finished) (if (x.way == Way.Down) "В «Загрузках» телефона, папка «Полка»" else "На ноутбуке") else if (x.total == 0L) "Готовлю список" else "${size(x.done)} из ${size(x.total)}" + if (x.way == Way.Within) "" else " · ${size(x.speed)}/с", color = if (x.error != null) t.bad else t.soft, fontSize = 13.sp, maxLines = 1)
            }
            if (x.way == Way.Within) Spacer(Modifier.width(18.dp)) else Press(Icons.close, if (x.finished) "Скрыть" else "Остановить", t.soft) { if (x.finished) Transfers.dismiss(x.id) else Transfers.cancel(x.id) }
        }
    } }
}

@Composable
private fun NameDialog(title: String, was: String, ok: String, close: () -> Unit, done: (String) -> Unit) {
    val t = LocalTones.current
    // Выделено только имя без расширения: чаще всего меняют именно его.
    val stem = was.lastIndexOf('.').takeIf { it > 0 } ?: was.length
    var v by remember { mutableStateOf(TextFieldValue(was, TextRange(0, stem))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(60); focus.requestFocus() }
    val good = v.text.isNotBlank() && v.text != was && !v.text.contains('/') && !v.text.trim().startsWith(".")
    fun go() { if (good) { close(); done(v.text) } }
    AlertDialog(close, { TextButton(::go, enabled = good) { Text(ok, fontSize = 16.sp) } }, dismissButton = { TextButton(close) { Text("Отмена", color = t.soft, fontSize = 16.sp) } },
        title = { Text(title, fontSize = 21.sp) }, containerColor = t.raised,
        text = { OutlinedTextField(v, { v = it }, Modifier.fillMaxWidth().focusRequester(focus), shape = RoundedCornerShape(14.dp), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { go() }) })
}
