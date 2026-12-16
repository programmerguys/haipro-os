// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * One loaded model between its uses, without Android. [later] starts the wait again after which [expire] is due, [stay]
 * ends it. A load blocks other loads but never [expire], [put] or [hold], so those may run on the main thread.
 */
class ModelSlot<T: Any>(private val unload: (T)->Unit,private val later: ()->Unit,private val stay: ()->Unit) {
    private val loading=Any()
    private var idle: T?=null
    private var used=0
    private var held=false

    /** Waits for a load under way instead of starting a second one. */
    fun take(load: ()->T): T=synchronized(loading) {
        val kept=synchronized(this){idle.also{idle=null}}
        (kept ?: load()).also{synchronized(this){used++}}
    }
    fun put(model: T) {
        synchronized(this){
            used--
            idle.also{idle=model;if(!held)later()}
        }?.let(unload)
    }
    /** Loads now, unless a copy is here or will come back through [put]. */
    fun fill(load: ()->T)=synchronized(loading) {
        if(synchronized(this){held && idle==null && used==0}) {
            val model=load()
            synchronized(this){idle=model;if(!held)later()}
        }
    }
    /** While held, a model without a use stays loaded. */
    fun hold(on: Boolean)=synchronized(this) {
        held=on
        if(on)stay() else if(idle!=null)later()
    }
    fun expire() { synchronized(this){if(held)null else idle.also{idle=null}}?.let(unload) }
}
