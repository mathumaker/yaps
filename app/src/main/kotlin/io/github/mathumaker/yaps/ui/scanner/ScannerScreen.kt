package io.github.mathumaker.yaps.ui.scanner

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import io.github.mathumaker.yaps.BuildConfig
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.TorchMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

private val LiveQuadFillColor = Color(0x1467E8F9) // rgba(103, 232, 249, 0.08)
private const val CAPTURE_ANTI_SHAKE_DELAY_MS = 180L

@Composable
fun ScannerScreen(
    projectId: String,
    replacePageId: String = "",
    insertAtIndex: Int = -1,
    onClose: () -> Unit,
    onDoneToEditor: (projectId: String, focusPageId: String) -> Unit,
    onRescanComplete: () -> Unit = onClose,
    viewModel: ScannerViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val captureScope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var exitingToEditor by remember { mutableStateOf(false) }
    var stabilizingSeq by remember { mutableLongStateOf(0L) }
    var stabilizingTapPos by remember { mutableStateOf<Offset?>(null) }
    val stabilizingProgress = remember { Animatable(0f) }
    var showStabilizingIndicator by remember { mutableStateOf(false) }
    var focusRingSeq by remember { mutableLongStateOf(0L) }
    var focusTapPos by remember { mutableStateOf<Offset?>(null) }
    val focusRingProgress = remember { Animatable(0f) }
    var showFocusRing by remember { mutableStateOf(false) }

    LaunchedEffect(stabilizingSeq) {
        if (stabilizingSeq == 0L) return@LaunchedEffect
        showStabilizingIndicator = true
        stabilizingProgress.snapTo(0f)
        stabilizingProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = CAPTURE_ANTI_SHAKE_DELAY_MS.toInt(),
                easing = LinearEasing,
            ),
        )
        showStabilizingIndicator = false
    }

    LaunchedEffect(focusRingSeq) {
        if (focusRingSeq == 0L) return@LaunchedEffect
        showFocusRing = true
        focusRingProgress.snapTo(0f)
        focusRingProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 220,
                easing = FastOutSlowInEasing,
            ),
        )
        delay(550L)
        showFocusRing = false
    }

    // Scanner always sits on dark StudioCanvas (#111315): ensure white status/nav bar icons
    // even when the app is in Light theme, and avoid clobbering UnifiedEditorScreen during transition.
    val appIsDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    DisposableEffect(view, appIsDark, replacePageId) {
        val window = (view.context as? Activity)?.window
        val insetsController = window?.let { WindowCompat.getInsetsController(it, view) }
        if (insetsController != null) {
            insetsController.isAppearanceLightStatusBars = false
            insetsController.isAppearanceLightNavigationBars = false
        }
        onDispose {
            // Re-scan mode always pops back to dark UnifiedEditorScreen, so never restore
            // light-surface bars on dispose when replacePageId is set or exiting to Editor.
            if (insetsController != null && !exitingToEditor && replacePageId.isBlank()) {
                insetsController.isAppearanceLightStatusBars = !appIsDark
                insetsController.isAppearanceLightNavigationBars = !appIsDark
            }
        }
    }

    val latestOnClose by rememberUpdatedState(onClose)
    val latestOnDoneToEditor by rememberUpdatedState(onDoneToEditor)
    val latestOnRescanComplete by rememberUpdatedState(onRescanComplete)

    fun navigateDoneToEditor(targetProjectId: String, focusPageId: String) {
        exitingToEditor = true
        TorchStrengthHelper.disableTorch(boundCamera)
        latestOnDoneToEditor(targetProjectId, focusPageId)
    }

    LaunchedEffect(projectId, replacePageId, insertAtIndex) {
        viewModel.bindProject(projectId, replacePageId, insertAtIndex)
    }

    LaunchedEffect(viewModel) {
        viewModel.navigateToEditor.collect { dest ->
            navigateDoneToEditor(dest.projectId, dest.focusPageId)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.rescanCompleted.collect {
            exitingToEditor = true
            TorchStrengthHelper.disableTorch(boundCamera)
            latestOnRescanComplete()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.closeScanner.collect {
            TorchStrengthHelper.disableTorch(boundCamera)
            latestOnClose()
        }
    }

    BackHandler(enabled = !uiState.showExitDialog && !uiState.isExiting && !uiState.isFlushingSaves) {
        viewModel.onAttemptExit()
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var permissionRequestedOnce by remember { mutableStateOf(false) }
    var permissionDeniedOnce by remember { mutableStateOf(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) permissionDeniedOnce = true
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasCameraPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission && !permissionRequestedOnce) {
            permissionRequestedOnce = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val galleryImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importGalleryUris(uris)
        }
    }

    val singleRescanImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importGalleryUris(listOf(uri))
        }
    }

    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var cameraIntrinsics by remember { mutableStateOf<CameraIntrinsics?>(null) }
    var cameraBindError by remember { mutableStateOf<String?>(null) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val captureExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            TorchStrengthHelper.disableTorch(boundCamera)
            analysisExecutor.shutdown()
            captureExecutor.shutdown()
        }
    }

    // Bind CameraX Preview + ImageCapture + ImageAnalysis when permission and PreviewView are ready
    DisposableEffect(hasCameraPermission, previewViewRef, lifecycleOwner) {
        val pv = previewViewRef
        if (!hasCameraPermission || pv == null) {
            boundCamera = null
            imageCapture = null
            viewModel.resetLiveQuad()
            return@DisposableEffect onDispose {}
        }

        var disposed = false
        var activeProvider: ProcessCameraProvider? = null
        val providerFuture = ProcessCameraProvider.getInstance(context)

        providerFuture.addListener(
            {
                if (disposed) return@addListener
                runCatching {
                    val provider = providerFuture.get()
                    activeProvider = provider

                    val selector = when {
                        provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                            CameraSelector.DEFAULT_BACK_CAMERA
                        provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                            CameraSelector.DEFAULT_FRONT_CAMERA
                        else -> throw IllegalStateException("No camera hardware available")
                    }

                    // Match full 4:3 camera sensor aspect ratio across Preview, ImageCapture, and ImageAnalysis
                    // so the user sees the exact full frame that will be captured (no 9:16 viewfinder crop!).
                    val sensorAspectSelector = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .build()

                    val preview = Preview.Builder()
                        .setResolutionSelector(sensorAspectSelector)
                        .build()
                        .also {
                            it.surfaceProvider = pv.surfaceProvider
                        }

                    val capture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setResolutionSelector(sensorAspectSelector)
                        .build()

                    val isQemuEmulator = android.os.Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
                        android.os.Build.HARDWARE.contains("goldfish", ignoreCase = true)
                    val analysisTargetSize = if (isQemuEmulator) Size(1280, 960) else Size(640, 480)
                    val analysisResolution = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                analysisTargetSize,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                            ),
                        )
                        .build()

                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .setResolutionSelector(analysisResolution)
                        .build()
                        .also { analyzerUseCase ->
                            analyzerUseCase.setAnalyzer(analysisExecutor) { imageProxy ->
                                try {
                                    val plane = imageProxy.planes.firstOrNull()
                                    if (plane != null) {
                                        val buffer = plane.buffer
                                        buffer.rewind()
                                        val bytes = ByteArray(buffer.remaining())
                                        buffer.get(bytes)
                                        viewModel.analyzeLumaFrame(
                                            yPlane = bytes,
                                            width = imageProxy.width,
                                            height = imageProxy.height,
                                            rowStride = plane.rowStride,
                                            rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                                            timestampNs = imageProxy.imageInfo.timestamp,
                                        )
                                    }
                                } finally {
                                    imageProxy.close()
                                }
                            }
                        }

                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        preview,
                        capture,
                        analysis,
                    )
                    boundCamera = cam
                    imageCapture = capture
                    cameraIntrinsics = TorchStrengthHelper.extractCameraIntrinsics(cam)
                    cameraBindError = null
                }.onFailure { err ->
                    boundCamera = null
                    imageCapture = null
                    cameraBindError = err.message ?: "Unable to open camera preview"
                    viewModel.resetLiveQuad()
                }
            },
            ContextCompat.getMainExecutor(context),
        )

        onDispose {
            disposed = true
            TorchStrengthHelper.disableTorch(boundCamera)
            runCatching { activeProvider?.unbindAll() }
            boundCamera = null
            imageCapture = null
        }
    }

    // Apply 4-mode flash/torch settings reactively whenever mode or camera changes
    LaunchedEffect(uiState.torchMode, boundCamera, imageCapture) {
        val result = TorchStrengthHelper.applyTorchMode(
            context = context,
            camera = boundCamera,
            imageCapture = imageCapture,
            mode = uiState.torchMode,
        )
        viewModel.updateTorchMaxStrengthLevel(result.maxStrengthLevel)
    }

    val isQemuEmulator = remember {
        android.os.Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
            android.os.Build.HARDWARE.contains("goldfish", ignoreCase = true)
    }

    fun triggerCapture(tapPos: Offset? = null) {
        if (uiState.isCapturing || uiState.isExiting || uiState.isFlushingSaves || uiState.showExitDialog) return
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        viewModel.onCaptureStarted()
        stabilizingTapPos = tapPos
        stabilizingSeq++
        captureScope.launch {
            // Brief anti-shake stabilization gap after tap/shutter press so click vibration settles
            // completely before the sensor frame is captured!
            delay(CAPTURE_ANTI_SHAKE_DELAY_MS)
            if (uiState.isExiting) {
                showStabilizingIndicator = false
                viewModel.onCaptureFailed(null)
                return@launch
            }
            viewModel.onShutterFired()
            val captureUseCase = imageCapture
            if (hasCameraPermission && cameraBindError == null && captureUseCase != null) {
                val pendingDir = File(context.filesDir, "pending_captures").apply { mkdirs() }
                val outFile = File(pendingDir, "scan_${System.nanoTime()}.jpg")
                val outputOptions = ImageCapture.OutputFileOptions.Builder(outFile).build()
                captureUseCase.takePicture(
                    outputOptions,
                    captureExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            val resolvedFile = when {
                                outFile.isFile && outFile.length() > 0L -> outFile
                                outputFileResults.savedUri?.path != null -> File(outputFileResults.savedUri!!.path!!)
                                else -> outFile
                            }
                            if (resolvedFile.isFile && resolvedFile.length() > 0L) {
                                viewModel.onPhotoCaptured(resolvedFile, cameraIntrinsics)
                            } else {
                                outFile.delete()
                                viewModel.onCaptureFailed("Capture interrupted — please tap shutter again")
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            outFile.delete()
                            if (isQemuEmulator) {
                                viewModel.onCaptureFailed(null)
                                viewModel.captureDemoDocument()
                            } else {
                                viewModel.onCaptureFailed("Camera capture failed — please try again")
                            }
                        }
                    },
                )
            } else {
                viewModel.captureDemoDocument(alreadyMarkedCapturing = true)
            }
        }
    }

    fun triggerTapFocus(tapOffset: Offset) {
        if (uiState.isExiting || uiState.isFlushingSaves || uiState.showExitDialog) return
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        focusTapPos = tapOffset
        focusRingSeq++
        val pv = previewViewRef
        val cam = boundCamera
        if (pv != null && cam != null) {
            runCatching {
                val point = pv.meteringPointFactory.createPoint(tapOffset.x, tapOffset.y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                )
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                cam.cameraControl.startFocusAndMetering(action)
            }
        }
    }

    val latestTriggerCapture by rememberUpdatedState(::triggerCapture)
    val latestTriggerTapFocus by rememberUpdatedState(::triggerTapFocus)
    val latestTapAnywhereToCapture by rememberUpdatedState(uiState.tapAnywhereToCapture)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas),
    ) {
        // Layer 0: Full-Sensor Centered Live Camera Viewfinder
        if (hasCameraPermission && cameraBindError == null) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        setBackgroundColor(android.graphics.Color.parseColor("#111315"))
                    }.also { created ->
                        previewViewRef = created
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            // Live Translucent Cyan Quadrilateral Outline + High-Contrast Bright White Full-Sensor Frame Guide
            LiveDocumentQuadOverlay(
                quad = uiState.liveQuad,
                frameAspectRatio = uiState.previewFrameAspectRatio,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("scanner_viewport_frame_overlay"),
            )
        }

        // Layer 0.5: Preview tap catcher — only taps INSIDE the visible camera frame
        // (the FIT_CENTER sensor rect outlined in white) react; taps on black margins/HUD are ignored.
        // In Capture mode, tapping snaps a photo; in Focus mode, tapping focuses & meters on that spot.
        // Sits beneath all interactive buttons, fallback cards and dialogs so UI controls win.
        run {
            val latestFrameAspect by rememberUpdatedState(uiState.previewFrameAspectRatio)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { tapOffset ->
                                val rect = computeFitCenterRect(
                                    canvasW = size.width.toFloat(),
                                    canvasH = size.height.toFloat(),
                                    frameAspectRatio = latestFrameAspect,
                                )
                                val insideFrame = tapOffset.x in rect.left..rect.right &&
                                    tapOffset.y in rect.top..rect.bottom
                                if (insideFrame) {
                                    if (latestTapAnywhereToCapture) {
                                        latestTriggerCapture(tapOffset)
                                    } else {
                                        latestTriggerTapFocus(tapOffset)
                                    }
                                }
                            },
                        )
                    }
                    .testTag(
                        if (uiState.tapAnywhereToCapture) {
                            "scanner_tap_anywhere_surface"
                        } else {
                            "scanner_tap_focus_surface"
                        },
                    ),
            )
        }

        // Layer 0.6: Resilient Studio Fallback Card (rendered ABOVE tap-anywhere surface so
        // permission/demo buttons receive clicks cleanly!)
        if (!hasCameraPermission || cameraBindError != null) {
            ScannerCameraFallbackPanel(
                permissionGranted = hasCameraPermission,
                errorDetail = cameraBindError,
                isCapturing = uiState.isCapturing,
                onRequestPermission = {
                    val activity = context as? Activity
                    val permanentlyDenied = permissionDeniedOnce && activity != null &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
                    if (permanentlyDenied) {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        runCatching { context.startActivity(intent) }
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                },
                onImportImages = { galleryImportLauncher.launch(arrayOf("image/*")) },
                onCaptureDemo = { triggerCapture() },
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp),
            )
        }

        // Immediate 180ms anti-shake stabilizing cue (tap ring or center reticle pulse)
        if (showStabilizingIndicator) {
            AntiShakeStabilizingOverlay(
                tapPos = stabilizingTapPos,
                progress = stabilizingProgress.value,
                frameAspectRatio = uiState.previewFrameAspectRatio,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Tap-to-focus reticle feedback when preview tap is set to Focus mode
        if (showFocusRing && focusTapPos != null) {
            FocusReticleOverlay(
                tapPos = focusTapPos!!,
                progress = focusRingProgress.value,
                frameAspectRatio = uiState.previewFrameAspectRatio,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("scanner_focus_reticle"),
            )
        }

        // Viewfinder-clipped Iris / Prominent Flash capture feedback overlay
        CaptureFeedbackOverlay(
            feedbackSeq = uiState.captureFeedbackSeq,
            style = uiState.captureAnimationStyle,
            frameAspectRatio = uiState.previewFrameAspectRatio,
            modifier = Modifier
                .fillMaxSize()
                .testTag("scanner_capture_feedback_overlay"),
        )

        // Layer 1: Top Minimal Translucent HUD Bar
        ScannerTopHudBar(
            torchMode = uiState.torchMode,
            continuousEnabled = uiState.continuousScanningEnabled,
            isRescanMode = uiState.isRescanMode,
            onClose = { viewModel.onAttemptExit() },
            onSelectTorchMode = viewModel::selectTorchMode,
            onToggleContinuous = viewModel::toggleContinuousScanning,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(),
        )

        // Secondary Top Row: Re-scan Page Indicator (when re-scanning) + Quick "Tap Screen" Toggle Pill
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (uiState.isRescanMode) {
                Surface(
                    shape = CircleShape,
                    color = YapsColors.PrimaryContainer.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, YapsColors.Primary),
                    modifier = Modifier.testTag("scanner_rescan_banner"),
                ) {
                    val label = if (uiState.replacePageNumber > 0) {
                        "Re-scanning Page ${uiState.replacePageNumber}"
                    } else {
                        "Re-scanning page"
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.OnPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        maxLines = 1,
                    )
                }
            } else if (uiState.isInsertMode) {
                Surface(
                    shape = CircleShape,
                    color = YapsColors.PrimaryContainer.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, YapsColors.Primary),
                    modifier = Modifier.testTag("scanner_insert_banner"),
                ) {
                    val insertPos = uiState.insertAtIndex + 1
                    val added = uiState.sessionCapturedPageIds.size + uiState.pendingSaveCount
                    val label = if (added > 0) {
                        "Inserting at Page $insertPos (+$added)"
                    } else {
                        "Insert at Page $insertPos"
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.OnPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        maxLines = 1,
                    )
                }
            } else if (uiState.pendingSaveCount > 0) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(YapsColors.StudioCanvas.copy(alpha = 0.82f))
                        .border(1.dp, YapsColors.StudioBorder, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("scanner_pending_saves_pill"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(11.dp),
                        strokeWidth = 1.6.dp,
                        color = YapsColors.CandidateCyan,
                    )
                    Text(
                        text = "Saving ${uiState.pendingSaveCount}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.OnStudio,
                        maxLines = 1,
                    )
                }
            } else {
                Spacer(modifier = Modifier.width(1.dp))
            }

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.78f))
                    .border(
                        width = 1.dp,
                        color = if (uiState.tapAnywhereToCapture) {
                            YapsColors.CandidateCyan.copy(alpha = 0.55f)
                        } else {
                            YapsColors.CandidateAmber.copy(alpha = 0.65f)
                        },
                        shape = CircleShape,
                    )
                    .clickable(role = Role.Switch) { viewModel.toggleTapAnywhereToCapture() }
                    .padding(horizontal = 9.dp, vertical = 5.dp)
                    .testTag("scanner_tap_anywhere_pill"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = if (uiState.tapAnywhereToCapture) {
                        Icons.Outlined.TouchApp
                    } else {
                        Icons.Outlined.CenterFocusWeak
                    },
                    contentDescription = null,
                    tint = if (uiState.tapAnywhereToCapture) {
                        YapsColors.CandidateCyan
                    } else {
                        YapsColors.CandidateAmber
                    },
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = if (uiState.tapAnywhereToCapture) "Tap: Capture" else "Tap: Focus",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.OnStudio,
                    maxLines = 1,
                )
            }
        }

        // Optional non-blocking inline status pill
        uiState.statusBanner?.let { banner ->
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 102.dp, start = 16.dp, end = 16.dp)
                    .clickable { viewModel.clearStatusBanner() },
                shape = CircleShape,
                color = YapsColors.StudioElevated.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, YapsColors.StudioBorder),
            ) {
                Text(
                    text = banner,
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.OnStudio,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Layer 2: Bottom Camera Dock
        ScannerBottomDock(
            capturedCount = uiState.capturedCount,
            lastThumbnailFile = uiState.lastCapturedThumbnailFile,
            isCapturing = uiState.isCapturing,
            isStabilizing = showStabilizingIndicator,
            stabilizingProgress = stabilizingProgress.value,
            isImporting = uiState.isImporting,
            isBusyExiting = uiState.isFlushingSaves || uiState.isExiting,
            isRescanMode = uiState.isRescanMode,
            onImportClick = {
                if (uiState.isRescanMode) {
                    singleRescanImportLauncher.launch(arrayOf("image/*"))
                } else {
                    galleryImportLauncher.launch(arrayOf("image/*"))
                }
            },
            onShutterClick = { triggerCapture() },
            onDoneClick = {
                if (uiState.capturedCount > 0) {
                    viewModel.onDoneToEditor()
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        )

        if (uiState.showExitDialog) {
            val sessionCount = (uiState.sessionCapturedPageIds.size + uiState.pendingSaveCount).coerceAtLeast(1)
            AlertDialog(
                onDismissRequest = { if (!uiState.isExiting) viewModel.onDismissExitDialog() },
                containerColor = YapsColors.StudioElevated,
                titleContentColor = YapsColors.OnStudio,
                textContentColor = YapsColors.StudioMuted,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag("scanner_exit_dialog"),
                title = {
                    Text(
                        text = "Save scanned pages?",
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                text = {
                    Text(
                        text = "You have $sessionCount scanned ${if (sessionCount == 1) "page" else "pages"} in this session. Save them to your scans folder or discard them?",
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                confirmButton = {
                    Button(
                        enabled = !uiState.isExiting,
                        onClick = { viewModel.onConfirmExitSave() },
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = YapsColors.Primary,
                            contentColor = YapsColors.OnPrimary,
                        ),
                        modifier = Modifier.testTag("scanner_exit_save_btn"),
                    ) {
                        Text(
                            text = "Save scans",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            enabled = !uiState.isExiting,
                            onClick = { viewModel.onConfirmExitDiscard() },
                            modifier = Modifier.testTag("scanner_exit_discard_btn"),
                        ) {
                            Text(
                                text = "Discard",
                                style = MaterialTheme.typography.labelMedium,
                                color = YapsColors.Danger,
                            )
                        }
                        TextButton(
                            enabled = !uiState.isExiting,
                            onClick = { viewModel.onDismissExitDialog() },
                            modifier = Modifier.testTag("scanner_exit_cancel_btn"),
                        ) {
                            Text(
                                text = "Cancel",
                                style = MaterialTheme.typography.labelMedium,
                                color = YapsColors.StudioMuted,
                            )
                        }
                    }
                },
            )
        }

        if (uiState.isFlushingSaves) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.56f))
                    .pointerInput(Unit) { detectTapGestures {} }
                    .testTag("scanner_flushing_overlay"),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = YapsColors.StudioElevated,
                    border = BorderStroke(1.dp, YapsColors.StudioBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = YapsColors.CandidateCyan,
                        )
                        val count = uiState.pendingSaveCount.coerceAtLeast(1)
                        Text(
                            text = "Saving $count ${if (count == 1) "page" else "pages"}…",
                            style = MaterialTheme.typography.titleSmall,
                            color = YapsColors.OnStudio,
                        )
                    }
                }
            }
        }
    }
}

