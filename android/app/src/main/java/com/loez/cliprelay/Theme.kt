package com.loez.cliprelay

import android.app.Activity
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

enum class AppPalette(
    val key: String,
    val label: String,
    val previewPrimary: Color,
    val previewBackground: Color,
    val previewContainer: Color
) {
    SKY_BLUE("sky_blue", "晴空蓝", Color(0xFF1A62A8), Color(0xFFF7F9FC), Color(0xFFDCE9F8)),
    SLATE_BLUE("slate_blue", "石板蓝", Color(0xFF3B5B82), Color(0xFFF6F7F9), Color(0xFFE4EBF3)),
    GRAPHITE("graphite", "石墨灰", Color(0xFF26292E), Color(0xFFF5F5F4), Color(0xFFE3E6EA)),
    SOFT_INDIGO("soft_indigo", "柔雾靛", Color(0xFF4A5488), Color(0xFFF6F6FA), Color(0xFFE5E7F5)),
    WARM_STONE("warm_stone", "温润岩", Color(0xFF4E4A43), Color(0xFFF8F6F2), Color(0xFFE8E3DC)),
    MIST_MOSS("mist_moss", "雾松绿", Color(0xFF4A6A58), Color(0xFFF5F7F5), Color(0xFFE1EBE5)),
    SEA_SALT("sea_salt", "暮霭盐", Color(0xFF3A6A78), Color(0xFFF4F8F9), Color(0xFFDCEBEF)),
    MUTED_PLUM("muted_plum", "烟梅紫", Color(0xFF6A4F6B), Color(0xFFF8F6F8), Color(0xFFEDE4EE)),
    CLASSIC_TEAL("classic_teal", "经典青", Color(0xFF036A71), Color(0xFFFAF8F5), Color(0xFFE2F1F2));

    fun lightScheme(): ColorScheme = when (this) {
        SKY_BLUE -> lightColorScheme(
            primary = Color(0xFF1A62A8), onPrimary = Color.White,
            primaryContainer = Color(0xFFDCE9F8), onPrimaryContainer = Color(0xFF0C3A6B),
            secondary = Color(0xFF2F7A52), onSecondary = Color.White,
            secondaryContainer = Color(0xFFDCE9F8), onSecondaryContainer = Color(0xFF0C3A6B),
            tertiary = Color(0xFF8C5319), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF7F9FC), onBackground = Color(0xFF191C20),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF191C20),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFEEF2F7),
            surfaceContainer = Color(0xFFE6ECF4),
            surfaceContainerHigh = Color(0xFFDFE6F0),
            surfaceVariant = Color(0xFFE8EEF5), onSurfaceVariant = Color(0xFF515A66),
            outline = Color(0xFF737C88), outlineVariant = Color(0xFFDFE5EE),
            surfaceTint = Color(0xFF1A62A8)
        )
        SLATE_BLUE -> lightColorScheme(
            primary = Color(0xFF3B5B82), onPrimary = Color.White,
            primaryContainer = Color(0xFFE4EBF3), onPrimaryContainer = Color(0xFF1F3754),
            secondary = Color(0xFF3E7A5D), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE4EBF3), onSecondaryContainer = Color(0xFF1F3754),
            tertiary = Color(0xFF82562B), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF6F7F9), onBackground = Color(0xFF1A1D21),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF1A1D21),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFECEFF3),
            surfaceContainer = Color(0xFFE4E8EE),
            surfaceContainerHigh = Color(0xFFDDE2E9),
            surfaceVariant = Color(0xFFE8EBF0), onSurfaceVariant = Color(0xFF555D66),
            outline = Color(0xFF757C85), outlineVariant = Color(0xFFDCE1E8),
            surfaceTint = Color(0xFF3B5B82)
        )
        GRAPHITE -> lightColorScheme(
            primary = Color(0xFF26292E), onPrimary = Color.White,
            primaryContainer = Color(0xFFE3E6EA), onPrimaryContainer = Color(0xFF1A1C20),
            secondary = Color(0xFF3A7856), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE3E6EA), onSecondaryContainer = Color(0xFF1A1C20),
            tertiary = Color(0xFF7D5A2E), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF5F5F4), onBackground = Color(0xFF181A1C),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF181A1C),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFEAEAEA),
            surfaceContainer = Color(0xFFE2E2E2),
            surfaceContainerHigh = Color(0xFFDADADA),
            surfaceVariant = Color(0xFFE7E7E6), onSurfaceVariant = Color(0xFF5A5E63),
            outline = Color(0xFF787B80), outlineVariant = Color(0xFFDCDCDC),
            surfaceTint = Color(0xFF26292E)
        )
        SOFT_INDIGO -> lightColorScheme(
            primary = Color(0xFF4A5488), onPrimary = Color.White,
            primaryContainer = Color(0xFFE5E7F5), onPrimaryContainer = Color(0xFF252C52),
            secondary = Color(0xFF3E7A5D), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE5E7F5), onSecondaryContainer = Color(0xFF252C52),
            tertiary = Color(0xFF82532C), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF6F6FA), onBackground = Color(0xFF1B1C22),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF1B1C22),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFECECF3),
            surfaceContainer = Color(0xFFE4E5EE),
            surfaceContainerHigh = Color(0xFFDCDEE8),
            surfaceVariant = Color(0xFFE8E9F1), onSurfaceVariant = Color(0xFF565866),
            outline = Color(0xFF757784), outlineVariant = Color(0xFFDDDDE7),
            surfaceTint = Color(0xFF4A5488)
        )
        WARM_STONE -> lightColorScheme(
            primary = Color(0xFF4E4A43), onPrimary = Color.White,
            primaryContainer = Color(0xFFE8E3DC), onPrimaryContainer = Color(0xFF2B2824),
            secondary = Color(0xFF43745A), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE8E3DC), onSecondaryContainer = Color(0xFF2B2824),
            tertiary = Color(0xFF825027), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF8F6F2), onBackground = Color(0xFF211F1B),
            surface = Color(0xFFFDFCFA), onSurface = Color(0xFF211F1B),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFEFECE6),
            surfaceContainer = Color(0xFFE7E3DC),
            surfaceContainerHigh = Color(0xFFDFDAD2),
            surfaceVariant = Color(0xFFECE8E1), onSurfaceVariant = Color(0xFF5E5A52),
            outline = Color(0xFF7C776E), outlineVariant = Color(0xFFE2DDD5),
            surfaceTint = Color(0xFF4E4A43)
        )
        MIST_MOSS -> lightColorScheme(
            primary = Color(0xFF4A6A58), onPrimary = Color.White,
            primaryContainer = Color(0xFFE1EBE5), onPrimaryContainer = Color(0xFF243B2E),
            secondary = Color(0xFF3E7555), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE1EBE5), onSecondaryContainer = Color(0xFF243B2E),
            tertiary = Color(0xFF825529), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF5F7F5), onBackground = Color(0xFF1A1F1B),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF1A1F1B),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFEBF0EC),
            surfaceContainer = Color(0xFFE2E9E4),
            surfaceContainerHigh = Color(0xFFD9E1DB),
            surfaceVariant = Color(0xFFE6ECE8), onSurfaceVariant = Color(0xFF525C55),
            outline = Color(0xFF717A74), outlineVariant = Color(0xFFDBE3DC),
            surfaceTint = Color(0xFF4A6A58)
        )
        SEA_SALT -> lightColorScheme(
            primary = Color(0xFF3A6A78), onPrimary = Color.White,
            primaryContainer = Color(0xFFDCEBEF), onPrimaryContainer = Color(0xFF1A3B45),
            secondary = Color(0xFF35785D), onSecondary = Color.White,
            secondaryContainer = Color(0xFFDCEBEF), onSecondaryContainer = Color(0xFF1A3B45),
            tertiary = Color(0xFF825429), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF4F8F9), onBackground = Color(0xFF181F21),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF181F21),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFE8F0F2),
            surfaceContainer = Color(0xFFDFE8EB),
            surfaceContainerHigh = Color(0xFFD6E1E4),
            surfaceVariant = Color(0xFFE4ECF0), onSurfaceVariant = Color(0xFF4F5D61),
            outline = Color(0xFF6F7C80), outlineVariant = Color(0xFFD7E3E6),
            surfaceTint = Color(0xFF3A6A78)
        )
        MUTED_PLUM -> lightColorScheme(
            primary = Color(0xFF6A4F6B), onPrimary = Color.White,
            primaryContainer = Color(0xFFEDE4EE), onPrimaryContainer = Color(0xFF3A253B),
            secondary = Color(0xFF3E7858), onSecondary = Color.White,
            secondaryContainer = Color(0xFFEDE4EE), onSecondaryContainer = Color(0xFF3A253B),
            tertiary = Color(0xFF855229), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFF8F6F8), onBackground = Color(0xFF201B21),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF201B21),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFEFEBF0),
            surfaceContainer = Color(0xFFE7E1E8),
            surfaceContainerHigh = Color(0xFFDFD8E0),
            surfaceVariant = Color(0xFFECE6ED), onSurfaceVariant = Color(0xFF5E545F),
            outline = Color(0xFF7D727E), outlineVariant = Color(0xFFE2DCE3),
            surfaceTint = Color(0xFF6A4F6B)
        )
        CLASSIC_TEAL -> lightColorScheme(
            primary = Color(0xFF036A71), onPrimary = Color.White,
            primaryContainer = Color(0xFFE2F1F2), onPrimaryContainer = Color(0xFF00363A),
            secondary = Color(0xFF13743C), onSecondary = Color.White,
            secondaryContainer = Color(0xFFE2F1F2), onSecondaryContainer = Color(0xFF00363A),
            tertiary = Color(0xFF6E3A13), onTertiary = Color.White,
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFDECEB), onErrorContainer = Color(0xFF7A0E0E),
            background = Color(0xFFFAF8F5), onBackground = Color(0xFF1A1E1D),
            surface = Color(0xFFFDFBFA), onSurface = Color(0xFF1A1E1D),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFF5F2EC),
            surfaceContainer = Color(0xFFEFEBE3),
            surfaceContainerHigh = Color(0xFFE9E4DA),
            surfaceVariant = Color(0xFFEBE7DF), onSurfaceVariant = Color(0xFF4B5250),
            outline = Color(0xFF6E7573), outlineVariant = Color(0xFFE4DFD6),
            surfaceTint = Color(0xFF036A71)
        )
    }

    fun darkScheme(): ColorScheme = when (this) {
        SKY_BLUE -> darkColorScheme(
            primary = Color(0xFF9EC8F8), onPrimary = Color(0xFF07315E),
            primaryContainer = Color(0xFF184A7F), onPrimaryContainer = Color(0xFFD6E6FA),
            secondary = Color(0xFF8BD4A8), onSecondary = Color(0xFF08391F),
            secondaryContainer = Color(0xFF184A7F), onSecondaryContainer = Color(0xFFD6E6FA),
            tertiary = Color(0xFFF0BC84), onTertiary = Color(0xFF4A2800),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF111418), onBackground = Color(0xFFE2E6EC),
            surface = Color(0xFF181C21), onSurface = Color(0xFFE2E6EC),
            surfaceContainerLowest = Color(0xFF0D1013),
            surfaceContainerLow = Color(0xFF1A1F25),
            surfaceContainer = Color(0xFF20262D),
            surfaceContainerHigh = Color(0xFF2A313A),
            surfaceVariant = Color(0xFF2B323B), onSurfaceVariant = Color(0xFFB9C1CB),
            outline = Color(0xFF868F9A), outlineVariant = Color(0xFF303842),
            surfaceTint = Color(0xFF9EC8F8)
        )
        SLATE_BLUE -> darkColorScheme(
            primary = Color(0xFFA4C0E2), onPrimary = Color(0xFF132D4A),
            primaryContainer = Color(0xFF284668), onPrimaryContainer = Color(0xFFD8E6F7),
            secondary = Color(0xFF8ED1AF), onSecondary = Color(0xFF0B3A24),
            secondaryContainer = Color(0xFF284668), onSecondaryContainer = Color(0xFFD8E6F7),
            tertiary = Color(0xFFE6BE91), onTertiary = Color(0xFF472A09),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF121519), onBackground = Color(0xFFE3E6EA),
            surface = Color(0xFF191D23), onSurface = Color(0xFFE3E6EA),
            surfaceContainerLowest = Color(0xFF0E1014),
            surfaceContainerLow = Color(0xFF1B2026),
            surfaceContainer = Color(0xFF21272E),
            surfaceContainerHigh = Color(0xFF2B323A),
            surfaceVariant = Color(0xFF2E353E), onSurfaceVariant = Color(0xFFBAC2CB),
            outline = Color(0xFF868E98), outlineVariant = Color(0xFF323942),
            surfaceTint = Color(0xFFA4C0E2)
        )
        GRAPHITE -> darkColorScheme(
            primary = Color(0xFFD6D9DE), onPrimary = Color(0xFF1B1D21),
            primaryContainer = Color(0xFF32363C), onPrimaryContainer = Color(0xFFE8EAEE),
            secondary = Color(0xFF8CD1AA), onSecondary = Color(0xFF0B3820),
            secondaryContainer = Color(0xFF32363C), onSecondaryContainer = Color(0xFFE8EAEE),
            tertiary = Color(0xFFE2BE92), onTertiary = Color(0xFF452B0A),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF121314), onBackground = Color(0xFFE5E6E7),
            surface = Color(0xFF1A1B1D), onSurface = Color(0xFFE5E6E7),
            surfaceContainerLowest = Color(0xFF0E0F10),
            surfaceContainerLow = Color(0xFF1C1E20),
            surfaceContainer = Color(0xFF232528),
            surfaceContainerHigh = Color(0xFF2D3033),
            surfaceVariant = Color(0xFF313337), onSurfaceVariant = Color(0xFFBFC2C6),
            outline = Color(0xFF8B8E93), outlineVariant = Color(0xFF35373B),
            surfaceTint = Color(0xFFD6D9DE)
        )
        SOFT_INDIGO -> darkColorScheme(
            primary = Color(0xFFB9C1EC), onPrimary = Color(0xFF1E254B),
            primaryContainer = Color(0xFF343C69), onPrimaryContainer = Color(0xFFDEE2FA),
            secondary = Color(0xFF8ED1AF), onSecondary = Color(0xFF0B3A24),
            secondaryContainer = Color(0xFF343C69), onSecondaryContainer = Color(0xFFDEE2FA),
            tertiary = Color(0xFFE5BC95), onTertiary = Color(0xFF47290D),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF131419), onBackground = Color(0xFFE4E5EC),
            surface = Color(0xFF1B1D24), onSurface = Color(0xFFE4E5EC),
            surfaceContainerLowest = Color(0xFF0F1014),
            surfaceContainerLow = Color(0xFF1D1F27),
            surfaceContainer = Color(0xFF232630),
            surfaceContainerHigh = Color(0xFF2D303C),
            surfaceVariant = Color(0xFF303340), onSurfaceVariant = Color(0xFFBCBECB),
            outline = Color(0xFF888A97), outlineVariant = Color(0xFF343744),
            surfaceTint = Color(0xFFB9C1EC)
        )
        WARM_STONE -> darkColorScheme(
            primary = Color(0xFFCFC8BD), onPrimary = Color(0xFF2A2621),
            primaryContainer = Color(0xFF3F3B35), onPrimaryContainer = Color(0xFFEBE6DE),
            secondary = Color(0xFF94CFAF), onSecondary = Color(0xFF0D3823),
            secondaryContainer = Color(0xFF3F3B35), onSecondaryContainer = Color(0xFFEBE6DE),
            tertiary = Color(0xFFE6BA92), onTertiary = Color(0xFF492909),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF151412), onBackground = Color(0xFFE9E6E0),
            surface = Color(0xFF1D1B18), onSurface = Color(0xFFE9E6E0),
            surfaceContainerLowest = Color(0xFF100F0D),
            surfaceContainerLow = Color(0xFF201E1B),
            surfaceContainer = Color(0xFF272420),
            surfaceContainerHigh = Color(0xFF312E29),
            surfaceVariant = Color(0xFF35322C), onSurfaceVariant = Color(0xFFC5C0B7),
            outline = Color(0xFF8E8980), outlineVariant = Color(0xFF3A3630),
            surfaceTint = Color(0xFFCFC8BD)
        )
        MIST_MOSS -> darkColorScheme(
            primary = Color(0xFFA2C6B0), onPrimary = Color(0xFF163223),
            primaryContainer = Color(0xFF2E4D3C), onPrimaryContainer = Color(0xFFD2EADC),
            secondary = Color(0xFF8DD0A8), onSecondary = Color(0xFF0B381F),
            secondaryContainer = Color(0xFF2E4D3C), onSecondaryContainer = Color(0xFFD2EADC),
            tertiary = Color(0xFFE3BE92), onTertiary = Color(0xFF462B09),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF121614), onBackground = Color(0xFFE1E7E3),
            surface = Color(0xFF191F1C), onSurface = Color(0xFFE1E7E3),
            surfaceContainerLowest = Color(0xFF0E110F),
            surfaceContainerLow = Color(0xFF1C221F),
            surfaceContainer = Color(0xFF222925),
            surfaceContainerHigh = Color(0xFF2C3430),
            surfaceVariant = Color(0xFF303833), onSurfaceVariant = Color(0xFFB9C4BC),
            outline = Color(0xFF848F87), outlineVariant = Color(0xFF323B35),
            surfaceTint = Color(0xFFA2C6B0)
        )
        SEA_SALT -> darkColorScheme(
            primary = Color(0xFF98CBD8), onPrimary = Color(0xFF0D333E),
            primaryContainer = Color(0xFF224F5C), onPrimaryContainer = Color(0xFFCAEAF2),
            secondary = Color(0xFF88D1B4), onSecondary = Color(0xFF083827),
            secondaryContainer = Color(0xFF224F5C), onSecondaryContainer = Color(0xFFCAEAF2),
            tertiary = Color(0xFFE6BE91), onTertiary = Color(0xFF482909),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF111618), onBackground = Color(0xFFE0E7E9),
            surface = Color(0xFF181F21), onSurface = Color(0xFFE0E7E9),
            surfaceContainerLowest = Color(0xFF0D1113),
            surfaceContainerLow = Color(0xFF1B2225),
            surfaceContainer = Color(0xFF212A2D),
            surfaceContainerHigh = Color(0xFF2B3538),
            surfaceVariant = Color(0xFF2E383C), onSurfaceVariant = Color(0xFFB6C3C7),
            outline = Color(0xFF828F93), outlineVariant = Color(0xFF313C40),
            surfaceTint = Color(0xFF98CBD8)
        )
        MUTED_PLUM -> darkColorScheme(
            primary = Color(0xFFD2B6D3), onPrimary = Color(0xFF372038),
            primaryContainer = Color(0xFF503551), onPrimaryContainer = Color(0xFFF0DDF1),
            secondary = Color(0xFF8ED1AB), onSecondary = Color(0xFF0B3820),
            secondaryContainer = Color(0xFF503551), onSecondaryContainer = Color(0xFFF0DDF1),
            tertiary = Color(0xFFE7BA95), onTertiary = Color(0xFF4A280A),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF161316), onBackground = Color(0xFFE8E2E9),
            surface = Color(0xFF1E1A1F), onSurface = Color(0xFFE8E2E9),
            surfaceContainerLowest = Color(0xFF110F11),
            surfaceContainerLow = Color(0xFF211C22),
            surfaceContainer = Color(0xFF282229),
            surfaceContainerHigh = Color(0xFF332C34),
            surfaceVariant = Color(0xFF373038), onSurfaceVariant = Color(0xFFC6BBC7),
            outline = Color(0xFF8F8490), outlineVariant = Color(0xFF3A333B),
            surfaceTint = Color(0xFFD2B6D3)
        )
        CLASSIC_TEAL -> darkColorScheme(
            primary = Color(0xFF81D8D6), onPrimary = Color(0xFF00363A),
            primaryContainer = Color(0xFF036A71), onPrimaryContainer = Color(0xFFC7F4F3),
            secondary = Color(0xFF80D996), onSecondary = Color(0xFF003919),
            secondaryContainer = Color(0xFF036A71), onSecondaryContainer = Color(0xFFC7F4F3),
            tertiary = Color(0xFFFFB688), onTertiary = Color(0xFF512400),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690004),
            errorContainer = Color(0xFF930009), onErrorContainer = Color(0xFFFFDAD5),
            background = Color(0xFF141817), onBackground = Color(0xFFE2E6E4),
            surface = Color(0xFF1A1F1E), onSurface = Color(0xFFE2E6E4),
            surfaceContainerLowest = Color(0xFF0F1312),
            surfaceContainerLow = Color(0xFF181D1C),
            surfaceContainer = Color(0xFF1F2524),
            surfaceContainerHigh = Color(0xFF282F2E),
            surfaceVariant = Color(0xFF3B4341), onSurfaceVariant = Color(0xFFBAC2C0),
            outline = Color(0xFF87908E), outlineVariant = Color(0xFF323937),
            surfaceTint = Color(0xFF81D8D6)
        )
    }

    companion object {
        fun fromKey(key: String?): AppPalette = entries.firstOrNull { it.key == key } ?: SKY_BLUE
    }
}

