package org.julsz.smnt

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    client: HttpClient,
    onLogin: (UserDto) -> Unit,
    serverMode: String = ServerMode.LOCALHOST,
    onServerModeChange: (String) -> Unit = {},
    customServerUrl: String = "",
    onCustomServerUrlChange: (String) -> Unit = {},
    savedPasswords: Map<String, String> = emptyMap(),
    onPasswordSaved: (email: String, password: String) -> Unit = { _, _ -> },
    onForgetPassword: (email: String) -> Unit = {},
    lastEmail: String = "",
    // App-update controls — surfaced here so staff can update even when the server is unreachable.
    appVersionName: String? = null,
    updateInfo: AppUpdateInfo? = null,
    updateChecking: Boolean = false,
    updateError: String? = null,
    updateDownloadProgress: Float? = null,
    updateManualOnly: Boolean = false,
    onCheckForUpdate: () -> Unit = {},
    onDownloadAndInstallUpdate: () -> Unit = {}
) {
    var email        by remember { mutableStateOf(lastEmail) }
    var password     by remember { mutableStateOf(savedPasswords[lastEmail].orEmpty()) }
    var rememberPw   by remember { mutableStateOf(savedPasswords.containsKey(lastEmail)) }
    var loggingIn    by remember { mutableStateOf(false) }
    var error        by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    // Auto-shown once per app launch when a newer release exists; "Later" hides it for the session.
    var updateAlertDismissed by remember { mutableStateOf(false) }

    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    val serverReady = serverMode != ServerMode.CUSTOM || normalizeServerUrl(customServerUrl) != null

    fun attemptLogin() {
        val addr = email.trim()
        if (addr.isEmpty() || password.isEmpty()) return
        error = null
        loggingIn = true
        scope.launch {
            try {
                val response = client.post("$BASE_URL/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody(LoginRequest(addr, password))
                }
                when (response.status) {
                    HttpStatusCode.OK -> {
                        AuthSession.set(addr, password)
                        if (rememberPw) onPasswordSaved(addr, password) else onForgetPassword(addr)
                        onLogin(response.body<UserDto>())
                    }
                    HttpStatusCode.TooManyRequests -> error = s.loginTooManyAttempts
                    else -> error = s.loginInvalidCredentials
                }
            } catch (e: Exception) {
                error = "Could not reach server: ${e.message}"
            } finally {
                loggingIn = false
            }
        }
    }

    if (updateInfo != null && !updateAlertDismissed) {
        AlertDialog(
            onDismissRequest = { updateAlertDismissed = true },
            title = { Text(s.updateAlertTitle, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(
                        s.settingsUpdateAvailable(updateInfo.latestVersionName),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (appVersionName != null) {
                        Text(
                            "${s.settingsVersion}: $appVersionName",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    if (updateInfo.releaseNotes.isNotBlank()) {
                        Text(
                            updateInfo.releaseNotes,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    if (updateDownloadProgress != null) {
                        LinearProgressIndicator(
                            progress = { updateDownloadProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onDownloadAndInstallUpdate,
                    enabled = updateDownloadProgress == null
                ) {
                    Text(if (updateManualOnly) s.settingsViewRelease else s.settingsDownloadAndInstall)
                }
            },
            dismissButton = {
                TextButton(onClick = { updateAlertDismissed = true }) { Text(s.updateAlertLater) }
            }
        )
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text(s.settingsServer, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    val serverOptions = listOf(
                        ServerMode.LOCALHOST to s.settingsServerLocalhost,
                        ServerMode.CUSTOM    to s.settingsServerCustom
                    )
                    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(cs.surfaceVariant)) {
                        serverOptions.forEach { (mode, label) ->
                            val selected = serverMode == mode
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) cs.primary else Color.Transparent)
                                    .clickable(enabled = !selected) { onServerModeChange(mode) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) cs.onPrimary else cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (serverMode == ServerMode.CUSTOM) {
                        val urlError = s.settingsServerInvalidUrl.takeIf {
                            customServerUrl.isNotBlank() && normalizeServerUrl(customServerUrl) == null
                        }
                        OutlinedTextField(
                            value = customServerUrl,
                            onValueChange = onCustomServerUrlChange,
                            label = { Text(s.settingsServerCustomUrl) },
                            placeholder = { Text("https://example.com") },
                            singleLine = true,
                            isError = urlError != null,
                            supportingText = urlError?.let { { Text(it) } },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    HorizontalDivider(color = cs.outlineVariant)

                    Text(s.settingsAbout, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                    if (appVersionName != null) {
                        Text(
                            "${s.settingsVersion}: $appVersionName",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    when {
                        updateDownloadProgress != null ->
                            LinearProgressIndicator(
                                progress = { updateDownloadProgress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        updateInfo != null -> {
                            Text(
                                s.settingsUpdateAvailable(updateInfo.latestVersionName),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Button(
                                onClick = onDownloadAndInstallUpdate,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (updateManualOnly) s.settingsViewRelease else s.settingsDownloadAndInstall)
                            }
                        }
                        else -> {
                            if (updateError != null) {
                                Text(
                                    s.settingsUpdateCheckFailed,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.error
                                )
                            } else if (!updateChecking) {
                                Text(
                                    s.settingsUpToDate,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = onCheckForUpdate,
                                enabled = !updateChecking,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (updateChecking) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                } else {
                                    Text(s.settingsCheckForUpdates)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) { Text("OK") }
            }
        )
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(cs.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
        Card(
            modifier  = Modifier.width(400.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            border    = BorderStroke(1.dp, cs.outlineVariant),
            colors    = CardDefaults.cardColors(containerColor = cs.surface),
            shape     = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(36.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        s.appName,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = cs.primary
                    )
                    Text(
                        s.loginSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                }

                HorizontalDivider(color = cs.outlineVariant)

                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    OutlinedTextField(
                        value = email,
                        onValueChange = {
                            email = it
                            error = null
                            // Offer the remembered password when the email matches a saved one.
                            savedPasswords[it.trim()]?.let { pw -> password = pw; rememberPw = true }
                        },
                        label = { Text(s.loginEmailLabel) },
                        singleLine = true,
                        enabled = !loggingIn,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; error = null },
                        label = { Text(s.loginPasswordLabel) },
                        singleLine = true,
                        enabled = !loggingIn,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(enabled = !loggingIn) { rememberPw = !rememberPw }
                    ) {
                        Checkbox(checked = rememberPw, onCheckedChange = { rememberPw = it }, enabled = !loggingIn)
                        Text(s.loginRememberPassword, style = MaterialTheme.typography.bodyMedium)
                    }

                    if (!serverReady) {
                        Text(s.settingsServerInvalidUrl, color = cs.error, style = MaterialTheme.typography.bodySmall)
                    }
                    error?.let {
                        Text(it, color = cs.error, style = MaterialTheme.typography.bodySmall)
                    }

                    Button(
                        onClick = ::attemptLogin,
                        enabled = email.isNotBlank() && password.isNotBlank() && !loggingIn && serverReady,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        if (loggingIn) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = cs.onPrimary, strokeWidth = 2.dp)
                        } else {
                            Text(s.loginEnter, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
        }

        Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopEnd) {
            TextButton(
                onClick = { showSettings = true },
                modifier = Modifier.padding(12.dp)
            ) {
                Text("⚙", style = MaterialTheme.typography.titleMedium, color = cs.onSurfaceVariant)
            }
        }
    }
}
