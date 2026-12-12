package com.hailbell

import kotlinx.coroutines.async
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Public profiles on the Requests board: what `Hailbell.setProfile` remembers and sends, how the
 * pictures the server sends are read, and that "Post anonymously" still hides everything.
 */
class PublicProfileTest {
    private val photo = "https://cdn.example.com/u/night-owl.jpg"

    /** The phone's storage for one app. */
    private class Disk(var saved: String? = null) {
        var writes = 0
        fun attach(memory: ProfileMemory) = memory.attach({ saved }, { saved = it; writes++ })
        fun reopened() = ProfileMemory().also(::attach)
    }

    // what the app passes

    @Test fun theNameIsTrimmedAndAnEmptyOneIsNone() {
        assertEquals(PublicProfile("Night Owl 42", photo), PublicProfile.clean("  Night Owl 42 ", " $photo "))
        assertEquals(PublicProfile(), PublicProfile.clean("   ", ""))
        assertEquals(PublicProfile(), PublicProfile.clean(null, null))
    }

    @Test fun onlyAnHttpsPictureIsKept() {
        assertEquals(photo, PublicProfile.https(photo))
        assertEquals("HTTPS://cdn.example.com/a.png", PublicProfile.https("HTTPS://cdn.example.com/a.png"))
        for (bad in listOf(
            "http://cdn.example.com/a.png", "data:image/png;base64,AAAA", "file:///sdcard/a.png", "content://media/1",
            "javascript:alert(1)", "//cdn.example.com/a.png", "cdn.example.com/a.png", "https://", "https:///a.png", "not a url", "",
        )) {
            assertNull(bad, PublicProfile.https(bad))
            assertNull(bad, PublicProfile.clean("Night Owl 42", bad).photoUrl)
        }
        for (odd in listOf<Any?>(null, 7, true, JSONObject(), JSONObject.NULL)) assertNull("$odd", PublicProfile.https(odd))
        // The server's limit: 500 characters.
        val base = "https://cdn.example.com/"
        assertEquals(500, PublicProfile.https(base + "a".repeat(500 - base.length))!!.length)
        assertNull(PublicProfile.https(base + "a".repeat(501 - base.length)))
    }

    // remembered on the phone

    @Test fun aProfileIsRememberedForTheNextLaunch() {
        val disk = Disk()
        val first = ProfileMemory().also(disk::attach)
        assertNull("an app that never set one", first.current)
        assertTrue(first.set(PublicProfile("Night Owl 42", photo)))
        val next = ProfileMemory().also(disk::attach)
        assertEquals(PublicProfile("Night Owl 42", photo), next.current)
    }

