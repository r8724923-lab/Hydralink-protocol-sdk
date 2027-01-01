package io.hydralink.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class GuardBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED ||
            !HydraLinkGuardService.isEnabled(context)
        ) {
            return
        }
        try {
            val serviceIntent = Intent(context, HydraLinkGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not restart the opted-in network guard after boot.", error)
        }
    }

    private companion object {
        const val TAG = "GuardBootReceiver"
    }
}
