package ru.vkysno.app.domain.model

/**
 * Money helpers. Domain amounts are always integer kopecks — never Float/Double.
 */
object Money {
    fun formatRub(kopecks: Long): String {
        val sign = if (kopecks < 0) "-" else ""
        val abs = kotlin.math.abs(kopecks)
        val rub = abs / 100
        val kop = abs % 100
        return "%s%d,%02d ₽".format(sign, rub, kop)
    }
}
