package com.musedeck.app

import java.net.HttpURLConnection
import java.net.URL

/**
 * Probe IP publik dari dalam aplikasi. Karena tunnel hanya mencakup
 * package ini (IncludedApplications), probe ini melihat IP yang sama
 * dengan yang dilihat WebView akun — itulah buktinya sebelum status
 * boleh jadi "Terhubung".
 *
 * Layanan cek IP melihat IP yang sedang dipakai (asli saat VPN mati,
 * IP VPN saat nyala), tidak melihat akun Muse. Sama seperti desktop.
 */
object IpProbe {
    private val ENDPOINTS = listOf(
        "https://api.ipify.org",
        "https://api64.ipify.org",
        "https://icanhazip.com"
    )
    /** Literal IPv4/IPv6 yang benar-benar sah, bukan sekadar mirip. */
    fun isValidIpLiteral(value: String): Boolean {
        val v = value.trim()
        if (v.contains(':')) {
            val halves = v.split("::")
            if (halves.size > 2) return false
            fun count(part: String): Int? {
                if (part.isEmpty()) return 0
                var n = 0
                val groups = part.split(":")
                for ((i, g) in groups.withIndex()) {
                    when {
                        g.matches(Regex("^[0-9a-fA-F]{1,4}$")) -> n += 1
                        i == groups.lastIndex && isValidIpLiteral(g) -> n += 2
                        else -> return null
                    }
                }
                return n
            }
            return if (halves.size == 2) {
                val l = count(halves[0]) ?: return false
                val r = count(halves[1]) ?: return false
                l + r < 8
            } else {
                count(v) == 8
            }
        }
        val parts = v.split(".")
        return parts.size == 4 && parts.all { p ->
            p.matches(Regex("^\\d{1,3}$")) && p.toInt() <= 255 &&
                (p.length == 1 || !p.startsWith("0"))
        }
    }

    /**
     * Panggil dari thread latar. Null bila semua endpoint gagal.
     * [shouldContinue] dicek di antara endpoint: pemanggil yang
     * generasinya sudah basi (toggle VPN cepat) tidak perlu
     * menunggu tiga endpoint timeout berurutan.
     */
    fun fetchPublicIp(
        timeoutMs: Int = 8_000,
        shouldContinue: () -> Boolean = { true }
    ): String? {
        for (endpoint in ENDPOINTS) {
            if (!shouldContinue()) return null
            try {
                val conn = URL(endpoint).openConnection() as HttpURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "MuseDeck")
                conn.inputStream.bufferedReader().use { reader ->
                    // IP literal paling panjang 45 karakter; badan
                    // raksasa dari endpoint rusak/berbahaya tidak
                    // dimuat seluruhnya ke memori.
                    val buf = CharArray(128)
                    var count = 0
                    while (count < buf.size) {
                        val read = reader.read(buf, count, buf.size - count)
                        if (read < 0) break
                        count += read
                    }
                    val body = String(buf, 0, count).trim()
                    if (isValidIpLiteral(body)) return body
                }
            } catch (e: Exception) {
                // Coba endpoint cadangan berikutnya.
            }
        }
        return null
    }
}

/** Lokasi perkiraan IP publik: negara, kota, ISP. Null bila gagal. */
data class IpLocation(val country: String, val city: String, val isp: String) {
    fun label(): String =
        listOf(city, country, isp).filter { it.isNotBlank() }.joinToString(", ")
}

fun IpProbeFetchLocation(ip: String, timeoutMs: Int = 8_000): IpLocation? {
    if (!IpProbe.isValidIpLiteral(ip)) return null
    return try {
        val conn = URL(
            "https://ipapi.co/$ip/json/"
        ).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", "MuseDeck")
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        val json = org.json.JSONObject(text)
        if (json.optBoolean("error", false)) return null
        val loc = IpLocation(
            country = json.optString("country_name"),
            city = json.optString("city"),
            isp = json.optString("org")
        )
        if (loc.label().isBlank()) null else loc
    } catch (e: Exception) {
        // Lokasi hanya pelengkap tampilan; gagal tidak mengubah
        // status VPN yang sudah terbukti dari IP-nya.
        null
    }
}
