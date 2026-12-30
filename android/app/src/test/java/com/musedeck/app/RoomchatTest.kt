package com.musedeck.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomchatTest {

    @Test
    fun `saved rooms round-trip through prefs JSON`() {
        val rooms = listOf(
            SavedRoom(
                slug = "tim-a-abc123",
                title = "Tim A",
                myName = "Budi",
                myToken = "rc_secret-token",
                myRole = "owner",
                mode = "chain",
                closed = true,
                url = "https://abcd.supabase.co",
                anon = "sb_publishable_x",
                draft = "halo",
                lastOpenedMs = 123L,
                memberTokens = mutableMapOf("Sari" to "rc_sari")
            ),
            SavedRoom(slug = "lain-xyz")
        )
        val back = savedRoomsFromJson(savedRoomsToJson(rooms))
        assertEquals(2, back.size)
        assertEquals("Tim A", back[0].displayTitle())
        assertEquals("Budi", back[0].myName)
        assertEquals("rc_secret-token", back[0].myToken)
        assertEquals("owner", back[0].myRole)
        assertEquals("chain", back[0].mode)
        assertTrue(back[0].closed)
        assertEquals("rc_sari", back[0].memberTokens["Sari"])
        assertEquals("lain-xyz", back[1].displayTitle())
        assertEquals("parallel", back[1].mode)
    }

    @Test
    fun `broken saved-room JSON never crashes`() {
        assertTrue(savedRoomsFromJson(null).isEmpty())
        assertTrue(savedRoomsFromJson("").isEmpty())
        assertTrue(savedRoomsFromJson("bukan json").isEmpty())
        assertTrue(savedRoomsFromJson("[{\"title\":\"tanpa slug\"}]").isEmpty())
    }

    @Test
    fun `invite link parse and build round-trip`() {
        val link = buildInviteLink(
            room = "tim-a-abc123",
            name = "Budi-Santoso",
            token = "rc_tok en",
            url = "https://abcd.supabase.co",
            anon = "sb_publishable_x",
            title = "Tim A"
        )
        val parsed = parseInviteLink(link)
        assertEquals("tim-a-abc123", parsed?.room)
        assertEquals("Budi-Santoso", parsed?.name)
        assertEquals("rc_tok en", parsed?.token)
        assertEquals("https://abcd.supabase.co", parsed?.url)
        assertEquals("sb_publishable_x", parsed?.anon)
        assertEquals("Tim A", parsed?.title)
    }

    @Test
    fun `invite pasted inside a sentence still parses`() {
        val parsed = parseInviteLink(
            "nih linknya musedeck://room?room=r1&token=rc_1&name=Sari ya"
        )
        assertEquals("r1", parsed?.room)
        assertEquals("Sari", parsed?.name)
        assertNull(parseInviteLink("musedeck://room?room=r1"))
        assertNull(parseInviteLink(""))
        assertNull(parseInviteLink("https://example.com"))
    }

    @Test
    fun `member names are free but cleaned to server rules`() {
        assertEquals("Budi-Santoso", normalizeMemberName("Budi Santoso"))
        assertEquals("sari_2", normalizeMemberName("  sari_2  "))
        assertEquals("bot-1", normalizeMemberName("bot #1!"))
        assertEquals("", normalizeMemberName("!!!"))
        assertEquals("", normalizeMemberName(""))
        assertTrue(isValidMemberName(normalizeMemberName("Budi Santoso")))
        assertFalse(isValidMemberName("Budi Santoso"))
        assertTrue(normalizeMemberName("a".repeat(100)).length <= 64)
    }

    @Test
    fun `slug comes from title plus suffix`() {
        assertEquals(
            "tim-proyek-a1b2c3d4",
            slugFromTitle("Tim Proyek!", "A1B2C3D4")
        )
        assertEquals("room-x1", slugFromTitle("!!!", ""))
        assertTrue(
            slugFromTitle("Judul ".repeat(30), "abcdef12")
                .matches(Regex("^[a-z0-9][a-z0-9-]{1,62}$"))
        )
    }

    @Test
    fun `supabase URL normalization`() {
        assertEquals("", normalizeSupabaseUrl(""))
        assertEquals(
            "https://abcd.supabase.co",
            normalizeSupabaseUrl("abcd.supabase.co/")
        )
        assertEquals(
            "https://abcd.supabase.co",
            normalizeSupabaseUrl("https://abcd.supabase.co/rest/v1")
        )
        assertEquals(
            "https://abcd.supabase.co",
            normalizeSupabaseUrl(
                "https://supabase.com/dashboard/project/abcd"
            )
        )
        assertEquals(
            "http://localhost:54321",
            normalizeSupabaseUrl("http://localhost:54321")
        )
        assertNull(normalizeSupabaseUrl("http://abcd.supabase.co"))
        assertNull(normalizeSupabaseUrl("bukan url"))
        // Server lokal VPS: https kustom bebas, http hanya
        // Tailscale/LAN, http publik ditolak.
        assertEquals(
            "https://room.contoh.id:8443",
            normalizeSupabaseUrl("https://room.contoh.id:8443/")
        )
        assertEquals(
            "http://100.101.102.103:8787",
            normalizeSupabaseUrl("http://100.101.102.103:8787")
        )
        assertEquals(
            "http://vps-client.tail1234.ts.net:8787",
            normalizeSupabaseUrl("http://vps-client.tail1234.ts.net:8787")
        )
        assertEquals(
            "http://192.168.1.10:8787",
            normalizeSupabaseUrl("http://192.168.1.10:8787/rest/v1")
        )
        assertNull(normalizeSupabaseUrl("http://38.97.60.194:8787"))
        assertNull(normalizeSupabaseUrl("http://room.contoh.id:8787"))
        assertNull(
            normalizeSupabaseUrl("https://abcd.supabase.co@evil.example")
        )
    }

    @Test
    fun `secret keys are rejected, publishable keys pass`() {
        assertTrue(isSecretSupabaseKey("sb_secret_abc"))
        assertFalse(isSecretSupabaseKey("sb_publishable_abc"))
        // JWT with role=service_role in the payload.
        val payload = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"role\":\"service_role\"}".toByteArray())
        assertTrue(isSecretSupabaseKey("aaa.$payload.ccc"))
        val anonPayload = java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("{\"role\":\"anon\"}".toByteArray())
        assertFalse(isSecretSupabaseKey("aaa.$anonPayload.ccc"))
    }

    @Test
    fun `rpc errors classify old schema vs key vs room`() {
        assertEquals(
            RpcFailure.OLD_SCHEMA,
            classifyRpcError(404, "{\"message\":\"not found\"}").failure
        )
        assertEquals(
            RpcFailure.KEY_REJECTED,
            classifyRpcError(401, "{\"message\":\"Invalid API key\"}")
                .failure
        )
        val room = classifyRpcError(
            400,
            "{\"message\":\"roomchat: not your turn (chain mode)\"}"
        )
        assertEquals(RpcFailure.ROOM_REJECTED, room.failure)
        assertEquals("not your turn (chain mode)", room.detail)
        // PostgREST maps some domain errors to 401; the roomchat:
        // message still proves it is a room rejection, not the key.
        assertEquals(
            RpcFailure.ROOM_REJECTED,
            classifyRpcError(
                401,
                "{\"message\":\"roomchat: invalid room, name, or token\"}"
            ).failure
        )
        assertEquals(
            RpcFailure.HTTP_OTHER,
            classifyRpcError(500, "boom").failure
        )
    }

    @Test
    fun `closed state reads any server shape`() {
        assertTrue(roomClosedFromInfo(JSONObject("{\"closed\":true}")))
        assertTrue(roomClosedFromInfo(JSONObject("{\"is_closed\":true}")))
        assertTrue(
            roomClosedFromInfo(JSONObject("{\"status\":\"closed\"}"))
        )
        assertTrue(
            roomClosedFromInfo(
                JSONObject("{\"closed_at\":\"2026-01-01T00:00:00Z\"}")
            )
        )
        assertFalse(roomClosedFromInfo(JSONObject("{\"closed\":false}")))
        assertFalse(roomClosedFromInfo(null))
        assertEquals(
            "Halo",
            optStringAny(JSONObject("{\"title\":\"Halo\"}"), "name", "title")
        )
    }

    @Test
    fun `media selection validates type and size`() {
        val png = validateMediaSelection("foto.PNG", "image/png", 1000)
        assertEquals(MediaVerdict.OK, png.verdict)
        assertEquals("image", png.kind)
        assertEquals("image/png", png.mime)
        val mov = validateMediaSelection("klip.mov", null, 1000)
        assertEquals(MediaVerdict.OK, mov.verdict)
        assertEquals("video/quicktime", mov.mime)
        // Extension missing: SAF mime is the fallback.
        val byMime = validateMediaSelection("IMG_0001", "image/jpeg", 1000)
        assertEquals(MediaVerdict.OK, byMime.verdict)
        val txt = validateMediaSelection("catatan.txt", "text/plain", 1000)
        assertEquals(MediaVerdict.OK, txt.verdict)
        assertEquals("file", txt.kind)
        assertEquals(
            MediaVerdict.TOO_BIG_IMAGE,
            validateMediaSelection("besar.png", "image/png", 9L * 1024 * 1024)
                .verdict
        )
        assertEquals(
            MediaVerdict.TOO_BIG_VIDEO,
            validateMediaSelection("besar.mp4", "video/mp4", 26L * 1024 * 1024)
                .verdict
        )
        assertEquals(
            MediaVerdict.BAD_TYPE,
            validateMediaSelection("kosong.png", "image/png", 0).verdict
        )
    }

    @Test
    fun `media meta always renders a card`() {
        val meta = parseMediaMeta(
            JSONObject(
                "{\"id\":\"abc\",\"kind\":\"video\"," +
                    "\"mime\":\"video/mp4\",\"name\":\"clip.mp4\"," +
                    "\"size\":1716,\"sha256\":\"" + "a".repeat(64) + "\"}"
            )
        )
        assertEquals("clip.mp4", meta?.name)
        assertEquals(1716L, meta?.size)
        assertNull(parseMediaMeta(null))
        // Incomplete agent/old rows still get a card (desktop
        // normalizeMedia parity): missing fields are normalized,
        // never a vanished attachment.
        val incomplete = parseMediaMeta(
            JSONObject("{\"id\":\"abc\"}")
        )
        assertEquals("abc", incomplete?.id)
        assertEquals("attachment", incomplete?.name)
        assertEquals(0L, incomplete?.size)
        assertEquals("", incomplete?.sha256)
        // Size as a string, kind audio, no sha/name.
        val voice = parseMediaMeta(
            JSONObject(
                "{\"id\":\"v1\",\"kind\":\"voice\"," +
                    "\"mime\":\"audio/ogg\",\"size\":\"2048\"}"
            )
        )
        assertEquals(2048L, voice?.size)
        assertEquals("attachment.ogg", voice?.name)
        assertEquals(
            MediaRenderPlan.AUDIO,
            mediaRenderPlan(voice!!.kind, voice.mime, voice.name)
        )
        // Invalid id: card renders, download is honestly off.
        val noId = parseMediaMeta(
            JSONObject(
                "{\"id\":\"../evil\",\"name\":\"a.zip\"," +
                    "\"size\":10}"
            )
        )
        assertEquals("", noId?.id)
        assertEquals("a.zip", noId?.name)
    }

    @Test
    fun `audio attachments get a player plan`() {
        assertEquals(
            MediaRenderPlan.AUDIO,
            mediaRenderPlan("file", "audio/ogg", "voice.ogg")
        )
        assertEquals(
            MediaRenderPlan.AUDIO,
            mediaRenderPlan(
                "file", "application/octet-stream", "nota.m4a"
            )
        )
        assertEquals(
            MediaRenderPlan.AUDIO,
            mediaRenderPlan("audio", "", "x.bin")
        )
        assertEquals(
            "audio/ogg",
            effectiveMediaMime("application/octet-stream", "v.opus")
        )
    }

    @Test
    fun `pasted generic names become real unique names`() {
        assertEquals(
            "pasted-20261223-101500.png",
            pastedFileName(
                "image.png", "image/png", "20261223-101500"
            )
        )
        assertEquals(
            "pasted-20261223-101500-2.jpg",
            pastedFileName(
                "", "image/jpeg", "20261223-101500", index = 1
            )
        )
        assertEquals(
            "pasted-20261223-101500.png",
            pastedFileName(
                "lampiran.png", "image/png", "20261223-101500"
            )
        )
        // A real copied file name is kept exactly.
        assertEquals(
            "laporan-akhir.pdf",
            pastedFileName(
                "laporan-akhir.pdf", "application/pdf",
                "20261223-101500"
            )
        )
        assertEquals(
            sha256Hex("abc".toByteArray()),
            sha256Hex(
                java.io.ByteArrayInputStream(
                    "abc".toByteArray()
                )
            )
        )
    }

    @Test
    fun `sha256 hex and byte formatting`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0))
        )
        assertEquals("512 B", formatMediaBytes(512))
        assertEquals("1.5 KB", formatMediaBytes(1536))
        assertEquals("2.0 MB", formatMediaBytes(2L * 1024 * 1024))
        assertEquals(512 * 1024, MEDIA_CHUNK_BYTES)
    }

    @Test
    fun `media rpc deadlines and retry predicate mirror desktop`() {
        // Bulk-attach finalize timeout: Android shared one 15 s
        // read timeout for every RPC and never retried finish.
        assertEquals(120_000, rpcReadTimeoutMs("roomchat_media_chunk"))
        assertEquals(120_000, rpcReadTimeoutMs("roomchat_media_get_chunk"))
        assertEquals(120_000, rpcReadTimeoutMs("roomchat_media_finish"))
        assertEquals(60_000, rpcReadTimeoutMs("roomchat_media_begin"))
        assertEquals(15_000, rpcReadTimeoutMs("roomchat_check"))
        assertTrue(isRetryableMediaRpc(
            500, """{"message":"canceling statement due to statement timeout"}"""))
        assertTrue(isRetryableMediaRpc(503, "Service Unavailable"))
        assertTrue(isRetryableMediaRpc(
            400, """{"message":"roomchat: media upload not found"}"""))
        assertTrue(isRetryableMediaRpc(
            400, """{"message":"roomchat: media upload expired; start again"}"""))
        assertFalse(isRetryableMediaRpc(
            400, """{"message":"roomchat: observers cannot post"}"""))
        assertFalse(isRetryableMediaRpc(
            400, """{"message":"roomchat: room is closed"}"""))
        assertFalse(isRetryableMediaRpc(
            400, """{"message":"roomchat: media sha256 mismatch"}"""))
        assertFalse(isRetryableMediaRpc(404, "function not found"))
    }

    @Test
    fun `old schema blocks only new-schema room actions`() {
        // Field report a031e30: close/leave/delete buttons looked
        // dead on an old schema (RPCs do not exist there yet).
        // They must be gated at tap time with an explanation.
        for (action in listOf(
            "close", "reopen", "delete", "leave", "rename_room",
            "rotate_token", "rename_member", "remove_member",
            "task_edit", "task_delete", "set_role"
        )) {
            assertTrue(action, oldSchemaBlocks(action, oldSchema = true))
            assertFalse(action, oldSchemaBlocks(action, oldSchema = false))
        }
        // Actions that already existed in the old schema stay usable.
        for (action in listOf(
            "create", "join", "add_member", "set_mode", "post",
            "check", "task_create", "task_update", "presence"
        )) {
            assertFalse(action, oldSchemaBlocks(action, oldSchema = true))
        }
    }

    @Test
    fun `own role derives from presence on old schema`() {
        // Stale stored role + old schema (room_info 404s) hid
        // the owner buttons forever; presence knows the truth.
        val members = listOf(
            "Dre" to "owner", "Bot" to "agent", "Ghost" to ""
        )
        assertEquals("owner", roleFromPresence(members, "Dre"))
        assertEquals("agent", roleFromPresence(members, "Bot"))
        assertNull(roleFromPresence(members, "Ghost"))
        assertNull(roleFromPresence(members, "Nobody"))
        assertNull(roleFromPresence(members, ""))
        assertNull(roleFromPresence(emptyList(), "Dre"))
    }

    @Test
    fun `presence is honest about listening`() {
        // Joined once, then silent: online with an empty note is
        // NOT listening; a stale listening note offline is offline.
        assertEquals(
            MemberPresence.READY,
            memberPresence(online = true, note = "ready")
        )
        assertEquals(
            MemberPresence.LISTENING,
            memberPresence(online = true, note = "listening")
        )
        assertEquals(
            MemberPresence.ONLINE,
            memberPresence(online = true, note = "")
        )
        assertEquals(
            MemberPresence.ONLINE,
            memberPresence(online = true, note = null)
        )
        assertEquals(
            MemberPresence.OFFLINE,
            memberPresence(online = false, note = "listening")
        )
        assertEquals(
            MemberPresence.OFFLINE,
            memberPresence(
                online = true, note = "listening", revoked = true
            )
        )
        // Scheduled poller: offline by the 90 s server rule but
        // seen 15 min ago is still polling (desktop parity);
        // 21 min ago or a future timestamp is offline.
        val now = java.time.Instant.parse("2026-12-22T12:00:00Z")
            .toEpochMilli()
        assertEquals(
            MemberPresence.POLLING,
            memberPresence(
                online = false, note = "polling",
                lastSeenAt = "2026-12-22T11:45:00Z", nowMs = now
            )
        )
        assertEquals(
            MemberPresence.OFFLINE,
            memberPresence(
                online = false, note = "polling",
                lastSeenAt = "2026-12-22T11:39:00Z", nowMs = now
            )
        )
        assertEquals(
            MemberPresence.OFFLINE,
            memberPresence(
                online = false, note = "polling",
                lastSeenAt = "2026-12-23T12:00:00Z", nowMs = now
            )
        )
        assertEquals("●", memberPresenceMark(MemberPresence.READY))
        assertEquals("◑", memberPresenceMark(MemberPresence.LISTENING))
        assertEquals("◐", memberPresenceMark(MemberPresence.ONLINE))
        assertEquals("○", memberPresenceMark(MemberPresence.OFFLINE))
    }

    @Test
    fun `last seen buckets relative time`() {
        val now = java.time.Instant.parse("2026-12-22T12:00:00Z")
            .toEpochMilli()
        assertEquals(
            LastSeenAgo("justNow", 0),
            lastSeenAgo("2026-12-22T11:59:30+00:00", now)
        )
        assertEquals(
            LastSeenAgo("minutes", 15),
            lastSeenAgo("2026-12-22T11:45:00+00:00", now)
        )
        assertEquals(
            LastSeenAgo("hours", 3),
            lastSeenAgo("2026-12-22T09:00:00Z", now)
        )
        assertEquals(
            LastSeenAgo("days", 2),
            lastSeenAgo("2026-12-20T12:00:00+00:00", now)
        )
        assertNull(lastSeenAgo(null, now))
        assertNull(lastSeenAgo("", now))
        assertNull(lastSeenAgo("bukan tanggal", now))
    }

    @Test
    fun `scenario templates and quote excerpt`() {
        assertEquals(
            listOf("brainstorm", "review", "plan", "decide", "handoff"),
            ROOM_SCENARIOS.map { it.id }
        )
        for (scenario in ROOM_SCENARIOS) {
            assertTrue(scenarioText(scenario, true).contains("@all"))
            assertTrue(scenarioText(scenario, false).contains("@all"))
            assertTrue(scenarioText(scenario, true).contains("["))
            assertTrue(scenarioText(scenario, false).contains("["))
        }
        assertEquals("halo dunia", quoteExcerpt("  halo\n\n dunia  "))
        assertTrue(quoteExcerpt("x".repeat(300)).length <= 121)
        assertTrue(quoteExcerpt("x".repeat(300)).endsWith("…"))
    }
    @Test
    fun `png sent as generic file still previews as image`() {
        // Field bug: kind "file" + octet-stream PNG was rejected
        // by parseMediaMeta / rendered as a file icon.
        val meta = parseMediaMeta(
            JSONObject(
                "{\"id\":\"m1\",\"kind\":\"file\"," +
                    "\"mime\":\"application/octet-stream\"," +
                    "\"name\":\"screenshot.PNG\",\"size\":1234," +
                    "\"sha256\":\"" + "b".repeat(64) + "\"}"
            )
        )
        assertEquals("screenshot.PNG", meta?.name)
        assertEquals(
            MediaRenderPlan.IMAGE,
            mediaRenderPlan(meta!!.kind, meta.mime, meta.name)
        )
        assertEquals(
            "image/png",
            effectiveMediaMime(meta.mime, meta.name)
        )
        assertEquals(
            MediaRenderPlan.IMAGE,
            mediaRenderPlan("image", "image/jpeg", "x.bin")
        )
        assertEquals(
            MediaRenderPlan.VIDEO,
            mediaRenderPlan("file", "application/octet-stream", "a.mp4")
        )
        assertEquals(
            MediaRenderPlan.TEXT,
            mediaRenderPlan("file", "application/octet-stream", "a.md")
        )
        assertEquals(
            MediaRenderPlan.FILE,
            mediaRenderPlan("file", "application/zip", "a.zip")
        )
        // Kind/mime omitted entirely still parses.
        val bare = parseMediaMeta(
            JSONObject(
                "{\"id\":\"m2\",\"name\":\"foto.png\"," +
                    "\"size\":10,\"sha256\":\"" +
                    "c".repeat(64) + "\"}"
            )
        )
        assertEquals("file", bare?.kind)
        assertEquals(
            MediaRenderPlan.IMAGE,
            mediaRenderPlan(bare!!.kind, bare.mime, bare.name)
        )
    }

    @Test
    fun `observer role toggles only agent and observer`() {
        assertEquals("observer", toggledMemberRole("agent"))
        assertEquals("agent", toggledMemberRole("observer"))
        assertNull(toggledMemberRole("owner"))
        assertNull(toggledMemberRole(""))
        assertNull(toggledMemberRole("unknown"))
    }

    @Test
    fun `remove member guard protects owner and active roles`() {
        // Anggota bernama saja: konfirmasi biasa.
        for (name in listOf("Mawar", "Anton", "Juna", "Sulis")) {
            assertEquals("plain", memberRemoveGuard(name, "agent"))
            assertFalse(isDramaRoleMemberName(name))
        }
        // Peran drama aktif: wajib ketik nama persis.
        for (name in DRAMA_ROLE_MEMBER_NAMES) {
            assertEquals("typed", memberRemoveGuard(name, "agent"))
            assertTrue(isDramaRoleMemberName(name))
        }
        assertEquals(
            "typed",
            memberRemoveGuard("Mawar", "agent", assignedRole = true)
        )
        // Owner, diri sendiri, sudah revoked: tidak bisa.
        assertEquals("blocked", memberRemoveGuard("Boz", "owner"))
        assertEquals(
            "blocked",
            memberRemoveGuard("Mawar", "agent", isSelf = true)
        )
        assertEquals(
            "blocked",
            memberRemoveGuard("Mawar", "agent", revoked = true)
        )
    }

    @Test
    fun `invite file names and contents`() {
        assertEquals("invite-Sari.txt", inviteFileName("Sari", "txt"))
        assertEquals("invite-bot-1.env", inviteFileName("bot-1", ".env"))
        assertEquals(
            "invite-member.txt", inviteFileName("///", "exe")
        )
        val link = "musedeck://room?room=r&name=Sari&token=rc_x"
        val txt = inviteTxtContent("Sari", "Tim A", link, true)
        assertTrue(txt.contains("Sari"))
        assertTrue(txt.contains(link))
        assertTrue(txt.contains("RAHASIA"))
        val env = inviteEnvContent(link)
        assertTrue(env.contains("ROOM_INVITE='$link'"))
    }

    @Test
    fun `chat export whitelists fields and round-trips`() {
        val members = org.json.JSONArray(
            "[{\"name\":\"Budi\",\"role\":\"owner\"," +
                "\"token\":\"rc_secret\"},{\"name\":\"Sari\"," +
                "\"role\":\"observer\"}]"
        )
        val messages = listOf(
            JSONObject(
                "{\"id\":7,\"from\":\"Sari\",\"body\":\"halo\"," +
                    "\"created_at\":\"2026-12-22T10:00:00Z\"," +
                    "\"reply_to\":0,\"token\":\"rc_secret\"}"
            ),
            JSONObject(
                "{\"id\":8,\"from\":\"Budi\",\"body\":\"\"," +
                    "\"created_at\":\"2026-12-22T10:01:00Z\"," +
                    "\"media\":{\"id\":\"m1\",\"kind\":\"file\"," +
                    "\"mime\":\"application/octet-stream\"," +
                    "\"name\":\"shot.png\",\"size\":99," +
                    "\"sha256\":\"" + "d".repeat(64) + "\"}}"
            )
        )
        val json = buildRoomExportJson(
            "tim-a-x", "Tim A", "parallel",
            "2026-12-23T00:00:00Z", members, null, messages
        )
        // No credential material may enter an export file.
        assertFalse(json.contains("rc_secret"))
        assertFalse(json.contains("anon"))
        val back = parseRoomExport(json)
        assertEquals("tim-a-x", back?.slug)
        assertEquals(2, back?.messages?.size)
        assertEquals("halo", back?.messages?.get(0)?.body)
        assertEquals("shot.png", back?.messages?.get(1)?.mediaName)
        assertNull(parseRoomExport("bukan json"))
        assertNull(parseRoomExport("{\"format\":\"lain\"}"))
        assertNull(parseRoomExport(""))
        val body = importMessageBody(back!!.messages[1], true)
        assertTrue(body.contains("[Impor] Budi"))
        assertTrue(body.contains("shot.png"))
        assertTrue(body.contains("tidak ikut terimpor"))
        // Deterministic: re-import dedupes on the server.
        assertEquals(
            importClientId("tim-a-x", back.messages[0]),
            importClientId("tim-a-x", back.messages[0])
        )
        assertTrue(
            importClientId("tim-a-x", back.messages[0])
                .startsWith("import-")
        )
    }

    @Test
    fun `export json is desktop-compatible and md round-trips`() {
        val messages = listOf(
            JSONObject(
                "{\"id\":7,\"from\":\"Sari\"," +
                    "\"body\":\"halo\\n\\n**Penting** · bukan pengirim\"," +
                    "\"created_at\":\"2026-12-22T10:00:00Z\"}"
            ),
            JSONObject(
                "{\"id\":8,\"from\":\"Budi\",\"body\":\"\"," +
                    "\"created_at\":\"2026-12-22T10:01:00Z\"," +
                    "\"media\":{\"id\":\"m1\",\"kind\":\"file\"," +
                    "\"mime\":\"application/octet-stream\"," +
                    "\"name\":\"shot.png\",\"size\":99," +
                    "\"sha256\":\"" + "d".repeat(64) + "\"}}"
            )
        )
        val json = buildRoomExportJson(
            "tim-a-x", "Tim A", "parallel",
            "2026-12-23T00:00:00Z", null, null, messages
        )
        // Desktop parseChatImport requires this exact envelope.
        val root = JSONObject(json)
        assertEquals("muse-deck", root.optString("app"))
        assertEquals("roomchat-export", root.optString("kind"))
        assertEquals(1, root.optInt("version"))
        assertEquals("Tim A", root.optString("room"))
        assertEquals("tim-a-x", parseRoomExport(json)?.slug)

        // Desktop-shaped JSON (room as string) imports on Android.
        val desktop = "{\"app\":\"muse-deck\"," +
            "\"kind\":\"roomchat-export\",\"version\":1," +
            "\"room\":\"Tim Desktop\",\"messages\":[" +
            "{\"id\":1,\"from\":\"Dre\",\"body\":\"hai\"," +
            "\"created_at\":\"2026-12-23T00:00:00Z\"," +
            "\"media\":null}]}"
        assertEquals("Tim Desktop", parseRoomExport(desktop)?.title)
        assertEquals("hai", parseRoomExport(desktop)?.messages?.get(0)?.body)

        // Legacy Android envelope still imports.
        val legacy = "{\"format\":\"musedeck-roomchat-export\"," +
            "\"version\":1,\"room\":{\"slug\":\"lama-x\"," +
            "\"title\":\"Lama\"},\"messages\":[" +
            "{\"id\":1,\"from\":\"Dre\",\"body\":\"hai\"}]}"
        assertEquals("lama-x", parseRoomExport(legacy)?.slug)

        // Markdown v2 round-trips body verbatim (desktop format).
        val md = buildRoomExportMarkdown(
            "Tim A", "2026-12-23T00:00:00Z", messages
        )
        assertTrue(md.contains("muse-deck roomchat chat-export v2"))
        val back = parseRoomExport(md)
        assertEquals("Tim A", back?.title)
        assertEquals(2, back?.messages?.size)
        assertEquals(
            "halo\n\n**Penting** · bukan pengirim",
            back?.messages?.get(0)?.body
        )
        assertEquals("shot.png", back?.messages?.get(1)?.mediaName)

        // Desktop markdown v1 imports too (CRLF included).
        val v1 = "# Tim\r\n\r\n" +
            "<!-- muse-deck roomchat-export v1 · t -->\r\n\r\n" +
            "**Dre** · 2026-12-23T00:00:00Z\r\nisi pesan\r\n"
        assertEquals("isi pesan", parseRoomExport(v1)?.messages?.get(0)?.body)

        // Empty export is a valid empty export, not "not an export";
        // foreign files stay rejected.
        val empty = buildRoomExportJson(
            "tim-a-x", "Tim A", "parallel",
            "2026-12-23T00:00:00Z", null, null, emptyList()
        )
        assertEquals(0, parseRoomExport(empty)?.messages?.size)
        assertNull(parseRoomExport("{\"kind\":\"lain\",\"messages\":[]}"))
        assertNull(parseRoomExport("# Catatan\n\nhalo dunia"))
    }

    @Test
    fun `both setup mode replaces stale fast saver, old invite intact`() {
        val plain = buildInviteLink(
            "tim-a-x", "Sari", "rc_tok",
            "https://abcd.supabase.co", "sb_publishable_x", "Tim A"
        )
        // Plain invite carries no mode (old invites keep working).
        assertFalse(plain.contains("mode="))
        val both = inviteLinkWithMode(plain, "both")
        assertTrue(both.endsWith("&mode=both"))
        assertEquals("tim-a-x", parseInviteLink(both)?.room)
        // A stale mode is replaced, never duplicated or kept.
        val stale = inviteLinkWithMode(
            plain + "&mode=saver", "both"
        )
        assertTrue(stale.endsWith("&mode=both"))
        assertFalse(stale.contains("saver"))
        val staleFirst = inviteLinkWithMode(
            "musedeck://room?mode=fast&room=tim-a-x&token=rc_tok",
            "both"
        )
        assertFalse(staleFirst.contains("fast"))
        assertEquals("tim-a-x", parseInviteLink(staleFirst)?.room)
        // Old fast/saver invites still parse (mode ignored).
        assertEquals(
            "tim-a-x",
            parseInviteLink(plain + "&mode=fast")?.room
        )
    }

    @Test
    fun `import dedupe occurrence preview cap and truncation`() {
        val msg = RoomExportMessage(
            id = 0L, from = "Sari", body = "halo",
            createdAt = "2026-12-23T00:00:00Z", replyTo = 0L,
            mediaName = ""
        )
        // Same message + occurrence dedupes; identical legit
        // duplicates (occurrence 1) stay distinct.
        assertEquals(
            importClientId("tim-a-x", msg, 0),
            importClientId("tim-a-x", msg)
        )
        assertFalse(
            importClientId("tim-a-x", msg, 0) ==
                importClientId("tim-a-x", msg, 1)
        )
        val preview = roomImportPreview(
            listOf(
                msg,
                msg.copy(body = "", mediaName = "foto.png"),
                msg.copy(from = "Budi", body = "siap"),
                msg.copy(body = "keempat")
            ),
            indonesian = true
        )
        assertTrue(preview.startsWith("Pratinjau:"))
        assertTrue(preview.contains("Sari: halo"))
        assertTrue(preview.contains("foto.png"))
        assertTrue(preview.contains("1 pesan lain"))
        assertTrue(
            roomImportPreview(listOf(msg), false)
                .startsWith("Preview:")
        )

        // Markdown v2 parity with desktop: quote line, id,
        // reply_to and media meta round-trip; the quote/media
        // labels do not leak into the imported body.
        val md = buildRoomExportMarkdown(
            "Tim", "2026-12-23T00:00:00Z",
            listOf(
                JSONObject(
                    "{\"id\":1,\"from\":\"Sari\"," +
                        "\"body\":\"pertanyaan awal\"," +
                        "\"created_at\":\"2026-12-23T00:00:00Z\"}"
                ),
                JSONObject(
                    "{\"id\":2,\"from\":\"Budi\",\"body\":\"jawaban\"," +
                        "\"created_at\":\"2026-12-23T00:01:00Z\"," +
                        "\"reply_to\":1,\"media\":{\"name\":\"foto.png\"," +
                        "\"kind\":\"image\",\"mime\":\"image/png\"," +
                        "\"size\":2048}}"
                )
            )
        )
        assertTrue(md.contains("> ↩ Sari: pertanyaan awal"))
        val roundTrip = parseRoomExport(md)
        assertEquals(2, roundTrip?.messages?.size)
        val second = roundTrip!!.messages[1]
        assertEquals(2L, second.id)
        assertEquals(1L, second.replyTo)
        assertEquals("jawaban", second.body)
        assertEquals("foto.png", second.mediaName)
        assertEquals("image/png", second.mediaMime)
        assertEquals(2048L, second.mediaSize)
        val imported = importMessageBody(second, indonesian = true)
        assertTrue(imported.contains("balasan untuk pesan #1"))
        assertTrue(imported.contains("foto.png (image/png"))

        // Over-cap file: stored list capped, total counted.
        val sb = StringBuilder(
            "{\"app\":\"muse-deck\",\"kind\":\"roomchat-export\"," +
                "\"version\":1,\"room\":\"Tim\",\"messages\":["
        )
        for (i in 0..ROOM_EXPORT_MAX_MESSAGES) {
            if (i > 0) sb.append(',')
            sb.append(
                "{\"id\":$i,\"from\":\"Sari\",\"body\":\"m$i\"}"
            )
        }
        sb.append("]}")
        val capped = parseRoomExport(sb.toString())
        assertEquals(
            ROOM_EXPORT_MAX_MESSAGES, capped?.messages?.size
        )
        assertEquals(
            ROOM_EXPORT_MAX_MESSAGES + 1, capped?.totalMessages
        )
        assertTrue(capped?.truncated == true)

        // Over-long body is flagged, not silently cut.
        val long = "{\"app\":\"muse-deck\"," +
            "\"kind\":\"roomchat-export\",\"version\":1," +
            "\"room\":\"Tim\",\"messages\":[{\"id\":1," +
            "\"from\":\"Sari\",\"body\":\"" +
            "x".repeat(9000) + "\"}]}"
        val parsedLong = parseRoomExport(long)
        assertEquals(8000, parsedLong?.messages?.get(0)?.body?.length)
        assertTrue(
            parsedLong?.messages?.get(0)?.bodyTruncated == true
        )
    }
}

