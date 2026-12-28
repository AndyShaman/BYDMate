package com.bydmate.app.ui.components

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledApp(val packageName: String, val label: String)

/**
 * Reusable app chooser. Used by Automation (with minimize toggle) and the
 * widget settings (without). `showMinimizeToggle = false` hides the
 * "minimize after launch" checkbox and skips emitting the parameter.
 */
@Composable
fun AppLaunchPickerDialog(
    currentPackage: String,
    onDismiss: () -> Unit,
    onSelect: (pkg: String, label: String) -> Unit,
    showMinimizeToggle: Boolean = false,
    initialMinimize: Boolean = false,
    onMinimizeChanged: ((Boolean) -> Unit)? = null,
    excludedPackages: Set<String> = emptySet(),
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val apps by produceState<List<InstalledApp>?>(initialValue = LaunchableAppsCache.peek(), context) {
        val cached = LaunchableAppsCache.peek()
        value = cached ?: withContext(Dispatchers.IO) { queryLaunchableApps(context) }
    }
    var search by remember { mutableStateOf("") }
    var minimize by remember { mutableStateOf(initialMinimize) }

    val filtered = remember(search, apps, excludedPackages) {
        val list = apps ?: return@remember emptyList()
        val q = search.trim().lowercase()
        val base = if (excludedPackages.isEmpty()) list else list.filter { it.packageName !in excludedPackages }
        if (q.isEmpty()) base
        else base.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedBorderColor = colors.accentGreen,
        unfocusedBorderColor = colors.cardBorder,
        focusedLabelColor = colors.accentGreen,
        unfocusedLabelColor = colors.textSecondary,
        cursorColor = colors.accentGreen,
    )

    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = { Text(stringResource(R.string.applauncher_title), color = colors.textPrimary, fontSize = 16.sp) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text(stringResource(R.string.applauncher_search_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showMinimizeToggle) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable {
                                minimize = !minimize
                                onMinimizeChanged?.invoke(minimize)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = minimize,
                            onCheckedChange = {
                                minimize = it
                                onMinimizeChanged?.invoke(it)
                            },
                            colors = CheckboxDefaults.colors(
                                checkedColor = colors.accentGreen,
                                uncheckedColor = colors.cardBorder,
                                checkmarkColor = colors.onAccent,
                            ),
                        )
                        Text(stringResource(R.string.applauncher_minimize_label), fontSize = 13.sp, color = colors.textPrimary)
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (apps == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = colors.accentGreen)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                    ) {
                        items(filtered, key = { it.packageName }, contentType = { "app" }) { app ->
                            val selected = app.packageName == currentPackage
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { onSelect(app.packageName, app.label) }
                                    .background(if (selected) colors.accentGreenBg else Color.Transparent)
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, fontSize = 14.sp, color = colors.textPrimary, maxLines = 1)
                                    Text(app.packageName, fontSize = 11.sp, color = colors.textMuted, maxLines = 1)
                                }
                            }
                        }
                        if (filtered.isEmpty()) {
                            item(key = "empty", contentType = "empty") {
                                Text(
                                    stringResource(R.string.applauncher_empty),
                                    color = colors.textMuted,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(8.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.applauncher_close_button), color = colors.textSecondary)
            }
        },
    )
}

/**
 * Multi-select sibling of [AppLaunchPickerDialog] — same installed-app list, but with a
 * checkbox per row and an explicit confirm. Selection is only committed through [onConfirm],
 * so Cancel leaves the stored set untouched.
 */
@Composable
fun MultiAppPickerDialog(
    title: String,
    selectedPackages: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val apps by produceState<List<InstalledApp>?>(initialValue = LaunchableAppsCache.peek(), context) {
        val cached = LaunchableAppsCache.peek()
        value = cached ?: withContext(Dispatchers.IO) { queryLaunchableApps(context) }
    }
    var search by remember { mutableStateOf("") }
    val selection = remember { mutableStateListOf<String>().apply { addAll(selectedPackages) } }

    val filtered = remember(search, apps) {
        val list = apps ?: return@remember emptyList()
        val q = search.trim().lowercase()
        if (q.isEmpty()) list
        else list.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedBorderColor = colors.accentGreen,
        unfocusedBorderColor = colors.cardBorder,
        focusedLabelColor = colors.accentGreen,
        unfocusedLabelColor = colors.textSecondary,
        cursorColor = colors.accentGreen,
    )

    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = { Text(title, color = colors.textPrimary, fontSize = 16.sp) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text(stringResource(R.string.applauncher_search_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                if (apps == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = colors.accentGreen)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                    ) {
                        items(filtered, key = { it.packageName }, contentType = { "app" }) { app ->
                            val checked = app.packageName in selection
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        if (checked) selection.remove(app.packageName)
                                        else selection.add(app.packageName)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        if (it) selection.add(app.packageName)
                                        else selection.remove(app.packageName)
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = colors.accentGreen,
                                        uncheckedColor = colors.cardBorder,
                                        checkmarkColor = colors.onAccent,
                                    ),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, fontSize = 14.sp, color = colors.textPrimary, maxLines = 1)
                                    Text(app.packageName, fontSize = 11.sp, color = colors.textMuted, maxLines = 1)
                                }
                            }
                        }
                        if (filtered.isEmpty()) {
                            item(key = "empty", contentType = "empty") {
                                Text(
                                    stringResource(R.string.applauncher_empty),
                                    color = colors.textMuted,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(8.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selection.toSet()) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_datasource_done), color = colors.accentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
            }
        },
    )
}

/**
 * Process-scoped TTL cache for launchable apps so reopening any app picker avoids
 * repeating `PackageManager.queryIntentActivities` + `loadLabel` Binder IPCs.
 */
internal object LaunchableAppsCache {
    const val TTL_MS: Long = 60_000L

    @Volatile
    private var cachedApps: List<InstalledApp>? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }

    /** Returns the cached list when fresh, or null on miss/expiry without doing IPC. */
    fun peek(): List<InstalledApp>? {
        val now = clockMs()
        val snapshot = cachedApps
        return if (snapshot != null && (now - cachedAtMs) in 0L until TTL_MS) snapshot else null
    }

    /** Returns the cached list when fresh, otherwise queries [PackageManager] and caches it. */
    fun get(context: Context): List<InstalledApp> {
        peek()?.let { return it }
        return synchronized(this) {
            peek()?.let { return it }
            val loaded = queryLaunchableAppsUncached(context)
            cachedApps = loaded
            cachedAtMs = clockMs()
            loaded
        }
    }

    internal fun clearForTest() {
        synchronized(this) {
            cachedApps = null
            cachedAtMs = 0L
            clockMs = { SystemClock.elapsedRealtime() }
        }
    }
}

fun queryLaunchableApps(context: Context): List<InstalledApp> = LaunchableAppsCache.get(context)

private fun queryLaunchableAppsUncached(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
    val resolved = pm.queryIntentActivities(intent, 0)
    val self = context.packageName
    return resolved
        .map { InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .filter { it.packageName != self }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
