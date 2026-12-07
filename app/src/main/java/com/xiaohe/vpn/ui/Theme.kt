package com.xiaohe.vpn.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * Bowel 设计语言 token（深研结论的 Compose 重实现，不是逐行照抄 Bowel 的 Go 渲染器）。
 *
 * 配色（浅色 / 深色）：paper #F6F4EF/#171615，paper2 #EFECE5/#242321，
 * card #FBFAF7/#201F1D，sheet #FDFCF9/#262523，ink #151413/#F3F1EC，
 * ink2 #3B3936/#CFCCC5，mute #78746B/#98948C，faint #C2BDB2/#4D4A45，
 * hair ink@0.11/0.12，signal #C9361C/#FF6A4D，good #23824B/#3FC07A，
 * warn #A86E0A/#F0A630，accent #7A9E00（浅）/#DDFB4C（深）。
 * 对比度：ink 7:1、ink2 4.5:1、mute 3:1。
 */
data class BowelPalette(
    val paper: Color,
    val paper2: Color,
    val card: Color,
    val sheet: Color,
    val ink: Color,
    val ink2: Color,
    val mute: Color,
    val faint: Color,
    val hair: Color,
    val signal: Color,
    val good: Color,
    val warn: Color,
    val accent: Color,
)

private val BowelLight = BowelPalette(
    paper = Color(0xFFF6F4EF),
    paper2 = Color(0xFFEFECE5),
    card = Color(0xFFFBFAF7),
    sheet = Color(0xFFFDFCF9),
    ink = Color(0xFF151413),
    ink2 = Color(0xFF3B3936),
    mute = Color(0xFF78746B),
    faint = Color(0xFFC2BDB2),
    hair = Color(0xFF151413).copy(alpha = 0.11f),
    signal = Color(0xFFC9361C),
    good = Color(0xFF23824B),
    warn = Color(0xFFA86E0A),
    accent = Color(0xFF7A9E00),
)

private val BowelDark = BowelPalette(
    paper = Color(0xFF171615),
    paper2 = Color(0xFF242321),
    card = Color(0xFF201F1D),
    sheet = Color(0xFF262523),
    ink = Color(0xFFF3F1EC),
    ink2 = Color(0xFFCFCCC5),
    mute = Color(0xFF98948C),
    faint = Color(0xFF4D4A45),
    hair = Color(0xFFF3F1EC).copy(alpha = 0.12f),
    signal = Color(0xFFFF6A4D),
    good = Color(0xFF3FC07A),
    warn = Color(0xFFF0A630),
    accent = Color(0xFFDDFB4C),
)

/** 主题色预设：青柠 / 靛蓝 / 珊瑚 / 青绿 / 桃红 / 墨色（无主题色）。 */
data class AccentPreset(val id: String, val label: String, val color: Color?)

val BowelAccentPresets = listOf(
    AccentPreset("lime", "青柠", Color(0xFFDDFB4C)),
    AccentPreset("indigo", "靛蓝", Color(0xFF4B3BF5)),
    AccentPreset("coral", "珊瑚", Color(0xFFFF6A3D)),
    AccentPreset("teal", "青绿", Color(0xFF14B8A6)),
    AccentPreset("pink", "桃红", Color(0xFFFF5FA2)),
    AccentPreset("ink", "墨色", null),
)

val LocalBowelDark = staticCompositionLocalOf { false }

@Composable
fun bowelPalette(): BowelPalette = if (LocalBowelDark.current) BowelDark else BowelLight

/** 尺寸数值（dp，直接照抄 Bowel 深研结论）。 */
object AppSizes {
    val Margin = 16.dp
    val RowMin = 52.dp
    val TouchMin = 44.dp
    val ButtonH = 44.dp
    val ButtonR = 12.dp
    val MiniButtonH = 34.dp
    val MiniButtonR = 10.dp
    val ChipH = 36.dp
    val ChipR = 18.dp
    val InputH = 44.dp
    val InputR = 12.dp
    val SegmentH = 36.dp
    val SegmentR = 9.dp
    val SwitchW = 48.dp
    val SwitchH = 28.dp
    val RouteSwatch = 10.dp
    val IconTile = 44.dp
    val TabBarH = 70.dp
    val TabIndicatorW = 64.dp
    val TabIndicatorH = 32.dp
    val SheetR = 20.dp
    val SheetMaxOffset = 56.dp
    /** 对话框宽 = min(设定宽，屏幕宽 − 2×16 − 48)。 */
    val DialogSideInset = 16.dp
    val DialogExtraInset = 48.dp
}

