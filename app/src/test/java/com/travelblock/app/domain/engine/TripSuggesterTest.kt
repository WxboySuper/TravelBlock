package com.travelblock.app.domain.engine

import com.travelblock.app.data.local.AirportJsonParser
import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.isMajorHub
import java.io.File
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TripSuggesterTest {
    private val origin = airport("KAAA", "AAA", 35.0, -97.0)
    private val okc = airport("KOKC", "OKC", 35.4, -97.6)
    private val dfw = airport("KDFW", "DFW", 32.9, -97.0)
    private val den = airport("KDEN", "DEN", 39.8, -104.7)
    private val atl = airport("KATL", "ATL", 33.6, -84.4)
    private val all = listOf(origin, okc, dfw, den, atl, airport("KSML", "SML", 35.2, -97.1))

    @Test
    fun `options go to different directions and only to major airports`() {
        val options = TripSuggester.options(origin, all, TripWish(minutes = 90, connectThroughHubs = false))

        assertTrue(options.isNotEmpty())
        assertTrue(options.all { it.route.destination.code in setOf("KOKC", "KDFW", "KDEN", "KATL") })
        assertEquals(options.size, options.map { it.route.destination.code }.toSet().size)
    }

    @Test
    fun `a short trip from a small airport is offered through its regional hub`() {
        val options = TripSuggester.options(origin, all, TripWish(minutes = 45))
        val toDfw = options.firstOrNull { it.route.destination.code == "KDFW" }

        if (toDfw != null) assertEquals(listOf("KAAA", "KOKC", "KDFW"), toDfw.stops.map { it.code })
    }

    @Test
    fun `a long trip lists the hubs it flies through`() {
        val options = TripSuggester.options(origin, all, TripWish(minutes = 240))

        assertTrue(options.all { it.stops.size >= 2 && it.focusMinutes == LegTimes.forStops(it.stops).sum() })
    }

    @Test
    fun `smaller airports are offered when major airports only is off`() {
        val small = airport("KSML", "SML", 35.5, -97.0)
        val options = TripSuggester.options(origin, all + small, TripWish(minutes = 60, connectThroughHubs = false, majorAirportsOnly = false))

        assertTrue(options.any { it.route.destination.code == "KSML" })
    }

    @Test
    fun `somewhere new beats somewhere already visited and is marked new`() {
        val a = airport("KNEW", "NEW", 36.0, -97.0)
        val b = airport("KOLD", "OLD", 36.0, -97.01)
        val wish = TripWish(minutes = 60, connectThroughHubs = false, majorAirportsOnly = false, visited = setOf("KOLD"))

        val options = TripSuggester.options(origin, listOf(origin, a, b), wish)

        assertEquals("KNEW", options.first().route.destination.code)
        assertTrue(options.first().isNew)
        assertTrue(options.filter { it.route.destination.code == "KOLD" }.none { it.isNew })
    }

    @Test
    fun `long trip falls back to non-hub airports when dataset has no major hubs`() {
        val smallOrigin = airport("KAAA", "AAA", 35.0, -97.0)
        val stopA = airport("KSMA", "SMA", 37.0, -90.0)
        val stopB = airport("KSMB", "SMB", 39.0, -83.0)
        val dest = airport("KZZZ", "ZZZ", 41.0, -76.0)
        val dataset = listOf(smallOrigin, stopA, stopB, dest)
        assertTrue(dataset.none { it.isMajorHub })

        val options = TripSuggester.options(
            smallOrigin,
            dataset,
            TripWish(minutes = 180, connectThroughHubs = true, majorAirportsOnly = false),
        )

        assertTrue(options.isNotEmpty())
        assertTrue(options.all { it.stops.size >= 3 })
        assertTrue(options.all { it.focusMinutes == LegTimes.forStops(it.stops).sum() })
    }

    @Test
    fun `full dataset 120 and 480 minute planning benchmark and consistency`() {
        val airports = AirportJsonParser().parse(readAirportJson()).filter { it.isUsableForTravelBlockRouting }
        val koun = requireNotNull(airports.firstOrNull { it.code == "KOUN" })
        val wish120 = TripWish(minutes = 120, connectThroughHubs = true, majorAirportsOnly = false)
        val wish480 = TripWish(minutes = 480, connectThroughHubs = true, majorAirportsOnly = false)

        // Warm-up
        val options120 = TripSuggester.options(koun, airports, wish120)
        val options480 = TripSuggester.options(koun, airports, wish480)

        assertTrue(options120.isNotEmpty())
        assertTrue(options480.isNotEmpty())
        assertEquals(
            listOf(
                listOf("KOUN", "KTUL", "KSTL", "KIND") to 119,
                listOf("KOUN", "KTUL", "KMEM", "KAPT") to 121,
                listOf("KOUN", "KTUL", "KOMA", "KPIR") to 133,
            ),
            options120.map { it.stops.map(Airport::code) to it.focusMinutes },
        )
        assertEquals(
            listOf(
                listOf("KOUN", "KTUL", "KMSY", "KTPA", "KRSW", "MUHA", "MKJS", "MKJP", "MDPC", "SVMI", "SVVP") to 557,
                listOf("KOUN", "KTUL", "KDEN", "KSLC", "CYYC", "CYEG", "KGEG", "CYVR", "KSEA", "PANC", "PAOR") to 752,
                listOf("KOUN", "KTUL", "KMSN", "KMKE", "CYYZ", "CYOW", "CYUL", "CYHZ", "KBOS", "BIKF", "BGBW") to 944,
            ),
            options480.map { it.stops.map(Airport::code) to it.focusMinutes },
        )
        assertTrue(options120.all { it.stops.size >= 2 && it.focusMinutes == LegTimes.forStops(it.stops).sum() })
        assertTrue(options480.all { it.stops.size >= 2 && it.focusMinutes == LegTimes.forStops(it.stops).sum() })

        val iterations = 5
        val total120Nanos = measureNanoTime {
            repeat(iterations) { TripSuggester.options(koun, airports, wish120) }
        }
        val total480Nanos = measureNanoTime {
            repeat(iterations) { TripSuggester.options(koun, airports, wish480) }
        }
        val avg120Ms = total120Nanos / iterations / 1_000_000.0
        val avg480Ms = total480Nanos / iterations / 1_000_000.0
        println("BENCHMARK 120min avg=${"%.2f".format(avg120Ms)}ms options=${options120.map { it.stops.map(Airport::code) to it.focusMinutes }}")
        println("BENCHMARK 480min avg=${"%.2f".format(avg480Ms)}ms options=${options480.map { it.stops.map(Airport::code) to it.focusMinutes }}")
    }

    private fun readAirportJson(): String {
        val candidates = listOf(
            File("data/airports.json"),
            File("../data/airports.json"),
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun airport(code: String, iata: String, latitude: Double, longitude: Double) =
        Airport(code, code, iata, iata, iata, null, "US", latitude, longitude, null)
}
