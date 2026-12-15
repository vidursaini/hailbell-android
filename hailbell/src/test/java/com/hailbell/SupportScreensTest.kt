package com.hailbell

import android.view.HapticFeedbackConstants
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.async
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules behind the look of Hailbell's screens and the new request form's "Post anonymously":
 * light or dark, the gradient background, the haptics, and what goes to the server.
 */
class SupportScreensTest {
    @Test fun customSupportBackgroundClearsSurfacesAndCanBeRemoved() {
        val original = Hailbell.supportBackground
        try {
            Hailbell.supportBackground = { _ -> }
            for (dark in listOf(false, true)) {
                assertEquals(Color.Transparent, ChatTheme(Appearance(), dark).surface)
            }
            Hailbell.supportBackground = null
            assertEquals(Color.White, ChatTheme(Appearance(), false).surface)
        } finally {
            Hailbell.supportBackground = original
        }
    }

    // light or dark

    @Test fun theAppsOwnSettingWinsOverEverything() {
        for (scheme in listOf(null, "light", "dark", "auto")) for (night in listOf(false, true)) {
            assertTrue(Look.dark(true, scheme, night))
            assertFalse(Look.dark(false, scheme, night))
        }
    }

    @Test fun thenTheDashboardsSchemeWhenItSaysLightOrDark() {
        assertTrue("dark in the dashboard, a light app", Look.dark(null, "dark", false))
        assertFalse("light in the dashboard, a dark app", Look.dark(null, "light", true))
    }

    @Test fun otherwiseTheLookOfTheScreenThatOpenedIt() {
        // No scheme (production today), "auto", or a word this SDK doesn't know: the opener decides.
        for (scheme in listOf(null, "auto", "", "Dark", "sepia")) {
            assertTrue(Look.dark(null, scheme, true))
            assertFalse(Look.dark(null, scheme, false))
        }
    }

    @Test fun theSchemeIsReadFromTheAppearanceAndKeptInTheSavedCopy() {
        assertEquals("dark", Appearance.parse(JSONObject("""{"scheme":"dark"}""")).scheme)
        assertNull(Appearance.parse(JSONObject("""{"title":"Help"}""")).scheme)
        assertNull(Appearance.parse(JSONObject("""{"scheme":null}""")).scheme)
        val kept = Appearance.parse(Appearance.parse(JSONObject("""{"scheme":"light"}""")).json())
        assertEquals("light", kept.scheme)
    }

    // the gradient

    private fun palette(json: String) = Appearance.Palette.parse(JSONObject(json))

    @Test fun aPaletteWithoutTheNewFieldsReadsAsBefore() {
        val p = palette("""{"accent":"#112233","background":"#ffffff","incoming":"#eeeeee"}""")
        assertNull(p.backgroundEnd)
        assertNull(p.backgroundAngle)
        val theme = ChatTheme(Appearance(light = p), dark = false)
        assertNull(theme.backgroundEnd)
        assertEquals(Color.White, theme.background)
        assertEquals("bars are painted with the background, as before", Color.White, theme.surface)
        // And nothing new is written to the saved copy.
        assertFalse(p.json().has("backgroundEnd"))
        assertFalse(p.json().has("backgroundAngle"))
    }

    @Test fun twoColoursMakeAGradientAndTheAngleDefaultsToTopToBottom() {
        val p = palette("""{"background":"#102030","backgroundEnd":"#405060"}""")
        val theme = ChatTheme(Appearance(dark = p), dark = true)
        assertEquals(Color(0xFF102030), theme.background)
        assertEquals(Color(0xFF405060), theme.backgroundEnd)
        assertEquals(180, theme.backgroundAngle)
        assertEquals("bars paint nothing over the gradient", Color.Transparent, theme.surface)
        // The other palette has no gradient of its own.
        assertNull(ChatTheme(Appearance(dark = p), dark = false).backgroundEnd)
    }

    @Test fun theAngleIsKeptWhenItIsAWholeNumberFrom0To359() {
        assertEquals(135, palette("""{"background":"#000000","backgroundEnd":"#ffffff","backgroundAngle":135}""").backgroundAngle)
        assertEquals(0, palette("""{"backgroundAngle":0}""").backgroundAngle)
        assertEquals(359, palette("""{"backgroundAngle":359}""").backgroundAngle)
        assertEquals(90, palette("""{"backgroundAngle":90.0}""").backgroundAngle)
        for (bad in listOf("360", "-1", "45.5", "\"90\"", "null", "true", "{}", "1e9")) {
            val p = palette("""{"background":"#000000","backgroundEnd":"#ffffff","backgroundAngle":$bad}""")
            assertNull("backgroundAngle $bad", p.backgroundAngle)
            assertEquals("a bad angle falls back to 180", 180, ChatTheme(Appearance(light = p), dark = false).backgroundAngle)
        }
    }

