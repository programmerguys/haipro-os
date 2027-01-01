// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Speaks faster without dropping syllables (WSOLA). The model shortens every sound when it is asked for speed, and above
 * 1.1 it leaves unstressed syllables out.
 */
internal fun stretch(samples: FloatArray,rate: Int,speed: Float): FloatArray {
    if(speed==1f || samples.size<rate/10)return samples
    val half=rate*12/1000
    val search=rate*8/1000
    val window=FloatArray(2*half){(.5-.5*cos(PI*(it+.5)/half)).toFloat()}
    fun at(i: Int)=if(i in samples.indices)samples[i] else 0f
    val frames=(samples.size/speed).toInt()/half
    val out=FloatArray((frames+1)*half)
    var from=0
    for(frame in 0 until frames) {
        val want=(frame*half*speed).toInt()
        if(frame>0) {
            // The place near [want] that goes on most like the last piece.
            val next=from+half
            var best=Float.NEGATIVE_INFINITY
            var pick=want
            for(start in want-search..want+search) {
                var product=0f
                var energy=1e-6f
                for(i in 0 until half){val value=at(start+i);product+=at(next+i)*value;energy+=value*value}
                val score=product/sqrt(energy)
                if(score>best){best=score;pick=start}
            }
            from=pick
        }
        for(i in 0 until 2*half){val to=frame*half+i;if(to<out.size)out[to]+=at(from+i)*window[i]}
    }
    return out
}
