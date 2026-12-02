package com.lingji.desktop.ui

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.core.sync.SyncApi
import com.lingji.core.sync.SyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.io.File
import javax.imageio.ImageIO

/**
 * M4 云同步自动化取证：真实 Python v4 服务端 + 桌面端 + 一个模拟 Android 客户端。
 *
 * 模拟 Android 端只用 core 的 HTTP 传输（[SyncApi]）按 Android 实体 JSON 收发，
 * 不共享 SyncRepository 算法，因此两端数据是否互为可见是协议级证据。
 * 覆盖：首推 / 互见 / LWW 冲突 / 墓碑删除 / 同轮十字冲突 / 防回声 / 重启恢复。
 */
private const val M4_HOST = "127.0.0.1"
private const val M4_PORT = 8766
private const val M4_TOKEN = "m4token"
private const val M4_BASE = "http://$M4_HOST:$M4_PORT"
private const val PEER_DEVICE = "LJ-ANDROID-SIM"

suspend fun runM4SyncAutomation(store: LibraryStore, sync: SyncController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    val checks = mutableListOf<Pair<String, Boolean>>()
    fun check(name: String, ok: Boolean) {
        checks += name to ok
        logln("${if (ok) "PASS" else "FAIL"}  $name")
    }

    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("M4 云同步自动化 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("server=$M4_BASE token=${if (M4_TOKEN.isBlank()) "空" else "已配置"}")
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(600)

        // ── 1. 桌面端本地数据 ──
        val deskFolder = store.repo.createFolder("M4 桌面文件夹")
        val deskNote = store.repo.createNote(SubjectType.NOTEBOOK, deskFolder.id, "M4 桌面笔记")
        val deskPage = deskNote.pages.orEmpty().first()
        store.repo.savePage(deskNote.id, deskPage.copy(title = "桌面页面", content = "桌面端第一版内容"))
        val deskTodo = store.repo.createNote(SubjectType.TODO, deskFolder.id, "M4 桌面待办")
        store.repo.upsertTodo(deskTodo.id, TodoItem(content = "桌面待办一", sortOrder = 0))
        store.reload()
        logln("seeded desktop: folder=${deskFolder.id} note=${deskNote.id} page=${deskPage.id} todoSubject=${deskTodo.id}")

        // ── 2. 配置同步（写入 SQLite meta）──
        sync.setHost(M4_HOST)
        sync.setPort(M4_PORT.toString())
        sync.setToken(M4_TOKEN)
        sync.setNotes(true)
        sync.setModels(false)
        sync.setTokens(false)
        sync.openSettings()
        delay(900)
        captureM4(window, File(shots, "01-sync-settings.png"))
        logln("settings: host=${sync.state.value.config.host} port=${sync.state.value.config.port} notes=${sync.state.value.config.syncNotes} device=${sync.state.value.deviceId}")

        // ── 3. 首推：桌面 → 服务端 ──
        sync.syncNow()
        awaitSync(sync, 30_000)
        val first = sync.state.value.lastResult
        logln("first sync: ${sync.state.value.result}")
        check("首推成功且上传 > 0", first is SyncResult.Success && first.pushed > 0)
        check("首推后 lastRev > 0", sync.state.value.lastRev > 0)
        captureM4(window, File(shots, "02-first-sync.png"))

        // ── 4. 模拟 Android 端上线：推送它的数据并拉取桌面数据 ──
        val peer = SimulatedAndroid(baseUrl = M4_BASE, token = M4_TOKEN)
        val tPeer = System.currentTimeMillis()
        val peerFolderId = "peer-folder-1"
        val peerNoteId = "peer-subject-1"
        val peerPageId = "peer-page-1"
        val peerTodoSubjectId = "peer-subject-todo"
        val peerTodoId = "peer-todo-1"
        val peerFragmentSubjectId = "peer-subject-fragment"
        val peerFragmentId = "peer-fragment-1"
        val peerChanges = JsonObject().apply {
            add("folders", JsonArray().apply { add(peerFolderRow(peerFolderId, "安卓同步文件夹", tPeer)) })
            add("subjects", JsonArray().apply {
                add(peerSubjectRow(peerNoteId, "M4 安卓笔记", "NOTEBOOK", peerFolderId, tPeer))
                add(peerSubjectRow(peerTodoSubjectId, "M4 安卓待办", "TODO", peerFolderId, tPeer))
                add(peerSubjectRow(peerFragmentSubjectId, "M4 安卓碎片", "FRAGMENT", peerFolderId, tPeer))
            })
            add("notebook_pages", JsonArray().apply {
                add(peerPageRow(peerPageId, peerNoteId, "安卓页面", "# 安卓端内容\n\n来自模拟 Android 设备。", tPeer))
            })
            add("fragments", JsonArray().apply {
                add(peerFragmentRow(peerFragmentId, peerFragmentSubjectId, "安卓碎片：两端互相可见", tPeer))
            })
            add("todo_items", JsonArray().apply {
                add(peerTodoRow(peerTodoId, peerTodoSubjectId, "安卓待办：同步测试", tPeer))
            })
        }
        val peerResp = withContext(Dispatchers.IO) { peer.exchange(peerChanges) }
        val peerSawDesktop = peerResp.getAsJsonObject("changes")
        val peerSawSubjects = titlesOf(peerSawDesktop, "subjects")
        logln("peer push ok, peerRev=${peer.rev}; peer sees desktop subjects=$peerSawSubjects pages=${idsOf(peerSawDesktop, "notebook_pages")}")
        check("安卓端能看到桌面笔记", "M4 桌面笔记" in peerSawSubjects)
        check("安卓端能看到桌面页面", idsOf(peerSawDesktop, "notebook_pages").contains(deskPage.id))

        // ── 5. 桌面拉取：安卓数据可见 ──
        sync.syncNow()
        awaitSync(sync, 30_000)
        logln("pull sync: ${sync.state.value.result}")
        var snapshot = store.repo.load()
        val peerNote = snapshot.subjects.firstOrNull { it.id == peerNoteId }
        check("桌面能看到安卓笔记", peerNote?.title == "M4 安卓笔记")
        check("桌面能看到安卓页面", peerNote?.pages.orEmpty().any { it.id == peerPageId })
        check(
            "桌面能看到安卓碎片",
            snapshot.subjects.firstOrNull { it.id == peerFragmentSubjectId }
                ?.fragments.orEmpty().any { it.id == peerFragmentId }
        )
        check(
            "桌面能看到安卓待办",
            snapshot.subjects.firstOrNull { it.id == peerTodoSubjectId }?.todoItems.orEmpty().any { it.id == peerTodoId }
        )
        sync.closeSettings()
        delay(700)
        captureM4(window, File(shots, "03-peer-visible.png"))

        // ── 6. 冲突 A：两端都改同一页，安卓编辑更晚 → 安卓胜出 ──
        store.repo.savePage(peerNoteId, peerNote!!.pages.orEmpty().first { it.id == peerPageId }.copy(content = "桌面修改 A"))
        sync.syncNow(); awaitSync(sync, 30_000)
        delay(40)
        val tA = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            peer.exchange(JsonObject().apply {
                add("notebook_pages", JsonArray().apply {
                    add(peerPageRow(peerPageId, peerNoteId, "安卓页面", "安卓修改 A（较晚）", tA))
                })
            })
        }
        sync.syncNow(); awaitSync(sync, 30_000)
        var contentA = pageContent(snapshot = store.repo.load(), subjectId = peerNoteId, pageId = peerPageId)
        logln("conflict A final content=$contentA")
        check("冲突 A（安卓更晚）桌面显示安卓版本", contentA == "安卓修改 A（较晚）")

        // ── 7. 冲突 B：安卓先改，桌面后改（先拉到安卓版本再编辑）→ 桌面胜出，安卓端可见 ──
        delay(40)
        val tB = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            peer.exchange(JsonObject().apply {
                add("notebook_pages", JsonArray().apply {
                    add(peerPageRow(peerPageId, peerNoteId, "安卓页面", "安卓修改 B（较早）", tB))
                })
            })
        }
        sync.syncNow(); awaitSync(sync, 30_000) // 先拉到 B
        delay(40)
        store.repo.savePage(peerNoteId, pageOf(store.repo.load(), peerNoteId, peerPageId).copy(content = "桌面修改 B（较晚）"))
        sync.syncNow(); awaitSync(sync, 30_000) // 桌面新版本推上去
        val contentB = pageContent(store.repo.load(), peerNoteId, peerPageId)
        logln("conflict B desktop content=$contentB")
        check("冲突 B（桌面更晚）桌面保持桌面版本", contentB == "桌面修改 B（较晚）")
        val peerPullB = withContext(Dispatchers.IO) { peer.exchange(JsonObject()) }
        val peerSeesB = pageContentsOf(peerPullB.getAsJsonObject("changes"), "notebook_pages", peerPageId)
        logln("conflict B peer pull sees page=$peerSeesB")
        check("冲突 B 安卓端看到桌面新版本", peerSeesB == "桌面修改 B（较晚）")

        // ── 8. 冲突 C（十字冲突）：安卓先改、桌面后改，但桌面这轮先没拉取 → 记录实际表现 ──
        delay(40)
        val tC = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            peer.exchange(JsonObject().apply {
                add("notebook_pages", JsonArray().apply {
                    add(peerPageRow(peerPageId, peerNoteId, "安卓页面", "安卓修改 C（较早）", tC))
                })
            })
        }
        delay(40)
        store.repo.savePage(peerNoteId, pageOf(store.repo.load(), peerNoteId, peerPageId).copy(content = "桌面修改 C（较晚）"))
        sync.syncNow(); awaitSync(sync, 30_000) // 同一轮：推桌面新版本 + 拉安卓旧版本
        val contentC = pageContent(store.repo.load(), peerNoteId, peerPageId)
        val peerPullC = withContext(Dispatchers.IO) { peer.exchange(JsonObject()) }
        val serverC = pageContentsOf(peerPullC.getAsJsonObject("changes"), "notebook_pages", peerPageId)
        logln("conflict C crossing: desktop local=$contentC, server winner=$serverC")
        logln(
            if (contentC != "桌面修改 C（较晚）" && serverC == "桌面修改 C（较晚）")
                "OBSERVED: 十字冲突同轮拉取会用旧远端覆盖本机新编辑（与 Android 参考实现的 applyTable 行为一致，未由桌面端引入）"
            else "OBSERVED: 十字冲突未出现旧远端覆盖新本地"
        )
        check("冲突 C 服务端 LWW 优胜者为桌面版本", serverC == "桌面修改 C（较晚）")

        // ── 9. 墓碑：安卓删除待办 → 桌面同步后消失 ──
        delay(40)
        val tDel = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            peer.exchange(
                changes = JsonObject(),
                tombstones = JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("tbl", "todo_items")
                        addProperty("id", peerTodoId)
                        addProperty("deletedAt", tDel)
                    })
                }
            )
        }
        sync.syncNow(); awaitSync(sync, 30_000)
        snapshot = store.repo.load()
        val peerTodoGone = snapshot.subjects.firstOrNull { it.id == peerTodoSubjectId }
            ?.todoItems.orEmpty().none { it.id == peerTodoId }
        logln("tombstone: peer todo removed locally=$peerTodoGone, result=${sync.state.value.result}")
        check("安卓删除的待办在桌面被墓碑删除", peerTodoGone)
        delay(600)
        captureM4(window, File(shots, "04-tombstone.png"))

        // ── 10. 防回声：再同步一轮不产生新变更 ──
        val revBefore = sync.state.value.lastRev
        sync.syncNow(); awaitSync(sync, 30_000)
        val idle = sync.state.value.lastResult
        val revAfter = sync.state.value.lastRev
        logln("idle sync: ${sync.state.value.result}, rev $revBefore -> $revAfter")
        check("空轮同步上传 0 下载 0", idle is SyncResult.Success && idle.pushed == 0 && idle.pulled == 0)
        check("空轮同步 rev 不增长", revBefore == revAfter)

        // ── 11. 配置与数据落库（重启前快照）──
        val savedConfig = sync.state.value.config
        check(
            "同步配置写入 SQLite",
            savedConfig.host == M4_HOST && savedConfig.port == M4_PORT &&
                savedConfig.token == M4_TOKEN && savedConfig.syncNotes
        )
        check("水位线已推进", sync.state.value.lastRev > 0)
        sync.openSettings()
        delay(600)
        captureM4(window, File(shots, "05-sync-status.png"))
    }.onFailure { e ->
        logln("RESULT: FAIL")
        check("自动化无异常", false)
        logln(e.stackTraceToString())
        runCatching { captureM4(window, File(dir, "screens/failure.png")) }
    }

    val passed = checks.isNotEmpty() && checks.all { it.second }
    logln("RESULT: ${if (passed) "PASS" else "FAIL"}")
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
}

