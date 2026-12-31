package dev.homedroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * GPS and live location tracker using Android's built-in [LocationManager] (no Play Services).
 * Exposes `/api/location`, `/api/location/start`, `/api/location/stop`, `/api/location/refresh`,
 * and `/api/location/clear` to the web dashboard.
 */
class LocationTracker(private val ctx: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val history = ArrayDeque<JSONObject>(MAX_HISTORY)

    @Volatile private var tracking = false
    @Volatile private var intervalSec = DEFAULT_INTERVAL_SEC
    @Volatile private var latest: JSONObject? = null
    @Volatile private var lastError: String? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            record(loc)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun handle(r: Request, seg: List<String>): Response = when {
        r.method == "GET" && seg.isEmpty() -> Response.json(snapshot())
        r.method == "POST" && seg == listOf("start") -> {
            val body = runCatching { r.json() }.getOrNull() ?: JSONObject()
            val sec = body.optInt("intervalSec", intervalSec).coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)
            startTracking(sec)
        }
        r.method == "POST" && seg == listOf("stop") -> {
            stopTracking()
            Response.json(snapshot())
        }
        r.method == "POST" && seg == listOf("refresh") -> refreshOnce()
        r.method == "POST" && seg == listOf("clear") -> {
            synchronized(lock) { history.clear() }
            Response.json(snapshot())
        }
        else -> Response.error(404, "No such location endpoint")
    }

    fun hasPermission(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun manager(): LocationManager? = ctx.getSystemService(LocationManager::class.java)

    @SuppressLint("MissingPermission")
    private fun startTracking(sec: Int): Response {
        if (!hasPermission()) {
            return Response.error(403, "Location permission is not granted on the phone")
        }
        val lm = manager() ?: return Response.error(503, "Location service unavailable")
        intervalSec = sec
        lastError = null
        mainHandler.post {
            try {
                lm.removeUpdates(listener)
                val providers = enabledProviders(lm)
                if (providers.isEmpty()) {
                    tracking = false
                    lastError = "No location providers enabled (enable GPS or Location on the phone)"
                    return@post
                }
                val minTimeMs = sec * 1000L
                for (p in providers) {
                    runCatching { lm.requestLocationUpdates(p, minTimeMs, 0f, listener, Looper.getMainLooper()) }
                }
                bestLastKnown(lm)?.let { record(it) }
                tracking = true
            } catch (e: SecurityException) {
                tracking = false
                lastError = "Location permission denied"
            } catch (e: Exception) {
                tracking = false
                lastError = e.message ?: "Could not start location tracking"
            }
        }
        // Seed immediately with last known fix so the UI does not wait for the first callback
        runCatching { bestLastKnown(lm)?.let { record(it) } }
        tracking = true
        return Response.json(snapshot())
    }

    private fun stopTracking() {
        tracking = false
        val lm = manager() ?: return
        mainHandler.post { runCatching { lm.removeUpdates(listener) } }
    }

    @SuppressLint("MissingPermission")
    private fun refreshOnce(): Response {
        if (!hasPermission()) {
            return Response.error(403, "Location permission is not granted on the phone")
        }
        val lm = manager() ?: return Response.error(503, "Location service unavailable")
        lastError = null
        val providers = enabledProviders(lm)
        if (providers.isEmpty()) {
            lastError = "No location providers enabled on the phone"
            return Response.json(snapshot())
        }
        runCatching { bestLastKnown(lm)?.let { record(it) } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val preferred = when {
                LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
                LocationManager.NETWORK_PROVIDER in providers -> LocationManager.NETWORK_PROVIDER
                else -> providers.first()
            }
            mainHandler.post {
                runCatching {
                    lm.getCurrentLocation(preferred, null, ctx.mainExecutor) { loc ->
                        if (loc != null) record(loc)
                    }
                }
            }
        }
        return Response.json(snapshot())
    }

    fun stop() {
        stopTracking()
    }

    private fun enabledProviders(lm: LocationManager): List<String> =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }

    @SuppressLint("MissingPermission")
    private fun bestLastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        return best
    }

    private fun record(loc: Location) {
        val entry = JSONObject()
            .put("lat", loc.latitude)
            .put("lon", loc.longitude)
            .put("accuracy", if (loc.hasAccuracy()) loc.accuracy.toDouble() else JSONObject.NULL)
            .put("altitude", if (loc.hasAltitude()) loc.altitude else JSONObject.NULL)
            .put("speed", if (loc.hasSpeed()) loc.speed.toDouble() else JSONObject.NULL)
            .put("bearing", if (loc.hasBearing()) loc.bearing.toDouble() else JSONObject.NULL)
            .put("provider", loc.provider ?: "unknown")
            .put("time", loc.time)
        synchronized(lock) {
            val prev = latest
            latest = entry
            val sameFix = prev != null &&
                prev.optLong("time") == loc.time &&
                prev.optDouble("lat") == loc.latitude &&
                prev.optDouble("lon") == loc.longitude
            if (!sameFix) {
                if (history.size >= MAX_HISTORY) history.removeFirst()
                history.addLast(entry)
            }
        }
    }

    private fun snapshot(): JSONObject {
        val lm = manager()
        val perm = hasPermission()
        val providers = if (lm != null) enabledProviders(lm) else emptyList()
        if (perm && latest == null && lm != null) {
            runCatching { bestLastKnown(lm)?.let { record(it) } }
        }
        val histArr = JSONArray()
        val curLatest: JSONObject?
        synchronized(lock) {
            curLatest = latest
            for (item in history) histArr.put(item)
        }
        return JSONObject()
            .put("permissionGranted", perm)
            .put("tracking", tracking)
            .put("intervalSec", intervalSec)
            .put("providers", JSONArray(providers))
            .put("latest", curLatest ?: JSONObject.NULL)
            .put("historyCount", histArr.length())
            .put("history", histArr)
            .put("error", lastError ?: JSONObject.NULL)
    }

    companion object {
        private const val MAX_HISTORY = 200
        private const val MIN_INTERVAL_SEC = 2
        private const val MAX_INTERVAL_SEC = 60
        private const val DEFAULT_INTERVAL_SEC = 5
    }
}
