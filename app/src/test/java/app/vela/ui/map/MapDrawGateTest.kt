package app.vela.ui.map

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** One picture per step of the followed drive camera ([MapDrawGate], SPEC 4.7 Frame rate). */
class MapDrawGateTest {
    private val step = 40_000_000L

    private fun ms(block: () -> Unit): Long {
        val t = System.nanoTime()
        block()
        return (System.nanoTime() - t) / 1_000_000
    }

    @Test fun `with no hold every frame goes`() {
        val gate = MapDrawGate()
        assertTrue(ms { repeat(200) { gate.await() } } < 50)
    }

    @Test fun `a camera that does not step holds a frame for one and a half steps`() {
        val gate = MapDrawGate()
        gate.hold(step)
        gate.await()
        val took = ms { repeat(3) { gate.await() } }
        assertTrue("$took ms", took in 170..400)
    }

    @Test fun `a step lets one frame go, and a step that came while the frame was drawn is not lost`() {
        val gate = MapDrawGate()
        gate.hold(step * 100)
        gate.open()
        assertTrue(ms { gate.await() } < 500)
        gate.open()
        assertTrue(ms { gate.await() } < 500)
        val frames = AtomicInteger()
        val renderer = thread(isDaemon = true) { while (frames.get() < 5) { gate.await(); frames.incrementAndGet() } }
        Thread.sleep(100)
        assertEquals(0, frames.get())
        for (n in 1..5) {
            gate.open()
            val by = System.nanoTime() + 2_000_000_000L
            while (frames.get() < n && System.nanoTime() < by) Thread.sleep(2)
            Thread.sleep(20)
            assertEquals(n, frames.get())
        }
        renderer.join(2000)
    }

    @Test fun `taking the gate away lets a waiting frame go`() {
        val gate = MapDrawGate()
        gate.hold(step * 100)
        val renderer = thread(isDaemon = true) { gate.await() }
        Thread.sleep(50)
        assertTrue(renderer.isAlive)
        gate.hold(0L)
        renderer.join(2000)
        assertTrue(!renderer.isAlive)
    }
}
