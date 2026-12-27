package com.musedeck.app

import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * VPN gratis bawaan: config Cloudflare WARP dibuat otomatis di HP,
 * meniru wgcf. Keypair X25519 dibuat lokal, public key didaftarkan
 * ke API WARP, hasilnya config WireGuard biasa yang masuk jalur
 * profil terenkripsi yang sama seperti impor .conf manual.
 *
 * Private key tidak pernah keluar HP dan tidak pernah di-log.
 * Server WARP anycast terdekat; negara exit tidak bisa dipilih.
 */
object WarpFree {
    private const val REG_URL = "https://api.cloudflareclient.com/v0a2158/reg"

    /** Panggil dari thread latar. Throw Exception berpesan plain bila gagal. */
    fun createConfText(): String {
        val (privateKey, publicKey) = generateKeypair()
        val body = JSONObject()
            .put("key", publicKey)
            .put("install_id", "")
            .put("fcm_token", "")
            .put("tos", Instant.now().toString())
            .put("model", "Android")
            .put("serial_number", UUID.randomUUID().toString())
            .put("locale", "en_US")
            .put("type", "Android")
            .put("warp_enabled", true)
        val conn = URL(REG_URL).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
        conn.setRequestProperty("CF-Client-Version", "a-6.10-2158")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        }
        if (code !in 200..299) {
            throw Exception("Pendaftaran WARP gagal (HTTP $code). Coba lagi nanti.")
        }
        val config = JSONObject(text).optJSONObject("config")
            ?: throw Exception("Balasan WARP tidak terbaca. Coba lagi nanti.")
        val peer = config.optJSONArray("peers")?.optJSONObject(0)
            ?: throw Exception("Balasan WARP tidak terbaca. Coba lagi nanti.")
        val peerPublicKey = peer.optString("public_key")
        val endpointHost = peer.optJSONObject("endpoint")?.optString("host") ?: ""
        val v4 = config.optJSONObject("interface")
            ?.optJSONObject("addresses")?.optString("v4") ?: ""
        if (!WgConfParser.isValidKey(peerPublicKey) ||
            endpointHost.isBlank() || v4.isBlank()
        ) {
            throw Exception("Balasan WARP tidak lengkap. Coba lagi nanti.")
        }
        // IPv4 saja, Address/AllowedIPs satu baris: parser menolak
        // kunci dobel dan config WARP asli menulisnya dua kali.
        return buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $v4/32")
            appendLine("DNS = 1.1.1.1, 1.0.0.1")
            appendLine("MTU = 1280")
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $peerPublicKey")
            appendLine("AllowedIPs = 0.0.0.0/0")
            appendLine("Endpoint = $endpointHost")
            appendLine("PersistentKeepalive = 25")
        }
    }

    private fun generateKeypair(): Pair<String, String> {
        val priv = ByteArray(32)
        SecureRandom().nextBytes(priv)
        // Clamp RFC 7748.
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = (priv[31].toInt() and 127).toByte()
        priv[31] = (priv[31].toInt() or 64).toByte()
        val pub = x25519(priv, ByteArray(32).also { it[0] = 9 })
        val enc = Base64.getEncoder()
        return enc.encodeToString(priv) to enc.encodeToString(pub)
    }

    /** X25519 murni (RFC 7748), tanpa dependensi provider Android. */
    private fun x25519(scalar: ByteArray, uBytes: ByteArray): ByteArray {
        val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        fun decodeLE(bytes: ByteArray): BigInteger {
            val reversed = bytes.reversedArray()
            return BigInteger(1, reversed)
        }
        val k = decodeLE(scalar)
        var x1 = decodeLE(uBytes).and(
            BigInteger.ONE.shiftLeft(255).subtract(BigInteger.ONE)
        )
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        val a24 = BigInteger.valueOf(121666)
        fun mod(v: BigInteger): BigInteger = v.mod(p)
        for (t in 254 downTo 0) {
            val bit = if (k.testBit(t)) 1 else 0
            swap = swap xor bit
            if (swap == 1) {
                var tmp = x2; x2 = x3; x3 = tmp
                tmp = z2; z2 = z3; z3 = tmp
            }
            swap = bit
            val a = mod(x2.add(z2))
            val aa = mod(a.multiply(a))
            val b = mod(x2.subtract(z2))
            val bb = mod(b.multiply(b))
            val e = mod(aa.subtract(bb))
            val c = mod(x3.add(z3))
            val d = mod(x3.subtract(z3))
            val da = mod(d.multiply(a))
            val cb = mod(c.multiply(b))
            x3 = mod(mod(da.add(cb)).pow(2))
            z3 = mod(x1.multiply(mod(mod(da.subtract(cb)).pow(2))))
            x2 = mod(aa.multiply(bb))
            z2 = mod(e.multiply(mod(bb.add(mod(a24.multiply(e))))))
        }
        if (swap == 1) {
            var tmp = x2; x2 = x3; x3 = tmp
            tmp = z2; z2 = z3; z3 = tmp
        }
        val result = mod(x2.multiply(z2.modPow(p.subtract(BigInteger.valueOf(2)), p)))
        val bytes = result.toByteArray()
        val out = ByteArray(32)
        // BigInteger big-endian -> little-endian 32 byte.
        val src = if (bytes.size > 32) bytes.copyOfRange(bytes.size - 32, bytes.size) else bytes
        for (i in src.indices) {
            out[i] = src[src.size - 1 - i]
        }
        return out
    }
}
