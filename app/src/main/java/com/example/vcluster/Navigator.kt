package com.example.vcluster

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLng(val lat: Double, val lon: Double)

data class Place(val name: String, val detail: String, val lat: Double, val lon: Double, val distanceMetres: Int?)

private data class Turn(
    val type: GattSpec.Maneuver, val lat: Double, val lon: Double,
    val street: String, val lengthAfter: Int
)

private class RouteInfo(
    val turns: List<Turn>, val points: List<LatLng>, val totalMetres: Int, val totalSeconds: Int,
    val originLat: Double, val originLon: Double, val remainingFrom: IntArray
)

/** Finds places (Nominatim), fetches routes (OSRM), follows GPS (or a simulated car on the route),
 *  re-routes when off route, and sends the next turn to the cluster. Speed is handled by SpeedSource. */
@SuppressLint("MissingPermission")
object Navigator {

    // ----- State read by the UI -----
    var status by mutableStateOf("Type a destination")
    var results by mutableStateOf<List<Place>>(emptyList())
    var destinationName by mutableStateOf<String?>(null)
    var destinationPoint by mutableStateOf<LatLng?>(null)
    var busy by mutableStateOf(false)
    var active by mutableStateOf(false)
    var simulating by mutableStateOf(false)
    var rerouting by mutableStateOf(false)
    var carSaved by mutableStateOf(false)

    // Map data, kept ready for a future firmware map feature
    var routePoints by mutableStateOf<List<LatLng>>(emptyList())
    var routeDistanceM by mutableStateOf(0)
    var routeMinutes by mutableStateOf(0)
    var position by mutableStateOf<LatLng?>(null)
    var bearing by mutableStateOf(0f)
    var nextTurnPoint by mutableStateOf<LatLng?>(null)

    // Live trip
    var maneuver by mutableStateOf(GattSpec.Maneuver.CLEAR)
    var distance by mutableStateOf(0)
    var street by mutableStateOf("")
    var remainingMetres by mutableStateOf(0)
    var etaMinutes by mutableStateOf(0)

    /** Current speed, from live GPS or the simulated drive. */
    val speedKmh: Int get() = SpeedSource.currentKmh

    /** Speed of the simulated drive. */
    var simSpeedKmh: Int
        get() = SpeedSource.simulatedKmh
        set(value) { SpeedSource.simulatedKmh = value }

    private const val MAX_RESULTS = 5
    private val SEARCH_RADII_DEGREES = doubleArrayOf(0.75, 2.5)
    private const val FRESH_LOCATION_MS = 2 * 60_000L
    private const val LOCATION_WAIT_MS = 8_000L
    private const val FAR_AWAY_METRES = 100_000
    private const val REUSE_PREVIEW_WITHIN_METRES = 300
    private const val ON_ROUTE_METRES = 40.0
    private const val OFF_ROUTE_METRES = 60.0
    private const val REROUTE_AFTER_FIXES = 3
    private const val MAX_ACCURACY_METRES = 50f
    private const val REROUTE_COOLDOWN_MS = 10_000L
    private const val PREFS = "vcluster"

    private val main = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private lateinit var locationManager: LocationManager

    private var hasDestination = false
    private var destLat = 0.0
    private var destLon = 0.0
    private var autoPick = false

    private var preview: RouteInfo? = null
    private var current: RouteInfo? = null
    private var turns: List<Turn> = emptyList()
    private var index = 0
    private var minDistance = Double.MAX_VALUE

    private var offRouteFixes = 0
    private var joinedRoute = false
    private var lastRerouteAt = 0L

    private var simLat = 0.0
    private var simLon = 0.0
    private var simPointIndex = 1

    private var lastSentManeuver: GattSpec.Maneuver? = null
    private var lastSentDistance = -1
    private var lastNavSentAt = 0L
    private var lastSentAt = 0L

    fun init(context: Context) {
        if (::locationManager.isInitialized) return
        appContext = context.applicationContext
        locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        carSaved = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains("car")
    }

    // ----- Search -----

    fun findDestination(query: String) {
        val q = query.trim()
        if (q.isEmpty()) { status = "Enter a destination first"; return }
        busy = true
        results = emptyList()
        clearDestination()
        status = "Finding your location..."
        withLocation { origin -> runSearch(q, origin) }
    }

    /** Low-fuel helper: searches for petrol stations and picks the nearest one. */
    fun findNearestPump() {
        autoPick = true
        findDestination("petrol station")
    }

