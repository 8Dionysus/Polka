package work.maister.polka

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Замок на просмотр ноутбука. Живёт в памяти процесса: система выгрузила приложение — заперто.
 * Погасший экран отдельно не запирает: его и так открывают тем же пальцем, второй раз подряд спрашивать незачем.
 * Начатые передачи и файлы, уже отданные другому приложению, под замком продолжаются.
 */
object Lock {
    private const val GRACE = 60_000L
    private val state = MutableStateFlow(false)
    val opened: StateFlow<Boolean> = state.asStateFlow()
    @Volatile private var front = false
    @Volatile private var used = 0L

    fun open() { used = SystemClock.elapsedRealtime(); state.value = true }
    fun close() { state.value = false }
    fun came() { check(); front = true }
    fun left() { front = false; used = SystemClock.elapsedRealtime() }
    /** Открыто ли сейчас; просмотр через «диск» Android продлевает минуту. */
    fun check(touch: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (state.value && !front && now - used > GRACE) close()
        if (touch && state.value) used = now
        return state.value
    }
}

/** Один системный запрос отпечатка; запасной путь — код самого телефона. */
class Finger(private val a: Activity) {
    private var asking: CancellationSignal? = null
    val ready get() = a.getSystemService(BiometricManager::class.java).canAuthenticate(WAYS) == BiometricManager.BIOMETRIC_SUCCESS

    fun ask(done: (Boolean) -> Unit) {
        if (asking != null) return
        if (!ready) { runCatching { a.startActivity(Intent(Settings.ACTION_BIOMETRIC_ENROLL).putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED, WAYS)) }; done(false); return }
        val stop = CancellationSignal().also { asking = it }
        BiometricPrompt.Builder(a).setTitle("Полка").setAllowedAuthenticators(WAYS).setConfirmationRequired(false).build()
            .authenticate(stop, a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { asking = null; Lock.open(); done(true) }
                override fun onAuthenticationError(code: Int, text: CharSequence) { asking = null; done(false) }
            })
    }
    private companion object { const val WAYS = BIOMETRIC_STRONG or DEVICE_CREDENTIAL }
}

/** Окно без содержимого: «диск» в выборе файлов зовёт его, когда заперто. */
class UnlockActivity : Activity() {
    private var asked = false
    override fun onResume() {
        super.onResume()
        if (asked) return
        asked = true
        Finger(this).ask { ok -> setResult(if (ok) RESULT_OK else RESULT_CANCELED); finish() }
    }
    companion object {
        fun pending(c: Context): PendingIntent = PendingIntent.getActivity(c, 1, Intent(c, UnlockActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

@Composable
fun Locked(host: String, ready: Boolean, ask: () -> Unit) {
    val t = LocalTones.current
    Box(Modifier.fillMaxSize().background(t.ground).systemBarsPadding().padding(horizontal = 20.dp)) {
        Column(Modifier.padding(top = 14.dp)) {
            Text(host, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = t.ink)
            Text(if (ready) "Закрыто" else "Включите блокировку экрана на телефоне", Modifier.padding(top = 4.dp), fontSize = 14.sp, color = t.soft)
        }
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp).size(88.dp).clip(CircleShape).background(t.raised).clickable(onClickLabel = "Открыть") { ask() }, Alignment.Center) {
            Icon(Icons.finger, "Открыть отпечатком", Modifier.size(44.dp), tint = t.accent)
        }
    }
}
