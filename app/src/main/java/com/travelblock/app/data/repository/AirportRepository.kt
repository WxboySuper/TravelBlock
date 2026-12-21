package com.travelblock.app.data.repository

import com.travelblock.app.domain.model.Airport
import com.travelblock.app.domain.model.FlightRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

interface AirportRepository {
    val airportsFlow: StateFlow<List<Airport>>
        get() = MutableStateFlow(getAllAirports())

    val isReadyFlow: StateFlow<Boolean>
        get() = MutableStateFlow(true)

    fun preload() = Unit

    suspend fun awaitReady() = Unit

    suspend fun awaitAirports(): List<Airport> {
        awaitReady()
        return getAllAirports()
    }

    fun getAllAirports(): List<Airport>
    fun getAirportByCode(code: String): Airport?
    fun getReachableAirports(originCode: String, durationMinutes: Int): List<FlightRoute>
}

