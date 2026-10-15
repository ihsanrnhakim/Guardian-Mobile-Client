package id.irnhakim.guardian.core.services

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*
import com.google.android.gms.location.LocationRequest as GmsLocationRequest
import dagger.hilt.android.AndroidEntryPoint
import id.irnhakim.guardian.data.local.GuardianPreferences
import id.irnhakim.guardian.data.remote.api.GuardianApi
import id.irnhakim.guardian.data.remote.dto.LocationRequest as LocationDto
import kotlinx.coroutines.*
import javax.inject.Inject

import id.irnhakim.guardian.core.receivers.AppInstallReceiver
import android.os.Build

@AndroidEntryPoint
class LocationForegroundService : Service() {

    @Inject lateinit var api: GuardianApi
    @Inject lateinit var preferences: GuardianPreferences

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var appInstallReceiver: AppInstallReceiver? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { location ->
                serviceScope.launch {
                    sendLocation(location)
                }
            }
        }
    }

    private var socketManager: GuardianSocketManager? = null

    fun syncPermissions() {
        socketManager?.syncPermissions()
    }

    fun requestImmediateLocation() {
        try {
            // Pastikan GPS aktif. Jika mati, sistem akan mencoba menyalakannya secara otomatis
            id.irnhakim.guardian.core.utils.GpsAutoEnabler.ensureGpsEnabled(this)

            val currentRequest = CurrentLocationRequest.Builder()
                .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                .setMaxUpdateAgeMillis(5000)
                .build()

            fusedLocationClient.getCurrentLocation(currentRequest, null).addOnSuccessListener { location ->
                if (location != null) {
                    serviceScope.launch {
                        sendLocation(location)
                    }
                } else {
                    // Fallback to lastLocation if fresh location not yet acquired
                    fusedLocationClient.lastLocation.addOnSuccessListener { fallbackLoc ->
                        fallbackLoc?.let {
                            serviceScope.launch {
                                sendLocation(it)
                            }
                        }
                    }
                }
            }.addOnFailureListener {
                fusedLocationClient.lastLocation.addOnSuccessListener { fallbackLoc ->
                    fallbackLoc?.let {
                        serviceScope.launch {
                            sendLocation(it)
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            // Permission missing
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            android.util.Log.e("LocationService", "startForeground failed", e)
            stopSelf()
            return
        }
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        startLocationUpdates()

        // Register AppInstallReceiver dynamically
        appInstallReceiver = AppInstallReceiver(api, preferences)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(appInstallReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(appInstallReceiver, filter)
        }

        // Initialize Socket connection
        serviceScope.launch {
            val serverUrl = preferences.getServerUrlSync() ?: id.irnhakim.guardian.BuildConfig.API_BASE_URL
            val deviceId = preferences.getServerDeviceIdSync() ?: return@launch
            socketManager = GuardianSocketManager(this@LocationForegroundService, serverUrl, deviceId, preferences, api)
            socketManager?.connect()
        }
    }

    private fun startLocationUpdates() {
        val request = GmsLocationRequest.Builder(
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            30 * 60 * 1000L // 30 minutes
        )
            .setMinUpdateIntervalMillis(60 * 1000L)
            .setMinUpdateDistanceMeters(50f) // Diam di tempat tidak bangunkan radio GPS
            .setWaitForAccurateLocation(false)
            .build()

        try {
            fusedLocationClient.requestLocationUpdates(
                request, locationCallback, Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            stopSelf()
        }
    }

    private suspend fun sendLocation(location: android.location.Location) {
        val deviceId = preferences.getServerDeviceIdSync() ?: return
        try {
            api.submitLocation(
                deviceId,
                LocationDto(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    accuracy = location.accuracy,
                    altitude = location.altitude.takeIf { it != 0.0 },
                    speed = location.speed.takeIf { it > 0 },
                    bearing = location.bearing.takeIf { it > 0 },
                    provider = location.provider,
                )
            )
        } catch (e: Exception) {
            // Retry on next location update
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "guardian_location"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(channelId) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "Guardian Location",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Keeps Guardian location tracking active" }
            )
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Guardian Active")
            .setContentText("App Running In Background")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Ensure service restarts if task removed / swiped away from recents
        val restartIntent = Intent(applicationContext, LocationForegroundService::class.java)
        try {
            startForegroundService(restartIntent)
        } catch (e: Exception) {
            android.util.Log.e("LocationService", "Failed to restart onTaskRemoved", e)
        }
    }

    override fun onDestroy() {
        instance = null
        if (::fusedLocationClient.isInitialized) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        }
        socketManager?.disconnect()
        appInstallReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) {} }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 1001
        @Volatile
        private var instance: LocationForegroundService? = null

        fun getInstance(): LocationForegroundService? = instance

        fun requestImmediateLocationNow() {
            instance?.requestImmediateLocation()
        }

        fun syncPermissionsNow() {
            instance?.syncPermissions()
        }

        fun triggerSyncNow(target: String = "all") {
            instance?.socketManager?.triggerSync(target)
        }

        fun start(context: Context) {
            val hasLocation = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            if (!hasLocation) {
                android.util.Log.w("LocationService", "Skipping LocationForegroundService: location permission not granted")
                return
            }

            try {
                context.startForegroundService(Intent(context, LocationForegroundService::class.java))
            } catch (e: Exception) {
                android.util.Log.e("LocationService", "Failed to start service", e)
            }
        }

        fun stop(context: Context) {
            instance = null
            context.stopService(Intent(context, LocationForegroundService::class.java))
        }
    }
}