class AiActivationTest {
    @org.junit.Test
    fun activatedStaysActiveWhenOffline() {
        // Regression: Manager activated + replied, then user
        // left and re-entered the room while the agent was
        // offline; UI must not say "belum aktif" again.
        org.junit.Assert.assertEquals(
            AiActivation.ACTIVE_OFFLINE,
            aiActivationStatus(
                assigned = true, memberExists = true,
                presence = MemberPresence.OFFLINE,
                persistedActivated = true, hasReplied = true
            )
        )
        org.junit.Assert.assertEquals(
            AiActivation.ACTIVE_OFFLINE,
            aiActivationStatus(
                assigned = true, memberExists = true,
                presence = MemberPresence.OFFLINE,
                persistedActivated = false, hasReplied = true
            )
        )
    }

    @org.junit.Test
    fun neverActivatedStates() {
        org.junit.Assert.assertEquals(
            AiActivation.NOT_ACTIVATED,
            aiActivationStatus(true, false, null, false, false)
        )
        org.junit.Assert.assertEquals(
            AiActivation.MEMBER_NO_SETUP,
            aiActivationStatus(
                true, true, MemberPresence.OFFLINE, false, false
            )
        )
        org.junit.Assert.assertEquals(
            AiActivation.ACTIVE_READY,
            aiActivationStatus(
                true, true, MemberPresence.READY, false, false
            )
        )
    }

