package com.travelblock.app.data

import com.travelblock.app.MainDispatcherRule
import com.travelblock.app.data.local.AirportJsonParser
import com.travelblock.app.data.repository.DefaultAirportRepository
import com.travelblock.app.data.settings.AirportCode
import com.travelblock.app.data.settings.EquippedItemId
import com.travelblock.app.data.settings.FlightDurationSeconds
import com.travelblock.app.data.settings.SettingEnabled
import com.travelblock.app.data.settings.SettingsRepository
import com.travelblock.app.data.settings.ThemePreference
import com.travelblock.app.data.settings.UserSettings
import com.travelblock.app.domain.model.Airport
import com.travelblock.app.ui.screen.home.HomeViewModel
import com.travelblock.app.ui.screen.settings.SettingsViewModel
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AirportLoadingOptimizationTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun bundledAssetIsMinifiedHasOnlyUsableAirportsAndMatchesRawSourceDataset() {
        val rawFile = locateFile("data/airports.json", "../data/airports.json")
        val assetFile = locateFile("app/src/main/assets/airports.json", "src/main/assets/airports.json")

        val assetText = assetFile.readText(Charsets.UTF_8)
        assertFalse("Bundled airports.json should be minified without newlines", assetText.contains('\n'))
        assertFalse("Bundled airports.json should omit unused tz field", assetText.contains("\"tz\":"))
        assertTrue(
            "Bundled asset (${assetFile.length()} bytes) should be much smaller than raw dataset (${rawFile.length()} bytes)",
            assetFile.length() < rawFile.length() / 4,
        )

        val parser = AirportJsonParser()
        val rawFiltered = DefaultAirportRepository(
            airportProvider = { rawFile.inputStream().buffered().use(parser::parse) },
        ).getAllAirports()
        val streamedAssetAirports = assetFile.inputStream().buffered().use(parser::parse)

        assertEquals(7_906, streamedAssetAirports.size)
        assertTrue(streamedAssetAirports.all { it.isUsableForTravelBlockRouting })
        assertEquals(rawFiltered, streamedAssetAirports)
    }

    @Test
    fun streamingInputStreamParserMatchesStringParserAndHandlesInvalidInput() {
        val sampleJson = """
            {
              "koun": {
                "icao": "koun",
                "iata": "oun",
                "name": "University of Oklahoma Westheimer Airport",
                "city": "Norman",
                "state": "Oklahoma",
                "country": "US",
                "elevation": 1182,
                "lat": 35.2456,
                "lon": -97.4721,
                "tz": "America/Chicago"
              },
              "SKIP": {
                "icao": "SKIP",
                "iata": "SKP",
                "name": "Missing Coordinates"
              }
            }
        """.trimIndent()

        val parser = AirportJsonParser()
        val fromString = parser.parse(sampleJson)
        val fromStream = parser.parse(ByteArrayInputStream(sampleJson.toByteArray(Charsets.UTF_8)))

        assertEquals(1, fromStream.size)
        assertEquals(fromString, fromStream)
        assertEquals("KOUN", fromStream.single().code)
        assertEquals("OUN", fromStream.single().iata)
        assertEquals(1182, fromStream.single().elevationFeet)

        assertTrue(parser.parse("").isEmpty())
        assertTrue(parser.parse("not valid json").isEmpty())
        assertTrue(parser.parse(ByteArrayInputStream("not valid json".toByteArray())).isEmpty())
    }

    @Test
    fun asyncPreloadRunsOnIoOnceAndEarlyReadsWaitForIt() = runTest {
        val mainThreadName = Thread.currentThread().name
        val providerThreadName = AtomicReference<String?>(null)
        val providerCallCount = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-airport-io-thread")
        }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()

        try {
            val sampleAirports = listOf(
                testAirport("KOUN", "OUN", "University of Oklahoma Westheimer Airport"),
                testAirport("KOKC", "OKC", "Will Rogers World Airport"),
            )
            val repository = DefaultAirportRepository(
                airportProvider = {
                    providerCallCount.incrementAndGet()
                    providerThreadName.set(Thread.currentThread().name)
                    while (!gate.isCompleted) {
                        Thread.sleep(5)
                    }
                    sampleAirports
                },
                ioDispatcher = ioDispatcher,
                preloadAsync = true,
            )

            repository.preload()
            while (providerCallCount.get() == 0) Thread.sleep(5)
            assertFalse(repository.isReadyFlow.value)

            // A screen restored after process death can read airports while the preload is still running. It
            // must get the full list, not an empty one it would then keep for the whole flight.
            val release = Thread { Thread.sleep(100); gate.complete(Unit) }.apply { start() }
            assertEquals(2, repository.getAllAirports().size)
            assertEquals("KOUN", repository.getAirportByCode("KOUN")?.code)
            release.join()
            repository.awaitReady()

            assertTrue(
                "Expected provider to run on test-airport-io-thread, was ${providerThreadName.get()}",
                providerThreadName.get().orEmpty().startsWith("test-airport-io-thread"),
            )
            assertTrue(providerThreadName.get() != mainThreadName)
            assertTrue(repository.isReadyFlow.value)
            assertEquals(2, repository.airportsFlow.value.size)

            // Simulate Home, Onboarding, and Logbook lookups all sharing the same repository.
            val logbookLookup: (String) -> Airport? = repository::getAirportByCode
            assertEquals("KOUN", repository.getAirportByCode("koun")?.code)
            assertEquals("KOUN", repository.getAirportByCode(" oun ")?.code)
            assertEquals("KOKC", logbookLookup("OKC")?.code)
            assertEquals(2, repository.awaitAirports().size)
            assertEquals(1, providerCallCount.get())
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun homeAndSettingsViewModelsAwaitAsyncPreloadWithoutMainThreadLoading() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val providerCallCount = AtomicInteger(0)
        val sampleAirports = listOf(
            testAirport("KOUN", "OUN", "University of Oklahoma Westheimer Airport", lat = 35.2456, lon = -97.4721),
            testAirport("KOKC", "OKC", "Will Rogers World Airport", lat = 35.3931, lon = -97.6007),
            testAirport("KDFW", "DFW", "Dallas Fort Worth International Airport", lat = 32.8968, lon = -97.0380),
        )
        val repository = DefaultAirportRepository(
            airportProvider = {
                providerCallCount.incrementAndGet()
                sampleAirports
            },
            ioDispatcher = ioDispatcher,
            preloadAsync = true,
        )
        val settingsRepository = InMemorySettingsRepository()

        val homeViewModel = HomeViewModel(
            airportRepository = repository,
            settingsRepository = settingsRepository,
        )
        val settingsViewModel = SettingsViewModel(
            airportRepository = repository,
            settingsRepository = settingsRepository,
            resetLocalData = {},
        )

        // Before the IO dispatcher executes, neither ViewModel has triggered synchronous main-thread loading.
        assertEquals(0, providerCallCount.get())
        assertTrue(homeViewModel.uiState.isLoading)
        assertNull(homeViewModel.uiState.currentAirport)

        // Advance IO preload; both ViewModels resume and populate without duplicate parsing.
        advanceUntilIdle()

        assertEquals(1, providerCallCount.get())
        assertFalse(homeViewModel.uiState.isLoading)
        assertEquals("KOUN", homeViewModel.uiState.currentAirport?.code)
        assertTrue(homeViewModel.uiState.routes.isNotEmpty())
        assertEquals("KOUN", settingsViewModel.uiState.homeAirport?.code)
        assertEquals("KOUN", settingsViewModel.uiState.currentAirport?.code)
    }

    @Test
    fun benchmarkLegacyDomParseVsPrefilteredStreamingParse() {
        val rawFile = locateFile("data/airports.json", "../data/airports.json")
        val assetFile = locateFile("app/src/main/assets/airports.json", "src/main/assets/airports.json")
        val parser = AirportJsonParser()

        fun parseLegacyDom(): List<Airport> {
            val text = rawFile.readText(Charsets.UTF_8)
            return Json.parseToJsonElement(text).jsonObject.mapNotNull { (code, element) ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val lat = obj["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val lon = obj["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                Airport(
                    code = code.uppercase(),
                    icao = obj["icao"]?.jsonPrimitive?.content?.ifBlank { null }?.uppercase().orEmpty(),
                    iata = obj["iata"]?.jsonPrimitive?.content?.ifBlank { null }?.uppercase(),
                    name = name,
                    city = obj["city"]?.jsonPrimitive?.content.orEmpty(),
                    stateOrRegion = obj["state"]?.jsonPrimitive?.content?.ifBlank { null },
                    country = obj["country"]?.jsonPrimitive?.content.orEmpty(),
                    latitude = lat,
                    longitude = lon,
                    elevationFeet = obj["elevation"]?.jsonPrimitive?.intOrNull,
                )
            }.filter { it.isUsableForTravelBlockRouting }.distinctBy { it.code }
        }

        fun parseOptimizedStream(): List<Airport> {
            return assetFile.inputStream().buffered().use(parser::parse)
        }

        // Warmup
        val legacyResult = parseLegacyDom()
        val streamResult = parseOptimizedStream()
        assertEquals(legacyResult, streamResult)

        val iterations = 5
        val legacyTimesMs = LongArray(iterations)
        val streamTimesMs = LongArray(iterations)

        for (i in 0 until iterations) {
            val start = System.nanoTime()
            parseLegacyDom()
            legacyTimesMs[i] = (System.nanoTime() - start) / 1_000_000L
        }
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            parseOptimizedStream()
            streamTimesMs[i] = (System.nanoTime() - start) / 1_000_000L
        }

        val runtime = Runtime.getRuntime()
        System.gc()
        val beforeLegacyHeap = runtime.totalMemory() - runtime.freeMemory()
        val legacyHold = parseLegacyDom()
        val legacyHeapDeltaKb = ((runtime.totalMemory() - runtime.freeMemory()) - beforeLegacyHeap).coerceAtLeast(0L) / 1024L
        assertEquals(7_906, legacyHold.size)

        System.gc()
        val beforeStreamHeap = runtime.totalMemory() - runtime.freeMemory()
        val streamHold = parseOptimizedStream()
        val streamHeapDeltaKb = ((runtime.totalMemory() - runtime.freeMemory()) - beforeStreamHeap).coerceAtLeast(0L) / 1024L
        assertEquals(7_906, streamHold.size)

        val legacyMedianMs = legacyTimesMs.sorted()[iterations / 2]
        val streamMedianMs = streamTimesMs.sorted()[iterations / 2]

        println(
            "BENCHMARK_RESULT rawBytes=${rawFile.length()} assetBytes=${assetFile.length()} " +
                "legacyMedianMs=$legacyMedianMs streamMedianMs=$streamMedianMs " +
                "legacyHeapDeltaKb=$legacyHeapDeltaKb streamHeapDeltaKb=$streamHeapDeltaKb",
        )

        assertTrue(
            "Expected prefiltered streaming parse (${streamMedianMs}ms) to be faster than legacy DOM parse (${legacyMedianMs}ms)",
            streamMedianMs < legacyMedianMs,
        )
    }

    private fun testAirport(
        code: String,
        iata: String,
        name: String,
        lat: Double = 35.0,
        lon: Double = -97.0,
    ) = Airport(
        code = code,
        icao = code,
        iata = iata,
        name = name,
        city = "Norman",
        stateOrRegion = "Oklahoma",
        country = "US",
        latitude = lat,
        longitude = lon,
        elevationFeet = 1_000,
    )

    private fun locateFile(vararg candidates: String): File {
        return candidates.map(::File).first { it.exists() }
    }

    private class InMemorySettingsRepository : SettingsRepository {
        private val state = MutableStateFlow(UserSettings())
        override val settings: Flow<UserSettings> = state
        override suspend fun getSettings(): UserSettings = state.value
        override suspend fun setHomeAirportCode(code: AirportCode) { state.value = state.value.copy(homeAirportCode = code.value) }
        override suspend fun setCurrentAirportCode(code: AirportCode) { state.value = state.value.copy(currentAirportCode = code.value) }
        override suspend fun setSelectedTheme(theme: ThemePreference) { state.value = state.value.copy(selectedTheme = theme.value) }
        override suspend fun setSoundEnabled(enabled: SettingEnabled) { state.value = state.value.copy(soundEnabled = enabled.value) }
        override suspend fun setAnnouncementsEnabled(enabled: SettingEnabled) { state.value = state.value.copy(announcementsEnabled = enabled.value) }
        override suspend fun setKeepScreenAwake(enabled: SettingEnabled) { state.value = state.value.copy(keepScreenAwake = enabled.value) }
        override suspend fun setHapticsEnabled(enabled: SettingEnabled) { state.value = state.value.copy(hapticsEnabled = enabled.value) }
        override suspend fun setOnboardingComplete(complete: SettingEnabled) { state.value = state.value.copy(onboardingComplete = complete.value) }
        override suspend fun setDebugShortFlightsEnabled(enabled: SettingEnabled) { state.value = state.value.copy(debugShortFlightsEnabled = enabled.value) }
        override suspend fun setDebugFlightDurationSeconds(seconds: FlightDurationSeconds) { state.value = state.value.copy(debugFlightDurationSeconds = seconds.value) }
        override suspend fun setEquippedBoardingPassThemeId(id: EquippedItemId) { state.value = state.value.copy(equippedBoardingPassThemeId = id.value) }
        override suspend fun setEquippedAircraftIconId(id: EquippedItemId) { state.value = state.value.copy(equippedAircraftIconId = id.value) }
        override suspend fun resetToDefaults() { state.value = UserSettings() }
    }
}
