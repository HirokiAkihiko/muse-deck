package com.musedeck.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Pembaca prefs tahan tipe salah. Getter bawaan
 * SharedPreferences melempar ClassCastException bila tipe
 * tersimpan beda dari yang diminta — dan backup dari PC bisa
 * menyimpan angka kecil sebagai Int padahal pembacanya
 * getLong (episode_updated_at), yang membuat aplikasi force
 * close setiap dibuka sesudah import. Pembaca ini memeriksa
 * tipe tersimpan dan memaksa seperlunya, jadi data yang sudah
 * terlanjur terimpor pun sembuh tanpa hapus data aplikasi.
 */
internal fun SharedPreferences.safeString(
    key: String,
    defValue: String?
): String? = when (val value = all[key]) {
    null -> defValue
    is String -> value
    is Number, is Boolean -> value.toString()
    is Set<*> -> value.joinToString("\n") { it.toString() }
    else -> defValue
}

internal fun SharedPreferences.safeBoolean(
    key: String,
    defValue: Boolean
): Boolean = when (val value = all[key]) {
    null -> defValue
    is Boolean -> value
    is String -> when (value.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> defValue
    }
    is Number -> value.toDouble() != 0.0
    else -> defValue
}

internal fun SharedPreferences.safeLong(
    key: String,
    defValue: Long
): Long = when (val value = all[key]) {
    null -> defValue
    is Number -> value.toLong()
    is String -> value.trim().toLongOrNull() ?: defValue
    else -> defValue
}

/**
 * Akun Muse di aplikasi ini. [email] hanya untuk autofill field email
 * login muse.ai (boleh kosong, bisa dimatikan/dihapus pengguna).
 * Password tidak pernah disimpan di mana pun.
 */
data class Account(
    val id: String,
    var name: String,
    var email: String = "",
    var emailAutofill: Boolean = true,
    var lastActiveMs: Long = 0L,
    var sessionStatus: SessionStatus = SessionStatus.NOT_OPENED,
    /** WebView dimatikan hemat RAM; sesi profil tetap tersimpan. */
    var sleeping: Boolean = false,
    /** Pin: selalu di atas daftar hub akun. */
    var pinned: Boolean = false,
    /**
     * Auto-approve kartu persetujuan muse.ai. Mati secara
     * bawaan; data lama tanpa field ini = mati, daftar percaya
     * kosong (lihat AutoApprove.kt).
     */
    var autoApprove: AutoApproveConfig = AutoApproveConfig(),
    /** Folder pengelompok akun; null = tanpa folder. Hapus
     *  folder mengosongkan ini, akunnya tidak ikut terhapus. */
    var folderId: String? = null
)

/** Profil VPN: metadata aman untuk UI. Isi .conf tidak ada di sini. */
data class VpnProfile(val id: String, var name: String, val endpoint: String)

/**
 * Penyimpanan lokal Muse Deck Android.
 *
 * - Daftar akun/profil + keadaan terakhir: SharedPreferences (tanpa rahasia).
 * - Isi `.conf`: file terenkripsi AES-GCM di filesDir/profiles/, kunci di
 *   Android Keystore (tidak bisa diekspor dari perangkat).
 * - PrivateKey tidak pernah masuk SharedPreferences, log, atau UI.
 */
