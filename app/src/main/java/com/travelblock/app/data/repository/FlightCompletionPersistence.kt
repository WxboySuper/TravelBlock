package com.travelblock.app.data.repository

import com.travelblock.app.data.database.FlightLogEntity
import com.travelblock.app.data.database.FlightLogStatus
import com.travelblock.app.data.database.PointsTransactionEntity
import com.travelblock.app.data.settings.AirportCode
import com.travelblock.app.data.settings.SettingsRepository
import com.travelblock.app.domain.engine.FlightRewardCalculator
import com.travelblock.app.domain.model.ActiveFlight
import com.travelblock.app.domain.model.ActiveFlightStatus
import com.travelblock.app.domain.model.Airport
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class FlightCompletionRequest(
    val flight: ActiveFlight,
    val status: FlightLogStatus,
    val endedAt: Instant,
    val pointsEarned: Int? = null,
    val focusedDuration: Duration? = null,
    val landedAirport: Airport? = null,
    val tripBonus: Int = 0,
    val sessionAfter: ActiveFlight? = null,
)

class FlightCompletionPersistence(
    private val flightLogRepository: FlightLogRepository,
    private val pointsRepository: PointsRepository,
    private val settingsRepository: SettingsRepository,
    private val activeFlightSessionRepository: ActiveFlightSessionRepository? = null,
) {
    fun flightId(flight: ActiveFlight): String = Companion.flightId(flight)

    fun createLayoverSession(
        flight: ActiveFlight,
        pointsEarned: Int,
        layoverStart: Instant = flight.plannedArrivalAt,
    ): ActiveFlight = Companion.createLayoverSession(
        flight = flight,
        pointsEarned = pointsEarned,
        layoverStart = layoverStart,
    )

    suspend fun persist(request: FlightCompletionRequest): String {
        val flight = request.flight
        val resolvedPointsEarned = request.pointsEarned ?: when (request.status) {
            FlightLogStatus.COMPLETED -> FlightRewardCalculator.completedReward(flight)
            FlightLogStatus.DIVERTED -> 0
        }
        val flightId = flightId(flight)
        val endedAtMillis = request.endedAt.toEpochMilli()
        val destinationCode = request.landedAirport?.code ?: flight.destination.code

        flightLogRepository.insertFlightLog(
            buildFlightLog(
                request = request,
                flightId = flightId,
                pointsEarned = resolvedPointsEarned,
            ),
        )
        pointsRepository.insertTransaction(
            buildFlightPoints(
                request = request,
                flightId = flightId,
                pointsEarned = resolvedPointsEarned,
            ),
        )
        if (request.tripBonus > 0) {
            pointsRepository.insertTransaction(
                PointsTransactionEntity(
                    id = "$flightId-trip-bonus",
                    amount = request.tripBonus,
                    reason = "Completed long-haul trip",
                    createdAt = endedAtMillis,
                    relatedFlightId = flightId,
                ),
            )
        }
        settingsRepository.setCurrentAirportCode(AirportCode(destinationCode))
        if (request.sessionAfter != null) {
            activeFlightSessionRepository?.saveActiveFlight(request.sessionAfter)
        } else {
            activeFlightSessionRepository?.clearActiveFlight()
        }
        return flightId
    }

    private fun buildFlightLog(
        request: FlightCompletionRequest,
        flightId: String,
        pointsEarned: Int,
    ): FlightLogEntity {
        val flight = request.flight
        val duration = request.focusedDuration?.toMinutes()?.toInt() ?: flight.durationMinutes
        return FlightLogEntity(
            id = flightId,
            flightNumber = flight.flightNumber,
            originCode = flight.origin.code,
            destinationCode = request.landedAirport?.code ?: flight.destination.code,
            durationMinutes = duration,
            distanceMiles = flight.distanceMiles,
            status = request.status.name,
            startedAt = flight.startedAt.toEpochMilli(),
            endedAt = request.endedAt.toEpochMilli(),
            seat = flight.seat.label,
            pointsEarned = pointsEarned,
            focusObjective = flight.focusObjective,
            focusTag = flight.focusTag,
            todoistTaskId = flight.todoistTaskId,
            todoistTaskContent = flight.todoistTaskContent,
        )
    }

    private fun buildFlightPoints(
        request: FlightCompletionRequest,
        flightId: String,
        pointsEarned: Int,
    ): PointsTransactionEntity = PointsTransactionEntity(
        id = flightId,
        amount = pointsEarned,
        reason = if (request.status == FlightLogStatus.COMPLETED) "Completed flight" else "Diverted flight",
        createdAt = request.endedAt.toEpochMilli(),
        relatedFlightId = flightId,
    )

    companion object {
        fun flightId(flight: ActiveFlight): String =
            UUID.nameUUIDFromBytes(
                "${flight.flightNumber}:${flight.startedAt.toEpochMilli()}".toByteArray(),
            ).toString()

        fun createLayoverSession(
            flight: ActiveFlight,
            pointsEarned: Int,
            layoverStart: Instant = flight.plannedArrivalAt,
        ): ActiveFlight {
            val breakMinutes = flight.breakAfterLeg(flight.itineraryLegIndex)
            return flight.copy(
                status = ActiveFlightStatus.Layover,
                itineraryPointsEarned = flight.itineraryPointsEarned + pointsEarned,
                layoverEndsAtEpochMillis = layoverStart.toEpochMilli() +
                    Duration.ofMinutes(breakMinutes.toLong()).toMillis(),
            )
        }
    }
}
