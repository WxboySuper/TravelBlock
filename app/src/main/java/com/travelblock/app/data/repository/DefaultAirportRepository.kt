package com.travelblock.app.data.repository

import com.travelblock.app.domain.engine.AirportRouteEngine
import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.FlightRoute
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DefaultAirportRepository(
    private val airportProvider: () -> List<Airport>,
    private val routeEngine: AirportRouteEngine = AirportRouteEngine(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val preloadAsync: Boolean = false,
) : AirportRepository {
    private data class AirportCatalog(
        val airports: List<Airport>,
        val byCode: Map<String, Airport>,
    )

    private val preloadStarted = AtomicBoolean(false)
    private val catalogDeferred = CompletableDeferred<AirportCatalog>()
    // Synchronized lazy: the asset is parsed once, and a reader that arrives mid-load waits for the result.
    private val catalog: AirportCatalog by lazy { buildCatalog() }

    private val _airportsFlow = MutableStateFlow<List<Airport>>(emptyList())
    override val airportsFlow: StateFlow<List<Airport>> = _airportsFlow.asStateFlow()

    private val _isReadyFlow = MutableStateFlow(false)
    override val isReadyFlow: StateFlow<Boolean> = _isReadyFlow.asStateFlow()

    private val preloadScope by lazy { CoroutineScope(SupervisorJob() + ioDispatcher) }

    init {
        if (preloadAsync) {
            preload()
        }
    }

    override fun preload() {
        if (!preloadStarted.compareAndSet(false, true)) return
        preloadScope.launch { loadCatalog() }
    }

    override suspend fun awaitReady() {
        if (catalogDeferred.isCompleted) return
        preload()
        catalogDeferred.await()
    }

    override suspend fun awaitAirports(): List<Airport> {
        awaitReady()
        return loadCatalog().airports
    }

    override fun getAllAirports(): List<Airport> = loadCatalog().airports

    override fun getAirportByCode(code: String): Airport? {
        val normalizedCode = code.trim().uppercase()
        if (normalizedCode.isEmpty()) return null
        return loadCatalog().byCode[normalizedCode]
    }

    override fun getReachableAirports(originCode: String, durationMinutes: Int): List<FlightRoute> {
        val normalizedCode = originCode.trim().uppercase()
        if (normalizedCode.isEmpty()) return emptyList()
        val catalog = loadCatalog()
        val origin = catalog.byCode[normalizedCode] ?: return emptyList()
        return routeEngine.findReachableRoutes(
            origin = origin,
            airports = catalog.airports,
            durationMinutes = durationMinutes,
        )
    }

    private fun buildCatalog(): AirportCatalog {
        val filtered = runCatching { airportProvider() }
            .getOrElse { emptyList() }
            .filter { it.isUsableForTravelBlockRouting }
            .distinctBy { it.code }
        val byCode = HashMap<String, Airport>(filtered.size * 3)
        for (airport in filtered) {
            val code = airport.code.trim().uppercase()
            if (code.isNotEmpty()) byCode.putIfAbsent(code, airport)
            val icao = airport.icao.trim().uppercase()
            if (icao.isNotEmpty()) byCode.putIfAbsent(icao, airport)
            val iata = airport.iata?.trim()?.uppercase().orEmpty()
            if (iata.isNotEmpty()) byCode.putIfAbsent(iata, airport)
        }
        return AirportCatalog(
            airports = filtered,
            byCode = byCode,
        )
    }

    /**
     * Publishes outside the lazy block: completing the deferred can resume a waiter on this same thread, and
     * reading the catalog from inside its own initializer would parse the asset a second time.
     */
    private fun loadCatalog(): AirportCatalog {
        val loaded = catalog
        if (!catalogDeferred.isCompleted) {
            _airportsFlow.value = loaded.airports
            _isReadyFlow.value = true
            catalogDeferred.complete(loaded)
        }
        return loaded
    }
}
