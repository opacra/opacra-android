// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.SharedPreferences

internal object BackupConfirmation {
    // A failed Android commit may already have updated the process-local preference map.
    private var failed=false
    @Synchronized fun accepted(prefs:SharedPreferences)=!failed && prefs.getBoolean("backupConfirmed",false)
    @Synchronized fun save(prefs:SharedPreferences,value:Boolean):Boolean {
        failed=true
        val saved=prefs.edit().putBoolean("backupConfirmed",value).commit()
        failed=!saved
        return saved
    }
}
