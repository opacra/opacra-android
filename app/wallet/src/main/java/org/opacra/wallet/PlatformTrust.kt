// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet
import java.security.KeyStore
import java.security.cert.X509Certificate
internal object PlatformTrust {
    @Volatile var available=false
        private set
    fun install() {
        val store=KeyStore.getInstance("AndroidCAStore").apply {load(null)}
        // Framework system aliases honor the platform's enabled system trust roots.
        // User-added CAs are deliberately excluded. No downloaded/custom CA file.
        val certificates=store.aliases().toList().filter {it.startsWith("system:")}.map {
            (store.getCertificate(it) as X509Certificate).encoded
        }
        check(certificates.isNotEmpty()) {"Android system certificate store is unavailable."}
        NativeWallet.installSystemRoots(certificates.toTypedArray())
        available=true
    }
}