object AppRadius {
    val Card = 18.dp
    val Control = 12.dp
    val Sheet = 20.dp
    val Pill = 999.dp
}

/**
 * 字号：正文 15sp/行高 1.55；页面大标题 30sp/700（滚动后 sticky 收成 17sp）；
 * 分区标题 13sp/mute；列表主标题 15–16sp/500–600；副标题 13sp/mute；
 * tab 标签 12sp；延迟数字 14sp 等宽数字；地址/规则文本等宽字体。
 */
private val AppTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 23.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)

private val LightScheme = lightColorScheme(
    primary = BowelLight.accent,
    onPrimary = Color.White,
    primaryContainer = BowelLight.accent.copy(alpha = 0.34f),
    onPrimaryContainer = BowelLight.ink,
    secondary = BowelLight.warn,
    onSecondary = Color.White,
    secondaryContainer = BowelLight.paper2,
    onSecondaryContainer = BowelLight.ink2,
    tertiary = BowelLight.good,
    onTertiary = Color.White,
    tertiaryContainer = BowelLight.good.copy(alpha = 0.14f),
    onTertiaryContainer = BowelLight.good,
    background = BowelLight.paper,
    onBackground = BowelLight.ink,
    surface = BowelLight.card,
    onSurface = BowelLight.ink,
    surfaceVariant = BowelLight.paper2,
    onSurfaceVariant = BowelLight.mute,
    outline = BowelLight.hair,
    outlineVariant = BowelLight.hair,
    error = BowelLight.signal,
    onError = Color.White,
    errorContainer = BowelLight.signal.copy(alpha = 0.12f),
    onErrorContainer = BowelLight.signal,
)

private val DarkScheme = darkColorScheme(
    primary = BowelDark.accent,
    onPrimary = BowelDark.paper,
    primaryContainer = BowelDark.accent.copy(alpha = 0.34f),
    onPrimaryContainer = BowelDark.ink,
    secondary = BowelDark.warn,
    onSecondary = BowelDark.paper,
    secondaryContainer = BowelDark.paper2,
    onSecondaryContainer = BowelDark.ink2,
    tertiary = BowelDark.good,
    onTertiary = BowelDark.paper,
    tertiaryContainer = BowelDark.good.copy(alpha = 0.16f),
    onTertiaryContainer = BowelDark.good,
    background = BowelDark.paper,
    onBackground = BowelDark.ink,
    surface = BowelDark.card,
    onSurface = BowelDark.ink,
    surfaceVariant = BowelDark.paper2,
    onSurfaceVariant = BowelDark.mute,
    outline = BowelDark.hair,
    outlineVariant = BowelDark.hair,
    error = BowelDark.signal,
    onError = BowelDark.paper,
    errorContainer = BowelDark.signal.copy(alpha = 0.14f),
    onErrorContainer = BowelDark.signal,
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun XiaoheTheme(themeMode: String = "light", content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        "dark" -> true
        "auto" -> isSystemInDarkTheme()
        else -> false
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
            // edge-to-edge 下两根系统栏都是透明的，栏后露出的就是 window 背景；
            // themes.xml 里的 windowBackground 是写死的白色，不跟应用主题走，
            // 所以这里按当前主题改掉——否则任何没画背景的条带（宽屏顶部状态栏带）
            // 在深色主题下仍露白，图标明暗改对了也救不回来。
            // 只在主题变时才重组到这里，平时不重复设置。
            val bg = (if (dark) DarkScheme else LightScheme).background.toArgb()
            if (window.decorView.background !is ColorDrawable ||
                (window.decorView.background as ColorDrawable).color != bg
            ) {
                window.setBackgroundDrawable(ColorDrawable(bg))
            }
        }
    }

    CompositionLocalProvider(LocalBowelDark provides dark) {
        MaterialTheme(
            colorScheme = if (dark) DarkScheme else LightScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}

/** Compose 拿到的 Context 常常是包装过的，必须一路拆到 Activity 才能拿到 window。 */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
