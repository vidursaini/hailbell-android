package com.hailbell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** A server for the store's tests: it answers from what the test set, and can hold a call open. */
private class FakeRequestsApi : RequestsApi {
    var pages = HashMap<String, RequestsPage>()
    var detail: (String) -> RequestDetail = { RequestDetail(FeatureRequest(it, "T"), emptyList()) }
    var failure: Exception? = null
    var voteFailure: Exception? = null

    /** Vote calls after this many fail. */
    var failVotesAfter = Int.MAX_VALUE
    private var voteCalls = 0
    var votes = HashMap<String, Int>()
    val calls = ArrayList<String>()

    /** Set to hold the next calls open until the test completes it. */
    var gate: CompletableDeferred<Unit>? = null
    var voteGate: CompletableDeferred<Unit>? = null
    var votesOut = 0
    var mostVotesOut = 0

    /**
     * The real client's call blocks its thread: a caller that is cancelled only hears of it once the
     * server has answered. Set to hold [gate] the same way.
     */
    var blocking = false

    /** Called as each list call arrives, before it is answered. */
    var onList: (() -> Unit)? = null

    /** Each call takes the first of these and fails with it. */
    val failures = ArrayDeque<Exception>()

    private suspend fun pass() {
        if (blocking) withContext(NonCancellable) { gate?.await() } else gate?.await()
        failures.removeFirstOrNull()?.let { throw it }
        failure?.let { throw it }
    }

    override suspend fun requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?): RequestsPage {
        calls += "list ${tab.raw} ${sort.raw} '$query' ${cursor ?: "-"}"
        onList?.invoke()
        pass()
        return pages["${tab.raw}|${cursor ?: ""}|$query"] ?: RequestsPage(emptyList())
    }

    override suspend fun request(id: String): RequestDetail {
        calls += "get $id"
        pass()
        return detail(id)
    }

    override suspend fun createRequest(title: String, body: String, anonymous: Boolean, consent: String?): FeatureRequest {
        calls += if (anonymous) "create $title anonymous" else "create $title"
        pass()
        return FeatureRequest("new", title, body, mine = true, voted = true, votes = 1, author = RequestAuthor(you = true))
    }

    override suspend fun vote(id: String, voted: Boolean): VoteAnswer {
        calls += "vote $id $voted"
        votesOut++
        val nth = ++voteCalls
        mostVotesOut = maxOf(mostVotesOut, votesOut)
        try {
            voteGate?.await()
            failures.removeFirstOrNull()?.let { throw it }
            voteFailure?.let { throw it }
            if (nth > failVotesAfter) throw java.io.IOException("offline")
            failure?.let { throw it }
        } finally {
            votesOut--
        }
        val n = (votes[id] ?: 0) + if (voted) 1 else -1
        votes[id] = n
        return VoteAnswer(n, voted)
    }

    override suspend fun comment(requestId: String, body: String, parentId: String?, consent: String?): RequestComment {
        calls += "comment $requestId ${parentId ?: "-"}"
        pass()
        return RequestComment("c${calls.size}", parentId, body, RequestAuthor(you = true))
    }

    override suspend fun delete(target: RequestsTarget) { calls += "delete $target"; pass() }
    override suspend fun report(target: RequestsTarget) { calls += "report $target"; pass() }
    override suspend fun hideAuthor(target: RequestsTarget) { calls += "hide $target"; pass() }
}

/** A disk the test runs by hand: jobs wait in [jobs] until it calls them. */
private class QueuedDisk : RequestsDisk {
    val jobs = ArrayList<() -> Unit>()

    override fun run(work: () -> Unit) { jobs += work }
    override fun <T> read(work: () -> T, then: (T) -> Unit) { jobs += { then(work()) } }

    fun drain() {
        while (jobs.isNotEmpty()) jobs.removeAt(0)()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsStoreTest {
    @Test fun moderationIsSessionOnly() {
        val raw = org.json.JSONObject("""{"mode":"requests","moderation":{"provider":"Example","revision":"r"}}""")
        val config = RequestsConfig.parse(raw)!!
        assertEquals(RequestsConfig.Moderation("Example", "r"), config.moderation)
        assertNull(RequestsConfig.decode(RequestsConfig.encode(config))?.moderation)
        raw.getJSONObject("moderation").remove("provider")
        assertNull(RequestsConfig.parse(raw)?.moderation)
    }
    private val open = RequestsListKey()
    private val a = FeatureRequest("a", "Dark mode", votes = 3, comments = 2)
    private val b = FeatureRequest("b", "Widgets", votes = 1)

    private fun TestScope.board(api: FakeRequestsApi = FakeRequestsApi()): Pair<RequestsStore, FakeRequestsApi> {
        val store = RequestsStore(storeScope())
        store.api = { api }
        api.pages["open||"] = RequestsPage(listOf(a, b), RequestCounts(2, 5), "c2")
        api.votes["a"] = 3
        api.votes["b"] = 1
        return store to api
    }

    /**
     * Where the store runs its own work (the calls behind a vote, the reload after a session starts):
     * on the test's clock, and counted by advanceUntilIdle, which skips the test's background scope.
     */
    private fun TestScope.storeScope() = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())

    private fun folder() = File(System.getProperty("java.io.tmpdir"), "hailbell-store-test-${System.nanoTime()}").apply { mkdirs() }

    @Test fun theListLoadsPagesAndCounts() = runTest {
        val (store, api) = board()
        api.pages["open|c2|"] = RequestsPage(listOf(b, FeatureRequest("c", "Export")), null, null)
        store.load(open)
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestCounts(2, 5), store.counts.value)
        assertTrue(store.state(open).loaded)
        assertFalse(store.state(open).loading)
        store.loadMore(open)
        assertEquals("a row sent twice shows once", listOf("a", "b", "c"), store.requests(open).map { it.id })
        assertNull(store.state(open).next)
        store.loadMore(open)
        assertEquals("no more pages, no more calls", 2, api.calls.size)
    }

