package com.musedeck.app

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure roomchat logic (no Android views): saved-room storage shape,
 * invite-link parsing/building, name/slug rules, Supabase URL and
 * secret-key checks, and RPC error classification. Kept separate
 * from MainActivity so it is unit-testable on the JVM.
 *
 * Security invariants carried over from the desktop client:
 * - Only the anon/publishable key may live in the app; secret /
 *   service_role keys are rejected before they are ever saved.
 * - Member tokens are stored only Keystore-encrypted in the app's
 *   private prefs (never plaintext), and only for members this
 *   phone created/rotated (so their invite link can be copied
 *   again). The server stores only token hashes.
 */

/** One room this phone can open, as saved in prefs JSON. */
data class SavedRoom(
    val slug: String,
    var title: String = "",
    var myName: String = "",
    var myToken: String = "",
    var myRole: String = "",
    var mode: String = "parallel",
    var closed: Boolean = false,
    // Per-room Supabase override from its invite link; empty means
    // "use the shared settings saved on this phone".
    var url: String = "",
    var anon: String = "",
    var draft: String = "",
    var lastOpenedMs: Long = 0L,
    // member name -> token, only for members created/rotated here.
    val memberTokens: MutableMap<String, String> = mutableMapOf()
) {
    fun displayTitle(): String = title.ifBlank { slug }
}

fun savedRoomsToJson(rooms: List<SavedRoom>): String {
    val arr = JSONArray()
    for (room in rooms) {
        val tokens = JSONObject()
        for ((name, token) in room.memberTokens) tokens.put(name, token)
        arr.put(
            JSONObject()
                .put("slug", room.slug)
                .put("title", room.title)
                .put("myName", room.myName)
                .put("myToken", room.myToken)
                .put("myRole", room.myRole)
                .put("mode", room.mode)
                .put("closed", room.closed)
                .put("url", room.url)
                .put("anon", room.anon)
                .put("draft", room.draft)
                .put("lastOpenedMs", room.lastOpenedMs)
                .put("memberTokens", tokens)
        )
    }
    return arr.toString()
}

/** Tolerant decode: broken entries are skipped, never fatal. */
fun savedRoomsFromJson(raw: String?): MutableList<SavedRoom> {
    val out = mutableListOf<SavedRoom>()
    if (raw.isNullOrBlank()) return out
    val arr = try {
        JSONArray(raw)
    } catch (_: Exception) {
        return out
    }
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val slug = obj.optString("slug").trim()
        if (slug.isEmpty()) continue
        val tokens = mutableMapOf<String, String>()
        val tokenObj = obj.optJSONObject("memberTokens")
        if (tokenObj != null) {
            val keys = tokenObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = tokenObj.optString(key)
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    tokens[key] = value
                }
            }
        }
        out.add(
            SavedRoom(
                slug = slug,
                title = obj.optString("title"),
                myName = obj.optString("myName"),
                myToken = obj.optString("myToken"),
                myRole = obj.optString("myRole"),
                mode = obj.optString("mode").ifBlank { "parallel" },
                closed = obj.optBoolean("closed", false),
                url = obj.optString("url"),
                anon = obj.optString("anon"),
                draft = obj.optString("draft"),
                lastOpenedMs = obj.optLong("lastOpenedMs", 0L),
                memberTokens = tokens
            )
        )
    }
    return out
}

/** Fields carried by a musedeck://room invite link. */
data class ParsedInvite(
    val room: String,
    val token: String,
    val name: String,
    val url: String,
    val anon: String,
    val title: String
)

/**
 * Parse an invite link people actually paste: the full
 * musedeck://room?... link, possibly wrapped in surrounding text
 * or whitespace from a chat app. Returns null when room/token are
 * missing. Pure string work (no android.net.Uri) so it is testable.
 */
fun parseInviteLink(raw: String): ParsedInvite? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    // If the link was pasted inside a sentence, take the link part.
    val start = text.indexOf("musedeck://")
    val link = if (start >= 0) {
        text.substring(start).takeWhile { !it.isWhitespace() }
            .trimEnd(')', ']', '}', '>', '.', ',', ';', '"', '\'')
    } else {
        text
    }
    val queryStart = link.indexOf('?')
    if (queryStart < 0) return null
    val params = mutableMapOf<String, String>()
    for (pair in link.substring(queryStart + 1).split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        if (eq < 0) continue
        val key = urlDecode(pair.substring(0, eq)).trim().lowercase(Locale.US)
        val value = urlDecode(pair.substring(eq + 1)).trim()
        if (key.isNotEmpty()) params[key] = value
    }
    val room = params["room"].orEmpty()
    val token = params["token"].orEmpty()
    if (room.isEmpty() || token.isEmpty()) return null
    return ParsedInvite(
        room = room,
        token = token,
        name = params["name"].orEmpty(),
        url = params["url"].orEmpty(),
        anon = params["anon"].orEmpty(),
        title = params["title"].orEmpty()
    )
}

fun buildInviteLink(
    room: String,
    name: String,
    token: String,
    url: String,
    anon: String,
    title: String = ""
): String {
    // Undangan ditempel ke akun agen di luar mesin ini:
    // 127.0.0.1 di sana bukan VPS ini, poller-nya tidak akan
    // pernah membalas. Alamat lokal selalu diwakili tunnel.
    val (inviteUrl, inviteAnon) = agentInviteServer(url, anon)
    val sb = StringBuilder("musedeck://room?")
    sb.append("room=").append(urlEncode(room))
    sb.append("&name=").append(urlEncode(name))
    sb.append("&token=").append(urlEncode(token))
    if (inviteUrl.isNotEmpty()) {
        sb.append("&url=").append(urlEncode(inviteUrl))
    }
    if (inviteAnon.isNotEmpty()) {
        sb.append("&anon=").append(urlEncode(inviteAnon))
    }
    if (title.isNotEmpty()) sb.append("&title=").append(urlEncode(title))
    return sb.toString()
}

/**
 * Invite link with the setup mode forced to [mode]. A stale
 * mode=fast/saver already in the link is replaced, never kept
 * next to new setup copy that says something else; every other
 * parameter (room/name/token/url/anon/title) is untouched, so
 * old plain invites keep working exactly as before.
 */
fun inviteLinkWithMode(link: String, mode: String): String {
    val stripped = link.replace(
        Regex("([?&])mode=[^&]*&?"),
        "$1"
    ).trimEnd('?', '&')
    val sep = if (stripped.contains("?")) "&" else "?"
    return stripped + sep + "mode=" + urlEncode(mode)
}

