package io.github.kwiato.pimote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings: the version of pimote on the Pi and a button that updates it. */
@Composable
fun UpdateSection(store: Store) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<PiUpdate?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var updating by remember { mutableStateOf(false) }
    var checks by remember { mutableIntStateOf(0) }

    suspend fun load() = withContext(Dispatchers.IO) { runCatching { store.api().update() } }

    LaunchedEffect(checks) {
        load().onSuccess {
            info = it
            error = if (it.state == "failed") errorText(ctx, it.error) else null
            updating = it.state == "running"
        }.onFailure {
            // A Pi older than 2.1 does not know this address.
            error = if ((it as? ApiException)?.code == "http_404") ctx.getString(R.string.update_too_old) else errorText(ctx, it)
        }
    }
    LaunchedEffect(updating) {
        if (!updating) return@LaunchedEffect
        // pimote restarts during the update, so failed requests are expected.
        repeat(UPDATE_POLLS) {
            delay(2000)
            val u = load().getOrNull() ?: return@repeat
            info = u
            if (u.state != "running") {
                error = if (u.state == "failed") errorText(ctx, u.error) else null
                Pc.status(ctx)
                updating = false
                return@LaunchedEffect
            }
        }
        error = ctx.getString(R.string.err_update_timeout)
        updating = false
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.update_title), style = MaterialTheme.typography.titleMedium)
        val version = info?.version ?: store.lastStatus?.version.orEmpty()
        if (version.isNotEmpty()) Text(stringResource(R.string.settings_about, version))
        val u = info
        when {
            updating -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.update_running))
            }
            u != null && !u.supported -> Text(stringResource(R.string.update_too_old), style = MaterialTheme.typography.bodySmall)
            u != null && u.available -> Button({
                error = null
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { store.api().startUpdate() } }
                        .onSuccess { updating = true }
                        .onFailure { error = errorText(ctx, it) }
                }
            }) { Text(stringResource(R.string.update_to, u.latest)) }
            else -> {
                if (u != null) {
                    Text(
                        stringResource(if (u.latest.isEmpty()) R.string.update_unknown else R.string.update_latest),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedButton({ checks++ }) { Text(stringResource(R.string.update_check)) }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

// Two seconds apart: five minutes, of which a Zero needs well under one.
private const val UPDATE_POLLS = 150