class Store(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("musedeck", Context.MODE_PRIVATE)
    private val profilesDir = File(appContext.filesDir, "profiles").apply { mkdirs() }
    private val cookiesDir = File(appContext.filesDir, "cookies").apply { mkdirs() }

    // ---------- akun ----------
    fun loadAccounts(): MutableList<Account> {
        val raw = prefs.safeString(KEY_ACCOUNTS, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            // Satu entri rusak dilewati, bukan membuang semua akun:
            // daftar kosong akan ditimpa akun bawaan dan akun lain
            // hilang permanen.
            val result = mutableListOf<Account>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank() || result.any { it.id == id }) continue
                result.add(
                    Account(
                        id,
                        sanitizeName(o.optString("name"), "Akun"),
                        // Email rusak/tidak dikenal dibuang, bukan ditebak.
                        normalizeEmail(o.optString("email", "")) ?: "",
                        o.optBoolean("emailAutofill", true),
                        o.optLong("lastActiveMs", 0L),
                        SessionStatus.entries.firstOrNull {
                            it.name == o.optString("sessionStatus", "")
                        } ?: SessionStatus.NOT_OPENED,
                        o.optBoolean("sleeping", false),
                        // Data lama tanpa field pin = belum di-pin.
                        o.optBoolean("pinned", false),
                        // Auto-approve: entri rusak dibersihkan,
                        // bukan ditebak. Tanpa field = mati.
                        AutoApproveConfig(
                            enabled = o.optBoolean(
                                "autoApproveEnabled", false
                            ),
                            warned = o.optBoolean(
                                "autoApproveWarned", false
                            ),
                            smart = o.optBoolean(
                                "autoApproveSmart", false
                            ),
                            trustedSites = jsonStringList(
                                o.optJSONArray("trustedSites")
                            ),
                            trustedCategories = jsonStringList(
                                o.optJSONArray("trustedCategories")
                            ),
                            trustedChats = jsonStringList(
                                o.optJSONArray("trustedChats")
                            )
                        ).sanitized(),
                        o.optString("folderId", "").ifBlank { null }
                    )
                )
            }
            result
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveAccounts(accounts: List<Account>) {
        val arr = JSONArray()
        for (a in accounts) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("name", a.name)
                    .put("email", a.email)
                    .put("emailAutofill", a.emailAutofill)
                    .put("lastActiveMs", a.lastActiveMs)
                    .put("sessionStatus", a.sessionStatus.name)
                    .put("sleeping", a.sleeping)
                    .put("pinned", a.pinned)
                    .put("autoApproveEnabled", a.autoApprove.enabled)
                    .put("autoApproveWarned", a.autoApprove.warned)
                    .put("autoApproveSmart", a.autoApprove.smart)
                    .put(
                        "trustedSites",
                        JSONArray(a.autoApprove.trustedSites)
                    )
                    .put(
                        "trustedCategories",
                        JSONArray(a.autoApprove.trustedCategories)
                    )
                    .put(
                        "trustedChats",
                        JSONArray(a.autoApprove.trustedChats)
                    )
                    .put("folderId", a.folderId ?: "")
            )
        }
        prefs.edit().putString(KEY_ACCOUNTS, arr.toString()).commit()
    }

    var activeAccountId: String?
        get() = prefs.safeString(KEY_ACTIVE_ACCOUNT, null)
        set(value) { prefs.edit().putString(KEY_ACTIVE_ACCOUNT, value).commit() }

    // ---------- cookie sesi impor (terenkripsi per akun) ----------
    // Nilai cookie tidak pernah ke SharedPreferences/log/UI. File
    // terenkripsi AES-GCM kunci Keystore, sama seperti .conf.

    private fun cookieFile(accountId: String): File {
        val safe = accountId.replace(Regex("[^A-Za-z0-9-]"), "")
        return File(cookiesDir, "$safe.enc")
    }

    /**
     * Tulis file rahasia secara atomik: tulis ke file sementara lalu
     * rename. Aplikasi yang mati di tengah writeText lama bisa
     * meninggalkan blob terpotong yang gagal dekripsi selamanya.
     */
    private fun writeSecretFile(file: File, blob: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(blob)
        tmp.setReadable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(false, false)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) {
            // Rename lintas filesystem tidak terjadi di filesDir yang
            // sama; fallback tulis langsung daripada gagal total.
            file.writeText(blob)
            tmp.delete()
        }
    }

    fun saveAccountCookies(accountId: String, cookies: List<ImportedCookie>) {
        val blob = Crypto.encrypt(keystoreKey(), serializeCookies(cookies))
        writeSecretFile(cookieFile(accountId), blob)
    }

    /** Cookie tersimpan akun ini; kosong bila tidak ada/rusak. */
    fun loadAccountCookies(accountId: String): List<ImportedCookie> {
        val file = cookieFile(accountId)
        if (!file.exists()) return emptyList()
        return try {
            deserializeCookies(Crypto.decrypt(keystoreKey(), file.readText()))
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun hasAccountCookies(accountId: String): Boolean =
        cookieFile(accountId).exists()

    // ---------- rahasia kecil terenkripsi (token roomchat) ----------
    // Blob AES-GCM kunci Keystore yang sama dengan .conf/cookie,
    // untuk nilai yang harus hidup di SharedPreferences (daftar
    // room + pending simpan file SAF): token tidak pernah lagi
    // plaintext di prefs. Dekripsi melempar bila blob/kunci rusak;
    // pemanggil memutuskan, tidak ada fallback plaintext.

    fun encryptSecret(plaintext: String): String =
        Crypto.encrypt(keystoreKey(), plaintext)

    fun decryptSecret(blob: String): String =
        Crypto.decrypt(keystoreKey(), blob)

    fun deleteAccountCookies(accountId: String) {
        cookieFile(accountId).delete()
    }

    // ---------- profil VPN ----------
    fun loadProfiles(): MutableList<VpnProfile> {
        val raw = prefs.safeString(KEY_PROFILES, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<VpnProfile>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank() || result.any { it.id == id }) continue
                result.add(
                    VpnProfile(
                        id,
                        sanitizeName(o.optString("name"), "Profil VPN"),
                        o.optString("endpoint", "")
                    )
                )
            }
            result
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    private fun saveProfiles(profiles: List<VpnProfile>) {
        val arr = JSONArray()
        for (p in profiles) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("endpoint", p.endpoint)
            )
        }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).commit()
    }

    /**
     * Simpan profil baru dari teks .conf yang SUDAH lolos parser.
     * Teks dienkripsi sebelum menyentuh disk.
     */
    fun addProfile(name: String, confText: String, endpointSummary: String): VpnProfile {
        val profile = VpnProfile(
            id = UUID.randomUUID().toString(),
            name = sanitizeName(name, "Profil VPN"),
            endpoint = endpointSummary
        )
        val blob = Crypto.encrypt(keystoreKey(), confText)
        writeSecretFile(profileFile(profile.id), blob)
        val profiles = loadProfiles()
        profiles.add(profile)
        saveProfiles(profiles)
        return profile
    }

    fun renameProfile(id: String, newName: String) {
        val profiles = loadProfiles()
        profiles.firstOrNull { it.id == id }?.name = sanitizeName(newName, "Profil VPN")
        saveProfiles(profiles)
    }

    fun deleteProfile(id: String) {
        // Daftar dulu, file belakangan: mati di tengah jalan
        // meninggalkan file yatim (tidak berbahaya), bukan profil
        // terdaftar yang config-nya hilang.
        saveProfiles(loadProfiles().filter { it.id != id })
        if (selectedProfileId == id) selectedProfileId = null
        profileFile(id).delete()
    }

    /** Baca + dekripsi .conf. Hanya untuk membangun tunnel; jangan tampilkan. */
    fun readConfText(id: String): String {
        val file = profileFile(id)
        if (!file.exists()) {
            throw WgConfException("File config profil ini hilang. Import ulang file .conf.")
        }
        return Crypto.decrypt(keystoreKey(), file.readText())
    }

    var selectedProfileId: String?
        get() = prefs.safeString(KEY_SELECTED_PROFILE, null)
        set(value) { prefs.edit().putString(KEY_SELECTED_PROFILE, value).commit() }

    // ---------- privacy isolation ----------
    var isolation: IsolationSettings
        get() = IsolationSettings(
            tzMode = parseMode(prefs.safeString(KEY_TZ_MODE, null)),
            tzCustom = prefs.safeString(KEY_TZ_CUSTOM, null) ?: "Asia/Singapore",
            langMode = parseMode(prefs.safeString(KEY_LANG_MODE, null)),
            langCustom = prefs.safeString(KEY_LANG_CUSTOM, null) ?: "en-SG"
        )
        set(value) {
            prefs.edit()
            .putString(KEY_TZ_MODE, value.tzMode.name)
            .putString(KEY_TZ_CUSTOM, value.tzCustom)
            .putString(KEY_LANG_MODE, value.langMode.name)
            .putString(KEY_LANG_CUSTOM, value.langCustom)
            .commit()
        }

    private fun parseMode(raw: String?): IsolationMode =
        IsolationMode.entries.firstOrNull { it.name == raw } ?: IsolationMode.AUTO

    // ---------- izin mikrofon/kamera (per akun + host + jenis) ----------
    fun mediaDecision(
        accountId: String,
        host: String,
        kind: MediaKind
    ): StoredMediaDecision? =
        parseMediaPermissionEntry(
            mediaPermissionKey(accountId, host, kind),
            prefs.safeString(mediaPermissionKey(accountId, host, kind), null)
        )?.decision

    fun saveMediaDecision(
        accountId: String,
        host: String,
        kind: MediaKind,
        decision: StoredMediaDecision
    ) {
        prefs.edit()
            .putString(mediaPermissionKey(accountId, host, kind), decision.name)
            .apply()
    }

    /** Cabut keputusan tersimpan: request berikutnya ditanya lagi. */
    fun clearMediaDecision(accountId: String, host: String, kind: MediaKind) {
        prefs.edit().remove(mediaPermissionKey(accountId, host, kind)).apply()
    }

    fun listMediaDecisions(): List<MediaPermissionEntry> =
        prefs.all.entries
            .mapNotNull { (key, value) ->
                parseMediaPermissionEntry(key, value as? String)
            }
            .sortedWith(compareBy({ it.accountId }, { it.host }, { it.kind.name }))

    fun clearMediaDecisionsForAccount(accountId: String) {
        val editor = prefs.edit()
        for (entry in listMediaDecisions()) {
            if (entry.accountId == accountId) {
                editor.remove(mediaPermissionKey(entry.accountId, entry.host, entry.kind))
            }
        }
        editor.apply()
    }

    // ---------- bahasa UI + onboarding ----------
    // Bahasa tampilan aplikasi saja; TERPISAH dari bahasa halaman
    // privacy isolation di atas. Null = belum memilih (default sistem).
    var uiLanguageRaw: String?
        get() = prefs.safeString(KEY_UI_LANGUAGE, null)
        set(value) { prefs.edit().putString(KEY_UI_LANGUAGE, value).commit() }

    /** Tour selesai atau dilewati; tidak ditampilkan paksa lagi. */
    var onboardingTourDone: Boolean
        get() = prefs.safeBoolean(KEY_ONBOARDING_DONE, false)
        set(value) { prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).commit() }

    /**
     * True bila sudah ada data dari pemakaian sebelumnya (pengguna lama
     * hasil update). Harus dicek SEBELUM akun bawaan pertama dibuat,
     * supaya pengguna baru tidak terdeteksi sebagai pengguna lama.
     */
    fun hasExistingData(): Boolean =
        prefs.contains(KEY_ACCOUNTS) || prefs.contains(KEY_PROFILES) ||
            prefs.contains(KEY_VPN_DESIRED) || prefs.contains(KEY_TZ_MODE) ||
            prefs.contains(KEY_LANG_MODE) ||
            prefs.contains(KEY_UI_LANGUAGE) ||
            prefs.contains(KEY_ONBOARDING_DONE) ||
            prefs.contains(KEY_DOWNLOAD_TREE) ||
            prefs.contains(KEY_RECENT_DOWNLOADS) ||
            prefs.all.keys.any { isMediaPermissionKey(it) }

    // ---------- pembaruan ----------
    /** Cek pembaruan saat aplikasi dibuka (dibatasi 24 jam). Bawaan nyala. */
    var updateAutoCheck: Boolean
        get() = prefs.safeBoolean(KEY_UPDATE_AUTO, true)
        set(value) = prefs.edit().putBoolean(KEY_UPDATE_AUTO, value).apply()

    /**
     * Notifikasi pembaruan berkala (WorkManager). Bawaan MATI: hanya
     * nyala atas pilihan pengguna + izin notifikasi Android.
     */
    var updateNotifyEnabled: Boolean
        get() = prefs.safeBoolean(KEY_UPDATE_NOTIFY, false)
        set(value) = prefs.edit().putBoolean(KEY_UPDATE_NOTIFY, value).apply()

    /** Versi yang dipilih pengguna untuk dilewati ("Lewati versi ini"). */
    var skippedUpdateVersion: String?
        get() = prefs.safeString(KEY_UPDATE_SKIPPED, null)
        set(value) = prefs.edit().putString(KEY_UPDATE_SKIPPED, value).apply()

    var lastKnownUpdateVersion: String?
        get() = prefs.safeString(KEY_UPDATE_KNOWN, null)
        set(value) = prefs.edit().putString(KEY_UPDATE_KNOWN, value).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.safeLong(KEY_UPDATE_LAST_CHECK, 0L)
        set(value) = prefs.edit().putLong(KEY_UPDATE_LAST_CHECK, value).apply()

    // ---------- folder download + notifikasi peristiwa ----------
    /** URI tree SAF folder download pilihan pengguna; null = Downloads. */
    var downloadTreeUri: String?
        get() = prefs.safeString(KEY_DOWNLOAD_TREE, null)
        set(value) = prefs.edit().putString(KEY_DOWNLOAD_TREE, value).apply()

    /** Notifikasi VPN putus/terhubung kembali. Bawaan nyala (tetap
     *  butuh izin notifikasi Android dari pengguna). */
    var notifyVpnEvents: Boolean
        get() = prefs.safeBoolean(KEY_NOTIFY_VPN, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_VPN, value).apply()

    data class RecentDownload(
        val fileName: String, val location: String,
        val uri: String?, val mime: String?, val atMs: Long
    )

    /** Unduhan terakhir (maks 50) supaya bisa dibuka/dibagikan lagi
     *  dari menu Unduhan tanpa berburu folder. */
    fun recentDownloads(): List<RecentDownload> {
        val raw = prefs.safeString(KEY_RECENT_DOWNLOADS, null)
            ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            // Satu entri rusak dilewati, bukan membuang seluruh
            // riwayat unduhan.
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name")
                if (name.isEmpty()) return@mapNotNull null
                RecentDownload(
                    name, o.optString("loc"),
                    o.optString("uri").ifEmpty { null },
                    o.optString("mime").ifEmpty { null },
                    o.optLong("at")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun recordRecentDownload(
        fileName: String, location: String,
        uri: String?, mime: String?
    ) {
        val next = (listOf(
            RecentDownload(fileName, location, uri, mime,
                System.currentTimeMillis())
        ) + recentDownloads()).take(50)
        val arr = org.json.JSONArray()
        for (item in next) {
            arr.put(org.json.JSONObject().apply {
                put("name", item.fileName)
                put("loc", item.location)
                put("uri", item.uri ?: "")
                put("mime", item.mime ?: "")
                put("at", item.atMs)
            })
        }
        prefs.edit().putString(KEY_RECENT_DOWNLOADS, arr.toString())
            .apply()
    }

    /** Clear the recent-downloads list only; files stay put. */
    fun clearRecentDownloads() {
        prefs.edit().remove(KEY_RECENT_DOWNLOADS).apply()
    }

    var notifyDownloads: Boolean
        get() = prefs.safeBoolean(KEY_NOTIFY_DOWNLOAD, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_DOWNLOAD, value).apply()

    /** Suara notifikasi peristiwa. Bawaan menyala; pilihan eksplisit user menang. */
    var notifySound: Boolean
        get() = prefs.safeBoolean(KEY_NOTIFY_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_SOUND, value).apply()

    /**
     * Notifikasi radar agent: selesai / diduga macet / menunggu
     * persetujuan. Bawaan menyala (tetap butuh izin notifikasi
     * Android); ketuk notifikasi hanya membuka akunnya —
     * persetujuan tidak pernah bisa diklik dari notifikasi.
     */
    var notifyAgentEvents: Boolean
        get() = prefs.safeBoolean(KEY_NOTIFY_AGENT, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_AGENT, value).apply()

    // ---------- hub akun + tour "Yang baru" ----------
    // Baris hub hanya ultra-compact: tidak ada preferensi
    // kepadatan. Kunci lama "hubDensity" di prefs pengguna
    // lama dibiarkan yatim (tidak dibaca lagi, tidak berbahaya).

    /** Urutan daftar hub terpilih, awet restart. */
    var hubSortRaw: String?
        get() = prefs.safeString(KEY_HUB_SORT, null)
        set(value) = prefs.edit().putString(KEY_HUB_SORT, value).apply()

    /** Versi tour "Yang baru" yang sudah dilihat/dilewati. */
    var whatsNewSeenVersion: String?
        get() = prefs.safeString(KEY_WHATS_NEW_SEEN, null)
        set(value) {
            prefs.edit().putString(KEY_WHATS_NEW_SEEN, value).commit()
        }

    /**
     * Log aktivitas hub (maks [ACTIVITY_LOG_CAP]): nama akun +
     * jenis peristiwa + waktu saja. Tanpa isi chat/URL/rahasia.
     */
    fun activityLog(): List<ActivityEntry> {
        val raw = prefs.safeString(KEY_ACTIVITY_LOG, null)
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val kind = ActivityKind.entries.firstOrNull {
                    it.name == o.optString("kind", "")
                } ?: return@mapNotNull null
                val name = o.optString("name")
                if (name.isEmpty()) return@mapNotNull null
                ActivityEntry(
                    atMs = o.optLong("at"),
                    accountId = o.optString("id"),
                    accountName = name,
                    kind = kind,
                    count = o.optInt("count", 1).coerceAtLeast(1)
                )
            }.take(ACTIVITY_LOG_CAP)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveActivityLog(log: List<ActivityEntry>) {
        val arr = JSONArray()
        for (entry in log.take(ACTIVITY_LOG_CAP)) {
            arr.put(
                JSONObject()
                    .put("at", entry.atMs)
                    .put("id", entry.accountId)
                    .put("name", entry.accountName)
                    .put("kind", entry.kind.name)
                    .put("count", entry.count)
            )
        }
        prefs.edit().putString(KEY_ACTIVITY_LOG, arr.toString()).apply()
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until minOf(arr.length(), AUTO_APPROVE_TRUST_CAP)) {
            val value = arr.optString(i, "")
            if (value.isNotEmpty()) out.add(value)
        }
        return out
    }

    /**
     * Log auto-klik auto-approve (maks [AUTO_APPROVE_LOG_CAP]):
     * waktu, akun, situs/aksi/chat, ringkasan kartu. Lokal saja,
     * bisa dilihat + dihapus di dialog akun.
     */
    fun autoApproveLog(): MutableList<AutoApproveLogEntry> {
        val raw = prefs.safeString(KEY_AUTO_APPROVE_LOG, null)
            ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val entries = mutableListOf<AutoApproveLogEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                entries.add(
                    AutoApproveLogEntry(
                        tsMs = o.optLong("ts"),
                        accountId = o.optString("accountId"),
                        site = o.optString("site"),
                        category = o.optString("category")
                            .takeIf { it.isNotEmpty() },
                        chat = o.optString("chat"),
                        summary = o.optString("summary"),
                        matchedBy = o.optString("matchedBy")
                    )
                )
            }
            sanitizeAutoApproveLog(entries)
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveAutoApproveLog(log: List<AutoApproveLogEntry>) {
        val arr = JSONArray()
        for (entry in log.takeLast(AUTO_APPROVE_LOG_CAP)) {
            arr.put(
                JSONObject()
                    .put("ts", entry.tsMs)
                    .put("accountId", entry.accountId)
                    .put("site", entry.site)
                    .put("category", entry.category ?: "")
                    .put("chat", entry.chat)
                    .put("summary", entry.summary)
                    .put("matchedBy", entry.matchedBy)
            )
        }
        prefs.edit()
            .putString(KEY_AUTO_APPROVE_LOG, arr.toString())
            .apply()
    }

    // ---------- keadaan VPN terakhir (untuk startup fail-closed) ----------
    var vpnDesiredOn: Boolean
        get() = prefs.safeBoolean(KEY_VPN_DESIRED, false)
        set(value) { prefs.edit().putBoolean(KEY_VPN_DESIRED, value).commit() }

    private fun profileFile(id: String): File {
        // id selalu UUID dari kita; tetap saring supaya tidak ada path traversal.
        val safe = id.replace(Regex("[^A-Za-z0-9-]"), "")
        return File(profilesDir, "$safe.enc")
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    // ---------- folder + project (organize) ----------
    // Hanya metadata tampilan (nama, lipat, judul/link chat,
    // akun terkait) — tanpa rahasia. Validasi/sanitasi aturan
    // ada di Organize.kt dan dijalankan saat muat di UI.

    fun loadFolders(): MutableList<AccountFolder> {
        val raw = prefs.safeString(KEY_FOLDERS, null)
            ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<AccountFolder>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                result.add(
                    AccountFolder(
                        id,
                        o.optString("name", ""),
                        o.optBoolean("collapsed", false)
                    )
                )
            }
            result
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveFolders(folders: List<AccountFolder>) {
        val arr = JSONArray()
        for (f in folders) {
            arr.put(
                JSONObject()
                    .put("id", f.id)
                    .put("name", f.name)
                    .put("collapsed", f.collapsed)
            )
        }
        prefs.edit().putString(KEY_FOLDERS, arr.toString()).commit()
    }

    fun loadProjects(): MutableList<Project> {
        val raw = prefs.safeString(KEY_PROJECTS, null)
            ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<Project>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                val chats = mutableListOf<SavedChat>()
                val chatArr = o.optJSONArray("chats")
                if (chatArr != null) {
                    for (j in 0 until chatArr.length()) {
                        val c = chatArr.optJSONObject(j) ?: continue
                        val chatId = c.optString("id", "")
                        if (chatId.isBlank()) continue
                        chats.add(
                            SavedChat(
                                chatId,
                                c.optString("title", ""),
                                c.optString("url", ""),
                                c.optString("accountId", "")
                            )
                        )
                    }
                }
                result.add(
                    Project(
                        id,
                        o.optString("name", ""),
                        o.optBoolean("collapsed", false),
                        chats
                    )
                )
            }
            result
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveProjects(projects: List<Project>) {
        val arr = JSONArray()
        for (project in projects) {
            val chats = JSONArray()
            for (chat in project.chats) {
                chats.put(
                    JSONObject()
                        .put("id", chat.id)
                        .put("title", chat.title)
                        .put("url", chat.url)
                        .put("accountId", chat.accountId)
                )
            }
            arr.put(
                JSONObject()
                    .put("id", project.id)
                    .put("name", project.name)
                    .put("collapsed", project.collapsed)
                    .put("chats", chats)
            )
        }
        prefs.edit().putString(KEY_PROJECTS, arr.toString()).commit()
    }

    companion object {
        private const val KEY_ALIAS = "musedeck-conf-key"
        private const val KEY_ACCOUNTS = "accounts"
        private const val KEY_ACTIVE_ACCOUNT = "activeAccountId"
        private const val KEY_PROFILES = "profiles"
        private const val KEY_SELECTED_PROFILE = "selectedProfileId"
        private const val KEY_VPN_DESIRED = "vpnDesiredOn"
        private const val KEY_TZ_MODE = "isolationTzMode"
        private const val KEY_TZ_CUSTOM = "isolationTzCustom"
        private const val KEY_LANG_MODE = "isolationLangMode"
        private const val KEY_LANG_CUSTOM = "isolationLangCustom"
        private const val KEY_UI_LANGUAGE = "uiLanguage"
        private const val KEY_ONBOARDING_DONE = "onboardingTourDone"
        private const val KEY_UPDATE_AUTO = "updateAutoCheck"
        private const val KEY_UPDATE_NOTIFY = "updateNotifyEnabled"
        private const val KEY_UPDATE_SKIPPED = "skippedUpdateVersion"
        private const val KEY_UPDATE_KNOWN = "lastKnownUpdateVersion"
        private const val KEY_UPDATE_LAST_CHECK = "lastUpdateCheckMs"
        private const val KEY_DOWNLOAD_TREE = "downloadTreeUri"
        private const val KEY_NOTIFY_VPN = "notifyVpnEvents"
        private const val KEY_NOTIFY_DOWNLOAD = "notifyDownloads"
        private const val KEY_NOTIFY_SOUND = "notifySound"
        private const val KEY_NOTIFY_AGENT = "notifyAgentEvents"
        private const val KEY_HUB_SORT = "hubSort"
        private const val KEY_WHATS_NEW_SEEN = "whatsNewSeenVersion"
        private const val KEY_ACTIVITY_LOG = "activityLog"
        private const val KEY_RECENT_DOWNLOADS = "recentDownloads"
        private const val KEY_AUTO_APPROVE_LOG = "autoApproveLog"
        private const val KEY_FOLDERS = "accountFolders"
        private const val KEY_PROJECTS = "projects"
    }
}
