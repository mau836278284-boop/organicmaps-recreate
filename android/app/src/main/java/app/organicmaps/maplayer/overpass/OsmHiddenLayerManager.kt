package app.organicmaps.maplayer.overpass

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import app.organicmaps.R
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.bookmarks.data.BookmarkCategory
import app.organicmaps.sdk.bookmarks.data.BookmarkManager
import app.organicmaps.sdk.maplayer.Mode
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads hidden OSM features (bunkers, abandoned structures, underground utilities,
 * surveillance, caves, springs) for the active map viewport via Overpass API and renders
 * them natively through BookmarkManager as a dedicated KML overlay category.
 */
object OsmHiddenLayerManager {

    enum class Preset(
        val key: String,
        @StringRes val titleRes: Int,
        val defaultEnabled: Boolean,
    ) {
        ABANDONED_BUNKERS("preset_abandoned_bunkers", R.string.osm_hidden_preset_abandoned, true),
        UNDERGROUND("preset_underground", R.string.osm_hidden_preset_underground, true),
        SECURITY("preset_security", R.string.osm_hidden_preset_security, true),
        SURVIVAL("preset_survival", R.string.osm_hidden_preset_survival, false),
    }

    sealed class FetchResult {
        data class Success(val pointsCount: Int, val linesCount: Int) : FetchResult()
        data object TooLargeArea : FetchResult()
        data object NoPresetsSelected : FetchResult()
        data object EmptyResult : FetchResult()
        data class Error(val message: String) : FetchResult()
    }

    private const val PREFS_NAME = "osm_hidden_layer_prefs"
    private const val KEY_LAST_COUNT = "last_count"
    private const val KEY_LAST_POINTS = "last_points"
    private const val KEY_LAST_LINES = "last_lines"
    private const val MAX_LAT_SPAN = 0.22
    private const val MAX_LON_SPAN = 0.30
    private const val MAX_ELEMENTS_PER_QUERY = 600
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000

    private val OVERPASS_ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isLoadingFlag = AtomicBoolean(false)

    @JvmStatic
    fun isLoading(): Boolean = isLoadingFlag.get()

    val isLoading: Boolean
        get() = isLoadingFlag.get()

    @JvmStatic
    fun findCategory(): BookmarkCategory? {
        for (category in BookmarkManager.INSTANCE.categories) {
            if (category.name == Mode.OSM_HIDDEN_CATEGORY_NAME) {
                return category
            }
        }
        return null
    }

    @JvmStatic
    fun isCategoryLoaded(): Boolean = findCategory() != null

    @JvmStatic
    fun isLayerVisible(): Boolean = findCategory()?.isVisible == true

    @JvmStatic
    fun setLayerVisible(visible: Boolean): Boolean {
        val cat = findCategory() ?: return false
        cat.setVisibility(visible)
        return true
    }

    @JvmStatic
    fun clearLayer(context: Context) {
        findCategory()?.let { BookmarkManager.INSTANCE.deleteCategory(it.id) }
        prefs(context).edit()
            .remove(KEY_LAST_COUNT)
            .remove(KEY_LAST_POINTS)
            .remove(KEY_LAST_LINES)
            .apply()
    }

    @JvmStatic
    fun getLastCount(context: Context): Int = prefs(context).getInt(KEY_LAST_COUNT, 0)

    @JvmStatic
    fun isPresetEnabled(context: Context, preset: Preset): Boolean =
        prefs(context).getBoolean(preset.key, preset.defaultEnabled)

    @JvmStatic
    fun setPresetEnabled(context: Context, preset: Preset, enabled: Boolean) {
        prefs(context).edit().putBoolean(preset.key, enabled).apply()
    }

    fun interface FetchCallback {
        fun onResult(result: FetchResult)
    }

