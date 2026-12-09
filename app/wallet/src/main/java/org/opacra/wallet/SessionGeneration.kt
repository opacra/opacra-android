// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import java.util.concurrent.atomic.AtomicLong

/** Never reuse a generation, even when a closing session has no native wallet. */
internal class SessionGeneration {
    private val generation=AtomicLong(1)
    fun current()=generation.get()
    fun valid(ticket:Long)=ticket==generation.get()
    fun invalidate():Long= generation.incrementAndGet().also { check(it>0) }
}
