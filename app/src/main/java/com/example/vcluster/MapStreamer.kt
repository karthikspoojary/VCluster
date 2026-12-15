package com.example.vcluster

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Streams a north-up map (roads, route, car) to the cluster's 300 x 150 pixel map page.
 *  Roads come from OpenStreetMap through Overpass. Data © OpenStreetMap contributors. */
object MapStreamer {
    private const val MAX_X = 299.0
    private const val MAX_Y = 149.0
    private const val CENTRE_X = 150.0
    private const val CENTRE_Y = 75.0
    private val SCALES = doubleArrayOf(0.20, 0.30, 0.45, 0.75)     // pixels per metre, wide to close
    private const val MAX_ROAD_SEGMENTS = 60
    private const val MAX_ROUTE_SEGMENTS = 40
    private const val FETCH_RADIUS_M = 1100
    private const val REFETCH_AFTER_M = 300.0
    private const val MIN_GAP_MS = 3_000L
    private const val POSE_EVERY_MS = 900L
    private const val RETRY_ROADS_MS = 8_000L
    private const val EDGE_X = 45.0
    private const val EDGE_Y = 25.0
    private val OVERPASS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    private class Way(val rank: Int, val lat: DoubleArray, val lon: DoubleArray)
    private class Seg(val x1: Int, val y1: Int, val x2: Int, val y2: Int)
    private class Pt(val x: Double, val y: Double)

    private val main = Handler(Looper.getMainLooper())
    private var epoch = 0
    private var zoom = 1
    private var anchor: LatLng? = null        // map centre of the frame now on the cluster
    private var frameScale = SCALES[1]
    private var frameId = 0
    private var building = false
    private var needFrame = true
    private var lastBuildAt = 0L
    private var lastPoseAt = 0L
    private var roadsFailedAt = 0L
    private var cache: List<Way> = emptyList()
    private var cacheCentre: LatLng? = null

    fun routeChanged() { needFrame = true }

    fun prefetch(pos: LatLng) {
        val c = cacheCentre
        if (c != null && distanceM(c, pos) < REFETCH_AFTER_M) return
        Thread {
            try {
                val w = fetchWays(pos)
                main.post { cache = w; cacheCentre = pos }
            } catch (_: Exception) { }
        }.start()
    }

    /** Forget the current frame (connection lost or trip ended). Sends nothing. */
    fun reset() {
        epoch++
        anchor = null
        building = false
        needFrame = true
        roadsFailedAt = 0L
    }

    /** Trip ended: wipe the cluster's map. */
    fun stop() {
        reset()
        BleManager.sendMapClear()
    }

    /** Called when the cluster's + or - button is tapped. */
    fun onControl(text: String) {
        when (text) {
            "ZOOM_IN" -> zoom = (zoom + 1).coerceAtMost(SCALES.size - 1)
            "ZOOM_OUT" -> zoom = (zoom - 1).coerceAtLeast(0)
            else -> return
        }
        needFrame = true
        lastBuildAt = 0L
    }

    /** Call about once a second while navigating. */
    fun update(pos: LatLng, bearing: Float, route: List<LatLng>) {
        if (!BleManager.mapSupported || BleManager.state != ConnState.CONNECTED) return
        val now = SystemClock.elapsedRealtime()
        val a = anchor
        var want = needFrame || a == null
        if (!want && a != null) {
            val p = project(a, pos, frameScale)
            want = p.x < EDGE_X || p.x > MAX_X - EDGE_X || p.y < EDGE_Y || p.y > MAX_Y - EDGE_Y
        }
        if (!want && roadsFailedAt != 0L && now - roadsFailedAt > RETRY_ROADS_MS) want = true
        if (want && !building && now - lastBuildAt >= MIN_GAP_MS && !BleManager.mapPending()) {
            startBuild(pos, bearing, route, now)
            return
        }
        val an = anchor ?: return
        if (building || BleManager.mapPending() || now - lastPoseAt < POSE_EVERY_MS) return
        lastPoseAt = now
        val p = project(an, pos, frameScale)
        BleManager.sendMapPose(
            "V,$frameId,${p.x.roundToInt().coerceIn(0, 299)},${p.y.roundToInt().coerceIn(0, 149)},${heading(bearing)}"
        )
    }

    // ----- Building a frame (on a background thread) -----

