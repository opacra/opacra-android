// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

internal class PaymentStatus(val records: List<SendRecord>?) {
    private val byId = records?.associateBy { it.txid }
    val atCapacity = records?.count { it.state != RelayState.CONFIRMED }?.let { it >= MAX_UNRESOLVED_SENDS } == true
    val pausesSends = records == null || atCapacity || records.any { it.blocks() }

    fun journalLabel(record:SendRecord,current:Boolean):String = when(record.state) {
        RelayState.ARMED, RelayState.UNKNOWN -> "Outcome unknown"
        RelayState.SUBMITTED -> if(current) "In selected node's pool" else "Status unverified"
        RelayState.CONFIRMED -> if(current) "Confirmed in selected chain" else "Status unverified"
    }

    fun withoutHistory(outgoingIds:Set<String>):List<SendRecord> = records.orEmpty().filter {
        it.txid !in outgoingIds && (it.state==RelayState.SUBMITTED || it.state==RelayState.CONFIRMED)
    }

    fun label(row: List<String>, current: Boolean): String {
        if (row[1] != "0") {
            if (byId == null) return "Status unknown"
            byId[row[0]]?.let { return journalLabel(it,current) }
        }
        if (!current) return "Confirmations unverified"
        return when (row[6]) {
            "confirmed" -> row[4] + " confirmations"
            "pending" -> "Pending"
            "failed" -> "Failed locally"
            else -> "Status unknown"
        }
    }

    companion object {
        fun read(): PaymentStatus {
            val records = try { NativeWallet.sendRecords() } catch (_: Exception) { null }
            return PaymentStatus(records)
        }
    }
}
