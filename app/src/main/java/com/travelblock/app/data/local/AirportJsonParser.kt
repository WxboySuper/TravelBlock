package com.travelblock.app.data.local

import com.travelblock.app.domain.model.Airport
import java.io.BufferedInputStream
import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

class AirportJsonParser {
    @OptIn(ExperimentalSerializationApi::class)
    fun parse(inputStream: InputStream): List<Airport> {
        return runCatching {
            val buffered = if (inputStream is BufferedInputStream) {
                inputStream
            } else {
                inputStream.buffered()
            }
            streamingJson.decodeFromStream(AirportCatalogSerializer, buffered)
        }.getOrElse { emptyList() }
    }

    fun parse(jsonText: String): List<Airport> {
        if (jsonText.isBlank()) return emptyList()

        return runCatching {
            streamingJson.decodeFromString(AirportCatalogSerializer, jsonText)
        }.getOrElse { emptyList() }
    }

    private data class AirportEntry(
        val icao: String?,
        val iata: String?,
        val name: String?,
        val city: String?,
        val state: String?,
        val country: String?,
        val elevation: Int?,
        val lat: Double?,
        val lon: Double?,
    ) {
        fun toAirport(code: String): Airport? {
            val latitude = lat ?: return null
            val longitude = lon ?: return null
            val airportName = name ?: return null
            val normalizedIcao = icao?.ifBlank { null }?.uppercase().orEmpty()
            val normalizedIata = iata?.ifBlank { null }?.uppercase()

            return Airport(
                code = code.uppercase(),
                icao = normalizedIcao,
                iata = normalizedIata,
                name = airportName,
                city = city.orEmpty(),
                stateOrRegion = state?.ifBlank { null },
                country = country.orEmpty(),
                latitude = latitude,
                longitude = longitude,
                elevationFeet = elevation,
            )
        }
    }

    private object AirportEntrySerializer : KSerializer<AirportEntry> {
        private val nullableString = String.serializer().nullable
        private val nullableInt = Int.serializer().nullable
        private val nullableDouble = Double.serializer().nullable

        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("AirportEntry") {
            element<String?>("icao", isOptional = true)
            element<String?>("iata", isOptional = true)
            element<String?>("name", isOptional = true)
            element<String?>("city", isOptional = true)
            element<String?>("state", isOptional = true)
            element<String?>("country", isOptional = true)
            element<Int?>("elevation", isOptional = true)
            element<Double?>("lat", isOptional = true)
            element<Double?>("lon", isOptional = true)
        }

        @OptIn(ExperimentalSerializationApi::class)
        override fun deserialize(decoder: Decoder): AirportEntry {
            var icao: String? = null
            var iata: String? = null
            var name: String? = null
            var city: String? = null
            var state: String? = null
            var country: String? = null
            var elevation: Int? = null
            var lat: Double? = null
            var lon: Double? = null

            val composite = decoder.beginStructure(descriptor)
            try {
                while (true) {
                    when (val index = composite.decodeElementIndex(descriptor)) {
                        CompositeDecoder.DECODE_DONE -> break
                        0 -> icao = composite.decodeNullableSerializableElement(descriptor, 0, nullableString)
                        1 -> iata = composite.decodeNullableSerializableElement(descriptor, 1, nullableString)
                        2 -> name = composite.decodeNullableSerializableElement(descriptor, 2, nullableString)
                        3 -> city = composite.decodeNullableSerializableElement(descriptor, 3, nullableString)
                        4 -> state = composite.decodeNullableSerializableElement(descriptor, 4, nullableString)
                        5 -> country = composite.decodeNullableSerializableElement(descriptor, 5, nullableString)
                        6 -> elevation = composite.decodeNullableSerializableElement(descriptor, 6, nullableInt)
                        7 -> lat = composite.decodeNullableSerializableElement(descriptor, 7, nullableDouble)
                        8 -> lon = composite.decodeNullableSerializableElement(descriptor, 8, nullableDouble)
                    }
                }
            } finally {
                composite.endStructure(descriptor)
            }

            return AirportEntry(
                icao = icao,
                iata = iata,
                name = name,
                city = city,
                state = state,
                country = country,
                elevation = elevation,
                lat = lat,
                lon = lon,
            )
        }

        override fun serialize(encoder: Encoder, value: AirportEntry) {
            throw UnsupportedOperationException("AirportEntrySerializer only supports deserialization.")
        }
    }

    private object AirportCatalogSerializer : KSerializer<List<Airport>> {
        override val descriptor: SerialDescriptor =
            MapSerializer(String.serializer(), AirportEntrySerializer).descriptor

        override fun deserialize(decoder: Decoder): List<Airport> {
            val airports = ArrayList<Airport>(InitialAirportCapacity)
            val composite = decoder.beginStructure(descriptor)
            try {
                while (true) {
                    val keyIndex = composite.decodeElementIndex(descriptor)
                    if (keyIndex == CompositeDecoder.DECODE_DONE) break
                    val code = composite.decodeStringElement(descriptor, keyIndex)
                    val valueIndex = composite.decodeElementIndex(descriptor)
                    val entry = composite.decodeSerializableElement(descriptor, valueIndex, AirportEntrySerializer)
                    entry.toAirport(code)?.let(airports::add)
                }
            } finally {
                composite.endStructure(descriptor)
            }
            return airports
        }

        override fun serialize(encoder: Encoder, value: List<Airport>) {
            throw UnsupportedOperationException("AirportCatalogSerializer only supports deserialization.")
        }
    }

    private companion object {
        const val InitialAirportCapacity = 8_192

        val streamingJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}

