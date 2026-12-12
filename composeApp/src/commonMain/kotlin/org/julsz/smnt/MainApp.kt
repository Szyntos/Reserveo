package org.julsz.smnt

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import kotlin.math.roundToInt

private enum class AppScreen { Dashboard, Reservations, Availability, Statistics, Payouts, Config, Invoices, Settings }

private enum class StatBucket { Week, Month, Quarter }

/** [endExclusive] is the day after the period's last day. */
private data class StatPeriod(val start: LocalDate, val endExclusive: LocalDate, val label: String) {
    val isProvisional: Boolean get() = endExclusive.isAfter(LocalDate.now())
}

/** Rounds [date] down to the start of the calendar bucket it falls in (Monday for weeks, 1st for months/quarters). */
private fun alignBucketStart(date: LocalDate, bucket: StatBucket): LocalDate = when (bucket) {
    StatBucket.Week    -> date.with(DayOfWeek.MONDAY)
    StatBucket.Month   -> date.withDayOfMonth(1)
    StatBucket.Quarter -> LocalDate.of(date.year, ((date.monthValue - 1) / 3) * 3 + 1, 1)
}

/** Moves a bucket-aligned date by [n] whole buckets (may be negative). Keeps calendar alignment. */
private fun shiftBuckets(alignedStart: LocalDate, bucket: StatBucket, n: Int): LocalDate = when (bucket) {
    StatBucket.Week    -> alignedStart.plusWeeks(n.toLong())
    StatBucket.Month   -> alignedStart.plusMonths(n.toLong())
    StatBucket.Quarter -> alignedStart.plusMonths(n.toLong() * 3)
}

private fun StatBucket.abbr(s: AppStrings): String = when (this) {
    StatBucket.Week    -> s.statsBucketWeekAbbr
    StatBucket.Month   -> s.statsBucketMonthAbbr
    StatBucket.Quarter -> s.statsBucketQuarterAbbr
}

/** Walks calendar-aligned buckets covering [rangeStart, rangeEndExclusive), clipping the first/last to the range. */
private fun buildPeriods(
    rangeStart: LocalDate,
    rangeEndExclusive: LocalDate,
    bucket: StatBucket,
    locale: java.util.Locale
): List<StatPeriod> {
    if (!rangeStart.isBefore(rangeEndExclusive)) return emptyList()
    val periods = mutableListOf<StatPeriod>()
    var cursor = alignBucketStart(rangeStart, bucket)
    while (cursor.isBefore(rangeEndExclusive)) {
        val bucketEnd = when (bucket) {
            StatBucket.Week    -> cursor.plusWeeks(1)
            StatBucket.Month   -> cursor.plusMonths(1)
            StatBucket.Quarter -> cursor.plusMonths(3)
        }
        val label = when (bucket) {
            StatBucket.Week    -> "${cursor.dayOfMonth} ${cursor.month.getDisplayName(TextStyle.SHORT, locale)}"
            StatBucket.Month   -> "${cursor.month.getDisplayName(TextStyle.SHORT, locale)} ${cursor.year}"
            StatBucket.Quarter -> "Q${(cursor.monthValue - 1) / 3 + 1} ${cursor.year}"
        }
        periods.add(StatPeriod(maxOf(cursor, rangeStart), minOf(bucketEnd, rangeEndExclusive), label))
        cursor = bucketEnd
    }
    return periods
}

/** Overlap nights and prorated revenue for [res] within [spanStart, spanEndExclusive). */
private fun overlapNightsAndRevenue(
    res: ReservationDto,
    spanStart: LocalDate,
    spanEndExclusive: LocalDate
): Pair<Long, Double> {
    val ci = LocalDate.parse(res.checkInDate)
    val co = LocalDate.parse(res.checkOutDate)
    val totalNights = (co.toEpochDay() - ci.toEpochDay()).coerceAtLeast(1)
    val overlap = (minOf(co, spanEndExclusive).toEpochDay() - maxOf(ci, spanStart).toEpochDay()).coerceAtLeast(0)
    val revenue = if (overlap > 0) (res.totalAmount ?: 0.0) * overlap.toDouble() / totalNights.toDouble() else 0.0
    return overlap to revenue
}

private enum class HistGroup { All, ByType, OneRoom }

/**
 * One room's booked capacity vs. how many guests actually stay in it. [suggestedCapacity] is
 * the smallest size the room could be re-listed as while still keeping ~all of its revenue —
 * driven by where the revenue actually sits, not the mean party size (which a few small
 * bookings can drag down even when the top bunk still earns well).
 */
private data class RoomFit(
    val label: String,
    val capacity: Int,
    val avgGuests: Double,
    val revenue: Double,
    val roomNights: Long,
    /** Revenue per actual party size, one entry for every 1..capacity slot. */
    val revenueByPartySize: Map<Int, Double>
) {
    // How much revenue we'd forfeit by capping the room at each smaller size, from the top down.
    val suggestedCapacity: Int = run {
        if (revenue <= 0.0) return@run capacity
        var forfeited = 0.0
        var p = capacity
        while (p > 1) {
            forfeited += revenueByPartySize[p] ?: 0.0
            if (forfeited / revenue > 0.10) break
            p--
        }
        p
    }
    val suggestDownsize: Boolean = suggestedCapacity < capacity && roomNights >= 5
}

private data class BarData(val total: Int, val segments: List<Pair<String, Int>>)

/** Window (days) for the "booked in the last N days" pickup line on the next-cycle card. */
private const val FORWARD_PICKUP_DAYS = 14

private val HIST_COLORS = listOf(
    Color(0xFF5C6BC0), Color(0xFF26A69A), Color(0xFFEF5350),
    Color(0xFFAB47BC), Color(0xFFFF7043), Color(0xFF66BB6A),
    Color(0xFF29B6F6), Color(0xFFFFCA28)
)

val LocalSnackbar = compositionLocalOf { SnackbarHostState() }

@Composable
fun MainApp(
    client: HttpClient,
    currentUser: UserDto,
    selectedHotel: UserHotelRoleDto,
    onSwitchHotel: () -> Unit,
    onLogout: () -> Unit,
    isDark: Boolean = true,
    onThemeToggle: () -> Unit = {},
    fontScale: Float = 1.0f,
    onFontScaleChange: (Float) -> Unit = {},
    centerDays: Int = 30,
    onCenterDaysChange: (Int) -> Unit = {},
    noShowAfterDays: Int = 14,
    onNoShowAfterDaysChange: (Int) -> Unit = {},
    autoCheckOutAfterDays: Int = 3,
    onAutoCheckOutAfterDaysChange: (Int) -> Unit = {},
    language: AppLanguage = AppLanguage.English,
    onLanguageChange: (AppLanguage) -> Unit = {},
    timelineDayWidth: Float = 40f,
    onTimelineDayWidthChange: (Float) -> Unit = {},
    timelineRowHeight: Float = 34f,
    onTimelineRowHeightChange: (Float) -> Unit = {},
    timelineLabelWidth: Float = 96f,
    onTimelineLabelWidthChange: (Float) -> Unit = {},
    timelineShowRoomType: Boolean = true,
    onTimelineShowRoomTypeChange: (Boolean) -> Unit = {},
    serverMode: String = "localhost",
    onServerModeChange: (String) -> Unit = {},
    customServerUrl: String = "",
    onCustomServerUrlChange: (String) -> Unit = {},
    appVersionName: String? = null,
    appVersionCode: Int? = null,
    updateInfo: AppUpdateInfo? = null,
    updateChecking: Boolean = false,
    updateError: String? = null,
    updateDownloadProgress: Float? = null,
    updateManualOnly: Boolean = false,
    onCheckForUpdate: () -> Unit = {},
    onDownloadAndInstallUpdate: () -> Unit = {}
) {
    var currentScreen          by remember { mutableStateOf(AppScreen.Dashboard) }
    var invoiceForReservation  by remember { mutableStateOf<ReservationDto?>(null) }
    val snackbarState = remember { SnackbarHostState() }
    var sidebarOpen            by remember { mutableStateOf(false) }

    // Hotel-scoped role gates — mirrors the server's per-hotel authorization
    // (admin: full access, manager: reservations only, viewer: read-only).
    val isHotelAdmin           = selectedHotel.role == "admin"
    val canManageReservations  = selectedHotel.role == "admin" || selectedHotel.role == "manager"

    LaunchedEffect(isHotelAdmin, currentScreen) {
        if (currentScreen == AppScreen.Config && !isHotelAdmin) currentScreen = AppScreen.Dashboard
    }

    CompositionLocalProvider(LocalSnackbar provides snackbarState) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Landscape phones / short windows: shrink the outer chrome so pages
            // (esp. the reservations timeline) keep most of the vertical space.
            val isCompactHeight = maxHeight < 480.dp
            // On the reservations timeline in compact height, the sidebar toggle moves
            // into the timeline's own top-left corner button — the outer bar would be redundant.
            val hideTopBar = isCompactHeight && currentScreen == AppScreen.Reservations
            // Main content column (full width, behind the overlay)
            Column(Modifier.fillMaxSize()) {
                if (!hideTopBar) {
                    // Top bar with hamburger button
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .statusBarsPadding()
                            .height(if (isCompactHeight) 32.dp else 48.dp)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isCompactHeight) 28.dp else 40.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { sidebarOpen = !sidebarOpen },
                            contentAlignment = Alignment.Center
                        ) {
                            HamburgerIcon(tint = MaterialTheme.colorScheme.onSurface)
                        }
                        if (!canManageReservations) {
                            val s = LocalStrings.current
                            Box(
                                Modifier
                                    .padding(start = 8.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    s.viewOnlyBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (!isCompactHeight) HorizontalDivider()
                }
                Box(Modifier.fillMaxSize().padding(if (hideTopBar) 4.dp else if (isCompactHeight) 8.dp else 28.dp)) {
                    when (currentScreen) {
                        AppScreen.Dashboard    -> DashboardPage(client = client, hotel = selectedHotel, noShowAfterDays = noShowAfterDays, autoCheckOutAfterDays = autoCheckOutAfterDays, canEdit = canManageReservations)
                        AppScreen.Reservations -> ReservationsCalendarPage(
                            client, selectedHotel, centerDays, noShowAfterDays, autoCheckOutAfterDays,
                            timelineDayWidth          = timelineDayWidth,
                            onTimelineDayWidthChange  = onTimelineDayWidthChange,
                            timelineRowHeight         = timelineRowHeight,
                            onTimelineRowHeightChange = onTimelineRowHeightChange,
                            timelineLabelWidth        = timelineLabelWidth,
                            onTimelineLabelWidthChange = onTimelineLabelWidthChange,
                            timelineShowRoomType      = timelineShowRoomType,
                            onCreateInvoice = { res -> invoiceForReservation = res; currentScreen = AppScreen.Invoices },
                            onViewInvoice   = { currentScreen = AppScreen.Invoices },
                            readOnly        = !canManageReservations,
                            compact         = isCompactHeight,
                            onOpenSidebar   = { sidebarOpen = !sidebarOpen }
                        )
                        AppScreen.Availability -> ReservationsCalendarPage(
                            client, selectedHotel, centerDays, noShowAfterDays, autoCheckOutAfterDays,
                            onCreateInvoice  = { res -> invoiceForReservation = res; currentScreen = AppScreen.Invoices },
                            onViewInvoice    = { currentScreen = AppScreen.Invoices },
                            readOnly         = !canManageReservations,
                            compact          = isCompactHeight,
                            onOpenSidebar    = { sidebarOpen = !sidebarOpen },
                            availabilityOnly = true
                        )
                        AppScreen.Statistics   -> StatisticsPage(client = client, hotel = selectedHotel)
                        AppScreen.Payouts      -> ChannelPayoutsPage(client = client, hotel = selectedHotel, canEdit = canManageReservations)
                        AppScreen.Config       -> if (isHotelAdmin) ConfigPage(client, selectedHotel)
                        AppScreen.Invoices     -> InvoicePage(
                            client             = client,
                            hotel              = selectedHotel,
                            initialReservation = invoiceForReservation,
                            onInitialConsumed  = { invoiceForReservation = null },
                            fontScale          = fontScale
                        )
                        AppScreen.Settings     -> SettingsPage(
                            fontScale = fontScale, onFontScaleChange = onFontScaleChange,
                            centerDays = centerDays, onCenterDaysChange = onCenterDaysChange,
                            noShowAfterDays = noShowAfterDays, onNoShowAfterDaysChange = onNoShowAfterDaysChange,
                            autoCheckOutAfterDays = autoCheckOutAfterDays, onAutoCheckOutAfterDaysChange = onAutoCheckOutAfterDaysChange,
                            language = language, onLanguageChange = onLanguageChange,
                            timelineDayWidth = timelineDayWidth, onTimelineDayWidthChange = onTimelineDayWidthChange,
                            timelineRowHeight = timelineRowHeight, onTimelineRowHeightChange = onTimelineRowHeightChange,
                            timelineLabelWidth = timelineLabelWidth, onTimelineLabelWidthChange = onTimelineLabelWidthChange,
                            timelineShowRoomType = timelineShowRoomType, onTimelineShowRoomTypeChange = onTimelineShowRoomTypeChange,
                            serverMode = serverMode, onServerModeChange = onServerModeChange,
                            customServerUrl = customServerUrl, onCustomServerUrlChange = onCustomServerUrlChange,
                            appVersionName = appVersionName, appVersionCode = appVersionCode,
                            updateInfo = updateInfo, updateChecking = updateChecking, updateError = updateError,
                            updateDownloadProgress = updateDownloadProgress, updateManualOnly = updateManualOnly,
                            onCheckForUpdate = onCheckForUpdate, onDownloadAndInstallUpdate = onDownloadAndInstallUpdate
                        )
                    }
                }
            }

            // Scrim — dims content when sidebar is open
            AnimatedVisibility(
                visible = sidebarOpen,
                enter = fadeIn(),
                exit  = fadeOut()
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.4f))
                        .clickable { sidebarOpen = false }
                )
            }

            // Sidebar slides in from the left
            AnimatedVisibility(
                visible = sidebarOpen,
                enter = slideInHorizontally(initialOffsetX = { -it }),
                exit  = slideOutHorizontally(targetOffsetX = { -it })
            ) {
                AppSidebar(
                    currentUser    = currentUser,
                    selectedHotel  = selectedHotel,
                    showConfig     = isHotelAdmin,
                    currentScreen  = currentScreen,
                    onScreenChange = { screen -> currentScreen = screen; sidebarOpen = false },
                    onSwitchHotel  = { sidebarOpen = false; onSwitchHotel() },
                    onLogout       = { sidebarOpen = false; onLogout() },
                    isDark         = isDark,
                    onThemeToggle  = onThemeToggle,
                    modifier       = Modifier.shadow(elevation = 16.dp)
                )
            }

            SnackbarHost(
                hostState = snackbarState,
                modifier  = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            )
        }
    }
}

// ─── Sidebar ──────────────────────────────────────────────────────────────────

