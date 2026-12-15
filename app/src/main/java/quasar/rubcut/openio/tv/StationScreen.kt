package quasar.rubcut.openio.tv

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.ListItemDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import quasar.rubcut.openio.R

internal data class StationState(
    val running: Boolean = false,
    val web: Boolean = false,
    val address: String? = null,
    val installed: Boolean? = null,
)

private val titleFont = FontFamily(Font(R.font.manrope_bold, FontWeight.Bold))
private val ink = Color(0xFFF6F6FF)
private val muted = Color(0xFFBEC0D5)
private val mint = Color(0xFF6AE2B2)
private val background = Color(0xFF0D0F19)

@Composable
internal fun StationScreen(
    state: StationState,
    installing: Boolean,
    message: String?,
    toggleService: () -> Unit,
    openKernelSu: () -> Unit,
    installAutostart: () -> Unit,
) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.requestFocus() }
    MaterialTheme(colorScheme = darkColorScheme(background = background, onBackground = ink)) {
        BoxWithConstraints(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) {
            // Fit the Station Max layout and its overscan margins on other TV resolutions.
            val scale = minOf(constraints.maxWidth / 960f, constraints.maxHeight / 540f)
            val density = Density(scale, LocalDensity.current.fontScale.coerceAtMost(1.2f))
            val glow = Brush.radialGradient(
                listOf(Color(0xFF3A3369), Color(0xFF1C1D36), background),
                center = Offset(constraints.maxWidth * .77f, constraints.maxHeight * .43f),
                radius = 570f * scale,
            )
            CompositionLocalProvider(LocalDensity provides density) {
                Box(Modifier.size(960.dp, 540.dp)) {
                    Row(
                        Modifier.fillMaxSize().background(glow).padding(horizontal = 74.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.width(400.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Header(state.running)
                            Spacer(Modifier.height(15.dp))
                            Action(
                                label = if (state.running) "Остановить сервис" else "Запустить сервис",
                                icon = if (state.running) R.drawable.ic_stop else R.drawable.ic_start,
                                modifier = Modifier.focusRequester(first),
                                enabled = !installing,
                                onClick = toggleService,
                            )
                            Action("Открыть KernelSU", R.drawable.ic_root, openKernelSu, endIcon = R.drawable.ic_open)
                            Action(
                                label = when {
                                    installing -> "Установка автозапуска…"
                                    state.installed == null -> "Проверка автозапуска…"
                                    state.installed -> "Автозапуск установлен"
                                    else -> "Установить автозапуск"
                                },
                                icon = R.drawable.ic_boot,
                                endIcon = if (state.installed == true) R.drawable.ic_done else null,
                                enabled = !installing && state.installed == false,
                                onClick = installAutostart,
                            )
                        }
                        WebPanel(state)
                    }
                    message?.let { MessageBanner(it, Modifier.align(Alignment.BottomCenter)) }
                }
            }
        }
    }
}

@Composable
private fun Header(running: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        Image(painterResource(R.drawable.station_clock), null, Modifier.size(72.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.app_name), color = ink, fontFamily = titleFont,
                fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 38.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(9.dp).background(if (running) mint else muted, CircleShape))
                Text(if (running) "Сервис запущен" else "Сервис остановлен", color = muted, fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun Action(
    label: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes endIcon: Int? = null,
    enabled: Boolean = true,
) {
    ListItem(
        selected = false,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(62.dp),
        leadingContent = { Icon(painterResource(icon), null, Modifier.size(27.dp)) },
        headlineContent = { Text(label, Modifier.padding(start = 8.dp), fontSize = 19.sp, maxLines = 1) },
        trailingContent = endIcon?.let { id ->
            { Icon(painterResource(id), null, Modifier.size(23.dp), tint = if (enabled) androidx.tv.material3.LocalContentColor.current else mint) }
        },
        shape = ListItemDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ListItemDefaults.colors(
            contentColor = ink, containerColor = Color.White.copy(alpha = .055f),
            focusedContainerColor = ink, focusedContentColor = background,
            pressedContainerColor = Color(0xFFC9C4FF), pressedContentColor = background,
            disabledContainerColor = Color.White.copy(alpha = .035f), disabledContentColor = muted,
        ),
        scale = ListItemDefaults.scale(focusedScale = 1.035f, pressedScale = .99f),
    )
}

@Composable
private fun WebPanel(state: StationState) {
    Column(
        Modifier.width(336.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text("Веб-панель", color = ink, fontFamily = titleFont, fontWeight = FontWeight.Bold,
            fontSize = 23.sp, lineHeight = 30.sp)
        if (state.address != null) {
            QrCode(state.address)
            Text(state.address, color = ink, fontSize = 18.sp, lineHeight = 24.sp)
        } else {
            Icon(painterResource(R.drawable.ic_web), null, Modifier.size(82.dp), tint = muted)
            val text = when {
                !state.running -> "Запустите сервис, чтобы увидеть QR-код"
                !state.web -> "Веб-панель пока недоступна"
                else -> "Проверьте подключение Станции к локальной сети"
            }
            Text(text, Modifier.width(275.dp), color = muted, fontSize = 18.sp, lineHeight = 25.sp,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun MessageBanner(message: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .widthIn(max = 620.dp)
            .background(Color(0xEE303148), RoundedCornerShape(24.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            message,
            Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
            color = ink,
            fontSize = 16.sp,
            lineHeight = 21.sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
private fun QrCode(address: String) {
    val bits = remember(address) { QRCodeWriter().encode(address, BarcodeFormat.QR_CODE, 1, 1) }
    Canvas(Modifier.size(232.dp).background(Color.White, RoundedCornerShape(16.dp))
        .semantics { contentDescription = "QR-код веб-панели" }) {
        // Integer pixels keep the modules crisp, including the four-module quiet zone.
        val side = (size.width / bits.width).toInt().coerceAtLeast(1).toFloat()
        val start = ((size.width - side * bits.width) / 2).toInt()
        for (y in 0 until bits.height) for (x in 0 until bits.width) {
            if (bits[x, y]) drawRect(background, Offset(start + x * side, start + y * side), Size(side, side))
        }
    }
}
