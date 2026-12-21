package com.phoneuse.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont
import androidx.compose.ui.unit.sp
import com.phoneuse.R
import com.phoneuse.app.ThemeMode

/** Design tokens for the light and dark themes. */
@Immutable
data class PuColors(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val line: Color,
    val lineSoft: Color,
    val inputBorder: Color,
    val text: Color,
    val textSub: Color,
    /** Secondary body text (step lines, card bodies). */
    val text2: Color,
    val bubble: Color,
    /** Fill of primary buttons, send/stop and switches. */
    val primary: Color,
    val onPrimary: Color,
    val accent: Color,
    val accentText: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val danger: Color,
    val dangerSoft: Color,
    val dangerBorder: Color,
    val money: Color,
    val moneySoft: Color,
    val moneyBorder: Color,
    val secure: Color,
    val secureSoft: Color,
    val secureBorder: Color,
    val success: Color,
    /** Sunken boxes inside cards (file lists, quoted content). */
    val sunken: Color,
    val chip: Color,
    val segmentBg: Color,
    val segmentOn: Color,
    val switchOff: Color,
    val radioOff: Color,
    val scrim: Color,
    val glow: Color,
    val agentDot: Color,
    val liveBg: Color,
    val liveBorder: Color,
    val liveText: Color,
    /** Memory purple: used-memory chips, the "기억했어요" line. */
    val memory: Color,
    val memorySoft: Color,
    val memoryText: Color,
    /** Background of a memory the app is not sure about ("맞나요?"). */
    val guessBg: Color,
) {
    // Reuse the same opaque surface fills across screens, including scrolling lists.
    val pageWash = Brush.verticalGradient(listOf(lerp(bg, accent, .075f), bg, bg))
    val panelFill = Brush.horizontalGradient(listOf(lerp(surface, accent, .045f), surface))
    val messageFill = Brush.horizontalGradient(listOf(bubble, lerp(bubble, accent, .11f)))
    val actionFill = Brush.horizontalGradient(listOf(primary, if (dark) Color(0xFF89DDF3) else Color(0xFF345AB9)))
}

val LightPu = PuColors(
    dark = false,
    bg = Color(0xFFF5F6FC),
    surface = Color(0xFFFFFFFF),
    line = Color(0xFFDCE0EF),
    lineSoft = Color(0xFFE7EAF5),
    inputBorder = Color(0xFFC7CEE4),
    text = Color(0xFF171B32),
    textSub = Color(0xFF535E79),
    text2 = Color(0xFF353D57),
    bubble = Color(0xFFE5E6FF),
    primary = Color(0xFF5145BF),
    onPrimary = Color(0xFFFFFFFF),
    accent = Color(0xFF6254D4),
    accentText = Color(0xFF493CA9),
    accentSoft = Color(0xFFECEAFE),
    accentBorder = Color(0xFFCFC9FA),
    danger = Color(0xFFB42318),
    dangerSoft = Color(0xFFFEF0EE),
    dangerBorder = Color(0xFFF3C9C3),
    money = Color(0xFFB23C14),
    moneySoft = Color(0xFFFCEDE7),
    moneyBorder = Color(0xFFF3CDBE),
    secure = Color(0xFF171816),
    secureSoft = Color(0xFFF2F2EF),
    secureBorder = Color(0xFFE3E3DE),
    success = Color(0xFF087358),
    sunken = Color(0xFFEEF0F9),
    chip = Color(0xFFF2F3FC),
    segmentBg = Color(0xFFE6E8F5),
    segmentOn = Color(0xFFFFFFFF),
    switchOff = Color(0xFFA0A9C1),
    radioOff = Color(0xFF737E9F),
    scrim = Color(0x5214161A),
    glow = Color(0xFF7867EF),
    agentDot = Color(0xFF5748D7),
    liveBg = Color(0xFFE1F6FA),
    liveBorder = Color(0xFFAFDFE7),
    liveText = Color(0xFF095F70),
    memory = Color(0xFF6650C0),
    memorySoft = Color(0xFFEEE9FF),
    memoryText = Color(0xFF52399F),
    guessBg = Color(0xFFFFF6E9),
)

val DarkPu = PuColors(
    dark = true,
    bg = Color(0xFF0B0E19),
    surface = Color(0xFF161B2C),
    line = Color(0xFF30384F),
    lineSoft = Color(0xFF252C41),
    inputBorder = Color(0xFF414A68),
    text = Color(0xFFF3F4FF),
    textSub = Color(0xFFAEB8D2),
    text2 = Color(0xFFD2D8EA),
    bubble = Color(0xFF292955),
    primary = Color(0xFFBAB4FF),
    onPrimary = Color(0xFF1C164D),
    accent = Color(0xFF9C93FF),
    accentText = Color(0xFFC4BFFF),
    accentSoft = Color(0xFF29264D),
    accentBorder = Color(0xFF4A457C),
    danger = Color(0xFFFF8A7A),
    dangerSoft = Color(0xFF3A1B18),
    dangerBorder = Color(0xFF5C2A24),
    money = Color(0xFFFFB59A),
    moneySoft = Color(0xFF3A2219),
    moneyBorder = Color(0xFF5A3324),
    secure = Color(0xFFECEEF2),
    secureSoft = Color(0xFF1F232A),
    secureBorder = Color(0xFF2A2F37),
    success = Color(0xFF62DEBA),
    sunken = Color(0xFF101524),
    chip = Color(0xFF20263A),
    segmentBg = Color(0xFF101525),
    segmentOn = Color(0xFF323951),
    switchOff = Color(0xFF4D5875),
    radioOff = Color(0xFF8592B3),
    scrim = Color(0x8C000000),
    glow = Color(0xFF9985FF),
    agentDot = Color(0xFFB2ACFF),
    liveBg = Color(0xFF112E3A),
    liveBorder = Color(0xFF235669),
    liveText = Color(0xFF85E5FA),
    memory = Color(0xFFCCB0FF),
    memorySoft = Color(0xFF31274D),
    memoryText = Color(0xFFDCC7FF),
    guessBg = Color(0xFF30251F),
)

