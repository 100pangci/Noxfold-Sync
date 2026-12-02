package com.nutomic.syncthingandroid.util

import android.content.Context
import android.content.SharedPreferences

/**
 * Minimal drop-in replacement for `androidx.preference.PreferenceManager`.
 *
 * The app only used `getDefaultSharedPreferences()`, so keeping this tiny helper lets us
 * drop the whole `androidx.preference` dependency (and the AppCompat/Fragment/RecyclerView
 * libraries it pulls in transitively). The file name and mode match AndroidX exactly, so
 * existing preferences are read without any migration.
 */
object PreferenceManager {
    fun getDefaultSharedPreferences(context: Context): SharedPreferences =
        context.getSharedPreferences(
            context.packageName + "_preferences",
            Context.MODE_PRIVATE,
        )
}
