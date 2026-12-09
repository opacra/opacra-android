// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet
internal object NetworkConfig {
    private const val phoneEndpoint="http://127.0.0.1:38881"
    // The emulator reaches the host's test node at 10.0.2.2; a USB test phone reaches it through adb reverse.
    private val emulator=android.os.Build.HARDWARE in setOf("ranchu","goldfish")
    val fixtureEndpoint=if(emulator)"http://10.0.2.2:38881" else phoneEndpoint
    fun fixtureRoutes(network:Int):List<Pair<String,String>> = if (fixture(network)) listOf("Emulator fixture" to fixtureEndpoint,"USB phone fixture" to phoneEndpoint) else emptyList()
    val options=listOf(0 to "Mainnet",1 to "Testnet",2 to "Local regtest")
    fun valid(network:Int)=options.any {it.first==network}
    fun fixture(network:Int)=network==2
    fun banner(network:Int)=when(network){0->"MAINNET: OPCA";1->"TESTNET: test coins only";2->"REGTEST: worthless test coins";else->error("Unsupported wallet network")}
    fun endpoint(network:Int,stored:String?):String=if(network==2)(if(stored==phoneEndpoint) phoneEndpoint else fixtureEndpoint) else stored ?: if(network==0)Policy.DEFAULT_NODE else ""
}
