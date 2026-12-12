package com.loez.cliprelay

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import zxingcpp.BarcodeReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * High-sensitivity CameraX + zxing-cpp QR scanner:
 * - 1080p full-frame native C++ Y-plane decoding (including inverted dark-mode screens)
 * - Automatic zoom-in when a distant/small QR finder pattern is partially detected
 * - Pinch-to-zoom, double-tap 1x/2x zoom, tap-to-focus, 1x/2x quick buttons, torch, and gallery image decode
 */
class QrScannerActivity : ComponentActivity() {
    private val delivered = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                QrScannerScreen(
                    onResult = { text -> deliverResult(text) },
                    onCancel = {
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    }
                )
            }
        }
    }

    private fun deliverResult(text: String) {
        if (!delivered.compareAndSet(false, true)) return
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, text))
        finish()
    }

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"

        internal fun createQrReader(returnErrors: Boolean): BarcodeReader {
            return BarcodeReader().apply {
                options.apply {
                    formats = setOf(BarcodeReader.Format.QR_CODE)
                    tryHarder = true
                    tryRotate = true
                    tryInvert = true
                    tryDownscale = true
                    downscaleFactor = 3
                    downscaleThreshold = 600
                    maxNumberOfSymbols = 3
                    this.returnErrors = returnErrors
                }
            }
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun QrScannerScreen(
    onResult: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val rootView = LocalView.current
    val scope = rememberCoroutineScope()

    var camera by remember { mutableStateOf<Camera?>(null) }
    var hasFlash by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var maxZoomRatio by remember { mutableFloatStateOf(4f) }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val liveReader = remember { QrScannerActivity.createQrReader(returnErrors = true) }

    DisposableEffect(Unit) {
        onDispose {
            analysisExecutor.shutdown()
        }
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeQrFromUri(context, uri)
            }
            if (decoded != null) {
                rootView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onResult(decoded)
            } else {
                Toast.makeText(context, "未在所选图片中识别到二维码", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun setZoom(target: Float) {
        val cam = camera ?: return
        val minZoom = cam.cameraInfo.zoomState.value?.minZoomRatio ?: 1f
        val maxZoom = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 4f
        val clamped = target.coerceIn(minZoom, min(maxZoom, 6f))
        zoomRatio = clamped
        cam.cameraControl.setZoomRatio(clamped)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }

                val scaleDetector = ScaleGestureDetector(
                    ctx,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            val current = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: zoomRatio
                            setZoom(current * detector.scaleFactor)
                            return true
                        }
                    }
                )

                val tapDetector = GestureDetector(
                    ctx,
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                            val cam = camera ?: return false
                            val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                            val action = FocusMeteringAction.Builder(
                                point,
                                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                            ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                            cam.cameraControl.startFocusAndMetering(action)
                            return true
                        }

                        override fun onDoubleTap(e: MotionEvent): Boolean {
                            val current = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: zoomRatio
                            val next = if (current < 1.75f) min(2.0f, maxZoomRatio) else 1.0f
                            setZoom(next)
                            return true
                        }
                    }
                )

                previewView.setOnTouchListener { _, event ->
                    scaleDetector.onTouchEvent(event)
                    tapDetector.onTouchEvent(event)
                    true
                }

                val providerFuture = ProcessCameraProvider.getInstance(ctx)
                providerFuture.addListener({
                    val provider = runCatching { providerFuture.get() }.getOrNull() ?: return@addListener
                    val resolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1920, 1080),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()

                    val preview = Preview.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .build()
                        .also { it.surfaceProvider = previewView.surfaceProvider }

                    var lastAutoZoomAt = 0L
                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()

                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                        analyzeFrame(
                            imageProxy = imageProxy,
                            reader = liveReader,
                            onFound = { text ->
                                previewView.post {
                                    rootView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                    onResult(text)
                                }
                            },
                            onSmallPartialQr = { relativeSize ->
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastAutoZoomAt >= 480L) {
                                    lastAutoZoomAt = now
                                    previewView.post {
                                        val cam = camera ?: return@post
                                        val zs = cam.cameraInfo.zoomState.value ?: return@post
                                        val desired = (zs.zoomRatio * (0.30f / relativeSize.coerceAtLeast(0.06f)))
                                            .coerceAtMost(min(zs.maxZoomRatio, 4.5f))
                                        if (desired > zs.zoomRatio + 0.25f) {
                                            zoomRatio = desired
                                            cam.cameraControl.setZoomRatio(desired)
                                        }
                                    }
                                }
                            }
                        )
                    }

                    try {
                        provider.unbindAll()
                        val bound = provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                        camera = bound
                        hasFlash = bound.cameraInfo.hasFlashUnit()
                        val zs = bound.cameraInfo.zoomState.value
                        zoomRatio = zs?.zoomRatio ?: 1f
                        maxZoomRatio = min(zs?.maxZoomRatio ?: 4f, 6f)

                        // Prime center continuous autofocus/autoexposure immediately.
                        previewView.post {
                            if (previewView.width > 0 && previewView.height > 0) {
                                val center = previewView.meteringPointFactory.createPoint(
                                    previewView.width / 2f,
                                    previewView.height / 2f
                                )
                                val action = FocusMeteringAction.Builder(
                                    center,
                                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                                ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                                bound.cameraControl.startFocusAndMetering(action)
                            }
                        }
                    } catch (t: Throwable) {
                        LogBus.log("扫码相机启动失败：" + t.javaClass.simpleName)
                    }
                }, ContextCompat.getMainExecutor(ctx))

                previewView
            }
        )

        ScannerReticleOverlay()

        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black.copy(alpha = 0.45f)
            ) {
                TextButton(onClick = onCancel) {
                    Text("返回", color = Color.White, fontWeight = FontWeight.Medium)
                }
            }
            Text(
                "扫描邀请二维码",
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black.copy(alpha = 0.45f)
            ) {
                TextButton(onClick = { pickImage.launch("image/*") }) {
                    Text("相册", color = Color.White, fontWeight = FontWeight.Medium)
                }
            }
        }

        // Bottom controls (zoom pills + torch + hint)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 32.dp, start = 20.dp, end = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                "全屏自动识别 · 支持双指缩放、双击放大或点按对焦",
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.sp
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ZoomPill(
                    label = "1x",
                    selected = zoomRatio < 1.6f,
                    onClick = { setZoom(1.0f) }
                )
                if (maxZoomRatio >= 1.8f) {
                    ZoomPill(
                        label = "2x",
                        selected = zoomRatio in 1.6f..2.7f,
                        onClick = { setZoom(min(2.0f, maxZoomRatio)) }
                    )
                }
                if (maxZoomRatio >= 3.0f) {
                    ZoomPill(
                        label = "3x",
                        selected = zoomRatio > 2.7f,
                        onClick = { setZoom(min(3.0f, maxZoomRatio)) }
                    )
                }
                if (hasFlash) {
                    FilledTonalButton(
                        onClick = {
                            val next = !torchOn
                            torchOn = next
                            camera?.cameraControl?.enableTorch(next)
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (torchOn) Color(0xFF8DB8FF) else Color.Black.copy(alpha = 0.5f),
                            contentColor = if (torchOn) Color(0xFF082A5F) else Color.White
                        )
                    ) {
                        Text(if (torchOn) "关灯" else "手电筒")
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) Color.White else Color.Black.copy(alpha = 0.5f),
        modifier = Modifier.size(44.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                label,
                color = if (selected) Color.Black else Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun ScannerReticleOverlay() {
    val transition = rememberInfiniteTransition(label = "scanline")
    val progress by transition.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scanY"
    )

    Canvas(Modifier.fillMaxSize()) {
        val boxSize = min(size.width, size.height) * 0.66f
        val left = (size.width - boxSize) / 2f
        val top = (size.height - boxSize) * 0.43f
        val accent = Color(0xFF8DB8FF)

        drawRoundRect(
            color = Color.White.copy(alpha = 0.32f),
            topLeft = Offset(left, top),
            size = ComposeSize(boxSize, boxSize),
            cornerRadius = CornerRadius(24.dp.toPx()),
            style = Stroke(width = 1.5.dp.toPx())
        )

        val lineY = top + boxSize * progress
        drawLine(
            color = accent.copy(alpha = 0.88f),
            start = Offset(left + 18.dp.toPx(), lineY),
            end = Offset(left + boxSize - 18.dp.toPx(), lineY),
            strokeWidth = 2.5.dp.toPx()
        )
    }
}

private fun analyzeFrame(
    imageProxy: ImageProxy,
    reader: BarcodeReader,
    onFound: (String) -> Unit,
    onSmallPartialQr: (Float) -> Unit,
) {
    try {
        val frameShort = min(imageProxy.width, imageProxy.height).toFloat().coerceAtLeast(1f)
        val results = imageProxy.use { proxy ->
            reader.read(proxy)
        }
        if (results.isEmpty()) return

        val valid = results.filter { it.error == null && !it.text.isNullOrBlank() }
        if (valid.isNotEmpty()) {
            val preferred = valid.firstOrNull { it.text?.contains("cliprelay://") == true } ?: valid.first()
            val text = preferred.text?.trim().orEmpty()
            if (text.isNotEmpty()) {
                onFound(text)
                return
            }
        }

        // Partial finder-pattern hit (e.g. QR code on laptop screen is too far/small): trigger WeChat-like auto-zoom.
        val partial = results.firstOrNull { it.error != null } ?: return
        val pos = partial.position
        val w1 = hypot((pos.topRight.x - pos.topLeft.x).toDouble(), (pos.topRight.y - pos.topLeft.y).toDouble()).toFloat()
        val h1 = hypot((pos.bottomLeft.x - pos.topLeft.x).toDouble(), (pos.bottomLeft.y - pos.topLeft.y).toDouble()).toFloat()
        val span = max(w1, h1)
        val relative = span / frameShort
        if (span > 12f && relative < 0.25f) {
            onSmallPartialQr(relative)
        }
    } catch (_: Throwable) {
        // Ignore single-frame decode exceptions
    }
}

private fun decodeQrFromUri(context: android.content.Context, uri: Uri): String? {
    return try {
        val bitmap: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val maxEdge = 2200
                val w = info.size.width
                val h = info.size.height
                if (w > maxEdge || h > maxEdge) {
                    val ratio = maxEdge.toDouble() / max(w, h).toDouble()
                    decoder.setTargetSize(
                        (w * ratio).toInt().coerceAtLeast(1),
                        (h * ratio).toInt().coerceAtLeast(1)
                    )
                }
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                ?: return null
        }
        val soft = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val reader = QrScannerActivity.createQrReader(returnErrors = false)
        val results = reader.read(soft)
        val valid = results.filter { it.error == null && !it.text.isNullOrBlank() }
        val preferred = valid.firstOrNull { it.text?.contains("cliprelay://") == true } ?: valid.firstOrNull()
        preferred?.text?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }
}
