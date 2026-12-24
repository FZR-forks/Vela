package app.vela.core.traffic

/**
 * Google's traffic picture of one map tile, read back as levels. Each direction of a road is a band
 * in one of four colors with a darker edge on both sides; two bands side by side keep the edge
 * between them. One byte a pixel is kept.
 */
class TrafficPicture(val width: Int, private val code: ByteArray = ByteArray(width * width)) {
    /** Reads [n] pixels (ARGB, not premultiplied) into the row at [x], [y]. */
    fun put(argb: IntArray, x: Int, y: Int, n: Int) {
        var at = y * width + x
        for (i in 0 until n) code[at++] = argb[i].let { if (it == 0) 0 else classify(it) }.toByte()
    }

    /** 0 where there is no band, else the [level], with [EDGE] added on a band's darker edge.
     *  Outside the picture: [OUTSIDE]. */
    fun at(x: Int, y: Int): Int =
        if (x < 0 || y < 0 || x >= width || y * width + x >= code.size) OUTSIDE else code[y * width + x].toInt()

    /** Where the picture has traffic, coarsely. */
    fun mask(): TrafficMask {
        val side = (width + TrafficMask.CELL - 1) / TrafficMask.CELL
        val on = BooleanArray(side * side)
        // A band is three pixels wide at least, so every other pixel finds it.
        for (y in 0 until width step 2) {
            val row = (y / TrafficMask.CELL) * side
            var at = y * width
            for (x in 0 until width step 2) {
                if (code[at].toInt() != 0) on[row + x / TrafficMask.CELL] = true
                at += 2
            }
        }
        return TrafficMask(side, on)
    }

    companion object {
        const val FREE = 1
        const val SLOW = 2
        const val HEAVY = 3
        const val JAM = 4
        const val EDGE = 8
        const val OUTSIDE = -1

        /** Reads a color by its hue, so a small change in Google's palette still reads. Green, yellow
         *  and the two reds; the reds differ in strength, and an edge is its band's color darker or,
         *  for yellow, stronger. */
        fun classify(argb: Int): Int {
            if (argb ushr 24 < 100) return 0
            val r = (argb shr 16) and 0xff
            val g = (argb shr 8) and 0xff
            val b = argb and 0xff
            val max = maxOf(r, g, b)
            val span = max - minOf(r, g, b)
            if (max < 60 || span * 100 < max * 45) return 0 // white, gray, black: a sign, not a band
            val hue = when (max) {
                r -> 60f * (g - b) / span
                g -> 60f * (b - r) / span + 120f
                else -> 60f * (r - g) / span + 240f
            }.let { if (it < 0) it + 360f else it }
            val strength = 100 * span / max
            return when {
                hue in 90f..200f -> if (max >= 198) FREE else FREE + EDGE
                hue in 24f..70f -> if (strength < 81) SLOW else SLOW + EDGE
                hue > 330f || hue < 24f -> when {
                    max >= 205 -> if (strength >= 82) 0 else HEAVY // stronger: a "road closed" sign
                    strength >= 70 && max >= 145 -> JAM
                    strength < 70 && max >= 140 -> HEAVY + EDGE
                    else -> JAM + EDGE
                }
                else -> 0
            }
        }
    }
}

/** The squares of a [TrafficPicture], [CELL] pixels wide, that have any traffic in them. */
class TrafficMask internal constructor(private val side: Int, private val on: BooleanArray) {
    fun at(x: Float, y: Float): Boolean {
        val a = Math.floorDiv(x.toInt(), CELL).coerceIn(0, side - 1)
        return on[Math.floorDiv(y.toInt(), CELL).coerceIn(0, side - 1) * side + a]
    }

    /** The same with every square within [cells] of one with traffic. */
    fun grown(cells: Int): TrafficMask {
        fun along(from: BooleanArray, step: Int, line: Int) = BooleanArray(from.size).also { to ->
            for (l in 0 until side) for (i in 0 until side) if (from[l * line + i * step]) {
                for (k in maxOf(0, i - cells)..minOf(side - 1, i + cells)) to[l * line + k * step] = true
            }
        }
        return TrafficMask(side, along(along(on, 1, side), side, 1))
    }

    companion object { const val CELL = 8 }
}
