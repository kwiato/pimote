package io.github.kwiato.pimote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.kwiato.pimote.widget.Widgets
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(store: Store, modifier: Modifier, onLoggedOut: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(store.lastStatus) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    suspend fun refresh() {
        Pc.status(ctx).onSuccess { status = it; error = null }.onFailure {
            if ((it as? ApiException)?.code == "unauthorized") onLoggedOut() else error = errorText(ctx, it)
        }
    }

    fun act(action: String) {
        busy = true
        info = null
        scope.launch {
            Pc.act(ctx, action).onSuccess {
                status = store.lastStatus
                info = ctx.getString(R.string.action_sent, actionText(ctx, action))
                error = null
            }.onFailure { error = errorText(ctx, it) }
            busy = false
            delay(if (action == "wake") 10000 else 4000)
            refresh()
        }
    }

    // Poll while the screen is visible.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(5000)
            }
        }
    }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        VpnBanner()
        StatusCard(status, onRefresh = { scope.launch { refresh() } })
        Button(
            { act("wake") }, Modifier.fillMaxWidth().height(64.dp), enabled = !busy,
        ) {
            Icon(Icons.Filled.PowerSettingsNew, null)
            Text("  " + stringResource(R.string.action_wake), style = MaterialTheme.typography.titleMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ confirm = "sleep" }, Modifier.weight(1f).height(56.dp), enabled = !busy) {
                Icon(Icons.Filled.Bedtime, null)
                Text("  " + stringResource(R.string.action_sleep))
            }
            OutlinedButton(
                { confirm = "poweroff" }, Modifier.weight(1f).height(56.dp), enabled = !busy,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Filled.PowerOff, null)
                Text("  " + stringResource(R.string.action_poweroff))
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        info?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }

    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(if (action == "sleep") R.string.confirm_sleep_title else R.string.confirm_poweroff_title)) },
            text = if (action == "poweroff") ({ Text(stringResource(R.string.confirm_poweroff_text)) }) else null,
            confirmButton = { TextButton({ confirm = null; act(action) }) { Text(actionText(ctx, action)) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun StatusCard(status: PcStatus?, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    val state = status?.state ?: "unknown"
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp).background(Color(Widgets.dotColor(state)), CircleShape))
            Column(Modifier.weight(1f).padding(start = 16.dp)) {
                Text(stateText(ctx, state), style = MaterialTheme.typography.headlineSmall)
                if (status != null) {
                    val bits = buildList {
                        status.ping?.let { add(stringResource(if (it) R.string.detail_ping_yes else R.string.detail_ping_no)) }
                        add(if (status.usb.isEmpty()) stringResource(R.string.detail_no_usb) else stringResource(R.string.detail_usb, status.usb))
                    }
                    Text(bits.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onRefresh) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) }
        }
    }
}

/** Shown when no VPN is up: the Pi is reachable only through Tailscale. */
@Composable
fun VpnBanner() {
    val ctx = LocalContext.current
    var vpn by remember { mutableStateOf(Pc.vpnUp(ctx)) }
    var noApp by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                vpn = Pc.vpnUp(ctx)
                delay(3000)
            }
        }
    }
    if (vpn) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.VpnKey, null, tint = MaterialTheme.colorScheme.error)
                Text("  " + stringResource(R.string.vpn_off))
            }
            TextButton({ noApp = !Pc.openTailscale(ctx) }) { Text(stringResource(R.string.vpn_open)) }
            if (noApp) Text(stringResource(R.string.vpn_no_app), style = MaterialTheme.typography.bodySmall)
        }
    }
}
