/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.sms

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

/**
 * Which SIM slot (0 = first, 1 = second) a call or an SMS used. The hub uses it to tell a work SIM
 * from a personal one. Android names the SIM differently in each place:
 *  - an SMS broadcast carries the subscription id (extra "subscription");
 *  - a call-log row carries PHONE_ACCOUNT_ID, which is the subscription id on most phones and the
 *    SIM's ICCID on some older ones.
 * Both are matched against SubscriptionManager's active SIMs. Needs READ_PHONE_STATE; null if unknown.
 */
object SimSlots {
    data class Sim(val subscriptionId: Int, val iccId: String?, val slot: Int)

    /** Pure matching, unit-tested. */
    fun match(accountId: String?, sims: List<Sim>): Int? {
        val id = accountId?.trim().orEmpty()
        if (id.isEmpty()) return null
        id.toIntOrNull()?.let { n -> sims.firstOrNull { it.subscriptionId == n }?.let { return it.slot } }
        return sims.firstOrNull { !it.iccId.isNullOrBlank() && (id == it.iccId || id.startsWith(it.iccId) || it.iccId.startsWith(id)) }?.slot
    }

    @SuppressLint("MissingPermission")
    fun active(context: Context): List<Sim> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        return runCatching {
            sm.activeSubscriptionInfoList.orEmpty().map { Sim(it.subscriptionId, runCatching { it.iccId }.getOrNull(), it.simSlotIndex) }
        }.getOrDefault(emptyList())
    }

    fun slotForSubscription(context: Context, subId: Int): Int? =
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) null else match(subId.toString(), active(context))

    fun slotForAccount(context: Context, accountId: String?, sims: List<Sim> = active(context)): Int? = match(accountId, sims)
}