private fun urlEncode(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun urlDecode(value: String): String = try {
    URLDecoder.decode(value, "UTF-8")
} catch (_: Exception) {
    value
}

/**
 * Member names are free for the user to choose, but the server
 * only accepts ^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$. Instead of
 * rejecting "Budi Santoso" with a regex lecture, clean it to
 * "Budi-Santoso" and let the UI report the final name honestly.
 * Returns "" when nothing usable remains.
 */
fun normalizeMemberName(raw: String): String {
    // A name the server already accepts must pass through exact:
    // trimming "Budi." to "Budi" breaks invite auth.
    if (isValidMemberName(raw.trim())) return raw.trim()
    val cleaned = raw.trim()
        .replace(Regex("\\s+"), "-")
        .replace(Regex("[^A-Za-z0-9_.-]"), "")
        .trim('-', '_', '.')
    if (cleaned.isEmpty()) return ""
    val capped = cleaned.take(64).trim('-', '_', '.')
    return if (capped.isEmpty() || !capped.first().isLetterOrDigit()) {
        ""
    } else {
        capped
    }
}

fun isValidMemberName(name: String): Boolean =
    name.matches(Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$"))

/**
 * Room slug from a free-form title plus a random suffix, so two
 * rooms with the same title do not collide and the user never has
 * to invent a slug. Server rule: ^[a-z0-9][a-z0-9-]{1,62}$.
 */
fun slugFromTitle(title: String, randomSuffix: String): String {
    val base = title.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .take(40)
        .trim('-')
        .ifEmpty { "room" }
    val suffix = randomSuffix.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]"), "")
        .take(8)
        .ifEmpty { "x1" }
    return "$base-$suffix".take(63).trim('-')
}

/**
 * Normalize what people actually paste as a Supabase URL: missing
 * scheme, trailing slash, a copied /rest/v1 suffix, or a dashboard
 * URL. Returns "" for empty input, null for unusable input.
 */
fun normalizeSupabaseUrl(raw: String): String? {
    var url = raw.trim().trimEnd('/')
    if (url.isEmpty()) return ""
    val dash = Regex(
        "supabase\\.com/dashboard/project/([a-z0-9]+)",
        RegexOption.IGNORE_CASE
    ).find(url)
    if (dash != null) return "https://${dash.groupValues[1]}.supabase.co"
    if (url.endsWith("/rest/v1")) {
        url = url.removeSuffix("/rest/v1").trimEnd('/')
    }
    if (!url.contains("://")) url = "https://$url"
    val scheme = url.substringBefore("://").lowercase(Locale.US)
    val host = url.substringAfter("://")
        .substringBefore('/').substringBefore(':')
        .lowercase(Locale.US)
    if (host.isEmpty()) return null
    if (scheme == "https") {
        if (!host.contains('.') && host != "localhost") return null
    } else if (scheme == "http") {
        if (!isPrivateHttpHost(host)) return null
    } else return null
    // Keep only scheme://host[:port] — paths are never part of the
    // project URL and a stray path breaks every RPC call.
    val authority = url.substringAfter("://").substringBefore('/')
    // Userinfo (https://good.supabase.co@evil.example) makes the
    // real host evil.example — refuse, never send tokens there.
    if (authority.contains('@')) return null
    return "$scheme://$authority"
}

/**
 * http polos hanya aman di jaringan yang sudah terenkripsi
 * (Tailscale/WireGuard) atau jaringan lokal: localhost, LAN
 * privat, CGNAT 100.64/10 (alamat Tailscale), *.ts.net, *.local.
 * http ke alamat publik ditolak: token room bisa disadap.
 */
fun isPrivateHttpHost(host: String): Boolean {
    val h = host.lowercase(Locale.US).trim('[', ']')
    if (h == "localhost" || h == "::1" || h.endsWith(".ts.net") ||
        h.endsWith(".local")
    ) return true
    if (h.matches(Regex("[a-z0-9-]+"))) return true // nama mesin LAN/Tailscale
    val parts = h.split('.')
    if (parts.size != 4) return false
    val nums = parts.map { it.toIntOrNull() ?: return false }
    if (nums.any { it !in 0..255 }) return false
    val (a, b) = nums
    return a == 127 || a == 10 || (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) || (a == 100 && b in 64..127) ||
        (a == 169 && b == 254)
}

// ---- Server room: lokal/tunnel vs Supabase lama (drama18) ----
// Room sekarang berjalan di server sendiri: PC bicara ke server
// lokal di mesin yang sama, HP lewat tunnel HTTPS ke server yang
// sama. Supabase lama tetap didukung, tapi tidak boleh lagi
// kepakai diam-diam: instalasi baru default tunnel, backup atau
// link undangan yang menunjuk *.supabase.co wajib ditanyakan
// dulu (pilihan yang disorot: tunnel). Cermin src/room-server.ts.

/** Server lokal di mesin PC/VPS yang sama. */
const val PC_LOCAL_ROOM_URL = "http://127.0.0.1:8787"

/** Tunnel HTTPS ke server lokal yang sama, default Android. */
const val TUNNEL_ROOM_URL =
    "https://room-ddec65d8.hirokiakihiko.web.id"

/** Anon key server lokal/tunnel (bukan rahasia). */
const val LOCAL_ROOM_ANON = "lokal"

enum class RoomServerKind { LOKAL, TUNNEL, SUPABASE, KUSTOM, KOSONG }

private fun roomServerHost(url: String): String =
    url.trim().substringAfter("://", "")
        .substringBefore('/').substringBefore(':')
        .substringAfter('@').lowercase(Locale.US)

fun roomServerKind(url: String): RoomServerKind {
    val host = roomServerHost(url)
    return when {
        host.isEmpty() -> RoomServerKind.KOSONG
        host == "127.0.0.1" || host == "localhost" || host == "::1" ->
            RoomServerKind.LOKAL
        host == roomServerHost(TUNNEL_ROOM_URL) ->
            RoomServerKind.TUNNEL
        host == "supabase.co" || host.endsWith(".supabase.co") ->
            RoomServerKind.SUPABASE
        else -> RoomServerKind.KUSTOM
    }
}

fun isSupabaseRoomUrl(url: String): Boolean =
    roomServerKind(url) == RoomServerKind.SUPABASE

/** Label server yang dipakai, ditampilkan jelas di UI. */
fun roomServerLabel(url: String): String {
    val host = roomServerHost(url)
    return when (roomServerKind(url)) {
        RoomServerKind.LOKAL -> "Server lokal ($host:8787)"
        RoomServerKind.TUNNEL -> "Tunnel ke server lokal ($host)"
        RoomServerKind.SUPABASE -> "Supabase lama ($host)"
        RoomServerKind.KUSTOM -> "Server kustom ($host)"
        RoomServerKind.KOSONG -> "Server room belum diatur"
    }
}

/** True bila satu saja URL menunjuk Supabase lama: wajib tanya. */
fun roomUrlsNeedServerChoice(urls: Iterable<String>): Boolean =
    urls.any { isSupabaseRoomUrl(it) }

/**
 * Putuskan url/anon hasil import backup atau join link undangan
 * di Android. Tunnel/kustom dipakai apa adanya; Supabase +
 * pilihan lokal dialihkan ke tunnel (token tidak berubah);
 * Supabase + tetap dipakai apa adanya; kosong = default tunnel.
 * Lokal (127.0.0.1, alamat server di VPS) selalu dialihkan ke
 * tunnel: loopback di HP bukan VPS itu, backup hasil ekspor
 * dari VPS harus tetap bisa dipakai di HP tanpa login ulang.
 */
fun resolveImportedRoomServer(
    url: String,
    anon: String,
    useLocal: Boolean
): Pair<String, String> = when {
    roomServerKind(url) == RoomServerKind.KOSONG ->
        TUNNEL_ROOM_URL to LOCAL_ROOM_ANON
    roomServerKind(url) == RoomServerKind.LOKAL ->
        TUNNEL_ROOM_URL to LOCAL_ROOM_ANON
    isSupabaseRoomUrl(url) && useLocal ->
        TUNNEL_ROOM_URL to LOCAL_ROOM_ANON
    else -> url.trim() to anon.trim()
}

/**
 * Alamat server yang boleh dibawa undangan/setup agen: lokal
 * (127.0.0.1) dialihkan ke tunnel HTTPS server yang sama,
 * karena poller agen berjalan di luar mesin ini. Cermin
 * agentInviteServer di src/room-server.ts.
 */
fun agentInviteServer(
    url: String,
    anon: String
): Pair<String, String> =
    if (roomServerKind(url) == RoomServerKind.LOKAL) {
        TUNNEL_ROOM_URL to LOCAL_ROOM_ANON
    } else {
        url.trim() to anon.trim()
    }

/**
 * Arahkan ulang link undangan ke server lain, token sama persis.
 * Target lokal menjadi tunnel lewat buildInviteLink. Link
 * tidak terbaca dikembalikan apa adanya.
 */
fun retargetInviteLink(
    link: String,
    url: String,
    anon: String
): String {
    val invite = parseInviteLink(link) ?: return link
    val rebuilt = buildInviteLink(
        invite.room, invite.name, invite.token, url, anon,
        invite.title
    )
    // Mode setup (mode=both dll) dipertahankan.
    val mode = Regex("[?&]mode=([^&]*)").find(link)
        ?.groupValues?.get(1).orEmpty()
    return if (mode.isEmpty()) rebuilt
    else inviteLinkWithMode(rebuilt, urlDecode(mode))
}

/** The secret/service_role key must never enter this app. */
fun isSecretSupabaseKey(key: String): Boolean {
    val lower = key.lowercase(Locale.US)
    if (lower.contains("sb_secret_") || lower.contains("service_role")) {
        return true
    }
    val parts = key.split(".")
    if (parts.size == 3) {
        try {
            var payload = parts[1].replace('-', '+').replace('_', '/')
            while (payload.length % 4 != 0) payload += "="
            val decoded = String(
                Base64.getDecoder().decode(payload),
                Charsets.UTF_8
            )
            if (decoded.contains("service_role")) return true
        } catch (_: Exception) {
            // Not a decodable JWT: not proof of a secret key.
        }
    }
    return false
}

/** Why an RPC call failed, in terms the UI can explain plainly. */
enum class RpcFailure {
    /** HTTP 404: function missing -> schema.sql is old/not run. */
    OLD_SCHEMA,

    /** HTTP 401 without a roomchat message: the anon key is wrong. */
    KEY_REJECTED,

    /** Server raised a roomchat: domain error (see detail). */
    ROOM_REJECTED,

    /** Anything else; show the HTTP code honestly. */
    HTTP_OTHER
}

data class RpcErrorInfo(
    val failure: RpcFailure,
    val httpCode: Int,
    /** Server detail with the "roomchat:" prefix stripped. */
    val detail: String
)

/** Extract the human detail from a PostgREST error body. */
fun rpcErrorDetail(body: String): String {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return ""
    try {
        val obj = JSONObject(trimmed)
        val message = obj.optString("message")
        if (message.isNotEmpty()) {
            return message.removePrefix("roomchat:").trim()
        }
        val hint = obj.optString("hint")
        if (hint.isNotEmpty()) return hint.trim()
    } catch (_: Exception) {
        // Not JSON: fall through to the raw text.
    }
    return trimmed.removePrefix("roomchat:").trim().take(300)
}

fun classifyRpcError(httpCode: Int, body: String): RpcErrorInfo {
    val detail = rpcErrorDetail(body)
    val failure = when {
        httpCode == 404 -> RpcFailure.OLD_SCHEMA
        body.contains("roomchat:") -> RpcFailure.ROOM_REJECTED
        httpCode == 401 -> RpcFailure.KEY_REJECTED
        httpCode == 400 || httpCode == 403 -> RpcFailure.ROOM_REJECTED
        else -> RpcFailure.HTTP_OTHER
    }
    return RpcErrorInfo(failure, httpCode, detail)
}

/** First non-blank string among several possible field names. */
fun optStringAny(obj: JSONObject?, vararg keys: String): String {
    if (obj == null) return ""
    for (key in keys) {
        if (!obj.has(key) || obj.isNull(key)) continue
        val value = obj.optString(key).trim()
        if (value.isNotEmpty()) return value
    }
    return ""
}

/** Closed state from whichever shape the server returns. */
fun roomClosedFromInfo(obj: JSONObject?): Boolean {
    if (obj == null) return false
    if (obj.optBoolean("closed", false)) return true
    if (obj.optBoolean("is_closed", false)) return true
    val status = optStringAny(obj, "status", "state")
        .lowercase(Locale.US)
    if (status == "closed") return true
    if (obj.has("closed_at") && !obj.isNull("closed_at") &&
        obj.optString("closed_at").isNotBlank()
    ) {
        return true
    }
    return false
}

/**
 * Room actions whose RPCs only exist in the newest schema.sql:
 * close/reopen/delete/leave, rename room, member rotate/rename/
 * remove, task edit/delete. On an old schema these buttons must
 * explain the re-Run at click time; letting them confirm-then-404
 * into a status banner at the top of a long page reads as a dead
 * button. Create/join/add-member/set-mode/post/check/task-create/
 * task-update exist in the old schema and stay ungated.
 */
val NEW_SCHEMA_ROOM_ACTIONS = setOf(
    "close", "reopen", "delete", "leave", "rename_room",
    "rotate_token", "rename_member", "remove_member",
    "task_edit", "task_delete", "set_role"
)

/** True when [action] cannot work until schema.sql is re-Run. */
fun oldSchemaBlocks(action: String, oldSchema: Boolean): Boolean =
    oldSchema && action in NEW_SCHEMA_ROOM_ACTIONS

/**
 * Our own role as presence reports it, or null when presence
 * does not name us. Presence knows the real role even on the
 * old schema; without deriving it, a stale stored role (e.g.
 * "agent" from before a re-join as owner) hides the owner
 * buttons forever, because room_info is the only other source
 * and it is exactly what 404s there. Same fix as desktop.
 */
fun roleFromPresence(
    members: List<Pair<String, String>>,
    myName: String
): String? {
    if (myName.isBlank()) return null
    return members.firstOrNull { it.first == myName }
        ?.second?.takeIf { it.isNotBlank() }
}

/**
 * Honest member presence, mirroring desktop memberPresence:
 * LISTENING only while online AND the presence note says so
 * (an agent's running listen loop). Joining once heartbeats
 * online with an empty note, so online alone must never read
 * as "can reply"; a stale "listening" note offline is offline.
 */
enum class MemberPresence { READY, POLLING, LISTENING, ONLINE, OFFLINE }

/** Scheduled pollers check every ~15 min; server online lasts
 * 90 s, so a polling note seen within 20 min is still polling.
 * Mirrors desktop memberPresence (this window was desktop-only:
 * Android showed pollers offline 13 of every 15 minutes). */
const val POLLING_WINDOW_MS = 20 * 60 * 1000L

fun memberPresence(
    online: Boolean,
    note: String?,
    revoked: Boolean = false,
    lastSeenAt: String? = null,
    nowMs: Long = System.currentTimeMillis()
): MemberPresence {
    if (revoked) return MemberPresence.OFFLINE
    if (note?.trim() == "polling" && !lastSeenAt.isNullOrBlank()) {
        val thenMs = try {
            java.time.OffsetDateTime.parse(lastSeenAt.trim())
                .toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                java.time.Instant.parse(lastSeenAt.trim()).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
        // Future last_seen (clock skew / stale row) must not read
        // polling forever: allow 2 min of skew, no more.
        if (thenMs != null) {
            val age = nowMs - thenMs
            if (age >= -2 * 60 * 1000L && age < POLLING_WINDOW_MS) {
                return MemberPresence.POLLING
            }
        }
    }
    return when {
        !online -> MemberPresence.OFFLINE
        note?.trim() == "ready" -> MemberPresence.READY
        note?.trim() == "polling" -> MemberPresence.POLLING
        note?.trim() == "listening" -> MemberPresence.LISTENING
        else -> MemberPresence.ONLINE
    }
}

/** One-line excerpt for a quoted reply chip / quote block. */
fun quoteExcerpt(body: String, max: Int = 120): String {
    val flat = body.replace(Regex("\\s+"), " ").trim()
    return if (flat.length <= max) flat
    else flat.take(max).trimEnd() + "…"
}

/** Scenario starter: one tap fills the composer, never sends.
 * Mirrors desktop ROOM_SCENARIOS. */
data class RoomScenario(
    val id: String,
    val labelId: String,
    val labelEn: String,
    val textId: String,
    val textEn: String
)

val ROOM_SCENARIOS = listOf(
    RoomScenario(
        "brainstorm", "💡 Brainstorm", "💡 Brainstorm",
        "@all Brainstorm: [topik]. Masing-masing: kasih 3 ide " +
            "berbeda, singkat. Belum ada penilaian — ide liar boleh.",
        "@all Brainstorm: [topic]. Each of you: give 3 different " +
            "ideas, short. No judging yet — wild is fine."
    ),
    RoomScenario(
        "review", "🔍 Review", "🔍 Review",
        "@all Review ini: [tempel teks/link]. Masing-masing: apa " +
            "yang bagus, apa yang berisiko, satu perbaikan konkret. " +
            "Yang spesifik.",
        "@all Review this: [paste text/link]. Each of you: what " +
            "works, what is risky, one concrete fix. Be specific."
    ),
    RoomScenario(
        "plan", "🗂 Rencana", "🗂 Plan",
        "@all Rencana: [tujuan]. Pecah jadi langkah kecil, sebut " +
            "siapa mengerjakan tiap langkah, tandai langkah paling " +
            "berisiko.",
        "@all Plan: [goal]. Break it into small steps, say who " +
            "should do each step, and flag the riskiest step."
    ),
    RoomScenario(
        "decide", "⚖ Putuskan", "⚖ Decide",
        "@all Putuskan: [pilihan A] vs [pilihan B]. " +
            "Masing-masing: pilih satu, alasan terkuatmu, dan apa " +
            "yang bisa mengubah pilihanmu.",
        "@all Decide: [option A] vs [option B]. Each of you: " +
            "pick one, give your strongest reason, name what would " +
            "change your mind."
    ),
    RoomScenario(
        "handoff", "🤝 Serah terima", "🤝 Handoff",
        "@all Serah terima: [tugas]. Yang mengambil balas dulu " +
            "dengan: tujuan, keadaan sekarang, langkah berikut, " +
            "kebutuhan dari saya.",
        "@all Handoff: [task]. Whoever takes it replies first " +
            "with: goal, current state, next step, what you need " +
            "from me."
    )
)

fun scenarioText(scenario: RoomScenario, indonesian: Boolean): String =
    if (indonesian) scenario.textId else scenario.textEn

fun memberPresenceMark(presence: MemberPresence): String =
    when (presence) {
        MemberPresence.READY -> "●"
        MemberPresence.POLLING -> "◔"
        MemberPresence.LISTENING -> "◑"
        MemberPresence.ONLINE -> "◐"
        MemberPresence.OFFLINE -> "○"
    }

/** Relative "last seen" bucket; unit is justNow/minutes/hours/days. */
data class LastSeenAgo(val unit: String, val n: Long)

/**
 * Bucket an ISO-8601 last_seen_at (room_info / presence) against
 * [nowMs], or null when missing/unparseable. Mirrors desktop
 * lastSeenAgo.
 */
fun lastSeenAgo(lastSeenAt: String?, nowMs: Long): LastSeenAgo? {
    val raw = lastSeenAt?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val thenMs = try {
        java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
    } catch (_: Exception) {
        try {
            java.time.Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {
            return null
        }
    }
    val mins = (nowMs - thenMs) / 60000L
    if (mins < 1) return LastSeenAgo("justNow", 0)
    if (mins < 60) return LastSeenAgo("minutes", mins)
    val hours = mins / 60
    if (hours < 24) return LastSeenAgo("hours", hours)
    return LastSeenAgo("days", hours / 24)
}

/** Relay modes the server enforces in roomchat_post. */
val ROOM_MODES = listOf("parallel", "chain", "single")

/** Task statuses the server accepts. */
val TASK_STATUSES = listOf("open", "doing", "blocked", "done")

/** Chunk size for media upload/download; mirrors schema.sql. */
const val MEDIA_CHUNK_BYTES = 512 * 1024

/**
 * Per-RPC read deadline; mirrors desktop rpcTimeoutMs. Every RPC
 * used to share 15 s, so a healthy slow 512 KiB chunk (or a
 * finalize hashing 25 MB server-side) aborted mid-transfer on
 * Android while desktop allowed 120 s. Poll/etc. stay short.
 */
fun rpcReadTimeoutMs(fn: String): Int = when (fn) {
    "roomchat_media_chunk", "roomchat_media_get_chunk",
    "roomchat_media_finish" -> 120_000
    "roomchat_media_begin" -> 60_000
    else -> 15_000
}

/**
 * Media upload failures worth an automatic retry. The retry
 * re-runs media_begin with the same client_id, which is
 * idempotent: duplicate if finish already committed (response
 * lost), resume at next_seq if it rolled back (statement
 * timeout — the bulk-attach finalize bug), fresh upload if it
 * expired meanwhile. Validation/observer/closed/relay/sha/magic
 * rejections would fail identically, so they surface at once.
 * Mirrors desktop isRetryableMediaError.
 */
fun isRetryableMediaRpc(code: Int, raw: String): Boolean {
    if (code >= 500) return true
    val detail = raw.lowercase(Locale.US)
    return "statement timeout" in detail ||
        "canceling statement" in detail ||
        "start again" in detail ||
        "media upload not found" in detail
}

/** Media metadata as returned by roomchat_check / media RPCs. */
data class RoomMediaMeta(
    val id: String,
    val kind: String,
    val mime: String,
    val name: String,
    val size: Long,
    val sha256: String
)

fun parseMediaMeta(obj: JSONObject?): RoomMediaMeta? {
    if (obj == null) return null
    // Attachment metadata as it can really arrive: older rows and
    // agent uploads omit kind/mime/name/sha256, send size as a
    // string, or use kind "audio"/"voice". Rejecting those rows
    // made the attachment vanish from the stream entirely — not
    // even a card. Like desktop normalizeMedia, always return a
    // card; the UI explains honestly when the id is missing (not
    // downloadable) and learns an unknown size from chunk 0.
    val rawId = obj.optString("id").trim()
    val id = if (rawId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
        rawId
    } else {
        ""
    }
    val kind = obj.optString("kind").trim()
        .lowercase(Locale.US).ifEmpty { "file" }
    val mime = obj.optString("mime").trim()
        .ifEmpty { "application/octet-stream" }
    val name = obj.optString("name").trim().ifEmpty {
        // A nameless attachment still needs a truthful card and a
        // correctly-extended download name.
        val ext = mimeToExt(mime)
        if (ext != null) "attachment.$ext" else "attachment"
    }
    val size = obj.optLong(
        "size", obj.optString("size").toLongOrNull() ?: 0L
    ).coerceAtLeast(0L)
    val sha = obj.optString("sha256").trim()
        .lowercase(Locale.US)
        .takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: ""
    return RoomMediaMeta(id, kind, mime, name, size, sha)
}

/** How an attachment previews in the stream. */
enum class MediaRenderPlan { IMAGE, VIDEO, AUDIO, TEXT, FILE }

private val IMAGE_EXTS = setOf(
    "png", "jpg", "jpeg", "webp", "gif", "bmp"
)
private val VIDEO_EXTS = setOf("mp4", "webm", "mov")
private val AUDIO_EXTS = setOf(
    "ogg", "opus", "mp3", "wav", "m4a", "aac", "flac"
)
private val TEXT_EXTS = setOf("txt", "md", "log", "csv", "json")

/**
 * Preview plan from kind, mime, AND file-name extension. The
 * extension fallback is the point: a PNG sent as a generic
 * "file" with mime application/octet-stream (agent uploads do
 * this) must still preview as an image, not a broken/file icon.
 * Mirrors desktop mediaRenderPlan plus the extension fallback.
 */
fun mediaRenderPlan(
    kind: String,
    mime: String,
    name: String
): MediaRenderPlan {
    val k = kind.trim().lowercase(Locale.US)
    val m = mime.trim().lowercase(Locale.US)
    val ext = name.substringAfterLast('.', "")
        .lowercase(Locale.US)
    return when {
        k == "image" || m.startsWith("image/") ||
            ext in IMAGE_EXTS -> MediaRenderPlan.IMAGE
        k == "video" || m.startsWith("video/") ||
            ext in VIDEO_EXTS -> MediaRenderPlan.VIDEO
        // Voice notes arrive as kind "file" + audio mime (or a
        // bare .ogg/.m4a name): they deserve a player, not a
        // paperclip. Mirrors desktop mediaRenderPlan.
        k == "audio" || k == "voice" || m.startsWith("audio/") ||
            ext in AUDIO_EXTS -> MediaRenderPlan.AUDIO
        m.startsWith("text/") || ext in TEXT_EXTS ->
            MediaRenderPlan.TEXT
        else -> MediaRenderPlan.FILE
    }
}

/** Why a picked file cannot be sent; the UI explains it plainly. */
enum class MediaVerdict {
    OK, BAD_TYPE, TOO_BIG_IMAGE, TOO_BIG_VIDEO
}

data class MediaSelection(
    val verdict: MediaVerdict,
    val kind: String = "",
    val mime: String = ""
)

private data class MediaType(val kind: String, val mime: String, val maxMb: Int)

private val MEDIA_TYPES = mapOf(
    "png" to MediaType("image", "image/png", 8),
    "jpg" to MediaType("image", "image/jpeg", 8),
    "jpeg" to MediaType("image", "image/jpeg", 8),
    "webp" to MediaType("image", "image/webp", 8),
    "gif" to MediaType("image", "image/gif", 8),
    "mp4" to MediaType("video", "video/mp4", 25),
    "webm" to MediaType("video", "video/webm", 25),
    "mov" to MediaType("video", "video/quicktime", 25)
)

/**
 * Client-side pre-check for a picked file. Extension wins (SAF mime
 * types are often generic), mime is the fallback. The server
 * re-validates type, size, sha256, and magic bytes at finish.
 */
fun validateMediaSelection(
    fileName: String,
    mimeType: String?,
    sizeBytes: Long
): MediaSelection {
    val ext = fileName.substringAfterLast('.', "")
        .lowercase(Locale.US)
    if (sizeBytes <= 0) return MediaSelection(MediaVerdict.BAD_TYPE)
    val type = MEDIA_TYPES[ext]
        ?: MEDIA_TYPES.values.firstOrNull { it.mime == mimeType }
        ?: return if (sizeBytes > 25L * 1024 * 1024) {
            MediaSelection(MediaVerdict.TOO_BIG_VIDEO, "file", mimeType ?: "application/octet-stream")
        } else {
            MediaSelection(MediaVerdict.OK, "file", mimeType ?: "application/octet-stream")
        }
    if (sizeBytes > type.maxMb * 1024L * 1024L) {
        return MediaSelection(
            if (type.kind == "image") {
                MediaVerdict.TOO_BIG_IMAGE
            } else {
                MediaVerdict.TOO_BIG_VIDEO
            },
            type.kind, type.mime
        )
    }
    return MediaSelection(MediaVerdict.OK, type.kind, type.mime)
}


private val PASTE_EXT = mapOf(
    "image/png" to "png", "image/jpeg" to "jpg",
    "image/webp" to "webp", "image/gif" to "gif",
    "video/mp4" to "mp4", "video/webm" to "webm",
    "video/quicktime" to "mov", "application/pdf" to "pdf",
    "text/plain" to "txt", "application/zip" to "zip"
)

private val GENERIC_PASTE_NAME = Regex(
    "^(image|img|screenshot|clipboard|pasted|untitled|" +
        "lampiran|attachment)( \\(\\d+\\))?(\\.[a-z0-9]+)?$",
    RegexOption.IGNORE_CASE
)

/**
 * Clipboard images arrive unnamed or as a generic "image.png":
 * give them a real, unique, correctly-extended name instead of
 * ten indistinguishable "lampiran.png" attachments (the fatal
 * download rule applies to what we upload too). A real file name
 * from a copied file is kept exactly. Mirrors desktop
 * pastedFileName; [stamp] is yyyyMMdd-HHmmss.
 */
fun pastedFileName(
    name: String,
    mime: String?,
    stamp: String,
    index: Int = 0
): String {
    val trimmed = name.trim()
    if (trimmed.isNotEmpty() &&
        !GENERIC_PASTE_NAME.matches(trimmed)
    ) {
        return trimmed
    }
    val ext = PASTE_EXT[mime?.substringBefore(';')?.trim()
        ?.lowercase(Locale.US)]
        ?: trimmed.substringAfterLast('.', "")
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]"), "")
            .ifEmpty { mimeToExt(mime) ?: "bin" }
    return "pasted-$stamp" +
        (if (index > 0) "-${index + 1}" else "") + ".$ext"
}

/** SHA-256 of a stream without loading it whole into memory. */
fun sha256Hex(input: java.io.InputStream): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest()
        .joinToString("") { "%02x".format(it) }
}

/** Human file size for media labels, e.g. "1.2 MB". */
fun formatMediaBytes(sizeBytes: Long): String = when {
    sizeBytes < 1024 -> "$sizeBytes B"
    sizeBytes < 1024 * 1024 ->
        String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
    else -> String.format(
        Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0)
    )
}

