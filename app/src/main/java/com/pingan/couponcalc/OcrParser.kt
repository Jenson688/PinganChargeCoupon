package com.pingan.couponcalc

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import java.util.Locale

/**
 * 把 ML Kit 文本识别结果解析成分时价格表。
 *
 * 目标页面（平安好车主「价格详情」）普通行形如：
 *     00:00-02:00  0.8061  0.5761  0.23
 * 有优惠的场站「价格」列是两行：新价在上、划线原价（前缀“原价”）在下，
 * 导致新价的纵向中心比时段文字偏上、原价偏下 —— 只按同一行取数会把右侧电费误当价格。
 *
 * 解析策略：
 * 1) 以每个时段元素的纵向中心开一个搜索带（±1.05×字高），在带内收集数字候选；
 * 2) 元素文本若含“原价”，只取其前半段（新价与原价被合并识别时仍能取到新价）；
 * 3) 价格自校验：价格 = 电费 + 服务费，带内若能凑出 a≈b+c 则直接锁定 a；
 * 4) 兜底：优先取不高于时段中心的候选中 x 最靠左的小数（时段右侧第一个小数）。
 */
object OcrParser {

    private val TIME_RANGE = Regex(
        """(\d{1,2})\s*[:：]\s*(\d{1,2})\s*[-–—~至一]\s*(\d{1,2})\s*[:：]\s*(\d{1,2})"""
    )
    private val NUMBER = Regex("""\d+\.\d+""")

    private data class El(val txt: String, val box: Rect) {
        val cy: Float get() = (box.top + box.bottom) / 2f
        val h: Int get() = box.height().coerceAtLeast(1)
    }

    data class ParsedResult(
        val periods: List<TimePeriod>,
        /** OCR 若识别到「当前时段」角标，其对应行的时段 label */
        val currentLabel: String?
    )

    fun parse(text: Text): ParsedResult? {
        // 1) 展开为带坐标的最小文本元素
        val els = ArrayList<El>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val lineBox = line.boundingBox
                if (line.elements.isEmpty()) {
                    if (lineBox != null && line.text.isNotBlank()) {
                        els.add(El(line.text, lineBox))
                    }
                    continue
                }
                for (el in line.elements) {
                    val b = el.boundingBox ?: lineBox ?: continue
                    if (el.text.isNotBlank()) els.add(El(el.text, b))
                }
            }
        }
        if (els.isEmpty()) return null

        val periods = ArrayList<TimePeriod>()
        var currentLabel: String? = null

        // 2) 主路径：单个元素自带完整时间段（页面常规版式）
        for (el in els) {
            if (!TIME_RANGE.containsMatchIn(el.txt)) continue
            val price = findRowPrice(els, el.cy, el.h) ?: continue
            addPeriod(periods, el.txt, price)?.let { label ->
                if (el.txt.contains("当前")) currentLabel = label
            }
        }

        // 3) 兜底：时间被 OCR 拆成多个元素 —— 按行聚类拼接后再匹配
        if (periods.isEmpty()) {
            for (row in clusterRows(els)) {
                val lineText = row.sortedBy { it.box.left }.joinToString(" ") { it.txt }
                if (!TIME_RANGE.containsMatchIn(lineText)) continue
                val rowH = row.map { it.h }.average().toInt().coerceAtLeast(1)
                val rowY = row.map { it.cy }.average().toFloat()
                val price = findRowPrice(els, rowY, rowH) ?: continue
                addPeriod(periods, lineText, price)?.let { label ->
                    if (row.any { it.txt.contains("当前") }) currentLabel = label
                }
            }
        }

        periods.sortBy { it.startMin }
        if (periods.isEmpty()) return null
        return ParsedResult(periods, currentLabel)
    }

    /** 解析时间与价格，去重后加入列表；返回该行 label（重复行返回 null） */
    private fun addPeriod(
        periods: MutableList<TimePeriod>,
        rawText: String,
        price: Double
    ): String? {
        val m = TIME_RANGE.find(rawText) ?: return null
        val sh = m.groupValues[1].toInt()
        val sm = m.groupValues[2].toInt()
        val eh = m.groupValues[3].toInt()
        val em = m.groupValues[4].toInt()
        val startMin = (sh * 60 + sm).coerceIn(0, 1440)
        val endMin = (eh * 60 + em).coerceIn(0, 1440)
        if (endMin <= startMin) return null
        val label = String.format(Locale.US, "%02d:%02d-%02d:%02d", sh, sm, eh, em)
        if (periods.any { it.label == label }) return null
        periods.add(TimePeriod(startMin, endMin, label, price))
        return label
    }

    /**
     * 在以 [centerY] 为中心、[bandH] 为参考字高的纵向搜索带内确定该行价格。
     * 依次尝试：求和自校验 → 同高/偏上候选里取 x 最左 → 全带内取 x 最左。
     */
    private fun findRowPrice(els: List<El>, centerY: Float, bandH: Int): Double? {
        val band = els.filter { Math.abs(it.cy - centerY) <= bandH * 1.05f }
        if (band.isEmpty()) return null

        // 每个元素取出有效数字（含“原价”的只取前半段，跳过划线原价）
        data class Cand(val num: Double, val left: Int, val cy: Float)
        val cands = ArrayList<Cand>()
        for (el in band.sortedBy { it.box.left }) {
            val segment = if (el.txt.contains("原价")) el.txt.substringBefore("原价") else el.txt
            val num = NUMBER.find(segment)?.value?.toDoubleOrNull() ?: continue
            if (num in 0.01..9.99) cands.add(Cand(num, el.box.left, el.cy))
        }
        if (cands.isEmpty()) return null

        // 自校验：价格 = 电费 + 服务费（容差覆盖 OCR 个位误差）
        if (cands.size >= 3) {
            for (a in cands) {
                val others = cands.filter { it !== a }
                for (i in others.indices) {
                    for (j in others.indices) {
                        if (i == j) continue
                        if (Math.abs(others[i].num + others[j].num - a.num) <= 0.025) {
                            return a.num
                        }
                    }
                }
            }
        }

        // 兜底：不高于时段中心（+0.15 字高）的候选里取 x 最左；再不行就全带取 x 最左
        val preferred = cands.filter { it.cy <= centerY + bandH * 0.15f }
        val pool = if (preferred.isNotEmpty()) preferred else cands
        return pool.minByOrNull { it.left }?.num
    }

    /** 按纵坐标中心把元素紧聚类成视觉行（兜底路径用） */
    private fun clusterRows(els: List<El>): List<List<El>> {
        val sorted = els.sortedBy { it.cy }
        val rows = ArrayList<MutableList<El>>()
        val centers = ArrayList<Float>()
        for (el in sorted) {
            var target = -1
            for (i in rows.indices) {
                if (Math.abs(centers[i] - el.cy) <= el.h * 0.6f) {
                    target = i
                    break
                }
            }
            if (target < 0) {
                rows.add(mutableListOf(el))
                centers.add(el.cy)
            } else {
                rows[target].add(el)
                centers[target] = rows[target].map { it.cy }.average().toFloat()
            }
        }
        return rows
    }
}