@Composable
private fun AppSidebar(
    currentUser: UserDto,
    selectedHotel: UserHotelRoleDto,
    showConfig: Boolean,
    currentScreen: AppScreen,
    onScreenChange: (AppScreen) -> Unit,
    onSwitchHotel: () -> Unit,
    onLogout: () -> Unit,
    isDark: Boolean,
    onThemeToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .width(240.dp)
            .fillMaxHeight()
            .background(cs.surfaceVariant),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            // Hotel header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 20.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(cs.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        selectedHotel.hotelName.firstOrNull()?.uppercaseChar()?.toString() ?: "H",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = cs.onPrimaryContainer
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        selectedHotel.hotelName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        selectedHotel.role,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = cs.outline.copy(alpha = 0.5f))
            Spacer(Modifier.height(6.dp))

            AppScreen.entries.filter { it != AppScreen.Config || showConfig }.forEach { screen ->
                val label = when (screen) {
                    AppScreen.Dashboard    -> s.navDashboard
                    AppScreen.Reservations -> s.navReservations
                    AppScreen.Availability -> s.viewAvailability
                    AppScreen.Statistics   -> s.statsTitle
                    AppScreen.Payouts      -> s.navPayouts
                    AppScreen.Config       -> s.navConfig
                    AppScreen.Invoices     -> s.navInvoices
                    AppScreen.Settings     -> s.navSettings
                }
                SidebarItem(
                    label    = label,
                    selected = currentScreen == screen,
                    onClick  = { onScreenChange(screen) }
                )
            }
        }

        Column {
            HorizontalDivider(color = cs.outline.copy(alpha = 0.5f))
            // User info with avatar
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(cs.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        currentUser.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = cs.onPrimaryContainer
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        currentUser.name,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        currentUser.email,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            HorizontalDivider(color = cs.outline.copy(alpha = 0.5f))
            SidebarItem(label = s.switchHotel, selected = false, onClick = onSwitchHotel)
            SidebarItem(label = s.logout,      selected = false, onClick = onLogout)
            // Theme toggle pill
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Center
            ) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(cs.surface)
                        .padding(2.dp)
                ) {
                    listOf(true to s.themeDark, false to s.themeLight).forEach { (dark, label) ->
                        val selected = isDark == dark
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(
                                    if (selected) cs.primary
                                    else Color.Transparent
                                )
                                .clickable(enabled = !selected, onClick = onThemeToggle)
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) cs.onPrimary else cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun SidebarItem(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (selected) cs.primary.copy(alpha = 0.10f) else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(40.dp)
                .background(
                    if (selected) cs.primary else Color.Transparent,
                    RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp)
                )
        )
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) cs.primary else cs.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)
        )
    }
}

@Composable
fun HamburgerIcon(tint: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.size(20.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        repeat(3) {
            Box(Modifier.fillMaxWidth().height(2.dp).background(tint, RoundedCornerShape(1.dp)))
        }
    }
}

// ─── Pages ────────────────────────────────────────────────────────────────────