/**
 * Role an owner may switch a member to via roomchat_set_role
 * (owner-only RPC), or null when the member's role cannot be
 * toggled (owner, unknown). Agent <-> observer only.
 */
fun toggledMemberRole(role: String): String? =
    when (role.trim().lowercase(Locale.US)) {
        "agent" -> "observer"
        "observer" -> "agent"
        else -> null
    }

/** Anggota bernama peran drama aktif — dilindungi dari salah hapus. */
val DRAMA_ROLE_MEMBER_NAMES = listOf(
    "Manager", "Naskah", "Produksi", "Audio", "Branding", "Channel"
)

fun isDramaRoleMemberName(name: String): Boolean =
    DRAMA_ROLE_MEMBER_NAMES.any { it == name }

/**
 * Keluarkan anggota (revoke): "blocked" untuk owner/diri sendiri/
 * sudah revoked, "typed" untuk peran drama aktif (konfirmasi
 * wajib mengetik nama persis), "plain" untuk anggota bernama
 * saja. Cermin memberRemoveGuard di PC.
 */
fun memberRemoveGuard(
    name: String,
    role: String,
    isSelf: Boolean = false,
    assignedRole: Boolean = false,
    revoked: Boolean = false
): String = when {
    revoked || isSelf || role.trim().lowercase(Locale.US) == "owner" ->
        "blocked"
    isDramaRoleMemberName(name) || assignedRole -> "typed"
    else -> "plain"
}

