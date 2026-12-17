package io.github.mathumaker.yaps.ui.scanner

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.TorchMode

data class TorchApplyResult(
    val applied: Boolean,
    val maxStrengthLevel: Int = 1,
)

/**
 * Manages YAPS's 4-mode flash/torch control (Auto / Flash / Off / Max-Strength Torch)
 * using CameraX + Camera2Interop, plus Android 13+ (API 33+) maximum torch strength probing
 * and Camera2 lens/sensor intrinsics extraction for projective aspect-ratio recovery.
 */
object TorchStrengthHelper {

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyTorchMode(
        context: Context,
        camera: Camera?,
        imageCapture: ImageCapture?,
        mode: TorchMode,
    ): TorchApplyResult {
        imageCapture?.flashMode = when (mode) {
            TorchMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            TorchMode.FLASH -> ImageCapture.FLASH_MODE_ON
            TorchMode.OFF -> ImageCapture.FLASH_MODE_OFF
            TorchMode.TORCH_FULL -> ImageCapture.FLASH_MODE_OFF
        }

        if (camera == null) {
            return TorchApplyResult(applied = false, maxStrengthLevel = 1)
        }

        val hasFlash = runCatching { camera.cameraInfo.hasFlashUnit() }.getOrDefault(false)
        if (!hasFlash) {
            return TorchApplyResult(applied = false, maxStrengthLevel = 1)
        }

        return when (mode) {
            TorchMode.TORCH_FULL -> enableMaxStrengthTorch(context, camera)
            TorchMode.AUTO,
            TorchMode.FLASH,
            TorchMode.OFF,
            -> {
                disableTorch(camera)
                TorchApplyResult(applied = true, maxStrengthLevel = 1)
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun enableMaxStrengthTorch(
        context: Context,
        camera: Camera,
    ): TorchApplyResult {
        var maxLevel = 1

        // 1. Always engage CameraX session torch first so the active preview/capture stream keeps LED on.
        runCatching { camera.cameraControl.enableTorch(true) }

        // 2. Reinforce steady continuous torch via Camera2Interop CaptureRequestOptions.
        runCatching {
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CameraMetadata.CONTROL_AE_MODE_ON,
                )
                .setCaptureRequestOption(
                    CaptureRequest.FLASH_MODE,
                    CameraMetadata.FLASH_MODE_TORCH,
                )
                .build()
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(options)
        }

        // 3. On Android 13+ (API 33+), probe FLASH_INFO_STRENGTH_MAXIMUM_LEVEL and request max strength.
        //    When CameraX holds an active CameraDevice, turnOnTorchWithStrengthLevel may throw
        //    CameraAccessException(CAMERA_IN_USE); we catch safely and keep CameraX enableTorch(true) active.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                val cameraId = Camera2CameraInfo.from(camera.cameraInfo).cameraId
                if (cameraManager != null && cameraId.isNotBlank()) {
                    val chars = cameraManager.getCameraCharacteristics(cameraId)
                    maxLevel = chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                    if (maxLevel > 1) {
                        runCatching {
                            cameraManager.turnOnTorchWithStrengthLevel(cameraId, maxLevel)
                        }.onFailure {
                            // Fallback cleanly to CameraX torch when CameraX exclusively owns the camera HAL.
                            runCatching { camera.cameraControl.enableTorch(true) }
                        }
                    }
                }
            }
        }

        return TorchApplyResult(applied = true, maxStrengthLevel = maxLevel)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun disableTorch(camera: Camera?) {
        if (camera == null) return
        runCatching {
            Camera2CameraControl.from(camera.cameraControl).clearCaptureRequestOptions()
        }
        runCatching {
            if (camera.cameraInfo.hasFlashUnit()) {
                camera.cameraControl.enableTorch(false)
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun extractCameraIntrinsics(camera: Camera?): CameraIntrinsics? {
        if (camera == null) return null
        return runCatching {
            val c2Info = Camera2CameraInfo.from(camera.cameraInfo)
            val focalLengths = c2Info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
            )
            val sensorSize = c2Info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE,
            )
            val minFocus = c2Info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE,
            ) ?: 0f

            val focalMm = focalLengths?.firstOrNull() ?: 0f
            val sensorW = sensorSize?.width ?: 0f
            val sensorH = sensorSize?.height ?: 0f
            if (focalMm > 0f && sensorW > 0f && sensorH > 0f) {
                CameraIntrinsics(
                    focalLengthMm = focalMm,
                    sensorWidthMm = sensorW,
                    sensorHeightMm = sensorH,
                    focusDistanceDiopters = minFocus,
                )
            } else {
                null
            }
        }.getOrNull()
    }
}
