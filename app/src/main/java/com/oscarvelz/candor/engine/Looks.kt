package com.oscarvelz.candor.engine

/** A named recipe. Its strength in the editor is the opacity of the layer it becomes. [kit] holds a whole edit of several layers and masks, as text. */
class Look(val id: String, val name: String, val family: String, val grade: Grade, val kit: String? = null)

/**
 * The house looks. Each one is a full recipe (curve, colour mixer, split
 * tone, texture), so every part can be opened and changed after it is
 * applied. The names are Candor's own.
 */
object Looks {
    private fun look(id: String, name: String, family: String, vararg s: Pair<P, Number>, more: Grade.() -> Unit = {}) =
        Look(id, name, family, Grade.of(*s).apply(more))

    private fun Grade.curve(ch: Int, vararg xy: Double) {
        curves[ch] = (xy.indices step 2).map { Grade.Pt(xy[it].toFloat(), xy[it + 1].toFloat()) }
    }
    private fun Grade.mix(b: Band, hue: Int = 0, sat: Int = 0, lum: Int = 0) {
        mix[b.ordinal * 3] = hue.toFloat(); mix[b.ordinal * 3 + 1] = sat.toFloat(); mix[b.ordinal * 3 + 2] = lum.toFloat()
    }
    private fun Grade.mono(red: Int = 0, orange: Int = 0, yellow: Int = 0, green: Int = 0, aqua: Int = 0, blue: Int = 0) {
        this[P.SATURATION] = -100f
        mix(Band.RED, lum = red); mix(Band.ORANGE, lum = orange); mix(Band.YELLOW, lum = yellow)
        mix(Band.GREEN, lum = green); mix(Band.AQUA, lum = aqua); mix(Band.BLUE, lum = blue)
    }

    val families = listOf("Clean", "Portrait", "Film", "Cinema", "Nature", "Mono")

