// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object WalletStorage {
    fun root(context:Context)=File(context.noBackupFilesDir.canonicalFile,"wallet-data")
    fun syncDirectory(directory:File) {
        check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath()))
        val fd=Os.open(directory.canonicalPath,OsConstants.O_RDONLY,0)
        try {Os.fsync(fd)}finally {Os.close(fd)}
    }
    fun store()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
    fun newKey(alias:String):SecretKey=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
}

/** Immutable encrypted generations, with a Keystore commit marker binding the exact file.
 * Prepare key/file and fsync before the marker. Only committed generations are readable.
 * A killed update leaves the previous generation usable. A missing committed file fails closed.
 */
internal class DurableRecord(context:Context,private val name:String) {
    private val directory=File(WalletStorage.root(context),"$name-record")
    private val prefix="opacra.record.v1.$name."
    private val keyPrefix=prefix+"key."
    private val commitPrefix=prefix+"commit."
    private data class Head(val generation:Long,val token:String,val hash:String,val alias:String)
    private fun damaged():Nothing=throw AuthProblem("Wallet protection state is unavailable or changed. Restore from your paper backup; it cannot be reset here.")
    private fun head():Head? {
        val heads=WalletStorage.store().aliases().toList().filter {it.startsWith(commitPrefix)}.map {alias->
            val pieces=alias.removePrefix(commitPrefix).split('.')
            if(pieces.size!=3 || !pieces[1].matches(Regex("[0-9a-f-]{36}")) || !pieces[2].matches(Regex("[0-9a-f]{64}")))damaged()
            val n=pieces[0].toLongOrNull() ?: damaged();if(n<=0)damaged()
            Head(n,pieces[0]+"."+pieces[1],pieces[2],alias)
        }
        if(heads.groupBy {it.generation}.any {it.value.size!=1})damaged()
        return heads.maxByOrNull {it.generation}
    }
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it.toInt() and 255)}
    fun exists()=synchronized(PinGate.lock){head()!=null}
    internal fun currentFile():File=synchronized(PinGate.lock){File(directory,(head() ?: damaged()).token+".bin")}
    fun read():ByteArray=synchronized(PinGate.lock) {
        try {
            val h=head() ?: damaged();val f=File(directory,h.token+".bin")
            if(!f.isFile || f.length() !in 29..1_048_576 || f.canonicalFile.parentFile!=directory.canonicalFile)damaged()
            val sealed=f.readBytes()
            try {
                if(hash(sealed)!=h.hash)damaged()
                val key=WalletStorage.store().getKey(keyPrefix+h.token,null) as? SecretKey ?: damaged()
                val c=Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,sealed.copyOfRange(0,12)));c.updateAAD(h.token.toByteArray())
                c.doFinal(sealed,12,sealed.size-12)
            }finally {sealed.fill(0)}
        }catch(e:AuthProblem){throw e}catch(_:Exception){damaged()}
    }
    fun write(plain:ByteArray,beforeMutation:()->Unit={})=writeGeneration(plain,beforeMutation,false)
    /** Journal updates verify the selected complete generation before reclaiming its predecessor. */
    fun writeVerified(plain:ByteArray)=writeGeneration(plain,{},true)
    private fun writeGeneration(plain:ByteArray,beforeMutation:()->Unit,verifyBeforeReclaim:Boolean)=synchronized(PinGate.lock) {
        val previous=head()
        if(previous!=null)read().fill(0) // Never overwrite a missing/tampered committed state.
        beforeMutation()
        val generation=(previous?.generation ?: 0)+1;check(generation>0)
        val token="$generation.${UUID.randomUUID()}"
        check(directory.mkdirs() || directory.isDirectory)
        WalletStorage.syncDirectory(directory.parentFile!!)
        LifecycleCheckpoint.reached("$name.beforeKey")
        val key=WalletStorage.newKey(keyPrefix+token)
        LifecycleCheckpoint.reached("$name.key")
        val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key);c.updateAAD(token.toByteArray())
        val sealed=c.iv+c.doFinal(plain)
        val marker=commitPrefix+token+"."+hash(sealed)
        try {
            LifecycleCheckpoint.reached("$name.beforeData")
            val file=AtomicFile(File(directory,token+".bin"));val stream=file.startWrite()
            try {stream.write(sealed);LifecycleCheckpoint.reached("$name.beforeFileSync");stream.fd.sync();file.finishWrite(stream)}catch(e:Exception){file.failWrite(stream);throw e}
            LifecycleCheckpoint.reached("$name.beforeDirectorySync")
            WalletStorage.syncDirectory(directory)
            LifecycleCheckpoint.reached("$name.data")
            LifecycleCheckpoint.reached("$name.beforeCommit")
            WalletStorage.newKey(marker) // Commit point; no guess/PIN change is acknowledged earlier.
            LifecycleCheckpoint.reached("$name.commit")
            if(verifyBeforeReclaim) {
                LifecycleCheckpoint.reached("$name.beforeVerify")
                val selected=read()
                try {check(selected.contentEquals(plain)){"Payment safety record verification failed. Records were retained."}}
                finally {selected.fill(0)}
                LifecycleCheckpoint.reached("$name.verified")
            }
            LifecycleCheckpoint.reached("$name.beforeCleanup")
            val store=WalletStorage.store()
            store.aliases().toList().filter {it.startsWith(prefix) && it!=keyPrefix+token && it!=marker}.forEach(store::deleteEntry)
            directory.listFiles()?.filter {it.name!=token+".bin"}?.forEach {check(it.canonicalFile.parentFile==directory.canonicalFile);check(it.delete())}
            WalletStorage.syncDirectory(directory)
            LifecycleCheckpoint.reached("$name.cleanup")
        }finally {sealed.fill(0)}
    }
}
