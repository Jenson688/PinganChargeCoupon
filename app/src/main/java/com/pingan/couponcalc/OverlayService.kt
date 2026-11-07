package com.pingan.couponcalc

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 悬浮窗前台服务：
 * - 圆形 LOGO 悬浮球（可拖动，单击展开/收起计算面板），叠加在其他应用（如平安好车主）上层
 * - 面板内管理优惠券（满 X − Y，本机保存）、自动/手动截屏识别当前分时价格
 * - 两列展示：满多少元可用 ｜ 券后单价（元/度），当前时段高亮
 */
class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "coupon_overlay"
        private const val NOTIF_ID = 1

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workThread: HandlerThread? = null
    private var workHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val capturing = AtomicBoolean(false)

    private val store by lazy { CouponStore(this) }
    private var periods: List<TimePeriod> = emptyList()
    private var ocrCurrentLabel: String? = null
    private var panelShown = false
    private var lastStatus = "就绪 · 打开面板将自动识别当前屏幕"

    private lateinit var statusText: TextView
    private lateinit var bannerText: TextView
    private lateinit var chipsRow: LinearLayout
    private lateinit var tableContainer: LinearLayout
    private var manageDialog: AlertDialog? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        workThread = HandlerThread("coupon-capture").also { it.start() }
        workHandler = Handler(workThread!!.looper)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val data: Intent? = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (resultCode != Int.MIN_VALUE && data != null) {
            initProjection(resultCode, data)
        }
        showBubble()
        isRunning = true
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            if (projection != null) {
                setupVirtualDisplay()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        stopProjection()
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        bubble = null
        panel?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        panel = null
        manageDialog?.dismiss()
        manageDialog = null
        workThread?.quitSafely()
        workThread = null
    }

    // ---------------------------------------------------------------- 前台通知

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "悬浮窗服务", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("充电优惠计算运行中")
            .setContentText("点击返回管理界面")
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentIntent(pi)
            .setOngoing(true)
        val notification: Notification = builder.build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // ---------------------------------------------------------------- 截屏与识别

    private fun initProjection(resultCode: Int, data: Intent) {
        stopProjection()
        try {
            val manager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = manager.getMediaProjection(resultCode, data)
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        stopProjection()
                        updateStatus("屏幕录制已停止：面板可看，识别需重新授权启动")
                    }
                }
            }, mainHandler)
            setupVirtualDisplay()
            updateStatus("屏幕捕获就绪")
        } catch (e: Exception) {
            updateStatus("屏幕授权失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun setupVirtualDisplay() {
        val mp = projection ?: return
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        teardownDisplay()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "coupon-capture", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, workHandler
        )
    }

    private fun teardownDisplay() {
        try { virtualDisplay?.release() } catch (e: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (e: Exception) { }
        imageReader = null
    }

    private fun stopProjection() {
        teardownDisplay()
        try { projection?.stop() } catch (e: Exception) { }
        projection = null
    }

    private fun requestCapture() {
        if (!capturing.compareAndSet(false, true)) {
            updateStatus("正在识别中，请稍候…")
            return
        }
        updateStatus("正在识别当前屏幕…")
        panel?.visibility = View.INVISIBLE
        mainHandler.postDelayed({ grabFrame() }, 320)
    }

    private fun grabFrame() {
        val reader = imageReader
        if (projection == null || reader == null) {
            updateStatus("屏幕捕获未就绪：请回到本应用点「启动悬浮窗」重新授权")
            finishCapture()
            return
        }
        val img = try { reader.acquireLatestImage() } catch (e: Exception) { null }
        if (img == null) {
            mainHandler.postDelayed({
                val again = try { imageReader?.acquireLatestImage() } catch (e: Exception) { null }
                if (again == null) {
                    updateStatus("未取到屏幕画面，请稍后再试一次")
                    finishCapture()
                } else {
                    runOcr(again)
                }
            }, 420)
        } else {
            runOcr(img)
        }
    }

    private fun runOcr(image: Image) {
        val bitmap = try {
            imageToBitmap(image)
        } catch (e: Exception) {
            null
        } finally {
            try { image.close() } catch (e: Exception) { }
        }
        if (bitmap == null) {
            updateStatus("屏幕画面转换失败")
            finishCapture()
            return
        }
        val input = InputImage.fromBitmap(bitmap, 0)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(input)
            .addOnSuccessListener { text ->
                val parsed = OcrParser.parse(text)
                if (parsed == null) {
                    updateStatus("未识别到分时价格：请停留在「价格详情」页后再试")
                } else {
                    periods = parsed.periods
                    ocrCurrentLabel = parsed.currentLabel
                    updateStatus("识别成功：${parsed.periods.size} 个时段 · ${Calc.nowHmString()}")
                    renderPanel()
                }
                recognizer.close()
                finishCapture()
            }
            .addOnFailureListener { e ->
                updateStatus("识别失败：${e.message ?: e.javaClass.simpleName}")
                recognizer.close()
                finishCapture()
            }
    }

    private fun finishCapture() {
        mainHandler.post {
            panel?.visibility = if (panelShown) View.VISIBLE else View.GONE
            capturing.set(false)
        }
    }

    private fun imageToBitmap(image: Image): android.graphics.Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val rawWidth = image.width + rowPadding / pixelStride
        val raw = android.graphics.Bitmap.createBitmap(
            rawWidth, image.height, android.graphics.Bitmap.Config.ARGB_8888
        )
        raw.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) raw
        else android.graphics.Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
    }

    // ---------------------------------------------------------------- 悬浮球

    private fun showBubble() {
        if (bubble != null) return
        if (!Settings.canDrawOverlays(this)) {
            updateStatus("缺少「显示在其他应用上层」权限")
            stopSelf()
            return
        }
        val frame = FrameLayout(this)
        val bg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFFF8A3D.toInt(), 0xFFF25C26.toInt())
        )
        bg.shape = GradientDrawable.OVAL
        bg.setStroke(dp(2), 0xFFFFFFFF.toInt())
        frame.background = bg
        frame.elevation = dp(6).toFloat()
        val icon = ImageView(this)
        icon.setImageResource(R.drawable.ic_bolt)
        icon.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        frame.addView(icon)

        val sp = getSharedPreferences("overlay_ui", Context.MODE_PRIVATE)
        val params = WindowManager.LayoutParams(
            dp(52), dp(52),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // NOT_FOCUSABLE：不抢输入焦点，否则前台应用无法获焦 —— 输入法弹不出、全面屏手势失效
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = sp.getInt("bx", dp(12))
        params.y = sp.getInt("by", dp(220))
        bubbleParams = params
        attachDrag(frame, params, "bx", "by") { togglePanel() }
        try {
            wm.addView(frame, params)
            bubble = frame
        } catch (e: Exception) {
            updateStatus("悬浮球添加失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 通用拖动 + 单击：拖动超过 10px 判定为移动，否则视为点击。
     * [saveX]/[saveY] 非空时把窗口坐标存入 SP。
     */
    private fun attachDrag(
        v: View,
        params: WindowManager.LayoutParams,
        saveX: String?,
        saveY: String?,
        onClick: (() -> Unit)? = null
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && (Math.abs(dx) > 10 || Math.abs(dy) > 10)) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        try { wm.updateViewLayout(view.rootView, params) } catch (e: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (saveX != null && saveY != null) {
                        getSharedPreferences("overlay_ui", Context.MODE_PRIVATE)
                            .edit()
                            .putInt(saveX, params.x)
                            .putInt(saveY, params.y)
                            .apply()
                    }
                    if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) onClick?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    // ---------------------------------------------------------------- 计算面板

    private fun togglePanel() {
        if (panel == null) buildPanel()
        panelShown = !panelShown
        panel?.visibility = if (panelShown) View.VISIBLE else View.GONE
        if (panelShown) {
            renderPanel()
            // 面板后加入窗口栈会盖住悬浮球：重新挂一次悬浮球保证它始终在最上层
            bringBubbleToFront()
            // 面板与悬浮球重叠时把悬浮球挪到面板下方，避免界面挡住球
            moveBubbleBelowPanelIfNeeded()
            // 每次展开面板都重新识别当前屏幕，拿到最新优惠信息
            requestCapture()
        }
    }

    /** 把悬浮球重新挂到窗口栈顶，保证面板展开时悬浮球仍在最上层 */
    private fun bringBubbleToFront() {
        val b = bubble ?: return
        val bp = bubbleParams ?: return
        try {
            wm.removeView(b)
            wm.addView(b, bp)
        } catch (e: Exception) { }
    }

    /** 面板展开后，若悬浮球落在面板纵向范围内，把它移到面板下方 */
    private fun moveBubbleBelowPanelIfNeeded() {
        val b = bubble ?: return
        val p = panel ?: return
        val bp = bubbleParams ?: return
        p.post {
            val panelH = p.height
            if (panelH <= 0) return@post
            val screenH = resources.displayMetrics.heightPixels
            val panelTop = p.y.toInt()
            val panelBottom = panelTop + panelH
            val size = dp(52)
            val overlapY = bp.y + size > panelTop && bp.y < panelBottom
            if (!overlapY) return@post
            bp.y = (panelBottom + dp(10)).coerceAtMost(screenH - size - dp(10))
            try { wm.updateViewLayout(b, bp) } catch (e: Exception) { }
            getSharedPreferences("overlay_ui", Context.MODE_PRIVATE)
                .edit().putInt("bx", bp.x).putInt("by", bp.y).apply()
        }
    }

    private fun buildPanel() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.cornerRadius = dp(14).toFloat()
        bg.setColor(0xFFFFFFFF.toInt())
        root.background = bg
        root.setPadding(dp(14), dp(12), dp(14), dp(12))
        root.elevation = dp(10).toFloat()

        // 标题行（兼作拖动把手）
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(2), 0, dp(2), dp(4))
        val title = TextView(this)
        title.text = "⚡ 充电优惠计算"
        title.textSize = 16f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(0xFF222222.toInt())
        val titleLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        title.layoutParams = titleLp
        header.addView(title)
        header.addView(textButton("⟳ 识别") { requestCapture() })
        header.addView(textButton("— 收起") { togglePanel() })
        root.addView(header)

        // 状态行
        statusText = TextView(this)
        statusText.textSize = 11f
        statusText.setTextColor(0xFF888888.toInt())
        statusText.text = "状态：$lastStatus"
        root.addView(statusText)

        // 当前时段横幅
        bannerText = TextView(this)
        bannerText.textSize = 12f
        bannerText.setTextColor(0xFFB25000.toInt())
        bannerText.setPadding(dp(8), dp(6), dp(8), dp(6))
        val bannerBg = GradientDrawable()
        bannerBg.cornerRadius = dp(8).toFloat()
        bannerBg.setColor(0xFFFFF3E8.toInt())
        bannerText.background = bannerBg
        val bannerLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        bannerLp.topMargin = dp(6)
        bannerText.layoutParams = bannerLp
        root.addView(bannerText)

        // 优惠券行
        val couponRow = LinearLayout(this)
        couponRow.orientation = LinearLayout.HORIZONTAL
        couponRow.gravity = Gravity.CENTER_VERTICAL
        couponRow.setPadding(0, dp(8), 0, dp(4))
        val label = TextView(this)
        label.text = "优惠券"
        label.textSize = 12f
        label.setTextColor(0xFF666666.toInt())
        val labelLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        labelLp.rightMargin = dp(6)
        label.layoutParams = labelLp
        couponRow.addView(label)
        val chipsScroll = HorizontalScrollView(this)
        chipsScroll.isHorizontalScrollBarEnabled = false
        chipsScroll.setHorizontalScrollBarEnabled(false)
        val chipsLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        chipsScroll.layoutParams = chipsLp
        chipsRow = LinearLayout(this)
        chipsRow.orientation = LinearLayout.HORIZONTAL
        chipsScroll.addView(
            chipsRow,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        couponRow.addView(chipsScroll)
        couponRow.addView(textButton("＋ 新增") { showAddCouponDialog() })
        couponRow.addView(textButton("管理") { showManageDialog() })
        root.addView(couponRow)

        // 表头
        val tableHead = LinearLayout(this)
        tableHead.orientation = LinearLayout.HORIZONTAL
        tableHead.setPadding(dp(6), dp(6), dp(6), dp(5))
        val headBg = GradientDrawable()
        headBg.setColor(0xFFF5F5F5.toInt())
        headBg.cornerRadius = dp(6).toFloat()
        tableHead.background = headBg
        tableHead.addView(headCell("时段", 0.34f, Gravity.START))
        tableHead.addView(headCell("满 X 元可用", 0.26f, Gravity.CENTER))
        tableHead.addView(headCell("券后 元/度", 0.22f, Gravity.END))
        tableHead.addView(headCell("充电度数", 0.18f, Gravity.END))
        root.addView(tableHead)

        // 表体（可滚动）
        val tableScroll = ScrollView(this)
        tableScroll.isVerticalScrollBarEnabled = false
        val tableLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.42f).toInt()
        )
        tableLp.topMargin = dp(2)
        tableScroll.layoutParams = tableLp
        tableContainer = LinearLayout(this)
        tableContainer.orientation = LinearLayout.VERTICAL
        tableScroll.addView(
            tableContainer,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        root.addView(tableScroll)

        // 公式脚注
        val foot = TextView(this)
        foot.text = "门槛=(满÷全天最高价)×时段价；券后=时段价−减×全天最高价÷满"
        foot.textSize = 10f
        foot.setTextColor(0xFF999999.toInt())
        foot.setPadding(dp(2), dp(6), dp(2), 0)
        root.addView(foot)

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 同悬浮球：非聚焦窗口，面板内按钮/芯片靠触摸事件正常工作；编辑优惠券用独立可聚焦对话框
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = dp(48)
        attachDrag(header, params, null, null, null)
        try {
            wm.addView(root, params)
            panel = root
        } catch (e: Exception) {
            updateStatus("面板添加失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun renderPanel() {
        if (panel == null) return
        statusText.text = "状态：$lastStatus"
        val coupons = store.load()
        val active = coupons.firstOrNull { it.id == store.activeId() }
            ?: coupons.firstOrNull()

        // 优惠券 chips
        chipsRow.removeAllViews()
        if (coupons.isEmpty()) {
            chipsRow.addView(smallHint("暂无券，点「＋ 新增」添加（如 满20-10）"))
        } else {
            coupons.forEach { c ->
                val chip = TextView(this)
                chip.text = c.name
                chip.textSize = 12f
                chip.setPadding(dp(12), dp(5), dp(12), dp(5))
                val cgd = GradientDrawable()
                cgd.cornerRadius = dp(14).toFloat()
                if (active != null && c.id == active.id) {
                    cgd.setColor(0xFFF25C26.toInt())
                    chip.setTextColor(0xFFFFFFFF.toInt())
                    chip.typeface = Typeface.DEFAULT_BOLD
                } else {
                    cgd.setColor(0xFFF2F2F2.toInt())
                    chip.setTextColor(0xFF444444.toInt())
                }
                chip.background = cgd
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.rightMargin = dp(6)
                chip.layoutParams = lp
                chip.setOnClickListener {
                    store.setActive(c.id)
                    renderPanel()
                }
                chipsRow.addView(chip)
            }
        }

        if (periods.isEmpty()) {
            bannerText.visibility = View.GONE
            tableContainer.removeAllViews()
            tableContainer.addView(
                emptyHint("暂无识别数据 · 请停留在好车主「价格详情」页，点右上「⟳ 识别」")
            )
            return
        }
        bannerText.visibility = View.VISIBLE
        if (active == null) {
            bannerText.text = "请先添加或选择优惠券"
            tableContainer.removeAllViews()
            tableContainer.addView(emptyHint("添加优惠券后即可看到两列折算结果"))
            return
        }

        val pmax = Calc.pmax(periods)
        val current = ocrCurrentLabel?.let { l -> periods.firstOrNull { it.label == l } }
            ?: Calc.currentPeriod(periods, Calc.nowMinuteOfDay())
            ?: periods.first()
        val t = Calc.threshold(active, pmax, current.price)
        val e = Calc.effectivePrice(active, pmax, current.price)
        val eText = if (e < 0) "0.0000（券额超该时段电费）" else Calc.fmt(e, 4)
        val kwh = Calc.couponKwh(active, pmax)
        bannerText.text =
            "当前 ${current.label} · 原价 ${Calc.fmt(current.price, 4)} 元/度\n" +
                "「${active.name}」→ 充约 ${Calc.fmt(kwh, 2)} 度（表显 ${Calc.fmt(t, 2)} 元），券后 $eText 元/度"
        renderTable(active, pmax, current)
    }

    private fun renderTable(coupon: Coupon, pmax: Double, current: TimePeriod) {
        tableContainer.removeAllViews()
        val kwh = Calc.couponKwh(coupon, pmax)
        periods.forEach { p ->
            val isCur = p.label == current.label
            val t = Calc.threshold(coupon, pmax, p.price)
            val e = Calc.effectivePrice(coupon, pmax, p.price)

            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(6), dp(7), dp(6), dp(7))
            if (isCur) {
                val rgd = GradientDrawable()
                rgd.setColor(0xFFFFF1E6.toInt())
                rgd.cornerRadius = dp(6).toFloat()
                row.background = rgd
            }

            val col1 = LinearLayout(this)
            col1.orientation = LinearLayout.VERTICAL
            col1.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.34f)
            val p1 = TextView(this)
            p1.text = (if (isCur) "▸ " else "") + p.label
            p1.textSize = 12f
            p1.setTextColor(if (isCur) 0xFFF25C26.toInt() else 0xFF333333.toInt())
            if (isCur) p1.typeface = Typeface.DEFAULT_BOLD
            col1.addView(p1)
            val p2 = TextView(this)
            p2.text = if (isCur) "当前 · 原价 ${Calc.fmt(p.price, 4)}" else "原价 ${Calc.fmt(p.price, 4)}"
            p2.textSize = 9f
            p2.setTextColor(0xFF999999.toInt())
            col1.addView(p2)
            row.addView(col1)

            val col2 = TextView(this)
            col2.text = "满 ${Calc.fmt(t, 2)} 可用"
            col2.textSize = 11f
            col2.setTextColor(0xFF333333.toInt())
            col2.gravity = Gravity.CENTER
            col2.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.26f)
            row.addView(col2)

            val col3 = TextView(this)
            col3.text = if (e < 0) "0.0000" else Calc.fmt(e, 4)
            col3.textSize = 14f
            col3.typeface = Typeface.DEFAULT_BOLD
            col3.setTextColor(0xFFF25C26.toInt())
            col3.gravity = Gravity.END
            col3.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.22f)
            row.addView(col3)

            val col4 = TextView(this)
            col4.text = "≈${Calc.fmt(kwh, 2)}"
            col4.textSize = 12f
            col4.setTextColor(0xFF333333.toInt())
            col4.gravity = Gravity.END
            col4.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.18f)
            row.addView(col4)

            tableContainer.addView(row)
        }
    }

    // ---------------------------------------------------------------- 优惠券管理

    private fun showAddCouponDialog() {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(22), dp(12), dp(22), 0)
        val etFull = EditText(this)
        etFull.hint = "满多少元，如 20"
        etFull.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val etOff = EditText(this)
        etOff.hint = "减多少元，如 10"
        etOff.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        wrap.addView(etFull)
        wrap.addView(etOff)

        val dialog = AlertDialog.Builder(this)
            .setTitle("新增优惠券（满减）")
            .setView(wrap)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val f = etFull.text.toString().toDoubleOrNull()
            val o = etOff.text.toString().toDoubleOrNull()
            when {
                f == null || f <= 0.0 -> etFull.error = "请输入有效的满减门槛"
                o == null || o <= 0.0 -> etOff.error = "请输入有效的优惠金额"
                o >= f -> etOff.error = "优惠金额需小于满减门槛"
                else -> {
                    val list = store.load().toMutableList()
                    val c = Coupon("c" + System.currentTimeMillis(), f, o)
                    list.add(c)
                    store.save(list)
                    store.setActive(c.id)
                    renderPanel()
                    if (manageDialog?.isShowing == true) {
                        manageDialog?.dismiss()
                        showManageDialog()
                    }
                    dialog.dismiss()
                }
            }
        }
    }

    private fun showManageDialog() {
        val coupons = store.load()
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(22), dp(12), dp(22), 0)
        if (coupons.isEmpty()) {
            val empty = TextView(this)
            empty.text = "还没有优惠券，点下方「＋ 新增」添加"
            empty.textSize = 13f
            empty.setPadding(0, dp(4), 0, dp(4))
            wrap.addView(empty)
        }
        coupons.forEach { c ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(6), 0, dp(6))
            val name = TextView(this)
            name.text = "${c.name}（满 ${Calc.fmt(c.full, 0)} − ${Calc.fmt(c.off, 0)}）"
            name.textSize = 14f
            name.setTextColor(0xFF333333.toInt())
            name.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(name)
            val del = Button(this)
            del.text = "删除"
            del.textSize = 12f
            del.setOnClickListener {
                val remain = store.load().filterNot { it.id == c.id }
                store.save(remain)
                renderPanel()
                manageDialog?.dismiss()
                showManageDialog()
            }
            row.addView(del)
            wrap.addView(row)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("管理优惠券")
            .setView(wrap)
            .setPositiveButton("关闭", null)
            .setNeutralButton("＋ 新增") { _, _ -> showAddCouponDialog() }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.show()
        manageDialog = dialog
    }

    // ---------------------------------------------------------------- 小工具

    private fun updateStatus(msg: String) {
        lastStatus = msg
        mainHandler.post {
            if (this::statusText.isInitialized) {
                statusText.text = "状态：$msg"
            }
        }
    }

    private fun textButton(text: String, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(0xFFF25C26.toInt())
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(10), dp(4), dp(10), dp(4))
        val bgd = GradientDrawable()
        bgd.cornerRadius = dp(14).toFloat()
        bgd.setColor(0xFFFFF1E6.toInt())
        tv.background = bgd
        tv.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.leftMargin = dp(6)
        tv.layoutParams = lp
        return tv
    }

    private fun headCell(text: String, weight: Float, gravity: Int): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 11f
        tv.setTextColor(0xFF666666.toInt())
        tv.gravity = gravity
        tv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
        return tv
    }

    private fun emptyHint(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 12f
        tv.setTextColor(0xFF999999.toInt())
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(4), dp(14), dp(4), dp(14))
        return tv
    }

    private fun smallHint(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 11f
        tv.setTextColor(0xFF999999.toInt())
        tv.setPadding(dp(4), dp(4), dp(4), dp(4))
        return tv
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
        ).toInt()
}