    @Test fun aBadOrLonelyEndColourIsOneSolidColour() {
        // No start colour: the end colour alone means nothing.
        assertNull(ChatTheme(Appearance(light = palette("""{"backgroundEnd":"#405060"}""")), dark = false).backgroundEnd)
        assertNull(ChatTheme(Appearance(light = palette("""{"background":"nope","backgroundEnd":"#405060"}""")), dark = false).backgroundEnd)
        for (bad in listOf("\"#12\"", "\"405060\"", "\"#gggggg\"", "\"red\"", "null", "7", "\"\"")) {
            val theme = ChatTheme(Appearance(light = palette("""{"background":"#102030","backgroundEnd":$bad}""")), dark = false)
            assertNull("backgroundEnd $bad", theme.backgroundEnd)
            assertEquals(Color(0xFF102030), theme.surface)
        }
    }

    @Test fun theGradientSurvivesTheSavedCopy() {
        val p = palette("""{"background":"#102030","backgroundEnd":"#405060","backgroundAngle":45}""")
        assertEquals(p, Appearance.Palette.parse(p.json()))
    }

    @Test fun theLineFollowsTheCssAngle() {
        fun line(angle: Int) = Look.line(angle, 100f, 200f).map { Math.round(it) }
        assertEquals("180: top to bottom", listOf(50, 0, 50, 200), line(180))
        assertEquals("0: bottom to top", listOf(50, 200, 50, 0), line(0))
        assertEquals("90: left to right", listOf(0, 100, 100, 100), line(90))
        assertEquals("270: right to left", listOf(100, 100, 0, 100), line(270))
        // 135 runs toward the bottom-right: it starts above and left of the middle, ends below and right.
        val d = Look.line(135, 100f, 100f)
        assertEquals(listOf(0, 0, 100, 100), d.map { Math.round(it) })
        val tall = Look.line(135, 100f, 200f)
        assertTrue(tall[0] < 50 && tall[1] < 100 && tall[2] > 50 && tall[3] > 100)
    }

    // haptics

