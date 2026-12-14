// SPDX-License-Identifier: Apache-2.0
package android.content

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import java.util.concurrent.atomic.AtomicInteger

class Context {
    var packageName = "org.agentos.assistant"
    val packageManager = PackageManager()
    val contentResolver = ContentResolver()
}

class ContentResolver {
    val calls = AtomicInteger()
    val releases = AtomicInteger()
    fun acquireUnstableContentProviderClient(authority: String): ContentProviderClient {
        check(authority == "org.agentos.agent.systemcode")
        check(Binder.cleared())
        return ContentProviderClient(this)
    }
    var reply: (String) -> Bundle? = { null }
    var token: IBinder? = null
    var sequence = 0L
    var methodName: String? = null
    var payload: String? = null
    fun call(uri: Uri, method: String, arg: String, extras: Bundle): Bundle? {
        calls.incrementAndGet()
        check(uri.toString() == "content://org.agentos.agent.systemcode")
        check(method == "invokeOwner" || method == "withdrawOwner")
        check(Binder.cleared() && extras.size() == 2)
        token = checkNotNull(extras.getBinder("session"))
        sequence = extras.getLong("sequence")
        check(sequence > 0)
        methodName = method
        payload = arg
        return reply(arg)
    }
}

class ContentProviderClient(private val owner: ContentResolver) : AutoCloseable {
    fun call(method: String, arg: String, extras: Bundle?): Bundle? {
        check(method == "agyContext" && extras == null && Binder.cleared())
        owner.calls.incrementAndGet()
        return owner.reply(arg)
    }
    override fun close() { owner.releases.incrementAndGet() }
}
