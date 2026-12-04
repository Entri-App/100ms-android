package live.hms.roomkit.ui.meeting.broadcastreceiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import live.hms.roomkit.ui.meeting.broadcastreceiver.PipUtils.PIP_ACTION_EVENT
import live.hms.roomkit.ui.meeting.broadcastreceiver.PipUtils.disconnectCallPipEvent
import live.hms.roomkit.ui.meeting.broadcastreceiver.PipUtils.muteTogglePipEvent

class PipBroadcastReceiver(val toogleLocalAudio: () -> Unit, val disconnectCall: () -> Unit) :
    BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.hasExtra(muteTogglePipEvent))
            toogleLocalAudio()
        else if (intent.hasExtra(disconnectCallPipEvent))
            disconnectCall()
    }

    fun register(activity: Activity) {
        val filter = IntentFilter()
        filter.addAction(PIP_ACTION_EVENT)
        // Not exported on every API level: below 33 ContextCompat guards it with an app-only permission,
        // so other apps can't mute the mic or end the call.
        ContextCompat.registerReceiver(activity, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun unregister(activity: Activity) {
        activity.unregisterReceiver(this)
    }
}