// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import java.util.concurrent.atomic.AtomicReference

internal data class PreparedSend(val display:String,val descriptor:String,val digest:String)
internal class SendConfirmation {
    private val pending=AtomicReference<PreparedSend?>(null)
    fun replace(value:PreparedSend){pending.set(value)}
    fun revoke(){pending.set(null)}
    fun claim(actual:String,expectedDigest:String?):PreparedSend {
        val result=pending.getAndSet(null)
        check(result!=null && result.descriptor==actual && (expectedDigest==null || result.digest==expectedDigest)) {
            "Payment confirmation changed. Prepare again deliberately."
        }
        return result
    }
}
