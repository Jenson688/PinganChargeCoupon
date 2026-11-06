package com.pingan.couponcalc

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 主界面：权限引导（悬浮窗/屏幕录制/通知）、启动与停止悬浮窗、优惠券管理、使用说明与公式。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_NOTIF = 1002
    }

    private val store by lazy { CouponStore(this) }
    private val mediaProjectionManager: MediaProjectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private lateinit var permStatus: TextView
    private lateinit var couponsBox: LinearLayout
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                // 通知权限延后到录屏授权成功后再请求，避免两个系统对话框叠在一起
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                }
                val svc = Intent(this, OverlayService::class.java)
                    .putExtra(OverlayService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(OverlayService.EXTRA_DATA, data)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc)
                else startService(svc)
                Toast.makeText(this, "悬浮球已启动，去好车主「价格详情」页试试", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "未授权屏幕录制，无法自动识别价格", Toast.LENGTH_LONG).show()
            }
            refreshState()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 通知权限仅影响前台通知可见性，不阻塞主流程
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(20), dp(28), dp(20), dp(28))
        scroll.addView(
            root,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        val title = TextView(this)
        title.text = "⚡ 充电优惠计算"
        title.textSize = 22f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(0xFF222222.toInt())
        root.addView(title)

        val subtitle = TextView(this)
        subtitle.text = "配合「平安好车主」使用：悬浮球叠加在好车主上方，自动识别价格详情，按满减券折算每度实际电价。"
        subtitle.textSize = 13f
        subtitle.setTextColor(0xFF777777.toInt())
        subtitle.setPadding(0, dp(6), 0, dp(2))
        root.addView(subtitle)

        // 权限卡
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(14), dp(12), dp(14), dp(12))
        val cardBg = GradientDrawable()
        cardBg.cornerRadius = dp(12).toFloat()
        cardBg.setColor(0xFFF7F7F7.toInt())
        card.background = cardBg
        val cardLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        cardLp.topMargin = dp(14)
        card.layoutParams = cardLp

        permStatus = TextView(this)
        permStatus.textSize = 13f
        permStatus.setTextColor(0xFF444444.toInt())
        card.addView(permStatus)

        val permNote = TextView(this)
        permNote.text =
            "① 首次使用需授予「显示在其他应用上层」；\n② 每次启动悬浮窗需授权一次屏幕录制（用于本地截屏识别，画面不上传）；\n③ Android 13+ 可能询问通知权限（用于前台常驻提示）。"
        permNote.textSize = 11f
        permNote.setTextColor(0xFF999999.toInt())
        permNote.setPadding(0, dp(6), 0, 0)
        card.addView(permNote)
        root.addView(card)

        btnStart = Button(this)
        btnStart.text = "启动悬浮窗"
        btnStart.textSize = 16f
        btnStart.setTextColor(0xFFFFFFFF.toInt())
        btnStart.isAllCaps = false
        btnStart.background = rounded(0xFFF25C26.toInt(), dp(24).toFloat())
        val startLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
        )
        startLp.topMargin = dp(16)
        btnStart.layoutParams = startLp
        btnStart.setOnClickListener { onStartClicked() }
        root.addView(btnStart)

        btnStop = Button(this)
        btnStop.text = "停止悬浮窗"
        btnStop.textSize = 14f
        btnStop.setTextColor(0xFF666666.toInt())
        btnStop.isAllCaps = false
        btnStop.background = rounded(0xFFEEEEEE.toInt(), dp(24).toFloat())
        val stopLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
        )
        stopLp.topMargin = dp(8)
        btnStop.layoutParams = stopLp
        btnStop.setOnClickListener {
            stopService(Intent(this, OverlayService::class.java))
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
            refreshState()
        }
        root.addView(btnStop)

        // 我的优惠券
        root.addView(sectionTitle("我的优惠券"))
        couponsBox = LinearLayout(this)
        couponsBox.orientation = LinearLayout.VERTICAL
        root.addView(couponsBox)
        val addBtn = Button(this)
        addBtn.text = "＋ 新增优惠券"
        addBtn.isAllCaps = false
        addBtn.setTextColor(0xFFF25C26.toInt())
        addBtn.background = rounded(0xFFFFF1E6.toInt(), dp(20).toFloat())
        val addLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
        )
        addLp.topMargin = dp(8)
        addBtn.layoutParams = addLp
        addBtn.setOnClickListener { showAddCouponDialog() }
        root.addView(addBtn)

        root.addView(sectionTitle("使用步骤"))
        root.addView(bodyText(
            "1. 打开「平安好车主」充电站的「价格详情」页\n" +
                "2. 点开本 APP 的悬浮球 → 自动识别当前分时价格\n" +
                "3. 选择 / 新增优惠券（满 X − Y）\n" +
                "4. 面板两列展示：满多少元可用 ｜ 券后多少元/度，当前时段高亮"
        ))

        root.addView(sectionTitle("折算公式"))
        root.addView(bodyText(
            "全天最高价 = 识别到的分时价格最大值\n" +
                "第一列 门槛 = (满 ÷ 全天最高价) × 当前时段价\n" +
                "第二列 券后单价 = 当前时段价 − 减 × 全天最高价 ÷ 满\n\n" +
                "例：满20-10，最高价 1.0026，时段价 0.8061：\n" +
                "门槛 = 20 ÷ 1.0026 × 0.8061 ≈ 16.08 元\n" +
                "券后 = 0.8061 − 10 × 1.0026 ÷ 20 = 0.3048 元/度"
        ))

        root.addView(sectionTitle("合规说明"))
        root.addView(bodyText(
            "本工具仅读取你本人屏幕上公开展示的价格信息，识别在本机完成、不上传；" +
                "不登录任何账号、不收集任何凭证、不绕过任何平台风控。"
        ))

        return scroll
    }

    private fun refreshState() {
        val overlayOk = Settings.canDrawOverlays(this)
        permStatus.text = if (overlayOk) "✅ 悬浮窗权限已授予" else "⚠️ 悬浮窗权限未授予"
        permStatus.setTextColor(if (overlayOk) 0xFF2E8B57.toInt() else 0xFFD97706.toInt())
        btnStop.visibility = if (OverlayService.isRunning) View.VISIBLE else View.GONE
        btnStart.text =
            if (OverlayService.isRunning) "悬浮窗运行中 · 重新授权并重启" else "启动悬浮窗"
        rebuildCoupons()
    }

    private fun rebuildCoupons() {
        couponsBox.removeAllViews()
        val coupons = store.load()
        if (coupons.isEmpty()) {
            val empty = TextView(this)
            empty.text = "暂无优惠券，点下方按钮添加（如 满20-10）"
            empty.textSize = 12f
            empty.setTextColor(0xFF999999.toInt())
            empty.setPadding(dp(4), dp(8), dp(4), dp(8))
            couponsBox.addView(empty)
            return
        }
        coupons.forEach { c ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(4), dp(8), dp(4), dp(8))

            val mark = if (c.id == store.activeId()) "● " else ""
            val name = TextView(this)
            name.text = "$mark${c.name}（满 ${Calc.fmt(c.full, 0)} 减 ${Calc.fmt(c.off, 0)}）"
            name.textSize = 14f
            name.setTextColor(0xFF333333.toInt())
            name.layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(name)

            val setDefault = TextView(this)
            setDefault.text = "设为默认"
            setDefault.textSize = 12f
            setDefault.setTextColor(0xFFF25C26.toInt())
            setDefault.setPadding(dp(10), dp(6), dp(10), dp(6))
            setDefault.setOnClickListener {
                store.setActive(c.id)
                refreshState()
            }
            row.addView(setDefault)

            val del = TextView(this)
            del.text = "删除"
            del.textSize = 12f
            del.setTextColor(0xFFCC3311.toInt())
            del.setPadding(dp(10), dp(6), dp(4), dp(6))
            del.setOnClickListener {
                val remain = store.load().filterNot { it.id == c.id }
                store.save(remain)
                refreshState()
            }
            row.addView(del)

            couponsBox.addView(row)
        }
    }

    // ---------------------------------------------------------------- 动作

    private fun onStartClicked() {
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("需要悬浮窗权限")
                .setMessage("请在系统设置中允许本应用「显示在其他应用上层」，返回后继续。")
                .setPositiveButton("去授权") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        Toast.makeText(this, "请手动到系统设置开启悬浮窗权限", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        try {
            startActivityForResult(mediaProjectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (e: Exception) {
            Toast.makeText(this, "无法发起屏幕录制授权：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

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
                    refreshState()
                    Toast.makeText(this, "已保存 ${c.name}", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private fun sectionTitle(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 15f
        tv.typeface = Typeface.DEFAULT_BOLD
        tv.setTextColor(0xFF333333.toInt())
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(22)
        lp.bottomMargin = dp(4)
        tv.layoutParams = lp
        return tv
    }

    private fun bodyText(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(0xFF666666.toInt())
        tv.setLineSpacing(0f, 1.25f)
        return tv
    }

    private fun rounded(color: Int, radiusPx: Float): GradientDrawable {
        val gd = GradientDrawable()
        gd.setColor(color)
        gd.cornerRadius = radiusPx
        return gd
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
        ).toInt()
}
