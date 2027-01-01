package org.agentos.agent.live.local

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Android 17 drops an app's packets to the local network until the user allows them. The app only sees a timeout.
 * Addresses in a VPN are not affected.
 */
internal object LanPermission {
    const val NAME = "android.permission.ACCESS_LOCAL_NETWORK"

    fun granted(context: Context) = Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(NAME) == PackageManager.PERMISSION_GRANTED
}