private fun computeFitCenterRect(
    canvasW: Float,
    canvasH: Float,
    frameAspectRatio: Float,
): Rect {
    val safeFrameAspect = frameAspectRatio.coerceIn(0.25f, 4f)
    val canvasAspect = canvasW / canvasH.coerceAtLeast(1f)
    val drawW: Float
    val drawH: Float
    val offsetX: Float
    val offsetY: Float
    if (safeFrameAspect > canvasAspect) {
        drawW = canvasW
        drawH = canvasW / safeFrameAspect
        offsetX = 0f
        offsetY = (canvasH - drawH) * 0.5f
    } else {
        drawH = canvasH
        drawW = canvasH * safeFrameAspect
        offsetX = (canvasW - drawW) * 0.5f
        offsetY = 0f
    }
    return Rect(offsetX, offsetY, offsetX + drawW, offsetY + drawH)
}

@Composable
private fun AntiShakeStabilizingOverlay(
    tapPos: Offset?,
    progress: Float,
    frameAspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val rect = computeFitCenterRect(size.width, size.height, frameAspectRatio)
        val center = tapPos ?: rect.center
        val p = progress.coerceIn(0f, 1f)
        val startRadius = if (tapPos != null) 38.dp.toPx() else 28.dp.toPx()
        val endRadius = if (tapPos != null) 16.dp.toPx() else 12.dp.toPx()
        val radius = startRadius + (endRadius - startRadius) * p

        clipRect(rect.left, rect.top, rect.right, rect.bottom) {
            drawCircle(
                color = YapsColors.CandidateCyan.copy(alpha = 0.16f),
                radius = radius,
                center = center,
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.45f),
                radius = radius,
                center = center,
                style = Stroke(width = 1.5.dp.toPx()),
            )
            drawArc(
                color = YapsColors.CandidateCyan,
                startAngle = -90f,
                sweepAngle = 360f * p,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
                style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
            )
            drawCircle(
                color = YapsColors.CandidateCyan,
                radius = 3.dp.toPx(),
                center = center,
            )
        }
    }
}

