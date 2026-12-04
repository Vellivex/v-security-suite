package com.vellivex.messenger

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.ceil
import kotlin.math.max
import org.json.JSONObject

internal const val LOCATION_MAX_AGE_MS = 120_000L
internal const val LOCATION_TIMEOUT_MS = 35_000L

/** Coordinates sent by choice in one message. The optional uncertainty is in metres. */
data class MessengerLocation(val latitude: Double, val longitude: Double, val uncertainty: Int? = null) {
    internal val valid: Boolean get() = latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
        (uncertainty == null || uncertainty in 0..20_100_000)
    internal val coordinates: String get() = "${decimal(latitude)}, ${decimal(longitude)}"
    internal val geoUri: String get() = "geo:${decimal(latitude)},${decimal(longitude)}" + (uncertainty?.let { ";u=$it" } ?: "")

    internal fun content(): JSONObject {
        require(valid)
        return JSONObject().put("msgtype", "m.location").put("body", "Shared location").put("geo_uri", geoUri)
    }

    companion object {
        private val decimalPattern = "-?[0-9]{1,3}(?:\\.[0-9]{1,12})?"
        private val geo = Regex("geo:($decimalPattern),($decimalPattern)(?:;u=([0-9]{1,8}(?:\\.[0-9]{1,6})?))?",
            RegexOption.IGNORE_CASE)

        internal fun parse(uri: String): MessengerLocation? {
            if (uri.length > 96) return null
            val match = geo.matchEntire(uri) ?: return null
            val (lat, lon, uncertainty) = match.destructured
            return MessengerLocation(lat.toDouble(), lon.toDouble(),
                uncertainty.takeIf { it.isNotEmpty() }?.toDouble()?.let { ceil(it).toInt() }).takeIf { it.valid }
        }

        private fun decimal(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }
}

internal data class MessengerLocationFix(val point: MessengerLocation, val elapsedMillis: Long, val preciseGrant: Boolean = false) {
    fun fresh(nowElapsedMillis: Long): Boolean = point.valid && elapsedMillis > 0 &&
        nowElapsedMillis >= elapsedMillis && nowElapsedMillis - elapsedMillis <= LOCATION_MAX_AGE_MS
}

internal fun locationFix(latitude: Double, longitude: Double, accuracy: Float?, precise: Boolean, elapsedMillis: Long): MessengerLocationFix? {
    if (!MessengerLocation(latitude, longitude).valid || accuracy?.let { !it.isFinite() || it < 0 || it > 20_100_000 } == true) return null
    val places = if (precise) 5 else 2
    fun rounded(value: Double) = BigDecimal.valueOf(value).setScale(places, RoundingMode.HALF_UP).toDouble()
    // Approximate-grant fixes retain an approximate grid and a conservative minimum uncertainty.
    val metres = accuracy?.let { ceil(it.toDouble()).toInt() }
    val point = MessengerLocation(rounded(latitude), rounded(longitude), if (precise) metres else max(1_500, metres ?: 0))
    return MessengerLocationFix(point, elapsedMillis, precise)
}

internal fun MessengerRoom.sameLocationAudience(other: MessengerRoom): Boolean =
    id == other.id && peerId == other.peerId && isGroup == other.isGroup &&
        encrypted && other.encrypted && peerVerified && other.peerVerified &&
        membership == MessengerMembership.Joined && other.membership == MessengerMembership.Joined &&
        (!isGroup || (canReadHistory && other.canReadHistory && members.toSet() == other.members.toSet()))
