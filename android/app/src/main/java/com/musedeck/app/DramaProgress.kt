package com.musedeck.app

import org.json.JSONObject

/**
 * Progres episode + status kerja peran Tim Drama (drama8).
 * Fungsi murni supaya bisa dites: papan tahap lokal, tugas
 * room Supabase, dan pending mention yang persisten.
 *
 * Tahap: 0=belum, 1=proses, 2=selesai. Status tugas server:
 * open/doing/blocked/done (blocked dihitung proses).
 */
val EPISODE_STAGES = listOf(
    "Brief", "Naskah", "Adegan", "Audio",
    "Thumbnail", "QC", "Approve Director", "Upload"
)

/** Judul tugas room untuk satu tahap, mis. "🎬 Episode · Naskah". */
fun episodeTaskTitle(stage: String): String = "🎬 Episode · $stage"

fun stageFromTaskTitle(title: String): String? {
    val prefix = "🎬 Episode · "
    if (!title.startsWith(prefix)) return null
    val stage = title.removePrefix(prefix).trim()
    return stage.takeIf { it in EPISODE_STAGES }
}

fun stageToTaskStatus(state: Int): String = when (state) {
    1 -> "doing"
    2 -> "done"
    else -> "open"
}

fun taskStatusToStage(status: String): Int = when (status) {
    "doing", "blocked" -> 1
    "done" -> 2
    else -> 0
}

data class EpisodeProgress(
    val done: Int,
    val total: Int,
    val percent: Int,
    /** Tahap proses pertama, atau belum pertama; null = semua selesai. */
    val currentStage: String?
)

fun episodeProgress(states: Map<String, Int>): EpisodeProgress {
    val done = EPISODE_STAGES.count { states[it] == 2 }
    val current = EPISODE_STAGES.firstOrNull { states[it] == 1 }
        ?: EPISODE_STAGES.firstOrNull { (states[it] ?: 0) != 2 }
    return EpisodeProgress(
        done = done,
        total = EPISODE_STAGES.size,
        percent = if (EPISODE_STAGES.isEmpty()) 0
        else done * 100 / EPISODE_STAGES.size,
        currentStage = current
    )
}

/**
 * Gabung papan lokal dengan tugas episode di room: tugas
 * server menang untuk tahap yang ada tugasnya (terlihat
 * semua anggota), tahap tanpa tugas ikut papan lokal.
 */
fun mergedStageStates(
    local: Map<String, Int>,
    taskTitlesStatuses: List<Pair<String, String>>
): Map<String, Int> {
    val merged = local.toMutableMap()
    for ((title, status) in taskTitlesStatuses) {
        val stage = stageFromTaskTitle(title) ?: continue
        merged[stage] = taskStatusToStage(status)
    }
    return merged
}

// ---------- status kerja peran ----------

enum class RoleWork {
    WORKING,   // ⏳ dimention, belum balas, < 10 menit
    LATE,      // ⚠ dimention, belum balas >= 10 menit
    REPLIED,   // ✅ baru balas (ada balasan terakhir)
    READY,     // ● standby siap balas
    POLLING,   // ◔ cek berkala
    OFFLINE,   // ○ aktif tapi offline / belum aktif
    NOT_MEMBER // belum jadi anggota room
}

const val ROLE_LATE_AFTER_MS = 10 * 60 * 1000L

fun roleWorkStatus(
    pendingSinceMs: Long?,
    lastReplyMs: Long?,
    presence: MemberPresence?,
    memberExists: Boolean,
    nowMs: Long
): RoleWork {
    if (pendingSinceMs != null &&
        (lastReplyMs == null || lastReplyMs < pendingSinceMs)
    ) {
        return if (nowMs - pendingSinceMs >= ROLE_LATE_AFTER_MS) {
            RoleWork.LATE
        } else {
            RoleWork.WORKING
        }
    }
    if (!memberExists) return RoleWork.NOT_MEMBER
    if (lastReplyMs != null) return RoleWork.REPLIED
    return when (presence) {
        MemberPresence.READY -> RoleWork.READY
        MemberPresence.POLLING, MemberPresence.LISTENING ->
            RoleWork.POLLING
        else -> RoleWork.OFFLINE
    }
}

// ---------- pending mention persisten ----------

/** Satu panggilan Director yang belum dibalas peran. */
data class PendingWork(val sinceMs: Long, val baselineId: Long)

fun pendingWorkToJson(map: Map<String, PendingWork>): String {
    val obj = JSONObject()
    for ((key, work) in map) {
        obj.put(
            key,
            JSONObject()
                .put("since", work.sinceMs)
                .put("baseline", work.baselineId)
        )
    }
    return obj.toString()
}

fun pendingWorkFromJson(raw: String?): MutableMap<String, PendingWork> {
    val out = mutableMapOf<String, PendingWork>()
    if (raw.isNullOrBlank()) return out
    return try {
        val obj = JSONObject(raw)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.optJSONObject(key) ?: continue
            val since = value.optLong("since", 0L)
            if (since <= 0L) continue
            out[key] = PendingWork(since, value.optLong("baseline", 0L))
        }
        out
    } catch (_: Exception) {
        mutableMapOf()
    }
}

/** Kunci pending per room+peran, mis. "drama-abc|Manager". */
fun pendingWorkKey(roomSlug: String, roleShort: String): String =
    "$roomSlug|$roleShort"