@Composable
private fun DashboardPage(client: HttpClient, hotel: UserHotelRoleDto, noShowAfterDays: Int = 14, autoCheckOutAfterDays: Int = 3, canEdit: Boolean = true) {
    val scope    = rememberCoroutineScope()
    val s        = LocalStrings.current
    val snackbar = LocalSnackbar.current
    var reservations by remember { mutableStateOf<List<ReservationDto>>(emptyList()) }
    var rooms        by remember { mutableStateOf<List<RoomDto>>(emptyList()) }
    var loading      by remember { mutableStateOf(true) }
    val today    = remember { LocalDate.now() }
    val todayStr = remember { today.toString() }

    suspend fun reload() {
        loading = true
        try {
            reservations = client.get("$BASE_URL/api/reservations?hotelId=${hotel.hotelId}").body()
            rooms        = client.get("$BASE_URL/api/rooms?hotelId=${hotel.hotelId}").body<List<RoomDto>>()
                .filter { it.archivedAt == null }

            val cutoff = LocalDate.now().minusDays(noShowAfterDays.toLong())
            val autoNoShow = reservations.filter { r ->
                r.status in setOf("pending", "confirmed") &&
                LocalDate.parse(r.checkInDate).isBefore(cutoff) &&
                r.paidAmount <= (r.downPaymentAmount ?: 0.0)
            }
            if (autoNoShow.isNotEmpty()) {
                autoNoShow.forEach { res ->
                    try {
                        client.put("$BASE_URL/api/reservations/${res.id}") {
                            contentType(ContentType.Application.Json)
                            setBody(UpdateReservationRequest(
                                roomId = res.roomId, guestId = res.guestId,
                                checkInDate = res.checkInDate, checkOutDate = res.checkOutDate,
                                status = "no_show", adults = res.adults,
                                totalAmount = res.totalAmount, description = res.description,
                                requiresDownPayment = res.requiresDownPayment,
                                downPaymentAmount = res.downPaymentAmount
                            ))
                        }
                    } catch (_: Exception) {}
                }
                reservations = client.get("$BASE_URL/api/reservations?hotelId=${hotel.hotelId}").body()
            }

            val checkOutCutoff = LocalDate.now().minusDays(autoCheckOutAfterDays.toLong())
            val autoCheckOut = reservations.filter { r ->
                r.status == "checked_in" &&
                LocalDate.parse(r.checkOutDate).isBefore(checkOutCutoff)
            }
            if (autoCheckOut.isNotEmpty()) {
                autoCheckOut.forEach { res ->
                    try {
                        client.put("$BASE_URL/api/reservations/${res.id}") {
                            contentType(ContentType.Application.Json)
                            setBody(UpdateReservationRequest(
                                roomId = res.roomId, guestId = res.guestId,
                                checkInDate = res.checkInDate, checkOutDate = res.checkOutDate,
                                status = "checked_out", adults = res.adults,
                                totalAmount = res.totalAmount, description = res.description,
                                requiresDownPayment = res.requiresDownPayment,
                                downPaymentAmount = res.downPaymentAmount
                            ))
                        }
                    } catch (_: Exception) {}
                }
                reservations = client.get("$BASE_URL/api/reservations?hotelId=${hotel.hotelId}").body()
            }
        } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
        loading = false
    }

    LaunchedEffect(hotel.hotelId) { reload() }

    val arrivals   = remember(reservations, todayStr) { reservations.filter { it.checkInDate  == todayStr } }
    val departures = remember(reservations, todayStr) { reservations.filter { it.checkOutDate == todayStr } }
    val overdue    = remember(reservations, todayStr) {
        reservations
            .filter { r ->
                r.status in setOf("pending", "confirmed") &&
                LocalDate.parse(r.checkInDate).isBefore(today)
            }
            .sortedBy { it.checkInDate }
    }
    val overdueCheckOuts = remember(reservations, todayStr) {
        reservations
            .filter { r ->
                r.status == "checked_in" &&
                LocalDate.parse(r.checkOutDate).isBefore(today)
            }
            .sortedBy { it.checkOutDate }
    }

    // ── KPIs ──────────────────────────────────────────────────────────────────
    val activeStatuses = setOf("pending", "confirmed", "checked_in")
    val checkedInCount = remember(reservations) { reservations.count { it.status == "checked_in" } }
    val totalRooms     = rooms.size
    val occupancyPct   = if (totalRooms > 0) (checkedInCount * 100) / totalRooms else 0

    val thisYear  = today.year
    val thisMonth = today.monthValue
    val monthStart = LocalDate.of(thisYear, thisMonth, 1)
    val monthEnd   = monthStart.plusMonths(1)
    val monthCollected = remember(reservations, thisYear, thisMonth) {
        reservations
            .filter { r ->
                r.status !in setOf("cancelled", "no_show") &&
                LocalDate.parse(r.checkInDate).isBefore(monthEnd) &&
                LocalDate.parse(r.checkOutDate).isAfter(monthStart)
            }
            .sumOf { it.paidAmount }
    }

    val next7 = remember(reservations, todayStr) {
        val end = today.plusDays(7)
        reservations.count { r ->
            r.status in activeStatuses &&
            LocalDate.parse(r.checkInDate).let { !it.isBefore(today) && it.isBefore(end) }
        }
    }

    val pendingDpCount = remember(reservations) {
        reservations.count { r ->
            r.status !in setOf("cancelled", "no_show") &&
            r.requiresDownPayment &&
            r.paidAmount < (r.downPaymentAmount ?: Double.MAX_VALUE)
        }
    }

    fun updateStatus(res: ReservationDto, newStatus: String) {
        if (!canEdit) return
        scope.launch {
            try {
                client.put("$BASE_URL/api/reservations/${res.id}") {
                    contentType(ContentType.Application.Json)
                    setBody(UpdateReservationRequest(
                        roomId = res.roomId, guestId = res.guestId,
                        checkInDate = res.checkInDate, checkOutDate = res.checkOutDate,
                        status = newStatus, adults = res.adults,
                        totalAmount = res.totalAmount, description = res.description
                    ))
                }
                reload()
            } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
        }
    }

    fun setHousekeeping(room: RoomDto, status: String) {
        if (!canEdit) return
        scope.launch {
            try {
                client.patch("$BASE_URL/api/rooms/${room.id}/housekeeping") {
                    contentType(ContentType.Application.Json)
                    setBody(UpdateHousekeepingRequest(status))
                }
                reload()
            } catch (e: Exception) { snackbar.showSnackbar(s.friendlyError(e)) }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val isWide = maxWidth >= 700.dp

        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (isWide) {
          val wideScroll = rememberScrollState()
          Box(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(wideScroll).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Text(hotel.hotelName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                // ── Stat cards ────────────────────────────────────────────────
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard(
                        title      = s.statCheckedIn,
                        value      = if (totalRooms > 0) "$checkedInCount / $totalRooms" else "$checkedInCount",
                        subtitle   = if (totalRooms > 0) "$occupancyPct% ${s.statOccupancy}" else "",
                        valueColor = if (checkedInCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier   = Modifier.weight(1f)
                    )
                    StatCard(
                        title    = s.statMonthRevenue,
                        value    = "${"%.0f".format(monthCollected)} PLN",
                        subtitle = Month.of(thisMonth).getDisplayName(TextStyle.FULL, s.locale),
                        modifier = Modifier.weight(1f)
                    )
                    StatCard(
                        title    = s.statUpcoming7d,
                        value    = "$next7",
                        subtitle = s.arrivals,
                        modifier = Modifier.weight(1f)
                    )
                    StatCard(
                        title      = s.statPendingDp,
                        value      = "$pendingDpCount",
                        subtitle   = s.reservationsTitle,
                        valueColor = if (pendingDpCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        modifier   = Modifier.weight(1f)
                    )
                }
                // ── Housekeeping ─────────────────────────────────────────────
                HousekeepingPanel(
                    rooms           = rooms,
                    reservations    = reservations,
                    todayStr        = todayStr,
                    canEdit         = canEdit,
                    onSetHousekeeping = { room, status -> setHousekeeping(room, status) },
                    modifier        = Modifier.fillMaxWidth()
                )
                // ── Arrivals / Departures / Overdue ───────────────────────────
                Row(Modifier.fillMaxWidth().heightIn(min = 260.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    DashboardTile(
                        title        = s.arrivals,
                        date         = todayStr,
                        pending      = arrivals.filter { it.status in listOf("confirmed", "pending") },
                        done         = arrivals.filter { it.status == "checked_in" },
                        pendingLabel = s.notArrived,
                        doneLabel    = s.arrived,
                        emptyLabel   = s.noArrivalsToday,
                        onAction     = { updateStatus(it, "checked_in") },
                        revertLabel  = s.undoCheckIn,
                        onRevert     = { updateStatus(it, "confirmed") },
                        canEdit      = canEdit,
                        modifier     = Modifier.weight(1f)
                    )
                    DashboardTile(
                        title        = s.departures,
                        date         = todayStr,
                        pending      = departures.filter { it.status == "checked_in" },
                        done         = departures.filter { it.status == "checked_out" },
                        pendingLabel = s.notDeparted,
                        doneLabel    = s.departed,
                        emptyLabel   = s.noDeparturesToday,
                        onAction     = { updateStatus(it, "checked_out") },
                        revertLabel  = s.undoCheckOut,
                        onRevert     = { updateStatus(it, "checked_in") },
                        canEdit      = canEdit,
                        modifier     = Modifier.weight(1f)
                    )
                    if (overdue.isNotEmpty()) {
                        OverdueTile(
                            reservations = overdue,
                            onSetStatus  = { res, newStatus -> updateStatus(res, newStatus) },
                            modifier     = Modifier.weight(1f),
                            scrollable   = false,
                            canEdit      = canEdit
                        )
                    }
                    if (overdueCheckOuts.isNotEmpty()) {
                        OverdueCheckOutsTile(
                            reservations = overdueCheckOuts,
                            onSetStatus  = { res, newStatus -> updateStatus(res, newStatus) },
                            modifier     = Modifier.weight(1f),
                            scrollable   = false,
                            canEdit      = canEdit
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
            AppVerticalScrollbar(
                state    = wideScroll,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
          }
        } else {
            // ── Narrow (portrait / mobile) — scrollable stacked layout ────────
            val dashboardLazyState = rememberLazyListState()
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = dashboardLazyState,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 16.dp, end = 12.dp)
            ) {
                item {
                    Text(hotel.hotelName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatCard(
                                title      = s.statCheckedIn,
                                value      = if (totalRooms > 0) "$checkedInCount / $totalRooms" else "$checkedInCount",
                                subtitle   = if (totalRooms > 0) "$occupancyPct% ${s.statOccupancy}" else "",
                                valueColor = if (checkedInCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                modifier   = Modifier.weight(1f)
                            )
                            StatCard(
                                title    = s.statMonthRevenue,
                                value    = "${"%.0f".format(monthCollected)} PLN",
                                subtitle = Month.of(thisMonth).getDisplayName(TextStyle.FULL, s.locale),
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatCard(
                                title    = s.statUpcoming7d,
                                value    = "$next7",
                                subtitle = s.arrivals,
                                modifier = Modifier.weight(1f)
                            )
                            StatCard(
                                title      = s.statPendingDp,
                                value      = "$pendingDpCount",
                                subtitle   = s.reservationsTitle,
                                valueColor = if (pendingDpCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                modifier   = Modifier.weight(1f)
                            )
                        }
                    }
                }
                item {
                    HousekeepingPanel(
                        rooms           = rooms,
                        reservations    = reservations,
                        todayStr        = todayStr,
                        canEdit         = canEdit,
                        onSetHousekeeping = { room, status -> setHousekeeping(room, status) },
                        modifier        = Modifier.fillMaxWidth()
                    )
                }
                item {
                    DashboardTile(
                        title        = s.arrivals,
                        date         = todayStr,
                        pending      = arrivals.filter { it.status in listOf("confirmed", "pending") },
                        done         = arrivals.filter { it.status == "checked_in" },
                        pendingLabel = s.notArrived,
                        doneLabel    = s.arrived,
                        emptyLabel   = s.noArrivalsToday,
                        onAction     = { updateStatus(it, "checked_in") },
                        revertLabel  = s.undoCheckIn,
                        onRevert     = { updateStatus(it, "confirmed") },
                        canEdit      = canEdit,
                        modifier     = Modifier.fillMaxWidth()
                    )
                }
                item {
                    DashboardTile(
                        title        = s.departures,
                        date         = todayStr,
                        pending      = departures.filter { it.status == "checked_in" },
                        done         = departures.filter { it.status == "checked_out" },
                        pendingLabel = s.notDeparted,
                        doneLabel    = s.departed,
                        emptyLabel   = s.noDeparturesToday,
                        onAction     = { updateStatus(it, "checked_out") },
                        revertLabel  = s.undoCheckOut,
                        onRevert     = { updateStatus(it, "checked_in") },
                        canEdit      = canEdit,
                        modifier     = Modifier.fillMaxWidth()
                    )
                }
                if (overdue.isNotEmpty()) {
                    item {
                        OverdueTile(
                            reservations = overdue,
                            onSetStatus  = { res, newStatus -> updateStatus(res, newStatus) },
                            modifier     = Modifier.fillMaxWidth(),
                            scrollable   = false,
                            canEdit      = canEdit
                        )
                    }
                }
                if (overdueCheckOuts.isNotEmpty()) {
                    item {
                        OverdueCheckOutsTile(
                            reservations = overdueCheckOuts,
                            onSetStatus  = { res, newStatus -> updateStatus(res, newStatus) },
                            modifier     = Modifier.fillMaxWidth(),
                            scrollable   = false,
                            canEdit      = canEdit
                        )
                    }
                }
            }
            AppVerticalScrollbar(
                state    = dashboardLazyState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
        }
    }
}

// ─── Housekeeping panel ───────────────────────────────────────────────────────

private enum class HkState { DirtyArrival, Dirty, DepartureToday, ArrivalToday, Occupied, Clean, Blocked }

private data class HkRoom(
    val room: RoomDto,
    val state: HkState,
    val dirty: Boolean,          // stored cleanliness, regardless of derived state
    val needsCleanBeforeArrival: Boolean
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HousekeepingPanel(
    rooms: List<RoomDto>,
    reservations: List<ReservationDto>,
    todayStr: String,
    canEdit: Boolean,
    onSetHousekeeping: (RoomDto, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme

    val entries = remember(rooms, reservations, todayStr) {
        rooms.map { room ->
            val blocked   = room.status == "out_of_order"
            val dirty     = room.housekeeping == "dirty"
            // "Occupied" means a guest actually checked in — not merely a booking that
            // covers today (the server's room.status counts pending/confirmed too).
            val occupied  = reservations.any {
                it.roomId == room.id && it.status == "checked_in" &&
                it.checkInDate <= todayStr && it.checkOutDate >= todayStr
            }
            val arriving  = reservations.any {
                it.roomId == room.id && it.checkInDate == todayStr &&
                it.status in listOf("pending", "confirmed")
            }
            val departing = reservations.any {
                it.roomId == room.id && it.checkOutDate == todayStr && it.status == "checked_in"
            }
            val state = when {
                blocked                 -> HkState.Blocked
                dirty && arriving       -> HkState.DirtyArrival
                dirty                   -> HkState.Dirty
                departing               -> HkState.DepartureToday
                occupied                -> HkState.Occupied
                arriving                -> HkState.ArrivalToday
                else                    -> HkState.Clean
            }
            HkRoom(room, state, dirty, needsCleanBeforeArrival = dirty && arriving)
        }.sortedWith(compareBy({ it.state.ordinal }, { it.room.number }))
    }
    val toCleanCount = entries.count { it.dirty }

    Card(
        modifier  = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border    = BorderStroke(1.dp, cs.outlineVariant),
        colors    = CardDefaults.cardColors(containerColor = cs.surface),
        shape     = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(s.housekeeping, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    if (toCleanCount > 0) "$toCleanCount ${s.housekeepingToClean}" else s.hkAllClean,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (toCleanCount > 0) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (toCleanCount > 0) cs.error else cs.onSurfaceVariant
                )
            }
            HorizontalDivider(color = cs.outlineVariant)

            if (entries.isEmpty()) {
                Text("—", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            } else {
                FlowRow(
                    Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement   = Arrangement.spacedBy(8.dp)
                ) {
                    entries.forEach { e -> HkChip(e, canEdit, onSetHousekeeping) }
                }
            }
        }
    }
}

// Distinct fixed hues per state, in the same pastel-bg / dark-fg language as
// STATUS_PALETTE in ReservationsCalendarPage.
private fun hkChipColors(state: HkState): Pair<Color, Color> = when (state) {
    HkState.DirtyArrival   -> Color(0xFFFFCCBC) to Color(0xFFBF360C) // deep orange — urgent
    HkState.Dirty          -> Color(0xFFFFE0B2) to Color(0xFFE65100) // amber
    HkState.DepartureToday -> Color(0xFFD1C4E9) to Color(0xFF4527A0) // purple
    HkState.Occupied       -> Color(0xFFBBDEFB) to Color(0xFF0D47A1) // blue
    HkState.ArrivalToday   -> Color(0xFFB2DFDB) to Color(0xFF00695C) // teal
    HkState.Clean          -> Color(0xFFC8E6C9) to Color(0xFF1B5E20) // green
    HkState.Blocked        -> Color(0xFFE0E0E0) to Color(0xFF424242) // grey
}

@Composable
private fun HkChip(
    e: HkRoom,
    canEdit: Boolean,
    onSetHousekeeping: (RoomDto, String) -> Unit
) {
    val s  = LocalStrings.current
    val (bg, fg) = hkChipColors(e.state)
    val label = when (e.state) {
        HkState.DirtyArrival, HkState.Dirty -> s.hkDirty
        HkState.DepartureToday              -> s.hkDepartureToday
        HkState.Occupied                    -> s.hkOccupied
        HkState.ArrivalToday               -> s.hkArrivalToday
        HkState.Clean                      -> s.hkClean
        HkState.Blocked                    -> s.hkBlocked
    }
    var menuOpen by remember { mutableStateOf(false) }
    // Grow the chip with the user's font scale so labels/buttons don't clip.
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)

    Surface(
        color = bg,
        contentColor = fg,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.width((150 * fontScale).dp)
    ) {
        Column(
            Modifier.padding(start = 10.dp, top = 6.dp, end = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${s.roomAbbr} ${e.room.number}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                // Kebab: the secondary "mark dirty" action lives here so it stays
                // out of the way; "mark clean" gets a prominent button below.
                if (canEdit && !e.dirty) {
                    Box {
                        Text(
                            "⋮",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { menuOpen = true }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text    = { Text(s.hkMarkDirty) },
                                onClick = { menuOpen = false; onSetHousekeeping(e.room, "dirty") }
                            )
                        }
                    }
                }
            }
            Text(label, style = MaterialTheme.typography.labelSmall)
            if (e.needsCleanBeforeArrival) {
                Text(
                    s.hkNeedsCleanBeforeArrival,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFBF360C)
                )
            }
            if (canEdit && e.dirty) {
                Spacer(Modifier.height(2.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(fg.copy(alpha = 0.16f))
                        .clickable { onSetHousekeeping(e.room, "clean") }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        s.hkMarkClean,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun StatCard(
    title: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color.Unspecified
) {
    val cs = MaterialTheme.colorScheme
    Card(
        modifier  = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border    = BorderStroke(1.dp, cs.outlineVariant),
        colors    = CardDefaults.cardColors(containerColor = cs.surface),
        shape     = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant
            )
            Text(
                value,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = valueColor
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DashboardTile(
    title: String,
    date: String,
    pending: List<ReservationDto>,
    done: List<ReservationDto>,
    pendingLabel: String,
    doneLabel: String,
    emptyLabel: String,
    onAction: (ReservationDto) -> Unit,
    revertLabel: String,
    onRevert: (ReservationDto) -> Unit,
    modifier: Modifier = Modifier,
    canEdit: Boolean = true
) {
    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    Card(
        modifier  = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border    = BorderStroke(1.dp, cs.outlineVariant),
        colors    = CardDefaults.cardColors(containerColor = cs.surface),
        shape     = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(16.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(date, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            HorizontalDivider(color = cs.outlineVariant)

            if (pending.isEmpty() && done.isEmpty()) {
                Text(emptyLabel, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            } else {
                if (pending.isNotEmpty()) {
                    Text("$pendingLabel (${pending.size})",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurfaceVariant)
                    pending.forEach { res ->
                        val noteSnippet = res.description?.takeIf { it.isNotBlank() }?.replace("\n", "; ")
                        val isExternal = res.source == "external"
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(res.guestName, style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium)
                                Text(
                                    buildString {
                                        append(s.roomShort(res.roomNumber))
                                        if (isExternal) append(" · ${s.dragModeExternal}")
                                        res.totalAmount?.let { append(" · ${"%.0f".format(it)} PLN") }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant
                                )
                                if (noteSnippet != null) {
                                    Text(noteSnippet, style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (canEdit) {
                                IconButton(onClick = { onAction(res) }, modifier = Modifier.size(36.dp)) {
                                    Text("✓", style = MaterialTheme.typography.titleSmall, color = cs.primary)
                                }
                            }
                        }
                    }
                }
                if (done.isNotEmpty()) {
                    if (pending.isNotEmpty()) HorizontalDivider(color = cs.outlineVariant)
                    Text("$doneLabel (${done.size})",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurfaceVariant)
                    done.forEach { res ->
                        val noteSnippetDone = res.description?.takeIf { it.isNotBlank() }?.replace("\n", "; ")
                        val isExternalDone = res.source == "external"
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(res.guestName, style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant)
                                Text(
                                    buildString {
                                        append(s.roomShort(res.roomNumber))
                                        if (isExternalDone) append(" · ${s.dragModeExternal}")
                                        res.totalAmount?.let { append(" · ${"%.0f".format(it)} PLN") }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant.copy(alpha = 0.6f)
                                )
                                if (noteSnippetDone != null) {
                                    Text(noteSnippetDone, style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant.copy(alpha = 0.5f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (canEdit) {
                                var menuOpen by remember(res.id) { mutableStateOf(false) }
                                Box {
                                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                                        Text("⋮", style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurfaceVariant)
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        DropdownMenuItem(
                                            text    = { Text(revertLabel) },
                                            onClick = { menuOpen = false; onRevert(res) }
                                        )
                                    }
                                }
                            } else {
                                Text("✓", style = MaterialTheme.typography.bodyMedium,
                                    color = cs.primary.copy(alpha = 0.5f),
                                    modifier = Modifier.padding(end = 8.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverdueTile(
    reservations: List<ReservationDto>,
    onSetStatus: (ReservationDto, String) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    canEdit: Boolean = true
) {
    val s        = LocalStrings.current
    val cs       = MaterialTheme.colorScheme
    val hasItems = reservations.isNotEmpty()

    Card(
        modifier  = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border    = BorderStroke(1.dp, if (hasItems) cs.error.copy(alpha = 0.45f) else cs.outlineVariant),
        colors    = CardDefaults.cardColors(
            containerColor = if (hasItems) cs.errorContainer.copy(alpha = 0.12f) else cs.surface
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(16.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    s.overdueCheckIns,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (hasItems) {
                    Surface(shape = RoundedCornerShape(10.dp), color = cs.error) {
                        Text(
                            "${reservations.size}",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onError,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            HorizontalDivider(color = if (hasItems) cs.error.copy(alpha = 0.2f) else cs.outlineVariant)

            if (reservations.isEmpty()) {
                Text(s.noOverdueCheckIns, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            } else {
                val overdueScrollState = rememberScrollState()
                Box(if (scrollable) Modifier.weight(1f, fill = false) else Modifier) {
                Column(
                    modifier = if (scrollable) Modifier.verticalScroll(overdueScrollState).padding(end = 8.dp) else Modifier,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    reservations.forEach { res ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(res.guestName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text(
                                "${s.roomShort(res.roomNumber)} · ${res.checkInDate}",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant
                            )
                            if (canEdit) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf("checked_in", "no_show", "cancelled").forEach { code ->
                                        OutlinedButton(
                                            onClick = { onSetStatus(res, code) },
                                            modifier = Modifier.weight(1f).height(28.dp),
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(s.statusName(code), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (scrollable) {
                    AppVerticalScrollbar(
                        state    = overdueScrollState,
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    )
                }
                }
            }
        }
    }
}

@Composable
private fun OverdueCheckOutsTile(
    reservations: List<ReservationDto>,
    onSetStatus: (ReservationDto, String) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    canEdit: Boolean = true
) {
    val s        = LocalStrings.current
    val cs       = MaterialTheme.colorScheme
    val hasItems = reservations.isNotEmpty()

    Card(
        modifier  = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border    = BorderStroke(1.dp, if (hasItems) cs.tertiary.copy(alpha = 0.45f) else cs.outlineVariant),
        colors    = CardDefaults.cardColors(
            containerColor = if (hasItems) cs.tertiaryContainer.copy(alpha = 0.12f) else cs.surface
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier.padding(16.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    s.overdueCheckOuts,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (hasItems) {
                    Surface(shape = RoundedCornerShape(10.dp), color = cs.tertiary) {
                        Text(
                            "${reservations.size}",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onTertiary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            HorizontalDivider(color = if (hasItems) cs.tertiary.copy(alpha = 0.2f) else cs.outlineVariant)

            if (reservations.isEmpty()) {
                Text(s.noOverdueCheckOuts, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            } else {
                val overdueScrollState = rememberScrollState()
                Box(if (scrollable) Modifier.weight(1f, fill = false) else Modifier) {
                Column(
                    modifier = if (scrollable) Modifier.verticalScroll(overdueScrollState).padding(end = 8.dp) else Modifier,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    reservations.forEach { res ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(res.guestName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text(
                                "${s.roomShort(res.roomNumber)} · ${res.checkOutDate}",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant
                            )
                            if (canEdit) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf("checked_out", "cancelled").forEach { code ->
                                        OutlinedButton(
                                            onClick = { onSetStatus(res, code) },
                                            modifier = Modifier.weight(1f).height(28.dp),
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(s.statusName(code), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (scrollable) {
                    AppVerticalScrollbar(
                        state    = overdueScrollState,
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    )
                }
                }
            }
        }
    }
}

// ─── Statistics page + section ────────────────────────────────────────────────

private enum class CompareMode { PreviousPeriod, SameLastYear }
private enum class RangeAnchor { Today, MonthEnd }
private enum class StatusScope { AllActive, ConfirmedPlus, Completed }

private fun applyStatusScope(list: List<ReservationDto>, scope: StatusScope): List<ReservationDto> = when (scope) {
    StatusScope.AllActive     -> list.filter { it.status !in setOf("cancelled", "no_show") }
    StatusScope.ConfirmedPlus -> list.filter { it.status in setOf("confirmed", "checked_in", "checked_out") }
    StatusScope.Completed     -> list.filter { it.status == "checked_out" }
}

@Composable
private fun StatisticsPage(client: HttpClient, hotel: UserHotelRoleDto) {
    val s        = LocalStrings.current
    val snackbar = LocalSnackbar.current
    var reservations by remember { mutableStateOf<List<ReservationDto>>(emptyList()) }
    var rooms        by remember { mutableStateOf<List<RoomDto>>(emptyList()) }
    var payouts      by remember { mutableStateOf<List<ChannelPayoutDto>>(emptyList()) }
    var overrideList by remember { mutableStateOf<List<ChannelPayoutOverrideDto>>(emptyList()) }
    var guests       by remember { mutableStateOf<List<GuestDto>>(emptyList()) }
    var roomBlocks   by remember { mutableStateOf<List<RoomBlockDto>>(emptyList()) }
    var loading      by remember { mutableStateOf(true) }

    LaunchedEffect(hotel.hotelId) {
        loading = true
        try {
            reservations = client.get("$BASE_URL/api/reservations?hotelId=${hotel.hotelId}").body()
            rooms = client.get("$BASE_URL/api/rooms?hotelId=${hotel.hotelId}").body<List<RoomDto>>()
                .filter { it.archivedAt == null }
            payouts      = client.get("$BASE_URL/api/channel-payouts?hotelId=${hotel.hotelId}").body()
            overrideList = client.get("$BASE_URL/api/channel-payout-overrides?hotelId=${hotel.hotelId}").body()
            guests       = client.get("$BASE_URL/api/guests?hotelId=${hotel.hotelId}").body()
            roomBlocks   = client.get("$BASE_URL/api/room-blocks?hotelId=${hotel.hotelId}").body()
        } catch (e: Exception) {
            snackbar.showSnackbar(s.friendlyError(e))
        }
        loading = false
    }

    if (loading) {
        CircularProgressIndicator()
    } else {
        val statsScrollState = rememberScrollState()
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().verticalScroll(statsScrollState).padding(end = 12.dp)) {
                StatisticsSection(
                    reservations = reservations,
                    rooms        = rooms,
                    payouts      = payouts,
                    overrideList = overrideList,
                    guests       = guests,
                    roomBlocks   = roomBlocks
                )
                Spacer(Modifier.height(16.dp))
            }
            AppVerticalScrollbar(
                state    = statsScrollState,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
        }
    }
}

@Composable
private fun StatisticsSection(
    reservations: List<ReservationDto>,
    rooms: List<RoomDto>,
    payouts: List<ChannelPayoutDto>,
    overrideList: List<ChannelPayoutOverrideDto>,
    guests: List<GuestDto> = emptyList(),
    roomBlocks: List<RoomBlockDto> = emptyList()
) {
    val s     = LocalStrings.current
    val today = remember { LocalDate.now() }
    val guestsById = remember(guests) { guests.associateBy { it.id } }

    // The reporting window is defined as [bucketSpan] whole calendar buckets ending with the one that
    // starts on [lastBucketStart]; [rangeAnchor] only decides whether the trailing bucket is clipped at
    // today or shown in full. A non-null [customRange] overrides all of that with arbitrary days.
    var bucket           by remember { mutableStateOf(StatBucket.Month) }
    var bucketSpan       by remember { mutableStateOf(3) }
    var lastBucketStart  by remember { mutableStateOf(alignBucketStart(today, StatBucket.Month)) }
    var rangeAnchor      by remember { mutableStateOf(RangeAnchor.Today) }
    var customRange      by remember { mutableStateOf<Pair<LocalDate, LocalDate>?>(null) }
    var showRangePicker  by remember { mutableStateOf(false) }
    var compareMode      by remember { mutableStateOf(CompareMode.PreviousPeriod) }
    var histGroup        by remember { mutableStateOf(HistGroup.All) }
    var selectedRoom     by remember { mutableStateOf<RoomDto?>(null) }
    var maxGuestsFilter  by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var singleRoomFilter by remember { mutableStateOf<RoomDto?>(null) }
    var sourceFilter     by remember { mutableStateOf<Set<String>>(emptySet()) }
    var statusScope      by remember { mutableStateOf(StatusScope.AllActive) }
    var trendMetric      by remember { mutableStateOf(TrendMetric.Occupancy) }

    val isCustomRange = customRange != null

    // Derived, never stored: recomputed from the window state so navigation, bucket switches and the
    // anchor toggle can never drift out of calendar alignment or fight each other through a side effect.
    val (rangeStart, rangeEndExclusive) = remember(bucket, bucketSpan, lastBucketStart, rangeAnchor, customRange, today) {
        customRange?.let { (a, b) -> minOf(a, b) to maxOf(a, b).plusDays(1) }
            ?: run {
                val start   = shiftBuckets(lastBucketStart, bucket, -(bucketSpan - 1))
                val fullEnd = shiftBuckets(lastBucketStart, bucket, 1)
                val end = when {
                    rangeAnchor == RangeAnchor.MonthEnd -> fullEnd
                    start.isAfter(today)               -> fullEnd            // fully-future window: nothing to clip
                    else                               -> minOf(fullEnd, today.plusDays(1))
                }
                start to maxOf(end, start.plusDays(1))
            }
    }
    val rangeEnd = rangeEndExclusive.minusDays(1)

    val filteredRooms = remember(rooms, maxGuestsFilter, singleRoomFilter) {
        rooms
            .filter { maxGuestsFilter.isEmpty() || it.maxGuests in maxGuestsFilter }
            .filter { singleRoomFilter == null || it.id == singleRoomFilter?.id }
            .sortedWith(compareBy({ it.number.toIntOrNull() ?: Int.MAX_VALUE }, { it.number }))
    }
    val filteredRoomIds = remember(filteredRooms) { filteredRooms.map { it.id }.toSet() }

    val maxGuestsOptions = remember(rooms) { rooms.map { it.maxGuests }.distinct().sorted() }
    val sourceOptions = remember(reservations) {
        reservations.map { it.sourceName?.takeIf { n -> n.isNotBlank() } ?: it.source }.distinct().sorted()
    }
    val allRoomsSorted = remember(rooms) {
        rooms.sortedWith(compareBy({ it.number.toIntOrNull() ?: Int.MAX_VALUE }, { it.number }))
    }

    // room+source filtered, all statuses — the "all" baseline used for cancel-rate math
    val roomSourceFiltered = remember(reservations, filteredRoomIds, sourceFilter) {
        reservations.filter {
            it.roomId in filteredRoomIds &&
                (sourceFilter.isEmpty() || (it.sourceName?.takeIf { n -> n.isNotBlank() } ?: it.source) in sourceFilter)
        }
    }
    val active = remember(roomSourceFiltered, statusScope) { applyStatusScope(roomSourceFiltered, statusScope) }

    val periods = remember(rangeStart, rangeEndExclusive, bucket, s.locale) {
        buildPeriods(rangeStart, rangeEndExclusive, bucket, s.locale)
    }

    val kpis = remember(roomSourceFiltered, active, filteredRooms, rangeStart, rangeEndExclusive) {
        computeKpisForWindow(roomSourceFiltered, active, filteredRooms, rangeStart, rangeEndExclusive)
    }
    val periodKpis = remember(roomSourceFiltered, active, filteredRooms, periods) {
        periods.map { PeriodKpi(it, computeKpisForWindow(roomSourceFiltered, active, filteredRooms, it.start, it.endExclusive)) }
    }
    val comparisonKpis = remember(roomSourceFiltered, active, filteredRooms, rangeStart, rangeEndExclusive, compareMode) {
        val lenDays = rangeEndExclusive.toEpochDay() - rangeStart.toEpochDay()
        val (cStart, cEnd) = when (compareMode) {
            CompareMode.PreviousPeriod -> rangeStart.minusDays(lenDays) to rangeStart
            CompareMode.SameLastYear   -> rangeStart.minusYears(1) to rangeEndExclusive.minusYears(1)
        }
        computeKpisForWindow(roomSourceFiltered, active, filteredRooms, cStart, cEnd)
    }

    val sourceCountBreakdown = remember(active, rangeStart, rangeEndExclusive) {
        active.filter {
            val ci = LocalDate.parse(it.checkInDate)
            !ci.isBefore(rangeStart) && ci.isBefore(rangeEndExclusive)
        }.groupingBy { it.sourceName?.takeIf { n -> n.isNotBlank() } ?: it.source }
            .eachCount()
            .toList()
            .sortedByDescending { it.second }
    }

    val revenueByCapacity = remember(active, filteredRooms, rangeStart, rangeEndExclusive, s) {
        val capacityById = filteredRooms.associate { it.id to it.maxGuests }
        val acc = mutableMapOf<Int, Double>()
        active.forEach { res ->
            val capacity = capacityById[res.roomId] ?: return@forEach
            val (_, revenue) = overlapNightsAndRevenue(res, rangeStart, rangeEndExclusive)
            if (revenue != 0.0) acc[capacity] = (acc[capacity] ?: 0.0) + revenue
        }
        acc.toList().sortedBy { it.first }.map { (n, revenue) -> s.statsMaxGuestsLabel(n) to revenue }
    }

    val revenueByRoom = remember(active, filteredRooms, rangeStart, rangeEndExclusive, s) {
        val nameById = filteredRooms.associate { it.id to "${s.roomAbbr} ${it.number}" }
        val acc = mutableMapOf<Int, Double>()
        active.forEach { res ->
            if (res.roomId !in nameById) return@forEach
            val (_, revenue) = overlapNightsAndRevenue(res, rangeStart, rangeEndExclusive)
            if (revenue != 0.0) acc[res.roomId] = (acc[res.roomId] ?: 0.0) + revenue
        }
        filteredRooms.mapNotNull { room -> acc[room.id]?.let { (nameById[room.id] ?: room.number) to it } }
            .sortedByDescending { it.second }
    }

    val roomFit = remember(active, filteredRooms, rangeStart, rangeEndExclusive, s) {
        val capacityById = filteredRooms.associate { it.id to it.maxGuests }
        class Agg {
            var nights = 0L; var guestNights = 0.0; var revenue = 0.0
            val revenueByParty = HashMap<Int, Double>()
        }
        val byRoom = mutableMapOf<Int, Agg>()
        active.forEach { res ->
            val cap = capacityById[res.roomId] ?: return@forEach
            val (nights, revenue) = overlapNightsAndRevenue(res, rangeStart, rangeEndExclusive)
            if (nights <= 0) return@forEach
            val agg = byRoom.getOrPut(res.roomId) { Agg() }
            agg.nights += nights
            agg.guestNights += nights * res.adults
            agg.revenue += revenue
            val bucket = res.adults.roundToInt().coerceIn(1, cap)
            agg.revenueByParty[bucket] = (agg.revenueByParty[bucket] ?: 0.0) + revenue
        }
        filteredRooms.mapNotNull { room ->
            val agg = byRoom[room.id] ?: return@mapNotNull null
            if (agg.nights <= 0L) return@mapNotNull null
            RoomFit(
                label      = "${s.roomAbbr} ${room.number}",
                capacity   = room.maxGuests,
                avgGuests  = agg.guestNights / agg.nights,
                revenue    = agg.revenue,
                roomNights = agg.nights,
                revenueByPartySize = (1..room.maxGuests).associateWith { agg.revenueByParty[it] ?: 0.0 }
            )
        }.sortedByDescending { it.capacity - it.avgGuests }
    }

    val revenueBySource = remember(active, rangeStart, rangeEndExclusive) {
        val acc = mutableMapOf<String, Double>()
        active.forEach { res ->
            val (_, revenue) = overlapNightsAndRevenue(res, rangeStart, rangeEndExclusive)
            if (revenue != 0.0) {
                val key = res.sourceName?.takeIf { it.isNotBlank() } ?: res.source
                acc[key] = (acc[key] ?: 0.0) + revenue
            }
        }
        acc.toList().sortedByDescending { it.second }
    }

    val channelSummaries = remember(reservations, payouts, overrideList, rangeStart, rangeEndExclusive) {
        val overrides = PayoutOverrides.from(overrideList)
        buildPayoutSummaries(reservations, payouts, overrides)
            .filter {
                val monthStart = it.month.atDay(1)
                monthStart.isBefore(rangeEndExclusive) && monthStart.plusMonths(1).isAfter(rangeStart)
            }
            .sortedBy { it.month }
    }

    val weekdayStats = remember(active, filteredRooms, rangeStart, rangeEndExclusive) {
        computeWeekdayBreakdown(active, filteredRooms, rangeStart, rangeEndExclusive)
    }

    val dailyOccupancy = remember(active, filteredRooms, rangeStart, rangeEndExclusive) {
        computeDailyOccupancy(active, filteredRooms, rangeStart, rangeEndExclusive)
    }

    val payoutIntegrity = remember(reservations, overrideList) {
        computePayoutIntegrity(reservations, PayoutOverrides.from(overrideList))
    }

    val hasCreatedAt = remember(reservations) { reservations.any { it.createdAt != null } }

    val repeatGuests = remember(active, reservations, rangeStart, rangeEndExclusive) {
        computeRepeatGuests(active, reservations, rangeStart, rangeEndExclusive)
    }

    val nationalityMix = remember(active, guestsById, rangeStart, rangeEndExclusive, s) {
        computeNationalityMix(active, guestsById, rangeStart, rangeEndExclusive, s.statsNationalityUnknown)
    }

    val blockLoss = remember(roomBlocks, filteredRoomIds, filteredRooms, rangeStart, rangeEndExclusive, kpis, s) {
        computeBlockLoss(
            roomBlocks, filteredRoomIds, filteredRooms.size,
            rangeStart, rangeEndExclusive, kpis.adr, s.statsBlockNoReason
        )
    }

    val leadTime = remember(active, rangeStart, rangeEndExclusive, s) {
        computeLeadTime(
            active, rangeStart, rangeEndExclusive,
            listOf(s.statsLeadSameDay, s.statsLeadWeek, s.statsLeadMonth, s.statsLeadQuarter, s.statsLeadFar)
        )
    }

    // "Next cycle" — the calendar bucket right after the current window's trailing bucket
    // (or, for a custom range, an equal-length span immediately after it).
    val (fwdStart, fwdEndExclusive, fwdLabel) = remember(
        rangeStart, rangeEndExclusive, bucket, lastBucketStart, isCustomRange, s.locale
    ) {
        if (isCustomRange) {
            val len = rangeEndExclusive.toEpochDay() - rangeStart.toEpochDay()
            val start = rangeEndExclusive
            val end = start.plusDays(len)
            Triple(
                start, end,
                "${start.dayOfMonth} ${start.month.getDisplayName(TextStyle.SHORT, s.locale)} – " +
                    "${end.minusDays(1).dayOfMonth} ${end.minusDays(1).month.getDisplayName(TextStyle.SHORT, s.locale)}"
            )
        } else {
            val start = shiftBuckets(lastBucketStart, bucket, 1)
            Triple(start, shiftBuckets(lastBucketStart, bucket, 2), bucketLabel(start, bucket, s.locale))
        }
    }
    val forwardKpis = remember(roomSourceFiltered, active, filteredRooms, fwdStart, fwdEndExclusive) {
        computeKpisForWindow(roomSourceFiltered, active, filteredRooms, fwdStart, fwdEndExclusive)
    }
    val forwardLastYear = remember(roomSourceFiltered, active, filteredRooms, fwdStart, fwdEndExclusive) {
        computeKpisForWindow(
            roomSourceFiltered, active, filteredRooms,
            fwdStart.minusYears(1), fwdEndExclusive.minusYears(1)
        )
    }
    val forwardPickup = remember(active, fwdStart, fwdEndExclusive, hasCreatedAt, today) {
        if (!hasCreatedAt) null
        else active.count { r ->
            val ci = LocalDate.parse(r.checkInDate)
            if (ci.isBefore(fwdStart) || !ci.isBefore(fwdEndExclusive)) return@count false
            val created = r.createdAt?.takeIf { it.length >= 10 }
                ?.let { runCatching { LocalDate.parse(it.substring(0, 10)) }.getOrNull() } ?: return@count false
            created.toEpochDay() >= today.minusDays(FORWARD_PICKUP_DAYS.toLong()).toEpochDay()
        }
    }

    val healthAlerts = remember(kpis, comparisonKpis, payoutIntegrity, s) {
        buildList {
            if (!payoutIntegrity.isSound) {
                add(s.statsAlertUnaccounted(payoutIntegrity.unaccounted))
            }
            comparisonKpis?.let { prev ->
                if (prev.occupancyRate > 0.0) {
                    val delta = (kpis.occupancyRate - prev.occupancyRate) / prev.occupancyRate
                    if (delta <= -0.15) add(s.statsAlertMetricDrop(s.statsKpiOccupancy, (-delta * 100).roundToInt()))
                }
                if (prev.revenue > 0.0) {
                    val delta = (kpis.revenue - prev.revenue) / prev.revenue
                    if (delta <= -0.15) add(s.statsAlertMetricDrop(s.statsKpiRevenue, (-delta * 100).roundToInt()))
                }
                if (prev.cancelRate > 0.0 && kpis.cancelRate - prev.cancelRate >= 0.10) {
                    add(s.statsAlertCancelSpike((kpis.cancelRate * 100).roundToInt()))
                }
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s.statsTitle, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        HealthBanner(healthAlerts)

        // bucket selector
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(s.statsTimeSpan, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(StatBucket.Week to s.statsBucketWeek, StatBucket.Month to s.statsBucketMonth,
                       StatBucket.Quarter to s.statsBucketQuarter).forEach { (b, label) ->
                    val sel = bucket == b
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable {
                                // re-align the window to the new bucket, keeping the trailing day and span
                                val refDay = rangeEndExclusive.minusDays(1)
                                customRange = null
                                bucket = b
                                lastBucketStart = alignBucketStart(refDay, b)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // range controls — presets/anchor/custom scroll horizontally on their own row so they
        // never get squeezed into a shrinking leftover width; prev/date/next get a separate row.
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(1, 3, 6, 9, 12).forEach { n ->
                    val sel = !isCustomRange && bucketSpan == n
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable {
                                customRange = null
                                bucketSpan = n
                                lastBucketStart = alignBucketStart(today, bucket)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(s.statsSpanPresetLabel(n, bucket.abbr(s)), style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(RangeAnchor.Today to s.statsQuantizeToToday, RangeAnchor.MonthEnd to s.statsQuantizeToMonthEnd)
                    .forEach { (anchor, label) ->
                        val sel = rangeAnchor == anchor
                        Box(
                            Modifier.clip(RoundedCornerShape(6.dp))
                                .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                                .clickable { rangeAnchor = anchor }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
            }
            OutlinedButton(
                onClick        = { showRangePicker = true },
                modifier       = Modifier.height(32.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
                colors = if (isCustomRange)
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor   = MaterialTheme.colorScheme.onPrimary
                    )
                else ButtonDefaults.outlinedButtonColors()
            ) {
                Text(s.statsCustomRange, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(
                onClick = {
                    customRange?.let { (a, b) ->
                        val len = b.toEpochDay() - a.toEpochDay() + 1
                        customRange = a.minusDays(len) to b.minusDays(len)
                    } ?: run { lastBucketStart = shiftBuckets(lastBucketStart, bucket, -bucketSpan) }
                },
                modifier = Modifier.size(32.dp)
            ) {
                Text("◀", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface)
            }
            Text(
                "${rangeStart.dayOfMonth} ${rangeStart.month.getDisplayName(TextStyle.SHORT, s.locale)} ${rangeStart.year} – " +
                    "${rangeEnd.dayOfMonth} ${rangeEnd.month.getDisplayName(TextStyle.SHORT, s.locale)} ${rangeEnd.year}",
                style = MaterialTheme.typography.labelMedium, maxLines = 1
            )
            IconButton(
                onClick = {
                    customRange?.let { (a, b) ->
                        val len = b.toEpochDay() - a.toEpochDay() + 1
                        customRange = a.plusDays(len) to b.plusDays(len)
                    } ?: run {
                        val next = shiftBuckets(lastBucketStart, bucket, bucketSpan)
                        // soft guard rail: don't let the window run more than two years past the current bucket
                        if (!next.isAfter(shiftBuckets(alignBucketStart(today, bucket), bucket, 24))) {
                            lastBucketStart = next
                        }
                    }
                },
                modifier = Modifier.size(32.dp)
            ) {
                Text("▶", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }

        if (showRangePicker) {
            AppRangePickerDialog(
                startDate = rangeStart.toString(),
                endDate   = rangeEnd.toString(),
                onDismiss = { showRangePicker = false },
                onConfirm = { a, b ->
                    val pa = LocalDate.parse(a)
                    val pb = LocalDate.parse(b)
                    customRange = minOf(pa, pb) to maxOf(pa, pb)
                    showRangePicker = false
                }
            )
        }

        // filters row — dropdowns and the status-scope group each get their own scrollable
        // row instead of sharing one with a weight-spacer, which squeezes whichever comes last.
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatsFilterDropdown(s.statsFilterMaxGuests, maxGuestsOptions, maxGuestsFilter, s::statsMaxGuestsLabel) { maxGuestsFilter = it }
            StatsSingleRoomDropdown(s.statsFilterRoom, allRoomsSorted, singleRoomFilter) { singleRoomFilter = it }
            StatsFilterDropdown(s.statsFilterSource, sourceOptions, sourceFilter, { it }) { sourceFilter = it }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(StatusScope.AllActive to s.statsScopeActive, StatusScope.ConfirmedPlus to s.statsScopeConfirmed,
                       StatusScope.Completed to s.statsScopeCompleted).forEach { (scope, label) ->
                    val sel = statusScope == scope
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable { statusScope = scope }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (periods.any { it.isProvisional }) {
            Text(s.statsProvisionalNote, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary)
        }

        // comparison toggle
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(s.statsCompareLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                listOf(CompareMode.PreviousPeriod to s.statsComparePrevious,
                       CompareMode.SameLastYear to s.statsCompareLastYear).forEach { (mode, label) ->
                    val sel = compareMode == mode
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable { compareMode = mode }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        KpiTilesRow(kpis, periodKpis, comparisonKpis)

        Spacer(Modifier.height(4.dp))

        Text(s.statsForwardTitle, style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ForwardCycleCard(fwdLabel, forwardKpis, forwardLastYear, forwardPickup)

        Spacer(Modifier.height(4.dp))

        if (hasCreatedAt && leadTime.hasData) {
            Text(s.statsLeadTime, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(s.statsLeadTimeSummary(leadTime.medianDays, leadTime.avgDays),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
            Spacer(Modifier.height(4.dp))
            BreakdownBars(leadTime.buckets) { "${it.roundToInt()}" }
            Spacer(Modifier.height(4.dp))
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(s.statsTrends, style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                StatsExportCsvButton(periodKpis)
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                    TrendMetric.entries.forEach { metric ->
                        val sel = trendMetric == metric
                        Box(
                            Modifier.clip(RoundedCornerShape(6.dp))
                                .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                                .clickable { trendMetric = metric }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(metric.label(s), style = MaterialTheme.typography.labelSmall,
                                color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
        }
        TrendLineChart(periodKpis, trendMetric)

        Spacer(Modifier.height(4.dp))

        Text(s.statsNightsTable, style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        NightsTable(rooms = filteredRooms, periods = periods, reservations = active)
        Spacer(Modifier.height(6.dp))
        ViridisLegend()

        Spacer(Modifier.height(4.dp))

        if (revenueByCapacity.isNotEmpty()) {
            Text(s.statsRevenueByCapacity, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BreakdownBars(revenueByCapacity) { "${"%.0f".format(it)} PLN" }
            Spacer(Modifier.height(4.dp))
        }

        if (revenueByRoom.isNotEmpty()) {
            Text(s.statsRevenueByRoom, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BreakdownBars(revenueByRoom) { "${"%.0f".format(it)} PLN" }
            Spacer(Modifier.height(4.dp))
        }

        if (roomFit.isNotEmpty()) {
            Text(s.statsRoomFitTitle, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(s.statsRoomFitHint, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
            Spacer(Modifier.height(4.dp))
            RoomFitList(roomFit)
            Spacer(Modifier.height(4.dp))
        }

        if (revenueBySource.isNotEmpty()) {
            Text(s.statsRevenueBySource, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BreakdownBars(revenueBySource) { "${"%.0f".format(it)} PLN" }
            Spacer(Modifier.height(4.dp))
        }

        if (sourceCountBreakdown.isNotEmpty()) {
            Text(s.statsBySource, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BreakdownBars(sourceCountBreakdown.map { it.first to it.second.toDouble() }) { "${it.roundToInt()}" }
            Spacer(Modifier.height(4.dp))
        }

        if (repeatGuests.hasData) {
            Text(s.statsRepeatGuests, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(s.statsRepeatSummary(repeatGuests.arrivalsPct, repeatGuests.revenuePct),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
            Spacer(Modifier.height(4.dp))
            BreakdownBars(
                listOf(
                    s.statsRepeatLabel    to repeatGuests.repeatArrivals.toDouble(),
                    s.statsFirstTimeLabel to (repeatGuests.totalArrivals - repeatGuests.repeatArrivals).toDouble()
                )
            ) { "${it.roundToInt()}" }
            Spacer(Modifier.height(4.dp))
        }

        if (nationalityMix.isNotEmpty() && guestsById.isNotEmpty()) {
            Text(s.statsNationalityMix, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BreakdownBars(nationalityMix.map { it.first to it.second.toDouble() }) { "${it.roundToInt()}" }
            Spacer(Modifier.height(4.dp))
        }

        if (dailyOccupancy.isNotEmpty()) {
            Text(s.statsCalendarHeatmap, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OccupancyCalendarHeatmap(dailyOccupancy)
            Spacer(Modifier.height(6.dp))
            ViridisLegend()
            Spacer(Modifier.height(4.dp))
        }

        if (channelSummaries.isNotEmpty()) {
            Text(s.statsChannelPayouts, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChannelPayoutTable(channelSummaries)
            Spacer(Modifier.height(4.dp))
        }

        if (weekdayStats.isNotEmpty()) {
            Text(s.statsWeekdayBreakdown, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            WeekdayBreakdownBars(weekdayStats)
            Spacer(Modifier.height(4.dp))
        }

        if (blockLoss.hasData) {
            Text(s.statsBlockedNights, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                s.statsBlockedSummary(
                    blockLoss.totalNights, blockLoss.capacityPct,
                    "${"%.0f".format(blockLoss.revenueEquivalent)} PLN"
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
            Spacer(Modifier.height(4.dp))
            BreakdownBars(blockLoss.nightsByReason.map { it.first to it.second.toDouble() }) { "${it.roundToInt()}" }
            Spacer(Modifier.height(4.dp))
        }

        // histogram controls — title on its own line, controls in a horizontally scrollable
        // row below, so narrow screens scroll instead of squeezing button labels onto 3 lines.
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(s.statsHistogram, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                    listOf(HistGroup.All to s.statsGroupAll, HistGroup.ByType to s.statsGroupByType,
                           HistGroup.OneRoom to s.statsGroupOneRoom).forEach { (grp, label) ->
                        val sel = histGroup == grp
                        Box(
                            Modifier.clip(RoundedCornerShape(6.dp))
                                .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                                .clickable { histGroup = grp }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                color = if (sel) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (histGroup == HistGroup.OneRoom) {
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(
                            onClick        = { expanded = true },
                            modifier       = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp)
                        ) {
                            Text(selectedRoom?.let { s.roomShort(it.number) } ?: s.selectRoomHint,
                                style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            filteredRooms.forEach { room ->
                                DropdownMenuItem(
                                    text    = { Text("${s.roomShort(room.number)} (${room.typeName})") },
                                    onClick = { selectedRoom = room; expanded = false }
                                )
                            }
                        }
                    }
                }
            }
        }

        NightsHistogram(
            reservations = active,
            rooms        = filteredRooms,
            spanStart    = rangeStart,
            spanEndExclusive = rangeEndExclusive,
            group        = histGroup,
            selectedRoom = if (histGroup == HistGroup.OneRoom) selectedRoom else null
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun HealthBanner(alerts: List<String>) {
    if (alerts.isEmpty()) return
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        alerts.forEach { msg ->
            Text(
                "⚠ $msg",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
private fun <T> StatsFilterDropdown(
    label: String,
    options: List<T>,
    selected: Set<T>,
    optionLabel: (T) -> String,
    onChange: (Set<T>) -> Unit
) {
    val s = LocalStrings.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick        = { expanded = true },
            modifier       = Modifier.height(32.dp),
            contentPadding = PaddingValues(horizontal = 10.dp)
        ) {
            Text(if (selected.isEmpty()) label else "$label (${selected.size})",
                style = MaterialTheme.typography.labelSmall)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { opt ->
                val checked = opt in selected
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Text(optionLabel(opt), style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    onClick = { onChange(if (checked) selected - opt else selected + opt) }
                )
            }
            if (selected.isNotEmpty()) {
                HorizontalDivider()
                DropdownMenuItem(
                    text    = { Text(s.statsClearFilter, style = MaterialTheme.typography.labelSmall) },
                    onClick = { onChange(emptySet()) }
                )
            }
        }
    }
}

@Composable
private fun StatsSingleRoomDropdown(
    label: String,
    rooms: List<RoomDto>,
    selected: RoomDto?,
    onChange: (RoomDto?) -> Unit
) {
    val s = LocalStrings.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick        = { expanded = true },
            modifier       = Modifier.height(32.dp),
            contentPadding = PaddingValues(horizontal = 10.dp)
        ) {
            Text(selected?.let { "$label: ${s.roomShort(it.number)}" } ?: label,
                style = MaterialTheme.typography.labelSmall)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            rooms.forEach { room ->
                DropdownMenuItem(
                    text    = { Text("${s.roomShort(room.number)} (${room.typeName})", style = MaterialTheme.typography.labelSmall) },
                    onClick = { onChange(room); expanded = false }
                )
            }
            if (selected != null) {
                HorizontalDivider()
                DropdownMenuItem(
                    text    = { Text(s.statsClearFilter, style = MaterialTheme.typography.labelSmall) },
                    onClick = { onChange(null); expanded = false }
                )
            }
        }
    }
}

private data class StatsKpis(
    val occupancyRate: Double,
    val revenue: Double,
    val adr: Double,
    val revPar: Double,
    val avgStayNights: Double,
    val cancelRate: Double
)

private data class PeriodKpi(val period: StatPeriod, val kpis: StatsKpis)

private fun computeKpisForWindow(
    all: List<ReservationDto>,
    active: List<ReservationDto>,
    rooms: List<RoomDto>,
    spanStart: LocalDate,
    spanEnd: LocalDate
): StatsKpis {
    if (rooms.isEmpty() || !spanStart.isBefore(spanEnd)) {
        return StatsKpis(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
    }
    val spanDays  = (spanEnd.toEpochDay() - spanStart.toEpochDay()).coerceAtLeast(1)

    var nightsInSpan = 0L
    var revenue = 0.0
    var checkInsInSpan = 0
    var nightsSumForCheckIns = 0L

    active.forEach { res ->
        val ci = LocalDate.parse(res.checkInDate)
        val co = LocalDate.parse(res.checkOutDate)
        val totalNights = (co.toEpochDay() - ci.toEpochDay()).coerceAtLeast(1)
        val (overlapNights, overlapRevenue) = overlapNightsAndRevenue(res, spanStart, spanEnd)
        if (overlapNights > 0) {
            nightsInSpan += overlapNights
            revenue += overlapRevenue
        }
        if (!ci.isBefore(spanStart) && ci.isBefore(spanEnd)) {
            checkInsInSpan += 1
            nightsSumForCheckIns += totalNights
        }
    }

    val availableRoomNights = rooms.size.toLong() * spanDays
    val occupancyRate = if (availableRoomNights > 0) nightsInSpan.toDouble() / availableRoomNights else 0.0
    val adr    = if (nightsInSpan > 0) revenue / nightsInSpan else 0.0
    val revPar = if (availableRoomNights > 0) revenue / availableRoomNights else 0.0
    val avgStay = if (checkInsInSpan > 0) nightsSumForCheckIns.toDouble() / checkInsInSpan else 0.0

    val allCheckInsInSpan = all.count {
        val ci = LocalDate.parse(it.checkInDate)
        !ci.isBefore(spanStart) && ci.isBefore(spanEnd)
    }
    val cancelledInSpan = all.count {
        it.status in setOf("cancelled", "no_show") &&
            LocalDate.parse(it.checkInDate).let { ci -> !ci.isBefore(spanStart) && ci.isBefore(spanEnd) }
    }
    val cancelRate = if (allCheckInsInSpan > 0) cancelledInSpan.toDouble() / allCheckInsInSpan else 0.0

    return StatsKpis(occupancyRate, revenue, adr, revPar, avgStay, cancelRate)
}

private data class WeekdayStat(val dow: DayOfWeek, val occupancyRate: Double, val adr: Double)

private fun computeWeekdayBreakdown(
    active: List<ReservationDto>,
    rooms: List<RoomDto>,
    spanStart: LocalDate,
    spanEndExclusive: LocalDate
): List<WeekdayStat> {
    if (rooms.isEmpty() || !spanStart.isBefore(spanEndExclusive)) return emptyList()

    val nightsByDow  = LongArray(7)
    val revenueByDow = DoubleArray(7)
    val occByDow     = LongArray(7)

    var d = spanStart
    while (d.isBefore(spanEndExclusive)) {
        occByDow[d.dayOfWeek.value - 1]++
        d = d.plusDays(1)
    }

    active.forEach { res ->
        val ci = LocalDate.parse(res.checkInDate)
        val co = LocalDate.parse(res.checkOutDate)
        val totalNights = (co.toEpochDay() - ci.toEpochDay()).coerceAtLeast(1)
        val perNight = (res.totalAmount ?: 0.0) / totalNights
        var night = maxOf(ci, spanStart)
        val end = minOf(co, spanEndExclusive)
        while (night.isBefore(end)) {
            val idx = night.dayOfWeek.value - 1
            nightsByDow[idx]++
            revenueByDow[idx] += perNight
            night = night.plusDays(1)
        }
    }

    return DayOfWeek.values().map { dow ->
        val idx = dow.value - 1
        val available = rooms.size.toLong() * occByDow[idx]
        val occRate = if (available > 0) nightsByDow[idx].toDouble() / available else 0.0
        val adr     = if (nightsByDow[idx] > 0) revenueByDow[idx] / nightsByDow[idx] else 0.0
        WeekdayStat(dow, occRate, adr)
    }
}

/** Per-day occupancy fraction (nights occupied / rooms.size) across [spanStart, spanEndExclusive). */
private fun computeDailyOccupancy(
    active: List<ReservationDto>,
    rooms: List<RoomDto>,
    spanStart: LocalDate,
    spanEndExclusive: LocalDate
): List<Pair<LocalDate, Double>> {
    val days = (spanEndExclusive.toEpochDay() - spanStart.toEpochDay()).toInt()
    if (rooms.isEmpty() || days <= 0) return emptyList()

    val counts = IntArray(days)
    active.forEach { res ->
        val ci = LocalDate.parse(res.checkInDate)
        val co = LocalDate.parse(res.checkOutDate)
        var night = maxOf(ci, spanStart)
        val end = minOf(co, spanEndExclusive)
        while (night.isBefore(end)) {
            counts[(night.toEpochDay() - spanStart.toEpochDay()).toInt()]++
            night = night.plusDays(1)
        }
    }
    return (0 until days).map { i -> spanStart.plusDays(i.toLong()) to (counts[i].toDouble() / rooms.size) }
}

/** Label for a single calendar bucket starting on [start] — same scheme as [buildPeriods]. */
private fun bucketLabel(start: LocalDate, bucket: StatBucket, locale: java.util.Locale): String = when (bucket) {
    StatBucket.Week    -> "${start.dayOfMonth} ${start.month.getDisplayName(TextStyle.SHORT, locale)}"
    StatBucket.Month   -> "${start.month.getDisplayName(TextStyle.SHORT, locale)} ${start.year}"
    StatBucket.Quarter -> "Q${(start.monthValue - 1) / 3 + 1} ${start.year}"
}

// ─── Repeat guests ────────────────────────────────────────────────────────────

private data class RepeatGuestStats(
    val repeatArrivals: Int, val totalArrivals: Int,
    val repeatRevenue: Double, val totalRevenue: Double
) {
    val hasData get() = totalArrivals > 0
    val arrivalsPct get() = if (totalArrivals > 0) repeatArrivals * 100 / totalArrivals else 0
    val revenuePct  get() = if (totalRevenue > 0.0) (repeatRevenue * 100 / totalRevenue).roundToInt() else 0
}

/**
 * A window arrival counts as "returning" when that guest has an earlier (strictly-before)
 * non-cancelled stay anywhere in [allHistory] — so it survives date edits and filter changes.
 */
private fun computeRepeatGuests(
    windowArrivals: List<ReservationDto>,
    allHistory: List<ReservationDto>,
    spanStart: LocalDate, spanEndExclusive: LocalDate
): RepeatGuestStats {
    val firstStayByGuest = HashMap<Int, LocalDate>()
    allHistory.forEach { r ->
        if (r.status == "cancelled" || r.status == "no_show") return@forEach
        val ci = LocalDate.parse(r.checkInDate)
        val cur = firstStayByGuest[r.guestId]
        if (cur == null || ci.isBefore(cur)) firstStayByGuest[r.guestId] = ci
    }
    var ra = 0; var ta = 0; var rr = 0.0; var tr = 0.0
    windowArrivals.forEach { r ->
        val ci = LocalDate.parse(r.checkInDate)
        if (ci.isBefore(spanStart) || !ci.isBefore(spanEndExclusive)) return@forEach
        val rev = r.totalAmount ?: 0.0
        ta++; tr += rev
        val first = firstStayByGuest[r.guestId]
        if (first != null && first.isBefore(ci)) { ra++; rr += rev }
    }
    return RepeatGuestStats(ra, ta, rr, tr)
}

// ─── Guest nationality mix ────────────────────────────────────────────────────

private fun computeNationalityMix(
    windowArrivals: List<ReservationDto>,
    guestsById: Map<Int, GuestDto>,
    spanStart: LocalDate, spanEndExclusive: LocalDate,
    unknownLabel: String
): List<Pair<String, Int>> {
    val acc = HashMap<String, Int>()
    windowArrivals.forEach { r ->
        val ci = LocalDate.parse(r.checkInDate)
        if (ci.isBefore(spanStart) || !ci.isBefore(spanEndExclusive)) return@forEach
        val g = guestsById[r.guestId]
        val key = g?.nationality?.takeIf { it.isNotBlank() }
            ?: g?.countryCode?.takeIf { it.isNotBlank() }
            ?: unknownLabel
        acc[key] = (acc[key] ?: 0) + 1
    }
    return acc.toList().sortedByDescending { it.second }.take(10)
}

// ─── Lost nights from room blocks ─────────────────────────────────────────────

private data class BlockLossStats(
    val nightsByReason: List<Pair<String, Long>>,
    val totalNights: Long,
    val availableNights: Long,
    val revenueEquivalent: Double
) {
    val hasData get() = totalNights > 0
    val capacityPct get() = if (availableNights > 0) (totalNights * 100 / availableNights).toInt() else 0
}

private fun computeBlockLoss(
    blocks: List<RoomBlockDto>,
    roomIds: Set<Int>,
    roomCount: Int,
    spanStart: LocalDate, spanEndExclusive: LocalDate,
    adr: Double,
    noReasonLabel: String
): BlockLossStats {
    val spanDays = (spanEndExclusive.toEpochDay() - spanStart.toEpochDay()).coerceAtLeast(0)
    val acc = HashMap<String, Long>()
    var total = 0L
    blocks.forEach { b ->
        if (b.roomId !in roomIds) return@forEach
        val f = LocalDate.parse(b.fromDate)
        val t = LocalDate.parse(b.toDate) // half-open [from, to), same as reservations
        val nights = (minOf(t, spanEndExclusive).toEpochDay() - maxOf(f, spanStart).toEpochDay()).coerceAtLeast(0)
        if (nights <= 0) return@forEach
        val key = b.reason?.takeIf { it.isNotBlank() } ?: noReasonLabel
        acc[key] = (acc[key] ?: 0) + nights
        total += nights
    }
    return BlockLossStats(
        acc.toList().sortedByDescending { it.second },
        total,
        roomCount.toLong() * spanDays,
        total * adr
    )
}

// ─── Booking lead time (needs createdAt) ──────────────────────────────────────

private data class LeadTimeStats(
    val medianDays: Int, val avgDays: Int,
    val buckets: List<Pair<String, Double>>,
    val sampleSize: Int
) {
    val hasData get() = sampleSize > 0
}

/** [bucketLabels] must have 5 entries: same-day, 1–7, 8–30, 31–90, 90+. */
private fun computeLeadTime(
    windowArrivals: List<ReservationDto>,
    spanStart: LocalDate, spanEndExclusive: LocalDate,
    bucketLabels: List<String>
): LeadTimeStats {
    val leads = ArrayList<Long>()
    windowArrivals.forEach { r ->
        val created = r.createdAt?.takeIf { it.length >= 10 }
            ?.let { runCatching { LocalDate.parse(it.substring(0, 10)) }.getOrNull() } ?: return@forEach
        val ci = LocalDate.parse(r.checkInDate)
        if (ci.isBefore(spanStart) || !ci.isBefore(spanEndExclusive)) return@forEach
        val d = ci.toEpochDay() - created.toEpochDay()
        if (d >= 0) leads.add(d)
    }
    if (leads.isEmpty()) return LeadTimeStats(0, 0, emptyList(), 0)
    val sorted = leads.sorted()
    val median = sorted[sorted.size / 2].toInt()
    val avg = (leads.sum().toDouble() / leads.size).roundToInt()
    val b = LongArray(5)
    leads.forEach { d ->
        b[when {
            d <= 0L  -> 0
            d <= 7L  -> 1
            d <= 30L -> 2
            d <= 90L -> 3
            else     -> 4
        }]++
    }
    return LeadTimeStats(median, avg, bucketLabels.mapIndexed { i, l -> l to b[i].toDouble() }, leads.size)
}

// Viridis — the perceptually-uniform, colorblind-safe sequential colormap developed for
// matplotlib (Smith & van der Walt) and now the standard "magnitude" ramp across scientific
// visualization. Unlike a rainbow/jet scale it has monotonically increasing perceived
// lightness low→high, so intensity reads correctly even in grayscale or under CVD.
private val VIRIDIS_STOPS = listOf(
    Color(0xFF440154), Color(0xFF482878), Color(0xFF3E4A89), Color(0xFF31688E),
    Color(0xFF26828E), Color(0xFF1F9E89), Color(0xFF35B779), Color(0xFF6DCD59),
    Color(0xFFB4DE2C), Color(0xFFFDE725)
)

private fun viridis(frac: Float): Color {
    val f = frac.coerceIn(0f, 1f)
    val segments = VIRIDIS_STOPS.size - 1
    val pos = f * segments
    val i = pos.toInt().coerceIn(0, segments - 1)
    val t = pos - i
    return androidx.compose.ui.graphics.lerp(VIRIDIS_STOPS[i], VIRIDIS_STOPS[i + 1], t)
}

/** WCAG relative luminance, used to pick a readable black/white label over a viridis cell. */
private fun relativeLuminance(c: Color): Double {
    fun lin(v: Float): Double {
        val x = v.toDouble()
        return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
}

private fun textOn(bg: Color): Color = if (relativeLuminance(bg) > 0.42) Color.Black else Color.White

@Composable
private fun ViridisLegend() {
    val s = LocalStrings.current
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(s.statsGradientLegendLow, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(
            Modifier.weight(1f).height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Brush.horizontalGradient(VIRIDIS_STOPS))
        )
        Text(s.statsGradientLegendHigh, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun OccupancyCalendarHeatmap(daily: List<Pair<LocalDate, Double>>) {
    if (daily.isEmpty()) return
    val s    = LocalStrings.current
    val cell = 14.dp
    val gap  = 3.dp

    val firstDow: Int = daily.first().first.dayOfWeek.value // 1=Mon..7=Sun
    val padded: List<Pair<LocalDate, Double>?> = List(firstDow - 1) { null } + daily
    val weeks = padded.chunked(7)

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            DayOfWeek.values().forEach { dow ->
                // Row height stays locked to the cell grid for alignment; the label is allowed
                // to render at its natural height (unbounded) so ascenders/descenders and the
                // "Ś" diacritic aren't sliced off by the 14dp row.
                Box(Modifier.height(cell).width(26.dp), contentAlignment = Alignment.CenterStart) {
                    Text(s.dowLabels.getOrElse(dow.ordinal) { "" },
                        modifier = Modifier.wrapContentHeight(unbounded = true),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, softWrap = false)
                }
            }
        }
        val heatmapHScroll = rememberScrollState()
        Box(Modifier.weight(1f)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(heatmapHScroll).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            weeks.forEach { week ->
                Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                    week.forEach { entry ->
                        if (entry == null) {
                            Spacer(Modifier.size(cell))
                        } else {
                            val (date, occ) = entry
                            val frac = occ.toFloat().coerceIn(0f, 1f)
                            AppTooltipArea(
                                tooltip = {
                                    Surface(
                                        shape           = RoundedCornerShape(6.dp),
                                        shadowElevation = 8.dp,
                                        color           = MaterialTheme.colorScheme.inverseSurface
                                    ) {
                                        Text(
                                            "$date — ${(occ * 100).roundToInt()}%",
                                            style    = MaterialTheme.typography.bodySmall,
                                            color    = MaterialTheme.colorScheme.inverseOnSurface,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            ) {
                                Box(
                                    Modifier.size(cell).clip(RoundedCornerShape(3.dp))
                                        .background(
                                            if (occ <= 0.0) MaterialTheme.colorScheme.outline.copy(alpha = 0.12f)
                                            else viridis(frac)
                                        )
                                )
                            }
                        }
                    }
                    repeat(7 - week.size) { Spacer(Modifier.size(cell)) }
                }
            }
        }
        AppHorizontalScrollbar(
            state    = heatmapHScroll,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
        )
        }
    }
}

@Composable
private fun KpiSparkline(points: List<Pair<Double, Boolean>>, color: Color, modifier: Modifier = Modifier) {
    if (points.size < 2) return
    val maxV = points.maxOf { it.first }
    val minV = points.minOf { it.first }
    val range = (maxV - minV).let { if (it <= 0.0) 1.0 else it }
    Canvas(modifier) {
        val stepX = size.width / (points.size - 1)
        val xy = points.mapIndexed { i, (v, prov) ->
            Triple(i * stepX, size.height - ((v - minV) / range * size.height).toFloat(), prov)
        }
        val fillPath = Path().apply {
            moveTo(xy.first().first, size.height)
            xy.forEach { (x, y, _) -> lineTo(x, y) }
            lineTo(xy.last().first, size.height)
            close()
        }
        drawPath(fillPath, brush = Brush.verticalGradient(listOf(color.copy(alpha = 0.28f), color.copy(alpha = 0f))))
        for (i in 0 until xy.size - 1) {
            val (x0, y0, prov0) = xy[i]
            val (x1, y1, prov1) = xy[i + 1]
            val provisional = prov0 || prov1
            drawLine(
                color       = if (provisional) color.copy(alpha = 0.5f) else color,
                start       = Offset(x0, y0),
                end         = Offset(x1, y1),
                strokeWidth = 2.5.dp.toPx(),
                cap         = StrokeCap.Round,
                pathEffect  = if (provisional) PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) else null
            )
        }
        xy.forEach { (x, y, prov) ->
            drawCircle(
                color  = if (prov) color.copy(alpha = 0.5f) else color,
                radius = 2.dp.toPx(),
                center = Offset(x, y)
            )
        }
    }
}

@Composable
private fun KpiTilesRow(kpis: StatsKpis, periodKpis: List<PeriodKpi>, comparisonKpis: StatsKpis?) {
    val s = LocalStrings.current
    data class Tile(
        val label: String,
        val desc: String,
        val value: String,
        val current: Double,
        val previous: Double?,
        val trend: List<Pair<Double, Boolean>>,
        val higherIsBetter: Boolean
    )

    val tiles = listOf(
        Tile(s.statsKpiOccupancy, s.statsKpiOccupancyDesc, "${(kpis.occupancyRate * 100).roundToInt()}%", kpis.occupancyRate,
            comparisonKpis?.occupancyRate, periodKpis.map { it.kpis.occupancyRate to it.period.isProvisional }, true),
        Tile(s.statsKpiRevenue, s.statsKpiRevenueDesc, "${"%.0f".format(kpis.revenue)} PLN", kpis.revenue,
            comparisonKpis?.revenue, periodKpis.map { it.kpis.revenue to it.period.isProvisional }, true),
        Tile(s.statsKpiAdr, s.statsKpiAdrDesc, "${"%.0f".format(kpis.adr)} PLN", kpis.adr,
            comparisonKpis?.adr, periodKpis.map { it.kpis.adr to it.period.isProvisional }, true),
        Tile(s.statsKpiRevpar, s.statsKpiRevparDesc, "${"%.0f".format(kpis.revPar)} PLN", kpis.revPar,
            comparisonKpis?.revPar, periodKpis.map { it.kpis.revPar to it.period.isProvisional }, true),
        Tile(s.statsKpiAvgStay, s.statsKpiAvgStayDesc, "%.1f".format(kpis.avgStayNights), kpis.avgStayNights,
            comparisonKpis?.avgStayNights, periodKpis.map { it.kpis.avgStayNights to it.period.isProvisional }, true),
        Tile(s.statsKpiCancelRate, s.statsKpiCancelRateDesc, "${(kpis.cancelRate * 100).roundToInt()}%", kpis.cancelRate,
            comparisonKpis?.cancelRate, periodKpis.map { it.kpis.cancelRate to it.period.isProvisional }, false)
    )

    val kpiHScroll = rememberScrollState()
    Box(Modifier.fillMaxWidth()) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(kpiHScroll).padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        tiles.forEach { tile ->
            AppTooltipArea(
                tooltip = {
                    Surface(
                        shape           = RoundedCornerShape(6.dp),
                        shadowElevation = 8.dp,
                        color           = MaterialTheme.colorScheme.inverseSurface
                    ) {
                        Text(
                            tile.desc,
                            style    = MaterialTheme.typography.bodySmall,
                            color    = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            ) {
            Column(
                // Min-only width: this tile sits in a horizontalScroll Row, which hands children an
                // infinite max-width constraint. A plain fillMaxWidth() on the sparkline below would
                // try to fill that infinity and collapse to ~0, so it gets its own fixed width instead
                // — that lets the tile itself grow past 150dp (e.g. at a larger font scale, or a long
                // currency value) rather than clipping its text.
                Modifier.widthIn(min = 150.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(tile.label, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(tile.value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        maxLines = 1)
                    val prev = tile.previous
                    if (prev != null) {
                        if (prev != 0.0) {
                            val delta = (tile.current - prev) / prev
                            val up   = delta >= 0
                            val good = if (tile.higherIsBetter) up else !up
                            Text(
                                (if (up) "▲" else "▼") + " ${(kotlin.math.abs(delta) * 100).roundToInt()}%",
                                style    = MaterialTheme.typography.labelSmall,
                                color    = if (good) Color(0xFF2E7D32) else Color(0xFFC62828),
                                maxLines = 1
                            )
                        } else if (tile.current != 0.0) {
                            Text(s.statsKpiNew, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
                if (tile.trend.size >= 2) {
                    KpiSparkline(
                        tile.trend, MaterialTheme.colorScheme.primary,
                        Modifier.width(122.dp).height(40.dp).padding(top = 4.dp)
                    )
                }
            }
            }
        }
    }
    AppHorizontalScrollbar(
        state    = kpiHScroll,
        modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
    )
    }
}

private enum class TrendMetric { Occupancy, Revenue, Adr, RevPar, AvgStay, CancelRate }

private fun TrendMetric.extract(k: StatsKpis): Double = when (this) {
    TrendMetric.Occupancy  -> k.occupancyRate
    TrendMetric.Revenue    -> k.revenue
    TrendMetric.Adr        -> k.adr
    TrendMetric.RevPar     -> k.revPar
    TrendMetric.AvgStay    -> k.avgStayNights
    TrendMetric.CancelRate -> k.cancelRate
}

private fun TrendMetric.format(v: Double): String = when (this) {
    TrendMetric.Occupancy, TrendMetric.CancelRate            -> "${(v * 100).roundToInt()}%"
    TrendMetric.Revenue, TrendMetric.Adr, TrendMetric.RevPar -> "${"%.0f".format(v)} PLN"
    TrendMetric.AvgStay                                      -> "%.1f".format(v)
}

private fun TrendMetric.label(s: AppStrings): String = when (this) {
    TrendMetric.Occupancy  -> s.statsKpiOccupancy
    TrendMetric.Revenue    -> s.statsKpiRevenue
    TrendMetric.Adr        -> s.statsKpiAdr
    TrendMetric.RevPar     -> s.statsKpiRevpar
    TrendMetric.AvgStay    -> s.statsKpiAvgStay
    TrendMetric.CancelRate -> s.statsKpiCancelRate
}

@Composable
private fun TrendLineChart(periodKpis: List<PeriodKpi>, metric: TrendMetric) {
    val s = LocalStrings.current
    if (periodKpis.size < 2) {
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant).padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(s.statsNoData, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    val values = periodKpis.map { metric.extract(it.kpis) }
    val maxV   = values.max()
    val minV   = minOf(0.0, values.min())
    val range  = (maxV - minV).let { if (it <= 0.0) 1.0 else it }

    val primary          = MaterialTheme.colorScheme.primary
    val gridColor        = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f)
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant

    val pointW = 64.dp
    val chartH = 160.dp

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(12.dp)
    ) {
        Column(Modifier.width(56.dp).height(chartH), verticalArrangement = Arrangement.SpaceBetween) {
            Text(metric.format(maxV), style = MaterialTheme.typography.labelSmall, color = onSurfaceVariant, maxLines = 1)
            Text(metric.format(minV), style = MaterialTheme.typography.labelSmall, color = onSurfaceVariant, maxLines = 1)
        }
        val chartHScroll = rememberScrollState()
        Box(Modifier.weight(1f)) {
        Column(Modifier.horizontalScroll(chartHScroll).padding(bottom = 8.dp)) {
            Canvas(Modifier.width(pointW * periodKpis.size).height(chartH)) {
                val gridN = 3
                for (i in 0..gridN) {
                    val y = size.height * i / gridN
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
                }
                val stepX = size.width / (periodKpis.size - 1).coerceAtLeast(1)
                val points = periodKpis.mapIndexed { i, pk ->
                    val v = metric.extract(pk.kpis)
                    val x = i * stepX
                    val y = size.height - ((v - minV) / range * size.height).toFloat()
                    Triple(x, y, pk.period.isProvisional)
                }
                val fillPath = Path().apply {
                    moveTo(points.first().first, size.height)
                    points.forEach { (x, y, _) -> lineTo(x, y) }
                    lineTo(points.last().first, size.height)
                    close()
                }
                drawPath(fillPath, brush = Brush.verticalGradient(listOf(primary.copy(alpha = 0.25f), primary.copy(alpha = 0f))))
                for (i in 0 until points.size - 1) {
                    val (x0, y0, prov0) = points[i]
                    val (x1, y1, prov1) = points[i + 1]
                    val provisional = prov0 || prov1
                    drawLine(
                        color       = if (provisional) primary.copy(alpha = 0.5f) else primary,
                        start       = Offset(x0, y0),
                        end         = Offset(x1, y1),
                        strokeWidth = 3.dp.toPx(),
                        cap         = StrokeCap.Round,
                        pathEffect  = if (provisional) PathEffect.dashPathEffect(floatArrayOf(6f, 6f)) else null
                    )
                }
                points.forEach { (x, y, prov) ->
                    drawCircle(
                        color  = if (prov) primary.copy(alpha = 0.6f) else primary,
                        radius = 3.dp.toPx(),
                        center = Offset(x, y)
                    )
                }
            }
            Row(Modifier.width(pointW * periodKpis.size)) {
                periodKpis.forEach { pk ->
                    Box(Modifier.width(pointW), contentAlignment = Alignment.Center) {
                        Text(pk.period.label, style = MaterialTheme.typography.labelSmall,
                            color = onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        AppHorizontalScrollbar(
            state    = chartHScroll,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
        )
        }
    }
}

@Composable
private fun StatsExportCsvButton(periodKpis: List<PeriodKpi>) {
    val s          = LocalStrings.current
    val snackbar   = LocalSnackbar.current
    val clipboard  = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope      = rememberCoroutineScope()

    OutlinedButton(
        onClick = {
            val header = "Period,Occupancy%,Revenue,ADR,RevPAR,AvgStayNights,CancelRate%"
            val rows = periodKpis.joinToString("\n") { pk ->
                val k = pk.kpis
                listOf(
                    pk.period.label,
                    "%.1f".format(k.occupancyRate * 100),
                    "%.2f".format(k.revenue),
                    "%.2f".format(k.adr),
                    "%.2f".format(k.revPar),
                    "%.2f".format(k.avgStayNights),
                    "%.1f".format(k.cancelRate * 100)
                ).joinToString(",")
            }
            clipboard.setText(androidx.compose.ui.text.AnnotatedString("$header\n$rows"))
            scope.launch { snackbar.showSnackbar(s.statsCsvCopied) }
        },
        modifier       = Modifier.height(32.dp),
        contentPadding = PaddingValues(horizontal = 10.dp)
    ) {
        Text(s.statsExportCsv, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun BreakdownBars(items: List<Pair<String, Double>>, valueLabel: (Double) -> String) {
    val primary = MaterialTheme.colorScheme.primary
    val total = items.sumOf { it.second }
    if (total <= 0.0) return
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items.forEach { (name, value) ->
            val frac = (value / total).toFloat()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.widthIn(min = 90.dp, max = 120.dp)) {
                    Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                Box(
                    Modifier.weight(1f).height(8.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                ) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth(frac)
                            .clip(RoundedCornerShape(3.dp))
                            .background(primary)
                    )
                }
                Box(Modifier.widthIn(min = 70.dp)) {
                    Text(valueLabel(value), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Money squeezed into a bar label: 340, 6.8k, 13k. */
private fun compactPln(v: Double): String = when {
    v >= 10_000 -> "${(v / 1000).roundToInt()}k"
    v >= 1_000  -> "${"%.1f".format(v / 1000)}k"
    else        -> v.roundToInt().toString()
}

/**
 * One compact card per room: a tiny revenue-by-party-size bar chart, so a big room whose
 * money mostly comes from small groups ([RoomFit.suggestDownsize]) stands out at a glance.
 */
@Composable
private fun RoomFitList(items: List<RoomFit>) {
    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme
    val cardWidth = 132.dp
    val gap = 8.dp
    // Manual wrap instead of FlowRow — the surrounding stats column can hand down an
    // unbounded width, which stops FlowRow wrapping and lets the row crop off-screen.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = if (constraints.hasBoundedWidth)
            ((maxWidth + gap) / (cardWidth + gap)).toInt().coerceAtLeast(1)
        else 4
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            items.chunked(cols).forEach { rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    rowItems.forEach { fit -> RoomFitCard(fit, s, cs, Modifier.width(cardWidth)) }
                }
            }
        }
    }
}

@Composable
private fun RoomFitCard(fit: RoomFit, s: AppStrings, cs: ColorScheme, modifier: Modifier = Modifier) {
    val barMaxHeight = 30f
    // Ordered 1..capacity (built with associateWith over an IntRange).
    val buckets = fit.revenueByPartySize
    val maxRev  = (buckets.values.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
    val barColor = if (fit.suggestDownsize) cs.tertiary else cs.primary

    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(cs.surfaceVariant)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(fit.label, style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            "${"%.0f".format(fit.revenue)} PLN",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
            color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(
            s.statsRoomFitMean("%.1f".format(fit.avgGuests), fit.capacity),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
            color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            buckets.forEach { (party, rev) ->
                val frac = (rev / maxRev).toFloat()
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        if (rev > 0.0) compactPln(rev) else "",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                        color = cs.onSurfaceVariant,
                        maxLines = 1
                    )
                    Box(
                        Modifier.fillMaxWidth().height(barMaxHeight.dp),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height((barMaxHeight * frac).dp.coerceAtLeast(if (rev > 0.0) 2.dp else 0.dp))
                                .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                                .background(if (rev > 0.0) barColor else cs.outline.copy(alpha = 0.12f))
                        )
                    }
                    val highlight = fit.suggestDownsize && party == fit.suggestedCapacity
                    Text(
                        party.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal,
                        color = if (highlight) cs.tertiary else cs.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }

        if (fit.suggestDownsize) {
            Text(
                "→ ${s.statsRoomFitSuggestion(fit.suggestedCapacity)}",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                fontWeight = FontWeight.Medium,
                color = cs.tertiary,
                maxLines = 2
            )
        }
    }
}

@Composable
private fun WeekdayBreakdownBars(stats: List<WeekdayStat>) {
    val s = LocalStrings.current
    val primary = MaterialTheme.colorScheme.primary
    val maxOcc = stats.maxOf { it.occupancyRate }.coerceAtLeast(0.0001)
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        stats.forEach { st ->
            val frac = (st.occupancyRate / maxOcc).toFloat().coerceIn(0f, 1f)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.widthIn(min = 40.dp)) {
                    Text(s.dowLabels.getOrElse(st.dow.ordinal) { "" },
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
                Box(
                    Modifier.weight(1f).height(8.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                ) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth(frac)
                            .clip(RoundedCornerShape(3.dp))
                            .background(primary)
                    )
                }
                Box(Modifier.widthIn(min = 40.dp)) {
                    Text("${(st.occupancyRate * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                Box(Modifier.widthIn(min = 70.dp)) {
                    Text("${"%.0f".format(st.adr)} PLN", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ForwardCycleCard(
    cycleLabel: String,
    fwd: StatsKpis,
    lastYear: StatsKpis?,
    pickup: Int?
) {
    val s  = LocalStrings.current
    val cs = MaterialTheme.colorScheme

    data class M(val label: String, val value: String, val deltaText: String?, val good: Boolean)

    fun ratioDelta(cur: Double, prev: Double): Pair<String, Boolean>? {
        if (lastYear == null || prev <= 0.0) return null
        val d = (cur - prev) / prev
        return ((if (d >= 0) "▲" else "▼") + " ${(kotlin.math.abs(d) * 100).roundToInt()}%") to (d >= 0)
    }
    fun ppDelta(cur: Double, prev: Double): Pair<String, Boolean>? {
        if (lastYear == null) return null
        val d = (cur - prev) * 100
        return ((if (d >= 0) "▲" else "▼") + " ${kotlin.math.abs(d).roundToInt()} pp") to (d >= 0)
    }

    val occD = ppDelta(fwd.occupancyRate, lastYear?.occupancyRate ?: 0.0)
    val revD = ratioDelta(fwd.revenue, lastYear?.revenue ?: 0.0)
    val adrD = ratioDelta(fwd.adr, lastYear?.adr ?: 0.0)
    val metrics = listOf(
        M(s.statsKpiOccupancy, "${(fwd.occupancyRate * 100).roundToInt()}%", occD?.first, occD?.second ?: true),
        M(s.statsKpiRevenue, "${"%.0f".format(fwd.revenue)} PLN", revD?.first, revD?.second ?: true),
        M(s.statsKpiAdr, "${"%.0f".format(fwd.adr)} PLN", adrD?.first, adrD?.second ?: true)
    )

    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(cs.surfaceVariant).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(s.statsForwardSubtitle(cycleLabel), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        if (fwd.revenue <= 0.0 && fwd.occupancyRate <= 0.0) {
            Text(s.statsForwardNoData, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        } else {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                metrics.forEach { m ->
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(m.label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
                        Text(m.value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (m.deltaText != null) {
                            Text(m.deltaText, style = MaterialTheme.typography.labelSmall,
                                color = if (m.good) Color(0xFF2E7D32) else Color(0xFFC62828), maxLines = 1)
                        }
                    }
                }
            }
            if (pickup != null) {
                Text(s.statsForwardPickup(pickup, FORWARD_PICKUP_DAYS),
                    style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            if (lastYear != null) {
                Text(s.statsForwardVsLastYear,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = cs.onSurfaceVariant.copy(alpha = 0.7f))
            }
        }
    }
}

@Composable
private fun ChannelPayoutTable(summaries: List<PayoutMonthSummary>) {
    val s = LocalStrings.current
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(s.statsPayoutMonth, style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.7f), maxLines = 1)
            Text(s.statsPayoutBooked, style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
            Text(s.statsPayoutReceived, style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
            Text(s.statsPayoutCommission, style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
            Text(s.statsPayoutRate, style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.7f), textAlign = TextAlign.End)
        }
        HorizontalDivider()
        summaries.forEach { sm ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(s.monthYearLabel(sm.month.monthValue, sm.month.year),
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1.7f),
                    maxLines = 1)
                Text("${"%.0f".format(sm.booked)} ${sm.currency}", style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.weight(1f), textAlign = TextAlign.End)
                Text(sm.received?.let { "${"%.0f".format(it)} ${sm.currency}" } ?: "—",
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
                Text(sm.commission?.let { "${"%.0f".format(it)} ${sm.currency}" } ?: "—",
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
                Text(sm.commissionRate?.let { "${(it * 100).roundToInt()}%" } ?: "—",
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.7f), textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
private fun NightsTable(
    rooms: List<RoomDto>,
    periods: List<StatPeriod>,
    reservations: List<ReservationDto>
) {
    if (rooms.isEmpty() || periods.isEmpty()) return
    val s       = LocalStrings.current
    val surfVar = MaterialTheme.colorScheme.surfaceVariant

    val nightsMap = remember(rooms, periods, reservations) {
        val map = rooms.associate { it.id to MutableList(periods.size) { 0L } }
        reservations.forEach { res ->
            val perPeriod = map[res.roomId] ?: return@forEach
            val ci = LocalDate.parse(res.checkInDate)
            val co = LocalDate.parse(res.checkOutDate)
            periods.forEachIndexed { idx, p ->
                val n = (minOf(co, p.endExclusive).toEpochDay() - maxOf(ci, p.start).toEpochDay()).coerceAtLeast(0)
                perPeriod[idx] += n
            }
        }
        map
    }

    // Scaled by the user's font-size setting (LocalDensity.fontScale, set app-wide — see AppRoot)
    // so header/cell text has room to grow instead of being clipped; both grid columns below
    // read the same computed values, so row heights stay in lockstep across the split table.
    val fs      = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val labelW  = 72.dp * fs
    val colW    = 60.dp * fs
    val headerH = 28.dp * fs
    val cellH   = 32.dp * fs

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(surfVar)
    ) {
        // fixed room-label column
        Column(Modifier.width(labelW)) {
            Box(Modifier.height(headerH).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(s.roomAbbr, style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider()
            rooms.forEachIndexed { i, room ->
                Box(Modifier.height(cellH).fillMaxWidth().padding(start = 8.dp),
                    contentAlignment = Alignment.CenterStart) {
                    Text(room.number, style = MaterialTheme.typography.labelSmall)
                }
                if (i < rooms.lastIndex) HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            }
        }
        VerticalDivider()
        // horizontally scrollable period content
        val nightsHScroll = rememberScrollState()
        Box(Modifier.weight(1f)) {
        Column(Modifier.horizontalScroll(nightsHScroll).padding(bottom = 8.dp)) {
            Row {
                periods.forEach { p ->
                    Box(Modifier.width(colW).height(headerH), contentAlignment = Alignment.Center) {
                        Text(p.label, style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1)
                    }
                }
            }
            HorizontalDivider()
            rooms.forEachIndexed { i, room ->
                Row {
                    periods.forEachIndexed { idx, p ->
                        val nights    = nightsMap[room.id]?.getOrNull(idx) ?: 0L
                        val daysInP   = (p.endExclusive.toEpochDay() - p.start.toEpochDay()).coerceAtLeast(1)
                        val intensity = (nights.toFloat() / daysInP).coerceIn(0f, 1f)
                        val cellColor = if (nights > 0) viridis(intensity) else Color.Transparent
                        Box(
                            Modifier.width(colW).height(cellH).background(cellColor),
                            contentAlignment = Alignment.Center
                        ) {
                            if (nights > 0) {
                                Text("$nights", style = MaterialTheme.typography.labelSmall,
                                    color = textOn(cellColor))
                            }
                        }
                    }
                }
                if (i < rooms.lastIndex) HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            }
        }
        AppHorizontalScrollbar(
            state    = nightsHScroll,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
        )
        }
    }
}

@Composable
private fun NightsHistogram(
    reservations: List<ReservationDto>,
    rooms: List<RoomDto>,
    spanStart: LocalDate,
    spanEndExclusive: LocalDate,
    group: HistGroup,
    selectedRoom: RoomDto?
) {
    val s       = LocalStrings.current
    val primary = MaterialTheme.colorScheme.primary
    val surfVar = MaterialTheme.colorScheme.surfaceVariant

    if (group == HistGroup.OneRoom && selectedRoom == null) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(surfVar).padding(20.dp),
            contentAlignment = Alignment.Center) {
            Text(s.selectRoomHint, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    val barMap = remember(reservations, rooms, spanStart, spanEndExclusive, group, selectedRoom, s) {
        if (!spanStart.isBefore(spanEndExclusive)) return@remember emptyMap()
        val roomCapacity = rooms.associate { it.id to it.maxGuests }

        val counts = mutableMapOf<Int, MutableMap<String, Int>>()
        reservations.forEach { res ->
            if (selectedRoom != null && res.roomId != selectedRoom.id) return@forEach
            val ci = LocalDate.parse(res.checkInDate)
            if (ci.isBefore(spanStart) || !ci.isBefore(spanEndExclusive)) return@forEach
            val co     = LocalDate.parse(res.checkOutDate)
            val nights = (co.toEpochDay() - ci.toEpochDay()).toInt().coerceAtLeast(1)
            val key    = if (group == HistGroup.ByType) roomCapacity[res.roomId]?.let { s.statsMaxGuestsLabel(it) } ?: "?" else ""
            counts.getOrPut(nights) { mutableMapOf() }.merge(key, 1, Int::plus)
        }
        counts.mapValues { (_, v) ->
            val segs = v.entries.map { it.key to it.value }
            BarData(segs.sumOf { it.second }, segs)
        }
    }

    if (barMap.isEmpty()) {
        Text(s.statsNoData, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }

    val maxNights = minOf(barMap.keys.max(), 30)
    val maxCount  = barMap.values.maxOf { it.total }
    val groupKeys = if (group == HistGroup.ByType)
                        barMap.values.flatMap { it.segments.map { seg -> seg.first } }.distinct()
                            .sortedBy { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: Int.MAX_VALUE }
                    else listOf("")
    val colorMap  = groupKeys.mapIndexed { i, k -> k to HIST_COLORS[i % HIST_COLORS.size] }.toMap()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(surfVar)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            (1..maxNights).forEach { n ->
                val bar   = barMap[n]
                val total = bar?.total ?: 0
                val frac  = if (maxCount > 0 && total > 0) total.toFloat() / maxCount else 0f

                Row(
                    Modifier.fillMaxWidth().heightIn(min = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // nights label, right-aligned
                    Box(Modifier.widthIn(min = 24.dp), contentAlignment = Alignment.CenterEnd) {
                        Text("$n", style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // bar track
                    Box(
                        Modifier.weight(1f).height(8.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                    ) {
                        if (total > 0) {
                            Row(
                                Modifier.fillMaxHeight().fillMaxWidth(frac)
                                    .clip(RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp))
                            ) {
                                (bar?.segments ?: emptyList())
                                    .sortedBy { groupKeys.indexOf(it.first) }
                                    .forEach { (key, cnt) ->
                                        Box(
                                            Modifier.fillMaxHeight().weight(cnt.toFloat())
                                                .background(colorMap[key] ?: primary)
                                        )
                                    }
                            }
                        }
                    }
                    // count label
                    Box(Modifier.widthIn(min = 30.dp)) {
                        if (total > 0) Text("$total", style = MaterialTheme.typography.labelSmall, maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (group == HistGroup.ByType && groupKeys.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    groupKeys.forEach { key ->
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp))
                                .background(colorMap[key] ?: primary))
                            Text(key, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
                Spacer(Modifier.width(1.dp))
            }
            Text(s.statsNightsAxisLabel, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ─── Settings ─────────────────────────────────────────────────────────────────

@Composable
private fun SettingsPage(
    fontScale: Float, onFontScaleChange: (Float) -> Unit,
    centerDays: Int, onCenterDaysChange: (Int) -> Unit,
    noShowAfterDays: Int = 14, onNoShowAfterDaysChange: (Int) -> Unit = {},
    autoCheckOutAfterDays: Int = 3, onAutoCheckOutAfterDaysChange: (Int) -> Unit = {},
    language: AppLanguage = AppLanguage.English,
    onLanguageChange: (AppLanguage) -> Unit = {},
    timelineDayWidth: Float = 40f, onTimelineDayWidthChange: (Float) -> Unit = {},
    timelineRowHeight: Float = 34f, onTimelineRowHeightChange: (Float) -> Unit = {},
    timelineLabelWidth: Float = 96f, onTimelineLabelWidthChange: (Float) -> Unit = {},
    timelineShowRoomType: Boolean = true, onTimelineShowRoomTypeChange: (Boolean) -> Unit = {},
    serverMode: String = "localhost", onServerModeChange: (String) -> Unit = {},
    customServerUrl: String = "", onCustomServerUrlChange: (String) -> Unit = {},
    appVersionName: String? = null,
    appVersionCode: Int? = null,
    updateInfo: AppUpdateInfo? = null,
    updateChecking: Boolean = false,
    updateError: String? = null,
    updateDownloadProgress: Float? = null,
    updateManualOnly: Boolean = false,
    onCheckForUpdate: () -> Unit = {},
    onDownloadAndInstallUpdate: () -> Unit = {}
) {
    val s = LocalStrings.current
    val scrollState = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(scrollState).padding(end = 12.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(s.settingsTitle, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(s.settingsAppearance, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            var fontSliderValue by remember(fontScale) { mutableStateOf(fontScale) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.settingsFontSize, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${(fontSliderValue * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Slider(
                value = fontSliderValue,
                onValueChange = { fontSliderValue = it },
                onValueChangeFinished = { onFontScaleChange(fontSliderValue) },
                valueRange = 0.75f..2.5f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("75%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("150%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("250%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Text(s.settingsLanguage, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            Row(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                AppLanguage.entries.forEach { lang ->
                    val selected = language == lang
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable(enabled = !selected) { onLanguageChange(lang) }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            lang.displayName,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            HorizontalDivider()
            Text(s.settingsTimeline, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.settingsCenterViewRange, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "±${centerDays}d",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Slider(
                value = centerDays.toFloat(),
                onValueChange = { onCenterDaysChange(it.roundToInt()) },
                valueRange = 7f..90f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("7d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("30d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("90d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.settingsNoShowAfterDays, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${noShowAfterDays}d",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Slider(
                value = noShowAfterDays.toFloat(),
                onValueChange = { onNoShowAfterDaysChange(it.roundToInt()) },
                valueRange = 1f..60f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("1d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("14d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("60d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(s.settingsAutoCheckOutAfterDays, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${autoCheckOutAfterDays}d",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Slider(
                value = autoCheckOutAfterDays.toFloat(),
                onValueChange = { onAutoCheckOutAfterDaysChange(it.roundToInt()) },
                valueRange = 1f..30f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("1d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("7d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("30d", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Text(s.settingsTimelineDisplay, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            Text(s.showRoomTypeLabel, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surface)) {
                listOf(true to s.showRoomTypeLabel, false to s.hideRoomTypeLabel).forEach { (v, label) ->
                    val sel = timelineShowRoomType == v
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (sel) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable { onTimelineShowRoomTypeChange(v) }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, style = MaterialTheme.typography.labelMedium,
                            color = if (sel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(s.settingsServer, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            val serverOptions = listOf(
                ServerMode.LOCALHOST to s.settingsServerLocalhost,
                ServerMode.CUSTOM    to s.settingsServerCustom
            )
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surface)) {
                serverOptions.forEach { (mode, label) ->
                    val selected = serverMode == mode
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable(enabled = !selected) { onServerModeChange(mode) }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (serverMode == ServerMode.CUSTOM) {
                val urlError = s.settingsServerInvalidUrl.takeIf {
                    customServerUrl.isNotBlank() && normalizeServerUrl(customServerUrl) == null
                }
                OutlinedTextField(
                    value = customServerUrl,
                    onValueChange = onCustomServerUrlChange,
                    label = { Text(s.settingsServerCustomUrl) },
                    placeholder = { Text("https://example.com") },
                    singleLine = true,
                    isError = urlError != null,
                    supportingText = urlError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (appVersionName != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(s.settingsAbout, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(s.settingsVersion, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "$appVersionName ($appVersionCode)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                when {
                    updateDownloadProgress != null ->
                        LinearProgressIndicator(
                            progress = { updateDownloadProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    updateInfo != null -> {
                        Text(
                            s.settingsUpdateAvailable(updateInfo.latestVersionName),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (updateInfo.releaseNotes.isNotBlank()) {
                            Text(
                                updateInfo.releaseNotes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(onClick = onDownloadAndInstallUpdate) {
                            Text(if (updateManualOnly) s.settingsViewRelease else s.settingsDownloadAndInstall)
                        }
                    }
                    else -> {
                        if (updateError != null) {
                            Text(
                                s.settingsUpdateCheckFailed,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else if (!updateChecking) {
                            Text(
                                s.settingsUpToDate,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(onClick = onCheckForUpdate, enabled = !updateChecking) {
                            Text(s.settingsCheckForUpdates)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
    AppVerticalScrollbar(
        state    = scrollState,
        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
    )
    }
}

