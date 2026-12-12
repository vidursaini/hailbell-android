package com.hailbell

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The server and the app around a session, for [Sessions]' tests. Every session the SDK starts goes
 * through [Sessions.refresh], which is what `Hailbell.refreshSession` calls, so these tests run the
 * code the app runs, with this in place of the network and the screens.
 */
private class FakeServer : Sessions.Host {
    class Call(val identity: Identity, val profile: PublicProfile?, val idToken: String?, val at: Long) {
        /** What goes over the wire, built by the real client's code. */
        val body: JSONObject get() = Client.sessionBody("app_1", "INSTALL", emptyMap(), "America/Chicago", identity, profile)
        val saysNothingAboutAProfile: Boolean get() = !body.has("profile")
    }

    /** Each request as it reached the server, in order. */
    val calls = ArrayList<Call>()

    /** Set to hold the next requests open: each takes the first of these and waits for it. */
    val held = ArrayDeque<CompletableDeferred<Unit>>()

    /** Each request takes the first of these and fails with it. */
    val failures = ArrayDeque<Exception>()

    /** A request this is true for fails (offline). */
    var offlineFor: (Call) -> Boolean = { false }

    /** What the server would show as this person's name: their public name, else this. */
    var firstName: String? = "Emma"
    var clock: () -> Long = { 0 }

    /** The chat the server answers with: one per person, here by Firebase token. */
    var chatOf: (idToken: String?) -> String = { "c" }

    var asked = 0
    val started = ArrayList<Session>()
    val failed = ArrayList<Exception>()
    var answered = 0
    var served = 0

    fun hold() = CompletableDeferred<Unit>().also(held::add)

    override fun asked(): Int = ++asked

    override suspend fun start(identity: Identity, profile: PublicProfile?, idToken: String?): Session {
        calls += Call(identity, profile, idToken, clock())
        held.removeFirstOrNull()?.await()
        failures.removeFirstOrNull()?.let { throw it }
        if (offlineFor(calls.last())) throw java.io.IOException("offline")
        val postAs = profile?.name ?: firstName
        val requests = JSONObject().put("mode", "requests").put("names", "profile").putOpt("postAs", postAs).putOpt("postAsPhoto", profile?.photoUrl)
        return Session.parse(JSONObject().put("token", "t${calls.size}").put("conversationId", chatOf(idToken)).put("requests", requests))
    }

