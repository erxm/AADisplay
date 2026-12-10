package io.github.nitsuya.aa.display.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.R

object CoreBroadcastReceiver : BroadcastReceiver() {
    const val TAG = "AADisplay_CoreBroadcastReceiver"
    override fun onReceive(context: Context, intent: Intent) {
        TipUtil.showToast(context.getString(R.string.event_toast_fmt, intent.action))
    }
}