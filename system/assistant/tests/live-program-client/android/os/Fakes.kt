// SPDX-License-Identifier: Apache-2.0
package android.os

import java.util.concurrent.atomic.AtomicInteger

object Process {
    var uid = 1000
    @JvmStatic fun myUid() = uid
}

class Looper {
    companion object {
        private val main = Looper()
        var onMain = false
        @JvmStatic fun myLooper() = if (onMain) main else null
        @JvmStatic fun getMainLooper() = main
    }
}

interface IBinder
class Binder : IBinder {
    companion object {
        private val cleared = ThreadLocal<Boolean>()
        val clears = AtomicInteger()
        val restores = AtomicInteger()
        fun cleared() = cleared.get() == true
        @JvmStatic fun clearCallingIdentity(): Long {
            check(!cleared())
            cleared.set(true)
            clears.incrementAndGet()
            return Thread.currentThread().id
        }
        @JvmStatic fun restoreCallingIdentity(token: Long) {
            check(cleared() && Thread.currentThread().id == token)
            cleared.set(false)
            restores.incrementAndGet()
        }
    }
}

class Bundle {
    private val map = mutableMapOf<String, Any>()
    fun putBinder(key: String, token: IBinder) { map[key] = token }
    fun putLong(key: String, value: Long) { map[key] = value }
    fun getLong(key: String) = map[key] as? Long ?: 0L
    fun putString(key: String, value: String) { map[key] = value }
    fun getString(key: String) = map[key] as? String
    fun getBinder(key: String) = map[key] as? IBinder
    fun size() = map.size
}
