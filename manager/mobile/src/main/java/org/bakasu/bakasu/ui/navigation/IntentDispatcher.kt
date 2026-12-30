package org.bakasu.bakasu.ui.navigation

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.channels.ReceiveChannel
import org.bakasu.bakasu.Natives
import org.bakasu.bakasu.data.settings.SettingsPlatformRepository
import org.bakasu.bakasu.domain.usecase.PeekOneshotScriptUseCase
import org.bakasu.bakasu.ui.ManagerActivity
import org.bakasu.bakasu.ui.companion.WearBridgeSetupActivity
import org.bakasu.bakasu.ui.component.InstallConfirmationDialog
import org.bakasu.bakasu.ui.component.ZipFileDetector
import org.bakasu.bakasu.ui.component.ZipFileInfo
import org.bakasu.bakasu.ui.component.ZipType
import org.bakasu.bakasu.ui.webui.WebUIActivity
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.nav.core.NavKey

// the app installs a module it downloaded on its own, and the download's notification offers the same install
internal fun List<NavKey>.hasFlashOf(uris: List<String>): Boolean = any { it is Route.Flash && it.uris.any(uris::contains) }

private fun buildInternalWebUiUri(moduleId: String): Uri = Uri.Builder()
    .scheme("kernelsu")
    .authority("webui")
    .appendQueryParameter("id", moduleId)
    .build()

@SuppressLint("StringFormatInvalid")
@Composable
fun IntentDispatcher(intentChannel: ReceiveChannel<Intent>) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val navigator = LocalNavigator.current
    val isManager = Natives.isManager
    var pendingZipFiles by rememberSaveable { mutableStateOf<List<ZipFileInfo>>(emptyList()) }
    var openedForZip by rememberSaveable { mutableStateOf(false) }
    val settings: SettingsPlatformRepository = koinInject()
    val zipFileDetector: ZipFileDetector = koinInject()
    val peekScript = koinInject<PeekOneshotScriptUseCase>()

    InstallConfirmationDialog(
        show = pendingZipFiles.isNotEmpty(),
        zipFiles = pendingZipFiles,
        onConfirm = { zipFiles ->
            pendingZipFiles = emptyList()
            if (zipFiles.first().type == ZipType.KERNEL) {
                // flash kernel
                navigator.push(Route.Install(preselectedKernelUri = zipFiles.first().uri.toString()))
            } else {
                // must be flash module
                navigator.push(Route.Flash.modules(zipFiles.map { it.uri }.map(Uri::toString)))
            }
        },
        onDismiss = {
            if (openedForZip) {
                activity?.finish()
            } else {
                pendingZipFiles = emptyList()
                // answered: a later install in this window is not the other app's
                activity?.intent = Intent(Intent.ACTION_MAIN)
            }
        },
    )

    CollectIntentChannel(intentChannel) { intent ->
        if (intent.component == ComponentName(context, WearBridgeSetupActivity::class.java)) {
            navigator.push(Route.WearBridgeSettings)
            return@CollectIntentChannel
        }
        if (!isManager) return@CollectIntentChannel
        // a zip that arrives while the question is still open changes nothing about why the window is there
        openedForZip = intent === (activity as? ManagerActivity)?.launchIntent || (openedForZip && pendingZipFiles.isNotEmpty())
        val action = resolveLaunchIntent(context, intent, settings.intentToken, zipFileDetector) ?: return@CollectIntentChannel

        when (action) {
            is LaunchAction.InstallModules -> {
                val single = action.zipFileInfos.singleOrNull()
                val manifest = single?.let { peekScript(it.uri.toString()) }
                if (single != null && manifest != null) {
                    navigator.push(Route.ScriptRun(single.uri.toString(), offerInstall = true, displayName = manifest.name))
                    return@CollectIntentChannel
                }
                if (action.requiresConfirmation) {
                    pendingZipFiles = action.zipFileInfos
                } else {
                    val uris = action.zipFileInfos.map { it.uri }.map(Uri::toString)
                    if (!navigator.backStack.hasFlashOf(uris)) navigator.push(Route.Flash.modules(uris))
                }
            }

            is LaunchAction.InstallKernel -> {
                pendingZipFiles = listOf(action.zipFileInfo)
            }

            is LaunchAction.ExecuteAction -> {
                // after a restart Recents opens a leftover window with its old intent: nobody asked for a run
                if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return@CollectIntentChannel
                val page = Route.ExecuteModuleAction(action.moduleId, fromShortcut = true)
                // a new page runs the action itself, one that is still there keeps its finished run
                if (navigator.current() == page) navigator.sendResult("module_action", action.moduleId) else navigator.push(page)
            }

            is LaunchAction.OpenWebUI -> {
                val webIntent = Intent(context, WebUIActivity::class.java)
                    .setData(buildInternalWebUiUri(action.moduleId))
                context.startActivity(webIntent)
            }
        }
    }
}

@Composable
private fun CollectIntentChannel(intentChannel: ReceiveChannel<Intent>, onIntent: suspend (Intent) -> Unit) {
    LaunchedEffect(intentChannel) {
        for (intent in intentChannel) {
            onIntent(intent)
        }
    }
}
