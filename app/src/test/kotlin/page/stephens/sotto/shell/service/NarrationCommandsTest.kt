package page.stephens.sotto.shell.service

// The exported MediaSession service must ignore in-app commands, reject
// unauthorized MediaSession controllers, and ignore a media-button start unless
// it carries the active session URI or this app or the system sent it. The
// session gets a random id per session so that URI cannot be forged from the
// Media3 default id plus elapsedRealtime. Notification actions carry that URI.
// Delete, narrate, play, stop, and the sleep timer are accepted only by the
// non-exported entry point the UI starts (ADR-008).

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.service.media.MediaBrowserService
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommands
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowToast
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.SottoDatabase
import page.stephens.sotto.shell.playback.EXTRA_SLEEP_MINUTES
import page.stephens.sotto.shell.playback.PlaybackSnapshot
import page.stephens.sotto.shell.playback.PlaybackPersistence
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class NarrationCommandsTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val db = SottoDatabase.open(context)
    private var narration: ServiceController<NarrationService>? = null
    private var inApp: ServiceController<InAppNarrationService>? = null

    @After
    fun tearDown() {
        ShadowBinder.reset()
        inApp?.destroy()
        narration?.destroy()
        val playbackDrained = PlaybackPersistence.shutdownSharedForTest()
        await { playbackDrained?.isCompleted != false }
        assertTrue(playbackDrained?.isCompleted != false)
        NarrationService.clearInAppForTest()
        val drained = NarrationCoordinatorProvider.shutdownForTest()
        await { drained?.isCompleted != false }
        assertTrue(drained?.isCompleted != false)
        // The reserved gate ID is reused across tests sharing the Room singleton.
        runBlocking(Dispatchers.IO) {
            db.clearAllTables()
            File(context.filesDir, "orations").deleteRecursively()
        }
    }

    @Test
    fun `the exported narration service ignores delete, narrate, play, stop, and the sleep timer`() {
        val id = "exported-ignores"
        insert(id, status = "COMPLETE", audioBytes = 4, withAudio = true)
        val service = startNarration()
        val player = sessionPlayer(service)
        val itemsBefore = player.mediaItemCount

        listOf(
            Intent(InAppNarrationService.ACTION_DELETE).putExtra(InAppNarrationService.EXTRA_ID, id),
            Intent(InAppNarrationService.ACTION_NARRATE).putExtra(InAppNarrationService.EXTRA_ID, id),
            Intent(InAppNarrationService.ACTION_PLAY).putExtra(InAppNarrationService.EXTRA_ID, id),
            Intent(InAppNarrationService.ACTION_STOP_NARRATION),
            Intent(InAppNarrationService.ACTION_SLEEP_TIMER).putExtra(InAppNarrationService.EXTRA_MINUTES, 15),
        ).forEach { intent ->
            service.onStartCommand(intent.setComponent(ComponentName(context, NarrationService::class.java)), 0, 1)
        }
        // These commands run on the narration worker, not the main looper.
        // Wait long enough for a handled delete, narrate, or play to show.
        val acted = becameTrue(1_500) {
            status(id) != "COMPLETE" ||
                !File(context.filesDir, "orations/$id").exists() ||
                player.mediaItemCount != itemsBefore ||
                player.playWhenReady ||
                events(id).isNotEmpty()
        }

        assertFalse(acted)
        assertEquals("COMPLETE", status(id))
        assertTrue(File(context.filesDir, "orations/$id").exists())
        assertEquals(itemsBefore, player.mediaItemCount)
        assertFalse(player.playWhenReady)
        assertTrue(events(id).isEmpty())
    }

    @Test
    fun `in-app commands are not exported and the media session service still is`() {
        val inAppInfo = serviceInfo(InAppNarrationService::class.java)
        assertFalse(isExported(inAppInfo))
        val narrationInfo = serviceInfo(NarrationService::class.java)
        assertTrue(isExported(narrationInfo))

        val media = query(Intent(MediaSessionService.SERVICE_INTERFACE).setPackage(context.packageName))
        assertTrue(media.any { it.serviceInfo.name == NarrationService::class.java.name })
        val delete = query(Intent(InAppNarrationService.ACTION_DELETE).setPackage(context.packageName))
        assertTrue(delete.isEmpty())

        val service = startNarration()
        assertNotNull(sessionPlayer(service))
    }

    @Test
    fun `the in-app entry point deletes an oration the exported service would not`() {
        val id = "in-app-delete"
        insert(id, status = "COMPLETE", audioBytes = 4, withAudio = true, withSource = true)
        startNarration()
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_DELETE, id), 0, 1)
        val dir = File(context.filesDir, "orations/$id")
        await { oration(id) == null && !dir.exists() }

        assertNull(oration(id))
        assertFalse(dir.exists())
        assertTrue(events(id).any { it.event == "deleted" })
    }

    @Test
    fun `a command sent before the narration service exists is applied when that service starts`() {
        val id = "queued-delete"
        insert(id, status = "COMPLETE", withAudio = true)
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_DELETE, id), 0, 1)
        val wake = shadowOf(context as android.app.Application).nextStartedService
        assertNotNull(wake)
        assertEquals(NarrationService::class.java.name, wake.component?.className)
        assertNull(wake.action)

        startNarration(wake)
        val dir = File(context.filesDir, "orations/$id")
        await { oration(id) == null && !dir.exists() }
        assertNull(oration(id))
        assertFalse(dir.exists())
    }

    @Test
    fun `the in-app entry point plays an oration and the exported service does not`() {
        val id = "in-app-play"
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val service = startNarration()
        val player = sessionPlayer(service)

        service.onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        idle()
        assertEquals(0, player.mediaItemCount)

        startInApp().onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        await { player.mediaItemCount == 1 }
        assertEquals(id, player.currentMediaItem?.mediaId)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun `failed admission and diagnostic-only results are shown to the caller`() {
        insert("gate", status = "STOPPED")
        startNarration()
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_NARRATE, "gate"), 0, 1)
        await { ShadowToast.getTextOfLatestToast() == "Resume this oration in Lab" }
        assertEquals("Resume this oration in Lab", ShadowToast.getTextOfLatestToast())
        commands.onStartCommand(command(InAppNarrationService.ACTION_NARRATE, "missing-admission"), 0, 2)
        await { ShadowToast.getTextOfLatestToast() == "Oration no longer exists" }
        assertEquals("Oration no longer exists", ShadowToast.getTextOfLatestToast())
        assertEquals("STOPPED", status("gate"))
    }

    @Test
    fun `deleting the playing oration stops and clears its media item`() {
        val id = "delete-playing"
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val player = sessionPlayer(startNarration())
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        await { player.playWhenReady }
        assertEquals(id, player.currentMediaItem?.mediaId)
        commands.onStartCommand(command(InAppNarrationService.ACTION_DELETE, id), 0, 2)
        await { events(id).any { it.event == "deleted" } }
        assertEquals(0, player.mediaItemCount)
        assertFalse(player.playWhenReady)
        assertNull(oration(id))
        assertFalse(File(context.filesDir, "orations/$id").exists())
    }

    @Test
    fun `the in-app sleep timer pauses playback and the exported service does not arm one`() {
        val id = "in-app-sleep"
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val service = startNarration()
        val player = sessionPlayer(service)
        startInApp().onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        await { player.playWhenReady }

        val beforeExport = latestLogId()
        service.onStartCommand(
            command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 15),
            0, 1,
        )
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MINUTES)
        assertTrue(player.playWhenReady)
        assertFalse(sleepLogged(15, beforeExport))

        val beforeInApp = latestLogId()
        startInApp().onStartCommand(
            command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 15),
            0, 1,
        )
        shadowOf(Looper.getMainLooper()).idleFor(14, TimeUnit.MINUTES)
        assertTrue(player.playWhenReady)
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        await { !player.playWhenReady }
        assertFalse(player.playWhenReady)
        await { sleepLogged(15, beforeInApp) }
    }

    @Test
    fun `cancelling the sleep timer does not record a pause`() {
        val id = "sleep-cancel"
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val player = sessionPlayer(startNarration())
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        await { player.playWhenReady }
        val before = latestLogId()
        commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 15), 0, 1)
        commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 0), 0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MINUTES)
        // The pause and this log are one step. playWhenReady is not stable across
        // a long looper jump, so the log is the signal that the timer did not fire.
        assertFalse(sleepLogged(15, before))
    }

    @Test
    fun `stop narration from the in-app entry point wins before synthesis starts`() {
        val id = "stop-before-start"
        insert(id, status = "STOPPED", withSource = false)
        startNarration()
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_NARRATE, id), 0, 1)
        commands.onStartCommand(command(InAppNarrationService.ACTION_STOP_NARRATION), 0, 1)
        idle()
        await { events(id).any { it.event == "stopped" } }

        assertEquals("STOPPED", status(id))
        assertTrue(events(id).any { it.event == "stopped" })
        assertFalse(events(id).any { it.event == "error" || it.event == "started" })
    }

    @Test
    fun `narrate and stop sent to the exported service leave the oration alone`() {
        val id = "exported-narrate"
        insert(id, status = "STOPPED", withSource = false)
        val service = startNarration()
        service.onStartCommand(command(InAppNarrationService.ACTION_NARRATE, id), 0, 1)
        service.onStartCommand(command(InAppNarrationService.ACTION_STOP_NARRATION), 0, 1)
        idle()
        Thread.sleep(200)

        assertEquals("STOPPED", status(id))
        assertTrue(events(id).isEmpty())
    }

    @Test
    fun `reserved gate plays after deletion and recreation in the same media owner`() {
        val id = "gate"
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val player = sessionPlayer(startNarration())
        val commands = startInApp()
        commands.onStartCommand(command(InAppNarrationService.ACTION_DELETE, id), 0, 1)
        await { events(id).any { it.event == "deleted" } }
        assertNull(oration(id))
        assertFalse(File(context.filesDir, "orations/$id").exists())
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        commands.onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 2)
        await { player.mediaItemCount == 1 }
        assertEquals(id, player.currentMediaItem?.mediaId)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun `Lab gate reset stops matching playback before reporting deletion`() {
        insert("ordinary-waiting", status = "QUEUED")
        insert("gate", status = "COMPLETE", audioBytes = 8, withAudio = true)
        val audio = File(context.filesDir, "orations/gate/audio.aac")
        val mediaPlayers = java.util.concurrent.ConcurrentLinkedQueue<android.media.MediaPlayer>()
        org.robolectric.shadows.ShadowMediaPlayer.addMediaInfo(
            org.robolectric.shadows.util.DataSource.toDataSource(audio.absolutePath),
            org.robolectric.shadows.ShadowMediaPlayer.MediaInfo(600_000, 0),
        )
        org.robolectric.shadows.ShadowMediaPlayer.setCreateListener { player, _ -> mediaPlayers.add(player) }
        val controller = Robolectric.buildActivity(page.stephens.sotto.spike.MainActivity::class.java)
            .create().start().resume()
        try {
            val activity = controller.get()
            val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            fun descendants(view: android.view.View): List<android.view.View> =
                listOf(view) + if (view is android.view.ViewGroup) {
                    (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
                } else emptyList()
            val views = descendants(content)
            await { views.filterIsInstance<android.widget.TextView>().any {
                it.text.toString().startsWith("Busy -")
            } }
            assertTrue(views.filterIsInstance<android.widget.TextView>().any {
                it.text.toString().startsWith("Busy -")
            })
            val player = sessionPlayer(startNarration())
            await { status("ordinary-waiting") == "ERROR" }
            assertEquals("ERROR", status("ordinary-waiting"))
            val commands = startInApp()
            views.filterIsInstance<android.widget.Button>().single {
                it.text.toString() == "Play gate audio"
            }.performClick()
            val app = shadowOf(context as android.app.Application)
            while (true) {
                val started = app.nextStartedService ?: break
                when (started.component?.className) {
                    InAppNarrationService::class.java.name -> commands.onStartCommand(started, 0, 1)
                    NarrationService::class.java.name -> narration!!.get().onStartCommand(started, 0, 1)
                }
            }
            fun playing() = player.playWhenReady || mediaPlayers.any {
                runCatching { it.isPlaying }.getOrDefault(false)
            }
            await { playing() }
            assertTrue("The Lab control must first start gate playback", playing())
            views.filterIsInstance<android.widget.Button>().single {
                it.text.toString().startsWith("Phase 1 gate")
            }.performLongClick()
            await { oration("gate") == null && !audio.parentFile!!.exists() }
            assertNull(oration("gate"))
            assertFalse(audio.parentFile!!.exists())
            assertFalse("Reset completion must stop matching gate playback", playing())
        } finally {
            controller.pause().stop().destroy()
            mediaPlayers.forEach { runCatching { it.release() } }
            org.robolectric.shadows.ShadowMediaPlayer.setCreateListener(null)
        }
    }

    @Test
    fun `same-UID controller connects to the session while an untrusted controller is rejected`() {
        val service = startNarration()
        val sameUid = controllerInfo(context.packageName, Process.myUid(), isTrusted = false)
        val session = service.onGetSession(sameUid)
        assertNotNull(session)

        val untrustedUid = Process.myUid() + 100
        val untrusted = controllerInfo("com.untrusted.app", untrustedUid, isTrusted = false)
        assertNull(service.onGetSession(untrusted))

        assertControllerConnectsWithPlayPause(context, session!!)
        assertControllerRejected(
            "com.untrusted.app",
            session,
            callingUid = untrustedUid,
            message = "Untrusted controller connection must fail",
        )
    }

    @Test
    fun `negative-UID internal intents still receive the session from onGetSession while onConnect rejects negative UIDs`() {
        val service = startNarration()
        val legacyInfo = controllerInfo("android.media.session.MediaController", uid = -1, isTrusted = false)
        val session = service.onGetSession(legacyInfo)
        assertNotNull(session)

        assertNotNull(service.onBind(Intent(MediaBrowserService.SERVICE_INTERFACE)))
        idle()
        assertTrue(
            "Notification controller must remain connected",
            session!!.connectedControllers.any { session.isMediaNotificationController(it) },
        )

        assertControllerRejected(
            "android.media.session.MediaController",
            session,
            callingUid = -1,
            message = "Negative-UID controller must be rejected on connect",
        )
    }

    @Test
    fun `trusted controllers with matching UID package, SYSTEM_UID, or unresolvable UID packages are accepted`() {
        val trustedPkg = "com.trusted.media"
        val trustedUid = Process.myUid() + 200
        installPackage(trustedPkg, trustedUid)
        val pm = shadowOf(context.packageManager)
        pm.setPackagesForUid(trustedUid, trustedPkg)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "$trustedPkg/$trustedPkg.Listener",
        )

        val systemPkg = "com.android.systemui"
        installPackage(systemPkg, Process.SYSTEM_UID)
        pm.setPackagesForUid(Process.SYSTEM_UID, "android")

        val service = startNarration()
        val trustedSession = service.onGetSession(controllerInfo(trustedPkg, trustedUid, isTrusted = true))
        assertNotNull(trustedSession)
        val systemSession = service.onGetSession(controllerInfo(systemPkg, Process.SYSTEM_UID, isTrusted = true))
        assertNotNull(systemSession)
        val unresolvablePkg = "com.trusted.unresolvable"
        installPackage(unresolvablePkg, uid = 0)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "$trustedPkg/$trustedPkg.Listener:$unresolvablePkg/$unresolvablePkg.Listener",
        )
        val unresolvableUid = Process.myUid() + 201
        val unresolvableSession = service.onGetSession(controllerInfo(unresolvablePkg, unresolvableUid, isTrusted = true))
        assertNotNull(unresolvableSession)

        assertControllerConnectsWithPlayPause(callerContext(trustedPkg), trustedSession!!, callingUid = trustedUid)
        assertControllerConnectsWithPlayPause(callerContext(systemPkg), systemSession!!, callingUid = Process.SYSTEM_UID)
        assertControllerConnectsWithPlayPause(
            callerContext(unresolvablePkg),
            unresolvableSession!!,
            callingUid = unresolvableUid,
        )
    }

    @Test
    fun `trusted-marked controller whose package name does not match its UID is rejected`() {
        val spoofedPkg = "com.trusted.listener"
        val attackerPkg = "com.attacker.app"
        val attackerUid = Process.myUid() + 300
        installPackage(spoofedPkg, Process.myUid() + 301)
        installPackage(attackerPkg, attackerUid)
        shadowOf(context.packageManager).setPackagesForUid(attackerUid, attackerPkg)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "$spoofedPkg/$spoofedPkg.Listener",
        )

        val service = startNarration()
        val sameSession = service.onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = true))
        assertNotNull(sameSession)

        assertNull(service.onGetSession(controllerInfo(spoofedPkg, attackerUid, isTrusted = true)))

        val outcome = connectControllerOutcome(callerContext(spoofedPkg), sameSession!!, callingUid = attackerUid)
        val controller = outcome.getOrNull()
        try {
            // Media3 maps ConnectionResult.reject() for isTrusted=true controllers to empty
            // session/player commands; MediaController locally retains COMMAND_RELEASE.
            assertNotNull("Expected MediaController wrapper with rejected commands", controller)
            val localOnly = Player.Commands.Builder().add(Player.COMMAND_RELEASE).build()
            assertFalse(controller!!.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            assertEquals(localOnly, controller.availableCommands)
            assertEquals(SessionCommands.EMPTY, controller.availableSessionCommands)
        } finally {
            controller?.release()
        }
    }

    @Test
    fun `real MediaController reports 15000 ms skip increments and syncs sessionExtras sleep state`() {
        insert("media-id", status = "COMPLETE", audioBytes = 8, withAudio = true)
        val service = startNarration()
        val commands = startInApp()
        val session = service.onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = false))!!
        val liveExtras = java.util.concurrent.CopyOnWriteArrayList<Int?>()
        val liveFuture = MediaController.Builder(context, session.token)
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                    liveExtras.add(sleepMinutes(extras))
                }
            })
            .buildAsync()
        await { liveFuture.isDone }
        val live = liveFuture.get()
        var fresh: MediaController? = null
        var afterExpire: MediaController? = null
        try {
            assertEquals(15_000L, live.seekBackIncrement)
            assertEquals(15_000L, live.seekForwardIncrement)
            assertNull(sleepMinutes(live.sessionExtras))

            commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 15), 0, 1)
            await { liveExtras.lastOrNull() == 15 }
            assertEquals(15, sleepMinutes(live.sessionExtras))

            val freshExtras = java.util.concurrent.CopyOnWriteArrayList<Int?>()
            val freshFuture = MediaController.Builder(context, session.token)
                .setListener(object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        freshExtras.add(sleepMinutes(extras))
                    }
                })
                .buildAsync()
            await { freshFuture.isDone }
            fresh = freshFuture.get()
            assertEquals(15, sleepMinutes(fresh.sessionExtras))

            commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 30), 0, 2)
            await { liveExtras.lastOrNull() == 30 && freshExtras.lastOrNull() == 30 }
            assertEquals(30, sleepMinutes(live.sessionExtras))
            assertEquals(30, sleepMinutes(fresh.sessionExtras))

            commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 0), 0, 3)
            await { liveExtras.size >= 3 && liveExtras.last() == null && freshExtras.last() == null }
            assertNull(sleepMinutes(live.sessionExtras))
            assertNull(sleepMinutes(fresh.sessionExtras))

            commands.onStartCommand(command(InAppNarrationService.ACTION_SLEEP_TIMER, minutes = 15), 0, 4)
            await { liveExtras.lastOrNull() == 15 && freshExtras.lastOrNull() == 15 }
            shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.MINUTES)
            await { liveExtras.lastOrNull() == null && freshExtras.lastOrNull() == null }
            assertNull(sleepMinutes(live.sessionExtras))
            assertNull(sleepMinutes(fresh.sessionExtras))

            val afterFuture = MediaController.Builder(context, session.token).buildAsync()
            await { afterFuture.isDone }
            afterExpire = afterFuture.get()
            assertNull(sleepMinutes(afterExpire.sessionExtras))
        } finally {
            afterExpire?.release()
            fresh?.release()
            live.release()
        }
    }

    @Test
    fun `each narration media session gets a different random id instead of the Media3 default`() {
        val firstId = startNarration()
            .onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = false))!!.id
        assertTrue("Session id must not be the empty Media3 default", firstId.isNotEmpty())
        narration?.destroy()
        narration = null

        val secondId = startNarration()
            .onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = false))!!.id
        assertTrue("Session id must not be the empty Media3 default", secondId.isNotEmpty())
        assertTrue("Session ids must differ per session", firstId != secondId)
    }

    @Test
    fun `a media-button start from another app without the session URI leaves playback running`() {
        val playing = startPlaying("foreign-media-button")
        deliverMediaButton(playing, Process.myUid() + 400, KeyEvent.KEYCODE_MEDIA_PAUSE)
        val paused = becameTrue(1_500) { !playing.player.playWhenReady }

        assertFalse(paused)
        assertTrue(playing.player.playWhenReady)
        assertEquals(1, playing.player.mediaItemCount)
    }

    @Test
    fun `a media-button start that carries the active session URI pauses playback`() {
        val playing = startPlaying("session-uri-media-button")
        deliverMediaButton(
            playing,
            Process.myUid() + 401,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            sessionUri(playing.session),
        )
        await { !playing.player.playWhenReady }

        assertFalse(playing.player.playWhenReady)
        assertEquals(1, playing.player.mediaItemCount)
    }

    @Test
    fun `a media-button start with a different URI from another app leaves playback running`() {
        val playing = startPlaying("wrong-uri-media-button")
        val other = Uri.parse("androidx.media3.session.mediasessionimpl:/not-this-session/1")
        deliverMediaButton(playing, Process.myUid() + 402, KeyEvent.KEYCODE_MEDIA_PAUSE, other)
        val paused = becameTrue(1_500) { !playing.player.playWhenReady }

        assertFalse(paused)
        assertTrue(playing.player.playWhenReady)
    }

    @Test
    fun `a media-button start forged with the default session id leaves playback running`() {
        val playing = startPlaying("forged-default-id-media-button")
        // Media3 builds the session URI from the session id plus elapsedRealtime,
        // which another app can read itself, so forge it with the empty default id.
        val active = sessionUri(playing.session)
        val forged = Uri.Builder()
            .scheme(active.scheme)
            .appendPath("")
            .appendPath(active.lastPathSegment)
            .build()
        deliverMediaButton(playing, Process.myUid() + 403, KeyEvent.KEYCODE_MEDIA_PAUSE, forged)
        val paused = becameTrue(1_500) { !playing.player.playWhenReady }

        assertFalse(paused)
        assertTrue(playing.player.playWhenReady)

        // The active session URI still forwards, so notification actions work.
        deliverMediaButton(playing, Process.myUid() + 403, KeyEvent.KEYCODE_MEDIA_PAUSE, active)
        await { !playing.player.playWhenReady }
        assertFalse(playing.player.playWhenReady)
    }

    @Test
    fun `a media-button start from this app pauses playback without the session URI`() {
        val playing = startPlaying("app-media-button")
        deliverMediaButton(playing, Process.myUid(), KeyEvent.KEYCODE_MEDIA_PAUSE)
        await { !playing.player.playWhenReady }

        assertFalse(playing.player.playWhenReady)
    }

    @Test
    fun `a media-button start from the system pauses playback without the session URI`() {
        val playing = startPlaying("system-media-button")
        deliverMediaButton(playing, Process.SYSTEM_UID, KeyEvent.KEYCODE_MEDIA_PAUSE)
        await { !playing.player.playWhenReady }

        assertFalse(playing.player.playWhenReady)
    }

    @Test
    fun `a media-button start from the system is forwarded even with a different URI`() {
        val playing = startPlaying("system-other-uri-media-button")
        val other = Uri.parse("androidx.media3.session.mediasessionimpl:/not-this-session/1")
        deliverMediaButton(playing, Process.SYSTEM_UID, KeyEvent.KEYCODE_MEDIA_PAUSE, other)
        await { !playing.player.playWhenReady }

        assertFalse(playing.player.playWhenReady)
    }

    @Test
    fun `a media-button start with no binder caller is ignored`() {
        val playing = startPlaying("no-binder-media-button")
        ShadowBinder.reset()
        val noTransaction = runCatching { android.os.Binder.getCallingUidOrThrow() }.exceptionOrNull()
        assertTrue(noTransaction is IllegalStateException)
        assertEquals(Process.myUid(), android.os.Binder.getCallingUid())

        playing.service.onStartCommand(mediaButton(KeyEvent.KEYCODE_MEDIA_PAUSE), 0, 2)
        val paused = becameTrue(1_500) { !playing.player.playWhenReady }

        assertFalse(paused)
        assertTrue(playing.player.playWhenReady)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `the playback notification action pauses playback when another app could not`() {
        val service = startNarration()
        val session = service.onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = false))!!
        // Keep playback ready while the real Media3 notification controller connects.
        val player = NotificationPlayer()
        session.setPlayer(player)
        assertNotNull(service.onBind(Intent(MediaBrowserService.SERVICE_INTERFACE)))
        idle()

        val notification = shadowOf(service).lastForegroundNotification
        assertNotNull("Media3 did not post a foreground playback notification", notification)
        val pause = notification!!.actions?.firstNotNullOfOrNull { action ->
            val pending = action.actionIntent ?: return@firstNotNullOfOrNull null
            val intent = shadowOf(pending).savedIntent ?: return@firstNotNullOfOrNull null
            val event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            intent.takeIf {
                it.action == Intent.ACTION_MEDIA_BUTTON &&
                    (event?.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                        event?.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }
        assertNotNull("The playback notification did not contain a pause action", pause)
        assertTrue(player.playWhenReady)
        ShadowBinder.setCallingUid(Process.myUid() + 404)
        try {
            service.onStartCommand(pause, 0, 2)
        } finally {
            ShadowBinder.reset()
        }
        idle()

        assertFalse(player.playWhenReady)
        assertEquals(sessionUri(session), pause!!.data)
    }

    @Test
    fun `unattached Lab ResetGate clears PlaybackPersistence cached positions without eager startup`() {
        assertFalse(PlaybackPersistence.isInitializedForTest())
        insert("gate", status = "COMPLETE", audioBytes = 8, withAudio = true)
        val audio = File(context.filesDir, "orations/gate/audio.aac")
        runLabResetGate(audio)
        assertFalse(PlaybackPersistence.isInitializedForTest())

        // Seed cached listening position while service is unattached.
        insert("gate", status = "COMPLETE", audioBytes = 8, withAudio = true)
        val persistence = PlaybackPersistence.shared(db)
        persistence.observe(PlaybackSnapshot("gate", 4_200L, ended = false, playWhenReady = false, speed = 1f))
        assertEquals(4_200L, persistence.resumePosition("gate", 0L))

        runLabResetGate(audio)
        assertEquals(0L, persistence.resumePosition("gate", 0L))

        insert("gate", status = "COMPLETE", audioBytes = 8, withAudio = true)
        val player = sessionPlayer(startNarration())
        startInApp().onStartCommand(command(InAppNarrationService.ACTION_PLAY, "gate"), 0, 1)
        await { player.mediaItemCount == 1 }
        assertEquals(0L, player.currentPosition)
    }

    private fun runLabResetGate(audio: File) {
        val controller = Robolectric.buildActivity(page.stephens.sotto.spike.MainActivity::class.java)
            .create().start().resume()
        try {
            val content = controller.get().findViewById<android.view.ViewGroup>(android.R.id.content)
            fun descendants(view: android.view.View): List<android.view.View> =
                listOf(view) + if (view is android.view.ViewGroup) {
                    (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
                } else emptyList()
            val views = descendants(content)
            views.filterIsInstance<android.widget.Button>().single {
                it.text.toString().startsWith("Phase 1 gate")
            }.performLongClick()
            await { oration("gate") == null && !audio.parentFile!!.exists() }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun sleepMinutes(extras: Bundle?): Int? {
        if (extras == null || !extras.containsKey(EXTRA_SLEEP_MINUTES)) return null
        return extras.getInt(EXTRA_SLEEP_MINUTES, 0).takeIf { it > 0 }
    }

    private fun startNarration(intent: Intent? = null): NarrationService {
        val controller = if (intent == null) {
            Robolectric.buildService(NarrationService::class.java)
        } else {
            Robolectric.buildService(NarrationService::class.java, intent)
        }
        narration = controller.create()
        return controller.get()
    }

    private fun startInApp(): InAppNarrationService {
        val controller = Robolectric.buildService(InAppNarrationService::class.java).create()
        inApp = controller
        return controller.get()
    }

    private class Playing(val service: NarrationService, val session: MediaSession, val player: Player)

    private fun startPlaying(id: String): Playing {
        insert(id, status = "COMPLETE", audioBytes = 8, withAudio = true)
        val service = startNarration()
        val session = service.onGetSession(controllerInfo(context.packageName, Process.myUid(), isTrusted = false))
        assertNotNull(session)
        assertNotNull(service.onBind(Intent(MediaBrowserService.SERVICE_INTERFACE)))
        idle()
        assertTrue(session!!.connectedControllers.any { session.isMediaNotificationController(it) })
        val player = session.player
        startInApp().onStartCommand(command(InAppNarrationService.ACTION_PLAY, id), 0, 1)
        await { player.playWhenReady }
        assertTrue(player.playWhenReady)
        return Playing(service, session, player)
    }

    // Media3 1.4.1 keeps this URI package-private; notification actions address it.
    private fun sessionUri(session: MediaSession): Uri {
        val method = MediaSession::class.java.getDeclaredMethod("getUri")
        method.isAccessible = true
        return method.invoke(session) as Uri
    }

    @OptIn(UnstableApi::class)
    private class NotificationPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        private var playback =
            State.Builder().apply {
                val commands = Player.Commands.Builder()
                    .addAll(
                        Player.COMMAND_PLAY_PAUSE,
                        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_GET_TIMELINE,
                        Player.COMMAND_GET_METADATA,
                    )
                    .build()
                val mediaItem = MediaItem.Builder().setMediaId("notification-media-button").build()
                val item = MediaItemData.Builder(mediaItem.mediaId).setMediaItem(mediaItem).build()
                setAvailableCommands(commands)
                setPlaylist(listOf(item))
                setPlaybackState(Player.STATE_READY)
                setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            }.build()

        override fun getState(): State = playback

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            playback = playback.buildUpon()
                .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .build()
            return Futures.immediateVoidFuture()
        }
    }

    private fun deliverMediaButton(
        playing: Playing,
        callingUid: Int,
        keyCode: Int,
        data: Uri? = null,
    ) {
        ShadowBinder.setCallingUid(callingUid)
        try {
            playing.service.onStartCommand(mediaButton(keyCode, data), 0, 2)
        } finally {
            ShadowBinder.reset()
        }
    }

    private fun mediaButton(keyCode: Int, data: Uri? = null): Intent =
        Intent(Intent.ACTION_MEDIA_BUTTON)
            .setComponent(ComponentName(context, NarrationService::class.java))
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            .apply { if (data != null) setData(data) }

    private fun command(action: String, id: String? = null, minutes: Int? = null): Intent =
        Intent(action).setComponent(ComponentName(context, InAppNarrationService::class.java)).apply {
            id?.let { putExtra(InAppNarrationService.EXTRA_ID, it) }
            minutes?.let { putExtra(InAppNarrationService.EXTRA_MINUTES, it) }
        }

    private fun insert(
        id: String,
        status: String,
        audioBytes: Long = 0,
        withAudio: Boolean = false,
        withSource: Boolean = false,
    ) = runBlocking(Dispatchers.IO) {
        val now = 1_700_000_000_000L
        db.orations().insert(OrationEntity(
            id = id,
            title = "Essay",
            status = status,
            voiceId = "af_heart",
            words = 3,
            chunksTotal = 1,
            chunksDone = 0,
            audioBytes = audioBytes,
            createdAt = now,
            updatedAt = now,
        ))
        val dir = File(context.filesDir, "orations/$id")
        dir.mkdirs()
        if (withSource) File(dir, "source.md").writeText("Hello there friend.")
        if (withAudio) File(dir, "audio.aac").writeBytes(ByteArray(audioBytes.toInt()) { 1 })
    }

    private fun oration(id: String) = runBlocking(Dispatchers.IO) { db.orations().byId(id) }

    private fun status(id: String) = oration(id)?.status

    private fun events(id: String?) = runBlocking(Dispatchers.IO) {
        db.joblog().recent(50).filter { it.orationId == id }
    }

    private fun latestLogId(): Long = runBlocking(Dispatchers.IO) {
        db.joblog().recent(1).firstOrNull()?.id ?: 0L
    }

    private fun sleepLogged(minutes: Int, afterId: Long) = runBlocking(Dispatchers.IO) {
        db.joblog().recent(50).any {
            it.id > afterId && it.event == "sleep-timer" && it.title.contains("$minutes")
        }
    }

    private fun installPackage(packageName: String, uid: Int) {
        val info = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.uid = uid
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    private fun controllerInfo(
        packageName: String,
        uid: Int,
        isTrusted: Boolean,
    ): MediaSession.ControllerInfo =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName, 1, uid, 1, 1, isTrusted, Bundle.EMPTY,
        )

    private fun callerContext(packageName: String): Context =
        object : ContextWrapper(context) {
            override fun getPackageName(): String = packageName
        }

    private fun assertControllerConnectsWithPlayPause(
        caller: Context,
        session: MediaSession,
        callingUid: Int? = null,
    ) {
        val controller = connectControllerOutcome(caller, session, callingUid).getOrThrow()
        try {
            assertTrue(controller.isConnected)
            assertTrue(controller.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        } finally {
            controller.release()
        }
    }

    private fun assertControllerRejected(
        packageName: String,
        session: MediaSession,
        callingUid: Int,
        message: String,
    ) {
        val rejected = connectControllerOutcome(callerContext(packageName), session, callingUid)
        rejected.getOrNull()?.release()
        assertTrue(message, rejected.isFailure)
    }

    private fun connectControllerOutcome(
        caller: Context,
        session: MediaSession,
        callingUid: Int? = null,
    ): Result<MediaController> {
        var future: ListenableFuture<MediaController>? = null
        return try {
            if (callingUid != null) ShadowBinder.setCallingUid(callingUid)
            future = MediaController.Builder(caller, session.token).buildAsync()
            await { future.isDone }
            assertTrue("Controller connection future did not settle", future.isDone)
            Result.success(future.get())
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            ShadowBinder.reset()
            future?.let { f ->
                if (!f.isDone) MediaController.releaseFuture(f)
            }
        }
    }

    private fun sessionPlayer(service: NarrationService): androidx.media3.common.Player {
        val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            context.packageName, 1, 1, 1, 1, true, Bundle.EMPTY,
        )
        val session = service.onGetSession(info)
        assertNotNull(session)
        return session!!.player
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        becameTrue(timeoutMs, cond)
    }

    private fun becameTrue(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val start = System.nanoTime()
        while (!cond()) {
            idle()
            if (System.nanoTime() - start > timeoutMs * 1_000_000) return false
            Thread.sleep(20)
        }
        return true
    }

    private fun serviceInfo(type: Class<*>): ServiceInfo {
        val component = ComponentName(context, type)
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getServiceInfo(component, 0)
        }
    }

    private fun isExported(info: ServiceInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) info.exported else false

    private fun query(intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentServices(intent, 0)
        }
}
