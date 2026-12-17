package android.util

/** Warnings and errors go to stderr; verbose/debug/info are dropped unless -Dyaps.log=debug. */
object Log {
    private val debug = System.getProperty("yaps.log") == "debug"
    private fun out(level: String, tag: String?, msg: String?, tr: Throwable? = null): Int {
        System.err.println("$level/$tag: $msg")
        tr?.printStackTrace()
        return 0
    }

    @JvmStatic fun v(tag: String?, msg: String): Int = if (debug) out("V", tag, msg) else 0
    @JvmStatic fun d(tag: String?, msg: String): Int = if (debug) out("D", tag, msg) else 0
    @JvmStatic fun d(tag: String?, msg: String, tr: Throwable?): Int = if (debug) out("D", tag, msg, tr) else 0
    @JvmStatic fun i(tag: String?, msg: String): Int = if (debug) out("I", tag, msg) else 0
    @JvmStatic fun i(tag: String?, msg: String, tr: Throwable?): Int = if (debug) out("I", tag, msg, tr) else 0
    @JvmStatic fun w(tag: String?, msg: String): Int = out("W", tag, msg)
    @JvmStatic fun w(tag: String?, msg: String?, tr: Throwable?): Int = out("W", tag, msg, tr)
    @JvmStatic fun w(tag: String?, tr: Throwable?): Int = out("W", tag, tr?.message, tr)
    @JvmStatic fun e(tag: String?, msg: String): Int = out("E", tag, msg)
    @JvmStatic fun e(tag: String?, msg: String?, tr: Throwable?): Int = out("E", tag, msg, tr)
}
