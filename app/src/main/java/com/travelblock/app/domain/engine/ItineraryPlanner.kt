package com.travelblock.app.domain.engine

import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.FlightItinerary
import com.travelblock.app.domain.model.ItinerarySchedule
import com.travelblock.app.domain.model.GeoPoint
import com.travelblock.app.domain.model.TripPreset
import com.travelblock.app.domain.model.isMajorHub
import com.travelblock.app.domain.model.isSecondaryHub
import kotlin.math.abs

object ItineraryPlanner {
    private const val SECONDARY_HUB_PENALTY_MILES = 400.0
    private const val MIN_LEGS_FOR_ORIGIN_HUB = 3
    private const val MIN_LEGS_FOR_DESTINATION_HUB = 4
    private const val LONG_HAUL_PREFERRED_HUB_MIN_MILES = 5_000.0
    private const val PREFERRED_HUB_BONUS_MILES = -1_500.0

    /**
     * A stop closer than this to the start or the end of the trip is the same city, not a connection: the leg to it
     * would still be given a whole focus block and a ten mile hop would take forty minutes.
     */
    private const val MIN_STOP_SEPARATION_MILES = 60.0

    private val US_OUTBOUND_PREFERRED_HUBS = setOf("KEF", "LHR", "NRT", "HNL", "ANC", "DOH", "DXB")
    private val GLOBAL_PREFERRED_HUBS = setOf("LHR", "CDG", "FRA", "DOH", "DXB", "HKG", "NRT", "SIN", "HNL", "ANC")

    fun plan(request: ItineraryRequest): FlightItinerary? {
        val (origin, destination, airports, trip) = request
        val preset = trip.preset
        if (origin.code == destination.code || trip.focusMinutes <= 0) return null
        val context = buildRouteContext(origin, destination, airports)
        val route = mutableListOf<Airport>()
        val excluded = mutableSetOf<String>()
        for (index in 1 until preset.legCount) {
            val stop = selectStop(index, preset.legCount, excluded, context) ?: return null
            route += stop
            excluded += stop.code
        }
        val airportsInOrder = listOf(origin) + route + destination
        // Every flight takes as long as its distance says, whatever focus block the trip was sized from.
        val legMinutes = LegTimes.forStops(airportsInOrder)
        return FlightItinerary(
            preset = preset,
            airports = airportsInOrder,
            schedule = ItinerarySchedule(
                focusMinutes = legMinutes.sum(),
                legDurationsMinutes = legMinutes,
                breakDurationsMinutes = trip.breakDurationsMinutes,
            ),
        )
    }

    private fun buildRouteContext(origin: Airport, destination: Airport, airports: List<Airport>): RouteContext {
        val usableAirports = airports.filter {
            it.isUsableForTravelBlockRouting && it.code != origin.code && it.code != destination.code
        }
        val candidates = CandidatePool(
            usableAirports = usableAirports,
            usableMajorHubs = usableAirports.filter { it.isMajorHub },
        )
        val originToDestinationMiles = AirportRouteEngine.distanceMiles(
            origin.latitude, origin.longitude, destination.latitude, destination.longitude,
        )
        val preferredHubCodes = if (originToDestinationMiles >= LONG_HAUL_PREFERRED_HUB_MIN_MILES) {
            preferredHubCodes(origin, destination)
        } else {
            emptySet()
        }
        return RouteContext(origin, destination, candidates, preferredHubCodes)
    }

    private fun selectStop(
        index: Int,
        legCount: Int,
        excluded: Set<String>,
        context: RouteContext,
    ): Airport? {
        val target = stopTarget(index, legCount, context)
        val directHub = if (legCount == 2) {
            HubRouting.connect(context.origin, context.destination, context.candidates.usableMajorHubs)?.hub
        } else {
            null
        }
        return directHub
            ?: chooseStop(target, excluded, context)
            ?: chooseRepeatedStop(target, context)
    }

    /**
     * Where the next stop should be near. Evenly spaced along the route, except that a small airport first
     * connects through its own regional hub: the first stop sits by a small origin, the last by a small destination.
     */
    private fun stopTarget(index: Int, legCount: Int, context: RouteContext): GeoPoint {
        val origin = context.origin
        val destination = context.destination
        val nearOrigin = index == 1 && legCount >= MIN_LEGS_FOR_ORIGIN_HUB && !origin.isMajorHub
        val nearDestination = index == legCount - 1 && legCount >= MIN_LEGS_FOR_DESTINATION_HUB && !destination.isMajorHub
        return when {
            nearOrigin -> origin.toPoint()
            nearDestination -> destination.toPoint()
            else -> FlightRouteInterpolation.interpolate(origin.toPoint(), destination.toPoint(), index.toDouble() / legCount)
        }
    }

