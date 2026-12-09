// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.os.StatFs
import android.system.Os
import java.io.File
import java.io.RandomAccessFile

/** Capacity only, never authentication state. All operations use PinGate.lock.
 * Only a verified durable PIN mutation may release it. Status reads do nothing.
 */
internal object StorageReserve {
    private const val bytes=8L*1024*1024
    fun replenish(context:Context)=synchronized(PinGate.lock) {
        // Optional maintenance: failure must not undo an already committed unlock.
        try {
            val root=WalletStorage.root(context);if(!root.isDirectory)return@synchronized
            if(StatFs(root.absolutePath).availableBytes<=32L*1024*1024)return@synchronized
            val file=File(root,"auth-reserve")
            check(!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile==root.canonicalFile)
            if(file.isFile && file.length()==bytes && Os.stat(file.absolutePath).st_blocks*512>=bytes)return@synchronized
            LifecycleCheckpoint.reached("reserve.beforeReplenish")
            RandomAccessFile(file,"rw").use {Os.posix_fallocate(it.fd,0,bytes);it.setLength(bytes);it.fd.sync()}
            WalletStorage.syncDirectory(root)
            LifecycleCheckpoint.reached("reserve.replenished")
        }catch(_:Exception){ /* Keep the committed authentication result; retry at a later safe point. */ }
    }
    fun releaseForWrite(context:Context)=synchronized(PinGate.lock) {
        val root=WalletStorage.root(context);val file=File(root,"auth-reserve")
        val available=StatFs(root.absolutePath).availableBytes
        if(available<16L*1024*1024) {
            check(!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile==root.canonicalFile)
            if(file.isFile && file.length()>0) {
                check(file.length()<=bytes)
                LifecycleCheckpoint.reached("reserve.beforeRelease")
                RandomAccessFile(file,"rw").use {it.setLength(0);it.fd.sync()}
                LifecycleCheckpoint.reached("reserve.released")
            }
            // A concurrent writer may already have consumed the released capacity.
            if(StatFs(root.absolutePath).availableBytes==0L)throw AuthStorageProblem()
        }
    }
}
