// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

private const val RATE=16000
private fun loudness(samples: FloatArray,from: Int,count: Int): Float {
    var sum=0f
    for(i in from until from+count)sum+=samples[i]*samples[i]
    return sqrt(sum/count)
}

fun main() {
    val tone=FloatArray(RATE*2){(.5*sin(2*PI*200*it/RATE)).toFloat()}
    check(stretch(tone,RATE,1f)===tone)
    for(speed in listOf(1.1f,1.2f,1.5f,2f)) {
        val fast=stretch(tone,RATE,speed)
        check(abs(fast.size-tone.size/speed)<=RATE/50){"$speed: ${fast.size} samples"}
        // Faster, not higher: the same 200 waves in a second, and as loud.
        val second=fast.copyOfRange(2000,2000+RATE/2)
        val waves=(1 until second.size).count{second[it-1]<0 && second[it]>=0}
        check(waves in 98..102){"$speed: $waves waves in half a second"}
        check(loudness(second,0,second.size) in .33f.. .38f)
        // Twelve syllables of 80 ms with pauses: none is lost.
        val words=FloatArray(RATE*12/5){if(it/(RATE/5)<12 && it%(RATE/5)<RATE*8/100)(.5*sin(2*PI*180*it/RATE)).toFloat() else 0f}
        val quick=stretch(words,RATE,speed)
        val block=RATE/100
        val loud=(0 until quick.size/block).map{loudness(quick,it*block,block)>.1f}
        val heard=loud.indices.count{loud[it] && (it==0 || !loud[it-1])}
        check(heard==12){"$speed: $heard of 12 syllables"}
    }
    check(stretch(FloatArray(100),RATE,1.5f).size==100)
    val long=FloatArray(RATE*10){tone[it%tone.size]}
    val started=System.nanoTime();stretch(long,RATE,1.5f)
    println("TimeStretch tests passed; 10 s of speech in ${(System.nanoTime()-started)/1_000_000} ms")
}