// ---------------- invite files (.txt / .env) ----------------
// The invite link carries the member token, so it is never
// rendered on screen any more: copy, save-to-file, or share the
// file. These builders are the file contents; the token only
// exists inside the file/clipboard, never in a visible field.

/** Safe invite file name, e.g. "invite-Sari.txt". */
fun inviteFileName(memberName: String, extension: String): String {
    val safe = memberName.replace(Regex("[^A-Za-z0-9_.-]"), "-")
        .trim('-', '.').ifEmpty { "member" }
    val ext = extension.trim().trimStart('.')
        .lowercase(Locale.US)
        .takeIf { it == "txt" || it == "env" } ?: "txt"
    return "invite-$safe.$ext"
}

/** Human invite .txt: who it is for, the secret warning, link. */
fun inviteTxtContent(
    memberName: String,
    roomTitle: String,
    link: String,
    indonesian: Boolean
): String = if (indonesian) {
    "Link undangan roomchat untuk $memberName" +
        (if (roomTitle.isNotBlank()) " — room \"$roomTitle\"" else "") +
        "\n\nRAHASIA: siapa pun yang memegang link ini bisa " +
        "masuk dan posting sebagai $memberName. Kirim hanya " +
        "ke $memberName, jangan dibagikan ke orang lain.\n\n" +
        "$link\n"
} else {
    "Roomchat invite link for $memberName" +
        (if (roomTitle.isNotBlank()) " — room \"$roomTitle\"" else "") +
        "\n\nSECRET: anyone holding this link can join and " +
        "post as $memberName. Send it only to $memberName; " +
        "do not share it with anyone else.\n\n$link\n"
}