    @JvmStatic
    fun fetchForCurrentViewport(
        context: Context,
        onComplete: FetchCallback,
    ) {
        if (!isLoadingFlag.compareAndSet(false, true)) {
            onComplete.onResult(FetchResult.Error("Загрузка уже выполняется"))
            return
        }

        val enabledPresets = Preset.entries.filter { isPresetEnabled(context, it) }
        if (enabledPresets.isEmpty()) {
            isLoadingFlag.set(false)
            onComplete.onResult(FetchResult.NoPresetsSelected)
            return
        }

        val bounds = Framework.nativeGetViewportLatLonBounds()
        if (bounds.size < 4) {
            isLoadingFlag.set(false)
            onComplete.onResult(FetchResult.Error("Не удалось определить границы карты"))
            return
        }

        val minLat = minOf(bounds[0], bounds[2])
        val maxLat = maxOf(bounds[0], bounds[2])
        val minLon = minOf(bounds[1], bounds[3])
        val maxLon = maxOf(bounds[1], bounds[3])

        if ((maxLat - minLat) > MAX_LAT_SPAN || (maxLon - minLon) > MAX_LON_SPAN) {
            isLoadingFlag.set(false)
            onComplete.onResult(FetchResult.TooLargeArea)
            return
        }

        val appContext = context.applicationContext
        val query = buildOverpassQuery(minLat, minLon, maxLat, maxLon, enabledPresets)

        executor.execute {
            val result = try {
                val jsonText = executeOverpassWithFallback(query)
                parseAndBuildKml(appContext, jsonText)
            } catch (e: Exception) {
                FetchResult.Error(e.message ?: "Ошибка сети")
            }

            mainHandler.post {
                isLoadingFlag.set(false)
                onComplete.onResult(result)
            }
        }
    }

    private fun parseAndBuildKml(context: Context, jsonText: String): FetchResult {
        val root = JSONObject(jsonText)
        val elements = root.optJSONArray("elements") ?: return FetchResult.EmptyResult
        if (elements.length() == 0) return FetchResult.EmptyResult

        val seenKeys = HashSet<String>(elements.length())
        val placemarks = StringBuilder(elements.length() * 256)
        var pointsCount = 0
        var linesCount = 0

        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val type = el.optString("type")
            val id = el.optLong("id", -1L)
            if (id < 0) continue
            val dedupeKey = "$type/$id"
            if (!seenKeys.add(dedupeKey)) continue

            val tags = el.optJSONObject("tags") ?: continue
            val classification = classifyFeature(tags) ?: continue

            val geometry = el.optJSONArray("geometry")
            val isLinear = type == "way" && geometry != null && geometry.length() >= 2 && isLinearWay(tags, geometry)

            if (isLinear && geometry != null) {
                val coords = formatCoordinates(geometry)
                if (coords.isNotEmpty()) {
                    placemarks.append(buildLinePlacemark(classification, tags, dedupeKey, coords))
                    linesCount++
                    continue
                }
            }

            val lat: Double
            val lon: Double
            if (el.has("lat") && el.has("lon")) {
                lat = el.getDouble("lat")
                lon = el.getDouble("lon")
            } else {
                val center = el.optJSONObject("center") ?: continue
                lat = center.optDouble("lat", Double.NaN)
                lon = center.optDouble("lon", Double.NaN)
            }
            if (lat.isNaN() || lon.isNaN()) continue

            placemarks.append(buildPointPlacemark(classification, tags, dedupeKey, lat, lon))
            pointsCount++
        }

        if (pointsCount == 0 && linesCount == 0) {
            return FetchResult.EmptyResult
        }

        val kmlFile = File(context.cacheDir, "osm_hidden_layer.kml")
        BufferedWriter(FileWriter(kmlFile, StandardCharsets.UTF_8)).use { writer ->
            writer.write(KML_HEADER)
            writer.write("<name>${escapeXml(Mode.OSM_HIDDEN_CATEGORY_NAME)}</name>\n")
            writer.write(KML_STYLES)
            writer.write(placemarks.toString())
            writer.write(KML_FOOTER)
        }

        val total = pointsCount + linesCount
        prefs(context).edit()
            .putInt(KEY_LAST_COUNT, total)
            .putInt(KEY_LAST_POINTS, pointsCount)
            .putInt(KEY_LAST_LINES, linesCount)
            .apply()

