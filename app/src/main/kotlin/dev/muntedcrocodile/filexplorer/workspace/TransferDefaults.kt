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
        fun fromJson(o: JSONObject): TransferDefaults {
            val d = TransferDefaults()
            return TransferDefaults(o.optBoolean("keepTimes", d.keepTimes), o.optBoolean("keepPermissions", d.keepPermissions),
                o.optBoolean("verify", d.verify))
        }
    }
}
