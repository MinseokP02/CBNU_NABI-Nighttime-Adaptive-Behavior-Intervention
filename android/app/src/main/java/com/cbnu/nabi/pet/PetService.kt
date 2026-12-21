package com.cbnu.nabi.pet


import com.cbnu.nabi.tr
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.cbnu.nabi.R
import com.cbnu.nabi.data.ApiClient
import com.cbnu.nabi.data.CatAction
import com.cbnu.nabi.data.CatState
import com.cbnu.nabi.data.Prefs
import com.cbnu.nabi.ui.ChatActivity
import com.cbnu.nabi.ui.MainActivity
import com.cbnu.nabi.ui.MissionProposal
import com.cbnu.nabi.ui.MissionProposalStore
import com.cbnu.nabi.ui.ProfileStore
import com.cbnu.nabi.ui.MissionProposals
import com.cbnu.nabi.ui.ProposalKind
import com.cbnu.nabi.ui.ProposalResponse
import java.util.concurrent.Executors

/** What the cat needs from whoever hosts its windows. */
interface PetHost {
    fun place(dispX: Int, dispY: Int, tx: Int, ty: Int, tw: Int, th: Int)
    fun buzz(kind: Int)
    fun screenSize(): Point
    /** [lateNight]: opened by answering 나비's late-night question ([LateNight]). */
    fun openChat(lateNight: Boolean = false)
}

/**
 * Foreground service that keeps Nabi on screen (ported from Mochi).
 *
 * Two overlay windows:
 *  - a display window that draws the cat and its speech bubble but never takes touches,
 *  - a small transparent touch window kept tight around the cat's body,
 * so taps anywhere else still reach the apps underneath.
 *
 * Server sync: every [POLL_MS] it reads GET /cat/state and lets the cat react
 * (HAPPY after a mission, SLEEP at night, COMFORT when sleep risk is up).
 * Other screens push reactions with [show].
 */
class PetService : Service(), PetHost {

    companion object {
        const val ACTION_STOP = "com.cbnu.nabi.STOP"
        const val ACTION_CAT = "com.cbnu.nabi.CAT"
        const val ACTION_SYNC = "com.cbnu.nabi.SYNC"
        const val ACTION_SUGGEST_WALK = "com.cbnu.nabi.SUGGEST_WALK"
        const val ACTION_ASK_LATE_NIGHT = "com.cbnu.nabi.ASK_LATE_NIGHT"
        /** Delay after the screen comes on, so the question appears once the home screen is visible. */
        private const val LATE_ASK_DELAY_MS = 1_200L
        /** Server recommendation check for a walk: at most this often, only in [WALK_HOURS], once a day. */
        private const val WALK_CHECK_MS = 30 * 60 * 1000L
        private val WALK_HOURS = 10..19
        private const val WALK_CODE = "SH_DAYTIME_ACTIVITY"
        const val EXTRA_ACTION = "cat_action"
        const val EXTRA_LINE = "line"
        private const val CHANNEL = "nabi_pet"
        private const val NOTIF_ID = 7
        private const val POLL_MS = 5 * 60 * 1000L
        const val BUZZ_PURR = 0
        const val BUZZ_SWAT = 1
        const val BUZZ_HISS = 2

        /** True while the overlay is on screen. Lets other screens skip pushing when it is hidden. */
        @Volatile
        var isRunning = false
            private set

        /** Make the cat play [action] and optionally say [line] (e.g. an LLM reply). No-op if hidden. */
        fun show(context: Context, action: CatAction, line: String? = null) {
            if (!isRunning) return
            context.startService(
                Intent(context, PetService::class.java)
                    .setAction(ACTION_CAT)
                    .putExtra(EXTRA_ACTION, action.name)
                    .putExtra(EXTRA_LINE, line)
            )
        }

        /**
         * 나비 suggests a walk OVER OTHER APPS (card next to the cat). Accepting opens NABI → 산책 page.
         * No-op while the overlay cat is hidden.
         */
        fun suggestWalk(context: Context) {
            if (!isRunning) return
            context.startService(Intent(context, PetService::class.java).setAction(ACTION_SUGGEST_WALK))
        }

        /** Ask the late-night question right now, whatever the time (debug trigger). No-op while hidden. */
        fun askLateNight(context: Context) {
            if (!isRunning) return
            context.startService(Intent(context, PetService::class.java).setAction(ACTION_ASK_LATE_NIGHT))
        }

        /** Re-read /cat/state now (e.g. after login or finishing a mission). */
        fun sync(context: Context) {
            if (!isRunning) return
            context.startService(Intent(context, PetService::class.java).setAction(ACTION_SYNC))
        }

        @Volatile
        private var instance: PetService? = null

        /**
         * Hide or show the overlay cat while the NABI app is open — e.g. when the cat has walked into
         * the in-app room, or a keyboard / bottom sheet is open. The service keeps running.
         */
        fun setHiddenInApp(hidden: Boolean) {
            val s = instance ?: return
            s.main.post { s.applyHiddenInApp(hidden) }
        }
    }

