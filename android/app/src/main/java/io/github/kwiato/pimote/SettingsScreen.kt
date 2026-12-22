package io.github.kwiato.pimote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(store: Store, modifier: Modifier, onLoggedOut: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(store.server) }
    var serverMsg by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<Devices?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun fail(e: Throwable) {
        if ((e as? ApiException)?.code == "unauthorized") onLoggedOut() else error = errorText(ctx, e)
    }

    fun loadDevices() {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { store.api().devices() } }
                .onSuccess { devices = it; error = null }.onFailure(::fail)
        }
    }
    LaunchedEffect(Unit) { loadDevices() }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.settings_server), style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            server, { server = it; serverMsg = null }, Modifier.fillMaxWidth(), singleLine = true,
            supportingText = { Text(stringResource(R.string.login_server_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                // Test against the typed address with the current token; save only if it answers.
                val base = normalizeServer(server)
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { Api(base, store.token).status() } }
                        .onSuccess {
                            store.server = base
                            server = base
                            serverMsg = ctx.getString(R.string.settings_test_ok, it.version)
                            Pc.status(ctx)
                        }
                        .onFailure { serverMsg = errorText(ctx, it) }
                }
            }) { Text(stringResource(R.string.settings_test)) }
        }
        serverMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        HorizontalDivider()
        Text(stringResource(R.string.settings_tailscale), style = MaterialTheme.typography.titleMedium)
        if (Pc.vpnUp(ctx)) Text(stringResource(R.string.vpn_on)) else VpnBanner()
        TextButton({ if (!Pc.openTailscale(ctx)) error = ctx.getString(R.string.vpn_no_app) }) {
            Text(stringResource(R.string.vpn_open))
        }

        HorizontalDivider()
        var lock by remember { mutableStateOf(store.appLock) }
        val lockAvailable = AppLock.available(ctx)
        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_lock)) },
            supportingContent = {
                Text(stringResource(if (lockAvailable) R.string.settings_lock_text else R.string.settings_lock_unavailable))
            },
            trailingContent = {
                Switch(lock && lockAvailable, { lock = it; store.appLock = it }, enabled = lockAvailable)
            },
        )

        HorizontalDivider()
        Text(stringResource(R.string.settings_devices), style = MaterialTheme.typography.titleMedium)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        devices?.let { d ->
            d.devices.forEach { dev ->
                val mine = dev.id == d.current
                ListItem(
                    headlineContent = { Text(dev.name + if (mine) " (" + stringResource(R.string.settings_this_device) + ")" else "") },
                    supportingContent = { Text(stringResource(R.string.settings_since, dev.created.take(10))) },
                    trailingContent = {
                        if (!mine) TextButton({
                            scope.launch {
                                withContext(Dispatchers.IO) { runCatching { store.api().revoke(dev.id) } }.onFailure(::fail)
                                loadDevices()
                            }
                        }) { Text(stringResource(R.string.settings_log_out_device)) }
                    },
                )
            }
        }

        HorizontalDivider()
        OutlinedButton({
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { store.api().logout() } }
                onLoggedOut()
            }
        }) { Text(stringResource(R.string.settings_logout), color = MaterialTheme.colorScheme.error) }
        store.lastStatus?.version?.takeIf { it.isNotEmpty() }?.let {
            Text(stringResource(R.string.settings_about, it), style = MaterialTheme.typography.bodySmall)
        }
    }
}
