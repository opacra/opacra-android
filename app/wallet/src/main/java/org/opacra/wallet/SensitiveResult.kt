// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

/** Drops immutable JVM results; wipes owned mutable buffers. No JVM erasure claim. */
internal class SensitiveResult<T>(private var value:T?) {
    fun take():T? { val result=value;value=null;return result }
    fun clear() { erase(value);value=null }
    companion object {
        fun erase(value:Any?) { when(value) { is CharArray->value.fill('\u0000');is ByteArray->value.fill(0) } }
    }
}
