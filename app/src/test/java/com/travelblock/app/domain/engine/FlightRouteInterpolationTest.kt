package com.travelblock.app.domain.engine

import com.travelblock.app.domain.model.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlightRouteInterpolationTest {
    @Test
    fun buildRouteIncludesEndpoints() {
        val origin = GeoPoint(latitude = 35.2208, longitude = -97.4395)
        val destination = GeoPoint(latitude = 36.1984, longitude = -95.8881)

        val route = FlightRouteInterpolation.buildRoute(origin, destination, sampleCount = 8)

        assertEquals(8, route.size)
        assertEquals(origin, route.first())
        assertEquals(destination, route.last())
    }

    @Test
    fun interpolateReturnsExpectedPointsAlongRoute() {
        val origin = GeoPoint(latitude = 35.2208, longitude = -97.4395)
        val destination = GeoPoint(latitude = 36.1984, longitude = -95.8881)

        assertEquals(origin, FlightRouteInterpolation.interpolate(origin, destination, progress = 0.0))
        assertEquals(destination, FlightRouteInterpolation.interpolate(origin, destination, progress = 1.0))

        val midpoint = FlightRouteInterpolation.interpolate(origin, destination, progress = 0.5)
        assertTrue(midpoint.latitude in 35.0..37.0)
        assertTrue(midpoint.longitude in -98.0..-95.0)
    }
}
