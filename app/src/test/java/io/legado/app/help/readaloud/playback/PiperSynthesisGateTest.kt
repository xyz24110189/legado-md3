package io.legado.app.help.readaloud.playback

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PiperSynthesisGateTest {

    @Test
    fun `open gate lets caller through immediately`() = runBlocking {
        val gate = PiperSynthesisGate()
        withTimeout(1000) { gate.awaitOpen() }
        assertTrue(gate.isOpen)
    }

    @Test
    fun `closed gate suspends until opened`() = runBlocking {
        val gate = PiperSynthesisGate()
        gate.close()
        val done = AtomicInteger(0)
        val job = launch {
            gate.awaitOpen()
            done.incrementAndGet()
        }
        delay(50)
        assertFalse(gate.isOpen)
        assertTrue(done.get() == 0)
        gate.open()
        withTimeout(1000) { job.join() }
        assertTrue(done.get() == 1)
    }

    @Test
    fun `all waiters resume when opened`() = runBlocking {
        val gate = PiperSynthesisGate()
        gate.close()
        val done = AtomicInteger(0)
        val jobs = List(3) {
            launch {
                gate.awaitOpen()
                done.incrementAndGet()
            }
        }
        delay(50)
        assertTrue(done.get() == 0)
        gate.open()
        withTimeout(1000) { jobs.forEach { it.join() } }
        assertTrue(done.get() == 3)
    }

    @Test
    fun `reclosing after open gates again`() = runBlocking {
        val gate = PiperSynthesisGate()
        gate.close()
        gate.open()
        withTimeout(1000) { gate.awaitOpen() }
        gate.close()
        val done = AtomicInteger(0)
        val job = launch {
            gate.awaitOpen()
            done.incrementAndGet()
        }
        delay(50)
        assertTrue(done.get() == 0)
        gate.open()
        withTimeout(1000) { job.join() }
        assertTrue(done.get() == 1)
    }
}
