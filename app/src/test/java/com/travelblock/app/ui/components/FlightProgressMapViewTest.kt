package com.travelblock.app.ui.components

import com.travelblock.app.domain.model.FlightMapModel
import com.travelblock.app.domain.model.GeoPoint
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightProgressMapViewTest {
    private val sampleMap = FlightMapModel(
        route = listOf(
            GeoPoint(35.2456, -97.4721),
            GeoPoint(35.3931, -97.6007),
        ),
        aircraftPosition = GeoPoint(35.3193, -97.5364),
        progress = 0.5,
    )

    @Test
    fun includesLanguageTitleAndZoomableViewport() {
        val html = buildFlightProgressMapHtml(
            flightMap = sampleMap,
            originCode = "KOUN",
            destinationCode = "KOKC",
            progressLabel = "12m left",
        )

        assertTrue(html.contains("<html lang=\"en\">"))
        assertTrue(html.contains("<title>Flight progress map</title>"))
        assertTrue(html.contains("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">"))
        assertFalse(html.contains("maximum-scale=1.0"))
        assertFalse(html.contains("user-scalable=no"))
    }

    @Test
    fun includesAccessibleCanvasSemanticsAndFallbackSync() {
        val html = buildFlightProgressMapHtml(
            flightMap = sampleMap,
            originCode = "KOUN",
            destinationCode = "KOKC",
            progressLabel = "12m left",
        )

        val expectedLabel = "Flight progress map from KOUN to KOKC, 50% complete (12m left)"
        assertTrue(
            html.contains(
                "<canvas id=\"mapCanvas\" role=\"img\" aria-label=\"$expectedLabel\">$expectedLabel</canvas>",
            ),
        )
        assertTrue(html.contains("canvas.setAttribute('aria-label', message);"))
        assertTrue(html.contains("canvas.textContent = message;"))
    }

    @Test
    fun escapesHtmlInCanvasLabelAndFallbackContent() {
        val html = buildFlightProgressMapHtml(
            flightMap = sampleMap,
            originCode = "K\"O<U&N",
            destinationCode = "K'O>K",
            progressLabel = "10m & <soon>",
        )

        val expectedLabel =
            "Flight progress map from K&quot;O&lt;U&amp;N to K&#39;O&gt;K, 50% complete (10m &amp; &lt;soon&gt;)"
        assertTrue(
            html.contains(
                "<canvas id=\"mapCanvas\" role=\"img\" aria-label=\"$expectedLabel\">$expectedLabel</canvas>",
            ),
        )
        assertTrue(html.contains("<div class=\"hud\">50% • 10m &amp; &lt;soon&gt;</div>"))
        assertTrue(
            html.contains(
                "<div class=\"labels\"><span>K&quot;O&lt;U&amp;N</span><span>K&#39;O&gt;K</span></div>",
            ),
        )
    }

    @Test
    fun appliesHighContrastDarkScrimsToHudAndAirportLabels() {
        val html = buildFlightProgressMapHtml(
            flightMap = sampleMap,
            originCode = "KOUN",
            destinationCode = "KOKC",
            progressLabel = "12m left",
        )

        val hudCss = Regex("""\.hud\s*\{[^}]*\}""").find(html)?.value.orEmpty()
        val labelChipCss = Regex("""\.labels\s+span\s*\{[^}]*\}""").find(html)?.value.orEmpty()

        assertTrue(hudCss.contains("background: rgba(6, 17, 29, 0.85);"))
        assertFalse(hudCss.contains("rgba(255,255,255,0.14)"))
        assertTrue(labelChipCss.contains("background: rgba(6, 17, 29, 0.85);"))
        assertTrue(labelChipCss.contains("border-radius:"))
        assertTrue(labelChipCss.contains("padding:"))
    }
}