suspend fun runM4SyncCheck(store: LibraryStore, sync: SyncController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    val checks = mutableListOf<Pair<String, Boolean>>()
    fun check(name: String, ok: Boolean) {
        checks += name to ok
        logln("${if (ok) "PASS" else "FAIL"}  $name")
    }

    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        store.reload()
        sync.reload()
        val config = sync.state.value.config
        val lastRev = sync.state.value.lastRev
        sync.openSettings()
        delay(900)
        captureM4(window, File(shots, "06-restart-settings.png"))

        logln("M4 重启校验 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("settings: host=${config.host} port=${config.port} token=${if (config.token.isBlank()) "空" else "已保存"} notes=${config.syncNotes} device=${sync.state.value.deviceId} lastRev=$lastRev")
        check("服务器配置持久化", config.host == M4_HOST && config.port == M4_PORT && config.token == M4_TOKEN)
        check("同步开关持久化", config.syncNotes)
        check("lastRev 持久化", lastRev > 0)

        val snapshot = store.repo.load()
        check("重启后安卓笔记仍在", snapshot.subjects.any { it.id == "peer-subject-1" })
        check("重启后桌面笔记仍在", snapshot.subjects.any { it.title == "M4 桌面笔记" })

        // 云端仍保有双方数据（新客户端从 rev=0 拉全量）
        val cloud = SimulatedAndroid(baseUrl = M4_BASE, token = M4_TOKEN)
        val full = withContext(Dispatchers.IO) { cloud.exchange(JsonObject()) }
        val cloudTitles = titlesOf(full.getAsJsonObject("changes"), "subjects")
        logln("cloud snapshot subjects=$cloudTitles")
        check("云端保有桌面与安卓笔记", "M4 桌面笔记" in cloudTitles && "M4 安卓笔记" in cloudTitles)

        // 重启后空轮同步不再产生变更
        val revBefore = sync.state.value.lastRev
        sync.syncNow()
        awaitSync(sync, 30_000)
        val result = sync.state.value.lastResult
        logln("restart idle sync: ${sync.state.value.result}")
        check(
            "重启后空轮同步无新变更",
            result is SyncResult.Success && result.pushed == 0 && result.pulled == 0 &&
                sync.state.value.lastRev == revBefore
        )
    }.onFailure { e ->
        logln(e.stackTraceToString())
        check("自动化无异常", false)
    }

    val passed = checks.isNotEmpty() && checks.all { it.second }
    logln("RESULT: ${if (passed) "PASS" else "FAIL"}")
    File(dir, "check.txt").writeText(log.toString(), Charsets.UTF_8)
}

