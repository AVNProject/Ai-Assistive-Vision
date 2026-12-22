package avn.app.sos

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.telephony.SmsManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * WS21-06: `SmsManager` with a "sent" PendingIntent per part. The first failing part decides the result. The
 * receiver is registered only for the length of one send and is never exported.
 */
class PlatformSmsTransport(private val context: Context) : SmsTransport {
    override fun hasPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    override suspend fun send(to: String, text: String): Int {
        val sms = context.getSystemService(SmsManager::class.java) ?: return SmsResultCodes.GENERIC_FAILURE
        val parts = sms.divideMessage(text)
        val action = "avn.sos.SMS_SENT." + UUID.randomUUID()
        val done = CompletableDeferred<Int>()
        val remaining = AtomicInteger(parts.size)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK) {
                    done.complete(resultCode)
                } else if (remaining.decrementAndGet() == 0) {
                    done.complete(SmsResultCodes.OK)
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val sentIntents = ArrayList(
                parts.indices.map { index ->
                    PendingIntent.getBroadcast(
                        context,
                        index,
                        Intent(action).setPackage(context.packageName),
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                    )
                }
            )
            withContext(Dispatchers.Main) { sms.sendMultipartTextMessage(to, null, parts, sentIntents, null) }
            return done.await()
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
