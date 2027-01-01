// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults

// The whole row is the control: a tap on the label works, and TalkBack reads the label, role and
// state as one stop. The inner control gets no callback, or it would be a second, unnamed stop.

/** A checkbox with its label. */
@Composable
internal fun CheckRow(label: String, checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    CheckRow(checked, onChange, modifier, enabled) { Text(label, fontSize = 11.sp) }

/** A checkbox with more than plain text beside it. */
@Composable
internal fun CheckRow(checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: @Composable () -> Unit) {
    Row(modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, enabled = enabled, modifier = Modifier.padding(horizontal = 12.dp))
        label()
    }
}

/** One of several choices. Put `Modifier.selectableGroup()` on the parent of the rows. */
@Composable
internal fun ChoiceRow(selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: @Composable () -> Unit) {
    Row(modifier.heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, enabled = enabled, modifier = Modifier.padding(horizontal = 12.dp))
        label()
    }
}

@Composable
internal fun ChoiceRow(label: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) =
    ChoiceRow(selected, onClick, modifier, enabled) { Text(label, fontSize = 11.sp) }

/** What a copy or move keeps and checks, as rows for a list. With [moving], the last one cannot be changed. */
internal fun transferRows(now: TransferDefaults, moving: Boolean = false, change: ((TransferDefaults) -> TransferDefaults) -> Unit) = listOf<@Composable () -> Unit>(
    { CheckRow("Keep modification times where supported", now.keepTimes, Modifier.fillMaxWidth()) { on -> change { it.copy(keepTimes = on) } } },
    { CheckRow("Keep permissions where possible", now.keepPermissions, Modifier.fillMaxWidth()) { on -> change { it.copy(keepPermissions = on) } } },
    {
        CheckRow(if (moving) "Verify by SHA-256: a move always verifies what it copies" else "Verify copies by SHA-256 read-back",
            moving || now.verify, Modifier.fillMaxWidth(), enabled = !moving) { on -> change { it.copy(verify = on) } }
    },
)
