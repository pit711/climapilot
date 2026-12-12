package com.climapilot.free.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.climapilot.free.AcViewModel
import com.climapilot.free.R
import com.climapilot.free.midea.MideaDevice
import kotlinx.coroutines.launch

/**
 * EN: Recovery when no cloud hands out a token (NetHome Plus answers 9999 since late August 2026):
 *     sign in with the user's own Midea account (MSmartHome app), or paste token + key from an
 *     existing local setup such as Home Assistant. The password is never stored.
 * DE: Ausweg, wenn keine Cloud ein Token herausgibt (NetHome Plus antwortet seit Ende August 2026 mit
 *     9999): mit dem eigenen Midea-Konto (MSmartHome-App) anmelden oder Token + Schlüssel aus einer
 *     bestehenden lokalen Einrichtung wie Home Assistant einfügen. Das Passwort wird nie gespeichert.
 */
@Composable
fun MideaAccountDialog(vm: AcViewModel, device: MideaDevice) {
    val scope = rememberCoroutineScope()
    var manual by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val isHex = { s: String -> s.isNotEmpty() && s.length % 2 == 0 && s.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } }
    val valid = if (manual) isHex(token.trim()) && isHex(key.trim()) else account.contains("@") && password.isNotEmpty()

    fun submit() {
        if (!valid || working) return
        if (manual) {
            vm.useManualCreds(device, token, key)
            return
        }
        working = true
        errorText = null
        scope.launch {
            val err = vm.connectWithMideaAccount(device, account, password)
            working = false
            password = ""
            errorText = err
        }
    }

    AlertDialog(
        onDismissRequest = { if (!working) vm.dismissAccountLogin() },
        title = { Text(stringResource(if (manual) R.string.account_manual else R.string.account_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(if (manual) R.string.account_manual_hint else R.string.account_intro, device.name),
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(12.dp))
                if (manual) {
                    OutlinedTextField(
                        value = token, onValueChange = { token = it.trim() },
                        label = { Text(stringResource(R.string.account_token)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = key, onValueChange = { key = it.trim() },
                        label = { Text(stringResource(R.string.account_key)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = account, onValueChange = { account = it.trim() },
                        label = { Text(stringResource(R.string.account_email)) }, singleLine = true,
                        enabled = !working,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text(stringResource(R.string.account_password)) }, singleLine = true,
                        enabled = !working,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { submit() }),
                    )
                }
                errorText?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = { manual = !manual; errorText = null }, enabled = !working) {
                    Text(stringResource(if (manual) R.string.account_use_login else R.string.account_manual))
                }
            }
        },
        confirmButton = {
            if (working) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = { submit() }, enabled = valid) {
                    Text(stringResource(if (manual) R.string.account_connect else R.string.account_sign_in))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.dismissAccountLogin() }, enabled = !working) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
