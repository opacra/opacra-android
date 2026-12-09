// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

internal class AddressClipboard(context:Context) {
    private val clipboard=context.applicationContext.getSystemService(ClipboardManager::class.java)
    private val handler=Handler(Looper.getMainLooper())
    private val ownerExtra="org.opacra.wallet.clipOwner"
    private val prefs=context.applicationContext.getSharedPreferences("address-clipboard", Context.MODE_PRIVATE)
    private var copied:String?=null
    private val expire=Runnable {clearOwned()}
    fun copy(address:String):Boolean {
        require(address.length in 90..120 && address.all {it in "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"})
        clearOwned()
        val token=java.util.UUID.randomUUID().toString()
        val clip=ClipData.newPlainText("Opacra address",address)
        clip.description.extras=PersistableBundle().apply {
            putString(ownerExtra,token)
            if(Build.VERSION.SDK_INT>=33) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true)
        }
        // Preserve the previous owner until Android has accepted the replacement.
        if (!prefs.edit().putString("stagedOwner",token).commit()) return false
        try {clipboard.setPrimaryClip(clip)} catch (_:SecurityException) {return false}
        prefs.edit().putString("owner",token).remove("stagedOwner").apply()
        copied=token
        handler.postDelayed(expire,60_000)
        return true
    }
    fun clearOwned() {
        handler.removeCallbacks(expire)
        val token=copied ?: return
        copied=null
        clearToken(token)
    }
    fun clearAbandoned() {
        if (copied!=null) return
        prefs.getString("stagedOwner",null)?.let(::clearToken)
        prefs.getString("owner",null)?.let(::clearToken)
    }
    private fun clearToken(old:String) {
        val field=when(old) {
            prefs.getString("owner",null) -> "owner"
            prefs.getString("stagedOwner",null) -> "stagedOwner"
            else -> return
        }
        try {
            // Background reads may be refused. Retry when the window regains focus.
            val description=clipboard.primaryClipDescription ?: return
            if (description.extras?.getString(ownerExtra)==old) {
                if(Build.VERSION.SDK_INT>=28)clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(ClipData.newPlainText("",""))
            }
            prefs.edit().remove(field).apply()
        } catch (_:SecurityException) { /* Retry with window focus. */ }
    }
}
