// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI

internal object Policy {
    const val DEFAULT_NODE = "https://node.opacra.org:443"
    private val maximum = BigInteger("18446744073709551615")
    fun atomic(text: String): String {
        require(Regex("[0-9]+(\\.[0-9]{1,12})?").matches(text)) { "Use up to 12 decimal places." }
        val n = BigDecimal(text).movePointRight(12).toBigIntegerExact()
        require(n.signum() > 0 && n <= maximum) { "Enter a valid OPCA amount." }
        return n.toString()
    }
    fun display(atomic: String) = BigDecimal(BigInteger(atomic), 12).stripTrailingZeros().toPlainString() + " OPCA"
    fun node(text: String, allowLocalHttp: Boolean): String {
        val uri = URI(text)
        require(uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null && uri.query == null && uri.path in listOf("", "/")) { "Use a node URL with no login, path or query." }
        if(uri.scheme == "http") {
            val host = uri.host
            val pieces=host.split('.')
            val octets = pieces.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 && n.toString()==it } }
            val local = host == "localhost" || host == "[::1]" || (pieces.size==4 && octets.size == 4 && (octets[0] == 127 || octets[0] == 10 || (octets[0] == 192 && octets[1] == 168) || (octets[0] == 172 && octets[1] in 16..31)))
            require(allowLocalHttp && local) { "HTTP requires a deliberate local-node choice and a literal local address." }
        }
        require(uri.port == -1 || uri.port in 1..65535) { "Invalid port." }
        return text.trimEnd('/')
    }
    data class Payment(val address: String, val amount: String?)
    fun payment(text: String): Payment {
        val s = text.trim()
        if(!s.startsWith("opacra:"))return Payment(s, null)
        val rest = s.removePrefix("opacra:")
        val parts = rest.split('?', limit=2)
        require(Regex("[1-9A-HJ-NP-Za-km-z]+").matches(parts[0])) { "Invalid address." }
        var amount: String? = null
        if(parts.size == 2) for(item in parts[1].split('&')) {
            val pair = item.split('=', limit=2)
            require(pair.size == 2 && pair[0] == "tx_amount" && amount == null) { "Unsupported payment request field." }
            atomic(pair[1]); amount = pair[1]
        }
        return Payment(parts[0], amount)
    }
}
