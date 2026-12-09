// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

internal const val OUTCOME_UNKNOWN="Send outcome unknown. This payment may have reached the node. Sync to check before making another payment."
internal const val MAX_UNRESOLVED_SENDS=256
internal const val UNRESOLVED_CAPACITY="Unresolved payment records have reached the limit of 256. New sends are disabled. Sync to check confirmations; no records were removed."
internal const val ACKNOWLEDGEMENT="I understand this payment may still go through."
internal enum class RelayState { ARMED, UNKNOWN, SUBMITTED, CONFIRMED }
internal data class SendRecord(val attempt:String,val descriptor:String,val digest:String,val txid:String,
    val createdUtc:String,val state:RelayState=RelayState.ARMED,val acknowledged:Boolean=false) {
    fun blocks()=(state==RelayState.ARMED || state==RelayState.UNKNOWN) && !acknowledged
}
internal interface IntentLedger {
    fun read():List<SendRecord>
    /** Returns only after commit, including durable marker. */
    fun write(records:List<SendRecord>)
}
/** No Android/network dependency: this is the production ordering, fault-tested with injected ledgers. */
internal class SendProtocol(private val ledger:IntentLedger) {
    private fun ready(records:List<SendRecord>) {
        check(records.none {it.blocks()}) {OUTCOME_UNKNOWN}
        check(records.count {it.state!=RelayState.CONFIRMED}<MAX_UNRESOLVED_SENDS) {UNRESOLVED_CAPACITY}
    }
    fun requireReady()=ready(ledger.read())
    fun confirm(record:SendRecord,stillCurrent:()->Unit,relay:()->Boolean):String {
        stillCurrent();val before=ledger.read()
        ready(before)
        check(before.none {it.attempt==record.attempt || it.txid==record.txid}) {"This payment was already recorded. Sync before preparing another."}
        check(record.state==RelayState.ARMED && !record.acknowledged)
        // A failure even after the commit marker means no call to relay.
        ledger.write(before+record)
        check(ledger.read()==before+record) {"Payment record could not be verified. No relay was attempted."}
        val submitted=try {stillCurrent();relay()}catch(_:Exception){false}
        val result=record.copy(state=if(submitted)RelayState.SUBMITTED else RelayState.UNKNOWN)
        try {
            ledger.write(before+result)
            check(ledger.read()==before+result)
        }catch(_:Exception){return OUTCOME_UNKNOWN} // Earlier armed record survives.
        return if(submitted)"Submitted. Sync to check confirmations." else OUTCOME_UNKNOWN
    }
    fun acknowledge(attempt:String) {
        val before=ledger.read();val old=before.singleOrNull {it.attempt==attempt}
        check(old!=null && old.blocks()) {"Payment state changed. Review it again."}
        val after=before.map {if(it.attempt==attempt)it.copy(acknowledged=true) else it}
        ledger.write(after);check(ledger.read()==after) {"Acknowledgement could not be saved."}
    }
    private fun reconciled(before:List<SendRecord>,confirmed:Set<String>,inPool:Set<String>)=before.map {old ->
        when {
            old.txid in confirmed ->old.copy(state=RelayState.CONFIRMED)
            old.state==RelayState.CONFIRMED ->old.copy(state=RelayState.UNKNOWN,acknowledged=false)
            old.txid in inPool ->old.copy(state=RelayState.SUBMITTED)
            old.state==RelayState.SUBMITTED ->old.copy(state=RelayState.UNKNOWN,acknowledged=false)
            old.state==RelayState.ARMED ->old.copy(state=RelayState.UNKNOWN)
            else ->old
        }
    }
    private fun commitChange(before:List<SendRecord>,after:List<SendRecord>) {
        if(after!=before){ledger.write(after);check(ledger.read()==after){"Payment safety state could not be verified."}}
    }
    /** State-only transition retained for the original protocol tests. No records are deleted. */
    fun reconcile(confirmed:Set<String>,inPool:Set<String>) {
        val before=ledger.read();commitChange(before,reconciled(before,confirmed,inPool))
    }
    private fun threshold(limitText:String):ULong {
        val limit=limitText.toULongOrNull()
            ?: error("Reorg allowance is unavailable. Payment safety records were kept.")
        check(limit<=ULong.MAX_VALUE-44uL){"Reorg allowance is too large. Payment safety records were kept."}
        return maxOf(144uL,limit+44uL)
    }
    private fun compacted(records:List<SendRecord>,confirmedDepths:Map<String,ULong>,depth:ULong):List<SendRecord> {
        check(confirmedDepths.keys.all{it.matches(Regex("[0-9a-f]{64}"))})
        val after=records.filterNot{it.state==RelayState.CONFIRMED && (confirmedDepths[it.txid] ?: 0uL)>=depth}
        // Defense in depth: no unresolved state can be lost to the eligibility predicate.
        check(after.filter{it.state!=RelayState.CONFIRMED}==records.filter{it.state!=RelayState.CONFIRMED})
        return after
    }
    /** Production entry: one complete generation, with no oversized pre-compaction intermediate.
     * Called only with exact outgoing txid depths after an explicit completed sync.
     * No archive: a deeper reorg cannot recreate a deleted safety record.
     */
    fun reconcileAndCompact(confirmedDepths:Map<String,ULong>,inPool:Set<String>,effectiveReorgLimit:String):Int {
        val depth=threshold(effectiveReorgLimit)
        val before=ledger.read()
        val updated=reconciled(before,confirmedDepths.keys,inPool)
        val after=compacted(updated,confirmedDepths,depth)
        commitChange(before,after);return before.size-after.size
    }
    /** Eligibility-only operation used by the compaction fault and boundary fixtures. */
    fun compact(confirmedDepths:Map<String,ULong>,effectiveReorgLimit:String):Int {
        val depth=threshold(effectiveReorgLimit);val before=ledger.read()
        val after=compacted(before,confirmedDepths,depth)
        commitChange(before,after);return before.size-after.size
    }
}
