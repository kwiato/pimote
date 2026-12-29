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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
    // The command in progress and its outcome live in Store, shared with the tile and the widgets.
    val change by Pc.changes.collectAsState()
    val status = remember(change) { store.lastStatus }
    val busy = remember(change) { store.busy }
    val commandError = remember(change) { store.lastError }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        Pc.status(ctx).onSuccess { error = null }.onFailure {
            if ((it as? ApiException)?.code == "unauthorized") onLoggedOut() else error = errorText(ctx, it)
        }
    }

    fun act(action: String) {
        info = null
        error = null
        Pc.start(ctx, action)
    }

    fun cancel(waiting: Boolean) {
        scope.launch {
            Pc.cancel(ctx).onSuccess { sent ->
                info = if (waiting) ctx.getString(if (sent) R.string.job_too_late else R.string.job_cancelled) else null
            }.onFailure { error = errorText(ctx, it) }
        }
    }

    // Poll while the screen is visible.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(if (store.busy != null) 2000 else 5000)
            }
        }
    }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        VpnBanner()
        StatusCard(status, Pc.shownState(store), busy, onRefresh = { scope.launch { refresh() } })
        busy?.let { BusyCard(it, onCancel = { cancel(it.waiting) }) }
        Button(
            { act("wake") }, Modifier.fillMaxWidth().height(64.dp), enabled = busy == null,
        ) {
            Icon(Icons.Filled.PowerSettingsNew, null)
            Text("  " + stringResource(R.string.action_wake), style = MaterialTheme.typography.titleMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ confirm = "sleep" }, Modifier.weight(1f).height(56.dp), enabled = busy == null) {
                Icon(Icons.Filled.Bedtime, null)
                Text("  " + stringResource(R.string.action_sleep))
            }
            OutlinedButton(
                { confirm = "poweroff" }, Modifier.weight(1f).height(56.dp), enabled = busy == null,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Filled.PowerOff, null)
                Text("  " + stringResource(R.string.action_poweroff))
            }
        }
        (commandError?.let { errorText(ctx, it) } ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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

/** The command in progress, with a way out of it. */
@Composable
fun BusyCard(busy: Busy, onCancel: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(busy) {
        while (true) {
            now = System.currentTimeMillis()
            delay(200)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val left = ((busy.until - now + 999) / 1000).toInt().coerceAtLeast(0)
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        !busy.waiting || busy.local -> actionText(LocalContext.current, busy.action)
                        busy.action == "sleep" -> stringResource(R.string.job_sleep_in, left)
                        else -> stringResource(R.string.job_poweroff_in, left)
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (busy.action != Pc.CHECK) {
                    Text(
                        stringResource(
                            when {
                                busy.local -> R.string.job_sending
                                busy.waiting -> R.string.job_can_cancel
                                busy.action == "wake" -> R.string.job_until_ping
                                else -> R.string.job_until_no_ping
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Until the Pi confirms the command there is nothing to cancel there.
            IconButton(onCancel, enabled = !busy.local) {
                Icon(Icons.Filled.Close, stringResource(if (busy.waiting) R.string.cancel else R.string.job_stop_waiting))
            }
        }
    }
}

@Composable
fun StatusCard(status: PcStatus?, state: String, busy: Busy?, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            if (busy == null) {
                Box(Modifier.size(16.dp).background(Color(Widgets.dotColor(state)), CircleShape))
            } else {
                CircularProgressIndicator(Modifier.size(16.dp), color = Color(Widgets.dotColor(state)), strokeWidth = 2.dp)
            }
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
