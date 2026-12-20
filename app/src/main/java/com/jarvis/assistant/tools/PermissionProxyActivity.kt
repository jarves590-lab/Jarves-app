package com.jarvis.assistant.tools

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Translucent proxy activity used to request runtime permissions from background tool calls.
 */
class PermissionProxyActivity : Activity() {

    private var requestId: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
        val permissions = intent.getStringArrayExtra(EXTRA_PERMISSIONS)
        if (requestId == -1 || permissions.isNullOrEmpty()) {
            finish()
            return
        }
        ActivityCompat.requestPermissions(this, permissions, REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all {
            it == PackageManager.PERMISSION_GRANTED
        }
        pendingRequests.remove(requestId)?.complete(granted)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (requestId != -1) {
            pendingRequests.remove(requestId)?.complete(false)
        }
    }

    companion object {
        private const val EXTRA_REQUEST_ID = "request_id"
        private const val EXTRA_PERMISSIONS = "permissions"
        private const val REQUEST_CODE = 4201

        private val nextId = AtomicInteger(1)
        private val pendingRequests = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
        private val mutex = Mutex()

        suspend fun ensurePermissions(context: Context, permissions: Array<String>): Boolean {
            val missing = permissions.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) return true

            return mutex.withLock {
                val id = nextId.getAndIncrement()
                val deferred = CompletableDeferred<Boolean>()
                pendingRequests[id] = deferred

                val intent = Intent(context, PermissionProxyActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(EXTRA_REQUEST_ID, id)
                    putExtra(EXTRA_PERMISSIONS, missing.toTypedArray())
                }
                try {
                    val launched = runCatching {
                        context.startActivity(intent)
                        true
                    }.getOrDefault(false)
                    if (!launched) return@withLock false
                    withTimeoutOrNull(7_000L) { deferred.await() } ?: false
                } finally {
                    pendingRequests.remove(id)
                }
            }
        }
    }
}
