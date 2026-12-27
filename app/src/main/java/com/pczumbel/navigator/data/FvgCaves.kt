package com.pczumbel.navigator.data

import android.content.Context
import com.pczumbel.navigator.R
import com.pczumbel.navigator.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** One cave entrance as the Friuli-Venezia Giulia regional cadastre's GeoJSON has it. */
@Serializable
data class FvgEntrance(
    val id: Long,
    val catastoreg: Int,
    val name: String,
    val otherNames: String? = null,
    val seo: String,
    val entranceNumber: Int = 1,
    val municipality: String? = null,
    val province: String? = null,
    val length: Double? = null,
    val depth: Double? = null,
    val elevation: Double? = null,
    val entranceType: String? = null,
    val plaque: Boolean = false,
    val destroyed: Boolean = false,
    val unlocatable: Boolean = false,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
)

@Serializable
data class FvgFile(val syncedAtMs: Long, val entrances: List<FvgEntrance>)

/**
 * The caves of the Friuli-Venezia Giulia regional cave cadastre (catastogrotte.regione.fvg.it).
 * Kept in a file of their own rather than among the OSM caves, so the switch for them only decides
 * whether they are handed out, and a sync can replace the lot.
 *
 * The cadastre publishes every entrance as GeoJSON; what a cave's own page adds (description,
 * approach, photos, surveys) comes through [Cadastre], like a register page.
 */
class FvgCaves(context: Context, enabled: Flow<Boolean>, scope: CoroutineScope) {

    class Synced(val atMs: Long, val caves: List<Cave>) {
        val caveCount = caves.distinctBy { it.key }.size
        internal val byId = caves.associateBy { it.id }
    }

    private val file = File(context.filesDir, "fvg_caves.json")
    private val state = MutableStateFlow<Synced?>(null)

    /** Null until the first sync. */
    val synced: StateFlow<Synced?> = state

    /** What to show: nothing while switched off. */
    val shown: Flow<List<Cave>> = combine(state, enabled) { s, on -> if (on) s?.caves.orEmpty() else emptyList() }

    private val loading = scope.launch(Dispatchers.IO) {
        file.takeIf { it.isFile }
            ?.let { runCatching { JSON.decodeFromString<FvgFile>(it.readText()) }.getOrNull() }
            // A sync that finished first is newer.
            ?.let { state.compareAndSet(null, it.synced()) }
    }

    /** Also while switched off: an event or a route may still have the cave. */
    suspend fun byId(id: Long): Cave? {
        loading.join()
        return state.value?.byId?.get(id)
    }

    /** Whether there is a saved copy, once that is known. */
    suspend fun hasData(): Boolean {
        loading.join()
        return state.value != null
    }