        val doneLatch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                findCategory()?.let { BookmarkManager.INSTANCE.deleteCategory(it.id) }
                BookmarkManager.INSTANCE.loadBookmarksFile(kmlFile.absolutePath, true)
            } finally {
                doneLatch.countDown()
            }
        }
        doneLatch.await()

        return FetchResult.Success(pointsCount, linesCount)
    }

    private fun executeOverpassWithFallback(query: String): String {
        val bodyBytes = ("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray(StandardCharsets.UTF_8)
        var lastError: Exception? = null

        for (endpoint in OVERPASS_ENDPOINTS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    setRequestProperty("User-Agent", "OrganicMaps-HiddenOsmLayer/1.0")
                }
                conn.outputStream.use { it.write(bodyBytes) }
                val code = conn.responseCode
                if (code in 200..299) {
                    return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                } else {
                    lastError = IllegalStateException("HTTP $code от $endpoint")
                }
            } catch (e: Exception) {
                lastError = e
            } finally {
                conn?.disconnect()
            }
        }

        throw lastError ?: IllegalStateException("Не удалось связаться с Overpass API")
    }

    private fun buildOverpassQuery(
        minLat: Double,
        minLon: Double,
        maxLat: Double,
        maxLon: Double,
        presets: List<Preset>,
    ): String {
        val bbox = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", minLat, minLon, maxLat, maxLon)
        val body = StringBuilder()
        body.append("[out:json][timeout:20];\n(\n")

        for (preset in presets) {
            when (preset) {
                Preset.ABANDONED_BUNKERS -> {
                    body.append("  nwr[\"military\"=\"bunker\"]($bbox);\n")
                    body.append("  nwr[\"shelter_type\"=\"bomb_shelter\"]($bbox);\n")
                    body.append("  nwr[\"man_made\"~\"^(adit|mineshaft)$\"]($bbox);\n")
                    body.append("  nwr[\"historic\"~\"^(ruins|mine)$\"]($bbox);\n")
                    body.append("  nwr[\"abandoned:building\"]($bbox);\n")
                    body.append("  nwr[\"disused:building\"]($bbox);\n")
                    body.append("  nwr[\"abandoned:industrial\"]($bbox);\n")
                    body.append("  nwr[\"disused:industrial\"]($bbox);\n")
                    body.append("  way[\"railway\"~\"^(abandoned|disused)$\"]($bbox);\n")
                }
                Preset.UNDERGROUND -> {
                    body.append("  nwr[\"man_made\"=\"pipeline\"][\"location\"=\"underground\"]($bbox);\n")
                    body.append("  nwr[\"man_made\"=\"manhole\"]($bbox);\n")
                    body.append("  nwr[\"man_made\"=\"reservoir_covered\"]($bbox);\n")
                    body.append("  way[\"waterway\"~\"^(drain|stream|canal)$\"][\"tunnel\"]($bbox);\n")
                    body.append("  way[\"highway\"=\"footway\"][\"tunnel\"]($bbox);\n")
                    body.append("  way[\"highway\"=\"footway\"][\"location\"=\"underground\"]($bbox);\n")
                }
                Preset.SECURITY -> {
                    body.append("  node[\"man_made\"=\"surveillance\"]($bbox);\n")
                    body.append("  node[\"highway\"=\"speed_camera\"]($bbox);\n")
                    body.append("  nwr[\"landuse\"=\"military\"]($bbox);\n")
                    body.append("  node[\"barrier\"~\"^(gate|lift_gate)$\"][\"access\"=\"private\"]($bbox);\n")
                }
                Preset.SURVIVAL -> {
                    body.append("  nwr[\"natural\"=\"cave_entrance\"]($bbox);\n")
                    body.append("  nwr[\"natural\"=\"spring\"]($bbox);\n")
                    body.append("  nwr[\"man_made\"=\"water_well\"]($bbox);\n")
                    body.append("  nwr[\"amenity\"=\"shelter\"]($bbox);\n")
                    body.append("  node[\"man_made\"=\"survey_point\"]($bbox);\n")
                }
            }
        }

        body.append(");\nout center geom $MAX_ELEMENTS_PER_QUERY;")
        return body.toString()
    }

    private data class FeatureStyle(
        val label: String,
        val pointStyle: String,
        val lineStyle: String,
    )

    private fun classifyFeature(tags: JSONObject): FeatureStyle? {
        val military = tags.optString("military")
        val shelterType = tags.optString("shelter_type")
        val manMade = tags.optString("man_made")
        val historic = tags.optString("historic")
        val highway = tags.optString("highway")
        val waterway = tags.optString("waterway")
        val railway = tags.optString("railway")
        val landuse = tags.optString("landuse")
        val natural = tags.optString("natural")
        val amenity = tags.optString("amenity")
        val barrier = tags.optString("barrier")

        return when {
            military == "bunker" -> FeatureStyle("Бункер / ДОТ", "#placemark-red", "#line-abandoned")
            shelterType == "bomb_shelter" -> FeatureStyle("Бомбоубежище", "#placemark-red", "#line-abandoned")
            landuse == "military" -> FeatureStyle("Военный объект", "#placemark-red", "#line-abandoned")
            manMade == "adit" -> FeatureStyle("Штольня", "#placemark-deeporange", "#line-abandoned")
            manMade == "mineshaft" -> FeatureStyle("Шахтный ствол", "#placemark-deeporange", "#line-abandoned")
            historic == "mine" -> FeatureStyle("Старая шахта", "#placemark-deeporange", "#line-abandoned")
            historic == "ruins" -> FeatureStyle("Руины", "#placemark-deeporange", "#line-abandoned")
            tags.has("abandoned:building") || tags.has("abandoned:industrial") ->
                FeatureStyle("Заброшенное строение", "#placemark-deeporange", "#line-abandoned")
            tags.has("disused:building") || tags.has("disused:industrial") ->
                FeatureStyle("Неиспользуемый объект", "#placemark-deeporange", "#line-abandoned")
            railway == "abandoned" || railway == "disused" ->
                FeatureStyle("Заброшенная ж/д", "#placemark-brown", "#line-abandoned")
            manMade == "pipeline" -> FeatureStyle("Подземный трубопровод", "#placemark-orange", "#line-underground")
            manMade == "manhole" -> FeatureStyle("Люк / коллектор", "#placemark-orange", "#line-underground")
            manMade == "reservoir_covered" -> FeatureStyle("Закрытый резервуар", "#placemark-orange", "#line-underground")
            waterway.isNotEmpty() && tags.has("tunnel") ->
                FeatureStyle("Подземный коллектор ($waterway)", "#placemark-orange", "#line-tunnel")
            highway == "footway" && (tags.has("tunnel") || tags.optString("location") == "underground") ->
                FeatureStyle("Подземный переход", "#placemark-orange", "#line-tunnel")
            manMade == "surveillance" -> FeatureStyle("Камера наблюдения", "#placemark-purple", "#line-tunnel")
            highway == "speed_camera" -> FeatureStyle("Камера скорости", "#placemark-purple", "#line-tunnel")
            barrier == "gate" || barrier == "lift_gate" -> FeatureStyle("КПП / ворота (private)", "#placemark-purple", "#line-abandoned")
            natural == "cave_entrance" -> FeatureStyle("Вход в пещеру", "#placemark-green", "#line-underground")
            natural == "spring" -> FeatureStyle("Родник", "#placemark-blue", "#line-underground")
            manMade == "water_well" -> FeatureStyle("Колодец", "#placemark-blue", "#line-underground")
            amenity == "shelter" -> FeatureStyle("Укрытие", "#placemark-green", "#line-underground")
            manMade == "survey_point" -> FeatureStyle("Геодезический пункт", "#placemark-green", "#line-underground")
            else -> null
        }
    }

    private fun isLinearWay(tags: JSONObject, geometry: JSONArray): Boolean {
        if (tags.optString("man_made") == "pipeline" ||
            tags.has("waterway") ||
            tags.optString("highway") == "footway" ||
            tags.optString("railway") == "abandoned" ||
            tags.optString("railway") == "disused"
        ) {
            val first = geometry.optJSONObject(0) ?: return false
            val last = geometry.optJSONObject(geometry.length() - 1) ?: return false
            val sameEndpoint = first.optDouble("lat") == last.optDouble("lat") &&
                first.optDouble("lon") == last.optDouble("lon")
            return !sameEndpoint
        }
        return false
    }

    private fun formatCoordinates(geometry: JSONArray): String {
        val sb = StringBuilder(geometry.length() * 22)
        for (i in 0 until geometry.length()) {
            val pt = geometry.optJSONObject(i) ?: continue
            val lat = pt.optDouble("lat", Double.NaN)
            val lon = pt.optDouble("lon", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(String.format(Locale.US, "%.6f,%.6f", lon, lat))
        }
        return sb.toString()
    }

    private fun buildDisplayName(style: FeatureStyle, tags: JSONObject): String {
        val rawName = tags.optString("name").ifBlank { tags.optString("ref") }
        return if (rawName.isNotBlank()) "$rawName (${style.label})" else style.label
    }

    private fun buildDescription(style: FeatureStyle, tags: JSONObject, osmRef: String): String {
        val lines = ArrayList<String>()
        lines.add("Категория: ${style.label}")
        val interestingKeys = listOf(
            "abandoned:building", "disused:building", "abandoned:industrial", "disused:industrial",
            "bunker_type", "shelter_type", "man_made", "military", "historic",
            "location", "depth", "level", "layer", "tunnel", "substance",
            "surveillance:type", "surveillance", "camera:type", "access",
            "operator", "description", "note"
        )
        for (k in interestingKeys) {
            val v = tags.optString(k)
            if (v.isNotBlank()) {
                lines.add("$k = $v")
            }
        }
        lines.add("OSM: https://www.openstreetmap.org/$osmRef")
        return lines.joinToString("\n")
    }

    private fun buildPointPlacemark(
        style: FeatureStyle,
        tags: JSONObject,
        osmRef: String,
        lat: Double,
        lon: Double,
    ): String {
        val name = escapeXml(buildDisplayName(style, tags))
        val desc = escapeXml(buildDescription(style, tags, osmRef))
        val coords = String.format(Locale.US, "%.6f,%.6f", lon, lat)
        return """
            <Placemark>
              <name>$name</name>
              <description>$desc</description>
              <styleUrl>${style.pointStyle}</styleUrl>
              <Point><coordinates>$coords</coordinates></Point>
            </Placemark>
        """.trimIndent() + "\n"
    }

    private fun buildLinePlacemark(
        style: FeatureStyle,
        tags: JSONObject,
        osmRef: String,
        coords: String,
    ): String {
        val name = escapeXml(buildDisplayName(style, tags))
        val desc = escapeXml(buildDescription(style, tags, osmRef))
        return """
            <Placemark>
              <name>$name</name>
              <description>$desc</description>
              <styleUrl>${style.lineStyle}</styleUrl>
              <LineString><coordinates>$coords</coordinates></LineString>
            </Placemark>
        """.trimIndent() + "\n"
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun escapeXml(input: String): String =
        buildString(input.length + 16) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }

    private const val KML_HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n"
    private const val KML_FOOTER = "</Document>\n</kml>\n"
    private const val KML_STYLES = """
  <Style id="placemark-red"><IconStyle><color>ff231be5</color></IconStyle></Style>
  <Style id="placemark-deeporange"><IconStyle><color>ff2257ff</color></IconStyle></Style>
  <Style id="placemark-orange"><IconStyle><color>ff0098ff</color></IconStyle></Style>
  <Style id="placemark-purple"><IconStyle><color>ffb2249b</color></IconStyle></Style>
  <Style id="placemark-green"><IconStyle><color>ff3c8c3c</color></IconStyle></Style>
  <Style id="placemark-blue"><IconStyle><color>ffcc6600</color></IconStyle></Style>
  <Style id="placemark-brown"><IconStyle><color>ff485579</color></IconStyle></Style>
  <Style id="line-underground"><LineStyle><color>ff008cff</color><width>4</width></LineStyle></Style>
  <Style id="line-abandoned"><LineStyle><color>ff2b2bd9</color><width>3.5</width></LineStyle></Style>
  <Style id="line-tunnel"><LineStyle><color>ffff00aa</color><width>4</width></LineStyle></Style>
"""
}