data class ThemePrefs(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val palette: AppPalette = AppPalette.SKY_BLUE
)

object ThemeState {
    private val _prefs = MutableStateFlow(ThemePrefs())
    val prefs: StateFlow<ThemePrefs> = _prefs.asStateFlow()

    @Volatile
    private var initialized = false

    fun ensureLoaded(context: Context) {
        if (initialized) return
        val store = ConfigStore(context)
        _prefs.value = ThemePrefs(
            mode = store.themeMode,
            dynamicColor = store.dynamicColorEnabled,
            palette = store.appPalette
        )
        initialized = true
    }

    fun updateMode(mode: ThemeMode) {
        _prefs.update { it.copy(mode = mode) }
    }

    fun updateDynamicColor(enabled: Boolean) {
        _prefs.update { it.copy(dynamicColor = enabled) }
    }

    fun updatePalette(palette: AppPalette) {
        _prefs.update { it.copy(palette = palette) }
    }
}

internal fun resolveThemeSummary(prefs: ThemePrefs): String {
    val dynamicActive = prefs.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val colorPart = if (dynamicActive) "壁纸取色" else prefs.palette.label
    return "${prefs.mode.label} · $colorPart"
}

private val ClipRelayTypography = Typography(
    headlineLarge = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
)

@Composable
internal fun ClipRelayTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { ThemeState.ensureLoaded(context) }
    val prefs by ThemeState.prefs.collectAsStateWithLifecycle()

    val dark = when (prefs.mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val useDynamic = prefs.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val colors = if (useDynamic) {
        val base = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        // Preserve clear semantic green for "connected / OK / E2EE" while keeping wallpaper accents on buttons.
        val connectedGreen = if (dark) Color(0xFF8BD4A8) else Color(0xFF2E7D52)
        base.copy(
            secondary = connectedGreen,
            secondaryContainer = base.primaryContainer,
            onSecondaryContainer = base.onPrimaryContainer
        )
    } else {
        if (dark) prefs.palette.darkScheme() else prefs.palette.lightScheme()
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = colors.background.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = colors.surface.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }

    val shapes = Shapes(
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(24.dp)
    )
    MaterialTheme(
        colorScheme = colors,
        typography = ClipRelayTypography,
        shapes = shapes,
        content = content
    )
}

