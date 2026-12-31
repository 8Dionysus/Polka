package work.maister.polka

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.combine
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath

class App : Application(), SingletonImageLoader.Factory {
    override fun onCreate() { super.onCreate(); ReverseShareService.cleanup(this); Link.start(this) }
    override fun newImageLoader(context: coil3.PlatformContext) = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { Link.quick })) }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, .25).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("images").toOkioPath()).maxSizeBytes(768L shl 20).build() }
        .crossfade(120).build()
}

class MainActivity : ComponentActivity() {
    private val b: Browser by viewModels()
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val finger = Finger(this)
    /** На каждый приход в приложение отпечаток просим сами один раз; отказались — дальше по кнопке. */
    private var invited = false

    override fun onStart() { super.onStart(); Lock.came() }
    override fun onStop() { super.onStop(); Lock.left(); invited = false }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        // Экран умеет 144 Гц; просим самый быстрый режим той же чёткости.
        display?.let { d -> d.supportedModes.filter { it.physicalWidth == d.mode.physicalWidth }.maxByOrNull { it.refreshRate }?.let { m -> window.attributes = window.attributes.apply { preferredDisplayModeId = m.modeId } } }
        if (saved == null) take(intent)
        // Только что познакомились с ноутбуком по коду с его экрана — второй раз спрашивать незачем.
        if (!Link.paired.value) lifecycleScope.launch { Link.paired.first { it }; Lock.open() }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { combine(Link.paired, Lock.opened) { p, o -> p && !o }.collect { shut -> if (shut && !invited && finger.ready) { invited = true; finger.ask {} } } } }
        lifecycleScope.launch { Link.paired.first { it }; Lock.opened.first { it }; if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
        setContent { Look {
            val paired by Link.paired.collectAsStateWithLifecycle()
            val open by Lock.opened.collectAsStateWithLifecycle()
            val kept = rememberSaveableStateHolder()
            if (!paired) Scanner(null)
            // Запирается мгновенно, без прощального кадра; раскрывается мягко.
            else AnimatedContent(open, label = "lock", transitionSpec = {
                if (targetState) (fadeIn(tween(220)) + scaleIn(spring(.9f, 420f), .94f)) togetherWith fadeOut(tween(120)) else EnterTransition.None togetherWith ExitTransition.None
            }) { if (it) kept.SaveableStateProvider("screen") { Screen(b) } else Locked(Link.Memory.roots()?.host ?: "Полка", finger.ready) { finger.ask {} } }
        } }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); take(i) }

    private fun take(i: Intent) {
        when (i.action) {
            Intent.ACTION_VIEW -> i.data?.takeIf { it.scheme == "polka" }?.let(::meet)
            Intent.ACTION_SEND -> i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { b.incoming = listOf(it) }
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { b.incoming = it }
        }
    }
    private fun meet(u: Uri) {
        // Уже знакомый телефон по случайной ссылке ноутбук не меняет.
        if (Link.paired.value) return
        lifecycleScope.launch {
            try { Link.pair(u) }
            catch (e: Exception) { b.tell(if (e is Refused) e.message!! else "Не вышло познакомиться: ${e.message}") }
        }
    }
}
