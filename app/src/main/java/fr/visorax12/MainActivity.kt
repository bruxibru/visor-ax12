package fr.visorax12

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.opengl.GLSurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import fr.visorax12.gl.VideoRenderer
import fr.visorax12.usb.UsbReport
import java.io.File

/**
 * L'écran de l'appli : la vidéo en fond, un texte d'état par-dessus, deux boutons.
 *
 * Rien n'est envoyé au masque tant qu'un bouton n'est pas touché :
 * - « Tester le réseau » : ouvre la carte réseau du masque, lui demande son adresse, referme ;
 * - « Image en direct » : se connecte au port 9100 et affiche le flux.
 *
 * Une fois « Image en direct » touché, l'appli garde l'envie du direct : elle
 * reprend seule après un débranchement (Android redemande alors l'autorisation
 * USB), jusqu'à « Arrêter ». En direct, l'image prend tout l'écran ; toucher
 * l'écran montre l'état et le bouton quelques secondes.
 *
 * L'essai du décodeur sans masque reste lançable par adb : `--ez decoder true`.
 */
class MainActivity : Activity() {
    private lateinit var text: TextView
    private lateinit var networkButton: Button
    private lateinit var liveButton: Button
    private lateinit var settingsButton: Button
    private lateinit var panel: LinearLayout
    private lateinit var video: GLSurfaceView
    private lateinit var renderer: VideoRenderer
    private lateinit var settings: ImageSettings
    private var surface: Surface? = null
    private var decoderTest: DecoderTest? = null
    private var decoderMode = false
    private var player: LivePlayer? = null
    private var busy = false

    /** L'utilisateur a demandé le direct et ne l'a pas arrêté. */
    private var wantLive = false
    private var liveShowing = false
    private var overlayUntil = 0L
    private val hideOverlay = Runnable { refreshOverlay() }
    private var lastResult = ""
    private var pending: ((UsbDevice) -> Unit)? = null

