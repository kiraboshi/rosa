package com.mobiinfer.demo.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Asks Android for permissions on the agent's behalf while no chat screen is
 * in front, as for a run started from the assistant bubble. A transparent
 * Activity is needed for the system's own dialog; it finishes as soon as the
 * user has answered. Only this app calls it, and only from the process.
 */
class AgentPermissionActivity : ComponentActivity() {

    private val request =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            reply?.invoke(grants)
            reply = null
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // Asked again after a recreation: the question ended with the first instance.
            finish()
            return
        }
        val permissions: Array<String> = intent.getStringArrayExtra(EXTRA_PERMISSIONS) ?: emptyArray()
        if (permissions.isEmpty() || reply == null) {
            finish()
            return
        }
        request.launch(permissions)
    }

    override fun onDestroy() {
        // Gone without an answer, such as the user leaving with the dialog up.
        reply?.invoke(null)
        reply = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PERMISSIONS = "permissions"

        @Volatile
        private var reply: ((Map<String, Boolean>?) -> Unit)? = null

        /** True when every permission was granted; false when the user said no or never answered. */
        suspend fun request(context: Context, permissions: Array<String>): Boolean {
            val wanted = permissions.filter { it.isNotBlank() }.toTypedArray()
            if (wanted.isEmpty()) return true
            return withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { continuation ->
                    reply = { grants -> reply = null; continuation.resume(grants?.let { answers -> wanted.all { answers[it] == true } } ?: false) }
                    continuation.invokeOnCancellation { reply = null }
                    try {
                        context.startActivity(
                            Intent(context, AgentPermissionActivity::class.java)
                                .putExtra(EXTRA_PERMISSIONS, wanted)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                        )
                    } catch (e: Exception) {
                        reply = null
                        continuation.resume(false)
                    }
                }
            }
        }
    }
}
