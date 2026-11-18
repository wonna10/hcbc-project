package com.hcbc.greyout

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/** Settings and demo control panel. All views are built in code to keep the project small. */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var a11yStatus: TextView
    private lateinit var a11yButton: Button
    private lateinit var secureStatus: TextView
    private lateinit var fullSteps: TextView
    private lateinit var fullProgress: TextView
    private lateinit var fullButton: Button
    private lateinit var rootStatus: TextView
    private lateinit var liveStatus: TextView
    private lateinit var effectStatus: TextView
    private lateinit var meter: View
    private lateinit var meterFill: View

    private val adbCommand by lazy {
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
    }

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#1B5E20")
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresher)
        GreyOutService.instance?.previewLevel = null
    }

    // ---- UI ------------------------------------------------------------------------------

    private fun buildUi(): View {
        val prefs = Prefs.of(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(40))
        }

        // Header
        col.addView(text("GreyOut", 28f, bold = true, color = "#1B5E20"))
        col.addView(text(
            "The longer you scroll, the greyer your world gets. Take a break and the colour comes back.",
            15f, color = "#555555"), lp(top = 4))

        // Live status and meter
        col.addView(section("Live"))
        liveStatus = text("", 15f)
        col.addView(liveStatus)
        val meterTrack = LinearLayout(this).apply {
            background = rounded("#E0E0E0", 8)
        }
        meter = meterTrack
        meterFill = View(this).apply { background = rounded("#43A047", 8) }
        meterTrack.addView(meterFill, LinearLayout.LayoutParams(0, MATCH_PARENT))
        col.addView(meterTrack, LinearLayout.LayoutParams(MATCH_PARENT, dp(14)).apply {
            topMargin = dp(8)
        })
        col.addView(button("Reset scroll time") {
            GreyOutService.instance?.resetUsage()
                ?: prefs.edit().putFloat(Prefs.KEY_USED_SECONDS, 0f).apply()
            toast("Colour restored")
        }, lp(top = 8))

        // Setup
        col.addView(section("Setup"))
        a11yStatus = text("", 15f)
        col.addView(a11yStatus)
        a11yButton = button("Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        col.addView(a11yButton)

        secureStatus = text("", 15f)
        col.addView(secureStatus, lp(top = 12))
        // One-time "full effects" setup, done on the phone itself (see AdbSetup).
        fullSteps = text("", 14f, color = "#444444")
        col.addView(fullSteps, lp(top = 6))
        fullProgress = text("", 14f, bold = true, color = "#1B5E20")
        col.addView(fullProgress, lp(top = 6))
        fullButton = button("Start setup") { onFullSetupButton() }
        col.addView(fullButton)
        rootStatus = text("", 13f, color = "#777777")
        col.addView(rootStatus, lp(top = 12))

        // Behaviour
        col.addView(section("Effects"))
        col.addView(text(
            "All effects build up together over the same time. Switch any of them off.",
            13f, color = "#777777"))
        fun effectSwitch(label: String, key: String, on: Boolean) = Switch(this).apply {
            text = label
            textSize = 15f
            isChecked = on
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply() }
        }
        col.addView(effectSwitch("🎨 Colour fades to grey",
            Prefs.KEY_FX_COLOUR, Prefs.fxColour(this)), lp(top = 8))
        col.addView(effectSwitch("🔇 Sound gets muffled, then quiet",
            Prefs.KEY_FX_SOUND, Prefs.fxSound(this)), lp(top = 8))
        col.addView(effectSwitch("🐢 Feed gets choppy and blurry",
            Prefs.KEY_FX_FEED, Prefs.fxFeed(this)), lp(top = 8))
        effectStatus = text("", 13f, color = "#777777")
        col.addView(effectStatus, lp(top = 8))

        col.addView(section("Behaviour"))
        col.addView(Switch(this).apply {
            text = "Enabled"
            textSize = 15f
            isChecked = Prefs.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Prefs.KEY_ENABLED, on).apply() }
        })
        col.addView(Switch(this).apply {
            text = "Show progress message at top of screen"
            textSize = 15f
            isChecked = Prefs.showBadge(this@MainActivity)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Prefs.KEY_SHOW_BADGE, on).apply() }
        }, lp(top = 8))

        val fadeLabel = text("", 15f)
        col.addView(fadeLabel, lp(top = 16))
        val choices = Prefs.FADE_CHOICES
        val current = choices.indexOfFirst { it >= Prefs.fadeSeconds(this) }.coerceAtLeast(0)
        fun setFadeLabel(i: Int) {
            fadeLabel.text = "Time in app until full effect: ${Prefs.formatSeconds(choices[i])}"
        }
        setFadeLabel(current)
        col.addView(SeekBar(this).apply {
            max = choices.size - 1
            progress = current
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    setFadeLabel(p)
                    prefs.edit().putInt(Prefs.KEY_FADE_SECONDS, choices[p]).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        })
        col.addView(text(
            "Everything recovers within ${GreyOutService.RECOVERY_SECONDS.roundToInt()} seconds of leaving these apps.",
            13f, color = "#777777"))

        // Target apps
        col.addView(section("Apps that trigger the effects"))
        val targets = Prefs.targets(this).toMutableSet()
        for ((label, pkg) in Prefs.KNOWN_APPS) {
            col.addView(CheckBox(this).apply {
                text = label
                textSize = 15f
                isChecked = pkg in targets
                setOnCheckedChangeListener { _, on ->
                    if (on) targets += pkg else targets -= pkg
                    prefs.edit().putStringSet(Prefs.KEY_TARGETS, targets.toSet()).apply()
                }
            })
        }

        // Preview
        col.addView(section("Presenter preview"))
        col.addView(text(
            "Drag to preview every effect that is switched on, without opening TikTok. " +
                "Let go to return to normal.",
            13f, color = "#777777"))
        col.addView(ColourfulView(this), LinearLayout.LayoutParams(MATCH_PARENT, dp(200)).apply {
            topMargin = dp(12)
        })
        col.addView(SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) GreyOutService.instance?.previewLevel = p / 100f
                }
                override fun onStartTrackingTouch(sb: SeekBar) {
                    if (GreyOutService.instance == null) toast("Turn on the accessibility service first")
                    GreyOutService.instance?.previewLevel = sb.progress / 100f
                }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    GreyOutService.instance?.previewLevel = null
                    sb.progress = 0
                }
            })
        }, lp(top = 8))

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#FAFAFA"))
            // targetSdk 35 is edge-to-edge: keep content clear of the status / nav bars.
            fitsSystemWindows = true
            addView(col)
        }
    }

    private fun refresh() {
        val svc = GreyOutService.instance
        val on = svc != null
        a11yStatus.text = if (on) "✅ Accessibility service is running"
        else "❌ Accessibility service is off. Turn on “GreyOut screen-time fade”."
        a11yButton.visibility = if (on) View.GONE else View.VISIBLE

        val secure = ScreenEffects.canWriteSecureSettings(this)
        refreshFullSetup(on, secure)

        rootStatus.text = when {
            !on -> ""
            ScreenEffects.helperConnected ->
                "✅ Helper connected: smooth, true colour-to-grey fade."
            ScreenEffects.hasRoot == true ->
                "✅ Root (su) detected: smooth, true colour-to-grey fade."
            ScreenEffects.hasRoot == null -> "Checking for root…"
            else -> "Until the setup above is done, colour fades with a grey wash. " +
                "With a computer you can run scripts/start-helper.sh instead."
        }

        effectStatus.text = buildString {
            if (!FeedSlowdown.supported) append("Choppy feed needs Android 14 or newer. ")
            when (SoundEffects.method) {
                "dsp" -> append("Sound: muffling all audio.")
                "volume" -> append("Sound: this device only allows turning the media volume down (no muffle).")
            }
        }
        effectStatus.visibility = if (effectStatus.text.isEmpty()) View.GONE else View.VISIBLE

        if (svc == null) {
            liveStatus.text = "Service not running"
            setMeter(0f)
            return
        }
        val fade = Prefs.fadeSeconds(this)
        val pct = (svc.level * 100).roundToInt()
        val fg = svc.foregroundPackage ?: "—"
        val where = if (svc.isInTargetApp()) "🔴 in a draining app" else "🟢 on a break"
        liveStatus.text = "Level: $pct%   ·   ${Prefs.formatSeconds(svc.usedSeconds.roundToInt())} / " +
            "${Prefs.formatSeconds(fade)}\n$where   ($fg)"
        setMeter(svc.level)
    }

    /** The "full effects" block: what is done, what the tester should do next. */
    private fun refreshFullSetup(serviceOn: Boolean, secure: Boolean) {
        val ready = secure && ScreenEffects.smoothFade
        val devOn = AdbSetup.developerOptionsOn(this)
        val wifiDebugOn = AdbSetup.wirelessDebuggingOn(this)
        val paired = AdbSetup.isPaired(this)
        fun mark(done: Boolean) = if (done) "✅" else "▫️"

        when {
            ready -> {
                secureStatus.text = "✅ Full effects ready: smooth fade to true black & white"
                fullSteps.visibility = View.GONE
                fullProgress.visibility = View.GONE
                fullButton.visibility = View.GONE
                return
            }
            !AdbSetup.supported -> {
                secureStatus.text = "⚠️ Full effects need a computer on this Android version " +
                    "(run scripts/start-helper.sh). The basic effects work without it."
                fullSteps.visibility = View.GONE
                fullProgress.visibility = View.GONE
                fullButton.visibility = View.GONE
                return
            }
        }

        secureStatus.text = "⚠️ One-time setup for the full effects (about 2 minutes, no computer):"
        fullSteps.visibility = View.VISIBLE
        fullSteps.text =
            "${mark(devOn)} 1. Turn on Developer options: Settings → About phone → Software " +
            "information → tap “Build number” 7 times.\n" +
            "${mark(wifiDebugOn)} 2. Connect to Wi-Fi. In Developer options, turn on " +
            "“Wireless debugging”.\n" +
            "${mark(paired)} 3. Tap “Wireless debugging”, then “Pair device with pairing code”. " +
            "GreyOut reads the code and finishes by itself. Nothing to type."

        val progress = AdbSetup.message
        fullProgress.text = progress
        fullProgress.visibility =
            if (progress.isEmpty() || AdbSetup.state == AdbSetup.State.IDLE) View.GONE else View.VISIBLE

        fullButton.visibility = View.VISIBLE
        fullButton.isEnabled = serviceOn
        fullButton.text = when {
            !serviceOn -> "Turn on the accessibility service first"
            paired -> "Retry connection"
            !devOn -> "Start setup: open About phone"
            else -> "Start setup: open Developer options"
        }
    }

    private fun onFullSetupButton() {
        if (AdbSetup.isPaired(this)) {
            AdbSetup.ensureHelper(this, force = true)
            return
        }
        // Watch for the pairing screen from now on, whichever Settings page comes first.
        AdbSetup.arm()
        val action = if (AdbSetup.developerOptionsOn(this))
            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        else Settings.ACTION_DEVICE_INFO_SETTINGS
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun setMeter(level: Float) {
        val w = meter.width
        if (w == 0) return
        val lp = meterFill.layoutParams
        lp.width = (w * level.coerceIn(0f, 1f)).roundToInt()
        meterFill.layoutParams = lp
        // Fade the bar itself from green (#43A047) to grey (#808080)
        fun mix(from: Int) = (from + (0x80 - from) * level.coerceIn(0f, 1f)).roundToInt()
        meterFill.background = rounded(String.format("#%02X%02X%02X", mix(0x43), mix(0xA0), mix(0x47)), 8)
    }

    // ---- helpers -------------------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(top)
    }

    private fun text(s: String, sp: Float, bold: Boolean = false, color: String = "#222222") =
        TextView(this).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(Color.parseColor(color))
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun section(title: String) = text(title.uppercase(), 13f, bold = true, color = "#2E7D32").apply {
        letterSpacing = 0.08f
        layoutParams = lp(top = 28).apply { bottomMargin = dp(6) }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun rounded(color: String, radiusDp: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
