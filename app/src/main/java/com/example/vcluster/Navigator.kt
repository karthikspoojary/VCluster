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

/** One search result shown in the list. distanceMetres is null when the phone has no location. */
data class Place(
    val name: String,
    val detail: String,
    val lat: Double,
    val lon: Double,
    val distanceMetres: Int?
)

private data class Turn(
    val type: GattSpec.Maneuver,
    val lat: Double,
    val lon: Double,
    val street: String,
    val lengthAfter: Int // metres from this turn to the next one
)

private class RouteInfo(
    val turns: List<Turn>,
    val points: List<LatLng>,
    val totalMetres: Int,
    val totalSeconds: Int,
    val originLat: Double,
    val originLon: Double,
    val remainingFrom: IntArray // remainingFrom[i] = metres from turn i to the destination
)

/**
 * Turn-by-turn logic. Finds places (Nominatim), fetches routes (OSRM), follows the phone's GPS
 * (or a simulated drive along the road), re-routes when the car leaves the route, and sends the
 * next turn to the cluster over BLE.
 * The UI only reads the state fields and calls findDestination / selectPlace / start / stop.
 */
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
    // ----- Offline demo drive: no internet, no GPS, no map needed -----
    private class DemoStep(val m: GattSpec.Maneuver, val metres: Int, val street: String)

    private val demoSteps = listOf(
        DemoStep(GattSpec.Maneuver.STRAIGHT, 600, "College Road"),
        DemoStep(GattSpec.Maneuver.RIGHT, 400, "MG Road"),
        DemoStep(GattSpec.Maneuver.LEFT, 300, "Market Street"),
        DemoStep(GattSpec.Maneuver.ROUNDABOUT, 200, "Circle"),
        DemoStep(GattSpec.Maneuver.SLIGHT_LEFT, 250, "Station Road"),
        DemoStep(GattSpec.Maneuver.ARRIVED, 0, "")
    )
    private var demoIndex = 0
    private var demoLeft = 0
    private var demoRunning = false

    fun startOfflineDemo() {
        if (active) stop()
        results = emptyList()
        clearDestination()
        demoIndex = 0
        demoLeft = demoSteps[0].metres
        lastSentAt = 0L
        lastNavSentAt = 0L
        lastSentManeuver = null
        lastSentDistance = -1
        demoRunning = true
        simulating = true
        active = true
        status = "Offline demo drive"
        main.post(demoTick)
    }

    private val demoTick = object : Runnable {
        override fun run() {
            if (!active || !demoRunning) return
            val step = demoSteps[demoIndex]
            if (step.m == GattSpec.Maneuver.ARRIVED) {
                demoRunning = false
                finishArrival()
                return
            }
            maneuver = step.m
            distance = (demoLeft / 10) * 10
            street = step.street
            speedKmh = simSpeedKmh
            remainingMetres = demoLeft + demoSteps.drop(demoIndex + 1).sumOf { it.metres }
            etaMinutes = max(1, (remainingMetres / 15.0 / 60.0).roundToInt())
            pushToCluster(step.m, distance, step.street, simSpeedKmh.toDouble())
            if (simSpeedKmh > 0) demoLeft -= max(1, (simSpeedKmh / 3.6).roundToInt())
            if (demoLeft <= 0) {
                demoIndex++
                demoLeft = demoSteps[demoIndex].metres
            }
            main.postDelayed(this, 1000)
        }
    }
    // Route preview and map
    var routePoints by mutableStateOf<List<LatLng>>(emptyList())
    var routeDistanceM by mutableStateOf(0)
    var routeMinutes by mutableStateOf(0)
    var position by mutableStateOf<LatLng?>(null)
    var bearing by mutableStateOf(0f)

    // Live trip
    var maneuver by mutableStateOf(GattSpec.Maneuver.CLEAR)
    var distance by mutableStateOf(0)
    var street by mutableStateOf("")
    var speedKmh by mutableStateOf(0)
    var remainingMetres by mutableStateOf(0)
    var simSpeedKmh by mutableStateOf(40)   // speed used by the simulated drive and the offline demo
    var etaMinutes by mutableStateOf(0)

    private const val MAX_RESULTS = 5
    private val SEARCH_RADII_DEGREES = doubleArrayOf(0.75, 2.5) // about 80 km, then 275 km
    private const val FRESH_LOCATION_MS = 2 * 60_000L
    private const val LOCATION_WAIT_MS = 8_000L
    private const val FAR_AWAY_METRES = 100_000
    private const val REUSE_PREVIEW_WITHIN_METRES = 300

    // Off-route detection
    private const val ON_ROUTE_METRES = 40.0        // within this: the car has joined the route
    private const val OFF_ROUTE_METRES = 60.0       // further than this counts as off route
    private const val REROUTE_AFTER_FIXES = 3       // in a row
    private const val MAX_ACCURACY_METRES = 50f     // ignore poor GPS fixes
    private const val REROUTE_COOLDOWN_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private lateinit var locationManager: LocationManager

    private var hasDestination = false
    private var destLat = 0.0
    private var destLon = 0.0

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
    }

    // ----- Step 1: search for places, nearest first -----

    fun findDestination(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            status = "Enter a destination first"
            return
        }
        busy = true
        results = emptyList()
        clearDestination()
        status = "Finding your location..."
        withLocation { origin -> runSearch(q, origin) }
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
                val base = "https://nominatim.openstreetmap.org/search?format=json" +
                        "&countrycodes=in&q=$encoded"

                var raw = JSONArray("[]")
                if (origin != null) {
                    for ((i, radius) in SEARCH_RADII_DEGREES.withIndex()) {
                        if (i > 0) Thread.sleep(1100) // Nominatim allows 1 request per second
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
                    val dist = origin?.let {
                        haversine(it.latitude, it.longitude, lat, lon).roundToInt()
                    }
                    places.add(
                        Place(parts[0], parts.drop(1).take(2).joinToString(", "), lat, lon, dist)
                    )
                }
                val top = (if (origin != null) places.sortedBy { it.distanceMetres } else places)
                    .take(MAX_RESULTS)

                main.post {
                    busy = false
                    results = top
                    val closest = top.firstOrNull()?.distanceMetres
                    status = when {
                        top.isEmpty() -> "No place found. Try a more specific name."
                        origin == null -> "No location fix, so results are not sorted by distance."
                        closest != null && closest > FAR_AWAY_METRES ->
                            "Nothing close by. These are the nearest we found."
                        else -> "Pick your destination"
                    }
                }
            } catch (e: Exception) {
                main.post {
                    busy = false
                    status = "Search failed. Check your internet connection."
                }
            }
        }.start()
    }

    /** Picks a result, then fetches the route so the map can preview it. */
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
            val oLat = origin.latitude
            val oLon = origin.longitude
            val dLat = destLat
            val dLon = destLon
            Thread {
                try {
                    val route = fetchRoute(oLat, oLon, dLat, dLon)
                    main.post {
                        busy = false
                        if (route == null) {
                            status = "No driving route found."
                        } else {
                            preview = route
                            routePoints = route.points
                            routeDistanceM = route.totalMetres
                            routeMinutes = max(1, (route.totalSeconds / 60.0).roundToInt())
                            status = "Route ready"
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        busy = false
                        status = "Route request failed. Check your internet connection."
                    }
                }
            }.start()
        }
    }

    // ----- Step 2: begin the trip -----

    fun start(simulate: Boolean) {
        if (!hasDestination) {
            status = "Find a destination first"
            return
        }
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

            // Reuse the route from the preview when the phone has not moved far since.
            val p = preview
            if (p != null &&
                haversine(oLat, oLon, p.originLat, p.originLon) < REUSE_PREVIEW_WITHIN_METRES
            ) {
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
                        if (route == null) {
                            busy = false
                            status = "No driving route found."
                        } else {
                            beginTrip(route, simulate, oLat, oLon)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        busy = false
                        status = "Route request failed. Check your internet connection."
                    }
                }
            }.start()
        }
    }

    /** Blocking network call: run it on a background thread. */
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
        for (i in 1 until steps.length()) { // step 0 is "depart"
            val s = steps.getJSONObject(i)
            val m = s.getJSONObject("maneuver")
            val loc = m.getJSONArray("location")
            list.add(
                Turn(
                    mapManeuver(m.optString("type"), m.optString("modifier")),
                    loc.getDouble(1),
                    loc.getDouble(0),
                    s.optString("name"),
                    s.optDouble("distance", 0.0).roundToInt()
                )
            )
        }

        val remaining = IntArray(list.size)
        var sum = 0
        for (i in list.indices.reversed()) {
            sum += list[i].lengthAfter
            remaining[i] = sum
        }
        return RouteInfo(
            list,
            points,
            route.optDouble("distance", 0.0).roundToInt(),
            route.optDouble("duration", 0.0).roundToInt(),
            oLat,
            oLon,
            remaining
        )
    }

    private fun beginTrip(route: RouteInfo, simulate: Boolean, lat: Double, lon: Double) {
        busy = false
        if (route.turns.isEmpty()) {
            status = "Route is too short"
            return
        }
        applyRoute(route)
        lastSentAt = 0L
        lastNavSentAt = 0L
        lastRerouteAt = 0L
        rerouting = false
        active = true
        main.postDelayed(heartbeat, 1000)
        simulating = simulate
        status = if (simulate) "Simulated drive" else "Navigating"

        if (simulate) {
            val first = route.points.firstOrNull() ?: LatLng(lat, lon)
            simLat = first.lat
            simLon = first.lon
            simPointIndex = 1
            onPosition(simLat, simLon, 0.0)
            main.postDelayed(simTick, 1000)
        } else {
            onPosition(lat, lon, 0.0)
            try {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener
                )
            } catch (e: Exception) {
                status = "Could not start GPS. Turn on Location and try again."
                stopTracking()
                active = false
            }
        }
    }

    /** Makes a route the current one: used at the start of a trip and after re-routing. */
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
        lastSentManeuver = null // makes the next update send the new turn to the cluster
        lastSentDistance = -1
    }

    fun stop() {
        stopTracking()
        active = false
        rerouting = false
        maneuver = GattSpec.Maneuver.CLEAR
        distance = 0
        street = ""
        speedKmh = 0
        remainingMetres = 0
        etaMinutes = 0
        status = "Trip stopped"
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")
        BleManager.sendSpeed(0)
    }

    private fun stopTracking() {
        main.removeCallbacks(simTick)
        main.removeCallbacks(heartbeat)
        demoRunning = false
        main.removeCallbacks(demoTick)
        try {
            locationManager.removeUpdates(gpsListener)
        } catch (_: Exception) {
        }
        simulating = false
    }

    // ----- Following the position -----

    private val gpsListener = LocationListener { loc ->
        onPosition(
            loc.latitude,
            loc.longitude,
            if (loc.hasSpeed()) loc.speed * 3.6 else 0.0,
            if (loc.hasAccuracy()) loc.accuracy else 0f
        )
    }

    /** Simulated drive: a virtual car follows the real road line at 54 km/h. */
    private val simTick = object : Runnable {
        override fun run() {
            if (!active || !simulating) return
            advanceSim(simSpeedKmh / 3.6)
            onPosition(simLat, simLon, simSpeedKmh.toDouble())
            val pts = current?.points
            if (active && pts != null && simPointIndex >= pts.size) {
                finishArrival()
                return
            }
            main.postDelayed(this, 1000)
        }
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!active) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastSentAt >= 3000) {
                BleManager.sendNav(maneuver, distance, street)
                BleManager.sendSpeed(speedKmh)
                lastSentAt = now
                lastNavSentAt = now
            }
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
                simLat = next.lat
                simLon = next.lon
                left -= d
                simPointIndex++
            } else {
                val f = left / d
                simLat += (next.lat - simLat) * f
                simLon += (next.lon - simLon) * f
                left = 0.0
            }
        }
    }

    private fun onPosition(lat: Double, lon: Double, kmh: Double, accuracy: Float = 0f) {
        if (!active) return
        speedKmh = kmh.roundToInt()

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
            if (target.type == GattSpec.Maneuver.ARRIVED) {
                finishArrival()
                return
            }
            index++
            minDistance = Double.MAX_VALUE
            if (index >= turns.size) {
                finishArrival()
                return
            }
            onPosition(lat, lon, kmh, accuracy)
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
        pushToCluster(target.type, rounded, target.street, kmh)
    }

    // ----- Re-routing -----

    /** Counts consecutive fixes far from the route line, and re-routes after a few in a row.
     *  Only starts checking once the car has been near the route, so a start point that is a
     *  little off the road does not trigger it. Simulated drives never leave the route. */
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
        val dLat = destLat
        val dLon = destLon
        Thread {
            try {
                val route = fetchRoute(lat, lon, dLat, dLon)
                main.post {
                    rerouting = false
                    if (!active) return@post
                    if (route != null && route.turns.isNotEmpty()) {
                        applyRoute(route)
                        status = "Navigating"
                    } else {
                        status = "Could not find a new route. Trying again..."
                    }
                }
            } catch (e: Exception) {
                main.post {
                    rerouting = false
                    if (active) status = "Could not re-route. Check your internet connection."
                }
            }
        }.start()
    }

    /** Shortest distance in metres from a point to the route line. */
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
        maneuver = GattSpec.Maneuver.ARRIVED
        distance = 0
        street = ""
        BleManager.sendNav(GattSpec.Maneuver.ARRIVED, 0, "")
        stopTracking()
        active = false
        rerouting = false
        clearDestination()
        remainingMetres = 0
        etaMinutes = 0
        status = "You have arrived"
    }

    /** Sends at most once per second. Navigation is sent when the turn or distance changes,
     *  and at least every 5 s so the cluster never shows "No signal" (10 s timeout in the spec). */
    private fun pushToCluster(m: GattSpec.Maneuver, dist: Int, streetName: String, kmh: Double) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSentAt < 1000) return
        val changed = m != lastSentManeuver || abs(dist - lastSentDistance) >= 10
        if (changed || now - lastNavSentAt > 5000) {
            BleManager.sendNav(m, dist, streetName)
            lastSentManeuver = m
            lastSentDistance = dist
            lastNavSentAt = now
        }
        BleManager.sendSpeed(kmh.roundToInt())
        lastSentAt = now
    }

    // ----- Location -----

    /** Gives the callback a recent location: the cached one if under 2 minutes old, otherwise
     *  a fresh fix (waiting up to 8 s), otherwise whatever is cached. */
    private fun withLocation(onResult: (Location?) -> Unit) {
        val cached = lastKnownLocation()
        if (cached != null && System.currentTimeMillis() - cached.time < FRESH_LOCATION_MS) {
            onResult(cached)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(cached)
            return
        }
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                LocationManager.NETWORK_PROVIDER
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                LocationManager.GPS_PROVIDER
            else -> {
                onResult(cached)
                return
            }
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
        listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).mapNotNull {
            try {
                locationManager.getLastKnownLocation(it)
            } catch (_: Exception) {
                null
            }
        }.maxByOrNull { it.time }

    // ----- Helpers -----

    private fun mapManeuver(type: String, modifier: String): GattSpec.Maneuver = when {
        type == "arrive" -> GattSpec.Maneuver.ARRIVED
        type == "roundabout" || type == "rotary" || type == "roundabout turn" ->
            GattSpec.Maneuver.ROUNDABOUT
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