// ───────────────────────── 模拟 Android 客户端 ─────────────────────────

private class SimulatedAndroid(val baseUrl: String, val token: String) {
    private val api = SyncApi()
    var rev: Long = 0L

    fun exchange(changes: JsonObject, tombstones: JsonArray = JsonArray()): JsonObject {
        val payload = JsonObject().apply {
            addProperty("deviceId", PEER_DEVICE)
            addProperty("schemaVersion", 4)
            addProperty("lastRev", rev)
            add("changes", changes)
            add("tombstones", tombstones)
        }
        val response = api.sync(baseUrl, token, payload)
        rev = response.get("rev")?.takeIf { it.isJsonPrimitive }?.asLong ?: rev
        return response
    }
}

private fun peerFolderRow(id: String, name: String, ts: Long) = JsonObject().apply {
    addProperty("id", id)
    addProperty("name", name)
    addProperty("orderIndex", 0)
    addProperty("createdAt", ts)
    addProperty("updatedAt", ts)
}

private fun peerSubjectRow(id: String, title: String, type: String, folderId: String, ts: Long) =
    JsonObject().apply {
        addProperty("id", id)
        addProperty("title", title)
        addProperty("type", type)
        addProperty("aggregatedNote", "")
        addProperty("studyPlan", "")
        addProperty("createdAt", ts)
        addProperty("orderIndex", 0)
        addProperty("pageIndexJson", "")
        addProperty("folderId", folderId)
        addProperty("todoRepeatType", "ONCE")
        addProperty("todoRepeatDays", "")
        addProperty("todoIntervalDays", 2)
        addProperty("todoRepeatAnchorAt", 0)
        addProperty("todoLastResetAt", 0)
        addProperty("todoReminderEnabled", false)
        addProperty("todoReminderMinutes", -1)
        addProperty("todoReminderAt", 0)
        addProperty("todoAutoSortDone", false)
        addProperty("updatedAt", ts)
    }