    val all: List<Look> by lazy { listOf(
        // Clean: what a careful retoucher does before anything else.
        look("clear", "Clear", "Clean", P.HIGHLIGHTS to -28, P.SHADOWS to 24, P.CLARITY to 14, P.VIBRANCE to 22, P.CONTRAST to 10, P.TEXTURE to 12),
        look("crisp", "Crisp", "Clean", P.CONTRAST to 24, P.WHITES to 18, P.BLACKS to -14, P.CLARITY to 26, P.VIBRANCE to 14, P.TEXTURE to 22),
        look("daylight", "Daylight", "Clean", P.EXPOSURE to 12, P.HIGHLIGHTS to -34, P.SHADOWS to 30, P.TEMP to 6, P.VIBRANCE to 26, P.CONTRAST to 6),
        look("pop", "Pop", "Clean", P.CONTRAST to 22, P.VIBRANCE to 36, P.SATURATION to 4, P.SHADOWS to 12, P.HIGHLIGHTS to -16, P.CLARITY to 12),

        // Portrait: skin stays skin; the change happens around it.
        look("porcelain", "Porcelain", "Portrait", P.EXPOSURE to 9, P.HIGHLIGHTS to -22, P.SHADOWS to 22, P.TEXTURE to -26, P.FADE to 12, P.GLOW to 14, P.VIBRANCE to -8) {
            mix(Band.ORANGE, hue = 6, sat = -14, lum = 16); mix(Band.RED, sat = -12, lum = 8) },
        look("goldenskin", "Golden skin", "Portrait", P.TEMP to 16, P.TINT to 4, P.CONTRAST to 8, P.HIGHLIGHTS to -24, P.SHADOWS to 14, P.TEXTURE to -12, P.HI_HUE to 78, P.HI_SAT to 20, P.GLOW to 12) {
            mix(Band.ORANGE, sat = 8, lum = 10); mix(Band.GREEN, hue = -16, sat = -28); mix(Band.BLUE, sat = -22) },
        look("studio", "Studio", "Portrait", P.CONTRAST to 16, P.HIGHLIGHTS to -18, P.SHADOWS to 10, P.CLARITY to 10, P.TEXTURE to -10, P.VIGNETTE to -22, P.SH_HUE to 255, P.SH_SAT to 12) {
            mix(Band.ORANGE, lum = 8, sat = -4) },
        look("softlight", "Window light", "Portrait", P.HIGHLIGHTS to -30, P.SHADOWS to 34, P.FADE to 22, P.TEMP to 5, P.CLARITY to -18, P.GLOW to 24, P.SATURATION to -8),

        // Film: a toe that never reaches black, colour that leans two ways, grain laid on the picture.
        look("harbor", "Harbor 400", "Film", P.CONTRAST to 6, P.HIGHLIGHTS to -20, P.TEMP to 6, P.SATURATION to -6, P.GRAIN to 24, P.HALATION to 14, P.SH_HUE to 200, P.SH_SAT to 18, P.HI_HUE to 82, P.HI_SAT to 22) {
            curve(0, 0.0, 0.045, 0.22, 0.20, 0.5, 0.53, 0.78, 0.82, 1.0, 0.965)
            mix(Band.GREEN, hue = 14, sat = -26, lum = -6); mix(Band.BLUE, hue = -14, sat = -12); mix(Band.ORANGE, lum = 6) },
        look("verano", "Verano 200", "Film", P.TEMP to 14, P.CONTRAST to 14, P.VIBRANCE to 18, P.GRAIN to 18, P.HALATION to 22, P.HI_HUE to 88, P.HI_SAT to 28, P.SH_HUE to 40, P.SH_SAT to 12) {
            curve(0, 0.0, 0.03, 0.25, 0.23, 0.75, 0.80, 1.0, 0.98)
            mix(Band.YELLOW, hue = -10, sat = 12); mix(Band.GREEN, hue = -22, sat = -10); mix(Band.BLUE, hue = -18, sat = -8) },
        look("slate", "Slate 160", "Film", P.FADE to 26, P.SATURATION to -26, P.GRAIN to 20, P.HIGHLIGHTS to -26, P.SHADOWS to 10, P.SH_HUE to 245, P.SH_SAT to 22, P.HI_HUE to 95, P.HI_SAT to 10) {
            curve(3, 0.0, 0.05, 0.5, 0.50, 1.0, 0.94) },
        look("noche", "Noche 800", "Film", P.CONTRAST to 18, P.TEMP to -8, P.TINT to 6, P.GRAIN to 40, P.HALATION to 55, P.SH_HUE to 215, P.SH_SAT to 32, P.HI_HUE to 45, P.HI_SAT to 18, P.HIGHLIGHTS to -18) {
            curve(0, 0.0, 0.03, 0.3, 0.27, 0.72, 0.78, 1.0, 0.97) },
        look("album", "Old album", "Film", P.FADE to 46, P.TEMP to 18, P.SATURATION to -24, P.GRAIN to 28, P.VIGNETTE to -24, P.SH_HUE to 25, P.SH_SAT to 24, P.HI_HUE to 95, P.HI_SAT to 30) {
            curve(3, 0.0, 0.07, 0.5, 0.45, 1.0, 0.86) },
        look("cross", "Cross", "Film", P.CONTRAST to 20, P.VIBRANCE to 10, P.GRAIN to 14, P.VIGNETTE to -18) {
            curve(1, 0.0, 0.0, 0.28, 0.20, 0.72, 0.82, 1.0, 1.0)
            curve(2, 0.0, 0.02, 0.30, 0.27, 0.72, 0.78, 1.0, 0.98)
            curve(3, 0.0, 0.13, 0.5, 0.50, 1.0, 0.87) },

        // Cinema: warm light against cool shadow, with room left in both ends.
        look("tealgold", "Teal and gold", "Cinema", P.CONTRAST to 16, P.HIGHLIGHTS to -26, P.SHADOWS to 8, P.SH_HUE to 205, P.SH_SAT to 46, P.HI_HUE to 68, P.HI_SAT to 36, P.VIGNETTE to -14, P.CLARITY to 8) {
            mix(Band.BLUE, hue = -30, sat = -12); mix(Band.AQUA, hue = 6, sat = 6); mix(Band.GREEN, hue = 24, sat = -34); mix(Band.ORANGE, sat = 6, lum = 6) },
        look("midnight", "Midnight", "Cinema", P.EXPOSURE to -16, P.TEMP to -26, P.CONTRAST to 18, P.HIGHLIGHTS to -30, P.SATURATION to -14, P.SH_HUE to 250, P.SH_SAT to 44, P.VIGNETTE to -34, P.HALATION to 24),
        look("bleach", "Silver bypass", "Cinema", P.CONTRAST to 42, P.SATURATION to -48, P.CLARITY to 34, P.HIGHLIGHTS to -14, P.GRAIN to 20, P.SH_HUE to 215, P.SH_SAT to 12),
        look("ember", "Ember", "Cinema", P.TEMP to 24, P.CONTRAST to 18, P.HIGHLIGHTS to -34, P.SH_HUE to 15, P.SH_SAT to 24, P.HI_HUE to 62, P.HI_SAT to 34, P.VIGNETTE to -28, P.HALATION to 30, P.GLOW to 10) {
            mix(Band.GREEN, hue = -40, sat = -40); mix(Band.BLUE, sat = -46) },
        look("arrival", "Arrival", "Cinema", P.FADE to 24, P.TEMP to -10, P.TINT to -8, P.SATURATION to -30, P.HIGHLIGHTS to -30, P.SHADOWS to 14, P.CLARITY to -10, P.SH_HUE to 190, P.SH_SAT to 30, P.HI_HUE to 110, P.HI_SAT to 14),
        look("neon", "Neon rain", "Cinema", P.CONTRAST to 24, P.VIBRANCE to 34, P.SH_HUE to 275, P.SH_SAT to 40, P.HI_HUE to 200, P.HI_SAT to 22, P.HALATION to 40, P.GLOW to 20, P.DEHAZE to 10) {
            mix(Band.BLUE, hue = 14, sat = 18); mix(Band.MAGENTA, sat = 20); mix(Band.GREEN, hue = 30, sat = -10) },

        // Nature: depth in skies and leaves without the radioactive green.
        look("forest", "Forest", "Nature", P.HIGHLIGHTS to -30, P.SHADOWS to 18, P.DEHAZE to 16, P.CONTRAST to 8, P.SH_HUE to 165, P.SH_SAT to 16) {
            mix(Band.GREEN, hue = 14, sat = -18, lum = -16); mix(Band.YELLOW, hue = -14, sat = -10, lum = -4) },
        look("summit", "Summit", "Nature", P.DEHAZE to 34, P.CLARITY to 26, P.HIGHLIGHTS to -40, P.SHADOWS to 20, P.VIBRANCE to 24, P.TEXTURE to 20) {
            mix(Band.BLUE, hue = -6, lum = -22, sat = 6); mix(Band.AQUA, lum = -10) },
        look("goldenhour", "Golden hour", "Nature", P.TEMP to 26, P.HIGHLIGHTS to -26, P.SHADOWS to 18, P.GLOW to 26, P.HI_HUE to 76, P.HI_SAT to 40, P.SH_HUE to 330, P.SH_SAT to 14, P.VIBRANCE to 16),
        look("lagoon", "Lagoon", "Nature", P.HIGHLIGHTS to -26, P.VIBRANCE to 26, P.DEHAZE to 12, P.CONTRAST to 8) {
            mix(Band.AQUA, hue = -8, sat = 22, lum = 8); mix(Band.BLUE, hue = -20, sat = 8); mix(Band.YELLOW, sat = -12) },
        look("autumn", "Autumn", "Nature", P.TEMP to 10, P.CONTRAST to 12, P.HIGHLIGHTS to -22, P.SH_HUE to 30, P.SH_SAT to 14) {
            mix(Band.GREEN, hue = -58, sat = -8, lum = -4); mix(Band.YELLOW, hue = -30, sat = 14); mix(Band.ORANGE, hue = -8, sat = 12) },

        // Mono: grey made by choosing how bright each colour becomes.
        look("silver", "Silver", "Mono", P.CONTRAST to 14, P.HIGHLIGHTS to -20, P.SHADOWS to 10, P.CLARITY to 12) { mono(orange = 14, yellow = 10, blue = -20, aqua = -10) },
        look("redfilter", "Red filter", "Mono", P.CONTRAST to 26, P.CLARITY to 24, P.DENOISE to 40, P.GRAIN to 16, P.VIGNETTE to -16) { mono(red = 50, orange = 40, yellow = 24, green = -20, aqua = -46, blue = -56) },
        look("charcoal", "Charcoal", "Mono", P.CONTRAST to 38, P.BLACKS to -34, P.HIGHLIGHTS to -10, P.GRAIN to 34, P.CLARITY to 18) { mono(orange = 8, blue = -30) },
        look("platinum", "Platinum", "Mono", P.FADE to 30, P.SHADOWS to 16, P.HIGHLIGHTS to -16, P.HI_HUE to 85, P.HI_SAT to 16, P.SH_HUE to 60, P.SH_SAT to 14, P.GRAIN to 12) { mono(orange = 16, yellow = 10) },
        look("selenium", "Selenium", "Mono", P.CONTRAST to 22, P.SH_HUE to 315, P.SH_SAT to 22, P.MID_HUE to 320, P.MID_SAT to 8, P.GRAIN to 16) { mono(orange = 10, green = 8, blue = -24) }
    ) }

    fun byId(id: String?): Look? = all.firstOrNull { it.id == id }
}
