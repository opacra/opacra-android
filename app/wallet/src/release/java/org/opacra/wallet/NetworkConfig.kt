// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet
internal object NetworkConfig {
    fun fixtureRoutes(network:Int):List<Pair<String,String>> = emptyList()
    val options=listOf(0 to "Mainnet",1 to "Testnet")
    fun valid(network:Int)=options.any {it.first==network}
    fun fixture(network:Int)=false
    fun banner(network:Int)=when(network){0->"MAINNET: OPCA";1->"TESTNET: test coins only";else->error("Unsupported wallet network")}
    fun endpoint(network:Int,stored:String?):String=stored ?: if(network==0)Policy.DEFAULT_NODE else ""
}