    /** Replaces the saved copy. Returns how many caves there are now; after a failure the old copy stays. */
    suspend fun sync(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = (URL("$SITE/main/ingressi_geojson").openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "navigator/1.1 (cave map; FVG cadastre)")
            }
            val body = try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    error(str(R.string.fvg_status, connection.responseCode))
                }
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
            val fresh = FvgFile(System.currentTimeMillis(), parseGeoJson(body))
            // Write aside and rename, so a crash midway can't leave half a file.
            val part = File(file.path + ".part")
            part.writeText(JSON.encodeToString(FvgFile.serializer(), fresh))
            check(part.renameTo(file)) { str(R.string.fvg_save_failed) }
            fresh.synced().also { state.value = it }.caveCount
        }
    }

    companion object {
        private const val SITE = "https://catastogrotte.regione.fvg.it"
        private const val KEY_PREFIX = "fvg:"

        const val TAG_SEO = "fvg:seo"
        const val TAG_MUNICIPALITY = "fvg:municipality"
        const val TAG_PROVINCE = "fvg:province"
        const val TAG_ENTRANCE_TYPE = "fvg:entrance_type"
        const val TAG_STATUS = "fvg:status"
        const val TAG_PLAQUE = "fvg:plaque"

        private val seoByKey = ConcurrentHashMap<String, String>()

        private val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }

        /** Whether [key] is one of this source's, as opposed to a Hungarian cadastral number. */
        fun owns(key: String): Boolean = key.startsWith(KEY_PREFIX)

        fun pageUrl(key: String): String =
            "$SITE/scheda/${seoByKey[key] ?: key.removePrefix(KEY_PREFIX)}"

        fun pageUrl(cave: Cave): String =
            cave.tags[TAG_SEO]?.let { "$SITE/scheda/$it" } ?: cave.pageRef?.let(::pageUrl) ?: SITE

        private fun FvgFile.synced() = Synced(syncedAtMs, asCaves(entrances, syncedAtMs))

        /** Throws if the response no longer has the data in it, so a redesign can't empty the saved copy. */
        fun parseGeoJson(raw: String): List<FvgEntrance> {
            @Serializable
            class Geometry(val coordinates: List<Double>)

            // Some numeric cave names (e.g. "106") arrive as JSON numbers rather than strings.
            @Serializable
            class Properties(
                val name: JsonPrimitive? = null,
                @SerialName("altri_nomi") val otherNames: JsonPrimitive? = null,
                val seo: String? = null,
                @SerialName("numero_ingresso") val entranceNumber: Int = 1,
                val catastoreg: Int? = null,
                val comune: String? = null,
                val provincia: String? = null,
                @SerialName("sviluppo_spaziale") val length: Double? = null,
                val dislivello: Double? = null,
                val quota: Double? = null,
                val targhetta: Int? = null,
                val distrutta: Int? = null,
                @SerialName("tipo_ingresso") val entranceType: String? = null,
                val introvabile: Int? = null,
            )

            @Serializable
            class Feature(val id: Long? = null, val geometry: Geometry? = null, val properties: Properties? = null)

            @Serializable
            class Collection(val features: List<Feature>)

            val features = runCatching { JSON.decodeFromString(Collection.serializer(), raw).features }.getOrNull()
            return features.orEmpty()
                .mapNotNull { f ->
                    val id = f.id ?: return@mapNotNull null
                    val p = f.properties ?: return@mapNotNull null
                    val reg = p.catastoreg ?: return@mapNotNull null
                    val (lon, lat) = f.geometry?.coordinates?.takeIf { it.size >= 2 } ?: return@mapNotNull null
                    val name = p.name?.contentOrNull?.trim().orEmpty()
                    FvgEntrance(
                        id = id,
                        catastoreg = reg,
                        name = name.ifEmpty { "FVG $reg" },
                        otherNames = p.otherNames?.contentOrNull?.trim()?.ifEmpty { null },
                        seo = p.seo?.trim()?.ifEmpty { null } ?: reg.toString(),
                        entranceNumber = p.entranceNumber,
                        municipality = p.comune?.trim()?.ifEmpty { null },
                        province = p.provincia?.trim()?.ifEmpty { null },
                        length = p.length,
                        depth = p.dislivello,
                        elevation = p.quota,
                        entranceType = p.entranceType?.trim()?.ifEmpty { null },
                        plaque = p.targhetta == 1,
                        destroyed = p.distrutta == 1,
                        unlocatable = p.introvabile == 1,
                        lat = lat,
                        lon = lon,
                    )
                }
                .ifEmpty { error(str(R.string.fvg_unreadable)) }
        }

        /** Entrance #1 comes first and has the cave's name; the others add their entrance number. */
        fun asCaves(entrances: List<FvgEntrance>, syncedAtMs: Long): List<Cave> =
            entrances.groupBy { it.catastoreg }.values.flatMap { group ->
                group.sortedBy { it.entranceNumber }.mapIndexed { i, e ->
                    val key = KEY_PREFIX + e.catastoreg
                    seoByKey[key] = e.seo
                    val status = listOfNotNull(
                        if (e.destroyed) "destroyed" else null,
                        if (e.unlocatable) "unlocatable" else null,
                    ).joinToString(";").ifEmpty { null }
                    val altName = e.otherNames
                        ?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() && !it.equals(e.name, ignoreCase = true) }
                        ?.distinct()
                        ?.joinToString(", ")
                        ?.ifEmpty { null }
                    Cave(
                        id = Cave.fvgId(e.id),
                        name = if (i == 0) e.name else "${e.name} – #${e.entranceNumber}",
                        lat = e.lat,
                        lon = e.lon,
                        ref = e.catastoreg.toString(),
                        elevationM = e.elevation,
                        entranceType = null,
                        length = e.length?.takeIf { it > 0 }?.toString(),
                        depth = e.depth?.takeIf { it > 0 }?.toString(),
                        description = null,
                        fetchedAtEpochMs = syncedAtMs,
                        caveRef = key,
                        tagsJson = Cave.encodeTags(
                            listOfNotNull(
                                TAG_SEO to e.seo,
                                e.municipality?.let { TAG_MUNICIPALITY to it },
                                e.province?.let { TAG_PROVINCE to it },
                                e.entranceType?.let { TAG_ENTRANCE_TYPE to it },
                                status?.let { TAG_STATUS to it },
                                if (e.plaque) TAG_PLAQUE to "yes" else null,
                                altName?.let { "alt_name" to it },
                            ).toMap(),
                        ),
                    )
                }
            }

        private val INLINE = Regex("</?(?:a|b|i|u|em|strong|span|small|sub|sup)\\b[^>]*>")
        private val ROW = Regex("(?s)<th[^>]*>(.*?)</th>\\s*<td[^>]*>(.*?)</td>")
        private val SECTION = Regex("(?s)<h3[^>]*>(.*?)</h3>\\s*((?:<p[^>]*>.*?</p>\\s*)+)")
        private val SECTIONS = setOf(
            "Breve descrizione del percorso d'accesso",
            "Descrizione dei vani interni della cavità",
        )
        private val SKIP_FIELDS = setOf(
            "Nome principale",
            "Numero catasto",
            "Comune",
            "Area provinciale",
            "Lat. WGS84",
            "Lon. WGS84",
            "Est RDN2008/UTM 33N",
            "Nord RDN2008/UTM 33N",
        )
        private val PHOTO = Regex("(?i)href=\"(https://[^\"]+/media/foto/orig/[^\"]+\\.(?:jpe?g|png|webp))\"")
        private val SURVEY = Regex("(?i)href=\"(https://[^\"]+/main/creafilerilievo/[^\"]+\\.(?:jpe?g|png|webp))\"")

        /** A cave's own page. Null if it isn't one. */
        fun parsePage(html: String, key: String, url: String, nowMs: Long): CadastreEntry? {
            if ("Numero catasto" !in html) return null
            fun text(part: String) = Cadastre.htmlToLines(part.replace(INLINE, "")).joinToString(" ")
            fun paragraphs(part: String) = Cadastre.htmlToLines(part.replace(INLINE, "")).joinToString("\n\n")
            val photos = PHOTO.findAll(html).map { Cadastre.decodeEntities(it.groupValues[1]) }.distinct().toList()
            val surveys = SURVEY.findAll(html).map { Cadastre.decodeEntities(it.groupValues[1]) }.distinct().toList()
            return CadastreEntry(
                ref = key,
                name = null,
                fields = ROW.findAll(html)
                    .map { CadastreField(text(it.groupValues[1]).removeSuffix(":"), text(it.groupValues[2])) }
                    .filter { it.label !in SKIP_FIELDS && it.value.isNotEmpty() }
                    .distinct().toList(),
                visiting = emptyList(),
                description = null,
                url = url,
                // Photos first: the strip shows only the first few.
                images = (photos + surveys).distinct(),
                fetchedAtEpochMs = nowMs,
                sections = SECTION.findAll(html)
                    .map { CadastreField(text(it.groupValues[1]), paragraphs(it.groupValues[2])) }
                    .filter { it.label in SECTIONS && it.value.isNotEmpty() }
                    .toList(),
            )
        }
    }
}

fun fvgEntranceTypeLabel(it: String): String = when (it) {
    "Orizzontale" -> str(R.string.fvg_horizontal)
    "Verticale" -> str(R.string.fvg_vertical)
    else -> it
}

fun fvgStatusLabel(code: String): String = when (code) {
    "destroyed" -> str(R.string.fvg_destroyed)
    "unlocatable" -> str(R.string.fvg_unlocatable)
    else -> code
}
