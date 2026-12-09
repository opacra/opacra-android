// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.app.Application
import android.os.Process
import android.util.Log

class WalletApplication:Application() {
    override fun onCreate() {
        super.onCreate()
        WalletSession.ticket() // Application-owned serialized wallet lifetime.
        SendCoordinator.initialize(this)
        try {PlatformTrust.install()}catch(_:Exception){ /* HTTPS fails closed; UI reports trust unavailable. */ }
        // Last-resort termination only. Android's pre-handler can log before this;
        // app-owned workers, posted callbacks and UI actions use CrashGuard instead.
        Thread.setDefaultUncaughtExceptionHandler {_,_->CrashGuard.stop()}
    }
}
