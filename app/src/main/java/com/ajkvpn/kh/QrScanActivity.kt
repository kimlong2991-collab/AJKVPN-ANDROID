package com.ajkvpn.kh

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.ajkvpn.kh.ui.Themes
import com.ajkvpn.kh.ui.Ui
import com.ajkvpn.kh.ui.UiScale
import com.ajkvpn.kh.ui.dp
import com.ajkvpn.kh.ui.dpi
import com.google.zxing.BarcodeFormat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size

/** Full screen QR scanner. Returns the text of the code in [EXTRA_TEXT]; it never imports anything by itself. */
class QrScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TEXT = "qr_text"
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(UiScale.wrap(base))      // same compact size on every display size / font size
    }

    private lateinit var camera: BarcodeView
    private lateinit var frame: ScanFrame
    private lateinit var hint: TextView
    private lateinit var torchBtn: View
    private lateinit var torchLabel: TextView
    private lateinit var settingsBtn: TextView
    private var torch = false
    private var done = false
    private var reading = false        // a picked picture is being decoded

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else noCamera(L10n.t("Camera permission is off.\nYou can still choose a QR image."), true)
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) readImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.init(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        build()
        if (!hasCamera()) askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun build() {
        val p = Themes.current
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        camera = BarcodeView(this)
        camera.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
        camera.addStateListener(object : CameraPreview.StateListener {
            override fun previewSized() {}
            override fun previewStarted() {}
            override fun previewStopped() {}
            override fun cameraClosed() {}
            override fun cameraError(error: Exception) {
                noCamera(L10n.t("The camera could not be opened.\nChoose a QR image instead."), false)
            }
        })
        root.addView(camera, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        frame = ScanFrame(this, p.a, p.b)
        root.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // the decoder looks only inside the drawn square
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val side = frame.side().toInt()
            if (side > 0 && camera.framingRectSize?.width != side) camera.framingRectSize = Size(side, side)
        }

        // top bar: back + title
        val top = LinearLayout(this)
        top.gravity = Gravity.CENTER_VERTICAL
        val back = TextView(this).apply {
            text = "✕"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = Ui.ripple(Ui.alpha(Color.WHITE, .25f), dp(22), Ui.oval(Ui.alpha(Color.BLACK, .45f)))
            contentDescription = "Close"
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        top.addView(back, LinearLayout.LayoutParams(dpi(44), dpi(44)))
        top.addView(TextView(this).apply {
            text = "Scan QR code"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dpi(14) })
        root.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // bottom: hint + round buttons
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.VERTICAL
        bottom.gravity = Gravity.CENTER_HORIZONTAL
        hint = TextView(this).apply {
            text = L10n.t("Put the QR code inside the square")
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setShadowLayer(8f, 0f, 1f, Color.BLACK)
        }
        bottom.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        settingsBtn = TextView(this).apply {
            text = "Open app settings"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dpi(18), dpi(10), dpi(18), dpi(10))
            background = Ui.ripple(Ui.alpha(Color.WHITE, .25f), dp(14), Ui.grad(p.a, p.b, dp(14)))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
        bottom.addView(settingsBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dpi(12) })

        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER
        fun round(icon: Int, label: String, action: () -> Unit): Pair<LinearLayout, TextView> {
            val col = LinearLayout(this)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            val circle = FrameLayout(this)
            circle.background = Ui.ripple(Ui.alpha(Color.WHITE, .25f), dp(32), Ui.oval(Ui.alpha(Color.WHITE, .16f)))
            circle.addView(ImageView(this).apply { setImageResource(icon) }, FrameLayout.LayoutParams(dpi(28), dpi(28), Gravity.CENTER))
            circle.isClickable = true
            circle.isFocusable = true
            circle.contentDescription = label
            circle.setOnClickListener { action() }
            col.addView(circle, LinearLayout.LayoutParams(dpi(64), dpi(64)))
            val tv = TextView(this).apply { text = label; textSize = 12.5f; setTextColor(Color.WHITE) }
            col.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpi(6) })
            return col to tv
        }
        val gallery = round(R.drawable.ic_image, "Choose image") { pickImage.launch("image/*") }
        val light = round(R.drawable.ic_bolt, "Light") {
            torch = !torch
            camera.setTorch(torch)
            torchLabel.text = L10n.t(if (torch) "Light on" else "Light")
        }
        torchBtn = light.first
        torchLabel = light.second
        torchBtn.visibility = if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) View.VISIBLE else View.GONE
        row.addView(gallery.first, LinearLayout.LayoutParams(dpi(120), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(torchBtn, LinearLayout.LayoutParams(dpi(120), ViewGroup.LayoutParams.WRAP_CONTENT))
        bottom.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dpi(22) })
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
        L10n.views(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            top.setPadding(dpi(16), sb.top + dpi(12), dpi(16), 0)
            bottom.setPadding(dpi(24), 0, dpi(24), sb.bottom + dpi(28))
            insets
        }
    }

    private fun startCamera() {
        settingsBtn.visibility = View.GONE
        hint.text = L10n.t("Put the QR code inside the square")
        frame.run(true)
        camera.resume()
        camera.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult) {
                val text = result.text
                if (!text.isNullOrBlank()) deliver(text)
            }
            override fun possibleResultPoints(resultPoints: List<ResultPoint>) {}
        })
    }

    private fun noCamera(message: String, settings: Boolean) {
        hint.text = message
        settingsBtn.visibility = if (settings) View.VISIBLE else View.GONE
        torchBtn.visibility = View.GONE
        frame.run(false)
    }

    private fun readImage(uri: Uri) {
        reading = true
        hint.text = L10n.t("Reading image…")
        Store.io.execute {
            val text = QrImage.decode(applicationContext, uri)
            runOnUiThread {
                reading = false
                if (isDestroyed || done) return@runOnUiThread
                if (text != null) deliver(text) else hint.text = L10n.t("No QR code found in that image")
            }
        }
    }

    private fun deliver(text: String) {
        if (done) return
        done = true
        frame.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!hasCamera() || done) return
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) torchBtn.visibility = View.VISIBLE
        startCamera()
        if (reading) hint.text = L10n.t("Reading image…")
    }

    override fun onPause() {
        torch = false
        torchLabel.text = L10n.t("Light")
        frame.run(false)
        camera.pause()
        super.onPause()
    }
}

