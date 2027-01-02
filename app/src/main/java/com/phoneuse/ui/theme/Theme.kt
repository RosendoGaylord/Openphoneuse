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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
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
import com.phoneuse.livevoice.LiveVoicePrefs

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
    /** End stop of primary futuristic button gradients. */
    val actionEnd: Color = accent,
) {
    // Reuse the same opaque surface fills across screens, including scrolling lists.
    val pageWash = Brush.verticalGradient(listOf(lerp(bg, accent, if (dark) .11f else .07f), bg, lerp(bg, accent, if (dark) .04f else .02f)))
    val panelFill = Brush.horizontalGradient(listOf(lerp(surface, accent, if (dark) .075f else .035f), surface))
    val messageFill = Brush.horizontalGradient(listOf(bubble, lerp(bubble, accent, .14f)))
    val actionFill = Brush.horizontalGradient(listOf(primary, actionEnd))
}

/** Cyan (Prism) light palette — default light theme. */
val LightPu = PuColors(
    dark = false,
    bg = Color(0xFFF1F7FB),
    surface = Color(0xFFFFFFFF),
    line = Color(0xFFD0E0EA),
    lineSoft = Color(0xFFE0ECF3),
    inputBorder = Color(0xFFB3CDDE),
    text = Color(0xFF0E1B2A),
    textSub = Color(0xFF4C6478),
    text2 = Color(0xFF283D50),
    bubble = Color(0xFFDDF3F7),
    primary = Color(0xFF007D91),
    onPrimary = Color(0xFFFFFFFF),
    accent = Color(0xFF0099B0),
    accentText = Color(0xFF006D7E),
    accentSoft = Color(0xFFDDF4F8),
    accentBorder = Color(0xFF8FD6E2),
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
    sunken = Color(0xFFE6F1F6),
    chip = Color(0xFFECF5F9),
    segmentBg = Color(0xFFDDEAF1),
    segmentOn = Color(0xFFFFFFFF),
    switchOff = Color(0xFF96AEBF),
    radioOff = Color(0xFF668096),
    scrim = Color(0x52091620),
    glow = Color(0xFF19D9ED),
    agentDot = Color(0xFF0099B0),
    liveBg = Color(0xFFDDF6FA),
    liveBorder = Color(0xFF97DCE8),
    liveText = Color(0xFF045D6D),
    memory = Color(0xFF0E7FA3),
    memorySoft = Color(0xFFE0F3FA),
    memoryText = Color(0xFF065E7B),
    guessBg = Color(0xFFFFF6E9),
    actionEnd = Color(0xFF1766C4),
)

/** Cyan (Prism) dark palette — default dark theme matching Aether Prism Core. */
val DarkPu = PuColors(
    dark = true,
    bg = Color(0xFF050C18),
    surface = Color(0xFF0C1829),
    line = Color(0xFF1E3852),
    lineSoft = Color(0xFF14283D),
    inputBorder = Color(0xFF2B5272),
    text = Color(0xFFECF8FF),
    textSub = Color(0xFF8FB2CA),
    text2 = Color(0xFFC8E0EE),
    bubble = Color(0xFF102D40),
    primary = Color(0xFF19D9ED),
    onPrimary = Color(0xFF031820),
    accent = Color(0xFF19D9ED),
    accentText = Color(0xFF7BEBF8),
    accentSoft = Color(0xFF0C2B3B),
    accentBorder = Color(0xFF216C82),
    danger = Color(0xFFFF7E75),
    dangerSoft = Color(0xFF3A181A),
    dangerBorder = Color(0xFF612A2C),
    money = Color(0xFFFFB59A),
    moneySoft = Color(0xFF3A2219),
    moneyBorder = Color(0xFF5A3324),
    secure = Color(0xFFECEEF2),
    secureSoft = Color(0xFF13202D),
    secureBorder = Color(0xFF213447),
    success = Color(0xFF4BE5B8),
    sunken = Color(0xFF071120),
    chip = Color(0xFF112338),
    segmentBg = Color(0xFF071222),
    segmentOn = Color(0xFF17354D),
    switchOff = Color(0xFF355068),
    radioOff = Color(0xFF668BA6),
    scrim = Color(0x9902070E),
    glow = Color(0xFF2CE6FA),
    agentDot = Color(0xFF3AE8F8),
    liveBg = Color(0xFF0B2A38),
    liveBorder = Color(0xFF1F637A),
    liveText = Color(0xFF85EEFA),
    memory = Color(0xFF6CDDF7),
    memorySoft = Color(0xFF0E2C3E),
    memoryText = Color(0xFFA3EFFF),
    guessBg = Color(0xFF2B2016),
    actionEnd = Color(0xFF2E95FF),
)