    override fun started(session: Session, identity: Identity, board: Int) { started += session }
    override fun failed(error: Exception, board: Int) { failed += error }
    override fun answered() { answered++ }
    override suspend fun served() { served++ }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionsTest {
    private val photo = "https://cdn.example.com/u/night-owl.jpg"
    private val owl = PublicProfile("Night Owl 42", photo)
    private val fox = PublicProfile("River Fox 7")

    /** The phone's storage for the profile. */
    private class Disk(var saved: String? = null) {
        var writes = 0
    }

    private fun TestScope.app(disk: Disk = Disk()): Pair<Sessions, FakeServer> {
        val server = FakeServer()
        server.clock = { currentTime }
        val sessions = Sessions { server }
        sessions.attachProfile({ disk.saved }, { disk.saved = it; disk.writes++ })
        return sessions to server
    }

    /** What `Hailbell.setProfile` does once configured. */
    private suspend fun Sessions.setProfileAndRefresh(profile: PublicProfile) {
        if (setProfile(profile)) refresh()
    }

    /** A session the test does not wait for, as the app's calls start them. Cancelled when the test ends. */
    private fun TestScope.inBackground(sessions: Sessions) {
        backgroundScope.launch { sessions.refresh() }
        runCurrent()
    }

    // a session, start to end

    @Test fun aSessionStartsAndTheAppHearsOfIt() = runTest {
        val (sessions, server) = app()
        assertFalse(sessions.settled)
        sessions.refresh()
        assertEquals(1, server.calls.size)
        assertTrue(server.calls[0].saysNothingAboutAProfile)
        assertEquals(listOf("t1"), server.started.map { it.token })
        assertEquals(PostingName.Known("Emma"), sessions.postingName.state.value)
        assertTrue(sessions.settled)
        assertEquals(1, sessions.answers.value)
        assertEquals(1, server.answered)
        assertEquals(1, server.served)
    }

    @Test fun aSessionThatFailsIsReportedAndSettlesToo() = runTest {
        val (sessions, server) = app()
        server.failures += java.io.IOException("offline")
        sessions.refresh()
        assertEquals(1, server.failed.size)
        assertTrue(server.started.isEmpty())
        assertTrue(sessions.settled)
        assertEquals(PostingName.Unknown, sessions.postingName.state.value)
        assertEquals(0, server.served)
    }

    @Test fun beforeConfigureNothingIsAskedFor() = runTest {
        val sessions = Sessions { null }
        assertTrue(sessions.setProfile(owl))
        sessions.refresh()
        assertFalse(sessions.settled)
        assertEquals(owl, sessions.profile.current)
    }

    @Test fun onlyTheNewestSessionsAnswerCounts() = runTest {
        val (sessions, server) = app()
        val first = server.hold()
        inBackground(sessions)
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.refresh()
        assertEquals(listOf("t2"), server.started.map { it.token })
        first.complete(Unit)
        runCurrent()
        assertEquals("the older one answered late, for nobody", listOf("t2"), server.started.map { it.token })
        assertEquals(1, sessions.answers.value)
    }

    @Test fun aFirebaseTokenIsFetchedForEachSessionAndAFailedFetchFailsIt() = runTest {
        val (sessions, server) = app()
        var fetches = 0
        sessions.identifiedWithFirebase("Emma Johnson", null) { "id-token-${++fetches}" }
        sessions.refresh()
        sessions.refresh()
        assertEquals(listOf<String?>("id-token-1", "id-token-2"), server.calls.map { it.idToken })
        sessions.identifiedWithFirebase("Emma Johnson", null) { throw IllegalStateException("Firebase is busy") }
        sessions.refresh()
        assertEquals("never the anonymous chat instead", 2, server.calls.size)
        assertTrue(server.failed.single() is java.io.IOException)
        // No token at all: they signed out.
        sessions.identifiedWithFirebase(null, null) { null }
        sessions.refresh()
        assertNull(server.calls.last().idToken)
    }

    // the profile rides on the session

    @Test fun aProfileGoesWithEverySessionOnceSet() = runTest {
        val disk = Disk()
        val (sessions, server) = app(disk)
        sessions.setProfileAndRefresh(owl)
        sessions.addMetadata(mapOf("plan" to "pro"))
        sessions.refresh()
        assertEquals(listOf<PublicProfile?>(owl, owl), server.calls.map { it.profile })
        assertEquals("Night Owl 42", server.calls[1].body.getJSONObject("profile").getString("name"))
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
        // The same values again: no session.
        sessions.setProfileAndRefresh(PublicProfile.clean(" Night Owl 42 ", photo))
        assertEquals(2, server.calls.size)
        // And at the next launch, from the phone's copy.
        val (next, later) = app(disk)
        next.refresh()
        assertEquals(owl, later.calls.single().profile)
    }

    @Test fun onlySetProfileWithNothingTellsTheServerToClearAndItSaysSoOnce() = runTest {
        val (sessions, server) = app()
        sessions.setProfileAndRefresh(owl)
        sessions.setProfileAndRefresh(PublicProfile.clean(null, null))
        val clear = server.calls[1].body.getJSONObject("profile")
        assertTrue(clear.isNull("name") && clear.isNull("photoUrl"))
        sessions.refresh()
        assertTrue("said once", server.calls[2].saysNothingAboutAProfile)
    }

    @Test fun aClearThatFailedIsSaidAgainToTheSamePerson() = runTest {
        val (sessions, server) = app()
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.setProfileAndRefresh(owl)
        server.failures += java.io.IOException("offline")
        sessions.setProfileAndRefresh(PublicProfile())
        // The retry, for the same person.
        sessions.refresh()
        assertEquals(PublicProfile(), server.calls.last().profile)
        sessions.refresh()
        assertTrue(server.calls.last().saysNothingAboutAProfile)
    }

    // setProfile and the name the form remembers (the 1.9.0 rule)

    @Test fun setProfileForgetsTheRememberedNameAndAnOlderAnswerCannotPutItBack() = runTest {
        val (sessions, server) = app()
        sessions.refresh()
        assertEquals(PostingName.Known("Emma"), sessions.postingName.state.value)
        // A session with the old name is still out when the app sets a profile.
        val old = server.hold()
        inBackground(sessions)
        assertTrue(sessions.setProfile(owl))
        assertEquals("Post waits from here", PostingName.Unknown, sessions.postingName.state.value)
        val new = server.hold()
        inBackground(sessions)
        old.complete(Unit)
        runCurrent()
        assertEquals("the older session answered 'Emma': too late to count", PostingName.Unknown, sessions.postingName.state.value)
        assertFalse(sessions.settled)
        new.complete(Unit)
        runCurrent()
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
        assertTrue(sessions.settled)
    }

    @Test fun theSameProfileAgainKeepsTheRememberedName() = runTest {
        val (sessions, _) = app()
        sessions.setProfileAndRefresh(owl)
        assertFalse(sessions.setProfile(owl))
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
    }

    // the order requests reach the server in

    @Test fun aSessionWithANewProfileWaitsForTheRequestStillOutWithTheOldOne() = runTest {
        val (sessions, server) = app(Disk(fox.json().toString()))
        // configure's session, with the profile saved at the last launch, is slow to be answered.
        val first = server.hold()
        inBackground(sessions)
        assertTrue(sessions.setProfile(owl))
        inBackground(sessions)
        assertEquals("the new one has not gone yet", listOf<PublicProfile?>(fox), server.calls.map { it.profile })
        // It goes the moment the old one is answered, not after the longest wait.
        advanceTimeBy(300)
        first.complete(Unit)
        runCurrent()
        assertEquals(listOf<PublicProfile?>(fox, owl), server.calls.map { it.profile })
        assertEquals(300, server.calls[1].at)
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
    }

    @Test fun aSessionOvertakenWhileItWaitedIsNotSentAtAll() = runTest {
        val (sessions, server) = app(Disk(fox.json().toString()))
        val first = server.hold()
        inBackground(sessions)
        // Two changes while the first request is out: only the last one's session may go.
        assertTrue(sessions.setProfile(PublicProfile("Night Owl 41")))
        inBackground(sessions)
        assertTrue(sessions.setProfile(owl))
        inBackground(sessions)
        first.complete(Unit)
        runCurrent()
        assertEquals("the one in between never reached the server", listOf<PublicProfile?>(fox, owl), server.calls.map { it.profile })
        assertEquals(listOf("t2"), server.started.map { it.token })
        assertEquals(1, sessions.answers.value)
    }

    @Test fun aRequestThatNeverAnswersHoldsANewerSessionOnlyForTheBound() = runTest {
        val (sessions, server) = app(Disk(fox.json().toString()))
        server.hold() // never completed: a request the network swallowed
        inBackground(sessions)
        assertTrue(sessions.setProfile(owl))
        inBackground(sessions)
        advanceTimeBy(ProfileFlights.BOUND - 1)
        runCurrent()
        assertEquals(1, server.calls.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf<PublicProfile?>(fox, owl), server.calls.map { it.profile })
        assertEquals(ProfileFlights.BOUND, server.calls[1].at)
        assertTrue("the person has their chat and board", sessions.settled)
        // The stuck request is given up on: the next change does not wait for it again.
        sessions.setProfileAndRefresh(PublicProfile("Night Owl 43"))
        assertEquals(ProfileFlights.BOUND, server.calls[2].at)
    }

    @Test fun aTokenFunctionThatNeverReturnsHoldsNobodyUp() = runTest {
        val (sessions, server) = app()
        sessions.setProfile(owl)
        // The app's own function hangs (Firebase never answers). Its session is out with the profile.
        sessions.identifiedWithFirebase("Emma Johnson", null) { awaitCancellation() }
        inBackground(sessions)
        assertTrue("nothing was sent for it", server.calls.isEmpty())
        // They sign out. The next session carries no profile, which is not what the stuck one has.
        sessions.reset()
        inBackground(sessions)
        assertEquals("it went at once", 1, server.calls.size)
        assertEquals(0, server.calls[0].at)
        assertTrue(server.calls[0].saysNothingAboutAProfile)
        assertTrue(sessions.settled)
        advanceTimeBy(ProfileFlights.BOUND * 4)
        runCurrent()
        assertEquals("and the stuck one is never sent", 1, server.calls.size)
    }

    @Test fun aSlowTokenFunctionCannotSendAnOlderProfileAfterANewerOne() = runTest {
        val (sessions, server) = app()
        sessions.setProfile(fox)
        sessions.identifiedWithFirebase("Emma Johnson", null) {
            delay(5_000)
            "id-token"
        }
        // The first session is still fetching its token when the profile changes.
        inBackground(sessions)
        assertTrue(sessions.setProfile(owl))
        inBackground(sessions)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("only the newer session was sent", listOf<PublicProfile?>(owl), server.calls.map { it.profile })
    }

    // another person takes over: the profile is forgotten, and nothing is sent about it

    private suspend fun TestScope.signedInWithAProfile(disk: Disk = Disk()): Pair<Sessions, FakeServer> {
        val (sessions, server) = app(disk)
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.setProfileAndRefresh(owl)
        assertEquals(owl, server.calls.last().profile)
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
        return sessions to server
    }

    private fun assertForgotten(sessions: Sessions, server: FakeServer, disk: Disk) {
        assertNull(sessions.profile.current)
        assertNull("gone from the phone too", disk.saved)
        assertTrue("the session says nothing about a profile: ${server.calls.last().body}", server.calls.last().saysNothingAboutAProfile)
    }

    @Test fun resetForgetsTheProfileAndSendsNothingAboutIt() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        sessions.reset()
        assertEquals("the name went with them", PostingName.Unknown, sessions.postingName.state.value)
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        assertEquals(Identity(), server.calls.last().identity)
        // And none of the sessions after it either, until the app sets one again.
        sessions.refresh()
        assertTrue(server.calls.last().saysNothingAboutAProfile)
        sessions.setProfileAndRefresh(fox)
        assertEquals(fox, server.calls.last().profile)
    }

