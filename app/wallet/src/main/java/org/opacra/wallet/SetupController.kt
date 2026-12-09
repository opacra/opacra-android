// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File

internal class SetupController(private val context:Context) {
    enum class State { NEW, INCOMPLETE, COMPLETE, UNRECOGNIZED }
    private val begun="opacra.setup.v1.begun"
    private val complete="opacra.setup.v1.completed"
    fun state():State=synchronized(PinGate.lock) {
        val store=WalletStorage.store()
        if(store.containsAlias(complete))State.COMPLETE
        else if(store.containsAlias(begun))State.INCOMPLETE
        else if(WalletStorage.root(context).exists() || File(context.noBackupFilesDir,"wallet.keys").exists() || store.aliases().toList().any {it.startsWith("opacra")})State.UNRECOGNIZED
        else State.NEW
    }
    fun begin()=synchronized(PinGate.lock) {
        check(state()==State.NEW){"Existing wallet protection cannot be reset."}
        WalletStorage.newKey(begun)
        LifecycleCheckpoint.reached("setup.begin")
        check(WalletStorage.root(context).mkdirs())
        WalletStorage.syncDirectory(context.noBackupFilesDir)
        StorageReserve.replenish(context) // Initial setup allocation, before the first PIN record.
        LifecycleCheckpoint.reached("setup.reserve")
    }
    fun finish(network:Int,height:Long)=synchronized(PinGate.lock) {
        check(state()==State.INCOMPLETE)
        SendIntentStore.initialize(context,network)
        val data=JSONObject().put("network",network).put("height",height).put("sendSchema",SendIntentStore.SCHEMA).toString().toByteArray()
        try {DurableRecord(context,"meta").write(data)}finally {data.fill(0)}
        // All native handles were closed before here. Flush wallet/cache/ring files and directory entries.
        val root=WalletStorage.root(context)
        root.walkBottomUp().forEach {p->
            if(p.isDirectory)WalletStorage.syncDirectory(p)
            else {val fd=Os.open(p.absolutePath,OsConstants.O_RDONLY,0);try {Os.fsync(fd)}finally {Os.close(fd)}}
        }
        LifecycleCheckpoint.reached("setup.files")
        WalletStorage.newKey(complete) // Permanent for this installation; never removed by app recovery.
        LifecycleCheckpoint.reached("setup.complete")
    }
    fun metadata():Pair<Int,Long> {
        check(state()==State.COMPLETE)
        val bytes=DurableRecord(context,"meta").read()
        return try {val o=JSONObject(String(bytes,Charsets.UTF_8));o.getInt("network") to o.getLong("height")}finally {bytes.fill(0)}
    }
    fun retryIncomplete() {
        if(state()!=State.INCOMPLETE)throw AuthProblem("A completed or unrecognized wallet cannot be reset here.")
        NativeWallet.stop();NativeWallet.close()
        synchronized(PinGate.lock) {
        if(state()!=State.INCOMPLETE)throw AuthProblem("A completed or unrecognized wallet cannot be reset here.")
        val root=WalletStorage.root(context)
        check(root.absoluteFile==root.canonicalFile && root.parentFile!!.canonicalFile==context.noBackupFilesDir.canonicalFile)
        if(root.exists()) {
            root.walkTopDown().forEach {check(!java.nio.file.Files.isSymbolicLink(it.toPath()) && it.canonicalPath.startsWith(root.canonicalPath))}
            check(root.deleteRecursively())
        }
        WalletStorage.syncDirectory(context.noBackupFilesDir)
        val store=WalletStorage.store()
        store.aliases().toList().filter {it.startsWith("opacra") && it!=begun && it!=complete}.forEach(store::deleteEntry)
        check(context.getSharedPreferences("app",0).edit().remove("backupConfirmed").remove("restoreHeight").commit())
        check(!store.containsAlias(complete))
        store.deleteEntry(begun) // Last operation: interrupted cleanup stays eligible for cleanup, never unlock.
        }
    }
}