    private fun startBuild(pos: LatLng, bearing: Float, route: List<LatLng>, now: Long) {
        building = true
        needFrame = false           // a zoom or route change during the build sets it again
        lastBuildAt = now
        val myEpoch = epoch
        val scale = SCALES[zoom]
        val routeCopy = route.toList()
        val oldCache = cache
        val oldCentre = cacheCentre
        val reuse = oldCentre != null && distanceM(oldCentre, pos) < REFETCH_AFTER_M
        val id = (frameId % 9) + 1          // 1 to 9 keeps every packet within 19 bytes
        val hdg = heading(bearing)
        Thread {
            var ways = oldCache
            var fetched = false
            var failed = false
            if (!reuse) {
                try { ways = fetchWays(pos); fetched = true } catch (_: Exception) { failed = true }
            }
            val roads = buildRoads(ways, pos, scale)
            val routeSegs = buildRoute(routeCopy, pos, scale)
            val packets = ArrayList<String>(roads.size + routeSegs.size + 3)
            packets.add("BEGIN,$id")
            for (s in roads) packets.add("R,$id,${s.x1},${s.y1},${s.x2},${s.y2}")
            for (s in routeSegs) packets.add("P,$id,${s.x1},${s.y1},${s.x2},${s.y2}")
            packets.add("V,$id,${CENTRE_X.toInt()},${CENTRE_Y.toInt()},$hdg")   // sent before END so the car shows at once
            packets.add("END,$id")
            main.post {
                if (myEpoch != epoch) return@post
                building = false
                if (fetched && ways.isNotEmpty()) { cache = ways; cacheCentre = pos }
                roadsFailedAt = if (failed) SystemClock.elapsedRealtime() else 0L
                BleManager.sendMapFrame(packets)
                anchor = pos
                frameScale = scale
                frameId = id
                lastPoseAt = SystemClock.elapsedRealtime()
            }
        }.start()
    }