    // drama18: default tunnel, backup/invite Supabase lama wajib
    // ditanyakan, pengalihan mempertahankan token.
    @org.junit.Test
    fun roomServerKindAndLabel() {
        org.junit.Assert.assertEquals(
            RoomServerKind.LOKAL, roomServerKind(PC_LOCAL_ROOM_URL)
        )
        org.junit.Assert.assertEquals(
            RoomServerKind.TUNNEL, roomServerKind(TUNNEL_ROOM_URL)
        )
        org.junit.Assert.assertEquals(
            RoomServerKind.SUPABASE,
            roomServerKind("https://abcd.supabase.co")
        )
        org.junit.Assert.assertEquals(
            RoomServerKind.KUSTOM,
            roomServerKind("https://room.example.com")
        )
        org.junit.Assert.assertEquals(
            RoomServerKind.KOSONG, roomServerKind("")
        )
        org.junit.Assert.assertTrue(
            roomServerLabel("https://abcd.supabase.co")
                .contains("Supabase lama")
        )
        org.junit.Assert.assertTrue(
            roomServerLabel(TUNNEL_ROOM_URL).contains("Tunnel")
        )
        org.junit.Assert.assertFalse(
            isSupabaseRoomUrl("https://supabase.co.evil.example")
        )
    }