/** Machine invite .env for agents: ROOM_INVITE='...' only. */
fun inviteEnvContent(link: String): String =
    "# Muse Deck roomchat invite (secret — do not share)\n" +
        "ROOM_INVITE='" + link.replace("'", "'\\''") + "'\n"

// ---------------- room chat export / import ----------------
// Export is a whitelist envelope: messages, member names/roles,
// tasks. Tokens, the anon key, and the Supabase URL are NEVER
// written — an export is safe to share as a transcript, and
// importing it cannot resurrect credentials. Attachment bytes
// are not embedded; only their metadata is noted, and import
// says so on the re-posted message.
//
// The JSON envelope is the SAME shape the desktop client writes
// and reads ({app, kind, version, room: "<title>", messages}),
// with Android extras (room_slug/room_mode/members/tasks) the
// desktop parser ignores — so a phone export imports on desktop
// and a desktop export imports here. The Markdown export is
// the desktop v2 shape for the same reason. The legacy Android
// envelope ({format, room: {slug, title}}) still imports.

const val ROOM_EXPORT_FORMAT = "musedeck-roomchat-export"
const val ROOM_EXPORT_MAX_MESSAGES = 10000

data class RoomExportMessage(
    val id: Long,
    val from: String,
    val body: String,
    val createdAt: String,
    val replyTo: Long,
    val mediaName: String,
    /** True when the file body exceeded the import body cap. */
    val bodyTruncated: Boolean = false,
    val mediaMime: String = "",
    val mediaSize: Long = 0L
)

data class RoomExport(
    val slug: String,
    val title: String,
    val messages: List<RoomExportMessage>,
    /** Messages in the file before the load cap. */
    val totalMessages: Int = messages.size,
    /** True when the file held more than the load cap. */
    val truncated: Boolean = false
)

