package com.pingan.couponcalc

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import java.util.Locale

/**
 * 把 ML Kit 文本识别结果解析成分时价格表。
 * 目标页面（平安好车主「价格详情」）每行形如：00:00-02:00  0.8061  0.5761  0.23
 * 行内第一个小数即该时段合计价格（元/度）。
 */
object OcrParser {

    // 横线兼容：半角- en-dash– em-dash— 波浪~ 「至」，以及 OCR 把横线误识别为汉字「一」的情况（有意保留）
    private val TIME_RANGE = Regex(
        """(\d{1,2})\s*[:：]\s*(\d{1,2})\s*[-–—~至一]\s*(\d{1,2})\s*[:：]\s*(\d{1,2})"""
    )
    private val NUMBER = Regex("""\d+\.\d+""")

    private data class El(val txt: String, val box: Rect)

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

        // 2) 按纵坐标中心聚类成视觉行
        val sorted = els.sortedBy { (it.box.top + it.box.bottom) / 2f }
        val rows = ArrayList<MutableList<El>>()
        val centers = ArrayList<Float>()
        for (el in sorted) {
            val c = (el.box.top + el.box.bottom) / 2f
            val h = el.box.height().coerceAtLeast(1)
            var target = -1
            for (i in rows.indices) {
                if (Math.abs(centers[i] - c) <= h * 0.6f) {
                    target = i
                    break
                }
            }
            if (target < 0) {
                rows.add(mutableListOf(el))
                centers.add(c)
            } else {
                rows[target].add(el)
                centers[target] = rows[target]
                    .map { (it.box.top + it.box.bottom) / 2f }
                    .average().toFloat()
            }
        }

        // 3) 逐行匹配「时段 + 价格」
        var currentLabel: String? = null
        val periods = ArrayList<TimePeriod>()
        for (row in rows) {
            val lineText = row.sortedBy { it.box.left }.joinToString(" ") { it.txt }
            val m = TIME_RANGE.find(lineText) ?: continue
            val nums = NUMBER.findAll(lineText.substring(m.range.last + 1)).toList()
            if (nums.isEmpty()) continue
            val price = nums.first().value.toDoubleOrNull() ?: continue
            if (price <= 0.01 || price > 9.99) continue

            val sh = m.groupValues[1].toInt()
            val sm = m.groupValues[2].toInt()
            val eh = m.groupValues[3].toInt()
            val em = m.groupValues[4].toInt()
            val startMin = (sh * 60 + sm).coerceIn(0, 1440)
            val endMin = (eh * 60 + em).coerceIn(0, 1440)
            if (endMin <= startMin) continue

            val label = String.format(Locale.US, "%02d:%02d-%02d:%02d", sh, sm, eh, em)
            if (periods.none { it.label == label }) {
                periods.add(TimePeriod(startMin, endMin, label, price))
            }
            if (row.any { it.txt.contains("当前") }) {
                currentLabel = label
            }
        }

        periods.sortBy { it.startMin }
        if (periods.isEmpty()) return null
        return ParsedResult(periods, currentLabel)
    }
}
