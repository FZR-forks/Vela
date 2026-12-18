package app.vela.ui.place

import app.vela.core.model.TransitLine

/** Every line that can be taken for this ride, the ridden one alone when it is the only one. */
internal fun TransitLine.lineChoices(): List<TransitLine> = choices.ifEmpty { listOf(this) }

/** Lines boarded at the same sign, which share one mark. A line that is its own sign has none. */
internal fun sameVehicle(a: TransitLine, b: TransitLine) =
    a.mode == b.mode && a.networkIcon == b.networkIcon && (a.lineIcon == null) == (b.lineIcon == null)

/** [lines] in the runs drawn as one badge: neighbors that share a vehicle. */
internal fun lineRuns(lines: List<TransitLine>): List<List<TransitLine>> {
    val runs = mutableListOf<MutableList<TransitLine>>()
    for (l in lines) {
        val run = runs.lastOrNull()
        if (run != null && sameVehicle(run[0], l)) run += l else runs += mutableListOf(l)
    }
    return runs
}

/** How many of its [choices] each ride of a trip shows on one row of [room], as Google Maps fits
 *  them: every ride keeps at least its mark (0), then each gets its first line, then each a
 *  further one in turn, and what does not fit is left out. [width] measures a row for such counts. */
internal fun fitLines(choices: List<Int>, room: Float, width: (List<Int>) -> Float): List<Int> {
    val shown = MutableList(choices.size) { 0 }
    val open = choices.indices.filter { choices[it] > 0 }.toMutableList()
    while (open.isNotEmpty()) {
        val tries = open.toList()
        for (i in tries) {
            shown[i]++
            if (width(shown) > room) { shown[i]--; open -= i } else if (shown[i] == choices[i]) open -= i
        }
    }
    return shown
}
