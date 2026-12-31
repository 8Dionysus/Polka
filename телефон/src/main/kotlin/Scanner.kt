package work.maister.polka

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size as Pixels
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import zxingcpp.BarcodeReader

/** Знакомство с ноутбуком: камера открывается прямо здесь. `close == null` — телефон ещё ни с кем не знаком. */
@Composable
fun Scanner(close: (() -> Unit)?) {
    val t = LocalTones.current
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    var allowed by remember { mutableStateOf(c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; denied = !it }
    var surface by remember { mutableStateOf<SurfaceRequest?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val codes = remember { Channel<String>(Channel.CONFLATED) }
    if (close != null) BackHandler(onBack = close)

    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    LaunchedEffect(Unit) {
        // Приглашение одноразовое: тот же код второй раз не пробуем, ждём новый.
        val tried = HashSet<String>()
        for (code in codes) if (tried.add(code)) {
            busy = true; error = null
            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            try { Link.pair(Uri.parse(code)); close?.invoke() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = if (e is Refused) e.message + ". Покажите новый код." else "Ноутбук не отвечает. Телефон и ноутбук в одной сети?"; haptic.performHapticFeedback(HapticFeedbackType.Reject) }
            busy = false
        }
    }
    if (allowed) LaunchedEffect(owner) {
        val cameras = ProcessCameraProvider.awaitInstance(c)
        val eye = Executors.newSingleThreadExecutor()
        val reader = BarcodeReader(BarcodeReader.Options(formats = setOf(BarcodeReader.Format.QR_CODE), tryHarder = true, tryInvert = true))
        val view = Preview.Builder().build().apply { setSurfaceProvider { surface = it } }
        val look = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy(Pixels(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()).build()
        look.setAnalyzer(eye) { img -> img.use { runCatching { reader.read(it) }.getOrNull()?.mapNotNull { r -> r.text }?.firstOrNull { x -> x.startsWith("polka://pair") }?.let(codes::trySend) } }
        try { cameras.unbindAll(); cameras.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, view, look); awaitCancellation() }
        finally { cameras.unbindAll(); eye.shutdown() }
    }

    val pulse by animateFloatAsState(if (busy) .86f else 1f, spring(.5f, 300f), label = "frame")
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        surface?.let { CameraXViewfinder(it, Modifier.fillMaxSize()) }
        Canvas(Modifier.fillMaxSize()) {
            val side = size.width * .68f * pulse
            val at = Offset((size.width - side) / 2, size.height * .38f - side / 2)
            val hole = RoundRect(Rect(at, Size(side, side)), CornerRadius(28.dp.toPx()))
            drawPath(Path().apply { fillType = PathFillType.EvenOdd; addRect(Rect(Offset.Zero, size)); addRoundRect(hole) }, Color.Black.copy(.5f))
            drawPath(Path().apply { addRoundRect(hole) }, if (error != null) t.bad else if (busy) t.accent else Color.White.copy(.9f), style = Stroke(3.dp.toPx()))
        }
        if (close != null) Box(Modifier.statusBarsPadding().padding(4.dp)) { Press(Icons.back, "Назад", Color.White, close) }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(t.ground).navigationBarsPadding().padding(24.dp, 24.dp, 24.dp, 20.dp)) {
            Text(if (close == null) "Познакомьте телефон с ноутбуком" else "Познакомиться заново", fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold)
            Text("Выполните на ноутбуке команду и наведите камеру на код:", Modifier.padding(top = 8.dp), color = t.soft, fontSize = 16.sp, lineHeight = 22.sp)
            Text("polka телефон", Modifier.padding(top = 10.dp), fontFamily = FontFamily.Monospace, fontSize = 18.sp, color = t.accent)
            AnimatedContent(if (busy) "Знакомлюсь" else error ?: if (denied) "Камера выключена для Полки" else null, label = "state") { x ->
                if (x != null) Text(x, Modifier.padding(top = 12.dp), color = if (busy) t.ink else t.bad, fontSize = 15.sp)
            }
            if (denied) Text("Включить в настройках", Modifier.padding(top = 10.dp).clip(CircleShape).background(t.accent)
                .clickable { c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.packageName, null))) }.padding(18.dp, 12.dp), color = t.onAccent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