/** Whitelisted export rows from raw server messages. */
private fun exportMessageRows(
    messages: List<JSONObject>
): List<JSONObject> = messages.take(ROOM_EXPORT_MAX_MESSAGES).map { message ->
    val media = parseMediaMeta(message.optJSONObject("media"))
    val row = JSONObject()
        .put("id", message.optLong("id", 0L))
        .put(
            "from",
            optStringAny(message, "from", "name", "sender")
        )
        .put("body", message.optString("body"))
        .put("created_at", message.optString("created_at"))
        .put("reply_to", message.optLong("reply_to", 0L))
    if (media != null) {
        row.put(
            "media",
            JSONObject()
                .put("name", media.name)
                .put("kind", media.kind)
                .put("mime", media.mime)
                .put("size", media.size)
        )
    }
    row
}

/**
 * Build the export JSON from raw server rows. Only whitelisted
 * fields are copied, so a stray token/anon field in a server
 * row can never leak into the file.
 */
fun buildRoomExportJson(
    slug: String,
    title: String,
    mode: String,
    exportedAtIso: String,
    members: JSONArray?,
    tasks: JSONArray?,
    messages: List<JSONObject>
): String {
    val memberArr = JSONArray()
    if (members != null) {
        for (i in 0 until members.length()) {
            val member = members.optJSONObject(i) ?: continue
            if (member.optBoolean("revoked", false)) continue
            val name = member.optString("name").trim()
            if (name.isEmpty()) continue
            memberArr.put(
                JSONObject()
                    .put("name", name)
                    .put("role", member.optString("role"))
            )
        }
    }
    val taskArr = JSONArray()
    if (tasks != null) {
        for (i in 0 until tasks.length()) {
            val task = tasks.optJSONObject(i) ?: continue
            taskArr.put(
                JSONObject()
                    .put("id", task.optLong("id", 0L))
                    .put("title", task.optString("title"))
                    .put("status", task.optString("status"))
                    .put(
                        "assignee",
                        optStringAny(task, "assignee", "assignee_name")
                    )
            )
        }
    }
    val messageArr = JSONArray()
    for (row in exportMessageRows(messages)) messageArr.put(row)
    return JSONObject()
        .put("app", "muse-deck")
        .put("kind", "roomchat-export")
        .put("version", 1)
        .put("room", title)
        .put("room_slug", slug)
        .put("room_mode", mode)
        .put("exported_at", exportedAtIso)
        .put("members", memberArr)
        .put("tasks", taskArr)
        .put("messages", messageArr)
        .toString(2)
}

/** JSON inside an HTML comment: "--" would end it early. */
private fun commentJson(value: JSONObject): String =
    value.toString()
        .replace("<!--", "\\u003c!--")
        .replace("--", "-\\u002d")

private fun oneLine(text: String): String =
    text.replace(Regex("\\s*\\n\\s*"), " ").trim()

/**
 * Markdown export, desktop v2 shape: readable header/body plus
 * HTML-comment delimiters carrying exact metadata, so the body
 * round-trips verbatim on both platforms.
 */
fun buildRoomExportMarkdown(
    title: String,
    exportedAtIso: String,
    messages: List<JSONObject>
): String {
    val lines = mutableListOf(
        "# ${oneLine(title)}", "",
        "<!-- muse-deck roomchat chat-export v2 " +
            commentJson(
                JSONObject()
                    .put("room", title)
                    .put("exported_at", exportedAtIso)
            ) + " -->", ""
    )
    val rows = exportMessageRows(messages)
    val byId = rows.associateBy { it.optLong("id", 0L) }
    for (row in rows) {
        val media = row.optJSONObject("media")
        val mediaName = media?.optString("name").orEmpty()
        val mediaKind = media?.optString("kind").orEmpty()
        val mediaMime = media?.optString("mime").orEmpty()
        val mediaSize = media?.optLong("size", 0L) ?: 0L
        // Desktop v2 shape exactly (label format + quote line +
        // id/reply_to/media meta), so a phone .md imports on
        // desktop with quote and attachment detail intact and
        // vice versa. id/reply_to are omitted when unknown:
        // desktop rejects 0 as a malformed id.
        val mediaLabel = if (media != null) {
            "📎 ${oneLine(mediaName)} (" +
                listOf(
                    mediaMime.ifEmpty { mediaKind },
                    formatMediaBytes(mediaSize)
                ).filter { it.isNotEmpty() }.joinToString(", ") + ")"
        } else ""
        val replyTo = row.optLong("reply_to", 0L)
        val quoted = if (replyTo > 0) byId[replyTo] else null
        val quoteLabel = if (replyTo > 0) {
            "> ↩ " + if (quoted != null) {
                val excerpt = quoted.optString("body")
                    .ifEmpty {
                        quoted.optJSONObject("media")
                            ?.optString("name").orEmpty()
                    }
                    .replace(Regex("\\s+"), " ").trim()
                    .let {
                        if (it.length > 120) {
                            it.take(120).trimEnd() + "…"
                        } else it
                    }
                "${oneLine(quoted.optString("from"))}: $excerpt"
            } else "#$replyTo"
        } else ""
        val meta = JSONObject()
            .put("from", row.optString("from"))
            .put("created_at", row.optString("created_at"))
            .put("mediaName", mediaName)
            .put("mediaKind", mediaKind)
            .put("mediaMime", mediaMime)
            .put("mediaSize", mediaSize)
            .put("mediaLabel", mediaLabel)
            .put("quoteLabel", quoteLabel)
        if (row.optLong("id", 0L) > 0) {
            meta.put("id", row.optLong("id", 0L))
        }
        if (replyTo > 0) meta.put("reply_to", replyTo)
        lines.add(
            "<!-- muse-deck-msg " + commentJson(meta) + " -->"
        )
        lines.add(
            "**${oneLine(row.optString("from"))}** · " +
                oneLine(row.optString("created_at"))
        )
        if (quoteLabel.isNotEmpty()) lines.add(quoteLabel)
        if (mediaLabel.isNotEmpty()) lines.add(mediaLabel)
        lines.add("")
        val body = row.optString("body")
        if (body.isNotEmpty()) {
            for (line in body.split("\n")) {
                lines.add(
                    if (Regex("^<!--\\s*/?muse-deck").containsMatchIn(line)) {
                        "<!-- muse-deck-esc -->$line"
                    } else line
                )
            }
        }
        lines.add("<!-- /muse-deck-msg -->")
        lines.add("")
    }
    return lines.joinToString("\n")
}

/**
 * Parse an export file back: desktop/Android JSON, Markdown
 * v2, Markdown v1, or the legacy Android envelope. Anything
 * else is null so the UI can say "that is not a room export"
 * honestly. An empty export parses as empty (not an error).
 * Over-cap files report [RoomExport.totalMessages] and
 * [RoomExport.truncated] instead of silently dropping.
 */
fun parseRoomExport(raw: String?): RoomExport? {
    val text = raw?.removePrefix("\uFEFF")
        ?.replace(Regex("\r\n?|\u2028|\u2029"), "\n")
        .orEmpty()
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        parseRoomExportJson(trimmed)
    } else {
        parseRoomExportMarkdown(text.split("\n"))
    }
}

private fun finishRoomExport(
    slug: String,
    title: String,
    all: List<RoomExportMessage>,
    total: Int = all.size
): RoomExport = RoomExport(
    slug = slug,
    title = title,
    messages = all.take(ROOM_EXPORT_MAX_MESSAGES),
    totalMessages = total,
    truncated = total > ROOM_EXPORT_MAX_MESSAGES
)

