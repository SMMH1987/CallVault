/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.hub

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.baba.callvault.PairActivity
import com.baba.callvault.R
import com.baba.callvault.utils.AppLogger
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/**
 * The one-tap way to connect this phone to the Hamdabir hub, for people who do not know what a
 * server address or a device key is.
 *
 * [scan] opens Google's code scanner inside the app. It runs in Play services, so CallVault itself
 * needs no camera permission, and the picture never reaches the app: only the text of the QR does.
 * Whatever is read goes through the same [PairActivity] as a link opened from the phone's camera,
 * so the HTTPS-only check, the confirmation and the app lock stay in one place.
 */
object HubPairing {
    private const val TAG = "CV:HubPairing"

    /**
     * Everything the Hamdabir features need, asked for in one go right after pairing: recording
     * (microphone), knowing a call is happening and answering it for the secretary (phone), the call
     * list and caller names, the SMS follow-ups, and the notification that keeps recording alive.
     */
    fun neededPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.ANSWER_PHONE_CALLS)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.SEND_SMS)
        add(Manifest.permission.RECEIVE_SMS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun missingPermissions(context: Context): List<String> = neededPermissions().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    /** Downloads the scanner module in the background (Play services ModuleInstall); harmless if present. */
    fun prefetchScanner(context: Context) {
        runCatching {
            val req = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder()
                .addApi(GmsBarcodeScanning.getClient(context)).build()
            com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(context).installModules(req)
                .addOnFailureListener { AppLogger.w(TAG, "Scanner prefetch failed: ${it.javaClass.simpleName}") }
        }
    }

    /** Opens the scanner; a valid pairing QR continues in [PairActivity], anything else says so. */
    fun scan(context: Context) {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { open(context, it.rawValue) }
            .addOnFailureListener { e ->
                // No Play services, or the scan module could not be downloaded: the paste route remains.
                AppLogger.w(TAG, "Code scanner unavailable: ${e.javaClass.simpleName}")
                Toast.makeText(context, R.string.hub_scan_unavailable, Toast.LENGTH_LONG).show()
            }
    }

    /** Hands a scanned or pasted pairing link to [PairActivity]. Returns false if it is not one. */
    fun open(context: Context, text: String?): Boolean {
        val link = text?.trim().orEmpty()
        if (PairLink.parse(link) == null) {
            Toast.makeText(context, R.string.pair_invalid, Toast.LENGTH_LONG).show()
            return false
        }
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(link), context, PairActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return true
    }

    /** Android stops showing the permission dialog after two refusals; then only its settings page helps. */
    fun openAppSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