    private val usbEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) stopLive()
            showUsb()
            // Rebranché alors que le direct était demandé : on reprend.
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && wantLive && player == null) {
                withGoggles { startLive(it) }
            }
        }
    }

    private val permissionAnswer = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val action = pending
            pending = null
            if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                action?.invoke(device)
            } else {
                lastResult = "Permission USB refusée.\n"
                wantLive = false
                showUsb()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        decoderMode = intent.getBooleanExtra("decoder", false)
        val root = FrameLayout(this)
        settings = ImageSettings(getSharedPreferences("image", Context.MODE_PRIVATE))
        video = GLSurfaceView(this)
        video.setEGLContextClientVersion(3)
        video.preserveEGLContextOnPause = true
        renderer = VideoRenderer(video, settings) { created -> runOnUiThread { onVideoSurface(created) } }
        video.setRenderer(renderer)
        video.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        root.addView(video)

        text = TextView(this)
        text.setTextColor(Color.YELLOW)
        text.setBackgroundColor(0x80000000.toInt())
        text.typeface = Typeface.MONOSPACE
        text.textSize = 12f
        root.addView(text, wrap(Gravity.TOP or Gravity.START))

        networkButton = Button(this)
        networkButton.text = "Tester le réseau"
        networkButton.setOnClickListener { withGoggles { runNetworkTest(it) } }
        liveButton = Button(this)
        liveButton.setOnClickListener {
            if (wantLive) {
                wantLive = false
                stopLive()
            } else {
                wantLive = true
                withGoggles { startLive(it) }
            }
        }
        root.setOnClickListener { showOverlayForAWhile() }
        settingsButton = Button(this)
        settingsButton.text = "Réglages"
        settingsButton.setOnClickListener {
            panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshOverlay()
        }
        val buttons = LinearLayout(this)
        buttons.addView(networkButton)
        buttons.addView(liveButton)
        buttons.addView(settingsButton)
        root.addView(buttons, wrap(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        panel = buildSettingsPanel()
        panel.visibility = View.GONE
        root.addView(panel, FrameLayout.LayoutParams(dp(300), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))

        setContentView(root)
        registerReceiver(permissionAnswer, IntentFilter(ACTION_PERMISSION))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** Quatre curseurs, effet immédiat sur l'image. */
    private fun buildSettingsPanel(): LinearLayout {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setBackgroundColor(0xC0000000.toInt())
        box.setPadding(dp(12), dp(8), dp(12), dp(8))
        box.isClickable = true // un toucher dans le panneau ne traverse pas
        val bars = ArrayList<Pair<ImageSettings.Knob, SeekBar>>()
        val labels = HashMap<String, TextView>()
        for (knob in ImageSettings.KNOBS) {
            val label = TextView(this)
            label.setTextColor(Color.WHITE)
            label.textSize = 15f
            label.text = settings.text(knob)
            labels[knob.key] = label
            val bar = SeekBar(this)
            bar.max = knob.steps
            bar.progress = settings.notch(knob)
            bar.setPadding(dp(12), dp(6), dp(12), dp(8))
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    settings.set(knob, progress)
                    label.text = settings.text(knob)
                    video.requestRender()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {}

                override fun onStopTrackingTouch(seekBar: SeekBar) {}
            })
            bars += knob to bar
            box.addView(label)
            box.addView(bar)
        }
        val denoise = CheckBox(this)
        denoise.text = "Denoise"
        denoise.setTextColor(Color.WHITE)
        denoise.textSize = 15f
        denoise.isChecked = settings.denoise
        denoise.setOnCheckedChangeListener { _, on ->
            settings.setDenoise(on)
            video.requestRender()
        }
        box.addView(denoise)
        val row = LinearLayout(this)
        val neutral = Button(this)
        neutral.text = "Neutre"
        neutral.setOnClickListener {
            for ((knob, bar) in bars) bar.progress = knob.neutral
            denoise.isChecked = false
        }
        val close = Button(this)
        close.text = "Fermer"
        close.setOnClickListener {
            panel.visibility = View.GONE
            showOverlayForAWhile()
        }
        row.addView(neutral)
        row.addView(close)
        box.addView(row)
        return box
    }

    private fun wrap(gravity: Int) = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, gravity,
    )

    override fun onDestroy() {
        unregisterReceiver(permissionAnswer)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        video.onResume()
        if (decoderMode) return
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        registerReceiver(usbEvents, filter)
        showUsb()
        // Retour au premier plan (après la question d'Android, par exemple) : le direct reprend.
        val device = goggles()
        if (wantLive && player == null && device != null && usb().hasPermission(device)) startLive(device)
    }

    override fun onPause() {
        super.onPause()
        if (decoderMode) {
            stopDecoderTest()
        } else {
            unregisterReceiver(usbEvents)
            stopLive()
        }
        video.onPause()
    }

    private fun usb() = getSystemService(Context.USB_SERVICE) as UsbManager

    private fun goggles(): UsbDevice? =
        usb().deviceList.values.firstOrNull { UsbReport.isGoggles(it.vendorId, it.productId) }

    /** Lance `action` sur le masque, après la question d'autorisation d'Android s'il le faut. */
    private fun withGoggles(action: (UsbDevice) -> Unit) {
        val device = goggles() ?: return
        if (usb().hasPermission(device)) {
            action(device)
        } else {
            pending = action
            val intent = Intent(ACTION_PERMISSION).setPackage(packageName)
            usb().requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, 0))
        }
    }

    private fun runNetworkTest(device: UsbDevice) {
        if (busy || player != null) return
        busy = true
        lastResult = "Essai du réseau en cours…\n"
        showUsb()
        Thread {
            val lines = StringBuilder()
            NetworkTest.run(usb(), device) { line ->
                Log.i(TAG, line)
                lines.append(line).append('\n')
                runOnUiThread {
                    lastResult = lines.toString()
                    showUsb(keep = false)
                }
            }
            runOnUiThread {
                busy = false
                lastResult = lines.toString()
                showUsb()
            }
        }.start()
    }

    private fun startLive(device: UsbDevice) {
        val target = surface ?: return
        if (busy || player != null) return
        lastResult = ""
        var mine: LivePlayer? = null
        renderer.blank()
        val live = LivePlayer(usb(), device, target, renderer) { line, showing ->
            runOnUiThread {
                if (player !== mine) return@runOnUiThread
                text.text = line
                liveShowing = showing
                refreshOverlay()
                if (mine?.isRunning == false) {
                    // Arrêt venu de l'USB : on garde la dernière ligne et on rend la main.
                    lastResult = line + "\n"
                    keep(line)
                    stopLive()
                }
            }
        }
        mine = live
        player = live
        liveShowing = false
        live.start()
        refreshOverlay()
    }

    private fun stopLive() {
        val live = player ?: return
        player = null
        liveShowing = false
        Thread { live.stop() }.start()
        showUsb()
    }

    private fun showOverlayForAWhile() {
        overlayUntil = SystemClock.elapsedRealtime() + OVERLAY_MS
        text.removeCallbacks(hideOverlay)
        text.postDelayed(hideOverlay, OVERLAY_MS + 50)
        refreshOverlay()
    }

    /** En direct avec une image propre : rien par-dessus, plein écran. Sinon : texte et boutons. */
    private fun refreshOverlay() {
        val open = panel.visibility == View.VISIBLE
        val clear = player != null && liveShowing && (open || SystemClock.elapsedRealtime() >= overlayUntil)
        // Panneau de réglages ouvert : on ne garde que lui et l'image.
        text.visibility = if (clear) View.GONE else View.VISIBLE
        refreshButtons()
        if (clear) {
            networkButton.visibility = View.GONE
            liveButton.visibility = View.GONE
            settingsButton.visibility = View.GONE
        }
        window.decorView.systemUiVisibility = if (player != null) {
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun refreshButtons() {
        val present = goggles() != null
        val live = player != null
        networkButton.visibility = if (present && !busy && !live && !wantLive && !decoderMode) View.VISIBLE else View.GONE
        liveButton.visibility = if ((present || live || wantLive) && !busy && !decoderMode) View.VISIBLE else View.GONE
        liveButton.text = if (wantLive) "Arrêter" else "Image en direct"
        settingsButton.visibility = if (!busy) View.VISIBLE else View.GONE
    }

    private fun showUsb(keep: Boolean = true) {
        refreshOverlay()
        if (player != null) return
        val devices = usb().deviceList.values.sortedBy { it.deviceName }
        val out = StringBuilder("Visor AX12\n")
        if (devices.isEmpty()) out.append("Aucun appareil USB branché sur la radio.\n")
        for (device in devices) {
            out.append(UsbReport.describe(device))
            if (UsbReport.isGoggles(device.vendorId, device.productId)) {
                out.append("  permission USB : ${if (usb().hasPermission(device)) "accordée" else "pas encore"}\n")
            }
        }
        if (wantLive) out.append("Direct demandé : reprise dès que le masque est rebranché.\n")
        if (lastResult.isNotEmpty()) out.append("--- dernier essai ---\n").append(lastResult)
        val report = out.toString()
        text.text = report
        if (keep) keep(report)
    }

    /** Le journal Android s'efface vite : chaque relevé va aussi dans un fichier. */
    private fun keep(report: String) {
        for (line in report.lines()) if (line.isNotBlank()) Log.i(TAG, line)
        try {
            val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
            File(getExternalFilesDir(null), "usb_report.txt").appendText("=== $stamp\n$report\n")
        } catch (e: java.io.IOException) {
            Log.w(TAG, "relevé non écrit", e)
        }
    }

    /** La puce graphique a (re)créé la surface où le décodeur écrit. */
    private fun onVideoSurface(created: Surface) {
        // Une surface recréée invalide tout ce qui écrivait dans l'ancienne.
        stopDecoderTest()
        if (player != null) stopLive()
        surface = created
        if (decoderMode) {
            val file = File(getExternalFilesDir(null), "visor.h265").takeIf { it.isFile && it.length() > 0 }
            val lowLatency = intent.getBooleanExtra("lowlatency", false)
            val render = intent.getBooleanExtra("render", true)
            decoderTest = DecoderTest(created, file, lowLatency, render) { line -> runOnUiThread { text.text = line } }
            decoderTest?.start()
            return
        }
        val device = goggles()
        if (wantLive && device != null && usb().hasPermission(device)) startLive(device)
    }

    private fun stopDecoderTest() {
        decoderTest?.shutdown()
        decoderTest?.join(2000)
        decoderTest = null
    }

    companion object {
        const val TAG = "VisorAX12"
        const val ACTION_PERMISSION = "fr.visorax12.USB_PERMISSION"
        const val OVERLAY_MS = 5000L
    }
}
