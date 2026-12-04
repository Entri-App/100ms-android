package live.hms.roomkit.ui.meeting

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.NavHostFragment
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import live.hms.roomkit.R
import live.hms.roomkit.animation.RootViewDeferringInsetsCallback
import live.hms.roomkit.databinding.ActivityMeetingBinding
import live.hms.roomkit.ui.HMSPrebuiltOptions
import live.hms.roomkit.ui.HMSRoomKit
import live.hms.roomkit.ui.meeting.participants.ParticipantsFragment
import live.hms.roomkit.ui.notification.CardStackLayoutManager
import live.hms.roomkit.ui.notification.CardStackListener
import live.hms.roomkit.ui.notification.Direction
import live.hms.roomkit.ui.notification.HMSNotification
import live.hms.roomkit.ui.notification.HMSNotificationAdapter
 import live.hms.roomkit.ui.notification.CallNotificationConfig
import live.hms.roomkit.ui.notification.HMSNotificationDiffCallBack
import live.hms.roomkit.ui.notification.HMSNotificationType
import live.hms.roomkit.ui.polls.display.PollDisplayFragment
import live.hms.roomkit.ui.settings.SettingsStore
import live.hms.roomkit.util.LIVE_CLASS_ESSENTIAL
import live.hms.roomkit.util.LIVE_CLASS_NAME
import live.hms.roomkit.util.LIVE_ICON_STATUS
import live.hms.roomkit.util.LOGO_URL
import live.hms.roomkit.util.RECORDING_ICONS_STATUS
import live.hms.roomkit.util.ROOM_CODE
import live.hms.roomkit.util.ROOM_PREBUILT
import live.hms.roomkit.util.TOKEN
import live.hms.roomkit.util.init

class MeetingActivity : AppCompatActivity() {

    companion object {
        // The meeting screen that is already running. A second instance would join the meeting again.
        private var runningInstance: java.lang.ref.WeakReference<MeetingActivity>? = null
    }

    // True for an instance that only hands off to the running meeting screen and closes.
    private var isDuplicate = false

    var requestedPermissions: Array<String> = arrayOf()
    private var _binding: ActivityMeetingBinding? = null

    private val binding: ActivityMeetingBinding
        get() = _binding!!

    var settingsStore: SettingsStore? = null
    private var notificationManager: CardStackLayoutManager? = null
    private val hmsNotificationAdapter by lazy {
        HMSNotificationAdapter(
            onActionButtonClicked = ::handleNotificationButtonClick,
            onDismissClicked = ::handleNotificationDismissClick
        )
    }

    private val meetingViewModel: MeetingViewModel by viewModels {
        MeetingViewModelFactory(
            application,
        )
    }

    // Track if user is in an active meeting (non-HLS) for foreground service
    private var isInActiveMeeting = false

    // Notification config from HMSPrebuiltOptions for foreground service
    private var callNotificationConfig: CallNotificationConfig? = null

    // Meeting info for foreground service notification tap intent
    private var meetingRoomCode: String? = null
    private var meetingToken: String? = null
    private var meetingPrebuiltOptions: HMSPrebuiltOptions? = null

