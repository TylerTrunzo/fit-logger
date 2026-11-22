package com.fitlogger.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Relaunches the app in a fresh process and ends this one, so every singleton (database, store, caches) starts over.
 * Used after a restore swap and after a damaged database was set aside. Exits even if the relaunch is refused: the
 * caller has already made this process's database unusable.
 */
internal fun restartApp(context: Context, why: String): Nothing {
    val ctx = context.applicationContext
    val intent = Intent.makeRestartActivityTask(ComponentName(ctx, MainActivity::class.java))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    runCatching { ctx.startActivity(intent) }.onFailure { Log.w("FitLogger", "relaunch after $why failed", it) }
    Runtime.getRuntime().exit(0)
    throw IllegalStateException("exit returned")
}
