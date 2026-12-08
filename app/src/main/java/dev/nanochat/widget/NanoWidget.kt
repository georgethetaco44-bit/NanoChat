package dev.nanochat.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import dev.nanochat.R
import dev.nanochat.ai.NanoMode
import dev.nanochat.container
import dev.nanochat.data.MessageEntity
import dev.nanochat.settings.Settings
import dev.nanochat.ui.MainActivity

/** Home screen widget: "Ask Nano…" bar, Fast/Full + Thinking chips, and the latest reply. */
class NanoWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(SMALL, TALL))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val c = context.container
        provideContent {
            val settings by c.settings.settings.collectAsState(initial = Settings())
            val latest by c.repo.latestReply.collectAsState(initial = null)
            GlanceTheme { WidgetContent(context, settings, latest) }
        }
    }

    companion object {
        private val SMALL = DpSize(220.dp, 100.dp)
        private val TALL = DpSize(220.dp, 180.dp)

        suspend fun refresh(context: Context) {
            NanoWidget().updateAll(context)
            CompactNanoWidget.refresh(context)
        }
    }
}

class NanoWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = NanoWidget()
}

class ToggleModeAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val s = context.container.settings
        s.setDefaultMode(s.current().defaultMode.toggled())
        NanoWidget.refresh(context)
    }
}

class ToggleThinkingAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val s = context.container.settings
        s.setDefaultThinking(!s.current().defaultThinking)
        NanoWidget.refresh(context)
    }
}

@Composable
private fun WidgetContent(context: Context, settings: Settings, latest: MessageEntity?) {
    val colors = GlanceTheme.colors
    Column(
        GlanceModifier.fillMaxSize().background(colors.widgetBackground).cornerRadius(24.dp).padding(10.dp),
    ) {
        Row(GlanceModifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                GlanceModifier.defaultWeight().fillMaxHeight().cornerRadius(24.dp)
                    .background(colors.secondaryContainer)
                    .clickable(actionStartActivity(QuickAskActivity.launchIntent(context, voice = false)))
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    ImageProvider(R.drawable.ic_sparkle),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(colors.onSecondaryContainer),
                    modifier = GlanceModifier.size(20.dp),
                )
                Spacer(GlanceModifier.width(10.dp))
                Text("Ask Nano\u2026", style = TextStyle(color = colors.onSecondaryContainer, fontSize = 16.sp))
            }
            Spacer(GlanceModifier.width(8.dp))
            Image(
                ImageProvider(R.drawable.ic_mic),
                contentDescription = "Ask by voice",
                colorFilter = ColorFilter.tint(colors.onPrimary),
                modifier = GlanceModifier.size(48.dp).padding(12.dp).cornerRadius(24.dp).background(colors.primary)
                    .clickable(actionStartActivity(QuickAskActivity.launchIntent(context, voice = true))),
            )
        }
        Spacer(GlanceModifier.height(8.dp))
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Chip(
                text = if (settings.defaultMode == NanoMode.FAST) "⚡ Fast" else "✦ Full",
                selected = true,
                onClick = actionRunCallback<ToggleModeAction>(),
            )
            Spacer(GlanceModifier.width(6.dp))
            Chip(
                text = if (settings.defaultThinking) "✓ Thinking" else "Thinking",
                selected = settings.defaultThinking,
                onClick = actionRunCallback<ToggleThinkingAction>(),
            )
            Spacer(GlanceModifier.defaultWeight())
            Image(
                ImageProvider(R.drawable.ic_open),
                contentDescription = "Open NanoChat",
                colorFilter = ColorFilter.tint(colors.onSurfaceVariant),
                modifier = GlanceModifier.size(36.dp).padding(6.dp).cornerRadius(18.dp)
                    .clickable(actionStartActivity<MainActivity>()),
            )
        }
        if (LocalSize.current.height >= 160.dp) {
            if (settings.biometricLockEnabled) {
                Spacer(GlanceModifier.height(8.dp))
                Box(
                    GlanceModifier.fillMaxWidth().defaultWeight().cornerRadius(16.dp).background(colors.surface)
                        .clickable(actionStartActivity<MainActivity>())
                        .padding(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "NanoChat is locked \u00b7 Tap to unlock",
                        style = TextStyle(
                            color = colors.onSurfaceVariant,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
            } else if (latest != null && latest.text.isNotBlank()) {
                Spacer(GlanceModifier.height(8.dp))
                Box(
                    GlanceModifier.fillMaxWidth().defaultWeight().cornerRadius(16.dp).background(colors.surface)
                        .clickable(actionStartActivity(MainActivity.openConversation(context, latest.conversationId)))
                        .padding(12.dp),
                ) {
                    Text(
                        latest.text.toPlainPreview(),
                        maxLines = 6,
                        style = TextStyle(color = colors.onSurface, fontSize = 13.sp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: androidx.glance.action.Action) {
    val colors = GlanceTheme.colors
    val bg: ColorProvider = if (selected) colors.primary else colors.surfaceVariant
    val fg: ColorProvider = if (selected) colors.onPrimary else colors.onSurfaceVariant
    Box(
        GlanceModifier.height(32.dp).cornerRadius(16.dp).background(bg).clickable(onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TextStyle(color = fg, fontSize = 13.sp, fontWeight = FontWeight.Medium))
    }
}

/** Widgets can't render markdown, so drop the most common syntax for the preview. */
private val PREVIEW_FENCE = Regex("```[^\\s`]*")
private val PREVIEW_LINK = Regex("!?\\[([^\\]]*)]\\([^)]+\\)")
private val PREVIEW_BLOCK = Regex("(?m)^\\s*(#{1,6}|>|[*-]|\\d+\\.)\\s+")
private val PREVIEW_EMPHASIS = Regex("(\\*\\*|__|~~|`)")
private val PREVIEW_ITALIC = Regex("(?<!\\w)[*_]([^*_\\n]+)[*_](?!\\w)")
private val PREVIEW_WHITESPACE = Regex("\\s+")

internal fun String.toPlainPreview(): String = this
    .replace(PREVIEW_FENCE, "")
    .replace(PREVIEW_LINK, "$1")
    .replace(PREVIEW_BLOCK, "")
    .replace(PREVIEW_EMPHASIS, "")
    .replace(PREVIEW_ITALIC, "$1")
    .replace(PREVIEW_WHITESPACE, " ")
    .trim()