private val AmberDarkPu = DarkPu.copy(
    bg = Color(0xFF0F0904),
    surface = Color(0xFF1B1209),
    line = Color(0xFF473018),
    lineSoft = Color(0xFF312110),
    inputBorder = Color(0xFF63421E),
    text = Color(0xFFFFF6E8),
    textSub = Color(0xFFC8AC86),
    text2 = Color(0xFFECD8BC),
    bubble = Color(0xFF2E1E0B),
    primary = Color(0xFFFFBF2C),
    onPrimary = Color(0xFF1E1202),
    accent = Color(0xFFFFBF2C),
    accentText = Color(0xFFFFDC7F),
    accentSoft = Color(0xFF33220B),
    accentBorder = Color(0xFF7A5318),
    sunken = Color(0xFF140C05),
    chip = Color(0xFF26190C),
    segmentBg = Color(0xFF120B05),
    segmentOn = Color(0xFF382510),
    switchOff = Color(0xFF5A4228),
    radioOff = Color(0xFFA18055),
    scrim = Color(0x990A0602),
    glow = Color(0xFFFFC94A),
    agentDot = Color(0xFFFFD15C),
    liveBg = Color(0xFF2F200A),
    liveBorder = Color(0xFF745017),
    liveText = Color(0xFFFFE08A),
    memory = Color(0xFFFFC26B),
    memorySoft = Color(0xFF2F200D),
    memoryText = Color(0xFFFFDFAA),
    guessBg = Color(0xFF2E1E0C),
    actionEnd = Color(0xFFFF7A26),
)

private val AmberLightPu = LightPu.copy(
    bg = Color(0xFFFCF7F0),
    surface = Color(0xFFFFFFFF),
    line = Color(0xFFE9DAC4),
    lineSoft = Color(0xFFF3E9DA),
    inputBorder = Color(0xFFD9C09D),
    text = Color(0xFF261908),
    textSub = Color(0xFF755D40),
    text2 = Color(0xFF47331D),
    bubble = Color(0xFFFCECCF),
    primary = Color(0xFFB86B00),
    onPrimary = Color(0xFFFFFFFF),
    accent = Color(0xFFD68400),
    accentText = Color(0xFF965400),
    accentSoft = Color(0xFFFCF0DA),
    accentBorder = Color(0xFFE8C07A),
    sunken = Color(0xFFF6EFE3),
    chip = Color(0xFFFAF2E6),
    segmentBg = Color(0xFFF1E5D3),
    switchOff = Color(0xFFBFA88C),
    radioOff = Color(0xFF947B5B),
    scrim = Color(0x521B1105),
    glow = Color(0xFFFFBF2C),
    agentDot = Color(0xFFD68400),
    liveBg = Color(0xFFFCF0DA),
    liveBorder = Color(0xFFE8C07A),
    liveText = Color(0xFF8A4B00),
    memory = Color(0xFFB86B00),
    memorySoft = Color(0xFFFCF0DA),
    memoryText = Color(0xFF8A4B00),
    actionEnd = Color(0xFFD9511C),
)

