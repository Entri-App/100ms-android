package live.hms.roomkit.ui.meeting

import android.app.Activity
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import live.hms.roomkit.ui.meeting.broadcastreceiver.PipBroadcastReceiver
import live.hms.roomkit.ui.meeting.broadcastreceiver.PipUtils
import live.hms.roomkit.ui.meeting.videogrid.VideoGridPageFragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class PipBroadcastReceiverTest {

    private var muteToggles = 0
    private var disconnects = 0
    private val receiver = PipBroadcastReceiver(
        toogleLocalAudio = { muteToggles++ },
        disconnectCall = { disconnects++ },
    )

    @Test
    @Config(sdk = [30])
    fun `receiver is guarded by the app-only permission below Android 13`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val permission = "${activity.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        // androidx.core declares this permission in the app's merged manifest; the library test manifest lacks it.
        shadowOf(activity.application).grantPermissions(permission)

        receiver.register(activity)

        val registered = shadowOf(activity.application).registeredReceivers
            .firstOrNull { it.broadcastReceiver === receiver }
        assertNotNull(registered)
        assertEquals(permission, registered!!.broadcastPermission)
        receiver.unregister(activity)
    }

    @Test
    fun `mute and end call extras reach their actions`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        receiver.onReceive(context, Intent(PipUtils.PIP_ACTION_EVENT).putExtra(PipUtils.muteTogglePipEvent, 1))
        receiver.onReceive(context, Intent(PipUtils.PIP_ACTION_EVENT).putExtra(PipUtils.disconnectCallPipEvent, 1))
        receiver.onReceive(context, Intent(PipUtils.PIP_ACTION_EVENT))

        assertEquals(1, muteToggles)
        assertEquals(1, disconnects)
    }

    @Test
    fun `grid pages are told apart by index and pager`() {
        val page = VideoGridPageFragment.newInstance(pageIndex = 1, isScreenShare = true)

        assertTrue(page.isPage(1, screenShare = true))
        assertFalse(page.isPage(1, screenShare = false))
        assertFalse(page.isPage(0, screenShare = true))
    }
}
