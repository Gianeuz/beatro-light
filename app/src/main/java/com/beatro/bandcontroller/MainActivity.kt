package com.beatro.bandcontroller

import android.Manifest
import android.app.AlertDialog
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : AppCompatActivity(), BeatroBleManager.Listener, MusicBeatSyncEngine.Listener {

    private enum class ActiveMode(val label: String) {
        SOLID("Solid"),
        STROBE("Strobe"),
        BREATHE("Breathe"),
        FADE("Fade"),
        NATIVE_RAINBOW("Rainbow"),
        APP_CYCLE("Smooth Cycle"),
        APP_PARTY("Party Hop"),
        BEAT_TAP("Beat Tap"),
        MUSIC_SYNC("♫ Music Sync")
    }

    private lateinit var ble: BeatroBleManager
    private lateinit var musicEngine: MusicBeatSyncEngine
    private lateinit var prefs: SharedPreferences
    private var nfcAdapter: NfcAdapter? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // State
    private var connState = ConnectionState.DISCONNECTED
    private var currentBaseColor = Color.rgb(255, 45, 85)
    private var brightnessPercent = 100
    private var isLightOff = false
    private var activeMode = ActiveMode.SOLID
    private var effectSpeed = 120 // 1..255
    private var musicSource = AudioSyncSource.PHONE_AUDIO
    private var musicStyle = MusicSyncStyle.PARTY_BEAT
    private var musicSensitivity = 62 // 1..100
    private var lastMusicHue = 350f
    private var lastMusicSentBright = -1
    private var lastMusicSentColor = 0
    private var companyId = BeatroProtocol.DEFAULT_COMPANY
    private var artistId = BeatroProtocol.DEFAULT_ARTIST
    private var paramP1 = BeatroProtocol.DEFAULT_P1
    private var paramP2 = BeatroProtocol.DEFAULT_P2
    private var sendGoodbyeOnDisconnect = false

    // Software animation loop state
    private var appLoopRunning = false
    private var cycleHue = 0f
    private var beatFadeBrightness = 0
    private var beatFadeActive = false

    // UI references
    private lateinit var rootScroll: ScrollView
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var batteryBadge: TextView
    private lateinit var connectBtn: Button
    private lateinit var reconnectBtn: Button
    private lateinit var colorGlowStrip: View
    private lateinit var colorWheel: ColorWheelView
    private lateinit var colorPreviewCircle: View
    private lateinit var hexLabel: TextView
    private lateinit var rgbLabel: TextView
    private lateinit var offToggleBtn: Button
    private lateinit var brightnessValueText: TextView
    private lateinit var brightnessSeek: SeekBar
    private lateinit var speedContainer: LinearLayout
    private lateinit var speedValueText: TextView
    private lateinit var speedSeek: SeekBar
    private lateinit var beatTapPad: Button
    private lateinit var musicSyncPanel: LinearLayout
    private lateinit var musicBeatBadge: TextView
    private lateinit var musicMeterFill: View
    private lateinit var musicStatusText: TextView
    private lateinit var musicSrcPhoneBtn: Button
    private lateinit var musicSrcMicBtn: Button
    private val musicStyleButtons = LinkedHashMap<MusicSyncStyle, Button>()
    private lateinit var musicSensValueText: TextView
    private lateinit var musicSensSeek: SeekBar
    private lateinit var favoritesContainer: LinearLayout
    private lateinit var favoritesRow: LinearLayout
    private lateinit var labToggleBtn: Button
    private lateinit var labContent: LinearLayout
    private lateinit var companyChip00: Button
    private lateinit var companyChip0F: Button
    private lateinit var companyInput: EditText
    private lateinit var artistInput: EditText
    private lateinit var p1Input: EditText
    private lateinit var p2Input: EditText
    private lateinit var rawHexInput: EditText
    private lateinit var logText: TextView

    private val modeButtons = LinkedHashMap<ActiveMode, Button>()
    private val logLines = ArrayList<String>()

    // Scan dialog
    private var scanDialog: AlertDialog? = null
    private var scanListContainer: LinearLayout? = null
    private var scanStatusView: TextView? = null
    private var showAllBle = false
    private var latestScanDevices: List<ScannedBand> = emptyList()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            openScanDialogAndScan()
        } else {
            toast("Bluetooth permission is needed to connect to your bracelet.")
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (ble.isBluetoothEnabled()) {
            openScanDialogAndScan()
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startMusicSyncNow()
        } else {
            toast("Audio permission is required for Music Beat Sync.")
            activeMode = ActiveMode.SOLID
            updateModeButtons()
        }
    }

    private val appLoopRunnable = object : Runnable {
        override fun run() {
            if (!appLoopRunning || !ble.isConnected()) return
            when (activeMode) {
                ActiveMode.APP_CYCLE -> {
                    val step = 1.5f + (effectSpeed / 255f) * 14f
                    cycleHue = (cycleHue + step) % 360f
                    val col = Color.HSVToColor(floatArrayOf(cycleHue, 1f, 1f))
                    currentBaseColor = col
                    colorWheel.setColor(col, notify = false)
                    updateColorReadouts(col)
                    sendColorPacket(BeatroProtocol.CMD_STAY, col, brightnessPercent, coalesced = true)
                    mainHandler.postDelayed(this, 85L)
                }
                ActiveMode.APP_PARTY -> {
                    val hue = Random.nextFloat() * 360f
                    val col = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
                    currentBaseColor = col
                    colorWheel.setColor(col, notify = false)
                    updateColorReadouts(col)
                    sendColorPacket(BeatroProtocol.CMD_STAY, col, brightnessPercent, coalesced = true)
                    val interval = (680L - (effectSpeed * 2.1f).toLong()).coerceIn(130L, 700L)
                    mainHandler.postDelayed(this, interval)
                }
                else -> appLoopRunning = false
            }
        }
    }

    private val beatDecayRunnable = object : Runnable {
        override fun run() {
            if (!beatFadeActive || !ble.isConnected() || activeMode != ActiveMode.BEAT_TAP) return
            beatFadeBrightness = (beatFadeBrightness - 18).coerceAtLeast(6)
            sendColorPacket(BeatroProtocol.CMD_STAY, currentBaseColor, beatFadeBrightness, coalesced = true)
            if (beatFadeBrightness > 6) {
                mainHandler.postDelayed(this, 75L)
            } else {
                beatFadeActive = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("beatro_prefs", Context.MODE_PRIVATE)
        companyId = prefs.getInt("company_id", BeatroProtocol.DEFAULT_COMPANY)
        artistId = prefs.getInt("artist_id", BeatroProtocol.DEFAULT_ARTIST)
        paramP1 = prefs.getInt("p1", BeatroProtocol.DEFAULT_P1)
        paramP2 = prefs.getInt("p2", BeatroProtocol.DEFAULT_P2)
        sendGoodbyeOnDisconnect = prefs.getBoolean("goodbye_disconnect", false)
        musicSensitivity = prefs.getInt("music_sens", 62)

        ble = BeatroBleManager(this, this)
        musicEngine = MusicBeatSyncEngine(this).apply {
            sensitivity = musicSensitivity
        }
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        setContentView(buildUi())
        refreshReconnectButton()
        refreshFavoritesRow()
        updateModeButtons()
        updateMusicSyncControls()
        updateColorReadouts(currentBaseColor)
        updateCompanyChips()
        handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        enableNfcForegroundDispatch()
    }

    override fun onPause() {
        super.onPause()
        disableNfcForegroundDispatch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNfcIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAppEffects()
        scanDialog?.dismiss()
        ble.release()
    }

    // -------------------------------------------------------------------------
    // UI Construction (OLED Concert Dark Theme)
    // -------------------------------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun roundedBg(
        fillHex: String,
        radiusDp: Int = 18,
        strokeHex: String? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeHex != null) {
            setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
        }
    }

    private fun roundedBgColor(
        fillColor: Int,
        radiusDp: Int = 18,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), strokeColor)
        }
    }

    private fun buildUi(): View {
        rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B10"))
            isFillViewport = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(16), sysBars.top + dp(12), dp(16), sysBars.bottom + dp(24))
            insets
        }

        content.addView(buildHeaderCard())
        content.addView(spacer(14))
        content.addView(buildColorWheelCard())
        content.addView(spacer(14))
        content.addView(buildSwatchesCard())
        content.addView(spacer(14))
        content.addView(buildEffectsCard())
        content.addView(spacer(14))
        content.addView(buildProtocolLabCard())

        rootScroll.addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return rootScroll
    }

    private fun buildHeaderCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131622", 20, "#23283D", 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Reactive top glow bar
        colorGlowStrip = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(4)
            ).apply { bottomMargin = dp(12) }
            background = roundedBgColor(currentBaseColor, 4)
        }
        card.addView(colorGlowStrip)

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(8)
            }
            background = roundedBg("#64748B", 10)
        }

        statusTitle = TextView(this).apply {
            text = "Beatro Light"
            textSize = 19f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(null, Typeface.BOLD)
        }

        batteryBadge = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(Color.parseColor("#34D399"))
            background = roundedBg("#102A23", 10, "#1D4D3E", 1)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }

        titleRow.addView(statusDot)
        titleRow.addView(statusTitle)
        titleRow.addView(batteryBadge)

        statusSubtitle = TextView(this).apply {
            text = "Disconnected • Hold button or tap NFC"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(3), 0, 0)
        }

        leftCol.addView(titleRow)
        leftCol.addView(statusSubtitle)

        connectBtn = Button(this).apply {
            text = "Scan"
            isAllCaps = false
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = roundedBg("#2563EB", 14)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            minHeight = 0
            minimumHeight = dp(40)
            setOnClickListener { onPrimaryConnectClicked() }
        }

        topRow.addView(leftCol)
        topRow.addView(connectBtn)
        card.addView(topRow)

        reconnectBtn = Button(this).apply {
            text = "Quick Reconnect"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#93C5FD"))
            background = roundedBg("#1A2238", 12, "#2B3A5E", 1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minHeight = 0
            minimumHeight = dp(38)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            visibility = View.GONE
            setOnClickListener { reconnectSavedDevice() }
        }
        card.addView(reconnectBtn)

        return card
    }

    private fun buildColorWheelCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131622", 20, "#23283D", 1)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        colorWheel = ColorWheelView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(256), dp(256)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            setColor(currentBaseColor, notify = false)
            onColorChanged = { color, _ ->
                onUserPickedColor(color, coalesced = true)
            }
        }
        card.addView(colorWheel)

        // Live color info + quick actions row
        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        colorPreviewCircle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            }
            background = roundedBgColor(currentBaseColor, 17, Color.WHITE, 2)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        hexLabel = TextView(this).apply {
            text = "#FF2D55"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }

        rgbLabel = TextView(this).apply {
            text = "R 255  G 45  B 85"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.MONOSPACE
        }

        textCol.addView(hexLabel)
        textCol.addView(rgbLabel)

        val saveFavBtn = smallPillButton("★ Save", "#1E2235", "#FBBF24") {
            saveCurrentFavorite()
        }
        val whiteBtn = smallPillButton("White", "#262B3F", "#F8FAFC") {
            onUserPickedColor(Color.WHITE, coalesced = false)
        }
        offToggleBtn = smallPillButton("OFF", "#2B1820", "#FB7185") {
            toggleLightOff()
        }

        infoRow.addView(colorPreviewCircle)
        infoRow.addView(textCol)
        infoRow.addView(saveFavBtn)
        infoRow.addView(hSpacer(6))
        infoRow.addView(whiteBtn)
        infoRow.addView(hSpacer(6))
        infoRow.addView(offToggleBtn)
        card.addView(infoRow)

        // Brightness slider
        val brightHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val brightLabel = TextView(this).apply {
            text = "Brightness"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        brightnessValueText = TextView(this).apply {
            text = "100%"
            textSize = 13f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(null, Typeface.BOLD)
        }
        brightHeader.addView(brightLabel)
        brightHeader.addView(brightnessValueText)
        card.addView(brightHeader)

        brightnessSeek = SeekBar(this).apply {
            max = 100
            progress = brightnessPercent
            progressTintList = ColorStateList.valueOf(Color.parseColor("#60A5FA"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    brightnessPercent = progress
                    brightnessValueText.text = "$progress%"
                    if (!fromUser) return
                    isLightOff = (progress == 0)
                    updateOffButton()
                    if (activeMode == ActiveMode.NATIVE_RAINBOW) {
                        sendNativeRainbow()
                    } else if (activeMode != ActiveMode.APP_CYCLE && activeMode != ActiveMode.APP_PARTY) {
                        sendActiveColorMode(coalesced = true)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    if (activeMode == ActiveMode.NATIVE_RAINBOW) {
                        sendNativeRainbow()
                    } else if (activeMode != ActiveMode.APP_CYCLE && activeMode != ActiveMode.APP_PARTY) {
                        sendActiveColorMode(coalesced = false)
                    }
                }
            })
        }
        card.addView(brightnessSeek)

        return card
    }

    private fun buildSwatchesCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131622", 20, "#23283D", 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        card.addView(sectionHeader("Quick Colors"))

        val grid = GridLayout(this).apply {
            columnCount = 6
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        for (preset in BeatroProtocol.PRESETS) {
            val wrapper = FrameLayout(this).apply {
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(46)
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }
            val dot = View(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
                background = roundedBgColor(
                    preset.color,
                    19,
                    Color.parseColor("#55FFFFFF"),
                    2
                )
                contentDescription = preset.label
                setOnClickListener {
                    onUserPickedColor(preset.color, coalesced = false)
                }
            }
            wrapper.addView(dot)
            grid.addView(wrapper)
        }
        card.addView(grid)

        // Saved favorites row
        favoritesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val favLabel = TextView(this).apply {
            text = "Saved Favorites (long-press to remove)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        favoritesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        favoritesContainer.addView(favLabel)
        favoritesContainer.addView(favoritesRow)
        card.addView(favoritesContainer)

        return card
    }

    private fun buildEffectsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131622", 20, "#23283D", 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        card.addView(sectionHeader("Modes & Effects"))

        val grid = GridLayout(this).apply {
            columnCount = 3
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        for (mode in ActiveMode.values()) {
            val btn = Button(this).apply {
                text = mode.label
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(dp(4), dp(8), dp(4), dp(8))
                minHeight = 0
                minimumHeight = dp(40)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
                setOnClickListener { selectMode(mode) }
            }
            modeButtons[mode] = btn
            grid.addView(btn)
        }
        card.addView(grid)

        // Speed slider (contextual for Rainbow / Smooth Cycle / Party)
        speedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val speedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val speedLabel = TextView(this).apply {
            text = "Effect Speed"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        speedValueText = TextView(this).apply {
            text = "$effectSpeed"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }
        speedRow.addView(speedLabel)
        speedRow.addView(speedValueText)

        speedSeek = SeekBar(this).apply {
            max = 254
            progress = effectSpeed - 1
            progressTintList = ColorStateList.valueOf(Color.parseColor("#A855F7"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    effectSpeed = progress + 1
                    speedValueText.text = "$effectSpeed"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    if (activeMode == ActiveMode.NATIVE_RAINBOW) {
                        sendNativeRainbow()
                    }
                }
            })
        }
        speedContainer.addView(speedRow)
        speedContainer.addView(speedSeek)
        card.addView(speedContainer)

        // Beat Tap pad (shown when Beat Tap mode selected)
        beatTapPad = Button(this).apply {
            text = "TAP TO THE BEAT"
            isAllCaps = false
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#2563EB", 16, "#60A5FA", 2)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(68)
            ).apply { topMargin = dp(12) }
            setOnClickListener { triggerBeatTapPulse() }
        }
        card.addView(beatTapPad)

        // Music Sync live controls panel (shown when Music Sync mode selected)
        musicSyncPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0F1320", 14, "#2B244B", 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        // Beat badge + live audio level bar
        val meterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        musicBeatBadge = TextView(this).apply {
            text = "BEAT"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg("#1E2235", 8, "#334155", 1)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        }
        val meterTrack = FrameLayout(this).apply {
            background = roundedBg("#181C2B", 8, "#262D42", 1)
            layoutParams = LinearLayout.LayoutParams(0, dp(14), 1f)
        }
        musicMeterFill = View(this).apply {
            background = roundedBgColor(currentBaseColor, 8)
            layoutParams = FrameLayout.LayoutParams(dp(4), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        meterTrack.addView(musicMeterFill)
        meterRow.addView(musicBeatBadge)
        meterRow.addView(meterTrack)
        musicSyncPanel.addView(meterRow)

        musicStatusText = TextView(this).apply {
            text = "Play music on Spotify, YouTube Music, or any player!"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(8), 0, dp(8))
        }
        musicSyncPanel.addView(musicStatusText)

        // Source selector: Phone Audio vs Microphone
        val srcRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val srcLabel = TextView(this).apply {
            text = "Source:"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
        musicSrcPhoneBtn = smallPillButton("Phone Audio", "#1D4ED8", "#FFFFFF") {
            switchMusicSource(AudioSyncSource.PHONE_AUDIO)
        }
        musicSrcMicBtn = smallPillButton("Microphone", "#1E293B", "#CBD5E1") {
            switchMusicSource(AudioSyncSource.MICROPHONE)
        }
        srcRow.addView(srcLabel)
        srcRow.addView(musicSrcPhoneBtn)
        srcRow.addView(hSpacer(6))
        srcRow.addView(musicSrcMicBtn)
        musicSyncPanel.addView(srcRow)

        // Style selector: Color Pulse / Beat Colors / Smooth Meter
        val styleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        MusicSyncStyle.values().forEachIndexed { idx, style ->
            if (idx > 0) styleRow.addView(hSpacer(6))
            val btn = Button(this).apply {
                text = style.label
                isAllCaps = false
                textSize = 11.5f
                setPadding(dp(6), dp(6), dp(6), dp(6))
                minHeight = 0
                minimumHeight = dp(34)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    musicStyle = style
                    updateMusicSyncControls()
                }
            }
            musicStyleButtons[style] = btn
            styleRow.addView(btn)
        }
        musicSyncPanel.addView(styleRow)

        // Beat Sensitivity slider
        val sensHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val sensLabel = TextView(this).apply {
            text = "Beat Sensitivity"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        musicSensValueText = TextView(this).apply {
            text = "$musicSensitivity%"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }
        sensHeader.addView(sensLabel)
        sensHeader.addView(musicSensValueText)
        musicSyncPanel.addView(sensHeader)

        musicSensSeek = SeekBar(this).apply {
            max = 99
            progress = musicSensitivity - 1
            progressTintList = ColorStateList.valueOf(Color.parseColor("#EC4899"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    musicSensitivity = progress + 1
                    musicEngine.sensitivity = musicSensitivity
                    musicSensValueText.text = "$musicSensitivity%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    prefs.edit().putInt("music_sens", musicSensitivity).apply()
                }
            })
        }
        musicSyncPanel.addView(musicSensSeek)
        card.addView(musicSyncPanel)

        return card
    }

    private fun buildProtocolLabCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131622", 20, "#23283D", 1)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        labToggleBtn = Button(this).apply {
            text = "Protocol Lab & Raw Hex  ▾"
            isAllCaps = false
            textSize = 13.5f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, dp(4), 0, dp(4))
            minHeight = 0
            minimumHeight = dp(36)
            setOnClickListener {
                val show = labContent.visibility != View.VISIBLE
                labContent.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "Protocol Lab & Raw Hex  ▴" else "Protocol Lab & Raw Hex  ▾"
            }
        }
        card.addView(labToggleBtn)

        labContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(4))
        }

        // Company / Artist quick presets
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presetLabel = TextView(this).apply {
            text = "Header ID: "
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        companyChip00 = smallPillButton("00 00 (Generic)", "#1E293B", "#E2E8F0") {
            setProtocolHeader(0x00, 0x00)
        }
        companyChip0F = smallPillButton("0F 00 (BEATRO)", "#1E293B", "#E2E8F0") {
            setProtocolHeader(0x0F, 0x00)
        }
        presetRow.addView(presetLabel)
        presetRow.addView(companyChip00)
        presetRow.addView(hSpacer(6))
        presetRow.addView(companyChip0F)
        labContent.addView(presetRow)

        // Editable header bytes: Company, Artist, P1, P2
        val fieldsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        companyInput = hexField("Co", "%02X".format(companyId))
        artistInput = hexField("Art", "%02X".format(artistId))
        p1Input = hexField("P1", "%02X".format(paramP1))
        p2Input = hexField("P2", "%02X".format(paramP2))

        val applyHeaderBtn = smallPillButton("Apply", "#2563EB", "#FFFFFF") {
            applyProtocolInputs()
        }
        fieldsRow.addView(labeledSmallField("Co", companyInput))
        fieldsRow.addView(hSpacer(6))
        fieldsRow.addView(labeledSmallField("Art", artistInput))
        fieldsRow.addView(hSpacer(6))
        fieldsRow.addView(labeledSmallField("P1", p1Input))
        fieldsRow.addView(hSpacer(6))
        fieldsRow.addView(labeledSmallField("P2", p2Input))
        fieldsRow.addView(hSpacer(6))
        fieldsRow.addView(applyHeaderBtn)
        labContent.addView(fieldsRow)

        // Experimental opcodes row
        val expTitle = TextView(this).apply {
            text = "Experimental Hardware Opcodes (8ec91002)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(12), 0, dp(6))
        }
        labContent.addView(expTitle)

        val expRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val expCmds = listOf(
            "0x14" to BeatroProtocol.CMD_COLOR_SWEEP,
            "0x15" to BeatroProtocol.CMD_COLOR_FILL,
            "0x16" to BeatroProtocol.CMD_COLOR_CHASE,
            "0x20" to BeatroProtocol.CMD_LOGO_SWEEP,
            "0x21" to BeatroProtocol.CMD_LOGO_TRAIL
        )
        expCmds.forEachIndexed { idx, (label, cmd) ->
            if (idx > 0) expRow.addView(hSpacer(4))
            expRow.addView(smallPillButton(label, "#1E2235", "#CBD5E1") {
                stopAppEffects()
                sendColorPacket(cmd, currentBaseColor, brightnessPercent, coalesced = false)
            })
        }
        labContent.addView(expRow)

        // Raw hex sender
        val rawTitle = TextView(this).apply {
            text = "Send Custom Hex (DFU 0xFE59 is permanently blocked)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(12), 0, dp(6))
        }
        labContent.addView(rawTitle)

        rawHexInput = EditText(this).apply {
            hint = "e.g. 01 00 00 FF 00 00 01 2C"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            background = roundedBg("#0B0D14", 10, "#252B3F", 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isSingleLine = true
        }
        labContent.addView(rawHexInput)

        val rawBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        rawBtns.addView(smallPillButton("Send → 1002 (Light)", "#1D4ED8", "#FFFFFF") {
            sendRawHex(WriteChannel.LIGHT)
        })
        rawBtns.addView(hSpacer(8))
        rawBtns.addView(smallPillButton("Send → 1004 (Event)", "#6D28D9", "#FFFFFF") {
            sendRawHex(WriteChannel.EVENT)
        })
        labContent.addView(rawBtns)

        // Goodbye disconnect option
        val goodbyeCheck = CheckBox(this).apply {
            text = "Send BLEGOODBYE on disconnect (resets bracelet)"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#60A5FA"))
            isChecked = sendGoodbyeOnDisconnect
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnCheckedChangeListener { _, checked ->
                sendGoodbyeOnDisconnect = checked
                prefs.edit().putBoolean("goodbye_disconnect", checked).apply()
            }
        }
        labContent.addView(goodbyeCheck)

        // Log output
        logText = TextView(this).apply {
            text = "Log ready."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg("#090B10", 10, "#1E2233", 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        labContent.addView(logText)

        card.addView(labContent)
        return card
    }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 14f
        setTextColor(Color.parseColor("#E2E8F0"))
        setTypeface(null, Typeface.BOLD)
    }

    private fun smallPillButton(
        label: String,
        bgHex: String,
        textHex: String,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 11.5f
        setTextColor(Color.parseColor(textHex))
        background = roundedBg(bgHex, 10, "#334155", 1)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = dp(34)
        setOnClickListener { onClick() }
    }

    private fun hexField(hintText: String, initial: String): EditText = EditText(this).apply {
        setText(initial)
        hint = hintText
        setTextColor(Color.WHITE)
        textSize = 12f
        gravity = Gravity.CENTER
        typeface = Typeface.MONOSPACE
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        background = roundedBg("#0B0D14", 8, "#252B3F", 1)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        isSingleLine = true
    }

    private fun labeledSmallField(label: String, field: EditText): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 10f
            setTextColor(Color.parseColor("#64748B"))
            gravity = Gravity.CENTER
        }
        col.addView(tv)
        col.addView(field)
        return col
    }

    private fun spacer(heightDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(heightDp)
        )
    }

    private fun hSpacer(widthDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    // -------------------------------------------------------------------------
    // Color & Effect Actions
    // -------------------------------------------------------------------------

    private fun onUserPickedColor(color: Int, coalesced: Boolean) {
        currentBaseColor = color
        isLightOff = false
        if (brightnessPercent == 0) {
            brightnessPercent = 100
            brightnessSeek.progress = 100
            brightnessValueText.text = "100%"
        }
        updateOffButton()
        colorWheel.setColor(color, notify = false)
        updateColorReadouts(color)

        if (activeMode == ActiveMode.NATIVE_RAINBOW ||
            activeMode == ActiveMode.APP_CYCLE ||
            activeMode == ActiveMode.APP_PARTY
        ) {
            stopAppEffects()
            activeMode = ActiveMode.SOLID
            updateModeButtons()
        }

        if (activeMode == ActiveMode.BEAT_TAP) {
            triggerBeatTapPulse()
        } else if (activeMode == ActiveMode.MUSIC_SYNC) {
            // Stay in Music Sync — switch to Color Pulse if user explicitly chose a color!
            if (musicStyle == MusicSyncStyle.PARTY_BEAT) {
                musicStyle = MusicSyncStyle.PULSE
                updateMusicSyncControls()
            }
            sendColorPacket(BeatroProtocol.CMD_STAY, color, brightnessPercent, coalesced)
        } else {
            sendActiveColorMode(coalesced)
        }
    }

    private fun toggleLightOff() {
        isLightOff = !isLightOff
        updateOffButton()
        if (isLightOff) {
            stopAppEffects()
            sendColorPacket(BeatroProtocol.CMD_STAY, Color.BLACK, 0, coalesced = false)
        } else {
            if (brightnessPercent == 0) {
                brightnessPercent = 100
                brightnessSeek.progress = 100
                brightnessValueText.text = "100%"
            }
            if (activeMode == ActiveMode.NATIVE_RAINBOW) {
                sendNativeRainbow()
            } else {
                sendActiveColorMode(coalesced = false)
            }
        }
    }

    private fun selectMode(mode: ActiveMode) {
        stopAppEffects()
        activeMode = mode
        isLightOff = false
        updateOffButton()
        updateModeButtons()

        when (mode) {
            ActiveMode.SOLID,
            ActiveMode.STROBE,
            ActiveMode.BREATHE,
            ActiveMode.FADE -> sendActiveColorMode(coalesced = false)
            ActiveMode.NATIVE_RAINBOW -> sendNativeRainbow()
            ActiveMode.APP_CYCLE -> {
                if (!ble.isConnected()) {
                    toast("Connect to your bracelet first.")
                    return
                }
                val hsv = FloatArray(3)
                Color.colorToHSV(currentBaseColor, hsv)
                cycleHue = hsv[0]
                appLoopRunning = true
                mainHandler.post(appLoopRunnable)
            }
            ActiveMode.APP_PARTY -> {
                if (!ble.isConnected()) {
                    toast("Connect to your bracelet first.")
                    return
                }
                appLoopRunning = true
                mainHandler.post(appLoopRunnable)
            }
            ActiveMode.BEAT_TAP -> {
                triggerBeatTapPulse()
            }
            ActiveMode.MUSIC_SYNC -> {
                ensureAudioPermissionThenStartMusicSync()
            }
        }
    }

    private fun ensureAudioPermissionThenStartMusicSync() {
        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudio) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startMusicSyncNow()
    }

    private fun startMusicSyncNow() {
        lastMusicSentBright = -1
        lastMusicSentColor = 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        MusicSyncService.start(this)
        musicEngine.sensitivity = musicSensitivity
        musicEngine.start(musicSource)
        updateMusicSyncControls()
        if (!ble.isConnected()) {
            musicStatusText.text = "Audio meter active — tap Scan to connect your bracelet!"
        }
    }

    private fun switchMusicSource(source: AudioSyncSource) {
        musicSource = source
        updateMusicSyncControls()
        if (activeMode == ActiveMode.MUSIC_SYNC) {
            ensureAudioPermissionThenStartMusicSync()
        }
    }

    private fun updateMusicSyncControls() {
        val isPhone = musicSource == AudioSyncSource.PHONE_AUDIO
        musicSrcPhoneBtn.background = roundedBg(
            if (isPhone) "#1D4ED8" else "#1E293B",
            10,
            if (isPhone) "#60A5FA" else "#334155",
            1
        )
        musicSrcPhoneBtn.setTextColor(if (isPhone) Color.WHITE else Color.parseColor("#CBD5E1"))

        musicSrcMicBtn.background = roundedBg(
            if (!isPhone) "#1D4ED8" else "#1E293B",
            10,
            if (!isPhone) "#60A5FA" else "#334155",
            1
        )
        musicSrcMicBtn.setTextColor(if (!isPhone) Color.WHITE else Color.parseColor("#CBD5E1"))

        for ((style, btn) in musicStyleButtons) {
            val active = style == musicStyle
            btn.background = roundedBg(
                if (active) "#7C3AED" else "#1A1E2E",
                10,
                if (active) "#C084FC" else "#282E45",
                1
            )
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
            btn.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun triggerBeatTapPulse() {
        if (!ble.isConnected()) {
            toast("Connect to your bracelet first.")
            return
        }
        mainHandler.removeCallbacks(beatDecayRunnable)
        beatFadeBrightness = brightnessPercent.coerceAtLeast(30)
        beatFadeActive = true
        sendColorPacket(BeatroProtocol.CMD_STAY, currentBaseColor, beatFadeBrightness, coalesced = false)
        mainHandler.postDelayed(beatDecayRunnable, 95L)
    }

    private fun stopAppEffects() {
        appLoopRunning = false
        beatFadeActive = false
        mainHandler.removeCallbacks(appLoopRunnable)
        mainHandler.removeCallbacks(beatDecayRunnable)
        if (musicEngine.isRunning()) {
            musicEngine.stop()
        }
        MusicSyncService.stop(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun sendActiveColorMode(coalesced: Boolean) {
        val cmd = when (activeMode) {
            ActiveMode.SOLID -> BeatroProtocol.CMD_STAY
            ActiveMode.STROBE -> BeatroProtocol.CMD_STROBE
            ActiveMode.BREATHE -> BeatroProtocol.CMD_DIMMING
            ActiveMode.FADE -> BeatroProtocol.CMD_FADING
            else -> BeatroProtocol.CMD_STAY
        }
        val pct = if (isLightOff) 0 else brightnessPercent
        sendColorPacket(cmd, currentBaseColor, pct, coalesced)
    }

    private fun sendColorPacket(cmd: Int, color: Int, brightPct: Int, coalesced: Boolean) {
        val (r, g, b) = BeatroProtocol.scaleRgb(color, brightPct)
        val packet = BeatroProtocol.buildLightPacket(
            cmd = cmd,
            r = r,
            g = g,
            b = b,
            company = companyId,
            artist = artistId,
            p1 = paramP1,
            p2 = paramP2
        )
        if (coalesced) {
            ble.sendLightCoalesced(packet)
        } else {
            ble.enqueueWrite(WriteChannel.LIGHT, packet)
        }
    }

    private fun sendNativeRainbow() {
        val bright255 = (brightnessPercent * 255 / 100).coerceIn(10, 255)
        val packet = BeatroProtocol.buildRainbowPacket(speed = effectSpeed, brightness = bright255)
        ble.enqueueWrite(WriteChannel.EVENT, packet)
    }

    private fun sendRawHex(channel: WriteChannel) {
        val bytes = BeatroProtocol.parseHex(rawHexInput.text.toString())
        if (bytes == null) {
            toast("Enter valid hex bytes (even number of hex digits).")
            return
        }
        stopAppEffects()
        ble.enqueueWrite(channel, bytes)
    }

    private fun setProtocolHeader(co: Int, art: Int) {
        companyId = co
        artistId = art
        companyInput.setText("%02X".format(co))
        artistInput.setText("%02X".format(art))
        prefs.edit()
            .putInt("company_id", companyId)
            .putInt("artist_id", artistId)
            .apply()
        updateCompanyChips()
        if (ble.isConnected() && activeMode != ActiveMode.NATIVE_RAINBOW) {
            sendActiveColorMode(coalesced = false)
        }
    }

    private fun applyProtocolInputs() {
        val co = companyInput.text.toString().trim().toIntOrNull(16)
        val art = artistInput.text.toString().trim().toIntOrNull(16)
        val p1 = p1Input.text.toString().trim().toIntOrNull(16)
        val p2 = p2Input.text.toString().trim().toIntOrNull(16)
        if (co == null || art == null || p1 == null || p2 == null) {
            toast("Enter valid 2-digit hex values (00–FF).")
            return
        }
        companyId = co.coerceIn(0, 255)
        artistId = art.coerceIn(0, 255)
        paramP1 = p1.coerceIn(0, 255)
        paramP2 = p2.coerceIn(0, 255)
        prefs.edit()
            .putInt("company_id", companyId)
            .putInt("artist_id", artistId)
            .putInt("p1", paramP1)
            .putInt("p2", paramP2)
            .apply()
        updateCompanyChips()
        toast("Protocol header updated.")
        if (ble.isConnected()) sendActiveColorMode(coalesced = false)
    }

    // -------------------------------------------------------------------------
    // Favorites Persistence
    // -------------------------------------------------------------------------

    private fun loadFavorites(): MutableList<Int> {
        val raw = prefs.getString("fav_colors", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split(",")
            .mapNotNull { it.toIntOrNull() }
            .toMutableList()
    }

    private fun saveCurrentFavorite() {
        val list = loadFavorites()
        if (!list.contains(currentBaseColor)) {
            list.add(0, currentBaseColor)
            while (list.size > 8) list.removeAt(list.lastIndex)
            prefs.edit().putString("fav_colors", list.joinToString(",")).apply()
            refreshFavoritesRow()
            toast("Saved color to favorites!")
        } else {
            toast("Already in favorites.")
        }
    }

    private fun refreshFavoritesRow() {
        val list = loadFavorites()
        favoritesRow.removeAllViews()
        favoritesContainer.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        for (color in list) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    marginEnd = dp(8)
                }
                background = roundedBgColor(color, 17, Color.parseColor("#88FFFFFF"), 2)
                setOnClickListener { onUserPickedColor(color, coalesced = false) }
                setOnLongClickListener {
                    val updated = loadFavorites().apply { remove(color) }
                    prefs.edit().putString("fav_colors", updated.joinToString(",")).apply()
                    refreshFavoritesRow()
                    toast("Removed favorite")
                    true
                }
            }
            favoritesRow.addView(dot)
        }
    }

    // -------------------------------------------------------------------------
    // UI State Updaters
    // -------------------------------------------------------------------------

    private fun updateColorReadouts(color: Int) {
        val (r, g, b) = BeatroProtocol.scaleRgb(color, if (isLightOff) 0 else brightnessPercent)
        hexLabel.text = "#%02X%02X%02X".format(Color.red(color), Color.green(color), Color.blue(color))
        rgbLabel.text = "R $r  G $g  B $b"
        colorPreviewCircle.background = roundedBgColor(color, 17, Color.WHITE, 2)
        colorGlowStrip.background = roundedBgColor(
            if (isLightOff) Color.parseColor("#334155") else color,
            4
        )
    }

    private fun updateOffButton() {
        if (isLightOff) {
            offToggleBtn.text = "ON"
            offToggleBtn.background = roundedBg("#14532D", 10, "#22C55E", 1)
            offToggleBtn.setTextColor(Color.parseColor("#86EFAC"))
        } else {
            offToggleBtn.text = "OFF"
            offToggleBtn.background = roundedBg("#2B1820", 10, "#9F1239", 1)
            offToggleBtn.setTextColor(Color.parseColor("#FB7185"))
        }
    }

    private fun updateModeButtons() {
        for ((mode, btn) in modeButtons) {
            val selected = mode == activeMode
            if (selected) {
                val bg = if (mode == ActiveMode.MUSIC_SYNC) "#9333EA" else "#2563EB"
                val stroke = if (mode == ActiveMode.MUSIC_SYNC) "#F472B6" else "#60A5FA"
                btn.background = roundedBg(bg, 12, stroke, 1)
                btn.setTextColor(Color.WHITE)
                btn.setTypeface(null, Typeface.BOLD)
            } else {
                val stroke = if (mode == ActiveMode.MUSIC_SYNC) "#6D28D9" else "#282E45"
                btn.background = roundedBg("#1A1E2E", 12, stroke, 1)
                btn.setTextColor(Color.parseColor("#CBD5E1"))
                btn.setTypeface(null, Typeface.NORMAL)
            }
        }
        speedContainer.visibility = when (activeMode) {
            ActiveMode.NATIVE_RAINBOW,
            ActiveMode.APP_CYCLE,
            ActiveMode.APP_PARTY -> View.VISIBLE
            else -> View.GONE
        }
        beatTapPad.visibility = if (activeMode == ActiveMode.BEAT_TAP) View.VISIBLE else View.GONE
        musicSyncPanel.visibility = if (activeMode == ActiveMode.MUSIC_SYNC) View.VISIBLE else View.GONE
    }

    private fun updateCompanyChips() {
        val is00 = companyId == 0x00 && artistId == 0x00
        val is0F = companyId == 0x0F && artistId == 0x00
        companyChip00.background = roundedBg(
            if (is00) "#1D4ED8" else "#1E293B",
            10,
            if (is00) "#60A5FA" else "#334155",
            1
        )
        companyChip0F.background = roundedBg(
            if (is0F) "#1D4ED8" else "#1E293B",
            10,
            if (is0F) "#60A5FA" else "#334155",
            1
        )
    }

    private fun refreshReconnectButton() {
        val lastMac = prefs.getString("last_mac", null)
        val lastName = prefs.getString("last_name", null) ?: lastMac
        if (connState == ConnectionState.DISCONNECTED && !lastMac.isNullOrBlank()) {
            reconnectBtn.text = "Quick Reconnect • $lastName"
            reconnectBtn.visibility = View.VISIBLE
        } else {
            reconnectBtn.visibility = View.GONE
        }
    }

    // -------------------------------------------------------------------------
    // BLE Permissions, Scanning & Dialog
    // -------------------------------------------------------------------------

    private fun onPrimaryConnectClicked() {
        when (connState) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING -> {
                stopAppEffects()
                ble.disconnect(sendGoodbye = sendGoodbyeOnDisconnect)
            }
            ConnectionState.DISCONNECTED, ConnectionState.SCANNING -> {
                ensureBleReadyThen { openScanDialogAndScan() }
            }
        }
    }

    private fun reconnectSavedDevice() {
        val lastMac = prefs.getString("last_mac", null) ?: return
        val lastName = prefs.getString("last_name", null)
        ensureBleReadyThen {
            ble.connect(lastMac, lastName)
        }
    }

    private fun ensureBleReadyThen(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        if (!ble.isBluetoothEnabled()) {
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        action()
    }

    private fun requiredPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun openScanDialogAndScan() {
        scanDialog?.dismiss()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131622"))
            setPadding(dp(18), dp(16), dp(18), dp(14))
        }

        val title = TextView(this).apply {
            text = "Select BEATRO Bracelet"
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }

        scanStatusView = TextView(this).apply {
            text = "Scanning... Put bracelet in BT mode (hold/double-click button)"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(8))
        }

        val showAllCheck = CheckBox(this).apply {
            text = "Show all nearby BLE devices"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#60A5FA"))
            isChecked = showAllBle
            setOnCheckedChangeListener { _, checked ->
                showAllBle = checked
                renderScanList()
            }
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(290)
            ).apply { topMargin = dp(8) }
        }
        scanListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(scanListContainer)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val rescanBtn = smallPillButton("Rescan", "#1E293B", "#93C5FD") {
            ble.startScan()
        }
        val cancelBtn = smallPillButton("Close", "#262B3F", "#E2E8F0") {
            ble.stopScan()
            scanDialog?.dismiss()
        }
        btnRow.addView(rescanBtn)
        btnRow.addView(hSpacer(8))
        btnRow.addView(cancelBtn)

        root.addView(title)
        root.addView(scanStatusView)
        root.addView(showAllCheck)
        root.addView(scroll)
        root.addView(btnRow)

        scanDialog = AlertDialog.Builder(this)
            .setView(root)
            .setOnCancelListener { ble.stopScan() }
            .create()
        scanDialog?.show()

        ble.startScan()
    }

    private fun renderScanList() {
        val container = scanListContainer ?: return
        container.removeAllViews()

        val filtered = if (showAllBle) {
            latestScanDevices
        } else {
            val beatroOnly = latestScanDevices.filter { it.isBeatro }
            if (beatroOnly.isNotEmpty()) beatroOnly else latestScanDevices.filter { it.name != "Unnamed BLE" }
        }

        if (filtered.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Looking for BLB-04-COJ-V1...\nMake sure batteries are in & bracelet is blinking blue."
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(dp(8), dp(24), dp(8), dp(24))
                gravity = Gravity.CENTER
            }
            container.addView(empty)
            return
        }

        for (item in filtered) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(
                    if (item.isBeatro) "#1A2540" else "#181C2B",
                    12,
                    if (item.isBeatro) "#3B82F6" else "#262B3F",
                    1
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    scanDialog?.dismiss()
                    ble.connect(item.address, item.name)
                }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this).apply {
                text = item.name
                textSize = 14.5f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            }
            val macTv = TextView(this).apply {
                text = "${item.address}  •  ${item.rssi} dBm"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#94A3B8"))
            }
            info.addView(nameTv)
            info.addView(macTv)
            row.addView(info)

            if (item.isBeatro) {
                val badge = TextView(this).apply {
                    text = "BEATRO"
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#93C5FD"))
                    background = roundedBg("#1E3A8A", 8)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }
                row.addView(badge)
            }

            container.addView(row)
        }
    }

    // -------------------------------------------------------------------------
    // NFC Tap-to-Connect (reads BLB-04 Record 1 ID = BLE MAC!)
    // -------------------------------------------------------------------------

    private fun enableNfcForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        try {
            val intent = Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pending = PendingIntent.getActivity(this, 0, intent, flags)
            adapter.enableForegroundDispatch(this, pending, null, null)
        } catch (_: Throwable) {
        }
    }

    private fun disableNfcForegroundDispatch() {
        try {
            nfcAdapter?.disableForegroundDispatch(this)
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun handleNfcIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != NfcAdapter.ACTION_NDEF_DISCOVERED &&
            action != NfcAdapter.ACTION_TECH_DISCOVERED &&
            action != NfcAdapter.ACTION_TAG_DISCOVERED
        ) return

        val rawMsgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
        } else {
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        } ?: return

        var detectedMac: String? = null
        var detectedName: String? = null

        for (raw in rawMsgs) {
            val msg = raw as? NdefMessage ?: continue
            for (rec in msg.records) {
                val payload = rec.payload ?: continue
                val text = decodeNdefTextOrPlain(payload)
                if (detectedMac == null) {
                    val mac = BeatroProtocol.formatMacFromNfcId(text)
                    if (mac != null) detectedMac = mac
                }
                if (detectedName == null && BeatroProtocol.isLikelyBeatroDevice(text)) {
                    detectedName = text.trim()
                }
            }
        }

        if (detectedMac != null) {
            val label = detectedName ?: detectedMac
            toast("NFC detected $label — connecting...")
            ensureBleReadyThen { ble.connect(detectedMac, detectedName) }
        }
    }

    private fun decodeNdefTextOrPlain(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val first = payload[0].toInt() and 0xFF
        val langLen = first and 0x3F
        return if (langLen in 1 until payload.size && payload[1].toInt() in 0x41..0x7A) {
            String(payload, 1 + langLen, payload.size - 1 - langLen, Charsets.UTF_8)
        } else {
            String(payload, Charsets.UTF_8)
        }.trim()
    }

    // -------------------------------------------------------------------------
    // BeatroBleManager.Listener callbacks
    // -------------------------------------------------------------------------

    override fun onStateChanged(state: ConnectionState, deviceName: String?, address: String?) {
        connState = state
        when (state) {
            ConnectionState.DISCONNECTED -> {
                stopAppEffects()
                if (activeMode == ActiveMode.MUSIC_SYNC ||
                    activeMode == ActiveMode.APP_CYCLE ||
                    activeMode == ActiveMode.APP_PARTY
                ) {
                    activeMode = ActiveMode.SOLID
                    updateModeButtons()
                }
                statusDot.background = roundedBg("#64748B", 10)
                statusTitle.text = "Beatro Light"
                statusSubtitle.text = "Disconnected • Tap Scan or touch NFC"
                connectBtn.text = "Scan"
                connectBtn.background = roundedBg("#2563EB", 14)
                batteryBadge.visibility = View.GONE
            }
            ConnectionState.SCANNING -> {
                statusDot.background = roundedBg("#F59E0B", 10)
                statusSubtitle.text = "Scanning for BEATRO bracelets..."
                connectBtn.text = "Scan"
            }
            ConnectionState.CONNECTING -> {
                statusDot.background = roundedBg("#F59E0B", 10)
                statusTitle.text = deviceName ?: "Connecting..."
                statusSubtitle.text = "Connecting to ${address ?: "..."}..."
                connectBtn.text = "Cancel"
                connectBtn.background = roundedBg("#475569", 14)
            }
            ConnectionState.CONNECTED -> {
                statusDot.background = roundedBg("#22C55E", 10)
                statusTitle.text = deviceName ?: "BEATRO Band"
                statusSubtitle.text = "Connected • ${address ?: ""}"
                connectBtn.text = "Disconnect"
                connectBtn.background = roundedBg("#991B1B", 14)
                if (!address.isNullOrBlank()) {
                    prefs.edit()
                        .putString("last_mac", address)
                        .putString("last_name", deviceName ?: address)
                        .apply()
                }
                // Immediately sync current color on connect!
                mainHandler.postDelayed({
                    if (ble.isConnected() && !isLightOff) {
                        sendActiveColorMode(coalesced = false)
                    }
                }, 180L)
            }
        }
        refreshReconnectButton()
    }

    override fun onScanResultsUpdated(devices: List<ScannedBand>) {
        latestScanDevices = devices
        renderScanList()
    }

    override fun onBatteryUpdated(percent: Int?) {
        if (percent != null) {
            batteryBadge.text = "$percent%"
            batteryBadge.visibility = View.VISIBLE
        } else {
            batteryBadge.visibility = View.GONE
        }
    }

    override fun onLog(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.add(0, "[$ts] $message")
        while (logLines.size > 16) logLines.removeAt(logLines.lastIndex)
        logText.text = logLines.joinToString("\n")
    }

    override fun onError(message: String) {
        onLog("ERR: $message")
        toast(message)
    }

    // -------------------------------------------------------------------------
    // MusicBeatSyncEngine.Listener callbacks
    // -------------------------------------------------------------------------

    override fun onAudioFrame(level: Float, isBeat: Boolean, pulse: Float) {
        if (activeMode != ActiveMode.MUSIC_SYNC || isLightOff) return

        // On beat hit in Beat Colors mode, jump to a crisp contrasting concert hue
        if (isBeat && musicStyle == MusicSyncStyle.PARTY_BEAT) {
            val delta = 60f + Random.nextFloat() * 140f
            lastMusicHue = (lastMusicHue + delta) % 360f
            val nextColor = Color.HSVToColor(floatArrayOf(lastMusicHue, 1f, 1f))
            currentBaseColor = nextColor
            colorWheel.setColor(nextColor, notify = false)
            updateColorReadouts(nextColor)
        }

        // Update live meter bar & BEAT indicator badge
        val parentWidth = (musicMeterFill.parent as? View)?.width ?: 0
        if (parentWidth > 0) {
            val displayFill = when (musicStyle) {
                MusicSyncStyle.BASS_GLOW -> level
                else -> (level * 0.45f + pulse * 0.65f).coerceIn(0f, 1f)
            }
            val targetW = (parentWidth * displayFill).roundToInt().coerceIn(dp(4), parentWidth)
            val lp = musicMeterFill.layoutParams
            if (lp.width != targetW) {
                lp.width = targetW
                musicMeterFill.layoutParams = lp
            }
            musicMeterFill.background = roundedBgColor(currentBaseColor, 8)
        }

        if (isBeat || pulse > 0.6f) {
            musicBeatBadge.background = roundedBgColor(currentBaseColor, 8, Color.WHITE, 1)
            musicBeatBadge.setTextColor(Color.WHITE)
        } else {
            musicBeatBadge.background = roundedBg("#1E2235", 8, "#334155", 1)
            musicBeatBadge.setTextColor(Color.parseColor("#94A3B8"))
        }

        if (!ble.isConnected()) return

        // Map audio energy to bracelet brightness scaled by master brightness slider
        val maxBright = brightnessPercent.coerceIn(10, 100)
        val idleFloor = (maxBright * 0.10f).roundToInt().coerceAtLeast(4)
        val targetBright = when (musicStyle) {
            MusicSyncStyle.PULSE, MusicSyncStyle.PARTY_BEAT -> {
                val energy = (pulse * 0.85f + level * 0.25f).coerceIn(0f, 1f)
                (idleFloor + (maxBright - idleFloor) * energy).roundToInt()
            }
            MusicSyncStyle.BASS_GLOW -> {
                val curved = (level * level * 0.4f + level * 0.6f).coerceIn(0f, 1f)
                (idleFloor + (maxBright - idleFloor) * curved).roundToInt()
            }
        }.coerceIn(0, maxBright)

        // Avoid redundant BLE spam during silence; always send on beat hits or meaningful change
        val brightDelta = kotlin.math.abs(targetBright - lastMusicSentBright)
        if (isBeat || currentBaseColor != lastMusicSentColor || brightDelta >= 5) {
            lastMusicSentBright = targetBright
            lastMusicSentColor = currentBaseColor
            sendColorPacket(BeatroProtocol.CMD_STAY, currentBaseColor, targetBright, coalesced = true)
        }
    }

    override fun onSourceActive(source: AudioSyncSource, note: String) {
        musicSource = source
        updateMusicSyncControls()
        musicStatusText.setTextColor(Color.parseColor("#94A3B8"))
        musicStatusText.text = note
        onLog("Music Sync: $note")
    }

    override fun onSilenceWarning(message: String) {
        if (activeMode != ActiveMode.MUSIC_SYNC) return
        musicStatusText.setTextColor(Color.parseColor("#FBBF24"))
        musicStatusText.text = message
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
