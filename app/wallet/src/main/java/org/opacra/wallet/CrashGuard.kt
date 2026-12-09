// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.util.Log
import java.util.concurrent.Executors

/** Catch at owned execution boundaries, before Android's uncaught-exception pre-handler. */
internal object CrashGuard {
    fun stop():Nothing {
        Log.e("OpacraWallet","Wallet stopped unexpectedly. Reopen and sync. No automatic send retry will occur.")
        Process.killProcess(Process.myPid())
        kotlin.system.exitProcess(1)
    }
    fun run(action:()->Unit) {try {action()}catch(_:Throwable){stop()}}
    fun thread(name:String,action:()->Unit)=Thread({CrashGuard.run(action)},name)
    fun executor()=Executors.newSingleThreadExecutor {task->thread("wallet-foreground"){task.run()}}
    fun handler()=object:Handler(Looper.getMainLooper()) {
        override fun dispatchMessage(message:Message){CrashGuard.run {super.dispatchMessage(message)}}
    }
    fun handlerThread(name:String)=object:HandlerThread(name) {
        override fun run(){CrashGuard.run {super.run()}}
    }
}
