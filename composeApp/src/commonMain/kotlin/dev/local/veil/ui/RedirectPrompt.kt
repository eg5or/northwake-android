package dev.local.veil.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.local.veil.core.Subscription
import dev.local.veil.platform.subscriptionOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Main-thread queue. The private source is only a cancellation key. Neither
 * it nor an approval is shared by requests with identical public origins. */
internal class RedirectPrompts {
    class Question(val origin: String, val destination: String)

    private class Pending(val source: String, val question: Question) {
        val result = CompletableDeferred<Boolean>()
    }

    private val pending = mutableStateListOf<Pending>()
    val current: Question? get() = pending.firstOrNull()?.question

    suspend fun ask(origin: String, destination: String, source: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (source.isBlank() || origin == destination || subscriptionOrigin(origin) != origin ||
            !isApprovedOrigin(destination)
        ) return false
        val request = Pending(source, Question(origin, destination))
        pending.add(request)
        return try {
            request.result.await()
        } finally {
            // The caller can be cancelled both in front of and behind the dialog.
            pending.remove(request)
        }
    }

    fun answer(question: Question, allow: Boolean) {
        if (current !== question) return
        val request = pending.removeAt(0)
        request.result.complete(allow)
    }

    fun cancel(source: String) {
        val cancelled = pending.filter { it.source == source }
        // Remove all matching requests before resuming any of their callers.
        pending.removeAll(cancelled.toSet())
        cancelled.forEach { it.result.complete(false) }
    }
}

internal fun isApprovedOrigin(value: String): Boolean =
    value.startsWith("https://") && subscriptionOrigin(value) == value

internal fun Subscription.sourceTitle(): String = displayName

@Composable
internal fun OriginText(origin: String) {
    Text(
        origin,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Monospace,
            textDirection = TextDirection.Ltr,
        ),
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun RedirectPrompt(prompts: RedirectPrompts) {
    val question = prompts.current ?: return
    // Recreate focus and scroll state for every decision, including identical hosts.
    key(question) {
        val declineFocus = remember { FocusRequester() }
        val decline = { prompts.answer(question, allow = false) }
        AlertDialog(
            onDismissRequest = decline,
            title = { Text(tr("Разрешить переход?", "Allow redirect?")) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(tr("Исходный адрес", "Original address"))
                    OriginText(question.origin)
                    Text(tr("Новый адрес", "New address"))
                    OriginText(question.destination)
                    Text(
                        tr(
                            "Новый адрес может получить ключ этой подписки сейчас и при следующих обновлениях. Разрешайте переход, только если доверяете этому адресу.",
                            "The new address may receive your subscription key now and on future updates. Only allow a destination you trust.",
                        ),
                    )
                }
            },
            dismissButton = {
                Button(onClick = decline, modifier = Modifier.focusRequester(declineFocus)) {
                    Text(tr("Отмена", "Cancel"))
                }
                // A TV remote or Enter should initially activate Cancel.
                LaunchedEffect(question) { runCatching { declineFocus.requestFocus() } }
            },
            confirmButton = {
                TextButton(onClick = { prompts.answer(question, allow = true) }) {
                    Text(tr("Разрешить для подписки", "Allow for this subscription"))
                }
            },
        )
    }
}

@Composable
internal fun RedirectReviewWarning(enabled: Boolean, onReview: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onReview,
        enabled = enabled,
        color = colors.tertiaryContainer,
        contentColor = colors.onTertiaryContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Row(
            Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(AppIcons.Danger, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(tr("Подписка меняет адрес", "Subscription redirect"), fontWeight = FontWeight.SemiBold)
                Text(
                    tr("Проверьте новый адрес для обновления", "Review the new address to update"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            AppIcon(AppIcons.ChevronRight, modifier = Modifier.size(20.dp))
        }
    }
}
