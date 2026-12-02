package com.freshcheck.app.data.image

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log

/** Original exceptions/causes are debug diagnostics only, never user-facing failure text. */
internal fun scanFileDiagnostics(context: Context): (String, Throwable) -> Unit {
    val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    return { boundary, failure ->
        if (debug) Log.w("FreshCheckStorage", "$boundary failed", failure)
    }
}
