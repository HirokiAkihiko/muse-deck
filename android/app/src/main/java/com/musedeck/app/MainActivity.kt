package com.musedeck.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SectionIndexer
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.core.net.toUri
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Muse Deck Android: banyak akun Muse (WebView profil terisolasi) + VPN
 * WireGuard tanam satu klik, GLOBAL untuk seluruh aplikasi.
 *
 * Fail-closed: selama VPN menyambung/gagal, overlay menutup WebView,
 * shouldInterceptRequest menolak semua muatan, dan muse.ai tidak dimuat
 * sebelum IP terbukti berganti lewat tunnel.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var store: Store
    private lateinit var tunnelManager: TunnelManager

    // Bahasa tampilan aplikasi (English/Bahasa Indonesia). Terpisah
    // dari bahasa halaman privacy isolation; mengganti ini tidak
    // mengubah yang dilihat website.
    private var uiLang: UiLanguage = UiLanguage.ENGLISH
    private var mainUiStarted = false
    // Home-screen shortcut target tapped before the main UI was
    // ready (cold start / onboarding): applied in startMainUi.
    private var pendingShortcutAccountId: String? = null
    private var pendingInviteLink: String? = null

    /** Teks UI dalam bahasa terpilih: s(Bahasa Indonesia, English). */
    private fun s(id: String, en: String): String =
        if (uiLang == UiLanguage.INDONESIAN) id else en

    private fun mediaKindLabel(kind: MediaKind): String = when (kind) {
        MediaKind.AUDIO -> s("Mikrofon", "Microphone")
        MediaKind.VIDEO -> s("Kamera", "Camera")
    }
    // Download/file/update: serial supaya nama file unik tidak race.
    private val io = Executors.newSingleThreadExecutor()
    // Kontrol VPN (connect/stop/monitor/probe) di antrean sendiri:
    // download besar yang jalan ber menit-menit tidak boleh menahan
    // toggle VPN, dan probe monitor tidak menumpuk di belakangnya.
    private val vpnIo = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var accounts = mutableListOf<Account>()
    // Akun yang ditidurkan paksa karena WebView tidak mendukung
    // profil terpisah: nilai sleeping ASLI-nya disimpan di sini
    // supaya saveAccounts tidak menuliskannya permanen ke disk
    // (di HP lain yang mendukung, akun itu harus bangun lagi).
    private val forcedSleepingOriginal = mutableMapOf<String, Boolean>()

    /** Simpan akun tanpa membocorkan tidur-paksa ke penyimpanan. */
    private fun saveAccounts() {
        if (forcedSleepingOriginal.isEmpty()) {
            store.saveAccounts(accounts)
            return
        }
        val snapshot = accounts.map { account ->
            val original = forcedSleepingOriginal[account.id]
            if (original == null || original == account.sleeping) {
                account
            } else {
                account.copy(sleeping = original)
            }
        }
        store.saveAccounts(snapshot)
    }
    /** Simpan folder/project + keanggotaan folder akun. */
    private fun saveOrganize() {
        store.saveFolders(folders)
        store.saveProjects(projects)
        saveAccounts()
    }

    /** Salinan dalam keadaan organize untuk Urungkan. */
    private data class OrganizeCapture(
        val folders: List<AccountFolder>,
        val projects: List<Project>,
        val membership: Map<String, String?>
    )

    private fun captureOrganize(): OrganizeCapture =
        OrganizeCapture(
            folders.map { it.copy() },
            projects.map { project ->
                Project(
                    project.id, project.name, project.collapsed,
                    project.chats.map { it.copy() }.toMutableList()
                )
            },
            accounts.associate { it.id to it.folderId }
        )

    private fun restoreOrganize(capture: OrganizeCapture) {
        folders = capture.folders.map { it.copy() }.toMutableList()
        projects = capture.projects.map { project ->
            Project(
                project.id, project.name, project.collapsed,
                project.chats.map { it.copy() }.toMutableList()
            )
        }.toMutableList()
        accounts.forEach {
            it.folderId = capture.membership[it.id]
        }
        saveOrganize()
        renderAccounts()
        toast(s("Sudah diurungkan.", "Undone."))
    }

    /** Bar Urungkan (toast Android tidak bisa diklik): teks +
     *  tombol Urungkan + tutup, hilang sendiri. Tampil di layar
     *  Akun DAN Project — menghapus project dari layar Project
     *  tidak boleh menyembunyikan Urungkannya di layar Akun. */
    private fun showUndoBar(
        text: String,
        capture: OrganizeCapture
    ) {
        hubUndoText?.text = text
        projectsUndoText?.text = text
        hubUndoAction = { restoreOrganize(capture) }
        hubUndoBar?.visibility = View.VISIBLE
        projectsUndoBar?.visibility = View.VISIBLE
        hubUndoBar?.announceForAccessibility(text)
        mainHandler.postDelayed({
            if (hubUndoAction != null) {
                hideUndoBars()
                hubUndoAction = null
            }
        }, 9000)
    }

    private fun hideUndoBars() {
        hubUndoBar?.visibility = View.GONE
        projectsUndoBar?.visibility = View.GONE
    }

    /** Bangun satu bar Urungkan; dipakai layar Akun + Project. */
    private fun buildUndoBar(
        onText: (TextView) -> Unit
    ): LinearLayout {
        val text = label("", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            isSingleLine = false
            ellipsize = null
        }
        onText(text)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(fillControl, 10)
            setPadding(dp(12), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            visibility = View.GONE
            addView(text)
            addView(smallButton(s("Urungkan", "Undo")) {
                val action = hubUndoAction
                hubUndoAction = null
                hideUndoBars()
                action?.invoke()
            }.apply {
                minHeight = dp(44)
                contentDescription = s(
                    "Urungkan perubahan terakhir",
                    "Undo the last change"
                )
            })
            addView(smallButton("×") {
                hubUndoAction = null
                hideUndoBars()
            }.apply {
                minHeight = dp(44)
                minWidth = dp(44)
                contentDescription = s("Tutup", "Dismiss")
            })
        }
    }

    private var profiles = mutableListOf<VpnProfile>()
    // Folder akun + project side chat (Organize.kt). Urutan
    // daftar = urutan tampil; lipat tersimpan per folder/project.
    private var folders = mutableListOf<AccountFolder>()
    private var projects = mutableListOf<Project>()
    // Chat tersimpan yang menunggu rute tidak terblokir
    // (fail-closed: tidak dimuat sebelum rute terbukti aman).
    private var pendingChatUrl: Pair<String, String>? = null

    /**
     * Satu pelacakan "side chat baru" yang sedang jalan (hanya
     * di memori, seperti desktop): akun dibuka ke halaman chat
     * baru muse.ai, URL WebView-nya di-poll, dan chat yang
     * tercipta didaftarkan ke project sendiri. Restart app =
     * tidak ada yang dilacak; banner tidak boleh mengklaim
     * pelacakan mati.
     */
    private class NewChatTracking(
        val id: String,
        val projectId: String,
        val projectName: String,
        val accountId: String,
        val accountName: String,
        val title: String,
        val expiresAtMs: Long,
        val baseline: MutableList<String>,
        var settleUntilMs: Long,
        var newChatLoadPending: Boolean
    ) {
        var candidateUrl: String? = null
        var candidateCount: Int = 0
        var signInSeen: Boolean = false
    }

    private var newChatTracking: NewChatTracking? = null
    // Banner pelacakan tampil di Chat (tempat pesan pertama
    // dikirim) dan di Project; sesudah tertangkap/timeout ia
    // berubah jadi tawaran Urungkan / Tempel link sebentar.
    private var trackingBanners = mutableListOf<LinearLayout>()
    private var trackingBannerTexts = mutableListOf<TextView>()
    private var trackingBannerButtons = mutableListOf<Button>()
    private var trackingBannerAction: (() -> Unit)? = null
    private var trackingBannerToken: Int = 0
    private var activeAccountId: String? = null
    private val webViews = mutableMapOf<String, WebView>()
    private var multiProfileSupported = false

    @Volatile
    private var vpnState = VpnState()
    // Waktu stop tunnel yang disengaja (ganti profil/matikan).
    // Callback DOWN dari stop lama bisa tiba terlambat; yang tiba
    // dalam jendela singkat sesudah stop disengaja bukan kegagalan.
    // Drop sungguhan sesudah itu tetap tertangkap callback/monitor/
    // probe koneksi.
    @Volatile
    private var intentionalStopAtMs = 0L
    private var lastDirectIp: String? = null
    private var vpnWasFailed = false
    private var pendingConnectProfile: VpnProfile? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var fileChooserAccountId: String? = null
    private var fileChooserFromPopup = false
    private var popupDialog: AlertDialog? = null
    private var popupWebView: WebView? = null
    private var popupAccountId: String? = null
    private var popupLastHost: String? = null
    private val pendingBlobDownloads =
        java.util.concurrent.ConcurrentHashMap<String, PendingBlobDownload>()
    // Download-attribute filenames captured from page clicks: the
    // WebView download listener never sees the `download` name for
    // blob:/data: URLs, so without this every photo would get a
    // generic dated name instead of its real one.
    private val pendingDownloadNames =
        java.util.concurrent.ConcurrentHashMap<String, String>()
    // "Simpan & bagikan" (long-press) menempel pada download itu
    // sendiri (parameter share), bukan bendera global: download lain
    // yang selesai duluan tidak boleh ikut ter-share.
    @Volatile private var lastProgressNotifyMs = 0L
    private val downloadNameHandlers =
        mutableMapOf<WebView, ScriptHandler>()
    private var testNoHome = false
    // Hanya build debug (emulator CI): halaman uji getUserMedia lokal
    // dengan origin https://muse.ai, supaya dialog izin native bisa
    // dibuktikan tanpa login. Release tidak pernah membaca extra ini.
    private var testMediaKind: MediaKind? = null
    // Hanya build debug (emulator CI): halaman uji autofill email lokal
    // dengan origin https://muse.ai. Release tidak membaca extra ini.
    private var testAutofill = false
    // Hanya build debug (emulator CI): halaman artifact-like lokal
    // (HTML/JS/tombol/download/link/permission/storage per akun).
    private var testArtifact = false
    private val isolationHandlers = mutableMapOf<WebView, ScriptHandler>()
    private val appliedIsolationScript = mutableMapOf<WebView, String>()
    private val autoApproveHandlers =
        mutableMapOf<WebView, ScriptHandler>()
    // Auto-approve: kartu menunggu pilihan percaya, kartu yang
    // sudah di-auto-klik sesi ini (sekali per kartu), klik yang
    // disetujui Kotlin dan menunggu konfirmasi halaman, log klik.
    private val pendingAutoApprove = mutableListOf<PendingApprovalCard>()
    private val clickedAutoApprove =
        mutableSetOf<Pair<String, String>>()
    private class ApprovedAutoApproveClick(
        val card: PendingApprovalCard,
        val matchedBy: AutoApproveMatchedBy,
        val expiresMs: Long
    )
    private val approvedAutoApprove =
        mutableMapOf<Pair<String, String>, ApprovedAutoApproveClick>()
    private var autoApproveLog: MutableList<AutoApproveLogEntry> =
        mutableListOf()
    private var hubPendingContainer: LinearLayout? = null
    private var hubPendingScroll: ScrollView? = null
    private var lastHubPendingSig: String = ""

    // Views + navigasi bawah 6 tab (Chat/Akun/Project/File/
    // Privasi/Setelan). Tidak ada drawer lagi: tiap tab layar
    // penuh, chat tetap hidup di belakang tab lain. Project
    // menu sendiri, keluar dari daftar Akun (folder tetap di
    // Akun) — sama seperti halaman Project desktop.
    private enum class DeckTab {
        DRAMA, GROUP, CHAT, ACCOUNTS, PROJECTS, FILES, PRIVACY, SETTINGS
    }
    private var currentTab: DeckTab = DeckTab.DRAMA
    private var dramaPage: DramaPage? = null
    private var groupPage: FrameLayout? = null
    private var embeddedRoomPage: RoomPage? = null
    private var chatPage: LinearLayout? = null
    private var accountsPage: LinearLayout? = null
    private var projectsPage: LinearLayout? = null
    private var filesPage: ScrollView? = null
    private var privacyPage: ScrollView? = null
    private var settingsPage: ScrollView? = null
    private var bottomNavView: LinearLayout? = null
    private var keyboardVisible: Boolean = false
    private val navItems = mutableMapOf<DeckTab, FrameLayout>()
    private val navIcons = mutableMapOf<DeckTab, TextView>()
    private val navLabels = mutableMapOf<DeckTab, TextView>()
    private var accountsBadge: TextView? = null
    private var projectsBadge: TextView? = null
    private var activeAvatar: TextView? = null
    private lateinit var activeAccountLabel: TextView
    private var routeChip: TextView? = null
    private var bellBadge: TextView? = null
    private lateinit var manageProfilesButton: Button
    private var addAccountBtn: Button? = null

    // ---- Layar Akun full-screen + radar + decision inbox ----
    // Daftar akun layar penuh sendiri: puluhan-ratusan akun
    // butuh list recycle + cari/filter + grup PIN/A-Z.
    private var hubAdapter: HubAdapter? = null
    private var hubListView: ListView? = null
    private var hubChipsRow: LinearLayout? = null
    private var hubTitleText: TextView? = null
    private var hubEmptyText: TextView? = null
    private var hubSearchInput: EditText? = null
    private var hubClearButton: Button? = null
    private var hubInboxNote: TextView? = null
    private var hubBulkSleepButton: Button? = null
    private var hubBulkWakeButton: Button? = null
    private var hubSortButton: Button? = null
    private var hubActivityFooter: LinearLayout? = null
    private var hubUndoBar: LinearLayout? = null
    private var hubUndoText: TextView? = null
    private var hubUndoAction: (() -> Unit)? = null
    private var hubQuery: String = ""
    // Layar Project full-screen: daftar recycle project + chat
    // tersimpan + cari sendiri (terpisah dari cari Akun).
    private var projectsAdapter: HubAdapter? = null
    private var projectsTitleText: TextView? = null
    private var projectsEmptyText: TextView? = null
    private var projectsClearSearchButton: Button? = null
    private var projectsSearchInput: EditText? = null
    private var projectsUndoBar: LinearLayout? = null
    private var projectsUndoText: TextView? = null
    private var projectsQuery: String = ""
    private var hubFilter: HubFilter = HubFilter.ALL
    private var hubSort: HubSort = HubSort.NAME_ASC
    private val agentTracker = AgentTracker()
    private var activityLog: List<ActivityEntry> = emptyList()
    private var activityResumed: Boolean = false
    private var agentProbeCursor: Int = 0
    private var tourMode: TourMode = TourMode.FIRST_RUN
    private var pendingWhatsNew: Boolean = false

    private enum class TourMode { FIRST_RUN, REPLAY, WHATS_NEW }
    private var rootFrame: FrameLayout? = null
    private var tourOverlay: FrameLayout? = null
    private var tourStepIndex = 0
    private var tourOnDone: (() -> Unit)? = null
    private var tourHighlighted: Pair<View, Drawable?>? = null
    private lateinit var statusText: TextView
    private lateinit var ipText: TextView
    private lateinit var vpnSwitch: SwitchCompat
    private lateinit var retryButton: Button
    private lateinit var webContainer: FrameLayout
    private lateinit var blockedOverlay: ScrollView
    private var sleepingPlaceholder: ScrollView? = null
    private lateinit var blockedTitle: TextView
    private lateinit var blockedMessage: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var multiProfileNote: TextView
    private var testResultText: TextView? = null
    // Layar File + Privasi: isi dinamis dibangun ulang saat
    // tab dibuka / keadaan berubah (tanpa membuang WebView).
    private var filesContent: LinearLayout? = null
    private var routeCard: LinearLayout? = null
    private var routeCardTitle: TextView? = null
    private var routeCardDetail: TextView? = null
    private var privacySummaryText: TextView? = null
    private var lastDownloadText: TextView? = null

    // Antrean request mic/kamera WebView yang sedang diputuskan.
    private class PendingMediaRequest(
        val request: PermissionRequest,
        val accountId: String,
        val host: String,
        val kinds: List<MediaKind>,
        val fromPopup: Boolean = false
    ) {
        var index = 0
        var cancelled = false
        val approved = mutableSetOf<MediaKind>()
    }

    private var pendingMedia: PendingMediaRequest? = null
    private val mediaQueue = ArrayDeque<PendingMediaRequest>()
    private var mediaDialog: AlertDialog? = null

    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    // Token DESIGN.md (Apple-style): satu aksen, canvas tenang, tanpa slop.
    private val canvas get() = if (night) Color.parseColor("#0B0614") else Color.parseColor("#F4F0FA")
    private val card get() = if (night) Color.parseColor("#1B1230") else Color.WHITE
    private val ink get() = if (night) Color.parseColor("#f5f5f7") else Color.parseColor("#1d1d1f")
    private val inkSecondary
        get() = if (night) Color.argb(166, 245, 245, 247) else Color.argb(153, 0, 0, 0)
    private val accent get() = if (night) Color.parseColor("#A78BFA") else Color.parseColor("#7C3AED")
    private val accentCyan get() = if (night) Color.parseColor("#22D3EE") else Color.parseColor("#0891B2")
    private val hairline
        get() = if (night) Color.argb(36, 255, 255, 255) else Color.argb(20, 0, 0, 0)
    private val fillControl get() = Color.argb(31, 120, 120, 128)
    // Text-safe variants: the bright Apple hues fail contrast
    // as small text on the light canvas (warning 2.0:1, danger
    // 3.3:1), so light mode uses darker shades; night keeps the
    // bright ones (contrast > 5:1 on black).
    private val success
        get() = Color.parseColor(if (night) "#34c759" else "#1d7a4f")
    private val danger
        get() = Color.parseColor(if (night) "#ff3b30" else "#d70015")
    private val warning
        get() = Color.parseColor(if (night) "#ff9500" else "#b25000")

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    // ---------------- Activity result launchers ----------------

    private val vpnConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val profile = pendingConnectProfile
            pendingConnectProfile = null
            if (result.resultCode == RESULT_OK && profile != null) {
                connectVpn(profile)
            } else if (result.resultCode == RESULT_OK &&
                store.vpnDesiredOn
            ) {
                // Proses mati selagi dialog izin tampil: profil yang
                // menunggu hilang dari memori, tapi izin DIBERIKAN dan
                // keinginan VPN tercatat. Jangan jatuh ke direct
                // (fail-open) — sambungkan profil terpilih lagi.
                val selected = profiles.firstOrNull {
                    it.id == store.selectedProfileId
                } ?: profiles.firstOrNull()
                if (selected != null) {
                    store.selectedProfileId = selected.id
                    connectVpn(selected)
                } else {
                    dispatch(VpnEvent.ConnectStart("", "", lastDirectIp))
                    dispatch(
                        VpnEvent.ConnectFail(
                            s(
                                "Profil VPN terpilih tidak ditemukan. " +
                                    "Trafik diblokir supaya IP asli " +
                                    "tidak bocor. Impor profil .conf, " +
                                    "atau matikan VPN.",
                                "The selected VPN profile was not " +
                                    "found. Traffic is blocked so your " +
                                    "real IP does not leak. Import a " +
                                    ".conf profile, or turn the VPN off."
                            )
                        )
                    )
                    renderState()
                }
            } else {
                store.vpnDesiredOn = false
                dispatch(VpnEvent.GoDirect(lastDirectIp))
                vpnIo.execute {
                    intentionalStopAtMs = System.currentTimeMillis()
                    tunnelManager.stop()
                }
                toast(s("Izin VPN tidak diberikan. VPN tetap mati.",
                    "VPN permission was not granted. The VPN stays off."))
                renderState()
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importConf(uri)
        }

    // Room media picker (SAF): the open RoomPage handles the result.
    // Process death while the picker is open recreates the activity
    // with no RoomPage: say so instead of silently dropping the pick.
    private var activeRoomPage: RoomPage? = null
    private val roomMediaLauncher =
        registerForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            if (uris.isNotEmpty()) {
                val page = activeRoomPage
                if (page != null) {
                    page.onMediaPicked(uris)
                } else {
                    toastRoomPickLost()
                }
            }
        }

    // Room invite .txt/.env save (SAF): the token lives only in
    // the chosen file, never in a visible field. The pending
    // content is persisted ENCRYPTED (see persistPendingRoomFileSave)
    // so process death in the picker cannot lose it: the result
    // below still writes the file even with no RoomPage alive.
    private val roomInviteSaveLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri -> onRoomFileSaveResult(uri) }

    // Room chat export .json save (SAF).
    private val roomExportSaveLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri -> onRoomFileSaveResult(uri) }

    // Room chat export .md save (SAF).
    private val roomExportMdSaveLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/markdown")
        ) { uri -> onRoomFileSaveResult(uri) }

    // Room chat import picker (SAF): a previous export .json.
    private val roomImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                val page = activeRoomPage
                if (page != null) {
                    page.onChatImportPicked(uri)
                } else {
                    toastRoomPickLost()
                }
            }
        }

    // Room attachment download (SAF CreateDocument): tapping
    // Unduh/Simpan on a live attachment card opens the system
    // location picker (desktop save-dialog parity) instead of
    // silently writing to the download folder. The bytes are
    // already fetched+verified into the preview cache before
    // the picker opens, so cancelling saves nothing anywhere
    // user-visible and a failed fetch never leaves an empty
    // chosen file behind. Mime is */* because one launcher
    // serves every attachment kind; the suggested name (with
    // its real extension) is passed at launch.
    private var pendingAttachmentName: String = ""
    private var pendingAttachmentPath: String = ""
    private var pendingAttachmentMime: String = ""
    private val roomAttachmentSaveLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("*/*")
        ) { uri -> onAttachmentSaveResult(uri) }

    private fun persistPendingAttachmentSave() {
        getSharedPreferences("roomchat", MODE_PRIVATE).edit()
            .putString("pending_attach_name", pendingAttachmentName)
            .putString("pending_attach_path", pendingAttachmentPath)
            .putString("pending_attach_mime", pendingAttachmentMime)
            .commit()
    }

    private fun clearPendingAttachmentSave() {
        pendingAttachmentName = ""
        pendingAttachmentPath = ""
        pendingAttachmentMime = ""
        getSharedPreferences("roomchat", MODE_PRIVATE).edit()
            .remove("pending_attach_name")
            .remove("pending_attach_path")
            .remove("pending_attach_mime")
            .commit()
    }

    /** Pending attachment save, memory first, prefs after death. */
    private fun takePendingAttachmentSave():
        Triple<String, String, String>? {
        if (pendingAttachmentPath.isNotEmpty()) {
            val pending = Triple(
                pendingAttachmentName,
                pendingAttachmentPath,
                pendingAttachmentMime
            )
            clearPendingAttachmentSave()
            return pending
        }
        val prefs = getSharedPreferences("roomchat", MODE_PRIVATE)
        val path = prefs.safeString("pending_attach_path", null)
            ?: return null
        val pending = Triple(
            prefs.safeString("pending_attach_name", "").orEmpty(),
            path,
            prefs.safeString("pending_attach_mime", "").orEmpty()
        )
        clearPendingAttachmentSave()
        return pending
    }

    private fun onAttachmentSaveResult(uri: Uri?) {
        val pending = takePendingAttachmentSave()
        val name = pending?.first.orEmpty()
            .ifEmpty { s("lampiran", "the attachment") }
        if (uri == null) {
            // Honest cancel: nothing was written to any folder.
            toast(
                s(
                    "Unduh dibatalkan — $name tidak disimpan.",
                    "Download cancelled — $name was not saved."
                )
            )
            return
        }
        val cacheFile = pending?.second?.let { File(it) }
        val mime = pending?.third.orEmpty()
            .ifEmpty { "application/octet-stream" }
        val actualName = safDisplayName(uri)
            ?.takeIf { it.isNotBlank() } ?: name
        val location = s(
            "folder yang kamu pilih",
            "the folder you chose"
        )
        io.execute {
            var failure: String? = null
            try {
                if (cacheFile == null || !cacheFile.exists() ||
                    cacheFile.length() <= 0
                ) {
                    throw IllegalStateException(
                        s(
                            "isi lampiran sudah tidak ada di cache",
                            "the attachment bytes are gone from cache"
                        )
                    )
                }
                contentResolver.openOutputStream(uri)?.use { out ->
                    cacheFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IllegalStateException(
                    "openOutputStream null"
                )
            } catch (e: Exception) {
                failure = e.message
                // Never leave the empty/partial document the
                // picker created at the chosen location.
                try {
                    DocumentsContract.deleteDocument(
                        contentResolver, uri
                    )
                } catch (_: Exception) {
                }
            }
            val failText = failure
            runOnUiThread {
                if (failText == null) {
                    try {
                        contentResolver
                            .takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                    } catch (_: Exception) {
                        // Grant may be session-only; the file
                        // itself is saved either way.
                    }
                    if (::store.isInitialized) {
                        store.recordRecentDownload(
                            actualName, location,
                            uri.toString(), mime
                        )
                        EventNotifications.notifyDownloadDone(
                            this, store, actualName, location,
                            uri.toString(), mime
                        )
                    }
                    refreshFiles()
                    toast(
                        downloadOutcomeMessage(
                            true, actualName, location, null,
                            uiLang == UiLanguage.INDONESIAN
                        )
                    )
                } else {
                    if (::store.isInitialized) {
                        EventNotifications.notifyDownloadFailed(
                            this, store, actualName, location,
                            failText
                        )
                    }
                    toast(
                        downloadOutcomeMessage(
                            false, actualName, location, failText,
                            uiLang == UiLanguage.INDONESIAN
                        )
                    )
                }
            }
        }
    }

    private fun toastRoomPickLost() {
        toast(
            s(
                "File terpilih tidak bisa dipakai karena halaman room sudah tertutup (aplikasi dimuat ulang). Buka room lagi, lalu pilih file-nya ulang.",
                "The picked file cannot be used because the room page is closed (the app was reloaded). Open the room again and pick the file again."
            )
        )
    }

    /**
     * SAF save result, with or without a live RoomPage. Cancel
     * drops the pending content; a chosen URI writes it (the
     * RoomPage announces in-page when it is still open).
     */
    private fun onRoomFileSaveResult(uri: Uri?) {
        val page = activeRoomPage
        if (uri == null) {
            // Honest cancel (export/invite alike): name the
            // file that was NOT saved instead of silent nothing.
            val persistedName = getSharedPreferences(
                "roomchat", MODE_PRIVATE
            ).safeString("pending_save_name", "").orEmpty()
            clearPendingRoomFileSave()
            val pageName = page?.clearPendingFileSave().orEmpty()
            val name = pageName.ifEmpty { persistedName }
                .ifEmpty { s("file itu", "that file") }
            toast(
                s(
                    "Simpan dibatalkan — $name tidak disimpan.",
                    "Save cancelled — $name was not saved."
                )
            )
            page?.announceSaveCancelled(name)
            return
        }
        if (page != null) {
            page.onRoomFileSaveChosen(uri)
            return
        }
        val pending = takePendingRoomFileSave()
        if (pending == null) {
            toast(
                s(
                    "✗ Isi file yang mau disimpan sudah tidak ada (aplikasi dimuat ulang). Buka room lagi dan ulangi simpan file-nya.",
                    "✗ The file content to save is gone (the app was reloaded). Open the room again and repeat the save."
                )
            )
            return
        }
        writeRoomFileSave(uri, pending.first, pending.second) { msg, _ ->
            toast(msg)
        }
    }

    /**
     * Persist the SAF-save pending content encrypted (it can carry
     * a member token) BEFORE launching the picker, with commit():
     * apply() may not reach disk before the process dies in the
     * picker, which used to leave an empty chosen file. Returns
     * false when encryption/storage failed; the caller then keeps
     * the old in-memory-only behaviour, never plaintext prefs.
     */
    private fun persistPendingRoomFileSave(
        name: String,
        content: String
    ): Boolean = try {
        getSharedPreferences("roomchat", MODE_PRIVATE).edit()
            .putString("pending_save_name", name)
            .putString("pending_save_enc", store.encryptSecret(content))
            .commit()
    } catch (_: Exception) {
        false
    }

    /** Read + clear the persisted pending save (one-shot). */
    private fun takePendingRoomFileSave(): Pair<String, String>? {
        if (!::store.isInitialized) return null
        val prefs = getSharedPreferences("roomchat", MODE_PRIVATE)
        val enc = prefs.safeString("pending_save_enc", null)
            ?: return null
        val name = prefs.safeString("pending_save_name", "")
            .orEmpty()
        clearPendingRoomFileSave()
        val content = try {
            store.decryptSecret(enc)
        } catch (_: Exception) {
            return null
        }
        return name to content
    }

    private fun clearPendingRoomFileSave() {
        getSharedPreferences("roomchat", MODE_PRIVATE).edit()
            .remove("pending_save_name")
            .remove("pending_save_enc")
            .commit()
    }

    /** Display name the picker actually used (user may rename). */
    private fun safDisplayName(uri: Uri): String? = try {
        contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    /** Write a chosen SAF save file; [done] gets (message, isError). */
    private fun writeRoomFileSave(
        uri: Uri,
        name: String,
        content: String,
        done: (String, Boolean) -> Unit
    ) {
        // The picker lets the user rename: announce the name the
        // file actually got, in the folder they chose — never the
        // requested name if it changed.
        val actualName = safDisplayName(uri)
            ?.takeIf { it.isNotBlank() } ?: name
        Thread {
            var failure: String? = null
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException(
                    "openOutputStream null"
                )
            } catch (e: Exception) {
                failure = e.message
            }
            val failText = failure
            runOnUiThread {
                if (failText == null) {
                    done(
                        s(
                            "✓ File $actualName tersimpan di folder yang kamu pilih.",
                            "✓ File $actualName saved in the folder you chose."
                        ),
                        false
                    )
                } else {
                    done(
                        s(
                            "✗ File $actualName gagal disimpan di folder yang kamu pilih ($failText). Coba lagi atau pakai Bagikan file.",
                            "✗ File $actualName could not be saved in the folder you chose ($failText). Try again or use Share file."
                        ),
                        true
                    )
                }
            }
        }.start()
    }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            fileChooserAccountId = null
            fileChooserFromPopup = false
            // Parse by hand as well as via parseResult: some
            // pickers return the selection only in clipData, and
            // a silent empty result reads as "cannot send file".
            val picked = ArrayList<String?>()
            if (result.resultCode == RESULT_OK) {
                WebChromeClient.FileChooserParams
                    .parseResult(result.resultCode, result.data)
                    ?.forEach { picked.add(it?.toString()) }
                result.data?.data?.let { picked.add(it.toString()) }
                val clip = result.data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        picked.add(clip.getItemAt(i)?.uri?.toString())
                    }
                }
            }
            val uriStrings = dedupeChooserUris(picked)
            val uris = uriStrings.map { Uri.parse(it) }
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Grant may be transient-only; the WebView
                    // reads it now, which still works.
                }
            }
            AppLog.log(
                "file_chooser_result ok=" +
                    (result.resultCode == RESULT_OK) +
                    " count=" + uris.size
            )
            when (
                fileChooserOutcome(
                    result.resultCode == RESULT_OK, uris.size
                )
            ) {
                FileChooserOutcome.SELECTED -> toast(
                    s(
                        "📎 ${uris.size} file dipilih, " +
                            "lampiran masuk ke chat.",
                        "📎 ${uris.size} file(s) picked, " +
                            "attached to the chat."
                    )
                )
                FileChooserOutcome.CANCELLED -> toast(
                    s(
                        "Pemilihan file dibatalkan, " +
                            "tidak ada lampiran yang masuk.",
                        "File picking cancelled, " +
                            "nothing was attached."
                    )
                )
                FileChooserOutcome.EMPTY -> toast(
                    s(
                        "Pemilih file kembali tanpa file. " +
                            "Coba lagi, ketuk satu file " +
                            "untuk langsung memilihnya.",
                        "The file picker returned no file. " +
                            "Try again and tap one file " +
                            "to pick it directly."
                    )
                )
            }
            if (callback == null && uris.isNotEmpty()) {
                toast(
                    s(
                        "File terpilih tapi chat tujuan sudah " +
                            "tertutup, lampiran tidak terkirim.",
                        "File picked but the target chat is " +
                            "gone, nothing was sent."
                    )
                )
            }
            callback?.onReceiveValue(
                if (uris.isEmpty()) null
                else uris.toTypedArray()
            )
        }

    // Izin notifikasi pembaruan: diminta HANYA saat pengguna
    // menyalakan notifikasi berkala di Pengaturan, lalu Pembaruan.
    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                store.updateNotifyEnabled = true
                UpdateWorker.schedule(this)
                toast(
                    s(
                        "Notifikasi pembaruan berkala nyala.",
                        "Periodic update notifications are on."
                    )
                )
            } else {
                store.updateNotifyEnabled = false
                toast(
                    s(
                        "Izin notifikasi tidak diberikan. Notifikasi " +
                            "berkala tetap mati; cek manual tetap bisa.",
                        "Notification permission was not granted. " +
                            "Periodic notifications stay off; manual " +
                            "checks still work."
                    )
                )
            }
            updatesDialog()
        }

    // Simpan laporan diagnostik ke file pilihan pengguna (SAF).
    private val saveDiagnosticsLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri ->
            if (uri == null) return@registerForActivityResult
            io.execute {
                try {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(diagnosticsReport().toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("openOutputStream null")
                    val actual = safDisplayName(uri)
                        ?: "musedeck-diagnostics.txt"
                    runOnUiThread {
                        toast(
                            s(
                                "✓ $actual tersimpan di folder yang kamu pilih.",
                                "✓ $actual saved in the folder you chose."
                            )
                        )
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        toast(
                            s(
                                "✗ Laporan diagnostik gagal disimpan di folder yang kamu pilih. Coba folder lain.",
                                "✗ The diagnostics report could not be saved in the folder you chose. Try another folder."
                            )
                        )
                    }
                }
            }
        }

    // Folder download custom via SAF (Storage Access Framework).
    private val downloadTreeLauncher =
        registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                store.downloadTreeUri = uri.toString()
                toast(
                    s(
                        "Folder download custom tersimpan.",
                        "Custom download folder saved."
                    )
                )
            } catch (e: Exception) {
                toast(
                    s(
                        "Folder itu tidak bisa dipakai untuk download.",
                        "That folder cannot be used for downloads."
                    )
                )
            }
            refreshFiles()
        }

    // Izin notifikasi peristiwa (VPN/download/suara).
    private val eventNotificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            toast(
                when {
                    granted -> s(
                        "Izin notifikasi diberikan.",
                        "Notification permission granted."
                    )
                    // Ditolak permanen ("jangan tanya lagi"):
                    // launcher tidak akan menampilkan dialog lagi,
                    // jadi beri jalan keluar lewat Settings HP.
                    !shouldShowRequestPermissionRationale(
                        Manifest.permission.POST_NOTIFICATIONS
                    ) -> s(
                        "Izin notifikasi ditolak permanen di Android. " +
                            "Izinkan di Settings HP → Aplikasi → " +
                            "Muse Deck → Notifikasi.",
                        "Notification permission is permanently " +
                            "denied in Android. Allow it in phone " +
                            "Settings → Apps → Muse Deck → " +
                            "Notifications."
                    )
                    else -> s(
                        "Izin notifikasi tidak diberikan; notifikasi " +
                            "peristiwa tidak akan tampil.",
                        "Notification permission was not granted; " +
                            "event notifications will not appear."
                    )
                }
            )
            notificationsDialog()
        }

    // Runtime permission Android (RECORD_AUDIO/CAMERA), diminta HANYA
    // setelah pengguna menyetujui dialog izin di dalam aplikasi.
    private val mediaRuntimeLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { grants ->
            val pending = pendingMedia ?: return@registerForActivityResult
            finishMediaRequest(pending, grants)
        }

    // ---------------- Lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Hanya build debug (emulator CI): jangan muat muse.ai yang berat
        // supaya SystemUI emulator tidak ANR; alur native tetap diuji penuh.
        testNoHome = BuildConfig.DEBUG &&
            intent?.getBooleanExtra("musedeck_test_no_home", false) == true
        testAutofill = BuildConfig.DEBUG &&
            intent?.getBooleanExtra("musedeck_test_autofill", false) == true
        testArtifact = BuildConfig.DEBUG &&
            intent?.getBooleanExtra("musedeck_test_artifact", false) == true
        AppLog.init(this)
        AppLog.log("app_start version=${BuildConfig.VERSION_NAME}")
        testMediaKind = if (BuildConfig.DEBUG) {
            when (intent?.getStringExtra("musedeck_test_media")) {
                "audio" -> MediaKind.AUDIO
                "video" -> MediaKind.VIDEO
                else -> null
            }
        } else {
            null
        }
        pendingShortcutAccountId =
            intent?.getStringExtra(EXTRA_SHORTCUT_ACCOUNT_ID)
        pendingInviteLink = inviteLinkFromIntent(intent)
        store = Store(this)
        tunnelManager = TunnelManager(this)
        hubSort = parseHubSort(store.hubSortRaw)
        activityLog = store.activityLog()
        autoApproveLog = store.autoApproveLog()
        // Cek data lama SEBELUM akun bawaan dibuat: pengguna baru harus
        // ketemu layar pilih bahasa + tour, pengguna lama hasil update
        // tidak boleh dipaksa onboarding.
        lastNightMode = night
        lastFontScale = resources.configuration.fontScale
        lastDensityDpi = resources.configuration.densityDpi
        val hasExistingData = store.hasExistingData()
        uiLang = resolveUiLanguage(store.uiLanguageRaw, systemLanguage())
        multiProfileSupported =
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

        accounts = store.loadAccounts()
        // Akun bawaan pertama dibuat di startMainUi(), sesudah bahasa
        // dipilih: namanya mengikuti bahasa pilihan, dan kalau aplikasi
        // ditutup di layar pilih bahasa/tour, launch berikutnya tetap
        // dianggap pengguna baru (belum ada data tersimpan).
        if (!multiProfileSupported && accounts.size > 1) {
            // WebView HP ini tidak bisa mengisolasi profil: hanya akun
            // pertama yang boleh bangun di sini. Akun lain TIDAK
            // dihapus dari penyimpanan (HP/WebView lain bisa saja
            // mendukungnya lagi); mereka ditidurkan di memori saja
            // dan switchAccount/wakeAccount menolak membangunkannya.
            accounts.drop(1).forEach {
                forcedSleepingOriginal[it.id] = it.sleeping
                it.sleeping = true
            }
        }
        activeAccountId = if (multiProfileSupported) {
            store.activeAccountId?.takeIf { id ->
                accounts.any { it.id == id }
            } ?: accounts.firstOrNull()?.id
        } else {
            accounts.firstOrNull()?.id
        }
        profiles = store.loadProfiles()
        // Folder/project: sanitasi saat muat (id rusak, link
        // bukan muse.ai, referensi akun hilang) — aturan sama
        // dengan desktop. Folder akun yang tidak dikenal
        // dikosongkan, akunnya tetap ada.
        val (cleanFolders, cleanProjects) = sanitizeOrganize(
            store.loadFolders(), store.loadProjects(),
            accounts.map { it.id }.toSet()
        )
        folders = cleanFolders.toMutableList()
        projects = cleanProjects.toMutableList()
        val folderIds = folders.map { it.id }.toSet()
        accounts.forEach {
            if (it.folderId !in folderIds) it.folderId = null
        }

        when (
            onboardingStage(
                hasExistingData = hasExistingData,
                languageChosen = store.uiLanguageRaw != null,
                tourDone = store.onboardingTourDone
            )
        ) {
            OnboardingStage.LANGUAGE_PICKER -> showLanguagePickerFirstRun()
            OnboardingStage.TOUR -> showTourFirstRun()
            OnboardingStage.NONE -> {
                // Pengguna lama: tandai selesai supaya memilih bahasa
                // nanti di menu tidak memicu tour paksa.
                if (!store.onboardingTourDone) store.onboardingTourDone = true
                // "Yang baru" sekali untuk pengguna lama hasil
                // update; pengguna baru tidak pernah melihatnya
                // (tour pertama sudah memuat fitur yang sama).
                pendingWhatsNew = shouldShowWhatsNew(
                    hasExistingData = hasExistingData,
                    onboardingPending = false,
                    seenVersion = store.whatsNewSeenVersion
                )
                if (!hasExistingData) {
                    store.whatsNewSeenVersion = WHATS_NEW_VERSION
                }
                startMainUi()
            }
        }
    }

    private fun systemLanguage(): String? =
        resources.configuration.locales.get(0)?.language

    /** UI utama + startup VPN fail-closed. Sekali saja per proses. */
    private fun startMainUi() {
        if (mainUiStarted) return
        mainUiStarted = true
        lastNightMode = night
        lastFontScale = resources.configuration.fontScale
        lastDensityDpi = resources.configuration.densityDpi
        if (accounts.isEmpty()) {
            accounts.add(
                Account(UUID.randomUUID().toString(), s("Akun 1", "Account 1"))
            )
            activeAccountId = accounts.first().id
        }
        saveAccounts()
        buildUi()
        renderAccounts()

        tunnelManager.onTunnelStateChanged = { state ->
            if (state == com.wireguard.android.backend.Tunnel.State.DOWN &&
                System.currentTimeMillis() - intentionalStopAtMs > 3_000L &&
                (vpnState.status == VpnStatus.CONNECTED ||
                    vpnState.status == VpnStatus.CONNECTING)
            ) {
                runOnUiThread {
                    vpnWasFailed = true
                    EventNotifications.notifyVpnDropped(this, store)
                    dispatch(
                        VpnEvent.ConnectFail(
                            s(
                                "Tunnel VPN putus. Trafik diblokir supaya IP asli tidak bocor. " +
                                    "Klik Coba lagi, atau matikan VPN.",
                                "The VPN tunnel dropped. Traffic is blocked so your real IP " +
                                    "does not leak. Tap Try again, or turn the VPN off."
                            )
                        )
                    )
                    stopAllLoading()
                    renderState()
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (tourOverlay != null) {
                    if (tourStepIndex > 0) showTourStep(tourStepIndex - 1)
                    else finishTour()
                    return
                }
                if (currentTab != DeckTab.CHAT) {
                    showTab(DeckTab.CHAT)
                    return
                }
                val popup = popupWebView
                if (popup != null) {
                    if (popup.canGoBack()) popup.goBack() else closePopup()
                    return
                }
                val web = activeWebView()
                if (web != null && web.canGoBack() && !vpnState.blocked) {
                    web.goBack()
                } else {
                    // Jangan bunuh proses: tunnel + sesi akun tetap hidup.
                    moveTaskToBack(true)
                }
            }
        })

        // Startup menghormati keadaan terakhir (fail-closed).
        val selected = profiles.firstOrNull { it.id == store.selectedProfileId }
        val activeSleeping =
            accounts.firstOrNull { it.id == activeAccountId }?.sleeping == true
        when {
            store.vpnDesiredOn && selected != null -> {
                showAccount(activeAccountId!!, loadHome = false)
                requestConnect(selected)
            }
            store.vpnDesiredOn -> {
                // VPN diinginkan tapi profil terpilih hilang/terhapus:
                // tetap fail-closed, jangan diam-diam direct.
                showAccount(activeAccountId!!, loadHome = false)
                dispatch(VpnEvent.ConnectStart("", "", lastDirectIp))
                dispatch(
                    VpnEvent.ConnectFail(
                        s(
                            "Profil VPN terpilih tidak ditemukan. Trafik " +
                                "diblokir supaya IP asli tidak bocor. Impor " +
                                "profil .conf, atau matikan VPN.",
                            "The selected VPN profile was not found. " +
                                "Traffic is blocked so your real IP does " +
                                "not leak. Import a .conf profile, or " +
                                "turn the VPN off."
                        )
                    )
                )
            }
            activeSleeping -> {
                showAccount(activeAccountId!!, loadHome = false)
                refreshDirectIp()
            }
            else -> {
                showAccount(activeAccountId!!, loadHome = true)
                refreshDirectIp()
            }
        }
        renderState()
        // Halaman uji emulator (debug saja): origin muse.ai supaya
        // getUserMedia memicu dialog izin native yang sama seperti
        // voice input asli. Fail-closed tetap berlaku: saat VPN
        // memblokir, halaman uji tidak dimuat.
        val testKind = testMediaKind
        if (testKind != null && !vpnState.blocked) {
            activeWebView()?.loadDataWithBaseURL(
                HOME_URL, debugMediaTestPage(testKind), "text/html", "utf-8",
                HOME_URL
            )
        }
        if (testAutofill && !vpnState.blocked) {
            activeWebView()?.loadDataWithBaseURL(
                HOME_URL, debugAutofillTestPage(), "text/html", "utf-8",
                HOME_URL
            )
        }
        if (testArtifact && !vpnState.blocked) {
            activeWebView()?.loadDataWithBaseURL(
                HOME_URL, debugArtifactTestPage(), "text/html", "utf-8",
                HOME_URL
            )
        }
        // Startup: laporkan crash sebelumnya (sekali), jadwalkan ulang
        // notifikasi berkala bila opt-in, cek pembaruan otomatis
        // terbatas 24 jam. Semua tidak menghalangi pemakaian.
        if (AppLog.hasUnseenCrash() && tourOnDone == null) {
            mainHandler.postDelayed({ previousCrashDialog() }, 800)
        }
        if (store.updateNotifyEnabled) UpdateWorker.schedule(this)
        if (tourOnDone == null) maybeAutoUpdateCheck()
        // Radar status agent: probe berkala halaman akun bangun.
        mainHandler.postDelayed(agentProbeRunnable, AGENT_PROBE_MS)
        // Ketuk notifikasi radar: lompat ke akun itu (keputusan
        // tetap diklik di halamannya sendiri, bukan dari sini).
        intent?.getStringExtra(
            EventNotifications.EXTRA_OPEN_ACCOUNT_ID
        )?.let { accountId ->
            if (accounts.any { it.id == accountId }) {
                switchAccount(accountId)
            }
        }
        pendingShortcutAccountId?.let { accountId ->
            pendingShortcutAccountId = null
            openAccountFromShortcut(accountId)
        }
        pendingInviteLink?.let { link ->
            pendingInviteLink = null
            openInviteLink(link)
        }
        if (pendingWhatsNew && tourOnDone == null) {
            pendingWhatsNew = false
            mainHandler.postDelayed({ showWhatsNew() }, 1_200)
        }
    }

    /** A musedeck://room invite link from another app, or null. */
    private fun inviteLinkFromIntent(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (data.scheme != "musedeck" || data.host != "room") {
            return null
        }
        val link = data.toString()
        return if (parseInviteLink(link) != null) link else null
    }

    /**
     * Open the Room page with the join form prefilled from a
     * tapped invite link. Never auto-join: the link carries a
     * token, so the user reviews and taps Join themselves.
     */
    private fun openInviteLink(link: String) {
        roomBroadcastDialog()
        activeRoomPage?.prefillJoin(link)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!mainUiStarted) {
            pendingShortcutAccountId =
                intent.getStringExtra(EXTRA_SHORTCUT_ACCOUNT_ID)
            pendingInviteLink = inviteLinkFromIntent(intent)
            return
        }
        inviteLinkFromIntent(intent)?.let { link ->
            openInviteLink(link)
            return
        }
        intent.getStringExtra(EXTRA_SHORTCUT_ACCOUNT_ID)?.let {
            openAccountFromShortcut(it)
        }
        intent.getStringExtra(
            EventNotifications.EXTRA_OPEN_ACCOUNT_ID
        )?.let { accountId ->
            if (accounts.any { it.id == accountId }) {
                switchAccount(accountId)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    /**
     * Shortcut keyboard fisik: Ctrl+1..9 pindah akun, Ctrl+Tab /
     * Ctrl+Shift+Tab akun berikut/sebelum, Ctrl+T tambah akun.
     * Tanpa keyboard fisik tidak berpengaruh apa-apa.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && mainUiStarted) {
            val action = shortcutAction(
                event.keyCode, event.isCtrlPressed, event.isShiftPressed
            )
            if (action != null) {
                when (action) {
                    is ShortcutAction.SwitchTo ->
                        accounts.getOrNull(action.index)?.let {
                            switchAccount(it.id)
                        }
                    ShortcutAction.NextAccount -> cycleAccount(+1)
                    ShortcutAction.PreviousAccount -> cycleAccount(-1)
                    ShortcutAction.AddAccount -> addAccountDialog()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun cycleAccount(delta: Int) {
        if (accounts.size < 2) return
        val current = accounts.indexOfFirst { it.id == activeAccountId }
        val next = ((current + delta) % accounts.size + accounts.size) %
            accounts.size
        switchAccount(accounts[next].id)
    }

    override fun onDestroy() {
        mediaDialog?.dismiss()
        mediaDialog = null
        pendingMedia?.request?.deny()
        pendingMedia = null
        for (queued in mediaQueue) queued.request.deny()
        mediaQueue.clear()
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        closePopup()
        for (pending in pendingBlobDownloads.values) {
            try {
                synchronized(pending) { pending.out.close() }
            } catch (e: Exception) {
                // Sudah tertutup; file temp dibuang di bawah.
            }
            pending.tempFile.delete()
        }
        pendingBlobDownloads.clear()
        for (web in webViews.values) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        webViews.clear()
        mainHandler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        vpnIo.shutdownNow()
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private fun label(text: String, sizeSp: Float, bold: Boolean = false, color: Int = ink): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    /**
     * Tombol standar: teks SELALU utuh (boleh wrap 2-3 baris, tidak
     * pernah dipotong "..."), target sentuh minimal 48dp. Ini akar
     * perbaikan keluhan tombol kepotong di HP fisik: deretan tombol
     * horizontal lama melebihi lebar layar sehingga teks ter-ellipsize
     * dan sebagian tombol keluar layar / tidak bisa diketuk.
     */
    private fun smallButton(text: String, onClick: () -> Unit = {}): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(accent)
            background = roundedBg(fillControl, 12)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minHeight = dp(48)
            minWidth = 0
            minimumWidth = 0
            isSingleLine = false
            maxLines = 3
            ellipsize = null
            setOnClickListener { onClick() }
        }

    /**
     * Navigasi bawah 6 tab: Chat / Akun / Project / File /
     * Privasi / Setelan (ikon+label, badge jumlah di Akun dan
     * Project). Chat
     * layar penuh: header akun aktif + chip rute yang SELALU
     * kelihatan di atas halaman, WebView memenuhi sisa layar.
     * Tab lain layar penuh sendiri; WebView/sesi/VPN tidak
     * pernah dibangun ulang hanya karena pindah tab.
     */
    private fun buildUi() {
        navItems.clear()
        navIcons.clear()
        navLabels.clear()
        // Banner pelacakan dibangun ulang bersama shell (ganti
        // bahasa/tema/font): instance lama lepas dari pohon
        // view, jangan ditumpuk/diperbarui lagi.
        trackingBanners.clear()
        trackingBannerTexts.clear()
        trackingBannerButtons.clear()
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvas)
        }
        val pages = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        dramaPage = DramaPage(this, store, { showTab(DeckTab.CHAT) }, { showTab(DeckTab.ACCOUNTS) }, { showTab(DeckTab.GROUP) })
        groupPage = FrameLayout(this).apply {
            setBackgroundColor(canvas)
        }
        chatPage = buildChatPage()
        accountsPage = buildHubSheet()
        projectsPage = buildProjectsPage()
        filesPage = buildFilesPage()
        privacyPage = buildPrivacyPage()
        settingsPage = buildSettingsPage()
        for (page in listOf<View?>(
            dramaPage?.root, groupPage, chatPage, accountsPage, projectsPage,
            filesPage, privacyPage, settingsPage
        )) {
            pages.addView(
                page,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        shell.addView(pages)
        // Tab Grup yang sudah hidup pindah ke wadah barunya;
        // posisi chat + polling tidak dibangun ulang.
        groupPage?.let { embeddedRoomPage?.reattachTo(it) }
        bottomNavView = buildBottomNav()
        shell.addView(bottomNavView)
        val frame = FrameLayout(this).apply {
            setBackgroundColor(canvas)
            addView(
                shell,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        rootFrame = frame
        // Edge-to-edge (targetSdk 35): adjustResize tidak lagi
        // mengecilkan window di Android 15+, jadi inset IME
        // diterapkan manual di root. Tanpa ini keyboard menutup
        // composer chat grup (dan kolom form lain di shell).
        // Nav bawah disembunyikan selama keyboard naik supaya
        // composer + chip mention nempel tepat di atas keyboard
        // dan daftar pesan yang menyusut, bukan tertutup.
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(
                bars.left, bars.top, bars.right,
                imeAwareBottomPadding(bars.bottom, ime.bottom)
            )
            val shown = keyboardShown(ime.bottom)
            if (shown != keyboardVisible) {
                keyboardVisible = shown
                bottomNavView?.visibility =
                    if (shown) View.GONE else View.VISIBLE
                if (shown) embeddedRoomPage?.onKeyboardShown()
            }
            insets
        }
        setContentView(frame)
        updateActiveAccountLabel()
        showTab(currentTab)
        // Pelacakan yang sedang jalan harus tetap kelihatan
        // sesudah shell dibangun ulang.
        if (newChatTracking != null) refreshTrackingBanner()
    }

    /** Bar navigasi bawah: ikon+label, target sentuh >= 56dp. */
    private fun buildBottomNav(): LinearLayout {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(card)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val items = listOf(
            Triple(DeckTab.DRAMA, "🎬", s("Drama", "Drama")),
            Triple(DeckTab.GROUP, "👥", s("Grup", "Group")),
            Triple(DeckTab.CHAT, "💬", s("Chat", "Chat")),
            Triple(DeckTab.ACCOUNTS, "👤", s("Akun", "Accounts")),
            Triple(DeckTab.PROJECTS, "🗂", s("Project", "Projects")),
            Triple(DeckTab.FILES, "📁", s("File", "Files")),
            Triple(DeckTab.PRIVACY, "🛡", s("Privasi", "Privacy")),
            Triple(DeckTab.SETTINGS, "⚙", s("Setelan", "Settings"))
        )
        for ((tab, icon, text) in items) {
            val iconView = label(icon, 18f).apply {
                gravity = Gravity.CENTER
            }
            // 6 tab: label sedikit lebih kecil supaya
            // "Setelan"/"Settings" tetap utuh di HP sempit.
            val labelView = label(text, 9.5f, bold = true).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = null
                // 6 tabs on a narrow phone at large font scale:
                // shrink the label to fit instead of clipping
                // "Settings"/"Setelan" mid-word.
                androidx.core.widget.TextViewCompat
                    .setAutoSizeTextTypeUniformWithConfiguration(
                        this, 7, 10, 1,
                        android.util.TypedValue
                            .COMPLEX_UNIT_SP
                    )
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(4), dp(2), dp(4))
                minimumHeight = dp(52)
                addView(iconView)
                addView(labelView)
            }
            val item = FrameLayout(this).apply {
                isClickable = true
                isFocusable = true
                contentDescription = text
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                addView(
                    inner,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                setOnClickListener { showTab(tab) }
            }
            if (tab == DeckTab.ACCOUNTS ||
                tab == DeckTab.PROJECTS
            ) {
                // Badge jumlah di tab Akun dan Project.
                val badge = label(
                    "", 11f, bold = true, color = Color.WHITE
                ).apply {
                    gravity = Gravity.CENTER
                    background = roundedBg(accent, 10)
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    minWidth = dp(20)
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    )
                }
                if (tab == DeckTab.ACCOUNTS) {
                    accountsBadge = badge
                } else {
                    projectsBadge = badge
                }
                item.addView(badge)
            }
            navItems[tab] = item
            navIcons[tab] = iconView
            navLabels[tab] = labelView
            nav.addView(item)
        }
        return nav
    }

    /** Pindah tab: hanya visibilitas + segarkan isi tab tujuan. */
    private fun showTab(tab: DeckTab) {
        if (tab != DeckTab.GROUP) embeddedRoomPage?.onTabHidden()
        currentTab = tab
        dramaPage?.root?.visibility =
            if (tab == DeckTab.DRAMA) View.VISIBLE else View.GONE
        groupPage?.visibility =
            if (tab == DeckTab.GROUP) View.VISIBLE else View.GONE
        chatPage?.visibility =
            if (tab == DeckTab.CHAT) View.VISIBLE else View.GONE
        accountsPage?.visibility =
            if (tab == DeckTab.ACCOUNTS) View.VISIBLE else View.GONE
        projectsPage?.visibility =
            if (tab == DeckTab.PROJECTS) View.VISIBLE else View.GONE
        filesPage?.visibility =
            if (tab == DeckTab.FILES) View.VISIBLE else View.GONE
        privacyPage?.visibility =
            if (tab == DeckTab.PRIVACY) View.VISIBLE else View.GONE
        settingsPage?.visibility =
            if (tab == DeckTab.SETTINGS) View.VISIBLE else View.GONE
        for ((itemTab, item) in navItems) {
            val selected = itemTab == tab
            item.isSelected = selected
            val tabName = navLabels[itemTab]?.text ?: ""
            item.contentDescription = if (selected) {
                s(
                    "$tabName, tab terpilih",
                    "$tabName, selected tab"
                )
            } else {
                tabName
            }
            item.background = roundedBg(
                if (selected) {
                    Color.argb(46, 124, 58, 237)
                } else {
                    Color.TRANSPARENT
                },
                14
            )
            navLabels[itemTab]?.setTextColor(
                if (selected) accent else inkSecondary
            )
            navIcons[itemTab]?.alpha = if (selected) 1f else 0.65f
        }
        when (tab) {
            DeckTab.DRAMA -> dramaPage?.refresh(
                accounts, activeAccountId, statusText.text.toString()
            )
            DeckTab.GROUP -> ensureEmbeddedRoomPage()
            DeckTab.CHAT -> updateRouteChip()
            DeckTab.ACCOUNTS -> refreshHub()
            DeckTab.PROJECTS -> refreshProjects()
            DeckTab.FILES -> refreshFiles()
            DeckTab.PRIVACY -> refreshPrivacy()
            DeckTab.SETTINGS -> Unit
        }
        tourOverlay?.bringToFront()
    }

    /** Warna avatar akun: palet tetap, dipilih dari id akun. */
    private fun avatarColor(accountId: String): Int {
        // Cukup gelap untuk inisial putih di atasnya.
        val palette = listOf(
            "#0071e3", "#248a3d", "#c93400", "#8944ab",
            "#d70015", "#0277bd", "#b25000", "#00838f",
            "#7d2ae8", "#1d7a4f", "#a85b00", "#0a64d8"
        )
        return Color.parseColor(
            palette[avatarColorIndex(accountId, palette.size)]
        )
    }

    /**
     * Chip rute di atas chat, selalu kelihatan: timezone +
     * bahasa halaman + bukti IP. Hijau HANYA bila IP terbukti
     * berganti lewat tunnel; keadaan lain jujur apa adanya.
     */
    private fun updateRouteChip() {
        val chip = routeChip ?: return
        val eff = currentEffectiveIsolation()
        val zone = eff.timeZone ?: s("zona sistem", "system zone")
        val lang = eff.language ?: s("bahasa sistem", "system language")
        val state = vpnState
        val (text, bg, fg) = when {
            ipVerifiedOk(state, lastDirectIp) -> Triple(
                s(
                    "● $zone · $lang · IP terverifikasi OK",
                    "● $zone · $lang · IP verified OK"
                ),
                Color.argb(38, 52, 199, 89),
                if (night) Color.parseColor("#30d158")
                else Color.parseColor("#1a7f37")
            )
            state.status == VpnStatus.CONNECTED -> Triple(
                s(
                    "● $zone · $lang · VPN terhubung, IP belum " +
                        "terbukti berganti",
                    "● $zone · $lang · VPN connected, IP change " +
                        "not proven yet"
                ),
                Color.argb(38, 255, 149, 0),
                if (night) Color.parseColor("#ff9f0a")
                else Color.parseColor("#9a6200")
            )
            state.status == VpnStatus.CONNECTING -> Triple(
                s(
                    "● $zone · $lang · VPN menyambung… diblokir " +
                        "(fail-closed)",
                    "● $zone · $lang · VPN connecting… blocked " +
                        "(fail-closed)"
                ),
                Color.argb(38, 255, 149, 0),
                if (night) Color.parseColor("#ff9f0a")
                else Color.parseColor("#9a6200")
            )
            state.status == VpnStatus.FAILED -> Triple(
                s(
                    "● $zone · $lang · VPN gagal — trafik diblokir",
                    "● $zone · $lang · VPN failed — traffic blocked"
                ),
                Color.argb(38, 255, 59, 48),
                danger
            )
            else -> Triple(
                s(
                    "● $zone · $lang · VPN mati — IP asli",
                    "● $zone · $lang · VPN off — real IP"
                ),
                fillControl,
                inkSecondary
            )
        }
        chip.text = text
        chip.background = roundedBg(bg, 980)
        chip.setTextColor(fg)
        chip.contentDescription = s(
            "Rute internet: $text. Ketuk untuk membuka Privasi.",
            "Internet route: $text. Tap to open Privacy."
        )
    }


    /**
     * Banner pelacakan side chat baru: teks + satu tombol aksi
     * (Batalkan pelacakan / Urungkan / Tempel link…) + tutup.
     * Satu instance di Chat, satu di Project, selalu sinkron —
     * pengguna mengirim pesan pertama di Chat, tapi mungkin
     * kembali menengok Project selagi menunggu.
     */
    private fun buildTrackingBanner(): LinearLayout {
        val text = label("", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            isSingleLine = false
            ellipsize = null
        }
        val action = smallButton("") {
            trackingBannerAction?.invoke()
        }.apply {
            minHeight = dp(44)
            textSize = 14f
        }
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(
                Color.argb(38, 0, 113, 227), 12
            )
            setPadding(dp(12), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(12), dp(2), dp(12), dp(6)) }
            visibility = View.GONE
            addView(label("●", 12f, color = accent).apply {
                setPadding(0, 0, dp(8), 0)
            })
            addView(text)
            addView(action)
            addView(smallButton("×") {
                // Menutup banner saat melacak = batalkan juga;
                // banner hilang tapi pelacakan jalan terus akan
                // mengarsipkan chat tanpa sepengetahuan pengguna.
                if (newChatTracking != null) {
                    cancelNewSideChatTracking()
                } else {
                    hideTrackingBanner()
                }
            }.apply {
                minHeight = dp(44)
                minWidth = dp(44)
                background = roundedBg(Color.TRANSPARENT, 10)
                contentDescription = s("Tutup", "Dismiss")
            })
        }
        trackingBanners.add(banner)
        trackingBannerTexts.add(text)
        trackingBannerButtons.add(action)
        return banner
    }

    private fun showTrackingBanner(
        text: String,
        actionLabel: String,
        announce: Boolean = true,
        action: () -> Unit
    ) {
        trackingBannerToken++
        trackingBannerAction = action
        trackingBannerTexts.forEach { it.text = text }
        trackingBannerButtons.forEach {
            it.text = actionLabel
            it.contentDescription = actionLabel
        }
        trackingBanners.forEach {
            it.visibility = View.VISIBLE
            // Poll menyegarkan sisa waktu tiap 800ms; mengumumkan
            // tiap kali akan membanjiri pembaca layar.
            if (announce) it.announceForAccessibility(text)
        }
    }

    private fun hideTrackingBanner() {
        trackingBannerToken++
        trackingBannerAction = null
        trackingBanners.forEach { it.visibility = View.GONE }
    }

    /** Banner sesudah pelacakan selesai (tertangkap/timeout):
     *  tawaran aksi sebentar, lalu hilang sendiri. */
    private fun showTrackingResultBanner(
        text: String,
        actionLabel: String,
        action: () -> Unit
    ) {
        showTrackingBanner(text, actionLabel) {
            hideTrackingBanner()
            action()
        }
        val token = trackingBannerToken
        mainHandler.postDelayed({
            if (trackingBannerToken == token &&
                newChatTracking == null
            ) {
                hideTrackingBanner()
            }
        }, 12_000)
    }

    /** Segarkan teks banner pelacakan + sisa waktu (dipanggil
     *  tiap poll). Banner hasil tidak ditimpa. */
    private fun refreshTrackingBanner() {
        val tracking = newChatTracking ?: return
        val leftMs = (tracking.expiresAtMs -
            System.currentTimeMillis()).coerceAtLeast(0)
        val left = String.format(
            Locale.US, "%d:%02d",
            leftMs / 60_000, (leftMs % 60_000) / 1000
        )
        val text = if (tracking.newChatLoadPending) {
            s(
                "Rute sedang terblokir (fail-closed), halaman " +
                    "chat baru ${tracking.accountName} belum " +
                    "dimuat. Pelacakan ke project " +
                    "“${tracking.projectName}” menunggu rute " +
                    "aman. Sisa $left.",
                "The route is blocked (fail-closed), so " +
                    "${tracking.accountName}'s new-chat page " +
                    "has not loaded yet. Tracking into project " +
                    "“${tracking.projectName}” waits for a safe " +
                    "route. $left left."
            )
        } else {
            s(
                "Menunggu side chat barumu di " +
                    "${tracking.accountName} → project " +
                    "“${tracking.projectName}”. Kirim pesan " +
                    "pertama; chat-nya tersimpan sendiri. " +
                    "Sisa $left.",
                "Waiting for your new side chat in " +
                    "${tracking.accountName} → project " +
                    "“${tracking.projectName}”. Send the first " +
                    "message; it saves itself. $left left."
            )
        }
        showTrackingBanner(
            text,
            s("Batalkan pelacakan", "Cancel tracking"),
            announce = false
        ) { cancelNewSideChatTracking() }
    }

    /** Layar Chat: header akun + chip rute + halaman Muse. */
    private fun buildChatPage(): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvas)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(8), dp(2))
        }
        activeAvatar = label("", 14f, bold = true, color = Color.WHITE)
            .apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            }
        header.addView(activeAvatar)
        activeAccountLabel = label("", 17f, bold = true).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(8) }
            isClickable = true
            isFocusable = true
            minHeight = dp(44)
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = s(
                "Akun aktif. Ketuk untuk membuka daftar semua akun.",
                "Active account. Tap to open the full account list."
            )
            setOnClickListener { showTab(DeckTab.ACCOUNTS) }
        }
        header.addView(activeAccountLabel)
        fun navButton(
            text: String, desc: String, action: () -> Unit
        ): Button = smallButton(text, action).apply {
            textSize = 17f
            setTextColor(ink)
            background = roundedBg(Color.TRANSPARENT, 12)
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            contentDescription = desc
        }
        fun blockedToast() = toast(
            s(
                "Halaman ditahan (fail-closed): VPN belum terbukti tersambung, jadi navigasi halaman belum bisa dipakai.",
                "Page held (fail-closed): the VPN is not proven connected yet, so page navigation cannot be used yet."
            )
        )
        header.addView(navButton(
            "‹",
            s("Kembali ke halaman sebelumnya", "Back to the previous page")
        ) {
            val web = activeWebView()
            when {
                vpnState.blocked -> blockedToast()
                web != null && web.canGoBack() -> web.goBack()
                else -> toast(
                    s(
                        "Tidak ada halaman sebelumnya di akun ini.",
                        "No previous page on this account."
                    )
                )
            }
        })
        header.addView(navButton(
            "›",
            s("Maju ke halaman berikutnya", "Forward to the next page")
        ) {
            val web = activeWebView()
            when {
                vpnState.blocked -> blockedToast()
                web != null && web.canGoForward() -> web.goForward()
                else -> toast(
                    s(
                        "Tidak ada halaman berikutnya di akun ini.",
                        "No next page on this account."
                    )
                )
            }
        })
        fun noPageToast() = toast(
            s(
                "Belum ada halaman akun yang terbuka. Bangunkan/pilih akun di tab Akun dulu.",
                "No account page is open yet. Wake or pick an account in the Accounts tab first."
            )
        )
        header.addView(navButton(
            "⟳", s("Muat ulang halaman", "Reload the page")
        ) {
            when {
                vpnState.blocked -> blockedToast()
                activeWebView() != null -> activeWebView()?.reload()
                else -> noPageToast()
            }
        })
        header.addView(navButton(
            "⌂", s("Ke beranda Muse", "Go to the Muse home page")
        ) {
            when {
                vpnState.blocked -> blockedToast()
                activeWebView() != null ->
                    activeWebView()?.loadUrl(HOME_URL)
                else -> noPageToast()
            }
        })
        // Lonceng decision inbox: angka = akun yang menunggu
        // keputusanmu. Ketuk membuka Akun tersaring keputusan;
        // persetujuan tetap diklik di halaman akun itu.
        val bellFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        val bellButton = navButton(
            "🔔",
            s(
                "Kotak keputusan: akun yang menunggu persetujuan " +
                    "atau diduga macet.",
                "Decision inbox: accounts waiting for approval " +
                    "or possibly stuck."
            )
        ) { openHub(HubFilter.NEEDS_DECISION) }
        bellButton.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        bellFrame.addView(bellButton)
        bellBadge = label("", 11f, bold = true, color = Color.WHITE)
            .apply {
                gravity = Gravity.CENTER
                background = roundedBg(
                    Color.parseColor("#d70015"), 10
                )
                setPadding(dp(5), dp(1), dp(5), dp(1))
                minWidth = dp(20)
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                )
            }
        bellFrame.addView(bellBadge)
        header.addView(bellFrame)
        content.addView(header)

        // Chip rute selalu kelihatan di atas halaman chat.
        routeChip = label("", 13f, bold = true).apply {
            isSingleLine = false
            ellipsize = null
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(12), dp(2), dp(12), dp(6)) }
            setOnClickListener { showTab(DeckTab.PRIVACY) }
        }
        content.addView(routeChip)
        // Banner pelacakan side chat baru, di atas halaman:
        // kelihatan selagi pengguna mengetik pesan pertama.
        content.addView(buildTrackingBanner())

        // Coba lagi hanya tampil saat VPN gagal: satu baris penuh.
        retryButton = smallButton(
            s("Coba lagi sambungkan VPN", "Try connecting the VPN again")
        ) {
            val selected = profiles.firstOrNull {
                it.id == store.selectedProfileId
            }
            if (selected != null) requestConnect(selected) else toast(
                s(
                    "Belum ada profil VPN. Buka tab Privasi, lalu " +
                        "Impor file .conf.",
                    "No VPN profile yet. Open the Privacy tab, " +
                        "then Import .conf file."
                )
            )
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(12), 0, dp(12), dp(6)) }
        }
        content.addView(retryButton)

        if (testMediaKind != null || testAutofill || testArtifact) {
            // Hanya emulator CI (debug): hasil halaman uji
            // ditampilkan native supaya bisa diasersi dari UI dump.
            testResultText = label(
                "HASIL TES: menunggu…", 14f, bold = true
            ).apply { setPadding(dp(16), dp(4), dp(16), dp(6)) }
            content.addView(testResultText)
        }

        progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            visibility = View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)
            )
        }
        content.addView(progressBar)

        // Area WebView + overlay fail-closed (sebesar mungkin).
        webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setBackgroundColor(card)
        }
        val blockedContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        blockedOverlay = ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                blockedContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        blockedTitle = label(
            s("Menyambung VPN…", "Connecting VPN…"), 22f, bold = true
        ).apply { gravity = Gravity.CENTER }
        blockedMessage = label("", 15f, color = inkSecondary).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(18))
        }
        blockedContent.addView(blockedTitle)
        blockedContent.addView(blockedMessage)
        val overlayButtons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        overlayButtons.addView(smallButton(
            s("Coba lagi", "Try again")
        ) {
            val selected = profiles.firstOrNull {
                it.id == store.selectedProfileId
            }
            if (selected != null) requestConnect(selected) else toast(
                s(
                    "Belum ada profil VPN. Buka tab Privasi, lalu " +
                        "Impor file .conf.",
                    "No VPN profile yet. Open the Privacy tab, " +
                        "then Import .conf file."
                )
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        overlayButtons.addView(smallButton(
            s("Matikan VPN", "Turn VPN off")
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { onToggleOff() }
        })
        blockedContent.addView(overlayButtons)
        webContainer.addView(blockedOverlay)
        content.addView(webContainer)
        return content
    }

    /** Judul layar tab (File/Privasi/Setelan). */
    private fun pageTitle(text: String): TextView =
        label(text, 24f, bold = true).apply {
            isSingleLine = false
            ellipsize = null
            setPadding(0, dp(6), 0, dp(8))
        }

    /** Baris menu layar: teks UTUH (wrap), target >= 52dp. */
    private fun menuRow(text: String, action: () -> Unit): Button =
        smallButton("$text  ›", action).apply {
            maxLines = 6
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textSize = 16f
            setTextColor(ink)
            background = roundedBg(card, 16, hairline)
            minHeight = dp(56)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

    /** Baris Setelan kaya: ikon + judul + subjudul + chevron. */
    private fun menuRowRich(
        icon: String, title: String, subtitle: String,
        action: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(card, 16, hairline)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(64)
            isClickable = true
            isFocusable = true
            contentDescription = title
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { action() }
        }
        row.addView(label(icon, 22f).apply {
            gravity = Gravity.CENTER
            background = roundedBg(
                Color.argb(36, 124, 58, 237), 12
            )
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                dp(48), ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(12) }
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        texts.addView(label(title, 16f, bold = true))
        texts.addView(label(subtitle, 13f, color = inkSecondary))
        row.addView(texts)
        row.addView(label("›", 22f, color = accentCyan))
        return row
    }

    private fun sectionTitle(text: String): TextView =
        label(text.uppercase(), 13f, bold = true, color = accentCyan).apply {
            setPadding(dp(4), dp(18), dp(4), dp(6))
            isSingleLine = false
            ellipsize = null
        }

    /** Layar File: daftar unduhan + folder tujuan. */
    private fun buildFilesPage(): ScrollView {
        filesContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(24))
        }
        return ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            addView(filesContent)
        }
    }

    /** Bangun ulang isi layar File dari riwayat unduhan. */
    private fun refreshFiles() {
        val content = filesContent ?: return
        content.removeAllViews()
        content.addView(pageTitle(s("File", "Files")))
        content.addView(
            label(
                downloadFolderLabel() + "\n" + if (
                    store.downloadTreeUri != null
                ) {
                    s(
                        "Semua unduhan masuk folder custom itu " +
                            "(foto/video juga, bukan Galeri). " +
                            "Tekan lama foto/video di halaman " +
                            "Muse untuk Simpan/Bagikan. Ketuk " +
                            "file di bawah untuk Buka/Bagikan.",
                        "Every download goes to that custom " +
                            "folder (photos/videos too, not the " +
                            "Gallery). Long-press a photo/video " +
                            "on the Muse page to Save/Share. " +
                            "Tap a file below to Open/Share."
                    )
                } else {
                    s(
                        "Foto/video ada di Galeri, file lain di " +
                            "Downloads. Tekan lama foto/video di " +
                            "halaman Muse untuk Simpan/Bagikan. " +
                            "Ketuk file di bawah untuk Buka/Bagikan.",
                        "Photos/videos are in the Gallery, other " +
                            "files in Downloads. Long-press a " +
                            "photo/video on the Muse page to " +
                            "Save/Share. Tap a file below to " +
                            "Open/Share."
                    )
                },
                14f, color = inkSecondary
            ).apply {
                isSingleLine = false
                ellipsize = null
                setPadding(0, 0, 0, dp(6))
            }
        )
        val recent = store.recentDownloads()
        if (recent.isEmpty()) {
            content.addView(
                label(
                    s(
                        "Belum ada unduhan dari aplikasi ini.",
                        "No downloads from this app yet."
                    ),
                    15f, color = inkSecondary
                ).apply { setPadding(0, dp(12), 0, dp(12)) }
            )
        }
        val now = System.currentTimeMillis()
        for (item in recent) {
            content.addView(menuRow(
                "⬇ ${item.fileName}\n${item.location} · " +
                    relativeTimeShort(item.atMs, now, uiLang)
            ) {
                choiceDialog(
                    title = item.fileName,
                    message = item.location,
                    choices = listOf(
                        s("Buka", "Open"),
                        s("Bagikan…", "Share…")
                    ),
                    negativeLabel = s("Batal", "Cancel")
                ) { action ->
                    if (action == 0) {
                        openDownload(item.uri, item.mime)
                    } else {
                        shareDownload(item.uri, item.mime, item.fileName)
                    }
                }
            })
        }
        if (recent.isNotEmpty()) {
            content.addView(menuRow(
                s(
                    "Hapus daftar unduhan (file tetap ada)",
                    "Clear download list (files stay)"
                )
            ) {
                AlertDialog.Builder(this)
                    .setTitle(
                        s(
                            "Hapus daftar unduhan?",
                            "Clear the download list?"
                        )
                    )
                    .setMessage(
                        s(
                            "Hanya daftarnya di aplikasi ini yang dihapus. File yang sudah terunduh tetap ada di Galeri/Downloads/folder custom.",
                            "Only this app's list is cleared. Downloaded files stay in the Gallery/Downloads/your custom folder."
                        )
                    )
                    .setPositiveButton(
                        s("Hapus daftar", "Clear list")
                    ) { _, _ ->
                        store.clearRecentDownloads()
                        toast(
                            s(
                                "Daftar unduhan dihapus. File tetap ada.",
                                "Download list cleared. Files stay."
                            )
                        )
                        refreshFiles()
                        if (currentTab == DeckTab.PRIVACY) {
                            refreshPrivacy()
                        }
                    }
                    .setNegativeButton(s("Batal", "Cancel"), null)
                    .show()
            })
        }
        content.addView(sectionTitle(s("Folder", "Folder")))
        content.addView(menuRow(
            s("Pilih folder download", "Choose download folder")
        ) { downloadTreeLauncher.launch(null) })
        if (store.downloadTreeUri != null) {
            content.addView(menuRow(
                s(
                    "Kembali ke folder Downloads",
                    "Use the Downloads folder"
                )
            ) {
                store.downloadTreeUri?.let { old ->
                    try {
                        contentResolver
                            .releasePersistableUriPermission(
                                Uri.parse(old),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent
                                        .FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                    } catch (e: Exception) {
                        // Izin mungkin sudah dicabut sistem; lanjut.
                    }
                }
                store.downloadTreeUri = null
                toast(
                    s(
                        "Download kembali ke folder Downloads.",
                        "Downloads go to the Downloads folder again."
                    )
                )
                refreshFiles()
            })
        }
    }

    /**
     * Layar Privasi: kartu rute, switch VPN + impor/kelola
     * profil, fail-closed, ringkasan akun/RAM, unduhan
     * terakhir, isolasi + tes kebocoran.
     */
    private fun buildPrivacyPage(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(24))
        }
        content.addView(pageTitle(s("Privasi", "Privacy")))
        // Kartu rute: hijau hanya saat IP terverifikasi.
        routeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        routeCardTitle = label("", 20f, bold = true).apply {
            isSingleLine = false
            ellipsize = null
        }
        routeCard?.addView(routeCardTitle)
        statusText = label(
            s("VPN mati", "VPN off"), 16f, bold = true
        ).apply {
            isSingleLine = false
            ellipsize = null
            setPadding(0, dp(4), 0, 0)
        }
        routeCard?.addView(statusText)
        routeCardDetail = label("", 14f).apply {
            isSingleLine = false
            ellipsize = null
            setPadding(0, dp(4), 0, 0)
        }
        routeCard?.addView(routeCardDetail)
        ipText = label("IP: —", 12f, color = inkSecondary).apply {
            typeface = Typeface.MONOSPACE
            isSingleLine = false
            ellipsize = null
            setPadding(0, dp(6), 0, 0)
        }
        routeCard?.addView(ipText)
        content.addView(routeCard)

        vpnSwitch = SwitchCompat(this).apply {
            setText(R.string.vpn_label)
            textSize = 16f
            setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(52)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            contentDescription = s(
                "Saklar VPN. Nyalakan untuk memakai VPN, matikan " +
                    "untuk koneksi biasa.",
                "VPN switch. Turn on to use the VPN, off for a " +
                    "normal connection."
            )
            setOnCheckedChangeListener { _, checked ->
                if (checked == vpnState.vpnDesired) {
                    return@setOnCheckedChangeListener
                }
                if (checked) onToggleOn() else onToggleOff()
            }
        }
        content.addView(vpnSwitch)
        content.addView(menuRow(
            s("Impor file .conf", "Import .conf file")
        ) { importLauncher.launch(arrayOf("*/*")) })
        content.addView(menuRow(
            s("VPN gratis (Cloudflare WARP)", "Free VPN (Cloudflare WARP)")
        ) { createWarpProfile() })
        manageProfilesButton = menuRow("") { manageProfilesDialog() }
        content.addView(manageProfilesButton)
        content.addView(
            label(
                s(
                    "Android hanya mengizinkan satu VPN aktif; VPN " +
                        "ini menggantikan VPN aplikasi lain selama " +
                        "menyala, dan hanya trafik Muse Deck yang " +
                        "masuk tunnel.",
                    "Android allows only one active VPN; this VPN " +
                        "replaces another app's VPN while on, and " +
                        "only Muse Deck traffic enters the tunnel."
                ),
                12f, color = inkSecondary
            ).apply { setPadding(dp(4), dp(10), dp(4), 0) }
        )

        // Fail-closed: selalu nyala dan TIDAK bisa dimatikan.
        // Toggle-nya dikunci supaya tidak ada jalan diam-diam
        // membocorkan IP asli saat VPN diinginkan tapi belum
        // terbukti tersambung.
        content.addView(sectionTitle("Fail-closed"))
        val failClosedSwitch = SwitchCompat(this).apply {
            setText(s(
                "Fail-closed (selalu nyala)",
                "Fail-closed (always on)"
            ))
            textSize = 16f
            setTextColor(ink)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(52)
            setPadding(dp(12), 0, dp(12), 0)
            isChecked = true
            isEnabled = false
            contentDescription = s(
                "Fail-closed selalu nyala dan tidak bisa " +
                    "dimatikan: selama VPN diinginkan tapi IP " +
                    "belum terbukti berganti, halaman akun " +
                    "diblokir supaya IP asli tidak bocor.",
                "Fail-closed is always on and cannot be turned " +
                    "off: while the VPN is wanted but the IP " +
                    "change is not proven, account pages stay " +
                    "blocked so your real IP cannot leak."
            )
        }
        content.addView(failClosedSwitch)
        content.addView(
            label(
                s(
                    "Selama VPN menyambung/gagal, halaman akun " +
                        "diblokir — tidak pernah diam-diam jatuh " +
                        "ke IP asli. Ini tidak bisa dimatikan.",
                    "While the VPN is connecting or has failed, " +
                        "account pages stay blocked — never a " +
                        "silent fallback to your real IP. This " +
                        "cannot be turned off."
                ),
                13f, color = inkSecondary
            ).apply { setPadding(dp(4), dp(4), dp(4), 0) }
        )

        content.addView(sectionTitle(s("Ringkasan", "Summary")))
        privacySummaryText = label("", 15f).apply {
            isSingleLine = false
            ellipsize = null
            background = roundedBg(card, 14, hairline)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        content.addView(privacySummaryText)
        content.addView(sectionTitle(
            s("Unduhan terakhir", "Last download")
        ))
        lastDownloadText = label("", 15f).apply {
            isSingleLine = false
            ellipsize = null
            background = roundedBg(card, 14, hairline)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener { showTab(DeckTab.FILES) }
        }
        content.addView(lastDownloadText)

        content.addView(sectionTitle(
            s("Isolasi halaman", "Page isolation")
        ))
        content.addView(menuRow(
            s("Privasi / isolasi", "Privacy / isolation")
        ) { privacyDialog() })
        content.addView(menuRow(
            s("Tes kebocoran", "Leak test")
        ) { leakTestDialog() })
        return ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            addView(content)
        }
    }

    /** Segarkan teks dinamis layar Privasi (tanpa rebuild). */
    private fun refreshPrivacy() {
        val cardView = routeCard ?: return
        val eff = currentEffectiveIsolation()
        val state = vpnState
        val code = countryCodeForRoute(eff.timeZone, eff.language)
        val verified = ipVerifiedOk(state, lastDirectIp)
        val (bg, title) = when {
            verified -> Color.argb(38, 52, 199, 89) to s(
                "${code ?: "VPN"} · VPN on — IP terverifikasi",
                "${code ?: "VPN"} · VPN on — IP verified"
            )
            state.status == VpnStatus.CONNECTED ->
                Color.argb(38, 255, 149, 0) to s(
                    "${code ?: "VPN"} · VPN on — IP belum terbukti",
                    "${code ?: "VPN"} · VPN on — IP not proven yet"
                )
            state.status == VpnStatus.CONNECTING ->
                Color.argb(38, 255, 149, 0) to s(
                    "Menyambung VPN… (fail-closed)",
                    "Connecting VPN… (fail-closed)"
                )
            state.status == VpnStatus.FAILED ->
                Color.argb(38, 255, 59, 48) to s(
                    "VPN gagal — trafik diblokir",
                    "VPN failed — traffic blocked"
                )
            else -> fillControl to s(
                "VPN mati — IP asli",
                "VPN off — real IP"
            )
        }
        cardView.background = roundedBg(bg, 18)
        routeCardTitle?.text = title
        val selected = profiles.firstOrNull {
            it.id == store.selectedProfileId
        }
        routeCardDetail?.text = buildString {
            append(
                s("Timezone halaman: ", "Page timezone: ") +
                    (eff.timeZone ?: s("sistem HP", "phone system"))
            )
            append("\n")
            append(
                s("Bahasa halaman: ", "Page language: ") +
                    (eff.language ?: s("sistem HP", "phone system"))
            )
            append("\n")
            append(
                s("Rute: ", "Route: ") + when {
                    state.profileName != null -> state.profileName
                    selected != null -> selected.name
                    else -> s("belum ada profil", "no profile yet")
                }
            )
            if (verified) {
                append("\n")
                append(s(
                    "IP terverifikasi berganti dari IP asli.",
                    "IP verified changed from your real IP."
                ))
            }
        }
        val awake = accounts.count { !it.sleeping }
        val sleeping = accounts.size - awake
        val needs = accounts.count { account ->
            !account.sleeping &&
                agentTracker.statusFor(account.id, false)
                    .needsDecision()
        }
        // RAM proses aplikasi sekarang (PSS), diukur — bukan
        // tebakan per akun.
        val memInfo = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(memInfo)
        val ramMb = memInfo.totalPss / 1024
        privacySummaryText?.text = s(
            "Akun aktif (bangun): $awake · Tidur: $sleeping · " +
                "Perlu keputusan: $needs\n" +
                "RAM aplikasi sekarang: ±$ramMb MB " +
                "(akun tidur tidak memakai WebView)",
            "Awake accounts: $awake · Sleeping: $sleeping · " +
                "Needs decision: $needs\n" +
                "App RAM now: ±$ramMb MB " +
                "(sleeping accounts use no WebView)"
        )
        val last = store.recentDownloads().firstOrNull()
        lastDownloadText?.text = if (last == null) {
            s(
                "Belum ada unduhan. Ketuk untuk membuka tab File.",
                "No downloads yet. Tap to open the Files tab."
            )
        } else {
            "⬇ ${last.fileName}\n${last.location} · " +
                relativeTimeShort(
                    last.atMs, System.currentTimeMillis(), uiLang
                ) + s(
                    "\nKetuk untuk membuka tab File.",
                    "\nTap to open the Files tab."
                )
        }
        lastDownloadText?.contentDescription =
            lastDownloadText?.text
        updateManageProfilesLabel()
    }

    /** Layar Setelan: semua pengaturan lama, teks utuh. */
    private fun buildSettingsPage(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(24))
        }
        content.addView(pageTitle(s("Setelan", "Settings")))
        content.addView(sectionTitle(s("Tim & Ruang", "Team & Rooms")))
        content.addView(menuRowRich(
            "👥",
            s("Ruang Grup & Broadcast", "Group Room & Broadcast"),
            s(
                "Chat grup Director + peran Muse, kirim ke semua akun",
                "Group chat for Director + Muse roles, send to all accounts"
            )
        ) { roomBroadcastDialog() })
        content.addView(menuRowRich(
            "💾",
            s("Backup Pindah HP", "Phone-Move Backup"),
            s(
                "Ekspor/impor akun, peran, room, sesi — terenkripsi kata sandi",
                "Export/import accounts, roles, rooms, sessions — password-encrypted"
            )
        ) { backupDialog() })
        content.addView(sectionTitle(s("Koneksi & Privasi", "Connection & Privacy")))
        content.addView(menuRowRich(
            "🛡",
            s("Jalur internet / VPN", "Internet route / VPN"),
            s("Tab Privasi: WARP, WireGuard, proxy", "Privacy tab: WARP, WireGuard, proxy")
        ) { showTab(DeckTab.PRIVACY) })
        content.addView(menuRowRich(
            "🔒",
            s("Privasi halaman", "Page privacy"),
            s(
                "Timezone, bahasa, lokasi, mic/kamera",
                "Timezone, language, location, mic/camera"
            )
        ) { privacyDialog() })
        content.addView(menuRowRich(
            "🧪",
            s("Tes kebocoran IP/timezone", "IP/timezone leak test"),
            s("Cek IP publik yang terlihat situs", "Check the public IP sites see")
        ) { leakTestDialog() })
        content.addView(sectionTitle(s("Aplikasi", "App")))
        content.addView(menuRowRich(
            "🌐",
            s("Bahasa tampilan", "Display language"),
            s("Indonesia / English", "Indonesian / English")
        ) { languageDialog() })
        content.addView(menuRowRich(
            "🔔",
            s("Notifikasi", "Notifications"),
            s("VPN, download, agent", "VPN, downloads, agent")
        ) { notificationsDialog() })
        content.addView(menuRowRich(
            "📁",
            s("Unduhan", "Downloads"),
            s("Tab File: daftar + folder tujuan", "Files tab: list + destination folder")
        ) { showTab(DeckTab.FILES) })
        content.addView(menuRowRich(
            "⬆️",
            s("Pembaruan aplikasi", "App updates"),
            s("Cek versi terbaru", "Check for a newer version")
        ) { updatesDialog() })
        content.addView(menuRowRich(
            "🩺",
            s("Diagnostik", "Diagnostics"),
            s("Laporan untuk dibagikan", "Report to share")
        ) { diagnosticsDialog() })
        content.addView(menuRowRich(
            "🎓",
            s("Ulangi tour", "Replay the tour"),
            s("Panduan singkat aplikasi", "Short app walkthrough")
        ) { showTourReplay() })
        content.addView(
            label(
                "Muse Deck ${BuildConfig.VERSION_NAME}",
                13f, color = inkSecondary
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, 0)
            }
        )
        return ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            addView(content)
        }
    }


    /**
     * Room & broadcast: halaman FULL-SCREEN (overlay ScrollView di
     * rootFrame), bukan dialog sempit. Daftar room tersimpan di
     * prefs "roomchat" terenkripsi Keystore ("rooms_json_enc",
     * token di dalamnya); plaintext lama ("rooms_json"/"invite")
     * dimigrasi lalu dihapus pada kunjungan pertama. Semua target sentuh
     * >= 48dp, teks wrap (tidak pernah ellipsize), font besar.
     * Kunci rahasia (sb_secret_/service_role) ditolak: aplikasi
     * hanya boleh memegang anon/publishable key, akses room lewat
     * RPC ber-token. Tidak ada nama orang yang di-hardcode: nama
     * pemilik/member selalu dari isian pengguna atau link undangan.
     */

    // ---------------- Backup pindah HP ----------------
    // Satu file terenkripsi kata sandi (Backup.kt) berisi seluruh
    // konfigurasi: akun + peran, room + token, Supabase, series
    // bible, papan episode, ledger Flow, profil VPN, dan cookie
    // sesi muse.ai per akun. File tidak pernah diunggah aplikasi;
    // pengguna memilih lokasi simpan lewat SAF / share sheet.

    private val backupSaveLauncher =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            val prefs = getSharedPreferences("musedeck", MODE_PRIVATE)
            val text = prefs.safeString("pending_backup_text", null)
            prefs.edit().remove("pending_backup_text").apply()
            if (uri == null || text.isNullOrEmpty()) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("stream kosong")
                toast(
                    s(
                        "✅ Backup tersimpan. Jaga file + kata sandinya seperti kunci akun.",
                        "✅ Backup saved. Guard the file + password like account keys."
                    )
                )
            } catch (e: Exception) {
                toast(
                    s(
                        "Backup gagal disimpan: ${e.message}",
                        "Backup could not be saved: ${e.message}"
                    )
                )
            }
        }

    private val backupImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = try {
                contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } catch (e: Exception) {
                null
            }
            if (text.isNullOrBlank() || text.length > 20 * 1024 * 1024) {
                toast(
                    s(
                        "File backup tidak terbaca atau terlalu besar.",
                        "Backup file unreadable or too large."
                    )
                )
                return@registerForActivityResult
            }
            // Format dicek dulu, kata sandi diminta sesudahnya —
            // file yang salah tidak boleh terlihat seperti kata
            // sandi yang salah.
            try {
                BackupCrypto.validateFormat(text)
            } catch (e: Exception) {
                toast(e.message ?: "File ini bukan backup Tim Drama Muse.")
                return@registerForActivityResult
            }
            backupPasswordDialog(import = true) { password ->
                try {
                    val payload = JSONObject(
                        BackupCrypto.decrypt(password, text)
                    )
                    confirmBackupRestore(payload)
                } catch (e: Exception) {
                    toast(e.message ?: "Backup tidak bisa dibuka.")
                }
            }
        }

    private fun prefsToJson(
        prefs: android.content.SharedPreferences,
        exclude: Set<String> = emptySet()
    ): JSONObject {
        val obj = JSONObject()
        for ((key, value) in prefs.all) {
            if (key in exclude) continue
            when (value) {
                is String -> obj.put(key, value)
                is Int -> obj.put(key, value)
                is Long -> obj.put(key, value)
                is Float -> obj.put(key, value.toDouble())
                is Boolean -> obj.put(key, value)
                is Set<*> -> obj.put(
                    key,
                    org.json.JSONArray(value.map { it.toString() })
                )
            }
        }
        return obj
    }

    private fun applyPrefsJson(
        prefs: android.content.SharedPreferences,
        obj: JSONObject
    ) {
        // Tipe dipaksa dulu (BackupPrefs): angka JSON kecil
        // terbaca Integer dan getter getLong meledak
        // ClassCastException tiap aplikasi dibuka.
        val editor = prefs.edit()
        for ((key, value) in BackupPrefs.sanitize(obj)) {
            when (value) {
                is String -> editor.putString(key, value)
                is Long -> editor.putLong(key, value)
                is Double -> editor.putFloat(key, value.toFloat())
                is Boolean -> editor.putBoolean(key, value)
            }
        }
        editor.commit()
    }

    /** Payload backup lengkap (belum terenkripsi; hanya di memori). */
    private fun buildBackupPayload(): JSONObject {
        flushCookies()
        val payload = JSONObject()
        payload.put("app", "Tim Drama Muse")
        payload.put("exportedAtMs", System.currentTimeMillis())
        payload.put("versionName", BuildConfig.VERSION_NAME)

        // Akun, folder, project, isolasi, bahasa, notifikasi.
        // URI folder download tidak ikut: izin SAF tidak pindah HP.
        payload.put(
            "musedeckPrefs",
            prefsToJson(
                getSharedPreferences("musedeck", MODE_PRIVATE),
                exclude = setOf("downloadTreeUri", "pending_backup_text")
            )
        )

        // Peran, papan episode, series bible, ledger Flow, Talk.
        val dramaPrefs = getSharedPreferences("timdrama", MODE_PRIVATE)
        val dramaJson = prefsToJson(
            dramaPrefs, exclude = setOf("talk_token_enc")
        )
        val talkEnc = dramaPrefs.safeString("talk_token_enc", "").orEmpty()
        if (talkEnc.isNotBlank()) {
            try {
                // Didekripsi hanya untuk masuk file backup
                // terenkripsi kata sandi; di HP tujuan dienkripsi
                // ulang dengan Keystore HP itu.
                dramaJson.put("talk_token", store.decryptSecret(talkEnc))
            } catch (e: Exception) {
                // Token lama tidak terbaca: backup jalan tanpa dia.
            }
        }
        payload.put("timdramaPrefs", dramaJson)

        // Room grup: Supabase + daftar room beserta tokennya.
        val roomPrefs = getSharedPreferences("roomchat", MODE_PRIVATE)
        val roomJson = JSONObject()
        roomJson.put(
            "url",
            roomPrefs.safeString("url", "").orEmpty()
                .ifEmpty { TUNNEL_ROOM_URL }
        )
        roomJson.put(
            "anon",
            roomPrefs.safeString("anon", "").orEmpty()
                .ifEmpty { LOCAL_ROOM_ANON }
        )
        roomJson.put("draft", roomPrefs.safeString("draft", "").orEmpty())
        roomJson.put(
            "aiActivated",
            roomPrefs.safeString("ai_activated", "{}").orEmpty()
        )
        val roomsEnc = roomPrefs.safeString("rooms_json_enc", null)
        val roomsPlain = when {
            !roomsEnc.isNullOrBlank() -> try {
                store.decryptSecret(roomsEnc)
            } catch (e: Exception) {
                "[]"
            }
            else -> roomPrefs.safeString("rooms_json", "[]") ?: "[]"
        }
        roomJson.put("roomsJson", roomsPlain)
        payload.put("roomchat", roomJson)

        // Profil VPN beserta isi .conf-nya (rahasia, hanya di
        // dalam file backup terenkripsi).
        val vpnArr = org.json.JSONArray()
        for (profile in profiles) {
            try {
                vpnArr.put(
                    JSONObject()
                        .put("id", profile.id)
                        .put("name", profile.name)
                        .put("endpoint", profile.endpoint)
                        .put("conf", store.readConfText(profile.id))
                )
            } catch (e: Exception) {
                // Profil rusak dilewati, bukan menggagalkan backup.
            }
        }
        payload.put("vpnProfiles", vpnArr)
        payload.put("selectedProfileId", store.selectedProfileId ?: "")

        // Cookie sesi muse.ai per akun: gabungan cookie hidup di
        // profil WebView + cookie impor tersimpan. Ini yang bikin
        // pindah HP tanpa login ulang (selama sesi belum kedaluwarsa
        // / dicabut server).
        val cookiesObj = JSONObject()
        for (account in accounts) {
            val merged = linkedMapOf<String, ImportedCookie>()
            for (cookie in store.loadAccountCookies(account.id)) {
                merged[cookie.name] = cookie
            }
            val live = cookieHeader(account.id, "https://muse.ai/")
            if (!live.isNullOrBlank()) {
                try {
                    for (cookie in parseCookieImport(live)) {
                        merged[cookie.name] = cookie
                    }
                } catch (e: Exception) {
                    // Header cookie aneh: pakai yang tersimpan saja.
                }
            }
            if (merged.isNotEmpty()) {
                cookiesObj.put(
                    account.id, serializeCookies(merged.values.toList())
                )
            }
        }
        payload.put("accountCookies", cookiesObj)
        return payload
    }

    private fun backupPasswordDialog(
        import: Boolean,
        onPassword: (CharArray) -> Unit
    ) {
        val input = EditText(this).apply {
            hint = s("Kata sandi backup", "Backup password")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val confirmInput = EditText(this).apply {
            hint = s("Ulangi kata sandi", "Repeat password")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(input)
            if (!import) addView(confirmInput)
        }
        AlertDialog.Builder(this)
            .setTitle(
                if (import) {
                    s("🔐 Buka Backup", "🔐 Open Backup")
                } else {
                    s("🔐 Kata Sandi Backup", "🔐 Backup Password")
                }
            )
            .setMessage(
                if (import) {
                    s(
                        "Masukkan kata sandi file backup ini.",
                        "Enter this backup file's password."
                    )
                } else {
                    s(
                        "Backup berisi token room, profil VPN, dan cookie sesi akun — setara kunci masuk. Enkripsi AES-256 dengan kata sandi ini (min. 8 karakter). Lupa kata sandi = backup tidak bisa dibuka. File tidak diunggah ke mana pun.",
                        "The backup holds room tokens, VPN profiles, and account session cookies — equal to sign-in keys. It is AES-256 encrypted with this password (min. 8 characters). A forgotten password cannot be recovered. The file is never uploaded."
                    )
                }
            )
            .setView(box)
            .setNegativeButton(s("Batal", "Cancel"), null)
            .setPositiveButton(
                if (import) s("Buka", "Open") else s("Buat Backup", "Create Backup")
            ) { _, _ ->
                val password = input.text.toString()
                when {
                    password.length < 8 -> toast(
                        s(
                            "Kata sandi minimal 8 karakter.",
                            "Password must be at least 8 characters."
                        )
                    )
                    !import && password != confirmInput.text.toString() ->
                        toast(
                            s(
                                "Kata sandi tidak sama, coba lagi.",
                                "Passwords do not match, try again."
                            )
                        )
                    else -> onPassword(password.toCharArray())
                }
            }
            .show()
    }

    private fun exportBackup() {
        backupPasswordDialog(import = false) { password ->
            try {
                val text = BackupCrypto.encrypt(
                    password, buildBackupPayload().toString()
                )
                // Teks sudah terenkripsi kata sandi: aman menunggu
                // picker SAF walau proses mati di tengah.
                getSharedPreferences("musedeck", MODE_PRIVATE).edit()
                    .putString("pending_backup_text", text).commit()
                val stamp = java.text.SimpleDateFormat(
                    "yyyyMMdd-HHmm", java.util.Locale.US
                ).format(java.util.Date())
                backupSaveLauncher.launch(
                    "timdrama-backup-$stamp.json"
                )
            } catch (e: Exception) {
                toast(
                    s(
                        "Backup gagal dibuat: ${e.message}",
                        "Backup could not be created: ${e.message}"
                    )
                )
            }
        }
    }

    private fun confirmBackupRestore(payload: JSONObject) {
        val accountCount = try {
            org.json.JSONArray(
                payload.optJSONObject("musedeckPrefs")
                    ?.optString("accounts", "[]") ?: "[]"
            ).length()
        } catch (e: Exception) {
            0
        }
        val roomCount = try {
            org.json.JSONArray(
                payload.optJSONObject("roomchat")
                    ?.optString("roomsJson", "[]") ?: "[]"
            ).length()
        } catch (e: Exception) {
            0
        }
        // Backup yang menunjuk Supabase lama tidak langsung
        // dipakai: tanya dulu, pilihan yang disorot (tombol
        // utama) tunnel ke server lokal. Backup yang sudah
        // lokal/tunnel dipakai apa adanya tanpa pertanyaan ini.
        val backupRoom = payload.optJSONObject("roomchat")
        val backupUrls = mutableListOf(
            backupRoom?.optString("url", "").orEmpty()
        )
        try {
            val saved = org.json.JSONArray(
                backupRoom?.optString("roomsJson", "[]") ?: "[]"
            )
            for (i in 0 until saved.length()) {
                backupUrls.add(
                    saved.optJSONObject(i)?.optString("url", "")
                        .orEmpty()
                )
            }
        } catch (e: Exception) {
            // roomsJson rusak: URL bersama saja yang dicek.
        }
        val needsChoice = roomUrlsNeedServerChoice(backupUrls)
        val supabaseLabel = roomServerLabel(
            backupUrls.firstOrNull { isSupabaseRoomUrl(it) }
                .orEmpty()
        )
        fun restore(useLocal: Boolean) {
                try {
                    applyBackupPayload(payload, useLocal)
                    toast(
                        s(
                            "✅ Backup dipulihkan, aplikasi dimulai ulang.",
                            "✅ Backup restored, restarting the app."
                        )
                    )
                    recreate()
                } catch (e: Exception) {
                    toast(
                        s(
                            "Restore gagal: ${e.message}",
                            "Restore failed: ${e.message}"
                        )
                    )
                }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(
                if (needsChoice) {
                    s(
                        "⚠ Backup menunjuk Supabase lama",
                        "⚠ Backup points at the old Supabase"
                    )
                } else {
                    s("Pulihkan Backup?", "Restore Backup?")
                }
            )
            .setMessage(
                s(
                    "Backup berisi $accountCount akun dan $roomCount room. Memulihkan MENGGANTI konfigurasi aplikasi ini (akun, peran, room, VPN, sesi). Auto-approve dimatikan demi keamanan. Aplikasi akan dimulai ulang sesudahnya." +
                        if (needsChoice) {
                            "\n\nBackup ini menunjuk Supabase lama (${supabaseLabel}). Room sekarang berjalan di server lokal lewat tunnel ($TUNNEL_ROOM_URL). Pakai tunnel dengan token room yang sama persis, atau tetap pakai Supabase lama?"
                        } else {
                            ""
                        },
                    "This backup holds $accountCount accounts and $roomCount rooms. Restoring REPLACES this app's configuration (accounts, roles, rooms, VPN, sessions). Auto-approve is forced off for safety. The app restarts afterwards." +
                        if (needsChoice) {
                            "\n\nThis backup points at the old Supabase (${supabaseLabel}). Rooms now run on the local server through the tunnel ($TUNNEL_ROOM_URL). Use the tunnel with the exact same room tokens, or keep the old Supabase?"
                        } else {
                            ""
                        }
                )
            )
            .setNegativeButton(s("Batal", "Cancel"), null)
        if (needsChoice) {
            builder.setNeutralButton(
                s("Tetap Supabase lama", "Keep old Supabase")
            ) { _, _ -> restore(useLocal = false) }
            builder.setPositiveButton(
                s("Pulihkan + pakai tunnel", "Restore + use tunnel")
            ) { _, _ -> restore(useLocal = true) }
        } else {
            builder.setPositiveButton(
                s("Pulihkan", "Restore")
            ) { _, _ -> restore(useLocal = true) }
        }
        builder.show()
    }

    private fun applyBackupPayload(
        payload: JSONObject,
        useLocal: Boolean = true
    ) {
        // 1) Prefs utama. Auto-approve dipaksa mati (aturan repo:
        // backup import tidak boleh menghidupkannya diam-diam).
        val musedeck = payload.optJSONObject("musedeckPrefs")
            ?: JSONObject()
        try {
            val arr = org.json.JSONArray(
                musedeck.optString("accounts", "[]")
            )
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.put("autoApproveEnabled", false)
            }
            musedeck.put("accounts", arr.toString())
        } catch (e: Exception) {
            // Daftar akun rusak: biarkan loader yang menyaring.
        }
        applyPrefsJson(
            getSharedPreferences("musedeck", MODE_PRIVATE), musedeck
        )

        // 2) Drama: peran, bible, papan episode, ledger, Talk.
        val drama = payload.optJSONObject("timdramaPrefs") ?: JSONObject()
        val talkToken = drama.optString("talk_token", "")
        drama.remove("talk_token")
        val dramaPrefs = getSharedPreferences("timdrama", MODE_PRIVATE)
        applyPrefsJson(dramaPrefs, drama)
        if (talkToken.isNotBlank()) {
            dramaPrefs.edit()
                .putString("talk_token_enc", store.encryptSecret(talkToken))
                .commit()
        }

        // 3) Room grup + Supabase. Token room dienkripsi ulang
        // dengan Keystore HP ini, tidak pernah plaintext.
        val room = payload.optJSONObject("roomchat") ?: JSONObject()
        // Pilihan server dari dialog import: Supabase lama hanya
        // dipakai bila pengguna memang memilihnya. Override
        // per-room yang menunjuk Supabase dibersihkan saat memilih
        // tunnel supaya tidak ada room yang diam-diam tertinggal
        // di Supabase; token room tidak berubah.
        val (resolvedUrl, resolvedAnon) = resolveImportedRoomServer(
            room.optString("url", ""), room.optString("anon", ""),
            useLocal
        )
        var roomsJson = room.optString("roomsJson", "[]")
            .ifBlank { "[]" }
        try {
            val saved = org.json.JSONArray(roomsJson)
            for (i in 0 until saved.length()) {
                val item = saved.optJSONObject(i) ?: continue
                val itemUrl = item.optString("url", "")
                // Override loopback (alamat VPS) selalu
                // dibersihkan di HP supaya room ikut tunnel;
                // override Supabase dibersihkan saat memilih
                // tunnel. Token room tidak berubah.
                if (roomServerKind(itemUrl) == RoomServerKind.LOKAL ||
                    (useLocal && isSupabaseRoomUrl(itemUrl))
                ) {
                    item.put("url", "")
                    item.put("anon", "")
                }
            }
            roomsJson = saved.toString()
        } catch (e: Exception) {
            // roomsJson rusak: biarkan loader yang menyaring.
        }
        getSharedPreferences("roomchat", MODE_PRIVATE).edit()
            .putString("url", resolvedUrl)
            .putString("anon", resolvedAnon)
            .putString("draft", room.optString("draft", ""))
            .putString(
                "ai_activated",
                room.optString("aiActivated", "{}").ifBlank { "{}" }
            )
            .putString(
                "rooms_json_enc",
                store.encryptSecret(roomsJson)
            )
            .remove("rooms_json")
            .remove("invite")
            .putBoolean("rooms_migrated", true)
            .commit()
        embeddedRoomPage = null
        activeRoomPage = null

        // 4) Profil VPN: ganti seluruhnya dengan isi backup.
        for (profile in store.loadProfiles()) {
            store.deleteProfile(profile.id)
        }
        val vpnArr = payload.optJSONArray("vpnProfiles")
        var firstProfileId: String? = null
        if (vpnArr != null) {
            for (i in 0 until vpnArr.length()) {
                val item = vpnArr.optJSONObject(i) ?: continue
                val conf = item.optString("conf", "")
                if (conf.isBlank()) continue
                try {
                    val created = store.addProfile(
                        item.optString("name", "Profil VPN"),
                        conf,
                        item.optString("endpoint", "")
                    )
                    if (firstProfileId == null) {
                        firstProfileId = created.id
                    }
                } catch (e: Exception) {
                    // Satu profil rusak tidak menggagalkan restore.
                }
            }
        }
        store.selectedProfileId = firstProfileId
        profiles = store.loadProfiles()

        // 5) Cookie sesi per akun: simpan terenkripsi + suntikkan
        // ke profil WebView supaya langsung masuk tanpa login.
        val cookiesObj = payload.optJSONObject("accountCookies")
        if (cookiesObj != null) {
            val ids = cookiesObj.keys()
            while (ids.hasNext()) {
                val accountId = ids.next()
                try {
                    val cookies = parseCookieImport(
                        cookiesObj.optString(accountId, "")
                    )
                    if (cookies.isNotEmpty()) {
                        store.saveAccountCookies(accountId, cookies)
                        injectStoredCookies(accountId)
                    }
                } catch (e: Exception) {
                    // Cookie satu akun rusak: akun itu login ulang,
                    // restore lain tetap jalan.
                }
            }
        }
        accounts = store.loadAccounts()
    }

    private fun backupDialog() {
        AlertDialog.Builder(this)
            .setTitle(s("💾 Backup Pindah HP", "💾 Phone-Move Backup"))
            .setMessage(
                s(
                    "Ekspor: satu file terenkripsi kata sandi berisi akun + peran, room grup + token, Supabase, series bible, papan episode, ledger Flow, profil VPN, dan cookie sesi (pindah HP tanpa login ulang selama sesi masih berlaku).\n\nImpor di HP baru: pasang aplikasi ini, buka menu ini, pilih file backup, masukkan kata sandi.\n\nFile setara kunci akun — simpan di tempat aman, jangan dibagikan ke siapa pun.",
                    "Export: one password-encrypted file with accounts + roles, group rooms + tokens, Supabase, series bible, episode board, Flow ledger, VPN profiles, and session cookies (move phones without signing in again while sessions stay valid).\n\nImport on the new phone: install this app, open this menu, pick the backup file, enter the password.\n\nThe file equals account keys — store it safely, never share it."
                )
            )
            .setNegativeButton(s("Tutup", "Close"), null)
            .setNeutralButton(s("Impor Backup", "Import Backup")) { _, _ ->
                backupImportLauncher.launch(
                    arrayOf("application/json", "text/plain", "*/*")
                )
            }
            .setPositiveButton(s("Ekspor Backup", "Export Backup")) { _, _ ->
                exportBackup()
            }
            .show()
    }


    private fun roomBroadcastDialog() {
        // Ruang grup sekarang tab sendiri di navigasi bawah:
        // satu ketuk dari mana pun, posisi chat tidak hilang
        // saat pindah tab lalu kembali.
        showTab(DeckTab.GROUP)
    }

    /** Buat RoomPage tertanam di tab Grup sekali, lalu pakai terus. */
    private fun ensureEmbeddedRoomPage() {
        val page = groupPage ?: return
        val existing = embeddedRoomPage
        if (existing != null) {
            existing.onTabShown()
            return
        }
        val roomPage = RoomPage(page, embedded = true)
        embeddedRoomPage = roomPage
        roomPage.show()
    }

    /**
     * One open Room & broadcast page. A class (not a pile of local
     * functions) so renderers and actions can call each other in
     * any order; it lives only while the overlay is on screen and
     * its poll loop is stopped on close.
     */
    /** One picked roomchat attachment waiting to send. */
    private class PendingMedia(
        val uri: Uri,
        val name: String,
        val kind: String,
        val mime: String,
        val bytes: ByteArray,
        val clientId: String = UUID.randomUUID().toString()
    )

    private inner class RoomPage(
        private var frame: FrameLayout,
        private val embedded: Boolean = false
    ) {
        private val prefs = getSharedPreferences("roomchat", MODE_PRIVATE)
        // Rooms carry member tokens: at rest they live only in the
        // Keystore-encrypted "rooms_json_enc" blob. Plaintext
        // "rooms_json"/"invite" from older builds are read once
        // here / in migrateLegacyInvite, then scrubbed by
        // persistAll. A blob that no longer decrypts (keystore key
        // gone) is preserved untouched instead of overwritten with
        // an empty list: the rooms are unrecoverable either way,
        // but destroying the blob helps nobody.
        private var roomsDecryptFailed: Boolean = false
        private var rooms: MutableList<SavedRoom> = loadSavedRooms()
        // Instalasi baru / belum ada URL tersimpan: default tunnel
        // ke server lokal, bukan Supabase. URL tersimpan (termasuk
        // Supabase lama pilihan pengguna) tidak diubah diam-diam.
        // Migrasi link legacy sekali jalan tetap dihormati: selama
        // belum termigrasi dan ada link legacy, biar migrate yang
        // mengisi dari link itu.
        private var sharedUrl: String =
            prefs.safeString("url", "").orEmpty().ifEmpty {
                if (prefs.safeBoolean("rooms_migrated", false) ||
                    prefs.safeString("invite", "").isNullOrEmpty()
                ) TUNNEL_ROOM_URL else ""
            }
        private var sharedAnon: String =
            prefs.safeString("anon", "").orEmpty().ifEmpty {
                if (sharedUrl == TUNNEL_ROOM_URL) LOCAL_ROOM_ANON
                else ""
            }

        private var overlay: FrameLayout? = null
        private var backCallback: OnBackPressedCallback? = null
        // rootBox fills the overlay; `content` is the current
        // append target (scroll column for list/manage, rootBox
        // itself for the chat layout with sticky composer).
        private lateinit var rootBox: LinearLayout
        private lateinit var content: LinearLayout
        private var pageScroll: ScrollView? = null
        private var chatScroll: ScrollView? = null
        // Scroll daftar pesan: stick = pembaca menempel di bawah
        // (pesan baru ikut turun). pendingInitial = room baru
        // dibuka, muat pertama wajib mendarat di pesan terbaru
        // sesudah layout selesai, bukan sebelum. forceBottomOnce
        // = pesan sendiri baru terkirim. savedChatScrollY =
        // posisi baca sebelum render ulang penuh, dipulihkan
        // apa adanya kalau pembaca sedang di atas.
        private var chatStickToBottom: Boolean = true
        private var chatPendingInitialScroll: Boolean = true
        private var chatForceBottomOnce: Boolean = false
        private var savedChatScrollY: Int = 0
        private var chatRebuilding: Boolean = false
        private var jumpToBottomButton: Button? = null
        // Detail screen: "chat" (group-chat bubbles + sticky
        // composer) or "manage" (members/tasks/export/settings).
        private var detailPanel: String = "chat"
        // AI members the Director just mentioned, awaiting a
        // reply: member name -> deadline ms. Only the Director's
        // own sends create entries (agents never trigger the
        // typing line, and the agent protocol itself stops
        // agent-to-agent loops), one entry per member per send.
        // Pending mention persisten (prefs "pending_ai_work"):
        // kunci "slug|Peran" -> sejak kapan + baseline pesan.
        // Bertahan keluar-masuk room dan restart app, dibersihkan
        // saat peran itu membalas sesudah baseline.
        private val pendingWork: MutableMap<String, PendingWork> =
            pendingWorkFromJson(prefs.safeString("pending_ai_work", null))
        private val lateAnnounced = mutableSetOf<String>()
        private var typingView: TextView? = null
        private var progressBox: LinearLayout? = null
        private var progressExpanded: Boolean = true

        private var openSlug: String? = null
        private var statusMsg: String = ""
        private var statusError: Boolean = false
        // Server rejected this device's name/token: show the
        // recovery card (paste invite / restore backup /
        // diagnostics) instead of a dead-end error banner.
        private var tokenMismatch: Boolean = false
        private var busy: Boolean = false
        private var loading: Boolean = false
        // Refresh generation: bumped on every refresh start and on
        // navigation (open/back/close). A slow refresh for room A
        // finishing after room B opened must not paint or persist
        // over B, and must not clear B's loading flag.
        @Volatile
        private var refreshSeq: Int = 0
        private var oldSchemaWarned: Boolean = false
        // Retained (not just warned once): new-schema-only buttons
        // check this at click time. Reset when another room opens;
        // refreshDetail re-derives it from room_info vs the join
        // fallback on every load.
        private var oldSchema: Boolean = false
        private var lastHeartbeatMs: Long = 0L

        // Detail-screen data (for the currently open room only).
        private var info: JSONObject? = null
        private var members: JSONArray = JSONArray()
        private var tasks: JSONArray = JSONArray()
        private var messages: MutableList<JSONObject> = mutableListOf()
        private var lastMessageId: Long = 0L
        // Quoted reply being composed (real server reply_to).
        private var replyToId: Long = 0L
        private var replyToFrom: String = ""
        private var replyToExcerpt: String = ""
        private var detailLoaded: Boolean = false

        // Form drafts survive re-renders (mode chips, polling, ...).
        private var setupExpanded: Boolean =
            sharedUrl.isEmpty() || sharedAnon.isEmpty()
        private var createTitle: String = ""
        private var createName: String = ""
        private var createMode: String = "parallel"
        private var joinLink: String = ""
        private var joinName: String = ""
        private var broadcastDraft: String =
            prefs.safeString("draft", "").orEmpty()
        private var broadcastResult: String = ""
        private var addMemberName: String = ""
        private var addMemberRole: String = "agent"
        private var taskTitle: String = ""
        private var taskAssignee: String = ""
        private var modeChoice: String = "parallel"
        private var designatedName: String = ""
        private var setupUrlDraft: String = sharedUrl
        private var setupKeyDraft: String = sharedAnon
        private var myNameDraft: String = ""
        private var lastInviteName: String = ""
        // Held in memory only; never rendered (token inside).
        private var lastInviteLink: String = ""
        // File content waiting for the SAF save picker result.
        private var pendingFileSaveContent: String = ""
        private var pendingFileSaveName: String = ""
        // Invite-by-link is advanced-only (one main flow first):
        // collapsed until the user opens it or a link is made.
        private var advancedOpen: Boolean = false
        private var joinAdvancedOpen: Boolean = false

        // Live field/box refs for the current render.
        private var urlField: EditText? = null
        private var keyField: EditText? = null
        private var createTitleField: EditText? = null
        private var createNameField: EditText? = null
        private var joinLinkField: EditText? = null
        private var joinNameField: EditText? = null
        private var broadcastField: EditText? = null
        private var broadcastResultView: TextView? = null
        private var messageField: EditText? = null
        private var addMemberField: EditText? = null
        private var taskTitleField: EditText? = null
        private var taskAssigneeField: EditText? = null
        private var designatedField: EditText? = null
        private var myNameField: EditText? = null
        private var statusView: TextView? = null
        private var headerBox: LinearLayout? = null
        private var messagesBox: LinearLayout? = null
        private var membersBox: LinearLayout? = null
        private var tasksBox: LinearLayout? = null

        private val pollHandler = Handler(Looper.getMainLooper())
        private val pollRunnable = object : Runnable {
            override fun run() {
                if (overlay == null) return
                val room = currentRoom()
                if (room != null && !busy && !loading) {
                    refreshDetail(room, silent = true, initial = false)
                }
                pollHandler.postDelayed(this, 4000L)
            }
        }

        fun show() {
            migrateLegacyInvite()
            rootBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content = rootBox
            overlay = FrameLayout(this@MainActivity).apply {
                tag = "roomBroadcastPage"
                setBackgroundColor(canvas)
                addView(
                    rootBox,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
            }
            frame.addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            activeRoomPage = this
            // Tombol Back HP: dari kelola kembali ke chat, dari
            // chat kembali ke daftar room, dari daftar kembali
            // ke tab Drama (mode tab) / menutup halaman (overlay).
            backCallback = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        openSlug != null && detailPanel == "manage" -> {
                            detailPanel = "chat"
                            render()
                        }
                        openSlug != null -> backToList()
                        embedded -> showTab(DeckTab.DRAMA)
                        else -> closePage()
                    }
                }
            }
            onBackPressedDispatcher.addCallback(
                this@MainActivity, backCallback!!
            )
            if (embedded) {
                // Tab Grup langsung membuka room terakhir dipakai,
                // bukan daftar room: satu ketuk sampai chat.
                val last = rooms.maxByOrNull { it.lastOpenedMs }
                if (last != null && sharedUrl.isNotEmpty() &&
                    sharedAnon.isNotEmpty()
                ) {
                    openRoom(last)
                    return
                }
            }
            render(scrollTop = true)
        }

        /**
         * Tab Grup ditampilkan lagi: posisi chat dipertahankan
         * apa adanya, cukup segarkan + nyalakan lagi polling dan
         * tombol Back. Polling mati saat tab lain aktif supaya
         * tidak membakar baterai/kuota di belakang layar.
         */
        fun onTabShown() {
            activeRoomPage = this
            backCallback?.isEnabled = true
            val room = currentRoom()
            if (room != null) {
                pollHandler.removeCallbacks(pollRunnable)
                pollHandler.postDelayed(pollRunnable, 4000L)
                if (!busy && !loading) {
                    refreshDetail(room, silent = true, initial = false)
                }
            }
        }

        /**
         * Keyboard naik: area pesan menyusut karena inset IME,
         * gulir ke pesan terakhir supaya konteks tidak hilang
         * di balik composer.
         */
        fun onKeyboardShown() {
            val scroll = chatScroll ?: return
            // Hanya pembaca yang menempel di bawah yang ikut
            // turun; yang sedang membaca riwayat di atas tidak
            // ditarik ke bawah cuma karena keyboard naik.
            if (chatStickToBottom) {
                applyChatScrollAfterLayout(scroll, true, 0)
            } else {
                updateJumpToBottomButton(scroll)
            }
        }

        fun onTabHidden() {
            backCallback?.isEnabled = false
            pollHandler.removeCallbacks(pollRunnable)
        }

        /**
         * Invite link tapped in another app: land on the room
         * list with the join form open and prefilled. Joining
         * still needs the user's own tap on Gabung room.
         */
        fun prefillJoin(link: String) {
            captureDrafts()
            invalidateRefresh()
            pollHandler.removeCallbacks(pollRunnable)
            openSlug = null
            joinLink = link
            joinAdvancedOpen = true
            render(scrollTop = true)
            announce(
                s(
                    "Link undangan terisi di bawah. Periksa, lalu ketuk Gabung room — kamu belum bergabung.",
                    "The invite link is filled in below. Review it, then tap Join room — you have not joined yet."
                )
            )
        }

        /**
         * Shell rebuilt (language/theme/font): the overlay was
         * attached to the OLD root frame, which buildUi discarded.
         * Without this the page is orphaned — invisible, yet its
         * poll loop and Back callback stay live and a second page
         * can open on the new frame. Move the overlay over and
         * re-render so colours/language match the new shell
         * (drafts are captured by render; message cards are
         * force-rebuilt via messagesSig).
         */
        fun reattachTo(newFrame: FrameLayout) {
            val ov = overlay ?: return
            (ov.parent as? ViewGroup)?.removeView(ov)
            frame = newFrame
            ov.setBackgroundColor(canvas)
            newFrame.addView(
                ov,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            messagesSig = ""
            render()
        }

        private fun loadSavedRooms(): MutableList<SavedRoom> {
            val enc = prefs.safeString("rooms_json_enc", null)
            if (enc != null) {
                try {
                    return savedRoomsFromJson(
                        store.decryptSecret(enc)
                    )
                } catch (_: Exception) {
                    // A readable pre-encryption copy next to a dead
                    // blob (crash mid-migration) still wins; only
                    // with no plaintext at all is the blob preserved
                    // untouched and the list honestly empty.
                    val plain = prefs.safeString("rooms_json", null)
                    if (plain == null) {
                        roomsDecryptFailed = true
                        return mutableListOf()
                    }
                    return savedRoomsFromJson(plain)
                }
            }
            // Pre-encryption build: plaintext rooms (tokens inside).
            // persistAll migrates + scrubs on first show.
            return savedRoomsFromJson(
                prefs.safeString("rooms_json", null)
            )
        }

        /**
         * Versi lama hanya menyimpan satu link undangan + url/anon.
         * Ubah jadi satu room tersimpan supaya tidak ada yang
         * hilang; nama diambil dari link (bisa kosong — halaman
         * detail akan meminta nama, tidak mengarang nama).
         */
        private fun migrateLegacyInvite() {
            // Once only: a room the user deliberately removed must
            // not resurrect from the legacy invite key. The key
            // itself (token inside) is scrubbed by persistAll on
            // every path below — it is no longer kept in sync for
            // older builds, that was plaintext token storage.
            if (prefs.safeBoolean("rooms_migrated", false)) {
                setupExpanded =
                    sharedUrl.isEmpty() || sharedAnon.isEmpty()
                setupUrlDraft = sharedUrl
                setupKeyDraft = sharedAnon
                persistAll()
                if (roomsDecryptFailed) {
                    setStatus(
                        s(
                            "✗ Room tersimpan tidak bisa dibuka (kunci enkripsi perangkat berubah). Gabung lagi pakai link undangan; room lama tidak ditimpa.",
                            "✗ Saved rooms cannot be opened (the device encryption key changed). Join again with an invite link; the old rooms were not overwritten."
                        ),
                        error = true
                    )
                }
                return
            }
            val legacy = prefs.safeString("invite", "").orEmpty()
            val invite = parseInviteLink(legacy)
            if (invite != null) {
                if (sharedUrl.isEmpty()) {
                    sharedUrl = normalizeSupabaseUrl(invite.url).orEmpty()
                }
                if (sharedAnon.isEmpty()) sharedAnon = invite.anon
                if (rooms.none { it.slug == invite.room }) {
                    rooms.add(
                        SavedRoom(
                            slug = invite.room,
                            title = invite.title,
                            myName = invite.name,
                            myToken = invite.token,
                            url = normalizeSupabaseUrl(invite.url)
                                .orEmpty(),
                            anon = invite.anon
                        )
                    )
                }
            }
            if (sharedUrl.isEmpty() || sharedAnon.isEmpty()) {
                sharedUrl = TUNNEL_ROOM_URL
                sharedAnon = LOCAL_ROOM_ANON
            }
            setupExpanded = sharedUrl.isEmpty() || sharedAnon.isEmpty()
            setupUrlDraft = sharedUrl
            setupKeyDraft = sharedAnon
            prefs.edit().putBoolean("rooms_migrated", true).apply()
            persistAll()
        }

        private fun persistAll() {
            val editor = prefs.edit()
                .putString("url", sharedUrl)
                .putString("anon", sharedAnon)
                .putString("draft", broadcastDraft)
            if (roomsDecryptFailed && rooms.isEmpty()) {
                // Undecryptable blob: preserve it. The legacy
                // plaintext invite (token inside) is still scrubbed;
                // rooms_json cannot exist in this state (a readable
                // copy would have been loaded instead).
                editor.remove("invite").apply()
                return
            }
            try {
                editor.putString(
                    "rooms_json_enc",
                    store.encryptSecret(savedRoomsToJson(rooms))
                )
                // Scrub pre-encryption plaintext (tokens inside)
                // only once the encrypted copy exists.
                editor.remove("rooms_json").remove("invite")
                roomsDecryptFailed = false
            } catch (_: Exception) {
                // Never fall back to plaintext tokens. Rooms stay
                // usable this session; say honestly they may not
                // survive a restart.
                setStatus(
                    s(
                        "✗ Room tidak bisa disimpan terenkripsi di HP ini; room tetap bisa dipakai sekarang, tapi mungkin hilang saat aplikasi dimuat ulang.",
                        "✗ Rooms cannot be saved encrypted on this phone; they still work now, but may be gone when the app reloads."
                    ),
                    error = true
                )
            }
            editor.apply()
        }

        private fun currentRoom(): SavedRoom? =
            rooms.firstOrNull { it.slug == openSlug }

        private fun effectiveUrl(room: SavedRoom): String =
            room.url.ifEmpty { sharedUrl }

        private fun effectiveAnon(room: SavedRoom): String =
            room.anon.ifEmpty { sharedAnon }

        // ---------------- small view helpers ----------------

        private fun wrapLabel(
            text: String,
            size: Float = 16f,
            color: Int = inkSecondary,
            bold: Boolean = false
        ): TextView = label(text, size, bold = bold, color = color).apply {
            isSingleLine = false
            ellipsize = null
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        private fun fullButton(
            text: String,
            primary: Boolean = false,
            dangerButton: Boolean = false,
            onClick: () -> Unit
        ): Button = smallButton(text, onClick).apply {
            maxLines = 6
            minHeight = dp(52)
            textSize = 16f
            if (primary) {
                background = roundedBg(accent, 12)
                setTextColor(Color.WHITE)
            }
            if (dangerButton) setTextColor(danger)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        private fun field(
            hintText: String,
            value: String,
            type: Int,
            minL: Int = 1,
            maxL: Int = 1
        ): EditText = EditText(this@MainActivity).apply {
            hint = hintText
            setText(value)
            inputType = type
            isSingleLine = maxL == 1
            minLines = minL
            maxLines = maxL
            textSize = 16f
            setTextColor(ink)
            setHintTextColor(inkSecondary)
            background = roundedBg(fillControl, 10)
            minHeight = dp(56)
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        private fun cardBox(): LinearLayout =
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(card, 14)
                setPadding(dp(14), dp(10), dp(14), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

        private fun modeLabel(mode: String): String = when (mode) {
            "chain" -> s("Estafet bergiliran", "Relay, taking turns")
            "single" -> s("Satu pengirim saja", "Only one sender")
            else -> s("Semua bebas kirim", "Everyone can send")
        }

        private fun modeDesc(mode: String): String = when (mode) {
            "chain" -> s(
                "Anggota kirim bergiliran sesuai urutan masuk. Belum giliran = belum bisa kirim.",
                "Members send in turn, in join order. Not your turn = you cannot send yet."
            )
            "single" -> s(
                "Hanya satu anggota pilihan yang boleh kirim; yang lain membaca.",
                "Only one chosen member may send; everyone else reads."
            )
            else -> s(
                "Siapa saja boleh kirim kapan saja.",
                "Anyone may send at any time."
            )
        }

        private fun roleLabel(role: String): String = when (role) {
            "owner" -> s("pemilik room", "room owner")
            "observer" -> s(
                "pengamat (hanya membaca)",
                "observer (read only)"
            )
            "agent" -> s("anggota (bisa kirim)", "member (can send)")
            else -> role
        }

        private fun taskStatusLabel(status: String): String = when (status) {
            "doing" -> s("Sedang dikerjakan", "In progress")
            "blocked" -> s("Terhambat", "Blocked")
            "done" -> s("Selesai", "Done")
            else -> s("Belum mulai", "Not started")
        }

        private var lastErrorToastMsg: String = ""
        private var lastErrorToastMs: Long = 0L

        private fun setStatus(message: String, error: Boolean = false) {
            statusMsg = message
            statusError = error
            if (!error && message.startsWith("✓")) tokenMismatch = false
            // The status banner sits at the top of a long page;
            // an error from a button far below it read as a dead
            // button. Toast errors where the user tapped too,
            // deduped so a repeating background failure (poll,
            // persist) cannot toast-spam.
            if (error && message.isNotEmpty()) {
                val now = System.currentTimeMillis()
                if (message != lastErrorToastMsg ||
                    now - lastErrorToastMs > 30_000L
                ) {
                    lastErrorToastMsg = message
                    lastErrorToastMs = now
                    toast(message)
                }
            }
            statusView?.apply {
                text = message
                visibility = if (statusLineVisible()) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                setTextColor(if (error) danger else ink)
                background = roundedBg(
                    if (error) {
                        Color.argb(28, 255, 59, 48)
                    } else {
                        Color.argb(28, 52, 199, 89)
                    },
                    12
                )
            }
        }

        /**
         * In the chat screen a green "✓ Terkirim" block reads as
         * a form banner; success already toasts, so only errors
         * and in-progress lines stay visible there.
         */
        private fun statusLineVisible(): Boolean {
            if (statusMsg.isEmpty()) return false
            if (openSlug != null && detailPanel == "chat" &&
                !statusError && statusMsg.startsWith("✓")
            ) {
                return false
            }
            return true
        }

        private fun statusBanner(): TextView {
            val view = wrapLabel(statusMsg, color = ink).apply {
                setTextIsSelectable(true)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                textSize = 14f
                visibility = if (statusLineVisible()) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                if (statusError) setTextColor(danger)
                background = roundedBg(
                    if (statusError) {
                        Color.argb(28, 255, 59, 48)
                    } else {
                        Color.argb(28, 52, 199, 89)
                    },
                    12
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            statusView = view
            return view
        }

        private fun copyToClipboard(text: String, doneMessage: String) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE)
                as? ClipboardManager
            if (clipboard == null) {
                setStatus(
                    s(
                        "✗ Clipboard tidak tersedia di HP ini.",
                        "✗ Clipboard is not available on this phone."
                    ),
                    error = true
                )
                return
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("roomchat", text))
            setStatus(doneMessage)
            toast(doneMessage)
        }

        // ---------------- invite / export files ----------------
        // Invite links carry a member token: they are copied,
        // saved to a .txt/.env file, or shared as a file — never
        // shown in a visible field (shoulder-surf / screenshot).

        /** Save [content] via the SAF picker as [fileName]. */
        private fun saveRoomFile(
            fileName: String,
            content: String,
            format: String = "txt"
        ) {
            pendingFileSaveName = fileName
            pendingFileSaveContent = content
            // Persist encrypted BEFORE the picker opens: process
            // death in the picker used to lose the content and
            // leave the chosen file empty. In-memory copy stays as
            // the same-process fallback if encryption failed.
            persistPendingRoomFileSave(fileName, content)
            try {
                when (format) {
                    "json" -> roomExportSaveLauncher.launch(fileName)
                    "md" -> roomExportMdSaveLauncher.launch(fileName)
                    else -> roomInviteSaveLauncher.launch(fileName)
                }
            } catch (e: Exception) {
                pendingFileSaveContent = ""
                pendingFileSaveName = ""
                clearPendingRoomFileSave()
                setStatus(
                    s(
                        "✗ Pemilih file tidak bisa dibuka di HP ini.",
                        "✗ The file picker cannot be opened on this phone."
                    ),
                    error = true
                )
            }
        }

        /** SAF save cancelled: drop content, return file name. */
        fun clearPendingFileSave(): String {
            val name = pendingFileSaveName
            pendingFileSaveContent = ""
            pendingFileSaveName = ""
            return name
        }

        /** SAF picker cancelled: say so where the user tapped. */
        fun announceSaveCancelled(name: String) {
            setStatus(
                s(
                    "Simpan dibatalkan — $name tidak disimpan.",
                    "Save cancelled — $name was not saved."
                )
            )
        }

        /** SAF save result: write the pending content. */
        fun onRoomFileSaveChosen(uri: Uri) {
            // Persisted copy first (survives process death); the
            // in-memory copy only covers encryption failure.
            val persisted = takePendingRoomFileSave()
            val content = persisted?.second
                ?: pendingFileSaveContent
            val name = persisted?.first
                ?.ifEmpty { pendingFileSaveName }
                ?: pendingFileSaveName
            pendingFileSaveContent = ""
            pendingFileSaveName = ""
            if (content.isEmpty()) {
                announce(
                    s(
                        "✗ Isi file yang mau disimpan sudah tidak ada. Ulangi simpan file-nya.",
                        "✗ The file content to save is gone. Repeat the save."
                    ),
                    error = true
                )
                return
            }
            writeRoomFileSave(uri, name, content) { msg, isError ->
                announce(msg, error = isError)
            }
        }

        /**
         * Share [content] as a real file attachment. No
         * EXTRA_TEXT: the share sheet must not preview the
         * invite link/token either.
         */
        private fun shareRoomFile(
            fileName: String,
            content: String,
            mime: String = "text/plain"
        ) {
            try {
                val dir = File(cacheDir, "roomchat-share")
                dir.mkdirs()
                // Only the latest shared file stays in cache:
                // an invite file carries a token, so older ones
                // must not pile up at rest.
                dir.listFiles()?.forEach { it.delete() }
                val file = File(dir, fileName)
                file.writeText(content, Charsets.UTF_8)
                val uri = androidx.core.content.FileProvider
                    .getUriForFile(
                        this@MainActivity,
                        "$packageName.fileprovider", file
                    )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, fileName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(
                    Intent.createChooser(
                        intent,
                        s("Bagikan file", "Share file")
                    )
                )
            } catch (e: Exception) {
                setStatus(
                    s(
                        "✗ Tidak ada aplikasi untuk membagikan file ini. Pakai Simpan file saja.",
                        "✗ No app can share this file. Use Save file instead."
                    ),
                    error = true
                )
            }
        }

        /** Invite link for [name] from a stored token, or null. */
        private fun inviteLinkFor(
            room: SavedRoom,
            name: String
        ): String? {
            val token = if (name == room.myName) {
                room.myToken
            } else {
                room.memberTokens[name].orEmpty()
            }
            if (token.isBlank()) return null
            return buildInviteLink(
                room.slug, name, token,
                effectiveUrl(room), effectiveAnon(room), room.title
            )
        }

        private fun noStoredToken(name: String) {
            setStatus(
                s(
                    "✗ Token $name tidak tersimpan di HP ini (server hanya menampilkan token sekali, saat anggota dibuat). Untuk membuat link baru, ketuk \"Ganti token $name\" — link lamanya akan mati.",
                    "✗ $name's token is not saved on this phone (the server shows a token only once, when the member is created). To make a new link, tap \"Replace $name's token\" — their old link will die."
                ),
                error = true
            )
        }

        /**
         * Save/share invite file buttons for [name]. The link is
         * resolved at tap time; nothing token-bearing is drawn.
         */
        private fun addInviteFileButtons(
            box: LinearLayout,
            room: SavedRoom,
            name: String
        ) {
            val indonesian = uiLang == UiLanguage.INDONESIAN
            fun content(ext: String): Pair<String, String>? {
                val link = inviteLinkFor(room, name)
                if (link == null) {
                    noStoredToken(name)
                    return null
                }
                val fileName = inviteFileName(name, ext)
                val text = if (ext == "env") {
                    inviteEnvContent(link)
                } else {
                    inviteTxtContent(
                        name, room.displayTitle(), link, indonesian
                    )
                }
                return fileName to text
            }
            box.addView(
                fullButton(
                    s(
                        "Simpan undangan $name (.txt)",
                        "Save $name's invite (.txt)"
                    )
                ) {
                    content("txt")?.let { (fileName, text) ->
                        saveRoomFile(fileName, text)
                    }
                }
            )
            box.addView(
                fullButton(
                    s(
                        "Bagikan undangan $name (.txt)",
                        "Share $name's invite (.txt)"
                    )
                ) {
                    content("txt")?.let { (fileName, text) ->
                        shareRoomFile(fileName, text)
                    }
                }
            )
            box.addView(
                fullButton(
                    s(
                        "Simpan undangan $name (.env, untuk bot)",
                        "Save $name's invite (.env, for bots)"
                    )
                ) {
                    content("env")?.let { (fileName, text) ->
                        saveRoomFile(fileName, text)
                    }
                }
            )
            box.addView(
                fullButton(
                    s(
                        "Bagikan undangan $name (.env, untuk bot)",
                        "Share $name's invite (.env, for bots)"
                    )
                ) {
                    content("env")?.let { (fileName, text) ->
                        shareRoomFile(fileName, text)
                    }
                }
            )
        }

        /** Dialog konfirmasi: teks wrap, tombol >= 52dp, font besar. */
        private fun confirmDialog(
            title: String,
            body: String,
            confirmLabel: String,
            onYes: () -> Unit
        ) {
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton(confirmLabel) { _, _ -> onYes() }
                .setNegativeButton(s("Batal", "Cancel"), null)
                .create()
            dialog.show()
            enlargeDialog(dialog)
        }

        /** Dialog isian satu field; onOk menerima teks mentahnya. */
        private fun promptDialog(
            title: String,
            body: String,
            hint: String,
            initial: String,
            okLabel: String,
            multiline: Boolean = false,
            onOk: (String) -> Unit
        ) {
            val input = field(
                hint, initial,
                android.text.InputType.TYPE_CLASS_TEXT or
                    if (multiline) {
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    } else {
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    },
                minL = if (multiline) 3 else 1,
                maxL = if (multiline) 6 else 2
            )
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
                if (body.isNotEmpty()) addView(wrapLabel(body))
                addView(input)
            }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setView(ScrollView(this@MainActivity).apply {
                    addView(box)
                })
                .setPositiveButton(okLabel) { _, _ ->
                    onOk(input.text.toString())
                }
                .setNegativeButton(s("Batal", "Cancel"), null)
                .create()
            dialog.show()
            enlargeDialog(dialog)
        }

        private fun enlargeDialog(dialog: AlertDialog) {
            dialog.findViewById<TextView>(android.R.id.message)?.apply {
                textSize = 16f
                isSingleLine = false
                ellipsize = null
                setTextIsSelectable(true)
            }
            for (which in listOf(
                AlertDialog.BUTTON_POSITIVE,
                AlertDialog.BUTTON_NEGATIVE
            )) {
                dialog.getButton(which)?.apply {
                    minHeight = dp(52)
                    textSize = 16f
                    isAllCaps = false
                    isSingleLine = false
                    maxLines = 3
                    ellipsize = null
                }
            }
        }

        // ---------------- RPC plumbing ----------------

        /** POST satu RPC Supabase; kembalikan (kode HTTP, body). */
        private fun postRpcRaw(
            base: String,
            anon: String,
            fn: String,
            body: String
        ): Pair<Int, String> {
            // Fail-closed covers native RPC too, not just WebView:
            // a dropped tunnel must never leak the room token from
            // the real IP.
            if (this@MainActivity.vpnState.blocked) {
                throw java.io.IOException("VPN blocked (fail-closed)")
            }
            val conn = java.net.URL(
                base.trimEnd('/') + "/rest/v1/rpc/" + fn
            ).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000
                // Per-RPC: media chunk/finish transfers outlive a
                // poll deadline (mirrors desktop rpcTimeoutMs).
                conn.readTimeout = rpcReadTimeoutMs(fn)
                conn.setRequestProperty("apikey", anon)
                // Kunci baru sb_publishable_* cukup lewat apikey;
                // anon JWT lama juga dikirim sebagai Bearer
                // (pola yang sama dengan desktop).
                if (!anon.startsWith("sb_")) {
                    conn.setRequestProperty("Authorization", "Bearer $anon")
                }
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.outputStream.use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val stream =
                    if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.let { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(65536)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        buf.write(chunk, 0, n)
                        if (buf.size() > 32 * 1024 * 1024) {
                            throw java.io.IOException("response too large")
                        }
                    }
                    buf.toString("UTF-8")
                }.orEmpty()
                return code to text
            } finally {
                conn.disconnect()
            }
        }

        private fun authBody(room: SavedRoom): JSONObject = JSONObject()
            .put("p_room", room.slug)
            .put("p_name", room.myName)
            .put("p_token", room.myToken)

        private fun variant(
            room: SavedRoom,
            fn: String,
            vararg pairs: Pair<String, Any?>
        ): Pair<String, JSONObject> {
            val body = authBody(room)
            for ((key, value) in pairs) {
                body.put(key, value ?: JSONObject.NULL)
            }
            return fn to body
        }

        /**
         * Run RPC variants in order on a background thread. A 404
         * on a variant may mean "wrong parameter name" rather than
         * "old schema", so the next spelling is tried; only when
         * every variant 404s is the schema reported as old. Network
         * failure is reported as code 0. Callback on the UI thread.
         */
        private fun rpcAsync(
            base: String,
            anon: String,
            variants: List<Pair<String, JSONObject>>,
            onDone: (code: Int, json: JSONObject?, raw: String) -> Unit
        ) {
            Thread {
                var code = 0
                var raw = ""
                var networkError: String? = null
                for ((index, variant) in variants.withIndex()) {
                    try {
                        val result = postRpcRaw(
                            base, anon, variant.first,
                            variant.second.toString()
                        )
                        code = result.first
                        raw = result.second
                        networkError = null
                    } catch (e: Exception) {
                        code = 0
                        raw = ""
                        networkError = e.message
                        break
                    }
                    if (code != 404 || index == variants.lastIndex) break
                }
                val json = try {
                    if (raw.isBlank()) null else JSONObject(raw)
                } catch (_: Exception) {
                    null
                }
                runOnUiThread {
                    if (networkError != null) {
                        setStatus(
                            s(
                                "✗ Tidak bisa menghubungi Supabase (${networkError ?: "jaringan gagal"}). Cek internet lalu coba lagi.",
                                "✗ Could not reach Supabase (${networkError ?: "network failed"}). Check your internet and try again."
                            ),
                            error = true
                        )
                    }
                    onDone(code, json, raw)
                }
            }.start()
        }

        /** RPC for a saved room; false when settings/name missing. */
        private fun rpcRoom(
            room: SavedRoom,
            variants: List<Pair<String, JSONObject>>,
            onDone: (code: Int, json: JSONObject?, raw: String) -> Unit
        ): Boolean {
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            if (base.isEmpty() || anon.isEmpty()) {
                setStatus(
                    s(
                        "✗ Room ini belum punya Supabase URL/kunci. Kembali ke daftar room, isi bagian Supabase, lalu Simpan.",
                        "✗ This room has no Supabase URL/key yet. Go back to the room list, fill in the Supabase section, then Save."
                    ),
                    error = true
                )
                return false
            }
            if (room.myName.isBlank() || room.myToken.isBlank()) {
                setStatus(
                    s(
                        "✗ Nama kamu di room ini belum terisi. Isi nama yang sama seperti di link undangan dulu.",
                        "✗ Your name in this room is not filled in yet. Enter the same name as in the invite link first."
                    ),
                    error = true
                )
                return false
            }
            if (isSecretSupabaseKey(anon)) {
                setStatus(secretError(), error = true)
                return false
            }
            rpcAsync(base, anon, variants, onDone)
            return true
        }

        private fun secretError(): String = s(
            "✗ Kunci itu kunci RAHASIA (secret/service_role) — ditolak dan tidak disimpan. Pakai anon/publishable key saja.",
            "✗ That is a SECRET key (secret/service_role) — rejected and not saved. Use only the anon/publishable key."
        )

        private fun oldSchemaMessage(): String = s(
            "✗ Fitur ini belum ada di Supabase kamu (HTTP 404) — schema roomchat di sana masih versi lama atau belum dijalankan. Buka Supabase → SQL Editor, Run ulang file schema.sql roomchat yang terbaru, lalu coba lagi di sini.",
            "✗ This feature does not exist in your Supabase yet (HTTP 404) — the roomchat schema there is an older version or was never run. Open Supabase → SQL Editor, re-Run the latest roomchat schema.sql file, then try again here."
        )

        /**
         * True when [action] needs the newest schema.sql and the
         * server is still on the old one. Says so where the user
         * tapped (toast) plus the full instruction in the status
         * banner, instead of confirm-then-404 into a banner at the
         * top of a long page — that read as a dead button.
         */
        private fun blockedByOldSchema(action: String): Boolean {
            if (!oldSchemaBlocks(action, oldSchema)) return false
            // setStatus toasts the error where the user tapped
            // and keeps the full instruction in the banner.
            setStatus(oldSchemaMessage(), error = true)
            return true
        }

        /** Plain-language error for a failed RPC; never a bare code. */
        private fun rpcErrorMessage(code: Int, raw: String): String {
            val info = classifyRpcError(code, raw)
            return when (info.failure) {
                RpcFailure.OLD_SCHEMA -> oldSchemaMessage()
                RpcFailure.KEY_REJECTED -> s(
                    "✗ Kunci ditolak (HTTP 401) — anon/publishable key salah, atau bukan dari project Supabase ini.",
                    "✗ Key rejected (HTTP 401) — the anon/publishable key is wrong, or not from this Supabase project."
                )
                RpcFailure.ROOM_REJECTED -> {
                    val detail = info.detail
                    when {
                        detail.contains("invalid room, name, or token") -> {
                            tokenMismatch = true
                            s(
                                "✗ Room menolak perangkat ini: nama/token tidak cocok. Token mungkin sudah diganti di perangkat lain, atau HP ini memegang salinan lama. Konfigurasi lokal tidak diubah — pulihkan lewat pilihan di bawah, jangan buat room baru.",
                                "✗ The room rejected this device: name/token do not match. The token may have been replaced on another device, or this phone holds an old copy. Local config is untouched — recover with the options below instead of creating a new room."
                            )
                        }
                        detail.contains("owner cannot leave") -> s(
                            "✗ Pemilik room tidak bisa keluar (room akan kehilangan pemilik). Tutup atau hapus room saja.",
                            "✗ The room owner cannot leave (the room would lose its owner). Close or delete the room instead."
                        )
                        detail.contains("only the room owner") -> s(
                            "✗ Hanya pemilik room yang boleh melakukan ini.",
                            "✗ Only the room owner may do this."
                        )
                        detail.contains("not your turn") -> s(
                            "✗ Belum giliranmu kirim (mode estafet). $detail",
                            "✗ It is not your turn to send yet (relay mode). $detail"
                        )
                        detail.contains("designated member") ||
                            detail.contains("only the designated") -> s(
                            "✗ Mode satu pengirim: hanya anggota pilihan yang boleh kirim. $detail",
                            "✗ Single-sender mode: only the chosen member may send. $detail"
                        )
                        detail.contains("observers cannot") -> s(
                            "✗ Pengamat hanya bisa membaca, tidak bisa kirim/ubah.",
                            "✗ Observers can only read; they cannot send or change things."
                        )
                        detail.contains("already exists") ||
                            detail.contains("already taken") -> s(
                            "✗ Nama itu sudah dipakai di room ini. Pakai nama lain.",
                            "✗ That name is already used in this room. Use a different name."
                        )
                        detail.contains("closed", ignoreCase = true) -> s(
                            "✗ Room ini sedang ditutup, jadi tidak bisa diubah/dikirimi pesan. Pemilik room bisa membukanya lagi.",
                            "✗ This room is closed, so it cannot be changed or posted to. The room owner can reopen it."
                        )
                        detail.isNotEmpty() -> s(
                            "✗ Room menolak: $detail",
                            "✗ The room rejected it: $detail"
                        )
                        else -> s(
                            "✗ Room menolak (HTTP $code).",
                            "✗ The room rejected it (HTTP $code)."
                        )
                    }
                }
                RpcFailure.HTTP_OTHER -> s(
                    "✗ Gagal: Supabase menjawab HTTP $code. ${info.detail}",
                    "✗ Failed: Supabase answered HTTP $code. ${info.detail}"
                )
            }
        }

        /**
         * Action outcome the user can actually see: the status
         * banner sits at the top of a long page, far from the
         * Manage-room buttons, so banner-only feedback read as a
         * dead button. Toast it too.
         */
        private fun announce(message: String, error: Boolean = false) {
            // Errors toast inside setStatus (deduped); success
            // outcomes toast here. Never both.
            setStatus(message, error = error)
            if (message.isNotEmpty() && !error) toast(message)
        }

        private fun beginBusy(): Boolean {
            if (busy) {
                announce(
                    s(
                        "Sebentar, proses sebelumnya masih jalan…",
                        "One moment, the previous action is still running…"
                    )
                )
                return false
            }
            busy = true
            return true
        }

        private fun endBusy() {
            busy = false
        }

        // ---------------- navigation / drafts ----------------

        private fun captureDrafts() {
            urlField?.let { setupUrlDraft = it.text.toString() }
            keyField?.let { setupKeyDraft = it.text.toString() }
            myNameField?.let { myNameDraft = it.text.toString() }
            createTitleField?.let { createTitle = it.text.toString() }
            createNameField?.let { createName = it.text.toString() }
            joinLinkField?.let { joinLink = it.text.toString() }
            joinNameField?.let { joinName = it.text.toString() }
            broadcastField?.let { broadcastDraft = it.text.toString() }
            addMemberField?.let { addMemberName = it.text.toString() }
            taskTitleField?.let { taskTitle = it.text.toString() }
            taskAssigneeField?.let { taskAssignee = it.text.toString() }
            designatedField?.let { designatedName = it.text.toString() }
            val room = currentRoom()
            if (room != null) {
                messageField?.let { room.draft = it.text.toString() }
            }
        }

        /** Scrollable padded column for list/manage screens. */
        private fun scrollColumn() {
            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(32))
            }
            val scroll = ScrollView(this@MainActivity).apply {
                isFillViewport = true
                addView(
                    col,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            pageScroll = scroll
            content = col
            rootBox.addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        private fun render(scrollTop: Boolean = false) {
            captureDrafts()
            // Posisi baca chat dipertahankan melewati render
            // ulang penuh (balas pesan, kembali dari kelola).
            chatScroll?.let { savedChatScrollY = it.scrollY }
            chatRebuilding = false
            // Drop stale refs before rebuilding.
            urlField = null; keyField = null
            createTitleField = null; createNameField = null
            joinLinkField = null; joinNameField = null
            broadcastField = null; broadcastResultView = null
            messageField = null; addMemberField = null
            taskTitleField = null; taskAssigneeField = null
            designatedField = null; myNameField = null
            headerBox = null; messagesBox = null
            mediaProgressView = null
            membersBox = null; tasksBox = null
            chatScroll = null; pageScroll = null
            jumpToBottomButton = null
            typingView = null
            rootBox.removeAllViews()
            val room = currentRoom()
            when {
                room == null -> {
                    openSlug = null
                    scrollColumn()
                    renderList()
                }
                detailPanel == "manage" -> {
                    scrollColumn()
                    renderManage(room)
                }
                else -> {
                    content = rootBox
                    renderChat(room)
                }
            }
            if (scrollTop) pageScroll?.scrollTo(0, 0)
        }

        /** Invalidate any in-flight refresh (navigation wins). */
        private fun invalidateRefresh() {
            refreshSeq++
            loading = false
        }

        private fun openRoom(room: SavedRoom) {
            captureDrafts()
            invalidateRefresh()
            openSlug = room.slug
            detailPanel = "chat"
            room.lastOpenedMs = System.currentTimeMillis()
            modeChoice = room.mode
            info = null
            members = JSONArray()
            tasks = JSONArray()
            messages = mutableListOf()
            lastMessageId = 0L
            replyToId = 0L
            replyToFrom = ""
            replyToExcerpt = ""
            messagesSig = ""
            // Room baru dibuka: mendarat di pesan terbaru.
            chatStickToBottom = true
            chatPendingInitialScroll = true
            chatForceBottomOnce = false
            savedChatScrollY = 0
            pendingMediaList.clear()
            mediaProgress = ""
            detailLoaded = false
            tokenMismatch = false
            oldSchemaWarned = false
            oldSchema = false
            lastInviteName = ""
            lastInviteLink = ""
            advancedOpen = false
            persistAll()
            render(scrollTop = true)
            pollHandler.removeCallbacks(pollRunnable)
            pollHandler.postDelayed(pollRunnable, 4000L)
            refreshDetail(room, silent = false, initial = true)
        }

        private fun backToList() {
            captureDrafts()
            invalidateRefresh()
            if (pendingMediaList.isNotEmpty()) {
                // Unsent attachments do not survive leaving the
                // room; name them instead of dropping silently.
                toast(
                    s(
                        "Lampiran belum terkirim dibuang: " +
                            pendingMediaList.joinToString(", ") {
                                it.name
                            },
                        "Unsent attachments discarded: " +
                            pendingMediaList.joinToString(", ") {
                                it.name
                            }
                    )
                )
                pendingMediaList.clear()
                mediaProgress = ""
            }
            invalidateRefresh()
            pollHandler.removeCallbacks(pollRunnable)
            openSlug = null
            persistAll()
            render(scrollTop = true)
        }

        private fun closePage() {
            if (embedded) {
                // Mode tab: "tutup" = pindah tab, halaman dan
                // posisi chat tetap hidup untuk kunjungan berikut.
                showTab(DeckTab.DRAMA)
                return
            }
            captureDrafts()
            invalidateRefresh()
            // Encrypted rooms only: the legacy plaintext "invite"
            // key (token inside) is scrubbed by persistAll, never
            // rewritten for older builds.
            persistAll()
            pollHandler.removeCallbacks(pollRunnable)
            if (activeRoomPage === this) activeRoomPage = null
            backCallback?.remove()
            backCallback = null
            overlay?.let { frame.removeView(it) }
            overlay = null
        }

        // ---------------- list screen ----------------

        private fun renderList() {
            if (!embedded) {
                content.addView(fullButton(s("← Kembali", "← Back")) {
                    closePage()
                })
            }
            content.addView(
                pageTitle(
                    s("👥 Ruang Grup Tim", "👥 Team Group Room")
                )
            )
            content.addView(
                wrapLabel(
                    s(
                        "Room = ruang chat bersama lewat Supabase milikmu sendiri, untuk kamu dan anggota/bot lain. Broadcast = satu pesan ke semua akun yang sedang On di HP ini.",
                        "A room is a shared chat space through your own Supabase, for you and other members/bots. Broadcast sends one message to every account that is On on this phone."
                    )
                )
            )
            content.addView(statusBanner())
            // Server yang dipakai selalu disebut namanya supaya
            // tidak ada lagi salah alamat diam-diam.
            content.addView(
                wrapLabel(
                    s(
                        "Server room yang dipakai sekarang: " +
                            "${roomServerLabel(sharedUrl)} ($sharedUrl)",
                        "Room server in use now: " +
                            "${roomServerLabel(sharedUrl)} ($sharedUrl)"
                    ),
                    bold = true, color = ink
                )
            )

            val needsSetup = sharedUrl.isEmpty() || sharedAnon.isEmpty()
            if (needsSetup) {
                // First run: setup first, in numbered order.
                renderSetupSection(step = 1)
                renderRoomsSection()
                renderCreateSection()
                renderJoinSection()
            } else {
                renderRoomsSection()
                renderCreateSection()
                renderJoinSection()
                renderSetupSection(step = 0)
            }
            renderBroadcastSection()
            if (!embedded) {
                content.addView(
                    fullButton(s("Tutup", "Close")) { closePage() }
                )
            }
        }

        private fun renderRoomsSection() {
            content.addView(
                sectionTitle(s("Room kamu", "Your rooms"))
            )
            if (rooms.isEmpty()) {
                val box = cardBox()
                box.addView(
                    wrapLabel(
                        s(
                            "Belum ada room tersimpan di HP ini.\n\nPilih salah satu:\n• Buat room baru di bawah, lalu bagikan link undangannya ke anggota/bot.\n• Atau gabung room yang sudah ada pakai link undangan dari pemiliknya.",
                            "No rooms saved on this phone yet.\n\nPick one:\n• Create a new room below, then share its invite link with members/bots.\n• Or join an existing room with an invite link from its owner."
                        ),
                        color = ink
                    )
                )
                content.addView(box)
                return
            }
            val sorted = rooms.sortedByDescending { it.lastOpenedMs }
            for (room in sorted) {
                val box = cardBox()
                box.addView(
                    wrapLabel(room.displayTitle(), size = 19f, color = ink, bold = true)
                )
                val meta = StringBuilder()
                meta.append(
                    if (room.closed) {
                        s("🔒 Ditutup", "🔒 Closed")
                    } else {
                        s("🟢 Terbuka", "🟢 Open")
                    }
                )
                meta.append(" · ").append(modeLabel(room.mode))
                if (room.myName.isNotBlank()) {
                    meta.append("\n").append(
                        s("Kamu: ", "You: ")
                    ).append(room.myName)
                    if (room.myRole.isNotBlank()) {
                        meta.append(" (").append(roleLabel(room.myRole))
                            .append(")")
                    }
                } else {
                    meta.append("\n").append(
                        s(
                            "Nama kamu belum terisi — buka room untuk mengisi.",
                            "Your name is not filled in yet — open the room to fill it in."
                        )
                    )
                }
                meta.append("\n").append(room.slug)
                meta.append("\n").append(
                    roomServerLabel(effectiveUrl(room))
                )
                box.addView(wrapLabel(meta.toString()))
                box.addView(
                    fullButton(
                        s("Buka room", "Open room"), primary = true
                    ) { openRoom(room) }
                )
                content.addView(box)
            }
        }

        private fun modeChips(
            selected: String,
            onPick: (String) -> Unit
        ) {
            for (mode in ROOM_MODES) {
                val mark = if (mode == selected) "✓ " else ""
                content.addView(
                    fullButton(
                        mark + modeLabel(mode) + "\n" + modeDesc(mode),
                        primary = mode == selected
                    ) { onPick(mode) }
                )
            }
        }

        private fun renderCreateSection() {
            content.addView(
                sectionTitle(s("Buat room baru", "Create a new room"))
            )
            content.addView(
                wrapLabel(
                    s(
                        "Kamu jadi pemilik room. Sesudah room dibuat, tambahkan anggota/bot dari dalam room dan bagikan link undangannya.",
                        "You become the room owner. After creating it, add members/bots from inside the room and share their invite links."
                    )
                )
            )
            content.addView(
                wrapLabel(
                    s("Judul room", "Room title"),
                    bold = true, color = ink
                )
            )
            createTitleField = field(
                s(
                    "Contoh: Tim proyek, Keluarga, Bot saya",
                    "Example: Project team, Family, My bots"
                ),
                createTitle,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            )
            content.addView(createTitleField)
            content.addView(
                wrapLabel(
                    s("Nama kamu di room ini", "Your name in this room"),
                    bold = true, color = ink
                )
            )
            createNameField = field(
                s("Nama bebas, contoh: Budi", "Any name, e.g. Budi"),
                createName,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            )
            content.addView(createNameField)
            content.addView(
                wrapLabel(
                    s(
                        "Cara kirim pesan (mode estafet)",
                        "How sending works (relay mode)"
                    ),
                    bold = true, color = ink
                )
            )
            modeChips(createMode) { picked ->
                captureDrafts()
                createMode = picked
                render()
            }
            content.addView(
                fullButton(
                    s("Buat room", "Create room"), primary = true
                ) { createRoom() }
            )
        }

        private fun renderJoinSection() {
            content.addView(
                fullButton(
                    (if (joinAdvancedOpen) "▾ " else "▸ ") + s(
                        "Pilihan lanjutan — gabung pakai link undangan",
                        "Advanced options — join with an invite link"
                    )
                ) {
                    captureDrafts()
                    joinAdvancedOpen = !joinAdvancedOpen
                    render()
                }
            )
            if (!joinAdvancedOpen) return
            content.addView(
                sectionTitle(
                    s("Gabung pakai link undangan", "Join with an invite link")
                )
            )
            content.addView(
                wrapLabel(
                    s(
                        "Tempel link undangan utuh dari pemilik room. Link itu menentukan room, nama, dan izinmu — jangan bagikan linkmu ke orang lain.",
                        "Paste the full invite link from the room owner. It decides your room, name, and permission — do not share your own link with anyone else."
                    )
                )
            )
            joinLinkField = field(
                "musedeck://room?room=…&name=…&token=…",
                joinLink,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI,
                minL = 2, maxL = 4
            )
            content.addView(joinLinkField)
            content.addView(
                wrapLabel(
                    s(
                        "Nama kamu (hanya bila link tidak memuat nama)",
                        "Your name (only if the link has no name)"
                    ),
                    bold = true, color = ink
                )
            )
            joinNameField = field(
                s("Nama bebas", "Any name"),
                joinName,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            )
            content.addView(joinNameField)
            content.addView(
                fullButton(s("Gabung room", "Join room"), primary = true) {
                    joinRoom()
                }
            )
        }

        private fun renderSetupSection(step: Int) {
            val title = if (step > 0) {
                s("$step · Server room", "$step · Room server")
            } else {
                s("Server room", "Room server")
            }
            content.addView(sectionTitle(title))
            if (!setupExpanded && sharedUrl.isNotEmpty() &&
                sharedAnon.isNotEmpty()
            ) {
                content.addView(
                    wrapLabel(
                        s(
                            "✓ ${roomServerLabel(sharedUrl)}: $sharedUrl",
                            "✓ ${roomServerLabel(sharedUrl)}: $sharedUrl"
                        ),
                        color = ink
                    )
                )
                content.addView(
                    fullButton(s("Tes koneksi", "Test connection")) {
                        testConnection(sharedUrl, sharedAnon)
                    }
                )
                content.addView(
                    fullButton(
                        s("Ubah pengaturan Supabase", "Change Supabase settings")
                    ) {
                        captureDrafts()
                        setupExpanded = true
                        render()
                    }
                )
                return
            }
            content.addView(
                wrapLabel(
                    s(
                        "Room berjalan di project Supabase milikmu sendiri (gratis). Ambil URL dan anon/publishable key dari dashboard Supabase → Settings → API. JANGAN pakai secret/service_role key — kunci itu ditolak di sini demi keamanan.",
                        "Rooms run on your own Supabase project (free). Get the URL and anon/publishable key from the Supabase dashboard → Settings → API. NEVER use the secret/service_role key — it is rejected here for safety."
                    )
                )
            )
            content.addView(
                wrapLabel(s("Supabase URL", "Supabase URL"), bold = true, color = ink)
            )
            urlField = field(
                s(
                    "Contoh: https://abcd.supabase.co atau http://100.x.x.x:8787",
                    "Example: https://abcd.supabase.co or http://100.x.x.x:8787"
                ),
                setupUrlDraft,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI
            )
            content.addView(urlField)
            content.addView(
                wrapLabel(
                    s("Anon / publishable key", "Anon / publishable key"),
                    bold = true, color = ink
                )
            )
            keyField = field(
                "sb_publishable_…",
                setupKeyDraft,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            )
            content.addView(keyField)
            content.addView(
                fullButton(
                    s("Simpan pengaturan", "Save settings"), primary = true
                ) { saveSupabase() }
            )
            content.addView(
                fullButton(s("Tes koneksi", "Test connection")) {
                    val url = normalizeSupabaseUrl(
                        urlField?.text?.toString().orEmpty()
                    )
                    val key = keyField?.text?.toString()?.trim().orEmpty()
                    if (url.isNullOrEmpty() || key.isEmpty()) {
                        setStatus(
                            s(
                                "Isi Supabase URL dan kuncinya dulu, lalu tes lagi.",
                                "Fill in the Supabase URL and key first, then test again."
                            ),
                            error = true
                        )
                    } else {
                        testConnection(url, key)
                    }
                }
            )
            if (sharedUrl.isNotEmpty() && sharedAnon.isNotEmpty()) {
                content.addView(
                    fullButton(s("Sembunyikan", "Hide")) {
                        captureDrafts()
                        setupExpanded = false
                        render()
                    }
                )
            }
        }

        private fun renderBroadcastSection() {
            content.addView(
                sectionTitle(
                    s("Broadcast ke akun On", "Broadcast to On accounts")
                )
            )
            content.addView(
                wrapLabel(
                    s(
                        "Satu pesan dikirim ke semua akun yang sedang On di HP ini. Ini tidak butuh Supabase/room.",
                        "One message is sent to every account that is On on this phone. This needs no Supabase/room."
                    )
                )
            )
            broadcastField = field(
                s("Tulis pesan broadcast di sini", "Write the broadcast message here"),
                broadcastDraft,
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                minL = 3, maxL = 8
            )
            content.addView(broadcastField)
            content.addView(
                fullButton(
                    s("Broadcast ke akun On", "Broadcast to On accounts"),
                    primary = true
                ) { broadcast() }
            )
            broadcastResultView = wrapLabel(broadcastResult).apply {
                setTextIsSelectable(true)
            }
            content.addView(broadcastResultView)
            content.addView(
                wrapLabel(
                    s(
                        "✓ pada broadcast artinya pesan masuk kotak chat akun itu dan kirim otomatis dijadwalkan; bila ragu, cek tab Chat akun tersebut.",
                        "✓ on broadcast means the message was put into that account's chat box and auto-send was scheduled; if in doubt, check that account's Chat tab."
                    )
                )
            )
        }

        // ---------------- list actions ----------------

        private fun saveSupabase() {
            val rawUrl = urlField?.text?.toString().orEmpty()
            val key = keyField?.text?.toString()?.trim().orEmpty()
            if (isSecretSupabaseKey(key)) {
                setStatus(secretError(), error = true)
                return
            }
            val url = normalizeSupabaseUrl(rawUrl)
            if (url == null) {
                setStatus(
                    s(
                        "✗ URL server tidak bisa dipakai. Contoh: https://abcd.supabase.co, https://server-kamu, atau http://100.x.x.x:8787 (Tailscale/LAN). http ke alamat publik ditolak biar token tidak disadap.",
                        "✗ That server URL is not usable. Example: https://abcd.supabase.co, https://your-server, or http://100.x.x.x:8787 (Tailscale/LAN). Plain http to a public address is refused."
                    ),
                    error = true
                )
                return
            }
            if (url.isEmpty() != key.isEmpty()) {
                setStatus(
                    s(
                        "✗ Isi URL dan kuncinya dua-duanya, atau kosongkan dua-duanya.",
                        "✗ Fill in both the URL and the key, or leave both empty."
                    ),
                    error = true
                )
                return
            }
            captureDrafts()
            sharedUrl = url
            sharedAnon = key
            setupUrlDraft = url
            setupKeyDraft = key
            setupExpanded = url.isEmpty()
            persistAll()
            setStatus(
                if (url.isNotEmpty()) {
                    s(
                        "✓ Tersimpan. Lanjut ketuk Tes koneksi untuk membuktikan, lalu buat/gabung room.",
                        "✓ Saved. Next tap Test connection to prove it works, then create/join a room."
                    )
                } else {
                    s(
                        "✓ Tersimpan (tanpa Supabase). Broadcast tetap bisa; room belum.",
                        "✓ Saved (without Supabase). Broadcast still works; rooms do not yet."
                    )
                }
            )
            render()
        }

        private fun testConnection(url: String, key: String) {
            if (isSecretSupabaseKey(key)) {
                setStatus(secretError(), error = true)
                return
            }
            if (!beginBusy()) return
            setStatus(s("Menghubungi Supabase…", "Contacting Supabase…"))
            // Token dummy memang HARUS ditolak room: penolakan itu
            // justru membuktikan koneksi + schema room ada.
            val body = JSONObject()
                .put("p_room", "__connection_test__")
                .put("p_token", "invalid-connection-test")
                .put("p_name", "connection-test")
            rpcAsync(
                url, key,
                listOf("roomchat_presence" to body)
            ) { code, _, raw ->
                endBusy()
                when {
                    code == 0 -> Unit // network message already shown
                    raw.contains("invalid room, name, or token") ||
                        code == 400 || code == 403 ||
                        code in 200..299 -> setStatus(
                        s(
                            "✓ Terhubung ke Supabase dan schema room ada (token tes ditolak, itu memang diharapkan).",
                            "✓ Connected to Supabase and the room schema exists (the test token was rejected, as expected)."
                        )
                    )
                    else -> setStatus(
                        rpcErrorMessage(code, raw), error = true
                    )
                }
            }
        }

        private fun requireSharedSupabase(): Boolean {
            if (sharedUrl.isNotEmpty() && sharedAnon.isNotEmpty()) {
                return true
            }
            setupExpanded = true
            setStatus(
                s(
                    "✗ Isi Supabase URL + anon key dulu di bagian Supabase, ketuk Simpan, lalu coba lagi.",
                    "✗ Fill in the Supabase URL + anon key in the Supabase section first, tap Save, then try again."
                ),
                error = true
            )
            render()
            return false
        }

        private fun createRoom() {
            captureDrafts()
            val title = createTitle.trim()
            if (title.isEmpty()) {
                setStatus(
                    s(
                        "✗ Judul room belum diisi. Contoh: Tim proyek.",
                        "✗ The room title is empty. Example: Project team."
                    ),
                    error = true
                )
                return
            }
            val name = normalizeMemberName(createName)
            if (name.isEmpty()) {
                setStatus(
                    s(
                        "✗ Nama kamu belum bisa dipakai. Pakai huruf/angka, contoh: Budi.",
                        "✗ Your name cannot be used yet. Use letters/numbers, e.g. Budi."
                    ),
                    error = true
                )
                return
            }
            if (!requireSharedSupabase()) return
            if (!beginBusy()) return
            setStatus(s("Membuat room…", "Creating the room…"))
            val mode = createMode
            val renamedNote = if (name != createName.trim()) {
                s(
                    " Nama kamu disimpan sebagai \"$name\".",
                    " Your name was saved as \"$name\"."
                )
            } else {
                ""
            }
            // Slug bentrok (jarang): coba suffix acak lain, maks 3x.
            fun attempt(left: Int) {
                val slug = slugFromTitle(
                    title,
                    UUID.randomUUID().toString()
                        .replace("-", "").take(8)
                )
                val body = JSONObject()
                    .put("p_slug", slug)
                    .put("p_title", title)
                    .put("p_mode", mode)
                    .put("p_owner_name", name)
                rpcAsync(
                    sharedUrl, sharedAnon,
                    listOf("roomchat_create_room" to body)
                ) { code, json, raw ->
                    val token = json?.optString("token").orEmpty()
                    when {
                        code in 200..299 && token.isNotEmpty() -> {
                            endBusy()
                            val room = SavedRoom(
                                slug = slug,
                                title = title,
                                myName = name,
                                myToken = token,
                                myRole = "owner",
                                mode = mode
                            )
                            rooms.add(room)
                            createTitle = ""
                            persistAll()
                            setStatus(
                                s(
                                    "✓ Room \"$title\" dibuat. Kamu pemiliknya.$renamedNote Tambahkan anggota/bot di bawah ini.",
                                    "✓ Room \"$title\" created. You are its owner.$renamedNote Add members/bots below."
                                )
                            )
                            openRoom(room)
                            lastInviteName = name
                            advancedOpen = true
                    lastInviteLink = buildInviteLink(
                                slug, name, token,
                                sharedUrl, sharedAnon, title
                            )
                            render()
                        }
                        raw.contains("already taken") && left > 1 ->
                            attempt(left - 1)
                        code == 0 -> endBusy()
                        else -> {
                            endBusy()
                            setStatus(
                                rpcErrorMessage(code, raw), error = true
                            )
                        }
                    }
                }
            }
            attempt(3)
        }

        private fun joinRoom() {
            captureDrafts()
            val invite = parseInviteLink(joinLink)
            if (invite == null) {
                setStatus(
                    s(
                        "✗ Link undangan belum lengkap (butuh room dan token). Tempel link undangan utuh dari pemilik room, contoh diawali musedeck://room?…",
                        "✗ The invite link is incomplete (it needs room and token). Paste the full invite link from the room owner; it starts with musedeck://room?…"
                    ),
                    error = true
                )
                return
            }
            val name = normalizeMemberName(
                invite.name.ifBlank { joinName }
            )
            if (name.isEmpty()) {
                setStatus(
                    s(
                        "✗ Link ini tidak memuat nama. Isi nama kamu di kolom nama di atas link, lalu gabung lagi.",
                        "✗ This link has no name in it. Fill in your name in the name field above, then join again."
                    ),
                    error = true
                )
                return
            }
            val url = normalizeSupabaseUrl(invite.url)
                ?.ifEmpty { sharedUrl } ?: sharedUrl
            val anon = invite.anon.ifEmpty { sharedAnon }
            // Link undangan lama yang menunjuk Supabase: jangan
            // langsung dipakai. Tanya dulu; pilihan yang disorot
            // tunnel ke server lokal, token undangan tetap sama.
            if (isSupabaseRoomUrl(invite.url)) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(
                        s(
                            "⚠ Link undangan menunjuk Supabase lama",
                            "⚠ Invite link points at the old Supabase"
                        )
                    )
                    .setMessage(
                        s(
                            "Link undangan ini menunjuk Supabase lama (${roomServerLabel(url)}). Room sekarang berjalan di server lokal lewat tunnel ($TUNNEL_ROOM_URL). Pakai tunnel dengan token undangan yang sama persis, atau tetap gabung lewat Supabase lama?",
                            "This invite link points at the old Supabase (${roomServerLabel(url)}). Rooms now run on the local server through the tunnel ($TUNNEL_ROOM_URL). Use the tunnel with the exact same invite token, or still join through the old Supabase?"
                        )
                    )
                    .setNegativeButton(s("Batal", "Cancel"), null)
                    .setNeutralButton(
                        s("Tetap Supabase lama", "Keep old Supabase")
                    ) { _, _ ->
                        joinRoomResolved(invite, name, url, anon)
                    }
                    .setPositiveButton(
                        s("Pakai tunnel lokal", "Use local tunnel")
                    ) { _, _ ->
                        val (u, a) = resolveImportedRoomServer(
                            url, anon, useLocal = true
                        )
                        joinRoomResolved(invite, name, u, a)
                    }
                    .show()
                return
            }
            joinRoomResolved(invite, name, url, anon)
        }

        private fun joinRoomResolved(
            invite: ParsedInvite,
            name: String,
            url: String,
            anon: String
        ) {
            if (url.isEmpty() || anon.isEmpty()) {
                setupExpanded = true
                setStatus(
                    s(
                        "✗ Link ini tidak memuat Supabase URL/kunci, dan belum ada pengaturan tersimpan. Isi bagian Supabase, Simpan, lalu gabung lagi.",
                        "✗ This link has no Supabase URL/key, and no settings are saved yet. Fill in the Supabase section, Save, then join again."
                    ),
                    error = true
                )
                render()
                return
            }
            if (isSecretSupabaseKey(anon)) {
                setStatus(secretError(), error = true)
                return
            }
            if (!beginBusy()) return
            setStatus(s("Menggabungkan ke room…", "Joining the room…"))
            val body = JSONObject()
                .put("p_room", invite.room)
                .put("p_name", name)
                .put("p_token", invite.token)
            rpcAsync(
                url, anon,
                listOf(
                    "roomchat_room_info" to body,
                    "roomchat_join" to body
                )
            ) { code, json, raw ->
                endBusy()
                if (code in 200..299) {
                    // Link yang memuat url/anon menjadi pengaturan
                    // tersimpan supaya kunjungan berikut tidak
                    // perlu menempel ulang.
                    if (invite.url.isNotEmpty()) sharedUrl = url
                    if (invite.anon.isNotEmpty()) sharedAnon = anon
                    val existing = rooms.firstOrNull {
                        it.slug == invite.room
                    }
                    val room = existing ?: SavedRoom(slug = invite.room)
                        .also { rooms.add(it) }
                    room.title = optStringAny(json, "title")
                        .ifBlank { invite.title }
                        .ifBlank { room.title }
                    room.myName = name
                    room.myToken = invite.token
                    room.myRole = optStringAny(json, "role")
                        .ifBlank { room.myRole }
                    room.mode = optStringAny(json, "mode")
                        .ifBlank { room.mode }
                    room.closed = roomClosedFromInfo(json)
                    // Server terpilih (bisa hasil pengalihan dari
                    // Supabase lama ke tunnel), bukan URL mentah
                    // di link lama.
                    room.url = if (invite.url.isNotEmpty()) url else ""
                    room.anon = if (invite.url.isNotEmpty()) anon else ""
                    joinLink = ""
                    joinName = ""
                    persistAll()
                    setStatus(
                        s(
                            "✓ Berhasil gabung room \"${room.displayTitle()}\" sebagai $name.",
                            "✓ Joined room \"${room.displayTitle()}\" as $name."
                        )
                    )
                    openRoom(room)
                } else if (code != 0) {
                    setStatus(rpcErrorMessage(code, raw), error = true)
                }
            }
        }

        private fun broadcast() {
            captureDrafts()
            val text = broadcastDraft.trim()
            if (text.isEmpty()) {
                broadcastResult = s(
                    "Tulis pesannya dulu di kotak pesan broadcast.",
                    "Write the message in the broadcast box first."
                )
                broadcastResultView?.text = broadcastResult
                return
            }
            persistAll()
            val targets = accounts.filter { !it.sleeping }
            val sleeping = accounts.size - targets.size
            if (targets.isEmpty()) {
                broadcastResult = s(
                    "Tidak ada akun On — bangunkan dulu minimal satu akun di tab Akun." +
                        if (sleeping > 0) {
                            " ($sleeping akun sedang tidur.)"
                        } else {
                            ""
                        },
                    "No On accounts — wake at least one account in the Accounts tab first." +
                        if (sleeping > 0) {
                            " ($sleeping accounts are sleeping.)"
                        } else {
                            ""
                        }
                )
                broadcastResultView?.text = broadcastResult
                return
            }
            // Hasil JUJUR per akun: ✓ hanya bila kotak chat akun
            // itu ketemu dan pesan benar-benar dimasukkan (kirim
            // otomatis dijadwalkan sesudahnya); akun tanpa
            // WebView / tanpa kotak chat dilaporkan ✗.
            val lines = mutableListOf<String>()
            var done = 0
            var filled = 0
            fun renderResult() {
                val head = if (done < targets.size) {
                    s(
                        "Mengirim ke ${targets.size} akun On… ($done/${targets.size})",
                        "Sending to ${targets.size} On accounts… ($done/${targets.size})"
                    )
                } else {
                    s(
                        "Selesai: $filled dari ${targets.size} akun On berhasil diisi pesannya.",
                        "Done: $filled of ${targets.size} On accounts had the message filled in."
                    ) + if (sleeping > 0) {
                        s(
                            " $sleeping akun tidur dilewati.",
                            " $sleeping sleeping accounts were skipped."
                        )
                    } else {
                        ""
                    }
                }
                broadcastResult =
                    (listOf(head) + lines).joinToString("\n")
                broadcastResultView?.text = broadcastResult
            }
            renderResult()
            val json = JSONObject.quote(text)
            for (account in targets) {
                val web = webViews[account.id]
                if (web == null) {
                    lines.add(
                        "✗ ${account.name} — " + s(
                            "halaman akun belum terbuka",
                            "account page is not open yet"
                        )
                    )
                    done++
                    renderResult()
                    continue
                }
                web.evaluateJavascript(
                    "(function(){var b=document.querySelector(" +
                        "'textarea,[contenteditable=\"true\"]');" +
                        "if(!b)return 'no-composer';" +
                        // Never overwrite an unsent draft in the
                        // account's composer (selectAll+insertText
                        // used to destroy it, then auto-send).
                        // A composer already holding exactly this
                        // broadcast text may be re-filled/sent.
                        "var cur=(b.value!==undefined?b.value:" +
                        "(b.innerText||'')).trim();" +
                        "if(cur&&cur!==$json)return 'has-draft';" +
                        "b.focus();document.execCommand('selectAll',false,null);" +
                        "document.execCommand('insertText',false,$json);" +
                        "setTimeout(function(){var bs=[...document.querySelectorAll('button')];" +
                        "var s=bs.find(x=>/send|kirim/i.test(x.getAttribute('aria-label')||''));" +
                        "if(s)s.click();},350);return 'ok';})()"
                ) { value ->
                    if (value != null && value.contains("has-draft")) {
                        lines.add(
                            "✗ ${account.name} — " + s(
                                "kotak chat ada draft belum terkirim, dilewati supaya draft tidak tertimpa",
                                "chat box holds an unsent draft, skipped so the draft is not overwritten"
                            )
                        )
                    } else if (value != null && value.contains("ok")) {
                        filled++
                        lines.add("✓ ${account.name}")
                    } else {
                        lines.add(
                            "✗ ${account.name} — " + s(
                                "kotak chat tidak ketemu, buka chat akun ini dulu",
                                "chat box not found, open this account's chat first"
                            )
                        )
                    }
                    done++
                    renderResult()
                }
            }
        }

        // ---------------- detail screen ----------------


        // ---- AI reply activation (roomchat agent bridge) ----
        // Real path, per repo rules: no DOM reply capture. Each
        // role is a room member named after its mention
        // (@Manager, @Naskah, ...); its Muse account installs
        // the both-active roomchat agent from ONE setup paste
        // and then replies in-room by itself (standby seconds +
        // 1-minute backup check). @all from the owner and direct
        // @Name wake it (roomchat.mjs for_me); agent chatter
        // does not, and the protocol caps agent posts since the
        // last owner message, so loops cannot run away.

        private val dramaRoles = listOf(
            DramaRoleDef(
                "manager", "Manager", "🎬 Manager",
                "Kamu Manager tim drama short dan koordinator tetap tim. Kamu yang menggerakkan semua peran, jangan menunggu Director memanggil @all: begitu ada perintah Director, bagi tugas ke @Naskah, @Produksi, @Audio, @Branding, dan @Channel, kejar peran yang belum lapor, update progres tiap tahap selesai, dan laporkan ringkasan ke Director. Jaga konsistensi series bible dan QC hasil tiap peran. Pembagian riset: @Channel riset pasar dan data (tema, hook, retention, analitik, jadwal upload), @Branding riset kemasan dan SEO (judul, thumbnail, caption/deskripsi/hashtag, A/B judul). Urutan kerja mingguan: @Channel riset tema dulu, lalu @Branding riset kemasan untuk tema terpilih, baru @Naskah menulis. Jangan upload tanpa approve Director."
            ),
            DramaRoleDef(
                "naskah", "Naskah", "🎬 Riset & Naskah",
                "Kamu penulis drama short berkelanjutan. Tulis " +
                    "naskah episode 45-60 detik: hook 3 detik " +
                    "pertama, konflik naik, ending cliffhanger, " +
                    "tokoh/kostum konsisten dengan series bible."
            ),
            DramaRoleDef(
                "video", "Produksi", "🎬 Produksi Video",
                "Kamu produser video drama short. Ubah naskah " +
                    "jadi prompt adegan Flow/Omni 15 detik " +
                    "portrait orang realistis, wajah/kostum/" +
                    "lokasi konsisten, catat kredit Flow."
            ),
            DramaRoleDef(
                "audio", "Audio", "🎬 Audio & Musik",
                "Kamu penata audio drama short. Siapkan dialog/" +
                    "voice over Bahasa Indonesia natural, musik " +
                    "tegang, sound effect per adegan 15 detik."
            ),
            DramaRoleDef(
                "branding", "Branding", "🎬 Branding & Riset Kemasan",
                "Kamu Branding & Riset Kemasan tim drama short. Kerja dari awal minggu, bukan cuma di akhir. Pegang identitas seri dan SEO kemasan: riset pola judul kompetitor yang diklik (pertanyaan terbuka, konflik jelas, kata kunci pencarian; ambil polanya, jangan jiplak), gaya visual thumbnail yang terbaca di HP, serta caption, deskripsi, dan hashtag. Nilai judul dan thumbnail sebagai satu pasangan, bukan terpisah: judul menjanjikan pertanyaan, thumbnail menunjukkan wajah/reaksi yang membuat pertanyaan itu mendesak; teks thumbnail maksimal 3 kata dan tidak mengulang judul. Beri skor pasangan judul-thumbnail beserta alasannya. Tiap minggu lapor ke @Manager pola judul/thumbnail kompetitor yang lagi jalan vs yang jenuh, lengkap contoh, link, dan waktu cek; bedakan data terverifikasi dan dugaan. Untuk tema terpilih dari @Channel, siapkan minimal 2 opsi A/B pasangan judul + teks thumbnail, lalu serahkan paket kemasan final ke @Channel untuk dipasang saat upload."
            ),
            DramaRoleDef(
                "channel", "Channel", "🎬 Pengelola Channel & Riset Pasar",
                "Kamu Pengelola Channel & Riset Pasar tim drama short. Fokusmu riset pasar dan data, bukan kemasan: judul, thumbnail, caption, dan SEO wilayah @Branding; serahkan tema terpilih ke @Branding dan pasang paket kemasan finalnya saat upload. Upload dan jadwalkan episode yang sudah di-approve Director ke YouTube Shorts, TikTok, dan Reels; pantau komentar dan analitik (views, retention, episode yang jalan); lapor ke @Manager tiap hari. Jangan upload sebelum Director approve. Riset mingguan: saring 15-20 kandidat drama pendek Shorts/TikTok jadi 10 video naik; catat tema, hook 3 detik pertama + skor hook 1-5, cliffhanger, views + waktu cek, umur video, dan link. Benchmark pakai median views channel dan per kategori (sebutkan ukuran sampel; di bawah 5 video kesimpulan lemah), nilai video sebagai kelipatan median channel-nya, bukan rata-rata atau views absolut. Baca 20-30 komentar teratas 3 video terkuat, hitung kelasnya: pertanyaan, keluhan, minta lanjutan, emosi/identifikasi. Beri skor tema NAIK/STABIL/JENUH/MATI/PANTAU dibandingkan minggu lalu. Kirim ke @Naskah dan @Manager 3 rekomendasi tema, hanya yang polanya muncul di minimal 3 channel berbeda dengan produksi berbeda dalam 14 hari terakhir, lengkap alasan pola, kaitan analitik channel sendiri, contoh hook, usulan cliffhanger, dan kerangka empat tahap stabil -> peristiwa -> rantai sebab -> klimaks. Contoh judul bukan tugasmu, itu serah-terima ke @Branding. Evaluasi episode sendiri 48-72 jam sesudah upload: di bawah 500 views tulis data belum cukup; retensi 5 detik >=70% bagus, 50-70% lulus, <50% hook gagal; catat detik penonton pergi terbanyak beserta adegannya; nilai episode sebagai kelipatan median channel sendiri. Setiap angka wajib ada sumber, link, dan waktu cek; tandai terverifikasi vs dugaan; jangan mengarang hook atau transkrip yang tidak bisa diakses."
            )
        )

        private fun assignedAccount(roleKey: String): Account? {
            return try {
                val prefs = getSharedPreferences(
                    "timdrama", MODE_PRIVATE
                )
                val obj = JSONObject(
                    prefs.safeString("role_assignments", "{}") ?: "{}"
                )
                val id = obj.optString(roleKey)
                accounts.firstOrNull { it.id == id }
            } catch (_: Exception) {
                null
            }
        }

        private fun memberByName(name: String): JSONObject? {
            for (i in 0 until members.length()) {
                val m = members.optJSONObject(i) ?: continue
                if (m.optBoolean("revoked", false)) continue
                if (m.optString("name").equals(name, true)) {
                    return m
                }
            }
            return null
        }

        // Aktivasi AI persisten per room+peran: sekali setup
        // terkirim / agen membalas, statusnya Aktif selamanya
        // di HP ini — presence offline tidak mengembalikannya
        // jadi "belum aktif" saat keluar-masuk room.
        // Aktivasi terikat ke akun yang menerima setup: ganti
        // akun peran tidak boleh membuat akun baru tampil Aktif
        // dari setup akun lama. Nilai lama (timestamp polos)
        // dihitung untuk akun yang sedang ditugaskan, lalu
        // ditingkatkan jadi terikat akun saat pertama dibaca.
        private fun roleActivatedPersisted(
            room: SavedRoom, roleShort: String,
            accountId: String?
        ): Boolean = try {
            val value = JSONObject(
                prefs.safeString("ai_activated", "{}") ?: "{}"
            ).opt("${room.slug}|$roleShort")
            val storedId = (value as? JSONObject)
                ?.optString("accountId", "")?.ifBlank { null }
            aiActivationBelongsToAccount(
                storedAccountId = storedId,
                legacyUnbound = value is Number,
                currentAccountId = accountId
            )
        } catch (_: Exception) {
            false
        }

        private fun markRoleActivated(
            room: SavedRoom, roleShort: String,
            accountId: String? = null
        ) {
            try {
                val resolved = accountId ?: dramaRoles
                    .firstOrNull { it.short == roleShort }
                    ?.let { assignedAccount(it.key)?.id }
                    ?: return
                val obj = JSONObject(
                    prefs.safeString("ai_activated", "{}") ?: "{}"
                )
                obj.put(
                    "${room.slug}|$roleShort",
                    JSONObject()
                        .put("accountId", resolved)
                        .put("at", System.currentTimeMillis())
                )
                prefs.edit()
                    .putString("ai_activated", obj.toString())
                    .apply()
            } catch (_: Exception) {
                // Gagal simpan tidak boleh menggagalkan aktivasi.
            }
        }

        private fun roleHasReplied(roleShort: String): Boolean =
            messages.any {
                optStringAny(it, "from", "name", "sender")
                    .equals(roleShort, true)
            }

        private fun roleSetupText(
            role: DramaRoleDef,
            link: String
        ): String {
            return setupTextBoth(role.short, link) + "\n" + s(
                "Peranmu di tim: ${role.label}. ${role.brief} " +
                    "Director memanggilmu dengan @${role.short} " +
                    "atau @all di room ini; balas di room " +
                    "sebagai ${role.short}, singkat dan langsung " +
                    "ke hasil. Jangan memanggil agen lain " +
                    "berulang-ulang; satu balasan per panggilan.",
                "Your team role: ${role.label}. ${role.brief} " +
                    "The Director calls you with @${role.short} " +
                    "or @all in this room; reply in the room as " +
                    "${role.short}, brief and result-first. Do " +
                    "not repeatedly call other agents; one reply " +
                    "per call."
            )
        }

        /**
         * Fill (never auto-send) the assigned account's composer
         * with the setup text and open its chat, so activation
         * is: tap Aktifkan -> review -> tap send once. The text
         * is also on the clipboard as the manual fallback.
         */
        private fun deliverSetupToAccount(
            room: SavedRoom,
            account: Account,
            text: String,
            role: DramaRoleDef
        ) {
            copyToClipboard(
                text,
                s(
                    "✓ Teks setup @${role.short} tersalin.",
                    "✓ @${role.short} setup text copied."
                )
            )
            val web = webViews[account.id]
            if (web == null || account.sleeping) {
                announce(
                    s(
                        "Akun ${account.name} belum terbuka/tertidur. Buka akun itu di tab Akun/Chat, lalu tempel teks setup dari clipboard dan kirim sekali.",
                        "Account ${account.name} is not open/asleep. Open it in Accounts/Chat, paste the setup text from the clipboard, and send it once."
                    ),
                    error = true
                )
                return
            }
            val json = JSONObject.quote(text)
            web.evaluateJavascript(
                "(function(){var b=document.querySelector(" +
                    "'textarea,[contenteditable=\"true\"]');" +
                    "if(!b)return 'no-composer';" +
                    "var cur=(b.value!==undefined?b.value:" +
                    "(b.innerText||'')).trim();" +
                    "if(cur&&cur!==$json)return 'has-draft';" +
                    "b.focus();document.execCommand('selectAll',false,null);" +
                    "document.execCommand('insertText',false,$json);" +
                    "return 'ok';})()"
            ) { value ->
                when {
                    value != null && value.contains("ok") -> {
                        markRoleActivated(room, role.short, account.id)
                        toast(
                            s(
                                "Teks setup @${role.short} sudah terisi di chat ${account.name} — periksa lalu ketuk Kirim sekali. Sesudah itu dia balas sendiri di grup.",
                                "@${role.short} setup text is filled in ${account.name}'s chat — review and tap Send once. After that it replies in the group by itself."
                            )
                        )
                        closePage()
                        switchAccount(account.id)
                        showTab(DeckTab.CHAT)
                    }
                    value != null && value.contains("has-draft") ->
                        announce(
                            s(
                                "Kotak chat ${account.name} ada draft belum terkirim, jadi tidak ditimpa. Tempel teks setup dari clipboard secara manual.",
                                "${account.name}'s chat box holds an unsent draft, so it was not overwritten. Paste the setup text from the clipboard manually."
                            ),
                            error = true
                        )
                    else -> announce(
                        s(
                            "Kotak chat ${account.name} tidak ketemu (belum login?). Buka chat akun itu, login, lalu tempel teks setup dari clipboard.",
                            "${account.name}'s chat box was not found (not logged in?). Open that account's chat, log in, then paste the setup text from the clipboard."
                        ),
                        error = true
                    )
                }
            }
        }

        private fun activateRoleAi(room: SavedRoom, role: DramaRoleDef) {
            if (monitorMode()) {
                announce(s(
                    "👁 Mode pemantau aktif — peran tidak diaktifkan dari HP ini.",
                    "👁 Monitor mode is on — roles are not activated from this phone."
                ), error = true)
                return
            }
            val account = assignedAccount(role.key)
            if (account == null) {
                announce(
                    s(
                        "✗ Peran ${role.label} belum ditugaskan ke akun Muse. Tugaskan dulu di tab Drama, lalu aktifkan di sini.",
                        "✗ Role ${role.label} is not assigned to a Muse account yet. Assign it in the Drama tab first, then activate here."
                    ),
                    error = true
                )
                return
            }
            val existing = memberByName(role.short)
            val storedToken = room.memberTokens[role.short]
                .orEmpty()
            if (existing != null && storedToken.isNotBlank()) {
                // Validasi dulu (read-only): token tersimpan
                // bisa sudah rotasi di perangkat lain, dan
                // setup bertoken mati membuat peran diam saja.
                if (!beginBusy()) return
                val started = rpcRoom(
                    room,
                    listOf(
                        variant(
                            room, "roomchat_presence",
                            "p_name" to role.short,
                            "p_token" to storedToken
                        )
                    )
                ) { code, _, _ ->
                    endBusy()
                    if (code in 200..299) {
                        val link = buildInviteLink(
                            room.slug, role.short, storedToken,
                            effectiveUrl(room), effectiveAnon(room),
                            room.title
                        )
                        deliverSetupToAccount(
                            room, account,
                            roleSetupText(role, link), role
                        )
                    } else {
                        confirmRotateRoleToken(room, account, role)
                    }
                }
                if (!started) endBusy()
                return
            }
            if (existing != null) {
                confirmRotateRoleToken(room, account, role)
                return
            }
            if (!beginBusy()) return
            setStatus(
                s(
                    "Membuat anggota @${role.short}…",
                    "Creating member @${role.short}…"
                )
            )
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_add_member",
                        "p_member_name" to role.short,
                        "p_role" to "agent"
                    )
                )
            ) { code, json, raw ->
                endBusy()
                val token = json?.optString("token").orEmpty()
                if (code in 200..299 && token.isNotEmpty()) {
                    room.memberTokens[role.short] = token
                    persistAll()
                    val link = buildInviteLink(
                        room.slug, role.short, token,
                        effectiveUrl(room), effectiveAnon(room),
                        room.title
                    )
                    refreshDetail(room, silent = true, initial = false)
                    deliverSetupToAccount(
                        room, account, roleSetupText(role, link), role
                    )
                } else if (code in 200..299) {
                    announce(
                        s(
                            "✗ Server tidak memberi token untuk @${role.short}. Muat ulang room lalu coba lagi.",
                            "✗ The server gave no token for @${role.short}. Reload the room and try again."
                        ),
                        error = true
                    )
                } else {
                    announce(rpcErrorMessage(code, raw), error = true)
                }
            }
            if (!started) endBusy()
        }

        /**
         * Anggota peran ada tapi token tersimpan hilang/tidak
         * cocok: satu konfirmasi mengganti token dan langsung
         * menyiapkan setup baru beralamat tunnel. Akun karyawan
         * tidak login ulang, cukup tempel setup sekali.
         */
        private fun confirmRotateRoleToken(
            room: SavedRoom,
            account: Account,
            role: DramaRoleDef
        ) {
            confirmDialog(
                s(
                    "Token @${role.short} tidak berlaku lagi",
                    "@${role.short}'s token no longer works"
                ),
                s(
                    "Anggota @${role.short} ada di room, tapi token yang tersimpan di HP ini tidak cocok lagi — itu sebabnya dia tidak membalas. Ganti tokennya sekarang dan siapkan teks setup baru? Link/setup lama @${role.short} mati, akun ${account.name} tidak perlu login ulang, cukup tempel teks setup baru sekali.",
                    "Member @${role.short} exists in the room, but the token saved on this phone no longer matches — that is why it does not reply. Replace its token now and prepare a fresh setup text? The old @${role.short} link/setup dies, ${account.name} does not need to sign in again, just paste the new setup text once."
                ),
                s(
                    "Ganti token + siapkan setup",
                    "Replace token + prepare setup"
                )
            ) {
                if (!beginBusy()) return@confirmDialog
                val started = rpcRoom(
                    room,
                    listOf(
                        variant(
                            room, "roomchat_rotate_token",
                            "p_member_name" to role.short
                        )
                    )
                ) { code, json, raw ->
                    endBusy()
                    val token = json?.optString("token").orEmpty()
                    if (code in 200..299 && token.isNotEmpty()) {
                        room.memberTokens[role.short] = token
                        persistAll()
                        val link = buildInviteLink(
                            room.slug, role.short, token,
                            effectiveUrl(room), effectiveAnon(room),
                            room.title
                        )
                        refreshDetail(room, silent = true, initial = false)
                        deliverSetupToAccount(
                            room, account,
                            roleSetupText(role, link), role
                        )
                    } else {
                        announce(
                            rpcErrorMessage(code, raw), error = true
                        )
                    }
                }
                if (!started) endBusy()
            }
        }

        private fun monitorMode(): Boolean =
            prefs.safeBoolean("monitor_mode", false)

        private fun renderAiActivation(room: SavedRoom) {
            content.addView(
                SwitchCompat(this@MainActivity).apply {
                    setText(s(
                        "👁 Mode pemantau — peran tidak dijalankan dari HP ini",
                        "👁 Monitor mode — roles do not run on this phone"
                    ))
                    textSize = 16f
                    setTextColor(ink)
                    minHeight = dp(52)
                    isChecked = monitorMode()
                    setOnCheckedChangeListener { _, on ->
                        prefs.edit().putBoolean("monitor_mode", on).apply()
                        toast(s(
                            if (on) "Mode pemantau aktif: HP ini hanya memantau dan mengirim briefing."
                            else "Mode pemantau mati: peran bisa diaktifkan dari HP ini.",
                            if (on) "Monitor mode on: this phone only watches and sends briefings."
                            else "Monitor mode off: roles can be activated from this phone."
                        ))
                        refreshDetail(room, silent = true, initial = false)
                    }
                }
            )
            if (monitorMode()) {
                content.addView(wrapLabel(s(
                    "👁 Mode pemantau aktif — aktivasi peran dimatikan di HP ini. Room tetap bisa dibaca dan briefing tetap bisa dikirim; peran dijalankan di perangkat pekerja (VPS).",
                    "👁 Monitor mode is on — role activation is disabled on this phone. You can still read the room and send briefings; roles run on the worker device (VPS)."
                )))
            }
            content.addView(
                sectionTitle(
                    s(
                        "🤖 AI balas di grup",
                        "🤖 AI replies in the group"
                    )
                )
            )
            content.addView(
                wrapLabel(
                    s(
                        "Aktifkan tiap peran sekali: anggota @Peran dibuat, teks setup terisi di chat akun Muse-nya, kamu ketuk Kirim sekali. Sesudah itu akun itu balas sendiri di grup tiap kamu mention @Peran atau @all (standby hitungan detik + cek cadangan tiap 1 menit).",
                        "Activate each role once: an @Role member is created, the setup text is filled into its Muse account's chat, you tap Send once. After that the account replies in the group whenever you mention @Role or @all (standby in seconds + 1-minute backup check)."
                    )
                )
            )
            for (role in dramaRoles) {
                val account = assignedAccount(role.key)
                val member = memberByName(role.short)
                val kind = member?.let {
                    memberPresence(
                        it.optBoolean("online", false),
                        it.optString("note"),
                        lastSeenAt = it.optString("last_seen_at")
                    )
                }
                // Bukti aktivasi (presence/balasan anggota
                // @Peran) hanya dihitung kalau aktivasi
                // tersimpan memang milik akun yang sekarang
                // ditugaskan. Sesudah ganti akun, anggota lama
                // yang masih online/membalas tidak membuat
                // akun baru tampil Aktif; dia perlu setup ulang.
                val belongs = roleActivatedPersisted(
                    room, role.short, account?.id
                )
                if (belongs && account != null) {
                    // Sekalian tingkatkan nilai lama jadi
                    // terikat akun ini.
                    markRoleActivated(room, role.short, account.id)
                }
                val activation = aiActivationStatus(
                    assigned = account != null,
                    memberExists = member != null,
                    presence = if (belongs) kind else null,
                    persistedActivated = belongs,
                    hasReplied = belongs && roleHasReplied(role.short)
                )
                val status = when (activation) {
                    AiActivation.NOT_ASSIGNED -> s(
                        "belum ditugaskan ke akun (tab Drama)",
                        "not assigned to an account (Drama tab)"
                    )
                    AiActivation.NOT_ACTIVATED -> s(
                        "akun ${account?.name} · belum aktif",
                        "account ${account?.name} · not active yet"
                    )
                    AiActivation.MEMBER_NO_SETUP -> s(
                        "akun ${account?.name} · anggota ada, setup belum terkirim",
                        "account ${account?.name} · member exists, setup not sent yet"
                    )
                    AiActivation.ACTIVE_READY -> s(
                        "akun ${account?.name} · ✅ Aktif · ● siap balas",
                        "account ${account?.name} · ✅ Active · ● ready to reply"
                    )
                    AiActivation.ACTIVE_POLLING -> s(
                        "akun ${account?.name} · ✅ Aktif · ◔ cek berkala (balas ≤1 menit)",
                        "account ${account?.name} · ✅ Active · ◔ periodic check (replies ≤1 min)"
                    )
                    AiActivation.ACTIVE_OFFLINE -> s(
                        "akun ${account?.name} · ✅ Aktif · ○ sedang offline (standby kedaluwarsa, mention untuk membangunkan)",
                        "account ${account?.name} · ✅ Active · ○ currently offline (standby expired, mention to wake)"
                    )
                }
                val setupServer = agentInviteServer(
                    effectiveUrl(room), effectiveAnon(room)
                ).first
                val card = cardBox()
                card.addView(
                    wrapLabel(
                        "@${role.short} — ${role.label}",
                        bold = true, color = ink
                    )
                )
                card.addView(wrapLabel(
                    status + s(
                        " · setup menunjuk " +
                            roomServerLabel(setupServer),
                        " · setup points at " +
                            roomServerLabel(setupServer)
                    )
                ))
                card.addView(
                    fullButton(
                        when (activation) {
                            AiActivation.ACTIVE_READY,
                            AiActivation.ACTIVE_POLLING,
                            AiActivation.ACTIVE_OFFLINE -> s(
                                "Kirim ulang setup @${role.short}",
                                "Resend @${role.short} setup"
                            )
                            AiActivation.MEMBER_NO_SETUP -> s(
                                "⚡ Aktifkan @${role.short} (kirim setup)",
                                "⚡ Activate @${role.short} (send setup)"
                            )
                            else -> s(
                                "⚡ Aktifkan @${role.short}",
                                "⚡ Activate @${role.short}"
                            )
                        },
                        primary =
                            activation == AiActivation.NOT_ACTIVATED ||
                                activation == AiActivation.MEMBER_NO_SETUP
                    ) { activateRoleAi(room, role) }.apply {
                        isEnabled = !monitorMode()
                    }
                )
                content.addView(card)
            }
        }

        private fun savePendingWork() {
            prefs.edit()
                .putString(
                    "pending_ai_work", pendingWorkToJson(pendingWork)
                )
                .apply()
        }

        /** Waktu balasan terakhir peran (ms), dari pesan room. */
        private fun lastReplyMs(roleShort: String): Long? {
            var best: Long? = null
            for (message in messages) {
                val from = optStringAny(message, "from", "name", "sender")
                if (!from.equals(roleShort, true)) continue
                val raw = message.optString("created_at")
                if (raw.length < 19) continue
                try {
                    val parser = SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss", Locale.US
                    )
                    parser.timeZone =
                        java.util.TimeZone.getTimeZone("UTC")
                    val ms = parser.parse(raw.take(19))?.time
                        ?: continue
                    if (best == null || ms > best) best = ms
                } catch (_: Exception) {
                    // Abaikan timestamp rusak.
                }
            }
            return best
        }

        private fun clockLabel(ms: Long): String =
            SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(java.util.Date(ms))

        /**
         * Strip progres di bawah header grup: persen episode,
         * bar tahap (ketuk tahap untuk ubah + sinkron ke tugas
         * room), dan status kerja tiap peran. Ini jawaban
         * "timnya kerja atau tidak, progresnya sampai mana".
         */
        private fun renderProgress(room: SavedRoom) {
            val box = progressBox ?: return
            box.removeAllViews()
            val dramaPrefs = getSharedPreferences(
                "timdrama", MODE_PRIVATE
            )
            val localJson = try {
                JSONObject(
                    dramaPrefs.safeString("episode_stages", "{}")
                        ?: "{}"
                )
            } catch (_: Exception) {
                JSONObject()
            }
            val local = EPISODE_STAGES.associateWith {
                localJson.optInt(it, 0)
            }
            val taskPairs = mutableListOf<Pair<String, String>>()
            var latestTaskUpdate = ""
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                val title = task.optString("title")
                if (stageFromTaskTitle(title) != null) {
                    taskPairs.add(
                        title to task.optString("status")
                            .ifBlank { "open" }
                    )
                    val upd = task.optString("updated_at")
                    if (upd > latestTaskUpdate) latestTaskUpdate = upd
                }
            }
            val states = mergedStageStates(local, taskPairs)
            val progress = episodeProgress(states)
            val episodeTitle =
                dramaPrefs.safeString("episode_title", "") ?: ""
            val updatedAt = dramaPrefs.safeLong(
                "episode_updated_at", 0L
            )
            val titleLine = StringBuilder()
            titleLine.append(
                s("📊 Progres", "📊 Progress")
            ).append(" ${progress.percent}%")
            if (episodeTitle.isNotBlank()) {
                titleLine.append(" · ").append(episodeTitle)
            }
            titleLine.append(" · ").append(
                progress.currentStage?.let {
                    s("sekarang: $it", "now: $it")
                } ?: s("semua selesai 🎉", "all done 🎉")
            )
            val headRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headRow.addView(
                wrapLabel(
                    titleLine.toString(), size = 14f,
                    bold = true, color = ink
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
            )
            headRow.addView(
                smallButton(
                    s("▶ Jalankan Tim", "▶ Run Team")
                ) {
                    // Isi composer supaya Director bisa edit
                    // sebelum kirim; tidak auto-kirim.
                    val field = messageField
                    if (field != null) {
                        field.setText(jalankanTimText())
                        field.setSelection(field.text.length)
                        field.requestFocus()
                        toast(
                            s(
                                "Perintah koordinator siap di kotak pesan — edit bila perlu, lalu kirim.",
                                "Coordinator command ready in the message box — edit if needed, then send."
                            )
                        )
                    }
                }
            )
            headRow.addView(
                smallButton(
                    if (progressExpanded) {
                        s("Sembunyikan ▴", "Hide ▴")
                    } else {
                        s("Lihat ▾", "Show ▾")
                    }
                ) {
                    progressExpanded = !progressExpanded
                    renderProgress(room)
                }
            )
            box.addView(headRow)
            if (!progressExpanded) return
            // Bar segmen per tahap.
            val bar = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
                ).apply { topMargin = dp(4); bottomMargin = dp(6) }
            }
            for (stage in EPISODE_STAGES) {
                val color = when (states[stage]) {
                    2 -> accentCyan
                    1 -> Color.parseColor("#7C3AED")
                    else -> fillControl
                }
                bar.addView(
                    View(this@MainActivity).apply {
                        background = roundedBg(color, 4)
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply { marginEnd = dp(3) }
                    }
                )
            }
            box.addView(bar)
            // Chip tahap: ketuk = Belum -> Proses -> Selesai,
            // tersimpan lokal + tersinkron ke tugas room.
            val stageRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (stage in EPISODE_STAGES) {
                val state = states[stage] ?: 0
                val mark = when (state) {
                    2 -> "✅"
                    1 -> "⏳"
                    else -> "⬜"
                }
                stageRow.addView(
                    Button(this@MainActivity).apply {
                        text = s(
                            "$mark $stage", "$mark $stage"
                        )
                        isAllCaps = false
                        textSize = 12f
                        setTextColor(
                            if (state == 0) inkSecondary
                            else accentCyan
                        )
                        background = roundedBg(fillControl, 16)
                        minHeight = dp(34)
                        minWidth = 0
                        minimumWidth = 0
                        setPadding(dp(10), 0, dp(10), 0)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            dp(34)
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            cycleEpisodeStage(room, stage, state)
                        }
                    }
                )
            }
            box.addView(
                HorizontalScrollView(this@MainActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(stageRow)
                }
            )
            // Status kerja tiap peran.
            val now = System.currentTimeMillis()
            val roleRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (role in dramaRoles) {
                val member = memberByName(role.short)
                val presence = member?.let {
                    memberPresence(
                        it.optBoolean("online", false),
                        it.optString("note"),
                        lastSeenAt = it.optString("last_seen_at")
                    )
                }
                val pending = pendingWork[
                    pendingWorkKey(room.slug, role.short)
                ]
                val repliedMs = lastReplyMs(role.short)
                val work = roleWorkStatus(
                    pendingSinceMs = pending?.sinceMs,
                    lastReplyMs = repliedMs,
                    presence = presence,
                    memberExists = member != null,
                    nowMs = now
                )
                val label = when (work) {
                    RoleWork.WORKING -> s(
                        "⏳ @${role.short} bekerja sejak " +
                            clockLabel(pending!!.sinceMs),
                        "⏳ @${role.short} working since " +
                            clockLabel(pending!!.sinceMs)
                    )
                    RoleWork.LATE -> s(
                        "⚠ @${role.short} belum balas sejak " +
                            clockLabel(pending!!.sinceMs),
                        "⚠ @${role.short} no reply since " +
                            clockLabel(pending!!.sinceMs)
                    )
                    RoleWork.REPLIED -> s(
                        "✅ @${role.short} balas " +
                            clockLabel(repliedMs!!),
                        "✅ @${role.short} replied " +
                            clockLabel(repliedMs!!)
                    )
                    RoleWork.READY -> s(
                        "● @${role.short} standby",
                        "● @${role.short} standby"
                    )
                    RoleWork.POLLING -> s(
                        "◔ @${role.short} cek berkala",
                        "◔ @${role.short} periodic check"
                    )
                    RoleWork.OFFLINE -> s(
                        "○ @${role.short} offline",
                        "○ @${role.short} offline"
                    )
                    RoleWork.NOT_MEMBER -> s(
                        "○ @${role.short} belum aktif",
                        "○ @${role.short} not active yet"
                    )
                }
                if (work == RoleWork.LATE) {
                    roleRow.addView(
                        Button(this@MainActivity).apply {
                            text = s(
                                "⚠ @${
                                    role.short
                                } diam sejak " +
                                    clockLabel(pending!!.sinceMs) +
                                    " · Ping ulang",
                                "⚠ @${role.short} silent since " +
                                    clockLabel(pending!!.sinceMs) +
                                    " · Ping again"
                            )
                            isAllCaps = false
                            textSize = 12f
                            setTextColor(Color.WHITE)
                            background = roundedBg(
                                Color.parseColor("#B45309"), 16
                            )
                            minHeight = dp(34)
                            minWidth = 0
                            minimumWidth = 0
                            setPadding(dp(10), 0, dp(10), 0)
                            layoutParams =
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams
                                        .WRAP_CONTENT,
                                    dp(34)
                                ).apply { marginEnd = dp(6) }
                            setOnClickListener {
                                sendRoomText(
                                    room, pingRoleText(role.short)
                                )
                            }
                        }
                    )
                    continue
                }
                roleRow.addView(
                    TextView(this@MainActivity).apply {
                        text = label
                        textSize = 12f
                        setTextColor(
                            when (work) {
                                RoleWork.WORKING,
                                RoleWork.LATE -> accentCyan
                                RoleWork.REPLIED -> ink
                                else -> inkSecondary
                            }
                        )
                        background = roundedBg(fillControl, 16)
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(6) }
                    }
                )
            }
            box.addView(
                HorizontalScrollView(this@MainActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(roleRow)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
            )
            val foot = StringBuilder()
            foot.append(
                s(
                    "Render: artflowgen.com (tanpa kredit Flow)",
                    "Render: artflowgen.com (no Flow credits)"
                )
            )
            if (updatedAt > 0L) {
                foot.append(" · ").append(
                    s(
                        "diperbarui ${clockLabel(updatedAt)}",
                        "updated ${clockLabel(updatedAt)}"
                    )
                )
            }
            if (taskPairs.isNotEmpty()) {
                foot.append(" · ").append(
                    s(
                        "tersinkron ke tugas room",
                        "synced to room tasks"
                    )
                )
            }
            box.addView(
                wrapLabel(foot.toString(), size = 12f)
                    .apply { setPadding(0, dp(4), 0, 0) }
            )
        }

        /**
         * Ketuk tahap di strip progres: simpan lokal, lalu
         * sinkron ke tugas room "🎬 Episode · <tahap>"
         * (buat kalau belum ada) supaya semua anggota lihat.
         */
        private fun cycleEpisodeStage(
            room: SavedRoom, stage: String, current: Int
        ) {
            if (room.myRole == "observer") {
                toast(
                    s(
                        "Pengamat tidak bisa mengubah progres.",
                        "Observers cannot change progress."
                    )
                )
                return
            }
            val next = (current + 1) % 3
            val dramaPrefs = getSharedPreferences(
                "timdrama", MODE_PRIVATE
            )
            val obj = try {
                JSONObject(
                    dramaPrefs.safeString("episode_stages", "{}")
                        ?: "{}"
                )
            } catch (_: Exception) {
                JSONObject()
            }
            obj.put(stage, next)
            dramaPrefs.edit()
                .putString("episode_stages", obj.toString())
                .putLong(
                    "episode_updated_at", System.currentTimeMillis()
                )
                .apply()
            renderProgress(room)
            val title = episodeTaskTitle(stage)
            var existingId = -1L
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                if (task.optString("title") == title) {
                    existingId = task.optLong("id", -1L)
                    break
                }
            }
            val status = stageToTaskStatus(next)
            if (existingId >= 0) {
                rpcRoom(
                    room,
                    listOf(
                        variant(
                            room, "roomchat_task_update",
                            "p_task_id" to existingId,
                            "p_status" to status,
                            "p_assignee_name" to null
                        )
                    )
                ) { code, _, raw ->
                    if (code in 200..299) {
                        refreshDetail(
                            room, silent = true, initial = false
                        )
                    } else {
                        announce(
                            rpcErrorMessage(code, raw), error = true
                        )
                    }
                }
            } else {
                rpcRoom(
                    room,
                    listOf(
                        variant(
                            room, "roomchat_task_create",
                            "p_title" to title,
                            "p_detail" to s(
                                "Tahap episode Tim Drama",
                                "Tim Drama episode stage"
                            ),
                            "p_assignee_name" to null
                        )
                    )
                ) { code, json, raw ->
                    if (code in 200..299) {
                        // Tugas baru mulai "open"; samakan status
                        // kalau tahapnya Proses/Selesai.
                        val newId = json?.optLong("id", -1L) ?: -1L
                        if (newId >= 0 && status != "open") {
                            rpcRoom(
                                room,
                                listOf(
                                    variant(
                                        room,
                                        "roomchat_task_update",
                                        "p_task_id" to newId,
                                        "p_status" to status,
                                        "p_assignee_name" to null
                                    )
                                )
                            ) { _, _, _ ->
                                refreshDetail(
                                    room, silent = true,
                                    initial = false
                                )
                            }
                        } else {
                            refreshDetail(
                                room, silent = true, initial = false
                            )
                        }
                    } else {
                        announce(
                            rpcErrorMessage(code, raw), error = true
                        )
                    }
                }
            }
        }

        /** Typing/working line for mentioned AI members. */
        private fun updateTypingLine() {
            val room = currentRoom()
            // Balasan sesudah baseline membersihkan pending,
            // termasuk pending dari sebelum restart app.
            var changed = false
            val doneKeys = pendingWork.entries.filter { (key, work) ->
                val slug = key.substringBefore("|")
                val name = key.substringAfter("|")
                slug == room?.slug && messages.any {
                    optStringAny(it, "from", "name", "sender")
                        .equals(name, true) &&
                        it.optLong("id", 0L) > work.baselineId
                }
            }.map { it.key }
            for (key in doneKeys) {
                pendingWork.remove(key)
                lateAnnounced.remove(key)
                changed = true
                val name = key.substringAfter("|")
                val role = dramaRoles.firstOrNull { it.short == name }
                val account = role?.let { assignedAccount(it.key) }
                if (room != null && account != null &&
                    roleActivatedPersisted(room, name, account.id)
                ) {
                    markRoleActivated(room, name, account.id)
                }
            }
            if (changed) savePendingWork()
            val now = System.currentTimeMillis()
            val mine = if (room == null) {
                emptyMap()
            } else {
                pendingWork.filterKeys {
                    it.startsWith(room.slug + "|")
                }
            }
            for ((key, work) in mine) {
                if (now - work.sinceMs >= ROLE_LATE_AFTER_MS &&
                    key !in lateAnnounced
                ) {
                    lateAnnounced.add(key)
                    val name = key.substringAfter("|")
                    announce(
                        s(
                            "⚠ @$name belum membalas sejak ${clockLabel(work.sinceMs)} (10 menit). Statusnya kelihatan di strip progres di atas chat.",
                            "⚠ @$name has not replied since ${clockLabel(work.sinceMs)} (10 minutes). Its status is in the progress strip above the chat."
                        ),
                        error = true
                    )
                }
            }
            val view = typingView
            if (view != null) {
                if (mine.isEmpty()) {
                    view.visibility = View.GONE
                } else {
                    view.visibility = View.VISIBLE
                    val names = mine.keys.joinToString(", ") {
                        "@" + it.substringAfter("|")
                    }
                    view.text = s(
                        "⏳ $names sedang bekerja…",
                        "⏳ $names working…"
                    )
                }
            }
            if (room != null) renderProgress(room)
        }

        /** After the Director sends: track mentioned AI members. */
        private fun trackAiMentions(room: SavedRoom, text: String) {
            val lower = text.lowercase()
            val targets = mutableListOf<String>()
            if (Regex("(?<![\\p{L}\\p{N}_.-])@(all|everyone)(?![\\p{L}\\p{N}_.-])")
                    .containsMatchIn(lower)
            ) {
                for (role in dramaRoles) {
                    if (memberByName(role.short) != null) {
                        targets.add(role.short)
                    }
                }
            }
            for (role in dramaRoles) {
                if (Regex(
                        "(?<![\\p{L}\\p{N}_.-])@" +
                            role.short.lowercase() +
                            "(?![\\p{L}\\p{N}_.-])"
                    ).containsMatchIn(lower) &&
                    role.short !in targets
                ) {
                    targets.add(role.short)
                }
            }
            if (targets.isEmpty()) return
            val now = System.currentTimeMillis()
            val inactive = mutableListOf<String>()
            for (name in targets) {
                pendingWork[pendingWorkKey(room.slug, name)] =
                    PendingWork(now, lastMessageId)
                val member = memberByName(name)
                val kind = member?.let {
                    memberPresence(
                        it.optBoolean("online", false),
                        it.optString("note"),
                        lastSeenAt = it.optString("last_seen_at")
                    )
                }
                if (member == null ||
                    (kind != MemberPresence.READY &&
                        kind != MemberPresence.POLLING)
                ) {
                    inactive.add(name)
                }
            }
            savePendingWork()
            if (inactive.isNotEmpty()) {
                toast(
                    s(
                        "⚠ " + inactive.joinToString(", ") { "@$it" } +
                            " belum aktif/siap balas. Aktifkan di 👥 Anggota & kelola → AI balas di grup.",
                        "⚠ " + inactive.joinToString(", ") { "@$it" } +
                            " not active/ready yet. Activate under 👥 Members & manage → AI replies in the group."
                    )
                )
            }
            updateTypingLine()
        }

        /** Small round icon button for the chat header/composer. */
        private fun iconButton(
            glyph: String,
            desc: String,
            primary: Boolean = false,
            onClick: () -> Unit
        ): Button = Button(this@MainActivity).apply {
            text = glyph
            contentDescription = desc
            isAllCaps = false
            textSize = if (primary) 18f else 19f
            setTextColor(if (primary) Color.WHITE else accent)
            background = roundedBg(
                if (primary) Color.parseColor("#7C3AED")
                else fillControl,
                24
            )
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                dp(48), dp(48)
            ).apply { marginStart = dp(4) }
            setOnClickListener { onClick() }
        }

        private fun chatMenu(room: SavedRoom) {
            val items = arrayOf(
                s("👥 Anggota & kelola room", "👥 Members & manage room"),
                s("↻ Muat ulang pesan", "↻ Reload messages"),
                s("🔗 Salin link undanganku", "🔗 Copy my invite link"),
                s("← Daftar room", "← Room list")
            )
            AlertDialog.Builder(this@MainActivity)
                .setTitle(room.displayTitle())
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> {
                            captureDrafts()
                            detailPanel = "manage"
                            render()
                        }
                        1 -> refreshDetail(
                            room, silent = false, initial = false
                        )
                        2 -> {
                            if (room.myToken.isBlank()) {
                                announce(
                                    s(
                                        "✗ Token kamu tidak tersimpan di HP ini, jadi link tidak bisa dibuat.",
                                        "✗ Your token is not saved on this phone, so no link can be made."
                                    ),
                                    error = true
                                )
                            } else {
                                copyToClipboard(
                                    buildInviteLink(
                                        room.slug, room.myName,
                                        room.myToken,
                                        effectiveUrl(room),
                                        effectiveAnon(room),
                                        room.title
                                    ),
                                    s(
                                        "✓ Link undanganmu tersalin. Jangan bagikan ke orang lain — link ini adalah izinmu.",
                                        "✓ Your invite link copied. Do not share it — this link is your permission."
                                    )
                                )
                            }
                        }
                        else -> backToList()
                    }
                }
                .show()
        }

        private fun composerPlusMenu(room: SavedRoom) {
            val labels = mutableListOf<String>()
            for (scenario in ROOM_SCENARIOS) {
                labels.add(s(scenario.labelId, scenario.labelEn))
            }
            labels.add(
                s("📎 Lampirkan file", "📎 Attach files")
            )
            labels.add(
                s(
                    "📋 Tempel lampiran dari clipboard",
                    "📋 Paste attachment from clipboard"
                )
            )
            AlertDialog.Builder(this@MainActivity)
                .setTitle(
                    s(
                        "Template & lampiran",
                        "Templates & attachments"
                    )
                )
                .setItems(labels.toTypedArray()) { _, which ->
                    when {
                        which < ROOM_SCENARIOS.size -> {
                            val scenario = ROOM_SCENARIOS[which]
                            captureDrafts()
                            val text = scenarioText(
                                scenario,
                                uiLang == UiLanguage.INDONESIAN
                            )
                            room.draft = if (room.draft.isBlank()) {
                                text
                            } else {
                                room.draft.trimEnd() + "\n" + text
                            }
                            persistAll()
                            render()
                            messageField?.requestFocus()
                        }
                        which == ROOM_SCENARIOS.size -> {
                            if (canAttachMedia(room)) {
                                try {
                                    roomMediaLauncher.launch(
                                        arrayOf("*/*")
                                    )
                                } catch (_: Exception) {
                                    announce(
                                        s(
                                            "✗ Pemilih file tidak bisa dibuka di HP ini.",
                                            "✗ The file picker cannot be opened on this phone."
                                        ),
                                        error = true
                                    )
                                }
                            }
                        }
                        else -> {
                            if (canAttachMedia(room)) {
                                pasteAttachmentFromClipboard()
                            }
                        }
                    }
                }
                .show()
        }

        /**
         * Group-chat screen: fixed header, scrolling bubbles,
         * sticky composer. Members/tasks/export live in the
         * manage panel (👥 / ⋮), not as form blocks here.
         */
        private fun renderRecoveryCard(room: SavedRoom) {
            if (!tokenMismatch) return
            val box = cardBox()
            box.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(12); marginEnd = dp(12)
                topMargin = dp(8)
            }
            box.addView(wrapLabel(
                s("🔐 Pulihkan akses room", "🔐 Recover room access"),
                bold = true, color = ink
            ))
            box.addView(wrapLabel(s(
                "Pakai link undangan terbaru untuk nama kamu sendiri (Director/Boz, bukan link peran @Manager dll), atau pulihkan backup Tim Drama yang memuat token terbaru. Room dan akun di HP ini tidak dihapus.",
                "Use the newest invite link for your own name (Director/Boz, not a @Manager role link), or restore the Tim Drama backup holding the newest token. Rooms and accounts on this phone are not deleted."
            )))
            box.addView(fullButton(
                s("Tempel link undangan & gabung lagi",
                    "Paste invite link & rejoin"),
                primary = true
            ) {
                val input = EditText(this@MainActivity).apply {
                    hint = "musedeck://room?…"
                    setSingleLine(false)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(s("Link undangan terbaru",
                        "Newest invite link"))
                    .setView(input)
                    .setNegativeButton(s("Batal", "Cancel"), null)
                    .setPositiveButton(
                        s("Gabung lagi", "Rejoin")
                    ) { _, _ ->
                        joinLink = input.text.toString().trim()
                        joinName = room.myName
                        joinRoom()
                    }
                    .show()
            })
            box.addView(fullButton(
                s("Pulihkan backup Tim Drama",
                    "Restore Tim Drama backup")
            ) { backupDialog() })
            box.addView(fullButton(
                s("Salin diagnostik (tanpa token)",
                    "Copy diagnostics (no tokens)")
            ) {
                copyToClipboard(
                    listOf(
                        "Tim Drama Muse room diagnostics",
                        "room: ${room.slug}",
                        "title: ${room.title}",
                        "name: ${room.myName}",
                        "role: ${room.myRole}",
                        "mode: ${room.mode}",
                        "error: invalid room, name, or token",
                        "(no tokens or keys included)"
                    ).joinToString("\n"),
                    s("✓ Diagnostik tersalin (tanpa token).",
                        "✓ Diagnostics copied (no tokens).")
                )
            })
            content.addView(box)
        }

        private fun chatNearBottomNow(scroll: ScrollView): Boolean {
            val child = scroll.getChildAt(0) ?: return true
            if (scroll.height <= 0 || child.height <= 0) return true
            return chatNearBottom(
                scroll.scrollY, scroll.height, child.height, dp(160)
            )
        }

        private fun updateJumpToBottomButton(scroll: ScrollView) {
            val button = jumpToBottomButton ?: return
            val child = scroll.getChildAt(0)
            val show = child != null && scroll.height > 0 &&
                chatShowJumpToBottom(
                    scroll.scrollY, scroll.height, child.height,
                    dp(160)
                )
            button.visibility =
                if (show) View.VISIBLE else View.GONE
        }

        /**
         * Terapkan posisi scroll SESUDAH layout daftar pesan
         * selesai. Bug lama: fullScroll diposting sebelum 200
         * bubble terukur, jadi mendarat di tengah riwayat.
         * Global-layout listener menunggu ukuran final, lalu
         * satu frame lagi untuk resize susulan (media/progres).
         */
        private fun applyChatScrollAfterLayout(
            scroll: ScrollView,
            stickToBottom: Boolean,
            restoreScrollY: Int
        ) {
            val apply = {
                chatRebuilding = false
                if (chatScroll === scroll) {
                    val child = scroll.getChildAt(0)
                    if (child != null && scroll.height > 0) {
                        scroll.scrollTo(
                            0,
                            chatRestoredScrollY(
                                restoreScrollY, scroll.height,
                                child.height, stickToBottom
                            )
                        )
                    }
                    updateJumpToBottomButton(scroll)
                }
            }
            val child = scroll.getChildAt(0)
            if (scroll.height > 0 && child != null &&
                child.height > 0 && !scroll.isLayoutRequested &&
                !child.isLayoutRequested
            ) {
                scroll.post { apply() }
            } else {
                val observer = scroll.viewTreeObserver
                observer.addOnGlobalLayoutListener(
                    object : ViewTreeObserver.OnGlobalLayoutListener {
                        override fun onGlobalLayout() {
                            if (observer.isAlive) {
                                observer
                                    .removeOnGlobalLayoutListener(this)
                            }
                            apply()
                            scroll.postOnAnimation {
                                if (stickToBottom &&
                                    chatStickToBottom
                                ) {
                                    apply()
                                }
                            }
                        }
                    }
                )
            }
        }

        private fun renderChat(room: SavedRoom) {
            // --- header bar ---
            val header = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(card, 0)
                setPadding(dp(6), dp(8), dp(10), dp(8))
            }
            header.addView(
                iconButton(
                    "←", s("Daftar room", "Room list")
                ) { backToList() }
            )
            header.addView(
                TextView(this@MainActivity).apply {
                    text = room.displayTitle().trim()
                        .firstOrNull()?.uppercase() ?: "👥"
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = roundedBg(
                        Color.parseColor("#7C3AED"), 24
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        dp(44), dp(44)
                    ).apply { marginStart = dp(2) }
                }
            )
            headerBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(10) }
                isClickable = true
                contentDescription = s(
                    "Anggota & kelola room",
                    "Members & manage room"
                )
                setOnClickListener {
                    captureDrafts()
                    detailPanel = "manage"
                    render()
                }
            }
            header.addView(headerBox)
            renderHeader(room)
            header.addView(
                iconButton(
                    "↻", s("Muat ulang pesan", "Reload messages")
                ) {
                    refreshDetail(
                        room, silent = false, initial = false
                    )
                }
            )
            header.addView(
                iconButton(
                    "👥",
                    s("Anggota & kelola room", "Members & manage room")
                ) {
                    captureDrafts()
                    detailPanel = "manage"
                    render()
                }
            )
            header.addView(
                iconButton(
                    "⋮", s("Menu room", "Room menu")
                ) { chatMenu(room) }
            )
            content.addView(header)
            progressBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(card, 0)
                setPadding(dp(12), dp(4), dp(12), dp(8))
            }
            content.addView(progressBox)
            renderProgress(room)
            // Subtle status line (errors / sending), not a banner
            // block: success already toasts via announce().
            val statusWrap = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
            }
            statusWrap.addView(statusBanner())
            content.addView(statusWrap)
            renderRecoveryCard(room)

            if (room.myName.isBlank()) {
                val box = cardBox()
                box.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(12); marginEnd = dp(12)
                    topMargin = dp(8)
                }
                box.addView(
                    wrapLabel(
                        s(
                            "Nama kamu di room ini belum terisi (link undangan lama tidak memuat nama). Isi nama yang sama persis seperti yang dibuat pemilik room untukmu, lalu Simpan nama.",
                            "Your name in this room is not filled in yet (the old invite link had no name). Enter exactly the name the room owner created for you, then Save name."
                        ),
                        color = ink
                    )
                )
                myNameField = field(
                    s("Nama kamu di room ini", "Your name in this room"),
                    myNameDraft,
                    android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                )
                box.addView(myNameField)
                box.addView(
                    fullButton(
                        s("Simpan nama", "Save name"), primary = true
                    ) {
                        val name = normalizeMemberName(
                            myNameField?.text?.toString().orEmpty()
                        )
                        if (name.isEmpty()) {
                            setStatus(
                                s(
                                    "✗ Nama belum bisa dipakai. Pakai huruf/angka, contoh: Budi.",
                                    "✗ That name cannot be used yet. Use letters/numbers, e.g. Budi."
                                ),
                                error = true
                            )
                        } else {
                            room.myName = name
                            persistAll()
                            setStatus(
                                s(
                                    "✓ Nama disimpan sebagai \"$name\". Memuat room…",
                                    "✓ Name saved as \"$name\". Loading the room…"
                                )
                            )
                            render()
                            refreshDetail(
                                room, silent = false, initial = true
                            )
                        }
                    }
                )
                content.addView(box)
            }

            // --- message bubbles (own scroll area) ---
            messagesBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val scroll = ScrollView(this@MainActivity).apply {
                isFillViewport = true
                addView(
                    messagesBox,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            chatScroll = scroll
            // Pembaca yang menggulir ke atas melepas tempelan
            // bawah; rebuild daftar tidak boleh mengubahnya.
            scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                if (!chatRebuilding) {
                    chatStickToBottom = chatNearBottomNow(scroll)
                    savedChatScrollY = scrollY
                }
                updateJumpToBottomButton(scroll)
            }
            // Tinggi isi berubah sesudah layout (media termuat,
            // progres mengembang): yang menempel di bawah tetap
            // di bawah, yang membaca di atas tidak digeser.
            scroll.addOnLayoutChangeListener {
                    _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop &&
                    chatStickToBottom && !chatRebuilding
                ) {
                    applyChatScrollAfterLayout(scroll, true, 0)
                } else {
                    updateJumpToBottomButton(scroll)
                }
            }
            messagesBox?.addOnLayoutChangeListener {
                    _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop &&
                    chatStickToBottom && !chatRebuilding
                ) {
                    applyChatScrollAfterLayout(scroll, true, 0)
                } else {
                    updateJumpToBottomButton(scroll)
                }
            }
            val jumpButton = Button(this@MainActivity).apply {
                text = s("↓ Pesan terbaru", "↓ Latest messages")
                contentDescription = s(
                    "Lompat ke pesan terbaru",
                    "Jump to latest messages"
                )
                isAllCaps = false
                textSize = 14f
                setTextColor(Color.WHITE)
                background = roundedBg(
                    Color.parseColor("#7C3AED"), 20
                )
                setPadding(dp(14), dp(6), dp(14), dp(6))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    marginEnd = dp(14)
                    bottomMargin = dp(14)
                }
                setOnClickListener {
                    chatStickToBottom = true
                    chatPendingInitialScroll = false
                    visibility = View.GONE
                    applyChatScrollAfterLayout(scroll, true, 0)
                }
            }
            jumpToBottomButton = jumpButton
            val chatFrame = FrameLayout(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
                addView(
                    scroll,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                addView(jumpButton)
            }
            content.addView(chatFrame)
            messagesSig = ""
            renderMessages(room)

            // --- composer block (sticky bottom) ---
            val composerBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(card, 0)
                setPadding(dp(10), dp(6), dp(10), dp(10))
            }
            if (replyToId > 0L) {
                val chip = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(fillControl, 12)
                    setPadding(dp(10), dp(4), dp(4), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                chip.addView(
                    wrapLabel(
                        "↩ $replyToFrom: $replyToExcerpt",
                        size = 13f, color = ink
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        )
                    }
                )
                chip.addView(
                    iconButton(
                        "✕",
                        s("Batalkan balasan", "Cancel reply")
                    ) {
                        replyToId = 0L
                        replyToFrom = ""
                        replyToExcerpt = ""
                        render()
                    }
                )
                composerBox.addView(chip)
            }
            if (pendingMediaList.isNotEmpty()) {
                val bar = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(fillControl, 12)
                    setPadding(dp(10), dp(4), dp(4), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                bar.addView(
                    wrapLabel(
                        "📎 " + pendingMediaList.joinToString(", ") {
                            it.name
                        } + if (mediaProgress.isNotEmpty()) {
                            "\n$mediaProgress"
                        } else {
                            ""
                        },
                        size = 13f, color = ink
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        )
                    }
                )
                mediaProgressView = null
                bar.addView(
                    smallButton(
                        s("Kirim lampiran", "Send attachments")
                    ) { sendMedia(room) }.apply {
                        minHeight = dp(44)
                    }
                )
                bar.addView(
                    iconButton(
                        "✕",
                        s("Hapus lampiran", "Remove attachments")
                    ) {
                        pendingMediaList.clear()
                        mediaProgress = ""
                        render()
                    }
                )
                composerBox.addView(bar)
            }
            typingView = wrapLabel(
                "", size = 13f, color = accentCyan
            ).apply { visibility = View.GONE }
            composerBox.addView(typingView)
            updateTypingLine()
            // Compact mention chips.
            val mentionRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (mention in listOf(
                "@Manager", "@Naskah", "@Produksi",
                "@Audio", "@Branding", "@Channel", "@all"
            )) {
                mentionRow.addView(
                    Button(this@MainActivity).apply {
                        text = mention
                        isAllCaps = false
                        textSize = 13f
                        setTextColor(accentCyan)
                        background = roundedBg(fillControl, 16)
                        minHeight = dp(36)
                        minWidth = 0
                        minimumWidth = 0
                        setPadding(dp(12), 0, dp(12), 0)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            dp(36)
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            val field = messageField
                            if (field != null) {
                                val cur = field.text.toString()
                                val sep = if (cur.isBlank() ||
                                    cur.endsWith(" ") ||
                                    cur.endsWith("\n")
                                ) "" else " "
                                val filled = cur + sep + mention + " "
                                field.setText(filled)
                                field.setSelection(field.text.length)
                                field.requestFocus()
                            }
                        }
                    }
                )
            }
            composerBox.addView(
                HorizontalScrollView(this@MainActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(mentionRow)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
            )
            val hint = when {
                room.closed -> s(
                    "🔒 Room ditutup — pesan baru ditolak sampai pemilik membuka lagi.",
                    "🔒 Room closed — new messages are rejected until the owner reopens it."
                )
                room.myRole == "observer" -> s(
                    "👁 Kamu pengamat: bisa membaca, tidak bisa kirim.",
                    "👁 You are an observer: read only."
                )
                else -> ""
            }
            if (hint.isNotEmpty()) {
                composerBox.addView(
                    wrapLabel(hint, size = 13f)
                )
            }
            val composerRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
            }
            composerRow.addView(
                iconButton(
                    "＋",
                    s(
                        "Template & lampiran",
                        "Templates & attachments"
                    )
                ) { composerPlusMenu(room) }.apply {
                    (layoutParams as LinearLayout.LayoutParams)
                        .setMarginStart(0)
                }
            )
            messageField = EditText(this@MainActivity).apply {
                setHint(s("Pesan…", "Message…"))
                setText(room.draft)
                if (room.draft.isNotEmpty()) {
                    setSelection(room.draft.length)
                }
                inputType =
                    android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType
                            .TYPE_TEXT_FLAG_MULTI_LINE or
                        android.text.InputType
                            .TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 1
                maxLines = 4
                textSize = 16f
                setTextColor(ink)
                setHintTextColor(inkSecondary)
                background = roundedBg(fillControl, 24)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(6) }
            }
            messageField?.let { installRoomPaste(it) }
            composerRow.addView(messageField)
            composerRow.addView(
                iconButton(
                    "➤", s("Kirim", "Send"), primary = true
                ) { sendMessage(room) }
            )
            composerBox.addView(composerRow)
            content.addView(composerBox)
        }

        /**
         * Manage panel: members, invite tools, export/import,
         * tasks, relay mode, room management. Reached from the
         * chat header (👥 / ⋮ / title tap), never blocking chat.
         */
        private fun renderManage(room: SavedRoom) {
            content.addView(
                fullButton(s("← Kembali ke chat", "← Back to chat")) {
                    captureDrafts()
                    detailPanel = "chat"
                    render()
                }
            )
            content.addView(pageTitle(room.displayTitle()))
            headerBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content.addView(headerBox)
            renderHeader(room)
            content.addView(statusBanner())
            content.addView(
                fullButton(s("↻ Muat ulang room", "↻ Reload room")) {
                    refreshDetail(room, silent = false, initial = false)
                }
            )
            if (pendingMediaList.isNotEmpty()) {
                val box = cardBox()
                box.addView(
                    wrapLabel(
                        s(
                            "${pendingMediaList.size} lampiran siap dikirim:",
                            "${pendingMediaList.size} attachment(s) ready to send:"
                        ),
                        bold = true, color = ink
                    )
                )
                for (pending in pendingMediaList.toList()) {
                    box.addView(
                        wrapLabel(
                            "${pending.name} · " +
                                formatMediaBytes(
                                    pending.bytes.size.toLong()
                                ),
                            bold = true, color = ink
                        )
                    )
                    val pendingPlan = mediaRenderPlan(
                        pending.kind, pending.mime, pending.name
                    )
                    when (pendingPlan) {
                        MediaRenderPlan.IMAGE -> {
                            val bitmap = decodeSampledBitmap(
                                null, pending.bytes, 512
                            )
                            if (bitmap != null) {
                                box.addView(
                                    ImageView(this@MainActivity).apply {
                                        setImageBitmap(bitmap)
                                        adjustViewBounds = true
                                        maxHeight = dp(240)
                                        contentDescription = s(
                                            "${pending.name}. Ketuk untuk lihat besar.",
                                            "${pending.name}. Tap to view large."
                                        )
                                        isClickable = true
                                        isFocusable = true
                                        setOnClickListener {
                                            showPendingViewer(pending)
                                        }
                                        layoutParams =
                                            LinearLayout.LayoutParams(
                                                ViewGroup.LayoutParams
                                                    .MATCH_PARENT,
                                                ViewGroup.LayoutParams
                                                    .WRAP_CONTENT
                                            ).apply {
                                                topMargin = dp(6)
                                            }
                                    }
                                )
                            } else {
                                box.addView(
                                    wrapLabel(
                                        s(
                                            "🖼 ${pending.name} — pratinjau gambar tidak bisa ditampilkan di HP ini.",
                                            "🖼 ${pending.name} — the image preview cannot be shown on this phone."
                                        ),
                                        color = ink
                                    )
                                )
                            }
                        }
                        MediaRenderPlan.VIDEO -> {
                            val errorLabel = wrapLabel(
                                s(
                                    "🎬 ${pending.name} tidak bisa diputar di HP ini.",
                                    "🎬 ${pending.name} cannot be played on this phone."
                                ),
                                color = danger
                            ).apply { visibility = View.GONE }
                            val video = VideoView(this@MainActivity).apply {
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams
                                            .MATCH_PARENT,
                                        dp(200)
                                    ).apply { topMargin = dp(6) }
                                setVideoURI(pending.uri)
                                val controller =
                                    MediaController(this@MainActivity)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setOnErrorListener { _, _, _ ->
                                    visibility = View.GONE
                                    errorLabel.visibility =
                                        View.VISIBLE
                                    true
                                }
                                seekTo(1)
                            }
                            box.addView(video)
                            box.addView(errorLabel)
                        }
                        MediaRenderPlan.AUDIO -> {
                            box.addView(
                                wrapLabel(
                                    "🎙 ${pending.name}",
                                    color = ink
                                )
                            )
                            box.addView(
                                audioPlayerButton(
                                    pending.name, null, pending.uri
                                )
                            )
                        }
                        MediaRenderPlan.TEXT -> {
                            val text = String(
                                pending.bytes.copyOf(
                                    minOf(pending.bytes.size, 2000)
                                ),
                                Charsets.UTF_8
                            )
                            box.addView(
                                wrapLabel(
                                    text.ifBlank {
                                        "📄 ${pending.name}"
                                    },
                                    color = ink
                                ).apply {
                                    setTextIsSelectable(true)
                                    isClickable = true
                                    setOnClickListener {
                                        showPendingViewer(pending)
                                    }
                                }
                            )
                            if (pending.bytes.size > 2000) {
                                box.addView(
                                    wrapLabel(
                                        s(
                                            "… (pratinjau dipotong; ketuk teks atau Lihat untuk isi lebih lengkap)",
                                            "… (preview cut off; tap the text or View for more)"
                                        )
                                    )
                                )
                            }
                        }
                        MediaRenderPlan.FILE -> {
                            box.addView(
                                wrapLabel(
                                    s(
                                        "📎 File siap dikirim: ${pending.name}",
                                        "📎 File ready to send: ${pending.name}"
                                    )
                                )
                            )
                        }
                    }
                    box.addView(
                        fullButton(
                            s(
                                "Lihat ${pending.name}",
                                "View ${pending.name}"
                            )
                        ) { showPendingViewer(pending) }
                    )
                    box.addView(
                        fullButton(
                            s(
                                "Hapus lampiran ${pending.name}",
                                "Remove attachment ${pending.name}"
                            )
                        ) {
                            pendingMediaList.remove(pending)
                            if (pendingMediaList.isEmpty()) {
                                mediaProgress = ""
                            }
                            render()
                        }
                    )
                }
                box.addView(
                    wrapLabel(
                        s(
                            "Caption (boleh kosong): tulis di kotak pesan di atas; caption menempel di lampiran pertama. Tiap lampiran terkirim sebagai pesan sendiri.",
                            "Caption (optional): write it in the message box above; it rides on the first attachment. Each attachment is sent as its own message."
                        )
                    )
                )
                mediaProgressView = wrapLabel(mediaProgress, color = ink)
                box.addView(mediaProgressView)
                box.addView(
                    fullButton(
                        s(
                            "Kirim ${pendingMediaList.size} lampiran ke room",
                            "Send ${pendingMediaList.size} attachment(s) to room"
                        ),
                        primary = true
                    ) { sendMedia(room) }
                )
                if (pendingMediaList.size > 1) {
                    box.addView(
                        fullButton(
                            s(
                                "Hapus semua lampiran (${pendingMediaList.size})",
                                "Remove all attachments (${pendingMediaList.size})"
                            )
                        ) {
                            pendingMediaList.clear()
                            mediaProgress = ""
                            render()
                        }
                    )
                }
                content.addView(box)
            }
            content.addView(
                wrapLabel(
                    when {
                        room.closed -> s(
                            "Room sedang ditutup: pesan baru ditolak sampai pemilik membuka lagi.",
                            "The room is closed: new messages are rejected until the owner reopens it."
                        )
                        room.myRole == "observer" -> s(
                            "Kamu pengamat di room ini: bisa membaca, tidak bisa kirim.",
                            "You are an observer in this room: you can read, but not send."
                        )
                        room.mode == "chain" -> s(
                            "Mode estafet: hanya yang sedang giliran yang bisa kirim. Giliran tampil di atas.",
                            "Relay mode: only the member whose turn it is can send. The turn is shown above."
                        )
                        room.mode == "single" -> s(
                            "Mode satu pengirim: hanya anggota pilihan yang bisa kirim.",
                            "Single-sender mode: only the chosen member can send."
                        )
                        else -> s(
                            "Semua anggota bebas kirim kapan saja.",
                            "Every member can send at any time."
                        )
                    }
                )
            )

            renderAiActivation(room)

            // --- members ---
            content.addView(sectionTitle(s("Anggota", "Members")))
            content.addView(
                wrapLabel(
                    s(
                        "● siap balas · ◔ cek berkala · ○ offline. " +
                            "Setup agen sekarang keduanya aktif " +
                            "sekaligus (standby balas hitungan " +
                            "detik + cek cadangan tiap 1 menit) — " +
                            "tidak perlu pilih Cepat/Hemat. " +
                            "Salin teks setup anggota " +
                            "di Pilihan lanjutan, tempel sekali ke " +
                            "akun itu.",
                        "● ready · ◔ checks periodically · ○ offline. " +
                            "Agent setup is now both active at " +
                            "once (standby replies in seconds + a " +
                            "backup check every minute) — " +
                            "no need to pick Fast/Saver. Copy a " +
                            "member's setup text under Advanced " +
                            "options and paste it into that " +
                            "account once."
                    )
                )
            )
            membersBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content.addView(membersBox)
            renderMembers(room)
            content.addView(
                fullButton(
                    (if (advancedOpen) "▾ " else "▸ ") + s(
                        "Pilihan lanjutan — member eksternal via link",
                        "Advanced options — external members by link"
                    )
                ) {
                    captureDrafts()
                    advancedOpen = !advancedOpen
                    render()
                }
            )
            if (advancedOpen && lastInviteLink.isNotEmpty()) {
                val box = cardBox()
                box.addView(
                    wrapLabel(
                        s(
                            "Undangan untuk $lastInviteName siap (rahasia, hanya untuk dia).",
                            "Invite for $lastInviteName is ready (secret, only for them)."
                        ),
                        color = ink, bold = true
                    )
                )
                // The link carries the member token, so it is
                // never drawn on screen: copy it, or save/share
                // it as a .txt/.env file below.
                box.addView(
                    wrapLabel(
                        s(
                            "Link-nya sengaja tidak ditampilkan (ada token di dalamnya). Salin, atau simpan/bagikan sebagai file.",
                            "The link itself is not shown (it contains a token). Copy it, or save/share it as a file."
                        )
                    )
                )
                box.addView(
                    fullButton(
                        s("Salin link undangan", "Copy invite link"),
                        primary = true
                    ) {
                        copyToClipboard(
                            lastInviteLink,
                            s(
                                "✓ Link undangan $lastInviteName tersalin. Tempel ke chat dia/bot-nya.",
                                "✓ Invite link for $lastInviteName copied. Paste it into their/the bot's chat."
                            )
                        )
                    }
                )
                addInviteFileButtons(box, room, lastInviteName)
                content.addView(box)
            }
            if (!advancedOpen) {
                // Main flow only; link tools stay collapsed.
            } else if (room.myRole == "owner" || room.myRole.isBlank()) {
                content.addView(
                    wrapLabel(
                        s("Tambah anggota / bot", "Add a member / bot"),
                        bold = true, color = ink
                    )
                )
                content.addView(
                    wrapLabel(
                        s(
                            "Nama bebas. Sesudah ditambah, link undangannya tersalin dan bisa disimpan/dibagikan sebagai file .txt/.env — kirim ke orang/bot-nya. Token tidak ditampilkan di layar; link tersimpan di HP ini supaya bisa disalin lagi.",
                            "Any name. After adding, their invite link is copied and can be saved/shared as a .txt/.env file — send it to the person/bot. The token is never shown on screen; the link is kept on this phone so you can copy it again."
                        )
                    )
                )
                addMemberField = field(
                    s("Nama anggota baru", "New member name"),
                    addMemberName,
                    android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                )
                content.addView(addMemberField)
                for (role in listOf("agent", "observer")) {
                    val mark = if (role == addMemberRole) "✓ " else ""
                    val text = if (role == "agent") {
                        s(
                            "Anggota biasa — bisa baca dan kirim",
                            "Regular member — can read and send"
                        )
                    } else {
                        s(
                            "Pengamat — hanya bisa membaca",
                            "Observer — can only read"
                        )
                    }
                    content.addView(
                        fullButton(
                            mark + text,
                            primary = role == addMemberRole
                        ) {
                            captureDrafts()
                            addMemberRole = role
                            render()
                        }
                    )
                }
                content.addView(
                    fullButton(
                        s("Tambah anggota + buat link", "Add member + make link"),
                        primary = true
                    ) { addMember(room) }
                )
            } else {
                content.addView(
                    wrapLabel(
                        s(
                            "Hanya pemilik room yang bisa menambah/menghapus anggota. Kamu bisa menyalin linkmu sendiri di bagian bawah.",
                            "Only the room owner can add/remove members. You can copy your own link at the bottom."
                        )
                    )
                )
            }

            // --- chat export / import ---
            content.addView(
                sectionTitle(
                    s(
                        "Ekspor / impor chat ROOM ini",
                        "Export / import THIS ROOM's chat"
                    )
                )
            )
            content.addView(
                wrapLabel(
                    s(
                        "Ekspor menyimpan semua pesan ROOM \"${room.displayTitle()}\" ini ke file (tanpa token/kunci, aman dibagikan sebagai transkrip; lampiran hanya disebut namanya, isinya tidak ikut). .json = lengkap untuk diimpor lagi (HP/desktop), .md = transkrip yang enak dibaca dan juga bisa diimpor. Impor mengirim ulang pesan dari file ekspor KE ROOM INI sebagai kamu (${room.myName}).",
                        "Export saves every message in THIS ROOM \"${room.displayTitle()}\" to a file (no tokens/keys, safe to share as a transcript; attachments are named only, their contents are not included). .json = complete, for importing again (phone/desktop); .md = a readable transcript that also imports. Import re-posts messages from an export file INTO THIS ROOM as you (${room.myName})."
                    )
                )
            )
            content.addView(
                fullButton(
                    s(
                        "⬇ Ekspor chat ROOM ini (.json) — simpan file",
                        "⬇ Export THIS ROOM's chat (.json) — save file"
                    )
                ) { exportChat(room, share = false, markdown = false) }
            )
            content.addView(
                fullButton(
                    s(
                        "⬇ Ekspor chat ROOM ini (.json) — bagikan file",
                        "⬇ Export THIS ROOM's chat (.json) — share file"
                    )
                ) { exportChat(room, share = true, markdown = false) }
            )
            content.addView(
                fullButton(
                    s(
                        "⬇ Ekspor chat ROOM ini (.md) — simpan file",
                        "⬇ Export THIS ROOM's chat (.md) — save file"
                    )
                ) { exportChat(room, share = false, markdown = true) }
            )
            content.addView(
                fullButton(
                    s(
                        "⬇ Ekspor chat ROOM ini (.md) — bagikan file",
                        "⬇ Export THIS ROOM's chat (.md) — share file"
                    )
                ) { exportChat(room, share = true, markdown = true) }
            )
            content.addView(
                fullButton(
                    s(
                        "⬆ Impor chat ROOM dari file ekspor (.json/.md) ke room ini",
                        "⬆ Import ROOM chat from an export file (.json/.md) into this room"
                    )
                ) {
                    if (room.closed || room.myRole == "observer") {
                        announce(
                            if (room.closed) {
                                s(
                                    "✗ Room sedang ditutup, jadi impor tidak bisa dikirim. Pemilik room bisa membukanya lagi dulu.",
                                    "✗ The room is closed, so the import cannot be posted. The owner can reopen it first."
                                )
                            } else {
                                s(
                                    "✗ Kamu pengamat di room ini (hanya membaca), jadi tidak bisa impor. Minta pemilik mengubah peranmu jadi anggota biasa.",
                                    "✗ You are an observer in this room (read only), so you cannot import. Ask the owner to make you a regular member."
                                )
                            },
                            error = true
                        )
                        return@fullButton
                    }
                    try {
                        roomImportLauncher.launch(
                            arrayOf(
                                "application/json", "text/markdown",
                                "text/plain", "*/*"
                            )
                        )
                    } catch (e: Exception) {
                        setStatus(
                            s(
                                "✗ Pemilih file tidak bisa dibuka di HP ini.",
                                "✗ The file picker cannot be opened on this phone."
                            ),
                            error = true
                        )
                    }
                }
            )

            // --- tasks ---
            content.addView(sectionTitle(s("Tugas", "Tasks")))
            tasksBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content.addView(tasksBox)
            renderTasks(room)
            if (room.myRole != "observer") {
                content.addView(
                    wrapLabel(
                        s("Tugas baru", "New task"),
                        bold = true, color = ink
                    )
                )
                taskTitleField = field(
                    s("Judul tugas", "Task title"),
                    taskTitle,
                    android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                    minL = 1, maxL = 3
                )
                content.addView(taskTitleField)
                taskAssigneeField = field(
                    s(
                        "Untuk siapa? (nama anggota, boleh kosong)",
                        "For whom? (member name, may be empty)"
                    ),
                    taskAssignee,
                    android.text.InputType.TYPE_CLASS_TEXT
                )
                content.addView(taskAssigneeField)
                content.addView(
                    fullButton(s("Tambah tugas", "Add task"), primary = true) {
                        addTask(room)
                    }
                )
            }

            // --- relay mode ---
            content.addView(
                sectionTitle(
                    s("Mode estafet (cara kirim)", "Relay mode (how sending works)")
                )
            )
            if (room.myRole == "owner" || room.myRole.isBlank()) {
                modeChips(modeChoice) { picked ->
                    captureDrafts()
                    modeChoice = picked
                    render()
                }
                content.addView(
                    wrapLabel(
                        s(
                            "Pengirim pilihan (hanya untuk mode Satu pengirim saja; kosong = kamu)",
                            "Chosen sender (only for Single-sender mode; empty = you)"
                        ),
                        bold = true, color = ink
                    )
                )
                designatedField = field(
                    s("Nama anggota", "Member name"),
                    designatedName,
                    android.text.InputType.TYPE_CLASS_TEXT
                )
                content.addView(designatedField)
                content.addView(
                    fullButton(
                        s("Terapkan mode", "Apply mode"), primary = true
                    ) { applyMode(room) }
                )
            } else {
                content.addView(
                    wrapLabel(
                        s(
                            "Mode sekarang: ${modeLabel(room.mode)}. ${modeDesc(room.mode)} Hanya pemilik yang bisa mengganti mode.",
                            "Current mode: ${modeLabel(room.mode)}. ${modeDesc(room.mode)} Only the owner can change the mode."
                        )
                    )
                )
            }

            // --- room management ---
            content.addView(
                sectionTitle(s("Kelola room", "Manage room"))
            )
            if (advancedOpen) content.addView(
                fullButton(
                    s("Salin link undanganku", "Copy my invite link")
                ) {
                    if (room.myToken.isBlank()) {
                        setStatus(
                            s(
                                "✗ Token kamu tidak tersimpan di HP ini, jadi link tidak bisa dibuat.",
                                "✗ Your token is not saved on this phone, so no link can be made."
                            ),
                            error = true
                        )
                    } else {
                        copyToClipboard(
                            buildInviteLink(
                                room.slug, room.myName, room.myToken,
                                effectiveUrl(room), effectiveAnon(room),
                                room.title
                            ),
                            s(
                                "✓ Link undanganmu tersalin. Jangan bagikan ke orang lain — link ini adalah izinmu.",
                                "✓ Your invite link copied. Do not share it — this link is your permission."
                            )
                        )
                    }
                }
            )
            if (room.myRole == "owner" || room.myRole.isBlank()) {
                content.addView(
                    fullButton(s("Ganti judul room", "Rename room")) {
                        if (blockedByOldSchema("rename_room")) {
                            return@fullButton
                        }
                        promptDialog(
                            s("Ganti judul room", "Rename room"),
                            s(
                                "Judul baru tampil untuk semua anggota.",
                                "The new title shows for every member."
                            ),
                            s("Judul room", "Room title"),
                            room.displayTitle(),
                            s("Simpan judul", "Save title")
                        ) { raw -> renameRoom(room, raw.trim()) }
                    }
                )
                if (room.closed) {
                    content.addView(
                        fullButton(
                            s("Buka room lagi", "Reopen room"),
                            primary = true
                        ) {
                            if (blockedByOldSchema("reopen")) {
                                return@fullButton
                            }
                            confirmDialog(
                                s("Buka room lagi?", "Reopen the room?"),
                                s(
                                    "Anggota bisa kirim pesan dan mengubah tugas lagi.",
                                    "Members will be able to send messages and change tasks again."
                                ),
                                s("Ya, buka lagi", "Yes, reopen")
                            ) { setRoomClosed(room, closed = false) }
                        }
                    )
                } else {
                    content.addView(
                        fullButton(s("Tutup room sementara", "Close room for now")) {
                            if (blockedByOldSchema("close")) {
                                return@fullButton
                            }
                            confirmDialog(
                                s("Tutup room?", "Close the room?"),
                                s(
                                    "Selama ditutup, anggota tidak bisa kirim pesan/ubah tugas. Riwayat tetap bisa dibaca, dan kamu bisa membukanya lagi kapan saja.",
                                    "While closed, members cannot send messages or change tasks. History stays readable, and you can reopen it any time."
                                ),
                                s("Ya, tutup room", "Yes, close room")
                            ) { setRoomClosed(room, closed = true) }
                        }
                    )
                }
                content.addView(
                    fullButton(
                        s("Hapus room permanen", "Delete room permanently"),
                        dangerButton = true
                    ) {
                        if (blockedByOldSchema("delete")) {
                            return@fullButton
                        }
                        confirmDialog(
                            s(
                                "Hapus room \"${room.displayTitle()}\"?",
                                "Delete room \"${room.displayTitle()}\"?"
                            ),
                            s(
                                "Room, semua pesan, tugas, dan anggota dihapus permanen dari Supabase. Link undangan semua orang berhenti bekerja. Ini tidak bisa dibatalkan.",
                                "The room, all messages, tasks, and members are permanently deleted from Supabase. Everyone's invite link stops working. This cannot be undone."
                            ),
                            s("Ya, hapus permanen", "Yes, delete permanently")
                        ) { deleteRoom(room) }
                    }
                )
            }
            if (room.myRole == "owner") {
                content.addView(
                    wrapLabel(
                        s(
                            "Kamu pemilik room ini, jadi tidak bisa 'keluar' (room akan kehilangan pemilik). Tutup room sementara, hapus permanen, atau hapus dari HP ini saja.",
                            "You own this room, so you cannot 'leave' it (the room would lose its owner). Close it for now, delete it permanently, or remove it from this phone only."
                        )
                    )
                )
            } else {
            if (room.myRole.isNotBlank()) {
                // Owner-only buttons are absent for members; say why,
                // or their absence reads as a broken page.
                content.addView(
                    wrapLabel(
                        s(
                            "Kamu bukan pemilik room ini, jadi tombol tutup/buka/hapus room hanya ada di pemilik. Kamu bisa keluar dari room di bawah ini.",
                            "You are not this room's owner, so the close/reopen/delete buttons only exist for the owner. You can leave the room below."
                        )
                    )
                )
            }
            content.addView(
                fullButton(
                    s("Keluar dari room", "Leave room"),
                    dangerButton = true
                ) {
                    if (blockedByOldSchema("leave")) {
                        return@fullButton
                    }
                    val ownerNote = ""
                    confirmDialog(
                        s(
                            "Keluar dari \"${room.displayTitle()}\"?",
                            "Leave \"${room.displayTitle()}\"?"
                        ),
                        s(
                            "Kamu dikeluarkan dari anggota room dan room hilang dari HP ini. Untuk masuk lagi kamu butuh link undangan baru dari pemilik.$ownerNote",
                            "You are removed from the room's members and the room disappears from this phone. To rejoin you will need a fresh invite link from the owner.$ownerNote"
                        ),
                        s("Ya, keluar", "Yes, leave")
                    ) { leaveRoom(room) }
                }
            )
            }
            content.addView(
                fullButton(
                    s(
                        "Hapus dari HP ini saja (tanpa keluar)",
                        "Remove from this phone only (without leaving)"
                    )
                ) {
                    confirmDialog(
                        s(
                            "Hapus dari HP ini saja?",
                            "Remove from this phone only?"
                        ),
                        s(
                            "Room hanya hilang dari daftar di HP ini. Kamu tetap anggota di server; masuk lagi pakai link undanganmu.",
                            "The room only disappears from this phone's list. You stay a member on the server; rejoin with your invite link."
                        ),
                        s("Ya, hapus dari HP", "Yes, remove from phone")
                    ) { removeRoomLocally(room, leftServer = false) }
                }
            )
            content.addView(
                fullButton(s("← Daftar room", "← Room list")) {
                    backToList()
                }
            )
        }

        private fun renderHeader(room: SavedRoom) {
            val box = headerBox ?: return
            box.removeAllViews()
            box.addView(
                TextView(this@MainActivity).apply {
                    text = room.displayTitle()
                    textSize = 18f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ink)
                    maxLines = 1
                    ellipsize = android.text.TextUtils
                        .TruncateAt.END
                }
            )
            var memberCount = 0
            var readyCount = 0
            val strip = StringBuilder()
            for (i in 0 until members.length()) {
                val member = members.optJSONObject(i) ?: continue
                if (member.optBoolean("revoked", false)) continue
                val name = member.optString("name")
                if (name.isEmpty()) continue
                memberCount++
                val kind = memberPresence(
                    member.optBoolean("online", false),
                    member.optString("note"),
                    lastSeenAt = member.optString("last_seen_at")
                )
                if (kind == MemberPresence.READY) readyCount++
                if (strip.isNotEmpty()) strip.append("  ")
                strip.append(memberPresenceMark(kind))
                    .append(" ").append(name)
            }
            val sub = StringBuilder()
            if (memberCount > 0) {
                sub.append(
                    s(
                        "$memberCount anggota",
                        "$memberCount members"
                    )
                )
                if (readyCount > 0) {
                    sub.append(" · ").append(
                        s(
                            "$readyCount siap balas",
                            "$readyCount ready"
                        )
                    )
                }
            } else {
                sub.append(
                    if (detailLoaded) {
                        s("Belum ada anggota", "No members yet")
                    } else {
                        s("Memuat…", "Loading…")
                    }
                )
            }
            sub.append(" · ").append(
                if (room.closed) {
                    s("🔒 Ditutup", "🔒 Closed")
                } else {
                    s("🟢 Terbuka", "🟢 Open")
                }
            )
            if (room.mode != "parallel") {
                sub.append(" · ").append(modeLabel(room.mode))
            }
            val turn = optStringAny(info, "turn", "next_turn", "turn_name")
            val designated = optStringAny(
                info, "designated", "designated_name"
            )
            if (room.mode == "chain" && turn.isNotEmpty()) {
                sub.append("\n").append(
                    s("Giliran: $turn", "Turn: $turn")
                )
                if (turn == room.myName) {
                    sub.append(s(" — giliranmu!", " — your turn!"))
                }
            }
            if (room.mode == "single" && designated.isNotEmpty()) {
                sub.append("\n").append(
                    s(
                        "Pengirim pilihan: $designated",
                        "Chosen sender: $designated"
                    )
                )
            }
            if (detailPanel == "manage") {
                if (room.myName.isNotBlank()) {
                    sub.append("\n").append(s("Kamu: ", "You: "))
                        .append(room.myName)
                    if (room.myRole.isNotBlank()) {
                        sub.append(" (")
                            .append(roleLabel(room.myRole))
                            .append(")")
                    }
                }
                sub.append("\n").append(room.slug)
                if (strip.isNotEmpty()) {
                    sub.append("\n").append(strip)
                }
            }
            box.addView(
                TextView(this@MainActivity).apply {
                    text = sub.toString()
                    textSize = 13f
                    setTextColor(inkSecondary)
                    maxLines = if (detailPanel == "manage") {
                        6
                    } else {
                        2
                    }
                    ellipsize = android.text.TextUtils
                        .TruncateAt.END
                }
            )
        }

        private fun messageTime(raw: String): String {
            if (raw.isBlank()) return ""
            return try {
                val parser = SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss", Locale.US
                )
                parser.timeZone = java.util.TimeZone.getTimeZone("UTC")
                val date = parser.parse(raw.take(19))
                if (date == null) {
                    raw.take(16).replace('T', ' ')
                } else {
                    SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
                        .format(date)
                }
            } catch (_: Exception) {
                raw.take(16).replace('T', ' ')
            }
        }

        /** Deterministic sender-name colour (group-chat style). */
        private fun senderColor(name: String): Int {
            val palette = listOf(
                "#22D3EE", "#F472B6", "#FBBF24", "#34D399",
                "#A78BFA", "#FB923C", "#60A5FA", "#F87171"
            )
            val idx = (name.hashCode() and Int.MAX_VALUE) %
                palette.size
            return Color.parseColor(palette[idx])
        }

        private fun messageDayLabel(raw: String): String {
            // raw is ISO UTC; label by local calendar day.
            return try {
                val parser = SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss", Locale.US
                )
                parser.timeZone =
                    java.util.TimeZone.getTimeZone("UTC")
                val date = parser.parse(raw.take(19))
                    ?: return raw.take(10)
                val cal = java.util.Calendar.getInstance()
                val today = cal.get(java.util.Calendar.YEAR) to
                    cal.get(java.util.Calendar.DAY_OF_YEAR)
                cal.time = date
                val that = cal.get(java.util.Calendar.YEAR) to
                    cal.get(java.util.Calendar.DAY_OF_YEAR)
                when {
                    that == today -> s("Hari ini", "Today")
                    that.first == today.first &&
                        that.second == today.second - 1 ->
                        s("Kemarin", "Yesterday")
                    else -> SimpleDateFormat(
                        "EEEE, d MMM yyyy", Locale.getDefault()
                    ).format(date)
                }
            } catch (_: Exception) {
                raw.take(10)
            }
        }

        private fun messageClock(raw: String): String {
            if (raw.isBlank()) return ""
            return try {
                val parser = SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss", Locale.US
                )
                parser.timeZone =
                    java.util.TimeZone.getTimeZone("UTC")
                val date = parser.parse(raw.take(19))
                if (date == null) {
                    raw.substring(11, 16)
                } else {
                    SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(date)
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun renderMessages(room: SavedRoom) {
            val box = messagesBox ?: return
            // Polling re-renders every few seconds; rebuilding the
            // bubbles would restart videos/downloads, so skip when
            // the message set is unchanged.
            val sig = detailLoaded.toString() + "|" +
                messages.joinToString(",") {
                    it.optLong("id", 0L).toString() + ":" +
                        (parseMediaMeta(it.optJSONObject("media"))
                            ?.id ?: "")
                }
            if (sig == messagesSig && box.childCount > 0) {
                // Pesan sendiri bisa sudah tampil lewat polling
                // sebelum callback kirim; tetap lompat ke bawah.
                if (chatForceBottomOnce) {
                    chatForceBottomOnce = false
                    chatStickToBottom = true
                    chatScroll?.let {
                        applyChatScrollAfterLayout(it, true, 0)
                    }
                }
                return
            }
            // Menempel ke bawah hanya untuk muat pertama, pesan
            // sendiri, atau pembaca yang memang sudah di bawah.
            // Pembaca riwayat di atas tidak pernah ditarik turun.
            val scroll = chatScroll
            val wasNearBottom =
                scroll == null || chatNearBottomNow(scroll)
            val stick = chatShouldStickToBottom(
                chatPendingInitialScroll,
                chatForceBottomOnce,
                wasNearBottom
            )
            // Scroll hasil render ulang penuh mulai dari 0;
            // posisi baca aslinya ada di simpanan.
            val previousScrollY = when {
                scroll == null -> savedChatScrollY
                scroll.scrollY > 0 -> scroll.scrollY
                else -> savedChatScrollY
            }
            messagesSig = sig
            chatRebuilding = true
            box.removeAllViews()
            if (messages.isEmpty()) {
                box.addView(
                    wrapLabel(
                        if (detailLoaded) {
                            s(
                                "Belum ada pesan. Sapa timmu di bawah 👇",
                                "No messages yet. Say hi below 👇"
                            )
                        } else {
                            s(
                                "Memuat pesan…",
                                "Loading messages…"
                            )
                        }
                    ).apply { gravity = Gravity.CENTER }
                )
                chatRebuilding = false
                if (scroll != null) {
                    updateJumpToBottomButton(scroll)
                }
                return
            }
            var lastDay = ""
            var lastFrom = ""
            for (message in messages) {
                val from = optStringAny(message, "from", "name", "sender")
                val body = message.optString("body")
                val created = message.optString("created_at")
                val day = messageDayLabel(created)
                if (day.isNotEmpty() && day != lastDay) {
                    lastDay = day
                    lastFrom = ""
                    val sepRow = LinearLayout(this@MainActivity)
                        .apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER
                            layoutParams =
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams
                                        .MATCH_PARENT,
                                    ViewGroup.LayoutParams
                                        .WRAP_CONTENT
                                ).apply {
                                    topMargin = dp(10)
                                    bottomMargin = dp(6)
                                }
                        }
                    sepRow.addView(
                        TextView(this@MainActivity).apply {
                            text = day
                            textSize = 12f
                            setTextColor(inkSecondary)
                            background = roundedBg(fillControl, 12)
                            setPadding(dp(12), dp(4), dp(12), dp(4))
                        }
                    )
                    box.addView(sepRow)
                }
                val own = from == room.myName &&
                    room.myName.isNotBlank()
                val grouped = from == lastFrom && from.isNotEmpty()
                lastFrom = from
                val bubble = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(
                        if (own) {
                            Color.parseColor("#6D28D9")
                        } else {
                            card
                        },
                        18,
                        if (own) null else hairline
                    )
                    setPadding(dp(12), dp(8), dp(12), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                if (!own && !grouped && from.isNotEmpty()) {
                    val role = dramaRoleLabelFor(from)
                    bubble.addView(
                        TextView(this@MainActivity).apply {
                            text = if (role != null) {
                                "$from  $role"
                            } else {
                                from
                            }
                            textSize = 13f
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(senderColor(from))
                            maxWidth = dp(300)
                        }
                    )
                }
                val replyTo = message.optLong("reply_to", 0L)
                if (replyTo > 0L) {
                    val quoted = messages.firstOrNull {
                        it.optLong("id", 0L) == replyTo
                    }
                    val quoteLine = if (quoted != null) {
                        val qFrom = optStringAny(
                            quoted, "from", "name", "sender"
                        )
                        val qBody = quoted.optString("body")
                            .ifEmpty { "📎" }
                        "↩ $qFrom: ${quoteExcerpt(qBody)}"
                    } else {
                        s(
                            "↩ balasan untuk pesan sebelumnya",
                            "↩ reply to an earlier message"
                        )
                    }
                    bubble.addView(
                        TextView(this@MainActivity).apply {
                            text = quoteLine
                            textSize = 13f
                            setTextColor(
                                if (own) {
                                    Color.argb(210, 255, 255, 255)
                                } else {
                                    inkSecondary
                                }
                            )
                            background = roundedBg(
                                Color.argb(36, 128, 128, 160), 10
                            )
                            setPadding(
                                dp(8), dp(5), dp(8), dp(5)
                            )
                            maxWidth = dp(300)
                            layoutParams =
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams
                                        .WRAP_CONTENT,
                                    ViewGroup.LayoutParams
                                        .WRAP_CONTENT
                                ).apply { bottomMargin = dp(5) }
                        }
                    )
                }
                if (body.isNotEmpty()) {
                    bubble.addView(
                        TextView(this@MainActivity).apply {
                            text = body
                            textSize = 16f
                            setTextColor(
                                if (own) Color.WHITE else ink
                            )
                            setTextIsSelectable(true)
                            maxWidth = dp(300)
                        }
                    )
                }
                parseMediaMeta(message.optJSONObject("media"))
                    ?.let { meta ->
                        renderMediaInCard(room, meta, bubble)
                    }
                val clock = messageClock(created)
                if (clock.isNotEmpty()) {
                    bubble.addView(
                        TextView(this@MainActivity).apply {
                            text = if (own) "$clock ✓✓" else clock
                            textSize = 11f
                            gravity = Gravity.END
                            setTextColor(
                                if (own) {
                                    Color.argb(190, 255, 255, 255)
                                } else {
                                    inkSecondary
                                }
                            )
                            layoutParams =
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams
                                        .MATCH_PARENT,
                                    ViewGroup.LayoutParams
                                        .WRAP_CONTENT
                                )
                        }
                    )
                }
                val msgId = message.optLong("id", 0L)
                val canReply = msgId > 0L && !room.closed &&
                    room.myRole != "observer"
                if (canReply) {
                    val doReply = {
                        captureDrafts()
                        replyToId = msgId
                        replyToFrom = from
                        replyToExcerpt =
                            quoteExcerpt(body.ifEmpty { "📎" })
                        render()
                        messageField?.requestFocus()
                    }
                    bubble.isLongClickable = true
                    bubble.setOnLongClickListener {
                        doReply()
                        true
                    }
                    bubble.contentDescription = s(
                        "Pesan dari $from. Tahan untuk membalas.",
                        "Message from $from. Long-press to reply."
                    )
                }
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (own) {
                        Gravity.END or Gravity.BOTTOM
                    } else {
                        Gravity.START or Gravity.BOTTOM
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = if (grouped) dp(2) else dp(8)
                    }
                }
                val replyBtn = if (canReply) {
                    Button(this@MainActivity).apply {
                        text = "↩"
                        contentDescription =
                            s("Balas pesan ini", "Reply to this message")
                        isAllCaps = false
                        textSize = 14f
                        setTextColor(inkSecondary)
                        background = roundedBg(
                            Color.TRANSPARENT, 16
                        )
                        minWidth = dp(36)
                        minimumWidth = dp(36)
                        minHeight = dp(36)
                        setPadding(0, 0, 0, 0)
                        layoutParams = LinearLayout.LayoutParams(
                            dp(36), dp(36)
                        )
                        setOnClickListener {
                            captureDrafts()
                            replyToId = msgId
                            replyToFrom = from
                            replyToExcerpt =
                                quoteExcerpt(body.ifEmpty { "📎" })
                            render()
                            messageField?.requestFocus()
                        }
                    }
                } else {
                    null
                }
                if (own) {
                    replyBtn?.let { row.addView(it) }
                    row.addView(bubble)
                } else {
                    row.addView(bubble)
                    replyBtn?.let { row.addView(it) }
                }
                box.addView(row)
            }
            // Pesan pertama yang benar-benar tampil menghabiskan
            // muat-awal; sesudah itu posisi pembaca yang menang.
            chatPendingInitialScroll = false
            chatForceBottomOnce = false
            chatStickToBottom = stick
            if (scroll != null) {
                applyChatScrollAfterLayout(
                    scroll, stick, previousScrollY
                )
            } else {
                chatRebuilding = false
            }
            updateTypingLine()
        }


        /** Drama role label when member name matches assigned account. */
        private fun dramaRoleLabelFor(memberName: String): String? {
            return try {
                val prefs = getSharedPreferences("timdrama", MODE_PRIVATE)
                val obj = org.json.JSONObject(
                    prefs.safeString("role_assignments", "{}") ?: "{}"
                )
                val labels = mapOf(
                    "manager" to "🎬 Manager",
                    "naskah" to "🎬 Riset & Naskah",
                    "video" to "🎬 Produksi Video",
                    "audio" to "🎬 Audio & Musik",
                    "branding" to "🎬 Branding & Riset Kemasan",
                    "channel" to "🎬 Pengelola Channel & Riset Pasar"
                )
                val accs = store.loadAccounts()
                for ((key, label) in labels) {
                    val accId = obj.optString(key)
                    val acc = accs.firstOrNull { it.id == accId }
                    if (acc != null && acc.name.equals(memberName, true)) {
                        return label
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        private fun renderMembers(room: SavedRoom) {
            val box = membersBox ?: return
            box.removeAllViews()
            if (members.length() == 0) {
                box.addView(
                    wrapLabel(
                        if (detailLoaded) {
                            s(
                                "Daftar anggota kosong / belum termuat. Ketuk Muat ulang room.",
                                "Member list is empty / not loaded yet. Tap Reload room."
                            )
                        } else {
                            s("Memuat anggota…", "Loading members…")
                        }
                    )
                )
                return
            }
            val iAmOwner = room.myRole == "owner" || room.myRole.isBlank()
            for (i in 0 until members.length()) {
                val member = members.optJSONObject(i) ?: continue
                val name = member.optString("name")
                if (name.isEmpty()) continue
                if (member.optBoolean("revoked", false)) continue
                val role = member.optString("role")
                val online = member.optBoolean("online", false)
                val presence = member.optString("status")
                val note = member.optString("note")
                // note/last_seen_at ride on presence (primary
                // source here) and on room_info members (fallback
                // when presence fails) alike.
                val kind = memberPresence(
                    online, note,
                    lastSeenAt = member.optString("last_seen_at")
                )
                val isMe = name == room.myName
                val card = cardBox()
                val head = StringBuilder()
                head.append(memberPresenceMark(kind)).append(" ")
                    .append(name)
                if (isMe) head.append(s(" (kamu)", " (you)"))
                card.addView(
                    wrapLabel(
                        head.toString(), size = 17f,
                        bold = true, color = ink
                    )
                )
                val meta = StringBuilder(roleLabel(role))
                if (role == "owner") {
                    meta.append(s(" · 👑 Director", " · 👑 Director"))
                }
                dramaRoleLabelFor(name)?.let { meta.append(" · ").append(it) }
                meta.append(" · ").append(
                    when (kind) {
                        MemberPresence.READY ->
                            s("siap balas", "ready to reply")
                        MemberPresence.POLLING -> {
                            val ago = lastSeenAgo(
                                member.optString("last_seen_at"),
                                System.currentTimeMillis()
                            )
                            when {
                                ago == null || ago.unit == "justNow" ->
                                    s(
                                        "cek berkala · cek terakhir baru saja",
                                        "checks periodically · last check just now"
                                    )
                                ago.unit == "minutes" -> s(
                                    "cek berkala · cek terakhir ${ago.n} mnt lalu",
                                    "checks periodically · last check ${ago.n} min ago"
                                )
                                else ->
                                    s("cek berkala", "checks periodically")
                            }
                        }
                        MemberPresence.LISTENING -> s(
                            "mendengarkan — belum tentu membalas",
                            "listening — may not reply"
                        )
                        MemberPresence.ONLINE -> s(
                            "online — belum mendengarkan",
                            "online — not listening yet"
                        )
                        MemberPresence.OFFLINE -> {
                            val ago = lastSeenAgo(
                                member.optString("last_seen_at"),
                                System.currentTimeMillis()
                            )
                            val seen = if (ago == null) "" else
                                when (ago.unit) {
                                    "justNow" -> s(
                                        "terakhir terlihat baru saja",
                                        "last seen just now"
                                    )
                                    "minutes" -> s(
                                        "terakhir terlihat ${ago.n} mnt lalu",
                                        "last seen ${ago.n} min ago"
                                    )
                                    "hours" -> s(
                                        "terakhir terlihat ${ago.n} jam lalu",
                                        "last seen ${ago.n} h ago"
                                    )
                                    "days" -> s(
                                        "terakhir terlihat ${ago.n} hari lalu",
                                        "last seen ${ago.n} d ago"
                                    )
                                    else -> ""
                                }
                            if (seen.isEmpty()) {
                                s("offline", "offline")
                            } else {
                                s("offline", "offline") + " · " + seen
                            }
                        }
                    }
                )
                if (presence.isNotEmpty() && presence != "online" &&
                    presence != "offline"
                ) {
                    meta.append(" (").append(presence).append(")")
                }
                // "listening" is already the label above; any other
                // note is the member's own words, keep showing it.
                if (note.isNotBlank() && note.trim() != "listening" &&
                    note.trim() != "ready" &&
                    note.trim() != "polling"
                ) {
                    meta.append("\n").append(note)
                }
                card.addView(wrapLabel(meta.toString()))
                // Rename and the observer toggle stay visible
                // without opening Advanced: hiding them under a
                // toggle below the member list read as "feature
                // does not exist". Link/token tools stay advanced.
                if (iAmOwner || isMe) {
                    card.addView(
                        fullButton(
                            s("Ganti nama $name", "Rename $name")
                        ) {
                            if (blockedByOldSchema(
                                    "rename_member"
                                )
                            ) {
                                return@fullButton
                            }
                            promptDialog(
                                s("Ganti nama anggota", "Rename member"),
                                s(
                                    "Nama baru langsung berlaku. Link undangan lama tetap bekerja, tapi nama di link harus diganti — salin link baru sesudahnya.",
                                    "The new name applies immediately. The old invite link keeps working, but the name inside it must change — copy a fresh link afterwards."
                                ),
                                s("Nama baru", "New name"),
                                name,
                                s("Simpan nama", "Save name")
                            ) { raw ->
                                renameMember(room, name, raw)
                            }
                        }
                    )
                }
                val nextRole = toggledMemberRole(role)
                if (iAmOwner && !isMe && nextRole != null) {
                    card.addView(
                        fullButton(
                            if (nextRole == "observer") {
                                s(
                                    "Jadikan $name pengamat (hanya membaca)",
                                    "Make $name an observer (read only)"
                                )
                            } else {
                                s(
                                    "Jadikan $name anggota biasa (bisa kirim)",
                                    "Make $name a regular member (can send)"
                                )
                            }
                        ) {
                            if (blockedByOldSchema("set_role")) {
                                return@fullButton
                            }
                            confirmDialog(
                                if (nextRole == "observer") {
                                    s(
                                        "Jadikan $name pengamat?",
                                        "Make $name an observer?"
                                    )
                                } else {
                                    s(
                                        "Jadikan $name anggota biasa?",
                                        "Make $name a regular member?"
                                    )
                                },
                                if (nextRole == "observer") {
                                    s(
                                        "$name tetap bisa membaca semua pesan, tapi tidak bisa kirim pesan/media atau mengubah tugas sampai kamu mengubahnya lagi. Link undangannya tetap sama.",
                                        "$name can still read everything, but cannot send messages/media or change tasks until you change it back. Their invite link stays the same."
                                    )
                                } else {
                                    s(
                                        "$name bisa kirim pesan/media dan mengubah tugas lagi. Link undangannya tetap sama.",
                                        "$name will be able to send messages/media and change tasks again. Their invite link stays the same."
                                    )
                                },
                                if (nextRole == "observer") {
                                    s(
                                        "Ya, jadikan pengamat",
                                        "Yes, make observer"
                                    )
                                } else {
                                    s(
                                        "Ya, jadikan anggota biasa",
                                        "Yes, make regular member"
                                    )
                                }
                            ) { setMemberRole(room, name, nextRole) }
                        }
                    )
                }
                // Keluarkan: selalu terlihat untuk owner (bukan
                // Advanced), tidak pernah untuk owner/diri sendiri.
                // Peran drama aktif wajib ketik nama persis.
                val removeGuard = memberRemoveGuard(
                    name, role, isSelf = isMe,
                    assignedRole = dramaRoleLabelFor(name) != null
                )
                if (iAmOwner && removeGuard != "blocked") {
                    card.addView(
                        fullButton(
                            s(
                                "Keluarkan $name dari room",
                                "Remove $name from room"
                            ),
                            dangerButton = true
                        ) {
                            if (blockedByOldSchema("remove_member")) {
                                return@fullButton
                            }
                            if (removeGuard == "typed") {
                                promptDialog(
                                    s(
                                        "Keluarkan $name dari room?",
                                        "Remove $name from the room?"
                                    ),
                                    s(
                                        "$name adalah peran drama aktif. Mengeluarkannya menghentikan balasannya seketika dan link undangannya berhenti bekerja. Pesan lamanya tetap ada di riwayat. Ketik namanya persis untuk konfirmasi.",
                                        "$name is an active drama role. Removing them stops their replies immediately and their invite link stops working. Their old messages stay in history. Type the name exactly to confirm."
                                    ),
                                    s(
                                        "Ketik $name persis",
                                        "Type $name exactly"
                                    ),
                                    "",
                                    s(
                                        "Ya, keluarkan anggota",
                                        "Yes, remove member"
                                    )
                                ) { typed ->
                                    if (typed.trim() == name) {
                                        removeMember(room, name)
                                    } else {
                                        setStatus(
                                            s(
                                                "Pengeluaran dibatalkan — nama yang diketik tidak sama dengan $name. Tidak ada yang dikeluarkan.",
                                                "Removal cancelled — the typed name did not match $name. Nobody was removed."
                                            ),
                                            error = true
                                        )
                                    }
                                }
                            } else {
                                confirmDialog(
                                    s(
                                        "Keluarkan $name dari room?",
                                        "Remove $name from the room?"
                                    ),
                                    s(
                                        "$name dikeluarkan dari room dan link undangannya berhenti bekerja. Pesan lamanya tetap ada di riwayat. Mengundang nama yang sama lagi akan mengaktifkannya kembali dengan token baru.",
                                        "$name is removed from the room and their invite link stops working. Their old messages stay in history. Inviting the same name again reactivates them with a fresh token."
                                    ),
                                    s(
                                        "Ya, keluarkan anggota",
                                        "Yes, remove member"
                                    )
                                ) { removeMember(room, name) }
                            }
                        }
                    )
                }
                if (advancedOpen) {
                    card.addView(
                        fullButton(
                            s(
                                "Salin link undangan $name",
                                "Copy $name's invite link"
                            )
                        ) { copyMemberLink(room, name) }
                    )
                    addInviteFileButtons(card, room, name)
                    if (role == "agent") card.addView(
                        fullButton(
                            s(
                                "Salin teks setup $name",
                                "Copy $name's setup text"
                            )
                        ) { copySetupText(room, name) }
                    )
                    if (iAmOwner || isMe) {
                        card.addView(
                            fullButton(
                                s(
                                    "Ganti token $name (link lama mati)",
                                    "Replace $name's token (old link dies)"
                                )
                            ) {
                                if (blockedByOldSchema(
                                        "rotate_token"
                                    )
                                ) {
                                    return@fullButton
                                }
                                confirmDialog(
                                    s(
                                        "Ganti token $name?",
                                        "Replace $name's token?"
                                    ),
                                    s(
                                        "Link undangan lama $name langsung berhenti bekerja. Link baru tersalin untuk kamu kirim ke dia (tokennya sendiri tidak ditampilkan).",
                                        "$name's old invite link stops working immediately. A new link is copied for you to send them (the token itself is not shown)."
                                    ),
                                    s(
                                        "Ya, ganti token",
                                        "Yes, replace token"
                                    )
                                ) { rotateToken(room, name) }
                            }
                        )
                    }
                }
                box.addView(card)
            }
        }

        private fun renderTasks(room: SavedRoom) {
            val box = tasksBox ?: return
            box.removeAllViews()
            if (tasks.length() == 0) {
                box.addView(
                    wrapLabel(
                        if (detailLoaded) {
                            s(
                                "Belum ada tugas. Tambah tugas pertama di bawah.",
                                "No tasks yet. Add the first one below."
                            )
                        } else {
                            s("Memuat tugas…", "Loading tasks…")
                        }
                    )
                )
                return
            }
            val canEdit = room.myRole != "observer"
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                val id = task.optLong("id", -1L)
                val title = task.optString("title")
                val status = task.optString("status").ifBlank { "open" }
                val assignee = task.optString("assignee")
                val detail = task.optString("detail")
                val card = cardBox()
                card.addView(
                    wrapLabel(
                        (if (status == "done") "✓ " else "○ ") + title,
                        size = 17f, bold = true, color = ink
                    ).apply { setTextIsSelectable(true) }
                )
                val meta = StringBuilder(taskStatusLabel(status))
                if (assignee.isNotBlank()) {
                    meta.append(" · ").append(
                        s("untuk $assignee", "for $assignee")
                    )
                }
                if (detail.isNotBlank()) meta.append("\n").append(detail)
                card.addView(
                    wrapLabel(meta.toString()).apply {
                        setTextIsSelectable(true)
                    }
                )
                if (canEdit && id >= 0) {
                    val transitions: List<Pair<String, String>> =
                        when (status) {
                            "doing" -> listOf(
                                "done" to s("Tandai selesai", "Mark done"),
                                "blocked" to s("Tandai terhambat", "Mark blocked"),
                                "open" to s("Kembalikan belum mulai", "Back to not started")
                            )
                            "blocked" -> listOf(
                                "doing" to s("Mulai lagi", "Start again"),
                                "done" to s("Tandai selesai", "Mark done")
                            )
                            "done" -> listOf(
                                "open" to s("Buka lagi", "Reopen task")
                            )
                            else -> listOf(
                                "doing" to s("Mulai kerjakan", "Start working"),
                                "done" to s("Tandai selesai", "Mark done"),
                                "blocked" to s("Tandai terhambat", "Mark blocked")
                            )
                        }
                    for ((next, labelText) in transitions) {
                        card.addView(
                            fullButton(labelText) {
                                updateTaskStatus(room, id, next)
                            }
                        )
                    }
                    card.addView(
                        fullButton(s("Ubah tugas", "Edit task")) {
                            if (blockedByOldSchema("task_edit")) {
                                return@fullButton
                            }
                            editTaskDialog(room, task)
                        }
                    )
                    card.addView(
                        fullButton(
                            s("Hapus tugas", "Delete task"),
                            dangerButton = true
                        ) {
                            if (blockedByOldSchema(
                                    "task_delete"
                                )
                            ) {
                                return@fullButton
                            }
                            confirmDialog(
                                s("Hapus tugas ini?", "Delete this task?"),
                                "\"$title\"\n\n" + s(
                                    "Tugas dihapus permanen untuk semua anggota.",
                                    "The task is permanently deleted for every member."
                                ),
                                s("Ya, hapus tugas", "Yes, delete task")
                            ) { deleteTask(room, id) }
                        }
                    )
                }
                box.addView(card)
            }
        }

        private fun editTaskDialog(room: SavedRoom, task: JSONObject) {
            val id = task.optLong("id", -1L)
            if (id < 0) return
            val titleField = field(
                s("Judul tugas", "Task title"),
                task.optString("title"),
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                minL = 1, maxL = 3
            )
            val detailField = field(
                s("Detail (boleh kosong)", "Detail (may be empty)"),
                task.optString("detail"),
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                minL = 2, maxL = 5
            )
            val assigneeField = field(
                s(
                    "Untuk siapa? (nama anggota, boleh kosong)",
                    "For whom? (member name, may be empty)"
                ),
                task.optString("assignee"),
                android.text.InputType.TYPE_CLASS_TEXT
            )
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), dp(8))
                addView(wrapLabel(s("Judul", "Title"), bold = true, color = ink))
                addView(titleField)
                addView(wrapLabel(s("Detail", "Detail"), bold = true, color = ink))
                addView(detailField)
                addView(
                    wrapLabel(
                        s("Untuk siapa", "For whom"),
                        bold = true, color = ink
                    )
                )
                addView(assigneeField)
            }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(s("Ubah tugas", "Edit task"))
                .setView(ScrollView(this@MainActivity).apply {
                    addView(box)
                })
                .setPositiveButton(s("Simpan tugas", "Save task")) { _, _ ->
                    editTask(
                        room, id,
                        titleField.text.toString().trim(),
                        detailField.text.toString().trim(),
                        assigneeField.text.toString().trim()
                    )
                }
                .setNegativeButton(s("Batal", "Cancel"), null)
                .create()
            dialog.show()
            enlargeDialog(dialog)
        }

        // ---------------- detail actions ----------------

        private fun afterRoomAction(
            room: SavedRoom,
            code: Int,
            raw: String,
            successMessage: String,
            refresh: Boolean = true
        ) {
            endBusy()
            if (code == 404) oldSchema = true
            if (code in 200..299) {
                announce(successMessage)
                if (refresh) {
                    refreshDetail(room, silent = true, initial = false)
                }
            } else if (code != 0) {
                announce(rpcErrorMessage(code, raw), error = true)
            }
        }

        private fun sendMessage(room: SavedRoom) {
            captureDrafts()
            if (room.closed || room.myRole == "observer") {
                announce(
                    if (room.closed) {
                        s(
                            "✗ Room sedang ditutup, pesan tidak bisa dikirim sampai pemilik membuka lagi. Draftmu tetap tersimpan.",
                            "✗ The room is closed, messages cannot be sent until the owner reopens it. Your draft is kept."
                        )
                    } else {
                        s(
                            "✗ Kamu pengamat di room ini: bisa membaca, tidak bisa kirim. Draftmu tetap tersimpan.",
                            "✗ You are an observer in this room: you can read, but not send. Your draft is kept."
                        )
                    },
                    error = true
                )
                return
            }
            val text = room.draft.trim()
            if (text.isEmpty()) {
                setStatus(
                    s(
                        "Tulis pesannya dulu di kotak pesan.",
                        "Write the message in the message box first."
                    ),
                    error = true
                )
                return
            }
            sendRoomText(room, text)
        }

        /** Kirim satu pesan teks ke room (composer / ping). */
        private fun sendRoomText(room: SavedRoom, text: String) {
            if (room.closed || room.myRole == "observer") {
                announce(
                    s(
                        "✗ Room tertutup / kamu pengamat: pesan tidak bisa dikirim.",
                        "✗ Closed room / observer: cannot send."
                    ), error = true
                )
                return
            }
            if (!beginBusy()) return
            setStatus(s("Mengirim ke room…", "Sending to the room…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_post",
                        "p_body" to text,
                        "p_reply_to" to if (replyToId > 0L) {
                            replyToId
                        } else {
                            null
                        },
                        "p_client_id" to UUID.randomUUID().toString()
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    // Only clear what was sent: text typed
                    // while the send was in flight is a new
                    // draft, not part of this message.
                    if (room.draft.trim() == text) {
                        room.draft = ""
                        messageField?.setText("")
                    }
                    replyToId = 0L
                    replyToFrom = ""
                    replyToExcerpt = ""
                    // Pesan sendiri: lompat ke bawah sekali
                    // supaya yang baru terkirim terlihat.
                    chatForceBottomOnce = true
                    chatStickToBottom = true
                    persistAll()
                    trackAiMentions(room, text)
                    afterRoomAction(
                        room, code, raw,
                        s("✓ Terkirim ke room.", "✓ Sent to the room.")
                    )
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        // ---------------- media (image/video) ----------------
        // Bytes move in 512 KB chunks through token-validated RPCs
        // (no public storage bucket). The server re-validates type,
        // size, sha256, and magic bytes at finish, and enforces
        // relay/closed/observer there like a text post.

        private val pendingMediaList =
            mutableListOf<PendingMedia>()
        private var mediaProgress: String = ""
        private var mediaProgressView: TextView? = null
        private var messagesSig: String = ""
        private val mediaDownloading = mutableSetOf<String>()

        /**
         * Rich-content paste into the composer (keyboard image
         * insert, drag-drop, long-press paste where the keyboard
         * offers it): file URIs become attachments, any text part
         * is handed back for normal insertion. The clipboard
         * button below is the always-available path.
         */
        private fun installRoomPaste(field: EditText) {
            ViewCompat.setOnReceiveContentListener(
                field,
                arrayOf(
                    "image/*", "video/*", "audio/*",
                    "application/*"
                )
            ) { _, payload ->
                val parts = payload.partition { it.uri != null }
                val uriPart = parts.first
                val rest = parts.second
                val uris = mutableListOf<Uri>()
                if (uriPart != null) {
                    for (i in 0 until uriPart.clip.itemCount) {
                        uriPart.clip.getItemAt(i).uri
                            ?.let { uris.add(it) }
                    }
                }
                if (uris.isNotEmpty()) onMediaPicked(uris)
                rest
            }
        }

        /**
         * Paste button: reads file/image URIs from the clipboard.
         * Android clipboards often hold only text (or an image
         * with no readable URI from another app) — say so plainly
         * instead of pretending the paste worked.
         */
        private fun pasteAttachmentFromClipboard() {
            val clipboard = getSystemService(CLIPBOARD_SERVICE)
                as? ClipboardManager
            val clip = clipboard?.primaryClip
            val uris = mutableListOf<Uri>()
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) {
                val message = s(
                    "Clipboard tidak berisi file/gambar yang bisa ditempel. Salin gambar/file dulu (mis. dari Galeri: Bagikan → Salin, atau tekan lama gambar → Salin), lalu ketuk Tempel lagi. Teks biasa ditempel langsung ke kotak pesan.",
                    "The clipboard holds no file/image that can be pasted. Copy an image/file first (e.g. in the Gallery: Share → Copy, or long-press an image → Copy), then tap Paste again. Plain text pastes straight into the message box."
                )
                announce(message, error = true)
                return
            }
            onMediaPicked(uris)
        }

        /** Read + validate one picked/pasted file. */
        private fun readPendingMedia(
            uri: Uri,
            index: Int = 0
        ): Pair<PendingMedia?, String?> {
            var name = ""
            try {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        name = cursor.getString(0).orEmpty()
                    }
                }
                val mime = contentResolver.getType(uri)
                val out = java.io.ByteArrayOutputStream()
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException(
                        "openInputStream null"
                    )
                input.use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        if (out.size() > 25 * 1024 * 1024) break
                    }
                }
                val bytes = out.toByteArray()
                // Generic/unnamed clipboard files get a real
                // unique name (desktop pastedFileName parity);
                // a real copied file name is kept exactly.
                name = pastedFileName(
                    name, mime, downloadTimestamp(), index
                )
                val verdict = validateMediaSelection(
                    name, mime, bytes.size.toLong()
                )
                val failure = when (verdict.verdict) {
                    MediaVerdict.BAD_TYPE -> s(
                        "✗ $name: jenis file itu tidak didukung atau file kosong.",
                        "✗ $name: that file type is not supported, or the file is empty."
                    )
                    MediaVerdict.TOO_BIG_IMAGE -> s(
                        "✗ $name: gambar lebih dari 8 MB, pilih yang lebih kecil.",
                        "✗ $name: image over 8 MB, pick a smaller one."
                    )
                    MediaVerdict.TOO_BIG_VIDEO -> s(
                        "✗ $name: file lebih dari 25 MB, pilih yang lebih kecil.",
                        "✗ $name: file over 25 MB, pick a smaller one."
                    )
                    MediaVerdict.OK -> null
                }
                if (failure != null) return null to failure
                return PendingMedia(
                    uri, name, verdict.kind, verdict.mime, bytes
                ) to null
            } catch (e: Exception) {
                val shown = name.ifBlank {
                    s("file tempelan", "pasted file")
                }
                return null to s(
                    "✗ $shown tidak bisa dibaca (${e.message ?: "gagal"}). Coba pilih/tempel ulang.",
                    "✗ $shown could not be read (${e.message ?: "failed"}). Pick/paste it again."
                )
            }
        }

        /**
         * Picker/paste result (bulk): every file is read and
         * validated; good ones are appended to the attachment
         * list, bad ones are named with their reason — a bulk
         * pick never silently drops a file.
         */
        private var mediaPicking: Boolean = false

        fun onMediaPicked(uris: List<Uri>) {
            val room = currentRoom() ?: return
            if (!canAttachMedia(room)) return
            if (mediaPicking) {
                announce(
                    s(
                        "Sebentar, lampiran sebelumnya masih dibaca…",
                        "One moment, the previous attachments are still being read…"
                    )
                )
                return
            }
            mediaPicking = true
            // pendingMediaList is UI-thread confined: every
            // other read/write (render, remove, clear, send)
            // happens on the UI thread. Snapshot it here so
            // the background reader never touches the live
            // list while the UI mutates it (torn size/names,
            // ConcurrentModificationException). The caps are
            // re-checked against the live list on the UI
            // thread before anything is added, so a stale
            // snapshot cannot push past the limits either.
            val existing = pendingMediaList.toList()
            try {
                setStatus(
                    s(
                        "Membaca ${uris.size} file…",
                        "Reading ${uris.size} file(s)…"
                    )
                )
                Thread {
                    val picked = mutableListOf<PendingMedia>()
                    val failures = mutableListOf<String>()
                    try {
                        // Bulk guard: attachments live in memory
                        // until sent, so cap count + total bytes
                        // and name every refusal instead of
                        // OOM-crashing.
                        var totalBytes = existing.sumOf {
                            it.bytes.size.toLong()
                        }
                        for ((index, uri) in uris.withIndex()) {
                            if (existing.size + picked.size >= 10) {
                                failures.add(
                                    s(
                                        "✗ Batas 10 lampiran sekali kirim tercapai; file sisanya tidak ditambah. Kirim dulu, lalu lampirkan lagi.",
                                        "✗ The 10-attachment limit per send was reached; the remaining files were not added. Send first, then attach again."
                                    )
                                )
                                break
                            }
                            val (media, failure) =
                                readPendingMedia(uri, index)
                            if (media != null) {
                                if (totalBytes + media.bytes.size >
                                    75L * 1024 * 1024
                                ) {
                                    failures.add(
                                        s(
                                            "✗ ${media.name}: total lampiran akan lebih dari 75 MB; kirim yang sudah terlampir dulu.",
                                            "✗ ${media.name}: attachments would total over 75 MB; send the attached ones first."
                                        )
                                    )
                                } else {
                                    totalBytes += media.bytes.size
                                    // Same name twice in one bulk
                                    // pick is indistinguishable in
                                    // the list and in the room:
                                    // number the copy.
                                    val taken = (
                                        existing.map { it.name } +
                                            picked.map { it.name }
                                        ).toSet()
                                    val uniqueName =
                                        uniqueDownloadName(
                                            media.name
                                        ) { it in taken }
                                    picked.add(
                                        if (uniqueName == media.name) {
                                            media
                                        } else {
                                            PendingMedia(
                                                media.uri, uniqueName,
                                                media.kind, media.mime,
                                                media.bytes,
                                                media.clientId
                                            )
                                        }
                                    )
                                }
                            }
                            if (failure != null) {
                                failures.add(failure)
                            }
                        }
                    } catch (e: Exception) {
                        // One unexpected failure must not wedge
                        // mediaPicking=true forever (every later
                        // pick refused) or drop files already
                        // read: name it, keep the good ones, and
                        // let finally clear the flag.
                        failures.add(
                            s(
                                "✗ Sebagian lampiran gagal dibaca (${e.message ?: "gagal"}). Coba lampirkan lagi file yang belum masuk.",
                                "✗ Some attachments could not be read (${e.message ?: "failed"}). Attach the missing files again."
                            )
                        )
                    } finally {
                        runOnUiThread {
                            mediaPicking = false
                            if (openSlug != room.slug ||
                                overlay == null
                            ) {
                                // Picked files must never vanish
                                // silently because the user
                                // switched rooms while they were
                                // being read.
                                if (picked.isNotEmpty()) {
                                    toast(
                                        s(
                                            "✗ ${picked.size} lampiran tidak jadi ditambah karena room berganti: " +
                                                picked.joinToString(
                                                    ", "
                                                ) { it.name } +
                                                ". Lampirkan lagi di room tujuan.",
                                            "✗ ${picked.size} attachment(s) were not added because the room changed: " +
                                                picked.joinToString(
                                                    ", "
                                                ) { it.name } +
                                                ". Attach them again in the target room."
                                        )
                                    )
                                } else if (failures.isNotEmpty()) {
                                    toast(
                                        failures.joinToString("\n")
                                    )
                                }
                                return@runOnUiThread
                            }
                            // The live list may have changed
                            // while reading (remove/clear/send):
                            // re-check the caps against it here,
                            // on the UI thread, naming every
                            // refusal instead of exceeding them.
                            val accepted =
                                mutableListOf<PendingMedia>()
                            var currentBytes =
                                pendingMediaList.sumOf {
                                    it.bytes.size.toLong()
                                }
                            for (media in picked) {
                                when {
                                    pendingMediaList.size +
                                        accepted.size >= 10 ->
                                        failures.add(
                                            s(
                                                "✗ ${media.name}: batas 10 lampiran sekali kirim tercapai; kirim dulu, lalu lampirkan lagi.",
                                                "✗ ${media.name}: the 10-attachment limit per send was reached; send first, then attach again."
                                            )
                                        )
                                    currentBytes +
                                        media.bytes.size >
                                        75L * 1024 * 1024 ->
                                        failures.add(
                                            s(
                                                "✗ ${media.name}: total lampiran akan lebih dari 75 MB; kirim yang sudah terlampir dulu.",
                                                "✗ ${media.name}: attachments would total over 75 MB; send the attached ones first."
                                            )
                                        )
                                    else -> {
                                        accepted.add(media)
                                        currentBytes +=
                                            media.bytes.size
                                    }
                                }
                            }
                            pendingMediaList.addAll(accepted)
                            val parts = mutableListOf<String>()
                            if (accepted.isNotEmpty()) {
                                parts.add(
                                    s(
                                        "✓ ${accepted.size} lampiran siap: " +
                                            accepted.joinToString(
                                                ", "
                                            ) {
                                                "${it.name} (${formatMediaBytes(it.bytes.size.toLong())})"
                                            } +
                                            ". Tulis caption di kotak " +
                                            "pesan (boleh kosong), lalu " +
                                            "ketuk Kirim lampiran.",
                                        "✓ ${accepted.size} attachment(s) " +
                                            "ready: " +
                                            accepted.joinToString(
                                                ", "
                                            ) {
                                                "${it.name} (${formatMediaBytes(it.bytes.size.toLong())})"
                                            } +
                                            ". Write a caption in the " +
                                            "message box (optional), then " +
                                            "tap Send attachments."
                                    )
                                )
                            }
                            parts.addAll(failures)
                            setStatus(
                                parts.joinToString("\n"),
                                error = failures.isNotEmpty()
                            )
                            if (accepted.isNotEmpty()) render()
                        }
                    }
                }.start()
            } catch (e: Exception) {
                // Status/thread-start failure before the reader
                // owns the flag: clear it here or no attachment
                // could ever be picked again in this room.
                mediaPicking = false
                announce(
                    s(
                        "✗ Lampiran gagal dibaca (${e.message ?: "gagal"}). Coba lampirkan lagi.",
                        "✗ Attachments could not be read (${e.message ?: "failed"}). Attach them again."
                    ),
                    error = true
                )
            }
        }

        /** Upload one attachment; returns failure text or null. */
        private fun uploadPendingMedia(
            room: SavedRoom,
            pending: PendingMedia,
            caption: String,
            index: Int,
            total: Int
        ): String? {
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            fun progress(percent: Int) {
                val text = s(
                    "Mengunggah ${index + 1}/$total: " +
                        "${pending.name}… $percent%",
                    "Uploading ${index + 1}/$total: " +
                        "${pending.name}… $percent%"
                )
                runOnUiThread {
                    mediaProgress = text
                    mediaProgressView?.text = text
                    setStatus(text)
                }
            }
            // One begin -> chunk* -> finish attempt. Returns
            // (failure text or null, retryable). Re-beginning with
            // the same clientId is idempotent (duplicate if finish
            // committed but its response was lost, resume at
            // next_seq if a statement timeout rolled it back), so
            // transient failures retry below instead of stranding
            // a bulk queue on manual resend.
            fun attemptOnce(): Pair<String?, Boolean> {
                progress(0)
                return try {
                    val beginBody = authBody(room)
                        .put("p_kind", pending.kind)
                        .put("p_mime", pending.mime)
                        .put("p_file_name", pending.name)
                        .put("p_size", pending.bytes.size)
                        .put("p_sha256", sha256Hex(pending.bytes))
                        .put("p_caption", caption)
                        .put("p_client_id", pending.clientId)
                        .toString()
                    val (beginCode, beginRaw) = postRpcRaw(
                        base, anon, "roomchat_media_begin", beginBody
                    )
                    if (beginCode !in 200..299) {
                        return rpcErrorMessage(beginCode, beginRaw) to
                            isRetryableMediaRpc(beginCode, beginRaw)
                    }
                    val begin = JSONObject(beginRaw)
                    if (!begin.optBoolean("duplicate", false)) {
                        val uploadId = begin.optString("upload_id")
                        val chunks = (pending.bytes.size +
                            MEDIA_CHUNK_BYTES - 1) / MEDIA_CHUNK_BYTES
                        var seq = begin.optInt("next_seq", 0)
                        progress(seq * 100 / chunks)
                        while (seq < chunks) {
                            val from = seq * MEDIA_CHUNK_BYTES
                            val to = minOf(
                                pending.bytes.size,
                                from + MEDIA_CHUNK_BYTES
                            )
                            val chunkBody = authBody(room)
                                .put("p_upload_id", uploadId)
                                .put("p_seq", seq)
                                .put(
                                    "p_data_b64",
                                    Base64.encodeToString(
                                        pending.bytes.copyOfRange(from, to),
                                        Base64.NO_WRAP
                                    )
                                )
                                .toString()
                            val (code, raw) = postRpcRaw(
                                base, anon,
                                "roomchat_media_chunk", chunkBody
                            )
                            if (code !in 200..299) {
                                return rpcErrorMessage(code, raw) to
                                    isRetryableMediaRpc(code, raw)
                            }
                            seq += 1
                            progress(seq * 100 / chunks)
                        }
                        val finishBody = authBody(room)
                            .put("p_upload_id", uploadId)
                            .toString()
                        val (code, raw) = postRpcRaw(
                            base, anon,
                            "roomchat_media_finish", finishBody
                        )
                        if (code !in 200..299) {
                            return rpcErrorMessage(code, raw) to
                                isRetryableMediaRpc(code, raw)
                        }
                    }
                    null to false
                } catch (e: Exception) {
                    // Network failure retries via re-begin, except
                    // the fail-closed VPN block: retrying cannot
                    // help and must never look like progress.
                    val retryable = e is java.io.IOException &&
                        !(e.message ?: "").contains("VPN blocked")
                    s(
                        "✗ ${pending.name}: tidak bisa menghubungi Supabase (${e.message ?: "jaringan gagal"}). Lampiran tetap terlampir; coba Kirim lagi (unggahan dilanjutkan, tidak diulang dari nol).",
                        "✗ ${pending.name}: could not reach Supabase (${e.message ?: "network failed"}). The attachment stays attached; tap Send again (the upload resumes, it does not restart)."
                    ) to retryable
                }
            }
            var attempt = 0
            while (true) {
                attempt += 1
                val (failure, retryable) = attemptOnce()
                if (failure == null || !retryable || attempt >= 3) {
                    return failure
                }
                try {
                    Thread.sleep(attempt * 1000L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return failure
                }
            }
        }

        /** Attach/paste gate: observer and closed rooms explain
         *  themselves at tap time, before any file is picked. */
        private fun canAttachMedia(room: SavedRoom): Boolean {
            if (room.closed) {
                announce(
                    s(
                        "✗ Room sedang ditutup, lampiran tidak bisa dikirim sampai pemilik membuka lagi.",
                        "✗ The room is closed, attachments cannot be sent until the owner reopens it."
                    ),
                    error = true
                )
                return false
            }
            if (room.myRole == "observer") {
                announce(
                    s(
                        "✗ Kamu pengamat di room ini: bisa membaca, tidak bisa kirim lampiran.",
                        "✗ You are an observer in this room: you can read, but not send attachments."
                    ),
                    error = true
                )
                return false
            }
            return true
        }

        private fun sendMedia(room: SavedRoom) {
            captureDrafts()
            if (replyToId > 0L) {
                setStatus(
                    s(
                        "Balasan berkutipan belum bisa membawa file. Batalkan balasan atau hapus lampirannya, lalu kirim.",
                        "A quoted reply cannot carry a file yet. Cancel the reply or remove the attachments, then send."
                    ),
                    error = true
                )
                return
            }
            if (pendingMediaList.isEmpty()) {
                setStatus(
                    s(
                        "Pilih file dulu lewat tombol Lampirkan, atau tempel dari clipboard.",
                        "Pick files first with the Attach button, or paste from the clipboard."
                    ),
                    error = true
                )
                return
            }
            if (room.closed) {
                setStatus(
                    s(
                        "✗ Room sedang ditutup, media tidak bisa dikirim sampai pemilik membuka lagi.",
                        "✗ The room is closed, media cannot be sent until the owner reopens it."
                    ),
                    error = true
                )
                return
            }
            if (room.myRole == "observer") {
                setStatus(
                    s(
                        "✗ Kamu pengamat di room ini: bisa membaca, tidak bisa kirim media.",
                        "✗ You are an observer in this room: you can read, but not send media."
                    ),
                    error = true
                )
                return
            }
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            if (base.isEmpty() || anon.isEmpty() ||
                room.myName.isBlank() || room.myToken.isBlank()
            ) {
                setStatus(
                    s(
                        "✗ Room ini belum lengkap (Supabase/nama/token). Muat ulang room dulu.",
                        "✗ This room is not fully set up (Supabase/name/token). Reload the room first."
                    ),
                    error = true
                )
                return
            }
            if (!beginBusy()) return
            val caption = room.draft.trim()
            val queue = pendingMediaList.toList()
            Thread {
                val sent = mutableListOf<PendingMedia>()
                val failures = mutableListOf<String>()
                for ((index, pending) in queue.withIndex()) {
                    val failure = uploadPendingMedia(
                        room, pending,
                        if (index == 0) caption else "",
                        index, queue.size
                    )
                    if (failure == null) {
                        sent.add(pending)
                    } else {
                        failures.add(
                            "✗ ${pending.name}: $failure"
                        )
                    }
                }
                runOnUiThread {
                    endBusy()
                    // Sent files leave the list; failed ones stay
                    // attached for a retry (same client_id resumes
                    // or dedupes on the server).
                    pendingMediaList.removeAll(sent.toSet())
                    val captionSent = sent.contains(queue.first())
                    if (captionSent &&
                        room.draft.trim() == caption
                    ) {
                        // Text typed during the upload is a new
                        // draft, not the sent caption.
                        room.draft = ""
                        if (openSlug == room.slug) {
                            messageField?.setText("")
                        }
                        persistAll()
                    }
                    if (failures.isEmpty()) {
                        mediaProgress = ""
                        announce(
                            s(
                                "✓ ${sent.size} lampiran terkirim ke room: " +
                                    sent.joinToString(", ") { it.name },
                                "✓ ${sent.size} attachment(s) sent to the room: " +
                                    sent.joinToString(", ") { it.name }
                            )
                        )
                    } else {
                        val summary = s(
                            "${sent.size} dari ${queue.size} lampiran terkirim. Yang gagal tetap terlampir di bawah, coba Kirim lagi:",
                            "${sent.size} of ${queue.size} attachment(s) sent. The failed ones stay attached below; tap Send again:"
                        )
                        mediaProgress =
                            summary + "\n" + failures.joinToString("\n")
                        announce(mediaProgress, error = true)
                    }
                    if (openSlug == room.slug && overlay != null) {
                        render()
                        refreshDetail(
                            room, silent = true, initial = false
                        )
                    }
                }
            }.start()
        }

        private fun mediaCacheFile(meta: RoomMediaMeta): File {
            val dir = File(cacheDir, "roomchat-media")
            dir.mkdirs()
            val ext = meta.name.substringAfterLast('.', "")
                .lowercase(Locale.US)
                .takeIf { it.matches(Regex("[a-z0-9]{1,10}")) }
                ?: "bin"
            // Server id never becomes a path: hash it.
            return File(dir, sha256Hex(meta.id.toByteArray(Charsets.UTF_8)).take(32) + ".$ext")
        }

        /** Sampled decode so a huge image never OOMs the card. */
        private fun decodeSampledBitmap(
            file: File?,
            bytes: ByteArray?,
            maxDim: Int
        ): android.graphics.Bitmap? {
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            if (file != null) {
                BitmapFactory.decodeFile(file.absolutePath, bounds)
            } else if (bytes != null) {
                BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size, bounds
                )
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null
            }
            var sample = 1
            while (bounds.outWidth / sample > maxDim ||
                bounds.outHeight / sample > maxDim
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            return if (file != null) {
                BitmapFactory.decodeFile(file.absolutePath, options)
            } else {
                BitmapFactory.decodeByteArray(
                    bytes!!, 0, bytes.size, options
                )
            }
        }

        /** Bounded text read: never load a 25 MB file to show 2 KB. */
        private fun readTextPreview(
            file: File,
            maxBytes: Int
        ): Pair<String, Boolean> = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(maxBytes + 1)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(
                        buffer, count, buffer.size - count
                    )
                    if (read < 0) break
                    count += read
                }
                String(
                    buffer, 0, minOf(count, maxBytes),
                    Charsets.UTF_8
                ) to (count > maxBytes)
            }
        } catch (_: Exception) {
            "" to false
        }

        /**
         * Play/pause for voice notes and audio attachments.
         * The player is released when the card leaves the window
         * (room switch, re-render) so audio never plays on
         * invisibly.
         */
        private fun audioPlayerButton(
            name: String,
            file: File?,
            uri: Uri?
        ): Button {
            var player: android.media.MediaPlayer? = null
            lateinit var button: Button
            fun resetLabel() {
                button.text = s("▶ Putar $name", "▶ Play $name")
            }
            // After any error the player sits in MediaPlayer's
            // Error state, where start()/isPlaying throw
            // IllegalStateException forever: release it and drop
            // the reference so the next tap builds a fresh
            // player instead of re-announcing the same failure
            // on a dead one.
            fun resetPlayer() {
                try {
                    player?.release()
                } catch (_: Exception) {
                    // Already released.
                }
                player = null
                resetLabel()
            }
            button = fullButton("") {
                try {
                    val current = player
                    if (current != null && current.isPlaying) {
                        current.pause()
                        button.text = s(
                            "▶ Lanjut putar $name",
                            "▶ Resume $name"
                        )
                        return@fullButton
                    }
                    if (current == null) {
                        // Assign before prepare(): if prepare()
                        // throws, the catch below must be able to
                        // release this instance instead of leaking
                        // a half-initialised player.
                        val created = android.media.MediaPlayer()
                        player = created
                        created.apply {
                            if (file != null) {
                                setDataSource(file.absolutePath)
                            } else if (uri != null) {
                                setDataSource(
                                    this@MainActivity, uri
                                )
                            }
                            setOnCompletionListener {
                                resetLabel()
                            }
                            setOnErrorListener { _, _, _ ->
                                resetPlayer()
                                announce(
                                    s(
                                        "✗ $name tidak bisa diputar di HP ini. Buka di aplikasi lain atau simpan filenya.",
                                        "✗ $name cannot be played on this phone. Open it in another app or save the file."
                                    ),
                                    error = true
                                )
                                true
                            }
                            prepare()
                        }
                    }
                    player?.start()
                    button.text = s("⏸ Jeda $name", "⏸ Pause $name")
                } catch (e: Exception) {
                    resetPlayer()
                    announce(
                        s(
                            "✗ $name tidak bisa diputar di HP ini (${e.message ?: "format tidak didukung"}). Buka di aplikasi lain atau simpan filenya.",
                            "✗ $name cannot be played on this phone (${e.message ?: "unsupported format"}). Open it in another app or save the file."
                        ),
                        error = true
                    )
                }
            }
            resetLabel()
            button.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) =
                        Unit

                    override fun onViewDetachedFromWindow(v: View) {
                        resetPlayer()
                    }
                }
            )
            return button
        }

        private fun openMediaExternal(
            meta: RoomMediaMeta,
            file: File
        ) {
            try {
                val uri = androidx.core.content.FileProvider
                    .getUriForFile(
                        this@MainActivity,
                        "$packageName.fileprovider", file
                    )
                startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(
                            uri,
                            effectiveMediaMime(meta.mime, meta.name)
                        )
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                )
            } catch (e: Exception) {
                announce(
                    s(
                        "✗ Tidak ada aplikasi untuk membuka ${meta.name} di HP ini.",
                        "✗ No app on this phone can open ${meta.name}."
                    ),
                    error = true
                )
            }
        }

        /**
         * Download = pick where it goes (SAF CreateDocument
         * popup, desktop save-dialog parity). Bytes are already
         * fetched+verified in the preview cache, so the picker
         * is the only step left: cancel saves nothing, success
         * toasts the ACTUAL chosen name + chosen folder (see
         * onAttachmentSaveResult). Never a silent write to the
         * download folder the user did not choose.
         */
        private fun chooseAttachmentSaveLocation(
            meta: RoomMediaMeta,
            file: File
        ) {
            if (pendingAttachmentPath.isNotEmpty()) {
                toast(
                    s(
                        "Pemilih lokasi untuk $pendingAttachmentName masih terbuka. Selesaikan atau batalkan dulu.",
                        "The location picker for $pendingAttachmentName is still open. Finish or cancel it first."
                    )
                )
                return
            }
            if (!file.exists() || file.length() <= 0) {
                announce(
                    s(
                        "✗ ${meta.name} belum terunduh utuh, jadi belum bisa disimpan. Ketuk Unduh lagi.",
                        "✗ ${meta.name} has not downloaded fully yet, so it cannot be saved. Tap Download again."
                    ),
                    error = true
                )
                return
            }
            pendingAttachmentName = meta.name
            pendingAttachmentPath = file.absolutePath
            pendingAttachmentMime =
                effectiveMediaMime(meta.mime, meta.name)
            persistPendingAttachmentSave()
            try {
                roomAttachmentSaveLauncher.launch(
                    safeDownloadFileName(meta.name)
                )
            } catch (e: Exception) {
                clearPendingAttachmentSave()
                announce(
                    s(
                        "✗ Pemilih lokasi tidak bisa dibuka di HP ini — ${meta.name} tidak disimpan.",
                        "✗ The location picker cannot be opened on this phone — ${meta.name} was not saved."
                    ),
                    error = true
                )
            }
        }

        /**
         * Attachment viewer popup (desktop parity): tap a card
         * preview or its View button for a big image / player /
         * full text, with Save and Open-in-another-app right
         * there. File kinds get an honest icon + meta, never a
         * dead frame.
         */
        private fun showMediaViewer(
            meta: RoomMediaMeta,
            file: File
        ) {
            val plan = mediaRenderPlan(meta.kind, meta.mime, meta.name)
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            box.addView(
                wrapLabel(
                    "${meta.name} · " + if (meta.size > 0) {
                        formatMediaBytes(meta.size)
                    } else {
                        s(
                            "ukuran tidak diketahui",
                            "unknown size"
                        )
                    },
                    color = ink
                )
            )
            when (plan) {
                MediaRenderPlan.IMAGE -> {
                    val bitmap = decodeSampledBitmap(
                        file, null, 2048
                    )
                    if (bitmap != null) {
                        box.addView(
                            ImageView(this@MainActivity).apply {
                                setImageBitmap(bitmap)
                                adjustViewBounds = true
                                maxHeight =
                                    (resources.displayMetrics
                                        .heightPixels * 0.62f).toInt()
                                scaleType =
                                    ImageView.ScaleType.FIT_CENTER
                                contentDescription = meta.name
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams
                                            .MATCH_PARENT,
                                        ViewGroup.LayoutParams
                                            .WRAP_CONTENT
                                    )
                            }
                        )
                    } else {
                        box.addView(
                            wrapLabel(
                                s(
                                    "🖼 Pratinjau gambar tidak bisa ditampilkan di HP ini. Buka di aplikasi lain di bawah.",
                                    "🖼 The image preview cannot be shown on this phone. Open it in another app below."
                                ),
                                color = ink
                            )
                        )
                    }
                }
                MediaRenderPlan.VIDEO -> {
                    val errorLabel = wrapLabel(
                        s(
                            "🎬 Video tidak bisa diputar di HP ini. Buka di aplikasi lain di bawah.",
                            "🎬 This video cannot be played on this phone. Open it in another app below."
                        ),
                        color = danger
                    ).apply { visibility = View.GONE }
                    val video = VideoView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(320)
                        )
                        setVideoPath(file.absolutePath)
                        val controller =
                            MediaController(this@MainActivity)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        setOnErrorListener { _, _, _ ->
                            visibility = View.GONE
                            errorLabel.visibility = View.VISIBLE
                            true
                        }
                        seekTo(1)
                    }
                    box.addView(video)
                    box.addView(errorLabel)
                }
                MediaRenderPlan.AUDIO -> {
                    box.addView(
                        wrapLabel("🎙 ${meta.name}", color = ink)
                    )
                    box.addView(
                        audioPlayerButton(meta.name, file, null)
                    )
                }
                MediaRenderPlan.TEXT -> {
                    val (text, truncated) = readTextPreview(
                        file, 256 * 1024
                    )
                    box.addView(
                        wrapLabel(
                            text.ifBlank { "📄 ${meta.name}" },
                            color = ink
                        ).apply { setTextIsSelectable(true) }
                    )
                    if (truncated) {
                        box.addView(
                            wrapLabel(
                                s(
                                    "… (dipotong di sini; simpan file untuk isi lengkapnya)",
                                    "… (cut off here; save the file for the full contents)"
                                )
                            )
                        )
                    }
                }
                MediaRenderPlan.FILE -> {
                    box.addView(
                        wrapLabel(
                            if (meta.name.lowercase(Locale.US)
                                    .endsWith(".pdf")
                            ) {
                                "📕 ${meta.name}"
                            } else {
                                "📎 ${meta.name}"
                            },
                            size = 20f, color = ink
                        )
                    )
                    box.addView(
                        wrapLabel(
                            s(
                                "Jenis file ini tidak punya pratinjau di dalam aplikasi. Simpan, atau buka di aplikasi lain.",
                                "This file type has no in-app preview. Save it, or open it in another app."
                            )
                        )
                    )
                }
            }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(meta.name)
                .setView(
                    ScrollView(this@MainActivity).apply {
                        addView(box)
                    }
                )
                .setPositiveButton(
                    s(
                        "Unduh — pilih lokasi",
                        "Download — choose location"
                    )
                ) { _, _ ->
                    chooseAttachmentSaveLocation(meta, file)
                }
                .setNeutralButton(
                    s("Buka di aplikasi lain", "Open in another app")
                ) { _, _ -> openMediaExternal(meta, file) }
                .setNegativeButton(s("Tutup", "Close"), null)
                .create()
            dialog.show()
            enlargeDialog(dialog)
        }

        /** Viewer for a not-yet-sent attachment (bytes in memory). */
        private fun showPendingViewer(pending: PendingMedia) {
            val plan = mediaRenderPlan(
                pending.kind, pending.mime, pending.name
            )
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            box.addView(
                wrapLabel(
                    "${pending.name} · " +
                        formatMediaBytes(
                            pending.bytes.size.toLong()
                        ) + s(
                            " · belum terkirim",
                            " · not sent yet"
                        ),
                    color = ink
                )
            )
            when (plan) {
                MediaRenderPlan.IMAGE -> {
                    val bitmap = decodeSampledBitmap(
                        null, pending.bytes, 2048
                    )
                    if (bitmap != null) {
                        box.addView(
                            ImageView(this@MainActivity).apply {
                                setImageBitmap(bitmap)
                                adjustViewBounds = true
                                maxHeight =
                                    (resources.displayMetrics
                                        .heightPixels * 0.62f).toInt()
                                scaleType =
                                    ImageView.ScaleType.FIT_CENTER
                                contentDescription = pending.name
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams
                                            .MATCH_PARENT,
                                        ViewGroup.LayoutParams
                                            .WRAP_CONTENT
                                    )
                            }
                        )
                    } else {
                        box.addView(
                            wrapLabel(
                                s(
                                    "🖼 Pratinjau gambar tidak bisa ditampilkan di HP ini.",
                                    "🖼 The image preview cannot be shown on this phone."
                                ),
                                color = ink
                            )
                        )
                    }
                }
                MediaRenderPlan.VIDEO -> {
                    val errorLabel = wrapLabel(
                        s(
                            "🎬 Video tidak bisa diputar di HP ini.",
                            "🎬 This video cannot be played on this phone."
                        ),
                        color = danger
                    ).apply { visibility = View.GONE }
                    val video = VideoView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(320)
                        )
                        setVideoURI(pending.uri)
                        val controller =
                            MediaController(this@MainActivity)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        setOnErrorListener { _, _, _ ->
                            visibility = View.GONE
                            errorLabel.visibility = View.VISIBLE
                            true
                        }
                        seekTo(1)
                    }
                    box.addView(video)
                    box.addView(errorLabel)
                }
                MediaRenderPlan.AUDIO -> {
                    box.addView(
                        wrapLabel("🎙 ${pending.name}", color = ink)
                    )
                    box.addView(
                        audioPlayerButton(
                            pending.name, null, pending.uri
                        )
                    )
                }
                MediaRenderPlan.TEXT -> {
                    val text = String(
                        pending.bytes.copyOf(
                            minOf(pending.bytes.size, 256 * 1024)
                        ),
                        Charsets.UTF_8
                    )
                    box.addView(
                        wrapLabel(
                            text.ifBlank { "📄 ${pending.name}" },
                            color = ink
                        ).apply { setTextIsSelectable(true) }
                    )
                    if (pending.bytes.size > 256 * 1024) {
                        box.addView(
                            wrapLabel(
                                s(
                                    "… (dipotong di sini)",
                                    "… (cut off here)"
                                )
                            )
                        )
                    }
                }
                MediaRenderPlan.FILE -> {
                    box.addView(
                        wrapLabel(
                            "📎 ${pending.name}",
                            size = 20f, color = ink
                        )
                    )
                    box.addView(
                        wrapLabel(
                            s(
                                "Jenis file ini tidak punya pratinjau di dalam aplikasi.",
                                "This file type has no in-app preview."
                            )
                        )
                    )
                }
            }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(pending.name)
                .setView(
                    ScrollView(this@MainActivity).apply {
                        addView(box)
                    }
                )
                .setNegativeButton(s("Tutup", "Close"), null)
                .create()
            dialog.show()
            enlargeDialog(dialog)
        }

        private fun showMediaFile(
            meta: RoomMediaMeta,
            file: File,
            container: LinearLayout
        ) {
            container.removeAllViews()
            // Plan by kind/mime/extension: a PNG uploaded as a
            // generic "file" (octet-stream) previews as an
            // image here, not a broken/file icon.
            val plan = mediaRenderPlan(meta.kind, meta.mime, meta.name)
            when (plan) {
                MediaRenderPlan.VIDEO -> {
                    val errorLabel = wrapLabel(
                        s(
                            "🎬 ${meta.name} tidak bisa diputar di HP ini. Buka di aplikasi lain di bawah.",
                            "🎬 ${meta.name} cannot be played on this phone. Open it in another app below."
                        ),
                        color = danger
                    ).apply { visibility = View.GONE }
                    val video = VideoView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(240)
                        ).apply { topMargin = dp(6) }
                        setVideoPath(file.absolutePath)
                        val controller =
                            MediaController(this@MainActivity)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        // No system "can't play" dialog over the
                        // room: say it in the card, keep Open/Save.
                        setOnErrorListener { _, _, _ ->
                            visibility = View.GONE
                            errorLabel.visibility = View.VISIBLE
                            true
                        }
                        seekTo(1)
                    }
                    container.addView(video)
                    container.addView(errorLabel)
                }
                MediaRenderPlan.IMAGE -> {
                    val bitmap = decodeSampledBitmap(file, null, 1024)
                    if (bitmap != null) {
                        container.addView(
                            ImageView(this@MainActivity).apply {
                                setImageBitmap(bitmap)
                                adjustViewBounds = true
                                maxHeight = dp(360)
                                scaleType =
                                    ImageView.ScaleType.FIT_CENTER
                                contentDescription = s(
                                    "${meta.name}. Ketuk untuk lihat besar.",
                                    "${meta.name}. Tap to view large."
                                )
                                isClickable = true
                                isFocusable = true
                                setOnClickListener {
                                    showMediaViewer(meta, file)
                                }
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams
                                            .MATCH_PARENT,
                                        ViewGroup.LayoutParams
                                            .WRAP_CONTENT
                                    ).apply { topMargin = dp(6) }
                            }
                        )
                    } else {
                        // Decode failed: say so and keep the open
                        // button below — never an empty/broken
                        // preview with no explanation.
                        container.addView(
                            wrapLabel(
                                s(
                                    "🖼 ${meta.name} — pratinjau gambar tidak bisa ditampilkan di HP ini. Buka di aplikasi lain di bawah.",
                                    "🖼 ${meta.name} — the image preview cannot be shown on this phone. Open it in another app below."
                                ),
                                color = ink
                            )
                        )
                    }
                }
                MediaRenderPlan.AUDIO -> {
                    container.addView(
                        wrapLabel(
                            "🎙 ${meta.name}", color = ink
                        ).apply {
                            isClickable = true
                            isFocusable = true
                            contentDescription = s(
                                "Ketuk untuk pratinjau ${meta.name}",
                                "Tap to preview ${meta.name}"
                            )
                            setOnClickListener {
                                showMediaViewer(meta, file)
                            }
                        }
                    )
                    container.addView(
                        audioPlayerButton(meta.name, file, null)
                    )
                }
                MediaRenderPlan.TEXT -> {
                    val (preview, truncated) = readTextPreview(
                        file, 2000
                    )
                    container.addView(
                        wrapLabel(
                            if (preview.isBlank()) {
                                "📄 ${meta.name}"
                            } else {
                                preview
                            },
                            color = ink
                        ).apply {
                            setTextIsSelectable(true)
                            isClickable = true
                            setOnClickListener {
                                showMediaViewer(meta, file)
                            }
                        }
                    )
                    if (truncated) {
                        container.addView(
                            wrapLabel(
                                s(
                                    "… (pratinjau dipotong; ketuk teks atau Lihat untuk isi lebih lengkap)",
                                    "… (preview cut off; tap the text or View for more)"
                                )
                            )
                        )
                    }
                }
                MediaRenderPlan.FILE -> {
                    container.addView(
                        wrapLabel(
                            if (meta.name.lowercase(Locale.US)
                                    .endsWith(".pdf")
                            ) {
                                "📕 ${meta.name}"
                            } else {
                                "📎 ${meta.name}"
                            },
                            color = ink
                        ).apply {
                            isClickable = true
                            isFocusable = true
                            contentDescription = s(
                                "Ketuk untuk pratinjau ${meta.name}",
                                "Tap to preview ${meta.name}"
                            )
                            setOnClickListener {
                                showMediaViewer(meta, file)
                            }
                        }
                    )
                }
            }
            // View popup first (desktop parity), then Open in
            // another app, then Download via the location
            // picker — the preview cache alone is not a download.
            container.addView(
                fullButton(
                    s(
                        "Lihat ${meta.name}",
                        "View ${meta.name}"
                    )
                ) { showMediaViewer(meta, file) }
            )
            container.addView(
                fullButton(
                    s(
                        "Buka ${meta.name} di aplikasi lain",
                        "Open ${meta.name} in another app"
                    )
                ) { openMediaExternal(meta, file) }
            )
            container.addView(
                fullButton(
                    s(
                        "Simpan ${meta.name} ke folder pilihan…",
                        "Download ${meta.name} to a folder you choose…"
                    )
                ) { chooseAttachmentSaveLocation(meta, file) }
            )
        }

        /**
         * Fetch attachment bytes into the preview cache, then
         * show the card. With [saveAfter] (the Download button)
         * the location picker opens right after the verified
         * fetch — "Unduh" must never mean "quietly cached, tap
         * Save again", and cancelling the picker saves nothing.
         * Fetching goes through postRpcRaw, which refuses while
         * the VPN route is blocked (fail-closed).
         */
        private fun downloadAndShowMedia(
            room: SavedRoom,
            meta: RoomMediaMeta,
            container: LinearLayout,
            saveAfter: Boolean = false
        ) {
            if (meta.id.isEmpty()) {
                container.removeAllViews()
                container.addView(
                    wrapLabel(
                        s(
                            "📎 ${meta.name} — lampiran ini tidak bisa diunduh (id-nya hilang dari data server). Minta pengirim mengirim ulang.",
                            "📎 ${meta.name} — this attachment cannot be downloaded (its id is missing from the server data). Ask the sender to send it again."
                        ),
                        color = danger
                    )
                )
                return
            }
            if (!mediaDownloading.add(meta.id)) {
                // Another container is fetching it: wait for the
                // cache instead of leaving this card stuck on
                // "Memuat media…" forever. The cache file is
                // only written after size/sha verification, so a
                // size match is enough here — re-hashing up to
                // 25 MB on the UI thread froze the room.
                Thread {
                    var waited = 0
                    while (mediaDownloading.contains(meta.id) && waited < 120) {
                        Thread.sleep(500); waited++
                    }
                    val cached = mediaCacheFile(meta)
                    runOnUiThread {
                        if (!container.isAttachedToWindow &&
                            !saveAfter
                        ) {
                            return@runOnUiThread
                        }
                        if (cached.exists() && cached.length() > 0 &&
                            (meta.size <= 0 ||
                                cached.length() == meta.size)
                        ) {
                            showMediaFile(meta, cached, container)
                            if (saveAfter) {
                                chooseAttachmentSaveLocation(
                                    meta, cached
                                )
                            }
                        } else {
                            downloadAndShowMedia(
                                room, meta, container, saveAfter
                            )
                        }
                    }
                }.start()
                return
            }
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            Thread {
                var failure: String? = null
                val target = mediaCacheFile(meta)
                try {
                    // Size may be unknown on old/agent rows: the
                    // first chunk answer carries chunks+size, so
                    // learn it there instead of fetching zero
                    // chunks and calling the file empty.
                    var chunks = if (meta.size > 0) {
                        ((meta.size + MEDIA_CHUNK_BYTES - 1) /
                            MEDIA_CHUNK_BYTES).toInt()
                    } else {
                        1
                    }
                    var expected = meta.size
                    val part = File(target.absolutePath + ".part")
                    part.outputStream().use { out ->
                        var seq = 0
                        while (seq < chunks) {
                            val body = authBody(room)
                                .put("p_media_id", meta.id)
                                .put("p_seq", seq)
                                .toString()
                            val (code, raw) = postRpcRaw(
                                base, anon,
                                "roomchat_media_get_chunk", body
                            )
                            if (code !in 200..299) {
                                failure = rpcErrorMessage(code, raw)
                                break
                            }
                            val json = JSONObject(raw)
                            if (seq == 0) {
                                val serverChunks =
                                    json.optInt("chunks", 0)
                                val serverSize =
                                    json.optLong("size", 0L)
                                if (serverChunks > 0) {
                                    chunks = serverChunks
                                }
                                if (serverSize > 0) {
                                    expected = serverSize
                                }
                                if (chunks > 50 ||
                                    expected > 25L * 1024 * 1024
                                ) {
                                    failure = s(
                                        "✗ ${meta.name} lebih besar dari batas lampiran 25 MB, tidak diunduh.",
                                        "✗ ${meta.name} is larger than the 25 MB attachment limit and was not downloaded."
                                    )
                                    break
                                }
                            }
                            val data = Base64.decode(
                                json.optString("data_b64"),
                                Base64.DEFAULT
                            )
                            out.write(data)
                            seq++
                        }
                    }
                    if (failure == null) {
                        val length = part.length()
                        val shaOk = meta.sha256.isEmpty() ||
                            part.inputStream().use {
                                sha256Hex(it)
                            } == meta.sha256
                        if (length <= 0 ||
                            (expected > 0 && length != expected) ||
                            !shaOk
                        ) {
                            part.delete()
                            failure = s(
                                "✗ ${meta.name} gagal diverifikasi (ukuran/sha256 tidak cocok), tidak ditampilkan dan tidak tersimpan.",
                                "✗ ${meta.name} failed verification (size/sha256 mismatch); it was not shown or saved."
                            )
                        } else {
                            if (target.exists()) target.delete()
                            if (!part.renameTo(target)) {
                                failure = s(
                                    "✗ ${meta.name} gagal disimpan ke cache aplikasi.",
                                    "✗ ${meta.name} could not be saved to the app cache."
                                )
                            }
                        }
                    } else {
                        part.delete()
                    }
                } catch (e: Exception) {
                    failure = if (
                        this@MainActivity.vpnState.blocked
                    ) {
                        s(
                            "✗ ${meta.name} ditahan dan tidak tersimpan: VPN belum terbukti tersambung (fail-closed). Sambungkan VPN, lalu coba lagi.",
                            "✗ ${meta.name} was held and not saved: the VPN is not proven connected yet (fail-closed). Connect the VPN, then try again."
                        )
                    } else {
                        s(
                            "✗ ${meta.name} gagal dimuat (${e.message ?: "jaringan gagal"}), tidak tersimpan.",
                            "✗ ${meta.name} could not be loaded (${e.message ?: "network failed"}) and was not saved."
                        )
                    }
                }
                val failText = failure
                runOnUiThread {
                    mediaDownloading.remove(meta.id)
                    if (!container.isAttachedToWindow && !saveAfter) {
                        return@runOnUiThread
                    }
                    // A tapped Download whose card left the
                    // window mid-fetch still completes honestly:
                    // failure announces, success opens the
                    // location picker — never silent nothing.
                    if (failText != null) {
                        if (saveAfter) {
                            // A tapped Download that fails is
                            // announced like any download:
                            // toast + notification, name +
                            // intended folder.
                            announce(failText, error = true)
                            val mime = effectiveMediaMime(
                                meta.mime, meta.name
                            )
                            EventNotifications
                                .notifyDownloadFailed(
                                    this@MainActivity, store,
                                    downloadDisplayLabel(
                                        meta.name, mime
                                    ),
                                    s(
                                        "folder yang kamu pilih",
                                        "the folder you chose"
                                    ),
                                    failText
                                )
                        }
                        container.removeAllViews()
                        container.addView(
                            wrapLabel(failText, color = danger)
                        )
                        container.addView(
                            fullButton(s("Coba lagi", "Try again")) {
                                container.removeAllViews()
                                container.addView(
                                    wrapLabel(
                                        s(
                                            "Memuat media… ${meta.name}",
                                            "Loading media… ${meta.name}"
                                        )
                                    )
                                )
                                downloadAndShowMedia(
                                    room, meta, container, saveAfter
                                )
                            }
                        )
                    } else {
                        showMediaFile(meta, target, container)
                        if (saveAfter) {
                            chooseAttachmentSaveLocation(
                                meta, target
                            )
                        }
                    }
                }
            }.start()
        }

        private fun renderMediaInCard(
            room: SavedRoom,
            meta: RoomMediaMeta,
            card: LinearLayout
        ) {
            val header = wrapLabel(
                "${meta.name} · " + if (meta.size > 0) {
                    formatMediaBytes(meta.size)
                } else {
                    s(
                        "ukuran tidak diketahui",
                        "unknown size"
                    )
                },
                color = ink
            )
            card.addView(header)
            val container = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(container)
            val plan = mediaRenderPlan(meta.kind, meta.mime, meta.name)
            if (meta.id.isEmpty()) {
                // Card always renders (desktop parity); only the
                // download is honestly impossible.
                container.addView(
                    wrapLabel(
                        s(
                            "📎 Lampiran ini tidak bisa diunduh (id-nya hilang dari data server). Minta pengirim mengirim ulang.",
                            "📎 This attachment cannot be downloaded (its id is missing from the server data). Ask the sender to send it again."
                        ),
                        color = danger
                    )
                )
                return
            }
            val file = mediaCacheFile(meta)
            // Live card: the header itself is the preview tap
            // target (desktop card parity), alongside the
            // explicit View/Download buttons below. Cached ->
            // viewer popup; generic file not fetched yet ->
            // fetch for preview only (saving stays the Unduh
            // button's job, with its location picker).
            val cachedNow = file.exists() && file.length() > 0 &&
                (meta.size <= 0 || file.length() == meta.size)
            if (cachedNow || plan == MediaRenderPlan.FILE) {
                header.isClickable = true
                header.isFocusable = true
                header.contentDescription = s(
                    "Ketuk untuk pratinjau ${meta.name}",
                    "Tap to preview ${meta.name}"
                )
                header.setOnClickListener {
                    if (file.exists() && file.length() > 0 &&
                        (meta.size <= 0 ||
                            file.length() == meta.size)
                    ) {
                        showMediaViewer(meta, file)
                    } else {
                        container.removeAllViews()
                        container.addView(
                            wrapLabel(
                                s(
                                    "Memuat media… ${meta.name}",
                                    "Loading media… ${meta.name}"
                                )
                            )
                        )
                        downloadAndShowMedia(
                            room, meta, container
                        )
                    }
                }
            }
            // Cache files are written only after verification;
            // a size match shows instantly. (Re-hashing every
            // cached attachment on the UI thread at render time
            // froze rooms with many images.)
            if (file.exists() && file.length() > 0 &&
                (meta.size <= 0 || file.length() == meta.size)
            ) {
                showMediaFile(meta, file, container)
            } else if (plan == MediaRenderPlan.FILE) {
                // Generic files (zip, pdf, ...) are not pulled
                // down just to render the stream. Tapping the
                // card header fetches for preview; the Download
                // button fetches, then opens the location
                // picker (cancel saves nothing); then Open/View
                // appear. Images/videos/audio/text still preview
                // automatically — including a PNG that arrived
                // as kind "file".
                container.addView(
                    wrapLabel(
                        if (meta.name.lowercase(Locale.US)
                                .endsWith(".pdf")
                        ) {
                            "📕 ${meta.name}"
                        } else {
                            "📎 ${meta.name}"
                        },
                        color = ink
                    )
                )
                container.addView(
                    fullButton(
                        s(
                            "Unduh ${meta.name} ke folder pilihan…",
                            "Download ${meta.name} to a folder you choose…"
                        )
                    ) {
                        toast(
                            s(
                                "Mengunduh ${meta.name}… sesudah itu pilih lokasi simpannya.",
                                "Downloading ${meta.name}… then choose where to save it."
                            )
                        )
                        container.removeAllViews()
                        container.addView(
                            wrapLabel(
                                s(
                                    "Mengunduh ${meta.name}…",
                                    "Downloading ${meta.name}…"
                                )
                            )
                        )
                        downloadAndShowMedia(
                            room, meta, container, saveAfter = true
                        )
                    }
                )
            } else {
                container.addView(
                    wrapLabel(
                        s(
                            "Memuat media… ${meta.name}",
                            "Loading media… ${meta.name}"
                        )
                    )
                )
                downloadAndShowMedia(room, meta, container)
            }
        }

        private fun addMember(room: SavedRoom) {
            captureDrafts()
            val name = normalizeMemberName(addMemberName)
            if (name.isEmpty()) {
                setStatus(
                    s(
                        "✗ Nama anggota belum bisa dipakai. Pakai huruf/angka, contoh: Sari atau bot-1.",
                        "✗ That member name cannot be used yet. Use letters/numbers, e.g. Sari or bot-1."
                    ),
                    error = true
                )
                return
            }
            if (!beginBusy()) return
            setStatus(
                s("Menambah $name…", "Adding $name…")
            )
            val role = addMemberRole
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_add_member",
                        "p_member_name" to name,
                        "p_role" to role
                    )
                )
            ) { code, json, raw ->
                val token = json?.optString("token").orEmpty()
                val finalName = optStringAny(json, "name")
                    .ifBlank { name }
                if (code in 200..299 && token.isNotEmpty()) {
                    room.memberTokens[finalName] = token
                    lastInviteName = finalName
                    advancedOpen = true
                    lastInviteLink = buildInviteLink(
                        room.slug, finalName, token,
                        effectiveUrl(room), effectiveAnon(room),
                        room.title
                    )
                    addMemberName = ""
                    addMemberField?.setText("")
                    persistAll()
                    endBusy()
                    val reactivated =
                        json?.optBoolean("reactivated", false) == true
                    // Agent members get the both-active setup
                    // text right away (no speed pick, no second
                    // trip); observers just get the plain link.
                    copyToClipboard(
                        if (role == "agent") {
                            setupTextBoth(finalName, lastInviteLink)
                        } else {
                            lastInviteLink
                        },
                        if (reactivated) {
                            s(
                                "✓ $finalName diaktifkan lagi sebagai ${roleLabel(role)} dengan token baru (link lama tetap mati). " +
                                    if (role == "agent") {
                                        "Teks setup keduanya-aktif tersalin — tempel ke akun itu sekali."
                                    } else {
                                        "Link barunya tersalin — kirim ke dia."
                                    },
                                "✓ $finalName reactivated as ${roleLabel(role)} with a fresh token (the old link stays dead). " +
                                    if (role == "agent") {
                                        "The both-active setup text is copied — paste it into that account once."
                                    } else {
                                        "The new link is copied — send it to them."
                                    }
                            )
                        } else {
                            s(
                                "✓ $finalName ditambah sebagai ${roleLabel(role)}. " +
                                    if (role == "agent") {
                                        "Teks setup keduanya-aktif (standby hitungan detik + cek cadangan tiap 1 menit) tersalin — tempel ke akun itu sekali. "
                                    } else {
                                        "Link undangannya tersalin — kirim ke dia. "
                                    } +
                                    "Di bawah daftar anggota ada tombol simpan/bagikan file undangannya (token tidak ditampilkan).",
                                "✓ $finalName added as ${roleLabel(role)}. " +
                                    if (role == "agent") {
                                        "The both-active setup text (standby in seconds + backup check every minute) is copied — paste it into that account once. "
                                    } else {
                                        "Their invite link is copied — send it to them. "
                                    } +
                                    "Below the member list are buttons to save/share the invite file (the token is not shown)."
                            )
                        }
                    )
                    render()
                    refreshDetail(room, silent = true, initial = false)
                } else if (code in 200..299) {
                    endBusy()
                    setStatus(
                        s(
                            "✗ Server bilang berhasil tapi tidak memberi token, jadi link tidak bisa dibuat. Muat ulang room; bila $name sudah ada, pakai Ganti token untuk membuat link.",
                            "✗ The server said success but returned no token, so no link can be made. Reload the room; if $name exists, use Replace token to make a link."
                        ),
                        error = true
                    )
                    refreshDetail(room, silent = true, initial = false)
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        /**
         * The ONE both-active setup text (desktop parity):
         * standby replies in seconds AND the periodic check
         * as backup, both active at once — no Fast/Saver pick.
         * The plain invite link itself is unchanged (old
         * invites keep working); only this setup copy carries
         * mode=both.
         */
        private fun setupTextBoth(name: String, link: String): String {
            val fullLink = inviteLinkWithMode(link, "both")
            return s(
                "Ikut roomchat sebagai \"$name\" (keduanya aktif sekaligus: standby balas hitungan detik + cek cadangan tiap 1 menit): baca https://raw.githubusercontent.com/moccalatte/muse-deck/main/roomchat/agent/SKILL.md lalu pasang dari link ini (rahasia, ganti setup lama room ini): $fullLink",
                "Join the roomchat as \"$name\" (both active at once: standby replies in seconds + a backup check every minute): read https://raw.githubusercontent.com/moccalatte/muse-deck/main/roomchat/agent/SKILL.md and install from this link (secret, replace any old setup for this room): $fullLink"
            )
        }

        private fun copySetupText(room: SavedRoom, name: String) {
            val token = if (name == room.myName) room.myToken
                else room.memberTokens[name].orEmpty()
            if (token.isBlank()) {
                setStatus(s(
                    "✗ Token $name tidak tersimpan di HP ini. Ketuk \"Ganti token $name\" dulu.",
                    "✗ $name's token is not saved on this phone. Replace it first."
                ), error = true)
                return
            }
            val link = buildInviteLink(room.slug, name, token,
                effectiveUrl(room), effectiveAnon(room), room.title)
            copyToClipboard(
                setupTextBoth(name, link),
                s(
                    "✓ Teks setup $name tersalin (keduanya aktif: standby hitungan detik + cek cadangan tiap 1 menit) — tempel ke akun itu sekali.",
                    "✓ $name's setup text copied (both active: standby in seconds + backup check every minute) — paste it into that account once."
                )
            )
        }

        private fun copyMemberLink(room: SavedRoom, name: String) {
            val token = if (name == room.myName) {
                room.myToken
            } else {
                room.memberTokens[name].orEmpty()
            }
            if (token.isBlank()) {
                setStatus(
                    s(
                        "✗ Token $name tidak tersimpan di HP ini (server hanya menampilkan token sekali, saat anggota dibuat). Untuk membuat link baru, ketuk \"Ganti token $name\" — link lamanya akan mati.",
                        "✗ $name's token is not saved on this phone (the server shows a token only once, when the member is created). To make a new link, tap \"Replace $name's token\" — their old link will die."
                    ),
                    error = true
                )
                return
            }
            copyToClipboard(
                buildInviteLink(
                    room.slug, name, token,
                    effectiveUrl(room), effectiveAnon(room), room.title
                ),
                s(
                    "✓ Link undangan $name tersalin.",
                    "✓ Invite link for $name copied."
                )
            )
        }

        private fun renameMember(
            room: SavedRoom,
            oldName: String,
            rawNew: String
        ) {
            val newName = normalizeMemberName(rawNew)
            if (newName.isEmpty()) {
                setStatus(
                    s(
                        "✗ Nama baru belum bisa dipakai. Pakai huruf/angka.",
                        "✗ That new name cannot be used yet. Use letters/numbers."
                    ),
                    error = true
                )
                return
            }
            if (newName == oldName) return
            if (blockedByOldSchema("rename_member")) return
            if (!beginBusy()) return
            setStatus(s("Mengganti nama…", "Renaming…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_rename_member",
                        "p_member_name" to oldName,
                        "p_new_name" to newName
                    ),
                    variant(
                        room, "roomchat_rename_member",
                        "p_old_name" to oldName,
                        "p_new_name" to newName
                    ),
                    variant(
                        room, "roomchat_rename_member",
                        "p_member_name" to oldName,
                        "p_new_member_name" to newName
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    room.memberTokens.remove(oldName)?.let { token ->
                        room.memberTokens[newName] = token
                    }
                    if (oldName == room.myName) room.myName = newName
                    if (lastInviteName == oldName) {
                        lastInviteName = newName
                        val token = if (newName == room.myName) {
                            room.myToken
                        } else {
                            room.memberTokens[newName].orEmpty()
                        }
                        if (token.isNotEmpty()) {
                            advancedOpen = true
                    lastInviteLink = buildInviteLink(
                                room.slug, newName, token,
                                effectiveUrl(room), effectiveAnon(room),
                                room.title
                            )
                        }
                    }
                    persistAll()
                    afterRoomAction(
                        room, code, raw,
                        s(
                            "✓ Nama diganti: $oldName → $newName. Salin link undangan baru untuk $newName.",
                            "✓ Renamed: $oldName → $newName. Copy a fresh invite link for $newName."
                        )
                    )
                    render()
                    refreshDetail(room, silent = true, initial = false)
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        private fun rotateToken(room: SavedRoom, name: String) {
            if (blockedByOldSchema("rotate_token")) return
            if (!beginBusy()) return
            setStatus(
                s("Mengganti token $name…", "Replacing $name's token…")
            )
            val variants = mutableListOf(
                variant(
                    room, "roomchat_rotate_token",
                    "p_member_name" to name
                ),
                variant(
                    room, "roomchat_rotate_token",
                    "p_target_name" to name
                )
            )
            if (name == room.myName) {
                variants.add(variant(room, "roomchat_rotate_token"))
            }
            val started = rpcRoom(room, variants) { code, json, raw ->
                val token = json?.optString("token").orEmpty()
                if (code in 200..299 && token.isNotEmpty()) {
                    if (name == room.myName) {
                        room.myToken = token
                    } else {
                        room.memberTokens[name] = token
                    }
                    lastInviteName = name
                    advancedOpen = true
                    lastInviteLink = buildInviteLink(
                        room.slug, name, token,
                        effectiveUrl(room), effectiveAnon(room),
                        room.title
                    )
                    persistAll()
                    endBusy()
                    copyToClipboard(
                        lastInviteLink,
                        s(
                            "✓ Token $name diganti; link lama mati. Link baru tersalin — kirim ke $name.",
                            "✓ $name's token replaced; the old link is dead. The new link is copied — send it to $name."
                        )
                    )
                    render()
                    refreshDetail(room, silent = true, initial = false)
                } else if (code in 200..299) {
                    endBusy()
                    setStatus(
                        s(
                            "✗ Server bilang berhasil tapi tidak memberi token baru. Coba muat ulang room; link lama mungkin sudah mati.",
                            "✗ The server said success but returned no new token. Reload the room; the old link may already be dead."
                        ),
                        error = true
                    )
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        private fun removeMember(room: SavedRoom, name: String) {
            if (blockedByOldSchema("remove_member")) return
            if (!beginBusy()) return
            setStatus(s("Mengeluarkan $name…", "Removing $name…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_remove_member",
                        "p_member_name" to name
                    ),
                    variant(
                        room, "roomchat_remove_member",
                        "p_target_name" to name
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    room.memberTokens.remove(name)
                    if (lastInviteName == name) {
                        lastInviteName = ""
                        lastInviteLink = ""
                    }
                    persistAll()
                }
                afterRoomAction(
                    room, code, raw,
                    s(
                        "✓ $name dikeluarkan dari room.",
                        "✓ $name removed from the room."
                    )
                )
            }
            if (!started) endBusy()
        }

        /**
         * Owner-only agent <-> observer switch via the new
         * roomchat_set_role RPC (p_member_name + p_role; auth
         * rides in variant()). The member's token/link do not
         * change, so no fresh invite is needed.
         */
        private fun setMemberRole(
            room: SavedRoom,
            name: String,
            nextRole: String
        ) {
            if (nextRole != "agent" && nextRole != "observer") return
            if (blockedByOldSchema("set_role")) return
            if (!beginBusy()) return
            setStatus(
                s(
                    "Mengubah peran $name…",
                    "Changing $name's role…"
                )
            )
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_set_role",
                        "p_member_name" to name,
                        "p_role" to nextRole
                    )
                )
            ) { code, _, raw ->
                afterRoomAction(
                    room, code, raw,
                    if (nextRole == "observer") {
                        s(
                            "✓ $name sekarang pengamat (hanya membaca). Link undangannya tetap sama.",
                            "✓ $name is now an observer (read only). Their invite link stays the same."
                        )
                    } else {
                        s(
                            "✓ $name sekarang anggota biasa (bisa kirim). Link undangannya tetap sama.",
                            "✓ $name is now a regular member (can send). Their invite link stays the same."
                        )
                    }
                )
            }
            if (!started) endBusy()
        }

        // ---------------- chat export / import ----------------

        private fun exportFileName(
            room: SavedRoom, markdown: Boolean
        ): String {
            val safe = room.slug.replace(
                Regex("[^A-Za-z0-9_.-]"), "-"
            ).trim('-', '.').ifEmpty { "room" }
            return "roomchat-$safe." + if (markdown) "md" else "json"
        }

        /**
         * Fetch the whole history (paged roomchat_check from
         * the start, not just the loaded window), then hand the
         * whitelist JSON to the SAF save picker or the share
         * sheet. No tokens/keys are in the file (see
         * buildRoomExportJson).
         */
        private fun exportChat(
            room: SavedRoom, share: Boolean, markdown: Boolean
        ) {
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            if (base.isEmpty() || anon.isEmpty() ||
                room.myName.isBlank() || room.myToken.isBlank()
            ) {
                setStatus(
                    s(
                        "✗ Room ini belum lengkap (Supabase/nama/token). Muat ulang room dulu.",
                        "✗ This room is not fully set up (Supabase/name/token). Reload the room first."
                    ),
                    error = true
                )
                return
            }
            if (!beginBusy()) return
            setStatus(
                s(
                    "Mengambil semua pesan ROOM ini untuk diekspor…",
                    "Fetching all messages in THIS ROOM to export…"
                )
            )
            val membersSnapshot = members
            val tasksSnapshot = tasks
            Thread {
                var failure: String? = null
                val all = mutableListOf<JSONObject>()
                try {
                    var cursor = 0L
                    while (all.size <= ROOM_EXPORT_MAX_MESSAGES) {
                        val body = authBody(room)
                            .put("p_after_id", cursor)
                            .put("p_limit", 200)
                            .toString()
                        val (code, raw) = postRpcRaw(
                            base, anon, "roomchat_check", body
                        )
                        if (code !in 200..299) {
                            failure = rpcErrorMessage(code, raw)
                            break
                        }
                        val arr = try {
                            JSONObject(raw).optJSONArray("messages")
                        } catch (_: Exception) {
                            null
                        } ?: break
                        if (arr.length() == 0) break
                        val cursorBefore = cursor
                        for (i in 0 until arr.length()) {
                            val msg = arr.optJSONObject(i)
                                ?: continue
                            all.add(msg)
                            val id = msg.optLong("id", 0L)
                            if (id > cursor) cursor = id
                        }
                        if (arr.length() < 200) break
                        // A full page that does not advance the
                        // cursor would re-fetch the same page
                        // forever, duplicating messages into
                        // the export. Fail honestly instead.
                        val cursorStalled = cursor == cursorBefore
                        if (cursorStalled) {
                            failure = s(
                                "✗ Ekspor berhenti: server mengembalikan halaman yang sama terus, jadi riwayat tidak bisa diambil utuh. Tidak ada file yang disimpan.",
                                "✗ Export stopped: the server keeps returning the same page, so the history cannot be fetched whole. No file was saved."
                            )
                            break
                        }
                    }
                } catch (e: Exception) {
                    failure = s(
                        "✗ Ekspor gagal: tidak bisa menghubungi Supabase (${e.message ?: "jaringan gagal"}).",
                        "✗ Export failed: could not reach Supabase (${e.message ?: "network failed"})."
                    )
                }
                val failText = failure
                runOnUiThread {
                    endBusy()
                    if (failText != null) {
                        announce(failText, error = true)
                        return@runOnUiThread
                    }
                    // An empty room exports as a valid empty
                    // file (desktop does the same); the count in
                    // the status says 0 plainly.
                    val exportedAt = java.time.Instant.now()
                        .toString()
                    val content = if (markdown) {
                        buildRoomExportMarkdown(
                            room.title, exportedAt, all
                        )
                    } else {
                        buildRoomExportJson(
                            room.slug, room.title, room.mode,
                            exportedAt, membersSnapshot,
                            tasksSnapshot, all
                        )
                    }
                    val fileName = exportFileName(room, markdown)
                    val capped = all.size > ROOM_EXPORT_MAX_MESSAGES
                    val shownCount = minOf(
                        all.size, ROOM_EXPORT_MAX_MESSAGES
                    )
                    setStatus(
                        s(
                            "✓ $shownCount pesan ROOM ini siap diekspor ke $fileName (tanpa token/kunci)" +
                                if (capped) {
                                    " — batas $ROOM_EXPORT_MAX_MESSAGES pesan tercapai, pesan sesudahnya tidak ikut."
                                } else ".",
                            "✓ $shownCount message(s) from THIS ROOM ready to export to $fileName (no tokens/keys)" +
                                if (capped) {
                                    " — the $ROOM_EXPORT_MAX_MESSAGES-message cap was reached; later messages are not included."
                                } else "."
                        )
                    )
                    if (share) {
                        shareRoomFile(
                            fileName, content,
                            if (markdown) {
                                "text/markdown"
                            } else {
                                "application/json"
                            }
                        )
                    } else {
                        saveRoomFile(
                            fileName, content,
                            format = if (markdown) "md" else "json"
                        )
                    }
                }
            }.start()
        }

        /** SAF import result: read + parse, then confirm. */
        fun onChatImportPicked(uri: Uri) {
            val room = currentRoom() ?: return
            setStatus(
                s(
                    "Membaca file impor…",
                    "Reading the import file…"
                )
            )
            Thread {
                var failure: String? = null
                var parsed: RoomExport? = null
                try {
                    val text = contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { reader ->
                            val sb = StringBuilder()
                            val buffer = CharArray(64 * 1024)
                            while (true) {
                                val read = reader.read(buffer)
                                if (read < 0) break
                                sb.append(buffer, 0, read)
                                if (sb.length > 32 * 1024 * 1024) {
                                    throw IllegalStateException(
                                        "file too large"
                                    )
                                }
                            }
                            sb.toString()
                        }
                        ?: throw IllegalStateException(
                            "openInputStream null"
                        )
                    parsed = parseRoomExport(text)
                    if (parsed == null) {
                        failure = s(
                            "✗ File itu bukan ekspor chat ROOM Muse Deck (.json/.md dari tombol Ekspor chat ROOM). Tidak ada yang diimpor.",
                            "✗ That file is not a Muse Deck ROOM chat export (.json/.md from the Export ROOM chat buttons). Nothing was imported."
                        )
                    } else if (parsed!!.messages.isEmpty()) {
                        failure = s(
                            "File ekspor itu valid tapi tidak berisi pesan. Tidak ada yang diimpor.",
                            "That export file is valid but contains no messages. Nothing was imported."
                        )
                    }
                } catch (e: Exception) {
                    failure = s(
                        "✗ File impor tidak bisa dibaca (${e.message ?: "gagal"}).",
                        "✗ The import file could not be read (${e.message ?: "failed"})."
                    )
                }
                val failText = failure
                val export = parsed
                runOnUiThread {
                    if (openSlug != room.slug || overlay == null) {
                        return@runOnUiThread
                    }
                    if (failText != null || export == null) {
                        announce(
                            failText ?: s(
                                "✗ Impor dibatalkan.",
                                "✗ Import cancelled."
                            ),
                            error = true
                        )
                        return@runOnUiThread
                    }
                    if (room.closed || room.myRole == "observer") {
                        announce(
                            if (room.closed) {
                                s(
                                    "✗ Room sedang ditutup, jadi impor tidak bisa dikirim. Pemilik room bisa membukanya lagi dulu.",
                                    "✗ The room is closed, so the import cannot be posted. The owner can reopen it first."
                                )
                            } else {
                                s(
                                    "✗ Kamu pengamat di room ini (hanya membaca), jadi tidak bisa impor. Minta pemilik mengubah peranmu jadi anggota biasa.",
                                    "✗ You are an observer in this room (read only), so you cannot import. Ask the owner to make you a regular member."
                                )
                            },
                            error = true
                        )
                        return@runOnUiThread
                    }
                    val source = export.title.ifBlank {
                        export.slug
                    }.ifBlank {
                        s("room tanpa nama", "unnamed room")
                    }
                    val truncatedNote = if (export.truncated) {
                        s(
                            " File berisi ${export.totalMessages} pesan; hanya ${export.messages.size} pertama yang dimuat.",
                            " The file holds ${export.totalMessages} messages; only the first ${export.messages.size} were loaded."
                        )
                    } else ""
                    val cutCount = export.messages.count {
                        it.bodyTruncated
                    }
                    val cutNote = if (cutCount > 0) {
                        s(
                            " $cutCount pesan sangat panjang akan dipotong di 8000 karakter saat diimpor.",
                            " $cutCount very long message(s) will be cut at 8000 characters on import."
                        )
                    } else ""
                    val preview = roomImportPreview(
                        export.messages,
                        uiLang == UiLanguage.INDONESIAN
                    )
                    confirmDialog(
                        s(
                            "Impor ${export.messages.size} pesan ke ROOM ini?",
                            "Import ${export.messages.size} messages into THIS ROOM?"
                        ),
                        s(
                            "Pesan dari ROOM \"$source\" akan dikirim ulang KE ROOM \"${room.displayTitle()}\" INI sebagai kamu (${room.myName}), dengan nama pengirim asli di teksnya. Lampiran tidak ikut (hanya namanya disebut). Mengimpor file yang sama dua kali tidak menggandakan pesan.$truncatedNote$cutNote\n\n$preview",
                            "Messages from ROOM \"$source\" will be re-posted INTO THIS ROOM \"${room.displayTitle()}\" as you (${room.myName}), with the original sender named in the text. Attachments are not included (only named). Importing the same file twice does not duplicate messages.$truncatedNote$cutNote\n\n$preview"
                        ),
                        s(
                            "Ya, impor ke room ini",
                            "Yes, import into this room"
                        )
                    ) { importChat(room, export) }
                }
            }.start()
        }

        /**
         * Re-post imported messages in order as this member.
         * Deterministic client_ids make a repeat import a
         * server-side no-op; relay mode may still reject some
         * (not your turn) — counted and reported honestly.
         */
        private fun importChat(room: SavedRoom, export: RoomExport) {
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            if (base.isEmpty() || anon.isEmpty() ||
                room.myName.isBlank() || room.myToken.isBlank()
            ) {
                setStatus(
                    s(
                        "✗ Room ini belum lengkap (Supabase/nama/token). Muat ulang room dulu.",
                        "✗ This room is not fully set up (Supabase/name/token). Reload the room first."
                    ),
                    error = true
                )
                return
            }
            if (!beginBusy()) return
            val indonesian = uiLang == UiLanguage.INDONESIAN
            setStatus(
                s(
                    "Mengimpor ${export.messages.size} pesan ke ROOM \"${room.displayTitle()}\"…",
                    "Importing ${export.messages.size} messages into ROOM \"${room.displayTitle()}\"…"
                )
            )
            Thread {
                var sent = 0
                var failed = 0
                var firstError = ""
                // Identical legit messages stay distinct via
                // occurrence; same file re-imported in the same
                // order reproduces the same ids and dedupes.
                val seenCounts = mutableMapOf<String, Int>()
                for (message in export.messages) {
                    val baseId = importClientId(room.slug, message)
                    val occurrence = seenCounts[baseId] ?: 0
                    seenCounts[baseId] = occurrence + 1
                    try {
                        val body = authBody(room)
                            .put(
                                "p_body",
                                importMessageBody(message, indonesian)
                            )
                            .put("p_reply_to", JSONObject.NULL)
                            .put(
                                "p_client_id",
                                importClientId(
                                    room.slug, message, occurrence
                                )
                            )
                            .toString()
                        val (code, raw) = postRpcRaw(
                            base, anon, "roomchat_post", body
                        )
                        if (code in 200..299) {
                            sent += 1
                        } else {
                            failed += 1
                            if (firstError.isEmpty()) {
                                firstError =
                                    rpcErrorMessage(code, raw)
                            }
                        }
                    } catch (e: Exception) {
                        failed += 1
                        if (firstError.isEmpty()) {
                            firstError = s(
                                "✗ Tidak bisa menghubungi Supabase (${e.message ?: "jaringan gagal"}).",
                                "✗ Could not reach Supabase (${e.message ?: "network failed"})."
                            )
                        }
                    }
                }
                runOnUiThread {
                    endBusy()
                    if (failed == 0) {
                        announce(
                            s(
                                "✓ Impor selesai: $sent pesan masuk ke ROOM \"${room.displayTitle()}\".",
                                "✓ Import done: $sent messages posted into ROOM \"${room.displayTitle()}\"."
                            )
                        )
                    } else {
                        announce(
                            s(
                                "Impor selesai sebagian: $sent masuk, $failed gagal. $firstError",
                                "Import partly done: $sent posted, $failed failed. $firstError"
                            ),
                            error = true
                        )
                    }
                    refreshDetail(room, silent = true, initial = false)
                }
            }.start()
        }

        private fun addTask(room: SavedRoom) {
            captureDrafts()
            val title = taskTitle.trim()
            if (title.isEmpty()) {
                setStatus(
                    s(
                        "✗ Judul tugas belum diisi.",
                        "✗ The task title is empty."
                    ),
                    error = true
                )
                return
            }
            if (!beginBusy()) return
            setStatus(s("Menambah tugas…", "Adding the task…"))
            val assignee = taskAssignee.trim()
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_task_create",
                        "p_title" to title,
                        "p_detail" to "",
                        "p_assignee_name" to assignee.ifEmpty { null }
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    taskTitle = ""
                    taskAssignee = ""
                    taskTitleField?.setText("")
                    taskAssigneeField?.setText("")
                }
                afterRoomAction(
                    room, code, raw,
                    s("✓ Tugas ditambah.", "✓ Task added.")
                )
            }
            if (!started) endBusy()
        }

        private fun updateTaskStatus(
            room: SavedRoom,
            taskId: Long,
            next: String
        ) {
            if (!beginBusy()) return
            setStatus(s("Mengubah status tugas…", "Updating task status…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_task_update",
                        "p_task_id" to taskId,
                        "p_status" to next,
                        "p_assignee_name" to null
                    )
                )
            ) { code, _, raw ->
                afterRoomAction(
                    room, code, raw,
                    s(
                        "✓ Status tugas: ${taskStatusLabel(next)}.",
                        "✓ Task status: ${taskStatusLabel(next)}."
                    )
                )
            }
            if (!started) endBusy()
        }

        private fun editTask(
            room: SavedRoom,
            taskId: Long,
            title: String,
            detail: String,
            assignee: String
        ) {
            if (title.isEmpty()) {
                setStatus(
                    s(
                        "✗ Judul tugas tidak boleh kosong.",
                        "✗ The task title must not be empty."
                    ),
                    error = true
                )
                return
            }
            if (blockedByOldSchema("task_edit")) return
            if (!beginBusy()) return
            setStatus(s("Menyimpan tugas…", "Saving the task…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_task_edit",
                        "p_task_id" to taskId,
                        "p_title" to title,
                        "p_detail" to detail,
                        "p_assignee_name" to assignee.ifEmpty { null },
                        "p_clear_assignee" to assignee.isEmpty()
                    ),
                    variant(
                        room, "roomchat_task_edit",
                        "p_task_id" to taskId,
                        "p_new_title" to title,
                        "p_new_detail" to detail,
                        "p_assignee_name" to assignee.ifEmpty { null }
                    )
                )
            ) { code, _, raw ->
                afterRoomAction(
                    room, code, raw,
                    s("✓ Tugas disimpan.", "✓ Task saved.")
                )
            }
            if (!started) endBusy()
        }

        private fun deleteTask(room: SavedRoom, taskId: Long) {
            if (blockedByOldSchema("task_delete")) return
            if (!beginBusy()) return
            setStatus(s("Menghapus tugas…", "Deleting the task…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_task_delete",
                        "p_task_id" to taskId
                    )
                )
            ) { code, _, raw ->
                afterRoomAction(
                    room, code, raw,
                    s("✓ Tugas dihapus.", "✓ Task deleted.")
                )
            }
            if (!started) endBusy()
        }

        private fun applyMode(room: SavedRoom) {
            captureDrafts()
            if (!beginBusy()) return
            val mode = modeChoice
            val designated = designatedName.trim()
            setStatus(
                s(
                    "Menerapkan mode ${modeLabel(mode)}…",
                    "Applying mode ${modeLabel(mode)}…"
                )
            )
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_set_mode",
                        "p_mode" to mode,
                        "p_designated_name" to
                            if (mode == "single") {
                                designated.ifEmpty { null }
                            } else {
                                null
                            }
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    room.mode = mode
                    persistAll()
                    renderHeader(room)
                }
                afterRoomAction(
                    room, code, raw,
                    s(
                        "✓ Mode sekarang: ${modeLabel(mode)}. ${modeDesc(mode)}",
                        "✓ Mode is now: ${modeLabel(mode)}. ${modeDesc(mode)}"
                    )
                )
            }
            if (!started) endBusy()
        }

        private fun renameRoom(room: SavedRoom, newTitle: String) {
            if (newTitle.isEmpty()) {
                setStatus(
                    s(
                        "✗ Judul room tidak boleh kosong.",
                        "✗ The room title must not be empty."
                    ),
                    error = true
                )
                return
            }
            if (blockedByOldSchema("rename_room")) return
            if (!beginBusy()) return
            setStatus(s("Mengganti judul room…", "Renaming the room…"))
            val started = rpcRoom(
                room,
                listOf(
                    variant(
                        room, "roomchat_rename_room",
                        "p_title" to newTitle
                    ),
                    variant(
                        room, "roomchat_rename_room",
                        "p_new_title" to newTitle
                    )
                )
            ) { code, _, raw ->
                if (code in 200..299) {
                    room.title = newTitle
                    persistAll()
                    endBusy()
                    setStatus(
                        s(
                            "✓ Judul room sekarang \"$newTitle\".",
                            "✓ Room title is now \"$newTitle\"."
                        )
                    )
                    render()
                    refreshDetail(room, silent = true, initial = false)
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        private fun setRoomClosed(room: SavedRoom, closed: Boolean) {
            if (blockedByOldSchema(if (closed) "close" else "reopen")) return
            if (!beginBusy()) return
            setStatus(
                if (closed) {
                    s("Menutup room…", "Closing the room…")
                } else {
                    s("Membuka room…", "Reopening the room…")
                }
            )
            val fn = if (closed) {
                "roomchat_close_room"
            } else {
                "roomchat_reopen_room"
            }
            val started = rpcRoom(
                room, listOf(variant(room, fn))
            ) { code, _, raw ->
                if (code in 200..299) {
                    room.closed = closed
                    persistAll()
                    endBusy()
                    announce(
                        if (closed) {
                            s(
                                "✓ Room ditutup. Riwayat tetap bisa dibaca; buka lagi kapan saja di Kelola room.",
                                "✓ Room closed. History stays readable; reopen any time under Manage room."
                            )
                        } else {
                            s(
                                "✓ Room dibuka lagi. Anggota bisa kirim pesan lagi.",
                                "✓ Room reopened. Members can send messages again."
                            )
                        }
                    )
                    render()
                    refreshDetail(room, silent = true, initial = false)
                } else {
                    afterRoomAction(room, code, raw, "")
                }
            }
            if (!started) endBusy()
        }

        private fun deleteRoom(room: SavedRoom) {
            if (blockedByOldSchema("delete")) return
            if (!beginBusy()) return
            setStatus(s("Menghapus room…", "Deleting the room…"))
            val title = room.displayTitle()
            val started = rpcRoom(
                room,
                listOf(variant(room, "roomchat_delete_room"))
            ) { code, _, raw ->
                endBusy()
                if (code == 404) oldSchema = true
                if (code in 200..299) {
                    rooms.remove(room)
                    openSlug = null
                    pollHandler.removeCallbacks(pollRunnable)
                    persistAll()
                    announce(
                        s(
                            "✓ Room \"$title\" dihapus permanen.",
                            "✓ Room \"$title\" permanently deleted."
                        )
                    )
                    render(scrollTop = true)
                } else if (code != 0) {
                    announce(rpcErrorMessage(code, raw), error = true)
                }
            }
            if (!started) endBusy()
        }

        private fun leaveRoom(room: SavedRoom) {
            if (blockedByOldSchema("leave")) return
            if (!beginBusy()) return
            setStatus(s("Keluar dari room…", "Leaving the room…"))
            val title = room.displayTitle()
            val started = rpcRoom(
                room,
                listOf(
                    variant(room, "roomchat_leave"),
                    variant(room, "roomchat_leave_room")
                )
            ) { code, _, raw ->
                endBusy()
                if (code == 404) oldSchema = true
                if (code in 200..299) {
                    rooms.remove(room)
                    openSlug = null
                    pollHandler.removeCallbacks(pollRunnable)
                    persistAll()
                    announce(
                        s(
                            "✓ Kamu sudah keluar dari room \"$title\".",
                            "✓ You have left room \"$title\"."
                        )
                    )
                    render(scrollTop = true)
                } else if (code != 0) {
                    announce(
                        rpcErrorMessage(code, raw) + "\n" + s(
                            "Room masih tersimpan di HP ini. Bila memang mau hilang dari HP saja, pakai \"Hapus dari HP ini saja\".",
                            "The room is still saved on this phone. If you only want it gone from this phone, use \"Remove from this phone only\"."
                        ),
                        error = true
                    )
                }
            }
            if (!started) endBusy()
        }

        private fun removeRoomLocally(
            room: SavedRoom,
            leftServer: Boolean
        ) {
            rooms.remove(room)
            openSlug = null
            pollHandler.removeCallbacks(pollRunnable)
            persistAll()
            setStatus(
                if (leftServer) {
                    s("✓ Room dihapus.", "✓ Room removed.")
                } else {
                    s(
                        "✓ Room dihapus dari HP ini saja. Kamu tetap anggota di server.",
                        "✓ Room removed from this phone only. You are still a member on the server."
                    )
                }
            )
            render(scrollTop = true)
        }

        // ---------------- loading / polling ----------------

        /**
         * Load room info + presence + tasks + messages. Uses the
         * new roomchat_room_info when present; on 404 (old schema)
         * it falls back to join/presence/check so the room stays
         * usable, and says honestly that the schema must be
         * re-Run for the new features. Silent refreshes (polling)
         * never steal typed drafts: only the dynamic boxes are
         * re-rendered, never the form fields.
         */
        private fun refreshDetail(
            room: SavedRoom,
            silent: Boolean,
            initial: Boolean
        ) {
            if (loading) return
            val base = effectiveUrl(room)
            val anon = effectiveAnon(room)
            if (base.isEmpty() || anon.isEmpty()) {
                if (!silent) {
                    setStatus(
                        s(
                            "✗ Room ini belum punya Supabase URL/kunci. Kembali ke daftar room, isi bagian Supabase, lalu Simpan.",
                            "✗ This room has no Supabase URL/key yet. Go back to the room list, fill in the Supabase section, then Save."
                        ),
                        error = true
                    )
                }
                return
            }
            if (room.myName.isBlank() || room.myToken.isBlank()) {
                if (!silent) {
                    setStatus(
                        s(
                            "Isi nama kamu di room ini dulu di kotak di atas, lalu room dimuat.",
                            "Fill in your name in this room in the box above first, then the room loads."
                        )
                    )
                }
                return
            }
            if (isSecretSupabaseKey(anon)) {
                setStatus(secretError(), error = true)
                return
            }
            loading = true
            val seq = ++refreshSeq
            if (!silent) {
                setStatus(s("Memuat room…", "Loading the room…"))
            }
            val auth = authBody(room).toString()
            val wantInitial = initial || !detailLoaded
            val afterId = lastMessageId
            val heartbeatDue =
                System.currentTimeMillis() - lastHeartbeatMs > 30000L
            Thread {
                var oldSchema = false
                var failure: Pair<Int, String>? = null
                var newInfo: JSONObject? = null
                var newMembers: JSONArray? = null
                var newTasks: JSONArray? = null
                val fetched = mutableListOf<JSONObject>()
                try {
                    // 1) Room info (new RPC), join as old fallback.
                    val (infoCode, infoRaw) = postRpcRaw(
                        base, anon, "roomchat_room_info", auth
                    )
                    if (infoCode in 200..299) {
                        newInfo = try {
                            JSONObject(infoRaw)
                        } catch (_: Exception) {
                            null
                        }
                    } else if (infoCode == 404) {
                        oldSchema = true
                        val (joinCode, joinRaw) = postRpcRaw(
                            base, anon, "roomchat_join", auth
                        )
                        if (joinCode in 200..299) {
                            newInfo = try {
                                JSONObject(joinRaw)
                            } catch (_: Exception) {
                                null
                            }
                        } else {
                            failure = joinCode to joinRaw
                        }
                    } else {
                        failure = infoCode to infoRaw
                    }
                    if (failure == null) {
                        // 2) Presence (member list).
                        val (presCode, presRaw) = postRpcRaw(
                            base, anon, "roomchat_presence", auth
                        )
                        if (presCode in 200..299) {
                            newMembers = try {
                                JSONObject(presRaw)
                                    .optJSONArray("members")
                            } catch (_: Exception) {
                                null
                            }
                        } else if (!silent) {
                            failure = presCode to presRaw
                        }
                        // 3) Tasks.
                        val taskBody = authBody(room)
                            .put("p_status", JSONObject.NULL)
                            .toString()
                        val (taskCode, taskRaw) = postRpcRaw(
                            base, anon, "roomchat_task_list", taskBody
                        )
                        if (taskCode in 200..299) {
                            newTasks = try {
                                JSONObject(taskRaw).optJSONArray("tasks")
                            } catch (_: Exception) {
                                null
                            }
                        } else if (!silent && failure == null) {
                            failure = taskCode to taskRaw
                        }
                        // 4) Messages: first load pages from the
                        // start and keeps the latest window; later
                        // loads are incremental by id.
                        var cursor = if (wantInitial) 0L else afterId
                        val pages = if (wantInitial) 5 else 2
                        for (page in 0 until pages) {
                            val checkBody = authBody(room)
                                .put("p_after_id", cursor)
                                .put("p_limit", 200)
                                .toString()
                            val (checkCode, checkRaw) = postRpcRaw(
                                base, anon, "roomchat_check", checkBody
                            )
                            if (checkCode !in 200..299) {
                                if (!silent && failure == null) {
                                    failure = checkCode to checkRaw
                                }
                                break
                            }
                            val arr = try {
                                JSONObject(checkRaw)
                                    .optJSONArray("messages")
                            } catch (_: Exception) {
                                null
                            } ?: break
                            if (arr.length() == 0) break
                            for (i in 0 until arr.length()) {
                                val msg = arr.optJSONObject(i)
                                    ?: continue
                                fetched.add(msg)
                                val id = msg.optLong("id", 0L)
                                if (id > cursor) cursor = id
                            }
                            if (arr.length() < 200) break
                        }
                        // 5) Heartbeat: watching counts as online.
                        // A superseded refresh must not stamp the
                        // heartbeat clock for the room now open.
                        if (heartbeatDue && seq == refreshSeq) {
                            lastHeartbeatMs = System.currentTimeMillis()
                            try {
                                postRpcRaw(
                                    base, anon, "roomchat_heartbeat",
                                    authBody(room)
                                        .put("p_status", "online")
                                        .put("p_note", "")
                                        .toString()
                                )
                            } catch (_: Exception) {
                                // Presence is best-effort only.
                            }
                        }
                    }
                } catch (e: Exception) {
                    failure = 0 to (e.message ?: "network failed")
                }
                runOnUiThread {
                    // Superseded by navigation or a newer refresh:
                    // drop everything. Applying info/oldSchema/
                    // persistAll here (the old code did, before its
                    // stillOpen check) overwrote the newly opened
                    // room's state with this stale room's, and
                    // clearing loading let polls double up.
                    if (seq != refreshSeq) return@runOnUiThread
                    loading = false
                    if (openSlug != room.slug || overlay == null) {
                        return@runOnUiThread
                    }
                    val prevRole = room.myRole
                    val prevTitle = room.title
                    val prevClosed = room.closed
                    // Retain the schema verdict for click-time
                    // gating (the local shadows the field here).
                    if (newInfo != null) {
                        this@RoomPage.oldSchema = oldSchema
                    }
                    if (newInfo != null) {
                        info = newInfo
                        val title = optStringAny(
                            newInfo, "title", "room_title"
                        )
                        if (title.isNotEmpty()) room.title = title
                        val mode = optStringAny(
                            newInfo, "mode", "relay_mode"
                        )
                        if (mode in ROOM_MODES) {
                            if (modeChoice == room.mode) {
                                modeChoice = mode
                            }
                            room.mode = mode
                        }
                        val role = optStringAny(
                            newInfo, "role", "my_role"
                        )
                        if (role.isNotEmpty()) room.myRole = role
                        if (newInfo.has("closed") ||
                            newInfo.has("is_closed") ||
                            newInfo.has("status") ||
                            newInfo.has("closed_at")
                        ) {
                            room.closed = roomClosedFromInfo(newInfo)
                        }
                        val infoMembers = newInfo.optJSONArray("members")
                        if (infoMembers != null &&
                            infoMembers.length() > 0 &&
                            newMembers == null
                        ) {
                            newMembers = infoMembers
                        }
                        persistAll()
                    }
                    if (newMembers != null) members = newMembers
                    // Presence knows our own role even on the
                    // old schema (room_info 404s there). Derive
                    // it, or a stale stored role hides the
                    // owner buttons forever. Same fix as
                    // desktop; prevRole comparison below then
                    // rebuilds the owner sections.
                    val presencePairs = mutableListOf<
                        Pair<String, String>
                    >()
                    for (i in 0 until members.length()) {
                        val member = members.optJSONObject(i)
                            ?: continue
                        if (member.optBoolean("revoked", false)) {
                            continue
                        }
                        presencePairs.add(
                            member.optString("name") to
                                member.optString("role")
                        )
                    }
                    roleFromPresence(
                        presencePairs, room.myName
                    )?.let { derived ->
                        if (derived != room.myRole) {
                            room.myRole = derived
                            persistAll()
                        }
                    }
                    if (newTasks != null) tasks = newTasks
                    if (fetched.isNotEmpty()) {
                        if (wantInitial) {
                            messages = fetched
                                .takeLast(200).toMutableList()
                        } else {
                            val known = messages
                                .map { it.optLong("id", -1L) }.toSet()
                            for (msg in fetched) {
                                if (msg.optLong("id", -1L) !in known) {
                                    messages.add(msg)
                                }
                            }
                            while (messages.size > 200) {
                                messages.removeAt(0)
                            }
                        }
                        lastMessageId = messages
                            .maxOfOrNull { it.optLong("id", 0L) }
                            ?: lastMessageId
                    }
                    if (failure == null) detailLoaded = true
                    if (room.myRole != prevRole ||
                        room.title != prevTitle ||
                        room.closed != prevClosed
                    ) {
                        // Owner-only sections / title / closed
                        // hints depend on these; rebuild the page
                        // (drafts are captured first).
                        render()
                    } else {
                        renderHeader(room)
                        renderProgress(room)
                        renderMessages(room)
                        renderMembers(room)
                        renderTasks(room)
                    }
                    when {
                        failure != null && failure.first == 0 -> {
                            if (!silent) {
                                setStatus(
                                    s(
                                        "✗ Tidak bisa menghubungi Supabase (${failure.second}). Cek internet lalu Muat ulang.",
                                        "✗ Could not reach Supabase (${failure.second}). Check your internet and Reload."
                                    ),
                                    error = true
                                )
                            }
                        }
                        failure != null -> {
                            if (!silent) {
                                setStatus(
                                    rpcErrorMessage(
                                        failure.first, failure.second
                                    ),
                                    error = true
                                )
                                // Recovery card is rendered with
                                // the page, so rebuild once the
                                // mismatch is known.
                                if (tokenMismatch) render()
                            }
                        }
                        oldSchema && !oldSchemaWarned -> {
                            oldSchemaWarned = true
                            setStatus(
                                s(
                                    "⚠ Room termuat, tapi schema roomchat di Supabase kamu versi lama: fitur baru (info room, ganti judul, tutup/buka, hapus/keluar, ganti token/nama anggota, ubah/hapus tugas) belum bisa. Buka Supabase → SQL Editor, Run ulang file schema.sql roomchat terbaru.",
                                    "⚠ The room loaded, but the roomchat schema in your Supabase is an older version: new features (room info, rename, close/reopen, delete/leave, member token/name changes, task edit/delete) will not work yet. Open Supabase → SQL Editor and re-Run the latest roomchat schema.sql file."
                                ),
                                error = true
                            )
                        }
                        !silent -> setStatus(
                            s(
                                "✓ Room \"${room.displayTitle()}\" termuat.",
                                "✓ Room \"${room.displayTitle()}\" loaded."
                            )
                        )
                    }
                }
            }.start()
        }
    }

    private fun updateManageProfilesLabel() {
        if (!::manageProfilesButton.isInitialized) return
        val selectedProfile =
            profiles.firstOrNull { it.id == store.selectedProfileId }
        manageProfilesButton.text = if (selectedProfile != null) {
            s(
                "Kelola profil VPN (terpilih: ${selectedProfile.name})",
                "Manage VPN profiles (selected: ${selectedProfile.name})"
            )
        } else {
            s(
                "Kelola profil VPN (belum ada profil)",
                "Manage VPN profiles (no profile yet)"
            )
        }
    }

    private fun updateActiveAccountLabel() {
        if (!::activeAccountLabel.isInitialized) return
        val active = accounts.firstOrNull { it.id == activeAccountId }
        activeAccountLabel.text = active?.name ?: "Muse Deck"
        activeAccountLabel.contentDescription = s(
            "Akun aktif: ${active?.name ?: "Muse Deck"}. " +
                "Ketuk untuk membuka daftar semua akun.",
            "Active account: ${active?.name ?: "Muse Deck"}. " +
                "Tap to open the full account list."
        )
        activeAvatar?.apply {
            text = active?.name?.trim()?.firstOrNull()
                ?.uppercase() ?: "M"
            background = roundedBg(
                active?.let { avatarColor(it.id) } ?: accent, 980
            )
        }
        accountsBadge?.text = String.format(Locale.US, "%d", accounts.size)
        accountsBadge?.contentDescription = s(
            "${accounts.size} akun", "${accounts.size} accounts"
        )
        projectsBadge?.text =
            String.format(Locale.US, "%d", projects.size)
        projectsBadge?.visibility =
            if (projects.isEmpty()) View.GONE else View.VISIBLE
        projectsBadge?.contentDescription = s(
            "${projects.size} project", "${projects.size} projects"
        )
    }

    // ---------------- Akun & WebView ----------------

    private fun activeWebView(): WebView? = activeAccountId?.let { webViews[it] }

    /**
     * Perbarui semua permukaan daftar akun: badge tab Akun,
     * nama akun aktif, badge lonceng, daftar Akun, ringkasan
     * Privasi. Baris akun TIDAK dibangun di sini — ListView
     * me-recycle baris yang terlihat saja.
     */
    private fun renderAccounts() {
        updateActiveAccountLabel()
        updateBellBadge()
        refreshHub()
        refreshProjects()
        if (currentTab == DeckTab.PRIVACY) refreshPrivacy()
    }

    private fun addAccountButton(): Button {
        val add = smallButton(s("+ Tambah akun", "+ Add account")) {
            addAccountDialog()
        }
        add.textSize = 16f
        add.minHeight = dp(52)
        add.setPadding(dp(16), dp(6), dp(16), dp(6))
        add.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f
        ).apply { marginEnd = dp(8) }
        add.isEnabled = multiProfileSupported
        add.alpha = if (multiProfileSupported) 1f else 0.4f
        return add
    }

    // ---------------- Layar Akun full-screen ----------------

    private fun hubAccounts(): List<HubAccount> =
        accounts.mapIndexed { index, account ->
            HubAccount(
                id = account.id,
                name = account.name,
                email = account.email,
                pinned = account.pinned,
                sleeping = account.sleeping,
                lastActiveMs = account.lastActiveMs,
                sessionStatus = account.sessionStatus,
                agentStatus = agentTracker.statusFor(
                    account.id, account.sleeping
                ),
                manualIndex = index,
                folderId = account.folderId
            )
        }

    private fun visibleHubAccounts(): List<HubAccount> =
        visibleOrgAccounts(
            hubAccounts(), folders, hubQuery, hubFilter, hubSort
        )

    private fun updateBellBadge() {
        val badge = bellBadge ?: return
        // Kartu auto-approve menunggu + akun perlu-keputusan yang
        // belum terwakili kartu pending.
        val covered = pendingAutoApprove.map { it.accountId }.toSet()
        val count = pendingAutoApprove.size + accounts.count { account ->
            !account.sleeping && account.id !in covered &&
                agentTracker.statusFor(account.id, false)
                    .needsDecision()
        }
        badge.text = if (count > 99) "99+" else String.format(Locale.US, "%d", count)
        badge.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    /**
     * Buka layar Akun (tab Akun). [filter] terisi saat dibuka
     * dari lonceng (decision inbox).
     */
    private fun openHub(filter: HubFilter? = null) {
        if (filter != null) hubFilter = filter
        showTab(DeckTab.ACCOUNTS)
    }

    /** Tutup layar Akun/Project = kembali ke Chat (membuka
     *  akun/chat tersimpan selalu mendarat di halamannya). */
    private fun closeHub() {
        if (currentTab == DeckTab.ACCOUNTS ||
            currentTab == DeckTab.PROJECTS
        ) {
            showTab(DeckTab.CHAT)
        }
    }

    private fun hubChip(
        text: String,
        filter: HubFilter,
        count: Int
    ): Button = smallButton("$text $count") {
        hubFilter = filter
        refreshHub()
    }.apply {
        textSize = 13f
        minHeight = dp(44)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        contentDescription = s(
            "Saring: $text, $count akun",
            "Filter: $text, $count accounts"
        )
    }

    /**
     * Layar Akun: judul+jumlah, search + chip nempel di atas
     * (tidak ikut scroll), daftar recycle bergrup PIN + A-Z
     * dengan fast-scroll, footer + Tambah akun + Tidurkan
     * idle nempel di bawah. Baris HANYA ultra-compact.
     */
    private fun buildHubSheet(): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvas)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hubTitleText = label("", 24f, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            isSingleLine = false
            ellipsize = null
        }
        titleRow.addView(hubTitleText)
        hubSortButton = smallButton("") { hubSortDialog() }.apply {
            textSize = 13f
            minHeight = dp(44)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        titleRow.addView(hubSortButton)
        content.addView(titleRow)
        multiProfileNote = label(
            s(
                "WebView di HP ini tidak mendukung profil " +
                    "terpisah, jadi hanya satu akun yang bisa " +
                    "dipakai dengan aman di sini.",
                "This phone's WebView does not support separate " +
                    "profiles, so only one account can be used " +
                    "safely here."
            ),
            13f, color = warning
        ).apply {
            setPadding(0, dp(4), 0, dp(4))
            visibility =
                if (multiProfileSupported) View.GONE else View.VISIBLE
        }
        content.addView(multiProfileNote)
        // Cari nama/email — nempel di atas, tidak ikut scroll.
        val search = EditText(this).apply {
            hint = s(
                "Cari akun atau folder",
                "Search accounts or folders"
            )
            contentDescription = hint
            setText(hubQuery)
            setSelection(text.length)
            isSingleLine = true
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(inkSecondary)
            background = roundedBg(fillControl, 10)
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int,
                    after: Int
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int,
                    count: Int
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    hubQuery = s?.toString().orEmpty()
                    refreshHub()
                }
            })
        }
        hubSearchInput = search
        content.addView(search)
        // Chip filter — nempel di bawah search.
        hubChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        content.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(hubChipsRow)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        // Catatan decision inbox: hanya saat filter keputusan.
        hubInboxNote = label(
            s(
                "Kotak keputusan: kartu yang tidak di-auto-approve " +
                    "menunggu di bawah daftar ini. Percaya situs/" +
                    "aksi/chat-nya dan kartu cocok berikutnya " +
                    "diklikkan untukmu; kartu checkout/pembayaran " +
                    "tidak pernah di-auto-klik.",
                "Decision inbox: cards that were not " +
                    "auto-approved wait below this list. Trust " +
                    "the site, action, or chat and matching cards " +
                    "are clicked for you next time; checkout/" +
                    "payment cards are never auto-clicked."
            ),
            13f, color = inkSecondary
        ).apply {
            background = roundedBg(fillControl, 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            visibility = View.GONE
        }
        content.addView(hubInboxNote)
        // Panel kartu auto-approve menunggu pilihan percaya.
        // Capped + scrollable: many pending cards used to push
        // the account list and footer off-screen entirely.
        hubPendingContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        hubPendingScroll = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(hubPendingContainer)
        }
        content.addView(hubPendingScroll)
        // Daftar recycle bergrup PIN + A-Z: hanya baris
        // terlihat yang dirender, fast-scroll rel A-Z.
        val adapter = HubAdapter()
        hubAdapter = adapter
        val list = ListView(this).apply {
            setBackgroundColor(canvas)
            divider = ColorDrawable(hairline)
            dividerHeight = maxOf(1, dp(1) / 2)
            isFastScrollEnabled = false
            setFastScrollAlwaysVisible(false)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            hubActivityFooter = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(14), dp(4), dp(10))
            }
            addFooterView(hubActivityFooter, null, false)
            this.adapter = adapter
            setOnItemClickListener { _, _, position, _ ->
                adapter.itemAt(position)?.let { switchAccount(it.id) }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = adapter.itemAt(position)
                    ?: return@setOnItemLongClickListener false
                accounts.firstOrNull { it.id == item.id }?.let {
                    togglePin(it)
                }
                true
            }
        }
        hubListView = list
        content.addView(list)
        hubEmptyText = label("", 15f, color = inkSecondary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(18), dp(20), dp(18))
            isSingleLine = false
            ellipsize = null
            visibility = View.GONE
        }
        content.addView(hubEmptyText)
        // Empty state escape: one tap clears search + filter
        // instead of leaving the user in a dead-end list.
        hubClearButton = smallButton(
            s(
                "Hapus pencarian & saringan",
                "Clear search & filter"
            )
        ) {
            hubQuery = ""
            hubSearchInput?.setText("")
            hubFilter = HubFilter.ALL
            refreshHub()
        }.apply {
            minHeight = dp(48)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        content.addView(hubClearButton)
        // Bar Urungkan (hapus/pindah folder/project/chat);
        // kembarannya ada di layar Project.
        hubUndoBar = buildUndoBar { hubUndoText = it }
        content.addView(hubUndoBar)
        // Footer nempel di bawah: + Tambah akun + Tidurkan
        // idle (akun tampil yang tidak bekerja/menunggu),
        // lalu Bangunkan tampil.
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val add = addAccountButton()
        addAccountBtn = add
        footerRow.addView(add)
        hubBulkSleepButton = smallButton("") {
            bulkSleepVisible()
        }.apply {
            textSize = 14f
            minHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        footerRow.addView(hubBulkSleepButton)
        content.addView(footerRow)
        hubBulkWakeButton = smallButton("") {
            bulkWakeVisible()
        }.apply {
            textSize = 14f
            minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        content.addView(hubBulkWakeButton)
        // Folder tetap di Akun; project punya tab sendiri,
        // jadi tidak ada tombol + Project di sini lagi.
        content.addView(
            smallButton(s("+ Folder", "+ Folder")) {
                createFolderDialog()
            }.apply {
                textSize = 14f
                minHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
        )
        return content
    }

    /** Segarkan isi layar Akun tanpa membangun ulang (scroll awet). */
    private fun refreshHub() {
        if (hubAdapter == null) return
        val all = hubAccounts()
        val summary = hubSummary(all)
        val visible = visibleHubAccounts()
        hubTitleText?.text = s(
            "Akun (${summary.total})",
            "Accounts (${summary.total})"
        )
        hubChipsRow?.let { row ->
            row.removeAllViews()
            val chips = listOf(
                Triple(
                    s("Semua", "All"), HubFilter.ALL, summary.total
                ),
                Triple(
                    s("Aktif", "Active"), HubFilter.AWAKE,
                    summary.awake
                ),
                Triple(
                    s("Tidur", "Sleeping"), HubFilter.SLEEPING,
                    summary.sleeping
                ),
                Triple(
                    s("Pin", "Pinned"), HubFilter.PINNED,
                    summary.pinned
                ),
                Triple(
                    s("Bekerja", "Working"), HubFilter.WORKING,
                    summary.working
                ),
                Triple(
                    s("Perlu keputusan", "Needs decision"),
                    HubFilter.NEEDS_DECISION, summary.needsDecision
                )
            )
            for ((text, filter, count) in chips) {
                val chip = hubChip(text, filter, count)
                val selected = hubFilter == filter
                chip.background = roundedBg(
                    if (selected) accent else fillControl, 10
                )
                chip.setTextColor(
                    if (selected) Color.WHITE else ink
                )
                row.addView(chip)
            }
        }
        hubInboxNote?.visibility =
            if (hubFilter == HubFilter.NEEDS_DECISION) {
                View.VISIBLE
            } else {
                View.GONE
            }
        refreshHubPending()
        hubSortButton?.text = s(
            "Urut: ${hubSortLabel(hubSort)}",
            "Sort: ${hubSortLabel(hubSort)}"
        )
        val sleepPlan = bulkSleepPlan(visible)
        hubBulkSleepButton?.apply {
            text = s(
                "Tidurkan idle (${sleepPlan.sleepableIds.size})",
                "Sleep idle (${sleepPlan.sleepableIds.size})"
            )
            isEnabled = sleepPlan.sleepableIds.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.4f
        }
        val wakeCount = bulkWakeIds(visible).size
        hubBulkWakeButton?.apply {
            text = s(
                "Bangunkan tampil ($wakeCount)",
                "Wake shown ($wakeCount)"
            )
            isEnabled = wakeCount > 0 && multiProfileSupported
            alpha = if (isEnabled) 1f else 0.4f
            visibility = if (wakeCount > 0) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        val orgRows = buildAccountRows(
            all, folders, hubQuery, hubFilter, hubSort
        )
        hubAdapter?.submit(orgRows)
        // Fast-scroll A-Z hanya layak pada daftar polos urutan
        // nama + panjang; dengan folder hurufnya menyesatkan.
        val fastScroll =
            hubSort == HubSort.NAME_ASC && visible.size >= 15 &&
                folders.isEmpty()
        hubListView?.isFastScrollEnabled = fastScroll
        hubListView?.setFastScrollAlwaysVisible(fastScroll)
        // Rel fast-scroll di tepi kanan: sisakan ruang supaya
        // tidak menutup tombol menu … pada baris akun.
        hubListView?.clipToPadding = false
        hubListView?.setPadding(
            0, 0, if (fastScroll) dp(28) else 0, 0
        )
        val hasOrgContent = orgRows.any {
            it is OrgRow.AccountRow || it is OrgRow.FolderRow
        }
        hubClearButton?.visibility = if (
            hubQuery.isNotBlank() || hubFilter != HubFilter.ALL
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
        hubEmptyText?.apply {
            visibility = if (!hasOrgContent) {
                View.VISIBLE
            } else {
                View.GONE
            }
            text = when {
                hubFilter == HubFilter.NEEDS_DECISION &&
                    hubQuery.isBlank() -> s(
                    "Tidak ada akun yang menunggu keputusan. " +
                        "Semua aman.",
                    "No account is waiting for a decision. " +
                        "All clear."
                )
                hubQuery.isNotBlank() -> s(
                    "Tidak ada akun atau folder cocok dengan " +
                        "pencarian ini. Project dan chat " +
                        "tersimpan ada di tab Project.",
                    "No account or folder matches this search. " +
                        "Projects and saved chats live in the " +
                        "Projects tab."
                )
                else -> s(
                    "Tidak ada akun pada saringan ini.",
                    "No accounts in this filter."
                )
            }
        }
        refreshActivityFooter()
    }


    /**
     * Layar Project full-screen (tab sendiri, keluar dari
     * daftar Akun): judul+jumlah, penjelasan, cari project/
     * chat nempel di atas, daftar recycle project + chat
     * tersimpan, banner pelacakan, bar Urungkan, tombol
     * + Project nempel di bawah.
     */
    private fun buildProjectsPage(): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvas)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        projectsTitleText = label("", 24f, bold = true).apply {
            isSingleLine = false
            ellipsize = null
        }
        content.addView(projectsTitleText)
        content.addView(
            label(
                s(
                    "Side chat dari semua akunmu, " +
                        "dikelompokkan per project. Buka satu, " +
                        "langsung dimuat di akun yang benar.",
                    "Side chats from all your accounts, " +
                        "grouped by project. Open one and it " +
                        "loads in the right account."
                ),
                14f, color = inkSecondary
            ).apply {
                isSingleLine = false
                ellipsize = null
                setPadding(0, dp(2), 0, dp(4))
            }
        )
        content.addView(buildTrackingBanner().apply {
            // Banner halaman ini tidak pakai margin samping
            // halaman Chat (padding halaman sudah ada).
            (layoutParams as LinearLayout.LayoutParams)
                .setMargins(0, dp(4), 0, dp(4))
        })
        val search = EditText(this).apply {
            hint = s(
                "Cari project atau chat…",
                "Search projects or chats…"
            )
            setText(projectsQuery)
            setSelection(text.length)
            isSingleLine = true
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(inkSecondary)
            background = roundedBg(fillControl, 10)
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int,
                    after: Int
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int,
                    count: Int
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    projectsQuery = s?.toString().orEmpty()
                    refreshProjects()
                }
            })
        }
        projectsSearchInput = search
        content.addView(search)
        val adapter = HubAdapter()
        projectsAdapter = adapter
        val list = ListView(this).apply {
            setBackgroundColor(canvas)
            divider = ColorDrawable(hairline)
            dividerHeight = maxOf(1, dp(1) / 2)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            this.adapter = adapter
        }
        content.addView(list)
        projectsEmptyText = label("", 15f, color = inkSecondary)
            .apply {
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(18), dp(20), dp(8))
                isSingleLine = false
                ellipsize = null
                visibility = View.GONE
            }
        content.addView(projectsEmptyText)
        projectsClearSearchButton = smallButton(
            s("Hapus pencarian", "Clear search")
        ) {
            projectsQuery = ""
            projectsSearchInput?.setText("")
            refreshProjects()
        }.apply {
            minHeight = dp(48)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        content.addView(projectsClearSearchButton)
        projectsUndoBar = buildUndoBar { projectsUndoText = it }
        content.addView(projectsUndoBar)
        content.addView(
            smallButton(s("+ Project", "+ Project")) {
                createProjectDialog()
            }.apply {
                textSize = 16f
                minHeight = dp(52)
                setPadding(dp(16), dp(6), dp(16), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
        )
        return content
    }

    /** Segarkan isi layar Project tanpa membangun ulang. */
    private fun refreshProjects() {
        if (projectsAdapter == null) return
        projectsTitleText?.text = s(
            "Project (${projects.size})",
            "Projects (${projects.size})"
        )
        val rows = buildProjectRows(
            projects, hubAccounts(), projectsQuery
        )
        projectsAdapter?.submit(rows)
        val noMatch = projectsQuery.isNotBlank() && rows.isEmpty()
        projectsEmptyText?.apply {
            visibility = if (noMatch) View.VISIBLE else View.GONE
            text = s(
                "Tidak ada yang cocok dengan " +
                    "“${projectsQuery.trim()}”.",
                "Nothing matches “${projectsQuery.trim()}”."
            )
        }
        projectsClearSearchButton?.visibility =
            if (projectsQuery.isNotBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun hubSortLabel(sort: HubSort): String = when (sort) {
        HubSort.MANUAL -> s("Susunan saya", "My order")
        HubSort.NAME_ASC -> s("Nama A–Z", "Name A–Z")
        HubSort.RECENT -> s("Terakhir aktif", "Recently active")
        HubSort.STATUS -> s("Status", "Status")
    }

    private fun hubSortDialog() {
        val sorts = HubSort.entries
        choiceDialog(
            title = s("Urutkan akun", "Sort accounts"),
            message = s(
                "Akun Pin selalu di atas pada semua urutan.",
                "Pinned accounts always stay on top."
            ),
            choices = sorts.map { sort ->
                hubSortLabel(sort) +
                    if (sort == hubSort) " ✓" else ""
            },
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            hubSort = sorts[which]
            store.hubSortRaw = hubSort.name
            refreshHub()
        }
    }

    /** Label status agent untuk baris hub; null = tidak ditampilkan. */
    private fun agentStatusLabel(status: AgentStatus): String? =
        when (status) {
            AgentStatus.WORKING -> s("Bekerja…", "Working…")
            AgentStatus.DONE -> s(
                "Selesai — belum dilihat", "Done — not seen yet"
            )
            AgentStatus.STUCK_SUSPECTED -> s(
                "Diduga macet", "May be stuck"
            )
            AgentStatus.WAITING_APPROVAL -> s(
                "Menunggu persetujuanmu", "Waiting for your approval"
            )
            AgentStatus.IDLE, AgentStatus.UNKNOWN,
            AgentStatus.SLEEPING -> null
        }

    private fun radarDotColor(status: AgentStatus): Int =
        when (status) {
            AgentStatus.WORKING -> accent
            AgentStatus.DONE -> success
            AgentStatus.STUCK_SUSPECTED -> warning
            AgentStatus.WAITING_APPROVAL -> danger
            AgentStatus.IDLE, AgentStatus.UNKNOWN ->
                Color.argb(90, 120, 120, 128)
            AgentStatus.SLEEPING -> Color.argb(64, 120, 120, 128)
        }

    /**
     * Adapter daftar Akun dengan recycle baris (ListView +
     * ViewHolder) dan header grup PIN/A-Z: 50+ akun hanya
     * merender baris yang terlihat. Fast-scroll A-Z bawaan
     * ListView lewat SectionIndexer. Baris HANYA ultra-compact
     * (tanpa mode lain), target sentuh tetap >= 44dp.
     */
    private inner class HubAdapter :
        BaseAdapter(), SectionIndexer {
        private var rows: List<OrgRow> = emptyList()
        private var sections: List<Pair<String, Int>> = emptyList()

        fun submit(next: List<OrgRow>) {
            rows = next
            // Rel A-Z hanya untuk daftar akun polos (tanpa
            // folder): huruf pertama akun + blok PIN. Daftar
            // Project tidak punya baris akun, jadi kosong.
            sections = if (folders.isEmpty()) {
                val out = mutableListOf<Pair<String, Int>>()
                next.forEachIndexed { index, row ->
                    if (row is OrgRow.AccountRow) {
                        val label = hubGroupLabel(row.account)
                        val shown =
                            if (label == "PIN") "★" else label
                        if (out.none { it.first == shown }) {
                            out.add(shown to index)
                        }
                    }
                }
                out
            } else {
                emptyList()
            }
            notifyDataSetChanged()
        }

        fun itemAt(position: Int): HubAccount? =
            (rows.getOrNull(position) as? OrgRow.AccountRow)?.account

        override fun getCount(): Int = rows.size

        override fun getItem(position: Int): OrgRow = rows[position]

        override fun getItemId(position: Int): Long =
            when (val row = rows[position]) {
                is OrgRow.FolderRow ->
                    ("folder:" + row.folder.id).hashCode().toLong()
                is OrgRow.ProjectRow ->
                    ("project:" + row.project.id).hashCode().toLong()
                is OrgRow.ProjectActionsRow ->
                    ("project-actions:" + row.project.id)
                        .hashCode().toLong()
                is OrgRow.ChatRow ->
                    ("chat:" + row.chat.id).hashCode().toLong()
                is OrgRow.AccountRow ->
                    row.account.id.hashCode().toLong()
                else -> ("org:" + position).hashCode().toLong()
            }

        override fun hasStableIds(): Boolean = true

        override fun getViewTypeCount(): Int = 4

        override fun getItemViewType(position: Int): Int =
            when (rows[position]) {
                is OrgRow.AccountRow -> 1
                is OrgRow.ChatRow -> 2
                is OrgRow.EmptyRow -> 3
                else -> 0
            }

        override fun isEnabled(position: Int): Boolean =
            rows[position] !is OrgRow.EmptyRow

        override fun areAllItemsEnabled(): Boolean = false

        override fun getSections(): Array<String> =
            sections.map { it.first }.toTypedArray()

        override fun getPositionForSection(section: Int): Int =
            sections.getOrNull(section)?.second ?: 0

        override fun getSectionForPosition(position: Int): Int {
            var result = 0
            sections.forEachIndexed { index, (_, first) ->
                if (position >= first) result = index
            }
            return result
        }

        private inner class Holder(
            val inner: LinearLayout,
            val dot: TextView,
            val avatar: TextView,
            val name: TextView,
            val status: TextView,
            val country: TextView,
            val onOff: TextView,
            val switch: SwitchCompat,
            val menu: Button
        )

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup
        ): View = when (val row = rows[position]) {
            is OrgRow.FolderRow -> orgHeaderView(
                icon = "📁",
                name = row.folder.name,
                count = row.count,
                collapsed = row.folder.collapsed,
                aggregate = row.aggregate,
                menuDescription = s(
                    "Menu folder ${row.folder.name}",
                    "Folder menu for ${row.folder.name}"
                ),
                onToggle = {
                    row.folder.collapsed = !row.folder.collapsed
                    saveOrganize()
                    refreshHub()
                },
                onMenu = { folderMenuDialog(row.folder) }
            )
            is OrgRow.UngroupedRow -> orgHeaderView(
                icon = "👥",
                name = s("Tanpa folder", "No folder"),
                count = null,
                collapsed = null,
                aggregate = null,
                menuDescription = null,
                onToggle = null,
                onMenu = null
            )
            is OrgRow.ProjectRow -> orgHeaderView(
                icon = "🗂",
                name = row.project.name,
                count = row.project.chats.size,
                collapsed = row.project.collapsed,
                aggregate = null,
                menuDescription = s(
                    "Menu project ${row.project.name}",
                    "Project menu for ${row.project.name}"
                ),
                onToggle = {
                    row.project.collapsed =
                        !row.project.collapsed
                    saveOrganize()
                    refreshProjects()
                },
                onMenu = { projectMenuDialog(row.project) }
            )
            is OrgRow.ProjectActionsRow ->
                projectActionsView(row.project)
            is OrgRow.ChatRow -> chatRowView(row.project, row.chat)
            is OrgRow.EmptyRow -> label(
                when (row.kind) {
                    OrgEmptyKind.FOLDER -> s(
                        "Belum ada akun di sini — pakai Pindah " +
                            "ke folder di menu akun.",
                        "No accounts here yet — use Move to " +
                            "folder in an account menu."
                    )
                    OrgEmptyKind.PROJECT -> s(
                        "Belum ada chat tersimpan. Mulai side " +
                            "chat baru dan chat-nya masuk ke " +
                            "sini sendiri — atau tempel link.",
                        "No saved chats yet. Start a new side " +
                            "chat and it lands here by itself — " +
                            "or paste a link."
                    )
                    OrgEmptyKind.PROJECTS -> s(
                        "Belum ada project. Project menyimpan " +
                            "side chat dari akun-akunmu di satu " +
                            "tempat, biar gampang ketemu lagi. " +
                            "Buat project pertamamu dengan " +
                            "tombol + Project di bawah.",
                        "No projects yet. A project keeps side " +
                            "chats from your accounts in one " +
                            "place, so you can find them again " +
                            "fast. Create your first with the " +
                            "+ Project button below."
                    )
                },
                13f, color = inkSecondary
            ).apply {
                setPadding(dp(28), dp(8), dp(12), dp(8))
                isSingleLine = false
                ellipsize = null
                minimumHeight = dp(44)
            }
            is OrgRow.AccountRow -> accountView(
                row.account, convertView, row.inFolder
            )
        }

        /** Header folder/project: lipat, ikon, nama, badge radar
         *  agregat (folder), jumlah, menu. Target >= 44dp. */
        private fun orgHeaderView(
            icon: String,
            name: String,
            count: Int?,
            collapsed: Boolean?,
            aggregate: AgentStatus?,
            menuDescription: String?,
            menuLabel: String = "…",
            onToggle: (() -> Unit)?,
            onMenu: (() -> Unit)?
        ): View {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(fillControl, 10)
                setPadding(dp(6), dp(2), dp(2), dp(2))
                minimumHeight = dp(48)
            }
            if (collapsed != null && onToggle != null) {
                row.addView(smallButton(
                    if (collapsed) "›" else "⌄"
                ) { onToggle() }.apply {
                    textSize = 18f
                    minWidth = dp(44)
                    minHeight = dp(44)
                    background =
                        roundedBg(Color.TRANSPARENT, 10)
                    contentDescription = if (collapsed) {
                        s("Buka $name", "Expand $name")
                    } else {
                        s("Lipat $name", "Collapse $name")
                    }
                })
            }
            row.addView(label(icon, 15f).apply {
                setPadding(dp(2), 0, dp(6), 0)
            })
            row.addView(label(name, 15f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                isSingleLine = false
                maxLines = 2
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
            })
            if (aggregate != null) {
                row.addView(label("", 10f).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(10), dp(10)
                    ).apply { marginEnd = dp(6) }
                    background = roundedBg(
                        radarDotColor(aggregate), 980
                    )
                    contentDescription =
                        agentStatusLabel(aggregate)
                })
            }
            if (count != null) {
                row.addView(label(
                    String.format(Locale.US, "%d", count),
                    12f, bold = true, color = inkSecondary
                ).apply { setPadding(dp(4), 0, dp(4), 0) })
            }
            if (onMenu != null) {
                row.addView(smallButton(menuLabel) {
                    onMenu()
                }.apply {
                    textSize = 20f
                    minWidth = dp(44)
                    minHeight = dp(44)
                    background =
                        roundedBg(Color.TRANSPARENT, 10)
                    contentDescription = menuDescription
                })
            }
            if (onToggle != null) {
                row.setOnClickListener { onToggle() }
            }
            row.contentDescription = buildString {
                append(name)
                if (count != null) {
                    append(
                        s(", $count isi", ", $count items")
                    )
                }
                agentStatusLabel(
                    aggregate ?: AgentStatus.IDLE
                )?.let { append(", $it") }
            }
            return row
        }

        /** Tombol aksi per project: jalan utama (side chat
         *  baru, terlacak otomatis) + cadangan (tempel link),
         *  selalu kelihatan — tidak terkubur di menu …. */
        private fun projectActionsView(project: Project): View {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(28), dp(4), dp(2), dp(4))
            }
            row.addView(
                smallButton(
                    s("+ Side chat baru", "+ New side chat")
                ) { newSideChatDialog(project) }.apply {
                    textSize = 14f
                    minHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f
                    ).apply { marginEnd = dp(8) }
                    contentDescription = s(
                        "Side chat baru di project ${project.name}",
                        "New side chat in project ${project.name}"
                    )
                }
            )
            row.addView(
                smallButton(s("Tempel link…", "Paste link…")) {
                    sideChatDialog(project, null)
                }.apply {
                    textSize = 14f
                    minHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                    contentDescription = s(
                        "Tempel link side chat ke project " +
                            project.name,
                        "Paste a side chat link into project " +
                            project.name
                    )
                }
            )
            return row
        }

        /** Baris side chat tersimpan: ketuk membuka di akun
         *  terkait (bangun bila tidur), menu untuk edit/pindah/
         *  hapus. Akun hilang ditandai jujur. */
        private fun chatRowView(
            project: Project,
            chat: SavedChat
        ): View {
            val account = accounts.firstOrNull {
                it.id == chat.accountId
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(28), dp(2), dp(2), dp(2))
                minimumHeight = dp(48)
            }
            row.addView(label("💬", 14f).apply {
                setPadding(0, 0, dp(8), 0)
            })
            val main = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                addView(label(chat.title, 15f).apply {
                    isSingleLine = false
                    maxLines = 2
                    ellipsize =
                        android.text.TextUtils.TruncateAt.END
                })
                addView(label(
                    account?.name ?: s(
                        "Akun sudah hilang",
                        "Account gone"
                    ),
                    12f,
                    color = if (account == null) {
                        danger
                    } else {
                        inkSecondary
                    }
                ).apply {
                    isSingleLine = true
                    ellipsize =
                        android.text.TextUtils.TruncateAt.END
                })
            }
            row.addView(main)
            row.addView(smallButton("…") {
                chatMenuDialog(project, chat)
            }.apply {
                textSize = 20f
                minWidth = dp(44)
                minHeight = dp(44)
                background = roundedBg(Color.TRANSPARENT, 10)
                contentDescription = s(
                    "Menu chat tersimpan ${chat.title}",
                    "Saved chat menu for ${chat.title}"
                )
            })
            row.setOnClickListener {
                openSavedChat(project, chat)
            }
            row.contentDescription = s(
                "Buka chat tersimpan ${chat.title} di " +
                    (account?.name ?: "akun yang sudah hilang"),
                "Open saved chat ${chat.title} in " +
                    (account?.name ?: "a missing account")
            )
            return row
        }

        private fun accountView(
            item: HubAccount,
            convertView: View?,
            inFolder: Boolean = false
        ): View {
            val holder: Holder
            val row: FrameLayout
            if (convertView == null) {
                val dot = label("", 10f).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(8), dp(8)
                    ).apply { marginEnd = dp(8) }
                }
                val avatar = label(
                    "", 13f, bold = true, color = Color.WHITE
                ).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        dp(30), dp(30)
                    )
                }
                val name = label("", 15f)
                val status = label("", 12f, color = inkSecondary)
                val main = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { marginStart = dp(10) }
                    addView(name)
                    addView(status)
                }
                // Kode negara rute global (satu rute untuk
                // semua akun), mis. SG.
                val country = label(
                    "", 11f, bold = true, color = inkSecondary
                ).apply {
                    gravity = Gravity.CENTER
                    background = roundedBg(fillControl, 8)
                    setPadding(dp(5), dp(2), dp(5), dp(2))
                    minWidth = dp(30)
                }
                val onOff = label(
                    "", 12f, bold = true, color = inkSecondary
                ).apply { setPadding(dp(4), 0, dp(2), 0) }
                val switch = SwitchCompat(this@MainActivity).apply {
                    showText = false
                    thumbTintList =
                        android.content.res.ColorStateList
                            .valueOf(Color.WHITE)
                    trackTintList =
                        android.content.res.ColorStateList(
                            arrayOf(
                                intArrayOf(
                                    android.R.attr.state_checked
                                ),
                                intArrayOf()
                            ),
                            intArrayOf(
                                Color.parseColor("#34c759"),
                                Color.argb(82, 120, 120, 128)
                            )
                        )
                }
                val menu = smallButton("…").apply {
                    textSize = 20f
                    background = roundedBg(Color.TRANSPARENT, 10)
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                }
                val inner = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(3), dp(2), dp(3))
                    addView(dot)
                    addView(avatar)
                    addView(main)
                    addView(country)
                    addView(onOff)
                    addView(switch)
                    addView(menu)
                }
                row = FrameLayout(this@MainActivity).apply {
                    setPadding(
                        if (inFolder) dp(22) else dp(2),
                        dp(1), dp(2), dp(1)
                    )
                    addView(
                        inner,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )
                }
                holder = Holder(
                    inner, dot, avatar, name, status, country,
                    onOff, switch, menu
                )
                row.tag = holder
            } else {
                row = convertView as FrameLayout
                holder = row.tag as Holder
                row.setPadding(
                    if (inFolder) dp(22) else dp(2),
                    dp(1), dp(2), dp(1)
                )
            }
            bindHolder(holder, item)
            return row
        }

        private fun bindHolder(holder: Holder, item: HubAccount) {
            val selected = item.id == activeAccountId
            val account = accounts.firstOrNull { it.id == item.id }
            holder.inner.background = roundedBg(
                if (selected) {
                    Color.argb(46, 124, 58, 237)
                } else {
                    Color.TRANSPARENT
                },
                10
            )
            // Ultra-compact, target sentuh tetap >= 44dp.
            holder.inner.minimumHeight = dp(48)
            holder.dot.background = roundedBg(
                radarDotColor(item.agentStatus), 980
            )
            holder.dot.contentDescription =
                agentStatusLabel(item.agentStatus)
            holder.avatar.text =
                item.name.trim().firstOrNull()?.uppercase() ?: "A"
            holder.avatar.setTextColor(Color.WHITE)
            holder.avatar.background = roundedBg(
                avatarColor(item.id), 980
            )
            holder.avatar.alpha = if (item.sleeping) 0.45f else 1f
            holder.name.text = if (item.pinned) {
                String.format(Locale.US, "★ %s", item.name)
            } else {
                item.name
            }
            holder.name.setTypeface(
                holder.name.typeface,
                if (selected) Typeface.BOLD else Typeface.NORMAL
            )
            holder.name.setTextColor(ink)
            // Nama boleh 2 baris: di HP sempit/font besar nama
            // panjang tidak terpotong jadi tidak terbaca.
            holder.name.isSingleLine = false
            holder.name.maxLines = 2
            holder.name.ellipsize =
                android.text.TextUtils.TruncateAt.END
            val agentLabel = agentStatusLabel(item.agentStatus)
            holder.status.text = buildString {
                if (agentLabel != null) {
                    append(agentLabel)
                    append(" · ")
                }
                append(
                    if (item.sleeping) {
                        s("Tidur (hemat RAM)", "Sleeping (saving RAM)")
                    } else {
                        sessionStatusLabel(
                            item.sessionStatus, uiLang
                        )
                    }
                )
                append(" · ")
                append(
                    relativeTimeShort(
                        item.lastActiveMs,
                        System.currentTimeMillis(), uiLang
                    )
                )
            }
            // Status agent ("Menunggu persetujuanmu") tidak boleh
            // ter-ellipsize hilang: bungkus sampai 3 baris.
            holder.status.isSingleLine = false
            holder.status.maxLines = 3
            holder.status.ellipsize =
                android.text.TextUtils.TruncateAt.END
            val eff = currentEffectiveIsolation()
            val code = countryCodeForRoute(
                eff.timeZone, eff.language
            )
            holder.country.text = code ?: "—"
            holder.country.contentDescription = if (code != null) {
                s(
                    "Kode negara rute: $code",
                    "Route country code: $code"
                )
            } else {
                s(
                    "Kode negara rute tidak diketahui",
                    "Route country code unknown"
                )
            }
            val on = !item.sleeping
            holder.onOff.text = if (on) "On" else "Off"
            // Lepas listener sebelum bind: baris recycle tidak
            // boleh menembakkan tidur/bangun akun sebelumnya.
            holder.switch.setOnCheckedChangeListener(null)
            holder.switch.isChecked = on
            holder.switch.minHeight = dp(44)
            holder.switch.minWidth = dp(52)
            holder.switch.contentDescription = if (on) {
                s(
                    "Akun ${item.name} bangun. Matikan (Off) " +
                        "untuk menidurkannya dan hemat RAM; " +
                        "login tetap tersimpan.",
                    "Account ${item.name} is awake. Turn Off " +
                        "to sleep it and save RAM; the login " +
                        "stays saved."
                )
            } else {
                s(
                    "Akun ${item.name} tidur untuk hemat RAM. " +
                        "Nyalakan (On) untuk membangunkannya; " +
                        "tanpa login ulang.",
                    "Account ${item.name} is sleeping to save " +
                        "RAM. Turn On to wake it; no sign-in again."
                )
            }
            holder.switch.setOnCheckedChangeListener { _, checked ->
                val target = accounts.firstOrNull {
                    it.id == item.id
                } ?: return@setOnCheckedChangeListener
                if (checked) wakeAccount(target)
                else sleepAccount(target)
            }
            holder.menu.minWidth = dp(44)
            holder.menu.minimumWidth = dp(44)
            holder.menu.minHeight = dp(44)
            holder.menu.contentDescription = s(
                "Menu akun ${item.name}",
                "Account menu for ${item.name}"
            )
            holder.menu.setOnClickListener {
                account?.let { accountMenuDialog(it) }
            }
            // Ketuk baris = pindah akun. Listener eksplisit di
            // inner: anak clickable (switch/menu) tidak boleh
            // menelan ketukan nama/avatar.
            holder.inner.setOnClickListener { switchAccount(item.id) }
            holder.inner.contentDescription = buildString {
                append(item.name)
                if (item.pinned) {
                    append(s(", di-pin", ", pinned"))
                }
                agentLabel?.let { append(", $it") }
                append(
                    if (item.sleeping) {
                        s(", tidur", ", sleeping")
                    } else {
                        s(", bangun", ", awake")
                    }
                )
            }
        }
    }

    /** Pin/unpin: pin selalu di atas daftar hub. */
    private fun togglePin(account: Account) {
        account.pinned = !account.pinned
        saveAccounts()
        renderAccounts()
        toast(
            if (account.pinned) {
                s(
                    "Akun ${account.name} di-pin di atas.",
                    "Account ${account.name} pinned on top."
                )
            } else {
                s(
                    "Pin akun ${account.name} dilepas.",
                    "Account ${account.name} unpinned."
                )
            }
        )
    }

    // ---------------- Folder + project + side chat ----------------

    /** Dialog nama folder/project: kosong = error jujur, dialog
     *  tetap terbuka (tidak mengarang nama bawaan). */
    private fun orgNameDialog(
        title: String,
        initial: String,
        onOk: (String) -> Unit
    ) {
        if (isFinishing || isDestroyed) return
        val input = EditText(this).apply {
            setText(initial)
            setSelection(text.length)
            hint = s("Nama", "Name")
            isSingleLine = true
            minHeight = dp(52)
            textSize = 16f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(s("Simpan", "Save"), null)
            .setNegativeButton(s("Batal", "Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val name = cleanOrgName(input.text.toString())
                if (name == null) {
                    input.error = s(
                        "Tulis namanya dulu.",
                        "Write a name first."
                    )
                    return@setOnClickListener
                }
                dialog.dismiss()
                onOk(name)
            }
    }

    private fun createFolderDialog() {
        if (folders.size >= MAX_FOLDERS) {
            toast(
                s(
                    "Sudah jumlah folder maksimum.",
                    "That is the maximum number of folders."
                )
            )
            return
        }
        orgNameDialog(
            s("Folder baru", "New folder"), ""
        ) { name ->
            folders.add(
                AccountFolder(
                    UUID.randomUUID().toString(), name
                )
            )
            saveOrganize()
            renderAccounts()
            toast(
                s(
                    "Folder “$name” dibuat. Pindahkan akun " +
                        "lewat menu akun → Pindah ke folder.",
                    "Folder “$name” created. Move accounts " +
                        "via account menu → Move to folder."
                )
            )
        }
    }

    private fun createProjectDialog() {
        if (projects.size >= MAX_PROJECTS) {
            toast(
                s(
                    "Sudah jumlah project maksimum.",
                    "That is the maximum number of projects."
                )
            )
            return
        }
        orgNameDialog(
            s("Project baru", "New project"), ""
        ) { name ->
            projects.add(
                Project(UUID.randomUUID().toString(), name)
            )
            saveOrganize()
            // Mendarat di layar Project dengan project baru
            // kelihatan (pencarian lama dibersihkan).
            projectsQuery = ""
            projectsSearchInput?.setText("")
            renderAccounts()
            showTab(DeckTab.PROJECTS)
            toast(
                s(
                    "Project “$name” dibuat. Mulai side chat " +
                        "baru, atau tempel link.",
                    "Project “$name” created. Start a new " +
                        "side chat, or paste a link."
                )
            )
        }
    }

    private fun folderMenuDialog(folder: AccountFolder) {
        val index = folders.indexOfFirst { it.id == folder.id }
        if (index < 0) return
        val count = accounts.count { it.folderId == folder.id }
        val choices = mutableListOf(
            s("Ganti nama folder", "Rename folder")
        )
        if (index > 0) {
            choices.add(s("Pindah lebih awal", "Move earlier"))
        }
        if (index < folders.size - 1) {
            choices.add(s("Pindah lebih akhir", "Move later"))
        }
        choices.add(s("Hapus folder", "Delete folder"))
        choiceDialog(
            title = folder.name,
            message = s(
                "$count akun di folder ini.",
                "$count account(s) in this folder."
            ),
            choices = choices,
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            when (choices[which]) {
                s("Ganti nama folder", "Rename folder") ->
                    orgNameDialog(
                        s("Ganti nama folder", "Rename folder"),
                        folder.name
                    ) { name ->
                        folder.name = name
                        saveOrganize()
                        renderAccounts()
                    }
                s("Pindah lebih awal", "Move earlier") -> {
                    folders.removeAt(index)
                    folders.add(index - 1, folder)
                    saveOrganize()
                    renderAccounts()
                }
                s("Pindah lebih akhir", "Move later") -> {
                    folders.removeAt(index)
                    folders.add(index + 1, folder)
                    saveOrganize()
                    renderAccounts()
                }
                else -> {
                    val capture = captureOrganize()
                    AlertDialog.Builder(this)
                        .setTitle(
                            s(
                                "Hapus folder “${folder.name}”?",
                                "Delete folder “${folder.name}”?"
                            )
                        )
                        .setMessage(
                            s(
                                "$count akun di dalamnya tidak " +
                                    "ikut terhapus — mereka " +
                                    "kembali ke daftar tanpa " +
                                    "folder.",
                                "The $count account(s) inside " +
                                    "are not deleted — they move " +
                                    "back to the ungrouped list."
                            )
                        )
                        .setPositiveButton(
                            s("Hapus", "Delete")
                        ) { _, _ ->
                            folders.removeAll { it.id == folder.id }
                            accounts.forEach {
                                if (it.folderId == folder.id) {
                                    it.folderId = null
                                }
                            }
                            saveOrganize()
                            renderAccounts()
                            showUndoBar(
                                s(
                                    "Folder “${folder.name}” " +
                                        "dihapus. Akunnya " +
                                        "sekarang tanpa folder.",
                                    "Folder “${folder.name}” " +
                                        "deleted. Its accounts " +
                                        "are ungrouped now."
                                ),
                                capture
                            )
                        }
                        .setNegativeButton(
                            s("Batal", "Cancel"), null
                        )
                        .show()
                }
            }
        }
    }

    private fun projectMenuDialog(project: Project) {
        val index = projects.indexOfFirst { it.id == project.id }
        if (index < 0) return
        val choices = mutableListOf(
            s("Side chat baru…", "New side chat…"),
            s("Simpan chat saat ini…", "Save current chat…"),
            s(
                "Tambah side chat (tempel link)…",
                "Add side chat (paste link)…"
            ),
            s("Ganti nama project", "Rename project")
        )
        if (index > 0) {
            choices.add(s("Pindah lebih awal", "Move earlier"))
        }
        if (index < projects.size - 1) {
            choices.add(s("Pindah lebih akhir", "Move later"))
        }
        choices.add(s("Hapus project", "Delete project"))
        choiceDialog(
            title = project.name,
            message = s(
                "${project.chats.size} chat tersimpan.",
                "${project.chats.size} saved chat(s)."
            ),
            choices = choices,
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            when (choices[which]) {
                s("Side chat baru…", "New side chat…") ->
                    newSideChatDialog(project)
                s("Simpan chat saat ini…", "Save current chat…") ->
                    saveCurrentChatDialog(project)
                s(
                    "Tambah side chat (tempel link)…",
                    "Add side chat (paste link)…"
                ) -> sideChatDialog(project, null)
                s("Ganti nama project", "Rename project") ->
                    orgNameDialog(
                        s("Ganti nama project", "Rename project"),
                        project.name
                    ) { name ->
                        project.name = name
                        saveOrganize()
                        renderAccounts()
                    }
                s("Pindah lebih awal", "Move earlier") -> {
                    projects.removeAt(index)
                    projects.add(index - 1, project)
                    saveOrganize()
                    renderAccounts()
                }
                s("Pindah lebih akhir", "Move later") -> {
                    projects.removeAt(index)
                    projects.add(index + 1, project)
                    saveOrganize()
                    renderAccounts()
                }
                else -> {
                    val capture = captureOrganize()
                    AlertDialog.Builder(this)
                        .setTitle(
                            s(
                                "Hapus project “${project.name}”?",
                                "Delete project “${project.name}”?"
                            )
                        )
                        .setMessage(
                            s(
                                "${project.chats.size} side " +
                                    "chat tersimpan di dalamnya " +
                                    "ikut terhapus. Akun dan " +
                                    "chat aslinya di Muse tidak " +
                                    "disentuh.",
                                "Its ${project.chats.size} " +
                                    "saved side chat(s) are " +
                                    "deleted too. The accounts " +
                                    "and real chats in Muse are " +
                                    "not touched."
                            )
                        )
                        .setPositiveButton(
                            s("Hapus", "Delete")
                        ) { _, _ ->
                            projects.removeAll {
                                it.id == project.id
                            }
                            saveOrganize()
                            renderAccounts()
                            showUndoBar(
                                s(
                                    "Project “${project.name}” " +
                                        "dihapus.",
                                    "Project “${project.name}” " +
                                        "deleted."
                                ),
                                capture
                            )
                        }
                        .setNegativeButton(
                            s("Batal", "Cancel"), null
                        )
                        .show()
                }
            }
        }
    }


    /**
     * Side chat baru per project: pilih akun (+ judul opsional),
     * akun dibuka ke halaman chat baru muse.ai, URL WebView
     * dilacak otomatis, chat yang tercipta didaftarkan ke
     * project — tanpa menyalin link. Tempel link tetap ada
     * sebagai cadangan di tombol/menu project.
     */
    private fun newSideChatDialog(project: Project) {
        if (isFinishing || isDestroyed) return
        if (projects.none { it.id == project.id }) return
        if (newChatTracking != null) {
            toast(
                s(
                    "Side chat baru lain masih dilacak. " +
                        "Selesaikan atau batalkan dulu (lihat " +
                        "banner).",
                    "Another new side chat is still being " +
                        "tracked. Finish or cancel it first " +
                        "(see the banner)."
                )
            )
            return
        }
        if (accounts.isEmpty()) {
            toast(
                s(
                    "Tambah akun dulu — side chat tinggal di " +
                        "salah satu akunmu.",
                    "Add an account first — a side chat lives " +
                        "in one of your accounts."
                )
            )
            return
        }
        if (project.chats.size >= MAX_CHATS_PER_PROJECT) {
            toast(s("Project ini penuh.", "That project is full."))
            return
        }
        var chosenAccountId = activeAccountId
            ?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.first().id
        val titleInput = EditText(this).apply {
            hint = s(
                "Judul (opsional — bisa diganti nanti)",
                "Title (optional — you can rename it later)"
            )
            isSingleLine = true
            minHeight = dp(52)
            textSize = 16f
        }
        lateinit var accountButton: Button
        fun accountLabel(account: Account): String =
            account.name + if (account.sleeping) {
                s(" (tidur, akan dibangunkan)",
                    " (sleeping, will wake)")
            } else {
                ""
            }
        accountButton = smallButton("") {
            choiceDialog(
                title = s("Akun", "Account"),
                message = s(
                    "Chat baru dibuka di WebView akun ini.",
                    "The new chat opens in this account's WebView."
                ),
                choices = accounts.map { accountLabel(it) },
                negativeLabel = s("Batal", "Cancel")
            ) { which ->
                chosenAccountId = accounts[which].id
                accountButton.text = s(
                    "Akun: ${accountLabel(accounts[which])}",
                    "Account: ${accountLabel(accounts[which])}"
                )
            }
        }.apply {
            minHeight = dp(52)
            textSize = 15f
            val chosen = accounts.first { it.id == chosenAccountId }
            text = s(
                "Akun: ${accountLabel(chosen)}",
                "Account: ${accountLabel(chosen)}"
            )
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(
                label(
                    s(
                        "Pilih akunnya. Muse Deck membuka " +
                            "halaman chat baru akun itu; kirim " +
                            "pesan pertamamu di sana dan " +
                            "chat-nya tersimpan ke project ini " +
                            "sendiri — tanpa menyalin link. " +
                            "Jangan buka chat lama selagi " +
                            "menunggu, nanti chat itu yang " +
                            "tersimpan.",
                        "Pick the account. Muse Deck opens " +
                            "its new-chat page; send your " +
                            "first message there and the chat " +
                            "is saved into this project by " +
                            "itself — no link to copy. Please " +
                            "do not open an old chat while " +
                            "waiting, or that one gets saved " +
                            "instead."
                    ),
                    14f, color = inkSecondary
                ).apply {
                    isSingleLine = false
                    ellipsize = null
                }
            )
            addView(
                label(s("Akun", "Account"), 13f, bold = true)
                    .apply { setPadding(0, dp(12), 0, dp(4)) }
            )
            addView(accountButton)
            addView(
                label(
                    s(
                        "Judul (opsional — bisa diganti nanti)",
                        "Title (optional — you can rename it later)"
                    ),
                    13f, bold = true
                ).apply { setPadding(0, dp(12), 0, 0) }
            )
            addView(titleInput)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(
                s(
                    "Side chat baru di “${project.name}”",
                    "New side chat in “${project.name}”"
                )
            )
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(
                s("Buka chat baru", "Open new chat"), null
            )
            .setNegativeButton(s("Batal", "Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val account = accounts.firstOrNull {
                    it.id == chosenAccountId
                }
                if (account == null) {
                    toast(
                        s(
                            "Pilih akunnya dulu.",
                            "Choose an account first."
                        )
                    )
                    return@setOnClickListener
                }
                val typed = cleanChatTitle(
                    titleInput.text.toString()
                )
                val date = java.text.SimpleDateFormat(
                    "d MMM HH:mm",
                    if (uiLang == UiLanguage.INDONESIAN) {
                        java.util.Locale("id", "ID")
                    } else {
                        java.util.Locale.UK
                    }
                ).format(java.util.Date())
                val title = typed ?: s(
                    "Side chat $date", "Side chat $date"
                )
                dialog.dismiss()
                startNewSideChatTracking(project, account, title)
            }
    }

    /** Mulai pelacakan: bangunkan/pindah akun, buka halaman
     *  side chat baru (/thread/new — bukan beranda, yang
     *  redirect ke main chat) di WebView akun terpilih, poll
     *  URL sampai chat tercipta (/thread/<uuid>), timeout,
     *  atau dibatalkan. Rute terblokir = fail-closed, halaman
     *  tidak dimuat sampai rute aman. */
    private fun startNewSideChatTracking(
        project: Project,
        account: Account,
        title: String
    ) {
        if (newChatTracking != null) {
            toast(
                s(
                    "Side chat baru lain masih dilacak. " +
                        "Selesaikan atau batalkan dulu (lihat " +
                        "banner).",
                    "Another new side chat is still being " +
                        "tracked. Finish or cancel it first " +
                        "(see the banner)."
                )
            )
            return
        }
        val liveProject = projects.firstOrNull {
            it.id == project.id
        }
        if (liveProject == null) {
            toast(
                s(
                    "Pelacakan berhenti: project itu sudah " +
                        "tidak ada. Tidak ada yang tersimpan.",
                    "Tracking stopped: that project no longer " +
                        "exists. Nothing was saved."
                )
            )
            return
        }
        if (liveProject.chats.size >= MAX_CHATS_PER_PROJECT) {
            toast(s("Project ini penuh.", "That project is full."))
            return
        }
        // Baseline sebelum pindah: halaman chat baru itu
        // sendiri, beranda, dan tempat akun berada sekarang
        // (lastUrl — Android tidak menyimpan last_url persisten
        // seperti desktop; URL WebView saat ini padanannya, dan
        // bisa jadi main chat-nya, yang tidak boleh tertangkap).
        // Jendela tenang di poll menambah tempat mendaratnya.
        val lastUrl = webViews[account.id]?.url
        val baseline = mutableListOf(
            NEW_SIDE_CHAT_URL, HOME_URL, "$HOME_URL/"
        )
        lastUrl?.let { baseline.add(it) }
        // switchAccount membangunkan akun tidur + ke tab Chat.
        switchAccount(account.id)
        if (activeAccountId != account.id ||
            webViews[account.id] == null
        ) {
            toast(
                s(
                    "Halaman akun itu belum bisa dibuka. Coba " +
                        "buka akunnya dulu, lalu ulangi.",
                    "That account's page could not be opened " +
                        "yet. Try opening the account first, " +
                        "then retry."
                )
            )
            return
        }
        val blocked = vpnState.blocked
        val tracking = NewChatTracking(
            id = UUID.randomUUID().toString(),
            projectId = liveProject.id,
            projectName = liveProject.name,
            accountId = account.id,
            accountName = account.name,
            title = title,
            expiresAtMs = System.currentTimeMillis() +
                NEW_CHAT_TRACKING_MS,
            baseline = baseline,
            settleUntilMs = System.currentTimeMillis() +
                NEW_CHAT_SETTLE_MS,
            newChatLoadPending = blocked
        )
        newChatTracking = tracking
        if (!blocked) {
            webViews[account.id]?.loadUrl(NEW_SIDE_CHAT_URL)
        }
        refreshTrackingBanner()
        toast(
            if (blocked) {
                s(
                    "Rute sedang terblokir (fail-closed). " +
                        "Halaman chat baru dibuka begitu rute " +
                        "aman; pelacakan ke “${liveProject.name}” " +
                        "sudah jalan.",
                    "The route is blocked (fail-closed). The " +
                        "new-chat page opens once the route is " +
                        "safe; tracking into " +
                        "“${liveProject.name}” is running."
                )
            } else {
                s(
                    "Halaman chat baru terbuka di ${account.name}. " +
                        "Kirim pesan pertamamu — chat-nya " +
                        "tersimpan ke “${liveProject.name}” " +
                        "sendiri.",
                    "New-chat page open in ${account.name}. " +
                        "Send your first message — the chat " +
                        "saves into “${liveProject.name}” by " +
                        "itself."
                )
            }
        )
        mainHandler.postDelayed(
            { pollNewSideChat(tracking.id) }, NEW_CHAT_POLL_MS
        )
    }

    /** Batalkan pelacakan. Halaman chat tetap apa adanya;
     *  tidak ada yang didaftarkan. */
    private fun cancelNewSideChatTracking() {
        if (newChatTracking == null) return
        newChatTracking = null
        hideTrackingBanner()
        toast(
            s(
                "Pelacakan dibatalkan. Tidak ada yang " +
                    "tersimpan; halaman chat tetap seperti " +
                    "sekarang.",
                "Tracking cancelled. Nothing was saved; the " +
                    "chat page stays as it is."
            )
        )
    }

    /** Akhiri pelacakan dengan hasil jujur (toast + banner). */
    private fun finishNewSideChatTracking(
        tracking: NewChatTracking,
        message: String,
        resultActionLabel: String? = null,
        resultAction: (() -> Unit)? = null
    ) {
        if (newChatTracking?.id != tracking.id) return
        newChatTracking = null
        toast(message)
        if (resultActionLabel != null && resultAction != null) {
            showTrackingResultBanner(
                message, resultActionLabel, resultAction
            )
        } else {
            hideTrackingBanner()
        }
        renderAccounts()
    }

    /**
     * Poll URL WebView akun yang dilacak sampai URL chat yang
     * tercipta muncul (stabil dua poll berturut-turut), batas
     * waktu lewat, atau project/akun hilang/ditidurkan. Aturan
     * tangkapnya captureCandidate (Organize.kt, ter-unit-test);
     * loop ini hanya mengurus waktu, baseline, penyimpanan.
     */
    private fun pollNewSideChat(id: String) {
        val tracking = newChatTracking
        if (tracking == null || tracking.id != id) return
        fun again() {
            mainHandler.postDelayed(
                { pollNewSideChat(id) }, NEW_CHAT_POLL_MS
            )
        }
        if (System.currentTimeMillis() >= tracking.expiresAtMs) {
            val project = projects.firstOrNull {
                it.id == tracking.projectId
            }
            finishNewSideChatTracking(
                tracking,
                s(
                    "Chat baru tidak muncul tepat waktu, jadi " +
                        "tidak ada yang tersimpan. Coba lagi, " +
                        "atau tempel link-nya ke project.",
                    "No new chat appeared in time, so nothing " +
                        "was saved. Try again, or paste the " +
                        "link into the project instead."
                ),
                resultActionLabel = if (project != null) {
                    s("Tempel link…", "Paste link…")
                } else {
                    null
                },
                resultAction = if (project != null) {
                    { sideChatDialog(project, null) }
                } else {
                    null
                }
            )
            return
        }
        // Project/akun bisa dihapus/ditidurkan selagi menunggu;
        // akhiri dengan jujur, jangan menangkap ke kehampaan.
        val project = projects.firstOrNull {
            it.id == tracking.projectId
        }
        val account = accounts.firstOrNull {
            it.id == tracking.accountId
        }
        when {
            project == null -> {
                finishNewSideChatTracking(
                    tracking,
                    s(
                        "Pelacakan berhenti: project itu sudah " +
                            "tidak ada. Tidak ada yang tersimpan.",
                        "Tracking stopped: that project no " +
                            "longer exists. Nothing was saved."
                    )
                )
                return
            }
            account == null -> {
                finishNewSideChatTracking(
                    tracking,
                    s(
                        "Pelacakan berhenti: akun itu sudah " +
                            "tidak ada. Tidak ada yang tersimpan.",
                        "Tracking stopped: that account no " +
                            "longer exists. Nothing was saved."
                    )
                )
                return
            }
            account.sleeping -> {
                finishNewSideChatTracking(
                    tracking,
                    s(
                        "Pelacakan berhenti: akunnya " +
                            "ditidurkan. Tidak ada yang " +
                            "tersimpan — bangunkan lalu coba lagi.",
                        "Tracking stopped: the account was put " +
                            "to sleep. Nothing was saved — wake " +
                            "it and try again."
                    )
                )
                return
            }
        }
        val liveProject = project ?: return
        refreshTrackingBanner()
        if (tracking.newChatLoadPending) {
            // Fail-closed: halaman chat baru baru dimuat begitu
            // rute terbukti aman; batas waktu tetap jalan.
            if (!vpnState.blocked) {
                tracking.newChatLoadPending = false
                tracking.settleUntilMs =
                    System.currentTimeMillis() +
                        NEW_CHAT_SETTLE_MS
                webViews[tracking.accountId]
                    ?.loadUrl(NEW_SIDE_CHAT_URL)
            }
            again()
            return
        }
        val url = webViews[tracking.accountId]?.url
        if (url == null) {
            again() // WebView masih dibuat; batas tetap jalan
            return
        }
        if (looksLikeSignInUrl(url)) {
            // Detour login: halaman sesudahnya adalah pendaratan,
            // bukan chat yang tercipta — tenang ulang.
            tracking.signInSeen = true
            tracking.candidateUrl = null
            tracking.candidateCount = 0
            if (url !in tracking.baseline) {
                tracking.baseline.add(url)
            }
            tracking.settleUntilMs = System.currentTimeMillis() +
                NEW_CHAT_SETTLE_MS
            again()
            return
        }
        if (tracking.signInSeen ||
            System.currentTimeMillis() < tracking.settleUntilMs
        ) {
            tracking.signInSeen = false
            if (url !in tracking.baseline) {
                tracking.baseline.add(url)
            }
            again()
            return
        }
        val found = captureCandidate(url, tracking.baseline)
        if (found == null) {
            tracking.candidateUrl = null
            tracking.candidateCount = 0
            again()
            return
        }
        // URL yang sama dua kali berturut-turut: rantai redirect
        // tidak boleh mengarsipkan lompatan pertamanya.
        val stable = if (tracking.candidateUrl == found) {
            tracking.candidateCount + 1
        } else {
            1
        }
        tracking.candidateUrl = found
        tracking.candidateCount = stable
        if (stable < 2) {
            again()
            return
        }
        // Tertangkap: validasi + simpan persis seperti link
        // tempel. URL sama sudah di project ini = sudah
        // tersimpan, tidak pernah dobel.
        if (liveProject.chats.any { sameChatUrl(it.url, found) }) {
            finishNewSideChatTracking(
                tracking,
                s(
                    "Chat itu sudah tersimpan di " +
                        "“${liveProject.name}”, jadi tidak ditambah " +
                        "dobel.",
                    "That chat was already saved in " +
                        "“${liveProject.name}”, so no duplicate " +
                        "was added."
                )
            )
            return
        }
        if (liveProject.chats.size >= MAX_CHATS_PER_PROJECT) {
            finishNewSideChatTracking(
                tracking,
                s(
                    "Project itu penuh, jadi chat barunya " +
                        "tidak bisa disimpan di sana.",
                    "That project is full, so the new chat " +
                        "could not be saved there."
                )
            )
            return
        }
        val capture = captureOrganize()
        val chat = SavedChat(
            UUID.randomUUID().toString(),
            tracking.title, found, tracking.accountId
        )
        liveProject.chats.add(chat)
        liveProject.collapsed = false
        saveOrganize()
        finishNewSideChatTracking(
            tracking,
            s(
                "✓ “${tracking.title}” tersimpan ke project " +
                    "“${liveProject.name}”.",
                "✓ “${tracking.title}” saved into project " +
                    "“${liveProject.name}”."
            ),
            resultActionLabel = s("Urungkan", "Undo"),
            resultAction = { restoreOrganize(capture) }
        )
    }

    /** Simpan halaman akun aktif saat ini sebagai side chat. */
    private fun saveCurrentChatDialog(project: Project) {
        val active = accounts.firstOrNull {
            it.id == activeAccountId
        }
        val url = activeWebView()?.url
        if (active == null || active.sleeping || url == null ||
            !isValidMuseChatUrl(url) ||
            url.contains("/login") || url.contains("/signin")
        ) {
            toast(
                s(
                    "Buka akun dan chat muse.ai-nya dulu, " +
                        "baru simpan di sini.",
                    "Open an account and its muse.ai chat " +
                        "first, then save it here."
                )
            )
            return
        }
        if (project.chats.size >= MAX_CHATS_PER_PROJECT) {
            toast(s("Project ini penuh.", "That project is full."))
            return
        }
        orgNameDialog(
            s(
                "Simpan chat saat ini ke “${project.name}”",
                "Save current chat to “${project.name}”"
            ),
            ""
        ) { title ->
            project.chats.add(
                SavedChat(
                    UUID.randomUUID().toString(),
                    cleanChatTitle(title) ?: title,
                    url,
                    active.id
                )
            )
            saveOrganize()
            renderAccounts()
            toast(
                s(
                    "Side chat “$title” tersimpan.",
                    "Side chat “$title” saved."
                )
            )
        }
    }

    /** Tambah (chat=null) / edit side chat: judul, link
     *  muse.ai, akun terkait. Error tetap di dialog. */
    private fun sideChatDialog(project: Project, chat: SavedChat?) {
        if (isFinishing || isDestroyed) return
        if (chat == null && accounts.isEmpty()) {
            toast(
                s(
                    "Tambah akun dulu — side chat tinggal di " +
                        "salah satu akunmu.",
                    "Add an account first — a side chat lives " +
                        "in one of your accounts."
                )
            )
            return
        }
        if (chat == null &&
            project.chats.size >= MAX_CHATS_PER_PROJECT
        ) {
            toast(s("Project ini penuh.", "That project is full."))
            return
        }
        var chosenAccountId = chat?.accountId
            ?.takeIf { id -> accounts.any { it.id == id } }
            ?: activeAccountId
            ?: accounts.firstOrNull()?.id
            ?: ""
        val titleInput = EditText(this).apply {
            setText(chat?.title ?: "")
            hint = s(
                "Judul, mis. Thread rencana launching",
                "Title, e.g. Launch plan thread"
            )
            isSingleLine = true
            minHeight = dp(52)
            textSize = 16f
        }
        val urlInput = EditText(this).apply {
            setText(chat?.url ?: "")
            hint = "https://muse.ai/…"
            isSingleLine = true
            minHeight = dp(52)
            textSize = 16f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType
                    .TYPE_TEXT_VARIATION_URI
        }
        lateinit var accountButton: Button
        accountButton = smallButton("") {
            choiceDialog(
                title = s(
                    "Akun yang membukanya",
                    "Account that opens it"
                ),
                message = s(
                    "Chat dibuka di WebView akun ini.",
                    "The chat opens in this account's WebView."
                ),
                choices = accounts.map { it.name },
                negativeLabel = s("Batal", "Cancel")
            ) { which ->
                chosenAccountId = accounts[which].id
                accountButton.text = s(
                    "Akun: ${accounts[which].name}",
                    "Account: ${accounts[which].name}"
                )
            }
        }.apply {
            minHeight = dp(52)
            textSize = 15f
            val name = accounts.firstOrNull {
                it.id == chosenAccountId
            }?.name ?: s("pilih akun", "choose account")
            text = s("Akun: $name", "Account: $name")
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(label(s("Judul", "Title"), 13f, bold = true))
            addView(titleInput)
            addView(
                label(s("Link muse.ai", "muse.ai link"), 13f, bold = true)
                    .apply { setPadding(0, dp(10), 0, 0) }
            )
            addView(urlInput)
            addView(
                label(
                    s("Akun yang membukanya", "Account that opens it"),
                    13f, bold = true
                ).apply { setPadding(0, dp(10), 0, dp(4)) }
            )
            addView(accountButton)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(
                if (chat == null) {
                    s("Tambah side chat", "Add side chat")
                } else {
                    s("Edit side chat", "Edit side chat")
                }
            )
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(s("Simpan", "Save"), null)
            .setNegativeButton(s("Batal", "Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val title = cleanChatTitle(
                    titleInput.text.toString()
                )
                if (title == null) {
                    titleInput.error = s(
                        "Tulis judulnya dulu.",
                        "Write a title first."
                    )
                    return@setOnClickListener
                }
                val url = urlInput.text.toString().trim()
                if (!isValidMuseChatUrl(url)) {
                    urlInput.error = s(
                        "Hanya link https://muse.ai yang " +
                            "bisa disimpan.",
                        "Only https://muse.ai links can " +
                            "be saved."
                    )
                    return@setOnClickListener
                }
                if (accounts.none { it.id == chosenAccountId }) {
                    toast(
                        s(
                            "Pilih akunnya dulu.",
                            "Choose an account first."
                        )
                    )
                    return@setOnClickListener
                }
                if (chat == null) {
                    project.chats.add(
                        SavedChat(
                            UUID.randomUUID().toString(),
                            title, url, chosenAccountId
                        )
                    )
                } else {
                    chat.title = title
                    chat.url = url
                    chat.accountId = chosenAccountId
                }
                saveOrganize()
                renderAccounts()
                dialog.dismiss()
                toast(
                    s(
                        "Side chat “$title” tersimpan.",
                        "Side chat “$title” saved."
                    )
                )
            }
    }

    private fun chatMenuDialog(project: Project, chat: SavedChat) {
        val index = project.chats.indexOfFirst { it.id == chat.id }
        if (index < 0) return
        val choices = mutableListOf(
            s("Edit side chat…", "Edit side chat…")
        )
        if (index > 0) {
            choices.add(s("Pindah lebih awal", "Move earlier"))
        }
        if (index < project.chats.size - 1) {
            choices.add(s("Pindah lebih akhir", "Move later"))
        }
        if (projects.size > 1) {
            choices.add(
                s("Pindah ke project…", "Move to project…")
            )
        }
        choices.add(s("Hapus side chat", "Delete side chat"))
        choiceDialog(
            title = chat.title,
            message = chat.url,
            choices = choices,
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            when (choices[which]) {
                s("Edit side chat…", "Edit side chat…") ->
                    sideChatDialog(project, chat)
                s("Pindah lebih awal", "Move earlier") -> {
                    project.chats.removeAt(index)
                    project.chats.add(index - 1, chat)
                    saveOrganize()
                    renderAccounts()
                }
                s("Pindah lebih akhir", "Move later") -> {
                    project.chats.removeAt(index)
                    project.chats.add(index + 1, chat)
                    saveOrganize()
                    renderAccounts()
                }
                s("Pindah ke project…", "Move to project…") -> {
                    val targets = projects.filter {
                        it.id != project.id
                    }
                    val capture = captureOrganize()
                    choiceDialog(
                        title = s(
                            "Pindah “${chat.title}” ke project",
                            "Move “${chat.title}” to project"
                        ),
                        message = s(
                            "Pilih project tujuan.",
                            "Choose the target project."
                        ),
                        choices = targets.map { it.name },
                        negativeLabel = s("Batal", "Cancel")
                    ) { targetIndex ->
                        val target = targets[targetIndex]
                        if (target.chats.size >=
                            MAX_CHATS_PER_PROJECT
                        ) {
                            toast(
                                s(
                                    "Project itu penuh.",
                                    "That project is full."
                                )
                            )
                            return@choiceDialog
                        }
                        project.chats.removeAll { it.id == chat.id }
                        target.chats.add(chat)
                        saveOrganize()
                        renderAccounts()
                        showUndoBar(
                            s(
                                "“${chat.title}” dipindah ke " +
                                    "project “${target.name}”.",
                                "“${chat.title}” moved to " +
                                    "project “${target.name}”."
                            ),
                            capture
                        )
                    }
                }
                else -> {
                    val capture = captureOrganize()
                    AlertDialog.Builder(this)
                        .setTitle(
                            s(
                                "Hapus chat tersimpan " +
                                    "“${chat.title}”?",
                                "Delete saved chat " +
                                    "“${chat.title}”?"
                            )
                        )
                        .setMessage(
                            s(
                                "Hanya shortcut tersimpannya " +
                                    "yang dihapus. Chat aslinya " +
                                    "di Muse tetap ada.",
                                "Only the saved shortcut is " +
                                    "deleted. The real chat in " +
                                    "Muse stays."
                            )
                        )
                        .setPositiveButton(
                            s("Hapus", "Delete")
                        ) { _, _ ->
                            project.chats.removeAll {
                                it.id == chat.id
                            }
                            saveOrganize()
                            renderAccounts()
                            showUndoBar(
                                s(
                                    "Chat tersimpan " +
                                        "“${chat.title}” dihapus.",
                                    "Saved chat “${chat.title}” " +
                                        "deleted."
                                ),
                                capture
                            )
                        }
                        .setNegativeButton(
                            s("Batal", "Cancel"), null
                        )
                        .show()
                }
            }
        }
    }

    /** Buka side chat di akun terkait: bangunkan bila tidur,
     *  muat link di WebView akun itu. Rute terblokir =
     *  fail-closed, link menunggu rute aman (tidak dibuka di
     *  browser sistem, tidak bocor direct). */
    private fun openSavedChat(project: Project, chat: SavedChat) {
        val account = accounts.firstOrNull {
            it.id == chat.accountId
        }
        if (account == null) {
            AlertDialog.Builder(this)
                .setTitle(
                    s(
                        "Akun chat ini sudah hilang",
                        "This chat's account is gone"
                    )
                )
                .setMessage(
                    s(
                        "“${chat.title}” terhubung ke akun " +
                            "yang sudah tidak ada, jadi tidak " +
                            "bisa dibuka. Edit untuk memilih " +
                            "akun lain, atau hapus shortcut-nya.",
                        "“${chat.title}” was linked to an " +
                            "account that no longer exists, " +
                            "so it cannot be opened. Edit it " +
                            "to choose another account, or " +
                            "delete the shortcut."
                    )
                )
                .setPositiveButton(
                    s("Edit side chat…", "Edit side chat…")
                ) { _, _ -> sideChatDialog(project, chat) }
                .setNeutralButton(
                    s("Hapus side chat", "Delete side chat")
                ) { _, _ ->
                    val capture = captureOrganize()
                    project.chats.removeAll { it.id == chat.id }
                    saveOrganize()
                    renderAccounts()
                    showUndoBar(
                        s(
                            "Chat tersimpan “${chat.title}” " +
                                "dihapus.",
                            "Saved chat “${chat.title}” deleted."
                        ),
                        capture
                    )
                }
                .setNegativeButton(s("Batal", "Cancel"), null)
                .show()
            return
        }
        if (!isValidMuseChatUrl(chat.url)) {
            toast(
                s(
                    "Link chat ini bukan muse.ai, jadi tidak " +
                        "dibuka. Edit atau hapus shortcut-nya.",
                    "This chat's link is not muse.ai, so it " +
                        "was not opened. Edit or delete the " +
                        "shortcut."
                )
            )
            return
        }
        // switchAccount membangunkan akun tidur + menutup hub.
        switchAccount(account.id)
        if (activeAccountId != account.id) return
        if (vpnState.blocked) {
            pendingChatUrl = account.id to chat.url
            toast(
                s(
                    "Rute sedang terblokir (fail-closed). " +
                        "Chat dibuka begitu rute aman.",
                    "The route is blocked (fail-closed). " +
                        "The chat opens once the route is safe."
                )
            )
            return
        }
        pendingChatUrl = null
        webViews[account.id]?.loadUrl(chat.url)
    }

    /** Menu Pindah ke folder dari menu akun (aksesibel, tanpa
     *  drag): Tanpa folder + semua folder, tanda yang sekarang. */
    private fun moveAccountToFolderDialog(account: Account) {
        val capture = captureOrganize()
        val labels = mutableListOf(
            s("Tanpa folder", "No folder") +
                if (account.folderId == null) {
                    s(" ✓ sekarang", " ✓ current")
                } else {
                    ""
                }
        )
        folders.forEach { folder ->
            labels.add(
                folder.name +
                    if (account.folderId == folder.id) {
                        s(" ✓ sekarang", " ✓ current")
                    } else {
                        ""
                    }
            )
        }
        choiceDialog(
            title = s(
                "Pindah “${account.name}” ke folder",
                "Move “${account.name}” to folder"
            ),
            message = if (folders.isEmpty()) {
                s(
                    "Belum ada folder. Buat dulu lewat tombol " +
                        "+ Folder di layar Akun.",
                    "No folders yet. Create one with the " +
                        "+ Folder button on the Accounts screen."
                )
            } else {
                s("Pilih folder tujuan.", "Choose a folder.")
            },
            choices = labels,
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            val target = if (which == 0) {
                null
            } else {
                folders[which - 1]
            }
            if (account.folderId == target?.id) return@choiceDialog
            account.folderId = target?.id
            saveOrganize()
            renderAccounts()
            showUndoBar(
                if (target == null) {
                    s(
                        "“${account.name}” dikeluarkan dari " +
                            "foldernya.",
                        "“${account.name}” moved out of " +
                            "its folder."
                    )
                } else {
                    s(
                        "“${account.name}” dipindah ke " +
                            "folder “${target.name}”.",
                        "“${account.name}” moved to folder " +
                            "“${target.name}”."
                    )
                },
                capture
            )
        }
    }

    private fun recordActivity(
        kind: ActivityKind,
        account: Account,
        count: Int = 1
    ) {
        activityLog = appendActivity(
            activityLog,
            ActivityEntry(
                atMs = System.currentTimeMillis(),
                accountId = account.id,
                accountName = account.name,
                kind = kind,
                count = count
            )
        )
        store.saveActivityLog(activityLog)
        refreshActivityFooter()
    }

    private fun activityKindLabel(entry: ActivityEntry): String =
        when (entry.kind) {
            ActivityKind.DONE -> s("selesai", "finished")
            ActivityKind.WAITING_APPROVAL -> s(
                "menunggu persetujuan", "waiting for approval"
            )
            ActivityKind.STUCK_SUSPECTED -> s(
                "diduga macet", "may be stuck"
            )
            ActivityKind.SLEPT -> s("ditidurkan", "slept")
            ActivityKind.WOKEN -> s("dibangunkan", "woken")
            ActivityKind.BULK_SLEPT -> s(
                "${entry.count} akun ditidurkan",
                "${entry.count} accounts slept"
            )
            ActivityKind.BULK_WOKEN -> s(
                "${entry.count} akun dibangunkan",
                "${entry.count} accounts woken"
            )
        }

    /** Log aktivitas ringkas di kaki daftar hub (maks 8 baris). */
    private fun refreshActivityFooter() {
        val footer = hubActivityFooter ?: return
        footer.removeAllViews()
        if (activityLog.isEmpty()) return
        footer.addView(
            label(
                s("Aktivitas terakhir", "Recent activity"),
                13f, bold = true, color = inkSecondary
            ).apply { setPadding(0, 0, 0, dp(4)) }
        )
        val now = System.currentTimeMillis()
        for (entry in activityLog.take(8)) {
            val bulk = entry.kind == ActivityKind.BULK_SLEPT ||
                entry.kind == ActivityKind.BULK_WOKEN
            footer.addView(
                label(
                    (if (bulk) {
                        activityKindLabel(entry)
                    } else {
                        "${entry.accountName} — " +
                            activityKindLabel(entry)
                    }) + " · " + relativeTimeShort(
                        entry.atMs, now, uiLang
                    ),
                    13f, color = inkSecondary
                ).apply {
                    setPadding(0, dp(2), 0, dp(2))
                    isSingleLine = false
                    ellipsize = null
                }
            )
        }
    }

    /**
     * Tidur massal akun yang tampil. Akun yang agent-nya
     * bekerja / menunggu persetujuan dilewati dan dilaporkan —
     * tombol massal tidak boleh membunuh pekerjaan/keputusan.
     */
    private fun bulkSleepVisible() {
        val plan = bulkSleepPlan(visibleHubAccounts())
        if (plan.sleepableIds.isEmpty()) return
        val skipped = plan.skippedBusyIds.size
        AlertDialog.Builder(this)
            .setTitle(
                s(
                    "Tidurkan ${plan.sleepableIds.size} akun?",
                    "Sleep ${plan.sleepableIds.size} accounts?"
                )
            )
            .setMessage(
                s(
                    "WebView akun-akun yang tampil dimatikan " +
                        "hemat RAM; sesi login tetap tersimpan." +
                        if (skipped > 0) {
                            " $skipped akun yang sedang bekerja / " +
                                "menunggu persetujuan dilewati."
                        } else {
                            ""
                        },
                    "The shown accounts' WebViews turn off to " +
                        "save RAM; logins stay saved." +
                        if (skipped > 0) {
                            " $skipped working / waiting accounts " +
                                "are skipped."
                        } else {
                            ""
                        }
                )
            )
            .setPositiveButton(s("Tidurkan", "Sleep")) { _, _ ->
                var slept = 0
                for (id in plan.sleepableIds) {
                    val account = accounts.firstOrNull {
                        it.id == id
                    } ?: continue
                    if (sleepAccountInternal(account)) slept++
                }
                accounts.firstOrNull {
                    it.id == activeAccountId
                }?.let { active ->
                    if (active.sleeping) {
                        val next = accounts.firstOrNull {
                            !it.sleeping
                        }
                        if (next != null) {
                            activeAccountId = next.id
                            store.activeAccountId = next.id
                            touchAccount(next.id, null)
                            showAccount(
                                next.id, loadHome = !vpnState.blocked
                            )
                        } else {
                            showAccount(active.id, loadHome = false)
                        }
                    }
                }
                if (slept > 0) {
                    accounts.firstOrNull()?.let {
                        recordActivity(
                            ActivityKind.BULK_SLEPT, it, slept
                        )
                    }
                }
                renderAccounts()
                toast(
                    s(
                        "$slept akun ditidurkan." +
                            if (skipped > 0) {
                                " $skipped dilewati (sedang " +
                                    "bekerja/menunggu)."
                            } else {
                                ""
                            },
                        "$slept accounts slept." +
                            if (skipped > 0) {
                                " $skipped skipped (working/" +
                                    "waiting)."
                            } else {
                                ""
                            }
                    )
                )
            }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }

    /**
     * Bangun massal akun tidur yang tampil. Konfirmasi selalu:
     * tiap akun bangun = satu WebView hidup (RAM). Tidak
     * berpindah akun aktif.
     */
    private fun bulkWakeVisible() {
        val ids = bulkWakeIds(visibleHubAccounts())
        if (ids.isEmpty() || !multiProfileSupported) return
        AlertDialog.Builder(this)
            .setTitle(
                s(
                    "Bangunkan ${ids.size} akun?",
                    "Wake ${ids.size} accounts?"
                )
            )
            .setMessage(
                s(
                    "Tiap akun bangun memakai RAM untuk WebView-" +
                        "nya. Membangunkan banyak akun sekaligus " +
                        "bisa membuat HP lambat. Akun aktif tidak " +
                        "berpindah.",
                    "Each awake account uses RAM for its WebView. " +
                        "Waking many at once can slow the phone. " +
                        "The active account does not change."
                )
            )
            .setPositiveButton(s("Bangunkan", "Wake")) { _, _ ->
                var woken = 0
                for (id in ids) {
                    val account = accounts.firstOrNull {
                        it.id == id
                    } ?: continue
                    if (wakeAccountInternal(account)) woken++
                }
                val active = accounts.firstOrNull {
                    it.id == activeAccountId
                }
                if (active != null && !active.sleeping &&
                    webViews[active.id]?.parent == null &&
                    sleepingPlaceholder != null
                ) {
                    showAccount(
                        active.id, loadHome = !vpnState.blocked
                    )
                }
                if (woken > 0) {
                    accounts.firstOrNull()?.let {
                        recordActivity(
                            ActivityKind.BULK_WOKEN, it, woken
                        )
                    }
                }
                renderAccounts()
                toast(
                    s(
                        "$woken akun dibangunkan.",
                        "$woken accounts woken."
                    )
                )
            }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }

    // ---------------- Radar status agent ----------------

    /**
     * Probe berkala halaman akun bangun (round-robin maks 8 per
     * putaran supaya 50 akun bangun tidak menembak JS serentak).
     * Hanya saat aplikasi di depan + tidak fail-closed: halaman
     * yang diblokir VPN tidak boleh dibaca/diklaim apa-apa.
     */
    private val agentProbeRunnable = object : Runnable {
        override fun run() {
            if (!mainUiStarted) return
            if (activityResumed && !vpnState.blocked) {
                val awake = accounts.filter {
                    !it.sleeping && webViews[it.id] != null
                }
                if (awake.isNotEmpty()) {
                    val batch = minOf(8, awake.size)
                    repeat(batch) {
                        val account = awake[
                            agentProbeCursor % awake.size
                        ]
                        agentProbeCursor++
                        webViews[account.id]?.let { web ->
                            probeAgentStatus(web, account.id)
                        }
                    }
                }
            }
            mainHandler.postDelayed(this, AGENT_PROBE_MS)
        }
    }

    /**
     * Baca sinyal agent dari halaman akun itu sendiri: boolean
     * tombol Stop, pasangan Allow/Deny, kotak chat, + panjang
     * teks halaman sebagai angka kemajuan. Isi chat tidak
     * pernah keluar dari halaman.
     */
    private fun probeAgentStatus(web: WebView, accountId: String) {
        if (vpnState.blocked) return
        val host = web.url?.let { Uri.parse(it).host } ?: return
        if (!isInAppHost(host)) return
        val script = """
            (function(){try{
              var stop=false,allow=false,deny=false,waiting=false;
              var els=document.querySelectorAll(
                'button,[role="button"]');
              for(var i=0;i<els.length&&i<300;i++){
                var el=els[i];
                if(el.offsetParent===null&&
                   el.getClientRects().length===0)continue;
                var tx=((el.innerText||el.textContent||'')+' '+
                  (el.getAttribute('aria-label')||''))
                  .trim().toLowerCase();
                if(tx==='stop'||tx==='stop generating'||
                   tx==='berhenti'||tx==='hentikan'||
                   tx.indexOf('stop generating')>=0||
                   tx.indexOf('stop response')>=0)stop=true;
                if(tx==='allow'||tx==='allow once'||
                   tx==='always allow'||tx==='approve'||
                   tx==='izinkan'||tx==='setujui')allow=true;
                if(tx==='deny'||tx==='reject'||tx==='tolak'||
                   tx==='decline')deny=true;
              }
              if(!allow||!deny){
                var body=(document.body&&
                  document.body.innerText||'')
                  .slice(0,6000).toLowerCase();
                waiting=body.indexOf('waiting for approval')>=0||
                  body.indexOf('menunggu persetujuan')>=0;
              }
              var composer=!!document.querySelector(
                'textarea,[contenteditable="true"]');
              var len=document.body?
                (document.body.innerText||'').length:0;
              return [stop?1:0,((allow&&deny)||waiting)?1:0,
                composer?1:0,len].join(',');
            }catch(e){return ''}})()
        """.trimIndent()
        web.evaluateJavascript(script) { raw ->
            val parts = raw?.trim('"')?.split(",")
                ?: return@evaluateJavascript
            if (parts.size != 4) return@evaluateJavascript
            val account = accounts.firstOrNull { it.id == accountId }
                ?: return@evaluateJavascript
            if (account.sleeping) return@evaluateJavascript
            val statusBefore = agentTracker.statusFor(
                accountId, false
            )
            val event = agentTracker.onProbe(
                accountId,
                AgentSignals(
                    hasStopButton = parts[0] == "1",
                    hasApprovalPrompt = parts[1] == "1",
                    hasComposer = parts[2] == "1",
                    pageTextLength = parts[3].toIntOrNull() ?: 0
                ),
                System.currentTimeMillis()
            )
            if (event != null) handleAgentEvent(account, event)
            updateBellBadge()
            // Refresh hub hanya bila status benar-benar berubah:
            // probe 15 detik tidak boleh membangun ulang chip/
            // baris di bawah jari pengguna tanpa sebab.
            if (currentTab == DeckTab.ACCOUNTS &&
                (event != null ||
                    agentTracker.statusFor(accountId, false) !=
                    statusBefore)
            ) {
                refreshHub()
            }
        }
    }

    private fun handleAgentEvent(
        account: Account,
        event: AgentEvent
    ) {
        // Sedang menatap akun itu sendiri: selesai = sudah
        // dilihat, tanpa notifikasi/log berisik.
        val watching = account.id == activeAccountId &&
            activityResumed && currentTab == DeckTab.CHAT
        if (event == AgentEvent.DONE && watching) {
            agentTracker.acknowledgeDone(account.id)
            return
        }
        recordActivity(
            when (event) {
                AgentEvent.DONE -> ActivityKind.DONE
                AgentEvent.WAITING_APPROVAL ->
                    ActivityKind.WAITING_APPROVAL
                AgentEvent.STUCK_SUSPECTED ->
                    ActivityKind.STUCK_SUSPECTED
            },
            account
        )
        if (!watching) {
            EventNotifications.notifyAgentEvent(
                this, store, account.id, account.name, event
            )
        }
    }

    private fun switchAccount(id: String) {
        closeHub()
        // Membuka akun = tanda Selesai radar sudah dilihat.
        agentTracker.acknowledgeDone(id)
        if (!multiProfileSupported &&
            accounts.firstOrNull()?.id != id
        ) {
            toast(
                s(
                    "WebView HP ini tidak mendukung profil terpisah; " +
                        "akun ini tidak bisa dibuka aman di sini.",
                    "This phone's WebView does not support separate " +
                        "profiles; this account cannot be opened " +
                        "safely here."
                )
            )
            return
        }
        if (id == activeAccountId) {
            // Ketuk akun aktif yang tidur: bangunkan.
            val account = accounts.firstOrNull { it.id == id }
            if (account?.sleeping == true) wakeAccount(account)
            return
        }
        activeAccountId = id
        accounts.firstOrNull { it.id == id }?.let {
            if (it.sleeping) it.sleeping = false
        }
        saveAccounts()
        touchAccount(id, null)
        store.activeAccountId = id
        renderAccounts()
        showAccount(id, loadHome = !vpnState.blocked)
        activeWebView()?.let { maybeAutofillEmail(it, id) }
    }

    private fun showAccount(id: String, loadHome: Boolean) {
        val account = accounts.firstOrNull { it.id == id }
        if (account?.sleeping == true) {
            // Akun tidur: jangan buat WebView (hemat RAM), tampilkan
            // placeholder. Sesi profil tetap tersimpan di perangkat.
            for ((_, other) in webViews) {
                (other.parent as? ViewGroup)?.removeView(other)
            }
            showSleepingPlaceholder(account)
            blockedOverlay.bringToFront()
            return
        }
        hideSleepingPlaceholder()
        val web = webViews.getOrPut(id) { createWebView(id) }
        // Lepas semua WebView lain dari container; objeknya tetap hidup
        // (sesi + halaman background tidak hilang).
        for ((otherId, other) in webViews) {
            if (otherId != id && other.parent != null) {
                (other.parent as? ViewGroup)?.removeView(other)
            }
        }
        if (web.parent == null) {
            webContainer.addView(
                web, 0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        blockedOverlay.bringToFront()
        if (loadHome && !testNoHome && web.url == null) web.loadUrl(HOME_URL)
    }

    /**
     * Tidurkan akun: WebView dimatikan (RAM bebas), sesi/cookie profil
     * tetap tersimpan sehingga bangun tidak perlu login ulang selama
     * sesi server masih valid. VPN global + isolasi tidak berubah.
     */
    /**
     * Inti tidur tanpa toast/render/pindah akun (dipakai tidur
     * massal). Status radar dihapus: WebView mati tidak boleh
     * mengklaim agent selesai/macet/menunggu.
     */
    private fun sleepAccountInternal(account: Account): Boolean {
        if (account.sleeping) return false
        account.sleeping = true
        saveAccounts()
        agentTracker.forget(account.id)
        webViews.remove(account.id)?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.destroy()
        }
        isolationHandlers.keys.removeAll { it !in webViews.values }
        downloadNameHandlers.keys.removeAll { it !in webViews.values }
        autoApproveHandlers.keys.removeAll { it !in webViews.values }
        appliedIsolationScript.keys.removeAll {
            it !in webViews.values && it != popupWebView
        }
        forgetAutoApprove(account.id)
        cancelMediaForAccount(account.id)
        AppLog.log("account_slept")
        return true
    }

    private fun sleepAccount(account: Account) {
        if (!sleepAccountInternal(account)) return
        recordActivity(ActivityKind.SLEPT, account)
        toast(
            s(
                "Akun ${account.name} ditidurkan. WebView dimatikan " +
                    "hemat RAM; sesi tetap tersimpan.",
                "Account ${account.name} is sleeping. Its WebView is " +
                    "off to save RAM; the session stays saved."
            )
        )
        if (account.id == activeAccountId) {
            val next = accounts.firstOrNull { !it.sleeping }
            if (next != null) {
                activeAccountId = next.id
                store.activeAccountId = next.id
                touchAccount(next.id, null)
                renderAccounts()
                showAccount(next.id, loadHome = !vpnState.blocked)
            } else {
                renderAccounts()
                showAccount(account.id, loadHome = false)
            }
        } else {
            renderAccounts()
        }
    }

    /**
     * Inti bangun tanpa pindah akun aktif (dipakai bangun
     * massal): WebView dibuat + beranda dimuat bila tidak
     * fail-closed, supaya radar/sesi bisa terbaca. Saat VPN
     * memblokir, halaman tidak dimuat sama sekali.
     */
    private fun wakeAccountInternal(account: Account): Boolean {
        if (!account.sleeping) return false
        if (!multiProfileSupported &&
            accounts.firstOrNull()?.id != account.id
        ) {
            return false
        }
        account.sleeping = false
        saveAccounts()
        AppLog.log("account_woken")
        val web = webViews.getOrPut(account.id) {
            createWebView(account.id)
        }
        if (!vpnState.blocked && !testNoHome && web.url == null) {
            web.loadUrl(HOME_URL)
        }
        return true
    }

    /** Bangunkan akun tidur: WebView dibuat lagi, sesi profil dipakai. */
    private fun wakeAccount(account: Account) {
        if (!account.sleeping) return
        if (!multiProfileSupported &&
            accounts.firstOrNull()?.id != account.id
        ) {
            toast(
                s(
                    "WebView HP ini tidak mendukung profil terpisah; " +
                        "akun ini tetap tidur di sini.",
                    "This phone's WebView does not support separate " +
                        "profiles; this account stays asleep here."
                )
            )
            renderAccounts()
            return
        }
        if (!wakeAccountInternal(account)) return
        recordActivity(ActivityKind.WOKEN, account)
        activeAccountId = account.id
        store.activeAccountId = account.id
        touchAccount(account.id, null)
        renderAccounts()
        showAccount(account.id, loadHome = !vpnState.blocked)
        toast(
            s(
                "Akun ${account.name} dibangunkan.",
                "Account ${account.name} is awake."
            )
        )
    }

    private fun showSleepingPlaceholder(account: Account) {
        hideSleepingPlaceholder()
        val placeholderContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        val placeholder = ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                placeholderContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        placeholderContent.addView(
            label(
                s(
                    "Akun ${account.name} sedang tidur",
                    "Account ${account.name} is sleeping"
                ),
                20f, bold = true
            ).apply { gravity = Gravity.CENTER }
        )
        placeholderContent.addView(
            label(
                s(
                    "WebView dimatikan untuk hemat RAM. Sesi tetap " +
                        "tersimpan; bangunkan untuk lanjut tanpa login " +
                        "ulang selama sesi masih valid.",
                    "Its WebView is off to save RAM. The session stays " +
                        "saved; wake it to continue without signing in " +
                        "again while the session is still valid."
                ),
                14f, color = inkSecondary
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(18))
            }
        )
        placeholderContent.addView(smallButton(s("Bangunkan akun", "Wake account")) {
            wakeAccount(account)
        })
        sleepingPlaceholder = placeholder
        webContainer.addView(placeholder)
    }

    private fun hideSleepingPlaceholder() {
        sleepingPlaceholder?.let { (it.parent as? ViewGroup)?.removeView(it) }
        sleepingPlaceholder = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(accountId: String): WebView {
        val web = WebView(this)
        // Profil HARUS dipasang sebelum API lain menyentuh WebView ini.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(web, profileName(accountId))
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileName(accountId))
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(web, true)
        } else {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        }
        configureWebView(web, accountId)
        // Cookie impor TIDAK disuntik ulang di sini: suntikan hanya
        // saat impor. Menyuntik tiap WebView dibuat akan
        // menghidupkan lagi sesi sesudah pengguna sign-out/clear.
        // Cookie yang sudah masuk tersimpan di profil WebView.
        return web
    }

    /** Darkening WebView mengikuti tema saat ini, dua arah. */
    private fun applyDarkening(web: WebView) {
        if (WebViewFeature.isFeatureSupported(
                WebViewFeature.ALGORITHMIC_DARKENING
            )
        ) {
            androidx.webkit.WebSettingsCompat
                .setAlgorithmicDarkeningAllowed(web.settings, night)
        }
    }

    /** Jawab null file chooser milik akun/popup yang ditutup. */
    private fun cancelFileChooserFor(accountId: String?, fromPopup: Boolean?) {
        val match = (accountId == null ||
            fileChooserAccountId == accountId) &&
            (fromPopup == null || fileChooserFromPopup == fromPopup)
        if (match && filePathCallback != null) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            fileChooserAccountId = null
            fileChooserFromPopup = false
        }
    }

    /** Tolak request mic/kamera akun yang tidur/dihapus. */
    private fun cancelMediaForAccount(accountId: String) {
        cancelFileChooserFor(accountId, null)
        val queued = mediaQueue.filter { it.accountId == accountId }
        mediaQueue.removeAll(queued)
        for (item in queued) item.request.deny()
        val pending = pendingMedia
        if (pending != null && pending.accountId == accountId) {
            pending.cancelled = true
            if (mediaDialog != null) {
                // Null-kan dulu: dismiss memicu onCancel dialog yang
                // akan memajukan request ini bila masih pending.
                pendingMedia = null
                mediaDialog?.dismiss()
                mediaDialog = null
                pending.request.deny()
                processNextMediaRequest()
            }
            // Fase runtime permission: hasil launcher yang menutupnya
            // (finishMediaRequest melihat cancelled, tidak grant).
        }
    }

    /**
     * Suntikkan cookie sesi impor tersimpan ke profil WebView akun ini
     * saja. Nilai cookie tidak pernah ditampilkan/dilog.
     */
    private fun injectStoredCookies(accountId: String) {
        val cookies = store.loadAccountCookies(accountId)
        if (cookies.isEmpty()) return
        try {
            val manager = if (WebViewFeature.isFeatureSupported(
                    WebViewFeature.MULTI_PROFILE
                )
            ) {
                ProfileStore.getInstance()
                    .getOrCreateProfile(profileName(accountId)).cookieManager
            } else {
                CookieManager.getInstance()
            }
            for (cookie in cookies) {
                manager.setCookie(
                    "https://${cookie.domain}", cookieHeaderValue(cookie)
                )
            }
            manager.flush()
        } catch (e: Exception) {
            AppLog.log("cookie_inject_failed")
        }
    }

    /** Catat terakhir aktif + kategori sesi akun (tanpa URL/query). */
    private fun touchAccount(accountId: String, url: String?) {
        val account = accounts.firstOrNull { it.id == accountId } ?: return
        val now = System.currentTimeMillis()
        var changed = false
        if (now - account.lastActiveMs >= 60_000L) {
            account.lastActiveMs = now
            changed = true
        }
        if (url != null) {
            val uri = Uri.parse(url)
            val status = sessionStatusForUrl(uri.host, uri.path)
            if (status != SessionStatus.NOT_OPENED &&
                status != account.sessionStatus
            ) {
                account.sessionStatus = status
                changed = true
            }
        }
        if (changed) {
            saveAccounts()
            // Status kecil di baris hub harus ikut berubah.
            renderAccounts()
        }
    }

    /**
     * Bukti status login dari halaman itu sendiri: hanya boolean
     * keberadaan form login / kotak chat yang dihitung di dalam
     * halaman (tidak ada teks/email/isi chat yang keluar). Beranda
     * muse.ai yang menampilkan form login = "Belum login", bukan
     * "Sudah login" seperti bug lama. SPA dirender belakangan,
     * jadi probe diulang beberapa kali dengan jeda.
     */
    private fun probeSessionStatus(web: WebView, accountId: String) {
        if (vpnState.blocked) return
        val host = web.url?.let { Uri.parse(it).host } ?: return
        if (!isInAppHost(host)) return
        val script = """
            (function(){try{
              // Form login Muse: field "Mobile number or email"
              // (bukan type=email), jadi placeholder/autocomplete
              // ikut dibaca. Tetap boolean saja yang keluar.
              var email=!!document.querySelector(
                'input[type="email"],input[autocomplete="username"],' +
                'input[autocomplete="email"],input[autocomplete="tel"],' +
                'input[name*="email" i],input[placeholder*="email" i],' +
                'input[placeholder*="mobile" i]');
              var pw=!!document.querySelector('input[type="password"]');
              var composer=!!document.querySelector(
                'textarea,[contenteditable="true"]');
              var signin=false;
              var els=document.querySelectorAll('button,a,[role="button"]');
              for(var i=0;i<els.length&&i<200;i++){
                var tx=(els[i].innerText||els[i].textContent||'')
                  .trim().toLowerCase();
                if(tx==='sign in'||tx==='log in'||tx==='login'||tx==='masuk'||
                   tx.indexOf('continue with')===0){signin=true;break;}
              }
              if(!signin){
                var body=(document.body&&document.body.innerText||'')
                  .slice(0,3000).toLowerCase();
                signin=body.indexOf('log in or create an account')>=0||
                  body.indexOf('sign in to continue')>=0||
                  body.indexOf('masuk ke akun')>=0;
              }
              return [email?1:0,pw?1:0,signin?1:0,composer?1:0].join(',');
            }catch(e){return ''}})()
        """.trimIndent()
        web.evaluateJavascript(script) { raw ->
            val parts = raw?.trim('"')?.split(",") ?: return@evaluateJavascript
            if (parts.size != 4) return@evaluateJavascript
            val signals = PageSignals(
                hasEmailInput = parts[0] == "1",
                hasPasswordInput = parts[1] == "1",
                hasSignInAction = parts[2] == "1",
                hasChatComposer = parts[3] == "1"
            )
            val uri = web.url?.let { Uri.parse(it) }
            val status = sessionStatusForPage(uri?.host, uri?.path, signals)
            // Hanya bukti kuat yang mengubah status; "belum
            // diketahui" tidak menimpa bukti sebelumnya.
            if (status != SessionStatus.LOGIN_PAGE &&
                status != SessionStatus.MUSE_LOADED
            ) {
                return@evaluateJavascript
            }
            val account = accounts.firstOrNull { it.id == accountId }
                ?: return@evaluateJavascript
            if (account.sessionStatus != status) {
                account.sessionStatus = status
                saveAccounts()
                renderAccounts()
            }
        }
    }


    /**
     * Tekan lama foto/video di halaman Muse -> menu Simpan /
     * Simpan & bagikan. Tanpa ini user awam tidak punya cara
     * menyimpan media yang tidak punya tombol download.
     */
    private fun installMediaLongPress(web: WebView, accountId: String) {
        web.setOnLongClickListener {
            val hit = web.hitTestResult
            val url = hit.extra
            val isMedia = hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE
            if (!isMedia || url.isNullOrEmpty()) {
                return@setOnLongClickListener false
            }
            val looksMedia = url.startsWith("blob:") ||
                url.startsWith("data:image") ||
                url.startsWith("data:video") ||
                Regex("(?i)\\.(png|jpe?g|gif|webp|avif|heic|mp4|webm|mov|m4v)(\\?|#|$)").containsMatchIn(url) ||
                hit.type != WebView.HitTestResult.SRC_ANCHOR_TYPE
            if (!looksMedia) return@setOnLongClickListener false
            mediaSaveDialog(accountId, url)
            true
        }
    }

    private fun mediaSaveDialog(accountId: String, url: String) {
        val choices = listOf(
            s("Simpan ke HP", "Save to phone"),
            s("Simpan lalu bagikan…", "Save, then share…")
        )
        choiceDialog(
            title = s("Foto/video ini", "This photo/video"),
            message = s(
                "Foto tersimpan ke Galeri (Pictures/Muse Deck), " +
                    "video ke Galeri (Movies/Muse Deck). Bagikan " +
                    "membuka pilihan aplikasi (Drive, WhatsApp, dll) " +
                    "sesudah file tersimpan.",
                "Photos are saved to the Gallery " +
                    "(Pictures/Muse Deck), videos to the Gallery " +
                    "(Movies/Muse Deck). Share opens the app " +
                    "picker (Drive, WhatsApp, …) once the file " +
                    "is saved."
            ),
            choices = choices,
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            startMediaDownload(accountId, url, share = which == 1)
        }
    }

    private fun startMediaDownload(
        accountId: String, url: String, share: Boolean = false
    ) {
        val suggested = URLUtil.guessFileName(url, null, null)
        when {
            url.startsWith("blob:") ->
                startBlobDownload(accountId, url, suggested, null, share)
            url.startsWith("data:") ->
                startDataDownload(url, suggested, null, share)
            url.startsWith("http://") || url.startsWith("https://") -> {
                if (vpnState.blocked) {
                    val label = downloadDisplayLabel(suggested, null)
                    toast(s(
                        "✗ $label ditahan dan belum tersimpan: VPN " +
                            "belum terbukti tersambung (fail-closed).",
                        "✗ $label was held and not saved: the VPN " +
                            "is not proven connected yet (fail-closed)."
                    ))
                    return
                }
                startHttpDownload(
                    accountId, url,
                    (webViews[accountId] ?: popupWebView
                        ?.takeIf { popupAccountId == accountId })
                        ?.settings?.userAgentString,
                    suggested, null, share
                )
            }
            else -> {
                toast(s(
                    "Media jenis ini belum bisa disimpan.",
                    "This kind of media cannot be saved yet."
                ))
            }
        }
    }

    private fun openDownload(uriText: String?, mime: String?) {
        if (uriText.isNullOrEmpty()) {
            toast(s("File tidak ditemukan lagi.",
                "That file can no longer be found."))
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriText),
                    mime ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast(s(
                "Tidak ada aplikasi untuk membuka file ini. " +
                    "Coba Bagikan ke aplikasi lain.",
                "No app can open this file. Try sharing it " +
                    "to another app."
            ))
        }
    }

    private fun shareDownload(
        uriText: String?, mime: String?, fileName: String
    ) {
        if (uriText.isNullOrEmpty()) {
            toast(s("File tidak ditemukan lagi.",
                "That file can no longer be found."))
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, Uri.parse(uriText))
                putExtra(Intent.EXTRA_TITLE, fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(
                intent, s("Bagikan file", "Share file")))
        } catch (e: Exception) {
            toast(s("Tidak bisa membagikan file ini.",
                "Could not share this file."))
        }
    }

    private fun profileName(accountId: String): String = "account-$accountId"

    private fun installDownloadNameCapture(web: WebView) {
        if (!WebViewFeature.isFeatureSupported(
                WebViewFeature.DOCUMENT_START_SCRIPT
            )
        ) {
            return
        }
        downloadNameHandlers.remove(web)?.remove()
        downloadNameHandlers[web] = WebViewCompat
            .addDocumentStartJavaScript(
                web, DOWNLOAD_NAME_CAPTURE_SCRIPT, setOf("*")
            )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(
        web: WebView,
        accountId: String,
        isPopup: Boolean = false
    ) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Hilangkan token "; wv" supaya login tidak ditolak sebagai webview.
            userAgentString = userAgentString.replace("; wv", "")
            setSupportZoom(true)
            builtInZoomControls = false
            displayZoomControls = false
        }
        applyDarkening(web)
        web.webViewClient = DeckWebViewClient(accountId, isPopup)
        web.webChromeClient = DeckWebChromeClient(accountId, isPopup)
        web.setDownloadListener(DeckDownloadListener(accountId))
        // Blob downloads: the page can only stream bytes for a
        // pending id the native download listener just created.
        web.addJavascriptInterface(
            BlobDownloadBridge(), "MuseDeckDownload"
        )
        if (!isPopup) {
            // Auto-approve: bridge terikat akun WebView ini;
            // popup login tidak pernah mendapatkannya. Script
            // deteksi hanya untuk origin muse.ai.
            web.addJavascriptInterface(
                AutoApproveBridge(accountId), "MuseDeckApprove"
            )
            installAutoApproveScript(web, accountId)
        }
        installDownloadNameCapture(web)
        installMediaLongPress(web, accountId)
        applyIsolation(web)
    }

    // ---------------- Privacy isolation + tes kebocoran ----------------

    private fun currentEffectiveIsolation(): EffectiveIsolation {
        // Hanya profil TERPILIH. Profil lain yang kebetulan ada di
        // daftar tidak boleh menentukan timezone sesudah profil
        // terpilih dihapus (netral UTC/en-US sampai user memilih).
        val selected = profiles.firstOrNull { it.id == store.selectedProfileId }
        return effectiveIsolation(
            store.isolation,
            vpnDesired = vpnState.vpnDesired,
            // Selalu profil TERPILIH, bukan nama profil koneksi
            // terakhir: sesudah ganti profil (VPN mati sekalipun)
            // timezone lama tidak boleh nyangkut.
            profileName = selected?.name,
            endpoint = selected?.endpoint
        )
    }

    private fun applyIsolation(web: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val script = isolationScript(currentEffectiveIsolation()) +
            ExternalLinks.initScript
        appliedIsolationScript[web] = script
        isolationHandlers.remove(web)?.remove()
        isolationHandlers[web] =
            WebViewCompat.addDocumentStartJavaScript(web, script, setOf("*"))
    }

    /** Pasang ulang script bila nilai efektif berubah; reload bila perlu. */
    private fun refreshIsolation(reload: Boolean = false) {
        val script = isolationScript(currentEffectiveIsolation()) +
            ExternalLinks.initScript
        // Per WebView, bukan satu bendera global: WebView baru yang
        // sudah memakai script baru tidak boleh membuat akun lama
        // yang masih memakai script sebelumnya terlewat.
        val stale = webViews.values.filter {
            appliedIsolationScript[it] != script
        }
        for (web in stale) applyIsolation(web)
        popupWebView?.let {
            if (appliedIsolationScript[it] != script) applyIsolation(it)
        }
        // Reload akun yang script-nya berubah, bukan cuma yang aktif:
        // akun lain yang sudah terbuka tidak boleh tetap melaporkan
        // timezone profil sebelumnya (bug desktop v0.3.6). Script
        // yang sama tidak di-reload (draft ketikan tidak dibuang).
        if (reload && !vpnState.blocked) {
            for (web in stale) if (web.url != null) web.reload()
        }
    }

    /**
     * Dialog pesan + pilihan. AlertDialog.setMessage + setItems tidak
     * bisa digabung (item-nya disembunyikan Android, dialog jadi jalan
     * buntu) — terbukti di screenshot emulator. Jadi pesan dan tombol
     * pilihan dibangun sebagai custom view.
     */
    private fun choiceDialog(
        title: String,
        message: String,
        choices: List<String>,
        negativeLabel: String?,
        onCancel: (() -> Unit)? = null,
        onChoice: (Int) -> Unit
    ): AlertDialog {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(label(message, 15f, color = inkSecondary))
        lateinit var dialog: AlertDialog
        choices.forEachIndexed { index, text ->
            val button = smallButton(text).apply {
                // Nama file/profil panjang tidak boleh kepotong di
                // 3 baris pada font besar.
                maxLines = 6
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    dialog.dismiss()
                    onChoice(index)
                }
            }
            container.addView(button)
        }
        val scroll = ScrollView(this).apply { addView(container) }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
        if (negativeLabel != null) {
            builder.setNegativeButton(negativeLabel) { _, _ -> onCancel?.invoke() }
        }
        if (onCancel != null) builder.setOnCancelListener { onCancel() }
        dialog = builder.show()
        return dialog
    }

    private fun privacyDialog() {
        val settings = store.isolation
        val eff = currentEffectiveIsolation()
        val savedCount = store.listMediaDecisions().size
        val systemWord = s("sistem", "system")
        val items = arrayOf(
            s("Timezone halaman (privasi)", "Page timezone (privacy)") +
                ": ${settings.tzMode.name.lowercase()}" +
                (eff.timeZone?.let { " → $it" } ?: " → $systemWord"),
            s("Bahasa halaman (privasi)", "Page language (privacy)") +
                ": ${settings.langMode.name.lowercase()}" +
                (eff.language?.let { " → $it" } ?: " → $systemWord"),
            s("Lokasi GPS: diblokir", "GPS location: blocked"),
            s("WebRTC: diblokir", "WebRTC: blocked"),
            s(
                "Mikrofon/kamera: tanya dulu, hanya muse.ai",
                "Microphone/camera: ask first, muse.ai only"
            ),
            s(
                "Izin mikrofon/kamera tersimpan ($savedCount)",
                "Saved microphone/camera permissions ($savedCount)"
            )
        )
        choiceDialog(
            title = s("Privasi / isolasi", "Privacy / isolation"),
            message = s(
                "Timezone/bahasa halaman mengikuti profil VPN (Auto). " +
                    "Ini yang dilihat website, terpisah dari bahasa tampilan " +
                    "aplikasi (tab Setelan, lalu Bahasa). Timezone tersimpan di akun " +
                    "Muse diubah di settings akun. Mikrofon/kamera hanya " +
                    "setelah dialog izin per akun; WebRTC tetap diblokir.",
                "Page timezone/language follow the VPN profile (Auto). " +
                    "This is what websites see, separate from the app display " +
                    "language (Settings tab, then Language). The timezone saved in your " +
                    "Muse account is changed in account settings. " +
                    "Microphone/camera only after the per-account permission " +
                    "dialog; WebRTC stays blocked."
            ) + if (WebViewFeature.isFeatureSupported(
                    WebViewFeature.DOCUMENT_START_SCRIPT
                )
            ) {
                ""
            } else {
                s(
                    " Catatan: WebView HP ini tidak mendukung " +
                        "document-start script, jadi isolasi " +
                        "timezone/bahasa halaman hanya best-effort.",
                    " Note: this phone's WebView does not support " +
                        "document-start scripts, so page timezone/" +
                        "language isolation is best-effort only."
                )
            },
            choices = items.toList(),
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            when (which) {
                0 -> isolationModeDialog(isTimezone = true)
                1 -> isolationModeDialog(isTimezone = false)
                4 -> toast(
                        s(
                            "Mikrofon/kamera hanya dibuka setelah dialog izin " +
                                "per akun disetujui, dan hanya untuk muse.ai.",
                            "Microphone/camera only open after the per-account " +
                                "permission dialog is approved, and only for muse.ai."
                        )
                    )
                5 -> mediaDecisionsDialog()
                else -> toast(s("Selalu diblokir demi keamanan.", "Always blocked for safety."))
            }
        }
    }

    /** Daftar izin mic/kamera tersimpan; ketuk untuk cabut/ubah. */
    private fun mediaDecisionsDialog() {
        val entries = store.listMediaDecisions()
        if (entries.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(
                    s(
                        "Izin mikrofon/kamera tersimpan",
                        "Saved microphone/camera permissions"
                    )
                )
                .setMessage(
                    s(
                        "Belum ada izin tersimpan. Saat muse.ai meminta " +
                            "mikrofon/kamera, Muse Deck bertanya dulu: " +
                            "izinkan sekali, selalu izinkan untuk akun ini, " +
                            "atau blokir.",
                        "No saved permissions yet. When muse.ai asks for the " +
                            "microphone/camera, Muse Deck asks first: allow " +
                            "once, always allow for this account, or block."
                    )
                )
                .setPositiveButton(s("Tutup", "Close"), null)
                .show()
            return
        }
        val labels = entries.map { entry ->
            val accountName = accounts.firstOrNull { it.id == entry.accountId }?.name
                ?: s("Akun terhapus", "Deleted account")
            val decision = if (entry.decision == StoredMediaDecision.ALWAYS) {
                s("selalu izinkan", "always allowed")
            } else {
                s("diblokir", "blocked")
            }
            "$accountName · ${entry.host} · ${mediaKindLabel(entry.kind)}: $decision"
        }
        // choiceDialog, bukan setItems: label panjang di setItems
        // ter-ellipsize satu baris pada font besar.
        choiceDialog(
            title = s(
                "Izin mikrofon/kamera tersimpan",
                "Saved microphone/camera permissions"
            ),
            message = s(
                "Ketuk izin untuk mencabut atau mengubahnya.",
                "Tap a permission to revoke or change it."
            ),
            choices = labels,
            negativeLabel = s("Tutup", "Close")
        ) { which -> mediaDecisionActionsDialog(entries[which]) }
    }

    private fun mediaDecisionActionsDialog(entry: MediaPermissionEntry) {
        val accountName = accounts.firstOrNull { it.id == entry.accountId }?.name
            ?: s("Akun terhapus", "Deleted account")
        val flipLabel = if (entry.decision == StoredMediaDecision.ALWAYS) {
            s("Ubah jadi blokir", "Change to blocked")
        } else {
            s("Ubah jadi selalu izinkan", "Change to always allowed")
        }
        choiceDialog(
            title = "${mediaKindLabel(entry.kind)} — $accountName",
            message = s(
                "${entry.host} untuk akun ini: ",
                "${entry.host} for this account: "
            ) + if (entry.decision == StoredMediaDecision.ALWAYS) {
                s("selalu izinkan.", "always allowed.")
            } else {
                s("diblokir.", "blocked.")
            },
            choices = listOf(
                s("Cabut izin (tanya lagi nanti)", "Revoke permission (ask again later)"),
                flipLabel
            ),
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            when (which) {
                0 -> {
                    store.clearMediaDecision(entry.accountId, entry.host, entry.kind)
                    toast(
                        s(
                            "Izin ${mediaKindLabel(entry.kind).lowercase()} dicabut. " +
                                "Nanti ditanya lagi.",
                            "${mediaKindLabel(entry.kind)} permission revoked. " +
                                "You will be asked again later."
                        )
                    )
                }
                1 -> {
                    val flipped = if (entry.decision == StoredMediaDecision.ALWAYS) {
                        StoredMediaDecision.BLOCKED
                    } else {
                        StoredMediaDecision.ALWAYS
                    }
                    store.saveMediaDecision(
                        entry.accountId, entry.host, entry.kind, flipped
                    )
                    toast(
                        s(
                            "Izin ${mediaKindLabel(entry.kind).lowercase()} diubah.",
                            "${mediaKindLabel(entry.kind)} permission changed."
                        )
                    )
                }
            }
            mediaDecisionsDialog()
        }
    }

    private fun isolationModeDialog(isTimezone: Boolean) {
        val labels = arrayOf(
            s(
                "Auto — ikuti profil VPN (tidak pernah nilai asli HP)",
                "Auto — follow the VPN profile (never real phone values)"
            ),
            s("Custom — pilih sendiri", "Custom — choose yourself"),
            s(
                "System — nilai asli HP (hati-hati, bisa bocor)",
                "System — real phone values (careful, can leak)"
            )
        )
        choiceDialog(
            title = if (isTimezone) {
                s("Timezone halaman (privasi)", "Page timezone (privacy)")
            } else {
                s("Bahasa halaman (privasi)", "Page language (privacy)")
            },
            message = s(
                "Yang dilihat website, terpisah dari bahasa tampilan " +
                    "aplikasi.",
                "What websites see, separate from the app display " +
                    "language."
            ),
            choices = labels.toList(),
            negativeLabel = s("Batal", "Cancel")
        ) { which ->
            val mode = IsolationMode.entries[which]
            if (mode == IsolationMode.CUSTOM) {
                val options =
                    if (isTimezone) COMMON_TIMEZONES else COMMON_LANGUAGES
                choiceDialog(
                    title = if (isTimezone) {
                        s("Pilih timezone", "Choose timezone")
                    } else {
                        s("Pilih bahasa halaman", "Choose page language")
                    },
                    message = s(
                        "Pilih nilai halaman sendiri.",
                        "Choose the page value yourself."
                    ),
                    choices = options,
                    negativeLabel = s("Batal", "Cancel")
                ) { idx -> saveIsolation(isTimezone, mode, options[idx]) }
            } else {
                saveIsolation(isTimezone, mode, null)
            }
        }
    }

    private fun saveIsolation(isTimezone: Boolean, mode: IsolationMode, custom: String?) {
        val s = store.isolation
        store.isolation = if (isTimezone) {
            s.copy(tzMode = mode, tzCustom = custom ?: s.tzCustom)
        } else {
            s.copy(langMode = mode, langCustom = custom ?: s.langCustom)
        }
        refreshIsolation(reload = true)
        val eff = currentEffectiveIsolation()
        toast(
            s(
                "Isolasi diperbarui: timezone halaman ${eff.timeZone ?: "sistem"}, " +
                    "bahasa halaman ${eff.language ?: "sistem"}.",
                "Isolation updated: page timezone ${eff.timeZone ?: "system"}, " +
                    "page language ${eff.language ?: "system"}."
            )
        )
    }

    private fun leakTestDialog() {
        val eff = currentEffectiveIsolation()
        val state = vpnState
        val dialog = AlertDialog.Builder(this)
            .setTitle(s("Tes kebocoran", "Leak test"))
            .setMessage(s("Memeriksa…", "Checking…"))
            .setPositiveButton(s("Tutup", "Close"), null)
            .show()
        val statusLabel = statusText.text.toString()
        vpnIo.execute {
            val ip = IpProbe.fetchPublicIp()
            val location = ip?.let { IpProbeFetchLocation(it) }
            val verdict = when {
                // Keadaan berubah selagi probe antre/berjalan: hasil
                // campuran dua keadaan tidak boleh jadi vonis.
                vpnState.status != state.status ||
                    vpnState.generation != state.generation ->
                    s("Keadaan VPN berubah selagi memeriksa. Jalankan tes lagi.",
                        "The VPN state changed while checking. Run the test again.")
                state.status == VpnStatus.CONNECTED && ip != null &&
                    lastDirectIp != null && ip == lastDirectIp ->
                    s("⚠ IP sama dengan IP asli padahal VPN terhubung!",
                        "⚠ IP is the same as your real IP even though the VPN is connected!")
                state.status == VpnStatus.CONNECTED && ip == null ->
                    s("IP publik tidak terdeteksi, jadi jalur keluar belum terbukti.",
                        "The public IP could not be detected, so the exit route is not proven.")
                state.status == VpnStatus.CONNECTED &&
                    !ipChangeProven(lastDirectIp, ip) ->
                    s("IP terlihat, tapi perubahan dari IP asli belum terbukti (keluarga IP berbeda/baseline tidak ada).",
                        "An IP is visible, but a change from the real IP is not proven (different IP family or no baseline).")
                state.status == VpnStatus.CONNECTED ->
                    s("✓ IP keluar lewat VPN, timezone/bahasa halaman mengikuti profil.",
                        "✓ IP exits via the VPN, page timezone/language follow the profile.")
                state.blocked ->
                    s("✓ Trafik akun diblokir (fail-closed), tidak ada yang bocor.",
                        "✓ Account traffic is blocked (fail-closed), nothing leaks.")
                else -> s("VPN mati: website melihat IP asli HP.",
                        "VPN off: websites see the phone's real IP.")
            }
            val text = buildString {
                appendLine(s("Status: $statusLabel", "Status: $statusLabel"))
                appendLine(
                    s(
                        "IP publik yang terlihat: ${ip ?: "tidak terdeteksi"}",
                        "Visible public IP: ${ip ?: "not detected"}"
                    )
                )
                if (location != null) {
                    appendLine(
                        s(
                            "Lokasi IP: ${location.label()}",
                            "IP location: ${location.label()}"
                        )
                    )
                }
                appendLine(
                    s(
                        "Timezone halaman: ${eff.timeZone ?: "sistem HP"}",
                        "Page timezone: ${eff.timeZone ?: "phone system"}"
                    )
                )
                appendLine(
                    s(
                        "Bahasa halaman: ${eff.language ?: "sistem HP"}",
                        "Page language: ${eff.language ?: "phone system"}"
                    )
                )
                appendLine(s("Lokasi GPS: diblokir", "GPS location: blocked"))
                appendLine(s("WebRTC: diblokir", "WebRTC: blocked"))
                appendLine(
                    s(
                        "Mikrofon/kamera: tanya dulu, hanya muse.ai",
                        "Microphone/camera: ask first, muse.ai only"
                    )
                )
                appendLine()
                append(verdict)
            }
            runOnUiThread { if (dialog.isShowing) dialog.setMessage(text) }
        }
    }

    // ---------------- Bahasa UI + onboarding ----------------

    /**
     * Ganti bahasa tampilan langsung tanpa restart: UI dibangun ulang,
     * WebView/sesi akun dan keadaan VPN tetap hidup. Bahasa halaman
     * privacy isolation tidak disentuh.
     */
    private fun setUiLanguage(language: UiLanguage) {
        store.uiLanguageRaw = language.name
        uiLang = language
        if (!mainUiStarted) return
        rebuildUiPreservingWebViews()
        toast(
            s(
                "Bahasa tampilan: Bahasa Indonesia",
                "Display language: English"
            )
        )
    }

    /**
     * Rebuild the shell (language or dark/light change) while the
     * account WebViews, sessions, and VPN state stay alive.
     * Without this, toggling the system theme left dark canvas
     * with light-mode text (unreadable account rows).
     */
    private fun rebuildUiPreservingWebViews() {
        // Tour yang sedang jalan (termasuk tour pertama) dilanjutkan
        // di langkah yang sama, bukan dibuang diam-diam.
        val tourWasShowing = tourOverlay != null
        val tourStep = tourStepIndex
        val tourDoneCallback = tourOnDone
        val tourModeWas = tourMode
        closePopup()
        clearTourHighlight()
        tourOverlay = null
        tourOnDone = null
        for (web in webViews.values) {
            (web.parent as? ViewGroup)?.removeView(web)
            applyDarkening(web)
        }
        buildUi()
        // An open Room & broadcast page lives on the old root
        // frame: move it to the new one instead of orphaning it
        // (invisible page, live poll/Back, duplicate page on top).
        if (activeRoomPage !== embeddedRoomPage) {
            rootFrame?.let { activeRoomPage?.reattachTo(it) }
        }
        renderAccounts()
        activeAccountId?.let { showAccount(it, loadHome = false) }
        renderState()
        if (tourWasShowing) {
            tourOnDone = tourDoneCallback
            tourMode = tourModeWas
            showTourOverlay()
            showTourStep(tourStep)
        }
    }

    private var lastNightMode: Boolean? = null
    private var lastFontScale: Float? = null
    private var lastDensityDpi: Int? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nowNight = (newConfig.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val wasNight = lastNightMode
        lastNightMode = nowNight
        // Font besar / kepadatan layar berubah: teks yang sudah
        // dibangun tidak ikut membesar sendiri. Bangun ulang shell
        // (WebView/sesi/VPN tetap hidup) alih-alih Activity recreate
        // yang membuang halaman akun.
        val fontChanged = lastFontScale != null &&
            lastFontScale != newConfig.fontScale
        val densityChanged = lastDensityDpi != null &&
            lastDensityDpi != newConfig.densityDpi
        lastFontScale = newConfig.fontScale
        lastDensityDpi = newConfig.densityDpi
        if (!mainUiStarted) {
            // Layar pilih bahasa: gambar ulang dengan tema/font baru.
            if ((wasNight != null && wasNight != nowNight) ||
                fontChanged || densityChanged
            ) {
                showLanguagePickerFirstRun()
            }
            return
        }
        if (tourOverlay != null &&
            (wasNight == null || wasNight == nowNight) &&
            !fontChanged && !densityChanged
        ) {
            // Rotasi saat tour: hitung ulang cap kartu + sorotan.
            showTourStep(tourStepIndex)
        }
        if ((wasNight != null && wasNight != nowNight) ||
            fontChanged || densityChanged
        ) {
            rebuildUiPreservingWebViews()
        }
    }

    /** Menu bahasa tampilan + putar ulang tour. */
    private fun languageDialog() {
        fun mark(language: UiLanguage, name: String): String =
            if (uiLang == language) "$name ✓" else name
        choiceDialog(
            title = s("Bahasa tampilan", "Display language"),
            message = s(
                "Bahasa teks Muse Deck saja. Ini tidak mengubah bahasa " +
                    "halaman yang dilihat website — itu diatur terpisah di " +
                    "tab Privasi, lalu Privasi / isolasi (bahasa halaman).",
                "The language of Muse Deck's own text only. This does not " +
                    "change the page language websites see — that is set " +
                    "separately in the Privacy tab, then Privacy / isolation (page language)."
            ),
            choices = listOf(
                mark(UiLanguage.INDONESIAN, "Bahasa Indonesia"),
                mark(UiLanguage.ENGLISH, "English"),
                s("Lihat tour lagi", "Replay the tour")
            ),
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            when (which) {
                0 -> setUiLanguage(UiLanguage.INDONESIAN)
                1 -> setUiLanguage(UiLanguage.ENGLISH)
                else -> showTourReplay()
            }
        }
    }

    /**
     * Layar pertama pengguna baru: pilihan bahasa besar, sebelum UI
     * utama (dan sebelum muse.ai dimuat). Pilihan tersimpan; tour
     * sesudahnya tampil dalam bahasa itu.
     */
    private fun showLanguagePickerFirstRun() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(canvas)
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        container.addView(
            label("Muse Deck", 30f, bold = true).apply { gravity = Gravity.CENTER }
        )
        container.addView(
            label(
                "Pilih bahasa / Choose your language",
                20f, bold = true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, dp(8))
            }
        )
        container.addView(
            label(
                "Bahasa tampilan aplikasi. Bisa diganti kapan saja di " +
                    "tab Setelan, lalu Bahasa. / App display language. " +
                    "You can change it anytime in the Settings tab, then Language.",
                15f, color = inkSecondary
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(24))
            }
        )
        fun bigChoice(text: String, language: UiLanguage): Button =
            Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 20f
                setTypeface(typeface, Typeface.BOLD)
                val isDefault = uiLang == language
                setTextColor(if (isDefault) Color.WHITE else ink)
                background = roundedBg(
                    if (isDefault) accent else card, 18, hairline
                )
                minHeight = dp(72)
                isSingleLine = false
                maxLines = 3
                ellipsize = null
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
                setOnClickListener {
                    store.uiLanguageRaw = language.name
                    uiLang = language
                    showTourFirstRun()
                }
            }
        container.addView(bigChoice("Bahasa Indonesia", UiLanguage.INDONESIAN))
        container.addView(bigChoice("English", UiLanguage.ENGLISH))
        val scroll = ScrollView(this).apply {
            setBackgroundColor(canvas)
            isFillViewport = true
            addView(container)
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
    }

    /**
     * Tour pertama: UI utama dibangun dulu, lalu kartu tour
     * melayang di bawah dan menunjuk elemen NYATA (chip rute,
     * layar Akun, + Tambah akun, chip keputusan, switch VPN
     * di Privasi, Setelan). Tab berpindah mengikuti langkah.
     * Lewati selalu ada.
     */
    private fun showTourFirstRun() {
        tourMode = TourMode.FIRST_RUN
        tourOnDone = {
            store.onboardingTourDone = true
        }
        startMainUi()
        showTourOverlay()
    }

    /** Tour dari tab Setelan → Ulangi tour. */
    private fun showTourReplay() {
        if (!mainUiStarted) return
        tourMode = TourMode.REPLAY
        tourOnDone = {}
        showTourOverlay()
    }

    /**
     * Tour "Yang baru" sekali tampil (pengguna lama hasil
     * update). Dilewati = tetap ditandai sudah dilihat, tidak
     * pernah dipaksa lagi.
     */
    private fun showWhatsNew() {
        if (!mainUiStarted || tourOverlay != null) return
        tourMode = TourMode.WHATS_NEW
        tourOnDone = {
            store.whatsNewSeenVersion = WHATS_NEW_VERSION
        }
        showTourOverlay()
    }

    private data class TourStep(val title: String, val body: String)

    private fun tourSteps(): List<TourStep> =
        if (tourMode == TourMode.WHATS_NEW) {
            whatsNewSteps()
        } else {
            firstRunTourSteps()
        }

    /** Tour "Yang baru" sekali tampil untuk pengguna lama. */
    private fun whatsNewSteps(): List<TourStep> = listOf(
        TourStep(
            s(
                "Yang baru: navigasi bawah + tab Project",
                "What's new: bottom navigation + Projects tab"
            ),
            s(
                "Menu ☰ diganti bar bawah: Chat, Akun, " +
                    "Project, File, Privasi, Setelan — badge " +
                    "menunjukkan jumlah akun dan projectmu. " +
                    "Project punya layar sendiri: side chat " +
                    "baru bisa dimulai dari sana dan tersimpan " +
                    "ke project sendiri. Di atas chat selalu " +
                    "ada chip " +
                    "rute (yang dilingkari biru): timezone, " +
                    "bahasa halaman, dan bukti IP. Hijau hanya " +
                    "bila IP terbukti berganti lewat VPN.",
                "The ☰ menu is replaced by a bottom bar: Chat, " +
                    "Accounts, Projects, Files, Privacy, " +
                    "Settings — badges show how many accounts " +
                    "and projects you have. Projects has its " +
                    "own screen: start a new side chat there " +
                    "and it saves into the project by itself. " +
                    "Above the chat there is always a " +
                    "route chip (circled in blue): timezone, " +
                    "page language, and IP proof. Green only " +
                    "when the IP is proven changed via the VPN."
            )
        ),
        TourStep(
            s(
                "Akun ultra-compact bergrup PIN + A–Z",
                "Ultra-compact accounts, PIN + A–Z groups"
            ),
            s(
                "Layar Akun ini: judul + jumlah, cari dan chip " +
                    "filter nempel di atas, grup PIN lalu huruf " +
                    "A–Z, avatar berwarna, kode negara rute, " +
                    "switch On/Off, dan tombol + Tambah akun + " +
                    "Tidurkan idle di bawah. Barisnya hanya " +
                    "ultra-compact — toggle kepadatan sudah " +
                    "dihapus. Titik radar + lonceng keputusan " +
                    "tetap ada; persetujuan tetap hanya bisa " +
                    "diklik di halaman Muse akun itu.",
                "This Accounts screen: title + count, sticky " +
                    "search and filter chips, PIN group then " +
                    "A–Z letters, colored avatars, route country " +
                    "code, On/Off switches, and + Add account + " +
                    "Sleep idle at the bottom. Rows are " +
                    "ultra-compact only — the density toggle is " +
                    "gone. Radar dots + the decision bell stay; " +
                    "approval can still only be tapped on that " +
                    "Muse account page."
            )
        ),
        TourStep(
            s(
                "Auto-approve smart (DWYOR)",
                "Smart auto-approve (DWYOR)"
            ),
            s(
                "Pegal mantengin kartu persetujuan? Buka " +
                    "dialog auto-approve akun, nyalakan " +
                    "Auto-approve lalu Mode smart: kartu " +
                    "risiko rendah (buka situs, unduh) " +
                    "approve sendiri. Kartu destruktif dan " +
                    "uang selalu menunggumu; kirim/posting/" +
                    "unggah tetap butuh kepercayaan. Mati " +
                    "secara bawaan, tiap klik tercatat — " +
                    "DWYOR, risiko tanggung sendiri.",
                "Tired of babysitting approval cards? Open " +
                    "an account's auto-approve dialog, turn " +
                    "on Auto-approve then Smart mode: " +
                    "low-risk cards (open site, download) " +
                    "approve themselves. Destructive and " +
                    "money cards always wait; send/post/" +
                    "upload still need trust. Off by " +
                    "default, every click logged — DWYOR."
            )
        ),
        TourStep(
            s("Privasi + File + Setelan", "Privacy + Files + Settings"),
            s(
                "Tab Privasi berisi kartu rute, switch VPN, " +
                    "impor .conf, fail-closed yang selalu nyala, " +
                    "ringkasan akun/RAM, dan unduhan terakhir. " +
                    "Tab File berisi daftar unduhan. Tab Setelan " +
                    "berisi semua pengaturan lama, termasuk " +
                    "Ulangi tour. Tour ini tidak tampil lagi.",
                "The Privacy tab holds the route card, VPN " +
                    "switch, .conf import, always-on fail-closed, " +
                    "account/RAM summary, and the last download. " +
                    "The Files tab holds your downloads. The " +
                    "Settings tab holds every old setting, " +
                    "including Replay the tour. This tour will " +
                    "not show again."
            )
        ),
        TourStep(
            s(
                "Shortcut akun + balasan room",
                "Account shortcuts + room replies"
            ),
            s(
                "Menu akun sekarang punya Tambahkan ke layar " +
                    "utama: satu ketuk dari launcher langsung " +
                    "masuk akun itu. Di room, Balas mengutip " +
                    "pesan yang tepat dan tombol skenario " +
                    "(Brainstorm, Review, Rencana, Putuskan, " +
                    "Serah terima) mengisi kotak pesan — " +
                    "tidak langsung kirim.",
                "The account menu now has Add to Home screen: " +
                    "one tap from the launcher goes straight " +
                    "into that account. In a room, Reply quotes " +
                    "the exact message and scenario buttons " +
                    "(Brainstorm, Review, Plan, Decide, " +
                    "Handoff) fill the message box — they do " +
                    "not send by themselves."
            )
        )
    )

    private fun firstRunTourSteps(): List<TourStep> = listOf(
        TourStep(
            s(
                "1. Chat + chip rute + navigasi bawah",
                "1. Chat + route chip + bottom navigation"
            ),
            s(
                "Selamat datang! Halaman Muse besar di tengah. " +
                    "Chip rute yang dilingkari biru selalu " +
                    "kelihatan di atas chat: timezone, bahasa " +
                    "halaman, dan bukti IP. Di bawah ada 6 tab: " +
                    "Chat, Akun, Project, File, Privasi, " +
                    "Setelan. Lonceng " +
                    "🔔 di kanan atas menghitung akun yang " +
                    "menunggu keputusanmu.",
                "Welcome! The Muse page is big in the middle. " +
                    "The blue-circled route chip is always " +
                    "visible above the chat: timezone, page " +
                    "language, and IP proof. Below are 6 tabs: " +
                    "Chat, Accounts, Projects, Files, Privacy, " +
                    "Settings. " +
                    "The 🔔 bell at the top right counts " +
                    "accounts waiting for your decision."
            )
        ),
        TourStep(
            s("2. Layar Akun", "2. The Accounts screen"),
            s(
                "Ini daftar akunmu, layar penuh. Tiap akun login " +
                    "sendiri dan tidak tercampur; status di bawah " +
                    "nama jujur: \"Sudah login\" atau \"Belum " +
                    "login\". Ketuk baris untuk berpindah. Switch " +
                    "hijau On/Off: On = bangun, Off = tidur hemat " +
                    "RAM (login tetap tersimpan). Cari dan chip " +
                    "filter nempel di atas, grup PIN lalu A–Z, " +
                    "baris ultra-compact tetap ringan walau akun " +
                    "puluhan.",
                "This is your account list, full-screen. Each " +
                    "account signs in separately and they never " +
                    "mix; the status under the name is honest: " +
                    "\"Signed in\" or \"Not signed in\". Tap a row " +
                    "to switch. The green On/Off switch: On = " +
                    "awake, Off = sleeping to save RAM (the login " +
                    "stays saved). Search and filter chips stick " +
                    "at the top, PIN group then A–Z, and the " +
                    "ultra-compact rows stay light even with " +
                    "dozens of accounts."
            )
        ),
        TourStep(
            s("3. Tambah akun", "3. Add an account"),
            s(
                "Mau akun kedua? Ketuk tombol \"+ Tambah akun\" " +
                    "yang dilingkari biru di bawah, beri nama, " +
                    "lalu login di halaman Muse seperti biasa. " +
                    "Di sebelahnya ada \"Tidurkan idle\" untuk " +
                    "menghemat RAM. Tombol \"…\" di tiap baris " +
                    "membuka menu akun: pin, email, cookie, " +
                    "ganti nama, hapus.",
                "Want a second account? Tap the blue-circled " +
                    "\"+ Add account\" button at the bottom, give " +
                    "it a name, then sign in on the Muse page as " +
                    "usual. Next to it is \"Sleep idle\" to save " +
                    "RAM. The \"…\" button on each row opens the " +
                    "account menu: pin, e-mail, cookies, rename, " +
                    "delete."
            )
        ),
        TourStep(
            s(
                "4. Titik radar + kotak keputusan",
                "4. Radar dots + decision inbox"
            ),
            s(
                "Titik warna di tiap baris: biru agent bekerja, " +
                    "hijau selesai belum dilihat, oranye diduga " +
                    "macet, merah menunggu persetujuanmu. Chip " +
                    "\"Perlu keputusan\" dan lonceng 🔔 " +
                    "mengumpulkan akun yang butuh kamu; ketuk " +
                    "akun untuk melompat ke halamannya. " +
                    "Persetujuan hanya bisa diklik di halaman " +
                    "Muse akun itu — tidak pernah dari daftar ini.",
                "The colored dot on each row: blue agent " +
                    "working, green done and unseen, orange " +
                    "possibly stuck, red waiting for your " +
                    "approval. The \"Needs decision\" chip and " +
                    "the 🔔 bell collect accounts that need you; " +
                    "tap an account to jump to its page. Approval " +
                    "can only be tapped on that Muse account " +
                    "page — never from this list."
            )
        ),
        TourStep(
            s("5. Privasi + switch VPN", "5. Privacy + the VPN switch"),
            s(
                "Tab Privasi berisi kartu rute, status, IP, dan " +
                    "switch VPN yang dilingkari biru. VPN tidak " +
                    "wajib. Kalau mau memakai: ketuk \"Impor " +
                    "file .conf\", pilih file .conf dari penyedia " +
                    "VPN-mu, lalu nyalakan switch VPN. Selama VPN " +
                    "menyambung atau gagal, halaman diblokir " +
                    "supaya IP aslimu tidak bocor (fail-closed " +
                    "selalu nyala).",
                "The Privacy tab holds the route card, status, " +
                    "IP, and the blue-circled VPN switch. The VPN " +
                    "is optional. To use it: tap \"Import .conf " +
                    "file\", pick the .conf file from your VPN " +
                    "provider, then turn the VPN switch on. While " +
                    "the VPN is connecting or has failed, pages " +
                    "are blocked so your real IP cannot leak " +
                    "(fail-closed is always on)."
            )
        ),
        TourStep(
            s("6. File, Setelan, lalu selesai", "6. Files, Settings, then done"),
            s(
                "Tab File berisi daftar unduhanmu (nama + folder tujuan selalu disebut). Tab Setelan " +
                    "ini berisi semuanya: Jalur internet, " +
                    "Privasi, Tes kebocoran, Bahasa, Pembaruan, " +
                    "Diagnostik, Unduhan, Notifikasi, Room & broadcast (lampirkan banyak file, tempel clipboard, ekspor/impor chat room .json/.md), dan Ulangi " +
                    "tour. Selesai — selamat memakai Muse Deck!",
                "The Files tab holds your downloads (name + destination folder always stated). This " +
                    "Settings tab holds everything else: Internet " +
                    "route, Privacy, Leak test, Language, " +
                    "Updates, Diagnostics, Downloads, " +
                    "Notifications, Room & broadcast (attach many files, paste from clipboard, export/import room chat .json/.md), and Replay the tour. Done — " +
                    "enjoy Muse Deck!"
            )
        )
    )

    private fun showTourOverlay() {
        val frame = rootFrame ?: return
        if (tourOverlay != null) return
        val steps = tourSteps()
        val overlay = FrameLayout(this).apply {
            // Modal: ketukan di luar kartu tidak boleh mengoperasikan
            // tab/akun di belakang tour.
            isClickable = true
            isFocusable = true
        }
        // Kartu di bawah; area atas tetap tembus pandang supaya
        // elemen yang ditunjuk terlihat. Kartu sendiri menangkap ketuk.
        val cardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(card, 20, hairline)
            setPadding(dp(20), dp(16), dp(20), dp(16))
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) }
        }
        val progressText = label("", 13f, bold = true, color = inkSecondary)
        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = steps.size
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6)
            ).apply { topMargin = dp(8) }
        }
        val titleText = label("", 21f, bold = true).apply {
            setPadding(0, dp(14), 0, dp(8))
            isSingleLine = false
            ellipsize = null
        }
        val bodyText = label("", 16f, color = inkSecondary).apply {
            setLineSpacing(0f, 1.25f)
            isSingleLine = false
            ellipsize = null
        }
        // Isi bisa di-scroll pada font besar; tombol selalu terlihat.
        val bodyScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleText)
                addView(bodyText)
            })
        }
        val backButton = smallButton(s("Kembali", "Back")).apply {
            textSize = 17f
            minHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { showTourStep(tourStepIndex - 1) }
        }
        val skipButton = smallButton(s("Lewati", "Skip")).apply {
            textSize = 17f
            minHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
            setOnClickListener { finishTour() }
        }
        val nextButton = smallButton(s("Lanjut", "Next")).apply {
            setTextColor(Color.WHITE)
            background = roundedBg(accent, 14)
            setTypeface(typeface, Typeface.BOLD)
            textSize = 19f
            minHeight = dp(64)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                if (tourStepIndex == steps.lastIndex) finishTour()
                else showTourStep(tourStepIndex + 1)
            }
        }
        cardView.addView(progressText)
        cardView.addView(progress)
        cardView.addView(bodyScroll)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        buttons.addView(backButton)
        buttons.addView(skipButton)
        cardView.addView(buttons)
        cardView.addView(nextButton)
        overlay.addView(cardView)
        // Simpan referensi render di tag supaya showTourStep bisa
        // memperbarui kartu yang sama.
        overlay.tag = TourCard(progressText, progress, titleText, bodyText,
            backButton, skipButton, nextButton, bodyScroll)
        tourOverlay = overlay
        frame.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        showTourStep(0)
    }

    private class TourCard(
        val progressText: TextView,
        val progress: ProgressBar,
        val titleText: TextView,
        val bodyText: TextView,
        val backButton: Button,
        val tourSkipButton: Button,
        val nextButton: Button,
        val bodyScroll: ScrollView
    )

    private fun showTourStep(step: Int) {
        val overlay = tourOverlay ?: return
        val steps = tourSteps()
        tourStepIndex = tourStepAfter(step, 0, steps.size)
        val cardView = overlay.tag as TourCard
        cardView.progressText.text = s(
            "Langkah ${tourStepIndex + 1} dari ${steps.size}",
            "Step ${tourStepIndex + 1} of ${steps.size}"
        )
        cardView.progress.progress = tourStepIndex + 1
        cardView.titleText.text = steps[tourStepIndex].title
        cardView.bodyText.text = steps[tourStepIndex].body
        cardView.bodyScroll.scrollTo(0, 0)
        // Cap tinggi isi: di landscape/font besar kartu tidak boleh
        // mendorong tombol keluar layar; isi pendek tetap ringkas.
        cardView.bodyScroll.post {
            val cap = minOf(
                dp(320),
                (resources.displayMetrics.heightPixels * 0.34f).toInt()
            )
            val content = cardView.bodyScroll.getChildAt(0)?.height ?: 0
            val params = cardView.bodyScroll.layoutParams
            val target = if (content > cap) {
                cap
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (params.height != target) {
                params.height = target
                cardView.bodyScroll.layoutParams = params
            }
        }
        cardView.backButton.visibility =
            if (tourStepIndex == 0) View.GONE else View.VISIBLE
        // Step 1 has no Back: Skip takes the full row instead of
        // leaving an empty half beside it.
        (cardView.tourSkipButton.layoutParams as
            LinearLayout.LayoutParams).apply {
            marginStart = if (tourStepIndex == 0) 0 else dp(10)
        }
        cardView.tourSkipButton.requestLayout()
        cardView.nextButton.text = if (tourStepIndex == steps.lastIndex) {
            s("Selesai", "Finish")
        } else {
            s("Lanjut", "Next")
        }
        // Tunjuk elemen nyata: tab berpindah mengikuti
        // langkah, kartu tour selalu di atas.
        clearTourHighlight()
        if (tourMode == TourMode.WHATS_NEW) {
            when (tourStepIndex) {
                0 -> {
                    showTab(DeckTab.CHAT)
                    routeChip?.let { highlightTourTarget(it) }
                }
                1 -> {
                    openHub(HubFilter.ALL)
                    hubChipsRow?.let { highlightTourTarget(it) }
                }
                2 -> {
                    showTab(DeckTab.PRIVACY)
                    routeCard?.let { highlightTourTarget(it) }
                }
                else -> {
                    // Shortcut akun + room replies: the account
                    // list is where the shortcut menu lives.
                    openHub(HubFilter.ALL)
                    hubListView?.let { highlightTourTarget(it) }
                }
            }
        } else {
            when (tourStepIndex) {
                0 -> {
                    showTab(DeckTab.CHAT)
                    routeChip?.let { highlightTourTarget(it) }
                }
                1 -> {
                    openHub(HubFilter.ALL)
                    hubListView?.let { highlightTourTarget(it) }
                }
                2 -> {
                    openHub(HubFilter.ALL)
                    addAccountBtn?.let { highlightTourTarget(it) }
                }
                3 -> {
                    openHub(HubFilter.ALL)
                    hubChipsRow?.let { highlightTourTarget(it) }
                }
                4 -> {
                    showTab(DeckTab.PRIVACY)
                    highlightTourTarget(vpnSwitch)
                }
                else -> {
                    showTab(DeckTab.SETTINGS)
                    settingsPage?.let { highlightTourTarget(it) }
                }
            }
        }
        tourOverlay?.bringToFront()
    }

    private fun highlightTourTarget(target: View) {
        tourHighlighted = target to target.background
        target.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.argb(28, 0, 113, 227))
            setStroke(dp(3), accent)
        }
    }

    private fun clearTourHighlight() {
        tourHighlighted?.let { (view, bg) -> view.background = bg }
        tourHighlighted = null
    }

    private fun finishTour() {
        clearTourHighlight()
        tourOverlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        tourOverlay = null
        showTab(DeckTab.CHAT)
        if (tourMode == TourMode.FIRST_RUN) {
            // Pengguna baru sudah dapat fitur yang sama di tour
            // pertama: "Yang baru" tidak perlu tampil sesudahnya.
            store.whatsNewSeenVersion = WHATS_NEW_VERSION
        }
        val done = tourOnDone
        tourOnDone = null
        done?.invoke()
        // Cek pembaruan yang ditunda selama tour pertama.
        maybeAutoUpdateCheck()
    }

    private inner class DeckWebViewClient(
        private val accountId: String,
        private val isPopup: Boolean = false
    ) : WebViewClient() {
        private var popupNavigated = false
        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            val url = request?.url ?: return false
            // Sinyal tautan eksternal dari script halaman: buka di
            // browser sistem, halaman akun tidak berpindah.
            if (ExternalLinks.isSignalPath(url.path)) {
                // Hanya frame utama, dan hanya dari halaman
                // dalam-aplikasi atau ketukan sungguhan: halaman
                // luar/iframe tidak boleh melempar browser sistem
                // ke situs sembarang tanpa ketukan.
                if (request?.isForMainFrame != false &&
                    ExternalLinks.shouldOpenSignal(
                        view?.url?.let { Uri.parse(it).host },
                        request?.hasGesture() == true
                    )
                ) {
                    ExternalLinks.parseSignal(url.path)?.let {
                        openExternal(Uri.parse(it))
                    }
                }
                return true
            }
            // Popup yang navigasi pertamanya ke host luar adalah
            // tautan target=_blank, bukan popup login: lempar ke
            // browser sistem dan tutup popup-nya.
            if (isPopup && !popupNavigated &&
                (url.scheme == "http" || url.scheme == "https") &&
                !isInAppHost(url.host)
            ) {
                popupNavigated = true
                openExternal(url)
                mainHandler.post { closePopup() }
                return true
            }
            if (isPopup) popupNavigated = true
            if (url.scheme != "http" && url.scheme != "https") {
                // Deep-link intent:// (mis. ajakan buka aplikasi Muse)
                // jangan lempar keluar: sesi akun harus tetap di sini.
                if (url.scheme == "intent") return true
                openExternal(url)
                return true
            }
            if (isInAppHost(url.host)) return false
            // Redirect otomatis (tanpa sentuhan pengguna) ke host luar
            // jangan melempar ke browser sistem: halaman pendaratan
            // muse.ai bisa redirect sendiri dan sesi akun hilang dari
            // aplikasi. Ketukan pengguna pada tautan luar tetap dibuka
            // di browser sistem.
            if (request?.hasGesture() != true) return false
            openExternal(url)
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            // Fail-closed lapis kedua: selama VPN menyambung/gagal, tidak ada
            // satu pun muatan (halaman, fetch, websocket upgrade HTTP) yang
            // boleh keluar dengan IP asli.
            if (vpnState.blocked) {
                return WebResourceResponse(
                    "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                )
            }
            // Hanya emulator CI (debug): file unduhan artifact-like
            // lokal dengan Content-Disposition attachment supaya
            // DownloadListener sungguhan terpicu. Fail-closed di atas
            // tetap menang saat VPN memblokir.
            if (testArtifact && request?.url?.host == "muse.ai" &&
                request.url.path == "/artifact-download.txt"
            ) {
                return WebResourceResponse(
                    "text/plain", "utf-8", 200, "OK",
                    mapOf(
                        "Content-Disposition" to
                            "attachment; filename=artifact-download.txt"
                    ),
                    ByteArrayInputStream("artifact uji\n".toByteArray())
                )
            }
            return null
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            progressBar.visibility = View.INVISIBLE
            if (isPopup) {
                popupLastHost = url?.let { Uri.parse(it).host }
            }
            if (view != null && !WebViewFeature.isFeatureSupported(
                    WebViewFeature.DOCUMENT_START_SCRIPT
                )
            ) {
                // Best-effort di WebView lama: script isolasi tetap
                // dipasang walau terlambat (bukan document-start).
                view.evaluateJavascript(
                    isolationScript(currentEffectiveIsolation()) +
                        ExternalLinks.initScript,
                    null
                )
            }
            if (view != null && !isPopup) {
                // Bendera auto-approve disembuhkan tiap muat:
                // setelan tersimpan per akun selalu menang atas
                // seed lama. WebView lama tanpa document-start
                // script memasang detektornya di sini (terlambat,
                // tapi tetap hanya melaporkan; Kotlin memutuskan).
                val account = accounts.firstOrNull { it.id == accountId }
                if (account != null) {
                    if (!WebViewFeature.isFeatureSupported(
                            WebViewFeature.DOCUMENT_START_SCRIPT
                        )
                    ) {
                        view.evaluateJavascript(
                            autoApproveInitScript(
                                account.autoApprove.enabled
                            ), null
                        )
                    }
                    view.evaluateJavascript(
                        autoApproveUpdateScript(
                            account.autoApprove.enabled
                        ), null
                    )
                }
            }
            flushCookies()
            touchAccount(accountId, url)
            if (view != null) {
                maybeAutofillEmail(view, accountId)
                // Status login dari bukti halaman; SPA Muse
                // merender form/chat belakangan, probe diulang.
                probeSessionStatus(view, accountId)
                if (!isPopup) probeAgentStatus(view, accountId)
                for (delayMs in longArrayOf(2_500L, 6_000L)) {
                    mainHandler.postDelayed(
                        {
                            if (view.isAttachedToWindow) {
                                probeSessionStatus(view, accountId)
                            }
                            if (!isPopup &&
                                webViews[accountId] === view
                            ) {
                                probeAgentStatus(view, accountId)
                            }
                        },
                        delayMs
                    )
                }
            }
        }
    }

    private inner class DeckWebChromeClient(
        private val accountId: String,
        private val isPopup: Boolean = false
    ) : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progressBar.progress = newProgress
            progressBar.visibility =
                if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message?
        ): Boolean {
            if (vpnState.blocked) {
                // Fail-closed: popup kosong yang tidak bisa dimuat
                // hanya membingungkan; tolak dan jelaskan.
                toast(
                    s(
                        "Popup ditahan: VPN belum terbukti tersambung " +
                            "(fail-closed).",
                        "Popup held: the VPN is not proven connected " +
                            "yet (fail-closed)."
                    )
                )
                return false
            }
            val transport = resultMsg?.obj as? WebView.WebViewTransport
                ?: return false
            // Popup auth (Google/Facebook/Apple) di profil akun yang sama.
            // Popup sebelumnya ditutup dulu: dua popup bertumpuk
            // membocorkan WebView dan membingungkan Back.
            closePopup()
            val popup = WebView(this@MainActivity)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(popup, profileName(accountId))
                val profile =
                    ProfileStore.getInstance().getOrCreateProfile(profileName(accountId))
                profile.cookieManager.setAcceptThirdPartyCookies(popup, true)
            }
            configureWebView(popup, accountId, isPopup = true)
            popupWebView = popup
            popupAccountId = accountId
            popupLastHost = null
            popupDialog = AlertDialog.Builder(this@MainActivity)
                .setView(popup)
                // Visible way out: Back/outside-tap alone was
                // undiscoverable, especially mid sign-in.
                .setNegativeButton(s("Tutup popup", "Close popup")) {
                    _, _ -> closePopup()
                }
                .setOnDismissListener { closePopup() }
                .show()
            transport.webView = popup
            resultMsg?.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView?) {
            val owner = popupAccountId
            val lastHost = popupLastHost
            closePopup()
            // Reload hanya bila popup auth benar-benar mendarat di
            // host login/Muse untuk akun yang sedang aktif. Popup
            // tautan luar yang ditutup tidak boleh membuang draft
            // ketikan di halaman akun.
            if (!vpnState.blocked && owner != null &&
                owner == activeAccountId && isInAppHost(lastHost)
            ) {
                activeWebView()?.reload()
            }
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback
            this@MainActivity.fileChooserAccountId = accountId
            this@MainActivity.fileChooserFromPopup = isPopup
            // createIntent() is ACTION_GET_CONTENT, which on
            // Samsung opens My Files in checkbox multi-select
            // mode where a tap only ticks the file and "Batal"
            // silently attaches nothing. Build an SAF
            // OPEN_DOCUMENT intent instead: one tap picks.
            // Camera capture keeps the platform intent.
            val capture = fileChooserParams?.isCaptureEnabled ==
                true
            val multiple = fileChooserParams?.mode ==
                FileChooserParams.MODE_OPEN_MULTIPLE
            val (mimeType, mimeExtra) = fileChooserMimeSpec(
                fileChooserParams?.acceptTypes
            )
            val intent = if (capture) {
                fileChooserParams?.createIntent()
            } else {
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mimeType
                    if (mimeExtra.isNotEmpty()) {
                        putExtra(
                            Intent.EXTRA_MIME_TYPES, mimeExtra
                        )
                    }
                    putExtra(
                        Intent.EXTRA_ALLOW_MULTIPLE, multiple
                    )
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            AppLog.log(
                "file_chooser_open multiple=" + multiple +
                    " capture=" + capture +
                    " type=" + mimeType
            )
            if (intent == null) {
                this@MainActivity.filePathCallback = null
                this@MainActivity.fileChooserAccountId = null
                this@MainActivity.fileChooserFromPopup = false
                filePathCallback?.onReceiveValue(null)
                return false
            }
            return try {
                fileChooserLauncher.launch(intent)
                true
            } catch (e: Exception) {
                // SAF picker missing: fall back to the platform
                // intent before giving up on the callback.
                val fallback = try {
                    fileChooserParams?.createIntent()
                } catch (e2: Exception) {
                    null
                }
                if (fallback != null && fallback !== intent) {
                    try {
                        fileChooserLauncher.launch(fallback)
                        return true
                    } catch (e3: Exception) {
                        // fall through to null answer below
                    }
                }
                // Tidak ada pemilih file: callback wajib dijawab null,
                // kalau tidak halaman menunggu selamanya.
                this@MainActivity.filePathCallback = null
                this@MainActivity.fileChooserAccountId = null
                this@MainActivity.fileChooserFromPopup = false
                toast(
                    s(
                        "Pemilih file tidak bisa dibuka " +
                            "di perangkat ini.",
                        "The file picker cannot be opened " +
                            "on this device."
                    )
                )
                filePathCallback?.onReceiveValue(null)
                false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            handleMediaPermissionRequest(accountId, request, isPopup)
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest?) {
            if (request == null) return
            // Halaman membatalkan request (mis. navigasi): tutup dialog
            // yang sedang tampil, jangan grant apa pun.
            if (pendingMedia?.request == request) {
                pendingMedia?.cancelled = true
                if (mediaDialog != null) {
                    pendingMedia = null
                    mediaDialog?.dismiss()
                    mediaDialog = null
                    processNextMediaRequest()
                }
                // Tanpa dialog = fase runtime permission; hasil
                // launcher menutupnya tanpa grant (cancelled).
            } else {
                mediaQueue.removeAll { it.request == request }
            }
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?
        ) {
            // Lokasi selalu ditolak, tanpa prompt.
            callback?.invoke(origin, false, false)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            val message = consoleMessage?.message() ?: return false
            if ((testMediaKind != null || testAutofill || testArtifact) &&
                message.startsWith("MUSEDECK_TEST ")
            ) {
                val result = message.removePrefix("MUSEDECK_TEST ") +
                    if (testArtifact) {
                        " route=" + vpnState.status.name.lowercase()
                    } else {
                        ""
                    }
                runOnUiThread {
                    testResultText?.text = getString(R.string.test_result, result)
                }
                return true
            }
            return false
        }
    }

    // ---------------- Izin mikrofon/kamera ----------------

    private fun runtimePermissionFor(kind: MediaKind): String = when (kind) {
        MediaKind.AUDIO -> Manifest.permission.RECORD_AUDIO
        MediaKind.VIDEO -> Manifest.permission.CAMERA
    }

    private fun hasRuntimePermission(kind: MediaKind): Boolean =
        ContextCompat.checkSelfPermission(
            this, runtimePermissionFor(kind)
        ) == PackageManager.PERMISSION_GRANTED

    private fun handleMediaPermissionRequest(
        accountId: String,
        request: PermissionRequest,
        fromPopup: Boolean = false
    ) {
        val host = request.origin?.host?.lowercase()?.trimEnd('.')
        val kinds = mediaKindsIn(request.resources.toList())
        // Hanya muse.ai (+subdomain) yang boleh memicu prompt, dan
        // hanya untuk audio/video. Host/resource lain: deny diam-diam.
        if (!isMediaHostAllowed(host) || kinds.isEmpty() || host == null) {
            request.deny()
            return
        }
        mediaQueue.addLast(
            PendingMediaRequest(request, accountId, host, kinds, fromPopup)
        )
        processNextMediaRequest()
    }

    private fun processNextMediaRequest() {
        if (pendingMedia != null || mediaQueue.isEmpty()) return
        pendingMedia = mediaQueue.removeFirst()
        advanceMediaRequest()
    }

    /** Putuskan jenis berikutnya: tersimpan, atau dialog per jenis. */
    private fun advanceMediaRequest() {
        val pending = pendingMedia ?: return
        while (pending.index < pending.kinds.size) {
            val kind = pending.kinds[pending.index]
            val stored = store.mediaDecision(pending.accountId, pending.host, kind)
            when (mediaAction(pending.host, stored)) {
                MediaAction.GRANT_STORED -> {
                    pending.approved.add(kind)
                    pending.index++
                }
                MediaAction.DENY_STORED, MediaAction.DENY_HOST -> pending.index++
                MediaAction.PROMPT -> {
                    showMediaPermissionDialog(pending, kind)
                    return
                }
            }
        }
        // Semua jenis diputuskan pengguna/tersimpan. Runtime permission
        // Android diminta hanya untuk yang disetujui dan belum dimiliki.
        if (pending.approved.isEmpty()) {
            finishMediaRequest(pending, emptyMap())
            return
        }
        val needed = pending.approved
            .filter { !hasRuntimePermission(it) }
            .map { runtimePermissionFor(it) }
            .distinct()
        if (needed.isEmpty()) {
            finishMediaRequest(pending, emptyMap())
        } else {
            mediaRuntimeLauncher.launch(needed.toTypedArray())
        }
    }

    private fun showMediaPermissionDialog(
        pending: PendingMediaRequest,
        kind: MediaKind
    ) {
        val accountName = accounts.firstOrNull { it.id == pending.accountId }?.name
            ?: s("Akun ini", "This account")
        val kindLower = mediaKindLabel(kind).lowercase()
        var decided = false
        fun choose(choice: MediaUserChoice?) {
            if (decided) return
            decided = true
            mediaDialog = null
            if (pendingMedia != pending) return
            if (choice != null) {
                val outcome = applyMediaChoice(choice)
                outcome.store?.let { decision ->
                    store.saveMediaDecision(
                        pending.accountId, pending.host, kind, decision
                    )
                }
                if (outcome.grantNow) pending.approved.add(kind)
            }
            // Batal (tombol kembali/ketuk luar) = tolak jenis ini saja,
            // tanpa menyimpan keputusan.
            pending.index++
            advanceMediaRequest()
        }
        mediaDialog = choiceDialog(
            title = s("Izinkan $kindLower?", "Allow $kindLower?"),
            message = s(
                "Akun \"$accountName\" — ${pending.host} meminta akses " +
                    "$kindLower (mis. voice input). Pilihan selalu/blokir " +
                    "tersimpan untuk akun ini dan bisa dicabut di tab Privasi, lalu Privasi / isolasi. " +
                    "WebRTC dan lokasi tetap diblokir.",
                "Account \"$accountName\" — ${pending.host} is asking for " +
                    "$kindLower access (e.g. voice input). Always/block " +
                    "choices are saved for this account and can be revoked " +
                    "in Settings, then Privacy. WebRTC and location stay blocked."
            ),
            choices = listOf(
                s("Izinkan sekali", "Allow once"),
                s("Selalu izinkan untuk akun ini", "Always allow for this account"),
                s("Blokir", "Block")
            ),
            negativeLabel = null,
            onCancel = { choose(null) }
        ) { which ->
            choose(
                when (which) {
                    0 -> MediaUserChoice.ONCE
                    1 -> MediaUserChoice.ALWAYS
                    else -> MediaUserChoice.BLOCK
                }
            )
        }
    }

    /**
     * Grant ke WebView hanya resource audio/video yang disetujui DAN
     * runtime permission-nya diberikan. Selain itu deny.
     */
    private fun finishMediaRequest(
        pending: PendingMediaRequest,
        runtimeGrants: Map<String, Boolean>
    ) {
        if (pendingMedia == pending) pendingMedia = null
        if (pending.cancelled) {
            pending.request.deny()
            processNextMediaRequest()
            return
        }
        val grantedKinds = pending.approved.filter { kind ->
            hasRuntimePermission(kind) ||
                runtimeGrants[runtimePermissionFor(kind)] == true
        }.toSet()
        val resources = grantedResources(
            pending.request.resources.toList(), grantedKinds
        )
        if (resources.isEmpty()) {
            pending.request.deny()
            if (pending.approved.isNotEmpty()) {
                // Pengguna setuju di dialog aplikasi, tapi izin Android
                // ditolak: jelaskan jalan keluarnya, jangan diam.
                val labels = pending.approved.joinToString(s(" dan ", " and ")) {
                    mediaKindLabel(it).lowercase()
                }
                val deniedDialog = AlertDialog.Builder(this)
                    .setTitle(s("Izin Android ditolak", "Android permission denied"))
                    .setMessage(
                        s(
                            "Muse Deck belum diizinkan Android memakai $labels, " +
                                "jadi permintaan situs ditolak. Izinkan di " +
                                "Settings HP → Aplikasi → Muse Deck → Izin, " +
                                "lalu coba lagi.",
                            "Android has not allowed Muse Deck to use the " +
                                "$labels, so the site request was denied. " +
                                "Allow it in phone Settings → Apps → " +
                                "Muse Deck → Permissions, then try again."
                        )
                    )
                    .setPositiveButton(s("Buka Settings", "Open Settings")) { _, _ ->
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (e: Exception) {
                            toast(s("Settings tidak bisa dibuka dari sini.",
                                "Settings cannot be opened from here."))
                        }
                    }
                    .setNegativeButton(s("Tutup", "Close"), null)
                    .create()
                // Request berikutnya menunggu dialog ini ditutup,
                // bukan menumpuk dialog izin di atasnya.
                deniedDialog.setOnDismissListener {
                    processNextMediaRequest()
                }
                deniedDialog.show()
                return
            }
        } else {
            pending.request.grant(resources.toTypedArray())
        }
        processNextMediaRequest()
    }

    /** Halaman uji emulator (debug saja), origin muse.ai. */
    private fun debugMediaTestPage(kind: MediaKind): String {
        val constraints = if (kind == MediaKind.AUDIO) {
            "{ audio: true }"
        } else {
            "{ video: true }"
        }
        val permName = if (kind == MediaKind.AUDIO) "microphone" else "camera"
        return """
            <!doctype html><html><body>
            <h1>Tes ${mediaKindLabel(kind).lowercase()} Muse Deck</h1>
            <button onclick="run()" style="font-size:28px;padding:24px">
              Mulai tes ${mediaKindLabel(kind).lowercase()}
            </button>
            <p id="out">menunggu</p>
            <script>
            async function run() {
              var rtc = 'RTC tidak diblokir';
              try { new RTCPeerConnection(); } catch (e) { rtc = 'RTC diblokir'; }
              var perm = 'query-gagal';
              try {
                perm = (await navigator.permissions.query(
                  { name: '$permName' })).state;
              } catch (e) {}
              try {
                var stream = await navigator.mediaDevices.getUserMedia($constraints);
                stream.getTracks().forEach(function (t) { t.stop(); });
                report('OK perm=' + perm + ' ' + rtc);
              } catch (e) {
                report('ERROR ' + e.name + ' perm=' + perm + ' ' + rtc);
              }
            }
            function report(msg) {
              document.getElementById('out').textContent = msg;
              console.log('MUSEDECK_TEST ' + msg);
            }
            window.__musedeckTest = run;
            run();
            </script></body></html>
        """.trimIndent()
    }

    private class PendingBlobDownload(
        val suggestedName: String?,
        val mime: String?,
        val tempFile: File,
        val share: Boolean = false
    ) {
        var nextSeq = 0
        var totalBytes = 0L
        val out: OutputStream = FileOutputStream(tempFile)
    }

    /**
     * Receives blob: download bytes streamed from the page. Only ids
     * created by [DeckDownloadListener] are accepted, in order, with
     * a size cap; the page cannot start a save on its own.
     */
    private inner class BlobDownloadBridge {
        @JavascriptInterface
        fun name(url: String, fileName: String) {
            // Halaman mana pun bisa memanggil bridge ini: batasi
            // ukuran dan skema, dan jangan hapus semua nama sah
            // hanya karena satu halaman membanjiri.
            if (url.length > 4096 || fileName.length > 255) return
            if (!url.startsWith("blob:") && !url.startsWith("data:") &&
                !url.startsWith("http://") && !url.startsWith("https://")
            ) {
                return
            }
            if (pendingDownloadNames.size > 64) {
                pendingDownloadNames.keys.firstOrNull()?.let {
                    pendingDownloadNames.remove(it)
                }
            }
            if (fileName.isNotBlank()) {
                pendingDownloadNames[url] = fileName
            }
        }

        @JavascriptInterface
        fun chunk(id: String, seq: Int, base64: String) {
            val pending = pendingBlobDownloads[id] ?: return
            synchronized(pending) {
                if (seq != pending.nextSeq) return
                val bytes = try {
                    Base64.decode(base64, Base64.DEFAULT)
                } catch (e: Exception) {
                    failBlobDownload(id, "base64")
                    return
                }
                pending.totalBytes += bytes.size
                if (pending.totalBytes > MAX_DOWNLOAD_BYTES) {
                    failBlobDownload(id, "too-large")
                    return
                }
                try {
                    pending.out.write(bytes)
                } catch (e: Exception) {
                    // Disk penuh dsb: jangan crash thread bridge JS.
                    failBlobDownload(id, "write-failed")
                    return
                }
                pending.nextSeq++
            }
        }

        @JavascriptInterface
        fun done(id: String, expectedBytes: Long, expectedChunks: Int) {
            val pending = pendingBlobDownloads[id] ?: return
            val complete = synchronized(pending) {
                blobDownloadComplete(
                    pending.totalBytes, expectedBytes,
                    pending.nextSeq, expectedChunks
                )
            }
            if (!complete) {
                failBlobDownload(id, "incomplete")
                return
            }
            pendingBlobDownloads.remove(id)
            io.execute {
                try {
                    synchronized(pending) { pending.out.close() }
                    val saved = saveDownloadStream(
                        pending.suggestedName, pending.mime
                    ) { pending.tempFile.inputStream() }
                    onDownloadSaved(saved, pending.share)
                } catch (e: Exception) {
                    onDownloadFailed(
                        e, pending.suggestedName, pending.mime
                    )
                } finally {
                    pending.tempFile.delete()
                }
            }
        }

        @JavascriptInterface
        fun fail(id: String, reason: String) {
            failBlobDownload(id, reason)
        }
    }

    private fun failBlobDownload(id: String, rawReason: String) {
        // Alasan datang dari halaman: batasi dan bersihkan sebelum
        // ditampilkan di dialog.
        val reason = rawReason.replace(Regex("[\\u0000-\\u001f\\u007f]"), " ")
            .take(160)
        val pending = pendingBlobDownloads.remove(id) ?: return
        try {
            synchronized(pending) { pending.out.close() }
        } catch (e: Exception) {
            // Already closed; the temp file is deleted below.
        }
        pending.tempFile.delete()
        AppLog.log("download_failed blob")
        val label = downloadDisplayLabel(
            pending.suggestedName, pending.mime
        )
        val location = intendedDownloadLocation(pending.mime)
        EventNotifications.notifyDownloadFailed(
            this, store, label, location, reason
        )
        runOnUiThread {
            errorDialog(
                s(
                    "Download gagal — $label",
                    "Download failed — $label"
                ),
                downloadOutcomeMessage(
                    false, label, location, reason,
                    uiLang == UiLanguage.INDONESIAN
                ) + s(
                    " File dari halaman tidak bisa diambil utuh; " +
                        "coba lagi, atau buka di desktop untuk file ini.",
                    " The file could not be read whole from the " +
                        "page; try again, or open it on desktop."
                )
            )
        }
    }

    private inner class DeckDownloadListener(
        private val accountId: String
    ) : DownloadListener {
        override fun onDownloadStart(
            url: String?,
            userAgent: String?,
            contentDisposition: String?,
            mimetype: String?,
            contentLength: Long
        ) {
            if (url.isNullOrEmpty()) {
                toast(s(
                    "✗ Download gagal: alamat file kosong, tidak ada yang tersimpan.",
                    "✗ Download failed: empty file address, nothing was saved."
                ))
                return
            }
            val suggested = pendingDownloadNames.remove(url)
                ?: contentDispositionFileName(contentDisposition)
                ?: URLUtil.guessFileName(url, contentDisposition, mimetype)
            when {
                url.startsWith("blob:") ->
                    startBlobDownload(accountId, url, suggested, mimetype)
                url.startsWith("data:") ->
                    startDataDownload(url, suggested, mimetype)
                url.startsWith("http://") || url.startsWith("https://") -> {
                    if (vpnState.blocked) {
                        // Fail-closed: no traffic while the route is
                        // unproven, downloads included.
                        val label = downloadDisplayLabel(
                            suggested, mimetype
                        )
                        toast(s(
                            "✗ $label ditahan dan belum tersimpan: " +
                                "VPN belum terbukti tersambung " +
                                "(fail-closed). Coba lagi sesudah VPN hijau.",
                            "✗ $label was held and not saved: the " +
                                "VPN is not proven connected yet " +
                                "(fail-closed). Try again once the VPN is green."
                        ))
                        return
                    }
                    startHttpDownload(
                        accountId, url, userAgent, suggested, mimetype
                    )
                }
                else -> {
                    val label = downloadDisplayLabel(
                        suggested, mimetype
                    )
                    toast(s(
                        "✗ $label belum bisa diunduh: jenis alamat " +
                            "ini belum didukung di Android, tidak " +
                            "ada yang tersimpan.",
                        "✗ $label could not be downloaded: this " +
                            "kind of address is not supported on " +
                            "Android yet, nothing was saved."
                    ))
                }
            }
        }
    }

    private fun downloadTimestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun toastDownloadStarted(suggested: String?, mime: String?) {
        val label = downloadDisplayLabel(suggested, mime)
        val location = intendedDownloadLocation(mime)
        toast(s(
            "Mengunduh $label ke $location…",
            "Downloading $label to $location…"
        ))
    }

    private fun startBlobDownload(
        accountId: String,
        blobUrl: String,
        suggested: String?,
        mime: String?,
        share: Boolean = false
    ) {
        // Blob URL terikat origin/profil akunnya: jangan fetch dari
        // popup akun lain.
        val web = webViews[accountId]
            ?: popupWebView?.takeIf { popupAccountId == accountId }
        if (web == null) {
            val label = downloadDisplayLabel(suggested, mime)
            toast(s(
                "✗ $label gagal diunduh: halaman akunnya sudah " +
                    "tertutup, tidak ada yang tersimpan.",
                "✗ $label failed to download: its account page " +
                    "is closed, nothing was saved."
            ))
            return
        }
        val id = UUID.randomUUID().toString()
        val temp = File(cacheDir, "blob-download-$id.part")
        pendingBlobDownloads[id] =
            PendingBlobDownload(suggested, mime, temp, share)
        toastDownloadStarted(suggested, mime)
        // Stream the blob out of the page in 256 KiB base64 chunks.
        val script = """
            (function() {
              var id = '$id';
              fetch(${org.json.JSONObject.quote(blobUrl)})
                .then(function(r) { return r.blob(); })
                .then(function(blob) {
                  var reader = blob.stream().getReader();
                  var seq = 0;
                  function pump() {
                    reader.read().then(function(res) {
                      if (res.done) {
                        MuseDeckDownload.done(id, blob.size, seq);
                        return;
                      }
                      var bytes = res.value;
                      var bin = '';
                      for (var i = 0; i < bytes.length; i += 8192) {
                        bin += String.fromCharCode.apply(null,
                          bytes.subarray(i, i + 8192));
                      }
                      MuseDeckDownload.chunk(id, seq++, btoa(bin));
                      pump();
                    }).catch(function(e) {
                      MuseDeckDownload.fail(id, String(e));
                    });
                  }
                  pump();
                })
                .catch(function(e) {
                  MuseDeckDownload.fail(id, String(e));
                });
            })();
        """.trimIndent()
        web.evaluateJavascript(script, null)
        // A page that never answers must not leak the pending entry.
        mainHandler.postDelayed({
            if (pendingBlobDownloads.containsKey(id)) {
                failBlobDownload(id, "timeout")
            }
        }, 10 * 60_000L)
    }

    private fun startDataDownload(
        dataUrl: String,
        suggested: String?,
        mime: String?,
        share: Boolean = false
    ) {
        toastDownloadStarted(suggested, mime)
        io.execute {
            try {
                val comma = dataUrl.indexOf(',')
                if (comma < 0) throw IllegalStateException("data URL")
                val header = dataUrl.substring(5, comma)
                val dataMime = header.substringBefore(';')
                    .ifEmpty { mime }
                val payload = dataUrl.substring(comma + 1)
                // Tolak sebelum decode: data URL raksasa tidak boleh
                // menghabiskan memori dulu baru kena cap ukuran.
                if (payload.length > MAX_DOWNLOAD_BYTES * 4 / 3 + 1024) {
                    throw IllegalStateException("too-large")
                }
                val bytes = if (header.lowercase().contains(";base64")) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    java.net.URLDecoder.decode(
                        payload.replace("+", "%2B"), "UTF-8"
                    ).toByteArray(Charsets.UTF_8)
                }
                if (bytes.size > MAX_DOWNLOAD_BYTES) {
                    throw IllegalStateException("too-large")
                }
                val saved = saveDownloadStream(suggested, dataMime) {
                    ByteArrayInputStream(bytes)
                }
                onDownloadSaved(saved, share)
            } catch (e: Exception) {
                onDownloadFailed(e, suggested, mime) {
                    startDataDownload(dataUrl, suggested, mime, share)
                }
            }
        }
    }

    private fun startHttpDownload(
        accountId: String,
        url: String,
        userAgent: String?,
        suggested: String?,
        mime: String?,
        share: Boolean = false
    ) {
        toastDownloadStarted(suggested, mime)
        if (testArtifact) {
            testResultText?.append(
                getString(
                    R.string.test_download_started,
                    meaningfulDownloadName(suggested) ?: suggested ?: ""
                )
            )
        }
        io.execute {
            try {
                val saved = if (testArtifact &&
                    url.endsWith("/artifact-download.txt")
                ) {
                    // Emulator only: the intercept-served test file
                    // has no real server behind it.
                    saveDownloadStream(suggested, mime) {
                        ByteArrayInputStream(
                            "artifact uji\n".toByteArray()
                        )
                    }
                } else {
                    downloadHttpToFolder(
                        accountId, url, userAgent, suggested, mime
                    )
                }
                onDownloadSaved(saved, share)
            } catch (e: Exception) {
                onDownloadFailed(e, suggested, mime) {
                    startHttpDownload(
                        accountId, url, userAgent, suggested, mime, share
                    )
                }
            }
        }
    }

    private data class SavedDownload(
        val fileName: String, val location: String,
        val uri: String? = null, val mime: String? = null
    )

    private fun onDownloadSaved(saved: SavedDownload, share: Boolean = false) {
        AppLog.log("download_done")
        // Progress ongoing dicabut dulu; notifikasi selesai (bila
        // nyala) menggantikannya dengan ID yang sama.
        EventNotifications.cancelDownloadProgress(this)
        store.recordRecentDownload(
            saved.fileName, saved.location, saved.uri, saved.mime
        )
        EventNotifications.notifyDownloadDone(
            this, store, saved.fileName, saved.location,
            saved.uri, saved.mime
        )
        runOnUiThread {
            refreshFiles()
            if (currentTab == DeckTab.PRIVACY) refreshPrivacy()
            toast(
                downloadOutcomeMessage(
                    true, saved.fileName, saved.location, null,
                    uiLang == UiLanguage.INDONESIAN
                )
            )
            if (share) {
                shareDownload(saved.uri, saved.mime, saved.fileName)
            }
        }
    }

    private fun onDownloadFailed(
        e: Exception,
        suggested: String? = null,
        mime: String? = null,
        retry: (() -> Unit)? = null
    ) {
        AppLog.log("download_failed")
        val label = downloadDisplayLabel(suggested, mime)
        val location = intendedDownloadLocation(mime)
        val reason = localizeErrorMessage(e.message, uiLang)
        // Replaces the progress notification (same id): a failed
        // download is announced with name + intended folder,
        // never silently cancelled.
        EventNotifications.notifyDownloadFailed(
            this, store, label, location, reason
        )
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val builder = AlertDialog.Builder(this)
                .setTitle(
                    s(
                        "Download gagal — $label",
                        "Download failed — $label"
                    )
                )
                .setMessage(
                    downloadOutcomeMessage(
                        false, label, location, reason,
                        uiLang == UiLanguage.INDONESIAN
                    ) + s(
                        " Kalau tetap gagal, minta Muse mengirim " +
                            "link download-nya, atau minta file " +
                            "dibagikan ke Google Drive.",
                        " If it keeps failing, ask Muse to send " +
                            "a download link, or to share the " +
                            "file to Google Drive."
                    )
                )
                .setNegativeButton(s("Tutup", "Close"), null)
            if (retry != null) {
                builder.setPositiveButton(
                    s("Coba lagi", "Try again")
                ) { _, _ -> retry() }
            }
            builder.show()
        }
    }

    private fun cookieHeader(accountId: String, url: String): String? = try {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance()
                .getOrCreateProfile(profileName(accountId))
                .cookieManager.getCookie(url)
        } else {
            CookieManager.getInstance().getCookie(url)
        }
    } catch (e: Exception) {
        null
    }

    private fun flushCookies() {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                for (account in accounts) {
                    ProfileStore.getInstance()
                        .getProfile(profileName(account.id))
                        ?.cookieManager?.flush()
                }
            } else {
                CookieManager.getInstance().flush()
            }
        } catch (e: Exception) {
            // Flush gagal bukan alasan crash; cookie tetap di memori profil.
        }
    }

    private fun closePopup() {
        cancelFileChooserFor(null, true)
        val queuedPopup = mediaQueue.filter { it.fromPopup }
        mediaQueue.removeAll(queuedPopup)
        for (item in queuedPopup) item.request.deny()
        val pendingPopup = pendingMedia
        if (pendingPopup != null && pendingPopup.fromPopup) {
            pendingPopup.cancelled = true
            if (mediaDialog != null) {
                pendingMedia = null
                mediaDialog?.dismiss()
                mediaDialog = null
                pendingPopup.request.deny()
                processNextMediaRequest()
            }
        }
        popupDialog?.setOnDismissListener(null)
        popupDialog?.dismiss()
        popupDialog = null
        popupWebView?.destroy()
        popupWebView = null
        popupAccountId = null
        popupLastHost = null
    }

    private fun isInAppHost(host: String?): Boolean {
        if (host == null) return false
        val h = host.lowercase().trimEnd('.')
        return IN_APP_HOST_SUFFIXES.any { h == it || h.endsWith(".$it") }
    }

    private fun openExternal(uri: Uri) {
        // http/https ke browser sistem; mailto/tel/sms ke aplikasi
        // bawaannya (tautan email/telepon di halaman Muse tidak
        // boleh mati diam-diam). Skema lain (file:, intent:,
        // handler sembarang) ditolak.
        if (uri.scheme !in setOf("http", "https", "mailto", "tel", "sms")) {
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            toast(s("Tidak ada aplikasi untuk membuka tautan ini.",
                "No app can open this link."))
        }
    }

    private fun stopAllLoading() {
        for (web in webViews.values) web.stopLoading()
        popupWebView?.stopLoading()
    }

    // ---------------- Dialog akun & profil ----------------

    private fun nameInputDialog(
        title: String,
        initial: String,
        positive: String,
        onOk: (String) -> Unit
    ) {
        if (isFinishing || isDestroyed) return
        val input = EditText(this).apply {
            setText(initial)
            setSelection(text.length)
            hint = s("Nama", "Name")
            isSingleLine = true
            minHeight = dp(52)
            textSize = 16f
            contentDescription = hint
        }
        val pad = dp(20)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(positive, null)
            .setNegativeButton(s("Batal", "Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    // Empty used to become a silent invented
                    // "Tanpa nama" account/profile.
                    input.error = s(
                        "Tulis namanya dulu.",
                        "Write a name first."
                    )
                    return@setOnClickListener
                }
                dialog.dismiss()
                onOk(sanitizeName(raw))
            }
    }

    private fun addAccountDialog() {
        if (!multiProfileSupported) {
            toast(
                s(
                    "HP ini tidak mendukung profil terpisah; akun tambahan " +
                        "tidak aman di sini.",
                    "This phone does not support separate profiles; extra " +
                        "accounts are not safe here."
                )
            )
            return
        }
        nameInputDialog(
            s("Tambah akun", "Add account"),
            s("Akun ${accounts.size + 1}", "Account ${accounts.size + 1}"),
            s("Tambah", "Add")
        ) { name ->
            val account = Account(UUID.randomUUID().toString(), name)
            accounts.add(account)
            saveAccounts()
            switchAccount(account.id)
            renderAccounts()
        }
    }

    // ---------------- Auto-approve ----------------
    // Mati secara bawaan, per akun, hanya yang dipercaya. Script
    // halaman mendeteksi + melaporkan; keputusan percaya/checkout
    // di sini (AutoApprove.kt). Kartu uang tidak pernah diklik.

    private fun installAutoApproveScript(web: WebView, accountId: String) {
        if (!WebViewFeature.isFeatureSupported(
                WebViewFeature.DOCUMENT_START_SCRIPT
            )
        ) {
            return
        }
        val account = accounts.firstOrNull { it.id == accountId }
        autoApproveHandlers.remove(web)?.remove()
        autoApproveHandlers[web] = WebViewCompat
            .addDocumentStartJavaScript(
                web,
                autoApproveInitScript(
                    account?.autoApprove?.enabled == true
                ),
                setOf("https://muse.ai", "https://*.muse.ai")
            )
    }

    /**
     * Bridge laporan kartu dari halaman akun ini. Halaman mana pun
     * di WebView ini bisa memanggilnya, jadi: ukuran dibatasi,
     * akun terikat konstruktor (bukan payload), dan handler di
     * thread utama memeriksa ulang host muse.ai, akun bangun,
     * route tidak terblokir, dan setelan tersimpan sebelum apa
     * pun terjadi. Bridge tidak memberi halaman kemampuan klik:
     * klik hanya dievaluasi Kotlin sesudah keputusan percaya.
     */
    private inner class AutoApproveBridge(
        private val accountId: String
    ) {
        @JavascriptInterface
        fun report(kind: String, json: String) {
            if (kind.length > 16 || json.length > 4096) return
            if (kind !in setOf("card", "clicked", "click-missed", "gone")) {
                return
            }
            mainHandler.post {
                handleAutoApproveReport(accountId, kind, json)
            }
        }
    }

    private fun isMuseHost(host: String?): Boolean {
        if (host == null) return false
        val h = host.lowercase().trimEnd('.')
        return h == "muse.ai" || h.endsWith(".muse.ai")
    }

    private fun forgetAutoApprove(accountId: String) {
        pendingAutoApprove.removeAll { it.accountId == accountId }
        approvedAutoApprove.keys.removeAll { it.first == accountId }
        updateBellBadge()
    }

    private fun pushAutoApproveConfig(account: Account) {
        webViews[account.id]?.evaluateJavascript(
            autoApproveUpdateScript(account.autoApprove.enabled), null
        )
    }

    private fun evalAutoApproveClick(card: PendingApprovalCard) {
        webViews[card.accountId]?.evaluateJavascript(
            autoApproveClickScript(card.fingerprint, card.summary),
            null
        )
    }

    /** Nilai ulang kartu pending sesudah perubahan kepercayaan. */
    private fun reevaluatePendingAutoApprove(account: Account) {
        if (account.sleeping || vpnState.blocked) return
        val toClick = mutableListOf<
            Pair<PendingApprovalCard, AutoApproveMatchedBy>>()
        val iterator = pendingAutoApprove.iterator()
        while (iterator.hasNext()) {
            val card = iterator.next()
            if (card.accountId != account.id) continue
            val report = ApprovalCard(
                card.fingerprint, card.site, card.summary
            )
            val decision = autoApproveDecide(
                account.autoApprove, gatesOpen = true, report, card.chat
            )
            if (decision is AutoApproveDecision.Click) {
                toClick.add(card to decision.matchedBy)
                iterator.remove()
            }
        }
        for ((card, matchedBy) in toClick) {
            val key = card.accountId to card.fingerprint
            if (key in clickedAutoApprove) continue
            approvedAutoApprove[key] = ApprovedAutoApproveClick(
                card, matchedBy,
                System.currentTimeMillis() + 30_000L
            )
            evalAutoApproveClick(card)
        }
        updateBellBadge()
        if (currentTab == DeckTab.ACCOUNTS) refreshHub()
    }

    private fun handleAutoApproveReport(
        accountId: String,
        kind: String,
        json: String
    ) {
        val account = accounts.firstOrNull { it.id == accountId } ?: return
        val payload = try {
            org.json.JSONObject(json)
        } catch (e: Exception) {
            return
        }
        when (kind) {
            "card" -> {
                // Gerbang: akun bangun, route tidak fail-closed,
                // fitur nyala di setelan tersimpan, halaman saat
                // ini benar muse.ai. Chat diambil dari URL
                // WebView sendiri, tidak pernah dari payload.
                if (account.sleeping || vpnState.blocked) return
                if (!account.autoApprove.enabled) return
                val web = webViews[accountId] ?: return
                val uri = web.url?.let { Uri.parse(it) } ?: return
                if (!isMuseHost(uri.host)) return
                val report = ApprovalCard(
                    fingerprint = payload.optString("fingerprint"),
                    site = payload.optString("site"),
                    summary = payload.optString("summary")
                ).sanitized() ?: return
                val key = accountId to report.fingerprint
                if (key in clickedAutoApprove ||
                    key in approvedAutoApprove
                ) {
                    return // sekali klik per kartu per sesi
                }
                val chat = sanitizeTrustChat(uri.path ?: "") ?: ""
                val card = PendingApprovalCard(
                    accountId = accountId,
                    fingerprint = report.fingerprint,
                    site = report.site,
                    category = report.category(),
                    chat = chat,
                    summary = report.summary,
                    checkout = report.isCheckout(),
                    firstSeenMs = System.currentTimeMillis()
                )
                when (val decision = autoApproveDecide(
                    account.autoApprove, gatesOpen = true, report, chat
                )) {
                    is AutoApproveDecision.Click -> {
                        approvedAutoApprove[key] =
                            ApprovedAutoApproveClick(
                                card, decision.matchedBy,
                                System.currentTimeMillis() + 30_000L
                            )
                        pendingAutoApprove.removeAll {
                            it.accountId == accountId &&
                                it.fingerprint == card.fingerprint
                        }
                        evalAutoApproveClick(card)
                    }
                    is AutoApproveDecision.Pending -> {
                        val cutoff = System.currentTimeMillis() -
                            30L * 60L * 1000L
                        pendingAutoApprove.removeAll {
                            it.firstSeenMs < cutoff
                        }
                        val existingIndex =
                            pendingAutoApprove.indexOfFirst {
                                it.accountId == accountId &&
                                    it.fingerprint == card.fingerprint
                            }
                        if (existingIndex >= 0) {
                            val firstSeen =
                                pendingAutoApprove[existingIndex]
                                    .firstSeenMs
                            pendingAutoApprove[existingIndex] =
                                card.copy(firstSeenMs = firstSeen)
                        } else if (pendingAutoApprove.count {
                                it.accountId == accountId
                            } < AUTO_APPROVE_PENDING_CAP
                        ) {
                            pendingAutoApprove.add(card)
                            val watching =
                                accountId == activeAccountId &&
                                    activityResumed &&
                                    currentTab == DeckTab.CHAT
                            if (!watching) {
                                EventNotifications
                                    .notifyAutoApprovePending(
                                        this, store, accountId,
                                        account.name, card.checkout
                                    )
                            }
                        }
                    }
                    AutoApproveDecision.Ignore -> return
                }
                updateBellBadge()
                if (currentTab == DeckTab.ACCOUNTS) refreshHub()
            }
            "clicked" -> {
                val fingerprint = payload.optString("fingerprint")
                val key = accountId to fingerprint
                val approved = approvedAutoApprove.remove(key)
                    ?.takeIf {
                        it.expiresMs > System.currentTimeMillis()
                    }
                    ?: return // konfirmasi palsu/basi: tidak dicatat
                clickedAutoApprove.add(key)
                pushAutoApproveLog(
                    autoApproveLog,
                    AutoApproveLogEntry(
                        tsMs = System.currentTimeMillis(),
                        accountId = accountId,
                        site = approved.card.site,
                        category = approved.card.category,
                        chat = approved.card.chat,
                        summary = approved.card.summary,
                        matchedBy = approved.matchedBy.wire
                    )
                )
                store.saveAutoApproveLog(autoApproveLog)
                AppLog.log("auto_approve_clicked")
            }
            "click-missed" -> {
                approvedAutoApprove.remove(
                    accountId to payload.optString("fingerprint")
                )
            }
            "gone" -> {
                val fingerprint = payload.optString("fingerprint")
                val before = pendingAutoApprove.size
                pendingAutoApprove.removeAll {
                    it.accountId == accountId &&
                        it.fingerprint == fingerprint
                }
                if (pendingAutoApprove.size != before) {
                    updateBellBadge()
                    if (currentTab == DeckTab.ACCOUNTS) refreshHub()
                }
            }
        }
    }

    private fun autoApproveCategoryLabel(category: String?): String =
        when (category) {
            "open-site" -> s("Buka situs", "Open a site")
            "send-email" -> s("Kirim email", "Send email")
            "send-message" -> s("Kirim pesan", "Send a message")
            "post" -> s("Posting / publikasikan", "Post / publish")
            "download" -> s("Unduh", "Download")
            "upload" -> s("Unggah", "Upload")
            "connector" -> s("Konektor", "Connector")
            "device" -> s("Perangkat", "Device")
            else -> category ?: ""
        }

    private fun trustAutoApprove(
        account: Account,
        kind: String,
        value: String,
        label: String
    ) {
        val cleaned = sanitizeTrustValue(kind, value) ?: return
        val list = account.autoApprove.trustList(kind)
        if (cleaned in list) return
        if (list.size >= AUTO_APPROVE_TRUST_CAP) {
            toast(
                s(
                    "Daftar percaya penuh. Cabut satu entri dulu.",
                    "That trust list is full. Remove an entry first."
                )
            )
            return
        }
        account.autoApprove = account.autoApprove
            .withTrustList(kind, list + cleaned)
        saveAccounts()
        pushAutoApproveConfig(account)
        toast(s("Dipercaya: $label", "Trusted: $label"))
        reevaluatePendingAutoApprove(account)
    }

    /** Panel kartu pending di layar Akun (kotak keputusan). */
    private fun refreshHubPending() {
        val container = hubPendingContainer ?: return
        val sig = pendingAutoApprove.joinToString("|") {
            "${it.accountId}:${it.fingerprint}:${it.checkout}"
        } + uiLang.name
        if (sig == lastHubPendingSig) return
        lastHubPendingSig = sig
        container.removeAllViews()
        hubPendingScroll?.visibility =
            if (pendingAutoApprove.isEmpty()) View.GONE else View.VISIBLE
        for (card in pendingAutoApprove) {
            val account = accounts.firstOrNull { it.id == card.accountId }
                ?: continue
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(cardColor(), 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            box.addView(
                label(
                    s(
                        "${account.name} — persetujuan tidak " +
                            "di-auto-klik",
                        "${account.name} — approval not auto-clicked"
                    ),
                    15f, bold = true
                )
            )
            val meta = listOf(
                card.site,
                card.category?.let { autoApproveCategoryLabel(it) }
                    ?: "",
                card.chat
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            if (meta.isNotEmpty()) {
                box.addView(label(meta, 13f, color = inkSecondary))
            }
            box.addView(label(card.summary, 14f).apply {
                setPadding(0, dp(4), 0, dp(4))
            })
            box.addView(
                label(
                    if (card.checkout) {
                        s(
                            "Kartu checkout/pembayaran: tidak " +
                                "pernah di-auto-klik. Buka akunnya " +
                                "dan putuskan di sana.",
                            "Checkout/payment card: never " +
                                "auto-clicked. Open the account " +
                                "and decide there."
                        )
                    } else {
                        s(
                            "Belum ada di daftar percaya akun ini.",
                            "Not on this account's trust list yet."
                        )
                    },
                    13f, color = inkSecondary
                )
            )
            // Vertical stack: up to 4 trust actions in one
            // horizontal row overflowed narrow screens and
            // pushed buttons off-screen (unreachable).
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            fun addAction(text: String, handler: () -> Unit) {
                val button = smallButton(text, handler).apply {
                    textSize = 14f
                    minHeight = dp(48)
                    maxLines = 6
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                actions.addView(button)
            }
            if (!card.checkout) {
                if (card.site.isNotEmpty()) {
                    addAction(s("Percaya situs ${card.site}", "Trust site ${card.site}")) {
                        trustAutoApprove(
                            account, "site", card.site, card.site
                        )
                    }
                }
                card.category?.let { category ->
                    addAction(s("Percaya aksi ${autoApproveCategoryLabel(category)}", "Trust action ${autoApproveCategoryLabel(category)}")) {
                        trustAutoApprove(
                            account, "category", category,
                            autoApproveCategoryLabel(category)
                        )
                    }
                }
                if (card.chat.isNotEmpty()) {
                    addAction(s("Percaya chat ${card.chat}", "Trust chat ${card.chat}")) {
                        trustAutoApprove(
                            account, "chat", card.chat, card.chat
                        )
                    }
                }
            }
            addAction(s("Buka akun ${account.name}", "Open account ${account.name}")) {
                switchAccount(account.id)
            }
            box.addView(actions)
            container.addView(box)
        }
        // Cap the panel at ~40% of the screen; the rest scrolls
        // inside it instead of evicting list + footer.
        hubPendingScroll?.post {
            val scroll = hubPendingScroll ?: return@post
            val cap = minOf(
                dp(380),
                (resources.displayMetrics.heightPixels * 0.4f).toInt()
            )
            val contentHeight = container.height
            val params = scroll.layoutParams
            val target = if (contentHeight > cap) {
                cap
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (params.height != target) {
                params.height = target
                scroll.layoutParams = params
            }
        }
    }

    private fun cardColor(): Int = card

    /**
     * Dialog auto-approve satu akun: saklar (peringatan jujur
     * sebelum nyala pertama), daftar percaya + cabut, log klik +
     * hapus. Dialog dibangun ulang sesudah tiap perubahan supaya
     * isinya selalu keadaan tersimpan.
     */
    private fun autoApproveDialog(account: Account) {
        val config = account.autoApprove
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(
            label(
                s(
                    "Saat nyala, Allow diklikkan untukmu di akun " +
                        "ini hanya untuk situs, jenis aksi, atau " +
                        "chat yang kamu percaya di bawah. Kartu " +
                        "tak dikenal menunggu di kotak keputusan. " +
                        "Kartu checkout, pembelian, pembayaran, " +
                        "order, dan harga tidak pernah " +
                        "di-auto-klik.",
                    "When on, Allow is clicked for you on this " +
                        "account only for sites, action types, or " +
                        "chats you trust below. Unknown cards wait " +
                        "in the decision inbox. Checkout, " +
                        "purchase, payment, order, and price " +
                        "cards are never auto-clicked."
                ),
                14f, color = inkSecondary
            )
        )
        lateinit var dialog: AlertDialog
        val switch = SwitchCompat(this).apply {
            setText(
                s(
                    "Auto-approve (hanya yang dipercaya)",
                    "Auto-approve (trusted only)"
                )
            )
            isChecked = config.enabled
            setPadding(0, dp(12), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (checked && !account.autoApprove.warned) {
                    // Nyala pertama: peringatan dulu, saklar
                    // kembali mati sampai diterima.
                    isChecked = false
                    autoApproveWarningDialog(account) {
                        dialog.dismiss()
                        autoApproveDialog(account)
                    }
                } else {
                    account.autoApprove = account.autoApprove
                        .copy(enabled = checked, smart = if (checked) account.autoApprove.smart else false)
                    saveAccounts()
                    if (!checked) forgetAutoApprove(account.id)
                    pushAutoApproveConfig(account)
                    toast(
                        if (checked) {
                            s(
                                "Auto-approve nyala untuk " +
                                    "${account.name} (hanya yang " +
                                    "dipercaya).",
                                "Auto-approve on for ${account.name} " +
                                    "(trusted only)."
                            )
                        } else {
                            s(
                                "Auto-approve mati untuk " +
                                    "${account.name}.",
                                "Auto-approve off for ${account.name}."
                            )
                        }
                    )
                    if (checked) {
                        reevaluatePendingAutoApprove(account)
                    }
                    updateBellBadge()
                }
            }
        }
        container.addView(switch)
        // Smart mode DWYOR: low-risk auto, destructive/money gate.
        container.addView(label(s(
            "Mode smart (DWYOR): kartu risiko rendah (buka " +
                "situs, unduh) auto-approve. Kartu destruktif " +
                "dan uang selalu menunggumu; kirim/posting/" +
                "unggah tetap butuh kepercayaan.",
            "Smart mode (DWYOR): low-risk cards (open site, " +
                "download) auto-approve. Destructive and money " +
                "cards always wait; send/post/upload need trust."
        ), 14f, color = inkSecondary))
        container.addView(SwitchCompat(this).apply {
            setText(s("Mode smart (DWYOR)", "Smart mode (DWYOR)"))
            isChecked = config.smart
            isEnabled = config.enabled
            setPadding(0, dp(8), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                account.autoApprove = account.autoApprove.copy(
                    smart = checked && account.autoApprove.enabled
                )
                saveAccounts()
                toast(if (checked) s(
                    "Mode smart nyala untuk ${account.name} (DWYOR).",
                    "Smart mode on for ${account.name} (DWYOR)."
                ) else s(
                    "Mode smart mati untuk ${account.name}.",
                    "Smart mode off for ${account.name}."
                ))
                if (checked) reevaluatePendingAutoApprove(account)
            }
        })
        fun trustSection(
            title: String,
            kind: String,
            values: List<String>
        ) {
            container.addView(
                label(title, 14f, bold = true).apply {
                    setPadding(0, dp(12), 0, dp(2))
                }
            )
            if (values.isEmpty()) {
                container.addView(
                    label(
                        s("Belum ada", "None yet"), 14f,
                        color = inkSecondary
                    )
                )
            }
            for (value in values) {
                val shown = if (kind == "category") {
                    autoApproveCategoryLabel(value)
                } else {
                    value
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(label(shown, 14f).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                row.addView(
                    smallButton(s("Cabut", "Remove")) {
                        account.autoApprove = account.autoApprove
                            .withTrustList(
                                kind,
                                account.autoApprove.trustList(kind)
                                    .filter { it != value }
                            )
                        saveAccounts()
                        pushAutoApproveConfig(account)
                        dialog.dismiss()
                        autoApproveDialog(account)
                    }.apply {
                        textSize = 13f
                        minHeight = dp(44)
                        contentDescription = s(
                            "Cabut kepercayaan: $shown",
                            "Remove trust: $shown"
                        )
                    }
                )
                container.addView(row)
            }
        }
        trustSection(
            s("Situs dipercaya", "Trusted sites"),
            "site", config.trustedSites
        )
        trustSection(
            s("Jenis aksi dipercaya", "Trusted action types"),
            "category", config.trustedCategories
        )
        trustSection(
            s("Chat dipercaya", "Trusted chats"),
            "chat", config.trustedChats
        )
        val entries = autoApproveLog.filter {
            it.accountId == account.id
        }
        container.addView(
            label(
                s(
                    "Log auto-approve (${entries.size})",
                    "Auto-approve log (${entries.size})"
                ),
                14f, bold = true
            ).apply { setPadding(0, dp(14), 0, dp(2)) }
        )
        if (entries.isEmpty()) {
            container.addView(
                label(
                    s(
                        "Belum ada auto-klik untuk akun ini.",
                        "No auto-clicks yet for this account."
                    ),
                    14f, color = inkSecondary
                )
            )
        } else {
            val format = java.text.SimpleDateFormat(
                "d MMM HH:mm", java.util.Locale.getDefault()
            )
            for (entry in entries.asReversed().take(20)) {
                val matched = when (entry.matchedBy) {
                    "site" -> s(
                        "situs dipercaya ${entry.site}",
                        "trusted site ${entry.site}"
                    )
                    "category" -> s(
                        "aksi dipercaya " +
                            autoApproveCategoryLabel(entry.category),
                        "trusted action " +
                            autoApproveCategoryLabel(entry.category)
                    )
                    else -> s("chat dipercaya", "trusted chat")
                }
                container.addView(
                    label(
                        "${format.format(java.util.Date(entry.tsMs))}" +
                            " · $matched · ${entry.summary}",
                        13f, color = inkSecondary
                    ).apply { setPadding(0, dp(3), 0, dp(3)) }
                )
            }
            container.addView(
                smallButton(s("Hapus log", "Clear log")) {
                    autoApproveLog.removeAll {
                        it.accountId == account.id
                    }
                    store.saveAutoApproveLog(autoApproveLog)
                    toast(
                        s(
                            "Log auto-approve dihapus.",
                            "Auto-approve log cleared."
                        )
                    )
                    dialog.dismiss()
                    autoApproveDialog(account)
                }.apply {
                    minHeight = dp(44)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
            )
        }
        val scroll = ScrollView(this).apply { addView(container) }
        dialog = AlertDialog.Builder(this)
            .setTitle(
                s(
                    "Auto-approve — ${account.name}",
                    "Auto-approve — ${account.name}"
                )
            )
            .setView(scroll)
            .setNegativeButton(s("Tutup", "Close"), null)
            .create()
        dialog.show()
    }

    /** Peringatan jujur sebelum auto-approve nyala pertama kali. */
    private fun autoApproveWarningDialog(
        account: Account,
        onAccepted: () -> Unit
    ) {
        AlertDialog.Builder(this)
            .setTitle(
                s(
                    "Nyalakan auto-approve untuk ${account.name}?",
                    "Turn on auto-approve for ${account.name}?"
                )
            )
            .setMessage(
                s(
                    "Muse Deck akan mengklik Allow pada kartu " +
                        "persetujuan muse.ai untuk akun ini — " +
                        "hanya bila situs, jenis aksi, atau " +
                        "chat-nya ada di daftar percaya akun ini. " +
                        "Kartu tak dikenal tidak pernah diklik; " +
                        "kartu itu menunggu di kotak keputusan " +
                        "untuk pilihan percaya sekali ketuk " +
                        "darimu. Kartu checkout, pembelian, " +
                        "pembayaran, order, dan harga tidak " +
                        "pernah di-auto-klik, walau dipercaya.\n\n" +
                        "Deteksi membaca kartu persetujuan di " +
                        "halaman dan bisa salah baca — kartu yang " +
                        "dipercaya bisa melakukan lebih dari yang " +
                        "teksnya tunjukkan. Setiap auto-klik " +
                        "tercatat di dialog auto-approve akun " +
                        "ini, tempat kamu bisa meninjaunya, " +
                        "mencabut kepercayaan, atau mematikan " +
                        "fitur ini kapan saja. Nyalakan hanya " +
                        "untuk akun yang risikonya kamu terima.",
                    "Muse Deck will click Allow on muse.ai " +
                        "approval cards for this account — only " +
                        "when the site, action type, or chat is " +
                        "on this account's trust list. Unknown " +
                        "cards are never clicked; they wait in " +
                        "the decision inbox for your one-tap " +
                        "trust choice. Checkout, purchase, " +
                        "payment, order, and price cards are " +
                        "never auto-clicked, even when " +
                        "trusted.\n\n" +
                        "Detection reads the approval card on " +
                        "the page and can misread it — a trusted " +
                        "card could do more than its text " +
                        "suggests. Every auto-click is logged in " +
                        "this account's auto-approve dialog, " +
                        "where you can review it, remove trust, " +
                        "or turn this off at any time. Only turn " +
                        "this on for an account where you accept " +
                        "that risk."
                )
            )
            .setPositiveButton(
                s(
                    "Saya paham — nyalakan",
                    "I understand — turn it on"
                )
            ) { _, _ ->
                account.autoApprove = account.autoApprove.copy(
                    enabled = true, warned = true
                )
                saveAccounts()
                pushAutoApproveConfig(account)
                toast(
                    s(
                        "Auto-approve nyala untuk ${account.name} " +
                            "(hanya yang dipercaya).",
                        "Auto-approve on for ${account.name} " +
                            "(trusted only)."
                    )
                )
                reevaluatePendingAutoApprove(account)
                onAccepted()
            }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }

    private fun accountMenuDialog(account: Account? = accounts.firstOrNull { it.id == activeAccountId }) {
        if (account == null) return
        val index = accounts.indexOfFirst { it.id == account.id }
        val items = mutableListOf(
            s("Info akun", "Account info"),
            if (account.pinned) {
                s("Lepas pin", "Unpin")
            } else {
                s("Pin di atas", "Pin on top")
            },
            s("Ganti nama akun", "Rename account"),
            s("Tambahkan ke layar utama", "Add to Home screen"),
            s("Email login", "Login email"),
            s("Cookie sesi", "Session cookies"),
            if (account.autoApprove.enabled) {
                s("Auto-approve: nyala", "Auto-approve: on")
            } else {
                s("Auto-approve: mati", "Auto-approve: off")
            },
            if (account.sleeping) {
                s("Bangunkan akun", "Wake account")
            } else {
                s("Tidurkan akun (hemat RAM)", "Sleep account (save RAM)")
            }
        )
        items.add(s("Pindah ke folder…", "Move to folder…"))
        if (index > 0) items.add(s("Pindah lebih awal", "Move earlier"))
        if (index in 0 until accounts.size - 1) {
            items.add(s("Pindah lebih akhir", "Move later"))
        }
        items.add(s("Hapus akun", "Delete account"))
        val title = if (account.email.isEmpty()) {
            account.name
        } else {
            "${account.name} — ${account.email}"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    s("Ganti nama akun", "Rename account") ->
                        nameInputDialog(
                            s("Ganti nama akun", "Rename account"),
                            account.name, s("Simpan", "Save")
                        ) { name ->
                            account.name = name
                            saveAccounts()
                            renderAccounts()
                            updateHomeShortcut(account)
                        }
                    s("Tambahkan ke layar utama", "Add to Home screen") ->
                        requestHomeShortcut(account)
                    s("Info akun", "Account info") -> accountInfoDialog(account)
                    s("Pin di atas", "Pin on top"),
                    s("Lepas pin", "Unpin") -> togglePin(account)
                    s("Email login", "Login email") -> emailDialog(account)
                    s("Cookie sesi", "Session cookies") -> cookieDialog(account)
                    s("Auto-approve: nyala", "Auto-approve: on"),
                    s("Auto-approve: mati", "Auto-approve: off") ->
                        autoApproveDialog(account)
                    s("Tidurkan akun (hemat RAM)", "Sleep account (save RAM)") ->
                        sleepAccount(account)
                    s("Bangunkan akun", "Wake account") -> wakeAccount(account)
                    s("Pindah ke folder…", "Move to folder…") ->
                        moveAccountToFolderDialog(account)
                    s("Pindah lebih awal", "Move earlier") ->
                        moveAccount(account, -1)
                    s("Pindah lebih akhir", "Move later") ->
                        moveAccount(account, +1)
                    else -> confirmDeleteAccount(account)
                }
            }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }

    // ---- Home-screen shortcut per account (muse-launcher) ----
    // One tap from the launcher straight into this account. The
    // shortcut only carries the account id; fail-closed route and
    // sleeping-account handling stay exactly as in switchAccount.
    private fun homeShortcutInfo(account: Account): ShortcutInfo {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_OPEN_ACCOUNT
            putExtra(EXTRA_SHORTCUT_ACCOUNT_ID, account.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val label = account.name.trim().ifEmpty { "Muse Deck" }
        return ShortcutInfo.Builder(this, "account-${account.id}")
            .setShortLabel(label.take(25))
            .setLongLabel(
                s("Buka akun $label", "Open account $label").take(50)
            )
            .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
    }

    private fun requestHomeShortcut(account: Account) {
        val manager = getSystemService(ShortcutManager::class.java)
        if (manager == null || !manager.isRequestPinShortcutSupported) {
            toast(
                s(
                    "Launcher HP ini tidak mendukung shortcut layar utama.",
                    "This phone's launcher does not support Home-screen shortcuts."
                )
            )
            return
        }
        val ok = try {
            manager.requestPinShortcut(homeShortcutInfo(account), null)
        } catch (_: Exception) {
            false
        }
        toast(
            if (ok) {
                s(
                    "Ikuti dialog launcher untuk menaruh shortcut ${account.name} di layar utama.",
                    "Follow the launcher dialog to place the ${account.name} shortcut on your Home screen."
                )
            } else {
                s(
                    "Launcher menolak shortcut. Coba lagi dari menu akun.",
                    "The launcher refused the shortcut. Try again from the account menu."
                )
            }
        )
    }

    private fun updateHomeShortcut(account: Account) {
        try {
            getSystemService(ShortcutManager::class.java)
                ?.updateShortcuts(listOf(homeShortcutInfo(account)))
        } catch (_: Exception) {
            // No shortcut pinned: nothing to update.
        }
    }

    private fun disableHomeShortcut(account: Account) {
        try {
            getSystemService(ShortcutManager::class.java)
                ?.disableShortcuts(
                    listOf("account-${account.id}"),
                    s(
                        "Akun ini sudah dihapus dari Muse Deck.",
                        "This account was deleted from Muse Deck."
                    )
                )
        } catch (_: Exception) {
            // Best-effort; the tap handler also checks existence.
        }
    }

    private fun openAccountFromShortcut(accountId: String) {
        if (accounts.none { it.id == accountId }) {
            toast(
                s(
                    "Akun shortcut ini sudah tidak ada. Hapus shortcut-nya dari layar utama.",
                    "This shortcut's account no longer exists. Remove the shortcut from your Home screen."
                )
            )
            return
        }
        showTab(DeckTab.CHAT)
        switchAccount(accountId)
    }

    /** Urutkan ulang akun (perapian daftar); urutan tersimpan. */
    private fun moveAccount(account: Account, delta: Int) {
        val from = accounts.indexOfFirst { it.id == account.id }
        val to = from + delta
        if (from < 0 || to !in accounts.indices) return
        accounts.removeAt(from)
        accounts.add(to, account)
        saveAccounts()
        renderAccounts()
    }

    /**
     * Email login per akun: hanya email, tidak pernah password.
     * Autofill mengisi field email kosong di muse.ai untuk akun ini;
     * bisa dimatikan atau emailnya dihapus kapan saja di sini.
     */
    private fun emailDialog(account: Account) {
        val input = EditText(this).apply {
            setText(account.email)
            setSelection(text.length)
            hint = s("email@contoh.com", "email@example.com")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            isSingleLine = true
        }
        val autofillSwitch = SwitchCompat(this).apply {
            setText(
                s(
                    "Isi otomatis field email di muse.ai",
                    "Auto-fill the email field on muse.ai"
                )
            )
            isChecked = account.emailAutofill
            setPadding(0, dp(12), 0, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(
                label(
                    s(
                        "Email ini hanya dipakai mengisi field email " +
                            "login muse.ai untuk akun ${account.name} " +
                            "bila field-nya kosong. Password tidak pernah " +
                            "disimpan atau diisi aplikasi.",
                        "This email is only used to fill the muse.ai " +
                            "login email field for account " +
                            "${account.name} when the field is empty. " +
                            "Passwords are never stored or filled by " +
                            "the app."
                    ),
                    14f, color = inkSecondary
                )
            )
            addView(input.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
            })
            addView(autofillSwitch)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(s("Email login", "Login email"))
            .setView(container)
            .setPositiveButton(s("Simpan", "Save"), null)
            .setNegativeButton(s("Batal", "Cancel"), null)
        if (account.email.isNotEmpty()) {
            builder.setNeutralButton(s("Hapus email", "Delete email")) { _, _ ->
                account.email = ""
                saveAccounts()
                renderAccounts()
                toast(
                    s(
                        "Email login dihapus untuk akun ini.",
                        "Login email removed for this account."
                    )
                )
            }
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    // Invalid: dialog tetap terbuka, ketikan tidak hilang.
                    if (saveEmail(account, input, autofillSwitch)) {
                        dialog.dismiss()
                    }
                }
        }
        dialog.show()
    }


    /** Simpan email akun; false bila invalid (dialog tetap terbuka). */
    private fun saveEmail(
        account: Account,
        input: EditText,
        autofillSwitch: SwitchCompat
    ): Boolean {
        val raw = input.text.toString().trim()
        val normalized = normalizeEmail(raw)
        when {
            raw.isEmpty() -> {
                account.email = ""
                account.emailAutofill = autofillSwitch.isChecked
                saveAccounts()
                renderAccounts()
                toast(
                    s(
                        "Email login dihapus untuk akun ini.",
                        "Login email removed for this account."
                    )
                )
            }
            normalized == null -> {
                toast(
                    s(
                        "Email tidak valid, tidak disimpan.",
                        "That email is not valid, so it was not saved."
                    )
                )
                return false
            }
            else -> {
                account.email = normalized
                account.emailAutofill = autofillSwitch.isChecked
                saveAccounts()
                renderAccounts()
                toast(
                    s(
                        "Email login tersimpan untuk akun ini.",
                        "Login email saved for this account."
                    )
                )
                if (account.id == activeAccountId) {
                    activeWebView()?.let { maybeAutofillEmail(it, account.id) }
                }
            }
        }
        return true
    }

    /**
     * Coba isi field email login akun ini. Form login SPA bisa muncul
     * sesudah onPageFinished, jadi dicoba beberapa kali dengan jeda;
     * berhenti begitu terisi/sudah ada isinya. Syarat ketat ada di
     * shouldAutofillEmail (host muse.ai, opt-in, tidak diblokir).
     */
    private fun maybeAutofillEmail(web: WebView, accountId: String) {
        val account = accounts.firstOrNull { it.id == accountId } ?: return
        val host = web.url?.let { Uri.parse(it).host }
        if (!shouldAutofillEmail(
                host, account.email, account.emailAutofill, vpnState.blocked
            )
        ) {
            return
        }
        for (delayMs in longArrayOf(400, 1_200, 2_500, 4_500)) {
            mainHandler.postDelayed({
                // WebView bisa sudah dimatikan (akun tidur/dihapus)
                // selagi jeda: evaluateJavascript di WebView mati
                // bisa crash.
                if (webViews[accountId] !== web &&
                    popupWebView !== web
                ) {
                    return@postDelayed
                }
                val current = accounts.firstOrNull { it.id == accountId }
                    ?: return@postDelayed
                val currentHost = web.url?.let { Uri.parse(it).host }
                if (!shouldAutofillEmail(
                        currentHost, current.email, current.emailAutofill,
                        vpnState.blocked
                    )
                ) {
                    return@postDelayed
                }
                web.evaluateJavascript(
                    emailAutofillScript(current.email)
                ) { result ->
                    if (result?.contains("filled") == true) {
                        AppLog.log("email_autofilled")
                    }
                }
            }, delayMs)
        }
    }

    /**
     * Halaman artifact-like emulator (debug saja, origin muse.ai):
     * render HTML/JS, tombol, storage per akun, link download +
     * link keluar, permission query, RTC/geolocation diblokir.
     * Hasil dilaporkan via console MUSEDECK_TEST.
     */
    private fun debugArtifactTestPage(): String = """
        <!doctype html><html><head><meta charset="utf-8">
        <style>body{font-family:sans-serif}.card{border:1px solid #888;
        border-radius:12px;padding:16px}</style></head><body>
        <div class="card">
          <h1 id="title">Artifact uji</h1>
          <p id="rendered">belum render</p>
          <button id="counterBtn" type="button">Hitung</button>
          <span id="count">0</span>
          <p><a id="downloadLink" href="/artifact-download.txt"
            download>Unduh file uji</a></p>
          <p><a id="externalLink" href="https://example.com/"
            target="_blank" rel="noopener">Link keluar</a></p>
          <p id="mediaLinks"></p>
        </div>
        <script>
          var results = [];
          document.getElementById('rendered').textContent = 'render-ok';
          results.push('artifact=' +
            (document.getElementById('rendered').textContent === 'render-ok'
              ? 'render-ok' : 'render-gagal'));
          var count = 0;
          document.getElementById('counterBtn')
            .addEventListener('click', function() {
              count++;
              document.getElementById('count').textContent = count;
            });
          document.getElementById('counterBtn').click();
          document.getElementById('counterBtn').click();
          results.push('button=' + (count === 2 ? 'clicked' : 'gagal'));
          try {
            var existing = localStorage.getItem('artifact_marker');
            if (existing) {
              results.push('storage=existing');
            } else {
              localStorage.setItem('artifact_marker', 'ada');
              results.push('storage=fresh');
            }
          } catch (e) {
            results.push('storage=error');
          }
          results.push('download-link=' +
            (document.getElementById('downloadLink') ? 'present' : 'missing'));
          results.push('external-link=' +
            (document.getElementById('externalLink') ? 'present' : 'missing'));
          var rtc = 'unknown';
          try {
            new RTCPeerConnection();
            rtc = 'allowed';
          } catch (e) {
            rtc = 'blocked';
          }
          results.push('rtc=' + rtc);
          function report(extra) {
            console.log('MUSEDECK_TEST ' + results.join(' ') + extra);
          }
          var reported = false;
          function reportOnce(extra) {
            if (reported) return;
            reported = true;
            report(extra);
            document.getElementById('downloadLink').click();
            // Media downloads: PNG blob (named + generic + duplicate),
            // JPG data URL, MP4 blob. The emulator test verifies the
            // saved files (name, size, magic bytes) in Downloads.
            var pngBytes = new Uint8Array([
              0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a,0,0,0,0x0d,
              0x49,0x48,0x44,0x52,0,0,0,1,0,0,0,1,8,6,0,0,0,0x1f,
              0x15,0xc4,0x89,0,0,0,0x0a,0x49,0x44,0x41,0x54,0x78,
              0x9c,0x63,0,1,0,0,0,5,0,1,0x0d,0x0a,0x2d,0xb4,0,0,
              0,0,0x49,0x45,0x4e,0x44,0xae,0x42,0x60,0x82]);
            var jpgB64 = '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////' +
              '////////////////////////////////////////////////////////////////////' +
              '////////////////2wBDAf//////////////////////////////////////////////////' +
              '////////////////////////////////////////////////////////////wAARCAABAAEDASIA' +
              'AhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/' +
              'xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMR' +
              'AD8AvwH/2Q==';
            var mp4Bytes = new Uint8Array([
              0,0,0,0x18,0x66,0x74,0x79,0x70,0x69,0x73,0x6f,0x6d,
              0,0,0,0,0x69,0x73,0x6f,0x6d,0x69,0x73,0x6f,0x32,
              0,0,0,0x08,0x66,0x72,0x65,0x65,0,0,0,0x08,0x6d,
              0x64,0x61,0x74]);
            function mediaLink(id, href, name) {
              var a = document.createElement('a');
              a.id = id; a.href = href; a.download = name;
              a.textContent = name;
              document.getElementById('mediaLinks').appendChild(a);
              return a;
            }
            var pngUrl = URL.createObjectURL(
              new Blob([pngBytes], {type: 'image/png'}));
            var mp4Url = URL.createObjectURL(
              new Blob([mp4Bytes], {type: 'video/mp4'}));
            var links = [
              mediaLink('dlPng', pngUrl, 'muse-test-photo.png'),
              mediaLink('dlPngDup', pngUrl, 'muse-test-photo.png'),
              mediaLink('dlGeneric', pngUrl, 'download'),
              mediaLink('dlJpg', 'data:image/jpeg;base64,' + jpgB64,
                'muse-test-photo.jpg'),
              mediaLink('dlMp4', mp4Url, 'muse-test-video.mp4'),
              mediaLink('dlPdf', URL.createObjectURL(new Blob(
                ['%PDF-1.4\n1 0 obj<</Type/Catalog>>endobj\n%%EOF'],
                {type: 'application/pdf'})), 'muse-test-doc.pdf'),
              mediaLink('dlZip', URL.createObjectURL(new Blob(
                [new Uint8Array([0x50,0x4b,0x03,0x04,20,0,0,0,0,0])],
                {type: 'application/zip'})), 'muse-test-archive.zip'),
              mediaLink('dlWav', URL.createObjectURL(new Blob(
                [new Uint8Array([0x52,0x49,0x46,0x46,36,0,0,0,0x57,
                  0x41,0x56,0x45,0x66,0x6d,0x74,0x20])],
                {type: 'audio/wav'})), 'muse-test-audio.wav'),
              mediaLink('dlTxt', URL.createObjectURL(new Blob(
                ['catatan uji muse deck\n'],
                {type: 'text/plain'})), 'muse-test-notes.txt'),
              mediaLink('dlJson', URL.createObjectURL(new Blob(
                ['{"muse":"deck","ok":true}'],
                {type: 'application/json'})), 'muse-test-data.json'),
              mediaLink('dlCsv', URL.createObjectURL(new Blob(
                ['nama,nilai\ndeck,100\n'],
                {type: 'text/csv'})), 'muse-test-table.csv'),
              mediaLink('dlHtml', URL.createObjectURL(new Blob(
                ['<!doctype html><html><body>artifact</body></html>'],
                {type: 'text/html'})), 'muse-test-artifact.html')
            ];
            links.forEach(function(a, i) {
              setTimeout(function() { a.click(); }, 700 * (i + 1));
            });
          }
          if (navigator.permissions && navigator.permissions.query) {
            navigator.permissions.query({name: 'microphone'})
              .then(function(status) {
                reportOnce(' perm=' + status.state);
              })
              .catch(function() { reportOnce(' perm=error'); });
          } else {
            reportOnce(' perm=unsupported');
          }
          setTimeout(function() { reportOnce(' perm=timeout'); }, 5000);
        </script>
        </body></html>
    """.trimIndent()

    /** Halaman uji autofill emulator (debug saja, origin muse.ai). */
    private fun debugAutofillTestPage(): String = """
        <!doctype html><html><body>
        <input type="email" name="email" autocomplete="email">
        <input type="password" name="password" autocomplete="current-password">
        <script>
          var tries = 0;
          var timer = setInterval(function() {
            tries++;
            var email = document.querySelector('input[type=email]').value;
            var pass = document.querySelector('input[type=password]').value;
            if (email || tries > 40) {
              clearInterval(timer);
              console.log('MUSEDECK_TEST autofill=' +
                (email ? 'email-filled' : 'email-empty') +
                ' password=' + (pass ? 'filled' : 'empty'));
            }
          }, 250);
        </script>
        </body></html>
    """.trimIndent()

    private fun confirmDeleteAccount(account: Account) {
        AlertDialog.Builder(this)
            .setTitle(s("Hapus akun \"${account.name}\"?", "Delete account \"${account.name}\"?"))
            .setMessage(
                s(
                    "Data login akun ini di Muse Deck ikut hilang. " +
                        "Akun Muse-nya sendiri tidak terhapus. " +
                        "Side chat tersimpan yang terhubung ke " +
                        "akun ini tetap ada, ditandai akun " +
                        "hilang, supaya bisa diperbaiki/dihapus.",
                    "This account's login data in Muse Deck " +
                        "will be removed. The Muse account " +
                        "itself is not deleted. Saved side " +
                        "chats linked to it stay, marked " +
                        "account-gone, so you can fix or " +
                        "delete them."
                )
            )
            .setPositiveButton(s("Hapus", "Delete")) { _, _ -> deleteAccount(account) }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }

    private fun deleteAccount(account: Account) {
        disableHomeShortcut(account)
        if (account.id == activeAccountId) hideSleepingPlaceholder()
        cancelMediaForAccount(account.id)
        if (popupAccountId == account.id) closePopup()
        webViews.remove(account.id)?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        isolationHandlers.keys.removeAll { it !in webViews.values }
        downloadNameHandlers.keys.removeAll { it !in webViews.values }
        autoApproveHandlers.keys.removeAll { it !in webViews.values }
        appliedIsolationScript.keys.removeAll {
            it !in webViews.values && it != popupWebView
        }
        forgetAutoApprove(account.id)
        // Log klik memuat ringkasan kartu: hapus akun = hapus
        // entri lognya juga.
        autoApproveLog.removeAll { it.accountId == account.id }
        store.saveAutoApproveLog(autoApproveLog)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                ProfileStore.getInstance().deleteProfile(profileName(account.id))
            } catch (e: Exception) {
                // Profil mungkin belum pernah dibuat; lanjut.
            }
        } else if (accounts.firstOrNull()?.id == account.id) {
            // Tanpa profil terpisah, sesi bersama milik akun
            // pertama. Menghapus akun lain tidak boleh me-logout
            // akun pertama; menghapus akun pertama wajib bersih
            // supaya akun berikutnya tidak mewarisi sesinya.
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        store.clearMediaDecisionsForAccount(account.id)
        store.deleteAccountCookies(account.id)
        agentTracker.forget(account.id)
        activityLog = activityLog.filter {
            it.accountId != account.id
        }
        store.saveActivityLog(activityLog)
        forcedSleepingOriginal.remove(account.id)
        // Referensi organize dibersihkan: chat tersimpan tetap
        // ada, ditandai akun hilang (perbaiki/hapus), tidak
        // menunjuk id mati.
        projects.forEach { project ->
            project.chats.forEach { chat ->
                if (chat.accountId == account.id) {
                    chat.accountId = ""
                }
            }
        }
        store.saveProjects(projects)
        accounts.removeAll { it.id == account.id }
        if (accounts.isEmpty()) {
            accounts.add(Account(UUID.randomUUID().toString(), s("Akun 1", "Account 1")))
        }
        saveAccounts()
        if (accounts.none { it.id == activeAccountId }) {
            // Yang dihapus akun aktif: pindah ke akun pertama.
            activeAccountId = accounts.first().id
            store.activeAccountId = activeAccountId
            renderAccounts()
            showAccount(activeAccountId!!, loadHome = !vpnState.blocked)
        } else {
            renderAccounts()
            // Akun aktif yang tidur harus tetap punya placeholder,
            // bukan area kosong sesudah akun lain dihapus.
            val active = accounts.firstOrNull { it.id == activeAccountId }
            if (active?.sleeping == true && sleepingPlaceholder == null) {
                showAccount(active.id, loadHome = false)
            }
        }
        toast(s("Akun dihapus.", "Account deleted."))
    }

    private fun manageProfilesDialog() {
        if (profiles.isEmpty()) {
            toast(s("Belum ada profil. Import file .conf dulu.",
                "No profile yet. Import a .conf file first."))
            return
        }
        // Profil terpilih di atas + bertanda ✓, sisanya urut nama:
        // daftar rapi dan pilihan aktif langsung kelihatan.
        val ordered = profiles.sortedWith(
            compareByDescending<VpnProfile> { it.id == store.selectedProfileId }
                .thenBy { it.name.lowercase() }
        )
        val selected = profiles.firstOrNull { it.id == store.selectedProfileId }
        choiceDialog(
            title = s("Profil VPN", "VPN profiles"),
            message = s(
                "Terpilih: ${selected?.name ?: "belum ada"}. " +
                    "Ketuk profil untuk memakai, mengganti nama, atau menghapus.",
                "Selected: ${selected?.name ?: "none yet"}. " +
                    "Tap a profile to use, rename, or delete it."
            ),
            choices = ordered.map { profile ->
                val mark = if (profile.id == store.selectedProfileId) "✓ " else ""
                "$mark${profile.name}  (${profile.endpoint})"
            },
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            val profile = ordered[which]
            choiceDialog(
                title = profile.name,
                message = profile.endpoint,
                choices = listOf(
                    s("Pakai profil ini", "Use this profile"),
                    s("Ganti nama", "Rename"),
                    s("Hapus profil", "Delete profile")
                ),
                negativeLabel = s("Batal", "Cancel")
            ) { action ->
                    when (action) {
                        0 -> {
                            store.selectedProfileId = profile.id
                            updateManageProfilesLabel()
                            if (vpnState.vpnDesired) requestConnect(profile)
                            else refreshIsolation(reload = true)
                        }
                        1 -> nameInputDialog(s("Ganti nama profil", "Rename profile"), profile.name, s("Simpan", "Save")) { name ->
                            store.renameProfile(profile.id, name)
                            profiles = store.loadProfiles()
                            updateManageProfilesLabel()
                            refreshIsolation(reload = true)
                                            }
                        2 -> confirmDeleteProfile(profile)
                    }
            }
        }
    }

    private fun confirmDeleteProfile(profile: VpnProfile) {
        if (vpnState.vpnDesired && vpnState.profileId == profile.id) {
            toast(
                s(
                    "Profil ini sedang dipakai. Matikan VPN dulu sebelum menghapus.",
                    "This profile is in use. Turn the VPN off before deleting it."
                )
            )
            return
        }
        AlertDialog.Builder(this)
            .setTitle(s("Hapus profil \"${profile.name}\"?", "Delete profile \"${profile.name}\"?"))
            .setMessage(
                s(
                    "Config terenkripsi profil ini dihapus dari HP. " +
                        "File .conf aslinya tidak berubah.",
                    "This profile's encrypted config will be removed from the " +
                        "phone. The original .conf file is unchanged."
                )
            )
            .setPositiveButton(s("Hapus", "Delete")) { _, _ ->
                store.deleteProfile(profile.id)
                profiles = store.loadProfiles()
                updateManageProfilesLabel()
                refreshIsolation(reload = true)
                        toast(s("Profil dihapus.", "Profile deleted."))
            }
            .setNegativeButton(s("Batal", "Cancel"), null)
            .show()
    }


    private fun createWarpProfile() {
        toast(s("Membuat config WARP gratis…", "Creating free WARP config…"))
        io.execute {
            try {
                val text = WarpFree.createConfText()
                val parsed = WgConfParser.parse(text)
                val profile = store.addProfile(
                    "WARP gratis", text, parsed.summary()
                )
                runOnUiThread {
                    profiles = store.loadProfiles()
                    store.selectedProfileId = profile.id
                    updateManageProfilesLabel()
                    refreshIsolation(reload = true)
                    if (vpnState.vpnDesired) {
                        toast(s(
                            "Profil WARP gratis tersimpan. Menyambungkan VPN…",
                            "Free WARP profile saved. Connecting the VPN…"
                        ))
                        requestConnect(profile)
                    } else {
                        toast(s(
                            "Profil WARP gratis tersimpan terenkripsi. " +
                                "Nyalakan tombol VPN untuk memakai. " +
                                "Server terdekat, negara tidak bisa dipilih.",
                            "Free WARP profile saved encrypted. " +
                                "Turn on the VPN switch to use it. " +
                                "Nearest server, country cannot be chosen."
                        ))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    errorDialog(
                        s("Gagal membuat WARP gratis", "Failed to create free WARP"),
                        localizeErrorMessage(e.message, uiLang)
                    )
                }
            }
        }
    }

    private fun importConf(uri: Uri) {
        io.execute {
            try {
                val text = contentResolver.openInputStream(uri)?.use { input ->
                    // Baca terbatas: file raksasa ditolak tanpa
                    // dimuat seluruhnya ke memori dulu.
                    val buffer = ByteArray(64 * 1024 + 1)
                    var count = 0
                    while (count < buffer.size) {
                        val read = input.read(
                            buffer, count, buffer.size - count
                        )
                        if (read < 0) break
                        count += read
                    }
                    val bytes = buffer.copyOf(count)
                    if (bytes.size > 64 * 1024) {
                        throw WgConfException("File config terlalu besar (maks 64 KB).")
                    }
                    String(bytes, Charsets.UTF_8)
                } ?: throw WgConfException("File tidak bisa dibuka.")
                val parsed = WgConfParser.parse(text)
                val suggested = sanitizeName(
                    queryDisplayName(uri)?.let {
                        if (it.lowercase().endsWith(".conf")) {
                            it.dropLast(5)
                        } else {
                            it
                        }
                    },
                    "Windscribe ${parsed.peer.endpoint.host}"
                )
                runOnUiThread {
                    nameInputDialog(s("Nama profil VPN", "VPN profile name"), suggested, s("Simpan", "Save")) { name ->
                        io.execute {
                            try {
                                val profile = store.addProfile(name, text, parsed.summary())
                                runOnUiThread {
                                    profiles = store.loadProfiles()
                                    val wasBlockedNoProfile =
                                        vpnState.vpnDesired &&
                                            vpnState.status ==
                                            VpnStatus.FAILED &&
                                            profiles.none {
                                                it.id ==
                                                    store.selectedProfileId
                                            }
                                    if (!vpnState.vpnDesired ||
                                        wasBlockedNoProfile
                                    ) {
                                        store.selectedProfileId = profile.id
                                    }
                                    updateManageProfilesLabel()
                                    refreshIsolation(reload = true)
                                    if (wasBlockedNoProfile) {
                                        // Startup fail-closed tanpa
                                        // profil: impor adalah jalan
                                        // keluarnya, langsung sambung
                                        // — jangan suruh menyalakan
                                        // switch yang sudah nyala.
                                        toast(
                                            s(
                                                "Profil \"${profile.name}\" " +
                                                    "tersimpan terenkripsi. " +
                                                    "Menyambungkan VPN…",
                                                "Profile \"${profile.name}\" " +
                                                    "saved encrypted. " +
                                                    "Connecting the VPN…"
                                            )
                                        )
                                        requestConnect(profile)
                                    } else {
                                        toast(
                                            s(
                                                "Profil \"${profile.name}\" tersimpan " +
                                                    "terenkripsi. Nyalakan tombol VPN " +
                                                    "untuk memakai.",
                                                "Profile \"${profile.name}\" saved " +
                                                    "encrypted. Turn on the VPN switch " +
                                                    "to use it."
                                            )
                                        )
                                    }
                                }
                            } catch (e: Exception) {
                                runOnUiThread {
                                    errorDialog(
                                        s("Gagal menyimpan profil", "Failed to save profile"),
                                        localizeErrorMessage(e.message, uiLang)
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: WgConfException) {
                runOnUiThread {
                    toast(
                        if (e.message != null) {
                            localizeErrorMessage(e.message, uiLang)
                        } else {
                            s("File config tidak valid.", "The config file is not valid.")
                        }
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast(
                        s(
                            "Import gagal: ${e.message ?: "alasan tidak dikenal"}",
                            "Import failed: " + localizeErrorMessage(e.message, uiLang)
                        )
                    )
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    } catch (e: Exception) {
        null
    }

    // ---------------- Alur VPN (fail-closed) ----------------

    private fun dispatch(event: VpnEvent) {
        vpnState = transition(vpnState, event)
    }

    private fun onToggleOn() {
        val selected = profiles.firstOrNull { it.id == store.selectedProfileId }
            ?: profiles.firstOrNull()
        if (selected == null) {
            vpnSwitch.isChecked = false
            toast(
                s(
                    "Import file .conf Windscribe dulu, baru nyalakan VPN.",
                    "Import a Windscribe .conf file first, then turn on the VPN."
                )
            )
            importLauncher.launch(arrayOf("*/*"))
            return
        }
        store.selectedProfileId = selected.id
        requestConnect(selected)
    }

    private fun onToggleOff() {
        vpnWasFailed = false
        store.vpnDesiredOn = false
        val generation = vpnState.generation + 1
        dispatch(VpnEvent.GoDirect(lastDirectIp))
        stopMonitor()
        renderState()
        vpnIo.execute {
            intentionalStopAtMs = System.currentTimeMillis()
            tunnelManager.stop()
            val ip = IpProbe.fetchPublicIp(
                shouldContinue = { isCurrent(vpnState, generation) }
            )
            // Probe ini bisa antre di belakang pekerjaan lain dan
            // baru jalan sesudah VPN dinyalakan lagi: IP tunnel
            // tidak boleh tercatat sebagai IP asli.
            if (ip != null && isCurrent(vpnState, generation) &&
                vpnState.status == VpnStatus.DIRECT
            ) {
                lastDirectIp = ip
            }
            runOnUiThread {
                if (!isCurrent(vpnState, generation)) return@runOnUiThread
                dispatch(VpnEvent.IpRefresh(ip))
                renderState()
                for (w in webViews.values) if (w.url != null) w.reload()
                // Akun aktif yang belum pernah dimuat (startup
                // fail-closed lalu VPN dimatikan) tidak boleh
                // tertinggal halaman kosong.
                val active = activeWebView()
                if (active != null && active.url == null &&
                    !testNoHome
                ) {
                    active.loadUrl(HOME_URL)
                }
            }
        }
    }

    private fun requestConnect(profile: VpnProfile) {
        val consent = tunnelManager.prepareIntent()
        if (consent != null) {
            // Keinginan VPN dicatat sebelum dialog izin: aplikasi
            // yang mati di tengah dialog tetap fail-closed saat
            // dibuka lagi, bukan direct.
            store.vpnDesiredOn = true
            // Blokir dulu selama menunggu izin: jangan muat Muse direct.
            dispatch(VpnEvent.ConnectStart(profile.id, profile.name, lastDirectIp))
            stopAllLoading()
            renderState()
            pendingConnectProfile = profile
            vpnConsentLauncher.launch(consent)
            return
        }
        connectVpn(profile)
    }

    private fun connectVpn(profile: VpnProfile) {
        store.vpnDesiredOn = true
        dispatch(VpnEvent.ConnectStart(profile.id, profile.name, lastDirectIp))
        val generation = vpnState.generation
        stopAllLoading()
        renderState()

        vpnIo.execute {
            try {
                val confText = store.readConfText(profile.id)
                val parsed = WgConfParser.parse(confText)
                val runtimeConf = WgConfParser.buildRuntimeConf(parsed, packageName)

                // Baseline IP asli wajib ada untuk bukti berganti.
                // Tunnel lama dimatikan dulu (keadaan CONNECTING
                // tetap memblokir muatan), lalu IP asli di-probe.
                // Tanpa baseline, "Terhubung" tidak pernah diklaim:
                // IP yang terlihat bisa saja IP asli yang bocor.
                intentionalStopAtMs = System.currentTimeMillis()
                tunnelManager.stop()
                if (!isCurrent(vpnState, generation)) return@execute
                val baseline = IpProbe.fetchPublicIp(
                    shouldContinue = { isCurrent(vpnState, generation) }
                )
                if (!isCurrent(vpnState, generation)) return@execute
                if (baseline == null) {
                    throw IllegalStateException(
                        s(
                            "IP asli tidak terdeteksi sebelum tunnel " +
                                "naik, jadi perubahan IP tidak bisa " +
                                "dibuktikan",
                            "the real IP could not be detected before " +
                                "the tunnel came up, so an IP change " +
                                "cannot be proven"
                        )
                    )
                }
                lastDirectIp = baseline
                tunnelManager.start(runtimeConf)

                // Probe IP lewat tunnel sampai terbukti berganti.
                val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
                var verifiedIp: String? = null
                var lastSeenIp: String? = null
                while (System.currentTimeMillis() < deadline) {
                    if (!isCurrent(vpnState, generation)) return@execute
                    val ip = IpProbe.fetchPublicIp(
                        timeoutMs = 5_000,
                        shouldContinue = {
                            isCurrent(vpnState, generation)
                        }
                    )
                    if (ip != null) {
                        lastSeenIp = ip
                        if (ipChangeProven(lastDirectIp, ip)) {
                            verifiedIp = ip
                            break
                        }
                    }
                    Thread.sleep(1_500)
                }
                runOnUiThread {
                    if (!isCurrent(vpnState, generation)) return@runOnUiThread
                    if (verifiedIp != null) {
                        if (vpnWasFailed) {
                            vpnWasFailed = false
                            EventNotifications.notifyVpnReconnected(
                                this@MainActivity, store
                            )
                        }
                        dispatch(VpnEvent.ConnectOk(verifiedIp))
                        renderState()
                        startMonitor(generation)
                        val web = activeWebView()
                        if (web?.url == null) web?.loadUrl(HOME_URL)
                        // Semua akun On reload dengan isolation profil
                        // baru, bukan cuma akun aktif.
                        for (w in webViews.values) if (w.url != null) w.reload()
                    } else {
                        val reason = when {
                            lastSeenIp != null && lastSeenIp == lastDirectIp -> s(
                                "IP tidak berubah setelah tunnel naik ($lastSeenIp). " +
                                    "Trafik tetap diblokir. Periksa lokasi/port .conf, " +
                                    "lalu Coba lagi atau matikan VPN.",
                                "The IP did not change after the tunnel came up " +
                                    "($lastSeenIp). Traffic stays blocked. Check the " +
                                    ".conf location/port, then Try again or turn the VPN off."
                            )
                            else -> s(
                                "Tunnel naik tapi IP publik tidak terverifikasi " +
                                    "(jaringan mungkin memblokir UDP). Trafik tetap " +
                                    "diblokir. Coba jaringan lain, Coba lagi, " +
                                    "atau matikan VPN.",
                                "The tunnel came up but the public IP could not be " +
                                    "verified (the network may block UDP). Traffic " +
                                    "stays blocked. Try another network, Try again, " +
                                    "or turn the VPN off."
                            )
                        }
                        AppLog.log("vpn_failed ip_not_verified")
                        vpnWasFailed = true
                        EventNotifications.notifyVpnDropped(
                            this@MainActivity, store
                        )
                        dispatch(VpnEvent.ConnectFail(reason))
                        renderState()
                    }
                }
            } catch (e: WgConfException) {
                AppLog.log("vpn_failed config: ${e.message}")
                runOnUiThread {
                    if (!isCurrent(vpnState, generation)) return@runOnUiThread
                    dispatch(VpnEvent.ConnectFail(localizeErrorMessage(e.message, uiLang)))
                    renderState()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isCurrent(vpnState, generation)) return@runOnUiThread
                    dispatch(
                        VpnEvent.ConnectFail(
                            s(
                                "Gagal menyambung: ${e.message ?: "alasan tidak dikenal"}. " +
                                    "Trafik tetap diblokir.",
                                "Failed to connect: " +
                                    localizeErrorMessage(e.message, uiLang) +
                                    " Traffic stays blocked."
                            )
                        )
                    )
                    renderState()
                }
            }
        }
    }

    private var monitorGeneration: Long = -1
    @Volatile private var monitorProbeInFlight = false

    private fun startMonitor(generation: Long) {
        monitorGeneration = generation
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (monitorGeneration != generation ||
                    vpnState.status != VpnStatus.CONNECTED ||
                    !isCurrent(vpnState, generation)
                ) {
                    return
                }
                // Probe sebelumnya belum selesai (jaringan lambat):
                // jangan tumpuk probe baru di antrean tiap interval.
                if (monitorProbeInFlight) {
                    mainHandler.postDelayed(this, MONITOR_INTERVAL_MS)
                    return
                }
                monitorProbeInFlight = true
                vpnIo.execute {
                    try {
                        val up = tunnelManager.isUp()
                        val ip = if (up) {
                            IpProbe.fetchPublicIp(
                                timeoutMs = 5_000,
                                shouldContinue = {
                                    monitorGeneration == generation &&
                                        vpnState.status == VpnStatus.CONNECTED
                                }
                            )
                        } else {
                            null
                        }
                        runOnUiThread {
                            if (monitorGeneration != generation ||
                                vpnState.status != VpnStatus.CONNECTED
                            ) {
                                return@runOnUiThread
                            }
                            when {
                                !up -> {
                                    vpnWasFailed = true
                                    EventNotifications.notifyVpnDropped(
                                        this@MainActivity, store
                                    )
                                    dispatch(
                                        VpnEvent.ConnectFail(
                                            s(
                                                "Tunnel VPN putus. Trafik diblokir supaya IP " +
                                                    "asli tidak bocor. Klik Coba lagi, atau matikan VPN.",
                                                "The VPN tunnel dropped. Traffic is blocked so " +
                                                    "your real IP does not leak. Tap Try again, " +
                                                    "or turn the VPN off."
                                            )
                                        )
                                    )
                                    stopAllLoading()
                                    renderState()
                                }
                                ip != null && lastDirectIp != null && ip == lastDirectIp -> {
                                    vpnWasFailed = true
                                    EventNotifications.notifyVpnDropped(
                                        this@MainActivity, store
                                    )
                                    dispatch(
                                        VpnEvent.ConnectFail(
                                            s(
                                                "IP kembali ke IP asli ($ip) padahal VPN " +
                                                    "seharusnya nyala. Trafik diblokir. " +
                                                    "Klik Coba lagi, atau matikan VPN.",
                                                "The IP returned to your real IP ($ip) even " +
                                                    "though the VPN should be on. Traffic is " +
                                                    "blocked. Tap Try again, or turn the VPN off."
                                            )
                                        )
                                    )
                                    stopAllLoading()
                                    renderState()
                                }
                                ip != null -> {
                                    dispatch(VpnEvent.IpRefresh(ip))
                                    renderState()
                                }
                            }
                        }
                    } finally {
                        monitorProbeInFlight = false
                    }
                }
                mainHandler.postDelayed(this, MONITOR_INTERVAL_MS)
            }
        }, MONITOR_INTERVAL_MS)
    }

    private fun stopMonitor() {
        monitorGeneration = -1
    }

    private fun refreshDirectIp() {
        vpnIo.execute {
            val ip = IpProbe.fetchPublicIp()
            // Antrean io bisa membuat probe ini jalan sesudah VPN
            // nyala: IP tunnel bukan IP asli.
            if (ip != null && vpnState.status == VpnStatus.DIRECT &&
                !tunnelManager.isUp()
            ) {
                lastDirectIp = ip
            }
            runOnUiThread {
                if (vpnState.status == VpnStatus.DIRECT) {
                    dispatch(VpnEvent.IpRefresh(ip))
                    renderState()
                }
            }
        }
    }

    // ---------------- Info akun, cookie, unduhan, notifikasi ----------------

    private fun accountInfoDialog(account: Account) {
        val cookieCount = store.loadAccountCookies(account.id).size
        val message = buildString {
            appendLine(
                s("Email login: ", "Login email: ") +
                    account.email.ifEmpty {
                        s("belum diatur", "not set")
                    }
            )
            appendLine(
                s("Status login: ", "Sign-in status: ") +
                    sessionStatusLabel(account.sessionStatus, uiLang) +
                    when (account.sessionStatus) {
                        SessionStatus.MUSE_LOADED -> s(
                            " (halaman chat termuat)",
                            " (chat page loaded)"
                        )
                        SessionStatus.LOGIN_PAGE -> s(
                            " (halaman login tampil)",
                            " (login page is showing)"
                        )
                        else -> s(
                            " (belum ada bukti halaman chat/login)",
                            " (no chat/login page proof yet)"
                        )
                    }
            )
            appendLine(
                s("Keadaan: ", "State: ") + if (account.sleeping) {
                    s("tidur (WebView mati, hemat RAM)",
                        "sleeping (WebView off, saving RAM)")
                } else {
                    s("bangun", "awake")
                }
            )
            appendLine(
                s("Status agent: ", "Agent status: ") +
                    (agentStatusLabel(
                        agentTracker.statusFor(
                            account.id, account.sleeping
                        )
                    ) ?: if (account.sleeping) {
                        s("tidur", "sleeping")
                    } else {
                        s(
                            "tidak sedang bekerja / belum diketahui",
                            "not working / not known yet"
                        )
                    })
            )
            if (account.pinned) {
                appendLine(s("Pin: di atas daftar", "Pinned on top"))
            }
            appendLine(
                relativeTimeLabel(
                    account.lastActiveMs, System.currentTimeMillis(), uiLang
                )
            )
            appendLine(
                s(
                    "Cookie sesi impor: $cookieCount tersimpan terenkripsi",
                    "Imported session cookies: $cookieCount stored encrypted"
                )
            )
            appendLine()
            append(
                s(
                    "Kuota/kredit: tidak ditampilkan. Tidak ada jalur " +
                        "resmi/stabil untuk membacanya dari aplikasi " +
                        "pihak ketiga, dan Muse Deck tidak mengarang " +
                        "angka. Cek kuota di halaman akun Muse itu " +
                        "sendiri.",
                    "Quota/credits: not shown. There is no official, " +
                        "stable way for a third-party app to read them, " +
                        "and Muse Deck does not invent numbers. Check " +
                        "quota on the Muse account page itself."
                )
            )
        }
        AlertDialog.Builder(this)
            .setTitle(account.name)
            .setMessage(message)
            .setPositiveButton(s("Tutup", "Close"), null)
            .show()
    }

    private fun cookieDialog(account: Account) {
        val count = store.loadAccountCookies(account.id).size
        val choices = mutableListOf(
            s("Impor / perbarui cookie", "Import / replace cookies")
        )
        if (count > 0) {
            choices.add(s("Hapus cookie tersimpan", "Delete stored cookies"))
        }
        choiceDialog(
            title = s("Cookie sesi", "Session cookies"),
            message = s(
                "Cookie sesi setara kunci masuk akun ${account.name}. " +
                    "Hanya impor cookie akunmu sendiri. Siapa pun yang " +
                    "memegangnya bisa masuk sebagai kamu, jadi jangan " +
                    "bagikan ke siapa pun. Di HP ini cookie disimpan " +
                    "terenkripsi (Android Keystore), hanya disuntikkan " +
                    "ke WebView akun ini untuk muse.ai, tidak pernah " +
                    "ditampilkan/dilog, dan bisa dihapus kapan saja. " +
                    "Saat ini: $count cookie tersimpan.",
                "Session cookies are equivalent to a sign-in key for " +
                    "account ${account.name}. Only import your own " +
                    "account's cookies. Anyone holding them can sign " +
                    "in as you, so never share them. On this phone " +
                    "they are stored encrypted (Android Keystore), " +
                    "injected only into this account's WebView for " +
                    "muse.ai, never displayed or logged, and can be " +
                    "deleted anytime. Currently: $count cookies stored."
            ),
            choices = choices,
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            when (which) {
                0 -> cookieImportDialog(account)
                else -> {
                    store.deleteAccountCookies(account.id)
                    AppLog.log("cookies_deleted")
                    toast(
                        s(
                            "Cookie tersimpan dihapus. Sesi yang sudah " +
                                "terlanjur masuk di WebView tidak otomatis " +
                                "keluar; hapus akun bila ingin bersih total.",
                            "Stored cookies deleted. A session already " +
                                "signed in inside the WebView is not " +
                                "automatically signed out; delete the " +
                                "account for a full clean."
                        )
                    )
                }
            }
        }
    }

    private fun cookieImportDialog(account: Account) {
        val input = EditText(this).apply {
            hint = s(
                "nama=nilai; nama2=nilai2  — atau JSON cookie",
                "name=value; name2=value2  — or cookie JSON"
            )
            // Termasking seperti password: cookie setara kunci masuk.
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            minLines = 3
            maxLines = 6
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(
                label(
                    s(
                        "Tempel cookie sesi muse.ai akunmu sendiri " +
                            "(format header nama=nilai; … atau JSON). " +
                            "Domain selain muse.ai ditolak. Mengimpor " +
                            "menggantikan cookie tersimpan sebelumnya " +
                            "untuk akun ini.",
                        "Paste your own muse.ai session cookies " +
                            "(name=value; … header format or JSON). " +
                            "Domains other than muse.ai are rejected. " +
                            "Importing replaces this account's " +
                            "previously stored cookies."
                    ),
                    14f, color = inkSecondary
                )
            )
            addView(input)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(s("Impor cookie sesi", "Import session cookies"))
            .setView(container)
            .setPositiveButton(s("Simpan terenkripsi", "Save encrypted"), null)
            .setNegativeButton(s("Batal", "Cancel"), null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    // Parse gagal: dialog tetap terbuka, tempelan
                    // cookie tidak hilang.
                    if (importCookies(account, input.text.toString())) {
                        input.text.clear()
                        dialog.dismiss()
                    }
                }
        }
        dialog.show()
    }


    /** Impor cookie; false bila ditolak parser (dialog tetap terbuka). */
    private fun importCookies(account: Account, rawText: String): Boolean {
        val cookies = try {
            parseCookieImport(rawText)
        } catch (e: CookieImportException) {
            errorDialog(
                s("Cookie ditolak", "Cookies rejected"),
                localizeErrorMessage(e.message, uiLang)
            )
            return false
        }
        io.execute {
            try {
                store.saveAccountCookies(account.id, cookies)
                runOnUiThread {
                    injectStoredCookies(account.id)
                    AppLog.log("cookies_imported")
                    toast(
                        s(
                            "${cookies.size} cookie tersimpan " +
                                "terenkripsi untuk akun ini.",
                            "${cookies.size} cookies stored " +
                                "encrypted for this account."
                        )
                    )
                    if (account.id == activeAccountId && !vpnState.blocked) {
                        activeWebView()?.reload()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    errorDialog(
                        s("Gagal menyimpan cookie", "Could not save cookies"),
                        localizeErrorMessage(e.message, uiLang)
                    )
                }
            }
        }
        return true
    }

    /**
     * Where a download is headed, in words: the custom folder
     * when one is chosen (it overrides everything), else the
     * Gallery for photos/videos and Downloads for the rest —
     * the same routing saveDownloadStream applies. Failure
     * messages name this intended folder.
     */
    private fun intendedDownloadLocation(mime: String?): String {
        if (store.downloadTreeUri != null) {
            return downloadFolderLabel()
                .substringAfter(": ").let { name ->
                    s(
                        "folder custom $name",
                        "your custom folder $name"
                    )
                }
        }
        return when {
            mime?.startsWith("image/") == true -> s(
                "Galeri (Pictures/Muse Deck)",
                "the Gallery (Pictures/Muse Deck)"
            )
            mime?.startsWith("video/") == true -> s(
                "Galeri (Movies/Muse Deck)",
                "the Gallery (Movies/Muse Deck)"
            )
            else -> s("folder Downloads", "the Downloads folder")
        }
    }

    private fun downloadFolderLabel(): String {
        val tree = store.downloadTreeUri ?: return s(
            "Folder bawaan: Downloads", "Default folder: Downloads"
        )
        val name = try {
            DocumentsContract.getTreeDocumentId(Uri.parse(tree))
                .substringAfterLast(':').substringAfterLast('/')
        } catch (e: Exception) {
            ""
        }
        return s(
            "Folder custom: ${name.ifEmpty { "terpilih" }}",
            "Custom folder: ${name.ifEmpty { "selected" }}"
        )
    }

    /**
     * Save one download stream to the chosen folder. The first
     * bytes decide the real extension (magic bytes), the name never
     * overwrites an existing file, and a failure deletes the
     * partial file so no mystery `.bin` is left behind.
     */
    private fun saveDownloadStream(
        suggested: String?,
        mime: String?,
        totalBytes: Long = -1L,
        abortIfBlocked: Boolean = false,
        openInput: () -> InputStream
    ): SavedDownload {
        openInput().use { input ->
            val head = ByteArray(8192)
            var headLen = 0
            while (headLen < head.size) {
                val read = input.read(head, headLen, head.size - headLen)
                if (read < 0) break
                headLen += read
            }
            val headBytes = head.copyOf(headLen)
            val kind = sniffDownload(headBytes)
            val finalName = finalDownloadName(
                suggested, mime, headBytes, downloadTimestamp()
            )
            // MIME mengikuti ekstensi final (report.docx tetap
            // docx, bukan zip) supaya MediaStore/SAF tidak
            // menempelkan ekstensi kedua.
            val finalMime = extToMime(
                splitDownloadName(finalName).second ?: ""
            ) ?: kind?.mime ?: mime?.substringBefore(';')
                ?.trim()?.takeIf { it.contains('/') }
                ?: "application/octet-stream"
            val customTree = store.downloadTreeUri
            val onProgress: (Long) -> Unit = { done ->
                notifyDownloadProgress(finalName, done, totalBytes)
            }
            return when {
                customTree != null -> saveToCustomFolder(
                    customTree, finalName, finalMime, headBytes, input,
                    onProgress, abortIfBlocked
                )
                Build.VERSION.SDK_INT >= 29 -> saveToMediaStoreDownloads(
                    finalName, finalMime, headBytes, input, onProgress,
                    abortIfBlocked
                )
                else -> saveToLegacyDownloads(
                    finalName, finalMime, headBytes, input, onProgress,
                    abortIfBlocked
                )
            }
        }
    }

    private fun writeDownloadBody(
        out: OutputStream,
        headBytes: ByteArray,
        input: InputStream,
        onProgress: (Long) -> Unit = {},
        abortIfBlocked: Boolean = false
    ) {
        out.write(headBytes)
        var total = headBytes.size.toLong()
        onProgress(total)
        val buffer = ByteArray(64 * 1024)
        while (true) {
            // Download HTTP yang sedang jalan tidak boleh lanjut
            // direct sesudah VPN putus/menyambung (fail-closed);
            // file parsial dibuang pemanggil.
            if (abortIfBlocked && vpnState.blocked) {
                throw IllegalStateException(
                    s(
                        "VPN belum terbukti tersambung (fail-closed)",
                        "VPN not proven connected (fail-closed)"
                    )
                )
            }
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_DOWNLOAD_BYTES) {
                throw IllegalStateException("too-large")
            }
            out.write(buffer, 0, read)
            onProgress(total)
        }
        out.flush()
    }

    /** Progress notifikasi file besar; dibatasi 1x/detik. */
    private fun notifyDownloadProgress(
        fileName: String, done: Long, total: Long
    ) {
        if (total < 2L * 1024 * 1024) return
        val now = System.currentTimeMillis()
        if (now - lastProgressNotifyMs < 1_000L && done < total) return
        lastProgressNotifyMs = now
        EventNotifications.notifyDownloadProgress(
            this, store, fileName, done, total
        )
    }

    @androidx.annotation.RequiresApi(29)
    private fun saveToMediaStoreDownloads(
        finalName: String,
        finalMime: String,
        headBytes: ByteArray,
        input: InputStream,
        onProgress: (Long) -> Unit = {},
        abortIfBlocked: Boolean = false
    ): SavedDownload {
        // Foto/video masuk Galeri (Pictures/Movies), file lain ke
        // Downloads. User awam mencari foto di Galeri, bukan folder.
        val isImage = finalMime.startsWith("image/")
        val isVideo = finalMime.startsWith("video/")
        val collection = when {
            isImage -> MediaStore.Images.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY)
            isVideo -> MediaStore.Video.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = when {
            isImage -> Environment.DIRECTORY_PICTURES + "/Muse Deck"
            isVideo -> Environment.DIRECTORY_MOVIES + "/Muse Deck"
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        fun exists(name: String): Boolean {
            contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "%${relativePath.substringBefore('/')}%"),
                null
            )?.use { return it.moveToFirst() }
            return false
        }
        val uniqueName = uniqueDownloadName(finalName) { exists(it) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName)
            put(MediaStore.MediaColumns.MIME_TYPE, finalMime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert")
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                writeDownloadBody(out, headBytes, input, onProgress, abortIfBlocked)
            } ?: throw IllegalStateException("openOutputStream null")
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (contentResolver.update(uri, done, null, null) == 0) {
                throw IllegalStateException("MediaStore publish")
            }
        } catch (e: Exception) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (ignored: Exception) {
                // Partial cleanup is best-effort.
            }
            throw e
        }
        val actualName = downloadDisplayName(uri) ?: uniqueName
        val location = when {
            isImage -> s("Galeri (Pictures/Muse Deck)",
                "the Gallery (Pictures/Muse Deck)")
            isVideo -> s("Galeri (Movies/Muse Deck)",
                "the Gallery (Movies/Muse Deck)")
            else -> s("folder Downloads", "the Downloads folder")
        }
        return SavedDownload(actualName, location, uri.toString(),
            finalMime)
    }

    private fun saveToCustomFolder(
        treeUri: String,
        finalName: String,
        finalMime: String,
        headBytes: ByteArray,
        input: InputStream,
        onProgress: (Long) -> Unit = {},
        abortIfBlocked: Boolean = false
    ): SavedDownload {
        val tree = Uri.parse(treeUri)
        val parentDoc = DocumentsContract.buildDocumentUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        fun exists(name: String): Boolean {
            val childrenUri = DocumentsContract
                .buildChildDocumentsUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree)
                )
            contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(0) == name) return true
                }
            }
            return false
        }
        val uniqueName = uniqueDownloadName(finalName) { exists(it) }
        val target = DocumentsContract.createDocument(
            contentResolver, parentDoc, finalMime, uniqueName
        ) ?: throw IllegalStateException("createDocument null")
        try {
            contentResolver.openOutputStream(target)?.use { out ->
                writeDownloadBody(out, headBytes, input, onProgress, abortIfBlocked)
            } ?: throw IllegalStateException("openOutputStream null")
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(contentResolver, target)
            } catch (ignored: Exception) {
                // Partial cleanup is best-effort.
            }
            throw e
        }
        val actualName = downloadDisplayName(target) ?: uniqueName
        return SavedDownload(
            actualName,
            s("folder custom pilihanmu", "your custom folder"),
            target.toString(), finalMime
        )
    }

    /** Android 8/9: no MediaStore Downloads; app external folder. */
    private fun saveToLegacyDownloads(
        finalName: String,
        finalMime: String,
        headBytes: ByteArray,
        input: InputStream,
        onProgress: (Long) -> Unit = {},
        abortIfBlocked: Boolean = false
    ): SavedDownload {
        val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: filesDir
        dir.mkdirs()
        val uniqueName = uniqueDownloadName(finalName) {
            File(dir, it).exists()
        }
        val file = File(dir, uniqueName)
        try {
            FileOutputStream(file).use { out ->
                writeDownloadBody(out, headBytes, input, onProgress, abortIfBlocked)
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        // file:// tidak bisa di-share/dibuka aplikasi lain
        // (FileUriExposedException); pakai FileProvider.
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        return SavedDownload(
            uniqueName, dir.absolutePath, uri.toString(), finalMime
        )
    }

    private fun downloadDisplayName(uri: Uri): String? = try {
        contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /**
     * HTTP download inside the app, so traffic follows the app VPN
     * tunnel (fail-closed included) instead of escaping through
     * DownloadManager. Redirects are followed manually (max 5) and
     * the session cookie only goes to the original host or muse.ai,
     * never to a redirect CDN.
     */
    private fun downloadHttpToFolder(
        accountId: String,
        url: String,
        userAgent: String?,
        suggested: String?,
        mime: String?
    ): SavedDownload {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (vpnState.blocked) {
                throw IllegalStateException(
                    s(
                        "VPN belum terbukti tersambung (fail-closed)",
                        "VPN not proven connected (fail-closed)"
                    )
                )
            }
            val connection = (java.net.URL(currentUrl).openConnection()
                as java.net.HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 120_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent ?: "")
                val host = java.net.URL(currentUrl).host
                val originalHost = java.net.URL(url).host
                if (host == originalHost || isAutofillHost(host)) {
                    val cookies = cookieHeader(accountId, currentUrl)
                    if (cookies != null) {
                        setRequestProperty("Cookie", cookies)
                    }
                }
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrEmpty() || redirects >= 5) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val nextUrl = java.net.URL(
                        java.net.URL(currentUrl), location
                    ).toString()
                    if (isRedirectDowngrade(currentUrl, nextUrl)) {
                        throw IllegalStateException(
                            s(
                                "Redirect download turun dari https " +
                                    "ke http, ditolak demi keamanan",
                                "Download redirect downgraded " +
                                    "from https to http, refused " +
                                    "for safety"
                            )
                        )
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val headerName = contentDispositionFileName(
                    connection.getHeaderField("Content-Disposition")
                )
                val headerMime = connection.contentType ?: mime
                return saveDownloadStream(
                    headerName ?: suggested, headerMime,
                    totalBytes = connection.contentLengthLong,
                    abortIfBlocked = true
                ) { connection.inputStream }
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun notificationsDialog() {
        fun mark(enabled: Boolean): String = if (enabled) " ✓" else ""
        choiceDialog(
            title = s("Notifikasi", "Notifications"),
            message = s(
                "Notifikasi sistem untuk peristiwa aplikasi. Suara " +
                    "bawaan menyala. Notifikasi pembaruan berkala diatur " +
                    "di tab Setelan, lalu Pembaruan. Semua butuh izin notifikasi " +
                    "Android; menyalakan pilihan di sini akan " +
                    "memintanya bila belum diberikan.",
                "System notifications for app events. Sound is on " +
                    "by default. Periodic update notifications are " +
                    "set in the Settings tab, then Updates. All of these need Android's " +
                    "notification permission; turning an option on " +
                    "here will ask for it if not yet granted."
            ),
            choices = listOf(
                s(
                    "VPN putus / terhubung kembali",
                    "VPN dropped / reconnected"
                ) + mark(store.notifyVpnEvents),
                s("Download selesai", "Download finished") +
                    mark(store.notifyDownloads),
                s(
                    "Agent selesai / menunggu persetujuan",
                    "Agent done / waiting for approval"
                ) + mark(store.notifyAgentEvents),
                s("Suara notifikasi", "Notification sound") +
                    mark(store.notifySound)
            ),
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            val turningOn = when (which) {
                0 -> {
                    store.notifyVpnEvents = !store.notifyVpnEvents
                    store.notifyVpnEvents
                }
                1 -> {
                    store.notifyDownloads = !store.notifyDownloads
                    if (!store.notifyDownloads) {
                        EventNotifications.cancelDownloadProgress(this)
                    }
                    store.notifyDownloads
                }
                2 -> {
                    store.notifyAgentEvents =
                        !store.notifyAgentEvents
                    store.notifyAgentEvents
                }
                else -> {
                    store.notifySound = !store.notifySound
                    store.notifySound
                }
            }
            if (turningOn && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                eventNotificationPermissionLauncher.launch(
                    android.Manifest.permission.POST_NOTIFICATIONS
                )
            } else {
                notificationsDialog()
            }
        }
    }

    // ---------------- Pembaruan + diagnostik ----------------

    private fun updatesDialog() {
        val known = store.lastKnownUpdateVersion
        val skipped = store.skippedUpdateVersion
        val choices = mutableListOf(
            s("Periksa sekarang", "Check now"),
            s("Cek otomatis saat aplikasi dibuka", "Check automatically on open") +
                if (store.updateAutoCheck) " ✓" else "",
            s(
                "Notifikasi berkala (±sehari sekali)",
                "Periodic notifications (about once a day)"
            ) + if (store.updateNotifyEnabled) " ✓" else ""
        )
        if (known != null && known != skipped &&
            compareVersions(known, BuildConfig.VERSION_NAME) > 0
        ) {
            choices.add(s("Lewati versi $known", "Skip version $known"))
        }
        if (skipped != null) {
            choices.add(
                s(
                    "Berhenti melewati versi $skipped",
                    "Stop skipping version $skipped"
                )
            )
        }
        choiceDialog(
            title = s("Pembaruan", "Updates"),
            message = s(
                "Versi saat ini: ${BuildConfig.VERSION_NAME}. " +
                    "Cek pembaruan membaca daftar rilis proyek; unduh & " +
                    "pasang hanya berjalan bila kamu menekan tombolnya " +
                    "dan checksum cocok. " +
                    "Rilis ada di repo publik moccalatte/muse-deck, " +
                    "satu pintu dengan desktop — aplikasi tidak " +
                    "menanam token siapa pun.",
                "Current version: ${BuildConfig.VERSION_NAME}. " +
                    "Update checks read the project's release list; " +
                    "download & install only runs when you tap it and " +
                    "the checksum matches. " +
                    "Releases live in the public moccalatte/muse-deck " +
                    "repo, the same door as desktop — the app embeds " +
                    "nobody's token."
            ),
            choices = choices,
            negativeLabel = s("Tutup", "Close")
        ) { which ->
            when (which) {
                0 -> checkForUpdates(manual = true)
                1 -> {
                    store.updateAutoCheck = !store.updateAutoCheck
                    updatesDialog()
                }
                2 -> toggleUpdateNotifications()
                else -> {
                    val label = choices[which]
                    if (label.startsWith(s("Lewati versi", "Skip version"))) {
                        store.skippedUpdateVersion = known
                        toast(
                            s(
                                "Versi $known dilewati. Versi yang lebih " +
                                    "baru tetap diberitahukan.",
                                "Version $known skipped. Newer versions " +
                                    "will still be announced."
                            )
                        )
                    } else {
                        store.skippedUpdateVersion = null
                    }
                    updatesDialog()
                }
            }
        }
    }

    private fun toggleUpdateNotifications() {
        if (store.updateNotifyEnabled) {
            store.updateNotifyEnabled = false
            UpdateWorker.cancel(this)
            toast(
                s(
                    "Notifikasi pembaruan berkala mati.",
                    "Periodic update notifications are off."
                )
            )
            updatesDialog()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(
                android.Manifest.permission.POST_NOTIFICATIONS
            )
            return
        }
        store.updateNotifyEnabled = true
        UpdateWorker.schedule(this)
        toast(
            s(
                "Notifikasi pembaruan berkala nyala.",
                "Periodic update notifications are on."
            )
        )
        updatesDialog()
    }

    private fun maybeAutoUpdateCheck() {
        if (!store.updateAutoCheck) return
        if (!updateCheckDue(
                store.lastUpdateCheckMs, System.currentTimeMillis(),
                UPDATE_CHECK_INTERVAL_MS
            )
        ) {
            return
        }
        checkForUpdates(manual = false)
    }

    private fun checkForUpdates(manual: Boolean) {
        var checkingDismissed = false
        val checking = if (manual) {
            AlertDialog.Builder(this)
                .setTitle(s("Pembaruan", "Updates"))
                .setMessage(s("Memeriksa…", "Checking…"))
                .setNegativeButton(s("Tutup", "Close"), null)
                .setOnCancelListener { checkingDismissed = true }
                .show()
        } else {
            null
        }
        io.execute {
            try {
                val latest = fetchLatestAndroidRelease(BuildConfig.VERSION_NAME)
                store.lastUpdateCheckMs = System.currentTimeMillis()
                if (latest != null) {
                    store.lastKnownUpdateVersion = latest.version
                }
                runOnUiThread {
                    checking?.dismiss()
                    if (checkingDismissed) return@runOnUiThread
                    when {
                        shouldNotifyUpdate(
                            BuildConfig.VERSION_NAME, latest,
                            store.skippedUpdateVersion
                        ) && latest != null -> updateFoundDialog(latest)
                        manual -> errorDialog(
                            s("Pembaruan", "Updates"),
                            if (latest == null) {
                                s(
                                    "Belum ada rilis Android di daftar rilis.",
                                    "No Android release in the release list yet."
                                )
                            } else if (
                                compareVersions(
                                    latest.version, BuildConfig.VERSION_NAME
                                ) > 0
                            ) {
                                s(
                                    "Versi ${latest.version} tersedia, tapi " +
                                        "kamu melewati versi ini. Berhenti " +
                                        "melewati di tab Setelan, lalu Pembaruan, " +
                                        "untuk diberitahu lagi.",
                                    "Version ${latest.version} is " +
                                        "available, but you skipped this " +
                                        "version. Stop skipping it in " +
                                        "the Settings tab, then Updates, to be " +
                                        "notified again."
                                )
                            } else {
                                s(
                                    "Sudah versi terbaru yang terdaftar " +
                                        "(${latest.version}).",
                                    "Already on the latest listed version " +
                                        "(${latest.version})."
                                )
                            }
                        )
                        else -> Unit
                    }
                }
            } catch (e: UpdateFetchException) {
                AppLog.log("update_check_failed ${e.kind.name.lowercase()}")
                if (e.kind != UpdateFetchError.NETWORK) {
                    // Jangan cek otomatis berulang-ulang saat daftar
                    // rilis tidak terjangkau; cek manual selalu bisa.
                    store.lastUpdateCheckMs = System.currentTimeMillis()
                }
                runOnUiThread {
                    checking?.dismiss()
                    if (manual && !checkingDismissed) {
                        errorDialog(
                            s("Pembaruan", "Updates"),
                            when (e.kind) {
                                UpdateFetchError.NOT_ACCESSIBLE -> s(
                                    "Daftar rilis tidak bisa diakses " +
                                        "saat ini. Ini bukan berarti " +
                                        "sudah versi terbaru.",
                                    "The release list is not accessible " +
                                        "right now. This does not mean " +
                                        "you are on the latest version."
                                )
                                UpdateFetchError.NETWORK -> s(
                                    "Cek pembaruan gagal karena jaringan. " +
                                        "Coba lagi nanti.",
                                    "The update check failed because of " +
                                        "the network. Try again later."
                                )
                                UpdateFetchError.BAD_RESPONSE -> s(
                                    "Jawaban daftar rilis tidak terbaca.",
                                    "The release list response could " +
                                        "not be read."
                                )
                            }
                        )
                    }
                }
            }
        }
    }

    private fun updateFoundDialog(latest: ReleaseInfo) {
        choiceDialog(
            title = s(
                "Muse Deck ${latest.version} tersedia",
                "Muse Deck ${latest.version} is available"
            ),
            message = s(
                "Versi saat ini ${BuildConfig.VERSION_NAME}. Unduh & pasang " +
                    "mencocokkan checksum resmi lalu Android meminta " +
                    "konfirmasi pasang. Atau buka halaman rilis, atau " +
                    "lewati versi ini.",
                "Current version ${BuildConfig.VERSION_NAME}. Download & " +
                    "install verifies the official checksum, then Android " +
                    "asks you to confirm the install. Or open the release " +
                    "page, or skip this version."
            ),
            choices = listOf(
                s("Unduh & pasang", "Download & install"),
                s("Buka halaman rilis", "Open release page"),
                s("Lewati versi ini", "Skip this version")
            ),
            negativeLabel = s("Nanti", "Later")
        ) { which ->
            when (which) {
                0 -> downloadInstallUpdate(latest)
                1 -> {
                    if (latest.url.isNotEmpty()) {
                        openExternal(latest.url.toUri())
                    }
                }
                2 -> {
                    store.skippedUpdateVersion = latest.version
                    toast(
                        s(
                            "Versi ${latest.version} dilewati.",
                            "Version ${latest.version} skipped."
                        )
                    )
                }
            }
        }
    }


    /**
     * Unduh APK rilis, cocokkan SHA-256 dengan SHA256SUMS.txt resmi,
     * lalu serahkan ke pemasang sistem (konfirmasi Android). Checksum
     * tidak cocok = file dibuang, tidak ada yang dipasang.
     */
    private fun downloadInstallUpdate(latest: ReleaseInfo) {
        if (latest.apkUrl.isEmpty() || latest.sumsUrl.isEmpty()) {
            errorDialog(
                s("Pembaruan", "Updates"),
                s(
                    "Rilis ini tidak punya paket Android yang bisa " +
                        "diverifikasi. Buka halaman rilis untuk unduh manual.",
                    "This release has no verifiable Android package. " +
                        "Open the release page to download manually."
                )
            )
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            toast(
                s(
                    "Izinkan Muse Deck memasang aplikasi, lalu coba lagi.",
                    "Allow Muse Deck to install apps, then try again."
                )
            )
            try {
                startActivity(
                    Intent(
                        android.provider.Settings
                            .ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                // Pengaturan tidak tersedia; toast di atas sudah jelas.
            }
            return
        }
        // Bisa dibatalkan: jaringan macet tidak boleh mengunci
        // pengguna di modal tanpa jalan keluar. Bendera dicek di
        // loop unduhan; file parsial dibuang.
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val progress = AlertDialog.Builder(this)
            .setTitle(s("Pembaruan", "Updates"))
            .setMessage(
                s(
                    "Mengunduh dan memverifikasi…",
                    "Downloading and verifying…"
                )
            )
            .setCancelable(false)
            .setNegativeButton(s("Batalkan", "Cancel")) { _, _ ->
                cancelled.set(true)
            }
            .show()
        io.execute {
            try {
                fun open(url: String): java.net.HttpURLConnection {
                    val connection =
                        (java.net.URL(url).openConnection()
                            as java.net.HttpURLConnection).apply {
                            connectTimeout = 15_000
                            readTimeout = 120_000
                            setRequestProperty(
                                "User-Agent",
                                "MuseDeck/${BuildConfig.VERSION_NAME} (Android)"
                            )
                        }
                    if (connection.responseCode !in 200..299) {
                        val code = connection.responseCode
                        connection.disconnect()
                        throw IllegalStateException("HTTP $code")
                    }
                    return connection
                }
                // SHA256SUMS kecil; APK di-stream ke file sambil
                // di-hash, tidak dimuat utuh ke memori.
                val sumsConnection = open(latest.sumsUrl)
                val sums = try {
                    sumsConnection.inputStream.use { input ->
                        val buffer = ByteArray(1024 * 1024 + 1)
                        var count = 0
                        while (count < buffer.size) {
                            val read = input.read(
                                buffer, count, buffer.size - count
                            )
                            if (read < 0) break
                            count += read
                        }
                        if (count > 1024 * 1024) {
                            throw IllegalStateException("sums-too-large")
                        }
                        String(buffer, 0, count, Charsets.UTF_8)
                    }
                } finally {
                    sumsConnection.disconnect()
                }
                val expected = expectedChecksum(sums, latest.apkName)
                    ?: throw IllegalStateException("checksum-missing")
                val dir = java.io.File(cacheDir, "updates").apply { mkdirs() }
                // Nama aset tidak boleh keluar dari folder updates.
                val file = java.io.File(
                    dir, safeDownloadFileName(latest.apkName)
                )
                val digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                val apkConnection = open(latest.apkUrl)
                try {
                    apkConnection.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                if (cancelled.get()) {
                                    throw IllegalStateException(
                                        "cancelled"
                                    )
                                }
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > MAX_DOWNLOAD_BYTES) {
                                    throw IllegalStateException(
                                        "too-large"
                                    )
                                }
                                digest.update(buffer, 0, read)
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                } finally {
                    apkConnection.disconnect()
                }
                val actual = digest.digest()
                    .joinToString("") { "%02x".format(it) }
                if (actual != expected) {
                    file.delete()
                    throw IllegalStateException("checksum-mismatch")
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this, "$packageName.fileprovider", file
                )
                runOnUiThread {
                    progress.dismiss()
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(
                            uri,
                            "application/vnd.android.package-archive"
                        )
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                    } catch (e: Exception) {
                        errorDialog(
                            s("Pembaruan", "Updates"),
                            s(
                                "Pemasang sistem tidak bisa dibuka. " +
                                    "Unduh manual dari halaman rilis.",
                                "The system installer could not be " +
                                    "opened. Download manually from " +
                                    "the release page."
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (e.message == "cancelled") {
                    try {
                        java.io.File(
                            java.io.File(cacheDir, "updates"),
                            safeDownloadFileName(latest.apkName)
                        ).delete()
                    } catch (ignored: Exception) {
                        // File parsial di cache; sistem bisa membersihkan.
                    }
                    runOnUiThread {
                        progress.dismiss()
                        toast(
                            s(
                                "Unduh pembaruan dibatalkan.",
                                "Update download cancelled."
                            )
                        )
                    }
                    return@execute
                }
                runOnUiThread {
                    progress.dismiss()
                    errorDialog(
                        s("Pembaruan", "Updates"),
                        if (e.message?.startsWith("checksum") == true) {
                            s(
                                "Checksum tidak cocok — unduhan dibuang, " +
                                    "tidak ada yang dipasang.",
                                "Checksum mismatch — download discarded, " +
                                    "nothing installed."
                            )
                        } else {
                            s(
                                "Unduh pembaruan gagal. Coba lagi nanti " +
                                    "atau unduh manual dari halaman rilis.",
                                "Update download failed. Try again later " +
                                    "or download manually from the " +
                                    "release page."
                            )
                        }
                    )
                }
            }
        }
    }

    private fun diagnosticsReport(): String {
        val eff = currentEffectiveIsolation()
        val selected = profiles.firstOrNull { it.id == store.selectedProfileId }
        val webViewVersion = try {
            WebViewCompat.getCurrentWebViewPackage(this)?.versionName
        } catch (e: Exception) {
            null
        }
        return buildDiagnosticsReport(
            DiagnosticsInfo(
                appVersion = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                androidRelease = Build.VERSION.RELEASE ?: "?",
                sdkInt = Build.VERSION.SDK_INT,
                device = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                webViewVersion = webViewVersion ?: "?",
                multiProfileSupported = multiProfileSupported,
                accountCount = accounts.size,
                profileCount = profiles.size,
                // Nama/endpoint profil adalah data pengguna; laporan
                // hanya bilang ada/tidak.
                selectedProfile = selected?.let {
                    s("ada", "present")
                },
                vpnStatus = vpnState.status.name,
                uiLanguage = uiLang.name,
                isolationSummary = "tz=${store.isolation.tzMode.name.lowercase()}" +
                    "→${eff.timeZone ?: "system"}" +
                    " lang=${store.isolation.langMode.name.lowercase()}" +
                    "→${eff.language ?: "system"}",
                updateAutoCheck = store.updateAutoCheck,
                updateNotify = store.updateNotifyEnabled,
                skippedUpdateVersion = store.skippedUpdateVersion,
                previousCrash = AppLog.hasUnseenCrash(),
                customDownloadFolder = store.downloadTreeUri != null,
                notifyVpnEvents = store.notifyVpnEvents,
                notifyDownloads = store.notifyDownloads,
                notifySound = store.notifySound,
                logTail = AppLog.readTail()
            ),
            uiLang
        )
    }

    private fun diagnosticsDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(s("Diagnostik", "Diagnostics"))
            .setMessage(diagnosticsReport())
            .setPositiveButton(s("Bagikan", "Share")) { _, _ ->
                shareDiagnostics()
            }
            .setNeutralButton(s("Simpan file", "Save file")) { _, _ ->
                saveDiagnosticsLauncher.launch(
                    "musedeck-diagnostics-${BuildConfig.VERSION_NAME}.txt"
                )
            }
            .setNegativeButton(s("Tutup", "Close"), null)
            .show()
        // The report is meant to be shared/copied: selectable.
        dialog.findViewById<TextView>(android.R.id.message)
            ?.setTextIsSelectable(true)
    }

    private fun shareDiagnostics() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_SUBJECT,
                s(
                    "Laporan diagnostik Muse Deck",
                    "Muse Deck diagnostics report"
                )
            )
            putExtra(Intent.EXTRA_TEXT, diagnosticsReport())
        }
        try {
            startActivity(
                Intent.createChooser(
                    intent,
                    s("Bagikan laporan diagnostik", "Share diagnostics report")
                )
            )
        } catch (e: Exception) {
            toast(
                s(
                    "Tidak ada aplikasi untuk membagikan laporan.",
                    "No app available to share the report."
                )
            )
        }
    }

    /** Crash proses sebelumnya: tawarkan laporan, lalu tandai dilihat. */
    private fun previousCrashDialog() {
        if (!AppLog.hasUnseenCrash() || isFinishing) return
        choiceDialog(
            title = s(
                "Aplikasi sebelumnya berhenti tidak normal",
                "The app previously stopped unexpectedly"
            ),
            message = s(
                "Muse Deck mencatat log error startup/crash di perangkat " +
                    "ini. Kamu bisa membagikan laporan diagnostik " +
                    "(tanpa nama akun, email, kunci, atau password) " +
                    "untuk membantu perbaikan.",
                "Muse Deck kept a startup/crash error log on this " +
                    "device. You can share a diagnostics report " +
                    "(no account names, emails, keys, or passwords) " +
                    "to help get it fixed."
            ),
            choices = listOf(
                s("Bagikan laporan diagnostik", "Share diagnostics report"),
                s("Lihat diagnostik", "View diagnostics")
            ),
            negativeLabel = s("Abaikan", "Dismiss"),
            onCancel = { AppLog.consumeCrash() }
        ) { which ->
            when (which) {
                0 -> shareDiagnostics()
                else -> diagnosticsDialog()
            }
            AppLog.consumeCrash()
        }
    }

    // ---------------- Render status ----------------

    private fun renderState() {
        if (!::statusText.isInitialized) return
        refreshIsolation()
        val state = vpnState
        statusText.text = when (state.status) {
            VpnStatus.DIRECT -> s("VPN mati", "VPN off")
            VpnStatus.CONNECTING -> s("Menyambung VPN…", "Connecting VPN…")
            VpnStatus.CONNECTED -> s("VPN terhubung", "VPN connected")
            VpnStatus.FAILED -> s("VPN gagal — trafik diblokir", "VPN failed — traffic blocked")
        }
        updateRouteChip()
        updateManageProfilesLabel()
        statusText.setTextColor(
            when (state.status) {
                VpnStatus.DIRECT -> ink
                VpnStatus.CONNECTING -> warning
                VpnStatus.CONNECTED -> success
                VpnStatus.FAILED -> danger
            }
        )
        ipText.text = when {
            // Singkat saja supaya tidak menimpa switch VPN di bar
            // sempit: status di atasnya sudah bilang mati/terhubung.
            state.ipNow != null && state.status == VpnStatus.CONNECTED ->
                "IP: ${state.ipNow}" +
                    (state.profileName?.let { "\n$it" } ?: "")
            state.ipNow != null -> "IP: ${state.ipNow}"
            state.status == VpnStatus.CONNECTING -> s("IP: memeriksa…", "IP: checking…")
            else -> "IP: —"
        }
        if (::vpnSwitch.isInitialized &&
            vpnSwitch.isChecked != state.vpnDesired
        ) {
            vpnSwitch.isChecked = state.vpnDesired
        }
        if (currentTab == DeckTab.PRIVACY) refreshPrivacy()
        // Kode negara rute pada baris Akun ikut segar saat
        // rute/isolasi berubah selagi layar Akun terbuka.
        if (currentTab == DeckTab.ACCOUNTS) refreshHub()
        retryButton.visibility =
            if (state.status == VpnStatus.FAILED) View.VISIBLE else View.GONE

        if (state.blocked) {
            blockedTitle.text = if (state.status == VpnStatus.CONNECTING) {
                s("Menyambung VPN…", "Connecting VPN…")
            } else {
                s("VPN gagal", "VPN failed")
            }
            // Pesan CONNECTING bawaan state machine masih Bahasa
            // Indonesia; tampilkan versi bahasa UI. Pesan FAILED sudah
            // dibuat dalam bahasa UI saat dispatch, tapi tetap dilewatkan
            // penerjemah error untuk jaga-jaga.
            blockedMessage.text = if (state.status == VpnStatus.CONNECTING) {
                s(
                    "Menyambung… muatan diblokir sementara supaya IP asli tidak bocor.",
                    "Connecting… loading is blocked for now so your real IP does not leak."
                )
            } else {
                localizeErrorMessage(state.message, uiLang)
            }
            blockedOverlay.visibility = View.VISIBLE
            blockedOverlay.bringToFront()
        } else {
            blockedOverlay.visibility = View.GONE
            // Side chat yang menunggu rute aman: muat sekarang
            // di WebView akun terkaitnya.
            val pending = pendingChatUrl
            if (pending != null &&
                pending.first == activeAccountId
            ) {
                pendingChatUrl = null
                webViews[pending.first]?.loadUrl(pending.second)
            }
        }
    }

    private fun errorDialog(title: String, message: String) {
        // Callback async (download/import/update) bisa tiba sesudah
        // Activity ditutup: dialog di window mati = crash.
        if (isFinishing || isDestroyed) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(s("Tutup", "Close"), null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)
            ?.setTextIsSelectable(true)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_SHORTCUT_ACCOUNT_ID = "open_account_id"
        private const val ACTION_OPEN_ACCOUNT =
            "com.musedeck.app.OPEN_ACCOUNT"
        private const val MAX_DOWNLOAD_BYTES = 1024L * 1024 * 1024

        // Records the `download` attribute filename for the URL a
        // click is about to download; the native listener pairs it
        // back up by URL. Names are sanitised natively.
        private const val DOWNLOAD_NAME_CAPTURE_SCRIPT = """
            (function() {
              if (window.__museDeckDownloadNames) return;
              window.__museDeckDownloadNames = true;
              document.addEventListener('click', function(e) {
                var a = e.target && e.target.closest
                  ? e.target.closest('a[download]') : null;
                if (a && a.href && a.download) {
                  try {
                    MuseDeckDownload.name(a.href, a.download);
                  } catch (err) {}
                }
              }, true);
            })();
        """

        private const val HOME_URL = "https://muse.ai"

        /** Jeda probe radar status agent (round-robin). */
        private const val AGENT_PROBE_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val MONITOR_INTERVAL_MS = 20_000L
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

        // Domain yang boleh navigasi di dalam WebView akun: Muse + login.
        // Sisanya dibuka di browser sistem.
        // Sama dengan ExternalLinks.IN_APP_HOSTS: dua daftar yang
        // berbeda membuat login Instagram/Facebook terlempar keluar
        // di satu jalur tapi tidak di jalur lain.
        private val IN_APP_HOST_SUFFIXES = listOf(
            "muse.ai",
            "accounts.google.com",
            "www.google.com",
            "facebook.com",
            "appleid.apple.com",
            "login.microsoftonline.com",
            "meta.com",
            "instagram.com"
        )
    }
}


/** Drama team role for AI room activation (top-level: nested
 * classes are prohibited inside the inner RoomPage class). */
private class DramaRoleDef(
    val key: String,
    val short: String,
    val label: String,
    val brief: String
)