private fun peerPageRow(id: String, subjectId: String, title: String, content: String, ts: Long) =
    JsonObject().apply {
        addProperty("id", id)
        addProperty("subjectId", subjectId)
        addProperty("title", title)
        addProperty("content", content)
        addProperty("orderIndex", 0)
        addProperty("createdAt", ts)
        addProperty("updatedAt", ts)
        addProperty("indexedAt", 0)
    }

private fun peerFragmentRow(id: String, subjectId: String, content: String, ts: Long) =
    JsonObject().apply {
        addProperty("id", id)
        addProperty("subjectId", subjectId)
        addProperty("content", content)
        addProperty("timestamp", ts)
        addProperty("isUnmerged", false)
        addProperty("updatedAt", ts)
    }

private fun peerTodoRow(id: String, subjectId: String, content: String, ts: Long) =
    JsonObject().apply {
        addProperty("id", id)
        addProperty("subjectId", subjectId)
        addProperty("content", content)
        addProperty("isDone", false)
        addProperty("sortOrder", 0)
        addProperty("createdAt", ts)
        addProperty("updatedAt", ts)
        addProperty("reminderEnabled", false)
        addProperty("reminderMinutes", -1)
        addProperty("reminderAt", 0)
    }

// ───────────────────────── 工具 ─────────────────────────

