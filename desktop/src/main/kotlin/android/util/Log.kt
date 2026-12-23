package android.util

/** Substituto do Log do Android na versão Windows: escreve no console (stderr). */
object Log {
    @JvmStatic fun d(tag: String, msg: String): Int = write("D", tag, msg)
    @JvmStatic fun i(tag: String, msg: String): Int = write("I", tag, msg)
    @JvmStatic fun w(tag: String, msg: String): Int = write("W", tag, msg)
    @JvmStatic fun w(tag: String, msg: String, tr: Throwable?): Int = write("W", tag, "$msg ${tr ?: ""}")
    @JvmStatic fun e(tag: String, msg: String): Int = write("E", tag, msg)
    @JvmStatic fun e(tag: String, msg: String, tr: Throwable?): Int = write("E", tag, "$msg ${tr ?: ""}")

    private fun write(level: String, tag: String, msg: String): Int {
        System.err.println("$level/$tag: $msg")
        return 0
    }
}
