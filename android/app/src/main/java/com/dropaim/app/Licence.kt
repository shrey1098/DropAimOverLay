package com.dropaim.app

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.os.Build
import android.util.Base64
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

object Licence {

    private const val PUBLIC_KEY_B64 ="MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAENT/jxQfXHDg4txb7DYPfkoVaavq9t1u7xWNWvz9vSdA9F2eZ8T9N8nyvuh3bYtHNzaTH8LUCRw1mGTJXyKu/eQ=="

    private const val LIC_FILE = "licence.dat"
    private const val PREFIX = "DROPAIM-V1:"

    enum class Fault {
        OK,
        NOT_CONFIGURED,
        EMPTY,
        MALFORMED,
        NOT_A_SIGNATURE,
        MISMATCH
    }

    const val CODE_CHARS = 96

    fun isConfigured(): Boolean =
        PUBLIC_KEY_B64.length > 40 && !PUBLIC_KEY_B64.startsWith("REPLACE")

    @SuppressLint("HardwareIds")
    fun deviceId(ctx: Context): String {
        val raw = (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "no-android-id") +
                  "|" + Build.MODEL + "|" + Build.DEVICE
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val hex = h.joinToString("") { "%02X".format(it) }
        return "DA-" + hex.substring(0, 4) + "-" + hex.substring(4, 8) + "-" + hex.substring(8, 12)
    }

    fun isActivated(ctx: Context): Boolean {
        val f = File(ctx.filesDir, LIC_FILE)
        if (!f.exists()) return false
        return try { check(ctx, f.readText().trim()) } catch (e: Exception) { false }
    }

    fun activate(ctx: Context, code: String): Fault {
        val fault = diagnose(ctx, code)
        if (fault != Fault.OK) return fault
        File(ctx.filesDir, LIC_FILE).writeText(code.trim())
        Metrics.log(ctx, "activated", mapOf("device_id" to deviceId(ctx)))
        return Fault.OK
    }

    private fun check(ctx: Context, code: String): Boolean = diagnose(ctx, code) == Fault.OK

    fun diagnose(ctx: Context, raw: String): Fault {
        if (!isConfigured()) return Fault.NOT_CONFIGURED
        val code = raw.trim()
        if (code.isEmpty()) return Fault.EMPTY

        val bytes = try {
            Base64.decode(code, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return Fault.MALFORMED
        }
        if (bytes.isEmpty()) return Fault.MALFORMED

        if (!looksLikeDerSignature(bytes)) return Fault.NOT_A_SIGNATURE

        return try {
            val spki = Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT)
            val pk = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pk)
            sig.update((PREFIX + deviceId(ctx)).toByteArray(Charsets.UTF_8))
            if (sig.verify(bytes)) Fault.OK else Fault.MISMATCH
        } catch (e: java.security.SignatureException) {
            Fault.NOT_A_SIGNATURE
        } catch (e: Exception) {

            Fault.MISMATCH
        }
    }

    private fun looksLikeDerSignature(b: ByteArray): Boolean =
        b.size in 8..80 &&
        b[0] == 0x30.toByte() &&
        (b[1].toInt() and 0xFF) == b.size - 2 &&
        b[2] == 0x02.toByte()

    fun shapeOf(raw: String): String {
        val code = raw.trim()
        val inner = code.any { it == ' ' || it == '\n' || it == '\r' || it == '\t' }
        return code.length.toString() + " characters" +
               (if (inner) ", contains spaces or line breaks" else "")
    }
}