/** Dark surround with a rounded square window, theme coloured corners and a moving scan line. */
private class ScanFrame(ctx: Context, private val a: Int, private val bColor: Int) : View(ctx) {
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(5)
        strokeCap = Paint.Cap.ROUND
        color = a
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val box = RectF()
    private var pos = 0f
    private var anim: ValueAnimator? = null

    fun side(): Float = minOf(width * 0.72f, height * 0.5f, context.dp(300))

    fun run(on: Boolean) {
        anim?.cancel()
        anim = null
        if (on) anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val s = side()
        val l = (width - s) / 2f
        val t = (height - s) / 2f
        box.set(l, t, l + s, t + s)
        val r = context.dp(24)

        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        path.addRoundRect(box, r, r, Path.Direction.CW)
        c.drawPath(path, shade)

        // four corners
        val len = context.dp(34)
        val d = r * 2
        path.reset()
        path.fillType = Path.FillType.WINDING
        path.moveTo(box.left, box.top + len); path.lineTo(box.left, box.top + r)
        path.arcTo(RectF(box.left, box.top, box.left + d, box.top + d), 180f, 90f); path.lineTo(box.left + len, box.top)
        path.moveTo(box.right - len, box.top); path.lineTo(box.right - r, box.top)
        path.arcTo(RectF(box.right - d, box.top, box.right, box.top + d), 270f, 90f); path.lineTo(box.right, box.top + len)
        path.moveTo(box.right, box.bottom - len); path.lineTo(box.right, box.bottom - r)
        path.arcTo(RectF(box.right - d, box.bottom - d, box.right, box.bottom), 0f, 90f); path.lineTo(box.right - len, box.bottom)
        path.moveTo(box.left + len, box.bottom); path.lineTo(box.left + r, box.bottom)
        path.arcTo(RectF(box.left, box.bottom - d, box.left + d, box.bottom), 90f, 90f); path.lineTo(box.left, box.bottom - len)
        c.drawPath(path, corner)

        if (anim != null) {
            val pad = context.dp(16)
            val y = box.top + pad + (box.height() - pad * 2) * pos
            line.shader = LinearGradient(box.left, y, box.right, y, intArrayOf(Color.TRANSPARENT, bColor, Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
            c.drawRect(box.left + pad, y - context.dp(1.5f), box.right - pad, y + context.dp(1.5f), line)
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }
}
