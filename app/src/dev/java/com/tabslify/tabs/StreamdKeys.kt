package com.tabslify.tabs

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabslify.R
import com.tabslify.core.ui.TextPrimary

private data class KeyEntry(
    val label: String,
    val sequence: List<Pair<Int, Boolean>>
)

private fun single(code: Int): List<Pair<Int, Boolean>> =
    listOf(code to true, code to false)

private fun withModifier(modifierKey: Int, code: Int): List<Pair<Int, Boolean>> =
    listOf(
        modifierKey to true,
        code to true,
        code to false,
        modifierKey to false
    )

private fun withTwoModifiers(
    first: Int,
    second: Int,
    code: Int
): List<Pair<Int, Boolean>> = listOf(
    first to true,
    second to true,
    code to true,
    code to false,
    second to false,
    first to false
)

@Composable
fun StreamdKeysDialog(
    onClose: () -> Unit,
    onSequence: (List<Pair<Int, Boolean>>) -> Unit
) {
    val ctrlKey = KeyEvent.KEYCODE_CTRL_LEFT
    val altKey = KeyEvent.KEYCODE_ALT_LEFT
    val metaKey = KeyEvent.KEYCODE_META_LEFT
    val entries = listOf(
        KeyEntry("Esc", single(KeyEvent.KEYCODE_ESCAPE)),
        KeyEntry("Tab", single(KeyEvent.KEYCODE_TAB)),
        KeyEntry("Enter", single(KeyEvent.KEYCODE_ENTER)),
        KeyEntry("⌫", single(KeyEvent.KEYCODE_DEL)),
        KeyEntry("Entf", single(KeyEvent.KEYCODE_FORWARD_DEL)),
        KeyEntry("↑", single(KeyEvent.KEYCODE_DPAD_UP)),
        KeyEntry("↓", single(KeyEvent.KEYCODE_DPAD_DOWN)),
        KeyEntry("←", single(KeyEvent.KEYCODE_DPAD_LEFT)),
        KeyEntry("→", single(KeyEvent.KEYCODE_DPAD_RIGHT)),
        KeyEntry("Home", single(KeyEvent.KEYCODE_MOVE_HOME)),
        KeyEntry("End", single(KeyEvent.KEYCODE_MOVE_END)),
        KeyEntry("PgUp", single(KeyEvent.KEYCODE_PAGE_UP)),
        KeyEntry("PgDn", single(KeyEvent.KEYCODE_PAGE_DOWN)),
        KeyEntry("F1", single(KeyEvent.KEYCODE_F1)),
        KeyEntry("F2", single(KeyEvent.KEYCODE_F2)),
        KeyEntry("F3", single(KeyEvent.KEYCODE_F3)),
        KeyEntry("F4", single(KeyEvent.KEYCODE_F4)),
        KeyEntry("F5", single(KeyEvent.KEYCODE_F5)),
        KeyEntry("F6", single(KeyEvent.KEYCODE_F6)),
        KeyEntry("F7", single(KeyEvent.KEYCODE_F7)),
        KeyEntry("F8", single(KeyEvent.KEYCODE_F8)),
        KeyEntry("F9", single(KeyEvent.KEYCODE_F9)),
        KeyEntry("F10", single(KeyEvent.KEYCODE_F10)),
        KeyEntry("F11", single(KeyEvent.KEYCODE_F11)),
        KeyEntry("F12", single(KeyEvent.KEYCODE_F12)),
        KeyEntry(
            "Strg+Alt+Entf",
            withTwoModifiers(ctrlKey, altKey, KeyEvent.KEYCODE_FORWARD_DEL)
        ),
        KeyEntry("Alt+Tab", withModifier(altKey, KeyEvent.KEYCODE_TAB)),
        KeyEntry("Alt+F2", withModifier(altKey, KeyEvent.KEYCODE_F2)),
        KeyEntry("Alt+F4", withModifier(altKey, KeyEvent.KEYCODE_F4)),
        KeyEntry("Super", single(metaKey)),
        KeyEntry("Strg+C", withModifier(ctrlKey, KeyEvent.KEYCODE_C)),
        KeyEntry("Strg+V", withModifier(ctrlKey, KeyEvent.KEYCODE_V)),
        KeyEntry("Strg+X", withModifier(ctrlKey, KeyEvent.KEYCODE_X)),
        KeyEntry("Strg+Z", withModifier(ctrlKey, KeyEvent.KEYCODE_Z)),
        KeyEntry("Win+L", withModifier(metaKey, KeyEvent.KEYCODE_L)),
        KeyEntry("Druck", single(KeyEvent.KEYCODE_SYSRQ))
    )

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.stream_tasten)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                entries.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        row.forEach { entry ->
                            Button(
                                onClick = { onSequence(entry.sequence) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(
                                    horizontal = 2.dp,
                                    vertical = 6.dp
                                )
                            ) {
                                Text(
                                    text = entry.label,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    fontSize = 10.sp
                                )
                            }
                        }
                        repeat(3 - row.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.abbrechen))
            }
        }
    )
}
