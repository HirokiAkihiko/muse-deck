package com.musedeck.app

/**
 * Penugasan akun ke peran tim drama: satu akun hanya memegang
 * satu peran. Memilih akun yang sudah memegang peran lain
 * memindahkannya (peran lama jadi belum ditugaskan), bukan
 * menggandakan akun yang sama ke dua peran diam-diam.
 *
 * Mengembalikan peta penugasan baru + key peran asal kalau
 * akunnya dipindah dari peran lain (null kalau tidak pindah).
 */
fun moveRoleAssignment(
    assignments: Map<String, String>,
    roleKey: String,
    accountId: String?
): Pair<Map<String, String>, String?> {
    val next = assignments.toMutableMap()
    var movedFrom: String? = null
    if (accountId != null) {
        for ((key, value) in assignments) {
            if (key != roleKey && value == accountId) {
                next.remove(key)
                movedFrom = key
            }
        }
        next[roleKey] = accountId
    } else {
        next.remove(roleKey)
    }
    return next to movedFrom
}

/**
 * Aktivasi AI peran terikat ke akun yang menerima setup.
 * Nilai lama (timestamp polos, sebelum ikatan akun ada) hanya
 * dihitung untuk akun yang sedang ditugaskan saat pertama
 * dibaca sesudah update, lalu ditingkatkan jadi terikat akun;
 * mengganti akun peran menghapus aktivasi lama di picker,
 * jadi akun baru tidak pernah tampil Aktif dari setup akun lama.
 */
fun aiActivationBelongsToAccount(
    storedAccountId: String?,
    legacyUnbound: Boolean,
    currentAccountId: String?
): Boolean {
    if (currentAccountId.isNullOrBlank()) return false
    return storedAccountId == currentAccountId ||
        (legacyUnbound && storedAccountId.isNullOrBlank())
}