    private fun chooseRepeatedStop(target: GeoPoint, context: RouteContext): Airport? =
        context.candidates.usableAirports.minByOrNull { stopScore(it, target, context) }

    private fun chooseStop(
        target: GeoPoint,
        excludedCodes: Set<String>,
        context: RouteContext,
    ): Airport? {
        val candidates = context.candidates
        // Connections happen at major hubs; only scan non-hub airports when no far major hub exists.
        candidates.usableMajorHubs.asSequence()
            .filter { it.code !in excludedCodes && isFarFromEnds(it, context) }
            .minByOrNull { stopScore(it, target, context) }
            ?.let { return it }

        candidates.usableAirports.asSequence()
            .filter { !it.isMajorHub && it.code !in excludedCodes && isFarFromEnds(it, context) }
            .minByOrNull { stopScore(it, target, context) }
            ?.let { return it }

        candidates.usableMajorHubs.asSequence()
            .filter { it.code !in excludedCodes }
            .minByOrNull { stopScore(it, target, context) }
            ?.let { return it }

        return candidates.usableAirports.asSequence()
            .filter { !it.isMajorHub && it.code !in excludedCodes }
            .minByOrNull { stopScore(it, target, context) }
    }

    private fun isFarFromEnds(airport: Airport, context: RouteContext): Boolean =
        AirportRouteEngine.distanceMiles(
            context.origin.latitude, context.origin.longitude, airport.latitude, airport.longitude,
        ) >= MIN_STOP_SEPARATION_MILES &&
            AirportRouteEngine.distanceMiles(
                context.destination.latitude, context.destination.longitude, airport.latitude, airport.longitude,
            ) >= MIN_STOP_SEPARATION_MILES

    private fun stopScore(
        airport: Airport,
        target: GeoPoint,
        context: RouteContext,
    ): Double {
        val positionError = distance(airport, target)
        val fromOrigin = AirportRouteEngine.distanceMiles(
            context.origin.latitude, context.origin.longitude, airport.latitude, airport.longitude,
        )
        val toDestination = AirportRouteEngine.distanceMiles(
            airport.latitude, airport.longitude, context.destination.latitude, context.destination.longitude,
        )
        val secondary = if (airport.isSecondaryHub) SECONDARY_HUB_PENALTY_MILES else 0.0
        return positionError + abs(fromOrigin - toDestination) * 0.08 + preferredHubPenalty(airport, context) + secondary
    }

    private fun preferredHubPenalty(airport: Airport, context: RouteContext): Double {
        if (context.preferredHubCodes.isEmpty()) return 0.0
        val hubCode = airport.iata?.uppercase().orEmpty()
        return if (hubCode in context.preferredHubCodes) PREFERRED_HUB_BONUS_MILES else 0.0
    }

    private fun preferredHubCodes(origin: Airport, destination: Airport): Set<String> =
        if (origin.country.equals("US", ignoreCase = true) && !destination.country.equals("US", ignoreCase = true)) {
            US_OUTBOUND_PREFERRED_HUBS
        } else {
            GLOBAL_PREFERRED_HUBS
        }

    private fun distance(airport: Airport, point: GeoPoint): Double = AirportRouteEngine.distanceMiles(
        airport.latitude,
        airport.longitude,
        point.latitude,
        point.longitude,
    )

    private fun Airport.toPoint() = GeoPoint(latitude, longitude)

    private data class CandidatePool(
        val usableAirports: List<Airport>,
        val usableMajorHubs: List<Airport>,
    )

    private data class RouteContext(
        val origin: Airport,
        val destination: Airport,
        val candidates: CandidatePool,
        val preferredHubCodes: Set<String>,
    )
}

data class ItineraryRequest(
    val origin: Airport,
    val destination: Airport,
    val airports: List<Airport>,
    val trip: ItineraryTrip,
)

data class ItineraryTrip(
    val preset: TripPreset,
    val focusMinutes: Int,
    val legDurationsMinutes: List<Int> = emptyList(),
    val breakDurationsMinutes: List<Int> = emptyList(),
)
