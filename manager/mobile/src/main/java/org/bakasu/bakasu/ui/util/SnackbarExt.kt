package org.bakasu.bakasu.ui.util

import android.content.Context
import android.widget.Toast
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

suspend fun SnackbarHostState.showReplacingSnackbar(
    message: String,
    actionLabel: String? = null,
    withDismissAction: Boolean = false,
    duration: SnackbarDuration =
        if (actionLabel == null) SnackbarDuration.Short else SnackbarDuration.Indefinite,
): SnackbarResult {
    currentSnackbarData?.dismiss()
    return showSnackbar(
        message = message,
        actionLabel = actionLabel,
        withDismissAction = withDismissAction,
        duration = duration,
    )
}

/** For work that outlives its page: [pageScope] has ended when the page is gone, a toast is still seen then. */
fun SnackbarHostState.showSnackbarOrToast(pageScope: CoroutineScope, context: Context, message: String) {
    if (pageScope.isActive) {
        pageScope.launch { showReplacingSnackbar(message) }
    } else {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}
