// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

internal object NativeWallet {
    external fun legacyScanProbe(rescan:Boolean):String
    external fun identityFault(arm:Boolean):Long
    external fun rpcProfile(begin:Boolean):String
    external fun crashProbe(synthetic:String)
    external fun installSystemRoots(certificates:Array<ByteArray>)
    external fun addressValid(address:String,network:Int):Boolean
    external fun installTestRoot(certificate:ByteArray)
    external fun integratedAddressProbe():String
    init { System.loadLibrary("opacra_wallet") }
    private external fun generation():Long
    private external fun openNative(path:String,password:String,network:Int,mode:Int,words:String,height:Long,epoch:Long):String
    fun open(path:String,password:String,network:Int,mode:Int,words:String,height:Long):String {
        val epoch=generation();WalletSession.requireCurrentOperation()
        val result=openNative(path,password,network,mode,words,height,epoch)
        WalletSession.requireCurrentOperation();return result
    }
    private external fun closeNative():String
    fun close():String {SendCoordinator.invalidate();return closeNative()}
    external fun flush(): String
    external fun storageStatus(): String
    external fun iconvProbe(): String
    external fun setupProbe(stage:Int):Int
    external fun hostileInit(path:String):String
    external fun hostileCommand(command:String):String
    external fun hostileClose()
    private external fun stopNative()
    fun stop(){SendCoordinator.invalidate();stopNative()}
    private val scanLock=Any() // stop does not take this lock; lock/stop can interrupt a blocked RPC.
    private external fun configureNative(endpoint:String):String
    fun configure(endpoint:String):String = synchronized(scanLock) {configureNative(endpoint)}
    private external fun refreshNative(rescan:Boolean,tracked:String):String
    private external fun completeRefresh(ticket:Long):String
    private external fun binding():String
    private external fun effectiveMaxReorgDepth(ticket:Long):String
    fun refresh(rescan:Boolean):String = synchronized(scanLock) {
        val session=WalletSession.ticket()
        val request=RescanRequest.ticket()
        val identity=binding()
        val rows=try { SendCoordinator.recordsForRefresh(identity) } catch (_:Exception) { null }
        val tracked=rows.orEmpty().joinToString("\n") { it.txid }
        val evidence=refreshNative(rescan || request!=null,tracked)
        WalletSession.requireCurrentOperation()
        if(evidence=="unverified" || evidence.startsWith("catching|")) return@synchronized evidence
        if (rows==null) return@synchronized "unverified"
        val ticket=evidence.substringBefore('\n').toLong()
        val result=SendCoordinator.finishObservation(identity,rows.map{it.attempt to it.txid},evidence.substringAfter('\n'),
            validate={check(WalletSession.current(session) && binding()==identity);effectiveMaxReorgDepth(ticket)},
            complete={check(WalletSession.current(session));completeRefresh(ticket)})
        if (request!=null) RescanRequest.completed(request)
        result
    }
    fun sendRecords():List<SendRecord> = SendCoordinator.records(binding())
    fun acknowledgeSend(attempt:String,pin:CharArray,ticket:Long) = SendCoordinator.acknowledge({binding()},attempt,pin,ticket)
    external fun snapshot(): String
    external fun scanProgress(): String
    external fun seed(): String
    external fun address(next: Boolean): String
    private external fun sendPreflight():String
    private external fun prepareNative(destination:String,atomicAmount:String,all:Boolean):String
    fun prepare(destination:String,atomicAmount:String,all:Boolean):String = prepareForConfirmation(destination,atomicAmount,all).display
    fun prepareForConfirmation(destination:String,atomicAmount:String,all:Boolean):PreparedSend =
        SendCoordinator.prepare({binding()},{checkSendStatus(sendPreflight())},{prepareNative(destination,atomicAmount,all)},{describePending()},{discardNative()})
    private external fun discardNative():String
    fun discard():String {SendCoordinator.invalidate();return discardNative()}
    private external fun describePending():String
    private external fun commitAuthorized(description:String,digest:String):String
    private external fun commitPreflight():String
    // The relay gate also accepts a node chain that only grew past the tip this payment was prepared at.
    fun commit(expectedDigest:String?=null):String = SendCoordinator.commit(expectedDigest,{checkSendStatus(commitPreflight());describePending()},{description,digest->commitAuthorized(description,digest)},{discard()})
    // Blocks arrive about every 30 s, so a review first catches up with the node, then prepares at its tip.
    // A block landing between the two only repeats the catch-up (at most 3 attempts); every other refusal is final.
    // Only a wallet already fully synced this session catches up; any other wallet refuses exactly as before
    // (a first sync belongs on the sync screen with its progress, not hidden behind a payment review).
    fun prepareFresh(destination:String,atomicAmount:String,all:Boolean):PreparedSend {
        if(snapshot().lines().getOrNull(4)!="1" || RescanRequest.pending()) return prepareForConfirmation(destination,atomicAmount,all)
        var attempts=0
        while(true) {
            refresh(false)
            try { return prepareForConfirmation(destination,atomicAmount,all) }
            catch(e:SendStatusChanged) { if(e.state!="unverified" || ++attempts>=3) throw e }
        }
    }
    external fun counters(): String
    external fun auditArtifact(bytes: ByteArray, patterns: Array<String>, control: Boolean): Int
    external fun dumpProtection(): Int
    external fun refreshProbe(height: Long): Long
}
