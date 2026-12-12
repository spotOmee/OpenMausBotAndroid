package com.openmausbot.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication

class PairingLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.dataString
        if (!uri.isNullOrBlank()) {
            OmbApplication.instance.pendingPairingLink = uri
        }
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }
}
