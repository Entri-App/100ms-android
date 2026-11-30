package live.hms.roomkit.ui.meeting.broadcastreceiver

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent

internal object PipUtils {

    const val PIP_ACTION_EVENT = "PIP_ACTION_EVENT"
    const val disconnectCallPipEvent = "disconnectCall"
    const val muteTogglePipEvent = "muteToggle"

    fun  getEndCallBroadcast(activity: Activity): PendingIntent = PendingIntent.getBroadcast(
        activity,
        345,
        Intent(PIP_ACTION_EVENT).setPackage(activity.packageName).putExtra(disconnectCallPipEvent, 345),
        PendingIntent.FLAG_IMMUTABLE
    )


    // Separate PendingIntents per mic state, so the system treats the updated action as new and redraws its icon.
    fun getToggleMuteBroadcast(activity: Activity, isMicOn: Boolean): PendingIntent {
        val requestCode = if (isMicOn) 344 else 346
        return PendingIntent.getBroadcast(
            activity,
            requestCode,
            Intent(PIP_ACTION_EVENT).setPackage(activity.packageName).putExtra(muteTogglePipEvent, requestCode),
            PendingIntent.FLAG_IMMUTABLE
        )
    }

}