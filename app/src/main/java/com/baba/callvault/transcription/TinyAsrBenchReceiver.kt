/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Measurement trigger for the real phone, from the laptop over ADB (shell holds android.permission.DUMP,
 * which this receiver requires, so no app on the phone can start it):
 *
 *   adb shell am broadcast -a ir.hamdabir.TINYASR_BENCH -n ir.hamdabir.app/com.baba.callvault.transcription.TinyAsrBenchReceiver --ei count 3 --ei min_s 60
 *
 * Queues the newest [count] recordings of at least [min_s] seconds through [TinyAsrWorker] in bench mode
 * (nothing stored or sent). Results: adb exec-out run-as ir.hamdabir.app cat files/tinyasr-metrics.jsonl
 */
class TinyAsrBenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val count = intent.getIntExtra("count", 3).coerceIn(1, 20)
        val minS = intent.getIntExtra("min_s", 60).toLong()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val picked = RecordingCatalog.all(context)
                    .filter { it.localUri != null }
                    // The catalog's duration is often unknown: measure the file when it is.
                    .filter { r ->
                        val s = r.durationSeconds ?: runCatching {
                            AudioDecoder.durationMs(context, android.net.Uri.parse(r.localUri)) / 1000
                        }.getOrDefault(0L)
                        s >= minS
                    }
                    .take(count)
                picked.forEach { TinyAsrWorker.enqueue(context.applicationContext, it.displayName, bench = true) }
                AppLogger.i("CV:TinyAsr", "Bench queued ${picked.size} recording(s): ${picked.map { it.displayName }}")
            } finally {
                pending.finish()
            }
        }
    }
}
