package app.iptvcast

import android.app.Application
import android.media.session.PlaybackState
import android.os.Looper
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Base64

/** Only how long a test waits before it gives up. The computers of GitHub can be slow. */
private const val PATIENCE_MS = 60_000L

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w390dp-h844dp")
class AppTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val lookedUp = java.util.Collections.synchronizedList(mutableListOf<Int>())
    @Volatile private var movieCount = 10
    @Volatile private var episodeCount = 2
    @Volatile private var movieChecks = 0
    @Volatile private var refuse = false
    @Volatile private var moviesFail = false
    private val address get() = "http://127.0.0.1:${server.address.port}"

    @Before
    fun startServer() {
        server.createContext("/player_api.php") { exchange ->
            val query = exchange.requestURI.rawQuery
            val body = when {
                !query.startsWith("username=demo&password=p%40ss%20word") -> """{"user_info":{"auth":0}}"""
                "get_live_categories" in query -> """[{"category_id":"1","category_name":"News"},{"category_id":2,"category_name":"Sport"},{"category_id":"3","category_name":"Empty"}]"""
                "get_live_streams" in query -> """[
                    {"stream_id":101,"name":"Test News HD","category_id":"1","stream_icon":null,"category_ids":[1]},
                    {"stream_id":"102","name":"Test Sport","category_id":2,"stream_icon":""},
                    {"stream_id":103,"name":"Second News","category_id":"1"}]"""
                "get_vod_categories" in query || "get_series_categories" in query -> """[{"category_id":"9","category_name":"Drama"}]"""
                "get_vod_streams" in query -> """[{"stream_id":7,"name":"Test Movie","category_id":"9","container_extension":"mkv","added":"1700000000"}]"""
                "get_vod_info&vod_id=7" in query -> """{"info":{"plot":null,"description":"About a test.","releasedate":"2024-05-01","duration_secs":7080,"backdrop_path":[]}}"""
                "get_series_info&series_id=5" in query -> """{"info":{"plot":"A long story."},"episodes":{
                    "10":[{"id":"60","episode_num":1,"title":"Test Show S10E01","season":10,"container_extension":"mp4"}],
                    "2":[{"id":"51","episode_num":1,"title":"Pilot","season":2,"container_extension":"mkv"},
                         {"id":"52","episode_num":"2","title":"","season":2,"container_extension":"mkv"}]}}"""
                "get_series" in query -> """[{"series_id":5,"name":"Test Show","category_id":"9","cover":""}]"""
                "get_short_epg&stream_id=101" in query -> {
                    val now = System.currentTimeMillis() / 1000
                    """{"epg_listings":[
                        {"title":"${base64("Journaal ë")}","description":"","start_timestamp":"${now + 600}","stop_timestamp":"${now + 1200}"},
                        {"title":"${base64("Weather")}","description":"${base64("Rain")}","start_timestamp":"${now - 600}","stop_timestamp":"${now + 600}"}]}"""
                }
                "get_short_epg" in query -> """{"epg_listings":[]}"""
                else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["m3u8","ts"]}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/rich/player_api.php") { exchange ->
            val query = exchange.requestURI.rawQuery
            // One provider that puts the details in its lists, each in its own way.
            val body = when {
                "_categories" in query -> """[{"category_id":"1","category_name":"All"}]"""
                "get_vod_streams" in query -> (1..60).joinToString(",", "[", "]") {
                    """{"stream_id":$it,"name":"Film $it","category_id":"1","genre":"${if (it % 2 == 0) "Western" else "Comedy"}","cast":null,"rating":${if (it == 60) "\"\"" else "7.$it"},"year":"2020"}"""
                }
                "get_series" in query -> """[{"series_id":5,"name":"Dust","category_id":"1","genre":"Western / Drama","rating_5based":3.5,"releaseDate":"2021-01-01"},
                    {"series_id":6,"name":"Giggle","category_id":"1","genre":"Comedy","rating_5based":"3.5"}]"""
                "get_live_streams" in query -> "[]"
                else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["ts"]}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/mixed/player_api.php") { exchange ->
            val query = exchange.requestURI.rawQuery
            // Groups in several languages, and one group without a mark in which some titles have one.
            val body = when {
                "_categories" in query -> """[{"category_id":"1","category_name":"NL | Films"},{"category_id":"2","category_name":"FR | Action"},
                    {"category_id":"3","category_name":"4K"}]"""
                "get_vod_streams" in query -> """[{"stream_id":1,"name":"Dijk","category_id":"1","added":"1700000001","rating":"7"},
                    {"stream_id":2,"name":"Amour","category_id":"2","added":"1700000002","rating":"8"},
                    {"stream_id":3,"name":"Ocean","category_id":"3","added":"1700000003","rating":"7"},
                    {"stream_id":4,"name":"FR - Ocean bleu","category_id":"3","added":"1700000004","rating":"8"},
                    {"stream_id":6,"name":"FR┃ Ocean vert","category_id":"1","added":"1700000005","rating":"8"}]"""
                "get_series" in query -> """[{"series_id":5,"name":"Ocean Drive","category_id":"2","rating":"8"}]"""
                "get_live_streams" in query -> """[{"stream_id":101,"name":"Ocean TV","category_id":"2"},{"stream_id":102,"name":"Polder TV","category_id":"1"},
                    {"stream_id":103,"name":"Mer TV","category_id":"2"}]"""
                "get_short_epg&stream_id=103" in query -> {
                    val now = System.currentTimeMillis() / 1000
                    """{"epg_listings":[{"title":"${base64("Ocean news")}","description":"","start_timestamp":"${now - 60}","stop_timestamp":"${now + 6000}"}]}"""
                }
                "get_short_epg" in query -> """{"epg_listings":[]}"""
                else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["ts"]}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/bare/player_api.php") { exchange ->
            val query = exchange.requestURI.rawQuery
            val id = Regex("vod_id=(\\d+)").find(query)?.groupValues?.get(1)?.toInt()
            if (id != null) lookedUp += id
            // This provider only tells the genre of a movie when asked for it.
            val body = when {
                id != null -> """{"info":{"genre":"${if (id % 2 == 0) "Western" else "Comedy"}","cast":"Actor $id","director":null}}"""
                "_categories" in query -> """[{"category_id":"1","category_name":"2024"}]"""
                "get_vod_streams" in query -> (1..40).joinToString(",", "[", "]") { """{"stream_id":$it,"name":"Film $it","category_id":"1","rating":"7"}""" }
                "get_series" in query || "get_live_streams" in query -> "[]"
                else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["ts"]}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/growing/player_api.php") { exchange ->
            val query = exchange.requestURI.rawQuery
            if ("get_vod_streams" in query) movieChecks++
            if (moviesFail && "get_vod_streams" in query) {
                exchange.sendResponseHeaders(500, -1)
                return@createContext exchange.close()
            }
            val body = when {
                refuse -> """{"user_info":{"auth":0}}"""
                "_categories" in query -> """[{"category_id":"1","category_name":"All"}]"""
                "get_vod_streams" in query -> (1..movieCount).joinToString(",", "[", "]") { """{"stream_id":$it,"name":"Film $it","category_id":"1","added":"${1700000000 + it}"}""" }
                "get_series_info" in query -> """{"info":{},"episodes":{"1":[${(1..episodeCount).joinToString(",") { """{"id":"$it","episode_num":$it,"title":"Part $it","season":1}""" }}]}}"""
                "get_series" in query -> """[{"series_id":5,"name":"Dust","category_id":"1","last_modified":"1700000000"}]"""
                "get_live_streams" in query -> "[]"
                else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["ts"]}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/moved/player_api.php") { exchange ->
            exchange.responseHeaders.add("Location", "$address/player_api.php?${exchange.requestURI.rawQuery}")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/html/player_api.php") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write("<html>".toByteArray()) }
        }
        server.createContext("/panel513/player_api.php") { exchange ->
            exchange.sendResponseHeaders(513, -1)
            exchange.close()
        }
        server.start()
    }

    @After
    fun cleanUp() {
        server.stop(0)
        compose.runOnUiThread { TvService.stop(compose.activity) }
    }

    private fun client(path: String = "", password: String = "p@ss word") = Xtream(Login(address + path, "demo", password))

    @Test
    fun readsAccountAndBuildsStreamUrls() {
        assertEquals(Account("Active", listOf("m3u8", "ts"), "1"), client("/moved").account())
        assertEquals("$address/live/demo/p%40ss%20word/101.m3u8", client().url(Video(Kind.LIVE, "101", "", "", null), "m3u8"))
        assertEquals("$address/movie/demo/p%40ss%20word/7.mkv", client().url(Video(Kind.MOVIE, "7", "", "", null, "mkv"), "mkv"))
    }

    @Test
    fun acceptsServerAddressesAsPeopleTypeThem() {
        assertEquals("http://a.com:8080", Xtream.normalizeServer(" a.com:8080/ "))
        assertEquals("https://a.com", Xtream.normalizeServer("https://a.com/player_api.php?username=x"))
    }

    @Test
    fun errorsNeverContainThePassword() {
        val failures = listOf(client(password = "secret"), client("/html", "secret"), client("/missing", "secret"), Xtream(Login("127.0.0.1:1", "demo", "secret")))
        failures.forEach {
            val error = assertThrows(XtreamException::class.java) { it.account() }
            assertFalse(error.message!!, "secret" in error.message!!)
        }
    }

    @Test
    fun explainsError513AsAWrongLogin() {
        val error = assertThrows(XtreamException::class.java) { client("/panel513").account() }
        assertTrue(error.message!!, "username or password" in error.message!!)
        compose.field("Password").performTextReplacement("secret")
        compose.field("Password").assert(shows("••••••"))
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.field("Password").assert(shows("secret"))
    }

    @Test
    fun readsSeriesInOrderAndTheGuide() {
        val details = client().seriesDetails(Series("5", "Test Show", "9", null))
        assertEquals("A long story.", details.plot)
        assertEquals(listOf("2", "10"), details.seasons.map { it.number })
        assertEquals(
            listOf("Test Show S02E01 Pilot", "Test Show S02E02", "Test Show S10E01"),
            details.seasons.flatMap { it.episodes }.map { it.name },
        )
        val guide = client().guide(Video(Kind.LIVE, "101", "", "", null))
        assertEquals(listOf("Weather" to "Rain", "Journaal ë" to ""), guide.map { it.title to it.description })
    }

    @Test
    fun browsesGuideMoviesAndSeries() {
        logIn()
        compose.tab("Live")
        compose.tap("News")
        compose.waitUntil(PATIENCE_MS) { compose.onAllNodes(hasText("Weather", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.tap("TV guide")
        compose.waitFor("Journaal ë")
        compose.onNodeWithText("Journaal ë").performClick()
        compose.waitFor("Watch channel now")
        compose.onNodeWithText("Close").performClick()

        compose.tab("Movies")
        compose.waitFor("Just added")
        compose.onAllNodes(hasText("Test Movie")).onFirst().performClick()
        compose.waitFor("About a test.")
        compose.waitFor("2024, 1 h 58 min")
        compose.onNodeWithText("Watch on this phone").performClick()
        val model = (compose.activity.application as App).model
        assertTrue(model.player.currentMediaItem!!.localConfiguration!!.uri.toString().endsWith("/7.mkv"))
        compose.onNodeWithContentDescription("Leave full screen").performClick()
        compose.waitFor("About a test.")
        compose.onNodeWithContentDescription("Back").performClick()

        compose.tab("Series")
        compose.waitFor("All groups")
        compose.onAllNodes(hasText("Test Show")).onFirst().performClick()
        compose.waitFor("A long story.")
        compose.runOnIdle { model.watch(model.details["show:5"]!!.seasons[0].episodes[1], model.details["show:5"]!!.seasons.flatMap { it.episodes }) }
        compose.tap("Next episode")
        compose.waitFor("Season 10, episode 1")
        assertTrue(model.player.currentMediaItem!!.localConfiguration!!.uri.path!!.startsWith("/series/"))
    }

    @Test
    fun remembersWhatWasWatched() {
        val show = Series("5", "Test Show", "9", null)
        val episode = Video(Kind.EPISODE, "51", "Test Show S02E01 Pilot", "", null, "mkv", episode = Episode(show, "2", "1", "Pilot"))
        val list = listOf(Watched(episode, 60_000, 120_000, next = episode.copy(id = "52")), Watched(Video(Kind.MOVIE, "7", "Test Movie", "9", "http://a/b.jpg", "mkv"), 5, 10, true))
        assertEquals(list, Watched.listFromJson(Watched.listToJson(list)))
        assertEquals(emptyList<Watched>(), Watched.listFromJson(""))
    }

    private fun openTestShow(): Pair<AppModel, List<Video>> {
        logIn()
        compose.waitFor("Choose channels")
        val model = (compose.activity.application as App).model
        compose.runOnIdle { model.openSeries(Series("5", "Test Show", "9", null)) }
        compose.waitFor("A long story.")
        return model to model.details["show:5"]!!.seasons.flatMap { it.episodes }
    }

    private fun onTv(video: Video, positionMs: Long) = NowOnTv(video.name, false, positionMs, 1_200_000, video.key)

    @Test
    fun startsTheNextEpisodeOnTheTv() {
        val (model, episodes) = openTestShow()
        compose.runOnIdle { model.playOnTv(episodes[0]) }
        compose.waitUntil(PATIENCE_MS) { model.tvStarting == null } // There is no Chromecast here, so starting fails.
        compose.runOnIdle {
            model.tvChanged(onTv(episodes[0], 600_000), false)
            assertEquals(600_000L, model.positions[episodes[0].key])
            assertEquals(0.5f, model.watched(episodes[0])!!.fraction)
            model.tvChanged(onTv(episodes[0], 1_100_000), false)
            model.tvChanged(null, true)
        }
        compose.waitUntil(PATIENCE_MS) { model.tvVideo == episodes[1] }
        compose.runOnIdle {
            model.stopTv()
            assertTrue(model.watched(episodes[0])!!.done)
            assertFalse(episodes[0].key in model.positions)
            assertEquals(listOf(episodes[1].key), model.continueWatching.map { it.video.key })
            // A second report about the same end, or a stop from here, starts nothing.
            model.tvChanged(null, true)
            assertEquals(null, model.tvStarting)

            // After a restart it recognises what the TV plays, and still knows what comes next.
            val restarted = AppModel(model.getApplication())
            assertTrue(restarted.watched(episodes[0])!!.done)
            assertEquals(listOf(episodes[1].key), restarted.continueWatching.map { it.video.key })
            restarted.tvChanged(onTv(episodes[0], 60_000), false)
            assertEquals(episodes[0].key, restarted.tvVideo?.key)
            restarted.tvChanged(NowOnTv("Something else", false, 0, 0), false)
            assertEquals(null, restarted.tvVideo)
        }
    }

    @Test
    fun startsNoEpisodeWhenStoppedOrSwitchedOffOrAtTheEnd() {
        val (model, episodes) = openTestShow()
        fun after(video: Video, finished: Boolean): Video? {
            compose.runOnIdle { model.playOnTv(video) }
            compose.waitUntil(PATIENCE_MS) { model.tvStarting == null }
            compose.runOnIdle {
                model.tvChanged(onTv(video, 600_000), false)
                model.tvChanged(null, finished)
            }
            compose.waitForIdle()
            return model.tvStarting
        }
        assertEquals(null, after(episodes[0], finished = false))
        assertEquals(null, after(episodes.last(), finished = true))
        assertTrue(model.continueWatching.isEmpty())
        compose.onNodeWithText("Play the next episode automatically").performClick()
        assertEquals(null, after(episodes[0], finished = true))
        assertFalse(AppModel(model.getApplication()).autoplay)
    }

    @Test
    fun learnsWhereTheCreditsStart() {
        val (model, episodes) = openTestShow()
        fun play(video: Video) {
            compose.runOnIdle { model.playOnTv(video) }
            compose.waitUntil(PATIENCE_MS) { model.tvStarting == null }
        }
        // Without knowing the credits it goes on just before the end, so that the TV never becomes empty.
        play(episodes[0])
        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 1_190_000), false) }
        assertEquals(episodes[0], model.tvVideo)
        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 1_198_500), false) }
        assertEquals(episodes[1], model.tvVideo)
        assertTrue(model.watched(episodes[0])!!.done)
        assertEquals(0L, model.creditsMs(episodes[0]))

        // Going on halfway says nothing about credits. Near the end it does.
        play(episodes[0])
        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 600_000), false); model.skipTv(1) }
        assertEquals(0L, model.creditsMs(episodes[0]))
        play(episodes[0])
        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 1_140_000), false); model.skipTv(1) }
        assertEquals(60_000L, model.creditsMs(episodes[0]))

        // The next time that happens by itself, until switched off.
        play(episodes[1])
        compose.runOnIdle { model.tvChanged(onTv(episodes[1], 1_130_000), false) }
        assertEquals(episodes[1], model.tvVideo)
        compose.runOnIdle { model.openRemote() }
        compose.waitFor("Skips the credits, 01:00 before the end.")
        compose.runOnIdle { model.tvChanged(onTv(episodes[1], 1_141_000), false) }
        assertEquals(episodes[2], model.tvVideo)
        compose.runOnIdle { model.tvChanged(onTv(episodes[1], 1_141_000), false) } // Still the old one, just before the switch.
        assertTrue(model.watched(episodes[1])!!.done)
        compose.runOnIdle { model.forgetCredits(episodes[1]) }
        assertEquals(0L, AppModel(model.getApplication()).creditsMs(episodes[1]))
    }

    @Test
    fun showsControlsOutsideTheApp() {
        val (model, episodes) = openTestShow()
        compose.runOnIdle { model.playOnTv(episodes[0]) }
        compose.waitUntil(PATIENCE_MS) { model.tvStarting == null }
        compose.runOnIdle {
            assertEquals(null, TvService.latest) // It did not start, so there is nothing to control.
            model.tvChanged(onTv(episodes[0], 600_000), false)
        }
        assertEquals("Test Show", TvService.latest!!.title)
        assertEquals("Season 2, episode 1, on TV", TvService.latest!!.subtitle)

        val running = Robolectric.buildService(TvService::class.java).create().startCommand(0, 1)
        val service = running.get()
        val notification = shadowOf(service).lastForegroundNotification
        assertEquals(listOf("Pause", "Next", "Stop TV"), notification.actions.map { it.title })
        fun state() = service.state(TvService.latest!!)
        assertEquals(listOf("Back 30 seconds", "Forward 30 seconds", "Stop TV"), state().customActions.map { it.name })
        assertEquals(600_000L, state().position)

        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 700_000).copy(paused = true), false) }
        assertEquals(PlaybackState.STATE_PAUSED, state().state)
        assertEquals(700_000L, state().position)
        assertEquals("Resume", shadowOf(service).lastForegroundNotification.actions[0].title)

        assertEquals(PlaybackState.STATE_BUFFERING, service.state(TvService.latest!!.copy(starting = true)).state)

        // The next episode, and a tap on the notification opens the remote.
        compose.runOnIdle { model.skipTv(1) }
        assertEquals(episodes[1], model.tvVideo)
        compose.runOnIdle { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(compose.activity, shadowOf(notification.contentIntent).savedIntent) }
        assertEquals(Screen.Remote, model.screen)
        compose.runOnIdle { model.stopTv() }
        assertEquals(null, TvService.latest)
        running.destroy()
    }

    @Test
    fun startsTheNextEpisodeOnThePhone() {
        val (model, episodes) = openTestShow()
        compose.runOnIdle {
            model.watch(episodes[1], episodes)
            model.phoneFinished()
        }
        compose.waitUntil(PATIENCE_MS) { model.phoneVideo == episodes[2] }
        assertEquals(episodes[2], (model.screen as Screen.Watch).video)
        assertTrue(model.watched(episodes[1])!!.done)
        compose.runOnIdle { model.phoneFinished() }
        compose.waitForIdle()
        assertEquals(episodes[2], model.phoneVideo) // The last one.
    }

    @Test
    fun goesOnInASmallWindow() {
        // The provider does not answer until it sends something that is not a video.
        var broken = false
        server.createContext("/series/") { exchange ->
            if (!broken) return@createContext
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write("<html>".toByteArray()) }
        }
        val (model, episodes) = openTestShow()
        compose.runOnIdle {
            assertFalse(model.floating.wanted) // Nothing plays yet.
            model.watchOnPhone(episodes[1], episodes)
        }
        compose.waitForIdle()
        assertTrue(model.floating.wanted)
        compose.onNodeWithContentDescription("Pause").assertExists()

        compose.runOnIdle { model.inSmallWindow = true }
        compose.onNodeWithContentDescription("Pause").assertDoesNotExist()
        compose.runOnIdle { model.togglePhone() }
        compose.waitForIdle()
        assertFalse(model.player.playWhenReady)
        assertFalse(model.floating.plays)
        // Locking and unlocking the phone does not start a paused video.
        compose.runOnIdle { model.onHidden(); assertEquals(null, model.phoneVideo); model.onVisible() }
        compose.waitForIdle()
        assertEquals(episodes[1], model.phoneVideo)
        assertFalse(model.player.playWhenReady)
        // Not at the second attempt either.
        broken = true
        compose.runOnIdle { model.onHidden(); model.onVisible() }
        waitForFailure(model)
        assertFalse(model.player.playWhenReady)
        broken = false
        compose.runOnIdle { model.togglePhone() }
        compose.waitForIdle()
        assertTrue(model.floating.plays)
        // One that plays does go on.
        compose.runOnIdle { model.onHidden(); model.onVisible() }
        compose.waitForIdle()
        assertTrue(model.floating.plays)
        // The next episode goes on in the window.
        compose.runOnIdle { model.phoneFinished() }
        compose.waitUntil(PATIENCE_MS) { model.phoneVideo == episodes[2] }
        compose.waitForIdle()
        assertTrue(model.floating.wanted)
        // A failure shows in there, and the button tries again.
        broken = true
        compose.runOnIdle { model.playOnPhone(episodes[2]) }
        waitForFailure(model)
        compose.waitFor(model.playError!!)
        assertFalse(model.floating.plays)
        broken = false
        compose.runOnIdle { model.togglePhone() }
        assertEquals(null, model.playError)
        assertTrue(model.floating.plays)

        compose.runOnIdle { model.inSmallWindow = false }
        compose.onNodeWithContentDescription("Pause").assertExists()
        // An episode at its end does not start again either.
        finish(model, episodes[2])
        compose.runOnIdle { model.inSmallWindow = true; model.onHidden(); model.onVisible(); assertEquals(null, model.phoneVideo); model.inSmallWindow = false }
        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitForIdle()
        assertEquals(episodes[2], model.phoneVideo)
        // What goes to the TV does not float.
        compose.runOnIdle { model.playOnTv(episodes[1]); model.openRemote() }
        assertFalse(model.floating.wanted)
    }

    private fun waitForFailure(model: AppModel) = compose.waitUntil(PATIENCE_MS) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)) // It waits before the second attempt.
        model.playError != null
    }

    /** An empty list of videos is at its end at once. */
    private fun finish(model: AppModel, video: Video) {
        compose.runOnIdle { model.playOnPhone(video); model.player.clearMediaItems() }
        waitIdling { model.player.playbackState == androidx.media3.common.Player.STATE_ENDED }
    }

    /** For work on other threads that Compose does not know about. */
    private fun waitIdling(check: () -> Boolean) = compose.waitUntil(PATIENCE_MS) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }

    @Test
    fun watchesADownloadWithoutInternet() {
        val video = javaClass.getResource("/subtitled.mkv")!!.readBytes()
        server.createContext("/movie/") { exchange ->
            val asked = exchange.requestHeaders.getFirst("Range") == "bytes=0-0"
            if (asked) exchange.responseHeaders.add("Content-Range", "bytes 0-0/${video.size}")
            exchange.sendResponseHeaders(if (asked) 206 else 200, if (asked) 1 else video.size.toLong())
            exchange.responseBody.use { it.write(video, 0, if (asked) 1 else video.size) }
        }
        logIn()
        compose.tab("Movies")
        compose.waitFor("Just added")
        compose.onAllNodes(hasText("Test Movie")).onFirst().performClick()
        compose.waitFor("About a test.") // This moves the button.
        compose.tap("Download")
        // The size comes before the choice.
        waitIdling { compose.onAllNodes(hasText("less than 1 MB")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("Download"))[1].performClick()
        val model = (compose.activity.application as App).model
        val movie = (model.screen as Screen.MovieDetails).movie
        assertEquals("Waits for Wi-Fi", model.downloads.of(movie)!!.status(model.downloads))
        compose.runOnIdle { model.viewModelScope.launch { model.downloads.run() } }
        waitIdling { model.downloads.file(movie) != null }
        compose.waitFor("Downloaded, less than 1 MB")

        // The TV gets it through this phone, and the phone plays the file.
        assertTrue(tvAttempts(movie.copy(extension = "mp4"), convertOnly = true).all { it.convert })
        compose.runOnIdle { model.watchOnPhone(movie, listOf(movie)) }
        assertEquals("file", model.player.currentMediaItem!!.localConfiguration!!.uri.scheme)
        compose.runOnIdle { assertFalse(model.downloads.isHeld); model.back() }

        // A stream from the provider does hold up the downloads.
        compose.runOnIdle { model.watchOnPhone(movie.copy(id = "8"), emptyList()); assertTrue(model.downloads.isHeld); model.back(); assertFalse(model.downloads.isHeld) }

        // Without the provider, the downloads are still there.
        server.stop(0)
        val offline = AppModel(model.getApplication())
        waitIdling { offline.error != null && Section.entries.none(offline::isLoading) }
        compose.runOnIdle {
            // So are the lists.
            assertEquals(Screen.Home, offline.screen)
            assertEquals(listOf("Test Movie"), offline.catalogs[Section.MOVIES]!!.entries.map { it.name })
            offline.open(Screen.Downloads)
            offline.watch(movie, offline.downloads.around(movie))
            assertEquals("file", offline.player.currentMediaItem!!.localConfiguration!!.uri.scheme)
            assertEquals(null, offline.playError)
        }
        compose.runOnIdle { model.open(Screen.Downloads) }
        compose.waitFor("Only download on Wi-Fi")
    }

    @Test
    fun choosesSubtitlesOnTheRemote() {
        val (model, episodes) = openTestShow()
        compose.runOnIdle { model.playOnTv(episodes[0]) }
        compose.waitUntil(PATIENCE_MS) { model.tvStarting == null }
        compose.runOnIdle { model.tvChanged(onTv(episodes[0], 600_000), false); model.openRemote() }
        compose.tap("Subtitles and sound")
        compose.waitFor("Look for languages")
        compose.onNodeWithText("Done").performClick()
    }

    @Test
    fun keepsAdultGroupsOutOfTheNewestList() {
        val categories = listOf(Category("1", "Drama"), Category("2", "XXX | Adults"), Category("3", "Films 18+"), Category("4", "Young adulthood"))
        val movies = categories.map { Video(Kind.MOVIE, it.id, it.name, it.id, null, added = 10 - it.id.toLong()) }
        assertEquals(listOf("Drama", "Young adulthood"), Catalog(categories, movies).newest.map { it.name })
    }

    @Test
    fun makesInitialsForChannelsWithoutALogo() {
        assertEquals("N1", initials("NL┃ NPO 1 HD"))
        assertEquals("TV", initials("###"))
    }

    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    @Test
    fun suggestsTitlesAndLearnsFromStars() {
        logIn("/rich")
        compose.tab("Movies")
        compose.waitFor("Highly rated")
        val model = (compose.activity.application as App).model
        val movies = model.catalogs[Section.MOVIES]!!.entries
        compose.runOnIdle { listOf(2, 4).forEach { model.toggleFavourite(movies[it - 1]) } }
        compose.waitFor("Recommended for you")
        val picks = model.entries(Section.MOVIES, Group.Recommended).map { it.key.substringAfter(':').toInt() }
        assertTrue("$picks", picks.take(15).all { it % 2 == 0 } && 2 !in picks && 4 !in picks)
        assertEquals("Dust", model.entries(Section.SERIES, Group.Recommended).first().name)
        compose.onNodeWithContentDescription("See all: Recommended for you").performClick()
        compose.waitUntil(PATIENCE_MS) { model.group(Section.MOVIES) == Group.Recommended }
        val report = model.report()
        assertTrue(report, "genre 100%, cast 0%, director 0%, rating 98%, year 100%" in report)
        assertTrue(report, "Series: 2 (genre 100%, cast 0%, director 0%, rating 100%, year 50%)" in report)
        compose.runOnIdle { model.logout() }
        compose.waitUntil(PATIENCE_MS) { model.suggestions.isEmpty() }
    }

    @Test
    fun looksUpMoviesWhenTheListHasNoGenres() {
        logIn("/bare")
        compose.tab("Movies")
        compose.waitFor("Highly rated")
        val model = (compose.activity.application as App).model
        val movies = model.catalogs[Section.MOVIES]!!.entries
        assertEquals("a new user costs the provider nothing", emptyList<Int>(), lookedUp.toList())
        compose.runOnIdle { model.toggleFavourite(movies[1]) }
        fun picks() = model.entries(Section.MOVIES, Group.Recommended).map { it.key.substringAfter(':').toInt() }
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            picks().size > 15 && picks().take(15).all { it % 2 == 0 }
        }
        assertEquals("the starred movie comes first", 2, lookedUp.first())
        assertEquals("nothing is asked twice", lookedUp.distinct(), lookedUp.toList())
        assertTrue(model.report(), "Looked up: ${lookedUp.size} movies, ${lookedUp.size} with details" in model.report())
        // It is still known after a restart, and forgotten at another provider.
        val saved = compose.activity.getSharedPreferences("facts", android.content.Context.MODE_PRIVATE)
        assertEquals(Facts("Western", "Actor 2", ""), Facts.fromText(saved.getString("movie:2", "")!!))
        compose.runOnIdle { model.login(Login("$address/rich", "demo", "p@ss word")) }
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            saved.getString("server", "")!!.endsWith("/rich")
        }
        assertFalse(saved.contains("movie:2"))
    }

    @Test
    fun doesNotLookUpWhileSomethingPlays() {
        logIn("/bare")
        compose.tab("Movies")
        compose.waitFor("Highly rated")
        val model = (compose.activity.application as App).model
        val movies = model.catalogs[Section.MOVIES]!!.entries
        compose.runOnIdle {
            model.watch(movies[4] as Video, movies)
            model.toggleFavourite(movies[1])
        }
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            finishWork()
        }
        assertFalse("$lookedUp", 2 in lookedUp)
    }

    /** Moves the clock of the app. What the app fetches takes real time, so the clock waits for that at every step. */
    private fun pass(minutes: Long) = repeat(8) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(minutes * 60 / 8))
        finishWork()
    }

    /** Waits until nothing happens on other threads any more. */
    private fun finishWork() {
        var quiet = 0
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            quiet = if (isWorking()) 0 else quiet + 1
            quiet == 5
        }
        compose.waitForIdle()
    }

    /** Coroutine threads without work are parked. */
    private fun isWorking() = Thread.getAllStackTraces().any { (thread, stack) ->
        thread.name.startsWith("DefaultDispatcher-worker") && stack.isNotEmpty() && stack.none { it.methodName == "tryPark" }
    }

    private fun growing(metered: Boolean = false): AppModel {
        val network = compose.activity.getSystemService(android.net.ConnectivityManager::class.java)
        shadowOf(network).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                if (metered) android.net.ConnectivityManager.TYPE_MOBILE else android.net.ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
        logIn("/growing")
        val model = (compose.activity.application as App).model
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            Section.entries.all { it in model.catalogs }
        }
        return model
    }

    private fun AppModel.newestMovie() = entries(Section.MOVIES, Group.Newest).first().name

    @Test
    fun addsNewMoviesByItself() {
        val model = growing()
        val before = model.catalogs[Section.MOVIES]!!
        assertEquals("Film 10", model.newestMovie())
        movieCount = 12
        pass(20)
        assertEquals("a large list is not fetched all the time", 1, movieChecks)
        pass(15)
        assertEquals("Film 12", model.newestMovie())
        val after = model.catalogs[Section.MOVIES]!!
        assertTrue("titles that did not change are shared", before.entries.indices.all { before.entries[it] === after.entries[it] })
        assertTrue(model.report(), Regex("New movies: list is \\d+ min old, 1 automatic checks, 2 added").containsMatchIn(model.report()))
        // Nothing new: the same list stays, so that nothing is drawn or worked out again.
        pass(35)
        assertEquals(3, movieChecks)
        assertTrue(after === model.catalogs[Section.MOVIES])
        // A provider in trouble does not empty the app.
        movieCount = 0
        pass(35)
        assertEquals("Film 12", model.newestMovie())
        assertTrue(model.report(), "last check failed" in model.report())
        assertEquals(null, model.error)
        movieCount = 13
        pass(8)
        assertEquals("Film 13", model.newestMovie())
    }

    @Test
    fun startsWithTheListsOfTheLastTime() {
        val model = growing()
        val lists = java.io.File(model.getApplication<Application>().noBackupFilesDir, "lists")
        waitIdling { lists.list().orEmpty().toSet() == setOf("live", "movies", "series") }
        movieCount = 11
        val again = AppModel(model.getApplication())
        assertEquals("does not wait for anything", Screen.Home, again.screen)
        waitIdling { again.account != null && Section.entries.all { it in again.catalogs } }
        assertEquals("Film 10", again.newestMovie())
        assertEquals("a recent list is not fetched again", 1, movieChecks)
        assertTrue(again.report(), "kept on the phone" in again.report())

        // An old one is, right after the start.
        lists.listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 3 * 3600_000) }
        val later = AppModel(model.getApplication())
        later.onVisible()
        waitIdling { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); later.catalogs[Section.MOVIES]?.entries?.size == 11 }
        waitIdling { System.currentTimeMillis() - java.io.File(lists, "movies").lastModified() < 3600_000 }
        waitIdling { System.currentTimeMillis() - java.io.File(lists, "live").lastModified() < 3600_000 }

        // A subscription that ended leads to the login, and logging out leaves nothing behind.
        refuse = true
        val refused = AppModel(model.getApplication())
        waitIdling { refused.screen == Screen.LoginForm }
        assertEquals("Username or password is not accepted.", refused.error)
        assertEquals("demo", refused.savedLogin.username)
        refused.logout()
        waitIdling { lists.list().orEmpty().isEmpty() }
    }

    @Test
    fun looksForNewMoviesWhenTheAppComesBack() {
        val model = growing()
        compose.runOnIdle { model.onHidden() }
        movieCount = 11
        pass(120)
        assertEquals("nothing happens in the background", 1, movieChecks)
        compose.runOnIdle { model.onVisible() }
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            model.newestMovie() == "Film 11"
        }
    }

    @Test
    fun waitsWithNewMoviesWhileSomethingPlays() {
        val model = growing()
        val movies = model.catalogs[Section.MOVIES]!!.entries
        compose.runOnIdle { model.watch(movies[0] as Video, movies) }
        pass(60)
        assertEquals(1, movieChecks)
        compose.runOnIdle { model.back() }
        pass(2)
        assertEquals(2, movieChecks)
    }

    @Test
    fun looksLessOftenOnMobileData() {
        growing(metered = true)
        pass(120)
        assertEquals(1, movieChecks)
        pass(260)
        assertEquals(2, movieChecks)
    }

    @Test
    fun findsNewEpisodesOfAShowThatWasOpenedBefore() {
        val model = growing()
        val show = model.catalogs[Section.SERIES]!!.entries.single() as Series
        fun episodes() = model.details[show.key]?.seasons?.single()?.episodes?.size
        fun openAndCount(count: Int) {
            compose.runOnIdle { model.openSeries(show) }
            compose.waitUntil(PATIENCE_MS) {
                shadowOf(Looper.getMainLooper()).idle()
                episodes() == count
            }
            compose.runOnIdle { model.back() }
        }
        openAndCount(2)
        episodeCount = 3
        pass(15)
        openAndCount(3)
    }

    private fun logIn(path: String = "") {
        compose.field("Server address").performTextReplacement(address + path)
        compose.field("Username").performTextReplacement("demo")
        compose.field("Password").performTextReplacement("p@ss word")
        compose.onNodeWithText("Connect").performClick()
    }

    private fun AppModel.names(section: Section) = catalogs[section]?.entries.orEmpty().map { it.name }

    @Test
    fun hidesOtherLanguagesEverywhere() {
        logIn("/mixed")
        val model = (compose.activity.application as App).model
        waitIdling { Section.entries.all { it in model.catalogs } }
        val french = model.catalogs[Section.LIVE]!!.entries.first { it.name == "Ocean TV" }
        val mer = model.catalogs[Section.LIVE]!!.entries.first { it.name == "Mer TV" } as Video
        val amour = model.catalogs[Section.MOVIES]!!.entries.first { it.name == "Amour" } as Video
        compose.runOnIdle {
            model.toggleFavourite(french)
            model.choose(Section.MOVIES, Group.Of(Category("2", "FR | Action")))
            model.viewModelScope.launch { model.loadGuide(mer) }
        }
        waitIdling { model.guide(mer).isNotEmpty() }
        compose.runOnIdle { model.search("ocean") }
        waitIdling { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)); model.found?.programmes?.size == 1 }
        assertEquals(listOf("Ocean", "FR - Ocean bleu", "FR┃ Ocean vert"), model.found!!.movies.map { it.name })
        waitIdling { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); model.entries(Section.MOVIES, Group.Recommended).size == 5 }

        // Off until someone picks a language in the menu.
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.tap("Languages")
        compose.waitFor("6 titles and channels")
        compose.onNodeWithText("Show all").assertDoesNotExist()
        compose.tap("Dutch")
        waitIdling { model.names(Section.SERIES).isEmpty() }
        finishWork()
        assertEquals(listOf("Dijk", "Ocean"), model.names(Section.MOVIES))
        assertEquals(listOf("Polder TV"), model.names(Section.LIVE))
        assertEquals(listOf("NL | Films", "4K"), model.catalogs[Section.MOVIES]!!.categories.map { it.name })
        assertEquals(listOf("Ocean", "Dijk"), model.entries(Section.MOVIES, Group.Newest).map { it.name })
        assertEquals("the group that was open is gone", Group.All, model.group(Section.MOVIES))
        waitIdling { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); model.found?.movies?.size == 1 }
        assertEquals(listOf("Ocean"), model.found!!.movies.map { it.name })
        assertTrue(model.found!!.run { programmes.isEmpty() && channels.isEmpty() && series.isEmpty() })
        pass(1)
        assertEquals(setOf("Dijk", "Ocean"), model.entries(Section.MOVIES, Group.Recommended).map { it.name }.toSet())
        assertTrue(model.entries(Section.SERIES, Group.Recommended).isEmpty())
        // What someone chose by hand stays.
        assertEquals(listOf("Ocean TV"), model.favourites(Section.LIVE).map { it.name })
        compose.runOnIdle { model.positions[amour.key] = 60_000 }
        assertEquals(listOf("Amour"), model.continueWatching.map { it.video.name })
        assertTrue(model.report(), "Languages: nl, hidden: live tv 2, movies 3, series 1" in model.report())

        // The choice is there after a restart, for the kept lists and for new ones.
        val lists = java.io.File(model.getApplication<Application>().noBackupFilesDir, "lists")
        waitIdling { lists.list().orEmpty().toSet() == setOf("live", "movies", "series") }
        val again = AppModel(model.getApplication())
        waitIdling { Section.entries.all { it in again.catalogs } }
        assertEquals(listOf("Dijk", "Ocean"), again.names(Section.MOVIES))
        compose.runOnIdle { again.reload() }
        waitIdling { !again.busy }
        assertEquals(listOf("Dijk", "Ocean"), again.names(Section.MOVIES))

        // It still knows a hidden channel that the TV was playing before the restart.
        compose.runOnIdle { again.tvChanged(NowOnTv(mer.name, false, 0, 0, mer.key), false) }
        assertEquals("Mer TV", again.tvVideo?.name)
        compose.runOnIdle { again.stopTv() }

        // One tap brings everything back.
        compose.tap("Show all")
        waitIdling { model.names(Section.MOVIES).size == 5 && model.names(Section.SERIES).size == 1 && model.names(Section.LIVE).size == 3 }
        assertEquals(emptySet<String>(), AppModel(model.getApplication()).chosenLanguages)
    }

    @Test
    fun saysThatThereAreNoLanguagesOnlyWhenAllListsAreThere() {
        moviesFail = true
        logIn("/growing")
        val model = (compose.activity.application as App).model
        waitIdling { model.screen == Screen.Home && !model.busy }
        assertEquals(setOf(Section.LIVE, Section.SERIES), model.catalogs.keys.toSet())
        compose.runOnIdle { model.open(Screen.Languages) }
        compose.waitFor("Not all lists are there yet.")
        moviesFail = false
        compose.runOnIdle { model.load(Section.MOVIES) }
        compose.waitFor("Your provider does not mark languages, so there is nothing to choose.")
    }

    @Test
    fun crashReportsLeaveOutMessages() {
        val crash = CrashLog.describe(Thread.currentThread(), IllegalStateException("http://a/secret", RuntimeException("secret")))
        assertTrue(crash, "java.lang.IllegalStateException" in crash && "java.lang.RuntimeException" in crash && "AppTest" in crash)
        assertFalse(crash, "secret" in crash)
    }

    @Test
    fun keepsResultsForTheReport() {
        val result = PlayResult("NL┃ \"Test\"", phone = "plays (mkv)")
        assertEquals(result, PlayResult.fromJson(result.toJson()))
    }

    @Test
    fun logsInSearchesAndSwitchesChannels() {
        logIn()
        compose.waitFor("Choose channels")

        // Search over all categories, then add a favourite.
        compose.tab("Search")
        compose.field("Channels, programmes, movies, series").performTextReplacement("sport test")
        compose.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)) } // The search waits for the next letter.
        compose.waitFor("Test Sport")
        compose.onNodeWithText("Test News HD").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add Test Sport to favourites").performClick()
        compose.onNodeWithContentDescription("Clear").performClick()
        compose.tab("Home")
        compose.waitFor("Test Sport")

        // Star a group. The live tab then starts with it, and leaves out groups without channels.
        compose.tab("Live")
        compose.onNodeWithContentDescription("All groups").performClick()
        compose.waitFor("2 channels")
        compose.onNodeWithText("Empty").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add News to the starred groups").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitFor("News")
        compose.onNodeWithText("Sport").assertDoesNotExist()

        // Open a channel and go to the next one.
        compose.tap("News")
        compose.tap("Test News HD")
        compose.onNodeWithText("Previous").assertDoesNotExist()
        compose.onNodeWithText("Next").performClick()
        compose.waitFor("Previous")
        compose.onNodeWithText("Next").assertDoesNotExist()

        val model = (compose.activity.application as App).model
        assertTrue(model.player.currentMediaItem!!.localConfiguration!!.uri.toString().endsWith("/103.m3u8"))
        assertFalse(model.report(), "127.0.0.1" in model.report() || "p@ss" in model.report())

        // The next start logs in by itself.
        val restarted = AppModel(model.getApplication())
        compose.waitUntil(PATIENCE_MS) {
            shadowOf(Looper.getMainLooper()).idle() // This model is not on screen, so Compose does not wait for it.
            restarted.screen == Screen.Home
        }
        compose.runOnIdle {
            assertEquals(listOf("Test Sport"), restarted.favourites(Section.LIVE).map { it.name })
            restarted.logout()
            assertEquals("", restarted.savedLogin.password)
        }
    }

    /** Matches what is on screen; hasText would also match the raw password behind the dots. */
    private fun shows(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text))

    private fun ComposeTestRule.field(label: String) =
        onNode(hasText(label) and hasSetTextAction())

    private fun ComposeTestRule.waitFor(text: String) =
        waitUntil(PATIENCE_MS) { onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeTestRule.tab(name: String) {
        val tab = hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        waitUntil(PATIENCE_MS) { onAllNodes(tab).fetchSemanticsNodes().isNotEmpty() }
        onNode(tab).performClick()
    }

    private fun ComposeTestRule.tap(text: String) {
        waitFor(text)
        onNodeWithText(text).performClick()
    }
}
