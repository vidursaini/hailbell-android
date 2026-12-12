package com.hailbell

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone around [RequestTaps]: what is true right now, and what the rules asked for, in order. */
private class FakeHost : RequestTaps.Host {
    /** Where the newest session stands. */
    enum class Session { OUT, STARTED, FAILED }

    override var configured = true
    var session = Session.OUT

    /** The board's setting saved on the phone, and what the server says when a session starts. */
    var saved = true
    var server: Boolean? = null

    /** Shorthand for the tests that don't care how the session answered: it started. */
    var settledNow: Boolean
        get() = session != Session.OUT
        set(value) { session = if (value) Session.STARTED else Session.OUT }
    override val settled: Boolean get() = session != Session.OUT

    /** As Hailbell has it: the server's answer replaces the saved copy when a session starts. */
    override var boardOn: Boolean
        get() = if (session == Session.STARTED) server ?: saved else saved
        set(value) { saved = value; server = null }

    /** Who is using the app. A test that signs people in and out uses a real [Person] here. */
    var people: Person? = null
    var others = 0
    override val person: Int get() = (people?.count ?: 0) + others
    var clock = 0L
    val did = ArrayList<String>()
    private val timers = ArrayList<Pair<Long, () -> Unit>>()

    override fun now() = clock
    override fun open(requestId: String) { did += "open $requestId" }
    override fun otherwise(link: String?, appShown: Boolean) { did += "otherwise ${link ?: "-"}${if (appShown) " (app is up)" else ""}" }
    override fun showApp() { did += "app" }
    override fun later(ms: Long, work: () -> Unit) { timers += (clock + ms) to work }

    /** Moves the clock on and runs the timers that came due. */
    fun pass(ms: Long) {
        clock += ms
        val due = timers.filter { it.first <= clock }
        timers.removeAll(due)
        due.forEach { it.second() }
    }
}

/** A server for one request: it answers, or says 404, and can hold the call open. */
private class OneRequestApi : RequestsApi {
    var gone = false
    var gate: CompletableDeferred<Unit>? = null
    var calls = 0

    override suspend fun request(id: String): RequestDetail {
        calls++
        gate?.await()
        if (gone) throw ApiError(404, "Not found")
        return RequestDetail(FeatureRequest(id, "Dark mode"), emptyList())
    }

    override suspend fun requests(tab: RequestsTab, sort: RequestsSort, query: String, cursor: String?) = RequestsPage(emptyList())
    override suspend fun createRequest(title: String, body: String, anonymous: Boolean, consent: String?) = FeatureRequest("new", title)
    override suspend fun vote(id: String, voted: Boolean) = VoteAnswer(1, voted)
    override suspend fun comment(requestId: String, body: String, parentId: String?, consent: String?) = RequestComment("c", parentId, body, RequestAuthor(you = true))
    override suspend fun delete(target: RequestsTarget) {}
    override suspend fun report(target: RequestsTarget) {}
    override suspend fun hideAuthor(target: RequestsTarget) {}
}

