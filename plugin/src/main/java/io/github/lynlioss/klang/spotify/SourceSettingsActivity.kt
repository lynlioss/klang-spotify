@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package io.github.lynlioss.klang.spotify

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.format.Formatter
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlin.coroutines.resume

private enum class SyncSettingsPage { Main, Spotify, Playback, Qobuz }

/** Opened from the plugin's detail settings. The browser and secrets live in this APK. */
class SourceSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val preferences = getSharedPreferences("source_preferences", MODE_PRIVATE)
        if (intent.hasExtra("klang.theme")) preferences.edit()
            .putString("theme", intent.getStringExtra("klang.theme"))
            .putBoolean("dynamicColor", intent.getBooleanExtra("klang.dynamicColor", false)).apply()
        val theme = preferences.getString("theme", "system") ?: "system"
        val dark = theme == "dark" || theme == "system" &&
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val systemBars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
        enableEdgeToEdge(statusBarStyle = systemBars, navigationBarStyle = systemBars)
        setContent {
            SourceTheme(this, theme, preferences.getBoolean("dynamicColor", false)) {
                val background = MaterialTheme.colorScheme.surface.toArgb()
                SideEffect { window.setBackgroundDrawable(ColorDrawable(background)) }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { SettingsContent() }
            }
        }
    }

    @Composable
    private fun SettingsContent() {
        val prefs = remember { getSharedPreferences("source_preferences", MODE_PRIVATE) }
        val scope = rememberCoroutineScope()
        var page by rememberSaveable { mutableStateOf(SyncSettingsPage.Main) }
        var profile by remember { mutableStateOf<String?>(null) }
        var avatar by remember { mutableStateOf<String?>(null) }
        var qobuzProfile by remember { mutableStateOf<String?>(null) }
        var youtubeSession by remember { mutableStateOf(false) }
        var qobuzReady by remember { mutableStateOf(false) }
        var login by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var source by remember { mutableStateOf(playbackPreference(prefs.getString("source", null), false)) }
        var quality by remember { mutableIntStateOf(prefs.getInt("qobuzFormat", 27)) }
        var appId by remember { mutableStateOf("") }
        var appSecret by remember { mutableStateOf("") }
        var savedAppSecret by remember { mutableStateOf(false) }
        var email by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        val cacheSettings = remember { PlaybackCacheSettings(this@SourceSettingsActivity, intent.getStringExtra("klang.cacheBridge")) }
        var cache by remember { mutableStateOf<PlaybackCacheStats?>(null) }
        var clearingCache by remember { mutableStateOf(false) }
        var cacheMessage by remember { mutableStateOf<String?>(null) }
        var confirmSpotifyLogout by remember { mutableStateOf(false) }
        var confirmClearCache by remember { mutableStateOf(false) }

        suspend fun refresh() = withContext(Dispatchers.IO) {
            val vault = AccountVault.get(this@SourceSettingsActivity)
            vault.snapshot(listOf("spotify_profile", "spotify_avatar", "qobuz_profile", "qobuz_app_id", "qobuz_app_secret", "qobuz_token"))
        }
        suspend fun loadAccounts() {
            val stored = refresh()
            youtubeSession = withContext(Dispatchers.IO) { YouTubeSession.connected(this@SourceSettingsActivity) }
            profile = stored["spotify_profile"]; avatar = stored["spotify_avatar"]
            qobuzProfile = stored["qobuz_profile"]; appId = stored["qobuz_app_id"].orEmpty()
            qobuzReady = listOf("qobuz_app_id", "qobuz_app_secret", "qobuz_token").all { !stored[it].isNullOrBlank() }
            savedAppSecret = !stored["qobuz_app_secret"].isNullOrBlank()
            source = playbackPreference(prefs.getString("source", null), qobuzReady)
            prefs.edit().putString("source", source).apply()
        }
        val chooseSession = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                busy = true; error = null
                try {
                    withContext(Dispatchers.IO) {
                        val jar = requireNotNull(contentResolver.openInputStream(uri)).use { youtubeCookieJar(it) }
                        YouTubeSession.save(this@SourceSettingsActivity, jar)
                    }
                    youtubeSession = true
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: IllegalArgumentException) { error = e.message }
                catch (_: Exception) { error = "Couldn’t read the YouTube session file." }
                finally { busy = false }
            }
        }
        LaunchedEffect(Unit) {
            try {
                loadAccounts()
                BackgroundLibrary.schedule(this@SourceSettingsActivity)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "Couldn't open the encrypted account store. Reinstall the plugin to reset it." }
            if (profile != null) try {
                withContext(Dispatchers.IO) { withTimeout(10_000) { SpotifySession.refreshProfile(this@SourceSettingsActivity) } }
                val stored = refresh()
                profile = stored["spotify_profile"]; avatar = stored["spotify_avatar"]
            } catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive() }
            catch (_: Exception) { /* Stored account information remains available offline. */ }
        }
        LaunchedEffect(login) {
            if (!login) while (isActive) {
                try { cache = withContext(Dispatchers.IO) { cacheSettings.stats() } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { cacheMessage = "Couldn't read cache storage. Try again." }
                delay(2_000)
            }
        }
        BackHandler(login || page != SyncSettingsPage.Main) {
            if (login) login = false else page = SyncSettingsPage.Main
        }
        if (login) {
            SpotifyLoginScreen(busy, { login = false }, ::clearBrowserData) { dc, key ->
                if (!busy) {
                    busy = true; error = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { SpotifySession.connect(this@SourceSettingsActivity, dc, key) }
                            loadAccounts(); login = false
                        } catch (_: CancellationException) { throw CancellationException() }
                        catch (_: Exception) { error = "Spotify couldn't verify this login. Finish signing in, then try again."; login = false }
                        finally { clearBrowserData(); busy = false }
                    }
                }
            }
            return
        }

        val scheme = MaterialTheme.motionScheme
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState != SyncSettingsPage.Main
                (slideInHorizontally(scheme.defaultSpatialSpec()) { if (forward) it / 4 else -it / 4 } +
                    fadeIn(scheme.defaultEffectsSpec())) togetherWith
                    (slideOutHorizontally(scheme.defaultSpatialSpec()) { if (forward) -it / 4 else it / 4 } +
                        fadeOut(scheme.defaultEffectsSpec()))
            },
            label = "Sync settings page",
        ) { currentPage ->
            when (currentPage) {
                SyncSettingsPage.Main -> MainSyncSettings(
                    profile = profile,
                    source = source,
                    youtubeSession = youtubeSession,
                    qobuzReady = qobuzReady,
                    qobuzProfile = qobuzProfile,
                    quality = quality,
                    cache = cache,
                    clearingCache = clearingCache,
                    cacheMessage = cacheMessage,
                    busy = busy,
                    error = error,
                    onBack = { finish() },
                    onOpenSpotify = { error = null; page = SyncSettingsPage.Spotify },
                    onOpenPlayback = { error = null; page = SyncSettingsPage.Playback },
                    onOpenQobuz = { error = null; page = SyncSettingsPage.Qobuz },
                    onClearCache = { confirmClearCache = true },
                )
                SyncSettingsPage.Spotify -> SpotifyAccountSubPage(
                    profile = profile,
                    avatar = avatar,
                    busy = busy,
                    error = error,
                    onBack = { page = SyncSettingsPage.Main },
                    onConnect = {
                        busy = true; error = null
                        scope.launch {
                            try { clearCookies(); login = true }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Couldn't open Spotify login. Try again." }
                            finally { busy = false }
                        }
                    },
                    onDisconnect = { confirmSpotifyLogout = true },
                )
                SyncSettingsPage.Playback -> PlaybackSubPage(
                    source = source,
                    qobuzReady = qobuzReady,
                    youtubeSession = youtubeSession,
                    busy = busy,
                    error = error,
                    onBack = { page = SyncSettingsPage.Main },
                    onSelectSource = { selected ->
                        source = selected
                        prefs.edit().putString("source", source).apply()
                    },
                    onOpenQobuz = { page = SyncSettingsPage.Qobuz },
                    onImportYoutubeSession = { chooseSession.launch(arrayOf("text/*", "application/octet-stream")) },
                    onDisconnectYoutubeSession = {
                        scope.launch {
                            busy = true; error = null
                            try {
                                withContext(Dispatchers.IO) { YouTubeSession.save(this@SourceSettingsActivity, null) }
                                youtubeSession = false
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Couldn’t remove the YouTube session." }
                            finally { busy = false }
                        }
                    },
                )
                SyncSettingsPage.Qobuz -> QobuzSubPage(
                    qobuzReady = qobuzReady,
                    qobuzProfile = qobuzProfile,
                    quality = quality,
                    appId = appId,
                    appSecret = appSecret,
                    savedAppSecret = savedAppSecret,
                    email = email,
                    password = password,
                    busy = busy,
                    error = error,
                    onBack = { page = SyncSettingsPage.Main },
                    onAppIdChange = { appId = it },
                    onAppSecretChange = { appSecret = it },
                    onEmailChange = { email = it },
                    onPasswordChange = { password = it },
                    onQualityChange = { quality = it; prefs.edit().putInt("qobuzFormat", it).apply() },
                    onConnect = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val vault = AccountVault.get(this@SourceSettingsActivity)
                                    val secret = appSecret.trim().ifBlank {
                                        require(vault.get("qobuz_app_id") == appId.trim()) { "Enter the secret matching the new app ID." }
                                        vault.get("qobuz_app_secret").orEmpty()
                                    }
                                    QobuzSource(this@SourceSettingsActivity).login(email.trim(), password, appId.trim(), secret)
                                }
                                password = ""; appSecret = ""; loadAccounts()
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message?.take(200) }
                            finally { busy = false }
                        }
                    },
                    onDisconnect = {
                        scope.launch {
                            busy = true; error = null
                            try {
                                withContext(Dispatchers.IO) { AccountVault.get(this@SourceSettingsActivity).qobuzLogout() }
                                qobuzProfile = null; qobuzReady = false; savedAppSecret = false
                                source = "youtube"; prefs.edit().putString("source", source).apply()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Couldn't disconnect Qobuz. Try again." }
                            finally { busy = false }
                        }
                    },
                )
            }
        }

        if (confirmSpotifyLogout) AlertDialog(
            onDismissRequest = { confirmSpotifyLogout = false },
            shape = MaterialTheme.shapes.extraLarge,
            icon = { Icon(Icons.AutoMirrored.Rounded.Logout, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Disconnect Spotify?") },
            text = { Text("Klang will stop syncing your Spotify library and playlists until you sign in again.") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmSpotifyLogout = false
                        scope.launch {
                            busy = true; error = null
                            try {
                                withContext(Dispatchers.IO) { AccountVault.get(this@SourceSettingsActivity).spotifyLogout() }
                                clearBrowserData(); profile = null; avatar = null
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Couldn't disconnect Spotify. Try again." }
                            finally { busy = false }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) { Text("Disconnect") }
            },
            dismissButton = { TextButton({ confirmSpotifyLogout = false }) { Text("Cancel") } },
        )

        if (confirmClearCache) AlertDialog(
            onDismissRequest = { confirmClearCache = false },
            shape = MaterialTheme.shapes.extraLarge,
            icon = { Icon(Icons.Rounded.DeleteSweep, null) },
            title = { Text("Clear playback cache?") },
            text = { Text("Removes matched YouTube links and temporary buffered audio. Downloaded songs and playlists stay untouched.") },
            confirmButton = {
                Button(onClick = {
                    confirmClearCache = false
                    clearingCache = true; cacheMessage = null
                    scope.launch {
                        try {
                            cache = withContext(Dispatchers.IO) { cacheSettings.clear() }
                            cacheMessage = "Cache cleared"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { cacheMessage = "Couldn't clear all cached audio. Try again." }
                        finally { clearingCache = false }
                    }
                }) { Text("Clear cache") }
            },
            dismissButton = { TextButton({ confirmClearCache = false }) { Text("Cancel") } },
        )
    }

    @Composable
    private fun MainSyncSettings(
        profile: String?,
        source: String,
        youtubeSession: Boolean,
        qobuzReady: Boolean,
        qobuzProfile: String?,
        quality: Int,
        cache: PlaybackCacheStats?,
        clearingCache: Boolean,
        cacheMessage: String?,
        busy: Boolean,
        error: String?,
        onBack: () -> Unit,
        onOpenSpotify: () -> Unit,
        onOpenPlayback: () -> Unit,
        onOpenQobuz: () -> Unit,
        onClearCache: () -> Unit,
    ) {
        val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                LargeTopAppBar(
                    title = { Text("Sync", style = MaterialTheme.typography.headlineMediumEmphasized) },
                    navigationIcon = {
                        IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to Klang")
                        }
                    },
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 720.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Music service")
                        SegmentedListItem(
                            shapes = ListItemDefaults.segmentedShapes(0, 1),
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onOpenSpotify),
                            leadingContent = {
                                Surface(
                                    shape = CircleShape,
                                    color = if (profile != null) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = if (profile != null) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(painterResource(SyncProviders.spotify.logo), null, Modifier.size(24.dp))
                                    }
                                }
                            },
                            supportingContent = {
                                Text(
                                    if (profile != null) "$profile · Connected" else "Sign in to sync library, playlists and podcasts",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (profile != null) Icon(Icons.Rounded.CheckCircle, "Connected", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        ) {
                            Text("Spotify", style = MaterialTheme.typography.titleMediumEmphasized)
                        }

                        // Compact coming-soon strip instead of four large disabled cards.
                        val upcoming = SyncProviders.all.filterNot { it.available }
                        if (upcoming.isNotEmpty()) {
                            Column(Modifier.padding(top = 4.dp, start = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Coming later", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    upcoming.forEach { provider ->
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(painterResource(provider.logo), null, Modifier.size(16.dp))
                                                Text(provider.title, style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Playback")
                        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            val playbackSummary = when (source) {
                                "youtube" -> if (youtubeSession) "YouTube · Signed-in session" else "YouTube · Public streams"
                                "qobuz" -> "Qobuz · Lossless only"
                                else -> "Qobuz · YouTube fallback"
                            }
                            SettingsNavRow(
                                index = 0, count = 2,
                                icon = Icons.Rounded.Headphones,
                                title = "Audio source",
                                subtitle = playbackSummary,
                                enabled = !busy,
                                onClick = onOpenPlayback,
                            )
                            val qualityLabel = when (quality) {
                                6 -> "CD quality"
                                7 -> "24-bit / 96 kHz"
                                else -> "24-bit / 192 kHz"
                            }
                            SettingsNavRow(
                                index = 1, count = 2,
                                icon = Icons.Rounded.GraphicEq,
                                title = "Qobuz account",
                                subtitle = if (qobuzReady) "${qobuzProfile ?: "Connected"} · $qualityLabel" else "Not configured",
                                enabled = !busy,
                                onClick = onOpenQobuz,
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Storage & cache")
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Storage, null, Modifier.size(22.dp))
                                        }
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            cache?.let { Formatter.formatFileSize(this@SourceSettingsActivity, it.totalBytes) } ?: "Checking storage…",
                                            style = MaterialTheme.typography.headlineSmallEmphasized,
                                        )
                                        Text(
                                            cache?.let { stats ->
                                                buildString {
                                                    append("${stats.matching.matched} matched links")
                                                    if (stats.matching.pending > 0) append(" · ${stats.matching.pending} queued")
                                                }
                                            } ?: "Reading matched links and buffered audio",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                cache?.let { stats ->
                                    stats.audioBytes?.let { bytes ->
                                        Text(
                                            "Buffered audio · ${Formatter.formatFileSize(this@SourceSettingsActivity, bytes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (stats.scanning || stats.matching.pending > 0) {
                                        if (stats.scanning) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                        else LinearWavyProgressIndicator(
                                            progress = { (stats.matching.matched.toFloat() / stats.matching.songs.coerceAtLeast(1)).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                FilledTonalButton(
                                    onClick = onClearCache,
                                    enabled = !clearingCache && !busy && cache != null,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    if (clearingCache) LoadingIndicator(Modifier.size(20.dp))
                                    else Icon(Icons.Rounded.DeleteSweep, null, Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (clearingCache) "Clearing cache…" else "Clear cache")
                                }
                                cacheMessage?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }

                    if (busy) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    error?.let { ErrorCard(it) }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    @Composable
    private fun SpotifyAccountSubPage(
        profile: String?,
        avatar: String?,
        busy: Boolean,
        error: String?,
        onBack: () -> Unit,
        onConnect: () -> Unit,
        onDisconnect: () -> Unit,
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = { Text("Spotify", style = MaterialTheme.typography.titleLargeEmphasized) },
                    navigationIcon = {
                        IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 720.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = if (profile != null) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = if (profile != null) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            SpotifyAvatar(avatar)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    profile ?: "Not connected",
                                    style = MaterialTheme.typography.titleLargeEmphasized,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    if (profile != null) "Spotify account connected"
                                    else "Connect Spotify to sync playlists, liked songs and podcasts",
                                    Modifier.padding(top = 2.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (profile != null) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (profile != null) Icon(Icons.Rounded.CheckCircle, "Connected")
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = onConnect,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(if (profile == null) Icons.AutoMirrored.Rounded.Login else Icons.Rounded.SwitchAccount, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (profile == null) "Connect Spotify" else "Switch account")
                        }
                        if (profile != null) {
                            FilledTonalButton(
                                onClick = onDisconnect,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                shapes = ButtonDefaults.shapes(),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Logout, null, Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Disconnect Spotify")
                            }
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Rounded.Lock, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                "Your Spotify session is encrypted on this device with Android Keystore and never shared with Klang.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (busy) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    error?.let { ErrorCard(it) }
                }
            }
        }
    }

    @Composable
    private fun PlaybackSubPage(
        source: String,
        qobuzReady: Boolean,
        youtubeSession: Boolean,
        busy: Boolean,
        error: String?,
        onBack: () -> Unit,
        onSelectSource: (String) -> Unit,
        onOpenQobuz: () -> Unit,
        onImportYoutubeSession: () -> Unit,
        onDisconnectYoutubeSession: () -> Unit,
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = { Text("Playback", style = MaterialTheme.typography.titleLargeEmphasized) },
                    navigationIcon = {
                        IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 720.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Audio source")
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            PlaybackRadioRow(
                                index = 0, count = 2,
                                title = "YouTube",
                                subtitle = if (youtubeSession) "Using saved YouTube session" else "Public YouTube recordings",
                                icon = Icons.Rounded.PlayCircle,
                                selected = source == "youtube",
                                enabled = !busy,
                                onSelect = { onSelectSource("youtube") },
                            )
                            PlaybackRadioRow(
                                index = 1, count = 2,
                                title = "Qobuz",
                                subtitle = if (qobuzReady) "Lossless audio from your Qobuz account" else "Connect Qobuz first to use lossless playback",
                                icon = Icons.Rounded.GraphicEq,
                                selected = source != "youtube" && qobuzReady,
                                enabled = !busy && qobuzReady,
                                onSelect = { if (qobuzReady) onSelectSource("auto") },
                            )
                        }
                        if (!qobuzReady) {
                            TextButton(onClick = onOpenQobuz) {
                                Text("Set up Qobuz account")
                            }
                        }
                    }

                    if (source != "youtube" && qobuzReady) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionLabel("Fallback")
                            SegmentedListItem(
                                shapes = ListItemDefaults.segmentedShapes(0, 1),
                                modifier = Modifier.fillMaxWidth().toggleable(
                                    value = source == "auto",
                                    role = Role.Switch,
                                    enabled = !busy,
                                    onValueChange = { onSelectSource(if (it) "auto" else "qobuz") },
                                ),
                                leadingContent = { Icon(Icons.Rounded.SwapHoriz, null) },
                                supportingContent = { Text("Play from YouTube when Qobuz doesn't have a match") },
                                trailingContent = {
                                    Switch(
                                        checked = source == "auto",
                                        onCheckedChange = null,
                                        colors = SwitchDefaults.colors(
                                            checkedIconColor = MaterialTheme.colorScheme.primary,
                                        ),
                                        thumbContent = { if (source == "auto") Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) },
                                    )
                                },
                                colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            ) {
                                Text("YouTube fallback", style = MaterialTheme.typography.titleMediumEmphasized)
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("YouTube session")
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Icon(
                                        if (youtubeSession) Icons.Rounded.VerifiedUser else Icons.Rounded.Cookie,
                                        null,
                                        tint = if (youtubeSession) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            if (youtubeSession) "Session saved on this device" else "Optional cookies.txt",
                                            style = MaterialTheme.typography.titleMediumEmphasized,
                                        )
                                        Text(
                                            if (youtubeSession) "Used when YouTube asks for sign-in or age verification."
                                            else "Import cookies.txt from a signed-in YouTube browser if streams are blocked.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        onClick = onImportYoutubeSession,
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(if (youtubeSession) "Update file" else "Import cookies.txt")
                                    }
                                    if (youtubeSession) {
                                        OutlinedButton(
                                            onClick = onDisconnectYoutubeSession,
                                            enabled = !busy,
                                            modifier = Modifier.heightIn(min = 48.dp),
                                            shapes = ButtonDefaults.shapes(),
                                        ) { Text("Remove") }
                                    }
                                }
                            }
                        }
                    }

                    if (busy) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    error?.let { ErrorCard(it) }
                }
            }
        }
    }

    @Composable
    private fun QobuzSubPage(
        qobuzReady: Boolean,
        qobuzProfile: String?,
        quality: Int,
        appId: String,
        appSecret: String,
        savedAppSecret: Boolean,
        email: String,
        password: String,
        busy: Boolean,
        error: String?,
        onBack: () -> Unit,
        onAppIdChange: (String) -> Unit,
        onAppSecretChange: (String) -> Unit,
        onEmailChange: (String) -> Unit,
        onPasswordChange: (String) -> Unit,
        onQualityChange: (Int) -> Unit,
        onConnect: () -> Unit,
        onDisconnect: () -> Unit,
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = { Text("Qobuz", style = MaterialTheme.typography.titleLargeEmphasized) },
                    navigationIcon = {
                        IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 720.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = if (qobuzReady) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = if (qobuzReady) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Icon(Icons.Rounded.GraphicEq, null, Modifier.size(28.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (qobuzReady) qobuzProfile ?: "Connected" else "Not connected",
                                    style = MaterialTheme.typography.titleMediumEmphasized,
                                )
                                Text(
                                    if (qobuzReady) "Lossless streaming ready" else "Enter your Qobuz credentials below",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (qobuzReady) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (qobuzReady) Icon(Icons.Rounded.CheckCircle, "Connected")
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Streaming quality")
                        val options = listOf(
                            6 to ("CD quality" to "16-bit / 44.1 kHz FLAC"),
                            7 to ("Hi-Res 96 kHz" to "24-bit / up to 96 kHz FLAC"),
                            27 to ("Hi-Res 192 kHz" to "24-bit / up to 192 kHz FLAC"),
                        )
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            options.forEachIndexed { index, (value, labels) ->
                                PlaybackRadioRow(
                                    index = index, count = options.size,
                                    title = labels.first,
                                    subtitle = labels.second,
                                    icon = Icons.Rounded.HighQuality,
                                    selected = quality == value,
                                    enabled = !busy,
                                    onSelect = { onQualityChange(value) },
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Credentials")
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    value = appId, onValueChange = onAppIdChange,
                                    label = { Text("Qobuz app ID") }, singleLine = true,
                                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = appSecret, onValueChange = onAppSecretChange,
                                    label = { Text(if (savedAppSecret) "App secret (saved)" else "Matching app secret") },
                                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = email, onValueChange = onEmailChange,
                                    label = { Text("Qobuz email") }, singleLine = true,
                                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = password, onValueChange = onPasswordChange,
                                    label = { Text("Qobuz password") }, singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    onClick = onConnect,
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 52.dp),
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !busy && appId.isNotBlank() && (appSecret.isNotBlank() || savedAppSecret) &&
                                        email.isNotBlank() && password.isNotBlank(),
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.Login, null, Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (qobuzReady) "Update Qobuz login" else "Connect Qobuz")
                                }
                                if (qobuzReady) {
                                    FilledTonalButton(
                                        onClick = onDisconnect,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        shapes = ButtonDefaults.shapes(),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                        ),
                                    ) {
                                        Icon(Icons.AutoMirrored.Rounded.Logout, null, Modifier.size(20.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Disconnect Qobuz")
                                    }
                                }
                            }
                        }
                    }

                    if (busy) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    error?.let { ErrorCard(it) }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    @Composable
    private fun SectionLabel(title: String) {
        Text(
            title,
            Modifier.padding(start = 6.dp),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }

    @Composable
    private fun SettingsNavRow(
        index: Int,
        count: Int,
        icon: ImageVector,
        title: String,
        subtitle: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(index, count),
            modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
            leadingContent = {
                Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            supportingContent = {
                Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            trailingContent = {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
        }
    }

    @Composable
    private fun PlaybackRadioRow(
        index: Int,
        count: Int,
        title: String,
        subtitle: String,
        icon: ImageVector,
        selected: Boolean,
        enabled: Boolean,
        onSelect: () -> Unit,
    ) {
        val container = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
        val content = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
        val supporting = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(index, count),
            modifier = Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
            leadingContent = { Icon(icon, null, tint = if (enabled) content else content.copy(alpha = 0.38f)) },
            supportingContent = { Text(subtitle, color = if (enabled) supporting else supporting.copy(alpha = 0.38f)) },
            trailingContent = {
                RadioButton(
                    selected = selected,
                    onClick = null,
                    enabled = enabled,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = content,
                        unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
            },
            colors = ListItemDefaults.segmentedColors(
                containerColor = container,
                contentColor = if (enabled) content else content.copy(alpha = 0.38f),
            ),
        ) {
            Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
        }
    }

    @Composable
    private fun ErrorCard(message: String) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.ErrorOutline, null)
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    private fun clearBrowserData() {
        CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
        WebStorage.getInstance().deleteAllData()
    }
    private suspend fun clearCookies() = suspendCancellableCoroutine { continuation ->
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            if (continuation.isActive) continuation.resume(Unit)
        }
    }
}
