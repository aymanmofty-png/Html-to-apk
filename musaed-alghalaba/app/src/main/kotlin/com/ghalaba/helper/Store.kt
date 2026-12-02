package com.ghalaba.helper

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** تخزين البيانات مشفّرة داخل الهاتف فقط (مفتاح Android Keystore). */
class Store(context: Context) {
    private val dataFile = File(context.filesDir, "data.bin")
    private val logFile = File(context.filesDir, "log.bin")

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val existing = ks.getKey(ALIAS, null)
        if (existing is SecretKey) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(text: String): ByteArray {
        val plain = text.toByteArray(Charsets.UTF_8)
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = c.iv
            val body = c.doFinal(plain)
            byteArrayOf(1, iv.size.toByte()) + iv + body
        } catch (e: Exception) {
            byteArrayOf(0) + plain
        }
    }

    private fun decrypt(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return if (bytes[0] == 1.toByte()) {
            val n = bytes[1].toInt()
            val iv = bytes.copyOfRange(2, 2 + n)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(c.doFinal(bytes.copyOfRange(2 + n, bytes.size)), Charsets.UTF_8)
        } else {
            String(bytes.copyOfRange(1, bytes.size), Charsets.UTF_8)
        }
    }

    private fun read(f: File): String {
        if (!f.exists()) return ""
        return try {
            decrypt(f.readBytes())
        } catch (e: Exception) {
            try { f.copyTo(File(f.path + ".bad"), overwrite = true) } catch (_: Exception) {}
            ""
        }
    }

    private fun write(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeBytes(encrypt(text))
        if (!tmp.renameTo(f)) {
            f.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    @Synchronized fun readData(): String = read(dataFile)
    @Synchronized fun writeData(text: String) = write(dataFile, text)

    @Synchronized fun readLog(): String = read(logFile).ifBlank { "[]" }
    @Synchronized fun writeLog(text: String) = write(logFile, text)

    /** البيانات ككائن JSON مع ضمان وجود الأقسام الأساسية. */
    @Synchronized fun dataJson(): JSONObject {
        val o = try { JSONObject(readData()) } catch (e: Exception) { JSONObject() }
        if (!o.has("profiles")) o.put("profiles", JSONArray())
        if (!o.has("settings")) o.put("settings", JSONObject())
        if (!o.has("forms")) o.put("forms", JSONArray())
        if (!o.has("learned")) o.put("learned", JSONObject())
        return o
    }

    @Synchronized fun appendLog(entry: JSONObject) {
        val arr = try { JSONArray(readLog()) } catch (e: Exception) { JSONArray() }
        arr.put(entry)
        // نحتفظ بآخر 2000 سجل فقط
        val out = JSONArray()
        val start = if (arr.length() > 2000) arr.length() - 2000 else 0
        for (i in start until arr.length()) out.put(arr.get(i))
        writeLog(out.toString())
    }

    companion object {
        private const val ALIAS = "musaed_data_key"
    }
}