    @Test fun pullToRefreshGivesFailedPicturesAnotherTry() = runTest {
        val (store, api) = board()
        val photo = "https://cdn.example.com/u/gone.jpg"
        FailedPhotos.clear()
        val gone = IllegalStateException("BitmapFactory returned a null bitmap")
        assertTrue(FailedPhotos.failed(photo, gone))
        // Opening the board, or moving between its tabs, keeps what is known.
        store.load(open)
        assertTrue(FailedPhotos.has(photo))
        store.refresh(open)
        assertFalse("the board was pulled to refresh", FailedPhotos.has(photo))
        assertEquals("and it loaded again", 2, api.calls.count { it.startsWith("list") })
        assertTrue(FailedPhotos.failed(photo, gone))
        store.loadDetail("a")
        assertTrue(FailedPhotos.has(photo))
        store.refreshDetail("a")
        assertFalse("a request was pulled to refresh", FailedPhotos.has(photo))
        assertEquals(2, api.calls.count { it == "get a" })
    }

    @Test fun theSavedListShowsAtOnceAndOffline() = runTest {
        val dir = folder()
        val (first, api) = board()
        first.attach("app_1", dir)
        first.load(open)
        // The next launch, with the server out of reach.
        val store = RequestsStore(storeScope())
        store.attach("app_1", dir)
        api.failure = java.io.IOException("offline")
        store.api = { api }
        assertEquals(RequestCounts(2, 5), store.counts.value)
        store.load(open)
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(L10n.text("requestsOffline"), store.state(open).failed)
        assertFalse(store.state(open).loaded)
        // A search is never answered from disk.
        store.load(RequestsListKey(query = "dark"))
        assertTrue(store.requests(RequestsListKey(query = "dark")).isEmpty())
        dir.deleteRecursively()
    }

    @Test fun aVoteShowsAtOnceThenTakesTheServersCount() = runTest {
        val (store, api) = board()
        store.load(open)
        api.votes["a"] = 7 // other people voted meanwhile
        api.detail = { RequestDetail(a.copy(votes = 8, voted = true), emptyList()) }
        api.voteGate = CompletableDeferred()
        store.toggleVote("a")
        assertEquals("at once", 4, store.byId.value["a"]!!.votes)
        assertTrue(store.byId.value["a"]!!.voted)
        api.voteGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(8, store.byId.value["a"]!!.votes)
        assertTrue(store.byId.value["a"]!!.voted)
        assertNull(store.notice.value)
    }

    @Test fun aFailedVoteGoesBackAndSaysSo() = runTest {
        val (store, api) = board()
        store.load(open)
        api.voteFailure = java.io.IOException("offline")
        store.toggleVote("a")
        assertEquals(4, store.byId.value["a"]!!.votes)
        advanceUntilIdle()
        assertEquals(a, store.byId.value["a"])
        assertEquals(L10n.text("voteFailed"), store.notice.value?.text)
        assertTrue(store.notice.value!!.isError)
    }

