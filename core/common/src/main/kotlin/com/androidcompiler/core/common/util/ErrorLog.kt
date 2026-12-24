package com.androidcompiler.core.common.util

import java.util.concurrent.CancellationException

/**
 * Lets the library modules put a handled error in the app's crash and error log (AppLog, which lives in :app).
 * The app sets [sink] at start; without it a call does nothing. Constant words only: no file names, paths or
 * build output.
 */
object ErrorLog {
    @Volatile
    var sink: ((tag: String, message: String, throwable: Throwable?) -> Unit)? = null

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable is CancellationException) return // the user left or stopped it: not an error
        sink?.invoke(tag, message, throwable)
    }
}
