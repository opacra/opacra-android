// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.hardware.fingerprint.FingerprintManager
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Opt-in fingerprint unlock with a per-use Keystore key: every encryption or decryption needs a fresh strong (Class 3)
 * biometric approval bound to that exact cipher operation, and new enrolments invalidate the key.
 *
 * The cipher is initialised before the prompt, but nothing is fed to it until after the approval: Keystore refuses any
 * update (including the authenticated data) on a per-use operation before its approval arrives, and then aborts the
 * operation (seen on Android 15, 6 Dec 2026; this caused the earlier "fingerprint cannot be enabled" failure).
 *
 * Records written by the 6 Dec test builds (alias v1, possibly a 10-second "timed" key) are never used: they are
 * retired and the user enables fingerprint again with the wallet PIN. The wallet PIN always works.
 */
@Suppress("DEPRECATION")
internal class FingerprintUnlock(private val activity:Activity) {
    private val alias="opacra.biometric.v2"
    private val retiredAliases=listOf("opacra.biometric.v1")
    private val aad="Opacra Wallet biometric v2".toByteArray()
    private val file=AtomicFile(File(WalletStorage.root(activity),"biometric"))
    private var cancellation:CancellationSignal?=null
    private class Request(val ticket:Long,var password:CharArray?,var success:((String)->Unit)?,var failure:((String)->Unit)?) {
        fun clear(){password?.fill('\u0000');password=null;success=null;failure=null}
    }
    private var request:Request?=null
    /** The setup request that created the current key and has not sealed it yet. Only that request may remove an
     *  unfinished key, so a late callback from a cancelled setup cannot delete a newer setup's key (review, 6 Dec). */
    private var setupOwner:Request?=null
    private fun abandonSetup(r:Request) {
        if(setupOwner!==r)return
        setupOwner=null
        if(!file.baseFile.exists())quietly {ks().deleteEntry(alias)}
    }
    private fun active(r:Request)=request===r && WalletSession.current(r.ticket)
    private fun ks()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
    /** Failure type chain plus the Keystore error number, e.g. "IllegalBlockSizeException/KeyStoreException 2". */
    private fun code(e:Throwable)=generateSequence(e){it.cause}.take(4).joinToString("/") {t->
        t.javaClass.simpleName+(if(Build.VERSION.SDK_INT>=33 && t is android.security.KeyStoreException)" "+t.numericErrorCode else "")}
    /** Logs only the failure type and code location, never a message, key material or the password. */
    private fun note(where:String,e:Throwable)=Log.w("OpacraWallet","fingerprint $where: ${code(e)} at ${e.stackTrace.take(3).joinToString {it.className.substringAfterLast('.')+":"+it.lineNumber}}")
    /** Only Keystore's own invalidation (new enrolment, all fingerprints removed) is treated as permanent. */
    private fun invalidated(e:Throwable)=generateSequence(e){it.cause}.any {it is KeyPermanentlyInvalidatedException}
    private fun quietly(action:()->Unit)=try {action()} catch(e:Exception){note("cleanup",e)}
    private fun wipe(){quietly {file.delete()};quietly {ks().deleteEntry(alias)}}
    /** Retires records from earlier builds. Returns true if something was retired. */
    private fun retireLegacy():Boolean {
        var retired=false
        for(old in retiredAliases) quietly {val k=ks();if(k.containsAlias(old)){k.deleteEntry(old);retired=true}}
        if(file.baseFile.exists()) {
            // Only a record that reads correctly and carries an older version is retired. An unreadable read is
            // inconclusive (for example a passing storage error) and must not destroy a working enrolment.
            val version=try {JSONObject(String(file.readFully())).optInt("v",0)} catch(e:Exception){note("read",e);null}
            if(version!=null && version!=2){wipe();retired=true}
        }
        return retired
    }
    fun available()=Build.VERSION.SDK_INT>=28 && activity.getSystemService(FingerprintManager::class.java)?.let {it.isHardwareDetected && it.hasEnrolledFingerprints()}==true
    /** True only for a current record whose key exists. A key left behind by an unfinished setup is removed. A record
     *  whose key Android removed (some phones delete invalidated keys when a fingerprint is added) is removed too. */
    fun enabled():Boolean {
        if(retireLegacy())return false
        val hasFile=file.baseFile.exists()
        val hasKey=try {ks().containsAlias(alias)} catch(e:Exception){note("enabled",e);return false}
        if(hasKey && !hasFile && setupOwner==null)quietly {ks().deleteEntry(alias)}
        if(hasFile && !hasKey && setupOwner==null){quietly {file.delete()};keyRemoved=true}
        return hasFile && hasKey
    }
    private var keyRemoved=false
    /** Explains once why fingerprint unlock disappeared (retired by an update, or removed by Android). */
    fun retiredNotice():String? {
        if(retireLegacy())return "Fingerprint unlock was reset by this update. Use your PIN, then enable it again in Settings."
        enabled()
        if(keyRemoved){keyRemoved=false;return "Fingerprint protection changed. Use your PIN and enable it again deliberately."}
        return null
    }
    fun cancel() {
        val r=request
        if(r!=null)abandonSetup(r)
        r?.clear();request=null;val old=cancellation;cancellation=null;old?.cancel()
    }
    /** Removes the record and the key; true only when both are verifiably gone. */
    fun disable():Boolean {
        cancel();setupOwner=null;wipe()
        return try {!file.baseFile.exists() && !ks().containsAlias(alias)} catch(e:Exception){note("disable",e);false}
    }
    private fun generate() {
        wipe()
        val builder=KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true)
        if(Build.VERSION.SDK_INT>=30)builder.setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG)
        else builder.setUserAuthenticationValidityDurationSeconds(-1)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {init(builder.build())}.generateKey()
    }
    private fun key()=ks().getKey(alias,null) as? SecretKey ?: throw AuthProblem("Fingerprint unlock is unavailable. Use your PIN.")
    fun authenticate(enrollPassword:String?=null,success:(String)->Unit,failure:(String)->Unit) {
        if(!available()){failure("Set up a fingerprint and screen lock in Android Settings first. This option needs Android 9 or later.");return}
        cancel()
        val enrolling=enrollPassword!=null
        val r=Request(WalletSession.ticket(),enrollPassword?.toCharArray(),success,failure)
        request=r
        try {
            check(active(r));PinGate(activity).requireReady()
            if(!enrolling && !enabled())throw AuthProblem("Fingerprint unlock is not enabled. Use your PIN.")
            val sealed=if(enrolling)null else Base64.decode(JSONObject(String(file.readFully())).getString("sealed"),Base64.NO_WRAP)
            if(sealed!=null && sealed.size<12+16)throw AuthProblem("Fingerprint record is damaged. Use your PIN and enable it again.")
            if(enrolling){generate();setupOwner=r}
            // Initialise only. The authenticated data and the payload go in after the approval (see the class note).
            val c=Cipher.getInstance("AES/GCM/NoPadding")
            if(sealed==null)c.init(Cipher.ENCRYPT_MODE,key())
            else c.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,sealed.copyOfRange(0,12)))
            val builder=BiometricPrompt.Builder(activity).setTitle(if(enrolling)"Enable fingerprint unlock" else "Unlock Opacra Wallet")
                .setSubtitle("Use your registered fingerprint. Your PIN is always available.")
                .setNegativeButton("Use PIN",activity.mainExecutor){_,_->if(active(r))r.failure?.invoke("Fingerprint cancelled. Use your PIN.");if(request===r)cancel()}
            if(Build.VERSION.SDK_INT>=30)builder.setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG)
            cancellation=CancellationSignal()
            builder.build().authenticate(BiometricPrompt.CryptoObject(c),cancellation!!,activity.mainExecutor,object:BiometricPrompt.AuthenticationCallback(){
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){
                    if(!active(r)){abandonSetup(r);r.clear();sealed?.fill(0);return}
                    try {
                        // The approval is bound to the operation this request prepared; accept only that cipher.
                        val authenticated=result.cryptoObject?.cipher ?: throw AuthProblem("Fingerprint cipher unavailable. Use your PIN.")
                        if(authenticated!==c)throw AuthProblem("Fingerprint approval did not match this request. Use your PIN.")
                        authenticated.updateAAD(aad)
                        if(sealed==null) {
                            val password=r.password ?: throw AuthProblem("Fingerprint cancelled.")
                            val plain=String(password).toByteArray()
                            val encrypted=try {authenticated.iv+authenticated.doFinal(plain)}finally {plain.fill(0)}
                            val data=JSONObject().put("v",2).put("sealed",Base64.encodeToString(encrypted,Base64.NO_WRAP)).toString().toByteArray()
                            val stream=file.startWrite()
                            try {stream.write(data);file.finishWrite(stream)}catch(e:Exception){file.failWrite(stream);throw e}finally {data.fill(0);encrypted.fill(0)}
                            if(setupOwner===r)setupOwner=null
                            if(active(r))r.success?.invoke("")
                        } else {
                            val plain=authenticated.doFinal(sealed,12,sealed.size-12)
                            try {if(active(r)){PinGate(activity).authenticated();if(active(r))r.success?.invoke(String(plain,Charsets.UTF_8))}}finally {plain.fill(0);sealed.fill(0)}
                        }
                    }catch(e:AuthStorageProblem){if(enrolling)abandonSetup(r);if(active(r))r.failure?.invoke(e.message!!)}
                    catch(e:Exception){note("after approval",e)
                        // Permanent only when Keystore says the key was invalidated; anything else can be retried.
                        val dead=invalidated(e)
                        if(dead)wipe() else if(enrolling)abandonSetup(r)
                        if(active(r))r.failure?.invoke(
                            if(dead)"Fingerprint protection changed. Use your PIN and enable it again deliberately."
                            else if(e is AuthProblem)e.message ?: "Use your PIN."
                            else "Fingerprint unlock did not complete (${code(e)}). Try again or use your PIN.")}
                    finally {r.clear();if(request===r){request=null;cancellation=null}}
                }
                override fun onAuthenticationError(code:Int,text:CharSequence){
                    sealed?.fill(0)
                    abandonSetup(r)
                    if(active(r))r.failure?.invoke("Fingerprint unavailable or cancelled. Use your PIN.")
                    r.clear();if(request===r){request=null;cancellation=null}
                }
                override fun onAuthenticationFailed(){ /* Framework enforces biometric retry limits. */ }
            })
        }catch(e:AuthProblem){if(enrolling)abandonSetup(r);if(active(r))r.failure?.invoke(e.message ?: "Use your PIN.");if(request===r)cancel()}
        catch(e:Exception){note("before prompt",e);val dead=invalidated(e);if(dead)wipe() else if(enrolling)abandonSetup(r)
            if(active(r))r.failure?.invoke(
                if(dead)"Fingerprint protection changed. Use your PIN and enable it again deliberately."
                else "Fingerprint unlock is unavailable right now (${code(e)}). Use your PIN.")
            if(request===r)cancel()}
    }
}
