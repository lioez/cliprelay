package com.loez.cliprelay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Flat tonal container replacing heavy bordered/elevated cards in V2. */
@Composable
internal fun TonalSection(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = color
    ) {
        Column(content = content)
    }
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 4.dp)
    )
}

@Composable
internal fun HairlineDivider(inset: Dp = 16.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = inset),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
internal fun V2StatusPill(
    label: String,
    tint: Color,
    container: Color,
    onClick: (() -> Unit)? = null
) {
    val clickableMod = if (onClick != null) {
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    } else {
        Modifier.clip(RoundedCornerShape(999.dp))
    }
    Row(
        modifier = clickableMod
            .background(container)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(tint)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            maxLines = 1,
            softWrap = false
        )
    }
}

/** Unified 2x2 tonal shortcut tile for Control Home V2. */
@Composable
internal fun QuickActionTile(
    title: String,
    status: String,
    icon: @Composable (Color) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlightStatus: Boolean = false
) {
    Surface(
        modifier = modifier
            .heightIn(min = 96.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            icon(MaterialTheme.colorScheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (highlightStatus) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Signature V2 linear phone ↔ laptop bridge illustration, adapting to active theme. */
@Composable
internal fun DeviceBridgeGraphic(
    connected: Boolean,
    paused: Boolean,
    modifier: Modifier = Modifier
) {
    val lineColor = when {
        connected && !paused -> MaterialTheme.colorScheme.primary
        paused -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    }
    val signalColor = when {
        connected && !paused -> MaterialTheme.colorScheme.secondary
        paused -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val strokeWidth = 2.dp
    Canvas(modifier = modifier.height(64.dp).fillMaxWidth()) {
        val sw = strokeWidth.toPx()
        val cy = size.height / 2f
        val phoneW = 28.dp.toPx()
        val phoneH = 48.dp.toPx()
        val phoneX = (size.width * 0.22f) - phoneW / 2f
        val phoneY = cy - phoneH / 2f

        // Phone outline
        drawRoundRect(
            color = lineColor,
            topLeft = Offset(phoneX, phoneY),
            size = Size(phoneW, phoneH),
            cornerRadius = CornerRadius(6.dp.toPx()),
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        // Phone speaker notch
        drawLine(
            color = lineColor,
            start = Offset(phoneX + phoneW * 0.35f, phoneY + 6.dp.toPx()),
            end = Offset(phoneX + phoneW * 0.65f, phoneY + 6.dp.toPx()),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )

        // Laptop outline
        val lapScreenW = 54.dp.toPx()
        val lapScreenH = 36.dp.toPx()
        val lapX = (size.width * 0.78f) - lapScreenW / 2f
        val lapY = cy - lapScreenH / 2f - 4.dp.toPx()
        drawRoundRect(
            color = lineColor,
            topLeft = Offset(lapX, lapY),
            size = Size(lapScreenW, lapScreenH),
            cornerRadius = CornerRadius(5.dp.toPx()),
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        // Laptop base
        drawLine(
            color = lineColor,
            start = Offset(lapX - 8.dp.toPx(), lapY + lapScreenH + 5.dp.toPx()),
            end = Offset(lapX + lapScreenW + 8.dp.toPx(), lapY + lapScreenH + 5.dp.toPx()),
            strokeWidth = sw * 1.15f,
            cap = StrokeCap.Round
        )

        // Connecting bridge line
        val bridgeStartX = phoneX + phoneW + 14.dp.toPx()
        val bridgeEndX = lapX - 16.dp.toPx()
        val dash = if (connected && !paused) null else PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f)
        val path = Path().apply {
            moveTo(bridgeStartX, cy)
            quadraticTo((bridgeStartX + bridgeEndX) / 2f, cy - 16.dp.toPx(), bridgeEndX, cy)
        }
        drawPath(
            path = path,
            color = signalColor,
            style = Stroke(width = sw, cap = StrokeCap.Round, pathEffect = dash)
        )
        // Center pulse dot
        val midX = (bridgeStartX + bridgeEndX) / 2f
        drawCircle(
            color = signalColor,
            radius = 4.dp.toPx(),
            center = Offset(midX, cy - 8.dp.toPx())
        )
    }
}

/** Crisp linear back arrow icon without extra icon dependency. */
@Composable
internal fun BackArrowIcon(tint: Color = MaterialTheme.colorScheme.onSurface, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 2.dp.toPx()
        val cy = size.height / 2f
        drawLine(tint, Offset(size.width * 0.22f, cy), Offset(size.width * 0.8f, cy), sw, cap = StrokeCap.Round)
        val head = Path().apply {
            moveTo(size.width * 0.46f, size.height * 0.26f)
            lineTo(size.width * 0.22f, cy)
            lineTo(size.width * 0.46f, size.height * 0.74f)
        }
        drawPath(head, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun MoreVertIcon(tint: Color = MaterialTheme.colorScheme.onSurface, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val r = 2.dp.toPx()
        val cx = size.width / 2f
        drawCircle(tint, r, Offset(cx, size.height * 0.25f))
        drawCircle(tint, r, Offset(cx, size.height * 0.50f))
        drawCircle(tint, r, Offset(cx, size.height * 0.75f))
    }
}

@Composable
internal fun LinearDeviceIcon(isLaptop: Boolean, tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        if (!isLaptop) {
            val w = size.width * 0.56f
            val h = size.height * 0.84f
            val x = (size.width - w) / 2f
            val y = (size.height - h) / 2f
            drawRoundRect(tint, Offset(x, y), Size(w, h), CornerRadius(3.dp.toPx()), style = Stroke(sw))
            drawCircle(tint, 1.dp.toPx(), Offset(size.width / 2f, y + h - 3.dp.toPx()))
        } else {
            val w = size.width * 0.74f
            val h = size.height * 0.50f
            val x = (size.width - w) / 2f
            val y = size.height * 0.22f
            drawRoundRect(tint, Offset(x, y), Size(w, h), CornerRadius(2.5.dp.toPx()), style = Stroke(sw))
            drawLine(
                tint,
                Offset(size.width * 0.08f, y + h + 3.dp.toPx()),
                Offset(size.width * 0.92f, y + h + 3.dp.toPx()),
                sw,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
internal fun LinearLockIcon(tint: Color, iconSize: Dp = 15.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.6.dp.toPx()
        val bw = size.width * 0.68f
        val bh = size.height * 0.48f
        val bx = (size.width - bw) / 2f
        val by = size.height * 0.42f
        drawRoundRect(tint, Offset(bx, by), Size(bw, bh), CornerRadius(2.dp.toPx()), style = Stroke(sw))
        val shackle = Path().apply {
            moveTo(size.width * 0.30f, by)
            lineTo(size.width * 0.30f, size.height * 0.26f)
            cubicTo(
                size.width * 0.30f, size.height * 0.10f,
                size.width * 0.70f, size.height * 0.10f,
                size.width * 0.70f, size.height * 0.26f
            )
            lineTo(size.width * 0.70f, by)
        }
        drawPath(shackle, tint, style = Stroke(sw, cap = StrokeCap.Round))
    }
}

@Composable
internal fun LinearCopyIcon(tint: Color, iconSize: Dp = 20.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.7.dp.toPx()
        val s = size.width
        drawRoundRect(tint, Offset(s * 0.32f, s * 0.28f), Size(s * 0.50f, s * 0.56f), CornerRadius(2.5.dp.toPx()), style = Stroke(sw))
        val back = Path().apply {
            moveTo(s * 0.66f, s * 0.20f)
            lineTo(s * 0.24f, s * 0.20f)
            lineTo(s * 0.24f, s * 0.68f)
        }
        drawPath(back, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun LinearQrIcon(tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        val s = size.width
        val box = s * 0.32f
        drawRoundRect(tint, Offset(s * 0.14f, s * 0.14f), Size(box, box), CornerRadius(2.dp.toPx()), style = Stroke(sw))
        drawRoundRect(tint, Offset(s * 0.54f, s * 0.14f), Size(box, box), CornerRadius(2.dp.toPx()), style = Stroke(sw))
        drawRoundRect(tint, Offset(s * 0.14f, s * 0.54f), Size(box, box), CornerRadius(2.dp.toPx()), style = Stroke(sw))
        drawRect(tint, Offset(s * 0.56f, s * 0.56f), Size(s * 0.12f, s * 0.12f))
        drawRect(tint, Offset(s * 0.72f, s * 0.72f), Size(s * 0.14f, s * 0.14f))
    }
}

@Composable
internal fun LinearFolderIcon(tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        val s = size.width
        val path = Path().apply {
            moveTo(s * 0.14f, s * 0.28f)
            lineTo(s * 0.42f, s * 0.28f)
            lineTo(s * 0.50f, s * 0.38f)
            lineTo(s * 0.86f, s * 0.38f)
            lineTo(s * 0.86f, s * 0.76f)
            lineTo(s * 0.14f, s * 0.76f)
            close()
        }
        drawPath(path, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun LinearShieldIcon(tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        val s = size.width
        val path = Path().apply {
            moveTo(s * 0.50f, s * 0.14f)
            lineTo(s * 0.82f, s * 0.26f)
            lineTo(s * 0.80f, s * 0.54f)
            quadraticTo(s * 0.76f, s * 0.76f, s * 0.50f, s * 0.88f)
            quadraticTo(s * 0.24f, s * 0.76f, s * 0.20f, s * 0.54f)
            lineTo(s * 0.18f, s * 0.26f)
            close()
        }
        drawPath(path, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun LinearDevicesIcon(tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        val s = size.width
        // Back monitor
        drawRoundRect(tint, Offset(s * 0.10f, s * 0.22f), Size(s * 0.60f, s * 0.40f), CornerRadius(2.5.dp.toPx()), style = Stroke(sw))
        drawLine(tint, Offset(s * 0.18f, s * 0.70f), Offset(s * 0.52f, s * 0.70f), sw, cap = StrokeCap.Round)
        // Front phone
        drawRoundRect(tint, Offset(s * 0.62f, s * 0.36f), Size(s * 0.28f, s * 0.46f), CornerRadius(2.5.dp.toPx()), style = Stroke(sw))
    }
}

@Composable
internal fun LinearPluginIcon(tint: Color, iconSize: Dp = 22.dp) {
    Canvas(Modifier.size(iconSize)) {
        val sw = 1.8.dp.toPx()
        val s = size.width
        drawRoundRect(tint, Offset(s * 0.22f, s * 0.22f), Size(s * 0.56f, s * 0.56f), CornerRadius(5.dp.toPx()), style = Stroke(sw))
        drawCircle(tint, 2.dp.toPx(), Offset(s * 0.50f, s * 0.50f))
    }
}