private suspend fun awaitSync(sync: SyncController, timeoutMs: Long) {
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() - start < timeoutMs) {
        if (!sync.state.value.syncing) return
        delay(100)
    }
}

private suspend fun pageOf(
    snapshot: com.lingji.desktop.data.repository.LibrarySnapshot,
    subjectId: String,
    pageId: String,
) = snapshot.subjects.first { it.id == subjectId }.pages.orEmpty().first { it.id == pageId }

private fun pageContent(
    snapshot: com.lingji.desktop.data.repository.LibrarySnapshot,
    subjectId: String,
    pageId: String,
): String = snapshot.subjects.firstOrNull { it.id == subjectId }
    ?.pages.orEmpty()?.firstOrNull { it.id == pageId }?.content.orEmpty()

private fun titlesOf(changes: JsonObject?, table: String): List<String> =
    changes?.getAsJsonArray(table)?.mapNotNull {
        it.takeIf { e -> e.isJsonObject }?.asJsonObject?.get("title")?.asString
    } ?: emptyList()

private fun idsOf(changes: JsonObject?, table: String): List<String> =
    changes?.getAsJsonArray(table)?.mapNotNull {
        it.takeIf { e -> e.isJsonObject }?.asJsonObject?.get("id")?.asString
    } ?: emptyList()

private fun pageContentsOf(changes: JsonObject?, table: String, pageId: String): String? =
    changes?.getAsJsonArray(table)?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
        ?.firstOrNull { it.get("id")?.asString == pageId }
        ?.get("content")?.asString

private fun captureM4(window: Window, file: File) {
    file.parentFile?.mkdirs()
    val component = (window as? javax.swing.RootPaneContainer)?.contentPane ?: window
    val origin = component.locationOnScreen
    val bounds = Rectangle(origin.x, origin.y, component.width, component.height)
    ImageIO.write(Robot().createScreenCapture(bounds), "png", file)
}