@Composable
internal fun ThemePickerPage(store: ConfigStore, deviceName: String, onBack: () -> Unit) {
    val prefs by ThemeState.prefs.collectAsStateWithLifecycle()
    val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    PageScaffold("外观与主题", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Compact live preview strip
            TonalSection {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.secondary)
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "已连接",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            deviceName.ifBlank { "演示手机" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            "立即同步",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }

            // Light / Dark / System mode
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("深浅模式")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ThemeMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = prefs.mode == mode,
                            onClick = { store.themeMode = mode },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = ThemeMode.entries.size),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(
                                mode.label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Dynamic wallpaper color toggle
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("动态取色")
                TonalSection {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = dynamicSupported) {
                                store.dynamicColorEnabled = !prefs.dynamicColor
                            }
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "跟随系统壁纸配色",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (dynamicSupported) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                if (dynamicSupported) "Android 12+ 自动提取壁纸色" else "需要 Android 12 及以上系统",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = prefs.dynamicColor && dynamicSupported,
                            enabled = dynamicSupported,
                            onCheckedChange = { store.dynamicColorEnabled = it }
                        )
                    }
                }
            }

            // Built-in palette grid (9 palettes)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    SectionLabel("内置配色")
                    if (prefs.dynamicColor && dynamicSupported) {
                        Text(
                            "关闭壁纸取色后生效",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                val dimmed = prefs.dynamicColor && dynamicSupported
                val rows = AppPalette.entries.chunked(2)
                Column(
                    modifier = Modifier.alpha(if (dimmed) 0.62f else 1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rows.forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            pair.forEach { palette ->
                                val selected = prefs.palette == palette
                                PaletteSwatchTile(
                                    palette = palette,
                                    selected = selected,
                                    onClick = {
                                        store.appPalette = palette
                                        if (dimmed) store.dynamicColorEnabled = false
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (pair.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PaletteSwatchTile(
    palette: AppPalette,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    val bgColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    else MaterialTheme.colorScheme.surfaceContainerLow

    Surface(
        modifier = modifier
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        color = bgColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(if (selected) 1.5.dp else 0.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(palette.previewBackground)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(palette.previewPrimary)
                )
            }
            Text(
                palette.label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (selected) {
                Text(
                    "✓",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
