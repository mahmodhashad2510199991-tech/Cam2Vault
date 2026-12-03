package com.example.cam2vault.camera

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Small software auto-exposure used with manual-sensor mode, so the lens iris can open and close by itself.
 *
 * It looks at the average brightness of the picture and chooses aperture, shutter time and ISO:
 *  - dark scene  -> widest aperture first, then ISO (up to [isoMax])
 *  - bright scene -> close the aperture first, then shorten the shutter time
 * The iris is only allowed to move about once a second so it does not hunt.
 */
class AutoExposure(
    apertures: FloatArray,
    private val isoMin: Int,
    private val isoMax: Int,
    private val tMinSec: Double,
    private val tMaxSec: Double
) {
    data class Params(val aperture: Float, val exposureNs: Long, val iso: Int)

    private val hasAperture = apertures.isNotEmpty()
    private val stops: FloatArray = if (hasAperture) apertures.sortedArray() else floatArrayOf(1f)
    private val widest = stops.first()
    private val narrowest = stops.last()

    private var aperture = widest
    private var lastApertureChangeAt = -APERTURE_MIN_INTERVAL_MS
    // "light" = shutter(s) * ISO / aperture^2. Start at ISO 800 with the widest aperture.
    private var light: Double = tMaxSec * 800.0 / (widest.toDouble() * widest)

    var current: Params = allocate(light, 0L)
        private set

    /** Feed the average brightness (0..255, gamma encoded). Returns new parameters when something should change. */
    fun update(meanLuma: Double, nowMs: Long): Params? {
        val y = meanLuma.coerceIn(3.0, 250.0)
        val linear = (TARGET_LUMA / y).pow(2.2)
        val factor = sqrt(linear).coerceIn(0.5, 2.0)
        if (abs(ln(factor)) < 0.06) return null // close enough, leave it alone

        val maxLight = tMaxSec * isoMax / (widest.toDouble() * widest)
        val minLight = tMinSec * isoMin / (narrowest.toDouble() * narrowest)
        light = (light * factor).coerceIn(minLight, maxLight)

        val next = allocate(light, nowMs)
        if (next == current) return null
        current = next
        return next
    }

    private fun allocate(l: Double, nowMs: Long): Params {
        val widestSq = widest.toDouble() * widest
        val baseLight = tMaxSec * isoMin / widestSq

        var newAperture: Float
        var tSec = tMaxSec
        var iso: Double
        if (l >= baseLight) {
            newAperture = widest
            iso = l * widestSq / tSec
        } else {
            val needF = sqrt(tSec * isoMin / l) // f-number that gives exactly `l` at base ISO and longest shutter
            newAperture = nearest(needF)
            iso = isoMin.toDouble()
            val a2 = newAperture.toDouble() * newAperture
            tSec = l * a2 / iso
        }

        if (newAperture != aperture) {
            if (nowMs - lastApertureChangeAt < APERTURE_MIN_INTERVAL_MS) {
                // iris moved recently: keep it and solve with the shutter / ISO instead
                newAperture = aperture
                val a2 = newAperture.toDouble() * newAperture
                tSec = tMaxSec
                iso = l * a2 / tSec
                if (iso < isoMin) {
                    iso = isoMin.toDouble()
                    tSec = l * a2 / iso
                }
            } else {
                aperture = newAperture
                lastApertureChangeAt = nowMs
            }
        }

        tSec = tSec.coerceIn(tMinSec, tMaxSec)
        val isoInt = iso.roundToInt().coerceIn(isoMin, isoMax)
        return Params(newAperture, (tSec * 1_000_000_000.0).toLong(), isoInt)
    }

    private fun nearest(f: Double): Float {
        var best = stops.first()
        var bestDiff = Double.MAX_VALUE
        for (s in stops) {
            val diff = abs(ln(s.toDouble() / f))
            if (diff < bestDiff) {
                bestDiff = diff
                best = s
            }
        }
        return best
    }

    companion object {
        const val TARGET_LUMA = 110.0
        const val APERTURE_MIN_INTERVAL_MS = 1000L
    }
}
