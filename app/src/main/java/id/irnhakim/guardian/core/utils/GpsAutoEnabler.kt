package id.irnhakim.guardian.core.utils

import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import id.irnhakim.guardian.core.services.GuardianAccessibilityService

object GpsAutoEnabler {

    private const val TAG = "GpsAutoEnabler"

    /**
     * Mengecek apakah GPS / Layanan Lokasi sedang aktif.
     */
    fun isLocationEnabled(context: Context): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    /**
     * Memastikan GPS aktif.
     * 1. Cek apakah sudah aktif. Jika ya, return true.
     * 2. Coba nyalakan secara silent lewat WRITE_SECURE_SETTINGS (jika di-grant via ADB).
     * 3. Jika belum aktif, minta bantuan GuardianAccessibilityService untuk membuka settings
     *    dan menekan switch GPS secara otomatis dalam hitungan milidetik lalu kembali.
     */
    fun ensureGpsEnabled(context: Context): Boolean {
        if (isLocationEnabled(context)) {
            Log.d(TAG, "Location is already enabled.")
            return true
        }

        Log.w(TAG, "Location is DISABLED! Attempting to enable GPS automatically...")

        // Strategi 1: Coba silent via WRITE_SECURE_SETTINGS (jika sudah di-grant via ADB)
        if (tryEnableGpsSilently(context)) {
            Log.d(TAG, "Successfully enabled GPS silently via secure settings.")
            return true
        }

        // Strategi 2: Otomatisasi via AccessibilityService
        val accessibilityService = GuardianAccessibilityService.getInstance()
        if (accessibilityService != null) {
            Log.d(TAG, "Requesting GuardianAccessibilityService to automate GPS switch.")
            accessibilityService.startAutoEnableGpsFlow()
            return false // Akan aktif beberapa saat lagi setelah UI automation selesai
        } else {
            Log.w(TAG, "GuardianAccessibilityService is not running. Opening location settings as fallback.")
            try {
                val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch location settings intent", e)
            }
            return false
        }
    }

    /**
     * Menghidupkan GPS di background menggunakan Settings.Secure.
     * Berhasil jika aplikasi memegang izin WRITE_SECURE_SETTINGS.
     */
    private fun tryEnableGpsSilently(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val success = Settings.Secure.putInt(
                    context.contentResolver,
                    "location_mode",
                    3 // LOCATION_MODE_HIGH_ACCURACY
                )
                success && isLocationEnabled(context)
            } else {
                @Suppress("DEPRECATION")
                val success = Settings.Secure.putInt(
                    context.contentResolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
                )
                success && isLocationEnabled(context)
            }
        } catch (e: SecurityException) {
            Log.d(TAG, "WRITE_SECURE_SETTINGS permission not granted: ${e.message}")
            false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error trying silent GPS enable", e)
            false
        }
    }
}
