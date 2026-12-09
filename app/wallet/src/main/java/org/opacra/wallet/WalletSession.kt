// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

/** Process owner. Activities never own/shut down the worker or native wallet. */
internal object WalletSession {
    private val generations=SessionGeneration()
    private val executor=CrashGuard.executor()
    private val handler=CrashGuard.handler()
    private val operation=ThreadLocal<Long?>()
    private val jobs=mutableSetOf<Job<*>>()
    private var observerOwner:Any?=null
    private var observer:(()->Unit)?=null
    @Volatile var closing=false;private set
    var closeNotice="";private set
    fun ticket()=generations.current()
    fun current(ticket:Long)=generations.valid(ticket) && !closing
    fun requireCurrentOperation() {
        operation.get()?.let {check(current(it)){"Wallet session ended. Unlock again deliberately."}}
    }
    private var displaced:(()->Unit)?=null
    fun owns(owner:Any)=observerOwner===owner
    fun observe(owner:Any,onDisplaced:()->Unit={},callback:()->Unit) {
        if(observerOwner!=null && observerOwner!==owner) {
            val retire=displaced
            observerOwner=null;observer=null;displaced=null
            if(!closing) invalidate()
            retire?.invoke()
        }
        observerOwner=owner;observer=callback;displaced=onDisplaced
    }
    fun release(owner:Any) {
        if(observerOwner!==owner) return
        observerOwner=null;observer=null;displaced=null
        if(!closing) invalidate()
    }
    private class Job<T>(var action:(()->T)?,var done:((T)->Unit)?,var failed:((Exception)->Unit)?,var discard:(()->Unit)?) {
        var running=false
        fun detach() { done=null;failed=null;action=null;if(!running){discard?.invoke();discard=null} }
    }
    fun <T> submit(ticket:Long,action:()->T,done:(T)->Unit,failed:(Exception)->Unit,discard:()->Unit={}) {
        check(current(ticket)){"Wallet session ended."}
        val job=Job(action,done,failed,discard)
        synchronized(jobs){jobs.add(job)}
        executor.execute {
            var result:SensitiveResult<T>?=null
            var error:Exception?=null
            try {
                operation.set(ticket)
                requireCurrentOperation()
                val run=synchronized(jobs){job.action.also {job.action=null;job.running=it!=null}}
                if(run!=null)result=SensitiveResult(run())
            }catch(e:Exception){LifecycleCheckpoint.failed(e);error=e}
            finally {operation.remove()}
            val owned=result
            handler.post {
                try {
                    if(current(ticket)) {
                        val e=error
                        if(e!=null)job.failed?.invoke(e)
                        else owned?.take()?.let {job.done?.invoke(it)}
                    }
                }finally {owned?.clear();error=null;synchronized(jobs){job.running=false;job.detach();jobs.remove(job)}}
            }
        }
    }
    fun invalidate() {
        val closingTicket=generations.invalidate();closing=true
        synchronized(jobs){jobs.forEach {it.detach()}}
        NativeWallet.stop() // Interrupts sockets without waiting for the worker.
        executor.execute {
            val notice=try {NativeWallet.close()}catch(_:Exception){"Wallet locked. Recent changes could not be saved. Unlock and sync before sending."}
            handler.post {
                if(generations.valid(closingTicket)) {
                    closeNotice=notice;closing=false;observer?.invoke()
                }
            }
        }
    }
}