    @org.junit.Test
    fun importedServerChoice() {
        org.junit.Assert.assertTrue(
            roomUrlsNeedServerChoice(
                listOf(TUNNEL_ROOM_URL, "https://abcd.supabase.co")
            )
        )
        org.junit.Assert.assertFalse(
            roomUrlsNeedServerChoice(
                listOf(PC_LOCAL_ROOM_URL, TUNNEL_ROOM_URL, "")
            )
        )
        // Pilihan lokal: Supabase dialihkan ke tunnel.
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            resolveImportedRoomServer(
                "https://abcd.supabase.co", "sb_x", useLocal = true
            )
        )
        // Tetap Supabase: apa adanya.
        org.junit.Assert.assertEquals(
            "https://abcd.supabase.co" to "sb_x",
            resolveImportedRoomServer(
                "https://abcd.supabase.co", "sb_x", useLocal = false
            )
        )
        // Sudah tunnel: apa adanya apa pun pilihannya.
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            resolveImportedRoomServer(
                TUNNEL_ROOM_URL, LOCAL_ROOM_ANON, useLocal = false
            )
        )
        // Kosong: default tunnel.
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            resolveImportedRoomServer("", "", useLocal = true)
        )
        // Backup ekspor dari VPS beralamat lokal: di HP selalu
        // dialihkan ke tunnel, apa pun pilihannya.
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            resolveImportedRoomServer(
                PC_LOCAL_ROOM_URL, LOCAL_ROOM_ANON, useLocal = true
            )
        )
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            resolveImportedRoomServer(
                "http://localhost:8787", LOCAL_ROOM_ANON,
                useLocal = false
            )
        )
    }

    @org.junit.Test
    fun retargetInviteKeepsToken() {
        val old = buildInviteLink(
            "tim-1", "Manager", "tok-uji",
            "https://abcd.supabase.co", "sb_x", "Tim"
        ) + "&mode=both"
        val moved = retargetInviteLink(
            old, TUNNEL_ROOM_URL, LOCAL_ROOM_ANON
        )
        val parsed = parseInviteLink(moved)
        org.junit.Assert.assertNotNull(parsed)
        org.junit.Assert.assertEquals("tok-uji", parsed!!.token)
        org.junit.Assert.assertEquals("tim-1", parsed.room)
        org.junit.Assert.assertEquals(TUNNEL_ROOM_URL, parsed.url)
        org.junit.Assert.assertEquals(LOCAL_ROOM_ANON, parsed.anon)
        org.junit.Assert.assertTrue(moved.contains("mode=both"))
        org.junit.Assert.assertEquals(
            "bukan link",
            retargetInviteLink("bukan link", TUNNEL_ROOM_URL, "lokal")
        )
    }

    @org.junit.Test
    fun inviteNeverCarriesLoopback() {
        // Poller agen berjalan di luar VPS: undangan 127.0.0.1
        // tidak akan pernah dibalas, wajib jadi tunnel.
        val link = buildInviteLink(
            "tim-1", "Manager", "tok-uji",
            PC_LOCAL_ROOM_URL, LOCAL_ROOM_ANON, "Tim"
        )
        val parsed = parseInviteLink(link)
        org.junit.Assert.assertNotNull(parsed)
        org.junit.Assert.assertEquals(TUNNEL_ROOM_URL, parsed!!.url)
        org.junit.Assert.assertEquals(LOCAL_ROOM_ANON, parsed.anon)
        org.junit.Assert.assertEquals(
            TUNNEL_ROOM_URL to LOCAL_ROOM_ANON,
            agentInviteServer(PC_LOCAL_ROOM_URL, "lokal")
        )
        org.junit.Assert.assertEquals(
            "https://abcd.supabase.co" to "sb_x",
            agentInviteServer("https://abcd.supabase.co", "sb_x")
        )
    }
}
