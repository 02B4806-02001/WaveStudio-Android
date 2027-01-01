package org.mhrri.wavestudio

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

/** Scoped to the studio additions. The existing theme and filter controls stay unchanged. */
internal val studioDark: Boolean
    @Composable get() = MaterialTheme.colorScheme.surface.luminance() < .4f

internal val studioAccent: Color
    @Composable get() = if (studioDark) Color(0xff409cff) else Color(0xff007aff)

internal val studioGroup: Color
    @Composable get() = if (studioDark) Color(0xff1c1c1e) else Color.White

internal val studioSecondary: Color
    @Composable get() = if (studioDark) Color(0xffafafb5) else Color(0xff63636b)

internal val studioFill: Color
    @Composable get() = if (studioDark) Color(0xff333337) else Color(0xffebebef)

@Composable
internal fun StudioGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(studioGroup, RoundedCornerShape(14.dp))
        .padding(horizontal = 15.dp, vertical = 3.dp), content = content)
}

@Composable
internal fun StudioSeparator() {
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f), thickness = .5.dp)
}

@Composable
internal fun StudioNumber(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = studioSecondary, fontFamily = FontFamily.SansSerif,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun StudioToggle(label: String, on: Boolean, click: () -> Unit) {
    val accent = studioAccent
    Box(Modifier.clip(RoundedCornerShape(8.dp))
        .background(if (on) Color(0xff007aff) else accent.copy(alpha = .10f))
        .semantics { selected = on }
        .clickable(onClick = click)
        .padding(horizontal = 11.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (on) Color.White else accent,
            fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 19.sp,
            fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
internal fun FormSwitch(label: String, value: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 47.dp)
        .toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp), fontSize = 16.sp,
            lineHeight = 21.sp, fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal)
        val end = androidx.compose.animation.core.animateFloatAsState(
            if (value) 1f else 0f, label = "studio-switch"
        )
        Box(Modifier.size(48.dp, 29.dp).background(
            if (value) Color(0xff34c759) else MaterialTheme.colorScheme.onSurface.copy(alpha = .16f),
            CircleShape), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.offset { IntOffset((2.dp.toPx()+19.dp.toPx()*end.value).toInt(), 0) }
                .size(25.dp).shadow(2.dp, CircleShape).background(Color.White, CircleShape))
        }
    }
}

/** Keep the platform slider's keyboard, gesture arbitration and accessibility behavior. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioSlider(
    value: Float, onChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val interactions = remember { MutableInteractionSource() }
    val dragged by interactions.collectIsDraggedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val lift by animateFloatAsState(if (dragged || pressed) 1f else 0f, label = "slider-lift")
    val dark = studioDark
    val inactive = if (dark) Color(0xff44454b) else Color(0xffe3e6ed)
    val active = remember(dark) {
        Brush.horizontalGradient(
            if (dark) listOf(Color(0xff318bff), Color(0xff56b3ff))
            else listOf(Color(0xff0875f5), Color(0xff329bff))
        )
    }
    val thumbWidth = if (compact) 28.dp else 36.dp
    val thumbHeight = if (compact) 18.dp else 22.dp
    val current = value.coerceIn(range)
    Slider(
        value = current, onValueChange = onChange, valueRange = range,
        interactionSource = interactions,
        modifier = modifier.height(36.dp),
        thumb = {
            // Scale only the drawing, keeping the drag range constant under the finger.
            Box(
                Modifier.size(thumbWidth, thumbHeight)
                    .graphicsLayer {
                        scaleX = 1f + .06f * lift
                        scaleY = 1f + .12f * lift
                    }
                    .shadow(2.dp, CircleShape, spotColor = Color(0xff344462))
                    .background(Brush.verticalGradient(listOf(Color.White, Color(0xfff8faff))), CircleShape)
                    .border(.7.dp, Color(0x24273852), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    repeat(2) {
                        Box(Modifier.size(1.5.dp, if (compact) 7.dp else 9.dp)
                            .background(Color(0xffa9b4c5), CircleShape))
                    }
                }
            }
        },
        track = {
            Canvas(Modifier.fillMaxWidth().height(if (compact) 5.dp else 6.dp)) {
                val fraction = (current - range.start) / (range.endInclusive - range.start)
                // Compose measures the track between the thumb centres. Extend both
                // ends to align the visible rail with the label and value above it.
                val end = (thumbWidth.toPx() - size.height) / 2
                val left = Offset(-end, center.y)
                drawLine(inactive, left, Offset(size.width + end, center.y), size.height, StrokeCap.Round)
                drawLine(active, left, Offset(size.width * fraction, center.y), size.height, StrokeCap.Round)
            }
        }
    )
}
