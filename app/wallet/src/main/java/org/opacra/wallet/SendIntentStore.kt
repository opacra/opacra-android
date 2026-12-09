// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

internal class SendIntentStore(private val context:Context,private val network:Int,private val wallet:String,
                               private val onUnavailable:()->Unit={}):IntentLedger {
    private val record=DurableRecord(context,"send")
    private fun problem():Nothing=throw AuthProblem("Payment safety records are unavailable or changed. Sending is disabled. Keep your backup and seek review.")
    private fun objectRead(source:DurableRecord):JSONObject {
        val bytes=source.read()
        return try {JSONObject(String(bytes,Charsets.UTF_8))}finally {bytes.fill(0)}
    }
    private fun objectWrite(source:DurableRecord,o:JSONObject) {
        val bytes=o.toString().toByteArray(Charsets.UTF_8)
        try {check(bytes.size<=MAX_BYTES){"Payment safety journal is full. Sending is disabled until reviewed."};source.writeVerified(bytes)}catch(e:Exception){onUnavailable();throw e}finally {bytes.fill(0)}
    }
    /** Called before first preparation, never from unlock or countdown/read-only UI. */
    fun migrate()=synchronized(PinGate.lock) {
        try {
            val meta=DurableRecord(context,"meta");val data=objectRead(meta)
            if(data.getInt("network")!=network)problem()
            if(!data.has("sendSchema")) {
                if(!record.exists())objectWrite(record,empty())
                preMigrationRecords() // A partial migration may only contain its initial empty journal.
                data.put("sendSchema",SCHEMA);objectWrite(meta,data)
            }
            if(data.getInt("sendSchema")!=SCHEMA)problem()
            validate(objectRead(record))
        }catch(e:AuthProblem){onUnavailable();throw e}catch(_:Exception){onUnavailable();problem()}
    }
    private fun validate(root:JSONObject):List<SendRecord> {
        if(root.getInt("schema")!=SCHEMA || root.getInt("network")!=network)problem()
        val bound=root.getString("wallet");val rows=root.getJSONArray("records")
        if(bound!=wallet && !(bound.isEmpty() && rows.length()==0))problem()
        val result=(0 until rows.length()).map {i ->
            val o=rows.getJSONObject(i);val description=o.getString("descriptor")
            val parsed=descriptor(description)
            if(parsed.getInt("network")!=network || parsed.getString("wallet")!=wallet)problem()
            val digest=o.getString("digest");if(digest!=digest(description))problem()
            val txid=parsed.getJSONObject("transaction").getString("txid")
            val attempt=o.getString("attempt");UUID.fromString(attempt)
            val utc=o.getString("createdUtc");Instant.parse(utc)
            SendRecord(attempt,description,digest,txid,utc,RelayState.valueOf(o.getString("state")),o.getBoolean("acknowledged"))
        }
        if(result.map {it.attempt}.distinct().size!=result.size || result.map {it.txid}.distinct().size!=result.size)problem()
        return result
    }
    fun preMigrationRecords():List<SendRecord> = synchronized(PinGate.lock) {
        if (record.exists() && validate(objectRead(record)).isNotEmpty()) problem()
        emptyList()
    }
    override fun read():List<SendRecord> = synchronized(PinGate.lock) {
        try {
            val meta=objectRead(DurableRecord(context,"meta"))
            if(meta.getInt("sendSchema")!=SCHEMA || meta.getInt("network")!=network)problem()
            validate(objectRead(record))
        }catch(e:AuthProblem){onUnavailable();throw e}catch(_:Exception){onUnavailable();problem()}
    }
    override fun write(records:List<SendRecord>)=synchronized(PinGate.lock) {
        read() // Never overwrite a missing/corrupt committed head.
        val rows=JSONArray()
        records.forEach {r ->rows.put(JSONObject().put("attempt",r.attempt).put("descriptor",r.descriptor).put("digest",r.digest)
            .put("createdUtc",r.createdUtc).put("state",r.state.name).put("acknowledged",r.acknowledged))}
        val data=JSONObject().put("schema",SCHEMA).put("network",network).put("wallet",wallet).put("records",rows)
        validate(data);objectWrite(record,data)
    }
    private fun empty()=JSONObject().put("schema",SCHEMA).put("network",network).put("wallet","").put("records",JSONArray())
    companion object {
        const val SCHEMA=1
        const val MAX_BYTES=900_000 // Below DurableRecord's sealed 1 MiB limit, including AEAD overhead.
        fun digest(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
        fun descriptor(s:String):JSONObject = try {
            check(s.length<=65_536){"Payment description is too large."}
            val o=JSONObject(s);check(o.getInt("schema")==SCHEMA)
            check(o.getInt("network") in 0..2 && o.getString("wallet").length in 90..200)
            check(o.getString("epoch").toLong()>=0 && o.getString("serial").toLong()>0)
            check(o.getString("recipient").length in 90..200)
            val t=o.getJSONObject("transaction");val hex=Regex("[0-9a-f]{64}")
            check(t.getString("txid").matches(hex))
            check(t.getString("amount").toBigInteger().signum()>0 && t.getString("fee").toBigInteger().signum()>=0)
            val inputs=t.getJSONArray("inputs");check(inputs.length() in 1..1024)
            val keys=(0 until inputs.length()).map {inputs.getString(it)};check(keys.all {it.matches(hex)} && keys.distinct().size==keys.size)
            val payments=t.getJSONArray("payments");check(payments.length() in 1..16)
            var total=java.math.BigInteger.ZERO
            for(i in 0 until payments.length()) {
                val p=payments.getJSONObject(i);check(p.getString("address").length in 90..200)
                val amount=p.getString("amount").toBigInteger();check(amount.signum()>0);total+=amount
            }
            check(total==t.getString("amount").toBigInteger());o
        }catch(_:Exception){throw IllegalStateException("Payment description is invalid. No relay was attempted.")}
        /** Empty and unbound until the first native identity, committed before setup completion. */
        fun initialize(context:Context,network:Int) {
            val record=DurableRecord(context,"send")
            check(!record.exists()){"Payment journal already exists."}
            val data=JSONObject().put("schema",SCHEMA).put("network",network).put("wallet","").put("records",JSONArray()).toString().toByteArray()
            try {record.writeVerified(data);val read=record.read();try {check(read.contentEquals(data))}finally {read.fill(0)}}finally {data.fill(0)}
        }
    }
}