val LocalPu = staticCompositionLocalOf { LightPu }

/** Shorthand for the current palette. */
val pu: PuColors
    @Composable get() = LocalPu.current

private val fontProvider = GoogleFont.Provider(
    providerAuthority = "com.google.android.gms.fonts",
    providerPackage = "com.google.android.gms",
    certificates = R.array.com_google_android_gms_fonts_certs,
)

/** IBM Plex Sans KR, downloaded on demand; text falls back to the system sans-serif until (or unless) it loads. */
val PlexSans = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { w ->
        Font(GoogleFont("IBM Plex Sans KR"), fontProvider, w)
    },
)

/** IBM Plex Mono for times, distances and counts. */
val PlexMono = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold).map { w ->
        Font(GoogleFont("IBM Plex Mono"), fontProvider, w)
    },
)

/** Tabular figures, as the boards' `.mono` class. */
val MonoStyle = TextStyle(fontFamily = PlexMono, fontFeatureSettings = "tnum")

private val BaseText = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, lineHeight = 24.sp)

private val PuTypography = Typography().let { t ->
    Typography(
        displayLarge = t.displayLarge.copy(fontFamily = PlexSans),
        displayMedium = t.displayMedium.copy(fontFamily = PlexSans),
        displaySmall = t.displaySmall.copy(fontFamily = PlexSans),
        headlineLarge = t.headlineLarge.copy(fontFamily = PlexSans),
        headlineMedium = t.headlineMedium.copy(fontFamily = PlexSans),
        headlineSmall = t.headlineSmall.copy(fontFamily = PlexSans),
        titleLarge = t.titleLarge.copy(fontFamily = PlexSans),
        titleMedium = t.titleMedium.copy(fontFamily = PlexSans),
        titleSmall = t.titleSmall.copy(fontFamily = PlexSans),
        bodyLarge = BaseText,
        bodyMedium = BaseText,
        bodySmall = t.bodySmall.copy(fontFamily = PlexSans),
        labelLarge = t.labelLarge.copy(fontFamily = PlexSans),
        labelMedium = t.labelMedium.copy(fontFamily = PlexSans),
        labelSmall = t.labelSmall.copy(fontFamily = PlexSans),
    )
}

@Composable
fun isDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/** [fontScale]: Settings "글자 크기", on top of the system font size. */
@Composable
fun PhoneUseTheme(dark: Boolean, fontScale: Float = 1f, content: @Composable () -> Unit) {
    val c = if (dark) DarkPu else LightPu
    val scheme = remember(c) { if (dark) {
        darkColorScheme(
            primaryContainer = c.accentSoft, onPrimaryContainer = c.accentText,
            secondary = c.accentText, secondaryContainer = c.accentSoft, onSecondaryContainer = c.accentText,
            primary = c.primary, onPrimary = c.onPrimary, background = c.bg, onBackground = c.text,
            surface = c.surface, onSurface = c.text, onSurfaceVariant = c.textSub, outline = c.inputBorder,
            outlineVariant = c.line, error = c.danger, surfaceContainerLow = c.surface, surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface, surfaceContainerHighest = c.surface, scrim = Color.Black,
        )
    } else {
        lightColorScheme(
            primaryContainer = c.accentSoft, onPrimaryContainer = c.accentText,
            secondary = c.accentText, secondaryContainer = c.accentSoft, onSecondaryContainer = c.accentText,
            primary = c.primary, onPrimary = c.onPrimary, background = c.bg, onBackground = c.text,
            surface = c.surface, onSurface = c.text, onSurfaceVariant = c.textSub, outline = c.inputBorder,
            outlineVariant = c.line, error = c.danger, surfaceContainerLow = c.surface, surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface, surfaceContainerHighest = c.surface, scrim = Color.Black,
        )
    }
    }
    val selection = remember(c) { TextSelectionColors(handleColor = c.accent, backgroundColor = c.accent.copy(alpha = 0.3f)) }
    MaterialTheme(colorScheme = scheme, typography = PuTypography) {
        CompositionLocalProvider(
            LocalPu provides c,
            androidx.compose.foundation.text.selection.LocalTextSelectionColors provides selection,
        ) {
            if (fontScale == 1f) {
                content()
            } else {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * fontScale), content = content)
            }
        }
    }
}
