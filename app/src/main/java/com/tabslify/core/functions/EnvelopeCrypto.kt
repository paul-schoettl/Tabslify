package com.tabslify.core.functions

import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object EnvelopeCrypto {

    fun decrypt(secret: String, envelope: String, keyVersion: Int, keyInfo: String, aad: String): String {
        val prefix = "v$keyVersion."
        require(envelope.startsWith(prefix)) { "unbekannte Envelope-Version" }
        val raw = Base64.decode(envelope.substring(prefix.length), Base64.NO_WRAP)
        require(raw.size > 12 + 16) { "Envelope zu kurz" }
        val iv = raw.copyOfRange(0, 12)
        val body = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(hkdf(secret, keyInfo), "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    private fun hkdf(secret: String, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(secret.trim().toByteArray(Charsets.UTF_8))
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray(Charsets.UTF_8))
        mac.update(1)
        return mac.doFinal().copyOf(32)
    }
}
