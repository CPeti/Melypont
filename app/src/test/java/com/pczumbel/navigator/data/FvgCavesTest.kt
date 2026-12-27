package com.pczumbel.navigator.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FvgCavesTest {

    private fun feature(
        id: Long,
        catastoreg: Int,
        name: String,
        seo: String,
        entranceNumber: Int = 1,
        more: String = "",
    ) = """{"id": $id, "type": "Feature", "geometry": {"type": "Point", "coordinates": [13.56, 45.81]},
        "properties": {"name": $name, "seo": "$seo", "numero_ingresso": $entranceNumber,
        "catastoreg": $catastoreg, "comune": "Monfalcone", "provincia": "Gorizia",
        "quota": 56, "dislivello": 17 $more}}""".replace("\n", " ")

    private val geoJson = """{"type": "FeatureCollection", "features": [""" + listOf(
        feature(142, 128, "\"Grotta dei Pipistrelli\"", "128-Grotta_dei_Pipistrelli", 2, """, "tipo_ingresso": "Verticale", "targhetta": 1"""),
        feature(141, 128, "\"Grotta dei Pipistrelli\"", "128-Grotta_dei_Pipistrelli", 1, """, "altri_nomi": "Grotta dei Pipistrelli,Grotta dei Nottoli", "sviluppo_spaziale": 120.5, "tipo_ingresso": "Orizzontale", "targhetta": 1"""),
        // Numeric cave name (arrives as JSON number, not string).
        feature(9001, 8595, "106", "8595-106", 1, """, "altri_nomi": 106, "distrutta": 1"""),
        """{"id": 5, "type": "Feature", "geometry": null, "properties": {"catastoreg": 5, "name": "x"}}""",
    ).joinToString(", ") + "]}"

    private val caves = FvgCaves.asCaves(FvgCaves.parseGeoJson(geoJson), 0)

    @Test fun entrancesOfOneCaveShareItsKeyAndEntranceOneHasItsName() {
        assertEquals(listOf("Grotta dei Pipistrelli", "Grotta dei Pipistrelli – #2", "106"), caves.map { it.name })
        assertEquals(listOf("fvg:128", "fvg:128", "fvg:8595"), caves.map { it.key })
        assertEquals(3, caves.map { it.id }.distinct().size)
    }

    @Test fun fvgNumbersAreNotHungarianCadastralNumbers() {
        val c = caves.first()
        assertEquals("128", c.number)
        assertNull(c.registerRef)
        assertEquals("fvg:128", c.pageRef)
        assertEquals("https://catastogrotte.regione.fvg.it/scheda/128-Grotta_dei_Pipistrelli", FvgCaves.pageUrl(c))
        assertEquals("https://catastogrotte.regione.fvg.it/scheda/128-Grotta_dei_Pipistrelli", FvgCaves.pageUrl("fvg:128"))
    }

    @Test fun idsStayApartFromOtherKindsOfCave() {
        val c = caves.first()
        assertTrue(c.isFvg && c.isExternal && !c.isExpedition && !c.isCustomPosition && !c.isEventLocation)
        val hse = c.copy(id = Cave.expeditionId(70))
        assertTrue(hse.isExpedition && hse.isExternal && !hse.isFvg && !hse.isCustomPosition && !hse.isEventLocation)
        val custom = c.copy(id = Cave.customPositionId("9999-9999999"))
        assertTrue(custom.isCustomPosition && !custom.isExternal && !custom.isEventLocation)
        val point = c.copy(id = -5)
        assertTrue(point.isEventLocation && !point.isExternal && !point.isCustomPosition)
        assertFalse(c.copy(id = 5).run { isExternal || isCustomPosition || isEventLocation })
    }

    @Test fun catalogueShowsOneCavePerFvgCaveWithMunicipalityAndAltNames() {
        val list = buildCatalogue(emptyList(), caves, emptyList())
        val big = list.single { it.key == "fvg:128" }
        assertEquals(2, list.size)
        assertEquals(120.5, big.lengthM!!, 0.0)
        assertEquals("128", big.ref)
        assertEquals("fvg:128", big.pageRef)
        assertEquals("Monfalcone", big.settlement)
        assertEquals("Grotta dei Pipistrelli", big.mainEntrance?.name)
        assertTrue(big.isFvg && big.isExternal && !big.isExpedition)
        assertTrue("grottadeinottoli" in big.searchText)
        assertEquals(listOf("Grotta dei Pipistrelli"), CaveSearchIndex(caves).search("128", 45.8, 13.5, 1).map { it.cave.name })
    }

    @Test fun aChangedResponseFailsInsteadOfGivingNothing() {
        listOf("<html></html>", "{\"features\": []}", "{\"features\": [{\"prop").forEach {
            assertTrue(it, runCatching { FvgCaves.parseGeoJson(it) }.isFailure)
        }
    }

    @Test fun page() {
        val html = """<table class="table"><tbody>
            <tr><th scope="row">Nome principale</th><td>Grotta delle Frane</td></tr>
            <tr><th scope="row">Numero catasto</th><td>38</td></tr>
            <tr><th scope="row">Numero catasto locale</th><td>221 VG</td></tr>
            <tr><th scope="row">Sviluppo planimetrico</th><td>82,8 m</td></tr>
            <tr><th scope="row">Lat. WGS84</th><td>45,8185 °N</td></tr>
            </tbody></table>
            <h3 class="mb-5">Breve descrizione del percorso d&#039;accesso</h3>
            <p class="mb-4">Dal lago si sale nel bosco.</p>
            <h3 class="mt-4">Descrizione dei vani interni della cavità</h3>
            <p>Ampio ingresso.<br />Sala terrosa &amp; frana.</p>
            <a data-fancybox="gallery-grotta-38" href="https://catastogrotte.regione.fvg.it/media/foto/orig/8054_a.jpg"></a>
            <a data-fancybox="rilievi" href="https://catastogrotte.regione.fvg.it/main/creafilerilievo/0038_ril.jpg"></a>"""
        val url = "https://catastogrotte.regione.fvg.it/scheda/38-Grotta_delle_Frane"
        val e = FvgCaves.parsePage(html, "fvg:38", url, 0)!!
        assertEquals(
            listOf(CadastreField("Numero catasto locale", "221 VG"), CadastreField("Sviluppo planimetrico", "82,8 m")),
            e.fields,
        )
        assertEquals(
            listOf(
                CadastreField("Breve descrizione del percorso d'accesso", "Dal lago si sale nel bosco."),
                CadastreField("Descrizione dei vani interni della cavità", "Ampio ingresso.\n\nSala terrosa & frana."),
            ),
            e.sections,
        )
        assertEquals(
            listOf(
                "https://catastogrotte.regione.fvg.it/media/foto/orig/8054_a.jpg",
                "https://catastogrotte.regione.fvg.it/main/creafilerilievo/0038_ril.jpg",
            ),
            e.images,
        )
        assertEquals(url, e.url)
        assertNull(FvgCaves.parsePage("<html>Not Found</html>", "fvg:38", url, 0))
    }
}
