package com.pingan.couponcalc

import java.util.Calendar
import java.util.Locale

/** 优惠券：满 [full] 元减 [off] 元，例如 满20-10 → full=20, off=10 */
data class Coupon(
    val id: String,
    val full: Double,
    val off: Double
) {
    val name: String
        get() = "满${num(full)}-${num(off)}"

    companion object {
        fun num(v: Double): String =
            if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else v.toString()
    }
}

/** 一个分时计费时段，[startMin]/[endMin] 为当日分钟数（endMin 可为 1440 表示 24:00） */
data class TimePeriod(
    val startMin: Int,
    val endMin: Int,
    val label: String,
    val price: Double
) {
    fun contains(minOfDay: Int): Boolean = minOfDay >= startMin && minOfDay < endMin
}

object Calc {

    /** 全天最高价：分时表中价格的最大值 */
    fun pmax(periods: List<TimePeriod>): Double = periods.maxOfOrNull { it.price } ?: 0.0

    /**
     * 第一列：折算门槛 = (满 M ÷ 全天最高价) × 当前时段价
     * 含义：充电量达到 M÷Pmax 度时，按当前时段价格实际充到多少元即可用券
     */
    fun threshold(coupon: Coupon, pmax: Double, price: Double): Double {
        if (pmax <= 0.0) return 0.0
        return coupon.full / pmax * price
    }

    /**
     * 第二列：券后单价 = (门槛 − 减 N) ÷ (满 M ÷ 全天最高价)
     *         = 当前时段价 − N × Pmax ÷ M
     */
    fun effectivePrice(coupon: Coupon, pmax: Double, price: Double): Double {
        if (coupon.full <= 0.0) return price
        return price - coupon.off * pmax / coupon.full
    }

    /** 每度节省 = N × Pmax ÷ M */
    fun savedPerKwh(coupon: Coupon, pmax: Double): Double {
        if (coupon.full <= 0.0) return 0.0
        return coupon.off * pmax / coupon.full
    }

    /**
     * 第三列：用券对应的充电度数 = 满 M ÷ 全天最高价（能量等价折算的基准电量）。
     * 即：充这么多度时表显金额等于第一列门槛，减 N 后按券后单价正好等于第二列。
     */
    fun couponKwh(coupon: Coupon, pmax: Double): Double {
        if (pmax <= 0.0 || coupon.full <= 0.0) return 0.0
        return coupon.full / pmax
    }

    /** 当前时刻所在时段（按手机时钟） */
    fun currentPeriod(periods: List<TimePeriod>, minOfDay: Int): TimePeriod? =
        periods.firstOrNull { it.contains(minOfDay) }

    fun fmt(v: Double, digits: Int): String = String.format(Locale.US, "%.${digits}f", v)

    fun nowMinuteOfDay(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    fun nowHmString(): String {
        val c = Calendar.getInstance()
        return String.format(
            Locale.US, "%02d:%02d",
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE)
        )
    }
}