    private var hiddenInApp = false

    private fun applyHiddenInApp(hidden: Boolean) {
        if (hidden == hiddenInApp) return
        hiddenInApp = hidden
        cat?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        val tv = touch ?: return
        // A hidden cat must not swallow taps meant for the app underneath.
        touchLp.flags = if (hidden) touchLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else touchLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        tv.visibility = if (hidden) View.GONE else View.VISIBLE
        runCatching { wm.updateViewLayout(tv, touchLp) }
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var api: ApiClient
    private var cat: CatView? = null
    private var touch: View? = null
    private lateinit var dispLp: WindowManager.LayoutParams
    private lateinit var touchLp: WindowManager.LayoutParams
    private var vibrator: Vibrator? = null

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var lastServerAction: CatAction? = null
    private val poll = object : Runnable {
        override fun run() {
            syncCatState()
            maybeSuggestWalkFromServer()
            main.postDelayed(this, POLL_MS)
        }
    }

    // ---- walk suggestion (over other apps) ----
    private var walkCard: WalkSuggestionCard? = null
    private var lastWalkCheck = 0L
    private val walkPrefs by lazy { getSharedPreferences("nabi_walk_suggest", Context.MODE_PRIVATE) }

    private fun suggestedToday() = walkPrefs.getString("day", null) == java.time.LocalDate.now().toString()

    /** Real-time trigger: the server's current recommendation is the daytime-activity one (→ 산책). */
    private fun maybeSuggestWalkFromServer() {
        val now = System.currentTimeMillis()
        if (!prefs.loggedIn || suggestedToday() || now - lastWalkCheck < WALK_CHECK_MS) return
        if (java.time.LocalTime.now().hour !in WALK_HOURS || hiddenInApp) return
        lastWalkCheck = now
        io.execute {
            val rec = runCatching { api.recommendation(includeExplanation = false) }.getOrNull() ?: return@execute
            if (rec.code != WALK_CODE) return@execute
            main.post { showWalkSuggestion(MissionProposals.fromRecommendation(rec)) }
        }
    }

    private fun localWalkProposal() = MissionProposal(
        id = "overlay-walk-${java.time.LocalDate.now()}", kind = ProposalKind.WALK,
        title = tr(R.string.want_to_go_for_walk_with),
        description = tr(R.string.you_ve_been_on_your_screen),
    )

    private fun showWalkSuggestion(p: MissionProposal = localWalkProposal()) {
        if (walkCard?.isShowing == true || !prefs.loggedIn) return
        walkPrefs.edit().putString("day", java.time.LocalDate.now().toString()).apply()
        cat?.applyAction(CatAction.WALK, tr(R.string.walk_time_meow))
        val store = MissionProposalStore(this, prefs.email)
        walkCard = WalkSuggestionCard(this, wm, p.title, p.description,
            onAccept = {
                store.record(p, ProposalResponse.ACCEPTED) // 나의 미션: 진행 중
                cat?.applyAction(CatAction.HAPPY, tr(R.string.yay_let_s_go_meow))
                // Into the NABI app first, which then opens the 산책 page (back returns to the app).
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_OPEN_WALK, p.id))
            },
            onLater = {
                store.record(p, ProposalResponse.LATER)
                cat?.applyAction(CatAction.SIT, tr(R.string.okay_let_s_go_later_meow))
            },
        ).also { it.show() }
    }

    // ---- late-night question (phone turned on late at night) ----
    private var lastLateAsk = 0L
    private var screenReceiverOn = false
    private val askLateNow = Runnable { maybeAskLateNight(force = false) }

    /**
     * Screen on (no lock screen) or unlocked: if it is late ([LateNight]), 나비 asks what's keeping
     * the user up. With a lock screen we wait for USER_PRESENT, since the overlay isn't shown over it.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
            if (intent.action == Intent.ACTION_SCREEN_ON && locked) return
            main.removeCallbacks(askLateNow)
            main.postDelayed(askLateNow, LATE_ASK_DELAY_MS)
        }
    }

    private fun maybeAskLateNight(force: Boolean) {
        val view = cat ?: return
        if (!prefs.loggedIn || hiddenInApp) return
        val now = System.currentTimeMillis()
        if (!force) {
            if (now - lastLateAsk < LateNight.COOLDOWN_MS) return
            val goal = LateNight.parseGoal(ProfileStore(this, prefs.email).goalBedtime)
            if (!LateNight.isLate(java.time.LocalTime.now(), goal)) return
        }
        lastLateAsk = now
        view.askLateNight(tr(R.string.it_s_so_late_what_s_keeping_you_up))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun findVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31)
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        api = ApiClient(prefs)
        startAsForeground()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        vibrator = findVibrator()

        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        addWindows()
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        screenReceiverOn = true
        instance = this
        isRunning = true
        main.postDelayed(poll, 1500) // first sync shortly after the cat appears
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_CAT -> {
                val a = CatAction.parse(intent.getStringExtra(EXTRA_ACTION))
                cat?.applyAction(a, intent.getStringExtra(EXTRA_LINE))
            }
            ACTION_SYNC -> { lastServerAction = null; syncCatState() }
            ACTION_SUGGEST_WALK -> showWalkSuggestion()
            ACTION_ASK_LATE_NIGHT -> maybeAskLateNight(force = true)
            else -> cat?.callOver()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cat?.onScreenChanged()
    }

    override fun onDestroy() {
        isRunning = false
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        if (screenReceiverOn) runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverOn = false
        io.shutdownNow()
        walkCard?.dismiss()
        cat?.let { runCatching { wm.removeView(it) } }
        touch?.let { runCatching { wm.removeView(it) } }
        cat = null; touch = null
        super.onDestroy()
    }

    // ---- server sync ----
    private fun syncCatState() {
        if (!prefs.loggedIn) return
        io.execute {
            val state: CatState? = try {
                api.catState()
            } catch (e: Exception) {
                null // offline, logged out or bad JSON: the cat just keeps wandering on its own
            }
            if (state != null) main.post { onCatState(state) }
        }
    }

    private fun onCatState(s: CatState) {
        val view = cat ?: return
        prefs.catName = s.name
        view.setMood(s.action)
        if (s.action == lastServerAction) return
        lastServerAction = s.action
        val line = when (s.reason) {
            "MISSION_COMPLETED" -> tr(R.string.mission_done_meow_you_re_best)
            "SLEEP_RISK" -> tr(R.string.sleep_s_been_hard_lately_i)
            "NIGHT_TIME" -> tr(R.string.time_for_bed_meow_yawn)
            else -> null
        }
        view.applyAction(s.action, line)
    }

    // ---- windows ----
    private fun addWindows() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        val view = CatView(this, this)
        dispLp = WindowManager.LayoutParams(
            view.winW, view.winH, type,
            base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Android 12+ blocks touches that pass through an opaque overlay from another app.
            // Windows at or below 80% opacity are exempt, so taps around the cat still reach the app below.
            if (Build.VERSION.SDK_INT >= 31) alpha = 0.8f
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        val t = object : View(this) {
            override fun onTouchEvent(ev: MotionEvent): Boolean {
                val x = ev.x + touchLp.x - dispLp.x
                val y = ev.y + touchLp.y - dispLp.y
                cat?.handleTouch(ev.actionMasked, x, y)
                return true
            }
        }
        touchLp = WindowManager.LayoutParams(
            1, 1, type,
            base or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        cat = view; touch = t
        wm.addView(view, dispLp)
        wm.addView(t, touchLp)
    }

    // ---- PetHost ----
    override fun place(dispX: Int, dispY: Int, tx: Int, ty: Int, tw: Int, th: Int) {
        val c = cat ?: return
        val tv = touch ?: return
        if (dispLp.x != dispX || dispLp.y != dispY) {
            dispLp.x = dispX; dispLp.y = dispY
            runCatching { wm.updateViewLayout(c, dispLp) }
        }
        if (touchLp.x != tx || touchLp.y != ty || touchLp.width != tw || touchLp.height != th) {
            touchLp.x = tx; touchLp.y = ty; touchLp.width = tw; touchLp.height = th
            runCatching { wm.updateViewLayout(tv, touchLp) }
        }
    }

    override fun buzz(kind: Int) {
        if (!prefs.haptics) return
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val effect = when (kind) {
            BUZZ_PURR -> if (v.hasAmplitudeControl())
                VibrationEffect.createWaveform(longArrayOf(0, 25, 35, 25), intArrayOf(0, 45, 0, 35), -1)
            else VibrationEffect.createOneShot(12, VibrationEffect.DEFAULT_AMPLITUDE)
            BUZZ_SWAT -> VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE)
            else -> VibrationEffect.createWaveform(longArrayOf(0, 70, 40, 160), -1)
        }
        runCatching { v.vibrate(effect) }
    }

    @Suppress("DEPRECATION")
    override fun screenSize(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            val m = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(m)
            Point(m.widthPixels, m.heightPixels)
        }

    /** Long-press on the cat. Apps holding the overlay permission may start activities from the background. */
    override fun openChat(lateNight: Boolean) {
        val target = if (prefs.loggedIn) ChatActivity::class.java else MainActivity::class.java
        startActivity(Intent(this, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(ChatActivity.EXTRA_LATE_NIGHT, lateNight))
    }

    // ---- foreground notification ----
    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, tr(R.string.nabi), NotificationManager.IMPORTANCE_LOW).apply {
                description = tr(R.string.shown_while_nabi_is_on_your)
                setShowBadge(false)
            }
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val chat = PendingIntent.getActivity(
            this, 2, Intent(this, ChatActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PetService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_cat)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cat)
            .setContentTitle(tr(R.string.nabi_is_on_your_screen))
            .setContentText(tr(R.string.long_press_nabi_to_chat))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(icon, tr(R.string.chat), chat).build())
            .addAction(Notification.Action.Builder(icon, tr(R.string.hide), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else
            startForeground(NOTIF_ID, n)
    }
}