private fun parseRoomExportJson(trimmed: String): RoomExport? {
    val root = try {
        JSONObject(trimmed)
    } catch (_: Exception) {
        return null
    }
    val kind = root.optString("kind")
    val format = root.optString("format")
    val desktop = kind == "roomchat-export"
    val legacy = format == ROOM_EXPORT_FORMAT
    if (!desktop && !legacy) return null
    if (desktop && root.has("app") &&
        root.optString("app") != "muse-deck"
    ) {
        return null
    }
    if (root.has("version") && root.optInt("version", -1) != 1) {
        return null
    }
    val arr = root.optJSONArray("messages") ?: return null
    val roomObj = root.optJSONObject("room")
    val slug = root.optString("room_slug").trim().take(256)
        .ifEmpty {
            roomObj?.optString("slug")?.trim()?.take(256).orEmpty()
        }
    val title = (if (roomObj != null) {
        roomObj.optString("title").trim()
    } else {
        root.optString("room").trim()
    }).take(256)
    val messages = mutableListOf<RoomExportMessage>()
    var total = 0
    for (i in 0 until arr.length()) {
        val row = arr.optJSONObject(i) ?: return null
        val from = optStringAny(row, "from", "name", "sender").trim()
        if (from.isEmpty()) return null
        if (row.has("body") && row.opt("body") !is String) return null
        val media = row.opt("media")
        val mediaName = when {
            media == null || media == JSONObject.NULL -> ""
            media is JSONObject -> {
                val name = media.opt("name")
                if (name !is String) return null
                name.trim()
            }
            else -> return null
        }
        val body = row.optString("body")
        if (body.isBlank() && mediaName.isEmpty()) continue
        total++
        // Cap what is STORED, not just what is returned: a
        // hostile 32 MB file of tiny rows must not build an
        // unbounded list before the cap is applied. Rows past
        // the cap are still validated above and counted.
        if (messages.size < ROOM_EXPORT_MAX_MESSAGES) {
            messages.add(
                RoomExportMessage(
                    id = row.optLong("id", 0L),
                    from = from.take(128),
                    body = body.take(8000),
                    createdAt = row.optString("created_at")
                        .take(64),
                    replyTo = row.optLong("reply_to", 0L),
                    mediaName = mediaName.take(255),
                    bodyTruncated = body.length > 8000,
                    mediaMime = (media as? JSONObject)
                        ?.optString("mime").orEmpty().take(128),
                    mediaSize = (media as? JSONObject)
                        ?.optLong("size", 0L)?.coerceAtLeast(0L)
                        ?: 0L
                )
            )
        }
    }
    return finishRoomExport(slug, title, messages, total)
}

private fun parseRoomExportMarkdown(lines: List<String>): RoomExport? {
    var room = ""
    var version = 0
    var i = 0
    while (i < lines.size && i < 20) {
        val line = lines[i].trim()
        if (line.isEmpty()) {
            i++
            continue
        }
        val v2 = Regex(
            "^<!-- muse-deck roomchat chat-export v(\\d+)" +
                "(?:\\s+(.*))? -->$"
        ).matchEntire(line)
        val v1 = Regex(
            "^<!-- muse-deck roomchat-export v(\\d+)" +
                "(?:\\s*·.*)? -->$"
        ).matchEntire(line)
        if (v2 != null || v1 != null) {
            val match = v2 ?: v1!!
            version = match.groupValues[1].toIntOrNull() ?: return null
            if (version != if (v2 != null) 2 else 1) return null
            val metaText = if (v2 != null) {
                v2.groupValues.getOrNull(2).orEmpty()
            } else ""
            if (metaText.isNotEmpty()) {
                val meta = try {
                    JSONObject(metaText)
                } catch (_: Exception) {
                    return null
                }
                room = meta.optString("room")
            }
            i++
            break
        }
        if (room.isEmpty() && Regex("^#[ \\t]").containsMatchIn(lines[i])) {
            room = lines[i].replace(Regex("^#[ \\t]*"), "").trim()
            i++
            continue
        }
        return null
    }
    if (version == 0) return null
    val rest = lines.drop(i)
    if (rest.all { it.isBlank() }) {
        return finishRoomExport("", room, emptyList())
    }
    val messages = mutableListOf<RoomExportMessage>()
    var total = 0
    if (version == 2) {
        var idx = 0
        while (idx < rest.size) {
            if (rest[idx].isBlank()) {
                idx++
                continue
            }
            val head = Regex("^\\s{0,3}<!-- muse-deck-msg (.*) -->\\s*$")
                .matchEntire(rest[idx]) ?: return null
            val meta = try {
                JSONObject(head.groupValues[1])
            } catch (_: Exception) {
                return null
            }
            val from = meta.optString("from")
            if (from.isBlank()) return null
            val mediaName = meta.optString("mediaName")
            val mediaLabel = meta.optString("mediaLabel")
            val quoteLabel = meta.optString("quoteLabel")
            val block = mutableListOf<String>()
            idx++
            while (idx < rest.size &&
                !Regex("^\\s{0,3}<!-- /muse-deck-msg -->\\s*$")
                    .matches(rest[idx])
            ) {
                block.add(rest[idx])
                idx++
            }
            if (idx >= rest.size) return null
            idx++
            var pos = 0
            if (block.getOrNull(pos)?.startsWith("**") == true) pos++
            // Desktop v2 quote line sits between header and
            // media label; skipping it keeps the body exact
            // (the quote travels in reply_to, not the body).
            if (quoteLabel.isNotEmpty() &&
                block.getOrNull(pos) == quoteLabel
            ) {
                pos++
            }
            if (mediaLabel.isNotEmpty() &&
                block.getOrNull(pos) == mediaLabel
            ) {
                pos++
            }
            if (block.getOrNull(pos) == "") pos++
            val body = block.drop(pos).joinToString("\n") { line ->
                line.removePrefix("<!-- muse-deck-esc -->")
            }
            total++
            if (messages.size < ROOM_EXPORT_MAX_MESSAGES) {
                messages.add(
                    RoomExportMessage(
                        id = meta.optLong("id", 0L)
                            .coerceAtLeast(0L),
                        from = from.take(128),
                        body = body.take(8000),
                        createdAt = meta.optString("created_at")
                            .take(64),
                        replyTo = meta.optLong("reply_to", 0L)
                            .coerceAtLeast(0L),
                        mediaName = mediaName.take(255),
                        bodyTruncated = body.length > 8000,
                        mediaMime = meta.optString("mediaMime")
                            .take(128),
                        mediaSize = meta.optLong("mediaSize", 0L)
                            .coerceAtLeast(0L)
                    )
                )
            }
        }
        if (messages.isEmpty()) return null
    } else {
        // v1: "**name** · time" heads, raw body, trailing
        // paperclip line is media only as the last line.
        var from: String? = null
        var createdAt = ""
        val bodyLines = mutableListOf<String>()
        fun flush() {
            val sender = from ?: return
            var mediaName = ""
            val linesCopy = bodyLines.toMutableList()
            while (linesCopy.isNotEmpty() &&
                linesCopy.first().isBlank()
            ) {
                linesCopy.removeAt(0)
            }
            while (linesCopy.isNotEmpty() &&
                linesCopy.last().isBlank()
            ) {
                linesCopy.removeAt(linesCopy.lastIndex)
            }
            val last = linesCopy.lastOrNull()
            val paperclip = last?.let {
                Regex("^📎\\s+(.+)\\s+\\([^)]*\\)$").matchEntire(it)
            }
            if (paperclip != null) {
                mediaName = paperclip.groupValues[1].trim()
                linesCopy.removeAt(linesCopy.lastIndex)
                while (linesCopy.isNotEmpty() &&
                    linesCopy.last().isBlank()
                ) {
                    linesCopy.removeAt(linesCopy.lastIndex)
                }
            }
            val body = linesCopy.joinToString("\n").trim('\n')
            if (body.isNotBlank() || mediaName.isNotEmpty()) {
                total++
                if (messages.size < ROOM_EXPORT_MAX_MESSAGES) {
                    messages.add(
                        RoomExportMessage(
                            id = 0L, from = sender.take(128),
                            body = body.take(8000),
                            createdAt = createdAt.take(64),
                            replyTo = 0L,
                            mediaName = mediaName.take(255),
                            bodyTruncated = body.length > 8000
                        )
                    )
                }
            }
            bodyLines.clear()
        }
        // Date-shaped tail required: an ordinary bold-dot body
        // line ("**Penting** · bukan pengirim") stays body.
        val headRe = Regex(
            "^\\s{0,3}\\*\\*([^*]{1,64})\\*\\*[ \\t]*·[ \\t]*(.*)$"
        )
        for (line in rest) {
            val head = headRe.matchEntire(line)
            val tail = head?.groupValues?.get(2)?.trim().orEmpty()
            val isHead = head != null &&
                head.groupValues[1].isNotBlank() &&
                (tail.isEmpty() ||
                    Regex("^\\d{4}-\\d{2}-\\d{2}([T ].*)?$")
                        .matches(tail))
            if (isHead && head != null) {
                flush()
                from = head.groupValues[1].trim()
                createdAt = tail
            } else if (from != null) {
                bodyLines.add(line)
            } else if (line.isNotBlank()) {
                return null
            }
        }
        flush()
        if (messages.isEmpty()) return null
    }
    return finishRoomExport("", room.take(256), messages, total)
}

