package com.monstock.app.util

import android.util.TypedValue
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/** Zoom de l'Inventaire : réduit ou agrandit largeurs, textes et marges pour tout voir d'un coup d'œil. */
object TableZoom {
    const val BASE_TOTAL_DP = 650f
    private val BASE_WIDTHS = floatArrayOf(120f, 110f, 100f, 120f, 110f, 90f)
    val STEPS = floatArrayOf(0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f, 1.15f, 1.3f)

    /** Applique le zoom aux 6 colonnes d'une ligne (en-tête ou ligne de produit). */
    fun apply(row: ViewGroup, zoom: Float, baseTextSp: Float, padHDp: Float, padVDp: Float) {
        val d = row.resources.displayMetrics.density
        for (i in 0 until minOf(row.childCount, BASE_WIDTHS.size)) {
            val c = row.getChildAt(i)
            val w = (BASE_WIDTHS[i] * zoom * d).toInt()
            val lp = c.layoutParams
            if (lp.width != w) { lp.width = w; c.layoutParams = lp }
            if (c is TextView) {
                c.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseTextSp * zoom)
                c.setPadding((padHDp * zoom * d).toInt(), (padVDp * zoom * d).toInt(), (padHDp * zoom * d).toInt(), (padVDp * zoom * d).toInt())
            } else if (c is ViewGroup) {
                val s = (40f * zoom * d).toInt()
                for (j in 0 until c.childCount) {
                    val b = c.getChildAt(j)
                    val blp = b.layoutParams
                    if (blp.width != s || blp.height != s) { blp.width = s; blp.height = s; b.layoutParams = blp }
                    if (b is ImageView) b.scaleType = ImageView.ScaleType.FIT_CENTER
                }
            }
        }
    }
}
