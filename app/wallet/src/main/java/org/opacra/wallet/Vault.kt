// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class Vault(context:Context) {
    private val record=DurableRecord(context,"vault")
    private val gate=PinGate(context)
    private val random=SecureRandom()
    private fun bytes(n:Int)=ByteArray(n).also(random::nextBytes)
    private fun encode(b:ByteArray)=Base64.encodeToString(b,Base64.NO_WRAP)
    private fun decode(s:String)=Base64.decode(s,Base64.NO_WRAP)
    // The PIN-derived key is mixed with a non-exportable Keystore HMAC key (StrongBox where present), so every
    // PIN guess needs this phone's secure hardware: copied wallet data can't be guessed against elsewhere.
    // The key works only while the phone is unlocked.
    private fun pinKey(pin:CharArray,salt:ByteArray):SecretKey {
        val spec=PBEKeySpec(pin,salt,250_000,256)
        return try {val stretched=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {val b=PinHardwareKey.mix(stretched,salt)
                try {SecretKeySpec(b,"AES")}finally {b.fill(0)}
            }finally {stretched.fill(0)}
        }finally {spec.clearPassword()}
    }
    fun create(pin:CharArray):String=synchronized(PinGate.lock) {
        if(!PinGate.valid(pin)){pin.fill('\u0000');throw AuthProblem("Use a PIN with at least 8 digits, up to 64 digits.")}
        if(record.exists())throw AuthProblem("A protected wallet already exists.")
        gate.initialize()
        PinHardwareKey.create()
        val b=bytes(32);val password=encode(b);b.fill(0)
        replace(pin,password);password
    }
    fun replace(pin:CharArray,password:String)=synchronized(PinGate.lock) {
        try {
            if(!PinGate.valid(pin))throw AuthProblem("Use a PIN with at least 8 digits, up to 64 digits.")
            val salt=bytes(32);val plain=password.toByteArray()
            try {
                val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,pinKey(pin,salt));c.updateAAD("Opacra Wallet vault v4".toByteArray())
                val sealed=c.iv+c.doFinal(plain)
                val data=JSONObject().put("v",4).put("salt",encode(salt)).put("sealed",encode(sealed)).toString().toByteArray()
                try {record.write(data)}finally {data.fill(0);sealed.fill(0)}
            }finally {plain.fill(0);salt.fill(0)}
        }finally {pin.fill('\u0000')}
    }
    fun unlock(pin:CharArray):String=synchronized(PinGate.lock) {
        try {
            gate.reserveAttempt()
            LifecycleCheckpoint.reached("auth.pinEvaluate")
            val bytes=record.read()
            val data=try {JSONObject(String(bytes,Charsets.UTF_8))}finally {bytes.fill(0)}
            if(data.optInt("v",3)!=4)throw AuthProblem("This wallet was protected by an older test build. Restore it from your recovery words.")
            val salt=decode(data.getString("salt"));val sealed=decode(data.getString("sealed"))
            try {
                require(sealed.size>28)
                val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,pinKey(pin,salt),GCMParameterSpec(128,sealed.copyOfRange(0,12)))
                c.updateAAD("Opacra Wallet vault v4".toByteArray())
                val plain=c.doFinal(sealed,12,sealed.size-12)
                try {LifecycleCheckpoint.reached("auth.pinVerified");gate.authenticated();String(plain,Charsets.UTF_8)}finally {plain.fill(0)}
            }finally {salt.fill(0);sealed.fill(0)}
        }catch(e:AuthProblem){throw e}catch(_:Exception){throw AuthProblem("Wrong PIN or unavailable wallet. Wait ${gate.remainingSeconds()} seconds before trying again.")}
        finally {pin.fill('\u0000')}
    }
}

internal object PinHardwareKey {
    private const val ALIAS="opacra-vault-pin-v4"
    private fun spec(strongBox:Boolean)=KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
        .setDigests(KeyProperties.DIGEST_SHA256).setKeySize(256)
        .setUnlockedDeviceRequired(true).setIsStrongBoxBacked(strongBox).build()
    fun create() {
        val store=WalletStorage.store()
        if(store.containsAlias(ALIAS))store.deleteEntry(ALIAS)
        val generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256,"AndroidKeyStore")
        try {generator.init(spec(true));generator.generateKey()}
        catch(_:StrongBoxUnavailableException) {generator.init(spec(false));generator.generateKey()}
    }
    fun mix(stretched:ByteArray,salt:ByteArray):ByteArray {
        val key=WalletStorage.store().getKey(ALIAS,null) as? SecretKey
            ?: throw AuthProblem("This phone's PIN protection key is missing. Restore the wallet from your recovery words.")
        val mac=Mac.getInstance("HmacSHA256");mac.init(key)
        mac.update("Opacra Wallet vault v4".toByteArray());mac.update(salt)
        return mac.doFinal(stretched)
    }
}