/**
 * Body re-posted on import. Import posts as the importing
 * member (the server cannot post as someone else), so the
 * original sender/time stay visible in the text and a missing
 * attachment is named, never silently dropped.
 */
fun importMessageBody(
    message: RoomExportMessage,
    indonesian: Boolean
): String {
    val head = StringBuilder()
    head.append(if (indonesian) "[Impor] " else "[Imported] ")
        .append(message.from)
    if (message.createdAt.isNotBlank()) {
        head.append(" · ")
            .append(message.createdAt.take(16).replace('T', ' '))
    }
    val out = StringBuilder(head)
    if (message.replyTo > 0) {
        out.append("\n↩ ").append(
            if (indonesian) {
                "balasan untuk pesan #${message.replyTo}"
            } else {
                "reply to message #${message.replyTo}"
            }
        )
    }
    if (message.body.isNotBlank()) {
        out.append("\n").append(message.body.trim())
    }
    if (message.mediaName.isNotEmpty()) {
        out.append("\n📎 ").append(message.mediaName)
        if (message.mediaSize > 0) {
            out.append(" (")
                .append(
                    listOf(
                        message.mediaMime,
                        formatMediaBytes(message.mediaSize)
                    ).filter { it.isNotEmpty() }
                        .joinToString(", ")
                )
                .append(")")
        }
        out.append(
            if (indonesian) {
                " (lampiran tidak ikut terimpor)"
            } else {
                " (attachment not imported)"
            }
        )
    }
    return out.toString()
}

/**
 * Deterministic client_id for an imported message, so
 * importing the same file twice dedupes on the server
 * (roomchat_post client_id) instead of doubling the room.
 */
fun importClientId(
    slug: String,
    message: RoomExportMessage,
    occurrence: Int = 0
): String {
    var seed = slug + "\n" + message.id + "\n" + message.from +
        "\n" + message.createdAt + "\n" + message.body +
        "\n" + message.mediaName + "\n" + message.replyTo
    // Identical legit messages in one file (same sender/time/
    // body, Markdown exports carry no id) must stay distinct,
    // while re-importing the same file in the same order still
    // dedupes: occurrence is the position among identical
    // messages. Occurrence 0 keeps the historical seed, so a
    // file imported by an older build still dedupes.
    if (occurrence > 0) seed += "\n#" + occurrence
    return "import-" + sha256Hex(seed.toByteArray(Charsets.UTF_8))
        .take(32)
}

/**
 * Short human preview of an import file for the confirm dialog:
 * the first few messages (sender + one-line body excerpt, or
 * the attachment name), so the user sees WHAT will be re-posted
 * before agreeing — never just a count.
 */
fun roomImportPreview(
    messages: List<RoomExportMessage>,
    indonesian: Boolean,
    maxShown: Int = 3
): String {
    if (messages.isEmpty()) return ""
    val lines = mutableListOf(
        if (indonesian) "Pratinjau:" else "Preview:"
    )
    for (message in messages.take(maxShown)) {
        val excerpt = message.body
            .replace(Regex("\\s+"), " ").trim()
            .let { if (it.length > 120) it.take(120) + "…" else it }
        val what = when {
            excerpt.isNotEmpty() -> excerpt
            message.mediaName.isNotEmpty() ->
                "📎 " + message.mediaName
            else -> if (indonesian) "(kosong)" else "(empty)"
        }
        lines.add("• ${message.from}: $what")
    }
    val rest = messages.size - minOf(maxShown, messages.size)
    if (rest > 0) {
        lines.add(
            if (indonesian) {
                "…dan $rest pesan lain."
            } else {
                "…and $rest more message(s)."
            }
        )
    }
    return lines.joinToString("\n")
}

/**
 * Mime to hand an external viewer. A generic-file PNG often
 * carries application/octet-stream, which no gallery app
 * claims; the extension names the real type.
 */
fun effectiveMediaMime(mime: String, name: String): String {
    val m = mime.trim().lowercase(Locale.US)
    if (m.isNotEmpty() && m != "application/octet-stream") return m
    return when (
        name.substringAfterLast('.', "").lowercase(Locale.US)
    ) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "ogg", "opus" -> "audio/ogg"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "txt", "md", "log" -> "text/plain"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }
}

/**
 * Status aktivasi AI peran di room. Aktivasi adalah fakta
 * persisten (setup pernah terkirim / agen pernah membalas),
 * BUKAN presence sesaat: standby yang kedaluwarsa atau agen
 * offline tidak boleh tampil "belum aktif" lagi sesudah user
 * keluar-masuk room. Presence hanya detail kecepatan balas.
 */
enum class AiActivation {
    NOT_ASSIGNED, NOT_ACTIVATED, MEMBER_NO_SETUP,
    ACTIVE_READY, ACTIVE_POLLING, ACTIVE_OFFLINE
}

fun aiActivationStatus(
    assigned: Boolean,
    memberExists: Boolean,
    presence: MemberPresence?,
    persistedActivated: Boolean,
    hasReplied: Boolean
): AiActivation {
    if (!assigned) return AiActivation.NOT_ASSIGNED
    val activated = persistedActivated || hasReplied ||
        presence == MemberPresence.READY ||
        presence == MemberPresence.POLLING
    return when {
        activated && presence == MemberPresence.READY ->
            AiActivation.ACTIVE_READY
        activated && presence == MemberPresence.POLLING ->
            AiActivation.ACTIVE_POLLING
        activated -> AiActivation.ACTIVE_OFFLINE
        memberExists -> AiActivation.MEMBER_NO_SETUP
        else -> AiActivation.NOT_ACTIVATED
    }
}

/**
 * Kebijakan scroll daftar pesan room (murni, tanpa view).
 *
 * Bug drama20: masuk room kadang terlempar ke pesan lama.
 * Penyebabnya scroll-to-bottom diposting sebelum layout daftar
 * pesan selesai, dan rebuild bubble meruntuhkan posisi baca.
 * Aturannya sekarang eksplisit dan dites:
 * - muat pertama / kirim pesan sendiri: selalu ke pesan terbaru;
 * - pesan baru masuk saat pembaca sudah dekat bawah: ikut turun;
 * - pembaca sedang di atas: posisi dipertahankan, tombol
 *   lompat-ke-bawah yang muncul, bukan posisinya yang ditarik.
 */
fun chatDistanceFromBottom(
    scrollY: Int,
    viewportHeight: Int,
    contentHeight: Int
): Int = (contentHeight - (scrollY + viewportHeight))
    .coerceAtLeast(0)

fun chatNearBottom(
    scrollY: Int,
    viewportHeight: Int,
    contentHeight: Int,
    thresholdPx: Int
): Boolean = chatDistanceFromBottom(
    scrollY, viewportHeight, contentHeight
) <= thresholdPx

fun chatShouldStickToBottom(
    pendingInitialScroll: Boolean,
    forceBottomOnce: Boolean,
    wasNearBottom: Boolean
): Boolean = pendingInitialScroll || forceBottomOnce || wasNearBottom

fun chatShowJumpToBottom(
    scrollY: Int,
    viewportHeight: Int,
    contentHeight: Int,
    thresholdPx: Int
): Boolean = chatDistanceFromBottom(
    scrollY, viewportHeight, contentHeight
) > thresholdPx

/**
 * Posisi scroll sesudah daftar pesan dibangun ulang: menempel
 * ke bawah bila stick, selain itu posisi baca sebelumnya
 * dipertahankan (dijepit ke rentang yang sah).
 */
fun chatRestoredScrollY(
    previousScrollY: Int,
    viewportHeight: Int,
    contentHeight: Int,
    stickToBottom: Boolean
): Int {
    val maxY = (contentHeight - viewportHeight).coerceAtLeast(0)
    return if (stickToBottom) maxY
    else previousScrollY.coerceIn(0, maxY)
}