    @Test fun twoQuickTapsSendOneCallAtATimeAndEndOnWhatIsShown() = runTest {
        val (store, api) = board()
        store.load(open)
        api.voteGate = CompletableDeferred()
        store.toggleVote("a") // on
        advanceUntilIdle()
        store.toggleVote("a") // off, while the first call is out
        store.toggleVote("a") // on
        store.toggleVote("a") // off
        assertEquals(1, api.calls.count { it.startsWith("vote") })
        assertEquals(3, store.byId.value["a"]!!.votes)
        api.voteGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("vote a true", "vote a false"), api.calls.filter { it.startsWith("vote") })
        assertEquals(1, api.mostVotesOut)
        assertEquals(a, store.byId.value["a"])
        assertEquals(3, api.votes["a"])
    }

    @Test fun aFailureAfterQuickTapsGoesBackToTheServersValue() = runTest {
        val (store, api) = board()
        store.load(open)
        api.voteGate = CompletableDeferred()
        api.failVotesAfter = 1
        store.toggleVote("a") // on: this one reaches the server
        advanceUntilIdle()
        store.toggleVote("a") // off: this one is refused
        api.voteGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, api.calls.count { it.startsWith("vote") })
        // The button said "not voted", but the server holds the first tap: that is what shows.
        assertEquals(a.copy(votes = 4, voted = true), store.byId.value["a"])
        assertEquals(L10n.text("voteFailed"), store.notice.value?.text)
    }

    @Test fun aVoteOnARowThatWasMergedReplacesTheRow() = runTest {
        val (store, api) = board()
        store.load(open)
        // "b" was merged into "a": the server counts the vote on "a" and answers with its count.
        api.votes["b"] = 40
        api.detail = { RequestDetail(a.copy(votes = 41, voted = true), emptyList()) }
        store.toggleVote("b")
        advanceUntilIdle()
        assertEquals(listOf("a"), store.requests(open).map { it.id })
        assertEquals("a", store.resolved("b"))
        assertEquals(41, store.byId.value["a"]!!.votes)
        assertNull(store.byId.value["b"])
    }

    @Test fun aRefusalIsToldInTheUsersLanguageNeverInTheServersWords() = runTest {
        val (store, api) = board()
        store.load(open)
        val words = "Too many requests today. Try again tomorrow."
        suspend fun create(status: Int): String = try {
            api.failure = ApiError(status, words)
            store.create("Title", "")
            fail("should throw")
            ""
        } catch (e: ApiError) {
            e.message!!
        }
        assertEquals(L10n.text("limitRequests"), create(429))
        assertEquals(L10n.text("cantPost"), create(403))
        assertEquals(L10n.text("didntWork"), create(400))
        assertEquals(L10n.text("didntWork"), create(422))
        assertEquals(L10n.text("requestsOffline"), create(500))
        api.failure = ApiError(429, words)
        try {
            store.addComment("a", "hi", null)
            fail("should throw")
        } catch (e: ApiError) {
            assertEquals(L10n.text("limitComments"), e.message)
        }
        store.report(RequestsTarget.Request("a"))
        assertEquals(L10n.text("requestsOffline"), store.notice.value?.text)
        api.failure = ApiError(403, words)
        assertFalse(store.delete(RequestsTarget.Request("a"), "a"))
        assertEquals(L10n.text("cantPost"), store.notice.value?.text)
        store.load(open)
        assertEquals(L10n.text("cantPost"), store.state(open).failed)
        for (key in listOf("limitRequests", "limitComments", "cantPost", "didntWork", "requestsOffline", "voteFailed", "requestGone")) {
            for (lang in L10n.requestsTable.keys) assertFalse("$lang.$key", L10n.text(key, emptyMap(), lang) == key)
        }
    }

    @Test fun aCallWithoutASessionAsksForOne() = runTest {
        val (store, api) = board()
        var asked = 0
        store.reconnect = { asked++ }
        api.failure = ApiError(401, "Chat is still connecting")
        store.load(open)
        store.loadDetail("a")
        assertEquals(2, asked)
        assertEquals(L10n.text("requestsOffline"), store.state(open).failed)
    }

    @Test fun aNewRequestAppearsAtTheTop() = runTest {
        val (store, _) = board()
        store.load(open)
        store.load(RequestsListKey(RequestsTab.DONE))
        val made = store.create("x".repeat(150), "Details")
        assertEquals(RequestsLimits.TITLE, made.title.length)
        assertEquals(listOf("new", "a", "b"), store.requests(open).map { it.id })
        assertTrue(store.requests(RequestsListKey(RequestsTab.DONE)).isEmpty())
        assertEquals(RequestCounts(3, 5), store.counts.value)
    }

    @Test fun commentsAttachOneLevelDeepAndCount() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = { RequestDetail(a, emptyList()) }
        store.loadDetail("a")
        store.addComment("a", "First", null)
        val first = store.detail("a").comments.single()
        store.addComment("a", "Reply", first)
        val reply = store.detail("a").comments.last()
        assertEquals(first.id, reply.parentId)
        store.addComment("a", "Reply to the reply", reply)
        assertEquals(first.id, store.detail("a").comments.last().parentId)
        assertEquals(listOf("comment a -", "comment a ${first.id}", "comment a ${first.id}"), api.calls.filter { it.startsWith("comment") })
        assertEquals(5, store.byId.value["a"]!!.comments)
    }

    @Test fun deletingMyCommentKeepsItsRepliesAsTopLevelComments() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = {
            RequestDetail(a.copy(comments = 3), listOf(
                RequestComment("c1", body = "mine", author = RequestAuthor(you = true)),
                RequestComment("r1", parentId = "c1", body = "a reply"),
                RequestComment("r2", parentId = "c1", body = "another"),
            ))
        }
        store.loadDetail("a")
        assertTrue(store.delete(RequestsTarget.Comment("c1"), "a"))
        val left = store.detail("a").comments
        assertEquals(listOf("r1", "r2"), left.map { it.id })
        assertTrue(left.all { it.parentId == null })
        assertEquals("only the one comment is gone", 2, store.byId.value["a"]!!.comments)
        assertEquals(2, CommentThread.build(left).size)
    }

    @Test fun hidingAPersonRemovesTheirPostAtOnce() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = {
            RequestDetail(a.copy(comments = 3), listOf(
                RequestComment("c1", body = "theirs"), RequestComment("r1", parentId = "c1", body = "under it"), RequestComment("c2", body = "other"),
            ))
        }
        store.loadDetail("a")
        api.gate = CompletableDeferred()
        val job = launch { store.hideAuthor(RequestsTarget.Comment("c1"), "a") }
        advanceUntilIdle()
        assertEquals(3, store.detail("a").comments.size)
        // The server now leaves that person out.
        api.pages["open||"] = RequestsPage(listOf(a.copy(comments = 1)), RequestCounts(1, 5))
        api.detail = { RequestDetail(a.copy(comments = 1), listOf(RequestComment("c2", body = "other"))) }
        api.gate!!.complete(Unit)
        job.join()
        assertEquals("their comment and what hung under it", listOf("c2"), store.detail("a").comments.map { it.id })
        assertEquals(1, store.byId.value["a"]!!.comments)
        assertEquals(L10n.text("hidden"), store.notice.value?.text)
        assertFalse(store.notice.value!!.isError)
        advanceUntilIdle()
        assertEquals(listOf("a"), store.requests(open).map { it.id })

        // The hide runs in the store's own scope, so the reload it starts may be done by the time
        // this returns: what the list held is noted as that reload goes out.
        var atReload: List<String>? = null
        api.onList = { atReload = atReload ?: store.requests(open).map { it.id } }
        api.pages["open||"] = RequestsPage(emptyList(), RequestCounts(0, 5))
        assertTrue(store.hideAuthor(RequestsTarget.Request("a"), "a"))
        advanceUntilIdle()
        assertEquals("gone before the lists reload", emptyList<String>(), atReload)
        assertTrue(store.requests(open).isEmpty())
    }

    @Test fun aFailedHideOrDeleteLeavesThePost() = runTest {
        val (store, api) = board()
        store.load(open)
        api.failure = java.io.IOException("offline")
        assertFalse(store.hideAuthor(RequestsTarget.Request("a"), "a"))
        assertFalse(store.delete(RequestsTarget.Request("b"), "b"))
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestCounts(2, 5), store.counts.value)
        assertEquals(L10n.text("requestsOffline"), store.notice.value?.text)
        api.failure = null
        assertTrue(store.delete(RequestsTarget.Request("b"), "b"))
        assertEquals(listOf("a"), store.requests(open).map { it.id })
        assertEquals(RequestCounts(1, 5), store.counts.value)
        store.report(RequestsTarget.Request("a"))
        assertEquals(L10n.text("reported"), store.notice.value?.text)
    }

    @Test fun aGoneRequestLeavesTheList() = runTest {
        val (store, api) = board()
        store.load(open)
        api.failure = ApiError(404, "Not found")
        store.loadDetail("a")
        assertTrue(store.detail("a").gone)
        assertNull(store.detail("a").failed)
        assertEquals(listOf("b"), store.requests(open).map { it.id })
    }

    @Test fun aMergedRequestShowsTheOneItWasMergedInto() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = { RequestDetail(a, listOf(RequestComment("c1", body = "hi"))) }
        store.loadDetail("b")
        assertEquals("a", store.resolved("b"))
        assertEquals(listOf("c1"), store.detail("b").comments.map { it.id })
        assertEquals(listOf("a"), store.requests(open).map { it.id })
    }

    @Test fun signingOutForgetsTheBoard() = runTest {
        val dir = folder()
        val (store, _) = board()
        store.attach("app_1", dir)
        store.load(open)
        store.loadDetail("a")
        assertTrue(store.cacheFile!!.exists())
        store.reset()
        assertTrue(store.byId.value.isEmpty())
        assertTrue(store.lists.value.isEmpty())
        assertTrue(store.details.value.isEmpty())
        assertNull(store.counts.value)
        assertFalse("the saved copy goes too", store.cacheFile!!.exists())
        dir.deleteRecursively()
    }

    @Test fun aListAskedForBeforeTheSessionLoadsOnceItStarts() = runTest {
        val (store, api) = board()
        store.api = { null }
        store.load(open)
        assertEquals(L10n.text("requestsOffline"), store.state(open).failed)
        assertTrue(api.calls.isEmpty())
        store.api = { api }
        store.sessionStarted()
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertNull(store.state(open).failed)
    }

    @Test fun anAnswerOnItsWayWhenThePersonSignsOutIsDropped() = runTest {
        val (store, api) = board()
        val viewer = Any()
        store.watch(open, viewer)
        api.gate = CompletableDeferred()
        val list = launch { store.load(open) }
        val one = launch { store.loadDetail("a") }
        advanceUntilIdle()
        store.reset()
        api.gate!!.complete(Unit)
        list.join()
        one.join()
        assertTrue("the last person's rows never show", store.byId.value.isEmpty())
        assertTrue(store.requests(open).isEmpty())
        assertFalse(store.state(open).loaded)
        assertNull(store.counts.value)
    }

    @Test fun nothingIsAskedWithTheOldTokenBetweenResetAndTheNewSession() = runTest {
        val (store, api) = board()
        val viewer = Any()
        store.watch(open, viewer)
        store.watchDetail("a", viewer)
        store.load(open)
        store.loadDetail("a")
        val before = api.calls.size
        store.reset()
        store.load(open)
        store.loadMore(open)
        store.loadDetail("a")
        store.toggleVote("a")
        assertTrue(store.similar("dark mode").isEmpty())
        assertFalse(store.delete(RequestsTarget.Request("a"), "a"))
        try {
            store.create("Title", "")
            fail("should throw")
        } catch (e: ApiError) {
            assertEquals(L10n.text("requestsOffline"), e.message)
        }
        advanceUntilIdle()
        assertEquals("no call between reset and the new session", before, api.calls.size)
        assertNull("it waits, it has not failed", store.state(open).failed)
        // The new session: what is on screen loads again, for the new person.
        api.pages["open||"] = RequestsPage(listOf(b), RequestCounts(1, 0))
        store.sessionStarted()
        advanceUntilIdle()
        assertEquals(listOf("b"), store.requests(open).map { it.id })
        assertTrue(store.detail("a").loaded)
        assertEquals(RequestCounts(1, 0), store.counts.value)
    }

    @Test fun aVoteOrCommentOnItsWayAtSignOutChangesNothing() = runTest {
        val (store, api) = board()
        store.load(open)
        api.voteGate = CompletableDeferred()
        api.gate = CompletableDeferred()
        store.toggleVote("a")
        val comment = launch { store.addComment("a", "hi", null) }
        val made = launch { store.create("Title", "") }
        advanceUntilIdle()
        store.reset()
        api.voteGate!!.complete(Unit)
        api.gate!!.complete(Unit)
        comment.join()
        made.join()
        advanceUntilIdle()
        assertTrue(store.byId.value.isEmpty())
        assertTrue(store.details.value.isEmpty())
        assertNull(store.counts.value)
        assertNull(store.notice.value)
    }

    @Test fun theSavedBoardsOwnerIsAnsweredEvenWhenTheBoardIsEmptiedWhileItIsRead() = runTest {
        // reset() asks who owned the saved board, for a tapped request push (PushTaps.kt).
        val fresh = RequestsStore(storeScope())
        var owned: Boolean? = null
        fresh.owned { owned = it }
        assertEquals("nothing saved, nobody's", false, owned)

        val dir = folder()
        val (first, _) = board()
        first.attach("app_1", dir)
        first.adopt(null)
        first.load(open)
        owned = null
        first.owned { owned = it }
        assertEquals("an install nobody signed in to", false, owned)
        first.adopt("user_1")
        first.owned { owned = it }
        assertEquals(true, owned)

        // The next launch: reset() straight after configure, before the saved board is read.
        val disk = QueuedDisk()
        val late = RequestsStore(storeScope(), disk)
        late.attach("app_1", dir)
        owned = null
        late.owned { owned = it }
        late.reset()
        assertNull("not known yet", owned)
        disk.drain()
        assertEquals("what was on the disk answers", true, owned)
        late.owned { owned = it }
        assertEquals("and it is forgotten now", false, owned)
    }

    @Test fun aBoardEmptiedForAnotherUserSaysSoAndAFirebaseTokenDoesNot() = runTest {
        val dir = folder()
        val (store, _) = board()
        var changes = 0
        store.ownerChanged = { changes++ }
        store.attach("app_1", dir)
        store.adopt(null)
        store.load(open)
        store.adopt("user_1")
        store.adopt("user_1")
        assertEquals("the first user of the install, and the same one again", 0, changes)
        store.adoptAnyone()
        assertEquals("a Firebase token names nobody: the session tells its users apart", 0, changes)
        store.adopt("user_2")
        assertEquals("after a Firebase user, a named one is someone else", 1, changes)
        store.adopt("user_3")
        assertEquals(2, changes)
        // identify before configure: known once the saved board is read.
        store.sessionStarted()
        store.load(open)
        advanceUntilIdle()
        val disk = QueuedDisk()
        val next = RequestsStore(storeScope(), disk)
        var later = 0
        next.ownerChanged = { later++ }
        next.adopt("user_4")
        next.attach("app_1", dir)
        assertEquals(0, later)
        disk.drain()
        assertEquals(1, later)
    }

    @Test fun identifyingAsADifferentUserEmptiesTheBoardLikeReset() = runTest {
        val dir = folder()
        val (store, api) = board()
        store.attach("app_1", dir)
        // Nobody signed in, then their user signs in: the board is theirs and stays.
        store.adopt(null)
        store.load(open)
        store.adopt("user_1")
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestsCache.mark("user_1"), RequestsCache.load(store.cacheFile).owner)
        store.adopt("user_1")
        assertEquals(2, store.requests(open).size)
        // Another account, without reset(): emptied, and held until the session.
        store.adopt("user_2")
        assertTrue(store.byId.value.isEmpty())
        val before = api.calls.size
        store.load(open)
        assertEquals(before, api.calls.size)
        // A new launch as someone else again: the saved board is not shown.
        store.sessionStarted()
        advanceUntilIdle()
        val next = RequestsStore(storeScope())
        next.adopt("user_3") // identify before configure
        next.attach("app_1", dir)
        next.api = { null }
        next.sessionStarted()
        next.load(open)
        assertTrue(next.requests(open).isEmpty())
        dir.deleteRecursively()
    }

    @Test fun aScreenWaitingForASessionThatFailsOffersARetry() = runTest {
        val (store, api) = board()
        var asked = 0
        store.reconnect = { asked++ }
        val viewer = Any()
        store.watch(open, viewer)
        store.watchDetail("a", viewer)
        store.load(open)
        store.reset()
        store.sessionFailed()
        assertEquals(L10n.text("requestsOffline"), store.state(open).failed)
        assertEquals(L10n.text("requestsOffline"), store.detail("a").failed)
        store.load(open) // the retry
        assertEquals(1, asked)
        assertNull(store.state(open).failed)
        store.sessionStarted()
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        store.unwatch(viewer)
        store.reset()
        assertTrue("a screen that left is not loaded again", store.lists.value.isEmpty())
        assertTrue(api.calls.isNotEmpty())
    }

    @Test fun aLoadDroppedByATabSwitchIsNotAFailure() = runTest {
        val (store, api) = board()
        api.gate = CompletableDeferred()
        val job = launch { store.load(open) }
        val one = launch { store.loadDetail("a") }
        advanceUntilIdle()
        job.cancel()
        one.cancel()
        advanceUntilIdle()
        assertNull(store.state(open).failed)
        assertFalse(store.state(open).loading)
        assertNull(store.detail("a").failed)
        assertFalse(store.detail("a").loading)
        assertNull(store.notice.value)
        // OkHttp reports a dropped call as an IOException("Canceled").
        assertTrue(RequestsStore.isCancellation(java.io.IOException("Canceled")))
        assertTrue(RequestsStore.isCancellation(CancellationException()))
        assertFalse(RequestsStore.isCancellation(java.io.IOException("timeout")))
        api.gate = null
        api.failure = java.io.IOException("Canceled")
        store.load(open)
        assertNull(store.state(open).failed)
    }

    @Test fun similarRequestsLeaveOutOnesWaitingForReview() = runTest {
        val (store, api) = board()
        api.pages["open||dark"] = RequestsPage(listOf(a, a.copy(id = "p", pending = true), b, a.copy(id = "d"), a.copy(id = "e")))
        assertTrue(store.similar("da").isEmpty())
        assertEquals(listOf("a", "b", "d"), store.similar(" dark ").map { it.id })
        api.failure = java.io.IOException("offline")
        assertTrue(store.similar("dark").isEmpty())
    }

    // A screen that rotates or closes cancels its own coroutines. What it sent must still land once.

    @Test fun aWriteOutlivesTheScreenThatSentItAndIsRecordedOnce() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = { RequestDetail(a, emptyList()) }
        store.loadDetail("a")
        api.gate = CompletableDeferred()
        val screen = launch { store.addComment("a", "hi", null) }
        val row = launch { store.delete(RequestsTarget.Request("b"), "b") }
        advanceUntilIdle()
        screen.cancel()
        row.cancel()
        advanceUntilIdle()
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("the comment is recorded though its screen left", listOf("hi"), store.detail("a").comments.map { it.body })
        assertEquals(3, store.byId.value["a"]!!.comments)
        assertEquals("the delete too", listOf("a"), store.requests(open).map { it.id })
        assertTrue(store.detail("b").gone)
        assertEquals(1, api.calls.count { it.startsWith("comment") })
    }

    @Test fun aSendIsKeptByTheStoreSoARebuiltScreenCannotSendItTwice() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = { RequestDetail(a, emptyList()) }
        store.loadDetail("a")
        api.gate = CompletableDeferred()
        assertTrue(store.sendComment("a", "hi", null))
        assertTrue(store.sendRequest("Title", "Details"))
        advanceUntilIdle()
        // The screen is rebuilt here: it reads the send from the store and may not start another.
        assertTrue(store.commentSends.value["a"]!!.busy)
        assertTrue(store.requestSend.value!!.busy)
        assertFalse(store.sendComment("a", "hi", null))
        assertFalse(store.sendRequest("Title", "Details"))
        store.clearCommentSend("a")
        store.clearRequestSend()
        assertTrue("a send still out is not forgotten", store.commentSends.value["a"]!!.busy && store.requestSend.value!!.busy)
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(RequestsStore.Sending("hi", RequestsStore.Sending.Phase.SENT), store.commentSends.value["a"])
        assertEquals(RequestsStore.Sending("Title", RequestsStore.Sending.Phase.SENT), store.requestSend.value)
        assertEquals(1, api.calls.count { it.startsWith("comment") })
        assertEquals(1, api.calls.count { it.startsWith("create") })
        assertEquals(1, store.detail("a").comments.size)
        assertEquals(listOf("new", "a", "b"), store.requests(open).map { it.id })
        store.clearCommentSend("a")
        store.clearRequestSend()
        assertNull(store.commentSends.value["a"])
        assertNull(store.requestSend.value)
        // A refusal is kept too, as the sentence to show, and the next send may go.
        api.failure = ApiError(429, "Too many")
        assertTrue(store.sendComment("a", "more", null))
        assertTrue(store.sendRequest("Another", ""))
        advanceUntilIdle()
        assertEquals(RequestsStore.Sending("more", RequestsStore.Sending.Phase.FAILED, L10n.text("limitComments")), store.commentSends.value["a"])
        assertEquals(L10n.text("limitRequests"), store.requestSend.value!!.error)
        api.failure = null
        assertTrue(store.sendComment("a", "more", null))
        advanceUntilIdle()
        assertEquals(listOf("hi", "more"), store.detail("a").comments.map { it.body })
        // Signing out forgets what was being sent.
        api.gate = CompletableDeferred()
        store.sendComment("a", "last", null)
        advanceUntilIdle()
        store.reset()
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(store.commentSends.value.isEmpty())
        assertNull(store.requestSend.value)
    }

    @Test fun aRequestIsPostedWithTheNameUnlessAskedOtherwise() = runTest {
        val (store, api) = board()
        store.load(open)
        assertTrue(store.sendRequest("With my name", ""))
        advanceUntilIdle()
        store.clearRequestSend()
        assertTrue(store.sendRequest("Without it", "", anonymous = true))
        advanceUntilIdle()
        assertEquals(listOf("create With my name", "create Without it anonymous"), api.calls.filter { it.startsWith("create") })
    }

    @Test fun onlyARefusalByTheServerCountsAsRefused() = runTest {
        val (store, api) = board()
        store.load(open)
        api.failure = ApiError(429, "Too many")
        store.sendRequest("One", "")
        advanceUntilIdle()
        assertTrue("the server said no", store.requestSend.value!!.refused)
        store.clearRequestSend()
        api.failure = java.io.IOException("offline")
        store.sendRequest("Two", "")
        advanceUntilIdle()
        assertFalse("never reached the server", store.requestSend.value!!.refused)
        assertEquals(L10n.text("requestsOffline"), store.requestSend.value!!.error)
        store.clearRequestSend()
        api.failure = ApiError(500, "Broken")
        store.sendRequest("Three", "")
        advanceUntilIdle()
        assertFalse("a server fault is not a refusal", store.requestSend.value!!.refused)
        store.clearRequestSend()
        api.failure = null
        store.sendRequest("Four", "")
        advanceUntilIdle()
        assertFalse(store.requestSend.value!!.refused)
        assertTrue(store.requestSend.value!!.sent)
    }

    @Test fun aRequestOpenedAgainAfterADroppedLoadLoads() = runTest {
        val (store, api) = board()
        api.detail = { RequestDetail(a, listOf(RequestComment("c1", body = "hi"))) }
        api.blocking = true
        api.gate = CompletableDeferred()
        // Opened on a slow network, then left: the call is still out when the screen has gone.
        val first = launch { store.loadDetail("a") }
        advanceUntilIdle()
        first.cancel()
        advanceUntilIdle()
        // Opened again before that call returned.
        val second = launch { store.loadDetail("a") }
        advanceUntilIdle()
        assertEquals("it asks again instead of waiting on the dropped call", 2, api.calls.count { it == "get a" })
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        second.join()
        assertTrue(store.detail("a").loaded)
        assertFalse(store.detail("a").loading)
        assertEquals(listOf("c1"), store.detail("a").comments.map { it.id })
        // Left for good mid-load: the next visit starts clean.
        api.gate = CompletableDeferred()
        val third = launch { store.loadDetail("b") }
        advanceUntilIdle()
        third.cancel()
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(store.detail("b").loading)
        assertNull(store.detail("b").failed)
    }

    @Test fun theNextPageLoadsAgainAfterADroppedOrFailedLoad() = runTest {
        val (store, api) = board()
        api.pages["open|c2|"] = RequestsPage(listOf(FeatureRequest("c", "Export")), null, null)
        store.load(open)
        api.blocking = true
        api.gate = CompletableDeferred()
        // The last row came on screen, then the screen was rebuilt while its call was out.
        val row = launch { store.loadMore(open) }
        advanceUntilIdle()
        row.cancel()
        advanceUntilIdle()
        val again = launch { store.loadMore(open) }
        advanceUntilIdle()
        assertEquals("the new row asks for itself", 2, api.calls.count { it.endsWith(" c2") })
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        again.join()
        assertEquals(listOf("a", "b", "c"), store.requests(open).map { it.id })
        assertFalse(store.state(open).loadingMore)
        // A page that fails offers a retry, and the retry loads it.
        api.blocking = false
        api.gate = null
        store.load(open)
        api.failure = java.io.IOException("offline")
        store.loadMore(open)
        assertTrue(store.state(open).moreFailed)
        assertFalse(store.state(open).loadingMore)
        assertEquals("c2", store.state(open).next)
        assertEquals(L10n.text("requestsOffline"), store.notice.value?.text)
        api.failure = null
        store.retryMore(open)
        assertFalse(store.state(open).moreFailed)
        store.loadMore(open)
        assertEquals(listOf("a", "b", "c"), store.requests(open).map { it.id })
        assertNull(store.state(open).next)
    }

    @Test fun aSessionAskedForBeforeTheBoardWasEmptiedCannotLiftItsHold() = runTest {
        val dir = folder()
        val (store, api) = board()
        store.attach("app_1", dir)
        store.adopt("user_1")
        val viewer = Any()
        store.watch(open, viewer)
        store.load(open)
        // user_1's session is still out when the app identifies user_2.
        val old = store.sessionStarting()
        store.adopt("user_2")
        val next = store.sessionStarting()
        val before = api.calls.size
        store.sessionStarted(old)
        store.load(open)
        advanceUntilIdle()
        assertEquals("nothing is asked with user_1's token", before, api.calls.size)
        assertTrue(store.requests(open).isEmpty())
        store.sessionFailed(old)
        assertNull("nor does its failure show", store.state(open).failed)
        store.sessionStarted(next)
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestsCache.mark("user_2"), RequestsCache.load(store.cacheFile).owner)

        // A Firebase token names nobody the SDK can compare: emptied and held every time.
        val stale = store.sessionStarting()
        store.adoptAnyone()
        assertTrue(store.byId.value.isEmpty())
        assertFalse("the saved copy goes too", store.cacheFile!!.exists())
        val held = api.calls.size
        store.sessionStarted(stale)
        store.load(open)
        advanceUntilIdle()
        assertEquals(held, api.calls.size)
        store.sessionStarted()
        advanceUntilIdle()
        assertEquals("it loads again for whoever the token is", listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestsCache.ANYONE, RequestsCache.load(store.cacheFile).owner)
        // And a board loaded for a Firebase user is not shown to a user id.
        store.adopt("user_2")
        assertTrue(store.byId.value.isEmpty())
        dir.deleteRecursively()
    }

    @Test fun theSavedBoardIsReadAndWrittenOffTheCallersThreadAndNeverAfterItWasCleared() = runTest {
        val dir = folder()
        val (first, api) = board()
        first.attach("app_1", dir)
        first.load(open)
        val file = first.cacheFile!!
        assertTrue(file.exists())

        val disk = QueuedDisk()
        val store = RequestsStore(storeScope(), disk)
        store.api = { api }
        store.attach("app_1", dir)
        assertNull("nothing is read where attach was called", store.counts.value)
        // The board opened before the saved copy was in, offline.
        api.failure = java.io.IOException("offline")
        store.load(open)
        assertTrue(store.requests(open).isEmpty())
        disk.drain()
        assertEquals("the saved copy shows once it is read", listOf("a", "b"), store.requests(open).map { it.id })
        assertEquals(RequestCounts(2, 5), store.counts.value)

        // A write still waiting when the person signs out must not put their board back.
        api.failure = null
        store.load(open)
        assertEquals("the write waits for the disk", 1, disk.jobs.size)
        store.reset()
        val (write, clear) = disk.jobs.toList()
        disk.jobs.clear()
        clear()
        write()
        assertFalse("a write asked for before the clear never lands after it", file.exists())
        // In the order they were asked for, the same.
        store.watch(open, Any())
        store.sessionStarted()
        advanceUntilIdle()
        store.reset()
        disk.drain()
        assertFalse(file.exists())

        // Signed out while the saved copy was still being read: it is not shown.
        first.sessionStarted()
        first.load(open)
        assertTrue(file.exists())
        val late = RequestsStore(storeScope(), disk)
        late.attach("app_1", dir)
        late.reset()
        disk.drain()
        assertTrue(late.byId.value.isEmpty())
        assertNull(late.counts.value)
        assertFalse(file.exists())

        // `identify` before the saved copy is in: checked against it once it is.
        first.adopt("user_1")
        first.sessionStarted()
        first.load(open)
        assertEquals(RequestsCache.mark("user_1"), RequestsCache.load(file).owner)
        var asked = 0
        val other = RequestsStore(storeScope(), disk)
        other.reconnect = { asked++ }
        other.api = { api }
        other.attach("app_1", dir)
        other.adopt("user_2")
        val before = other.sessionStarting()
        disk.drain()
        assertNull("another person's saved board is not shown", other.counts.value)
        assertFalse(file.exists())
        assertEquals("and a session is asked for, since the one already out can't lift the hold", 1, asked)
        other.sessionStarted(before)
        other.load(open)
        assertTrue(other.requests(open).isEmpty())
        dir.deleteRecursively()
    }

    @Test fun searchesThatLeftTheScreenAreDropped() = runTest {
        val (store, api) = board()
        val hit = FeatureRequest("s", "Dark icons")
        api.pages["open||dark"] = RequestsPage(listOf(hit))
        val viewer = Any()
        store.watch(open, viewer)
        store.load(open)
        store.load(RequestsListKey(RequestsTab.DONE))
        // Typed slowly: each pause is its own search.
        for (q in listOf("d", "da", "dar", "dark")) {
            store.watch(RequestsListKey(query = q), viewer)
            store.load(RequestsListKey(query = q))
        }
        assertEquals(listOf("dark"), store.lists.value.keys.map { it.query }.filter { it.isNotEmpty() })
        assertEquals(hit, store.byId.value["s"])
        // Covered by a request it opened, the board keeps its search for when it is back.
        store.unwatch(viewer)
        assertEquals(listOf("s"), store.requests(RequestsListKey(query = "dark")).map { it.id })
        // The search field is cleared: only the plain lists stay, and they are all a reload fetches.
        val back = Any()
        store.watch(open, back)
        assertEquals(setOf(open, RequestsListKey(RequestsTab.DONE)), store.lists.value.keys)
        assertNull("a row only the search held goes with it", store.byId.value["s"])
        assertEquals(listOf("a", "b"), store.requests(open).map { it.id })
        val before = api.calls.size
        assertTrue(store.hideAuthor(RequestsTarget.Request("b"), "b"))
        advanceUntilIdle()
        assertEquals(listOf("list open votes '' -", "list done votes '' -"), api.calls.drop(before).filter { it.startsWith("list") })
    }

    @Test fun aWriteRefusedForWantOfASessionAsksForOneAndTriesOnceMore() = runTest {
        val (store, api) = board()
        store.load(open)
        api.detail = { RequestDetail(a, emptyList()) }
        store.loadDetail("a")
        var asked = 0
        store.reconnect = {
            asked++
            launch { store.sessionStarted() }
        }
        fun refuse(times: Int = 1) = repeat(times) { api.failures += ApiError(401, "Chat is still connecting") }
        refuse()
        store.create("Title", "")
        assertEquals(1, asked)
        assertEquals(2, api.calls.count { it.startsWith("create") })
        assertEquals("made once", listOf("new", "a", "b"), store.requests(open).map { it.id })
        refuse()
        store.addComment("a", "hi", null)
        assertEquals(2, api.calls.count { it.startsWith("comment") })
        assertEquals(1, store.detail("a").comments.size)
        refuse()
        store.toggleVote("a")
        advanceUntilIdle()
        assertEquals(listOf("vote a true", "vote a true"), api.calls.filter { it.startsWith("vote") })
        assertTrue(store.byId.value["a"]!!.voted)
        assertNull(store.notice.value)
        refuse()
        assertTrue(store.delete(RequestsTarget.Request("b"), "b"))
        assertEquals(4, asked)
        // Refused again with the new session: told, not tried a third time.
        refuse(2)
        try {
            store.create("Again", "")
            fail("should throw")
        } catch (e: ApiError) {
            assertEquals(L10n.text("requestsOffline"), e.message)
        }
        assertEquals(4, api.calls.count { it.startsWith("create") })
        // The session could not start: told, with nothing sent again.
        store.reconnect = { launch { store.sessionFailed() } }
        refuse()
        try {
            store.addComment("a", "again", null)
            fail("should throw")
        } catch (e: ApiError) {
            assertEquals(L10n.text("requestsOffline"), e.message)
        }
        assertEquals(3, api.calls.count { it.startsWith("comment") })
        assertTrue(api.failures.isEmpty())
    }
}
