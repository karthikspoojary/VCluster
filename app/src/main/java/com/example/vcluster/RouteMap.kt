package com.example.vcluster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.File

// ---------------------------------------------------------------------------------------
// MAP PICTURES (tiles)
//
// Paste your free MapTiler key between the quotes below. To get one: sign up at
// cloud.maptiler.com, open Account > API keys, and copy the key.
//
// Left empty, the app uses OpenStreetMap's own tile server instead. That needs no sign-up,
// but OpenStreetMap blocks apps it considers misidentified or heavy, so a key is safer.
// Do not publish the key in a public repository.
// ---------------------------------------------------------------------------------------
private const val MAPTILER_KEY = ""

private const val ROUTE_BLUE = 0xFF1F5BFF.toInt()
private const val CAR_YELLOW = 0xFFFFC21A.toInt()
private const val PIN_RED = 0xFFE5372E.toInt()
private const val CAR_DARK = 0xFF1B2A41.toInt()

/** MapTiler street map. The key is added to every tile request. */
private class MapTilerSource(private val key: String) : OnlineTileSourceBase(
    "MapTilerStreets",
    0,
    20,
    256,
    ".png",
    arrayOf("https://api.maptiler.com/maps/streets-v4/256/"),
    "\u00A9 MapTiler \u00A9 OpenStreetMap contributors"
) {
    override fun getTileURLString(pMapTileIndex: Long): String =
        baseUrl + MapTileIndex.getZoom(pMapTileIndex) + "/" +
                MapTileIndex.getX(pMapTileIndex) + "/" +
                MapTileIndex.getY(pMapTileIndex) + ".png?key=" + key
}

/** OpenStreetMap standard tiles. The new name keeps older blocked tiles out of the cache. */
private val OsmStandardTiles = XYTileSource(
    "OsmStandardVCluster",
    0,
    19,
    256,
    ".png",
    arrayOf("https://tile.openstreetmap.org/"),
    "\u00A9 OpenStreetMap contributors"
)

private fun chooseTiles(): ITileSource =
    if (MAPTILER_KEY.isNotBlank()) MapTilerSource(MAPTILER_KEY) else OsmStandardTiles

/** Call once at app start, before any map is created. */
fun initMaps(context: Context) {
    val cfg = Configuration.getInstance()
    cfg.load(context, context.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
    // OpenStreetMap requires a unique, identifiable User-Agent
    cfg.userAgentValue = "VClusterStudentProject/1.0 (Android)"
    val base = File(context.cacheDir, "osmdroid")
    cfg.osmdroidBasePath = base
    cfg.osmdroidTileCache = File(base, "tiles")
}

/**
 * Map with the route drawn on it.
 * - follow = false: zooms to fit the whole route (preview).
 * - follow = true: keeps the car in the centre, zoomed in (during a drive).
 * - interactive = false: the map ignores touches, so it can sit inside a scrolling screen.
 */
@Composable
fun RouteMap(
    modifier: Modifier,
    route: List<LatLng>,
    car: LatLng?,
    bearing: Float,
    destination: LatLng?,
    follow: Boolean,
    interactive: Boolean
) {
    val context = LocalContext.current
    val density = context.resources.displayMetrics.density

    val map = remember {
        MapView(context).apply {
            setTileSource(chooseTiles())
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            minZoomLevel = 4.0
            controller.setZoom(14.0)
        }
    }
    DisposableEffect(Unit) { onDispose { map.onDetach() } }

    val carImage = remember { carBitmap() }
    val pinImage = remember { pinBitmap() }

    Box(modifier) {
        AndroidView(
            factory = { map },
            modifier = Modifier.fillMaxSize(),
            update = { view ->
                view.overlays.clear()

                val geo = route.map { GeoPoint(it.lat, it.lon) }
                if (geo.size >= 2) {
                    // White casing under the blue line, like a navigation app
                    view.overlays.add(Polyline().apply {
                        setPoints(geo)
                        outlinePaint.color = AndroidColor.WHITE
                        outlinePaint.strokeWidth = 11f * density
                        outlinePaint.strokeCap = Paint.Cap.ROUND
                    })
                    view.overlays.add(Polyline().apply {
                        setPoints(geo)
                        outlinePaint.color = ROUTE_BLUE
                        outlinePaint.strokeWidth = 7f * density
                        outlinePaint.strokeCap = Paint.Cap.ROUND
                    })
                }

                destination?.let { d ->
                    view.overlays.add(Marker(view).apply {
                        position = GeoPoint(d.lat, d.lon)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                        icon = BitmapDrawable(context.resources, pinImage)
                        setInfoWindow(null)
                    })
                }

                car?.let { c ->
                    view.overlays.add(Marker(view).apply {
                        position = GeoPoint(c.lat, c.lon)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        icon = BitmapDrawable(context.resources, rotated(carImage, bearing))
                        setInfoWindow(null)
                    })
                }

                // Map credit line (required by the map data and tile providers)
                view.overlays.add(CopyrightOverlay(context))

                if (follow && car != null) {
                    if (view.tag != "follow") {
                        view.tag = "follow"
                        view.controller.setZoom(17.0)
                    }
                    view.controller.animateTo(GeoPoint(car.lat, car.lon))
                } else if (!follow && geo.size >= 2) {
                    val key = "route:${geo.size}:${geo.first().latitude}"
                    if (view.tag != key) {
                        view.tag = key
                        val border = (48 * density).toInt()
                        val fit = {
                            view.zoomToBoundingBox(BoundingBox.fromGeoPoints(geo), false, border)
                        }
                        if (view.width > 0) fit()
                        else view.addOnFirstLayoutListener { _, _, _, _, _ -> fit() }
                    }
                } else if (!follow && car != null && view.tag != "car") {
                    view.tag = "car"
                    view.controller.setZoom(15.0)
                    view.controller.setCenter(GeoPoint(car.lat, car.lon))
                }

                view.invalidate()
            }
        )
        if (!interactive) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } })
        }
    }
}

