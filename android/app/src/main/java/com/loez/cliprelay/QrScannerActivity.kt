package com.loez.cliprelay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal CameraX + zxing-cpp QR scanner:
 * - Clean scan-only UI (no torch, no zoom controls, no auto-zoom)
 * - 1080p full-frame Y-plane decoding, tap-to-focus, and gallery image decode
 * - Single atomic haptic feedback on successful scan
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
        window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, text))
        finish()
    }

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"

        internal fun createQrReader(): BarcodeReader {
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
                    returnErrors = false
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
    val scope = rememberCoroutineScope()

    var camera by remember { mutableStateOf<Camera?>(null) }
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionDenied by remember { mutableStateOf(false) }
    val scanDone = remember { AtomicBoolean(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        permissionDenied = !granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val liveReader = remember { QrScannerActivity.createQrReader() }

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
                if (scanDone.compareAndSet(false, true)) {
                    onResult(decoded)
                }
            } else {
                Toast.makeText(context, "未在所选图片中识别到二维码", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!hasCameraPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (permissionDenied) "需要相机权限才能扫码" else "正在请求相机权限…",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("授权相机")
                    }
                    FilledTonalButton(onClick = { pickImage.launch("image/*") }) {
                        Text("相册")
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onCancel) {
                    Text("取消", color = Color.White.copy(alpha = 0.8f))
                }
            }
            return@Box
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }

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
                    }
                )

                previewView.setOnTouchListener { _, event ->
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

                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()

                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                        analyzeFrame(
                            imageProxy = imageProxy,
                            reader = liveReader,
                            onFound = { text ->
                                if (scanDone.compareAndSet(false, true)) {
                                    previewView.post { onResult(text) }
                                }
                            },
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

                        // Prime center continuous autofocus/autoexposure at native 1x zoom.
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
                "扫一扫",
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
        val top = (size.height - boxSize) * 0.44f
        val accent = Color(0xFF81D8D6)

        drawRoundRect(
            color = Color.White.copy(alpha = 0.35f),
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
) {
    try {
        val results = imageProxy.use { proxy ->
            reader.read(proxy)
        }
        val valid = results.filter { it.error == null && !it.text.isNullOrBlank() }
        if (valid.isEmpty()) return
        val preferred = valid.firstOrNull { it.text?.contains("cliprelay://") == true } ?: valid.first()
        val text = preferred.text?.trim().orEmpty()
        if (text.isNotEmpty()) {
            onFound(text)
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
        val reader = QrScannerActivity.createQrReader()
        val results = reader.read(soft)
        val valid = results.filter { it.error == null && !it.text.isNullOrBlank() }
        val preferred = valid.firstOrNull { it.text?.contains("cliprelay://") == true } ?: valid.firstOrNull()
        preferred?.text?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }
}
