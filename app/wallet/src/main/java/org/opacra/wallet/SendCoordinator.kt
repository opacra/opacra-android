// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import java.time.Instant
import java.util.UUID

// State "0" means no sync has finished since the wallet was opened, restored or switched node.
internal class SendStatusChanged(val state:String):IllegalStateException(
    if(state=="0") "Fund index incomplete. Sync fully before preparing a send."
    else "The selected node or wallet tip is no longer current. Sync before sending.")

internal fun checkSendStatus(state:String) {
    if(state.isNotEmpty()) throw SendStatusChanged(state)
}

internal object SendCoordinator {
    private lateinit var context:Context
    // This lock is never taken by stop/close. No PIN lock spans JNI.
    private val serial=Any()
    private val confirmation=SendConfirmation()
    private var journalReadFailed=false // Under serial. Only a fresh durable reconciliation clears this gate.
    fun initialize(app:Context){context=app.applicationContext;RescanRequest.initialize(context)}
    fun invalidate(){confirmation.revoke()} // No serial/PIN/native lock; safe from onStop.
    private fun store(binding:String):SendIntentStore {
        val parts=binding.lines();check(parts.size==2)
        return SendIntentStore(context,parts[0].toInt(),parts[1]) { journalReadFailed=true }
    }
    fun prepare(binding:()->String,preflight:()->Unit,prepare:()->String,describe:()->String,discardOnFailure:()->Unit):PreparedSend=synchronized(serial) {
        confirmation.revoke()
        try {
            check(!journalReadFailed) { "Payment status unknown. Sync before sending." }
            check(!RescanRequest.pending()) { "A full rescan is pending." }
            WalletSession.requireCurrentOperation();preflight()
            val ledger=store(binding());ledger.migrate();SendProtocol(ledger).requireReady()
            WalletSession.requireCurrentOperation()
            val display=prepare()
            val description=describe()
            SendIntentStore.descriptor(description)
            val result=PreparedSend(display,description,SendIntentStore.digest(description))
            WalletSession.requireCurrentOperation();confirmation.replace(result);result
        } catch (failure:Throwable) {
            try {discardOnFailure()} catch (cleanup:Throwable) {failure.addSuppressed(cleanup)}
            throw failure
        }
    }
    fun commit(expectedDigest:String?,description:()->String,relay:(String,String)->String,discard:()->Unit):String=synchronized(serial) {
        try {
            WalletSession.requireCurrentOperation()
            check(!journalReadFailed) { "Payment status unknown. Sync before sending." }
            check(!RescanRequest.pending()) { "A full rescan is pending." }
            val raw=description() // Native storage/pending checks happen before journal mutation.
            confirmation.claim(raw,expectedDigest)
            val o=SendIntentStore.descriptor(raw)
            val ledger=SendIntentStore(context,o.getInt("network"),o.getString("wallet")) { journalReadFailed=true }
            ledger.migrate()
            val intent=SendRecord(UUID.randomUUID().toString(),raw,SendIntentStore.digest(raw),o.getJSONObject("transaction").getString("txid"),Instant.now().toString())
            SendProtocol(ledger).confirm(intent,{WalletSession.requireCurrentOperation()}) {
                LifecycleCheckpoint.reached("send.beforeRelay")
                val answer=relay(intent.descriptor,intent.digest)
                LifecycleCheckpoint.reached("send.afterRelay")
                answer=="submitted"
            }
        }finally {discard()} // A failed journal write does not leave a reusable confirmation.
    }
    private fun schema():Int {
        val meta=DurableRecord(context,"meta")
        if(!meta.exists()) {
            check(SetupController(context).state() != SetupController.State.COMPLETE) { "Payment metadata unavailable." }
            return 0
        }
        val bytes=meta.read()
        return try {org.json.JSONObject(String(bytes,Charsets.UTF_8)).let { data ->
            if (!data.has("sendSchema")) {
                0 // A partially completed migration may already have a valid empty journal.
            } else data.getInt("sendSchema").also { check(it==SendIntentStore.SCHEMA) { "Unknown payment schema." } }
        }}finally {bytes.fill(0)}
    }
    fun recordsForRefresh(binding:String):List<SendRecord> = synchronized(serial) {
        try {
            if (schema()==0) store(binding).preMigrationRecords() else store(binding).read()
        } catch (e:Exception) { journalReadFailed=true; throw e }
    }
    fun records(binding:String):List<SendRecord> = synchronized(serial) {
        check(!journalReadFailed) { "Payment status unknown. Sync before sending." }
        recordsForRefresh(binding)
    }
    fun reconcile(binding:String,evidence:String,effectiveReorgLimit:String)=synchronized(serial) {
        val lines=evidence.lines()
        check(lines.first()=="NODE1") { "Fresh payment evidence is unavailable." }
        // Pre-journal installations remain readable. Migration is explicit at first prepare.
        if(schema()==0) { store(binding).preMigrationRecords();journalReadFailed=false;return@synchronized }
        val confirmed=mutableMapOf<String,ULong>()
        val pool=mutableSetOf<String>()
        for (line in lines.drop(1)) {
            val fields=line.split('|')
            check(fields.size==2 && fields[0].matches(Regex("[0-9a-f]{64}")))
            val id=fields[0]
            val depth=fields[1].toULongOrNull() ?: error("Invalid confirmation depth.")
            check(id !in confirmed && id !in pool)
            if(depth==0uL) pool.add(id) else confirmed[id]=depth
        }
        val protocol=SendProtocol(store(binding))
        journalReadFailed=true
        protocol.reconcileAndCompact(confirmed,pool,effectiveReorgLimit)
        journalReadFailed=false
    }
    fun finishObservation(binding:String,tracked:List<Pair<String,String>>,evidence:String,
                          validate:()->String,complete:()->String):String = synchronized(serial) {
        WalletSession.requireCurrentOperation()
        val limit=validate()
        check(recordsForRefresh(binding).map{it.attempt to it.txid}==tracked) { "Payment records changed. Sync again." }
        reconcile(binding,evidence,limit)
        WalletSession.requireCurrentOperation()
        complete()
    }
    fun acknowledge(binding:()->String,attempt:String,pin:CharArray,ticket:Long)=synchronized(serial) {
        try {
            check(WalletSession.current(ticket)){"Wallet session ended."}
            Vault(context).unlock(pin) // Fresh PIN required here, not merely a UI promise.
            WalletSession.requireCurrentOperation();check(WalletSession.current(ticket)){"Wallet session ended."}
            SendProtocol(store(binding())).acknowledge(attempt)
        }finally {pin.fill('\u0000')}
    }
}
