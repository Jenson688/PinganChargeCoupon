package com.pingan.couponcalc

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 优惠券本机持久化（SharedPreferences + JSON），首次使用预置一张「满20-10」 */
class CouponStore(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("coupon_store", Context.MODE_PRIVATE)

    fun load(): List<Coupon> {
        val raw = sp.getString(KEY_LIST, null) ?: return defaultList()
        val parsed = try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val full = o.optDouble("full", 0.0)
                val off = o.optDouble("off", 0.0)
                if (full <= 0.0 || off <= 0.0 || off >= full) {
                    null
                } else {
                    Coupon(o.optString("id", "c$i"), full, off)
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
        return parsed.ifEmpty { defaultList() }
    }

    fun save(list: List<Coupon>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().put("id", c.id).put("full", c.full).put("off", c.off))
        }
        sp.edit().putString(KEY_LIST, arr.toString()).apply()
        if (list.none { it.id == activeId() }) {
            setActive(list.firstOrNull()?.id ?: "")
        }
    }

    fun activeId(): String = sp.getString(KEY_ACTIVE, DEFAULT_ID) ?: DEFAULT_ID

    fun setActive(id: String) {
        sp.edit().putString(KEY_ACTIVE, id).apply()
    }

    private fun defaultList(): List<Coupon> = listOf(Coupon(DEFAULT_ID, 20.0, 10.0))

    companion object {
        private const val KEY_LIST = "list"
        private const val KEY_ACTIVE = "active"
        private const val DEFAULT_ID = "c20-10"
    }
}
