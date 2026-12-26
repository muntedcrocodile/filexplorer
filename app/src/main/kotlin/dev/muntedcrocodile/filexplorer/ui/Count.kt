// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

/** "0 items", "1 item", "2 items". Give [many] when the plural is not the noun with an s. */
internal fun count(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"
