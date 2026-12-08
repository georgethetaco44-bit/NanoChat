package dev.nanochat.widget

import android.content.Context
import androidx.compose.runtime.Composable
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
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dev.nanochat.R

internal enum class CompactWidgetLayout {
    SINGLE,
    PAIR,
    BAR,
}

internal fun compactWidgetLayoutForWidth(widthDp: Float): CompactWidgetLayout = when {
    widthDp >= CompactNanoWidget.SIZE_3X1.width.value -> CompactWidgetLayout.BAR
    widthDp >= CompactNanoWidget.SIZE_2X1.width.value -> CompactWidgetLayout.PAIR
    else -> CompactWidgetLayout.SINGLE
}

/** Single-row home screen widget supporting 1x1, 1x2, and 1x3–1x5 responsive layouts. */
class CompactNanoWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(SIZE_1X1, SIZE_2X1, SIZE_3X1))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            GlanceTheme {
                CompactWidgetContent(
                    context = context,
                    layout = compactWidgetLayoutForWidth(LocalSize.current.width.value),
                )
            }
        }
    }

    companion object {
        internal val SIZE_1X1 = DpSize(40.dp, 40.dp)
        internal val SIZE_2X1 = DpSize(110.dp, 40.dp)
        internal val SIZE_3X1 = DpSize(190.dp, 40.dp)

        suspend fun refresh(context: Context) = CompactNanoWidget().updateAll(context)
    }
}

class CompactNanoWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = CompactNanoWidget()
}

@Composable
private fun CompactWidgetContent(context: Context, layout: CompactWidgetLayout) {
    val colors = GlanceTheme.colors
    val chatAction = actionStartActivity(QuickAskActivity.launchIntent(context, voice = false))
    val voiceAction = actionStartActivity(QuickAskActivity.launchIntent(context, voice = true))

    when (layout) {
        CompactWidgetLayout.BAR -> {
            Row(
                GlanceModifier.fillMaxSize().background(colors.widgetBackground).cornerRadius(28.dp).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    GlanceModifier.defaultWeight().fillMaxHeight().cornerRadius(22.dp)
                        .background(colors.secondaryContainer)
                        .clickable(chatAction)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        ImageProvider(R.drawable.ic_sparkle),
                        contentDescription = null,
                        colorFilter = ColorFilter.tint(colors.onSecondaryContainer),
                        modifier = GlanceModifier.size(20.dp),
                    )
                    Spacer(GlanceModifier.width(8.dp))
                    Text(
                        "Ask Nano\u2026",
                        maxLines = 1,
                        style = TextStyle(color = colors.onSecondaryContainer, fontSize = 15.sp),
                    )
                }
                Spacer(GlanceModifier.width(6.dp))
                Box(
                    GlanceModifier.width(48.dp).fillMaxHeight().cornerRadius(22.dp)
                        .background(colors.primary)
                        .clickable(voiceAction),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        ImageProvider(R.drawable.ic_mic),
                        contentDescription = "Ask by voice",
                        colorFilter = ColorFilter.tint(colors.onPrimary),
                        modifier = GlanceModifier.size(22.dp),
                    )
                }
            }
        }
        CompactWidgetLayout.PAIR -> {
            Row(
                GlanceModifier.fillMaxSize().background(colors.widgetBackground).cornerRadius(28.dp).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    GlanceModifier.defaultWeight().fillMaxHeight().cornerRadius(22.dp)
                        .background(colors.secondaryContainer)
                        .clickable(chatAction),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        ImageProvider(R.drawable.ic_sparkle),
                        contentDescription = "Ask Nano",
                        colorFilter = ColorFilter.tint(colors.onSecondaryContainer),
                        modifier = GlanceModifier.size(22.dp),
                    )
                }
                Spacer(GlanceModifier.width(6.dp))
                Box(
                    GlanceModifier.defaultWeight().fillMaxHeight().cornerRadius(22.dp)
                        .background(colors.primary)
                        .clickable(voiceAction),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        ImageProvider(R.drawable.ic_mic),
                        contentDescription = "Ask by voice",
                        colorFilter = ColorFilter.tint(colors.onPrimary),
                        modifier = GlanceModifier.size(22.dp),
                    )
                }
            }
        }
        CompactWidgetLayout.SINGLE -> {
            Box(
                GlanceModifier.fillMaxSize().cornerRadius(28.dp)
                    .background(colors.secondaryContainer)
                    .clickable(chatAction),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    ImageProvider(R.drawable.ic_sparkle),
                    contentDescription = "Ask Nano",
                    colorFilter = ColorFilter.tint(colors.onSecondaryContainer),
                    modifier = GlanceModifier.size(26.dp),
                )
            }
        }
    }
}
