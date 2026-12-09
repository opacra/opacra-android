// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** Separate disposable process. Never opens a wallet; only a synthetic canary enters it. */
class CrashProbeService:Service() {
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        check(BuildConfig.REGTEST_ENABLED && NativeWallet.dumpProtection()==1)
        val canary=intent!!.getStringExtra("synthetic")!!
        val native=intent.getBooleanExtra("native",false)
        val boundary=intent.getStringExtra("boundary") ?: "worker"
        File(filesDir,"crash-probe-started").writeText(android.os.Process.myPid().toString())
        val crash={
            Thread.sleep(300)
            if(native)NativeWallet.crashProbe(canary) else throw IllegalStateException(canary)
        }
        when(boundary) {
            "main"->CrashGuard.handler().post {crash()}
            "qr"->CrashGuard.handlerThread("synthetic-qr").apply {start();android.os.Handler(looper).post {crash()}}
            else->CrashGuard.thread("synthetic-crash"){crash()}.start()
        }
        return START_NOT_STICKY
    }
}
