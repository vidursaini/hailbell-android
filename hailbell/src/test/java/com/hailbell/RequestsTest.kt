package com.hailbell

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The pure rules of Requests: which screen opens, what the server's JSON reads as, and the words. */
class RequestsTest {
    private fun config(mode: RequestsConfig.Mode, label: String? = null) = RequestsConfig(mode, label)

    // which screen opens

    @Test fun chatOnlyAlwaysOpensThePlainChat() {
        for (surface in listOf(null, HailbellSurface.CHAT, HailbellSurface.REQUESTS)) {
            val launch = RequestsLaunch.resolve(null, surface, "req_1")
            assertFalse(launch.board)
            assertEquals(RequestsLaunch.Root.CHAT, launch.root)
            assertFalse(launch.requestsButton)
            assertFalse(launch.chatButton)
            assertNull("a chat-only app ignores the request", launch.requestId)
        }
    }

    @Test fun openFollowsTheMode() {
        val first = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS_FIRST))
        assertTrue(first.board)
        assertEquals(RequestsLaunch.Root.BOARD, first.root)
        assertTrue(first.chatButton)
        assertFalse(first.requestsButton)

        val chat = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST, "Ideas"))
        assertTrue(chat.board)
        assertEquals(RequestsLaunch.Root.CHAT, chat.root)
        assertTrue(chat.requestsButton)
        assertFalse(chat.chatButton)
        assertEquals("Ideas", chat.label)

        val only = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS))
        assertEquals(RequestsLaunch.Root.BOARD, only.root)
        assertFalse("no chat anywhere", only.chatButton)
        assertFalse(only.requestsButton)
    }

    @Test fun openASurfaceDirectly() {
        val chat = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS_FIRST), HailbellSurface.CHAT)
        assertEquals(RequestsLaunch.Root.CHAT, chat.root)
        assertTrue(chat.requestsButton)
        val board = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST), HailbellSurface.REQUESTS)
        assertEquals(RequestsLaunch.Root.BOARD, board.root)
        assertTrue(board.chatButton)
        // The chat is off: the board opens instead.
        val off = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS), HailbellSurface.CHAT)
        assertEquals(RequestsLaunch.Root.BOARD, off.root)
        assertFalse(off.chatButton)
        // Requests is off: the chat opens instead.
        assertFalse(RequestsLaunch.resolve(null, HailbellSurface.REQUESTS).board)
    }

    @Test fun oneRequestOpensOnTheBoard() {
        val launch = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST), HailbellSurface.REQUESTS, "req_9")
        assertEquals(RequestsLaunch.Root.BOARD, launch.root)
        assertEquals("req_9", launch.requestId)
        assertEquals(listOf(RequestsRoute.Board, RequestsRoute.Detail("req_9")), RequestsRoute.start(launch))
    }

    @Test fun eachPlanStartsOnItsFirstScreen() {
        assertEquals(listOf(RequestsRoute.Board), RequestsRoute.start(RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS_FIRST))))
        assertEquals(listOf(RequestsRoute.Chat), RequestsRoute.start(RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST))))
        assertEquals(listOf(RequestsRoute.Board), RequestsRoute.start(RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS))))
    }

    @Test fun aSecondOpenMovesInsideTheScreenWithoutChangingThePlan() {
        val boardFirst = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS_FIRST))
        val chatFirst = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST))
        val only = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS))
        val wantChat = RequestsLaunch.resolve(config(RequestsConfig.Mode.REQUESTS_FIRST), HailbellSurface.CHAT)
        val wantBoard = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST), HailbellSurface.REQUESTS)
        val wantOne = RequestsLaunch.resolve(config(RequestsConfig.Mode.CHAT_FIRST), null, "req_2")

        assertEquals(listOf(RequestsRoute.Board, RequestsRoute.Chat), RequestsRoute.move(wantChat, boardFirst))
        assertEquals(listOf(RequestsRoute.Chat, RequestsRoute.Board), RequestsRoute.move(wantBoard, chatFirst))
        assertEquals(listOf(RequestsRoute.Board), RequestsRoute.move(boardFirst, boardFirst))
        assertEquals(listOf(RequestsRoute.Chat), RequestsRoute.move(chatFirst, chatFirst))
        // A board that opened without the chat never gains it.
        assertEquals(listOf(RequestsRoute.Board), RequestsRoute.move(wantChat, only))
        assertEquals(listOf(RequestsRoute.Board, RequestsRoute.Detail("req_2")), RequestsRoute.move(wantOne, boardFirst))
        assertEquals(listOf(RequestsRoute.Chat, RequestsRoute.Board, RequestsRoute.Detail("req_2")), RequestsRoute.move(wantOne, chatFirst))
    }

    @Test fun aNavigatorStepsBackToItsFirstScreenAndNoFurther() {
        val nav = RequestsNavigator(listOf(RequestsRoute.Board))
        nav.push(RequestsRoute.Detail("a"))
        nav.push(RequestsRoute.Detail("a"))
        assertEquals(2, nav.stack.size)
        assertTrue(nav.forward)
        assertTrue(nav.pop())
        assertFalse(nav.forward)
        assertFalse(nav.pop())
        assertEquals(listOf(RequestsRoute.Board), nav.stack)
        nav.composing = true
        nav.show(listOf(RequestsRoute.Board, RequestsRoute.Chat))
        assertFalse("moving closes the new request sheet", nav.composing)
        for (route in listOf(RequestsRoute.Board, RequestsRoute.Chat, RequestsRoute.Detail("req:1"))) {
            assertEquals(route, RequestsRoute.decode(route.encode()))
        }
        assertNull(RequestsRoute.decode("elsewhere"))
    }

    @Test fun theSavedModeIsReadBackAndClearedWhenRequestsIsTurnedOff() {
        val saved = RequestsConfig.encode(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST, "Ideas", "first"))
        assertEquals(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST, "Ideas", "first"), RequestsConfig.decode(saved))
        assertNull(RequestsConfig.encode(null))
        assertNull(RequestsConfig.decode(null))
        assertNull(RequestsConfig.decode(""))
        assertNull(RequestsConfig.decode("not json"))
        assertNull("a mode added later is chat only", RequestsConfig.decode("""{"mode":"board_tabs"}"""))
        assertEquals("requests.app_1", RequestsConfig.key("app_1"))
    }

    @Test fun theLabelReplacesTheWordRequests() {
        assertEquals("Ideas", RequestsConfig(RequestsConfig.Mode.REQUESTS, "Ideas").title)
        assertEquals(L10n.text("requests"), RequestsConfig(RequestsConfig.Mode.REQUESTS).title)
        assertTrue(RequestsConfig.searchPrompt("Ideas").contains("Ideas"))
        assertEquals(L10n.text("searchRequests"), RequestsConfig.searchPrompt(null))
        assertTrue(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST).hasChat)
        assertFalse(RequestsConfig(RequestsConfig.Mode.REQUESTS).hasChat)
    }

    // what the server sends

    private fun session(requests: String?) = Session.parse(
        JSONObject("""{"token":"t","conversationId":"c","appName":"Acme"${if (requests == null) "" else ""","requests":$requests"""}}"""),
    )

    @Test fun sessionWithoutRequestsIsChatOnly() {
        assertNull(session(null).requests)
        assertNull(session("null").requests)
    }

    @Test fun sessionWithRequests() {
        val r = session("""{"mode":"requests_first","label":" Ideas ","names":"first"}""").requests
        assertEquals(RequestsConfig(RequestsConfig.Mode.REQUESTS_FIRST, "Ideas", "first"), r)
        assertEquals(RequestsConfig.Mode.CHAT_FIRST, session("""{"mode":"chat_first"}""").requests?.mode)
        assertEquals(RequestsConfig.Mode.REQUESTS, session("""{"mode":"requests","label":""}""").requests?.mode)
        assertNull(session("""{"mode":"requests","label":""}""").requests?.label)
    }

    @Test fun aMalformedRequestsFieldNeverFailsTheSession() {
        for (odd in listOf("true", "7", "\"requests\"", "[]", "{}", """{"mode":"tabs"}""", """{"mode":3}""", """{"label":"Ideas"}""")) {
            val s = session(odd)
            assertEquals("t", s.token)
            assertNull(odd, s.requests)
        }
        // Odd extras are dropped; the mode still counts.
        val r = session("""{"mode":"chat_first","label":9,"names":false,"extra":{}}""").requests
        assertEquals(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST), r)
    }

    @Test fun requestDecoding() {
        val r = FeatureRequest.parse(JSONObject(
            """{"id":"req_1","title":"Dark mode","body":"Please","status":"planned","votes":351,"comments":4,"voted":true,"mine":false,
               "pending":false,"team":false,"author":{"name":"Emma","team":false,"you":false},"createdAt":1700000000000}""",
        ))!!
        assertEquals(RequestStatus.PLANNED, r.status)
        assertEquals(351, r.votes)
        assertEquals(4, r.comments)
        assertTrue(r.voted)
        assertEquals("Emma", r.author.name)
        assertEquals(1700000000000.0, r.createdAt, 0.0)
        assertEquals(r, FeatureRequest.parse(r.json()))
    }

    @Test fun anUnknownStatusReadsAsInReview() {
        assertEquals(RequestStatus.IN_REVIEW, FeatureRequest.parse(JSONObject("""{"id":"a","title":"t","status":"shipped_later"}"""))!!.status)
        assertEquals(RequestStatus.IN_REVIEW, FeatureRequest.parse(JSONObject("""{"id":"a","title":"t","status":4}"""))!!.status)
        assertTrue(RequestStatus.COMPLETED.isDone)
        assertTrue(RequestStatus.NOT_PLANNED.isDone)
        assertFalse(RequestStatus.PLANNED.isDone)
    }

    @Test fun aRequestWithOnlyAnIdAndTitleTakesQuietDefaults() {
        val r = FeatureRequest.parse(JSONObject("""{"id":"a","title":"t","votes":"many","comments":-3,"voted":"yes","author":"nobody"}"""))!!
        assertEquals(FeatureRequest("a", "t"), r)
        assertNull(FeatureRequest.parse(JSONObject("""{"title":"t"}""")))
        assertNull(FeatureRequest.parse(JSONObject("""{"id":"a"}""")))
        assertNull(FeatureRequest.parse("a"))
    }

    @Test fun aPageSkipsARequestItCannotRead() {
        val page = RequestsPage.parse(JSONObject(
            """{"requests":[{"id":"a","title":"A"},{"id":7},"x",{"id":"b","title":"B"}],"counts":{"open":74,"done":12},"next":"c2"}""",
        ))
        assertEquals(listOf("a", "b"), page.requests.map { it.id })
        assertEquals(RequestCounts(74, 12), page.counts)
        assertEquals("c2", page.next)
        val last = RequestsPage.parse(JSONObject("""{"requests":[],"next":null}"""))
        assertNull(last.next)
        assertNull(last.counts)
    }

    @Test fun commentAndAuthorDecoding() {
        val d = RequestDetail.parse(JSONObject(
            """{"request":{"id":"a","title":"A"},"comments":[
               {"id":"c1","parentId":null,"body":"Yes","author":{"name":null,"team":true,"you":false},"pending":false,"createdAt":5},
               {"id":"c2","parentId":"c1","body":"Me too","author":{"you":true},"pending":true,"createdAt":6},
               {"body":"no id"}]}""",
        ))
        assertEquals(2, d.comments.size)
        assertNull(d.comments[0].parentId)
        assertEquals("c1", d.comments[1].parentId)
        assertTrue(d.comments[1].pending)
        assertEquals("Acme", d.comments[0].author.displayName("Acme"))
        assertEquals(L10n.text("anonymous"), RequestAuthor(team = true).displayName(""))
        assertEquals(L10n.text("you"), d.comments[1].author.displayName("Acme"))
        assertEquals("Olivia", RequestAuthor("Olivia").displayName("Acme"))
        assertEquals(L10n.text("anonymous"), RequestAuthor().displayName("Acme"))
        assertEquals(RequestAuthor("Olivia", team = true), RequestAuthor.parse(RequestAuthor("Olivia", team = true).json()))
    }

    // rules

    @Test fun oneTapFlipsTheVoteAndTheCount() {
        val r = FeatureRequest("a", "t", votes = 3)
        assertEquals(4, r.togglingVote().votes)
        assertTrue(r.togglingVote().voted)
        assertEquals(r, r.togglingVote().togglingVote())
        assertEquals(0, FeatureRequest("a", "t", votes = 0, voted = true).togglingVote().votes)
    }

    @Test fun aReplyToAReplyAttachesToItsParent() {
        assertEquals("c1", RequestComment("c1", body = "").parentForReply)
        assertEquals("c1", RequestComment("c2", parentId = "c1", body = "").parentForReply)
    }

    @Test fun threadsGroupRepliesUnderTheirParentOldestFirst() {
        val threads = CommentThread.build(listOf(
            RequestComment("c1", body = "one"),
            RequestComment("c2", body = "two"),
            RequestComment("r1", parentId = "c1", body = "a"),
            RequestComment("r2", parentId = "r1", body = "a reply to a reply"),
            RequestComment("r3", parentId = "c2", body = "b"),
            RequestComment("r4", parentId = "gone", body = "its parent was deleted"),
            RequestComment("r5", parentId = "c1", body = "c"),
        ))
        assertEquals(listOf("c1", "c2", "r4"), threads.map { it.id })
        assertEquals(listOf("r1", "r2", "r5"), threads[0].replies.map { it.id })
        assertEquals(listOf("r3"), threads[1].replies.map { it.id })
        assertTrue(threads[2].replies.isEmpty())
    }

    @Test fun theListCacheRoundTrip() {
        val folder = File(System.getProperty("java.io.tmpdir"), "hailbell-requests-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val file = RequestsCache.file("app_1/../x", folder)!!
            assertEquals("hailbell-requests-app_1x.json", file.name)
            assertEquals(folder, file.parentFile)
            assertNull(RequestsCache.file("app_1", null))
            val key = RequestsCache.key(RequestsTab.OPEN, RequestsSort.VOTES)
            val cache = RequestsCache(mapOf(key to listOf(FeatureRequest("a", "A", votes = 2, voted = true))), RequestCounts(3, 1), RequestsCache.mark("user_1"))
            cache.save(file)
            assertEquals(cache, RequestsCache.load(file))
            assertFalse("the user id itself is not on disk", file.readText().contains("user_1"))
            assertEquals(64, RequestsCache.mark("user_1").length)
            file.writeText("{half")
            assertEquals(RequestsCache(), RequestsCache.load(file))
            RequestsCache.clear(file)
            assertFalse(file.exists())
            assertEquals(RequestsCache(), RequestsCache.load(file))
            // Search results are never saved.
            assertNull(RequestsListKey(query = "dark").cacheKey)
            assertEquals("done|new", RequestsListKey(RequestsTab.DONE, RequestsSort.NEW).cacheKey)
        } finally {
            folder.listFiles()?.forEach { it.delete() }
            folder.delete()
        }
    }

    @Test fun countsAndPlurals() {
        assertEquals("351", RequestsFormat.count(351))
        assertEquals("999", RequestsFormat.count(999))
        assertEquals("1K", RequestsFormat.count(1000))
        assertEquals("1.2K", RequestsFormat.count(1234))
        assertEquals("15K", RequestsFormat.count(15_000))
        assertEquals("120K", RequestsFormat.count(120_900))
        assertEquals("3.4M", RequestsFormat.count(3_400_000))
        assertEquals(L10n.text("votesOne"), RequestsFormat.votes(1))
        assertEquals(L10n.text("votesMany", mapOf("n" to "0")), RequestsFormat.votes(0))
        assertEquals(L10n.text("commentsMany", mapOf("n" to "2")), RequestsFormat.comments(2))
        assertEquals(L10n.text("commentsOne"), RequestsFormat.comments(1))
        assertEquals(L10n.text("tabOpen"), RequestsFormat.tabTitle(RequestsTab.OPEN, null))
        assertTrue(RequestsFormat.tabTitle(RequestsTab.DONE, RequestCounts(74, 12)).contains("12"))
        assertEquals(RequestCounts(1, 0), RequestCounts(0, 0).adding(RequestsTab.OPEN, 1))
        assertEquals(RequestCounts(0, 0), RequestCounts(0, 0).adding(RequestsTab.DONE, -1))
    }

    @Test fun talkBackReadsTheVoteButton() {
        val read = RequestsFormat.voteLabel(351, true)
        assertTrue(read.startsWith(L10n.text("vote") + ", "))
        assertTrue(read.contains("351"))
        assertTrue(read.endsWith(L10n.text("voted").lowercase()))
        assertFalse(RequestsFormat.voteLabel(1, false).contains(L10n.text("voted").lowercase() + ","))
    }

    @Test fun everyLanguageHasEveryRequestsString() {
        val english = L10n.requestsTable["en"]!!
        assertEquals(14, L10n.requestsTable.size)
        assertTrue(english.size >= 59)
        for ((lang, strings) in L10n.requestsTable) {
            assertEquals("$lang keys", english.keys, strings.keys)
            for ((key, value) in strings) {
                assertTrue("$lang.$key is empty", value.isNotBlank())
                // The same blanks to fill as English, so a count or a name is never left out.
                val blanks = Regex("\\{(\\w+)\\}")
                assertEquals("$lang.$key", blanks.findAll(english[key]!!).map { it.value }.toSet(), blanks.findAll(value).map { it.value }.toSet())
            }
        }
        // The words the screens share with the chat exist in each of those languages too.
        for (lang in L10n.requestsTable.keys) for (key in listOf("you", "reply", "replyingTo", "cancelReply", "send", "cancel", "close")) {
            assertNotNull("$lang.$key", L10n.text(key, emptyMap(), lang).takeIf { it != key })
        }
    }

    @Test fun idsAreSentAsOnePathSegment() {
        assertEquals("req_1", RequestsFormat.segment("req_1"))
        assertEquals("a%2Fb%3Fc%20d%23e", RequestsFormat.segment("a/b?c d#e"))
        assertEquals("""{"requestId":"r"}""", RequestsTarget.Request("r").body().toString())
        assertEquals("""{"commentId":"c"}""", RequestsTarget.Comment("c").body().toString())
    }
}
