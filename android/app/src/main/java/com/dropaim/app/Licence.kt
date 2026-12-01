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

/**
 * Offline activation.
 *
 * The app holds only the PUBLIC key, so it can CHECK an activation code but can
 * never CREATE one. Codes are produced solely by tools/dropaim-licence.js, which
 * lives on the owner's PC with the private key. No network is involved at any
 * point — the operator reads a Device ID off the screen, sends it by any means,
 * and types back the code.
 *
 * A code is a signature over "DROPAIM-V1:<DEVICE-ID>", so it is bound to that one
 * device: pasting it into a second GCS produces a different Device ID and fails.
 * Verification runs on EVERY launch, so copying the stored licence file to
 * another device does not work either.
 */
object Licence {

    // Replace with the output of `node dropaim-licence.js init`.
    // The build refuses to arm until this is a real key (see isConfigured()).
    private const val PUBLIC_KEY_B64 ="MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAENT/jxQfXHDg4txb7DYPfkoVaavq9t1u7xWNWvz9vSdA9F2eZ8T9N8nyvuh3bYtHNzaTH8LUCRw1mGTJXyKu/eQ=="

    private const val LIC_FILE = "licence.dat"
    private const val PREFIX = "DROPAIM-V1:"

    /**
     * Why a code was refused.
     *
     * This used to be a bare Boolean, and that cost days in the field: a code
     * mangled in transit and a code issued for the wrong Device ID look
     * identical to the operator — one message, "invalid" — but they need
     * completely different fixes. One is "ask for the code again"; the other is
     * "the Device ID you had signed is not this device's Device ID".
     */
    enum class Fault {
        OK,
        NOT_CONFIGURED,   // no public key compiled into this build
        EMPTY,
        MALFORMED,        // not decodable as base64 at all — mangled in transit
        NOT_A_SIGNATURE,  // decoded, but not a well-formed ECDSA signature
        MISMATCH          // a real signature, but not for this device / this key
    }

    /**
     * Length of a well-formed code. A P-256 ECDSA signature in DER is 70-72
     * bytes, which is 96 base64 characters. Worth checking because the common
     * transport failure — a '+' turning into a space in a URL or a chat client —
     * leaves the length intact while making the code undecodable, and the
     * operator has no way to see a space at the end of a 96-character string.
     */
    const val CODE_CHARS = 96

    fun isConfigured(): Boolean =
        PUBLIC_KEY_B64.length > 40 && !PUBLIC_KEY_B64.startsWith("REPLACE")

    /** Stable per-device fingerprint, shown to the operator. e.g. DA-7F3C-9B21-E45A */
    @SuppressLint("HardwareIds")
    fun deviceId(ctx: Context): String {
        val raw = (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "no-android-id") +
                  "|" + Build.MODEL + "|" + Build.DEVICE
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        val hex = h.joinToString("") { "%02X".format(it) }
        return "DA-" + hex.substring(0, 4) + "-" + hex.substring(4, 8) + "-" + hex.substring(8, 12)
    }

    /** True only if a stored code still validates against THIS device. */
    fun isActivated(ctx: Context): Boolean {
        val f = File(ctx.filesDir, LIC_FILE)
        if (!f.exists()) return false
        return try { check(ctx, f.readText().trim()) } catch (e: Exception) { false }
    }

    /** Validate a code and, if good, persist it. Fault.OK means activated. */
    fun activate(ctx: Context, code: String): Fault {
        val fault = diagnose(ctx, code)
        if (fault != Fault.OK) return fault
        File(ctx.filesDir, LIC_FILE).writeText(code.trim())
        Metrics.log(ctx, "activated", mapOf("device_id" to deviceId(ctx)))
        return Fault.OK
    }

    /** Convenience for the launch-time gate, which only cares yes/no. */
    private fun check(ctx: Context, code: String): Boolean = diagnose(ctx, code) == Fault.OK

    /**
     * The actual signature check — verified interoperable with the Node issuer.
     *
     * The exception type carries the diagnosis, so the three cases are kept
     * apart rather than flattened:
     *   Base64.decode throws   -> the characters are not base64: transport damage
     *   verify() throws        -> the bytes are not a DER signature: also damage
     *   verify() returns false -> a genuine signature, for something else
     */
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
        // Checked here rather than left to verify(). The JCA spec says verify()
        // throws on an improperly encoded signature, but providers differ and
        // some just return false — which would report transport damage as
        // "wrong device" and send the operator looking in the wrong place. A
        // structural check makes the verdict the same on every device.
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
            // A broken compiled-in key would land here. Reported as a mismatch
            // rather than crashing the lock screen.
            Fault.MISMATCH
        }
    }

    /**
     * Is this plausibly an ECDSA signature in DER, rather than arbitrary bytes
     * that happened to survive base64?
     *
     *   30 LL 02 <len r> <r...> 02 <len s> <s...>
     *
     * P-256 gives 70-72 bytes in practice, always under 128, so the length is
     * always short-form and must equal the remaining byte count.
     */
    private fun looksLikeDerSignature(b: ByteArray): Boolean =
        b.size in 8..80 &&
        b[0] == 0x30.toByte() &&
        (b[1].toInt() and 0xFF) == b.size - 2 &&
        b[2] == 0x02.toByte()

    /**
     * What is visibly wrong with the typed code, for the error message. Spaces
     * and line breaks are the ones the operator cannot see and cannot guess at.
     */
    fun shapeOf(raw: String): String {
        val code = raw.trim()
        val inner = code.any { it == ' ' || it == '\n' || it == '\r' || it == '\t' }
        return code.length.toString() + " characters" +
               (if (inner) ", contains spaces or line breaks" else "")
    }
}