    @Test fun aVoteIsFeltApartFromAPlainTap() {
        for (sdk in listOf(24, 29, 30, 34, 36)) {
            assertNotEquals(Haptic.TAP.constant(sdk), Haptic.VOTE.constant(sdk))
        }
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, Haptic.TAP.constant(36))
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, Haptic.VOTE.constant(36))
    }

    @Test fun olderPhonesGetTheNearestFeedbackTheyHave() {
        assertEquals(HapticFeedbackConstants.CONFIRM, Haptic.SUCCESS.constant(30))
        assertEquals(HapticFeedbackConstants.REJECT, Haptic.ERROR.constant(30))
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, Haptic.SUCCESS.constant(29))
        assertEquals(HapticFeedbackConstants.LONG_PRESS, Haptic.ERROR.constant(29))
        assertEquals(HapticFeedbackConstants.TOGGLE_ON, Haptic.ON.constant(34))
        assertEquals(HapticFeedbackConstants.TOGGLE_OFF, Haptic.OFF.constant(34))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, Haptic.ON.constant(33))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, Haptic.OFF.constant(33))
    }

    // post anonymously

    private fun requests(json: String) = RequestsConfig.parse(JSONObject(json))

    @Test fun postAsIsTheNameWhenTheServerSendsOne() {
        assertEquals("Emma", requests("""{"mode":"requests_first","names":"first","postAs":"Emma"}""")!!.postAs)
        assertEquals("Emma", requests("""{"mode":"requests_first","postAs":"  Emma "}""")!!.postAs)
    }

    @Test fun postAsAbsentNullOrOddIsNoNameAndNeverAFailedSession() {
        // Production today: the field is not there.
        val today = requests("""{"mode":"chat_first","label":"Ideas","names":"first"}""")!!
        assertNull(today.postAs)
        assertEquals(RequestsConfig(RequestsConfig.Mode.CHAT_FIRST, "Ideas", "first"), today)
        for (odd in listOf("null", "\"\"", "\"   \"", "7", "true", "{}", "[\"Emma\"]")) {
            val config = requests("""{"mode":"requests","postAs":$odd}""")
            assertEquals("postAs $odd", RequestsConfig(RequestsConfig.Mode.REQUESTS), config)
        }
    }

    @Test fun theNameIsNotKeptOnThePhone() {
        val saved = RequestsConfig.encode(RequestsConfig(RequestsConfig.Mode.REQUESTS_FIRST, "Ideas", "first", postAs = "Emma"))!!
        assertFalse(saved.contains("Emma"))
        assertEquals(RequestsConfig(RequestsConfig.Mode.REQUESTS_FIRST, "Ideas", "first"), RequestsConfig.decode(saved))
    }

    @Test fun theBodyCarriesAnonymousOnlyWhenItIsOn() {
        val named = RequestsFormat.createBody("Dark mode", "Please", anonymous = false)
        assertEquals("Dark mode", named.getString("title"))
        assertEquals("Please", named.getString("body"))
        assertFalse("the same call an older SDK makes", named.has("anonymous"))
        assertEquals(2, named.length())
        val hidden = RequestsFormat.createBody("Dark mode", "", anonymous = true)
        assertEquals(true, hidden.get("anonymous"))
        assertEquals(3, hidden.length())
    }

    @Test fun anonymousGoesOnlyWhileTheFormShowsTheSwitch() {
        assertTrue(AnonymousChoice.sends(on = true, postAs = "Emma"))
        assertFalse(AnonymousChoice.sends(on = false, postAs = "Emma"))
        // Left on from an earlier request, but this board (or this person) shows no name now.
        assertFalse(AnonymousChoice.sends(on = true, postAs = null))
        assertFalse(AnonymousChoice.sends(on = false, postAs = null))
    }

    @Test fun theChoiceIsOffAtFirstAndRememberedForTheNextRequest() {
        val phone = HashMap<String, Boolean>()
        fun choice() = AnonymousChoice({ phone[AnonymousChoice.key("app_1")] ?: false }, { phone[AnonymousChoice.key("app_1")] = it })
        val first = choice()
        assertFalse("off until they turn it on", first.on.value)
        first.set(true)
        assertTrue(first.on.value)
        assertTrue("the next time the app runs", choice().on.value)
        choice().set(false)
        assertFalse(choice().on.value)
    }

    @Test fun aPhoneThatCannotReadOrWriteTheChoiceStillWorks() {
        val broken = AnonymousChoice({ error("no storage") }, { error("no storage") })
        assertFalse(broken.on.value)
        broken.set(true)
        assertTrue(broken.on.value)
    }

    @Test fun theSwitchHasItsWordsInEveryLanguage() {
        val english = L10n.requestsTable.getValue("en")
        for ((lang, words) in L10n.requestsTable) {
            for (key in listOf("postAnonymously", "postAnonymouslyOff", "postAnonymouslyOn")) {
                val text = words[key]
                assertTrue("$lang $key", !text.isNullOrBlank())
                if (lang != "en") assertNotEquals("$lang $key is translated", english[key], text)
            }
            assertTrue("$lang names the person", words.getValue("postAnonymouslyOff").contains("{name}"))
        }
        assertEquals("Post anonymously", L10n.text("postAnonymously", emptyMap(), "en"))
        assertEquals("Shown as Emma", L10n.text("postAnonymouslyOff", mapOf("name" to "Emma"), "en"))
        assertEquals("Your name won’t be shown", L10n.text("postAnonymouslyOn", emptyMap(), "en"))
    }

    /**
     * The words of the web widget (`dashboard/widget-requests.js`: postAnonymously, postShownAs,
     * postNameHidden), copied from it. The iOS SDK carries the same ones: all three must agree.
     */
    private val widgetWords = mapOf(
        "en" to listOf("Post anonymously", "Shown as {name}", "Your name won’t be shown"),
        "es" to listOf("Publicar de forma anónima", "Se mostrará como {name}", "No se mostrará tu nombre"),
        "fr" to listOf("Publier anonymement", "Affiché sous le nom {name}", "Votre nom ne sera pas affiché"),
        "de" to listOf("Anonym posten", "Wird als {name} angezeigt", "Dein Name wird nicht angezeigt"),
        "it" to listOf("Pubblica in forma anonima", "Mostrato come {name}", "Il tuo nome non verrà mostrato"),
        "pt" to listOf("Publicar anonimamente", "Aparece como {name}", "Seu nome não será mostrado"),
        "nl" to listOf("Anoniem plaatsen", "Weergegeven als {name}", "Je naam wordt niet getoond"),
        "ja" to listOf("匿名で投稿", "{name} として表示されます", "名前は表示されません"),
        "ko" to listOf("익명으로 게시", "{name}(으)로 표시됩니다", "이름이 표시되지 않습니다"),
        "zh" to listOf("匿名发布", "显示为 {name}", "不会显示你的名字"),
        "hi" to listOf("गुमनाम रूप से पोस्ट करें", "{name} के नाम से दिखेगा", "आपका नाम नहीं दिखेगा"),
        "tr" to listOf("Anonim olarak paylaş", "{name} olarak görünür", "Adınız gösterilmez"),
        "ru" to listOf("Опубликовать анонимно", "Будет показано имя: {name}", "Ваше имя не будет показано"),
        "id" to listOf("Kirim secara anonim", "Ditampilkan sebagai {name}", "Namamu tidak akan ditampilkan"),
    )

    @Test fun theSwitchSaysWhatTheWebWidgetSaysInEveryLanguage() {
        assertEquals(14, widgetWords.size)
        assertEquals(widgetWords.keys, L10n.requestsTable.keys)
        for ((lang, words) in widgetWords) {
            assertEquals("$lang postAnonymously", words[0], L10n.text("postAnonymously", emptyMap(), lang))
            // The name is put in afterwards, so the sentence is compared with its placeholder.
            assertEquals("$lang postShownAs", words[1], L10n.requestsTable.getValue(lang)["postAnonymouslyOff"])
            assertEquals("$lang postNameHidden", words[2], L10n.text("postAnonymouslyOn", emptyMap(), lang))
        }
    }

    @Test fun theChoiceIsKeptPerAppId() {
        // The same key shape as the iOS SDK and the widget (hailbell.requests.anonymous.<App ID>;
        // here the file is already named hailbell).
        assertEquals("requests.anonymous.app_1", AnonymousChoice.key("app_1"))
        assertNotEquals(AnonymousChoice.key("app_1"), AnonymousChoice.key("app_2"))
        assertNotEquals("never the board's saved setting", RequestsConfig.key("app_1"), AnonymousChoice.key("app_1"))
    }

    // the name is known before a request goes

    private val emma = Identity(userId = "u1", name = "Emma Stone", email = "emma@example.com")

    /** What the form's Post button did: the `anonymous` flags of the requests that went. */
    private class Form(val name: PostingName, var switchOn: Boolean = true) {
        val sent = ArrayList<Boolean>()
        var settled = true
        var reconnects = 0
        val answers = kotlinx.coroutines.flow.MutableStateFlow(0)

        suspend fun post() = name.post({ switchOn }, { settled }, { reconnects++; settled = false }, answers) { sent += it }

        fun sessionAnswers(postAs: String?) { name.sessionAnswered(postAs); settled = true; answers.value++ }
        fun sessionFails() { settled = true; answers.value++ }
    }

    @Test fun identifyingTheSameUserAgainKeepsTheNameSoTheChoiceStillGoes() = kotlinx.coroutines.test.runTest {
        val form = Form(PostingName())
        form.sessionAnswers("Emma")
        // The app calls identify again on resume, for the same user. Their token may be a new one.
        form.name.identityChanged(emma, emma.copy(identityToken = "newer"))
        assertEquals("the switch row stays", "Emma", form.name.name)
        form.settled = false // the new session is out, or was refused: either way
        assertTrue(form.post())
        assertEquals("sent without the name, as chosen", listOf(true), form.sent)
        assertEquals(0, form.reconnects)
    }

    @Test fun anotherPersonsNameIsForgottenAndPostWaitsForTheirSession() = kotlinx.coroutines.test.runTest {
        val form = Form(PostingName())
        form.sessionAnswers("Emma")
        for (next in listOf(emma.copy(userId = "u2"), emma.copy(name = "Olivia"), Identity(), emma.copy(firebaseIdToken = { "t" }))) {
            val name = PostingName().apply { sessionAnswered("Emma"); identityChanged(emma, next) }
            assertEquals("$next", PostingName.Unknown, name.state.value)
            assertNull(name.name)
        }
        form.name.identityChanged(emma, emma.copy(userId = "u2", name = "Olivia Rodrigo"))
        form.settled = false
        val post = async { form.post() }
        testScheduler.runCurrent()
        assertTrue("nothing goes while the name is not known", form.sent.isEmpty())
        form.sessionAnswers("Olivia")
        assertTrue(post.await())
        assertEquals(listOf(true), form.sent)
    }

    @Test fun aColdStartPostsOnlyOnceTheFirstSessionHasAnswered() = kotlinx.coroutines.test.runTest {
        val form = Form(PostingName())
        assertEquals(PostingName.Unknown, form.name.state.value)
        form.settled = false
        val post = async { form.post() }
        testScheduler.runCurrent()
        assertTrue(form.sent.isEmpty())
        // They turn the switch off while it waits: the request goes with the switch as it stands.
        form.switchOn = false
        form.sessionAnswers("Emma")
        assertTrue(post.await())
        assertEquals(listOf(false), form.sent)
    }

    @Test fun knownToHaveNoNameMeansNoFlagAndNoWaiting() = kotlinx.coroutines.test.runTest {
        // A board without names, a person without one, or a server that sends no postAs.
        val form = Form(PostingName())
        form.sessionAnswers(null)
        assertEquals(PostingName.Known(null), form.name.state.value)
        assertNull("no switch row", form.name.name)
        assertTrue(form.post())
        assertEquals("the same call as before the switch existed", listOf(false), form.sent)
    }

    @Test fun aFailedSessionLeavesTheNameUnknownAndNothingIsPosted() = kotlinx.coroutines.test.runTest {
        val form = Form(PostingName())
        // The last session failed (offline, or refused): Post asks for another one.
        val post = async { form.post() }
        testScheduler.runCurrent()
        assertEquals(1, form.reconnects)
        form.sessionFails()
        assertFalse("it says so instead of posting with the name", post.await())
        assertTrue(form.sent.isEmpty())
        // Online again.
        val again = async { form.post() }
        testScheduler.runCurrent()
        form.sessionAnswers("Emma")
        assertTrue(again.await())
        assertEquals(listOf(true), form.sent)
    }

    @Test fun signingOutWhenNobodyWasSignedInChangesNobody() {
        val name = PostingName().apply { sessionAnswered(null) }
        // An app may call reset() at every start; metadata is not who they are.
        name.identityChanged(Identity(metadata = mapOf("plan" to "free")), Identity())
        assertEquals(PostingName.Known(null), name.state.value)
        name.sessionAnswered("Emma")
        name.identityChanged(emma, Identity())
        assertEquals(PostingName.Unknown, name.state.value)
    }

    // a screen with nothing under it

    @Test fun aPushTapOpensWithTheLookTheAppLastOpenedHailbellWith() {
        val no = { null as Boolean? }
        // The screen's own saved value, then the opener's, as before.
        assertTrue(Look.opened(saved = true, intent = false, remembered = { false }, system = { false }))
        assertTrue(Look.opened(saved = null, intent = true, remembered = { false }, system = { false }))
        // No opener (a tapped push): a dark-only app on a light phone gets the dark screen open() gave it.
        assertTrue(Look.opened(null, null, { true }, { false }))
        assertFalse(Look.opened(null, null, { false }, { true }))
        // Hailbell was never opened from a screen on this phone: the phone's look, as before.
        assertTrue(Look.opened(null, null, no, { true }))
        assertFalse(Look.opened(null, null, no, { false }))
        // The app's setting and the dashboard's scheme still win over what was remembered.
        assertFalse(Look.dark(false, "dark", Look.opened(null, null, { true }, { true })))
        assertFalse(Look.dark(null, "light", Look.opened(null, null, { true }, { true })))
    }

    @Test fun theOpenersLookIsRememberedAcrossAColdStart() {
        val phone = HashMap<String, Boolean>()
        var writes = 0
        fun memory() = Look.Remembered({ phone["look"] }, { phone["look"] = it; writes++ })
        assertNull("nothing until a screen has opened Hailbell", memory().value)
        val first = memory()
        first.set(true)
        assertEquals(true, first.value)
        first.set(true)
        assertEquals("the same look again is not written again", 1, writes)
        assertEquals("after the app was closed", true, memory().value)
        memory().set(false)
        assertEquals(false, memory().value)
        val broken = Look.Remembered({ error("no storage") }, { error("no storage") })
        assertNull(broken.value)
        broken.set(true)
        assertEquals(true, broken.value)
    }
}
