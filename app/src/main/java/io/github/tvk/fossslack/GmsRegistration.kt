package io.github.tvk.fossslack

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message as IpcMessage
import android.os.Messenger
import android.os.RemoteException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.SecureRandom

private const val GMS = "com.google.android.gms"
private const val SEND = "com.google.android.c2dm.permission.SEND"
private const val REQUEST = "com.google.iid.TOKEN_REQUEST"
private const val REGISTER = "com.google.android.c2dm.intent.REGISTER"
private const val RESPONSE = "com.google.android.c2dm.intent.REGISTRATION"
private val random = SecureRandom()

/** Ask the installed Play services or microG for a token for this Android application. */
internal class GmsRegistration(context: Context, private val sender: String) {
    private val app = context.applicationContext
    private class Provider(val uid: Int, val broadcast: Boolean, val service: Boolean)

    fun available(): Boolean = provider() != null

    @Suppress("DEPRECATION") // The int flag overloads and protectionLevel cover API 26+.
    private fun provider(): Provider? {
        if (!sender.matches(Regex("[1-9][0-9]{0,18}"))) return null
        val pm = app.packageManager
        return try {
            val info = pm.getApplicationInfo(GMS, 0)
            if (!info.enabled || pm.checkPermission(SEND, GMS) != PackageManager.PERMISSION_GRANTED) return null
            val permission = pm.getPermissionInfo(SEND, 0)
            if (permission.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE != PermissionInfo.PROTECTION_SIGNATURE ||
                pm.checkSignatures(permission.packageName, GMS) != PackageManager.SIGNATURE_MATCH
            ) return null
            val broadcast = pm.queryBroadcastReceivers(Intent(REQUEST).setPackage(GMS), 0)
                .any { it.activityInfo.exported }
            val service = pm.resolveService(Intent(REGISTER).setPackage(GMS), 0)?.serviceInfo?.exported == true
            if (broadcast || service) Provider(info.uid, broadcast, service) else null
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    suspend fun register(): String {
        val provider = provider() ?: throw IOException("Push provider unavailable")
        return withTimeoutOrNull(14_000) {
            // Some installations only expose the bound Messenger service. A provider
            // error is final. Only try the other transport if there was no usable reply.
            if (provider.broadcast) {
                val token = withTimeoutOrNull(if (provider.service) 7_000L else 14_000L) {
                    broadcast(GmsReply(provider.uid))
                }
                if (token != null) return@withTimeoutOrNull token
            }
            if (provider.service) bind(GmsReply(provider.uid)) else null
        } ?: throw IOException("No push registration response")
    }

    private fun parameters() = Bundle().apply {
        putString("sender", sender)
        putString("subtype", sender)
        putString("scope", "*")
    }

    private suspend fun broadcast(reply: GmsReply): String? {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = reply.broadcast(intent)
        }
        val identity = PendingIntent.getBroadcast(
            app, reply.id, Intent().setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            val filter = IntentFilter(RESPONSE).apply { addCategory(app.packageName) }
            ContextCompat.registerReceiver(app, receiver, filter, SEND, null, ContextCompat.RECEIVER_EXPORTED)
            try {
                val request = Intent(REQUEST).setPackage(GMS).putExtras(parameters())
                    .putExtra("app", identity)
                    .putExtra("kid", "|ID|${reply.id}|")
                    .putExtra("google.messenger", reply.messenger)
                app.sendBroadcast(request, SEND)
                return reply.result.await()
            } finally {
                app.unregisterReceiver(receiver)
            }
        } finally {
            reply.result.cancel()
            identity.cancel()
        }
    }

    private suspend fun bind(reply: GmsReply): String? {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (name.packageName != GMS || reply.result.isCompleted) return
                val request = IpcMessage.obtain().apply {
                    what = 1 // Two-way cloud messaging request.
                    arg1 = reply.id
                    replyTo = reply.messenger
                    data = Bundle().apply {
                        putString("pkg", app.packageName)
                        putBoolean("oneWay", false)
                        putBundle("data", parameters())
                    }
                }
                try {
                    Messenger(binder).send(request)
                } catch (_: RemoteException) {
                    reply.result.complete(null)
                } catch (_: SecurityException) {
                    reply.result.complete(null)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) { reply.result.complete(null) }
            override fun onBindingDied(name: ComponentName) { reply.result.complete(null) }
            override fun onNullBinding(name: ComponentName) { reply.result.complete(null) }
        }
        val bound = app.bindService(Intent(REGISTER).setPackage(GMS), connection, Context.BIND_AUTO_CREATE)
        try {
            return if (bound) reply.result.await() else null
        } finally {
            reply.result.cancel()
            app.unbindService(connection)
        }
    }
}

/** A fresh callback for each request. Never accept an untagged result on a shared receiver. */
internal class GmsReply(private val uid: Int) {
    val id = random.nextInt(Int.MAX_VALUE) + 1
    val result = CompletableDeferred<String?>()
    val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid == uid && !result.isCompleted) {
            val intent = message.obj as? Intent
            if (intent?.action == RESPONSE && (message.arg1 == 0 || message.arg1 == id)) {
                // microG may omit the kid on its private Messenger reply.
                accept(direct = true) { intent.extras }
            } else if (message.obj == null && message.arg1 == id) {
                accept(direct = true) { message.data.getBundle("data") }
            }
        }
        true
    })

    fun broadcast(intent: Intent) {
        if (intent.action == RESPONSE) accept(direct = false) { intent.extras }
    }

    private inline fun accept(direct: Boolean, extras: () -> Bundle?) {
        try {
            val data = extras() ?: return
            val reply = gmsRegistrationResult(
                id, data.getString("registration_id"), data.getString("error"), direct,
            ) ?: return
            reply.fold({ result.complete(it) }, { result.completeExceptionally(it) })
        } catch (_: BadParcelableException) {
            // Older versions can include private GMS parcelables. Try the bound service.
            if (direct) result.complete(null)
        }
    }
}

internal fun gmsRegistrationResult(id: Int, token: String?, error: String?, direct: Boolean): Result<String>? {
    val raw = error ?: token ?: return null
    val prefix = "|ID|$id|"
    val value = when {
        raw.startsWith(prefix) -> raw.substring(prefix.length).removePrefix(":")
        direct && !raw.startsWith('|') -> raw
        else -> return null
    }
    if (error != null || value.length !in 1..4096 || value.any { it !in '!'..'~' || it == '|' }) {
        // Never propagate provider data, including tokens, into logs or exception messages.
        return Result.failure(IOException("Push registration failed"))
    }
    return Result.success(value)
}
