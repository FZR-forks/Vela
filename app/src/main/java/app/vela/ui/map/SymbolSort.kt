package app.vela.ui.map

import org.maplibre.android.style.expressions.Expression
import kotlin.math.floor

/**
 * Sort keys in steps. MapLibre draws a symbol layer's icons and names in batches, and starts a new
 * batch at every change of the sort key: a key that differs on each place makes each icon and each
 * name a draw call of its own. Rounded to a step, the places of one step share a batch, and the
 * prominent ones still place first. Dial `sortKeyStep`, in prominence points (the 0 to 10 scale of
 * the places archive); 0 for the exact keys.
 */
internal object SymbolSort {
    const val STEP = 0.5

    /** The basemap's `rank` is 1, 2, 3 ... with no end. The few best keep their own key, the long
     *  tail shares one key per this many ranks. */
    private const val RANK_EXACT = 10
    private const val RANK_STEP = 10

    fun step(): Double = app.vela.ui.AppTune.value("sortKeyStep", STEP).coerceIn(0.0, 5.0)

    /** The key of a place this prominent: lower places first. */
    fun key(prominence: Double, step: Double): Double {
        val exact = 10.0 - prominence
        return if (step <= 0.0) exact else floor(exact / step) * step
    }

    /** [key] read from a tile's `prominence`. */
    fun byProminence(step: Double = step()): Expression {
        val exact = Expression.subtract(Expression.literal(10f), Expression.get("prominence"))
        return if (step <= 0.0) exact
        else Expression.product(Expression.floor(Expression.division(exact, Expression.literal(step.toFloat()))), Expression.literal(step.toFloat()))
    }

    /** The basemap's places by their `rank`. */
    fun byRank(step: Double = step()): Expression {
        val rank = Expression.get("rank")
        return if (step <= 0.0) rank
        else Expression.switchCase(
            Expression.lt(Expression.coalesce(rank, Expression.literal(0)), Expression.literal(RANK_EXACT)), rank,
            Expression.product(Expression.floor(Expression.division(rank, Expression.literal(RANK_STEP))), Expression.literal(RANK_STEP)),
        )
    }
}
