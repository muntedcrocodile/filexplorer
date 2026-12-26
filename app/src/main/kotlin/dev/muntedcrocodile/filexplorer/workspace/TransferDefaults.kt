// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import org.json.JSONObject

/** What a copy or move starts with. A move reads back what it copies whatever [verify] says. */
data class TransferDefaults(
    val keepTimes: Boolean = true,
    val keepPermissions: Boolean = true,
    val verify: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("keepTimes", keepTimes).put("keepPermissions", keepPermissions).put("verify", verify)

    companion object {
        /** A missing switch takes its default. For one that is not true or false, [unreadable] is called too. */
        fun fromJson(o: JSONObject, unreadable: () -> Unit = {}): TransferDefaults {
            val d = TransferDefaults()
            fun switch(name: String, default: Boolean) = when (val value = o.opt(name)) {
                null -> default
                is Boolean -> value
                else -> { unreadable(); default }
            }
            return TransferDefaults(switch("keepTimes", d.keepTimes), switch("keepPermissions", d.keepPermissions), switch("verify", d.verify))
        }
    }
}
