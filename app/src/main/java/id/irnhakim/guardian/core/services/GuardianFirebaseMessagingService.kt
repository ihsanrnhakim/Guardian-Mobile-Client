package id.irnhakim.guardian.core.services

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import id.irnhakim.guardian.core.workers.AppSyncWorker
import id.irnhakim.guardian.core.workers.BatteryWorker
import id.irnhakim.guardian.data.local.GuardianPreferences
import id.irnhakim.guardian.data.remote.api.GuardianApi
import id.irnhakim.guardian.data.remote.dto.UpdateDeviceRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class GuardianFirebaseMessagingService : FirebaseMessagingService() {

    @Inject lateinit var preferences: GuardianPreferences
    @Inject lateinit var api: GuardianApi

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(TAG, "New FCM Token received: $token")

        serviceScope.launch {
            try {
                // 1. Simpan token ke DataStore preferences
                preferences.saveFcmToken(token)

                // 2. Jika device sudah terdaftar di server, segera kirim update fcmToken
                val deviceId = preferences.getServerDeviceIdSync()
                if (!deviceId.isNullOrEmpty()) {
                    val response = api.updateDevice(
                        deviceId = deviceId,
                        request = UpdateDeviceRequest(fcmToken = token)
                    )
                    if (response.isSuccessful) {
                        Log.d(TAG, "FCM Token successfully synced to backend for device: $deviceId")
                    } else {
                        Log.w(TAG, "Failed to sync FCM Token to backend, response code: ${response.code()}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving/syncing new FCM Token", e)
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        // Remote message data-only payload
        val data = remoteMessage.data
        Log.d(TAG, "FCM message received with data: $data")

        if (data.isEmpty()) return

        val action = data["action"] ?: "ACTION_WAKE_SYNC"
        val target = data["target"] ?: when (action) {
            "ACTION_FORCE_BATTERY" -> "battery"
            "ACTION_FORCE_LOCATION" -> "location"
            "ACTION_FORCE_APPS" -> "apps"
            else -> "all"
        }

        // Acquire temporary WakeLock (max 30 detik) agar CPU tetap hidup saat deep doze
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Guardian:FcmWakeLock"
        )

        try {
            wakeLock?.acquire(30 * 1000L)
            Log.d(TAG, "Acquired WakeLock for FCM remote wake-up ($action, target: $target)")

            // 1. Pastikan ForegroundService aktif untuk memastikan koneksi WebSocket & GPS aktif
            LocationForegroundService.start(applicationContext)

            // 2. Trigger sinkronisasi langsung sesuai target aksi
            serviceScope.launch {
                try {
                    // Trigger immediate location jika aksi adalah lokasi atau all
                    if (target == "all" || target == "location") {
                        LocationForegroundService.requestImmediateLocationNow()
                    }

                    // Trigger direct sync ke WebSocket manager atau OneTime work
                    val service = LocationForegroundService.getInstance()
                    if (service != null) {
                        LocationForegroundService.triggerSyncNow(target)
                    } else {
                        // Fallback ke OneTimeWorkRequest jika service sedang starting
                        val workManager = WorkManager.getInstance(applicationContext)
                        if (target == "all" || target == "battery") {
                            workManager.enqueue(OneTimeWorkRequestBuilder<BatteryWorker>().build())
                        }
                        if (target == "all" || target == "apps" || target == "usage") {
                            workManager.enqueue(OneTimeWorkRequestBuilder<AppSyncWorker>().build())
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error executing FCM remote sync tasks", e)
                } finally {
                    try {
                        if (wakeLock?.isHeld == true) {
                            wakeLock.release()
                            Log.d(TAG, "WakeLock released safely")
                        }
                    } catch (e: Exception) {
                        // Ignore
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire WakeLock or process FCM message", e)
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (ignored: Exception) {}
        }
    }

    companion object {
        private const val TAG = "GuardianFCM"
    }
}
