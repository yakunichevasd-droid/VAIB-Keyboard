package com.lev.expressive

import android.content.Context
import android.os.Build

// Цвета Material You (из обоев на Android 12+) — одни и те же для клавиатуры и экрана приложения
object Palette {
    private fun c(ctx: Context, id: Int) = String.format("#%06X", 0xFFFFFF and ctx.getColor(id))

    // цвета системы для светлой и тёмной темы (на Android 12+ из обоев)
    fun colors(ctx: Context, night: Boolean): Map<String, String> {
        if (Build.VERSION.SDK_INT >= 31) {
            return if (night) mapOf(
                "bg" to c(ctx, android.R.color.system_neutral1_900),
                "key" to c(ctx, android.R.color.system_neutral2_800),
                "keyText" to c(ctx, android.R.color.system_neutral1_50),
                "fn" to c(ctx, android.R.color.system_accent2_700),
                "fnText" to c(ctx, android.R.color.system_accent2_100),
                "accent" to c(ctx, android.R.color.system_accent1_200),
                "onAccent" to c(ctx, android.R.color.system_accent1_800),
                "press" to c(ctx, android.R.color.system_accent1_700)
            ) else mapOf(
                "bg" to c(ctx, android.R.color.system_neutral1_50),
                "key" to c(ctx, android.R.color.system_neutral1_10),
                "keyText" to c(ctx, android.R.color.system_neutral1_900),
                "fn" to c(ctx, android.R.color.system_accent2_100),
                "fnText" to c(ctx, android.R.color.system_accent2_900),
                "accent" to c(ctx, android.R.color.system_accent1_600),
                "onAccent" to c(ctx, android.R.color.system_accent1_0),
                "press" to c(ctx, android.R.color.system_accent1_200)
            )
        }
        return if (night) mapOf(
            "bg" to "#141218", "key" to "#2B2930", "keyText" to "#E6E0E9", "fn" to "#4A4458",
            "fnText" to "#E8DEF8", "accent" to "#D0BCFF", "onAccent" to "#381E72", "press" to "#4F378B"
        ) else mapOf(
            "bg" to "#F3EDF7", "key" to "#FFFBFE", "keyText" to "#1D1B20", "fn" to "#E8DEF8",
            "fnText" to "#1D192B", "accent" to "#6750A4", "onAccent" to "#FFFFFF", "press" to "#D0BCFF"
        )
    }
}