    @Test fun deleteDataForgetsTheProfileAndSendsNothingAboutIt() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        sessions.deleted()
        assertEquals(PostingName.Unknown, sessions.postingName.state.value)
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        assertNull(server.calls.last().identity.userId)
    }

    @Test fun identifyAsAnotherPersonForgetsTheProfileAndSendsNothingAboutIt() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        sessions.identified("u2", "James Miller", null, null)
        assertEquals(PostingName.Unknown, sessions.postingName.state.value)
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        assertEquals("u2", server.calls.last().identity.userId)
        // Their own profile, set after identify, is theirs.
        sessions.setProfileAndRefresh(fox)
        assertEquals(fox, server.calls.last().profile)
    }

    @Test fun aFirebaseUserInPlaceOfANamedOneForgetsTheProfileToo() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        sessions.identifiedWithFirebase("James Miller", null) { "id-token" }
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        // And the other way round.
        sessions.setProfileAndRefresh(fox)
        sessions.identified("u3", "Olivia Davis", null, null)
        sessions.refresh()
        assertForgotten(sessions, server, disk)
    }

    @Test fun signingInKeepsTheProfile() = runTest {
        val disk = Disk()
        val (sessions, server) = app(disk)
        // Set while nobody is signed in, as the contract allows.
        sessions.setProfileAndRefresh(owl)
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.refresh()
        assertEquals(owl, sessions.profile.current)
        assertEquals(owl, server.calls.last().profile)
        assertEquals("u1", server.calls.last().body.getString("userId"))
        assertEquals("Night Owl 42", server.calls.last().body.getJSONObject("profile").getString("name"))
        // The same person again, as an app that identifies at every resume does.
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertEquals(owl, PublicProfile.decode(disk.saved))
    }

    @Test fun signingInWithFirebaseKeepsTheProfile() = runTest {
        val (sessions, server) = app()
        sessions.setProfileAndRefresh(owl)
        sessions.identifiedWithFirebase("Emma Johnson", null) { "id-token" }
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
        // identify again with a new token function (every resume): the phone can't see another person in that.
        sessions.identifiedWithFirebase("Emma Johnson", null) { "id-token-2" }
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
    }

    // the app is closed and opened again: who the profile was set for is saved with it

    @Test fun afterARelaunchAnotherUserIsNotSentTheLastOnesProfile() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        // The app never called reset(). It is closed, and opens for someone else.
        val (next, server) = app(disk)
        // configure's own session, before the app's identify: anonymous, and not the owner's.
        next.refresh()
        assertTrue(server.calls.last().saysNothingAboutAProfile)
        server.firstName = "Ben"
        next.identified("ben", "Ben Carter", null, null)
        assertNull("forgotten before any session is built", next.profile.current)
        next.refresh()
        assertForgotten(next, server, disk)
        assertEquals("ben", server.calls.last().identity.userId)
        assertTrue("no session of this launch carried it", server.calls.all { it.saysNothingAboutAProfile })
        assertEquals("Ben shows his own first name", PostingName.Known("Ben"), next.postingName.state.value)
    }

    @Test fun anIdentifyBeforeConfigureIsJudgedAgainstTheSavedProfileToo() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val server = FakeServer()
        val next = Sessions { server }
        next.identified("ben", "Ben Carter", null, null)
        next.attachProfile({ disk.saved }, { disk.saved = it })
        next.refresh()
        assertForgotten(next, server, disk)
    }

    @Test fun aProfileThatCameBackAfterBeingForgottenIsDiscardedAtTheNextLaunch() = runTest {
        val disk = Disk()
        val (sessions, _) = signedInWithAProfile(disk)
        val before = disk.saved
        sessions.identified("ben", "Ben Carter", null, null)
        assertNull(disk.saved)
        // The app was killed before the phone wrote that down: the old copy is back.
        disk.saved = before
        val (next, server) = app(disk)
        next.identified("ben", "Ben Carter", null, null)
        next.refresh()
        assertForgotten(next, server, disk)
    }

    @Test fun afterARelaunchTheSameUserKeepsTheirProfile() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val (next, server) = app(disk)
        next.identified("u1", "Emma Johnson", null, null)
        next.refresh()
        assertEquals(owl, next.profile.current)
        assertEquals(owl, server.calls.last().profile)
        assertEquals("u1", server.calls.last().body.getString("userId"))
        assertEquals("Night Owl 42", server.calls.last().body.getJSONObject("profile").getString("name"))
        assertEquals(owl, PublicProfile.decode(disk.saved))
    }

    @Test fun aSignedOutProfileIsKeptThroughARelaunchAndASignIn() = runTest {
        val disk = Disk()
        val (sessions, _) = app(disk)
        sessions.setProfileAndRefresh(owl)
        val (next, server) = app(disk)
        // Still nobody signed in: it goes with the anonymous session, as before.
        next.refresh()
        assertEquals(owl, server.calls.last().profile)
        next.identified("u1", "Emma Johnson", null, null)
        next.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertEquals("u1", server.calls.last().identity.userId)
        // And it is Emma's from here on: another user at the launch after does not get it.
        val (later, last) = app(disk)
        later.identified("ben", "Ben Carter", null, null)
        later.refresh()
        assertForgotten(later, last, disk)
    }

    @Test fun aProfileSavedWithoutAnOwnerCountsAsSignedOut() = runTest {
        val disk = Disk(owl.json().toString())
        val (sessions, server) = app(disk)
        sessions.identified("u1", "Emma Johnson", null, null)
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
    }

    // the app is opened again and calls setProfile before identify, as many do

    @Test fun afterARelaunchTheSameValuesBeforeIdentifyChangeNothing() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val saved = disk.saved
        val writes = disk.writes
        val (next, server) = app(disk)
        next.refresh()
        assertEquals(PostingName.Known("Emma"), next.postingName.state.value)
        // setProfile with what the phone holds already, before the app has said who is here.
        next.setProfileAndRefresh(owl)
        assertEquals("no session for it", 1, server.calls.size)
        assertEquals("nothing was written", writes, disk.writes)
        assertEquals("it is still u1's", saved, disk.saved)
        assertEquals("the remembered name is kept", PostingName.Known("Emma"), next.postingName.state.value)
        next.addMetadata(mapOf("plan" to "pro"))
        next.refresh()
        assertTrue("the signed-out sessions say nothing about it", server.calls.all { it.saysNothingAboutAProfile })
        next.identified("u1", "Emma Johnson", null, null)
        next.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertEquals("u1", server.calls.last().identity.userId)
        assertEquals(3, server.calls.size)
        assertEquals(writes, disk.writes)
        // And another user instead still finds it u1's, and is not sent it.
        val (other, last) = app(disk)
        other.setProfileAndRefresh(owl)
        other.identified("ben", "Ben Carter", null, null)
        other.refresh()
        assertForgotten(other, last, disk)
    }

    @Test fun afterARelaunchTheSameValuesBeforeAFirebaseIdentifyChangeNothing() = runTest {
        val disk = Disk()
        firebaseUserWithAProfile(disk)
        val saved = disk.saved
        val writes = disk.writes
        val (next, server) = app(disk)
        next.refresh()
        next.setProfileAndRefresh(owl)
        assertEquals("no session for it", 1, server.calls.size)
        assertTrue(server.calls.last().saysNothingAboutAProfile)
        next.identifiedWithFirebase("Emma Johnson", null) { "token-a" }
        next.refresh()
        assertEquals(listOf<PublicProfile?>(null, owl), server.calls.map { it.profile })
        assertEquals("token-a", server.calls.last().idToken)
        assertEquals("nothing was written", writes, disk.writes)
        assertEquals(saved, disk.saved)
    }

    @Test fun theSameValuesBeforeConfigureChangeNothingEither() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val saved = disk.saved
        val writes = disk.writes
        val server = FakeServer()
        val next = Sessions { server }
        next.setProfile(owl)
        next.attachProfile({ disk.saved }, { disk.saved = it; disk.writes++ })
        next.refresh()
        assertTrue("configure's signed-out session says nothing about it", server.calls.last().saysNothingAboutAProfile)
        next.identified("u1", "Emma Johnson", null, null)
        next.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertEquals(writes, disk.writes)
        assertEquals(saved, disk.saved)
    }

    @Test fun afterARelaunchNewValuesBeforeIdentifyGoWithTheSignIn() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val (next, server) = app(disk)
        next.refresh()
        // A new name, before the app has said who is here.
        next.setProfileAndRefresh(fox)
        assertEquals("no session for it yet", 1, server.calls.size)
        assertEquals("saved, as a signed-out person's", fox, PublicProfile.decode(disk.saved))
        assertNull(ProfileOwner.decode(disk.saved))
        // Changed again, and other sessions of this launch: still nothing goes with nobody signed in.
        next.setProfileAndRefresh(PublicProfile("River Fox 8"))
        next.setProfileAndRefresh(fox)
        next.addMetadata(mapOf("plan" to "pro"))
        next.refresh()
        assertEquals(2, server.calls.size)
        assertTrue(server.calls.all { it.saysNothingAboutAProfile })
        next.identified("u1", "Emma Johnson", null, null)
        next.refresh()
        assertEquals(fox, server.calls.last().profile)
        assertEquals("u1", server.calls.last().identity.userId)
        assertEquals("and it is u1's", "u:u1", ProfileOwner.decode(disk.saved))
    }

    @Test fun newValuesBeforeConfigureWaitForIdentifyToo() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val server = FakeServer()
        val next = Sessions { server }
        next.setProfile(fox)
        next.attachProfile({ disk.saved }, { disk.saved = it })
        next.refresh()
        assertTrue(server.calls.last().saysNothingAboutAProfile)
        next.identifiedWithFirebase("Ben Carter", null) { "token-b" }
        next.refresh()
        assertEquals("set in this launch, for whoever it names", fox, server.calls.last().profile)
    }

    @Test fun newValuesThatWaitedForAnIdentifyThatNeverCameGoAtTheNextLaunch() = runTest {
        val disk = Disk()
        signedInWithAProfile(disk)
        val (next, server) = app(disk)
        next.refresh()
        next.setProfileAndRefresh(fox)
        next.refresh()
        assertTrue(server.calls.all { it.saysNothingAboutAProfile })
        // Nobody signed in. The app is closed and opened again: it is a signed-out person's profile.
        val (later, last) = app(disk)
        later.refresh()
        assertEquals(fox, last.calls.single().profile)
        assertNull(last.calls.single().identity.userId)
    }

    @Test fun resetAndDeleteDataEndTheWaitForIdentify() = runTest {
        for (leave in listOf<Sessions.() -> Unit>({ reset() }, { deleted() })) {
            val disk = Disk()
            signedInWithAProfile(disk)
            val (next, server) = app(disk)
            next.setProfileAndRefresh(fox)
            next.leave()
            next.refresh()
            assertForgotten(next, server, disk)
            // What the app sets from here on is for whoever is here, signed in or not.
            next.setProfileAndRefresh(owl)
            assertEquals(owl, server.calls.last().profile)
        }
    }

    // one Firebase user after another: the phone cannot tell them apart, and the chat is no help

    /** Firebase user A set a profile and the server answered, with the chat "chat-a". */
    private suspend fun TestScope.firebaseUserWithAProfile(disk: Disk = Disk()): Pair<Sessions, FakeServer> {
        val (sessions, server) = app(disk)
        server.chatOf = { token -> token?.let { "chat-" + it.substringAfter("token-").substringBefore('.') } ?: "chat-install" }
        sessions.identifiedWithFirebase("Emma Johnson", null) { "token-a" }
        sessions.setProfileAndRefresh(owl)
        assertEquals(owl, server.calls.last().profile)
        return sessions to server
    }

    private fun FakeServer.clears() = calls.filter { it.profile == PublicProfile() }

    @Test fun aFirebaseUserWhoseChatChangesKeepsTheirProfileAndNoClearIsSent() = runTest {
        val disk = Disk()
        val (sessions, server) = firebaseUserWithAProfile(disk)
        // The app comes to the front and identifies again, as at every resume.
        sessions.identifiedWithFirebase("Emma Johnson", null) { "token-a.fresh" }
        sessions.refresh()
        // The server answers the same person with another chat: a signed-out chat was merged into
        // the account, or the contact was deleted in the dashboard and made again.
        server.chatOf = { "chat-merged" }
        sessions.refresh()
        sessions.refresh()
        assertTrue("the profile went with every session", server.calls.all { it.profile == owl })
        assertTrue("no clear", server.clears().isEmpty())
        assertEquals(owl, sessions.profile.current)
        assertEquals(owl, PublicProfile.decode(disk.saved))
        assertEquals(PostingName.Known("Night Owl 42", photo), sessions.postingName.state.value)
        // After a relaunch too.
        val (next, later) = app(disk)
        later.chatOf = { "chat-made-again" }
        next.identifiedWithFirebase("Emma Johnson", null) { "token-a" }
        next.refresh()
        next.refresh()
        assertEquals(listOf<PublicProfile?>(owl, owl), later.calls.map { it.profile })
        assertEquals(owl, PublicProfile.decode(disk.saved))
    }

    @Test fun anIdentityTokenUserWhoseChatChangesKeepsTheirProfile() = runTest {
        val (sessions, server) = app()
        sessions.identified(null, "Emma Johnson", null, "unreadable")
        sessions.setProfileAndRefresh(owl)
        sessions.identified(null, "Emma Johnson", null, "unreadable-and-fresh")
        server.chatOf = { "chat-merged" }
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertTrue(server.clears().isEmpty())
    }

    /** The documented limit: the profile stays until the app calls `setProfile` for the new user. */
    @Test fun anotherFirebaseUserWithoutResetKeepsTheProfileUntilTheAppSetsTheirs() = runTest {
        val disk = Disk()
        val (sessions, server) = firebaseUserWithAProfile(disk)
        // Ben signs in. The app calls neither reset() nor setProfile.
        sessions.identifiedWithFirebase("Ben Carter", null) { "token-b" }
        sessions.refresh()
        sessions.refresh()
        assertEquals(listOf<PublicProfile?>(owl, owl), server.calls.takeLast(2).map { it.profile })
        assertEquals("token-b", server.calls.last().idToken)
        assertTrue("no clear", server.clears().isEmpty())
        assertEquals(owl, sessions.profile.current)
        assertEquals(owl, PublicProfile.decode(disk.saved))
        // His own, when the app sets it.
        sessions.setProfileAndRefresh(fox)
        assertEquals(fox, server.calls.last().profile)
        assertTrue(server.clears().isEmpty())
        // The same after a relaunch.
        val (next, later) = app(disk)
        next.refresh()
        assertTrue("not on configure's signed-out session", later.calls.last().saysNothingAboutAProfile)
        next.identifiedWithFirebase("Olivia Davis", null) { "token-c" }
        next.refresh()
        assertEquals(fox, later.calls.last().profile)
        assertTrue(later.clears().isEmpty())
    }

    @Test fun aProfileSetAfterIdentifyIsTheNewFirebaseUsers() = runTest {
        val (sessions, server) = firebaseUserWithAProfile()
        sessions.identifiedWithFirebase("Ben Carter", null) { "token-b" }
        sessions.setProfileAndRefresh(fox)
        assertEquals(fox, server.calls.last().profile)
        assertEquals("token-b", server.calls.last().idToken)
        sessions.refresh()
        assertEquals(fox, server.calls.last().profile)
        assertTrue(server.clears().isEmpty())
        assertEquals(PostingName.Known("River Fox 7"), sessions.postingName.state.value)
    }

    @Test fun aSignedOutProfileGoesToTheFirebaseUserWhoSignsIn() = runTest {
        val disk = Disk()
        val (sessions, server) = app(disk)
        server.chatOf = { token -> token?.let { "chat-a" } ?: "chat-install" }
        sessions.setProfileAndRefresh(owl)
        // An app that passes its token function at every launch, signed in or not.
        sessions.identifiedWithFirebase(null, null) { null }
        sessions.refresh()
        assertEquals("still a signed-out person's", owl, server.calls.last().profile)
        sessions.identifiedWithFirebase("Emma Johnson", null) { "token-a" }
        sessions.refresh()
        assertEquals(owl, server.calls.last().profile)
        assertTrue(server.clears().isEmpty())
        assertEquals(owl, sessions.profile.current)
    }

    // a set or a clear the server has not answered belongs to the person it was made for

    @Test fun aClearThatWasNotAnsweredDoesNotReachTheNextPerson() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        // setProfile(null, null), and the session that would say so fails (offline).
        server.failures += java.io.IOException("offline")
        sessions.setProfileAndRefresh(PublicProfile())
        assertEquals("still to be said, for u1", PublicProfile(), sessions.profile.current)
        // Someone else signs in before it is retried.
        sessions.identified("u2", "James Miller", null, null)
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        assertEquals("u2", server.calls.last().identity.userId)
        assertEquals("the clear only ever went to u1", listOf<String?>("u1"), server.calls.filter { it.profile == PublicProfile() }.map { it.identity.userId })
    }

    @Test fun aClearStillOnItsWayDoesNotReachTheNextPerson() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        val clearing = server.hold()
        assertTrue(sessions.setProfile(PublicProfile()))
        inBackground(sessions)
        sessions.reset()
        inBackground(sessions)
        clearing.complete(Unit)
        runCurrent()
        assertForgotten(sessions, server, disk)
        assertEquals(Identity(), server.calls.last().identity)
        assertEquals(listOf<String?>("u1"), server.calls.filter { it.profile == PublicProfile() }.map { it.identity.userId })
    }

    @Test fun aSetThatWasNotAnsweredDoesNotReachTheNextPerson() = runTest {
        val disk = Disk()
        val (sessions, server) = signedInWithAProfile(disk)
        server.failures += java.io.IOException("offline")
        sessions.setProfileAndRefresh(PublicProfile("Night Owl 43"))
        sessions.reset()
        sessions.refresh()
        assertForgotten(sessions, server, disk)
        sessions.identified("u2", "James Miller", null, null)
        sessions.refresh()
        assertTrue(server.calls.last().saysNothingAboutAProfile)
    }

    // who counts as another person

    @Test fun whoCountsAsAnotherPerson() {
        val nobody = Identity()
        val emma = Identity(userId = "u1", name = "Emma Johnson")
        val james = Identity(userId = "u2", name = "James Miller")
        val firebase = Identity(firebaseIdToken = { "id-token" })
        assertFalse("signing in", Sessions.switched(nobody, emma))
        assertFalse("signing in with Firebase", Sessions.switched(nobody, firebase))
        assertFalse("the same user again", Sessions.switched(emma, emma.copy(name = "Emma J.", metadata = mapOf("plan" to "pro"))))
        assertFalse("still nobody", Sessions.switched(nobody, Identity(name = "Guest")))
        assertTrue(Sessions.switched(emma, james))
        assertTrue("identify with no user after one", Sessions.switched(emma, nobody))
        assertTrue(Sessions.switched(emma, firebase))
        assertTrue(Sessions.switched(firebase, emma))
        assertTrue(Sessions.switched(firebase, nobody))
        assertFalse("the phone can't see whose a Firebase token is", Sessions.switched(firebase, Identity(firebaseIdToken = { "other" })))
    }

    private fun jwt(sub: String) = "eyJhbGciOiJIUzI1NiJ9." +
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"$sub","exp":1900000000}""".toByteArray()) + ".c2ln"

    @Test fun anIdentityTokenNamesItsUser() {
        assertEquals("u1", Sessions.subject(jwt("u1")))
        assertEquals("user with spaces é", Sessions.subject(jwt("user with spaces é")))
        for (bad in listOf("", "nope", "a.b.c", "a.!!.c", "a." + java.util.Base64.getUrlEncoder().encodeToString("[]".toByteArray()) + ".c")) assertNull(bad, Sessions.subject(bad))
        val emma = Identity(identityToken = jwt("u1"))
        assertFalse("a fresh token for the same user", Sessions.switched(emma, Identity(identityToken = jwt("u1") + "x")))
        assertTrue(Sessions.switched(emma, Identity(identityToken = jwt("u2"))))
        assertTrue(Sessions.switched(emma, Identity(userId = "u2")))
        assertFalse(Sessions.switched(emma, Identity(userId = "u1", identityToken = jwt("u1"))))
        assertTrue("a Firebase user in place of a token's", Sessions.switched(Identity(identityToken = "unreadable"), Identity(firebaseIdToken = { "t" })))
        assertFalse("a token nobody can read says nothing", Sessions.switched(Identity(identityToken = "unreadable"), Identity(identityToken = "other")))
        assertTrue("a named user in place of a token's", Sessions.switched(Identity(identityToken = "unreadable"), Identity(userId = "u2")))
    }

    // pictures that failed get another try

    @Test fun aSessionThatStartsGivesFailedPicturesAnotherTry() = runTest {
        val (sessions, server) = app()
        FailedPhotos.clear()
        val gone = IllegalStateException("BitmapFactory returned a null bitmap")
        assertTrue(FailedPhotos.failed(photo, gone))
        server.failures += java.io.IOException("offline")
        sessions.refresh()
        assertTrue("still offline: nothing new to try", FailedPhotos.has(photo))
        sessions.refresh()
        assertFalse(FailedPhotos.has(photo))
    }
}
