package org.opencv.android

/** Desktop OpenCV (org.openpnp:opencv) ships its own natives and loads them from the jar. */
object OpenCVLoader {
    @Volatile private var loaded = false

    @JvmStatic
    @Synchronized
    fun initLocal(): Boolean {
        if (!loaded) {
            nu.pattern.OpenCV.loadLocally()
            // Pages already run one per core; OpenCV's own Concurrency-Runtime workers on top of that
            // only oversubscribe the CPU. Its warps/blurs are per-pixel (no reductions), so the output
            // is identical with one thread. YAPS_OPENCV_THREADS overrides (0 = OpenCV's default).
            val threads = System.getenv("YAPS_OPENCV_THREADS")?.toIntOrNull() ?: 1
            if (threads > 0) org.opencv.core.Core.setNumThreads(threads)
            loaded = true
            // PerspectiveWarpEngine's quad pass on the GPU (bit-identical; YAPS_GPU_QUADWARP=0 disables).
            if (io.github.mathumaker.yaps.desktop.engine.QuadWarpGpu.available) {
                io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine.desktopQuadWarpHook =
                    io.github.mathumaker.yaps.desktop.engine.QuadWarpGpu
            }
        }
        return true
    }

    @JvmStatic fun initDebug(): Boolean = initLocal()
}