    private fun clearDestination() {
        hasDestination = false
        destinationName = null
        destinationPoint = null
        preview = null
        routePoints = emptyList()
        routeDistanceM = 0
        routeMinutes = 0
    }

    private fun runSearch(q: String, origin: Location?) {
        status = if (origin != null) "Searching near you..." else "Searching..."
        Thread {
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val base = "https://nominatim.openstreetmap.org/search?format=json&countrycodes=in&q=$encoded"
                var raw = JSONArray("[]")
                if (origin != null) {
                    for ((i, radius) in SEARCH_RADII_DEGREES.withIndex()) {
                        if (i > 0) Thread.sleep(1100)   // Nominatim allows 1 request per second
                        val box = "${origin.longitude - radius},${origin.latitude + radius}," +
                                "${origin.longitude + radius},${origin.latitude - radius}"
                        raw = JSONArray(httpGet("$base&limit=20&viewbox=$box&bounded=1"))
                        if (raw.length() > 0) break
                    }
                }
                if (raw.length() == 0) {
                    if (origin != null) Thread.sleep(1100)
                    raw = JSONArray(httpGet("$base&limit=40"))
                }

                val places = mutableListOf<Place>()
                val seen = HashSet<String>()
                for (i in 0 until raw.length()) {
                    val o = raw.getJSONObject(i)
                    val lat = o.getString("lat").toDouble()
                    val lon = o.getString("lon").toDouble()
                    val parts = o.getString("display_name").split(",").map { it.trim() }
                    val key = parts[0] + "%.3f,%.3f".format(lat, lon)
                    if (!seen.add(key)) continue
                    val dist = origin?.let { haversine(it.latitude, it.longitude, lat, lon).roundToInt() }
                    places.add(Place(parts[0], parts.drop(1).take(2).joinToString(", "), lat, lon, dist))
                }
                val top = (if (origin != null) places.sortedBy { it.distanceMetres } else places).take(MAX_RESULTS)

                main.post {
                    busy = false
                    results = top
                    val closest = top.firstOrNull()?.distanceMetres
                    status = when {
                        top.isEmpty() -> "No place found. Try a more specific name."
                        origin == null -> "No location fix, so results are not sorted by distance."
                        closest != null && closest > FAR_AWAY_METRES -> "Nothing close by. These are the nearest we found."
                        else -> "Pick your destination"
                    }
                    if (autoPick) {
                        autoPick = false
                        top.firstOrNull()?.let { selectPlace(it) }
                    }
                }
            } catch (_: Exception) {
                main.post {
                    autoPick = false
                    busy = false
                    status = "Search failed. Check your internet connection."
                }
            }
        }.start()
    }

    fun selectPlace(place: Place) {
        destLat = place.lat
        destLon = place.lon
        hasDestination = true
        destinationName = place.name
        destinationPoint = LatLng(place.lat, place.lon)
        results = emptyList()
        preview = null
        routePoints = emptyList()
        routeDistanceM = 0
        routeMinutes = 0
        busy = true
        status = "Finding your route..."

        withLocation { origin ->
            if (origin == null) {
                busy = false
                status = "No location yet. Turn on Location in phone settings and try again."
                return@withLocation
            }
            position = LatLng(origin.latitude, origin.longitude)
            MapStreamer.prefetch(LatLng(origin.latitude, origin.longitude))
            val oLat = origin.latitude
            val oLon = origin.longitude
            val dLat = destLat
            val dLon = destLon
            Thread {
                try {
                    val route = fetchRoute(oLat, oLon, dLat, dLon)
                    main.post {
                        busy = false
                        if (route == null) status = "No driving route found."
                        else {
                            preview = route
                            routePoints = route.points
                            routeDistanceM = route.totalMetres
                            routeMinutes = max(1, (route.totalSeconds / 60.0).roundToInt())
                            status = "Route ready"
                        }
                    }
                } catch (_: Exception) {
                    main.post { busy = false; status = "Route request failed. Check your internet connection." }
                }
            }.start()
        }
    }

    // ----- Find my car -----

    private fun saveCar(lat: Double, lon: Double) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("car", "$lat,$lon").apply()
        carSaved = true
    }

    fun saveParkingHere() = withLocation { loc ->
        if (loc != null) { saveCar(loc.latitude, loc.longitude); status = "Parking spot saved" }
        else status = "No location yet. Turn on Location and try again."
    }

    fun goToCar() {
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("car", null) ?: return
        val p = raw.split(",")
        if (p.size < 2) return
        selectPlace(Place("My car", "Saved parking spot", p[0].toDouble(), p[1].toDouble(), null))
    }

    // ----- Start a trip -----

    fun start(simulate: Boolean) {
        if (DemoMode.active) { status = "Exit demo mode first"; return }
        if (!hasDestination) { status = "Find a destination first"; return }
        if (active) stop()
        busy = true
        status = "Finding your location..."

        withLocation { origin ->
            if (origin == null) {
                busy = false
                status = "No location yet. Turn on Location in phone settings and try again."
                return@withLocation
            }
            val oLat = origin.latitude
            val oLon = origin.longitude
            val p = preview
            if (p != null && haversine(oLat, oLon, p.originLat, p.originLon) < REUSE_PREVIEW_WITHIN_METRES) {
                beginTrip(p, simulate, oLat, oLon)
                return@withLocation
            }
            status = "Getting route..."
            val dLat = destLat
            val dLon = destLon
            Thread {
                try {
                    val route = fetchRoute(oLat, oLon, dLat, dLon)
                    main.post {
                        if (route == null) { busy = false; status = "No driving route found." }
                        else beginTrip(route, simulate, oLat, oLon)
                    }
                } catch (_: Exception) {
                    main.post { busy = false; status = "Route request failed. Check your internet connection." }
                }
            }.start()
        }
    }

    private fun fetchRoute(oLat: Double, oLon: Double, dLat: Double, dLon: Double): RouteInfo? {
        val url = "https://router.project-osrm.org/route/v1/driving/" +
                "$oLon,$oLat;$dLon,$dLat?steps=true&overview=full&geometries=geojson"
        val root = JSONObject(httpGet(url))
        if (root.optString("code") != "Ok") return null
        val route = root.getJSONArray("routes").getJSONObject(0)

        val coords = route.getJSONObject("geometry").getJSONArray("coordinates")
        val points = ArrayList<LatLng>(coords.length())
        for (i in 0 until coords.length()) {
            val c = coords.getJSONArray(i)
            points.add(LatLng(c.getDouble(1), c.getDouble(0)))
        }

        val steps = route.getJSONArray("legs").getJSONObject(0).getJSONArray("steps")
        val list = mutableListOf<Turn>()
        for (i in 1 until steps.length()) {   // step 0 is "depart"
            val s = steps.getJSONObject(i)
            val m = s.getJSONObject("maneuver")
            val loc = m.getJSONArray("location")
            list.add(
                Turn(
                    mapManeuver(m.optString("type"), m.optString("modifier")),
                    loc.getDouble(1), loc.getDouble(0), s.optString("name"),
                    s.optDouble("distance", 0.0).roundToInt()
                )
            )
        }
        val remaining = IntArray(list.size)
        var sum = 0
        for (i in list.indices.reversed()) { sum += list[i].lengthAfter; remaining[i] = sum }
        return RouteInfo(
            list, points, route.optDouble("distance", 0.0).roundToInt(),
            route.optDouble("duration", 0.0).roundToInt(), oLat, oLon, remaining
        )
    }

    private fun beginTrip(route: RouteInfo, simulate: Boolean, lat: Double, lon: Double) {
        busy = false
        if (route.turns.isEmpty()) { status = "Route is too short"; return }
        applyRoute(route)
        lastSentAt = 0L
        lastNavSentAt = 0L
        lastRerouteAt = 0L
        rerouting = false
        active = true
        simulating = simulate
        status = if (simulate) "Simulated drive" else "Navigating"

        if (simulate) {
            SpeedSource.useSimulated(if (SpeedSource.simulatedKmh > 0) SpeedSource.simulatedKmh else 40)
            val first = route.points.firstOrNull() ?: LatLng(lat, lon)
            simLat = first.lat
            simLon = first.lon
            simPointIndex = 1
            onPosition(simLat, simLon)
            main.postDelayed(simTick, 1000)
        } else {
            CrashDetector.arm()
            onPosition(lat, lon)
            try {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener)
            } catch (_: Exception) {
                status = "Could not start GPS. Turn on Location and try again."
                stopTracking()
                active = false
            }
        }
    }

    private fun applyRoute(route: RouteInfo) {
        current = route
        turns = route.turns
        routePoints = route.points
        routeDistanceM = route.totalMetres
        routeMinutes = max(1, (route.totalSeconds / 60.0).roundToInt())
        index = 0
        minDistance = Double.MAX_VALUE
        offRouteFixes = 0
        joinedRoute = false
        lastSentManeuver = null
        lastSentDistance = -1
        MapStreamer.routeChanged()
    }

    /** Stops the trip and tells the cluster to clear its navigation. */
    fun stop() {
        val wasSimulated = simulating
        stopTracking()
        active = false
        rerouting = false
        maneuver = GattSpec.Maneuver.CLEAR
        distance = 0
        street = ""
        remainingMetres = 0
        etaMinutes = 0
        nextTurnPoint = null
        status = "Trip stopped"
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")
        MapStreamer.stop()
        if (!wasSimulated) {
            position?.let { saveCar(it.lat, it.lon) }
            TripStats.saveAndReset(appContext)
        }
    }

    private fun stopTracking() {
        main.removeCallbacks(simTick)
        try { locationManager.removeUpdates(gpsListener) } catch (_: Exception) { }
        CrashDetector.disarm()
        if (simulating) SpeedSource.useLive()
        simulating = false
    }

    // ----- Following the position -----

    private val gpsListener = LocationListener { loc ->
        onPosition(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 0f)
    }

    /** Simulated drive: a virtual car follows the real road line at the simulated speed. */
    private val simTick = object : Runnable {
        override fun run() {
            if (!active || !simulating) return
            advanceSim(simSpeedKmh / 3.6)
            onPosition(simLat, simLon)
            val pts = current?.points
            if (active && pts != null && simPointIndex >= pts.size) { finishArrival(); return }
            main.postDelayed(this, 1000)
        }
    }

    private fun advanceSim(metres: Double) {
        val pts = current?.points ?: return
        var left = metres
        while (left > 0 && simPointIndex < pts.size) {
            val next = pts[simPointIndex]
            val d = haversine(simLat, simLon, next.lat, next.lon)
            if (d <= left) {
                simLat = next.lat; simLon = next.lon; left -= d; simPointIndex++
            } else {
                val f = left / d
                simLat += (next.lat - simLat) * f
                simLon += (next.lon - simLon) * f
                left = 0.0
            }
        }
    }

    private fun onPosition(lat: Double, lon: Double, accuracy: Float = 0f) {
        if (!active) return

        val prev = position
        position = LatLng(lat, lon)
        if (prev != null && haversine(prev.lat, prev.lon, lat, lon) > 3) {
            bearing = bearingDegrees(prev.lat, prev.lon, lat, lon)
        }

        checkOffRoute(lat, lon, accuracy)

        val target = turns[index]
        val d = haversine(lat, lon, target.lat, target.lon)
        if (d < minDistance) minDistance = d

        val reached = d < 25
        val passed = minDistance < 60 && d > minDistance + 30
        if (reached || passed) {
            if (target.type == GattSpec.Maneuver.ARRIVED) { finishArrival(); return }
            index++
            minDistance = Double.MAX_VALUE
            if (index >= turns.size) { finishArrival(); return }
            onPosition(lat, lon, accuracy)
            return
        }

        val route = current
        if (route != null) {
            val left = (d + route.remainingFrom.getOrElse(index) { 0 }).roundToInt()
            remainingMetres = left
            etaMinutes = if (route.totalMetres > 0) {
                max(1, (route.totalSeconds / 60.0 * left / route.totalMetres).roundToInt())
            } else 0
        }

        val rounded = (d / 10).roundToInt() * 10
        maneuver = target.type
        distance = rounded
        street = target.street
        nextTurnPoint = LatLng(target.lat, target.lon)
        pushToCluster(target.type, rounded, target.street)
        MapStreamer.update(LatLng(lat, lon), bearing, routePoints)
    }

    // ----- Re-routing -----

    private fun checkOffRoute(lat: Double, lon: Double, accuracy: Float) {
        if (simulating || rerouting) return
        if (accuracy > MAX_ACCURACY_METRES) return
        val pts = current?.points ?: return
        val d = distanceToRoute(lat, lon, pts)
        if (d <= ON_ROUTE_METRES) joinedRoute = true
        if (!joinedRoute) return
        if (d > OFF_ROUTE_METRES) offRouteFixes++ else offRouteFixes = 0
        val now = SystemClock.elapsedRealtime()
        if (offRouteFixes >= REROUTE_AFTER_FIXES && now - lastRerouteAt > REROUTE_COOLDOWN_MS) {
            offRouteFixes = 0
            reroute(lat, lon)
        }
    }

    private fun reroute(lat: Double, lon: Double) {
        rerouting = true
        lastRerouteAt = SystemClock.elapsedRealtime()
        status = "Off route. Finding a new route..."
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")   // the old instruction is no longer valid
        val dLat = destLat
        val dLon = destLon
        Thread {
            try {
                val route = fetchRoute(lat, lon, dLat, dLon)
                main.post {
                    rerouting = false
                    if (!active) return@post
                    if (route != null && route.turns.isNotEmpty()) { applyRoute(route); status = "Navigating" }
                    else status = "Could not find a new route. Trying again..."
                }
            } catch (_: Exception) {
                main.post {
                    rerouting = false
                    if (active) status = "Could not re-route. Check your internet connection."
                }
            }
        }.start()
    }

    private fun distanceToRoute(lat: Double, lon: Double, pts: List<LatLng>): Double {
        if (pts.size < 2) return 0.0
        val metresPerDegLat = 110_540.0
        val metresPerDegLon = 111_320.0 * cos(Math.toRadians(lat))
        var best = Double.MAX_VALUE
        for (i in 0 until pts.size - 1) {
            val ax = (pts[i].lon - lon) * metresPerDegLon
            val ay = (pts[i].lat - lat) * metresPerDegLat
            val bx = (pts[i + 1].lon - lon) * metresPerDegLon
            val by = (pts[i + 1].lat - lat) * metresPerDegLat
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + t * dx
            val py = ay + t * dy
            val dist = sqrt(px * px + py * py)
            if (dist < best) best = dist
        }
        return best
    }

    private fun finishArrival() {
        val wasSimulated = simulating
        maneuver = GattSpec.Maneuver.ARRIVED
        distance = 0
        street = ""
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")   // the cluster has no arrival screen
        MapStreamer.stop()
        stopTracking()
        active = false
        rerouting = false
        clearDestination()
        remainingMetres = 0
        etaMinutes = 0
        nextTurnPoint = null
        if (!wasSimulated) {
            position?.let { saveCar(it.lat, it.lon) }
            TripStats.saveAndReset(appContext)
        }
        status = "You have arrived"
    }

    /** Sends at most once per second: when the turn changes, when the distance changes by 10 m or
     *  more, and at least every 5 s so the cluster stays in step. */
    private fun pushToCluster(m: GattSpec.Maneuver, dist: Int, streetName: String) {
        if (rerouting) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSentAt < 1000) return
        // The final step ("arrive") is shown on the cluster as "go straight" until we get there.
        val shown = if (m == GattSpec.Maneuver.ARRIVED) GattSpec.Maneuver.STRAIGHT else m
        val changed = shown != lastSentManeuver || abs(dist - lastSentDistance) >= 10
        if (changed || now - lastNavSentAt > 5000) {
            BleManager.sendNav(shown, dist, streetName)
            lastSentManeuver = shown
            lastSentDistance = dist
            lastNavSentAt = now
        }
        lastSentAt = now
    }

    // ----- Location -----

    private fun withLocation(onResult: (Location?) -> Unit) {
        val cached = lastKnownLocation()
        if (cached != null && System.currentTimeMillis() - cached.time < FRESH_LOCATION_MS) {
            onResult(cached)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { onResult(cached); return }
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> { onResult(cached); return }
        }
        var delivered = false
        val signal = CancellationSignal()
        val timeout = object : Runnable {
            override fun run() {
                if (delivered) return
                delivered = true
                signal.cancel()
                onResult(cached)
            }
        }
        main.postDelayed(timeout, LOCATION_WAIT_MS)
        locationManager.getCurrentLocation(provider, signal, appContext.mainExecutor) { loc ->
            if (!delivered) {
                delivered = true
                main.removeCallbacks(timeout)
                onResult(loc ?: cached)
            }
        }
    }

    private fun lastKnownLocation(): Location? =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { try { locationManager.getLastKnownLocation(it) } catch (_: Exception) { null } }
            .maxByOrNull { it.time }

    // ----- Helpers -----

    private fun mapManeuver(type: String, modifier: String): GattSpec.Maneuver = when {
        type == "arrive" -> GattSpec.Maneuver.ARRIVED
        type == "roundabout" || type == "rotary" || type == "roundabout turn" -> GattSpec.Maneuver.ROUNDABOUT
        modifier == "uturn" -> GattSpec.Maneuver.U_TURN
        modifier == "left" || modifier == "sharp left" -> GattSpec.Maneuver.LEFT
        modifier == "slight left" -> GattSpec.Maneuver.SLIGHT_LEFT
        modifier == "right" || modifier == "sharp right" -> GattSpec.Maneuver.RIGHT
        modifier == "slight right" -> GattSpec.Maneuver.SLIGHT_RIGHT
        else -> GattSpec.Maneuver.STRAIGHT
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) + cos(p1) * cos(p2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * asin(sqrt(a))
    }

    private fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "VClusterStudentProject/1.0")
        try {
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
