// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet
internal object LifecycleCheckpoint {
    @Suppress("UNUSED_PARAMETER", "NOTHING_TO_INLINE") inline fun reached(label:String) {}
    @Suppress("UNUSED_PARAMETER", "NOTHING_TO_INLINE") inline fun failed(error:Throwable) {}
}
