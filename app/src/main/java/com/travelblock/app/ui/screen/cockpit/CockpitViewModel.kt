package com.travelblock.app.ui.screen.cockpit

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.travelblock.app.data.database.FlightLogStatus
import com.travelblock.app.data.repository.ActiveFlightSessionRepository
import com.travelblock.app.data.repository.FlightCompletionPersistence
import com.travelblock.app.data.repository.FlightCompletionRequest
import com.travelblock.app.data.repository.FlightLogRepository
import com.travelblock.app.data.repository.PointsRepository
import com.travelblock.app.data.settings.SettingsRepository
import com.travelblock.app.data.settings.UserSettings
import com.travelblock.app.domain.engine.ActiveFlightProgress
import com.travelblock.app.domain.engine.ActiveFlightSnapshot
import com.travelblock.app.domain.engine.DiversionEngine
import com.travelblock.app.domain.engine.FlightRouteInterpolation
import com.travelblock.app.domain.engine.FlightRewardCalculator
import com.travelblock.app.domain.engine.ItineraryRewards
import com.travelblock.app.domain.engine.AirportRouteEngine
import com.travelblock.app.domain.engine.toClockLabel
import com.travelblock.app.domain.engine.toMilesLabel
import com.travelblock.app.domain.model.ActiveFlight
import com.travelblock.app.domain.model.ActiveFlightStatus
import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.DiversionSummary
import com.travelblock.app.domain.model.FlightItinerary
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class CockpitViewModel(
    activeFlight: ActiveFlight?,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val flightLogRepository: FlightLogRepository? = null,
    private val pointsRepository: PointsRepository? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val activeFlightSessionRepository: ActiveFlightSessionRepository? = null,
    private val airports: List<Airport> = emptyList(),
    private val onPrepareForLanding: () -> Unit = {},
    autoTick: Boolean = false,
    flightCompletionPersistence: FlightCompletionPersistence? = null,
) : ViewModel() {
    private val completionPersistence: FlightCompletionPersistence? =
        resolveCompletionPersistence(flightCompletionPersistence)
    var uiState by mutableStateOf(activeFlight.toUiState())
        private set
    private var resultSaved = false
    private var tickerJob: Job? = null
    private var landingAnnouncementSent = false

    init {
        if (autoTick) {
            startTicker()
        }
    }

    private fun resolveCompletionPersistence(
        provided: FlightCompletionPersistence?,
    ): FlightCompletionPersistence? {
        if (provided != null) return provided
        val logs = flightLogRepository ?: return null
        val points = pointsRepository ?: return null
        val settings = settingsRepository ?: return null
        return FlightCompletionPersistence(
            flightLogRepository = logs,
            pointsRepository = points,
            settingsRepository = settings,
            activeFlightSessionRepository = activeFlightSessionRepository,
        )
    }

    private fun startTicker() {
        if (uiState.activeFlight == null || uiState.status !in setOf(ActiveFlightStatus.Active, ActiveFlightStatus.Layover)) return
        if (tickerJob?.isActive == true) return
        tickerJob = viewModelScope.launch {
            while (isActive && uiState.activeFlight != null && uiState.status in setOf(ActiveFlightStatus.Active, ActiveFlightStatus.Layover)) {
                tick()
                delay(1_000)
            }
        }
    }

    fun tick() {
        val flight = uiState.activeFlight ?: return
        when (uiState.status) {
            ActiveFlightStatus.Arrived -> Unit
            ActiveFlightStatus.Layover -> updateLayover(flight)
            ActiveFlightStatus.Active -> tickActiveFlight(flight)
            else -> Unit
        }
    }

    private fun updateLayover(flight: ActiveFlight) {
        uiState = flight.toUiState(status = ActiveFlightStatus.Layover)
    }

    private fun tickActiveFlight(flight: ActiveFlight) {
        val snapshot = ActiveFlightProgress.snapshot(flight, clock.instant())
        if (!landingAnnouncementSent && snapshot.remaining <= Duration.ofMinutes(2)) {
            landingAnnouncementSent = true
            onPrepareForLanding()
        }
        val nextStatus = snapshot.toFlightStatus(flight)
        if (nextStatus == ActiveFlightStatus.Layover) {
            beginLayover(flight)
            return
        }
        // The tick rebuilds the whole state: keep an open "end flight early" popup open while still airborne.
        val keepDialog = uiState.showDivertDialog && nextStatus == ActiveFlightStatus.Active
        uiState = flight.toUiState(status = nextStatus).copy(showDivertDialog = keepDialog)
        if (nextStatus == ActiveFlightStatus.Arrived) saveCompletedArrival(flight)
    }

    private fun ActiveFlightSnapshot.toFlightStatus(flight: ActiveFlight): ActiveFlightStatus = when {
        !isComplete -> ActiveFlightStatus.Active
        flight.isItinerary && !flight.isLastItineraryLeg -> ActiveFlightStatus.Layover
        else -> ActiveFlightStatus.Arrived
    }

    private fun saveCompletedArrival(flight: ActiveFlight) {
        val bonus = if (flight.isItinerary) ItineraryRewards.completionBonus(flight.itineraryFocusMinutes) else 0
        saveResult(
            FlightCompletionRequest(
                flight = flight,
                status = FlightLogStatus.COMPLETED,
                endedAt = clock.instant(),
                pointsEarned = FlightRewardCalculator.completedReward(flight),
                tripBonus = bonus,
            ),
        )
    }

    private fun beginLayover(flight: ActiveFlight) {
        val earned = FlightRewardCalculator.completedReward(flight)
        val endedAt = clock.instant()
        val layoverFlight = completionPersistence?.createLayoverSession(flight, earned, endedAt)
            ?: FlightCompletionPersistence.createLayoverSession(flight, earned, endedAt)
        uiState = layoverFlight.toUiState(ActiveFlightStatus.Layover)
        saveResult(
            FlightCompletionRequest(
                flight = flight,
                status = FlightLogStatus.COMPLETED,
                endedAt = endedAt,
                pointsEarned = earned,
                sessionAfter = layoverFlight,
            ),
        )
    }

    fun skipLayover() {
        val flight = uiState.activeFlight ?: return
        if (uiState.status != ActiveFlightStatus.Layover) return
        val skipped = flight.copy(layoverEndsAtEpochMillis = clock.millis())
        uiState = skipped.toUiState(ActiveFlightStatus.Layover)
        viewModelScope.launch { activeFlightSessionRepository?.saveActiveFlight(skipped) }
    }

    /** The flight whose next leg can be boarded now (its layover is over), or null while it is still running. */
    fun nextLegReady(): ActiveFlight? {
        val flight = uiState.activeFlight ?: return null
        val endsAt = flight.layoverEndsAtEpochMillis ?: return null
        return flight.takeIf { uiState.status == ActiveFlightStatus.Layover && clock.millis() >= endsAt }
    }

    fun boardNextLeg() {
        val flight = uiState.activeFlight ?: return
        val endsAt = flight.layoverEndsAtEpochMillis ?: return
        if (uiState.status != ActiveFlightStatus.Layover || clock.millis() < endsAt) return
        viewModelScope.launch {
            val settings = settingsRepository?.getSettings() ?: UserSettings()
            val nextFlight = createNextLeg(flight, settings) ?: return@launch
            resultSaved = false
            landingAnnouncementSent = false
            uiState = nextFlight.toUiState()
            activeFlightSessionRepository?.saveActiveFlight(nextFlight)
        }
    }

    private fun createNextLeg(flight: ActiveFlight, settings: UserSettings): ActiveFlight? {
        val codes = flight.itineraryCodes?.split(',') ?: return null
        val index = flight.itineraryLegIndex + 1
        val origin = airportFor(codes.getOrNull(index)) ?: return null
        val destination = airportFor(codes.getOrNull(index + 1)) ?: return null
        val startedAt = clock.instant()
        val durationMinutes = flight.durationForLeg(index)
        val durationSeconds = if (settings.debugShortFlightsEnabled && com.travelblock.app.BuildConfig.DEBUG) {
            settings.debugFlightDurationSeconds.toLong()
        } else {
            durationMinutes * 60L
        }
        val arrival = startedAt.plusSeconds(durationSeconds)
        return flight.copy(
            origin = origin,
            destination = destination,
            distanceMiles = AirportRouteEngine().distanceMiles(origin, destination),
            flightNumber = "${flight.flightNumber}L${index + 1}",
            startedAt = startedAt,
            plannedArrivalAt = arrival,
            itineraryLegIndex = index,
            durationMinutes = durationMinutes,
            layoverEndsAtEpochMillis = null,
            status = ActiveFlightStatus.Active,
        )
    }

    private fun airportFor(code: String?): Airport? = airports.firstOrNull { it.code == code }

    fun requestDivert() {
        if (uiState.activeFlight == null || uiState.status != ActiveFlightStatus.Active) return
        uiState = uiState.copy(showDivertDialog = true)
    }

    fun dismissDivertDialog() {
        uiState = uiState.copy(showDivertDialog = false)
    }

    fun confirmDivert() {
        val flight = uiState.activeFlight ?: return
        val snapshot = ActiveFlightProgress.snapshot(flight, clock.instant())
        val pointsEarned = FlightRewardCalculator.divertedReward(
            fullReward = FlightRewardCalculator.completedReward(flight),
            progress = snapshot.progress,
        )
        val diversionAirport = DiversionEngine.findClosestDiversionAirport(
            flight = flight,
            airports = airports.ifEmpty { listOf(flight.origin) },
            progress = snapshot.progress,
        )
        val diversionSummary = DiversionSummary.fromFlight(
            flight = flight,
            snapshot = snapshot,
            diversionAirport = diversionAirport?.airport ?: flight.origin,
            distanceToDiversionAirportMiles = diversionAirport?.distanceMiles ?: 0.0,
            pointsEarned = pointsEarned,
        )
        uiState = flight.toUiState(status = ActiveFlightStatus.Diverted)
            .copy(
                showDivertDialog = false,
                diversionSummary = diversionSummary,
            )
        saveResult(
            FlightCompletionRequest(
                flight = flight,
                status = FlightLogStatus.DIVERTED,
                endedAt = clock.instant(),
                pointsEarned = pointsEarned,
                focusedDuration = snapshot.elapsed,
                landedAirport = diversionSummary.diversionAirport,
            ),
        )
    }

    private fun saveResult(request: FlightCompletionRequest) {
        val persistence = completionPersistence ?: return
        if (resultSaved) return
        resultSaved = true
        viewModelScope.launch { persistence.persist(request) }
    }

    private fun ActiveFlight?.toUiState(
        status: ActiveFlightStatus = this?.status ?: ActiveFlightStatus.Active,
    ): CockpitUiState {
        if (this == null) return CockpitUiState(activeFlight = null)

        val snapshot = ActiveFlightProgress.snapshot(this, clock.instant())
        val resolvedStatus = when {
            status == ActiveFlightStatus.Diverted -> ActiveFlightStatus.Diverted
            status == ActiveFlightStatus.Layover -> ActiveFlightStatus.Layover
            else -> status
        }

        return CockpitUiState(
            activeFlight = this.copy(status = resolvedStatus),
            status = resolvedStatus,
            timeRemainingLabel = if (resolvedStatus == ActiveFlightStatus.Layover) {
                Duration.ofMillis(((layoverEndsAtEpochMillis ?: clock.millis()) - clock.millis()).coerceAtLeast(0L)).toClockLabel()
            } else snapshot.remaining.toClockLabel(),
            elapsedLabel = snapshot.elapsed.toClockLabel(),
            progress = if (resolvedStatus == ActiveFlightStatus.Layover) 0f else snapshot.progress.toFloat(),
            milesFlownLabel = snapshot.milesFlown.toMilesLabel(),
            milesRemainingLabel = snapshot.milesRemaining.toMilesLabel(),
            totalDistanceLabel = distanceMiles.toMilesLabel(),
            flightMap = FlightRouteInterpolation.mapModelForFlight(
                activeFlight = this,
                progress = snapshot.progress,
            ),
            estimatedArrival = LocalDateTime.ofInstant(plannedArrivalAt, zoneId),
        )
    }
}
