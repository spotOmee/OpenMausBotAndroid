package com.openmausbot.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openmausbot.app.security.AndroidKeystoreVault

class AlwaysOnBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (AndroidKeystoreVault(context).getAlwaysOn()) {
                OmbServerService.ensureStarted(context)
            }
        }
    }
}