@Composable
private fun FocusReticleOverlay(
    tapPos: Offset,
    progress: Float,
    frameAspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val rect = computeFitCenterRect(size.width, size.height, frameAspectRatio)
        val p = progress.coerceIn(0f, 1f)
        val startRadius = 38.dp.toPx()
        val endRadius = 24.dp.toPx()
        val radius = startRadius + (endRadius - startRadius) * p
        val tickLen = 6.dp.toPx()

        clipRect(rect.left, rect.top, rect.right, rect.bottom) {
            drawCircle(
                color = YapsColors.CandidateAmber.copy(alpha = 0.14f),
                radius = radius,
                center = tapPos,
            )
            drawCircle(
                color = YapsColors.CandidateAmber,
                radius = radius,
                center = tapPos,
                style = Stroke(width = 2.dp.toPx()),
            )
            // 4 crisp inward focus reticle ticks
            drawLine(
                color = Color.White.copy(alpha = 0.9f),
                start = Offset(tapPos.x, tapPos.y - radius),
                end = Offset(tapPos.x, tapPos.y - radius + tickLen),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.9f),
                start = Offset(tapPos.x, tapPos.y + radius),
                end = Offset(tapPos.x, tapPos.y + radius - tickLen),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.9f),
                start = Offset(tapPos.x - radius, tapPos.y),
                end = Offset(tapPos.x - radius + tickLen, tapPos.y),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.9f),
                start = Offset(tapPos.x + radius, tapPos.y),
                end = Offset(tapPos.x + radius - tickLen, tapPos.y),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun CaptureFeedbackOverlay(
    feedbackSeq: Long,
    style: CaptureAnimationStyle,
    frameAspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    val latestStyle by rememberUpdatedState(style)
    val irisClosure = remember { Animatable(0f) }
    val flashAlpha = remember { Animatable(0f) }
    var activeStyle by remember { mutableStateOf<CaptureAnimationStyle?>(null) }
    val bladePaths = remember { List(8) { Path() } }

    LaunchedEffect(feedbackSeq) {
        if (feedbackSeq == 0L) return@LaunchedEffect
        val runStyle = latestStyle
        activeStyle = runStyle
        when (runStyle) {
            CaptureAnimationStyle.IRIS -> {
                flashAlpha.snapTo(0f)
                irisClosure.snapTo(0f)
                irisClosure.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 95,
                        easing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f),
                    ),
                )
                delay(25L)
                irisClosure.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 135,
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
            CaptureAnimationStyle.FLASH -> {
                irisClosure.snapTo(0f)
                flashAlpha.snapTo(0f)
                flashAlpha.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 25,
                        easing = LinearEasing,
                    ),
                )
                delay(45L)
                flashAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 170,
                        easing = FastOutSlowInEasing,
                    ),
                )
            }
        }
        activeStyle = null
    }

    val drawStyle = activeStyle ?: return
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val rect = computeFitCenterRect(size.width, size.height, frameAspectRatio)

        clipRect(rect.left, rect.top, rect.right, rect.bottom) {
            when (drawStyle) {
                CaptureAnimationStyle.IRIS -> {
                    val closure = irisClosure.value.coerceIn(0f, 1f)
                    if (closure <= 0.001f) return@clipRect
                    val cx = rect.center.x
                    val cy = rect.center.y
                    val maxRadius = hypot(rect.width * 0.5f, rect.height * 0.5f) * 1.15f
                    val rInner = maxRadius * (1f - closure)
                    val outerRadius = maxRadius * 1.65f
                    val twistRad = Math.toRadians(15.0 * closure)
                    val step = (2.0 * PI) / 8.0
                    val halfStepTan = tan(step * 0.5).toFloat()
                    val bladeColor = Color(0xFF0D0F12).copy(alpha = 0.96f)
                    val bevelColor = Color.White.copy(alpha = 0.52f)
                    val bevelWidth = 1.5.dp.toPx()

                    for (i in 0 until 8) {
                        val bladeAngle = i * step + twistRad + step * 0.5
                        val nx = cos(bladeAngle).toFloat()
                        val ny = sin(bladeAngle).toFloat()
                        val tx = -ny
                        val ty = nx
                        val halfEdge = rInner * halfStepTan

                        val ax = cx + nx * rInner - tx * halfEdge
                        val ay = cy + ny * rInner - ty * halfEdge
                        val bx = cx + nx * rInner + tx * outerRadius
                        val by = cy + ny * rInner + ty * outerRadius
                        val cxOut = cx + nx * outerRadius + tx * outerRadius
                        val cyOut = cy + ny * outerRadius + ty * outerRadius
                        val dxOut = cx + nx * outerRadius - tx * (halfEdge + outerRadius * 0.35f)
                        val dyOut = cy + ny * outerRadius - ty * (halfEdge + outerRadius * 0.35f)

                        val path = bladePaths[i]
                        path.reset()
                        path.moveTo(ax, ay)
                        path.lineTo(bx, by)
                        path.lineTo(cxOut, cyOut)
                        path.lineTo(dxOut, dyOut)
                        path.close()
                        drawPath(path = path, color = bladeColor)
                        drawLine(
                            color = bevelColor,
                            start = Offset(ax, ay),
                            end = Offset(bx, by),
                            strokeWidth = bevelWidth,
                        )
                    }
                }
                CaptureAnimationStyle.FLASH -> {
                    val intensity = flashAlpha.value.coerceIn(0f, 1f)
                    if (intensity <= 0.001f) return@clipRect
                    drawRect(
                        color = Color.White.copy(alpha = 0.88f * intensity),
                        topLeft = Offset(rect.left, rect.top),
                        size = androidx.compose.ui.geometry.Size(rect.width, rect.height),
                    )
                    val glowStroke = 4.dp.toPx()
                    val glowInset = glowStroke * 0.5f
                    drawRect(
                        color = Color.White.copy(alpha = intensity),
                        topLeft = Offset(rect.left + glowInset, rect.top + glowInset),
                        size = androidx.compose.ui.geometry.Size(
                            (rect.width - glowStroke).coerceAtLeast(1f),
                            (rect.height - glowStroke).coerceAtLeast(1f),
                        ),
                        style = Stroke(width = glowStroke),
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveDocumentQuadOverlay(
    quad: NormalizedQuad?,
    frameAspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        // Mirror PreviewView.ScaleType.FIT_CENTER transform so overlay matches the exact full sensor frame
        val rect = computeFitCenterRect(size.width, size.height, frameAspectRatio)
        val drawW = rect.width
        val drawH = rect.height
        val offsetX = rect.left
        val offsetY = rect.top

        // High-contrast bright white sensor viewport border (outer perimeter flush with exact
        // FIT_CENTER camera frame bounds so all 4 edges stay razor-straight and unclipped even on
        // full-width portrait screens, backed by a dark contrast halo for bright paper).
        val whiteStrokePx = 2.dp.toPx()
        val haloStrokePx = 4.dp.toPx()
        val whiteInset = (whiteStrokePx * 0.5f).coerceAtLeast(1f)
        val frameLeft = offsetX + whiteInset
        val frameTop = offsetY + whiteInset
        val frameW = (drawW - whiteInset * 2f).coerceAtLeast(1f)
        val frameH = (drawH - whiteInset * 2f).coerceAtLeast(1f)

        drawRect(
            color = Color.Black.copy(alpha = 0.65f),
            topLeft = Offset(frameLeft, frameTop),
            size = androidx.compose.ui.geometry.Size(frameW, frameH),
            style = Stroke(width = haloStrokePx),
        )
        drawRect(
            color = Color.White.copy(alpha = 0.96f),
            topLeft = Offset(frameLeft, frameTop),
            size = androidx.compose.ui.geometry.Size(frameW, frameH),
            style = Stroke(width = whiteStrokePx),
        )

        // Crisp bright white corner L-anchors inset strictly flush with the outer white perimeter
        // so corners thicken purely inward with zero outward notch or edge clipping.
        val cornerLen = 18.dp.toPx().coerceAtMost(minOf(frameW, frameH) * 0.2f)
        val cornerStroke = 3.5.dp.toPx()
        val cornerInset = (cornerStroke * 0.5f).coerceAtLeast(whiteInset)
        val cLeft = offsetX + cornerInset
        val cTop = offsetY + cornerInset
        val cRight = (offsetX + drawW - cornerInset).coerceAtLeast(cLeft + 1f)
        val cBottom = (offsetY + drawH - cornerInset).coerceAtLeast(cTop + 1f)
        val corners = listOf(
            // Top-left
            Triple(Offset(cLeft, cTop + cornerLen), Offset(cLeft, cTop), Offset(cLeft + cornerLen, cTop)),
            // Top-right
            Triple(Offset(cRight - cornerLen, cTop), Offset(cRight, cTop), Offset(cRight, cTop + cornerLen)),
            // Bottom-right
            Triple(Offset(cRight, cBottom - cornerLen), Offset(cRight, cBottom), Offset(cRight - cornerLen, cBottom)),
            // Bottom-left
            Triple(Offset(cLeft + cornerLen, cBottom), Offset(cLeft, cBottom), Offset(cLeft, cBottom - cornerLen)),
        )
        for ((a, corner, b) in corners) {
            val tickPath = Path().apply {
                moveTo(a.x, a.y)
                lineTo(corner.x, corner.y)
                lineTo(b.x, b.y)
            }
            drawPath(
                path = tickPath,
                color = Color.White,
                style = Stroke(
                    width = cornerStroke,
                    cap = StrokeCap.Butt,
                    join = StrokeJoin.Miter,
                ),
            )
        }

        if (quad == null) return@Canvas

        val pts = quad.asList().map { p ->
            Offset(
                x = offsetX + p.x * drawW,
                y = offsetY + p.y * drawH,
            )
        }

        val path = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            lineTo(pts[1].x, pts[1].y)
            lineTo(pts[2].x, pts[2].y)
            lineTo(pts[3].x, pts[3].y)
            close()
        }

        drawPath(path = path, color = LiveQuadFillColor)
        drawPath(
            path = path,
            color = YapsColors.CandidateCyan,
            style = Stroke(
                width = 2.5.dp.toPx(),
                join = StrokeJoin.Round,
            ),
        )

        val dotRadius = 5.dp.toPx()
        for (pt in pts) {
            drawCircle(
                color = YapsColors.CandidateCyan,
                radius = dotRadius,
                center = pt,
            )
        }
    }
}

@Composable
private fun ScannerTopHudBar(
    torchMode: TorchMode,
    continuousEnabled: Boolean,
    isRescanMode: Boolean,
    onClose: () -> Unit,
    onSelectTorchMode: (TorchMode) -> Unit,
    onToggleContinuous: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val topScrim = Brush.verticalGradient(
        colors = listOf(
            YapsColors.StudioCanvas.copy(alpha = 0.82f),
            YapsColors.StudioCanvas.copy(alpha = 0.35f),
            Color.Transparent,
        ),
    )

    Row(
        modifier = modifier
            .background(topScrim)
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Close Scanner Button (36dp circle)
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(YapsColors.StudioCanvas.copy(alpha = 0.72f))
                .border(1.dp, YapsColors.StudioBorder, CircleShape)
                .clickable(role = Role.Button, onClick = onClose)
                .testTag("scanner_close_btn"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close scanner",
                tint = YapsColors.OnStudio,
                modifier = Modifier.size(18.dp),
            )
        }

        // 4-Mode Flash/Torch Segmented Pill (Auto | Flash | Off | Torch)
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(YapsColors.StudioCanvas.copy(alpha = 0.82f))
                .border(1.dp, YapsColors.StudioBorder, CircleShape)
                .padding(2.dp)
                .testTag("scanner_torch_pill"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            TorchMode.entries.forEach { mode ->
                val isSelected = torchMode == mode
                val isTorchActive = isSelected && mode == TorchMode.TORCH_FULL
                val bgColor = when {
                    isTorchActive -> YapsColors.Warning
                    isSelected -> YapsColors.StudioElevated
                    else -> Color.Transparent
                }
                val contentColor = when {
                    isTorchActive -> YapsColors.OnWarning
                    isSelected -> YapsColors.OnStudio
                    else -> YapsColors.StudioMuted
                }

                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(bgColor)
                        .clickable(role = Role.RadioButton) { onSelectTorchMode(mode) }
                        .padding(
                            horizontal = if (mode == TorchMode.TORCH_FULL) 9.dp else 7.dp,
                            vertical = 5.dp,
                        )
                        .semantics {
                            selected = isSelected
                            contentDescription = "Flash mode ${mode.label}"
                        }
                        .testTag("scanner_torch_${mode.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (mode == TorchMode.TORCH_FULL) {
                        Icon(
                            imageVector = Icons.Filled.FlashlightOn,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    Text(
                        text = mode.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor,
                        maxLines = 1,
                    )
                }
            }
        }

        // Continuous Scanning Indicator Pill (or static Re-scan badge during single-page Re-scan)
        if (isRescanMode) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.72f))
                    .border(1.dp, YapsColors.Primary.copy(alpha = 0.65f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(YapsColors.Primary),
                )
                Text(
                    text = "Re-scan",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.OnStudio,
                    maxLines = 1,
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.72f))
                    .border(1.dp, YapsColors.StudioBorder, CircleShape)
                    .clickable(role = Role.Button, onClick = onToggleContinuous)
                    .padding(horizontal = 8.dp, vertical = 5.dp)
                    .testTag("scanner_continuous_pill"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (continuousEnabled) YapsColors.CandidateCyan else YapsColors.StudioMuted,
                        ),
                )
                Text(
                    text = if (continuousEnabled) "Continuous" else "Single",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.OnStudio,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ScannerBottomDock(
    capturedCount: Int,
    lastThumbnailFile: File?,
    isCapturing: Boolean,
    isStabilizing: Boolean,
    stabilizingProgress: Float,
    isImporting: Boolean,
    isBusyExiting: Boolean,
    isRescanMode: Boolean,
    onImportClick: () -> Unit,
    onShutterClick: () -> Unit,
    onDoneClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bottomScrim = Brush.verticalGradient(
        colors = listOf(
            Color.Transparent,
            YapsColors.StudioCanvas.copy(alpha = 0.85f),
            YapsColors.StudioCanvas,
        ),
    )

    val shutterInteraction = remember { MutableInteractionSource() }
    val isShutterPressed by shutterInteraction.collectIsPressedAsState()
    val shutterScale by animateFloatAsState(
        targetValue = if (isShutterPressed || isCapturing) 0.91f else 1f,
        animationSpec = tween(durationMillis = 100),
        label = "shutterScale",
    )

    Box(
        modifier = modifier
            .background(bottomScrim)
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 22.dp),
    ) {
        // Left: Gallery Import Shortcut (48dp circle)
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(48.dp)
                .clip(CircleShape)
                .background(YapsColors.StudioElevated.copy(alpha = 0.92f))
                .border(1.dp, YapsColors.StudioBorder, CircleShape)
                .clickable(
                    enabled = !isImporting && !isBusyExiting,
                    role = Role.Button,
                    onClick = onImportClick,
                )
                .testTag("scanner_import_btn"),
            contentAlignment = Alignment.Center,
        ) {
            if (isImporting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = YapsColors.Primary,
                )
            } else {
                Icon(
                    imageVector = Icons.Outlined.PhotoLibrary,
                    contentDescription = "Import from gallery",
                    tint = YapsColors.OnStudio,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        // Center: Large Ergonomic 84dp Circular Shutter Button (dead-centered on screen!)
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(84.dp)
                .scale(shutterScale)
                .clip(CircleShape)
                .border(
                    width = 3.dp,
                    color = if (isCapturing) YapsColors.CandidateCyan else YapsColors.OnStudio,
                    shape = CircleShape,
                )
                .clickable(
                    interactionSource = shutterInteraction,
                    indication = null,
                    enabled = !isCapturing && !isBusyExiting,
                    role = Role.Button,
                    onClick = onShutterClick,
                )
                .padding(5.dp)
                .semantics { contentDescription = "Capture page" }
                .testTag("scanner_shutter_btn"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(
                        if (isCapturing) YapsColors.OnStudio.copy(alpha = 0.84f) else YapsColors.OnStudio,
                    ),
            )
            if (isStabilizing) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val stroke = 3.dp.toPx()
                    val inset = stroke * 0.5f
                    drawArc(
                        color = YapsColors.CandidateCyan,
                        startAngle = -90f,
                        sweepAngle = 360f * stabilizingProgress.coerceIn(0f, 1f),
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = androidx.compose.ui.geometry.Size(
                            (size.width - stroke).coerceAtLeast(1f),
                            (size.height - stroke).coerceAtLeast(1f),
                        ),
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }
        }

        // Right: Captured Stack Thumbnail + Count Badge + 44dp Periwinkle Done Arrow (hidden in Re-scan mode)
        if (!isRescanMode) {
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 40.dp, height = 48.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(YapsColors.StudioElevated)
                        .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(4.dp))
                        .clickable(enabled = capturedCount > 0 && !isBusyExiting, onClick = onDoneClick)
                        .testTag("scanner_stack_thumb"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (lastThumbnailFile != null && capturedCount > 0) {
                        AsyncImage(
                            model = lastThumbnailFile,
                            contentDescription = "Captured page $capturedCount",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.Description,
                            contentDescription = null,
                            tint = YapsColors.StudioMuted.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    if (capturedCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(2.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(YapsColors.StudioCanvas.copy(alpha = 0.90f))
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = capturedCount.toString(),
                                style = LocalYapsMono.current.monoSm,
                                color = YapsColors.OnStudio,
                                modifier = Modifier.testTag("scanner_capture_count"),
                            )
                        }
                    }
                }

                // 44dp Periwinkle Done Arrow Button
                val doneEnabled = capturedCount > 0 && !isBusyExiting
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (doneEnabled) YapsColors.Primary else YapsColors.StudioElevated,
                        )
                        .border(
                            width = if (doneEnabled) 0.dp else 1.dp,
                            color = if (doneEnabled) Color.Transparent else YapsColors.StudioBorder,
                            shape = CircleShape,
                        )
                        .clickable(
                            enabled = doneEnabled,
                            role = Role.Button,
                            onClick = onDoneClick,
                        )
                        .testTag("scanner_done_btn"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = "Proceed to edit",
                        tint = if (doneEnabled) YapsColors.OnPrimary else YapsColors.StudioMuted,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerCameraFallbackPanel(
    permissionGranted: Boolean,
    errorDetail: String?,
    isCapturing: Boolean,
    onRequestPermission: () -> Unit,
    onImportImages: () -> Unit,
    onCaptureDemo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) { detectTapGestures {} },
        shape = RoundedCornerShape(8.dp),
        color = YapsColors.StudioElevated,
        border = BorderStroke(1.dp, YapsColors.StudioBorder),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioSurface)
                    .border(1.dp, YapsColors.StudioBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.CameraAlt,
                    contentDescription = null,
                    tint = YapsColors.CandidateCyan,
                    modifier = Modifier.size(24.dp),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = if (!permissionGranted) {
                    "Camera Permission Required"
                } else {
                    "Camera Viewfinder Unavailable"
                },
                style = MaterialTheme.typography.titleMedium,
                color = YapsColors.OnStudio,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = if (!permissionGranted) {
                    "Allow camera access to scan documents live, or import pages from storage."
                } else {
                    errorDetail ?: "No active camera sensor was detected on this device."
                },
                style = MaterialTheme.typography.bodySmall,
                color = YapsColors.StudioMuted,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(18.dp))

            if (!permissionGranted) {
                Button(
                    onClick = onRequestPermission,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanner_grant_permission_btn"),
                ) {
                    Text(
                        text = "Grant Camera Permission",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
            }

            if (BuildConfig.DEBUG) {
                OutlinedButton(
                    onClick = onCaptureDemo,
                    enabled = !isCapturing,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, YapsColors.StudioBorder),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = YapsColors.OnStudio,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanner_demo_capture_btn"),
                ) {
                    if (isCapturing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = YapsColors.CandidateCyan,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = "Capture Demo Document",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                OutlinedButton(
                    onClick = onImportImages,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, YapsColors.StudioBorder),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = YapsColors.OnStudio,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Import from Storage",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}
