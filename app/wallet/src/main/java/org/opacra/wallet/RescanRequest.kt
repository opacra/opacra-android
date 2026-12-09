// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.content.SharedPreferences

internal object RescanRequest {
    private lateinit var prefs: SharedPreferences
    private var pendingInProcess = false
    private var generation = 0L

    fun initialize(context: Context) {
        prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
    }

    @Synchronized fun pending() = pendingInProcess || prefs.getBoolean("rescanPending", false)

    @Synchronized fun request() {
        pendingInProcess = true
        generation++
        check(prefs.edit().putBoolean("rescanPending", true).putBoolean("genesisRequested", true)
            .putLong("restoreHeight", 0).commit()) { "Could not save the rescan request. Sending is paused. Try the full rescan again." }
    }

    @Synchronized fun ticket(): Long? = if (pending()) generation else null

    @Synchronized fun completed(ticket: Long) {
        check(ticket == generation) { "A newer rescan is pending." }
        pendingInProcess = true
        check(prefs.edit().remove("rescanPending").putBoolean("genesisRequested", true)
            .putLong("restoreHeight", 0).commit()) { "Could not save rescan completion. Sending is paused." }
        pendingInProcess = false
    }
}
