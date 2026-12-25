package com.loopr.player

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Drives a real floating window on a device.
 *
 * A floating window is an overlay drawn by a service, so nothing in the accessibility tree or in
 * `adb shell input` can reach it — its pinch-resize can only be exercised by injecting genuine
 * multi-pointer events, which is what `UiAutomation` is for. The window's geometry is read back
 * from `dumpsys window`, the same ground truth used by hand.
 *
 * Requires: a video in MediaStore, and "display over other apps" allowed:
 *   adb shell appops set com.loopr.player SYSTEM_ALERT_WINDOW allow
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class FloatingWindowTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    private fun density() = context.resources.displayMetrics.density
    private fun screenWidth() = context.resources.displayMetrics.widthPixels

    @Before
    fun openWindow() = openWindow(PlayerActivity.UNSET, PlayerActivity.UNSET)

    private fun openWindow(aMs: Long, bMs: Long) {
        val video = firstVideo()
        assumeTrue("no video in MediaStore to float", video != null)
        openWindow(listOf(video!!), aMs, bMs)
    }

    private fun openWindow(items: List<VideoItem>, aMs: Long, bMs: Long) {
        closeAll()

        FloatingHandoff.offerToFloating(
            FloatingHandoff.Payload(
                queue = items,
                index = 0,
                positionMs = 0L,
                playing = true,
                speedIndex = 3,
                muted = true,
                resizeIndex = 0,
                aMs = aMs,
                bMs = bMs,
                externalUri = null,
                folderResolved = true
            )
        )
        ContextCompat.startForegroundService(
            context,
            Intent(context, FloatingPlayerService::class.java)
                .setAction(FloatingPlayerService.ACTION_ADD)
        )
        waitFor("a floating window to open") { windowFrames().size == 1 }
        // Long enough for the first frame to settle the aspect ratio *and* for the controls to
        // auto-hide — a gesture that starts on the play button never reaches the window itself.
        SystemClock.sleep(4500)
    }

    @After
    fun tearDown() = closeAll()

    @Test
    fun draggingTheCornerHandleGrowsTheWindowAndKeepsItsAspectRatio() {
        val before = windowFrames().single()
        val aspectBefore = before.width().toFloat() / before.height()

        dragCornerHandle(before, by = 200)

        val after = waitForFrameChange(before)
        assertTrue(
            "the handle should widen the window: ${before.width()} -> ${after.width()}",
            after.width() > before.width()
        )
        val aspectAfter = after.width().toFloat() / after.height()
        assertTrue(
            "aspect ratio should survive the resize: $aspectBefore -> $aspectAfter",
            abs(aspectAfter - aspectBefore) < 0.05f
        )
    }

    @Test
    fun theCornerHandleStopsAtTheCeiling() {
        repeat(3) { dragCornerHandle(windowFrames().single(), by = 1200) }
        SystemClock.sleep(500)

        // The window is capped by whichever of width and height its shape reaches first; on a
        // phone in portrait a 16:9 video always reaches the width one, and that is the ceiling
        // this asserts. A window is allowed to stop short of it only by being taller than the
        // screen, which this fixture is not.
        val width = windowFrames().single().width()
        val ceiling = (screenWidth() * FloatingWindow.MAX_WIDTH_FRACTION).roundToInt()
        val oldCeiling = (screenWidth() * 0.6f).roundToInt()
        assertTrue("width $width should not exceed the $ceiling ceiling", width <= ceiling + 2)
        assertTrue(
            "width $width should have grown past the old $oldCeiling ceiling",
            width > oldCeiling
        )
    }

    @Test
    fun theCornerHandleStopsAtTheMinimumWidth() {
        repeat(3) { dragCornerHandle(windowFrames().single(), by = -1200) }
        SystemClock.sleep(500)

        val floor = (FloatingWindow.MIN_WIDTH_DP * density()).roundToInt()
        val width = windowFrames().single().width()
        assertTrue("width $width should not go below the $floor floor", width >= floor - 2)
        assertTrue("width $width should have shrunk to the floor", width <= floor + 2)
    }

    /**
     * The gesture split that came with picture zoom: pinching used to resize the window, and now
     * it must leave the window exactly where it is — the zoom happens inside it, and the window's
     * own size belongs to the corner handle.
     */
    @Test
    fun pinchingZoomsThePictureAndLeavesTheWindowAlone() {
        val before = windowFrames().single()

        pinch(before, fromGap = 60, toGap0 = 240)
        SystemClock.sleep(600)

        val after = windowFrames().single()
        assertEquals("a pinch must not resize the window any more", before, after)
    }

    @Test
    fun theWindowStaysOnScreenWhenDraggedOff() {
        val before = windowFrames().single()
        drag(before, dx = 2000, dy = 4000)
        val after = waitForFrameChange(before)

        val metrics = context.resources.displayMetrics
        assertTrue("right edge ${after.right} is off screen", after.right <= metrics.widthPixels)
        assertTrue("bottom edge ${after.bottom} is off screen", after.bottom <= metrics.heightPixels)
        assertEquals("window should keep its size", before.width(), after.width())
    }

    /**
     * The watchdog closes a window that has stopped showing frames, so a wrong heartbeat would
     * close a perfectly healthy one instead. Play well past the point where it would have
     * escalated through both recovery stages and given up.
     */
    /**
     * The reported failure, reproduced: a video that dies mid-play used to leave the window as a
     * black rectangle with no sound and a play button that did nothing.
     *
     * An error puts ExoPlayer in `STATE_IDLE`, and the old error handler moved the queue on with
     * `seekToNextMediaItem()` and no `prepare()` — which an idle player ignores. Nothing noticed,
     * because both frame signals in the stall watchdog only run while the player says it is
     * playing. The assertion is what the user actually sees: a window with a picture in it.
     *
     * Deliberately not a simulation. The first item is a genuinely unopenable content uri, so a
     * real [androidx.media3.common.PlaybackException] travels the real recovery path.
     */
    @Test
    fun aWindowWhoseVideoFailsKeepsPlayingInsteadOfGoingBlack() {
        val good = firstVideo()
        assumeTrue("no video in MediaStore to float", good != null)
        val broken = good!!.copy(
            id = MISSING_MEDIA_ID,
            uri = ContentUris.withAppendedId(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), MISSING_MEDIA_ID
            ),
            title = "missing.mp4"
        )
        openWindow(listOf(broken, good), PlayerActivity.UNSET, PlayerActivity.UNSET)

        // Retry in place, then move past the bad file, then buffer the good one: a few seconds.
        val frame = windowFrames().single()
        waitFor("the window to show moving video again", timeoutMs = 30_000) { pictureMoves(frame) }
        assertEquals("the window should still be open", 1, windowFrames().size)
    }

    /**
     * Whether the window's pixels change over time — the one question that separates a recovered
     * window from a stranded one.
     *
     * Not "is it black": the transport controls sit in the centre of the window and stay up for
     * good on a window that never plays, so a still black window with buttons on it is not a
     * uniform rectangle and would pass a blankness check. Motion cannot be faked by chrome — except
     * the corner clock, which ticks, so the bottom strip it sits in is left out of the comparison.
     */
    private fun pictureMoves(frame: Rect): Boolean {
        val picture = Rect(frame).apply { bottom -= (CLOCK_STRIP_DP * density()).roundToInt() }
        val before = capture(picture) ?: return false
        SystemClock.sleep(700)
        val after = capture(picture) ?: return false
        return !before.contentEquals(after)
    }

    private fun capture(frame: Rect): IntArray? {
        val shot = automation.takeScreenshot() ?: return null
        return try {
            if (frame.right > shot.width || frame.bottom > shot.height) return null
            IntArray(frame.width() * frame.height()).also {
                shot.getPixels(it, 0, frame.width(), frame.left, frame.top, frame.width(), frame.height())
            }
        } finally {
            shot.recycle()
        }
    }

    @Test
    fun aHealthyWindowIsNotClosedByTheStallWatchdog() {
        shell("setprop log.tag.LooprQueue DEBUG")
        shell("logcat -c")
        SystemClock.sleep(12_000)

        assertEquals("a healthy window should still be open", 1, windowFrames().size)
        val log = shell("logcat -d -s LooprQueue")
        assertTrue("watchdog fired on a healthy window:\n$log", !log.contains("floating stalled"))
    }

    /**
     * The state the operator was in when a window went black: an A-B segment looping, which seeks
     * back to A every time it passes B. Frames genuinely stop for a moment at each loop-back, so a
     * watchdog with too tight a threshold would close the window mid-loop.
     */
    @Test
    fun anAbLoopDoesNotTripTheStallWatchdog() {
        closeAll()
        openWindow(aMs = 2_000L, bMs = 5_000L)
        shell("setprop log.tag.LooprQueue DEBUG")
        shell("logcat -c")
        SystemClock.sleep(15_000)   // several loop-backs at a 3s segment

        assertEquals("a looping window should still be open", 1, windowFrames().size)
        val log = shell("logcat -d -s LooprQueue")
        assertTrue("watchdog fired on a healthy A-B loop:\n$log", !log.contains("floating stalled"))
    }

    /**
     * The windows have to be on disk, because nothing tells a process it is about to be killed.
     *
     * When the system reclaims Loopr — for memory, or because an OEM battery manager decided a
     * background process had had long enough — every floating window goes at once and in silence.
     * The only thing that can bring them back is what was written down before it happened, so what
     * this asserts is that the file is both present and current: the right video, and a position
     * that has moved since the window opened.
     */
    @Test
    fun theOpenWindowsAreWrittenDownSoAKilledProcessCanPutThemBack() {
        val live = windowFrames().single()
        // One save goes out as the window opens; this waits for a later tick to prove it stays
        // current, which is what stops a restored window rewinding to where it was floated.
        SystemClock.sleep(7_000)

        val saved = FloatingState.load(context)
        assertEquals("one open window should be written down", 1, saved.size)
        val only = saved.single()
        assertEquals(
            "the saved queue should be the video that is playing",
            firstVideo()?.title, only.payload.queue[only.payload.index].title
        )
        assertTrue(
            "the saved position should have moved with playback, was ${only.payload.positionMs}",
            only.payload.positionMs > 0
        )
        assertEquals("the saved width should match the live window", live.width(), only.widthPx)
    }

    /**
     * A window the user closed must not come back from the dead.
     *
     * The restore reads whatever the file holds, so a close that leaves its window behind in there
     * would reopen it the next time the service starts — the opposite bug, and a worse one.
     */
    @Test
    fun closingAWindowTakesItOffTheRestoreList() {
        SystemClock.sleep(6_000)
        assertEquals("the window should be written down first", 1, FloatingState.load(context).size)

        closeAll()

        assertTrue(
            "a closed window should be off the restore list",
            FloatingState.load(context).isEmpty()
        )
    }

    // ---------------- helpers ----------------

    private fun firstVideo(): VideoItem? {

        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME)
        context.contentResolver.query(collection, projection, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                return VideoItem(
                    id, ContentUris.withAppendedId(collection, id),
                    c.getString(1) ?: "Video", 0, 0, 0, 0, ""
                )
            }
        }
        return null
    }

    private fun closeAll() {
        context.startService(
            Intent(context, FloatingPlayerService::class.java)
                .setAction(FloatingPlayerService.ACTION_CLOSE_ALL)
        )
        runCatching { waitFor("windows to close") { windowFrames().isEmpty() } }
    }

    /** The live overlay geometry, straight from the window manager. */
    private fun windowFrames(): List<Rect> {
        val dump = shell("dumpsys window windows")
        val frames = mutableListOf<Rect>()
        var inOurWindow = false
        for (line in dump.lineSequence()) {
            if (line.contains("Window{") && line.contains("com.loopr.player}")) inOurWindow = true
            else if (line.contains("Window #")) inOurWindow = false
            if (!inOurWindow) continue
            val m = FRAME.find(line) ?: continue
            val (l, t, r, b) = m.destructured
            frames.add(Rect(l.toInt(), t.toInt(), r.toInt(), b.toInt()))
            inOurWindow = false
        }
        return frames
    }

    private fun shell(cmd: String): String =
        automation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                .bufferedReader().readText()
        }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (cond()) return
            SystemClock.sleep(250)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private fun waitForFrameChange(before: Rect): Rect {
        var latest = before
        runCatching {
            waitFor("the window to move or resize") {
                latest = windowFrames().singleOrNull() ?: latest
                latest != before
            }
        }
        return latest
    }

    /**
     * Two fingers either side of the window's centre, moved apart or together. Anchored low in the
     * window, clear of the transport buttons, and kept on screen so no pointer is cancelled.
     */
    private fun pinch(frame: Rect, fromGap: Int, toGap0: Int, steps: Int = 12) {
        val cx = frame.centerX().toFloat()
        val cy = frame.top + frame.height() * 0.85f
        val room = minOf(cx, context.resources.displayMetrics.widthPixels - cx).toInt() - 8
        val toGap = minOf(toGap0, room)
        val down = SystemClock.uptimeMillis()

        inject(down, down, MotionEvent.ACTION_DOWN, listOf(cx - fromGap to cy))
        inject(
            down, SystemClock.uptimeMillis(),
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(cx - fromGap to cy, cx + fromGap to cy)
        )
        for (i in 1..steps) {
            val gap = fromGap + (toGap - fromGap) * i / steps
            inject(
                down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                listOf(cx - gap to cy, cx + gap to cy)
            )
            SystemClock.sleep(16)
        }
        inject(
            down, SystemClock.uptimeMillis(),
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(cx - toGap to cy, cx + toGap to cy)
        )
        inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, listOf(cx - toGap to cy))
    }

    /**
     * Drags the resize grip in the window's bottom-right corner.
     *
     * The grip lives inside the controls, so they have to be showing first — and the tap that
     * shows them must land clear of the transport buttons in the middle.
     */
    private fun dragCornerHandle(frame: Rect, by: Int, steps: Int = 10) {
        showControls(frame)
        val inset = (15 * density()).roundToInt()
        val x = (frame.right - inset).toFloat()
        val y = (frame.bottom - inset).toFloat()
        val down = SystemClock.uptimeMillis()
        inject(down, down, MotionEvent.ACTION_DOWN, listOf(x to y))
        for (i in 1..steps) {
            inject(
                down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                listOf((x + by * i / steps) to (y + by * i / steps))
            )
            SystemClock.sleep(16)
        }
        inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
            listOf((x + by) to (y + by)))
        SystemClock.sleep(200)
    }

    /** A single tap near the left edge — clear of ⏮ ⏯ ⏭ — brings the controls up if they are hidden. */
    private fun showControls(frame: Rect) {
        val x = (frame.left + 10 * density()).toFloat()
        val y = frame.centerY().toFloat()
        val down = SystemClock.uptimeMillis()
        inject(down, down, MotionEvent.ACTION_DOWN, listOf(x to y))
        inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, listOf(x to y))
        // Past the double-tap window, so the next gesture isn't read as the second half of one.
        SystemClock.sleep(500)
    }

    private fun drag(frame: Rect, dx: Int, dy: Int, steps: Int = 10) {
        val x = frame.centerX().toFloat()
        val y = frame.top + frame.height() * 0.85f   // clear of the transport buttons
        val down = SystemClock.uptimeMillis()
        inject(down, down, MotionEvent.ACTION_DOWN, listOf(x to y))
        for (i in 1..steps) {
            inject(
                down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                listOf((x + dx * i / steps) to (y + dy * i / steps))
            )
            SystemClock.sleep(16)
        }
        inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
            listOf((x + dx) to (y + dy)))
    }

    private fun inject(downTime: Long, eventTime: Long, action: Int, points: List<Pair<Float, Float>>) {
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i; toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[i].first; y = points[i].second; pressure = 1f; size = 1f
            }
        }
        val event = MotionEvent.obtain(
            downTime, eventTime, action, points.size, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        automation.injectInputEvent(event, true)
        event.recycle()
    }

    private companion object {
        /** Height of the bottom strip holding the elapsed / total clock (10sp text plus margin). */
        const val CLOCK_STRIP_DP = 20
        /** No MediaStore row has this id, so opening it raises a genuine playback error. */
        const val MISSING_MEDIA_ID = 987_654_321L
        val FRAME = Regex("""frame=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
    }
}
