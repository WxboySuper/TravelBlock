package com.travelblock.app.domain.engine

import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.FlightItinerary
import com.travelblock.app.domain.model.TripPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ItineraryPlannerTest {
    @Test
    fun `planner returns a connecting chain with requested leg count`() {
        val origin = airport("AAA", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 30.0)
        val candidates = listOf(airport("HUB", 0.0, 15.0), airport("ALT", 5.0, 20.0))

        val trip = ItineraryPlanner.plan(ItineraryRequest(origin, destination, candidates, ItineraryTrip(TripPreset("test", "Test", 2), 25)))

        assertNotNull(trip)
        assertEquals(listOf("AAA", "HUB", "ZZZ"), trip?.airports?.map(Airport::code))
        assertEquals(LegTimes.forStops(trip!!.airports).sum(), trip.focusMinutes)
        assertEquals(LegTimes.forStops(trip.airports), trip.legDurationsMinutes)
    }

    @Test
    fun `connections use a major hub even when a small airport sits closer to the ideal point`() {
        val origin = airport("AAA", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 30.0)
        val small = airport("SML", 0.0, 15.0)
        val hub = airport("DEN", 0.0, 18.0)

        val trip = ItineraryPlanner.plan(ItineraryRequest(origin, destination, listOf(small, hub), ItineraryTrip(TripPreset("test", "Test", 2), 25)))

        assertEquals(listOf("AAA", "DEN", "ZZZ"), trip?.airports?.map(Airport::code))
    }

    @Test
    fun `a hub in the same city as the start is not used as the first stop`() {
        val origin = airport("RVS", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 30.0)
        val sameCityHub = airport("DEN", 0.0, 0.1)
        val farHub = airport("DFW", 0.0, 3.0)

        val trip = ItineraryPlanner.plan(
            ItineraryRequest(origin, destination, listOf(sameCityHub, farHub), ItineraryTrip(TripPreset("test", "Test", 3), 120)),
        )

        assertEquals("DFW", trip?.airports?.get(1)?.code)
    }

    @Test
    fun `planner rejects impossible route and same airport`() {
        val origin = airport("AAA", 0.0, 0.0)
        val preset = TripPreset("test", "Test", 2)
        val trip = ItineraryTrip(preset, 25)
        assertNull(ItineraryPlanner.plan(ItineraryRequest(origin, origin, emptyList(), trip)))
        assertNull(ItineraryPlanner.plan(ItineraryRequest(origin, airport("ZZZ", 0.0, 30.0), emptyList(), trip)))
    }

    @Test
    fun `planner supports twenty four legs when only one connecting airport is nearby`() {
        val origin = airport("AAA", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 0.01)
        val hub = airport("HUB", 1.0, 0.005)
        val itinerary = ItineraryPlanner.plan(
            ItineraryRequest(origin, destination, listOf(hub), ItineraryTrip(TripPreset("planned", "Planned", 24), 30)),
        )

        assertEquals(25, itinerary?.airports?.size)
        assertEquals(24, itinerary?.preset?.legCount)
        assertEquals("HUB", itinerary?.airports?.get(12)?.code)
    }

    @Test
    fun `transpacific planner can route through a realistic hub`() {
        val origin = airport("KJFK", 40.64, -73.78)
        val destination = airport("RJTT", 35.55, 139.78).copy(iata = "HND", country = "JP")
        val anc = airport("PANC", 61.17, -149.99).copy(iata = "ANC")
        val hnl = airport("PHNL", 21.32, -157.92).copy(iata = "HNL")
        val kef = airport("BIKF", 63.98, -22.61).copy(iata = "KEF", country = "IS")

        val trip = ItineraryPlanner.plan(
            ItineraryRequest(origin, destination, listOf(anc, hnl, kef), ItineraryTrip(TripPreset("long", "Transpacific", 2), 25)),
        )

        assertEquals("PANC", trip?.airports?.get(1)?.code)
    }

    @Test
    fun `layover is fifteen minutes after each fourth leg`() {
        assertEquals(FlightItinerary.STANDARD_LAYOVER_MINUTES, FlightItinerary.layoverMinutesAfter(1))
        assertEquals(FlightItinerary.LONG_LAYOVER_MINUTES, FlightItinerary.layoverMinutesAfter(4))
        assertEquals(FlightItinerary.LONG_LAYOVER_MINUTES, FlightItinerary.layoverMinutesAfter(8))
    }

    @Test
    fun `falls back to far non-hub airport when all major hubs are within 60 miles of ends`() {
        val origin = airport("AAA", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 30.0)
        val nearOriginHub = airport("DEN", 0.0, 0.1)
        val nearDestHub = airport("DFW", 0.0, 29.9)
        val farSmall = airport("SML", 0.0, 15.0)

        val trip = ItineraryPlanner.plan(
            ItineraryRequest(
                origin = origin,
                destination = destination,
                airports = listOf(nearOriginHub, nearDestHub, farSmall),
                trip = ItineraryTrip(TripPreset("test", "Test", 3), 120),
            ),
        )

        assertEquals(listOf("AAA", "SML", "DFW", "ZZZ"), trip?.airports?.map(Airport::code))
    }

    @Test
    fun `falls back to non-hub airports when no major hubs exist`() {
        val origin = airport("AAA", 0.0, 0.0)
        val destination = airport("ZZZ", 0.0, 30.0)
        val smallA = airport("SMA", 0.0, 10.0)
        val smallB = airport("SMB", 0.0, 20.0)

        val trip = ItineraryPlanner.plan(
            ItineraryRequest(
                origin = origin,
                destination = destination,
                airports = listOf(smallA, smallB),
                trip = ItineraryTrip(TripPreset("test", "Test", 3), 120),
            ),
        )

        assertEquals(listOf("AAA", "SMA", "SMB", "ZZZ"), trip?.airports?.map(Airport::code))
        assertEquals(LegTimes.forStops(trip!!.airports).sum(), trip.focusMinutes)
    }

    private fun airport(code: String, latitude: Double, longitude: Double) = Airport(
        code, "K$code", code, code, code, null, "United States", latitude, longitude, null,
    )
}