/** A tapped push about a request: reading it, and what the tap does in each state of the app. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushTapsTest {
    private val board = RequestsRoute.Board
    private val chat = RequestsRoute.Chat
    private fun detail(id: String) = RequestsRoute.Detail(id)

    // reading the push

    @Test fun aRequestPushNamesItsRequestInHb() {
        // What the server sends (worker/src/requests-notify.js): data.hb, and the look in data.hb_a.
        val data = mapOf(
            "hb" to """{"n":"rqn_1","request":"req_9"}""",
            "hb_a" to """{"t":"New reply: Dark mode","b":"The team replied to your request.","c":"hailbell_replies","tag":"req_9"}""",
        )
        val hb = Campaigns.parse(data)!!
        assertEquals("req_9", PushTaps.requestId(hb))
        assertTrue(HailbellPush.isHailbell(data))
    }

    @Test fun otherPushesNameNoRequest() {
        assertNull(PushTaps.requestId(Campaigns.parse(mapOf("hb" to """{"n":"ntf_1","u":"app://sale"}"""))))
        assertNull(PushTaps.requestId(Campaigns.parse(mapOf("hb" to """{"n":"rqn_1","request":""}"""))))
        assertNull("a chat reply", PushTaps.requestId(Campaigns.parse(mapOf("hailbell" to "1"))))
        assertNull(PushTaps.requestId(null))
    }

    // the notification

    @Test fun twoPushesAboutOneRequestReplaceEachOther() {
        val look = JSONObject("""{"t":"New reply: Dark mode","c":"hailbell_replies","tag":"req_9"}""")
        val first = JSONObject("""{"n":"rqn_1","request":"req_9"}""")
        val second = JSONObject("""{"n":"rqn_2","request":"req_9"}""")
        assertEquals("hbpush.req_9", Campaigns.notificationTag(first, look))
        assertEquals(Campaigns.notificationTag(first, look), Campaigns.notificationTag(second, look))
        assertTrue(Campaigns.collapses(second, look))
        // The server sent no tag: the request's id stands in.
        assertEquals("hbpush.req_9", Campaigns.notificationTag(second, JSONObject("""{"t":"x"}""")))
        assertEquals("hbpush.req_9", Campaigns.notificationTag(second, null))
        val other = JSONObject("""{"n":"rqn_3","request":"req_10"}""")
        assertEquals("another request keeps its own notification", "hbpush.req_10", Campaigns.notificationTag(other, null))
    }

    @Test fun aCampaignKeepsItsOwnTagRules() {
        val hb = JSONObject("""{"n":"ntf_1"}""")
        assertEquals("hbpush", Campaigns.notificationTag(hb, null))
        assertFalse(Campaigns.collapses(hb, null))
        assertEquals("hbpush.sale", Campaigns.notificationTag(hb, JSONObject("""{"tag":"sale"}""")))
    }

    @Test fun openingTheChatLeavesRequestNotificationsInTheShade() {
        assertTrue(HailbellPush.isReply("hailbell-cv_1", HailbellPush.CHANNEL))
        assertTrue("shown by Android, with no tag", HailbellPush.isReply(null, HailbellPush.CHANNEL))
        assertTrue("before Android 8", HailbellPush.isReply("hailbell-cv_1", null))
        assertFalse(HailbellPush.isReply("hbpush.req_9", HailbellPush.CHANNEL))
        assertFalse(HailbellPush.isReply("hbpush", Campaigns.CHANNEL))
        assertFalse(HailbellPush.isReply(null, null))
    }

    // the tap, by the state of the app

    @Test fun withTheAppRunningTheRequestOpensAtOnce() {
        // In front on another screen, in the background, with the chat open: the session is there.
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        assertEquals(listOf("open req_9"), host.did)
        assertFalse(taps.isWaiting)
        taps.changed()
        host.pass(RequestTaps.PATIENCE)
        assertEquals("a session that answers later opens nothing more", listOf("open req_9"), host.did)
    }

    @Test fun eachTapOpensItsOwnRequest() {
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        taps.tapped("req_10", "rqn_2")
        // The screen is singleTop: the second call moves it to the other request (RequestsRoute.move).
        assertEquals(listOf("open req_9", "open req_10"), host.did)
    }

    @Test fun oneTapReportedTwiceOpensOnce() {
        // The SDK's own notification and the app's push library both report the tap.
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(300)
        taps.tapped("req_9", "rqn_1")
        assertEquals(listOf("open req_9"), host.did)
        // A later push about the same request is another notification, and another tap.
        taps.tapped("req_9", "rqn_2")
        assertEquals(listOf("open req_9", "open req_9"), host.did)
        // And the same one tapped again after a while (an app that keeps its own copy) opens again.
        host.pass(RequestTaps.SAME_TAP)
        taps.tapped("req_9", "rqn_2")
        assertEquals(3, host.did.size)
    }

    @Test fun oneTapReportedTwiceWhileWaitingOpensOnce() {
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        taps.tapped("req_9", "rqn_1")
        host.settledNow = true
        taps.changed()
        assertEquals("the app was asked for once, the request once", listOf("app", "open req_9"), host.did)
    }

    @Test fun aTapThatStartsTheAppWaitsForTheSession() {
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        assertEquals("the app shows meanwhile", listOf("app"), host.did)
        assertTrue(taps.isWaiting)
        taps.changed()
        assertEquals("configured, but the session is still out", listOf("app"), host.did)
        host.pass(800)
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
        taps.changed()
        host.pass(RequestTaps.PATIENCE)
        assertEquals("once", listOf("app", "open req_9"), host.did)
    }

    @Test fun aTapBeforeConfigureWaitsForIt() {
        // React Native configured from JS: the tap starts the app before Hailbell has an App ID.
        val host = FakeHost().apply { configured = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.PATIENCE)
        assertEquals("nothing can be read yet, not even the saved setting", listOf("app"), host.did)
        host.configured = true
        host.pass(500)
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun aSessionThatFailsOpensFromTheSavedSetting() {
        // Offline: the session answers with a failure, and the board's saved setting decides. The
        // request's own screen then offers the retry. The server would have said the board is off
        // by now, which only a session that starts can learn.
        val host = FakeHost().apply { saved = true; server = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.session = FakeHost.Session.FAILED
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun aSessionThatStartsGoesByTheServersAnswerNotTheSavedOne() {
        val host = FakeHost().apply { saved = true; server = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.session = FakeHost.Session.STARTED
        taps.changed()
        assertEquals(listOf("app", "otherwise - (app is up)"), host.did)
        // And the other way: saved off, the server says on.
        val other = FakeHost().apply { saved = false; server = true }
        val more = RequestTaps(other)
        more.tapped("req_9", "rqn_1")
        other.session = FakeHost.Session.FAILED
        more.changed()
        assertEquals("failed: the saved copy says off", listOf("app", "otherwise - (app is up)"), other.did)
    }

    @Test fun aSlowSessionIsNotWaitedForForever() {
        val host = FakeHost().apply { boardOn = true }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.PATIENCE - 1)
        assertEquals(listOf("app"), host.did)
        host.pass(1)
        assertEquals("the saved setting says the board is on", listOf("app", "open req_9"), host.did)
        // The session answers at last: nothing opens twice.
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun twoTapsWhileWaitingOpenOneRequest() {
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        taps.tapped("req_10", "rqn_2")
        host.settledNow = true
        taps.changed()
        assertEquals("the last one tapped", listOf("app", "app", "open req_10"), host.did)
        host.pass(RequestTaps.PATIENCE)
        assertEquals(3, host.did.size)
    }

    @Test fun withTheBoardOffTheTapDoesWhatAnyHailbellPushDoes() {
        val host = FakeHost().apply { settledNow = true; boardOn = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        assertEquals("no link: the app opens, never the chat", listOf("otherwise -"), host.did)
        taps.tapped("req_10", "rqn_2", "app://offers")
        assertEquals(listOf("otherwise -", "otherwise app://offers"), host.did)
    }

    @Test fun theBoardTurnedOffSinceTheLastLaunchLeavesTheAppOpen() {
        val host = FakeHost().apply { boardOn = true }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        // The session answers: Requests is off now.
        host.boardOn = false
        host.settledNow = true
        taps.changed()
        assertEquals("the app is already up; no board opens", listOf("app", "otherwise - (app is up)"), host.did)
        assertFalse(taps.isWaiting)
    }

    @Test fun theBoardTurnedOnSinceTheLastLaunchOpensTheRequest() {
        val host = FakeHost().apply { boardOn = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.boardOn = true
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun signingOutDropsAWaitingTap() {
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        // Hailbell.reset() with someone signed in, or deleteData(): the next session is somebody else's.
        taps.personChanged()
        host.settledNow = true
        taps.changed()
        host.pass(RequestTaps.PATIENCE)
        assertEquals("nothing opens for the next person", listOf("app"), host.did)
        // A tap they make themselves works as ever, the same notification included.
        taps.tapped("req_9", "rqn_1")
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun anotherPersonSigningInDropsAWaitingTap() {
        // identify() for someone else, without a reset() from the app.
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.others++
        host.settledNow = true
        taps.changed()
        assertEquals("the tap was the last person's", listOf("app"), host.did)
        assertFalse(taps.isWaiting)
        host.pass(RequestTaps.PATIENCE)
        assertEquals(listOf("app"), host.did)
    }

    @Test fun aTapThatCouldNotOpenForAMinuteIsDropped() {
        // An app that configures Hailbell only after its own sign-in screen.
        assertEquals("as on iOS", 60_000L, RequestTaps.LIMIT)
        val host = FakeHost().apply { configured = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.LIMIT)
        host.configured = true
        host.settledNow = true
        taps.changed()
        assertEquals("no screen opens long after the tap", listOf("app"), host.did)
        assertFalse(taps.isWaiting)
    }

    @Test fun aTapStillOpensWhenConfigureComesWithinTheMinute() {
        val host = FakeHost().apply { configured = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.LIMIT - 1_000)
        host.configured = true
        taps.sessionAsked()
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun theWaitForASlowSessionStartsWhenTheSessionIsAskedFor() {
        // The tap came before `configure`: the time until then is the app's, not the network's.
        val host = FakeHost().apply { configured = false }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(10_000)
        host.configured = true
        taps.sessionAsked()
        taps.changed()
        assertEquals("the session has its four seconds from here", listOf("app"), host.did)
        host.pass(RequestTaps.PATIENCE - 1)
        assertEquals(listOf("app"), host.did)
        host.pass(1)
        assertEquals("then the saved setting decides", listOf("app", "open req_9"), host.did)
    }

    @Test fun aSessionAskedForAgainDoesNotRestartTheWait() {
        val host = FakeHost()
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.PATIENCE - 500)
        // setMetadata, identify: each asks for a session.
        taps.sessionAsked()
        host.pass(500)
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    // who the tap is for: a tap is dropped only when another person takes over

    private val nobody = Identity()
    private val firebase = Identity(firebaseIdToken = { "token" })

    /** A cold start from the notification: the tap waits, and then the app's own code runs [then]. */
    private fun afterATap(people: Person, then: (RequestTaps) -> Unit): List<String> {
        val host = FakeHost().apply { this.people = people }
        val taps = RequestTaps(host)
        taps.tapped("req_9", "rqn_1")
        then(taps)
        host.settledNow = true
        taps.changed()
        host.pass(RequestTaps.PATIENCE)
        return host.did
    }

    private val opened = listOf("app", "open req_9")
    private val dropped = listOf("app")

    @Test fun aFirebaseIdentifyAfterTheTapKeepsIt() = runTest {
        // The tap starts the app, and the app identifies with Firebase from its first activity.
        // That empties the board every time (RequestsStore.adoptAnyone), and it is the person the
        // tap is for: nobody else was signed in.
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        val store = store(OneRequestApi()).apply { ownerChanged = people::boardWasAnothers }
        assertEquals(opened, afterATap(people) {
            taps = it
            people.identifiedWithFirebase(nobody)
            store.adoptAnyone()
            people.sessionServed(firebase, "cv_1")
        })
        assertEquals(0, people.count)
    }

    @Test fun identifyingTheSameUserAtEveryStartKeepsTheTap() = runTest {
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        val store = store(OneRequestApi()).apply { ownerChanged = people::boardWasAnothers }
        // The board saved from the last run is user_1's.
        store.adopt("user_1")
        assertEquals(opened, afterATap(people) {
            taps = it
            people.identified(nobody, "user_1")
            store.adopt("user_1")
        })
        // Again later in the same run: still nobody else.
        people.identified(Identity(userId = "user_1"), "user_1")
        assertEquals(0, people.count)
    }

    @Test fun signingInOnAnInstallNobodyUsedKeepsTheTap() {
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(opened, afterATap(people) { taps = it; people.identified(nobody, "user_1") })
    }

    @Test fun anotherAccountDropsTheTap() {
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(dropped, afterATap(people) { taps = it; people.identified(Identity(userId = "user_1"), "user_2") })
        assertEquals(1, people.count)
    }

    @Test fun aSavedBoardThatWasSomeoneElsesDropsTheTap() = runTest {
        // Nothing in memory says who was here (a new process), but the saved board does.
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        val store = store(OneRequestApi()).apply { ownerChanged = people::boardWasAnothers }
        store.adopt("user_1")
        assertEquals(dropped, afterATap(people) {
            taps = it
            people.identified(nobody, "user_2")
            store.adopt("user_2")
        })
    }

    @Test fun aFirebaseSignInOverAnotherAccountDropsTheTap() {
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(dropped, afterATap(people) { taps = it; people.identifiedWithFirebase(Identity(userId = "user_1")) })
        val token = Person()
        token.identifiedWithFirebase(Identity(identityToken = "jwt"))
        assertEquals("an identity token names an account too", 1, token.count)
        // And the other way round.
        val back = Person()
        back.identified(firebase, "user_1")
        assertEquals(1, back.count)
    }

    @Test fun anotherFirebaseUserDropsTheTapAndTheSameOneKeepsIt() {
        // The SDK sees only a token: the chat the session answers with tells the users apart.
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        people.identifiedWithFirebase(nobody)
        people.sessionServed(firebase, "cv_1")
        assertEquals(opened, afterATap(people) {
            taps = it
            people.identifiedWithFirebase(firebase)
            people.sessionServed(firebase, "cv_1")
        })
        assertEquals(dropped, afterATap(people) {
            taps = it
            people.identifiedWithFirebase(firebase)
            people.sessionServed(firebase, "cv_2")
        })
        // A session for someone who is not a Firebase user says nothing about Firebase users.
        val count = people.count
        people.sessionServed(nobody, "cv_3")
        assertEquals(count, people.count)
    }

    @Test fun aResetWhileNobodyIsSignedInKeepsTheTap() {
        // An app may call reset() at every start while nobody is signed in.
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(opened, afterATap(people) { taps = it; people.signedOut(nobody, boardOwned = false) })
    }

    @Test fun aResetThatSignsSomeoneOutDropsTheTap() {
        for (was in listOf(Identity(userId = "user_1"), Identity(identityToken = "jwt"), firebase)) {
            lateinit var taps: RequestTaps
            val people = Person { taps.personChanged() }
            assertEquals(dropped, afterATap(people) { taps = it; people.signedOut(was, boardOwned = false) })
        }
        // Nobody in memory, but the board saved by the app's last run was someone's.
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(dropped, afterATap(people) { taps = it; people.signedOut(nobody, boardOwned = true) })
    }

    @Test fun aSignOutForgetsWhichFirebaseUserWasHere() {
        val people = Person()
        people.sessionServed(firebase, "cv_1")
        people.signedOut(firebase, boardOwned = false)
        assertEquals(1, people.count)
        // The next Firebase user is not "another one than cv_1": the sign-out already counted.
        people.identifiedWithFirebase(nobody)
        people.sessionServed(firebase, "cv_2")
        assertEquals(1, people.count)
    }

    @Test fun deletingTheDataDropsTheTapWhoeverWasSignedIn() {
        lateinit var taps: RequestTaps
        val people = Person { taps.personChanged() }
        assertEquals(dropped, afterATap(people) { taps = it; people.deleted() })
    }

    // Flutter and React Native: the app's own code runs after the process starts

    @Test fun aHeldTapWaitsForTheAppsOwnCodeAndItsSession() {
        // The process started with the last App ID and an anonymous session, which has answered.
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.hold()
        taps.tapped("req_9", "rqn_1")
        assertEquals(listOf("app"), host.did)
        // Dart or JS runs: configure, then identify, which starts the signed-in person's session.
        host.pass(900)
        host.settledNow = false
        taps.release()
        assertEquals("that session is still out", listOf("app"), host.did)
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
        // Once released, later taps open at once.
        taps.tapped("req_10", "rqn_2")
        assertEquals(listOf("app", "open req_9", "open req_10"), host.did)
    }

    @Test fun signingInAtLaunchIsNotAnotherPerson() {
        // Dart or JS identifies at launch, with a Firebase token: the person the tap is for.
        val people = Person()
        val host = FakeHost().apply { settledNow = true; this.people = people }
        val taps = RequestTaps(host)
        taps.hold()
        taps.tapped("req_9", "rqn_1")
        people.identifiedWithFirebase(Identity())
        host.settledNow = false
        taps.release()
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    @Test fun aChangeOfPersonDropsAHeldTapToo() {
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.hold()
        taps.tapped("req_9", "rqn_1")
        host.settledNow = false
        taps.release()
        // They sign out before the session answers.
        host.others++
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app"), host.did)
    }

    // React Native: when the wait for JS ends (AppCodeHold)

    /** What the hold was told, and the timers it asked for. */
    private class Holds {
        val said = ArrayList<Boolean>()
        var clock = 0L
        private val timers = ArrayList<Pair<Long, () -> Unit>>()
        val hold = AppCodeHold(hold = { said += it }, later = { ms, work -> timers += (clock + ms) to work })

        fun pass(ms: Long) {
            clock += ms
            val due = timers.filter { it.first <= clock }
            timers.removeAll(due)
            due.forEach { it.second() }
        }
    }

    @Test fun configureFromJsIsNotTheEndOfTheWaitIdentifyIs() {
        // A cold start from the notification: the process, the tapped notification's activity, JS.
        val h = Holds()
        h.hold.processStarted()
        h.hold.screenCreated()
        h.hold.codeStarted()
        assertEquals(listOf(true), h.said)
        // JS calls configure and identify one after the other; they reach the main thread as two posts.
        h.hold.configured()
        assertEquals("the tap still waits: identify has not run", listOf(true), h.said)
        h.hold.identified()
        assertEquals(listOf(true, false), h.said)
        h.pass(AppCodeHold.FALLBACK)
        assertEquals("told once", listOf(true, false), h.said)
    }

    @Test fun anAppThatOnlyConfiguresFromJsWaitsAShortWhile() {
        val h = Holds()
        h.hold.processStarted()
        h.hold.screenCreated()
        h.hold.codeStarted()
        h.hold.configured()
        h.pass(AppCodeHold.AFTER_CONFIGURE - 1)
        assertEquals(listOf(true), h.said)
        h.pass(1)
        assertEquals(listOf(true, false), h.said)
    }

    @Test fun anAppThatSaysNothingFromJsWaitsTwoSeconds() {
        val h = Holds()
        h.hold.processStarted()
        h.hold.screenCreated()
        h.hold.codeStarted()
        h.pass(AppCodeHold.FALLBACK - 1)
        assertEquals(listOf(true), h.said)
        h.pass(1)
        assertEquals(listOf(true, false), h.said)
    }

    @Test fun aBackgroundTaskDoesNotEndTheWaitForTheWholeProcess() {
        // A push wakes the app with no screen: React Native starts, and JS may configure and
        // identify nobody. Minutes later a notification is tapped in that same process.
        val h = Holds()
        h.hold.processStarted()
        h.hold.codeStarted()
        h.hold.configured()
        h.pass(AppCodeHold.FALLBACK)
        h.pass(300_000)
        assertEquals("taps still wait for JS", listOf(true), h.said)
        // The tap: the first activity, and then the app's screen runs identify.
        h.hold.screenCreated()
        assertEquals(listOf(true), h.said)
        h.hold.identified()
        assertEquals(listOf(true, false), h.said)
    }

    @Test fun afterABackgroundTaskJsThatSaysNothingIsWaitedForFromTheFirstScreen() {
        val h = Holds()
        h.hold.processStarted()
        h.hold.codeStarted()
        h.pass(300_000)
        h.hold.screenCreated()
        h.pass(AppCodeHold.FALLBACK - 1)
        assertEquals(listOf(true), h.said)
        h.pass(1)
        assertEquals(listOf(true, false), h.said)
    }

    @Test fun aLaterTapInAProcessThatStartedInTheBackgroundStillWaitsForJs() {
        // The whole of it, with the tap rules: the hold is what the React Native package tells them.
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        val hold = AppCodeHold(hold = { if (it) taps.hold() else taps.release() }, later = { ms, work -> host.later(ms, work) })
        hold.processStarted()
        hold.codeStarted()
        hold.configured()
        host.pass(60_000)
        // The tap, and its activity.
        taps.tapped("req_9", "rqn_1")
        hold.screenCreated()
        assertEquals("waits for JS to sign the person in", listOf("app"), host.did)
        host.settledNow = false
        hold.identified()
        host.settledNow = true
        taps.changed()
        assertEquals(listOf("app", "open req_9"), host.did)
    }

    // HailbellPush.handleTap: what the data is

    @Test fun aTappedPushIsARequestACampaignAReplyOrNotOurs() {
        val request = TappedPush.of(mapOf("hb" to """{"n":"rqn_1","request":"req_9"}"""))
        assertEquals("req_9", PushTaps.requestId((request as TappedPush.Push).hb))
        val campaign = TappedPush.of(mapOf("hb" to """{"n":"ntf_1","u":"app://sale"}""", "hb_s" to "sub_1"))
        assertEquals("sub_1", (campaign as TappedPush.Push).hb.optString("s"))
        assertNull(PushTaps.requestId(campaign.hb))
        assertTrue(TappedPush.of(mapOf("hailbell" to "1", "conversationId" to "cv_1")) is TappedPush.Reply)
        assertTrue(TappedPush.of(mapOf("title" to "Sale")) is TappedPush.NotOurs)
        assertTrue(TappedPush.of(emptyMap()) is TappedPush.NotOurs)
    }

    @Test fun dataWhoseHbCannotBeReadIsNotOursAndNeverOpensTheChat() {
        assertTrue("not JSON", TappedPush.of(mapOf("hb" to "not json")) is TappedPush.NotOurs)
        assertTrue("no notification id", TappedPush.of(mapOf("hb" to """{"request":"req_9"}""")) is TappedPush.NotOurs)
        assertTrue(TappedPush.of(mapOf("hb" to "")) is TappedPush.NotOurs)
        // Only the reply marker opens the chat, whatever else is in the data.
        assertTrue(TappedPush.of(mapOf("hb" to "not json", "hailbell" to "1")) is TappedPush.Reply)
    }

    @Test fun oneCampaignTapReportedTwiceCountsOnce() {
        // PushOpenActivity and HailbellPush.handleTap both report it: one open ping, one link.
        var clock = 0L
        val same = SameTap { clock }
        assertFalse(same.again("ntf_1"))
        clock += 300
        assertTrue(same.again("ntf_1"))
        assertFalse("another campaign", same.again("ntf_2"))
        clock += RequestTaps.SAME_TAP
        assertFalse("the same one, tapped again later", same.again("ntf_2"))
        same.forget()
        assertFalse(same.again("ntf_2"))
    }

    @Test fun aHoldEndsByItselfWhenTheAppsCodeNeverSays() {
        val host = FakeHost().apply { settledNow = true }
        val taps = RequestTaps(host)
        taps.hold()
        taps.tapped("req_9", "rqn_1")
        host.pass(RequestTaps.PATIENCE - 1)
        assertEquals(listOf("app"), host.did)
        host.pass(1)
        assertEquals(listOf("app", "open req_9"), host.did)
        taps.tapped("req_10", "rqn_2")
        assertEquals("the hold is over for good", listOf("app", "open req_9", "open req_10"), host.did)
    }

    // the screens

    @Test fun aRequestPushNeverOpensTheChatWhenTheBoardWentOff() {
        // The board was on when the tap was decided and off when the screen came up.
        assertEquals(RequestsActivity.BoardOff.LEAVE, RequestsActivity.whenBoardOff(fromPush = true))
        // `Hailbell.open` from the app still falls back to the chat, as a chat-only app has it.
        assertEquals(RequestsActivity.BoardOff.CHAT, RequestsActivity.whenBoardOff(fromPush = false))
    }

    @Test fun openingARequestDestroysNothingTheAppPutAboveTheBoard() {
        val flags = PushTaps.OPEN_REQUEST_FLAGS
        assertEquals("a paywall above the Requests screen stays", 0, flags and android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        assertTrue("a Requests screen that is up comes to the front", flags and android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
        assertTrue("and one on top is reused", flags and android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue("started from no activity", flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun aPushedRequestSitsOnTheBoardSoBackIsTheListThenTheApp() {
        val first = RequestsLaunch.resolve(RequestsConfig(RequestsConfig.Mode.REQUESTS_FIRST), HailbellSurface.REQUESTS, "req_9")
        assertEquals(listOf(board, detail("req_9")), RequestsRoute.start(first))
        // Chat first: a request still opens on the board, never on the chat.
        val chatFirst = RequestsLaunch.resolve(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST), HailbellSurface.REQUESTS, "req_9")
        assertEquals(listOf(board, detail("req_9")), RequestsRoute.start(chatFirst))
    }

    @Test fun aBoardThatIsUpMovesToThePushedRequest() {
        val config = RequestsConfig(RequestsConfig.Mode.REQUESTS_FIRST)
        val current = RequestsLaunch.resolve(config)
        val wanted = RequestsLaunch.resolve(config, HailbellSurface.REQUESTS, "req_10")
        // On another request, or on the chat inside the board: one board, one request on it.
        assertEquals(listOf(board, detail("req_10")), RequestsRoute.move(wanted, current))
        // The board was opened from the chat (chat first): the chat stays under it.
        val fromChat = RequestsLaunch.resolve(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST))
        assertEquals(listOf(chat, board, detail("req_10")), RequestsRoute.move(wanted, fromChat))
    }

    @Test fun aRequestThatIsGoneGivesWayToTheList() {
        assertEquals(listOf(board), RequestsRoute.withoutGone(listOf(board, detail("req_9")), "req_9"))
        assertEquals(listOf(chat, board), RequestsRoute.withoutGone(listOf(chat, board, detail("req_9")), "req_9"))
        assertEquals("never an empty screen", listOf(board), RequestsRoute.withoutGone(listOf(detail("req_9")), "req_9"))
        assertNull("the person already left it", RequestsRoute.withoutGone(listOf(board), "req_9"))
        assertNull("they are on another request", RequestsRoute.withoutGone(listOf(board, detail("req_10")), "req_9"))
    }

    private fun TestScope.store(api: RequestsApi) =
        RequestsStore(CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())).apply { this.api = { api } }

    @Test fun thePushedRequestIsFollowedUntilItsLoadEnds() = runTest {
        val api = OneRequestApi().apply { gone = true; gate = CompletableDeferred() }
        val store = store(api)
        val load = PushedRequest()
        assertFalse("nothing asked yet", load.ended(store.detail("req_9")))
        val job = launch { store.loadDetail("req_9") }
        testScheduler.runCurrent()
        assertFalse("the call is out", load.ended(store.detail("req_9")))
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        job.join()
        val state = store.detail("req_9")
        assertTrue(load.ended(state))
        assertTrue("404: the list opens instead", state.gone)
    }

    @Test fun anOlderAnswerInTheStoreIsNotTheLoadsAnswer() = runTest {
        val api = OneRequestApi()
        val store = store(api)
        store.loadDetail("req_9")
        assertTrue(store.detail("req_9").loaded)
        // Later a push about it is tapped, and by now the request was deleted.
        val load = PushedRequest()
        assertFalse("what the store held from before does not count", load.ended(store.detail("req_9")))
        api.gone = true
        api.gate = CompletableDeferred()
        val job = launch { store.loadDetail("req_9") }
        testScheduler.runCurrent()
        assertFalse(load.ended(store.detail("req_9")))
        api.gate!!.complete(Unit)
        advanceUntilIdle()
        job.join()
        assertTrue(load.ended(store.detail("req_9")))
        assertTrue(store.detail("req_9").gone)
    }

    @Test fun aRequestThatLoadsStaysOpen() = runTest {
        val store = store(OneRequestApi())
        val load = PushedRequest()
        assertFalse(load.ended(store.detail("req_9")))
        store.loadDetail("req_9")
        val state = store.detail("req_9")
        assertTrue(load.ended(state))
        assertFalse(state.gone)
    }

    @Test fun aRequestOpenedBeforeItsSessionLoadsWhenTheSessionStarts() = runTest {
        // The board was emptied for another person (reset), and their session has not started: the
        // request waits, and loads with that session. Nothing is asked with the last person's token.
        val api = OneRequestApi()
        val store = store(api)
        store.reset()
        val load = PushedRequest()
        store.loadDetail("req_9")
        assertEquals(0, api.calls)
        assertFalse(load.ended(store.detail("req_9")))
        store.sessionStarted()
        advanceUntilIdle()
        assertEquals(1, api.calls)
        assertTrue(load.ended(store.detail("req_9")))
    }
}
