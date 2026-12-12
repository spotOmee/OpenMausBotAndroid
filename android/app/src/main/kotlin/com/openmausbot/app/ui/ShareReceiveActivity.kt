package com.openmausbot.app.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.openmausbot.app.MainActivity
import com.openmausbot.app.OmbApplication
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class ShareReceiveActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = OmbApplication.instance
        app.runtimeManager.sharedInboxDir.mkdirs()

        val collected = mutableListOf<String>()
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                intent.getStringExtra(Intent.EXTRA_TEXT)?.let { text ->
                    val txtFile = File(app.runtimeManager.sharedInboxDir, "shared-${UUID.randomUUID()}.txt")
                    txtFile.writeText(text)
                    collected.add(txtFile.absolutePath)
                }
                parcelableUri(intent, Intent.EXTRA_STREAM)?.let { uri ->
                    copyUriToInbox(uri)?.let { collected.add(it.absolutePath) }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                parcelableUriList(intent, Intent.EXTRA_STREAM).forEach { uri ->
                    copyUriToInbox(uri)?.let { collected.add(it.absolutePath) }
                }
            }
        }
        if (collected.isNotEmpty()) {
            app.pendingSharedPaths = collected
        }
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    @Suppress("DEPRECATION")
    private fun parcelableUri(intent: Intent, name: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(name, Uri::class.java)
        else intent.getParcelableExtra(name)

    @Suppress("DEPRECATION")
    private fun parcelableUriList(intent: Intent, name: String): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableArrayListExtra(name, Uri::class.java).orEmpty()
        else intent.getParcelableArrayListExtra(name) ?: emptyList()

    private fun copyUriToInbox(uri: Uri): File? {
        return runCatching {
            val outFile = File(OmbApplication.instance.runtimeManager.sharedInboxDir, "share-${UUID.randomUUID()}")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            }
            outFile
        }.getOrNull()
    }
}
