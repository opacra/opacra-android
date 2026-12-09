// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject

internal open class AuthProblem(message:String):IllegalStateException(message)
internal class AuthStorageProblem:AuthProblem("Not enough storage to unlock safely. Free some space, then try again.")

internal class PinGate(private val context:Context) {
    companion object {
        internal val lock=Any()
        fun valid(pin:CharArray)=pin.size in 8..64 && pin.all {it in '0'..'9'}
        fun delayMillis(attempts:Int):Long=if(attempts<=0)0 else (5_000L shl (attempts-1).coerceAtMost(10)).coerceAtMost(3_600_000L)
    }
    private val record=DurableRecord(context,"pin")
    internal fun currentFile()=record.currentFile()
    private fun damaged():Nothing=throw AuthProblem("PIN protection state is unavailable or changed. Restore from your paper backup; it cannot be reset here.")
    private fun boot():Int=try {Settings.Global.getInt(context.contentResolver,Settings.Global.BOOT_COUNT)}catch(_:Exception){damaged()}
    private data class State(val attempts:Int,val boot:Int,val until:Long)
    private fun save(attempts:Int,boot:Int,until:Long):State {
        val bytes=JSONObject().put("attempts",attempts).put("boot",boot).put("until",until).toString().toByteArray()
        try {
            // DurableRecord verifies the existing committed state before this callback.
            record.write(bytes) {StorageReserve.releaseForWrite(context)}
        }catch(e:AuthProblem){throw e}
        catch(e:Exception) {
            var cause:Throwable?=e
            repeat(16) {
                if(cause is android.system.ErrnoException && (cause as android.system.ErrnoException).errno==android.system.OsConstants.ENOSPC)throw AuthStorageProblem()
                cause=cause?.cause
            }
            throw AuthProblem("Wallet protection update did not complete. Try again deliberately.")
        }finally {bytes.fill(0)}
        return State(attempts,boot,until)
    }
    private fun load():State {
        try {
            val bytes=record.read()
            val data=try {JSONObject(String(bytes,Charsets.UTF_8))}finally {bytes.fill(0)}
            val s=State(data.getInt("attempts"),data.getInt("boot"),data.getLong("until"))
            if(s.attempts !in 0..1_000_000 || s.until<0)damaged()
            return s
        }catch(e:AuthProblem){throw e}catch(_:Exception){damaged()}
    }
    fun initialize()=synchronized(lock) {
        if(record.exists() || WalletStorage.store().aliases().toList().any {it.startsWith("opacra.record.v1.pin.")})damaged()
        save(0,boot(),0);Unit
    }
    // Explicit startup/authentication mutation, never called by a status poll.
    fun reconcileBoot()=synchronized(lock) {
        val s=load();val current=boot()
        if(s.boot!=current)save(s.attempts,current,SystemClock.elapsedRealtime()+delayMillis(s.attempts))
        Unit
    }
    fun remainingSeconds():Long=synchronized(lock) {
        val s=load()
        // Until a durable boot reconciliation succeeds, the full delay stays due.
        if(s.boot!=boot())(delayMillis(s.attempts)+999)/1000 else ((s.until-SystemClock.elapsedRealtime()).coerceAtLeast(0)+999)/1000
    }
    fun requireReady()=synchronized(lock){reconcileBoot();val seconds=remainingSeconds();if(seconds>0)throw AuthProblem("PIN attempts are paused. Wait $seconds seconds before trying again.")}
    fun reserveAttempt()=synchronized(lock) {
        requireReady();val s=load();val attempts=(s.attempts+1).coerceAtMost(1_000_000)
        save(attempts,boot(),SystemClock.elapsedRealtime()+delayMillis(attempts));Unit
    }
    fun authenticated()=synchronized(lock){load();save(0,boot(),0);StorageReserve.replenish(context);Unit}
}
