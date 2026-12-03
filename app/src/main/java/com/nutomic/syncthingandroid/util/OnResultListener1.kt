package com.nutomic.syncthingandroid.util

/** Callback for an asynchronous single-value result. */
fun interface OnResultListener1<T> {
    fun onResult(t: T)
}
