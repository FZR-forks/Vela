package app.vela.core.util

/**
 * Writes a vector tile (Mapbox Vector Tile 2.1): lines and points with whole-number properties, for
 * tiles Vela makes on the phone. [MvtLines] is the reader. Every layer is [EXTENT] units a side.
 */
class MvtWriter {
    private class Layer {
        val features = Pb()
        val keys = LinkedHashMap<String, Int>()
        val values = LinkedHashMap<Int, Int>()
    }

    private val layers = LinkedHashMap<String, Layer>()

    /** A line `x0, y0, x1, y1, ...`; one with fewer than two different points is left out. */
    fun line(layer: String, xy: IntArray, props: Map<String, Int>) {
        val geom = Pb()
        geom.varint((1 shl 3) or 1)
        geom.zigzag(xy[0]); geom.zigzag(xy[1])
        val to = Pb()
        var n = 0
        var px = xy[0]; var py = xy[1]
        for (i in 1 until xy.size / 2) {
            val x = xy[2 * i]; val y = xy[2 * i + 1]
            if (x == px && y == py) continue
            to.zigzag(x - px); to.zigzag(y - py)
            px = x; py = y; n++
        }
        if (n == 0) return
        geom.varint((n shl 3) or 2)
        geom.raw(to)
        feature(layer, 2, geom, props)
    }

    fun point(layer: String, x: Int, y: Int, props: Map<String, Int>) {
        val geom = Pb()
        geom.varint((1 shl 3) or 1)
        geom.zigzag(x); geom.zigzag(y)
        feature(layer, 1, geom, props)
    }

    private fun feature(layer: String, type: Int, geom: Pb, props: Map<String, Int>) {
        val l = layers.getOrPut(layer) { Layer() }
        val tags = Pb()
        for ((k, v) in props) {
            tags.varint(l.keys.getOrPut(k) { l.keys.size })
            tags.varint(l.values.getOrPut(v) { l.values.size })
        }
        val f = Pb()
        f.bytes(2, tags)
        f.varint(3 shl 3); f.varint(type)
        f.bytes(4, geom)
        l.features.bytes(2, f)
    }

    fun bytes(): ByteArray {
        val tile = Pb()
        for ((name, l) in layers) {
            val p = Pb()
            p.varint(15 shl 3); p.varint(2)
            p.text(1, name)
            p.raw(l.features)
            l.keys.keys.forEach { p.text(3, it) }
            l.values.keys.forEach { v -> p.bytes(4, Pb().apply { varint(6 shl 3); zigzag(v) }) }
            p.varint(5 shl 3); p.varint(EXTENT)
            tile.bytes(3, p)
        }
        return tile.copy()
    }

    private class Pb {
        var b = ByteArray(64)
        var n = 0
        private fun room(k: Int) { if (n + k > b.size) b = b.copyOf(maxOf(b.size * 2, n + k)) }
        fun varint(v: Int) {
            room(5)
            var r = v
            while (r and 0x7f.inv() != 0) { b[n++] = ((r and 0x7f) or 0x80).toByte(); r = r ushr 7 }
            b[n++] = r.toByte()
        }
        fun zigzag(v: Int) = varint((v shl 1) xor (v shr 31))
        fun raw(o: Pb) { room(o.n); System.arraycopy(o.b, 0, b, n, o.n); n += o.n }
        fun bytes(field: Int, o: Pb) { varint((field shl 3) or 2); varint(o.n); raw(o) }
        fun text(field: Int, s: String) {
            val t = s.toByteArray()
            varint((field shl 3) or 2); varint(t.size)
            room(t.size); System.arraycopy(t, 0, b, n, t.size); n += t.size
        }
        fun copy() = b.copyOf(n)
    }

    companion object { const val EXTENT = 4096 }
}