    // Launcher for requesting notification permission on Android 13+
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission result doesn't affect flow - service will start regardless. Notification just won't show if permission was denied
    }


    // Request POST_NOTIFICATIONS permission on Android 13+ if not already granted.
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasPermission = ContextCompat.checkSelfPermission(
                this,
                POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasPermission) {
                suppressAutoPictureInPictureForOwnScreen()
                notificationPermissionLauncher.launch(POST_NOTIFICATIONS)
            }
        }
    }

    /**
     * Updates the active meeting state based on joined status.
     * Starts the foreground service when user joins (any role).
     * Uses MICROPHONE type for users with mic permission, MEDIA_PLAYBACK for viewers.
     */
    private fun updateActiveMeetingState() {
        val joined = meetingViewModel.joined.value == true
        val wasInActiveMeeting = isInActiveMeeting
        isInActiveMeeting = joined
        HMSRoomKit.updateMeetingState(joined)

        // Start service when user joins meeting (while app is still in foreground)
        if (isInActiveMeeting && !wasInActiveMeeting) {
            try {
                CallForegroundService.start(
                    context = this,
                    config = callNotificationConfig,
                    showDescription = false,
                    roomCode = meetingRoomCode,
                    token = meetingToken,
                    prebuiltOptions = meetingPrebuiltOptions
                )
            } catch (e: Exception) {
                Log.e("CallFGService", "Failed to start foreground service on join", e)
            }
        } else {
           Log.d("CallFGService", "Not starting service: isInActiveMeeting=$isInActiveMeeting, wasInActiveMeeting=$wasInActiveMeeting")
        }

        // Stop service when user leaves the meeting
        if (!isInActiveMeeting && wasInActiveMeeting) {
            CallForegroundService.stop(this)
        }

        applyPictureInPictureParams()
    }

    private val joinedObserver = androidx.lifecycle.Observer<Boolean> { updateActiveMeetingState() }

    /** PiP is offered in the menus only where the current layout can show it. */
    internal fun canOfferPictureInPicture(): Boolean = isPictureInPictureSupported() && isPictureInPictureLayout()

    internal fun isPictureInPictureSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    internal fun enterPictureInPictureFromManualAction(): Boolean {
        if (
            !canOfferPictureInPicture() ||
            !isInActiveMeeting ||
            isInPictureInPictureMode
        ) {
            return false
        }

        return try {
            enterPictureInPictureMode()
            true
        } catch (exception: IllegalStateException) {
            Log.w("MeetingActivity", "Unable to enter picture-in-picture mode", exception)
            false
        }
    }

    private var pipActions: List<RemoteAction> = emptyList()

    // True while this activity is opening one of its own screens (screen share consent, a file picker,
    // a permission prompt), so leaving for that screen doesn't put the meeting into PiP.
    private var isOpeningOwnScreen = false

    /** Sets the buttons shown in the PiP window. */
    internal fun setPictureInPictureActions(actions: List<RemoteAction>) {
        pipActions = actions
        applyPictureInPictureParams()
    }

    // Only the layouts that handle PiP (one tile or the screen share, video kept bound) auto-enter.
    // Pinned, audio-only and HLS views would show a blank or full-size UI in the PiP window.
    private fun isPictureInPictureLayout(): Boolean =
        when (meetingViewModel.meetingViewMode.value) {
            MeetingViewMode.GRID, MeetingViewMode.ACTIVE_SPEAKER -> true
            else -> false
        }

    // Other screens in the meeting graph (role preview, participants and so on) aren't built for the PiP window.
    private var isOnMeetingScreen = false
    private var isWatchingDestinations = false

    private fun shouldAutoEnterPictureInPicture(): Boolean =
        isInActiveMeeting && !isOpeningOwnScreen && !isFinishing && isOnMeetingScreen && isPictureInPictureLayout()

    // Brings this running meeting screen to the front in its own task, expanding it if it's in PiP.
    private fun bringToFront() {
        try {
            startActivity(
                Intent(this, MeetingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        } catch (exception: RuntimeException) {
            Log.w("MeetingActivity", "Unable to bring the running meeting to the front", exception)
        }
    }

    /**
     * Brings the meeting back to full screen from PiP. Android has no call to leave PiP, so the activity
     * starts itself again: SINGLE_TOP hands the intent to this running instance instead of creating a new one,
     * and bringing it to the front expands the PiP window. The meeting notification uses the same flags.
     */
    internal fun expandFromPictureInPicture(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode || isFinishing) return false
        return try {
            startActivity(
                Intent(this, MeetingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            true
        } catch (exception: RuntimeException) {
            Log.w("MeetingActivity", "Unable to expand from picture-in-picture mode", exception)
            false
        }
    }

    private fun applyPictureInPictureParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isPictureInPictureSupported()) return
        val builder = PictureInPictureParams.Builder().setActions(pipActions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ enters PiP on its own when the user goes home during a meeting.
            builder.setAutoEnterEnabled(shouldAutoEnterPictureInPicture())
        }
        try {
            setPictureInPictureParams(builder.build())
        } catch (exception: IllegalStateException) {
            Log.w("MeetingActivity", "Unable to update picture-in-picture params", exception)
        }
    }

    private fun suppressAutoPictureInPictureForOwnScreen() {
        if (isOpeningOwnScreen || !isInActiveMeeting) return
        isOpeningOwnScreen = true
        applyPictureInPictureParams()
    }

    // Activity Result launchers and startActivity calls from this activity and its fragments all go through here.
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        suppressAutoPictureInPictureForOwnScreen()
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (exception: RuntimeException) {
            isOpeningOwnScreen = false
            applyPictureInPictureParams()
            throw exception
        }
    }

    override fun onResume() {
        super.onResume()
        if (isOpeningOwnScreen) {
            isOpeningOwnScreen = false
            applyPictureInPictureParams()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ handles this through setAutoEnterEnabled in applyPictureInPictureParams.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && shouldAutoEnterPictureInPicture()) {
            enterPictureInPictureFromManualAction()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The meeting runs in its own task (taskAffinity ":meeting"). A launch that targets that task when the
        // meeting is still in the app's task, like the call notification, creates a second instance here.
        val running = runningInstance?.get()
        if (running != null && running !== this && !running.isFinishing && !running.isDestroyed) {
            isDuplicate = true
            running.bringToFront()
            // A duplicate in its own new task would leave that empty task's card in Recents.
            if (isTaskRoot) finishAndRemoveTask() else finish()
            return
        }
        runningInstance = java.lang.ref.WeakReference(this)
        _binding = ActivityMeetingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        settingsStore = SettingsStore(this)

        // Request notification permission on Android 13+ for foreground service notification
        requestNotificationPermissionIfNeeded()

        val deferringInsetsListener = RootViewDeferringInsetsCallback(
            persistentInsetTypes = WindowInsetsCompat.Type.systemBars(),
            deferredInsetTypes = WindowInsetsCompat.Type.ime()
        )
        // RootViewDeferringInsetsCallback is both an WindowInsetsAnimation.Callback and an
        // OnApplyWindowInsetsListener, so needs to be set as so.
        ViewCompat.setWindowInsetsAnimationCallback(binding.root, deferringInsetsListener)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, deferringInsetsListener)


        // Extract meeting info from intent (null-safe to handle edge cases like notification tap)
        meetingPrebuiltOptions = intent?.extras?.get(ROOM_PREBUILT) as? HMSPrebuiltOptions
        meetingRoomCode = intent?.getStringExtra(ROOM_CODE) ?: ""
        meetingToken = intent?.getStringExtra(TOKEN) ?: ""

        // Store notification config for foreground service
        callNotificationConfig = meetingPrebuiltOptions?.callNotificationConfig

        meetingViewModel.isLiveIconEnabled = intent?.getBooleanExtra(LIVE_ICON_STATUS ,true)
        meetingViewModel.isRecordingIconsEnabled = intent?.getBooleanExtra(RECORDING_ICONS_STATUS , true)
        meetingViewModel.roomLogoUrl = intent?.getStringExtra(LOGO_URL)
        meetingViewModel.liveClassName = intent?.getStringExtra(LIVE_CLASS_NAME)
        meetingViewModel.liveClassEssential = intent?.getStringExtra(LIVE_CLASS_ESSENTIAL)

        if (meetingRoomCode.isNullOrEmpty() && meetingToken.isNullOrEmpty()) {
            Toast.makeText(this, "Room code or token is required", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        binding.progressBar.visibility = View.VISIBLE
        meetingViewModel.initSdk(meetingRoomCode ?: "", meetingToken ?: "", meetingPrebuiltOptions, null)

        initObservers()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Permissions handling
        lifecycleScope.launch {
            meetingViewModel.events.collect { event ->
                if (event is MeetingViewModel.Event.RequestPermission) {
                    // Add POST_NOTIFICATIONS to the permission request on Android 13+
                    // This is needed for foreground service notification to be visible
                    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        event.permissions + POST_NOTIFICATIONS
                    } else {
                        event.permissions
                    }
                    requestedPermissions = permissions
                    // The launcher returns without showing a prompt when everything is already granted,
                    // and onResume wouldn't run to turn auto-enter back on.
                    val willShowPrompt = permissions.any {
                        ContextCompat.checkSelfPermission(this@MeetingActivity, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (willShowPrompt) suppressAutoPictureInPictureForOwnScreen()
                    requestPermissionLauncher.launch(permissions)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // App came to foreground - update notification to hide description
        if (isInActiveMeeting) {
            CallForegroundService.updateNotification(this, showDescription = false)
        }
    }

    override fun onStop() {
        super.onStop()
        // App going to background - update notification to show description
        // Don't update if activity is finishing (user leaving)
        if (isInActiveMeeting && !isFinishing) {
            CallForegroundService.updateNotification(this, showDescription = true)
        }
    }

    override fun onDestroy() {
        if (isDuplicate) {
            super.onDestroy()
            return
        }
        meetingViewModel.joined.removeObserver(joinedObserver)
        if (runningInstance?.get() === this) runningInstance = null
        // A rotation or dark-mode switch rebuilds the screen while the meeting keeps running.
        if (!isChangingConfigurations) HMSRoomKit.updateMeetingState(isActive = false)
        super.onDestroy()
        CallForegroundService.stop(this)
        _binding = null
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        HMSRoomKit.updatePictureInPictureState(isInPictureInPictureMode)
        // Hidden from Recents only while in PiP, so a meeting that is in the background without PiP
        // (Home on a screen that doesn't auto-enter, or the PiP window closed) can still be reopened.
        // A meeting that ends in PiP calls finish() before this exit callback arrives; finish() has
        // already hidden the task, so leave it hidden.
        if (!isFinishing) setTaskExcludedFromRecents(isInPictureInPictureMode)
        findMeetingFragment(supportFragmentManager)?.setPipChromeVisible(!isInPictureInPictureMode)
    }

    override fun finish() {
        // The meeting's own task (it moves there on entering PiP) is empty once the meeting ends, so
        // keep its card out of Recents. Before PiP the meeting sits in the host app's task, which must
        // stay in Recents.
        if (!isDuplicate && isTaskRoot) setTaskExcludedFromRecents(true)
        super.finish()
    }

    private fun setTaskExcludedFromRecents(excluded: Boolean) {
        try {
            val activityManager = getSystemService(ActivityManager::class.java) ?: return
            activityManager.appTasks
                .firstOrNull { task ->
                    val info = task.taskInfo
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.taskId == taskId
                    else @Suppress("DEPRECATION") info.persistentId == taskId
                }
                ?.setExcludeFromRecents(excluded)
        } catch (exception: RuntimeException) {
            Log.w("MeetingActivity", "Unable to update the meeting's Recents entry", exception)
        }
    }

    private fun findMeetingFragment(fragmentManager: androidx.fragment.app.FragmentManager): MeetingFragment? {
        for (fragment in fragmentManager.fragments) {
            if (fragment is MeetingFragment) return fragment
            findMeetingFragment(fragment.childFragmentManager)?.let { return it }
        }
        return null
    }

    private fun initObservers() {
        // Start foreground service when user joins the meeting (any role)
        // Kept for the activity's lifetime: the meeting can end while the activity is stopped (PiP closed),
        // and isMeetingActive must turn off then, not when the screen is next started.
        meetingViewModel.joined.observeForever(joinedObserver)
        meetingViewModel.meetingViewMode.observe(this) { applyPictureInPictureParams() }
        meetingViewModel.recordingState.observe(this) {
            invalidateOptionsMenu()
        }
        meetingViewModel.streamingState.observe(this) {
            invalidateOptionsMenu()
        }
        meetingViewModel.pinnedTrack.observe(this) {
            // Keeping this block for any op in future
        }

        meetingViewModel.hmsNotificationEvent.observe(this) { notification ->
            triggerNotification(notification)
            notification.autoRemoveTypeAfterMillis?.let {
                lifecycleScope.launch {
                    delay(it)
                    tryRemovingAllNotificationsOfType(notification.type)
                }
            }
        }

        meetingViewModel.hmsRemoveNotificationEvent.observe(this) {
            tryRemovingNotification(it)
        }

        meetingViewModel.roomLayoutLiveData.observe(this) {success ->
            if(success) {
                binding.progressBar.visibility = View.GONE
                val navHostFragment =
                    supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
                val navController = navHostFragment.navController
                val topFragment = navHostFragment.childFragmentManager.fragments.firstOrNull()
                val navGraph = navController.navInflater.inflate(R.navigation.meeting_nav_graph)
                if (meetingViewModel.shouldSkipPreview().not()) {
                  navGraph.setStartDestination(R.id.PreviewFragment)
                }
                else {
                  navGraph.setStartDestination(R.id.MeetingFragment)
                }
                navController.setGraph(navGraph, intent.extras)
                if (!isWatchingDestinations) {
                    isWatchingDestinations = true
                    navController.addOnDestinationChangedListener { _, destination, _ ->
                        isOnMeetingScreen = destination.id == R.id.MeetingFragment
                        applyPictureInPictureParams()
                    }
                }
            } else {
                Toast.makeText(this@MeetingActivity, "Error while Getting Room Layout Data", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        meetingViewModel.launchParticipantsFromHls.observe(this) {
            supportFragmentManager
                .beginTransaction()
                .add(R.id.fragment_container, ParticipantsFragment())
                .commit()
        }
    }

    private fun triggerNotification(hmsNotification: HMSNotification) {
        initNotificationUI()
        appendNotification(hmsNotification)
    }


    private fun appendNotification(hmsNotification: HMSNotification) {
        binding.notifcationCardList.visibility = View.VISIBLE
        //hack
        val old = hmsNotificationAdapter.getItems()
        if (hmsNotification.type == HMSNotificationType.ScreenShare) {
           val hasScreenShareType = old.find { it.type == HMSNotificationType.ScreenShare }
           if (hasScreenShareType != null) {
               return
           }
        }

        val new = mutableListOf<HMSNotification>().apply {
            addAll(old)
            add(notificationManager!!.topPosition, hmsNotification)

        }
        val callback = HMSNotificationDiffCallBack(old, new)
        val result = DiffUtil.calculateDiff(callback)
        hmsNotificationAdapter.setItems(new)
        result.dispatchUpdatesTo(hmsNotificationAdapter)
    }

    private fun tryRemovingAllNotificationsOfType(HMSNotificationType: HMSNotificationType) {

        if (hmsNotificationAdapter.getItems().isEmpty()) {
            return
        }

        val old = hmsNotificationAdapter.getItems()

        val getMatchingNotfictionTypeIndexToRemove = hmsNotificationAdapter.getItems().filter { it.type == HMSNotificationType }
        if (getMatchingNotfictionTypeIndexToRemove.isEmpty())
            return

        val new = mutableListOf<HMSNotification>().apply {
            addAll(old)
            removeAll(getMatchingNotfictionTypeIndexToRemove)

        }
        val callback = HMSNotificationDiffCallBack(old, new)
        val result = DiffUtil.calculateDiff(callback)
        hmsNotificationAdapter.setItems(new)
        result.dispatchUpdatesTo(hmsNotificationAdapter)
    }
    private fun tryRemovingNotification(HMSNotificationType: HMSNotificationType) {

        if (hmsNotificationAdapter.getItems().isEmpty()) {
            return
        }

        val old = hmsNotificationAdapter.getItems()

        val getMatchingNotfictionTypeIndexToRemove = hmsNotificationAdapter.getItems().indexOfFirst { it.type == HMSNotificationType }
        if (getMatchingNotfictionTypeIndexToRemove == -1)
            return

        val new = mutableListOf<HMSNotification>().apply {
            addAll(old)
            removeAt(getMatchingNotfictionTypeIndexToRemove)

        }
        val callback = HMSNotificationDiffCallBack(old, new)
        val result = DiffUtil.calculateDiff(callback)
        hmsNotificationAdapter.setItems(new)
        result.dispatchUpdatesTo(hmsNotificationAdapter)
    }


    private fun initNotificationUI() {
        if (notificationManager == null && binding.notifcationCardList?.context != null) {
            notificationManager = notificationManager.init(this, object : CardStackListener{
                override fun onCardDragging(direction: Direction?, ratio: Float) {}

                override fun onCardSwiped(direction: Direction?) {}

                override fun onCardRewound() {}

                override fun onCardCanceled() {}

                override fun onCardAppeared(view: View?, position: Int) {
                    binding.notifcationCardList.visibility = View.VISIBLE
                }

                override fun onCardDisappeared(view: View?, position: Int) {
                    if ((notificationManager?.topPosition?:0) + 1 == hmsNotificationAdapter.itemCount) {
                      binding.notifcationCardList.visibility = View.GONE
                    }
                }

            })
            binding.notifcationCardList?.apply {
                layoutManager = notificationManager
                adapter = hmsNotificationAdapter
                itemAnimator.apply {
                    if (this is DefaultItemAnimator) {
                        supportsChangeAnimations = false
                    }
                }
            }
        }

    }

    private fun handleNotificationButtonClick(type: HMSNotificationType) {
        when (type) {
            is HMSNotificationType.BringOnStage -> {
                meetingViewModel.requestBringOnStage(type.handRaisePeer, type.onStageRole)
                handleNotificationDismissClick()
            }
            is HMSNotificationType.TerminalError -> {
                meetingViewModel.startMeeting()
                handleNotificationDismissClick()
            }
            is HMSNotificationType.RecordingFailedToStart -> {
                meetingViewModel.recordMeeting(true)
                handleNotificationDismissClick()
            }

            is HMSNotificationType.ScreenShare -> {
                meetingViewModel.stopScreenshare()
                handleNotificationDismissClick()
            }

            is HMSNotificationType.OpenPollOrQuiz -> {
                PollDisplayFragment.launch(type.pollId, supportFragmentManager)
                handleNotificationDismissClick()
            }

            else -> {}
        }
    }

    private fun handleNotificationDismissClick() {
        binding.notifcationCardList?.swipe()
    }


    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        // Check if this was a screenshare-only permission request (only POST_NOTIFICATIONS)
        val isScreensharePermissionRequest = results.size == 1 && results.containsKey(POST_NOTIFICATIONS)
        if (isScreensharePermissionRequest) {
            meetingViewModel.screenshareRequest.value = Unit
            return@registerForActivityResult
        }

        // For meeting permissions, check if critical permissions (excluding POST_NOTIFICATIONS) are granted
        // POST_NOTIFICATIONS is optional - meeting works without it, just notification won't show
        val criticalPermissions = results.filterKeys { it != POST_NOTIFICATIONS }
        if (criticalPermissions.values.all { granted -> granted }) {
            meetingViewModel.permissionGranted()
        } else {
            // Leave the meeting
            meetingViewModel.leaveMeeting(null)
            // Close our activity to return to whatever the user had before
            finish()
        }
    }

}