// ---- Marker artwork, drawn in code so no image files are needed ----

/** Top-down yellow car, facing up. */
private fun carBitmap(): Bitmap {
    val size = 96
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = AndroidCanvas(bmp)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)

    p.color = AndroidColor.argb(60, 0, 0, 0) // soft shadow
    c.drawRoundRect(RectF(26f, 12f, 72f, 90f), 16f, 16f, p)

    p.color = CAR_YELLOW // body
    c.drawRoundRect(RectF(24f, 8f, 70f, 86f), 16f, 16f, p)

    p.color = CAR_DARK // windshield and rear window
    c.drawRoundRect(RectF(30f, 28f, 64f, 48f), 6f, 6f, p)
    c.drawRoundRect(RectF(31f, 60f, 63f, 74f), 5f, 5f, p)

    p.color = AndroidColor.WHITE // headlights
    c.drawRoundRect(RectF(28f, 11f, 38f, 17f), 3f, 3f, p)
    c.drawRoundRect(RectF(56f, 11f, 66f, 17f), 3f, 3f, p)

    p.color = PIN_RED // tail lights
    c.drawRoundRect(RectF(28f, 77f, 38f, 83f), 3f, 3f, p)
    c.drawRoundRect(RectF(56f, 77f, 66f, 83f), 3f, 3f, p)
    return bmp
}

/** Red location pin; its tip is at the bottom centre. */
private fun pinBitmap(): Bitmap {
    val bmp = Bitmap.createBitmap(80, 104, Bitmap.Config.ARGB_8888)
    val c = AndroidCanvas(bmp)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = PIN_RED
    c.drawCircle(40f, 38f, 30f, p)
    val tip = AndroidPath().apply {
        moveTo(14f, 52f)
        lineTo(66f, 52f)
        lineTo(40f, 100f)
        close()
    }
    c.drawPath(tip, p)
    p.color = AndroidColor.WHITE
    c.drawCircle(40f, 38f, 12f, p)
    return bmp
}

private fun rotated(src: Bitmap, degrees: Float): Bitmap {
    val m = Matrix()
    m.postRotate(degrees, src.width / 2f, src.height / 2f)
    return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
}