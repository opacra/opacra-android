// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet
internal object DeathProbe {
    @Volatile var listener:((String)->Unit)?=null
    @Volatile var failure:((Throwable)->Unit)?=null
    fun reached(label:String){listener?.invoke(label)}
    fun failed(error:Throwable){failure?.invoke(error)}
}
internal object LifecycleCheckpoint {
    fun reached(label:String)=DeathProbe.reached(label)
    fun failed(error:Throwable)=DeathProbe.failed(error)
}
