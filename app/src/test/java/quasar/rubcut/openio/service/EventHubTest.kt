package quasar.rubcut.openio.service

import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EventHubTest {
    @Test fun blockedClientCannotDelayInputOrAnotherClientAndItsQueueStaysBounded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fastDone = CountDownLatch(1)
        val slowDone = CountDownLatch(1)
        val slowEvents = Collections.synchronizedList(mutableListOf<String>())
        EventHub(historyLimit = 200).use { hub ->
            hub.add {
                if (it == "0") { entered.countDown(); release.await() }
                slowEvents.add(it)
                if (it == "1000") slowDone.countDown()
            }
            hub.add { if (it == "1000") fastDone.countDown() }
            try {
                hub.emit("0")
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                for (i in 1..1000) hub.emit(i.toString())
                assertTrue("a blocked socket must not stall another client", fastDone.await(2, TimeUnit.SECONDS))
                assertEquals((801..1000).map(Int::toString), hub.recent())
                release.countDown()
                assertTrue(slowDone.await(2, TimeUnit.SECONDS))
                assertEquals(listOf("0") + (937..1000).map(Int::toString), slowEvents.toList())
            } finally { release.countDown() }
        }
    }

    @Test fun failedListenerDoesNotStopLaterEventsAndClosedSubscriptionsAreRemoved() {
        val done = CountDownLatch(1)
        val hub = EventHub()
        val subscription = hub.add {
            if (it == "first") error("socket failed")
            if (it == "second") done.countDown()
        }
        hub.emit("first")
        hub.emit("second")
        assertTrue(done.await(2, TimeUnit.SECONDS))
        subscription.close()
        assertEquals(0, hub.listenerCount())
        hub.close()
        hub.add {}
        assertEquals(0, hub.listenerCount())
    }
}
