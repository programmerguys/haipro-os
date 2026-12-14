// SPDX-License-Identifier: Apache-2.0
package android.net

class Uri(private val value: String) {
    companion object { @JvmStatic fun parse(value: String) = Uri(value) }
    override fun toString() = value
}
