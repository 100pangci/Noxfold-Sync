package com.nutomic.syncthingandroid.util

import android.util.Log

/** Writes [message] to logcat at verbose level only when verbose logging is enabled. */
fun logVerbose(tag: String, enabled: Boolean, message: String) {
    if (enabled) {
        Log.v(tag, message)
    }
}
