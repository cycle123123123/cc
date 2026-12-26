package com.jmreader.ui.library

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.FolderItem
import com.jmreader.data.model.HistoryPage
import com.jmreader.data.model.JmException

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPaginationTest {

    @Test
    fun `switching folder A to B to A rejects late folderList and Auth error from first A pager`() = runTest {
        val state = LibraryState().apply { folderId.value = "A" }
        val session = Any()
        var currentAccount: Any? = session
        var clock = 1_000L
        var authClears = 0
        val gateA1 = CompletableDeferred<FavoritePage>()
        var roundA = 0

        suspend fun fetch(page: Int, folderId: String): FavoritePage = when (folderId) {
            "A" -> {
                roundA += 1
                if (roundA == 1) {
                    gateA1.await()
                } else {
                    FavoritePage(
                        list = listOf(AlbumBrief(id = "a2-$page")),
                        folderList = listOf(FolderItem("A", "Folder A2")),
                        total = "1",
                    )
                }
            }
            "B" -> FavoritePage(
                list = listOf(AlbumBrief(id = "b-$page")),
                folderList = listOf(FolderItem("B", "Folder B")),
                total = "1",
            )
            else -> error("unexpected folder $folderId")
        }

        val jobA1 = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                now = { clock },
                onAuthError = { authClears += 1 },
                fetch = ::fetch,
            )
        }
        val pagerA1 = state.favoritesPaged!!
        assertTrue(pagerA1.loading)

        state.folderId.value = "B"
        clock = 2_000L
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                now = { clock },
                onAuthError = { authClears += 1 },
                fetch = ::fetch,
            ),
        )
        assertEquals(listOf("Folder B"), state.folders.value.map { it.name })

        state.folderId.value = "A"
        clock = 3_000L
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                now = { clock },
                onAuthError = { authClears += 1 },
                fetch = ::fetch,
            ),
        )
        val pagerA2 = state.favoritesPaged!!
        assertNotSame(pagerA1, pagerA2)
        assertEquals(listOf("a2-1"), pagerA2.items.map { it.id })
        assertEquals(listOf("Folder A2"), state.folders.value.map { it.name })
        assertEquals(3_000L, state.favoritesAt)

        // 同账号切回 A 后，最初 A1 的迟到响应不能覆盖新 A2 的 folderList 或 favoritesAt
        clock = 9_999L
        gateA1.complete(
            FavoritePage(
                list = listOf(AlbumBrief(id = "a1-stale")),
                folderList = listOf(FolderItem("A", "Stale A1")),
                total = "9",
            ),
        )
        assertFalse(jobA1.await())
        assertSame(pagerA2, state.favoritesPaged)
        assertEquals(listOf("Folder A2"), state.folders.value.map { it.name })
        assertEquals(listOf("a2-1"), pagerA2.items.map { it.id })
        assertEquals(3_000L, state.favoritesAt)
        assertEquals(0, authClears)

        // 同理，最初 A1 若晚到 Auth 错误，也不能登出当前活跃会话
        val stateAuth = LibraryState().apply { folderId.value = "A" }
        val authGateA1 = CompletableDeferred<FavoritePage>()
        var authRoundA = 0
        suspend fun fetchAuth(page: Int, folderId: String): FavoritePage = when (folderId) {
            "A" -> {
                authRoundA += 1
                if (authRoundA == 1) authGateA1.await()
                else FavoritePage(listOf(AlbumBrief(id = "a2-$page")), listOf(FolderItem("A", "Fresh")), "1")
            }
            else -> FavoritePage(listOf(AlbumBrief(id = "b-$page")), listOf(FolderItem("B", "B")), "1")
        }

        val staleJob = async(start = CoroutineStart.UNDISPATCHED) {
            stateAuth.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                onAuthError = { authClears += 1 },
                fetch = ::fetchAuth,
            )
        }
        stateAuth.folderId.value = "B"
        stateAuth.loadFavoritesIfNeeded("u1", session, { currentAccount }, onAuthError = { authClears += 1 }, fetch = ::fetchAuth)
        stateAuth.folderId.value = "A"
        stateAuth.loadFavoritesIfNeeded("u1", session, { currentAccount }, onAuthError = { authClears += 1 }, fetch = ::fetchAuth)

        authGateA1.completeExceptionally(JmException.Auth("expired"))
        assertFalse(staleJob.await())
        assertEquals(0, authClears)
        assertNull(stateAuth.favoritesPaged?.error)
    }

    @Test
    fun `same pager superseding refresh blocks stale folderList and stale Auth error`() = runTest {
        val state = LibraryState().apply { folderId.value = "A" }
        val session = Any()
        val firstGate = CompletableDeferred<FavoritePage>()
        val secondGate = CompletableDeferred<FavoritePage>()
        var call = 0
        var authClears = 0

        val job1 = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { session },
                now = { 1_000L },
                onAuthError = { authClears += 1 },
            ) { _, _ ->
                call += 1
                if (call == 1) firstGate.await() else secondGate.await()
            }
        }
        val pager = state.favoritesPaged!!
        val job2 = async(start = CoroutineStart.UNDISPATCHED) {
            state.refreshActiveFavorites(session, { session }, now = { 2_000L })
        }
        assertSame(pager, state.favoritesPaged)

        secondGate.complete(
            FavoritePage(
                list = listOf(AlbumBrief(id = "fresh")),
                folderList = listOf(FolderItem("A", "Fresh Folders")),
                total = "1",
            ),
        )
        assertTrue(job2.await())
        assertEquals(listOf("Fresh Folders"), state.folders.value.map { it.name })

        // 同一 pager 上的旧请求延迟返回旧 folderList，不得覆盖新列表
        firstGate.complete(
            FavoritePage(
                list = listOf(AlbumBrief(id = "stale")),
                folderList = listOf(FolderItem("A", "Stale Folders")),
                total = "1",
            ),
        )
        assertFalse(job1.await())
        assertEquals(listOf("Fresh Folders"), state.folders.value.map { it.name })
        assertEquals(listOf("fresh"), pager.items.map { it.id })
        assertEquals(2_000L, state.favoritesAt)
        assertEquals(0, authClears)

        // 同一 pager 上的旧请求若延迟抛出 Auth 错误，也不得触发 clearMember
        val thirdGate = CompletableDeferred<FavoritePage>()
        val fourthGate = CompletableDeferred<FavoritePage>()
        val state2 = LibraryState().apply { folderId.value = "A" }
        var call2 = 0
        val staleAuthJob = async(start = CoroutineStart.UNDISPATCHED) {
            state2.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { session },
                onAuthError = { authClears += 1 },
            ) { _, _ ->
                call2 += 1
                if (call2 == 1) thirdGate.await() else fourthGate.await()
            }
        }
        val activeJob = async(start = CoroutineStart.UNDISPATCHED) {
            state2.refreshActiveFavorites(session, { session })
        }
        fourthGate.complete(FavoritePage(listOf(AlbumBrief(id = "ok")), listOf(FolderItem("A", "OK")), "1"))
        assertTrue(activeJob.await())

        thirdGate.completeExceptionally(JmException.Auth("stale auth"))
        assertFalse(staleAuthJob.await())
        assertEquals(0, authClears)
        assertNull(state2.favoritesPaged?.error)
    }

    @Test
    fun `re-login with same uid creates distinct account session and blocks old Auth or folderList`() = runTest {
        val state = LibraryState().apply { folderId.value = "F1" }
        val session1 = Any()
        val session2 = Any()
        var currentAccount: Any? = session1
        var authClears = 0
        val favGate1 = CompletableDeferred<FavoritePage>()
        val historyGate1 = CompletableDeferred<HistoryPage>()

        val favJob1 = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadFavoritesIfNeeded(
                uid = "same-uid",
                accountSession = session1,
                currentAccount = { currentAccount },
                onAuthError = { authClears += 1 },
            ) { _, _ -> favGate1.await() }
        }
        val historyJob1 = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadHistoryIfNeeded(
                uid = "same-uid",
                accountSession = session1,
                currentAccount = { currentAccount },
                onAuthError = { authClears += 1 },
            ) { historyGate1.await() }
        }

        // 登出再以相同 uid 重新登录：uid 字符串相同但实际 AccountSession 实例不同
        currentAccount = session2
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "same-uid",
                accountSession = session2,
                currentAccount = { currentAccount },
                onAuthError = { authClears += 1 },
            ) { _, _ ->
                FavoritePage(listOf(AlbumBrief(id = "s2")), listOf(FolderItem("F1", "Session2")), "1")
            },
        )
        assertEquals(listOf("Session2"), state.folders.value.map { it.name })

        favGate1.complete(
            FavoritePage(listOf(AlbumBrief(id = "s1")), listOf(FolderItem("F1", "Session1")), "1"),
        )
        historyGate1.completeExceptionally(JmException.Auth("old session expired"))
        assertFalse(favJob1.await())
        assertFalse(historyJob1.await())

        assertEquals(listOf("Session2"), state.folders.value.map { it.name })
        assertEquals(0, authClears)

        // 若活跃请求（当前会话）真遇到 Auth 失败，仍应触发原有登出处理
        assertFalse(
            state.loadHistoryIfNeeded(
                uid = "same-uid",
                accountSession = session2,
                currentAccount = { currentAccount },
                onAuthError = {
                    authClears += 1
                    currentAccount = null
                },
            ) { throw JmException.Auth("active expired") },
        )
        assertEquals(1, authClears)
    }

    @Test
    fun `deleting current folder switches to all without refreshing deleted folder`() = runTest {
        val state = LibraryState().apply { folderId.value = "F1" }
        val session = Any()
        var authClears = 0
        val requestedFolders = mutableListOf<String>()

        suspend fun fetch(page: Int, fid: String): FavoritePage {
            requestedFolders += fid
            return when (fid) {
                "F1" -> FavoritePage(
                    list = listOf(AlbumBrief(id = "f1-item")),
                    folderList = listOf(FolderItem("F1", "Temp"), FolderItem("F2", "Other")),
                    total = "1",
                )
                "" -> FavoritePage(
                    list = listOf(AlbumBrief(id = "all-item")),
                    folderList = listOf(FolderItem("F2", "Other")),
                    total = "1",
                )
                else -> error("unexpected folder $fid")
            }
        }

        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { session },
                onAuthError = { authClears += 1 },
                fetch = ::fetch,
            ),
        )
        assertEquals(listOf("F1"), requestedFolders)

        // 删除当前收藏夹 F1：立即切回 "" 且不再用旧 pager 请求 F1
        assertFalse(
            state.onFavoriteFolderDeleted(
                deletedFid = "F1",
                expectedSession = session,
                currentAccount = { session },
            ),
        )
        assertEquals("", state.folderId.value)
        assertEquals(listOf("F1"), requestedFolders)

        // 切换后的 effect 按新 folderId = "" 刷新全部收藏
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { session },
                onAuthError = { authClears += 1 },
                fetch = ::fetch,
            ),
        )
        assertEquals(listOf("F1", ""), requestedFolders)
        assertEquals(listOf("all-item"), state.favoritesPaged?.items?.map { it.id })
        assertEquals(listOf("Other"), state.folders.value.map { it.name })
        assertEquals(0, authClears)
    }

    @Test
    fun `folder operations refresh current valid pager after folder switch instead of captured old pager`() = runTest {
        val state = LibraryState().apply { folderId.value = "F1" }
        val session = Any()
        var currentAccount: Any? = session
        val requestedFolders = mutableListOf<String>()
        var f2Version = 1

        suspend fun fetch(page: Int, fid: String): FavoritePage {
            requestedFolders += fid
            return FavoritePage(
                list = listOf(AlbumBrief(id = "$fid-v$f2Version-$page")),
                folderList = listOf(FolderItem("F1", "F1"), FolderItem("F2", "F2-v$f2Version")),
                total = "1",
            )
        }

        // 初始停留在 F1
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                onAuthError = {},
                fetch = ::fetch,
            ),
        )

        // 模拟写操作挂起期间切到了 F2，且 F2 已成为当前有效 pager
        state.folderId.value = "F2"
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "u1",
                accountSession = session,
                currentAccount = { currentAccount },
                onAuthError = {},
                fetch = ::fetch,
            ),
        )

        f2Version = 2
        // 写操作完成后通过 state.refreshActiveFavorites / onFavoriteFolderDeleted 刷新，必须命中 F2 而非旧 F1
        assertTrue(state.refreshActiveFavorites(session, { currentAccount }))
        assertTrue(state.onFavoriteFolderDeleted("F3", session, { currentAccount }))
        assertEquals(listOf("F1", "F2", "F2", "F2"), requestedFolders)
        assertEquals(listOf("F2-v2-1"), state.favoritesPaged?.items?.map { it.id })

        // 若在切换新 folder 后、effect 尚未创建新 pager 前回调到达，也不得刷新旧 pager
        state.folderId.value = "F4"
        assertFalse(state.refreshActiveFavorites(session, { currentAccount }))
        assertEquals(listOf("F1", "F2", "F2", "F2"), requestedFolders)

        // 若账号已切走或登出，挂起的写操作回调也不得触发刷新
        state.folderId.value = "F2"
        currentAccount = Any()
        assertFalse(state.onFavoriteFolderDeleted("F2", session, { currentAccount }))
        assertEquals("F2", state.folderId.value)
        assertEquals(listOf("F1", "F2", "F2", "F2"), requestedFolders)
    }

    @Test
    fun `switching uid clears folder query search and folder dialogs so first B request is all`() = runTest {
        val state = LibraryState().apply {
            folderId.value = "folder-A"
            query.value = "author-A"
            searchOpen.value = true
            showFolders.value = true
            newFolderName.value = "New A"
            renameTarget.value = FolderItem("folder-A", "A")
            renameText.value = "Renamed A"
            moveTarget.value = AlbumBrief(id = "a-1", name = "Work A")
        }
        val sessionA = Any()
        val sessionB = Any()
        var currentAccount: Any? = sessionA
        val requests = mutableListOf<Pair<String, String>>()

        suspend fun fetch(uid: String, page: Int, fid: String): FavoritePage {
            requests += uid to fid
            return FavoritePage(
                list = listOf(AlbumBrief(id = "$uid-$fid-$page")),
                folderList = listOf(FolderItem("$uid-f", "Folder $uid")),
                total = "1",
            )
        }

        // 首次进入 A：保留预设 folderId（不误清首次进入状态）
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "A",
                accountSession = sessionA,
                currentAccount = { currentAccount },
                onAuthError = {},
            ) { page, fid -> fetch("A", page, fid) },
        )
        assertEquals(listOf("A" to "folder-A"), requests)
        assertEquals("folder-A", state.folderId.value)

        // 不先调 syncAccount，直接以 B 调 loadFavoritesIfNeeded：必须先同步清旧状态，首个 B 请求必须是 ""
        currentAccount = sessionB
        assertTrue(
            state.loadFavoritesIfNeeded(
                uid = "B",
                accountSession = sessionB,
                currentAccount = { currentAccount },
                onAuthError = {},
            ) { page, fid -> fetch("B", page, fid) },
        )
        assertEquals(listOf("A" to "folder-A", "B" to ""), requests)
        assertEquals("", state.folderId.value)
        assertEquals("", state.query.value)
        assertFalse(state.searchOpen.value)
        assertFalse(state.showFolders.value)
        assertEquals("", state.newFolderName.value)
        assertNull(state.renameTarget.value)
        assertEquals("", state.renameText.value)
        assertNull(state.moveTarget.value)
        assertEquals(listOf("B--1"), state.favoritesPaged?.items?.map { it.id })
        assertEquals(listOf("Folder B"), state.folders.value.map { it.name })
    }

    @Test
    fun `same uid re-login preserves folder and search state while closing stale dialogs`() = runTest {
        val state = LibraryState().apply {
            folderId.value = "F1"
            query.value = "kw"
            searchOpen.value = true
            showFolders.value = true
            newFolderName.value = "Draft"
            renameTarget.value = FolderItem("F1", "F1")
            renameText.value = "Draft Rename"
            moveTarget.value = AlbumBrief(id = "1", name = "Work")
        }
        val session1 = Any()
        val session2 = Any()
        var currentAccount: Any? = session1
        val requestedFolders = mutableListOf<String>()

        assertTrue(
            state.loadFavoritesIfNeeded("u1", session1, { currentAccount }, onAuthError = {}) { _, fid ->
                requestedFolders += fid
                FavoritePage(listOf(AlbumBrief(id = "s1")), listOf(FolderItem("F1", "S1")), "1")
            },
        )
        // 模拟登出再以同 UID 重登（经 syncAccount("", null) 再 syncAccount("u1", session2)）
        currentAccount = null
        state.syncAccount("", null)
        assertFalse(state.showFolders.value)
        assertEquals("", state.newFolderName.value)
        assertNull(state.renameTarget.value)
        assertEquals("", state.renameText.value)
        assertNull(state.moveTarget.value)

        currentAccount = session2
        assertTrue(
            state.loadFavoritesIfNeeded("u1", session2, { currentAccount }, onAuthError = {}) { _, fid ->
                requestedFolders += fid
                FavoritePage(listOf(AlbumBrief(id = "s2")), listOf(FolderItem("F1", "S2")), "1")
            },
        )
        assertEquals(listOf("F1", "F1"), requestedFolders)
        assertEquals("F1", state.folderId.value)
        assertEquals("kw", state.query.value)
        assertTrue(state.searchOpen.value)
        assertEquals(listOf("S2"), state.folders.value.map { it.name })

        // 若登出后切换成另一个 UID B，仍然必须清理旧账号 folderId/query/searchOpen，首请求为 ""
        currentAccount = Any()
        state.loadFavoritesIfNeeded("u2", currentAccount, { currentAccount }, onAuthError = {}) { _, fid ->
            requestedFolders += fid
            FavoritePage(listOf(AlbumBrief(id = "u2")), listOf(FolderItem("F2", "U2")), "1")
        }
        assertEquals(listOf("F1", "F1", ""), requestedFolders)
        assertEquals("", state.folderId.value)
        assertEquals("", state.query.value)
        assertFalse(state.searchOpen.value)
    }
}
