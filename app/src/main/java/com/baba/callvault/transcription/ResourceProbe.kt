/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Measures what one on-phone transcription costs the phone, so "does it strain the phone?" is answered
 * with numbers rather than a feeling. Sampled every [PERIOD_MS] on its own thread while the job runs:
 *  - CPU: this process's CPU time (Process.getElapsedCpuTime) over wall time = average busy cores;
 *  - memory: peak PSS (Proportional Set Size, the app's fair share of RAM, Debug.getPss), in MB;
 *  - battery: level %, charge counter (microampere-hours), temperature (BatteryManager, tenths of °C);
 *  - heat: Android's thermal status (PowerManager, 0 none .. 6 shutdown) and its worst value.
 */
class ResourceProbe(private val context: Context) {

    private val pm = context.getSystemService(PowerManager::class.java)
    private val bm = context.getSystemService(BatteryManager::class.java)
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "cv-probe").apply { isDaemon = true } }

    private var t0 = 0L
    private var cpu0 = 0L
    private var level0 = 0
    private var charge0 = 0L
    private var temp0 = 0
    @Volatile private var peakPssKb = 0L
    private var startPssKb = 0L
    @Volatile private var worstThermal = 0
    @Volatile private var maxTemp = 0

    fun start(): ResourceProbe {
        t0 = SystemClock.elapsedRealtime()
        cpu0 = Process.getElapsedCpuTime()
        level0 = level()
        charge0 = chargeUah()
        temp0 = batteryTempTenths()
        maxTemp = temp0
        startPssKb = Debug.getPss()
        sample()
        timer.scheduleWithFixedDelay({ runCatching { sample() } }, PERIOD_MS, PERIOD_MS, TimeUnit.MILLISECONDS)
        return this
    }

    private fun sample() {
        peakPssKb = maxOf(peakPssKb, Debug.getPss())
        worstThermal = maxOf(worstThermal, thermal())
        maxTemp = maxOf(maxTemp, batteryTempTenths())
    }

    /** Stops sampling and returns the figures, with [audioMs] so per-minute costs can be computed. */
    fun stop(audioMs: Long, extra: JSONObject.() -> Unit = {}): JSONObject {
        timer.shutdownNow()
        sample()
        val wall = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        val cpu = Process.getElapsedCpuTime() - cpu0
        val audioMin = audioMs / 60_000.0
        return JSONObject().apply {
            put("at", System.currentTimeMillis())
            put("audio_s", audioMs / 1000.0)
            put("wall_s", wall / 1000.0)
            // Real-time factor: seconds of work per second of audio (0.25 = 1 min of call in 15 s).
            put("rtf", if (audioMs > 0) wall.toDouble() / audioMs else JSONObject.NULL)
            put("sec_per_audio_min", if (audioMin > 0) wall / 1000.0 / audioMin else JSONObject.NULL)
            put("cpu_s", cpu / 1000.0)
            put("avg_busy_cores", cpu.toDouble() / wall)
            put("cores", Runtime.getRuntime().availableProcessors())
            put("peak_pss_mb", peakPssKb / 1024.0)
            // PSS covers the WHOLE app process (screens, secretary, caches), so the engine's own cost is
            // the rise during the job: start PSS is what the app used anyway.
            put("start_pss_mb", startPssKb / 1024.0)
            put("engine_pss_mb", (peakPssKb - startPssKb) / 1024.0)
            put("battery_start_pct", level0)
            put("battery_end_pct", level())
            val usedUah = charge0 - chargeUah()
            put("charge_used_mah", if (charge0 > 0) usedUah / 1000.0 else JSONObject.NULL)
            put("charging", charging())
            put("temp_start_c", temp0 / 10.0)
            put("temp_max_c", maxTemp / 10.0)
            put("temp_rise_c", (maxTemp - temp0) / 10.0)
            put("thermal_worst", worstThermal)
            put("device", Build.MODEL)
            extra()
        }
    }

    private fun level() = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    private fun chargeUah(): Long = (bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0).toLong()
    private fun thermal(): Int = pm?.currentThermalStatus ?: 0
    private fun sticky(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    private fun batteryTempTenths(): Int = sticky()?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
    private fun charging(): Boolean = (sticky()?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    companion object {
        private const val PERIOD_MS = 500L

        /** Thermal status now (0..6). Used to hold a job back while the phone is already hot. */
        fun thermalNow(context: Context): Int =
            context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
    }
}
