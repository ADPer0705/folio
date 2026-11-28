package io.github.localfiles.app.core.storage

import kotlin.math.roundToInt

/**
 * Offline GPS-to-city lookup using quantized (lat * 1e5, lon * 1e5) coordinates.
 * Mirrors `native/rust-core/src/geo.rs`.
 */
object OfflineCityLookup {

    data class City(val name: String, val latE5: Int, val lonE5: Int)

    val CITIES: List<City> = listOf(
        City("Bengaluru", 1297160, 7759460),
        City("Mumbai", 1907600, 7287770),
        City("New Delhi", 2861390, 7720900),
        City("Goa", 1529930, 7412400),
        City("Hyderabad", 1738500, 7848670),
        City("Chennai", 1308270, 8027070),
        City("Kolkata", 2257260, 8836390),
        City("Pune", 1852040, 7385670),
        City("Jaipur", 2691240, 7578730),
        City("Kochi", 993120, 7626730),
        City("Singapore", 135210, 10381980),
        City("Tokyo", 3567620, 13965030),
        City("London", 5150720, -12760),
        City("New York", 4071280, -7400600),
        City("San Francisco", 3777490, -12241940),
        City("Berlin", 5252000, 1340500),
        City("Paris", 4885660, 235220),
        City("Dubai", 2520480, 5527080),
        City("Sydney", -3386880, 15120930),
        City("Toronto", 4365320, -7938320)
    )

    private val cityNameSet: Map<String, String> = CITIES.associate { it.name.lowercase() to it.name }

    fun findCityMatchInText(token: String): String? = cityNameSet[token.lowercase()]

    fun nearestCity(lat: Double, lon: Double): String? {
        val latE5 = (lat * 100_000.0).roundToInt()
        val lonE5 = (lon * 100_000.0).roundToInt()
        val maxDistSq = 55_000L * 55_000L
        var bestName: String? = null
        var bestDistSq = Long.MAX_VALUE
        for (city in CITIES) {
            val dLat = (latE5 - city.latE5).toLong()
            val dLon = (lonE5 - city.lonE5).toLong()
            val distSq = dLat * dLat + dLon * dLon
            if (distSq <= maxDistSq && distSq < bestDistSq) {
                bestDistSq = distSq
                bestName = city.name
            }
        }
        return bestName
    }
}
