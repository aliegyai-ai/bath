package com.ali.bath

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ── «سينما كلاسيك»: red velvet, gold, ivory ──
val Page = Color(0xFF1A0A0C)
val Bg = Color(0xFF2A0C11)
val Card = Color(0xFF3A1118)
val Card2 = Color(0xFF4A1820)
val Line = Color(0xFF6B2A33)
val Ivory = Color(0xFFF7EBD8)
val Muted = Color(0xFFD9B9A0)
val Accent = Color(0xFFE2B45A)   // gold
val Velvet = Color(0xFF9E2A35)
val OnAccent = Color(0xFF2A0C11)
val Danger = Color(0xFFFF8A80)

val Ruqaa = FontFamily(
    Font(R.font.aref_ruqaa_regular, FontWeight.Normal),
    Font(R.font.aref_ruqaa_bold, FontWeight.Bold),
)
val Naskh = FontFamily(
    Font(R.font.naskh, FontWeight.Normal),
    Font(R.font.naskh, FontWeight.Medium),
    Font(R.font.naskh, FontWeight.SemiBold),
    Font(R.font.naskh, FontWeight.Bold),
)

private val typography = Typography().let { t ->
    fun TextStyle.naskh() = copy(fontFamily = Naskh)
    t.copy(
        displayLarge = t.displayLarge.copy(fontFamily = Ruqaa),
        displayMedium = t.displayMedium.copy(fontFamily = Ruqaa),
        displaySmall = t.displaySmall.copy(fontFamily = Ruqaa),
        headlineLarge = t.headlineLarge.copy(fontFamily = Ruqaa),
        headlineMedium = t.headlineMedium.copy(fontFamily = Ruqaa),
        headlineSmall = t.headlineSmall.copy(fontFamily = Ruqaa),
        titleLarge = t.titleLarge.copy(fontFamily = Ruqaa),
        titleMedium = t.titleMedium.naskh(),
        titleSmall = t.titleSmall.naskh(),
        bodyLarge = t.bodyLarge.naskh(),
        bodyMedium = t.bodyMedium.naskh(),
        bodySmall = t.bodySmall.naskh(),
        labelLarge = t.labelLarge.naskh(),
        labelMedium = t.labelMedium.naskh(),
        labelSmall = t.labelSmall.naskh(),
    )
}

@Composable
fun BathTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent, onPrimary = OnAccent,
            secondary = Velvet, onSecondary = Ivory,
            background = Bg, onBackground = Ivory,
            surface = Card, onSurface = Ivory,
            surfaceVariant = Card2, onSurfaceVariant = Muted,
            surfaceContainer = Card, surfaceContainerHigh = Card2, surfaceContainerHighest = Card2,
            outline = Line, outlineVariant = Line, error = Danger,
        ),
        typography = typography,
    ) {
        ProvideTextStyle(TextStyle(fontFamily = Naskh, color = Ivory), content)
    }
}

/** Tablet = smallest side ≥ 600dp (the Huawei MatePad, etc.). */
@Composable
fun isTablet(): Boolean = LocalConfiguration.current.smallestScreenWidthDp >= 600

@Composable
fun isWide(): Boolean = LocalConfiguration.current.screenWidthDp >= 600

/** Line — diamond — line, the gold divider used across the app. */
@Composable
fun Ornament(modifier: Modifier = Modifier, width: Dp = 150.dp) {
    Canvas(modifier.width(width).height(14.dp)) {
        val w = size.width; val h = size.height; val cy = h / 2
        val gap = w * 0.14f
        drawLine(Accent, Offset(0f, cy), Offset(w / 2 - gap, cy), 1.5f)
        drawLine(Accent, Offset(w / 2 + gap, cy), Offset(w, cy), 1.5f)
        val d = h * 0.42f
        val p = Path().apply {
            moveTo(w / 2, cy - d); lineTo(w / 2 + d, cy); lineTo(w / 2, cy + d); lineTo(w / 2 - d, cy); close()
        }
        drawPath(p, Accent, style = Stroke(1.8f))
        drawCircle(Accent, 2.4f, Offset(w / 2 - gap + 4f, cy))
        drawCircle(Accent, 2.4f, Offset(w / 2 + gap - 4f, cy))
    }
}

/** The app's emblem: gold rings around a play mark. */
@Composable
fun Emblem(size: Dp = 76.dp) {
    Canvas(Modifier.size(size)) {
        val r = this.size.minDimension / 2
        val c = center
        drawCircle(Accent, r * 0.94f, c, style = Stroke(2f))
        drawCircle(Accent, r * 0.82f, c, style = Stroke(1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 6f))))
        drawCircle(Accent, r * 0.66f, c)
        val t = Path().apply {
            moveTo(c.x - r * 0.18f, c.y - r * 0.3f); lineTo(c.x + r * 0.32f, c.y); lineTo(c.x - r * 0.18f, c.y + r * 0.3f); close()
        }
        drawPath(t, OnAccent)
    }
}

/** A "poster" tile for a video (no artwork available, so a velvet gradient with the title). */
@Composable
fun PosterTile(title: String, modifier: Modifier = Modifier, seed: Int = title.hashCode(), progress: Float? = null) {
    val palettes = listOf(
        listOf(Velvet, Color(0xFF140507)),
        listOf(Card2, Velvet),
        listOf(Line, Color(0xFF140507)),
    )
    val pal = palettes[Math.floorMod(seed, palettes.size)]
    Box(
        modifier
            .background(Brush.linearGradient(pal), RoundedCornerShape(10.dp))
            .border(1.dp, Line, RoundedCornerShape(10.dp))
    ) {
        Text(
            title, color = Ivory, fontFamily = Ruqaa, fontSize = 17.sp, lineHeight = 22.sp, maxLines = 3,
            modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
        )
        if (progress != null && progress > 0f) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x55000000))) {
                Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight().background(Accent))
            }
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, fontFamily = Ruqaa, fontSize = 22.sp, color = Ivory)
}
