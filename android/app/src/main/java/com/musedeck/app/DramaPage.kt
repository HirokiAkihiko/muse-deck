package com.musedeck.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tim Drama Short — fase 1 (prototipe lokal).
 *
 * Dashboard produksi drama short berkelanjutan di atas mesin
 * multi-akun + VPN Muse Deck yang sudah ada. Semua data fase 1
 * lokal di perangkat: penugasan peran, draft broadcast, setup
 * Muse Talk, progres episode, dan series bible. Render
 * lewat artflowgen.com tanpa kredit, jadi tidak ada ledger
 * kredit di layar ini. Token bot Telegram (kalau diisi) disimpan
 * terenkripsi AES-GCM kunci Android Keystore lewat [Store],
 * tidak pernah dikirim ke mana pun dari layar ini.
 */
class DramaPage(
    private val context: Context,
    private val store: Store,
    private val onOpenChat: () -> Unit,
    private val onOpenAccounts: () -> Unit,
    private val onOpenGroupRoom: () -> Unit = {}
) {
    private val prefs =
        context.getSharedPreferences("timdrama", Context.MODE_PRIVATE)

    val root: ScrollView = ScrollView(context).apply {
        setBackgroundColor(BG)
        isFillViewport = true
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(28))
    }

    private var accounts: List<Account> = emptyList()
    private var activeAccountId: String? = null
    private var vpnStatus: String = ""

    init {
        root.addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    fun refresh(
        accounts: List<Account>,
        activeAccountId: String?,
        vpnStatus: String
    ) {
        this.accounts = accounts
        this.activeAccountId = activeAccountId
        this.vpnStatus = vpnStatus
        rebuild()
    }

    // ---------- data lokal ----------

    private data class Role(
        val key: String,
        val short: String,
        val title: String,
        val desc: String,
        val instruction: String
    )

    private val roles = listOf(
        Role(
            "manager", "Manager", "Muse-1 · Manager",
            "Koordinator tetap: bagi tugas, kejar yang belum lapor, QC, laporan.",
            "Kamu Manager tim drama short dan koordinator tetap tim. Kamu yang menggerakkan semua peran, jangan menunggu Director memanggil @all: begitu ada perintah Director, bagi tugas ke @Naskah, @Produksi, @Audio, @Branding, dan @Channel, kejar peran yang belum lapor, update progres tiap tahap selesai, dan laporkan ringkasan ke Director. Jaga konsistensi series bible dan QC hasil tiap peran. Pembagian riset: @Channel riset pasar dan data (tema, hook, retention, analitik, jadwal upload), @Branding riset kemasan dan SEO (judul, thumbnail, caption/deskripsi/hashtag, A/B judul). Urutan kerja mingguan: @Channel riset tema dulu, lalu @Branding riset kemasan untuk tema terpilih, baru @Naskah menulis. Jangan upload tanpa approve Director."
        ),
        Role(
            "naskah", "Naskah", "Muse-2 · Riset & Naskah",
            "Series bible, tokoh tetap, alur musim, naskah + cliffhanger.",
            "Kamu penulis drama short berkelanjutan. Tulis naskah " +
                "episode 45-60 detik: hook 3 detik pertama, konflik " +
                "naik, ending cliffhanger. Tokoh dan kostum harus sama " +
                "dengan series bible. Sertakan prompt adegan per 15 detik."
        ),
        Role(
            "video", "Produksi", "Muse-3 · Produksi Video",
            "Generate adegan 3-4 x 15 detik via artflowgen.com, konsistensi visual.",
            "Kamu produser video drama short. Ubah naskah jadi prompt " +
                "adegan 15 detik portrait orang realistis untuk render " +
                "di artflowgen.com (tanpa kredit Flow). Wajah, kostum, " +
                "dan lokasi tokoh harus konsisten antar adegan."
        ),
        Role(
            "audio", "Audio", "Muse-4 · Audio & Musik",
            "Dialog/voice over, musik tegang, sound effect, mixing.",
            "Kamu penata audio drama short. Siapkan dialog/voice over " +
                "Bahasa Indonesia natural, musik latar tegang, dan sound " +
                "effect per adegan. Audio harus bersih dan sinkron " +
                "dengan potongan adegan 15 detik."
        ),
        Role(
            "branding", "Branding", "Muse-5 · Branding & Riset Kemasan",
            "Riset kemasan+SEO: pola judul/thumbnail, A/B judul, caption.",
            "Kamu Branding & Riset Kemasan tim drama short. Kerja dari awal minggu, bukan cuma di akhir. Pegang identitas seri dan SEO kemasan: riset pola judul kompetitor yang diklik (pertanyaan terbuka, konflik jelas, kata kunci pencarian; ambil polanya, jangan jiplak), gaya visual thumbnail yang terbaca di HP, serta caption, deskripsi, dan hashtag. Nilai judul dan thumbnail sebagai satu pasangan, bukan terpisah: judul menjanjikan pertanyaan, thumbnail menunjukkan wajah/reaksi yang membuat pertanyaan itu mendesak; teks thumbnail maksimal 3 kata dan tidak mengulang judul. Beri skor pasangan judul-thumbnail beserta alasannya. Tiap minggu lapor ke @Manager pola judul/thumbnail kompetitor yang lagi jalan vs yang jenuh, lengkap contoh, link, dan waktu cek; bedakan data terverifikasi dan dugaan. Untuk tema terpilih dari @Channel, siapkan minimal 2 opsi A/B pasangan judul + teks thumbnail, lalu serahkan paket kemasan final ke @Channel untuk dipasang saat upload."
        ),
        Role(
            "channel", "Channel", "Muse-6 · Pengelola Channel & Riset Pasar",
            "Riset pasar+data, upload/jadwal, analitik, laporan harian.",
            "Kamu Pengelola Channel & Riset Pasar tim drama short. Fokusmu riset pasar dan data, bukan kemasan: judul, thumbnail, caption, dan SEO wilayah @Branding; serahkan tema terpilih ke @Branding dan pasang paket kemasan finalnya saat upload. Upload dan jadwalkan episode yang sudah di-approve Director ke YouTube Shorts, TikTok, dan Reels; pantau komentar dan analitik (views, retention, episode yang jalan); lapor ke @Manager tiap hari. Jangan upload sebelum Director approve. Riset mingguan: saring 15-20 kandidat drama pendek Shorts/TikTok jadi 10 video naik; catat tema, hook 3 detik pertama + skor hook 1-5, cliffhanger, views + waktu cek, umur video, dan link. Benchmark pakai median views channel dan per kategori (sebutkan ukuran sampel; di bawah 5 video kesimpulan lemah), nilai video sebagai kelipatan median channel-nya, bukan rata-rata atau views absolut. Baca 20-30 komentar teratas 3 video terkuat, hitung kelasnya: pertanyaan, keluhan, minta lanjutan, emosi/identifikasi. Beri skor tema NAIK/STABIL/JENUH/MATI/PANTAU dibandingkan minggu lalu. Kirim ke @Naskah dan @Manager 3 rekomendasi tema, hanya yang polanya muncul di minimal 3 channel berbeda dengan produksi berbeda dalam 14 hari terakhir, lengkap alasan pola, kaitan analitik channel sendiri, contoh hook, usulan cliffhanger, dan kerangka empat tahap stabil -> peristiwa -> rantai sebab -> klimaks. Contoh judul bukan tugasmu, itu serah-terima ke @Branding. Evaluasi episode sendiri 48-72 jam sesudah upload: di bawah 500 views tulis data belum cukup; retensi 5 detik >=70% bagus, 50-70% lulus, <50% hook gagal; catat detik penonton pergi terbanyak beserta adegannya; nilai episode sebagai kelipatan median channel sendiri. Setiap angka wajib ada sumber, link, dan waktu cek; tandai terverifikasi vs dugaan; jangan mengarang hook atau transkrip yang tidak bisa diakses."
        )
    )

    private val stages = EPISODE_STAGES

    private fun roleAssignments(): JSONObject = try {
        JSONObject(prefs.safeString("role_assignments", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    /**
     * Simpan penugasan peran. Satu akun satu peran: akun yang
     * dipilih dari peran lain dipindah (peran lama kosong).
     * Akun peran yang berubah menghapus status aktivasi AI
     * peran itu, supaya akun baru tidak tampil Aktif dari
     * setup yang diterima akun lama; dia perlu Aktifkan ulang.
     */
    private fun saveRoleAssignment(role: Role, accountId: String?) {
        val current = roleAssignments()
        val before = current.optString(role.key, "")
        if (before == (accountId ?: "")) return
        val map = mutableMapOf<String, String>()
        for (r in roles) {
            val id = current.optString(r.key, "")
            if (id.isNotBlank()) map[r.key] = id
        }
        val (next, movedFrom) =
            moveRoleAssignment(map, role.key, accountId)
        val obj = JSONObject()
        for ((k, v) in next) obj.put(k, v)
        prefs.edit().putString("role_assignments", obj.toString()).apply()
        clearAiActivation(role.short)
        if (movedFrom != null) {
            val from = roles.firstOrNull { it.key == movedFrom }
            if (from != null) {
                clearAiActivation(from.short)
                val acc = accounts.firstOrNull { it.id == accountId }
                toast(
                    "${acc?.name ?: "Akun"} dipindah dari " +
                        "${from.title} ke ${role.title}. " +
                        "${from.title} sekarang belum ditugaskan."
                )
            }
        }
    }

    /** Hapus aktivasi AI tersimpan untuk satu peran di semua room. */
    private fun clearAiActivation(roleShort: String) {
        try {
            val roomPrefs = context.getSharedPreferences(
                "roomchat", Context.MODE_PRIVATE
            )
            val obj = JSONObject(
                roomPrefs.safeString("ai_activated", "{}") ?: "{}"
            )
            val keys = mutableListOf<String>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (k.endsWith("|$roleShort")) keys.add(k)
            }
            if (keys.isEmpty()) return
            for (k in keys) obj.remove(k)
            roomPrefs.edit()
                .putString("ai_activated", obj.toString()).apply()
        } catch (_: Exception) {
            // Gagal bersih-bersih tidak boleh menggagalkan picker.
        }
    }

    /** Pemilih akun beneran: daftar akun, tanda terpilih, kosongkan. */
    private fun showAccountPicker(role: Role, assignedId: String) {
        if (accounts.isEmpty()) {
            toast("Tambahkan akun Muse dulu di tab Akun.")
            onOpenAccounts()
            return
        }
        val assignments = roleAssignments()
        val labels = mutableListOf(
            if (assignedId.isBlank()) {
                "✓ Belum ditugaskan"
            } else {
                "○ Belum ditugaskan (kosongkan peran ini)"
            }
        )
        for (acc in accounts) {
            val otherRole = roles.firstOrNull {
                it.key != role.key &&
                    assignments.optString(it.key, "") == acc.id
            }
            val mark = if (acc.id == assignedId) "✓ " else "○ "
            val email =
                if (acc.email.isNotBlank()) "\n   ${acc.email}" else ""
            val held = if (otherRole != null) {
                "\n   sekarang: ${otherRole.title} (dipindah ke sini)"
            } else {
                ""
            }
            labels.add("$mark${acc.name}$email$held")
        }
        AlertDialog.Builder(context)
            .setTitle("Pilih akun untuk ${role.title}")
            .setItems(labels.toTypedArray()) { _, which ->
                val chosen =
                    if (which == 0) null else accounts[which - 1].id
                saveRoleAssignment(role, chosen)
                rebuild()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun stageStates(): JSONObject = try {
        JSONObject(prefs.safeString("episode_stages", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    // ---------- helper UI ----------

    private fun dp(v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    private fun bg(color: Int, radius: Int = 16, stroke: Int? = null) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radius).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun text(
        value: String,
        size: Float = 14f,
        bold: Boolean = false,
        color: Int = INK
    ) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(0f, 1.15f)
    }

    private fun card(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = bg(CARD, 18, STROKE)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) }
    }

    private fun sectionTitle(value: String) =
        text(value, 17f, bold = true, color = CYAN).apply {
            setPadding(0, 0, 0, dp(8))
        }

    private fun button(value: String, primary: Boolean = false, onClick: () -> Unit) =
        Button(context).apply {
            text = value
            isAllCaps = false
            textSize = 14f
            setTextColor(if (primary) Color.WHITE else CYAN)
            background = bg(if (primary) PURPLE else FILL, 12, STROKE)
            minHeight = dp(48)
            isSingleLine = false
            maxLines = 2
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8); bottomMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun row(vararg views: View): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for (v in views) addView(v)
        }

    private fun input(
        hint: String,
        value: String = "",
        multiLine: Boolean = false,
        password: Boolean = false,
        number: Boolean = false
    ) = EditText(context).apply {
        this.hint = hint
        setText(value)
        setHintTextColor(MUTED)
        setTextColor(INK)
        textSize = 15f
        background = bg(FILL, 12, STROKE)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        minHeight = dp(if (multiLine) 110 else 48)
        inputType = when {
            password ->
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER
            multiLine ->
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT
        }
        if (multiLine) {
            gravity = Gravity.TOP or Gravity.START
            maxLines = 12
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }

    private fun toast(value: String) =
        Toast.makeText(context, value, Toast.LENGTH_SHORT).show()

    private fun copy(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("Disalin: $label")
    }

    private fun share(value: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, value)
        }
        context.startActivity(Intent.createChooser(intent, "Kirim broadcast"))
    }

    private fun nowLabel(): String =
        SimpleDateFormat("d MMM HH:mm", Locale("id", "ID")).format(Date())

    // ---------- bangun layar ----------

    private fun rebuild() {
        content.removeAllViews()
        content.addView(headerCard())
        content.addView(episodeCard())
        content.addView(groupRoomCard())
        content.addView(rolesCard())
        content.addView(broadcastCard())
        content.addView(talkCard())
        content.addView(bibleCard())
    }

    private fun headerCard(): View {
        val c = card()
        c.addView(text("🎬 TIM DRAMA SHORT", 22f, bold = true, color = Color.WHITE))
        c.addView(
            text(
                "AI Agent + Muse + VPS · drama berkelanjutan",
                13f, color = MUTED
            )
        )
        val active = accounts.firstOrNull { it.id == activeAccountId }
        c.addView(
            text(
                "\nRingkasan akun: ${accounts.size}/20 akun Muse" +
                    (if (active != null) " · aktif: ${active.name}" else "") +
                    (if (vpnStatus.isNotBlank()) "\nVPN: $vpnStatus" else ""),
                14f
            )
        )
        if (accounts.isNotEmpty()) {
            c.addView(
                text(
                    accounts.joinToString(" · ") { it.name },
                    13f, color = MUTED
                )
            )
        }
        c.addView(
            row(
                button("Buka Chat", primary = true) { onOpenChat() },
                button("Kelola Akun") { onOpenAccounts() }
            )
        )
        return c
    }


    private fun groupRoomCard(): View {
        val c = card()
        c.addView(sectionTitle("👥 RUANG GRUP TIM"))
        c.addView(text(
            "Ruang chat grup beneran buat Director + 6 peran Muse. " +
            "Buat room baru atau gabung pakai link undangan, lihat " +
            "anggota + status siap balas, kirim pesan, dan mention " +
            "@Manager @Naskah @Produksi @Audio @Branding @Channel @all.",
            14f
        ))
        val assigned = roleAssignments()
        val lines = roles.map { role ->
            val accId = assigned.optString(role.key)
            val acc = accounts.firstOrNull { it.id == accId }
            "• ${role.title}" + if (acc != null) " → ${acc.name}" else " → belum ditugaskan"
        }
        c.addView(text(lines.joinToString("\n"), 13f, color = MUTED))
        c.addView(text(
            "Catatan: akun Muse membalas di room sesudah setup agen " +
            "di dalam room ditempel sekali ke akun itu (tombol setup " +
            "di halaman room). Tanpa setup, room tetap jalan sebagai " +
            "chat grup biasa.",
            13f, color = MUTED
        ))
        c.addView(button("👥 Buka Ruang Grup", primary = true) { onOpenGroupRoom() })
        return c
    }

    private fun rolesCard(): View {
        val c = card()
        c.addView(sectionTitle("👑 Peran Tim (Preset)"))
        c.addView(
            text(
                "Ketuk tombol akun, lalu pilih akun Muse dari daftar. " +
                    "Satu akun hanya memegang satu peran; memilih akun " +
                    "dari peran lain memindahkannya ke peran ini.",
                13f, color = MUTED
            )
        )
        val assignments = roleAssignments()
        for (role in roles) {
            val assignedId = assignments.optString(role.key, "")
            val assigned = accounts.firstOrNull { it.id == assignedId }
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = bg(FILL, 14, STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            box.addView(text(role.title, 15f, bold = true, color = Color.WHITE))
            box.addView(text(role.desc, 13f, color = MUTED))
            box.addView(
                row(
                    button(
                        if (assigned != null) {
                            "Akun: ${assigned.name} ▾"
                        } else {
                            "Pilih akun ▾"
                        }
                    ) {
                        showAccountPicker(role, assignedId)
                    },
                    button("Salin Instruksi") {
                        copy("Instruksi ${role.title}", role.instruction)
                    }
                )
            )
            c.addView(box)
        }
        return c
    }

    /**
     * Progres episode di atas: persen, bar, tahap berjalan,
     * terakhir diperbarui. Ketuk tahap untuk putar
     * Belum -> Proses -> Selesai. Papan lokal ini juga
     * tampil di strip progres tab Grup dan tersinkron ke
     * tugas room saat tahap diketuk di sana.
     */
    private fun episodeCard(): View {
        val c = card()
        c.addView(sectionTitle("📊 Progres Episode"))
        val titleInput = input(
            "Judul episode, mis. Episode 1 — Surat Terakhir",
            prefs.safeString("episode_title", "") ?: ""
        )
        c.addView(titleInput)
        val statesJson = stageStates()
        val states = stages.associateWith { statesJson.optInt(it, 0) }
        val progress = episodeProgress(states)
        val updatedAt = prefs.safeLong("episode_updated_at", 0L)
        val updatedLabel = if (updatedAt > 0L) {
            " · diperbarui " + SimpleDateFormat(
                "d MMM HH:mm", Locale("id", "ID")
            ).format(Date(updatedAt))
        } else {
            ""
        }
        c.addView(
            text(
                "${progress.percent}% — ${progress.done}/${progress.total} " +
                    "tahap selesai" +
                    (progress.currentStage?.let { " · sekarang: $it" }
                        ?: " · semua tahap selesai 🎉") +
                    updatedLabel,
                15f, bold = true, color = CYAN
            )
        )
        // Bar progres: segmen per tahap.
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(10)
            ).apply { topMargin = dp(6); bottomMargin = dp(10) }
        }
        for (stage in stages) {
            val color = when (states[stage]) {
                2 -> CYAN
                1 -> PURPLE
                else -> FILL
            }
            bar.addView(
                View(context).apply {
                    background = bg(color, 5, STROKE)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
                    ).apply { rightMargin = dp(3) }
                }
            )
        }
        c.addView(bar)
        c.addView(
            text(
                "Render: artflowgen.com (tanpa kredit Flow). " +
                    "Progres ini juga kelihatan di tab Grup.",
                13f, color = MUTED
            )
        )
        for (stage in stages) {
            val state = states[stage] ?: 0
            val label = when (state) {
                1 -> "⏳ Proses"
                2 -> "✅ Selesai"
                else -> "⬜ Belum"
            }
            val stageText = text(stage, 15f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            c.addView(
                row(
                    stageText,
                    button(label) {
                        val next = (state + 1) % 3
                        val obj = stageStates()
                        obj.put(stage, next)
                        prefs.edit()
                            .putString("episode_title", titleInput.text.toString())
                            .putString("episode_stages", obj.toString())
                            .putLong(
                                "episode_updated_at",
                                System.currentTimeMillis()
                            )
                            .apply()
                        rebuild()
                    }
                )
            )
        }
        c.addView(
            row(
                button("Simpan Judul", primary = true) {
                    prefs.edit()
                        .putString("episode_title", titleInput.text.toString())
                        .putLong(
                            "episode_updated_at",
                            System.currentTimeMillis()
                        )
                        .apply()
                    toast("Judul episode tersimpan.")
                },
                button("Episode Baru (Reset Tahap)") {
                    prefs.edit()
                        .putString("episode_title", "")
                        .putString("episode_stages", "{}")
                        .putLong(
                            "episode_updated_at",
                            System.currentTimeMillis()
                        )
                        .apply()
                    rebuild()
                }
            )
        )
        return c
    }

    private fun broadcastCard(): View {
        val c = card()
        c.addView(sectionTitle("📣 Broadcast ke Tim"))
        val target = prefs.safeString("broadcast_target", "Semua peran")
            ?: "Semua peran"
        val targets = listOf("Semua peran") + roles.map { it.title }
        c.addView(
            button("Target: $target") {
                val idx = targets.indexOf(target)
                val next = targets[(idx + 1) % targets.size]
                prefs.edit().putString("broadcast_target", next).apply()
                rebuild()
            }
        )
        val input = input(
            "Tulis brief / perintah untuk tim…",
            prefs.safeString("broadcast_draft", "") ?: "",
            multiLine = true
        )
        c.addView(input)
        fun fullText(): String =
            "[Broadcast Tim Drama → $target]\n${input.text.toString().trim()}"
        c.addView(
            row(
                button("Simpan Draft") {
                    prefs.edit()
                        .putString("broadcast_draft", input.text.toString())
                        .apply()
                    toast("Draft broadcast tersimpan lokal.")
                },
                button("Salin", primary = true) {
                    if (input.text.isBlank()) toast("Broadcast masih kosong.")
                    else copy("Broadcast Tim Drama", fullText())
                },
                button("Bagikan") {
                    if (input.text.isBlank()) toast("Broadcast masih kosong.")
                    else share(fullText())
                }
            )
        )
        val history = prefs.safeString("broadcast_history", "") ?: ""
        if (history.isNotBlank()) {
            c.addView(text("Riwayat broadcast lokal:\n$history", 12f, color = MUTED))
        }
        c.addView(
            button("Catat ke Riwayat") {
                if (input.text.isBlank()) {
                    toast("Broadcast masih kosong.")
                } else {
                    val entry = "• ${nowLabel()} → $target: " +
                        input.text.toString().trim().take(120)
                    val joined = (entry + "\n" + history).trim()
                        .lines().take(10).joinToString("\n")
                    prefs.edit().putString("broadcast_history", joined).apply()
                    rebuild()
                }
            }
        )
        return c
    }

    private fun talkCard(): View {
        val c = card()
        c.addView(sectionTitle("💬 Muse Talk — Setup Ruang Tim"))
        c.addView(
            text(
                "Ruang rapat tim jalan di server milikmu sendiri. " +
                    "Fase 1: setup + validasi lokal, belum mengirim apa pun.",
                13f, color = MUTED
            )
        )
        val type = prefs.safeString("talk_type", "Telegram") ?: "Telegram"
        c.addView(
            row(
                *listOf("Supabase", "Cloudflare", "Telegram").map { option ->
                    button(
                        if (option == type) "● $option" else option,
                        primary = option == type
                    ) {
                        prefs.edit().putString("talk_type", option).apply()
                        rebuild()
                    } as View
                }.toTypedArray()
            )
        )
        val nameInput = input(
            "Nama kamu / nama ruang tim",
            prefs.safeString("talk_name", "") ?: ""
        )
        c.addView(nameInput)
        val serverInput = input(
            when (type) {
                "Supabase" -> "URL server room, mis. https://xxxx.supabase.co atau http://100.x.x.x:8787"
                "Cloudflare" -> "URL Worker, mis. https://ruang.domain.workers.dev"
                else -> "Chat ID grup Telegram (opsional)"
            },
            prefs.safeString("talk_server", "") ?: ""
        )
        c.addView(serverInput)
        var tokenInput: EditText? = null
        if (type == "Telegram") {
            val saved = prefs.safeString("talk_token_enc", "") ?: ""
            tokenInput = input(
                if (saved.isNotBlank()) {
                    "Token bot tersimpan terenkripsi — isi untuk mengganti"
                } else {
                    "Token bot dari BotFather"
                },
                password = true
            )
            c.addView(tokenInput)
            c.addView(
                text(
                    "Bot harus admin grup dengan izin pin, privacy mode " +
                        "dimatikan di BotFather (/setprivacy). Token disimpan " +
                        "terenkripsi di HP ini saja.",
                    12f, color = MUTED
                )
            )
        }
        val status = prefs.safeString("talk_status", "") ?: ""
        if (status.isNotBlank()) {
            c.addView(text(status, 13f, color = CYAN))
        }
        c.addView(
            button("Validasi & Simpan Setup", primary = true) {
                val name = nameInput.text.toString().trim()
                val server = serverInput.text.toString().trim()
                val token = tokenInput?.text?.toString()?.trim() ?: ""
                val error = validateTalk(type, name, server, token)
                if (error != null) {
                    toast(error)
                } else {
                    val edit = prefs.edit()
                        .putString("talk_type", type)
                        .putString("talk_name", name)
                        .putString("talk_server", server)
                    if (type == "Telegram" && token.isNotBlank()) {
                        try {
                            edit.putString(
                                "talk_token_enc", store.encryptSecret(token)
                            )
                        } catch (e: Exception) {
                            toast("Token gagal dienkripsi: ${e.message}")
                            return@button
                        }
                    }
                    edit.putString(
                        "talk_status",
                        "✅ Setup $type tersimpan lokal ${nowLabel()}. " +
                            "Koneksi live menyusul fase 2."
                    ).apply()
                    toast("Setup Muse Talk tersimpan.")
                    rebuild()
                }
            }
        )
        return c
    }

    private fun validateTalk(
        type: String,
        name: String,
        server: String,
        token: String
    ): String? {
        if (name.isBlank()) return "Isi nama kamu / nama ruang tim dulu."
        return when (type) {
            "Supabase", "Cloudflare" ->
                if (!server.startsWith("https://") || !server.contains(".")) {
                    "URL server harus diawali https:// dan valid."
                } else {
                    null
                }
            else -> {
                val saved = prefs.safeString("talk_token_enc", "") ?: ""
                when {
                    token.isBlank() && saved.isBlank() ->
                        "Isi token bot dari BotFather dulu."
                    token.isNotBlank() &&
                        !Regex("^\\d+:[A-Za-z0-9_-]{30,}$").matches(token) ->
                        "Format token bot tidak valid (angka:huruf panjang)."
                    server.isNotBlank() &&
                        !Regex("^-?\\d+$").matches(server) ->
                        "Chat ID grup harus berupa angka."
                    else -> null
                }
            }
        }
    }

    private fun bibleCard(): View {
        val c = card()
        c.addView(sectionTitle("📖 Series Bible"))
        c.addView(
            text(
                "Tokoh tetap, kostum, hubungan, konflik besar, dan " +
                    "cliffhanger terakhir. Ini pegangan semua peran.",
                13f, color = MUTED
            )
        )
        val input = input(
            "Tulis series bible di sini…",
            prefs.safeString("series_bible", "") ?: "",
            multiLine = true
        )
        input.minHeight = dp(180)
        c.addView(input)
        c.addView(
            row(
                button("Simpan Bible", primary = true) {
                    prefs.edit()
                        .putString("series_bible", input.text.toString())
                        .apply()
                    toast("Series bible tersimpan lokal.")
                },
                button("Isi Template") {
                    if (input.text.isNotBlank()) {
                        toast("Bible sudah ada isi, tidak ditimpa.")
                    } else {
                        input.setText(BIBLE_TEMPLATE)
                    }
                },
                button("Salin") {
                    if (input.text.isBlank()) toast("Series bible masih kosong.")
                    else copy("Series Bible", input.text.toString())
                }
            )
        )
        return c
    }

    companion object {
        private val BG = Color.parseColor("#0b1026")
        private val CARD = Color.parseColor("#171d3d")
        private val FILL = Color.parseColor("#232a52")
        private val STROKE = Color.parseColor("#7d2ae8")
        private val PURPLE = Color.parseColor("#7d2ae8")
        private val CYAN = Color.parseColor("#38e1ff")
        private val INK = Color.parseColor("#f5f7ff")
        private val MUTED = Color.parseColor("#aab3d6")

        private const val BIBLE_TEMPLATE =
            "JUDUL SERIES:\n" +
                "GENRE:\n" +
                "PREMIS:\n\n" +
                "TOKOH TETAP:\n" +
                "1. Nama — umur, wajah, kostum khas, sifat, gaya bicara\n" +
                "2. Nama — umur, wajah, kostum khas, sifat, gaya bicara\n\n" +
                "HUBUNGAN ANTAR TOKOH:\n" +
                "KONFLIK BESAR MUSIM INI:\n" +
                "LOKASI UTAMA:\n" +
                "ATURAN CERITA (yang tidak boleh berubah):\n\n" +
                "EPISODE TERAKHIR:\n" +
                "CLIFFHANGER TERAKHIR:\n" +
                "EPISODE BERIKUTNYA HARUS MENJAWAB:"
    }
}