private val CrimsonDarkPu = DarkPu.copy(
    bg = Color(0xFF14060C),
    surface = Color(0xFF220E17),
    line = Color(0xFF522336),
    lineSoft = Color(0xFF391725),
    inputBorder = Color(0xFF73304A),
    text = Color(0xFFFFF0F4),
    textSub = Color(0xFFCA98A8),
    text2 = Color(0xFFEED2DB),
    bubble = Color(0xFF351321),
    primary = Color(0xFFFA3359),
    onPrimary = Color(0xFF26030C),
    accent = Color(0xFFFA3359),
    accentText = Color(0xFFFF91A6),
    accentSoft = Color(0xFF3A1220),
    accentBorder = Color(0xFF872943),
    sunken = Color(0xFF190810),
    chip = Color(0xFF2E1420),
    segmentBg = Color(0xFF17080F),
    segmentOn = Color(0xFF401829),
    switchOff = Color(0xFF633245),
    radioOff = Color(0xFFA66B80),
    scrim = Color(0x990E0308),
    glow = Color(0xFFFF4F72),
    agentDot = Color(0xFFFF6E8B),
    liveBg = Color(0xFF38111F),
    liveBorder = Color(0xFF822640),
    liveText = Color(0xFFFFA1B3),
    memory = Color(0xFFFF85B8),
    memorySoft = Color(0xFF361425),
    memoryText = Color(0xFFFFC2DC),
    guessBg = Color(0xFF2E161E),
    actionEnd = Color(0xFFFF6A47),
)

private val CrimsonLightPu = LightPu.copy(
    bg = Color(0xFFFDF4F6),
    surface = Color(0xFFFFFFFF),
    line = Color(0xFFECD3DA),
    lineSoft = Color(0xFFF5E3E8),
    inputBorder = Color(0xFFDEB6C1),
    text = Color(0xFF2B0F18),
    textSub = Color(0xFF7A4E5B),
    text2 = Color(0xFF4D2431),
    bubble = Color(0xFFFCE2E8),
    primary = Color(0xFFC41D43),
    onPrimary = Color(0xFFFFFFFF),
    accent = Color(0xFFE02850),
    accentText = Color(0xFFA61436),
    accentSoft = Color(0xFFFCE6EC),
    accentBorder = Color(0xFFEB9EB1),
    sunken = Color(0xFFF7EAEE),
    chip = Color(0xFFFAEEF1),
    segmentBg = Color(0xFFF2E0E5),
    switchOff = Color(0xFFC49BA6),
    radioOff = Color(0xFF996C78),
    scrim = Color(0x521C070E),
    glow = Color(0xFFFA3359),
    agentDot = Color(0xFFE02850),
    liveBg = Color(0xFFFCE6EC),
    liveBorder = Color(0xFFEB9EB1),
    liveText = Color(0xFF991231),
    memory = Color(0xFFB52668),
    memorySoft = Color(0xFFFBE6F0),
    memoryText = Color(0xFF8C194E),
    actionEnd = Color(0xFFD94A2B),
)

/** Returns the live spectral palette synced to Aether Core preset (0 = Amber, 1 = Cyan, 2 = Crimson). */
fun puPalette(dark: Boolean, spectralPreset: Int): PuColors = when (spectralPreset) {
    0 -> if (dark) AmberDarkPu else AmberLightPu
    2 -> if (dark) CrimsonDarkPu else CrimsonLightPu
    else -> if (dark) DarkPu else LightPu
}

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

/** [fontScale]: Settings "글자 크기", on top of the system font size. Automatically tracks live spectral preset. */
@Composable
fun PhoneUseTheme(
    dark: Boolean,
    fontScale: Float = 1f,
    spectralPreset: Int? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { LiveVoicePrefs.syncCoreConfig(context) }
    val coreConfig by LiveVoicePrefs.coreConfigFlow.collectAsState()
    val effectivePreset = spectralPreset ?: coreConfig.spectralPreset
    val c = remember(dark, effectivePreset) { puPalette(dark, effectivePreset) }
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
