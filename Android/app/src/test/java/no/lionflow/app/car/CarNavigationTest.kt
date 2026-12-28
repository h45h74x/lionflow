package no.lionflow.app.car

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.OnDoneCallback
import androidx.car.app.ScreenManager
import androidx.car.app.model.Action
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.testing.SessionController
import androidx.car.app.testing.TestCarContext
import androidx.car.app.testing.navigation.TestNavigationManager
import androidx.lifecycle.Lifecycle
import no.lionflow.app.nav.LaneWay
import no.lionflow.app.nav.NavGeo
import no.lionflow.app.nav.NavLane
import no.lionflow.app.nav.NavPoint
import no.lionflow.app.nav.NavRoute
import no.lionflow.app.nav.NavStep
import no.lionflow.app.nav.Navigator
import no.lionflow.app.nav.Turn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * The navigation as Android Auto sees it, with its own test stand-ins for the car: asked to navigate somewhere, the
 * route is shown and told to the car; a test drive follows it to the end; and it can be ended and taken up again.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = CarRealScreensTest.CarApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarNavigationTest {
    private val out = File(System.getProperty("carPreviewDir") ?: "build/car-previews").apply { mkdirs() }
    private val app get() = RuntimeEnvironment.getApplication() as CarRealScreensTest.CarApp
    private lateinit var ctx: TestCarContext
    private lateinit var session: SessionController
    private val main = MainSession()
    private var asks = 0

    private fun idle(sec: Long = 0) = shadowOf(Looper.getMainLooper()).let { if (sec > 0) it.idleFor(Duration.ofSeconds(sec)) else it.idle() }
    /** The route is worked out on other threads: waits for them, too. */
    private fun until(what: String, ok: () -> Boolean) { for (i in 0 until 150) { idle(); if (ok()) return; Thread.sleep(20); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }; throw AssertionError("$what: ${Navigator.state.value?.let { "${it.phase} ${it.error} ${it.points}" }}, $asks asked, at ${Navigator.pos.value?.lat}, on $top, ${app.remote.log.toList().takeLast(6)}") }
    private fun faults() = app.remote.log.filter { it.contains("Android Auto:") && !it.contains("3D map") && !it.contains("test drive asked") }
    private val top get() = ctx.getCarService(ScreenManager::class.java).top
    private val car get() = ctx.getCarService(TestNavigationManager::class.java)

    private fun at(e: Double, n: Double) = (59.911 + n / 110_570.0) to (10.75 + e / (111_320.0 * Math.cos(Math.toRadians(59.911))))

    /** North 900 m, right for 1200 m, a roundabout, and 500 m on to the end; by way of a charger when asked for one. */
    private fun route(points: List<NavPoint>): NavRoute {
        val corners = listOf(0.0 to 0.0, 0.0 to 900.0, 1200.0 to 900.0, 1200.0 to 1400.0)
        val pts = ArrayList<Pair<Double, Double>>(); val turns = ArrayList<Int>()
        for (i in 0 until corners.size - 1) {
            turns += pts.size
            val (ax, ay) = corners[i]; val (bx, by) = corners[i + 1]
            for (k in 0 until 40) pts += at(ax + (bx - ax) * k / 40, ay + (by - ay) * k / 40)
        }
        pts += at(corners.last().first, corners.last().second)
        val la = DoubleArray(pts.size) { pts[it].first }; val lo = DoubleArray(pts.size) { pts[it].second }; val m = DoubleArray(pts.size)
        for (i in 1 until pts.size) m[i] = m[i - 1] + NavGeo.metres(la[i - 1], lo[i - 1], la[i], lo[i])
        val last = points.size - 1
        val stop = turns[2] - 10
        val steps = ArrayList<NavStep>()
        steps += NavStep(Turn.RIGHT, turns[1], m[turns[1]], 0, "Sving til høyre inn på Dronning Eufemias gate.", "Sving til høyre.", "Sving til høyre.", "Fortsett i 1 kilometer.", "Dronning Eufemias gate",
            lanes = listOf(NavLane(LaneWay.LEFT, 0), NavLane(LaneWay.THROUGH, 0), NavLane(LaneWay.THROUGH or LaneWay.RIGHT, LaneWay.RIGHT)))
        if (last > 0) steps += NavStep(Turn.DESTINATION, stop, m[stop], 0, "Du er fremme.", "Du er fremme.", "Du er fremme.", "")
        steps += NavStep(Turn.ROUNDABOUT, turns[2], m[turns[2]], last, "Ta 3. avkjørsel i rundkjøringen inn på E6.", "Ta 3. avkjørsel.", "Ta 3. avkjørsel.", "", "E6", "Trondheim", roundaboutExit = 3, exitAngle = 270)
        steps += NavStep(Turn.DESTINATION_RIGHT, pts.size - 1, m.last(), last, "Du er fremme. Det er på høyre side.", "Du er fremme.", "Du er fremme.", "")
        return NavRoute(la, lo, m, DoubleArray(pts.size) { m[it] / 14.0 }, steps, points, if (last > 0) intArrayOf(stop, pts.size - 1) else intArrayOf(pts.size - 1), "Kjør nordover.")
    }

    private fun gps(e: Double, n: Double, speed: Float = 14f, bearing: Float = 0f) {
        // Positions come once a second.
        idle(1)
        val lm = app.getSystemService(LocationManager::class.java)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val (la, lo) = at(e, n)
        shadowOf(lm).simulateLocation(Location(LocationManager.GPS_PROVIDER).apply {
            latitude = la; longitude = lo; this.speed = speed; this.bearing = bearing; accuracy = 5f
            time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        idle()
    }

    private fun picture(name: String, visible: Rect = Rect(620, 104, 1920, 720), w: Int = 1920, h: Int = 720) {
        val s = top as DrawnScreen
        // Drawn a few times, so the map has turned and zoomed to where it should be, and has had time to come.
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (i in 0 until 60) {
            s.paint(Canvas(bmp), CarSurface.Frame(w, h, 160, visible, visible))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(if (i % 20 == 0) 750 else 10)); if (i % 20 == 0) { Thread.sleep(300); idle() }
        }
        FileOutputStream(File(out, "nav-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun tap(a: Action) { a.onClickDelegate!!.sendClick(object : OnDoneCallback {}); idle() }

    /** A piece of a town: streets that meet from tile to tile, a park and some water. */
    private fun town(): Bitmap {
        val b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888); val c = Canvas(b); val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(0xFFF2EFE9.toInt())
        p.color = 0xFFC8E6B4.toInt(); c.drawRect(20f, 20f, 100f, 110f, p); p.color = 0xFFAAD3DF.toInt(); c.drawCircle(200f, 200f, 34f, p)
        p.color = 0xFFFFFFFF.toInt(); p.strokeWidth = 9f
        for (q in listOf(8f, 120f)) { c.drawLine(q, 0f, q, 256f, p); c.drawLine(0f, q, 256f, q, p) }
        p.color = 0xFFF7C27A.toInt(); p.strokeWidth = 12f; c.drawLine(0f, 0f, 256f, 256f, p)
        return b
    }

    @Before fun setUp() {
        val tile = town(); CarMap.drawnTile = { _, _, _ -> tile }
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.setRaw("carTheme", "dark"); app.settings.setRaw("navResume", ""); app.settings.setRaw("navAvoid", "")
        Navigator.finder = { _, points, _, _, _, _ -> asks++; route(points) }
        ctx = TestCarContext.createCarContext(app)
    }

    private fun open(intent: Intent) {
        session = SessionController(main, ctx, intent)
        session.moveToState(Lifecycle.State.RESUMED)
        CarTestKit.onShow(ctx)
    }

    @After fun tearDown() { CarMap.drawnTile = null; Navigator.endTestDrive(); Navigator.stop(); idle() }

    private val dest = at(1200.0, 1400.0)
    private fun geo(more: String = "") = Uri.parse(String.format(java.util.Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f(Oslo+S)%s", dest.first, dest.second, dest.first, dest.second, more))

    @Test fun asksOfOtherAppsAreUnderstood() {
        val (place, words) = parseNavigate(Uri.parse("geo:0,0?q=1600+Amphitheatre+parkway&mode=d&intent=add_a_stop"))
        assertNull(place); assertEquals("1600 Amphitheatre parkway", words)
        assertEquals("add_a_stop", navigateParam(Uri.parse("geo:0,0?q=x&mode=d&intent=add_a_stop"), "intent"))
        assertEquals("avoid_tolls", navigateParam(Uri.parse("geo.action:?act=avoid_tolls"), "act"))
        assertNull(navigateParam(Uri.parse("geo:59.9,10.7"), "intent"))
        assertEquals("Oslo S", parseNavigate(geo()).first?.name)
    }

    @Test fun navigatesWhereItIsAskedTo() {
        open(Intent(Intent.ACTION_MAIN))
        assertTrue("the start screen", top is HomeScreen)
        gps(0.0, 0.0, 0f)
        // "Navigate to Oslo S", as the assistant sends it.
        main.onNewIntent(Intent(CarContext.ACTION_NAVIGATE, geo())); idle()
        assertTrue("the navigation shows, was $top", top is NavScreen)
        gps(0.0, 5.0, 3f)
        until("a route") { Navigator.state.value?.phase == Navigator.Phase.DRIVING }
        assertEquals("the car is told once that LionFlow navigates", 1, car.navigationStartedCount)

        gps(0.0, 400.0)
        var t = top.onGetTemplate() as NavigationTemplate
        val info = t.navigationInfo as RoutingInfo
        assertEquals("Sving til høyre inn på Dronning Eufemias gate", info.currentStep!!.cue!!.toString())
        assertEquals("the lanes show close to the turn", 3, info.currentStep!!.lanes.size)
        assertEquals(500.0, info.currentDistance!!.displayDistance, 1.0)
        assertNotNull(t.destinationTravelEstimate)
        assertEquals("closer, further out, 3D and the whole way", 4, t.mapActionStrip!!.actions.size)
        val trip = car.tripsSent.last()
        assertEquals("Oslo S", trip.destinations.last().name!!.toString()); assertEquals(1, trip.steps.size)
        picture("turn-3d")
        tap(t.mapActionStrip!!.actions[2]); gps(0.0, 410.0); picture("turn")
        t = top.onGetTemplate() as NavigationTemplate; tap(t.mapActionStrip!!.actions[2])
        app.settings.setRaw("carTheme", "light"); gps(0.0, 420.0); picture("turn-light", Rect(500, 90, 1280, 720), 1280)
        app.settings.setRaw("carTheme", "dark"); top.invalidate()

        // What can be said during the drive.
        main.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo.action:?act=mute"))); idle(); assertFalse(Navigator.voiceOn(app))
        main.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo.action:?act=unmute"))); idle(); assertTrue(Navigator.voiceOn(app))
        main.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo.action:?act=route_overview"))); idle()
        picture("overview")
        main.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo.action:?act=follow_mode"))); idle()

        // A wrong turn: a new way is found.
        val before = asks
        for (i in 1..12) { gps(0.0, 900.0 + i * 20) }
        until("a new route") { asks > before }

        // Ended by voice: the car is told, and the start screen is back.
        main.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo.action:?act=exit_navigation"))); idle()
        assertNull(Navigator.state.value); assertEquals(1, car.navigationEndedCount); assertTrue(top is HomeScreen)
        assertNull("nothing left to take up again", Navigator.unfinished(app))
        assertEquals(emptyList<String>(), faults())
        session.moveToState(Lifecycle.State.DESTROYED); idle()
    }

    @Test fun theLiveMapNeedsNoDestination() {
        open(Intent(Intent.ACTION_MAIN))
        gps(0.0, 0.0, 0f)
        (top as DrawnScreen).let { s -> picture("start"); val h = s.tappable.first { it.key == "live" }; s.onTap(h.rect.centerX(), h.rect.centerY()); idle() }
        assertTrue("the live map shows, was $top", top is NavScreen)
        gps(0.0, 100.0)
        var t = top.onGetTemplate() as NavigationTemplate
        assertNull("no directions", t.navigationInfo); assertNull(t.destinationTravelEstimate)
        assertEquals("back, search and how it looks", 3, t.actionStrip!!.actions.size)
        assertEquals("closer, further out and 3D", 3, t.mapActionStrip!!.actions.size)
        assertNull(Navigator.state.value); assertEquals("nothing is navigated", 0, car.navigationStartedCount)
        picture("live")
        // Somewhere to go is asked for: the same screen guides there, and goes on as the live map when that is ended.
        Navigator.start(ctx, listOf(NavPoint("Oslo S", dest.first, dest.second))); gps(0.0, 120.0)
        until("a route") { Navigator.state.value?.phase == Navigator.Phase.DRIVING }
        t = top.onGetTemplate() as NavigationTemplate; assertNotNull(t.navigationInfo)
        tap(t.actionStrip!!.actions.last())
        assertNull(Navigator.state.value); assertTrue(top is NavScreen)
        t = top.onGetTemplate() as NavigationTemplate; assertNull(t.navigationInfo)
        tap(t.actionStrip!!.actions.first()); assertTrue(top is HomeScreen)
        Navigator.dropUnfinished(app)
        assertEquals(emptyList<String>(), faults())
        session.moveToState(Lifecycle.State.DESTROYED); idle()
    }

    @Test fun testDriveGoesAllTheWay() {
        open(Intent(CarContext.ACTION_NAVIGATE, geo()))
        // Asked for a test drive, as Android Auto's checks do.
        car.navigationManagerCallback!!.onAutoDriveEnabled()
        gps(0.0, 0.0, 0f)
        until("a route") { Navigator.state.value?.phase == Navigator.Phase.DRIVING }
        val c = at(900.0, 900.0)
        Navigator.addStop(NavPoint("Ionity Oslo", c.first, c.second, true, 20)); idle()
        until("a route by way of the charger") { Navigator.state.value?.route?.points?.size == 2 && Navigator.state.value?.rerouting == false }
        assertEquals(listOf("Ionity Oslo", "Oslo S"), Navigator.state.value!!.points.map { it.name })
        idle(20)
        assertTrue("the car moves by itself", (Navigator.state.value?.progress?.along ?: 0.0) > 150)
        (top as NavScreen).onGetTemplate()
        for (i in 0 until 400) { if (Navigator.state.value?.points?.size == 1) break; idle(1) }
        assertEquals("the charger is reached and passed", 1, Navigator.state.value?.points?.size)
        for (i in 0 until 30) { val p = Navigator.state.value?.progress ?: break; if (Navigator.state.value?.route?.steps?.getOrNull(p.next)?.turn == Turn.ROUNDABOUT && p.toStep < 200) break; idle(1) }
        picture("roundabout", Rect(0, 104, 1216, 720))
        for (i in 0 until 400) { if (Navigator.state.value?.phase == Navigator.Phase.ARRIVED) break; idle(1) }
        assertEquals(Navigator.Phase.ARRIVED, Navigator.state.value?.phase)
        assertTrue((top.onGetTemplate() as NavigationTemplate).navigationInfo is MessageInfo)
        assertEquals(1, car.navigationEndedCount)
        assertEquals(emptyList<String>(), faults())
        session.moveToState(Lifecycle.State.DESTROYED); idle()
    }

    @Test fun givesWayAndIsTakenUpAgain() {
        open(Intent(CarContext.ACTION_NAVIGATE, geo()))
        gps(0.0, 0.0, 0f)
        until("a route") { Navigator.state.value?.phase == Navigator.Phase.DRIVING }
        // Android Auto is disconnected in the middle of the drive.
        session.moveToState(Lifecycle.State.DESTROYED); idle()
        assertNull(Navigator.state.value)
        assertEquals(listOf("Oslo S"), Navigator.unfinished(app)?.map { it.name })
        // Back again: it asks whether to go on.
        ctx = TestCarContext.createCarContext(app)
        val again = SessionController(MainSession(), ctx, Intent(Intent.ACTION_MAIN)); again.moveToState(Lifecycle.State.RESUMED); idle()
        assertTrue("was $top", top is NavResumeScreen)
        top.onGetTemplate()
        // Another app starts to navigate: LionFlow stops at once.
        Navigator.start(ctx, listOf(NavPoint("Oslo S", dest.first, dest.second))); gps(0.0, 0.0, 0f)
        until("a route") { Navigator.state.value?.phase == Navigator.Phase.DRIVING }
        car.navigationManagerCallback!!.onStopNavigation(); idle()
        assertNull(Navigator.state.value)
        assertEquals(emptyList<String>(), faults())
        again.moveToState(Lifecycle.State.DESTROYED); idle()
    }

    @Test fun asksBeforeUsingTheLocation() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        open(Intent(CarContext.ACTION_NAVIGATE, geo()))
        assertTrue("was $top", top is LocationAskScreen)
        top.onGetTemplate()
        assertNull(Navigator.state.value)
        session.moveToState(Lifecycle.State.DESTROYED); idle()
    }
}
