// SPDX-License-Identifier: Apache-2.0
package android.content.pm

const val OWNER = "org.agentos.agent"
class ApplicationInfo {
    @JvmField var packageName = OWNER
    @JvmField var uid = 10279
    @JvmField var enabled = true
}

class ProviderInfo {
    @JvmField var authority = "$OWNER.systemcode"
    @JvmField var packageName = OWNER
    @JvmField var name = "$OWNER.home.SystemCodeProvider"
    @JvmField var enabled = true
    @JvmField var exported = true
    @JvmField var readPermission: String? = null
    @JvmField var writePermission: String? = null
    @JvmField var grantUriPermissions = false
    @JvmField var applicationInfo: ApplicationInfo? = ApplicationInfo()
}

class PackageManager {
    var info: ProviderInfo? = ProviderInfo()
    var packages: Array<String>? = arrayOf(OWNER)
    var signed = true
    var denied = false
    fun resolveContentProvider(authority: String, flags: Int): ProviderInfo? {
        check(authority == "$OWNER.systemcode" && flags == 0)
        if (denied) throw SecurityException()
        return info
    }
    fun getPackagesForUid(uid: Int): Array<String>? {
        check(uid == info!!.applicationInfo!!.uid)
        return packages
    }
    fun checkSignatures(first: String, second: String): Int {
        check(first == "android" && second == OWNER)
        return if (signed) 0 else -3
    }
}
