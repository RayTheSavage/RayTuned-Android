package com.raytunes.perf

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Speed from the phone's GPS. Uses the GPS chip's own speed (Doppler), which is much steadier than
 * speed worked out from positions. Asks for readings as fast as the phone allows; most phones
 * give 1 per second, some give 5-10.
 */
class GpsSpeedSource(private val context: Context) {

    data class Reading(val sample: SpeedSample, val speedAccuracyMps: Float?, val satellites: Int?)

    private val lm get() = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var listener: LocationListener? = null
    private var executor: ExecutorService? = null

    fun isGpsOn(): Boolean = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Starts readings. Returns `true` if GPS updates were registered, or `false` if location
     * permission is missing or the GPS provider cannot be used.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(onReading: (Reading) -> Unit): Boolean {
        stop()
        if (!hasLocationPermission()) return false
        val l = object : LocationListener {
            override fun onLocationChanged(loc: Location) {
                if (!loc.hasSpeed()) return
                val acc = if (Build.VERSION.SDK_INT >= 26 && loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond else null
                val sats = loc.extras?.getInt("satellites", -1)?.takeIf { it >= 0 }
                onReading(Reading(SpeedSample(loc.elapsedRealtimeNanos / 1e6, loc.speed.toDouble()), acc, sats))
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                val exec = executor?.takeIf { !it.isShutdown }
                    ?: Executors.newSingleThreadExecutor().also { executor = it }
                val req = LocationRequest.Builder(100L)
                    .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                    .setMinUpdateIntervalMillis(0L)
                    .setMinUpdateDistanceMeters(0f)
                    .build()
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, req, exec, l)
            } else {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, l, Looper.getMainLooper())
            }
            listener = l
            true
        } catch (_: SecurityException) {
            listener = null
            false
        } catch (_: IllegalArgumentException) {
            listener = null
            false
        }
    }

    @Synchronized
    fun stop() {
        listener?.let { runCatching { lm.removeUpdates(it) } }
        listener = null
    }

    /** Stops GPS updates and shuts down the lazily-allocated executor. */
    @Synchronized
    fun close() {
        stop()
        executor?.shutdownNow()
        executor = null
    }
}
