package com.travelblock.app.data.repository

import com.travelblock.app.data.database.FlightLogEntity
import com.travelblock.app.data.database.FlightLogStatus
import com.travelblock.app.data.database.PointsTransactionEntity
import com.travelblock.app.domain.model.ActiveFlight
import com.travelblock.app.domain.model.ActiveFlightStatus
import com.travelblock.app.domain.model.ActiveItinerarySchedule
import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.SeatOption
import com.travelblock.app.domain.model.TicketClass
import com.travelblock.app.testing.FakeSettingsRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlightCompletionPersistenceTest {

    @Test
    fun singleLegCompletionPersistsAllFieldsPointsAirportAndClearsSession() = runTest {
        val fixture = createFixture()
        fixture.sessions.saveActiveFlight(baseFlight)
        val endedAt = start.plusSeconds(31 * 60)
        val expectedId = UUID.nameUUIDFromBytes(
            "${baseFlight.flightNumber}:${baseFlight.startedAt.toEpochMilli()}".toByteArray(),
        ).toString()

        val returnedId = fixture.persistence.persist(
            FlightCompletionRequest(
                flight = baseFlight,
                status = FlightLogStatus.COMPLETED,
                endedAt = endedAt,
            ),
        )

        assertEquals(expectedId, returnedId)
        assertEquals(expectedId, fixture.persistence.flightId(baseFlight))

        val log = fixture.flightLogs.logsById.values.single()
        assertEquals(
            FlightLogEntity(
                id = expectedId,
                flightNumber = "TB123",
                originCode = "KOUN",
                destinationCode = "KOKC",
                durationMinutes = 30,
                distanceMiles = 60.0,
                status = FlightLogStatus.COMPLETED.name,
                startedAt = start.toEpochMilli(),
                endedAt = endedAt.toEpochMilli(),
                seat = "18A",
                pointsEarned = 37,
                focusObjective = "Draft architecture doc",
                focusTag = "Deep Work",
                todoistTaskId = "task-42",
                todoistTaskContent = "Finish spec",
            ),
            log,
        )

        val tx = fixture.points.transactionsById.values.single()
        assertEquals(
            PointsTransactionEntity(
                id = expectedId,
                amount = 37,
                reason = "Completed flight",
                createdAt = endedAt.toEpochMilli(),
                relatedFlightId = expectedId,
            ),
            tx,
        )
        assertEquals("KOKC", fixture.settings.currentAirportCode)
        assertNull(fixture.sessions.flight)
    }

    @Test
    fun multiLegLayoverTransitionSavesLayoverSessionAndAccumulatesPoints() = runTest {
        val fixture = createFixture()
        val tripLeg = baseFlight.copy(
            itineraryCodes = "KOUN,KOKC,KTUL",
            itineraryLabel = "Domestic",
            itineraryLegIndex = 0,
            itineraryLegCount = 2,
            itineraryDistanceMiles = 120.0,
            itineraryPointsEarned = 10,
            itinerarySchedule = ActiveItinerarySchedule(
                legDurationsMinutes = listOf(30, 30),
                breakDurationsMinutes = listOf(7),
            ),
        )

        val layover = fixture.persistence.createLayoverSession(
            flight = tripLeg,
            pointsEarned = 37,
            layoverStart = tripLeg.plannedArrivalAt,
        )
        assertEquals(ActiveFlightStatus.Layover, layover.status)
        assertEquals(47, layover.itineraryPointsEarned)
        assertEquals(
            tripLeg.plannedArrivalAt.toEpochMilli() + Duration.ofMinutes(7).toMillis(),
            layover.layoverEndsAtEpochMillis,
        )

        fixture.persistence.persist(
            FlightCompletionRequest(
                flight = tripLeg,
                status = FlightLogStatus.COMPLETED,
                endedAt = tripLeg.plannedArrivalAt,
                pointsEarned = 37,
                sessionAfter = layover,
            ),
        )

        assertEquals(1, fixture.flightLogs.logsById.size)
        assertEquals(1, fixture.points.transactionsById.size)
        assertEquals("KOKC", fixture.settings.currentAirportCode)
        assertEquals(layover, fixture.sessions.flight)
    }

    @Test
    fun finalItineraryLegAwardsLongHaulTripBonusAndClearsSession() = runTest {
        val fixture = createFixture()
        val finalLeg = baseFlight.copy(
            origin = TestAirports.oklahomaCity,
            destination = TestAirports.tulsa,
            flightNumber = "TB123L2",
            itineraryCodes = "KOUN,KOKC,KTUL",
            itineraryLegIndex = 1,
            itineraryLegCount = 2,
            itineraryDistanceMiles = 120.0,
        )
        fixture.sessions.saveActiveFlight(finalLeg)

        val flightId = fixture.persistence.persist(
            FlightCompletionRequest(
                flight = finalLeg,
                status = FlightLogStatus.COMPLETED,
                endedAt = finalLeg.plannedArrivalAt,
                pointsEarned = 37,
                tripBonus = 20,
                sessionAfter = null,
            ),
        )

        assertEquals(2, fixture.points.transactionsById.size)
        val bonusTx = fixture.points.transactionsById["$flightId-trip-bonus"]
        assertEquals(
            PointsTransactionEntity(
                id = "$flightId-trip-bonus",
                amount = 20,
                reason = "Completed long-haul trip",
                createdAt = finalLeg.plannedArrivalAt.toEpochMilli(),
                relatedFlightId = flightId,
            ),
            bonusTx,
        )
        assertEquals("KTUL", fixture.settings.currentAirportCode)
        assertNull(fixture.sessions.flight)
    }

    @Test
    fun diversionUsesFocusedDurationLandedAirportAndDivertedReason() = runTest {
        val fixture = createFixture()
        fixture.sessions.saveActiveFlight(baseFlight)
        val endedAt = start.plusSeconds(15 * 60)

        val flightId = fixture.persistence.persist(
            FlightCompletionRequest(
                flight = baseFlight,
                status = FlightLogStatus.DIVERTED,
                endedAt = endedAt,
                pointsEarned = 9,
                focusedDuration = Duration.ofMinutes(15),
                landedAirport = TestAirports.wileyPost,
                tripBonus = 0,
                sessionAfter = null,
            ),
        )

        val log = fixture.flightLogs.logsById.getValue(flightId)
        assertEquals(FlightLogStatus.DIVERTED.name, log.status)
        assertEquals(15, log.durationMinutes)
        assertEquals("KPWA", log.destinationCode)
        assertEquals(9, log.pointsEarned)
        assertEquals(endedAt.toEpochMilli(), log.endedAt)

        val tx = fixture.points.transactionsById.getValue(flightId)
        assertEquals("Diverted flight", tx.reason)
        assertEquals(9, tx.amount)
        assertEquals(1, fixture.points.transactionsById.size)
        assertEquals("KPWA", fixture.settings.currentAirportCode)
        assertNull(fixture.sessions.flight)
    }

    @Test
    fun idempotentReExecutionProducesIdenticalIdsWithoutDuplicatingRows() = runTest {
        val fixture = createFixture()
        val request = FlightCompletionRequest(
            flight = baseFlight,
            status = FlightLogStatus.COMPLETED,
            endedAt = baseFlight.plannedArrivalAt,
            pointsEarned = 37,
            tripBonus = 20,
            sessionAfter = null,
        )

        val firstId = fixture.persistence.persist(request)
        val secondId = fixture.persistence.persist(request)

        assertEquals(firstId, secondId)
        assertEquals(1, fixture.flightLogs.logsById.size)
        assertEquals(2, fixture.points.transactionsById.size)
        assertEquals(57, fixture.points.getPointsBalance())
        assertEquals("KOKC", fixture.settings.currentAirportCode)
        assertNull(fixture.sessions.flight)
    }

    private fun createFixture(): Fixture {
        val flightLogs = ReplacingFakeFlightLogRepository()
        val points = ReplacingFakePointsRepository()
        val settings = FakeSettingsRepository()
        val sessions = FakeActiveFlightSessionRepository()
        val persistence = FlightCompletionPersistence(
            flightLogRepository = flightLogs,
            pointsRepository = points,
            settingsRepository = settings.repository,
            activeFlightSessionRepository = sessions,
        )
        return Fixture(flightLogs, points, settings, sessions, persistence)
    }

    private data class Fixture(
        val flightLogs: ReplacingFakeFlightLogRepository,
        val points: ReplacingFakePointsRepository,
        val settings: FakeSettingsRepository,
        val sessions: FakeActiveFlightSessionRepository,
        val persistence: FlightCompletionPersistence,
    )

    private val start = Instant.parse("2026-05-19T20:00:00Z")
    private val baseFlight = ActiveFlight(
        origin = TestAirports.norman,
        destination = TestAirports.oklahomaCity,
        durationMinutes = 30,
        distanceMiles = 60.0,
        seat = SeatOption("18A", "18A", TicketClass.Standard, 0, "Standard aisle"),
        flightNumber = "TB123",
        startedAt = start,
        plannedArrivalAt = start.plusSeconds(30 * 60),
        focusObjective = "Draft architecture doc",
        focusTag = "Deep Work",
        todoistTaskId = "task-42",
        todoistTaskContent = "Finish spec",
    )

    private class ReplacingFakeFlightLogRepository : FlightLogRepository {
        val logsById = linkedMapOf<String, FlightLogEntity>()
        private val flow = MutableStateFlow<List<FlightLogEntity>>(emptyList())

        override fun observeFlightLogs(): Flow<List<FlightLogEntity>> = flow
        override suspend fun getFlightLogs(): List<FlightLogEntity> = logsById.values.toList()
        override suspend fun getFlightById(id: String): FlightLogEntity? = logsById[id]
        override suspend fun insertFlightLog(flightLog: FlightLogEntity) {
            logsById[flightLog.id] = flightLog
            flow.value = logsById.values.toList()
        }
    }

    private class ReplacingFakePointsRepository : PointsRepository {
        val transactionsById = linkedMapOf<String, PointsTransactionEntity>()
        private val transactionFlow = MutableStateFlow<List<PointsTransactionEntity>>(emptyList())
        private val balanceFlow = MutableStateFlow(0)

        override fun observePointsBalance(): Flow<Int> = balanceFlow
        override fun observeTransactions(): Flow<List<PointsTransactionEntity>> = transactionFlow
        override suspend fun getPointsBalance(): Int = balanceFlow.value
        override suspend fun insertTransaction(transaction: PointsTransactionEntity) {
            transactionsById[transaction.id] = transaction
            val list = transactionsById.values.toList()
            transactionFlow.value = list
            balanceFlow.value = list.sumOf { it.amount }
        }
    }

    private class FakeActiveFlightSessionRepository : ActiveFlightSessionRepository {
        var flight: ActiveFlight? = null
        override suspend fun getActiveFlight(): ActiveFlight? = flight
        override suspend fun saveActiveFlight(activeFlight: ActiveFlight) { flight = activeFlight }
        override suspend fun clearActiveFlight() { flight = null }
    }

    private object TestAirports {
        val norman = Airport("KOUN", "KOUN", "OUN", "Norman Airport", "Norman", "Oklahoma", "US", 35.0, -97.0, 1_000)
        val oklahomaCity = Airport("KOKC", "KOKC", "OKC", "Oklahoma City Airport", "Oklahoma City", "Oklahoma", "US", 35.4, -97.6, 1_000)
        val wileyPost = Airport("KPWA", "KPWA", "PWA", "Wiley Post Airport", "Wiley Post", "Oklahoma", "US", 35.2, -97.3, 1_000)
        val tulsa = Airport("KTUL", "KTUL", "TUL", "Tulsa Airport", "Tulsa", "Oklahoma", "US", 36.2, -95.9, 1_000)
    }
}
