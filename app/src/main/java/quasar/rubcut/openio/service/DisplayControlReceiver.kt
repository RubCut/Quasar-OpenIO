package quasar.rubcut.openio.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Explicit broadcasts are forwarded into the existing foreground service. */
class DisplayControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in DisplayIntents.actions) return
        try {
            context.startForegroundService(Intent(context, QuasarService::class.java)
                .setAction(intent.action).apply { intent.extras?.let { putExtras(it) } })
        } catch (error: Exception) {
            Log.w("OpenIODisplayApi", "cannot deliver display request", error)
        }
    }
}

object DisplayIntents {
    const val ACQUIRE = "quasar.rubcut.openio.action.ACQUIRE_DISPLAY"
    const val RELEASE = "quasar.rubcut.openio.action.RELEASE_DISPLAY"
    const val QUERY = "quasar.rubcut.openio.action.QUERY_DISPLAY"
    const val RESULT = "quasar.rubcut.openio.action.DISPLAY_RESULT"
    const val OWNER = "owner"
    const val OWNER_LIFETIME = "owner_lifetime"
    const val TOKEN = "session_token"
    const val REPLY = "reply"
    const val REQUEST_ID = "request_id"
    val actions = setOf(ACQUIRE, RELEASE, QUERY)
}