    @Test fun theSameValuesAgainDoNothing() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        assertTrue(memory.set(PublicProfile.clean("Night Owl 42", photo)))
        assertEquals(1, disk.writes)
        // An app that calls setProfile at every launch: no write, and (false) no new session.
        assertFalse(memory.set(PublicProfile.clean(" Night Owl 42 ", photo)))
        val next = ProfileMemory().also(disk::attach)
        assertFalse(next.set(PublicProfile.clean("Night Owl 42", photo)))
        assertEquals(1, disk.writes)
        assertTrue("a new picture is a change", next.set(PublicProfile.clean("Night Owl 42", "https://cdn.example.com/2.jpg")))
        assertTrue("null clears a field", next.set(PublicProfile.clean("Night Owl 42", null)))
        assertEquals(PublicProfile("Night Owl 42"), ProfileMemory().also(disk::attach).current)
    }

    @Test fun aProfileSetBeforeConfigureWaitsAndWinsOverTheSavedOne() {
        val disk = Disk()
        ProfileMemory().also(disk::attach).set(PublicProfile("Old Name"))
        val memory = ProfileMemory()
        assertTrue(memory.set(PublicProfile("Night Owl 42", photo)))
        assertEquals("nothing to write to yet", 1, disk.writes)
        disk.attach(memory)
        assertEquals(PublicProfile("Night Owl 42", photo), memory.current)
        assertEquals(PublicProfile("Night Owl 42", photo), ProfileMemory().also(disk::attach).current)
        // The same one as saved: nothing is written again.
        val writes = disk.writes
        ProfileMemory().apply { set(PublicProfile("Night Owl 42", photo)) }.also(disk::attach)
        assertEquals(writes, disk.writes)
    }

    @Test fun aClearBeforeConfigureIsSaidOnlyWhenThereIsSomethingToClear() {
        val disk = Disk()
        ProfileMemory().also(disk::attach).set(PublicProfile("Night Owl 42", photo))
        val memory = ProfileMemory()
        memory.set(PublicProfile())
        disk.attach(memory)
        assertEquals("waiting to be said", PublicProfile(), memory.current)
        assertEquals(PublicProfile(), disk.reopened().current)
        // With nothing saved, an app that passes nulls at every launch stays silent.
        val empty = Disk()
        val silent = ProfileMemory()
        silent.set(PublicProfile())
        empty.attach(silent)
        assertNull(silent.current)
        assertEquals(0, empty.writes)
    }

    @Test fun aProfileSetAfterAResetBeforeConfigureIsTheNextPersons() {
        val disk = Disk()
        ProfileMemory().also(disk::attach).set(PublicProfile("Night Owl 42", photo), "u:u1")
        // reset(), then the same values for whoever is here now, all before configure.
        val memory = ProfileMemory()
        memory.forget()
        memory.set(PublicProfile("Night Owl 42", photo))
        disk.attach(memory)
        assertEquals(PublicProfile("Night Owl 42", photo), memory.current)
        assertNull("not u1's any more", memory.owner)
        assertNull(ProfileOwner.decode(disk.saved))
    }

    @Test fun anotherPersonTakingOverForgetsTheNameAndPictureAndLeavesNothingToSay() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        memory.set(PublicProfile("Night Owl 42", photo))
        assertTrue(memory.forget())
        // Nothing waits to be sent: the next person's sessions say nothing about a profile.
        assertNull(memory.current)
        assertNull(disk.saved)
        assertNull("also after the app is closed first", disk.reopened().current)
        assertFalse("nothing left to forget", memory.forget())
        assertTrue("the next person's profile", memory.set(PublicProfile("River Fox 7")))
    }

    @Test fun aClearThatWasNotSaidYetIsForgottenWithThePersonItWasFor() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        memory.set(PublicProfile("Night Owl 42", photo))
        memory.set(PublicProfile())
        assertEquals("waiting to be said", PublicProfile(), disk.reopened().current)
        assertTrue(memory.forget())
        assertNull(memory.current)
        assertNull(disk.reopened().current)
    }

    @Test fun forgettingBeforeConfigureAlsoDropsTheSavedCopy() {
        val disk = Disk()
        ProfileMemory().also(disk::attach).set(PublicProfile("Night Owl 42", photo))
        // reset() before configure: the saved profile was the last person's.
        val memory = ProfileMemory()
        memory.forget()
        disk.attach(memory)
        assertNull(memory.current)
        assertNull(disk.saved)
    }

    @Test fun onlyAClearedProfileIsForgottenOnceSent() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        memory.set(PublicProfile("Night Owl 42", photo))
        // A set profile goes with every session and stays.
        memory.sent(memory.current)
        assertEquals(PublicProfile("Night Owl 42", photo), memory.current)
        // A session that carried the cleared profile answers after the app set a new one: it stays.
        memory.set(PublicProfile())
        memory.set(PublicProfile("River Fox 7"))
        memory.sent(PublicProfile())
        assertEquals(PublicProfile("River Fox 7"), memory.current)
        memory.sent(null)
        assertEquals(PublicProfile("River Fox 7"), disk.reopened().current)
    }

    @Test fun anAppWithNoProfileToGiveStaysSilent() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        // reset() at every start, and setProfile(null, null) for a signed-out person: nothing to say.
        assertFalse(memory.forget())
        assertFalse(memory.set(PublicProfile.clean(null, null)))
        assertFalse(memory.set(PublicProfile.clean("  ", "http://cdn.example.com/a.png")))
        assertNull(memory.current)
        assertNull(disk.saved)
        assertEquals(0, disk.writes)
    }

    @Test fun clearingAProfileByHandIsSaidOnce() {
        val disk = Disk()
        val memory = ProfileMemory().also(disk::attach)
        memory.set(PublicProfile("Night Owl 42", photo))
        assertTrue(memory.set(PublicProfile.clean(null, null)))
        // An empty one waits for a session to carry it: that is how the server hears "cleared".
        assertEquals(PublicProfile(), memory.current)
        assertEquals("also after the app is closed first", PublicProfile(), disk.reopened().current)
        assertFalse("the same again", memory.set(PublicProfile.clean(null, null)))
        // Said once, it is forgotten: later sessions leave the field out.
        memory.sent(PublicProfile())
        assertNull(memory.current)
        assertNull(disk.saved)
    }

    // the address rule, which is the server's (cleanPhotoUrl in worker/src/requests.js)

    @Test fun anAddressTheServerTakesIsTakenHereToo() {
        for (ok in listOf(
            // java.net.URI refuses each of these, and the server takes them.
            "https://my_bucket.example.com/u/1.png", "https://cdn.example.com/u/[1].png", "https://cdn.example.com/a.png?size=[64]",
            "https://cdn.example.com:8443/a.png", "https://CDN.Example.COM/a.png", "https://cdn.example.com/a%20b.png",
            "https://cdn.example.com", "https://cdn.example.com?x=1", "https://cdn.example.com/a.png#top", "https://xn--bcher-kva.example/a.png",
            "https://b\u00fccher.example/a.png", "https://cdn.example.com/caf\u00e9.png", "https://a.b.c.example.co.uk/~me/pic.jpg",
        )) {
            assertNull(ok, PublicProfile.photoProblem(ok))
            assertEquals(ok, PublicProfile.https(ok))
        }
    }

    @Test fun anAddressTheServerRefusesIsRefusedHereWithTheReason() {
        val refused = mapOf(
            "https://192.168.1.10/a.png" to "its host is an IP address",
            "https://8.8.8.8/a.png" to "its host is an IP address",
            "https://2130706433/a.png" to "its host has no dot in it",
            "https://127.1/a.png" to "its host is an IP address",
            "https://0x7f.0x1/a.png" to "its host is an IP address",
            "https://[::1]/a.png" to "its host is an IP address",
            "https://[2001:db8::1]:8443/a.png" to "its host is an IP address",
            "https://localhost/a.png" to "its host has no dot in it",
            "https://intranet/a.png" to "its host has no dot in it",
            "https://printer.local/a.png" to "its host ends in .local, a private network name",
            "https://nas.internal/a.png" to "its host ends in .internal, a private network name",
            "https://router.lan/a.png" to "its host ends in .lan, a private network name",
            "https://app.localhost/a.png" to "its host ends in .localhost, a private network name",
            "https://box.home.arpa/a.png" to "its host ends in .home.arpa, a private network name",
            "https://NAS.Internal:8443/a.png" to "its host ends in .internal, a private network name",
            "https://cdn.example.com./a.png" to "its host ends in a dot",
            "https://emma@cdn.example.com/a.png" to "it has a user name or password before the host",
            "https://emma:secret@cdn.example.com/a.png" to "it has a user name or password before the host",
            "https://cdn.example.com/a b.png" to "it has a space or a control character in it",
            "https://cdn.example.com/a|b.png" to "it has the character | in it, which an address has percent-encoded",
            "https://cdn.example.com/{id}.png" to "it has the character { in it, which an address has percent-encoded",
            "https://cdn.example.com/a.png\"onerror=\"x" to "it has the character \" in it, which an address has percent-encoded",
            "https://cdn.example.com:port/a.png" to "its port is not a number",
            "https://cdn..example.com/a.png" to "its host is not a public host name",
            "https://cdn.example.c0m/a.png" to "its host is not a public host name",
            "https:///a.png" to "it has no host",
            "http://cdn.example.com/a.png" to "it does not start with https://",
            "cdn.example.com/a.png" to "it does not start with https://",
            "https://cdn.example.com/" + "a".repeat(500) to "it is longer than 500 characters",
            "   " to "it is empty",
        )
        for ((bad, why) in refused) {
            assertEquals(bad, why, PublicProfile.photoProblem(bad))
            assertNull(bad, PublicProfile.https(bad))
            assertNull(bad, PublicProfile.clean("Night Owl 42", bad).photoUrl)
        }
        assertEquals("it is not text", PublicProfile.photoProblem(7))
        // What the server sends is checked the same way before a picture is loaded.
        assertEquals(RequestAuthor("Emma"), RequestAuthor.parse(JSONObject("""{"name":"Emma","photoUrl":"https://10.0.0.5/a.png"}""")))
        assertNull(RequestsConfig.parse(JSONObject("""{"mode":"requests","postAs":"Emma","postAsPhoto":"https://nas.local/a.png"}"""))!!.postAsPhoto)
    }

    @Test fun aDamagedSavedCopyIsNoProfile() {
        for (bad in listOf(null, "", "{", "[]", "7")) assertNull("$bad", PublicProfile.decode(bad))
        assertEquals(PublicProfile("Night Owl 42"), PublicProfile.decode("""{"name":"Night Owl 42","photoUrl":"http://cdn.example.com/a.png"}"""))
        assertEquals(PublicProfile(), PublicProfile.decode("""{"name":7,"photoUrl":null}"""))
    }

    // the session request

    private fun body(identity: Identity, profile: PublicProfile?) =
        Client.sessionBody("app_1", "INSTALL", mapOf("os" to "Android 16"), "America/Chicago", identity, profile)

    @Test fun aSessionWithoutAProfileIsTheCallAnOlderSdkMakes() {
        val body = body(Identity(userId = "u1", name = "Emma Johnson", email = "emma@example.com"), null)
        assertFalse(body.has("profile"))
        assertEquals(setOf("appId", "anonymousId", "metadata", "timeZone", "userId", "name", "email"), body.keySet())
    }

    @Test fun aSessionCarriesTheProfileWithBothFields() {
        val both = body(Identity(userId = "u1", name = "Emma Johnson"), PublicProfile("Night Owl 42", photo)).getJSONObject("profile")
        assertEquals("Night Owl 42", both.getString("name"))
        assertEquals(photo, both.getString("photoUrl"))
        // identify's own name is still the person's name; the profile is beside it.
        assertEquals("Emma Johnson", body(Identity(name = "Emma Johnson"), PublicProfile("Night Owl 42")).getString("name"))

        // A cleared field goes as null, not left out: the server replaces both.
        val nameOnly = body(Identity(), PublicProfile("Night Owl 42")).getJSONObject("profile")
        assertEquals(setOf("name", "photoUrl"), nameOnly.keySet())
        assertTrue(nameOnly.isNull("photoUrl"))
        assertTrue(JSONObject(nameOnly.toString()).isNull("photoUrl"))

        val cleared = JSONObject(body(Identity(), PublicProfile()).toString()).getJSONObject("profile")
        assertEquals(setOf("name", "photoUrl"), cleared.keySet())
        assertTrue(cleared.isNull("name") && cleared.isNull("photoUrl"))
        assertTrue(cleared.toString().contains("\"name\":null") && cleared.toString().contains("\"photoUrl\":null"))
    }

    @Test fun aSignedOutPersonsSessionCarriesTheirProfileToo() {
        val body = body(Identity(), PublicProfile("Night Owl 42", photo))
        assertFalse(body.has("userId"))
        assertEquals("Night Owl 42", body.getJSONObject("profile").getString("name"))
    }

    // the order sessions reach the server in

    @Test fun aSessionWithANewProfileWaitsForOnesStillOutWithTheOldOne() = kotlinx.coroutines.test.runTest {
        val flights = ProfileFlights()
        val old = PublicProfile("Old Name")
        val new = PublicProfile("Night Owl 42", photo)
        val order = ArrayList<String>()
        val firstAnswers = kotlinx.coroutines.CompletableDeferred<Unit>()
        // configure's session, with the profile saved at the last launch, is still out.
        val first = async { flights.carry(old) { order += "old sent"; firstAnswers.await(); order += "old answered" } }
        testScheduler.runCurrent()
        // setProfile with a new name: its session must not overtake that one.
        val second = async { flights.clearFor(new); flights.carry(new) { order += "new sent" } }
        testScheduler.runCurrent()
        assertEquals(listOf("old sent"), order)
        firstAnswers.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("old sent", "old answered", "new sent"), order)
    }

    @Test fun aFailedSessionLetsTheWaitingOneGo() = kotlinx.coroutines.test.runTest {
        val flights = ProfileFlights()
        val fails = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = async { runCatching { flights.carry(PublicProfile("Old Name")) { fails.await() } } }
        testScheduler.runCurrent()
        var went = false
        val second = async { flights.clearFor(PublicProfile("Night Owl 42")); went = true }
        testScheduler.runCurrent()
        assertFalse(went)
        fails.completeExceptionally(java.io.IOException("offline"))
        assertTrue(first.await().isFailure)
        second.await()
        assertTrue(went)
    }

    @Test fun sessionsWithTheSameProfileOrNoneGoAtOnceAsBefore() = kotlinx.coroutines.test.runTest {
        val flights = ProfileFlights()
        val mine = PublicProfile("Night Owl 42", photo)
        val never = kotlinx.coroutines.CompletableDeferred<Unit>()
        // An app that never set a profile: sessions overlap freely, as they always have.
        val plain = async { flights.carry(null) { never.await() } }
        testScheduler.runCurrent()
        flights.clearFor(null)
        flights.clearFor(mine)
        // configure and identify at launch, both with the saved profile.
        val same = async { flights.carry(mine) { never.await() } }
        testScheduler.runCurrent()
        flights.clearFor(mine)
        var went = false
        val cleared = async { flights.clearFor(null); went = true }
        testScheduler.runCurrent()
        assertFalse("a session without the profile waits for the one that carries it", went)
        never.complete(Unit)
        plain.await(); same.await(); cleared.await()
        assertTrue(went)
    }

    // what the server sends

    private fun author(json: String) = RequestAuthor.parse(JSONObject(json))

    @Test fun anAuthorsPictureIsRead() {
        val a = author("""{"name":"Night Owl 42","photoUrl":"$photo","team":false,"you":false}""")
        assertEquals(RequestAuthor("Night Owl 42", photoUrl = photo), a)
        assertEquals("Night Owl 42", a.displayName("Slow Read"))
        // My own post: "You", with my picture.
        val me = author("""{"name":"Night Owl 42","photoUrl":"$photo","you":true}""")
        assertEquals(L10n.text("you"), me.displayName("Slow Read"))
        assertEquals(photo, me.photoUrl)
    }

    @Test fun anAbsentOrOddPictureIsNoPictureAndTheAuthorIsReadAsBefore() {
        // Production today sends no photoUrl at all.
        assertEquals(RequestAuthor("Emma"), author("""{"name":"Emma","team":false,"you":false}"""))
        for (odd in listOf("null", "7", "true", "{}", "[]", "\"\"", "\"   \"", "\"http://cdn.example.com/a.png\"", "\"data:image/png;base64,AAAA\"", "\"nope\"")) {
            assertEquals("photoUrl $odd", RequestAuthor("Emma"), author("""{"name":"Emma","photoUrl":$odd}"""))
        }
    }

    @Test fun theTeamAndAnonymousPostsNeverShowAPicture() {
        assertNull(author("""{"name":"Slow Read","team":true,"photoUrl":"$photo"}""").photoUrl)
        val anonymous = author("""{"name":null,"photoUrl":"$photo"}""")
        assertNull(anonymous.photoUrl)
        assertEquals(L10n.text("anonymous"), anonymous.displayName("Slow Read"))
    }

    @Test fun requestsAndCommentsCarryThePictureAndTheSavedListKeepsIt() {
        val r = FeatureRequest.parse(JSONObject("""{"id":"r1","title":"Dark mode","author":{"name":"Night Owl 42","photoUrl":"$photo"}}"""))!!
        assertEquals(photo, r.author.photoUrl)
        assertEquals(r, FeatureRequest.parse(r.json()))
        val plain = FeatureRequest.parse(JSONObject("""{"id":"r2","title":"Offline","author":{"name":"Emma"}}"""))!!
        assertFalse(plain.author.json().has("photoUrl"))
        assertEquals(plain, FeatureRequest.parse(plain.json()))
        val c = RequestComment.parse(JSONObject("""{"id":"c1","body":"Yes please","author":{"name":"River Fox 7","photoUrl":"$photo"}}"""))!!
        assertEquals(photo, c.author.photoUrl)
        val odd = RequestComment.parse(JSONObject("""{"id":"c2","body":"Same","author":{"name":"Emma","photoUrl":42}}"""))!!
        assertEquals(RequestAuthor("Emma"), odd.author)
    }

    // the board's setting

    private fun requests(json: String) = RequestsConfig.parse(JSONObject(json))

    @Test fun aProfileBoardIsReadLikeAnyOther() {
        val config = requests("""{"mode":"requests_first","names":"profile","postAs":"Night Owl 42","postAsPhoto":"$photo"}""")!!
        assertEquals(RequestsConfig.Mode.REQUESTS_FIRST, config.mode)
        assertEquals("profile", config.names)
        assertEquals("Night Owl 42", config.postAs)
        assertEquals(photo, config.postAsPhoto)
        // A whole session with it still starts, board and all.
        val session = Session.parse(JSONObject("""{"token":"t","conversationId":"c","requests":{"mode":"requests","names":"profile"}}"""))
        assertEquals(RequestsConfig(RequestsConfig.Mode.REQUESTS, names = "profile"), session.requests)
        // A value added after "profile" is kept the same way: the server applies it, not the SDK.
        assertEquals("initials", requests("""{"mode":"requests","names":"initials"}""")!!.names)
        assertNull(requests("""{"mode":"requests","names":7}""")!!.names)
    }

    @Test fun theSavedCopyKeepsTheSettingButNeverTheNameOrPicture() {
        val saved = RequestsConfig.encode(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST, "Ideas", "profile", "Night Owl 42", photo))!!
        assertFalse(saved.contains("Night Owl"))
        assertFalse(saved.contains("cdn.example.com"))
        assertEquals(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST, "Ideas", "profile"), RequestsConfig.decode(saved))
    }

    @Test fun anAbsentOrOddPostAsPhotoIsNoPictureAndNeverAFailedSession() {
        // Production today: no postAsPhoto.
        val today = requests("""{"mode":"requests","names":"first","postAs":"Emma"}""")!!
        assertEquals("Emma", today.postAs)
        assertNull(today.postAsPhoto)
        for (odd in listOf("null", "7", "true", "{}", "[]", "\"\"", "\"http://cdn.example.com/a.png\"", "\"nope\"")) {
            val config = requests("""{"mode":"requests","names":"profile","postAs":"Night Owl 42","postAsPhoto":$odd}""")
            assertEquals("postAsPhoto $odd", RequestsConfig(RequestsConfig.Mode.REQUESTS, names = "profile", postAs = "Night Owl 42"), config)
        }
        // A picture with no name has no row to sit in.
        assertNull(requests("""{"mode":"requests","names":"profile","postAsPhoto":"$photo"}""")!!.postAsPhoto)
    }

    // the new request form, and the anonymous rules from 1.9.0

    @Test fun theFormKnowsTheNameAndPictureOnceTheSessionAnswers() {
        val name = PostingName()
        assertEquals(PostingName.Unknown, name.state.value)
        name.sessionAnswered("Night Owl 42", photo)
        assertEquals(PostingName.Known("Night Owl 42", photo), name.state.value)
        // No profile: a first name and no picture, as before.
        name.sessionAnswered("Emma", null)
        assertEquals(PostingName.Known("Emma"), name.state.value)
        // No name at all: no switch, and no picture either.
        name.sessionAnswered(null, photo)
        assertEquals(PostingName.Known(null), name.state.value)
        name.forget()
        assertEquals(PostingName.Unknown, name.state.value)
    }

    @Test fun switchedOnThePictureIsHiddenWithTheName() {
        assertEquals(photo, AnonymousChoice.shownPhoto(on = false, photo = photo))
        assertNull(AnonymousChoice.shownPhoto(on = true, photo = photo))
        assertNull(AnonymousChoice.shownPhoto(on = false, photo = null))
    }

    @Test fun anAnonymousRequestSendsNoNameAndNoPicture() {
        // With a public name the switch still decides, exactly as with a first name.
        assertTrue(AnonymousChoice.sends(on = true, postAs = "Night Owl 42"))
        assertFalse(AnonymousChoice.sends(on = false, postAs = "Night Owl 42"))
        assertFalse(AnonymousChoice.sends(on = true, postAs = null))
        val hidden = RequestsFormat.createBody("Dark mode", "For reading at night", anonymous = true)
        assertEquals(setOf("title", "body", "anonymous"), hidden.keySet())
        assertTrue(hidden.getBoolean("anonymous"))
        // Posted with the name, the call is the one an older SDK makes: the server knows the profile already.
        assertEquals(setOf("title", "body"), RequestsFormat.createBody("Dark mode", "", anonymous = false).keySet())
    }

    @Test fun postWaitsForTheNameAfterAProfileChange() = kotlinx.coroutines.test.runTest {
        // The app set a profile for someone whose requests showed no name: until the session
        // answers, a Post must not go out as if there were still nothing to hide.
        val name = PostingName().apply { sessionAnswered(null) }
        name.forget()
        var settled = false
        val answers = kotlinx.coroutines.flow.MutableStateFlow(0)
        var sent: Boolean? = null
        val post = async { name.post({ true }, { settled }, {}, answers) { sent = it } }
        testScheduler.runCurrent()
        assertNull("still waiting", sent)
        name.sessionAnswered("Night Owl 42", photo)
        settled = true
        answers.value++
        assertTrue(post.await())
        assertEquals("their choice to hide the name held", true, sent)
    }
}
