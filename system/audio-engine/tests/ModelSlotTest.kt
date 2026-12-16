// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private class Fixture {
    val loads=AtomicInteger()
    val unloaded=mutableListOf<Int>()
    /** Whether the wait for [ModelSlot.expire] is running. */
    var waiting=false
    val slot=ModelSlot<Int>({unloaded.add(it)},{waiting=true},{waiting=false})
    fun load(): Int=loads.incrementAndGet()
}

fun main() {
    Fixture().run {
        val model=slot.take(::load);slot.put(model)
        check(waiting){"An idle model must not stay forever"}
        check(slot.take(::load)==model && loads.get()==1){"A model in the slot is used again"}
        slot.put(model);slot.expire()
        check(unloaded==listOf(1))
        check(slot.take(::load)==2){"After it expired, the next use loads again"}
    }
    Fixture().run {
        slot.hold(true);slot.fill(::load)
        check(loads.get()==1 && !waiting)
        slot.expire()
        check(unloaded.isEmpty()){"A held model outlives a wait that had already ended"}
        slot.put(slot.take(::load))
        check(loads.get()==1 && !waiting){"Reading with it does not end the hold"}
        slot.hold(false)
        check(waiting);slot.expire()
        check(unloaded==listOf(1)){"The last holder leaves and the memory is free again"}
    }
    Fixture().run {
        slot.fill(::load)
        check(loads.get()==0){"The holder left before the load began"}
        slot.hold(true)
        val reading=slot.take(::load);slot.fill(::load)
        check(loads.get()==1){"The copy in use comes back, a second one is waste"}
        slot.put(reading)
        runCatching{Fixture().slot.take{error("no model")}}
        check(slot.take(::load)==reading)
    }
    Fixture().run {
        slot.hold(true)
        val started=CountDownLatch(1);val go=CountDownLatch(1)
        val filling=thread{slot.fill{started.countDown();go.await();load()}}
        started.await()
        var taken=0
        val reading=thread{taken=slot.take(::load)}
        slot.hold(false);slot.expire()
        go.countDown();filling.join();reading.join()
        check(loads.get()==1 && taken==1){"A reply during the load waits for it"}
    }
    Fixture().run {
        runCatching{slot.take{error("no model")}}
        slot.hold(true);slot.fill(::load)
        check(loads.get()==1){"A failed load does not count as a use"}
    }
    println("ModelSlotTest passed")
}