    private fun fetchWays(c: LatLng): List<Way> {
        val q = "[out:json][timeout:10];way[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|" +
                "unclassified|residential|living_street|motorway_link|trunk_link|primary_link|" +
                "secondary_link|tertiary_link)\$\"](around:$FETCH_RADIUS_M,${c.lat},${c.lon});out geom;"
        var json: String? = null
        for (base in OVERPASS) {
            try { json = httpGet(base + "?data=" + URLEncoder.encode(q, "UTF-8"), 10_000); break } catch (_: Exception) { }
        }
        val root = JSONObject(json ?: throw IllegalStateException("Overpass unreachable"))
        val els = root.optJSONArray("elements") ?: throw IllegalStateException("no elements")
        if (els.length() == 0 && root.has("remark")) throw IllegalStateException("Overpass busy")
        val out = ArrayList<Way>(els.length())
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val geom = e.optJSONArray("geometry") ?: continue
            val n = geom.length()
            if (n < 2) continue
            val la = DoubleArray(n)
            val lo = DoubleArray(n)
            for (j in 0 until n) {
                val g = geom.getJSONObject(j)
                la[j] = g.getDouble("lat")
                lo[j] = g.getDouble("lon")
            }
            out.add(Way(rank(e.optJSONObject("tags")?.optString("highway") ?: ""), la, lo))
        }
        return out
    }

    private fun rank(hw: String) = when {
        hw.startsWith("motorway") || hw.startsWith("trunk") || hw.startsWith("primary") -> 0
        hw.startsWith("secondary") -> 1
        hw.startsWith("tertiary") -> 2
        else -> 3
    }

    /** Picks the most important roads that fit in 60 segments. */
    private fun buildRoads(ways: List<Way>, c: LatLng, scale: Double): List<Seg> {
        class Group(val rank: Int, val length: Double, val segs: List<Seg>)
        val groups = ArrayList<Group>()
        for (w in ways) {
            val pts = ArrayList<Pt>(w.lat.size)
            var minX = 1e9
            var maxX = -1e9
            var minY = 1e9
            var maxY = -1e9
            for (i in w.lat.indices) {
                val p = project(c, w.lat[i], w.lon[i], scale)
                pts.add(p)
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.y < minY) minY = p.y
                if (p.y > maxY) maxY = p.y
            }
            if (maxX < 0 || minX > MAX_X || maxY < 0 || minY > MAX_Y) continue
            val s = simplify(pts, 1.5)
            val segs = ArrayList<Seg>()
            var len = 0.0
            for (i in 0 until s.size - 1) {
                val seg = clip(s[i].x, s[i].y, s[i + 1].x, s[i + 1].y) ?: continue
                segs.add(seg)
                len += hypot((seg.x2 - seg.x1).toDouble(), (seg.y2 - seg.y1).toDouble())
            }
            if (segs.isNotEmpty()) groups.add(Group(w.rank, len, segs))
        }
        groups.sortWith(compareBy<Group> { it.rank }.thenByDescending { it.length })
        val out = ArrayList<Seg>()
        for (g in groups) {
            if (out.size + g.segs.size <= MAX_ROAD_SEGMENTS) out.addAll(g.segs)
            if (out.size >= MAX_ROAD_SEGMENTS) break
        }
        return out
    }

    /** The part of the route ahead of the car, simplified to at most 40 segments. */
    private fun buildRoute(route: List<LatLng>, c: LatLng, scale: Double): List<Seg> {
        if (route.size < 2) return emptyList()
        var nearest = 0
        var best = Double.MAX_VALUE
        for (i in route.indices) {
            val d = distanceM(c, route[i])
            if (d < best) { best = d; nearest = i }
        }
        val ahead = route.subList(maxOf(0, nearest - 3), route.size)
        val pts = ahead.map { project(c, it.lat, it.lon, scale) }
        var tol = 2.0
        var segs: List<Seg> = emptyList()
        for (attempt in 0 until 8) {
            val s = simplify(pts, tol)
            val list = ArrayList<Seg>()
            for (i in 0 until s.size - 1) {
                clip(s[i].x, s[i].y, s[i + 1].x, s[i + 1].y)?.let { list.add(it) }
            }
            segs = list
            if (list.size <= MAX_ROUTE_SEGMENTS) break
            tol *= 1.6
        }
        return segs.take(MAX_ROUTE_SEGMENTS)
    }

    // ----- Demo map (indoors, no GPS or internet needed) -----

    /** A small made-up street grid with the next manoeuvre drawn on it, for Demo mode. */
    fun sendDemo(m: GattSpec.Maneuver) {
        if (!BleManager.mapSupported) return
        val id = (frameId % 9) + 1
        frameId = id
        val p = ArrayList<String>()
        p.add("BEGIN,$id")
        val roads = listOf(
            intArrayOf(150, 149, 150, 5), intArrayOf(60, 149, 60, 5), intArrayOf(240, 149, 240, 5),
            intArrayOf(5, 75, 295, 75), intArrayOf(5, 30, 295, 30), intArrayOf(5, 120, 295, 120)
        )
        for (r in roads) p.add("R,$id,${r[0]},${r[1]},${r[2]},${r[3]}")
        p.add("P,$id,150,140,150,75")
        when (m) {
            GattSpec.Maneuver.LEFT, GattSpec.Maneuver.SLIGHT_LEFT -> p.add("P,$id,150,75,60,75")
            GattSpec.Maneuver.RIGHT, GattSpec.Maneuver.SLIGHT_RIGHT -> p.add("P,$id,150,75,240,75")
            GattSpec.Maneuver.U_TURN -> {
                p.add("P,$id,150,75,150,30")
                p.add("P,$id,150,30,60,30")
                p.add("P,$id,60,30,60,100")
            }
            else -> p.add("P,$id,150,75,150,10")
        }
        p.add("V,$id,150,140,0")
        p.add("END,$id")
        BleManager.sendMapFrame(p)
    }

    // ----- Geometry -----

    private fun project(c: LatLng, lat: Double, lon: Double, scale: Double): Pt {
        val e = (lon - c.lon) * 111_320.0 * cos(Math.toRadians(c.lat))
        val n = (lat - c.lat) * 110_540.0
        return Pt(CENTRE_X + e * scale, CENTRE_Y - n * scale)
    }

    private fun project(c: LatLng, p: LatLng, scale: Double) = project(c, p.lat, p.lon, scale)

    private fun distanceM(a: LatLng, b: LatLng): Double {
        val e = (b.lon - a.lon) * 111_320.0 * cos(Math.toRadians(a.lat))
        val n = (b.lat - a.lat) * 110_540.0
        return hypot(e, n)
    }

    private fun heading(bearing: Float) = ((bearing.roundToInt() % 360) + 360) % 360

    /** Cuts a segment to the 300 x 150 box (Liang-Barsky). Returns null if nothing is left. */
    private fun clip(x1: Double, y1: Double, x2: Double, y2: Double): Seg? {
        var t0 = 0.0
        var t1 = 1.0
        val dx = x2 - x1
        val dy = y2 - y1
        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(x1, MAX_X - x1, y1, MAX_Y - y1)
        for (i in 0..3) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) return null
            } else {
                val r = q[i] / p[i]
                if (p[i] < 0.0) {
                    if (r > t1) return null
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return null
                    if (r < t1) t1 = r
                }
            }
        }
        val ax = (x1 + t0 * dx).roundToInt().coerceIn(0, 299)
        val ay = (y1 + t0 * dy).roundToInt().coerceIn(0, 149)
        val bx = (x1 + t1 * dx).roundToInt().coerceIn(0, 299)
        val by = (y1 + t1 * dy).roundToInt().coerceIn(0, 149)
        if (abs(ax - bx) + abs(ay - by) < 2) return null
        return Seg(ax, ay, bx, by)
    }

    /** Douglas-Peucker line simplification. */
    private fun simplify(pts: List<Pt>, tol: Double): List<Pt> {
        if (pts.size < 3) return pts
        val keep = BooleanArray(pts.size)
        keep[0] = true
        keep[pts.size - 1] = true
        val stack = ArrayDeque<IntArray>()
        stack.add(intArrayOf(0, pts.size - 1))
        while (stack.isNotEmpty()) {
            val seg = stack.removeLast()
            val s = seg[0]
            val e = seg[1]
            var best = -1.0
            var idx = -1
            for (i in s + 1 until e) {
                val d = distToSegment(pts[i], pts[s], pts[e])
                if (d > best) { best = d; idx = i }
            }
            if (idx != -1 && best > tol) {
                keep[idx] = true
                stack.add(intArrayOf(s, idx))
                stack.add(intArrayOf(idx, e))
            }
        }
        return pts.filterIndexed { i, _ -> keep[i] }
    }

    private fun distToSegment(p: Pt, a: Pt, b: Pt): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len2 = dx * dx + dy * dy
        if (len2 == 0.0) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0.0, 1.0)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }

    private fun httpGet(url: String, readMs: Int = 20_000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000
        c.readTimeout = readMs
        c.setRequestProperty("User-Agent", "VClusterStudentProject/1.0")
        try {
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
